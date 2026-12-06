//! 加密配对（需求 2.1）：ChaCha20-Poly1305 加密每条消息，并提供设备校验。
//!
//! 分层约束：本模块属于传输层。它包装原始 [Channel]，对上仍暴露 [Channel]
//! 接口（明文帧），编排层不感知加密细节。发现层找到谁、加不加密无关；
//! 认证只在连接建立后进行。
//!
//! 无账号、无服务器、无配对码：两端通过 UDP 广播各自持有同一对设备 ID，
//! 由 ID 排序后确定性派生 PSK（两端算出同一个值，无需传输密钥），自动写入
//! 信任列表并持久化。用户打开两台设备即完成「配对」，全程无输入。

use async_trait::async_trait;
use chacha20poly1305::{
    aead::{Aead, KeyInit},
    ChaCha20Poly1305, Nonce,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::{Path, PathBuf},
    sync::{Arc, RwLock},
    time::UNIX_EPOCH,
};
use uuid::Uuid;

use crate::transport::{channel::Channel, error::TransportError, peer::Peer};

/// nonce 长度（ChaCha20-Poly1305 标准 96 位）。
const NONCE_LEN: usize = 12;

/// 仅由两端设备 ID（排序后）确定性派生 32 字节永久会话密钥（已配对设备专用）。
///
/// 一旦两台设备通过首次 6 位配对码相互加入信任列表，后续同步全部使用该确定性密钥，
/// 无需再次输入配对码，且多台电脑（家里 PC / 办公室 PC）与手机各自拥有独立密钥。
pub fn derive_psk(device_a: &str, device_b: &str) -> [u8; 32] {
    let mut ids = [device_a, device_b];
    ids.sort_unstable();
    let mut hasher = Sha256::new();
    hasher.update(b"floral-lan-sync-v2|");
    hasher.update(ids[0].as_bytes());
    hasher.update(b"|");
    hasher.update(ids[1].as_bytes());
    let digest = hasher.finalize();
    let mut key = [0u8; 32];
    key.copy_from_slice(&digest[..32]);
    key
}

/// 首次配对专用一次性会话密钥：由「6 位配对码 + 排序后的两端设备 ID」共同派生。
///
/// 同一局域网内即使有陌生人安装同款软件，因不知道当前 3 分钟内有效的 6 位配对码，
/// 无法解密或伪造配对首帧；只有生成该配对码的设备能通过 ChaCha20-Poly1305 认证
/// 并将对方永久写入 `trusted_devices`，之后即切换为 `derive_psk` 无缝自动同步。
pub fn derive_pair_psk(code: &str, device_a: &str, device_b: &str) -> [u8; 32] {
    let mut ids = [device_a, device_b];
    ids.sort_unstable();
    let mut hasher = Sha256::new();
    hasher.update(b"floral-lan-pair-v3|");
    hasher.update(code.trim().as_bytes());
    hasher.update(b"|");
    hasher.update(ids[0].as_bytes());
    hasher.update(b"|");
    hasher.update(ids[1].as_bytes());
    let digest = hasher.finalize();
    let mut key = [0u8; 32];
    key.copy_from_slice(&digest[..32]);
    key
}

/// 生成 6 位数字配对码（密码学随机，取 UUID v4 字节取模）。
pub fn generate_pair_code() -> String {
    let uuid = Uuid::new_v4();
    let bytes = uuid.as_bytes();
    let n = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) % 1_000_000;
    format!("{n:06}")
}

/// 校验配对码格式：恰好 6 位数字。
pub fn is_valid_pair_code(code: &str) -> bool {
    code.len() == 6 && code.bytes().all(|b| b.is_ascii_digit())
}

/// 是否为本机使用的标准 UUID 设备 ID。
/// 旧版允许手填「对方设备 ID」，实测被填成 6 位配对码；用形态即可识别坏记录。
pub fn is_uuid_device_id(id: &str) -> bool {
    Uuid::parse_str(id).is_ok()
}

/// 加密一帧：nonce(12) || ciphertext。nonce 每次随机，杜绝重用。
pub fn encrypt(psk: &[u8; 32], plaintext: &[u8]) -> Result<Vec<u8>, TransportError> {
    let cipher = ChaCha20Poly1305::new_from_slice(psk)
        .map_err(|_| TransportError::new("crypto", "无效的 PSK 长度"))?;
    let uuid = Uuid::new_v4();
    let uuid_bytes = uuid.as_bytes();
    let mut nonce_bytes = [0u8; NONCE_LEN];
    nonce_bytes.copy_from_slice(&uuid_bytes[..NONCE_LEN]);
    let ciphertext = cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plaintext)
        .map_err(|_| TransportError::new("crypto", "加密失败"))?;
    let mut out = Vec::with_capacity(NONCE_LEN + ciphertext.len());
    out.extend_from_slice(&nonce_bytes);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

/// 解密一帧，认证失败（密钥错误/密文被篡改）时返回错误，绝不返回明文。
pub fn decrypt(psk: &[u8; 32], framed: &[u8]) -> Result<Vec<u8>, TransportError> {
    if framed.len() < NONCE_LEN + 16 {
        return Err(TransportError::new("crypto", "密文帧过短"));
    }
    let cipher = ChaCha20Poly1305::new_from_slice(psk)
        .map_err(|_| TransportError::new("crypto", "无效的 PSK 长度"))?;
    cipher
        .decrypt(
            Nonce::from_slice(&framed[..NONCE_LEN]),
            &framed[NONCE_LEN..],
        )
        .map_err(|_| TransportError::new("auth", "设备校验失败：密钥不匹配或数据被篡改"))
}

/// 信任状态落盘结构：PSK（hex）+ 已信任设备 ID 集合 + 自动上报的设备名称与用户本地备注。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PairingRecord {
    pub psk_hex: String,
    #[serde(default)]
    pub trusted_devices: BTreeSet<String>,
    /// 是否由「自动配对」写入。缺省 false = 旧版配对码时代的凭据，升级时必须重建。
    #[serde(default)]
    pub auto_paired: bool,
    /// 对端在 Hello 握手时自动上报的人类可读设备名（如「MEIZU 18s Pro」「DESKTOP-XXX」）。
    #[serde(default)]
    pub peer_names: BTreeMap<String, String>,
    /// 用户在本机为已配对设备设置的自定义备注名（优先于自动上报名称展示）。
    #[serde(default)]
    pub peer_aliases: BTreeMap<String, String>,
}

/// 面向前端展示的已配对设备摘要。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TrustedDeviceInfo {
    pub id: String,
    pub name: String,
    pub alias: String,
}

fn hex_encode(bytes: &[u8]) -> String {
    crate::data::hash::encode_hex_lower(bytes)
}

fn hex_decode(s: &str) -> Option<[u8; 32]> {
    if s.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    for i in 0..32 {
        out[i] = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(out)
}

type PairingFileStamp = Option<(u64, u128)>;

fn read_pairing_stamp(path: &Path) -> PairingFileStamp {
    let meta = fs::metadata(path).ok()?;
    let modified_ns = meta
        .modified()
        .ok()?
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_nanos();
    Some((meta.len(), modified_ns))
}

/// 配对凭据存储：PSK 与信任设备列表持久化到应用私有目录。
#[derive(Clone)]
pub struct PairingStore {
    path: PathBuf,
    cache: Arc<RwLock<Option<(PairingFileStamp, Option<PairingRecord>)>>>,
}

impl PairingStore {
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            cache: Arc::new(RwLock::new(None)),
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn load(&self) -> Option<PairingRecord> {
        let stamp = read_pairing_stamp(&self.path);
        if let Ok(guard) = self.cache.read() {
            if let Some((cached_stamp, cached_record)) = guard.as_ref() {
                if *cached_stamp == stamp {
                    return cached_record.clone();
                }
            }
        }
        let loaded = stamp
            .and_then(|_| fs::read(&self.path).ok())
            .and_then(|bytes| serde_json::from_slice::<PairingRecord>(&bytes).ok());
        if let Ok(mut guard) = self.cache.write() {
            *guard = Some((stamp, loaded.clone()));
        }
        loaded
    }

    pub fn save(&self, record: &PairingRecord) -> Result<(), TransportError> {
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| TransportError::new("io", format!("创建配对目录失败: {e}")))?;
        }
        let bytes = serde_json::to_vec_pretty(record)
            .map_err(|e| TransportError::new("io", format!("序列化配对信息失败: {e}")))?;
        fs::write(&self.path, bytes)
            .map_err(|e| TransportError::new("io", format!("写入配对信息失败: {e}")))?;
        let stamp = read_pairing_stamp(&self.path);
        if let Ok(mut guard) = self.cache.write() {
            *guard = Some((stamp, Some(record.clone())));
        }
        Ok(())
    }

    /// 自动配对：局域网发现到对端后调用，无需任何用户输入。
    ///
    /// PSK 只由两端 ID 派生，因此两端各自调用会得到完全相同的值；旧版由配对码
    /// 派生的凭据（`auto_paired=false`）会自动重建。多台设备漫游（例如手机同时
    /// 与家里 PC 和办公室 PC 同步）时保留全部已信任设备 ID，不再互相清空覆盖。
    pub fn auto_pair(&self, local_id: &str, peer_id: &str) -> Result<[u8; 32], TransportError> {
        let psk = derive_psk(local_id, peer_id);
        let mut record = self.load().unwrap_or(PairingRecord {
            psk_hex: hex_encode(&psk),
            trusted_devices: BTreeSet::new(),
            auto_paired: true,
            peer_names: BTreeMap::new(),
            peer_aliases: BTreeMap::new(),
        });
        if !record.auto_paired {
            record.auto_paired = true;
            record.trusted_devices.clear();
            record.peer_names.clear();
            record.peer_aliases.clear();
        }
        record.psk_hex = hex_encode(&psk);
        record.trusted_devices.insert(peer_id.to_string());
        self.save(&record)?;
        Ok(psk)
    }

    /// 移出指定已信任设备（例如不再使用的办公室电脑）。
    pub fn untrust_device(&self, peer_id: &str) -> Result<(), TransportError> {
        let Some(mut record) = self.load() else {
            return Ok(());
        };
        record.trusted_devices.remove(peer_id);
        record.peer_names.remove(peer_id);
        record.peer_aliases.remove(peer_id);
        if record.trusted_devices.is_empty() {
            return self.reset();
        }
        self.save(&record)
    }

    /// 记录对端在 Hello 握手时上报的设备名；若名称发生变化则返回 `Ok(true)` 以便刷新前端。
    pub fn record_peer_name(&self, peer_id: &str, name: &str) -> Result<bool, TransportError> {
        let clean = name.trim();
        if peer_id.is_empty() || clean.is_empty() {
            return Ok(false);
        }
        let Some(mut record) = self.load() else {
            return Ok(false);
        };
        if !record.trusted_devices.contains(peer_id) {
            return Ok(false);
        }
        let normalized: String = clean.chars().take(48).collect();
        if record.peer_names.get(peer_id).map(|s| s.as_str()) == Some(normalized.as_str()) {
            return Ok(false);
        }
        record.peer_names.insert(peer_id.to_string(), normalized);
        self.save(&record)?;
        Ok(true)
    }

    /// 为已配对设备设置或清空自定义备注名。
    pub fn set_peer_alias(&self, peer_id: &str, alias: &str) -> Result<(), TransportError> {
        let Some(mut record) = self.load() else {
            return Ok(());
        };
        if !record.trusted_devices.contains(peer_id) {
            return Ok(());
        }
        let clean: String = alias.trim().chars().take(48).collect();
        if clean.is_empty() {
            record.peer_aliases.remove(peer_id);
        } else {
            record.peer_aliases.insert(peer_id.to_string(), clean);
        }
        self.save(&record)
    }

    /// 返回包含自动上报设备名与自定义备注名的已配对设备列表。
    pub fn trusted_device_infos(&self) -> Vec<TrustedDeviceInfo> {
        let Some(record) = self.load() else {
            return Vec::new();
        };
        record
            .trusted_devices
            .iter()
            .map(|id| TrustedDeviceInfo {
                id: id.clone(),
                name: record.peer_names.get(id).cloned().unwrap_or_default(),
                alias: record.peer_aliases.get(id).cloned().unwrap_or_default(),
            })
            .collect()
    }

    /// 兼容旧命令签名：忽略配对码，直接写入信任列表。
    pub fn pair(
        &self,
        _pair_code: &str,
        local_id: &str,
        peer: &Peer,
    ) -> Result<[u8; 32], TransportError> {
        self.auto_pair(local_id, &peer.device_id)
    }

    /// 凭据是否已是新版自动配对写入的（升级自愈判据）。
    pub fn is_auto_paired(&self) -> bool {
        self.load().map(|r| r.auto_paired).unwrap_or(false)
    }

    /// 清除旧配对凭据，供「重新配对」使用。
    ///
    /// 用户可能输错过配对码、换过设备或重装过 App；旧 PSK 会让 `pair()` 以
    /// 「配对码与已配对网络不一致」拒绝新码，导致永远无法自救。显式重新配对
    /// 必须先清干净，再由两端用同一个新码各自重建。
    pub fn reset(&self) -> Result<(), TransportError> {
        if self.path.exists() {
            fs::remove_file(&self.path)
                .map_err(|e| TransportError::new("io", format!("清除旧配对信息失败: {e}")))?;
        }
        if let Ok(mut guard) = self.cache.write() {
            *guard = Some((None, None));
        }
        Ok(())
    }

    pub fn psk(&self) -> Option<[u8; 32]> {
        hex_decode(&self.load()?.psk_hex)
    }

    /// 按对端设备 ID 返回对应会话密钥：自动配对模式下始终按 {local_id, peer_id}
    /// 确定性派生，避免手机在家里 PC 与办公室 PC 之间切换时密钥互相覆盖。
    pub fn psk_for(&self, local_id: &str, peer_id: &str) -> Option<[u8; 32]> {
        let record = self.load()?;
        if record.auto_paired {
            Some(derive_psk(local_id, peer_id))
        } else {
            hex_decode(&record.psk_hex)
        }
    }

    /// 仅收集「已信任设备」对应的候选 PSK（不自动放行陌生设备）。
    pub fn trusted_candidate_psks(
        &self,
        local_id: &str,
        hinted_peer_id: Option<&str>,
    ) -> Vec<[u8; 32]> {
        let Some(record) = self.load() else {
            return Vec::new();
        };
        let mut keys = Vec::new();
        let mut push_unique = |k: [u8; 32]| {
            if !keys.contains(&k) {
                keys.push(k);
            }
        };
        if record.auto_paired {
            if let Some(peer_id) = hinted_peer_id {
                if record.trusted_devices.contains(peer_id) && peer_id != local_id {
                    push_unique(derive_psk(local_id, peer_id));
                }
            }
            for peer_id in &record.trusted_devices {
                if !peer_id.is_empty() && peer_id != local_id {
                    push_unique(derive_psk(local_id, peer_id));
                }
            }
        }
        if !record.trusted_devices.is_empty() {
            if let Some(legacy) = hex_decode(&record.psk_hex) {
                push_unique(legacy);
            }
        }
        keys
    }

    /// 兼容保留：同时包含提示对端（供测试与旧调用方）。
    pub fn candidate_psks(&self, local_id: &str, hinted_peer_id: Option<&str>) -> Vec<[u8; 32]> {
        self.trusted_candidate_psks(local_id, hinted_peer_id)
    }

    /// 已信任设备 ID 列表（诊断报告用，便于一眼看出配对是否配错对象）。
    pub fn trusted_devices(&self) -> Vec<String> {
        self.load()
            .map(|r| r.trusted_devices.into_iter().collect())
            .unwrap_or_default()
    }

    /// 是否残留旧版错误配对（信任列表里混入了配对码等非 UUID 值）。
    pub fn has_legacy_invalid_trust(&self) -> bool {
        self.trusted_devices()
            .iter()
            .any(|id| !is_uuid_device_id(id))
    }

    pub fn is_trusted(&self, device_id: &str) -> bool {
        self.load()
            .map(|r| r.trusted_devices.contains(device_id))
            .unwrap_or(false)
    }
}

/// 加密通道：包装原始 Channel，send 自动加密、recv 自动解密并校验对端身份。
pub struct SecureChannel<C: Channel> {
    inner: C,
    psk: [u8; 32],
    expected_peer: String,
}

impl<C: Channel> SecureChannel<C> {
    pub fn wrap(inner: C, psk: [u8; 32], expected_peer: impl Into<String>) -> Self {
        Self {
            inner,
            psk,
            expected_peer: expected_peer.into(),
        }
    }

    /// 握手：向对端证明自己持有同一 PSK，并校验对端 device_id。
    /// 握手帧格式：明文 JSON {"deviceId": "...", "proof": hex(HMAC-like)}。
    /// 这里用"加密一段固定文本"作为持有 PSK 的证明，避免引入额外 HMAC 依赖。
    pub async fn handshake(&mut self, local_id: &str) -> Result<(), TransportError> {
        let hello = format!("FLORAL-HANDSHAKE|{local_id}");
        let framed = encrypt(&self.psk, hello.as_bytes())?;
        self.inner.send(&framed).await?;
        let reply = self.inner.recv().await?;
        let plain = decrypt(&self.psk, &reply)?;
        let text = String::from_utf8_lossy(&plain);
        let peer_id = text
            .strip_prefix("FLORAL-HANDSHAKE-ACK|")
            .ok_or_else(|| TransportError::new("auth", "对端握手响应格式错误"))?;
        if peer_id != self.expected_peer {
            return Err(TransportError::new(
                "auth",
                format!(
                    "设备身份不符：期望 {}，实际 {}",
                    self.expected_peer, peer_id
                ),
            ));
        }
        Ok(())
    }

    /// 作为服务端接受握手：验证对端证明，回送自己的 device_id。
    pub async fn accept_handshake(&mut self, local_id: &str) -> Result<String, TransportError> {
        let framed = self.inner.recv().await?;
        let plain = decrypt(&self.psk, &framed)?;
        let text = String::from_utf8_lossy(&plain);
        let peer_id = text
            .strip_prefix("FLORAL-HANDSHAKE|")
            .ok_or_else(|| TransportError::new("auth", "对端握手请求格式错误"))?
            .to_string();
        if peer_id != self.expected_peer {
            return Err(TransportError::new("auth", "对端设备 ID 与预期不符"));
        }
        let ack = format!("FLORAL-HANDSHAKE-ACK|{local_id}");
        let reply = encrypt(&self.psk, ack.as_bytes())?;
        self.inner.send(&reply).await?;
        Ok(peer_id)
    }
}

#[async_trait]
impl<C: Channel> Channel for SecureChannel<C> {
    async fn send(&mut self, bytes: &[u8]) -> Result<(), TransportError> {
        let framed = encrypt(&self.psk, bytes)?;
        self.inner.send(&framed).await
    }

    async fn recv(&mut self) -> Result<Vec<u8>, TransportError> {
        let framed = self.inner.recv().await?;
        decrypt(&self.psk, &framed)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.inner.close().await
    }
}

/// 入站候选密钥来源标记：用于区分「已信任设备常规同步」与「6 位配对码首次认证」。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InboundKeyKind {
    Trusted,
    PairCode(String),
}

/// 多设备自适应加密通道（被动入站端使用）：
/// 收到首帧密文时依次用候选 PSK 尝试 ChaCha20-Poly1305 解密，认证通过后
/// 锁定本会话密钥，并记录是否由「一次性 6 位配对码」认证通过。
pub struct MultiKeySecureChannel<C: Channel> {
    inner: C,
    candidates: Vec<(InboundKeyKind, [u8; 32])>,
    locked_psk: Option<[u8; 32]>,
    matched_kind: Option<InboundKeyKind>,
    paired_peer_out: Option<std::sync::Arc<std::sync::Mutex<Option<String>>>>,
}

impl<C: Channel> MultiKeySecureChannel<C> {
    pub fn wrap(inner: C, candidates: Vec<[u8; 32]>) -> Self {
        let tagged: Vec<(InboundKeyKind, [u8; 32])> = candidates
            .into_iter()
            .map(|k| (InboundKeyKind::Trusted, k))
            .collect();
        Self::wrap_tagged(inner, tagged, None)
    }

    pub fn wrap_tagged(
        inner: C,
        candidates: Vec<(InboundKeyKind, [u8; 32])>,
        paired_peer_out: Option<std::sync::Arc<std::sync::Mutex<Option<String>>>>,
    ) -> Self {
        Self {
            inner,
            candidates,
            locked_psk: None,
            matched_kind: None,
            paired_peer_out,
        }
    }

    /// 若首帧由某个待配对 6 位码派生密钥解密通过，返回对应的对端设备 ID。
    pub fn paired_peer_id(&self) -> Option<&str> {
        match &self.matched_kind {
            Some(InboundKeyKind::PairCode(id)) => Some(id.as_str()),
            _ => None,
        }
    }
}

#[async_trait]
impl<C: Channel> Channel for MultiKeySecureChannel<C> {
    async fn send(&mut self, bytes: &[u8]) -> Result<(), TransportError> {
        let psk = self
            .locked_psk
            .or_else(|| self.candidates.first().map(|(_, k)| *k))
            .ok_or_else(|| TransportError::new("auth", "缺少可用的会话加密密钥"))?;
        let framed = encrypt(&psk, bytes)?;
        self.inner.send(&framed).await
    }

    async fn recv(&mut self) -> Result<Vec<u8>, TransportError> {
        let framed = self.inner.recv().await?;
        if let Some(psk) = self.locked_psk {
            return decrypt(&psk, &framed);
        }
        let mut last_err = None;
        for (kind, psk) in &self.candidates {
            match decrypt(psk, &framed) {
                Ok(plain) => {
                    self.locked_psk = Some(*psk);
                    self.matched_kind = Some(kind.clone());
                    if let (InboundKeyKind::PairCode(id), Some(slot)) =
                        (kind, &self.paired_peer_out)
                    {
                        if let Ok(mut guard) = slot.lock() {
                            *guard = Some(id.clone());
                        }
                    }
                    return Ok(plain);
                }
                Err(e) => last_err = Some(e),
            }
        }
        Err(last_err.unwrap_or_else(|| {
            TransportError::new("auth", "设备校验失败：未配对设备或配对码不匹配")
        }))
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.inner.close().await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_store(tag: &str) -> (PairingStore, std::path::PathBuf) {
        let path = std::env::temp_dir().join(format!(
            "floral-pairing-{tag}-{}-{}.json",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        (PairingStore::new(path.clone()), path)
    }

    #[test]
    fn pair_code_generation_and_validation() {
        let code = generate_pair_code();
        assert!(is_valid_pair_code(&code), "生成的是 6 位数字: {code}");
        assert!(!is_valid_pair_code("12345"));
        assert!(!is_valid_pair_code("abcdef"));
        assert!(!is_valid_pair_code("1234567"));
    }

    #[test]
    fn both_devices_derive_same_psk_regardless_of_id_order() {
        let a = derive_psk("dev-a", "dev-b");
        let b = derive_psk("dev-b", "dev-a");
        assert_eq!(a, b, "两端无需配对码也能算出同一 PSK");
    }

    #[test]
    fn different_peer_yields_different_psk() {
        let a = derive_psk("dev-a", "dev-b");
        let b = derive_psk("dev-a", "dev-c");
        assert_ne!(a, b);
    }

    #[test]
    fn psk_is_stable_across_restarts() {
        assert_eq!(derive_psk("dev-a", "dev-b"), derive_psk("dev-a", "dev-b"));
    }

    #[test]
    fn encrypt_decrypt_round_trip_and_tamper_detection() {
        let psk = derive_psk("dev-a", "dev-b");
        let framed = encrypt(&psk, b"hello sync").unwrap();
        assert_eq!(decrypt(&psk, &framed).unwrap(), b"hello sync");

        let mut tampered = framed.clone();
        let last = tampered.len() - 1;
        tampered[last] ^= 0xff;
        assert!(decrypt(&psk, &tampered).is_err(), "篡改必须被认证标签检出");

        let wrong_psk = derive_psk("dev-a", "dev-c");
        assert!(
            decrypt(&wrong_psk, &framed).is_err(),
            "错误密钥必须解密失败"
        );
    }

    #[test]
    fn auto_pair_writes_psk_and_trust() {
        let (store, path) = temp_store("auto");
        let psk = store.auto_pair("dev-a", "dev-b").unwrap();
        assert_eq!(store.psk(), Some(psk));
        assert!(store.is_trusted("dev-b"));
        assert!(!store.is_trusted("dev-x"));
        assert!(store.is_auto_paired());
        let _ = fs::remove_file(path);
    }

    #[test]
    fn auto_pair_is_idempotent_on_both_sides() {
        let (store, path) = temp_store("idem");
        let a = store.auto_pair("dev-a", "dev-b").unwrap();
        let b = store.auto_pair("dev-a", "dev-b").unwrap();
        assert_eq!(a, b);
        assert_eq!(store.trusted_devices(), vec!["dev-b".to_string()]);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn two_sides_auto_pair_to_the_same_psk() {
        let (a, pa) = temp_store("side-a");
        let (b, pb) = temp_store("side-b");
        let psk_a = a.auto_pair("dev-a", "dev-b").unwrap();
        let psk_b = b.auto_pair("dev-b", "dev-a").unwrap();
        assert_eq!(psk_a, psk_b, "两端各自自动配对后密钥必须一致");
        assert_eq!(a.psk(), b.psk());
        let _ = fs::remove_file(pa);
        let _ = fs::remove_file(pb);
    }

    #[test]
    fn legacy_code_derived_credentials_are_rebuilt_automatically() {
        let (store, path) = temp_store("legacy");
        // 模拟旧版：auto_paired 缺省 false，且信任列表里混入了配对码。
        let mut legacy = PairingRecord {
            psk_hex: "ab".repeat(32),
            trusted_devices: BTreeSet::new(),
            auto_paired: false,
            peer_names: BTreeMap::new(),
            peer_aliases: BTreeMap::new(),
        };
        legacy.trusted_devices.insert("324367".to_string());
        store.save(&legacy).unwrap();
        assert!(store.has_legacy_invalid_trust());
        assert!(!store.is_auto_paired());

        const REAL_PEER: &str = "e78a4c6d-819b-4ddf-8eda-fc181f9406c9";
        let psk = store.auto_pair("dev-a", REAL_PEER).unwrap();
        assert_eq!(store.psk(), Some(psk));
        assert!(store.is_auto_paired());
        assert_eq!(store.trusted_devices(), vec![REAL_PEER.to_string()]);
        assert!(!store.has_legacy_invalid_trust());
        let _ = fs::remove_file(path);
    }

    #[test]
    fn multi_peer_roaming_preserves_trust_and_resolves_per_peer_psk() {
        let (store, path) = temp_store("roaming");
        let home = store.auto_pair("phone", "home-pc").unwrap();
        let office = store.auto_pair("phone", "office-pc").unwrap();
        assert_ne!(home, office);
        assert!(store.is_trusted("home-pc"));
        assert!(store.is_trusted("office-pc"));
        assert_eq!(store.psk_for("phone", "home-pc"), Some(home));
        assert_eq!(store.psk_for("phone", "office-pc"), Some(office));
        let candidates = store.candidate_psks("phone", Some("home-pc"));
        assert_eq!(candidates[0], home);
        assert!(candidates.contains(&office));
        // 陌生设备不在信任列表，不进入候选密钥
        let stranger = derive_psk("phone", "stranger-pc");
        assert!(!store
            .candidate_psks("phone", Some("stranger-pc"))
            .contains(&stranger));
        // 移出办公室 PC 后保留家里 PC
        store.untrust_device("office-pc").unwrap();
        assert!(store.is_trusted("home-pc"));
        assert!(!store.is_trusted("office-pc"));
        let _ = fs::remove_file(path);
    }

    #[test]
    fn pair_psk_binds_code_and_device_ids_symmetrically() {
        let a = derive_pair_psk("482916", "phone", "office-pc");
        let b = derive_pair_psk("482916", "office-pc", "phone");
        let wrong_code = derive_pair_psk("000000", "phone", "office-pc");
        let permanent = derive_psk("phone", "office-pc");
        assert_eq!(a, b);
        assert_ne!(a, wrong_code);
        assert_ne!(a, permanent);
    }

    #[test]
    fn reset_clears_everything() {
        let (store, path) = temp_store("reset");
        store.auto_pair("dev-a", "dev-b").unwrap();
        store.reset().unwrap();
        assert!(store.psk().is_none());
        assert!(store.trusted_devices().is_empty());
        assert!(!store.is_auto_paired());
        let _ = fs::remove_file(path);
    }

    #[test]
    fn detects_legacy_pair_code_written_as_device_id() {
        assert!(is_uuid_device_id("e78a4c6d-819b-4ddf-8eda-fc181f9406c9"));
        assert!(!is_uuid_device_id("324367"));
        assert!(!is_uuid_device_id(""));
        assert!(!is_uuid_device_id("dev-a"));
    }
}
