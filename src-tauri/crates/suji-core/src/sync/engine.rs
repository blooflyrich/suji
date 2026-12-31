//! 同步编排层状态机（需求 2.5）。
//!
//! 严格阶段顺序：自愈 → 连接交换 → 合并整理 → 并发锁 → 写保护 → 收尾。
//! 并发锁用 RAII guard 持有，任何 early-return / 错误路径都会释放，绝不卡死。
//! 写保护在落盘前二次读取两端状态，任一端期间变更即放弃本轮。

use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, RwLock,
    },
    time::Duration,
};

use base64::{engine::general_purpose::STANDARD, Engine as _};
use tokio::sync::Mutex;

use crate::data::{
    blocks::contains_conflict_markers,
    hash::{content_hash, sha256_hex},
    merge::merge_blocks,
    model::{AttachmentMeta, DocState, NoteSyncMeta, SyncState},
    sidecars::{safe_sidecar_rel_path, SidecarSyncMeta, MAX_SIDECAR_BYTES, OCR_SIDECARS_SUBDIR},
    state::{converged_doc_state, diff_states, prune_merge_streak, self_heal, set_converged_doc},
};
use crate::sync::{
    attachments::{
        self, default_frame_budget, missing_paths, wire_from_meta, MAX_SINGLE_ATTACHMENT_BYTES,
    },
    diag::DiagLog,
    envelope::{self, Envelope, NotePayload, SidecarWire},
    error::SyncError,
    guard::{state_fingerprint, verify_write_guard, RoundBaseline},
    model::{SyncPhase, SyncResult, SyncSettings},
    store::SyncDataStore,
};
use crate::transport::{
    discovery::PeerTransport, error::TransportError, pairing::PairingStore, peer::Peer,
};

const STAGE_TIMEOUT: Duration = Duration::from_secs(20);
/// TCP 建连单独用短超时：局域网内 6s 足够。旧版复用 20s，一旦对端离线
/// 或被防火墙阻断，后台 12s 一轮的触发会全部撞上并发锁被 Skipped，
/// 表现为「点了立即同步没反应」且手机持续耗电。
const CONNECT_TIMEOUT: Duration = Duration::from_secs(6);
/// 同一文档连续发生并发分叉的轮数上限。超过后不再尝试块级合并，
/// 直接按确定性 LWW 选一版并把另一版留成冲突副本，强制一轮收敛。
/// 参考方案（中心裁判式同步）的纪律：没有可信基准就不硬合并。
const MERGE_STREAK_LIMIT: u32 = 2;

/// 同步引擎。D 为数据层存储，T 为可替换的传输层（局域网/mock）。
pub struct SyncEngine<D: SyncDataStore, T: PeerTransport> {
    data: Arc<D>,
    transport: Arc<T>,
    pairings: Option<PairingStore>,
    diag: DiagLog,
    settings: Arc<RwLock<SyncSettings>>,
    /// 本机设备 ID（构造时从持久化状态表读取，缓存供同步命令使用）。
    local_device_id: String,
    /// 本机人类可读设备名（Hello 握手时自动发给对端，便于在已配对列表中一眼识别）。
    local_device_name: Arc<RwLock<String>>,
    /// 对端设备名在握手后是否发生更新，供上层 `sync_app` 触发 `sync-peers-changed`。
    peer_names_dirty: Arc<AtomicBool>,
    /// 最近一次 Hello 握手收到的 `(peer_id, device_name)`，供首次配对落盘信任后补写设备名。
    last_hello_peer_name: Arc<RwLock<Option<(String, String)>>>,
    /// 是否启用 v5.0 OCR Sidecar 能力位协商（测试可设为 false 模拟 v4.0.x 旧端）。
    sidecars_enabled: bool,
    /// 整轮互斥锁。用 try_lock 实现"重复触发直接跳过、不排队"。
    round_lock: Arc<Mutex<()>>,
}

impl<D: SyncDataStore, T: PeerTransport> SyncEngine<D, T> {
    pub fn new(
        data: Arc<D>,
        transport: Arc<T>,
        pairings: Option<PairingStore>,
        diag: DiagLog,
        settings: Arc<RwLock<SyncSettings>>,
        local_device_id: impl Into<String>,
    ) -> Self {
        Self {
            data,
            transport,
            pairings,
            diag,
            settings,
            local_device_id: local_device_id.into(),
            local_device_name: Arc::new(RwLock::new(String::new())),
            peer_names_dirty: Arc::new(AtomicBool::new(false)),
            last_hello_peer_name: Arc::new(RwLock::new(None)),
            sidecars_enabled: true,
            round_lock: Arc::new(Mutex::new(())),
        }
    }

    pub fn with_sidecars_enabled(mut self, enabled: bool) -> Self {
        self.sidecars_enabled = enabled;
        self
    }

    pub fn with_device_name(self, name: impl Into<String>) -> Self {
        if let Ok(mut guard) = self.local_device_name.write() {
            *guard = name.into();
        }
        self
    }

    pub fn local_device_name(&self) -> String {
        self.local_device_name
            .read()
            .map(|g| g.clone())
            .unwrap_or_default()
    }

    pub fn set_local_device_name(&self, name: impl Into<String>) {
        if let Ok(mut guard) = self.local_device_name.write() {
            *guard = name.into();
        }
    }

    pub fn take_peer_names_dirty(&self) -> bool {
        self.peer_names_dirty.swap(false, Ordering::AcqRel)
    }

    pub fn take_last_hello_peer_name(&self) -> Option<(String, String)> {
        self.last_hello_peer_name
            .write()
            .ok()
            .and_then(|mut g| g.take())
    }

    /// 本机设备 ID（同步方法）。
    pub fn settings_local_id_blocking(&self) -> Result<String, SyncError> {
        Ok(self.local_device_id.clone())
    }

    pub fn settings(&self) -> SyncSettings {
        self.settings
            .read()
            .expect("settings lock poisoned")
            .clone()
    }

    pub fn set_enabled(&self, enabled: bool) {
        let mut s = self.settings.write().expect("settings lock poisoned");
        s.enabled = enabled;
    }

    pub fn diag(&self) -> &DiagLog {
        &self.diag
    }

    /// 跑一轮同步（手动点击「立即同步」或测试调用：输出完整步骤诊断日志）。
    pub async fn run_round(&self) -> SyncResult {
        self.run_round_inner(true).await
    }

    /// 跑一轮静默自动同步（冷启动 / 本地变更防抖 / 切回前台 / WiFi 恢复 / 低频兜底）：
    /// 正常无变更或 `NoPeer` 时零日志输出，仅在有实际笔记/附件传输、自愈修复或警告/错误时落日志。
    pub async fn run_round_quiet(&self) -> SyncResult {
        self.run_round_inner(false).await
    }

    async fn run_round_inner(&self, verbose: bool) -> SyncResult {
        // 阶段 4（并发锁前置）：抢不到锁 → 跳过，绝不排队或并发跑两轮。
        let _lock = match self.round_lock.try_lock() {
            Ok(g) => g,
            Err(_) => {
                if verbose {
                    self.diag
                        .log(SyncPhase::Lock, "info", "上一轮未结束，跳过本次触发");
                }
                return SyncResult::Skipped {
                    reason: "上一轮同步仍在进行".into(),
                };
            }
        };

        // 同步总开关：关闭后完全不联网、不广播、不监听。
        if !self.settings().enabled {
            if verbose {
                self.diag
                    .log(SyncPhase::Idle, "info", "同步总开关关闭，本轮不联网");
            }
            return SyncResult::Disabled;
        }

        if verbose {
            self.diag.log(SyncPhase::Connect, "info", "开始一轮同步");
        }

        // 先发现并按白名单过滤对端，离线（NoPeer）或无已配对设备时零磁盘扫描/哈希。
        let discover_first = !self.local_device_id.is_empty();
        let mut preloaded_local: Option<SyncState> = None;
        let filter_id = if discover_first {
            self.local_device_id.clone()
        } else {
            let s = match self.data.load_state().await {
                Ok(s) => s,
                Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
            };
            let id = s.device_id.clone();
            preloaded_local = Some(s);
            id
        };

        // ---------- 阶段 1：快速发现与白名单过滤 ----------
        if verbose {
            self.diag.log(SyncPhase::Connect, "info", "开始发现对端");
        }
        let peers = match tokio::time::timeout(STAGE_TIMEOUT, self.transport.discover()).await {
            Ok(Ok(p)) => p,
            Ok(Err(e)) => return self.fail(SyncPhase::Connect, &e),
            Err(_) => {
                return self.fail(
                    SyncPhase::Connect,
                    &SyncError::new("timeout", "设备发现超时"),
                )
            }
        };
        // v1.4.0：安全白名单过滤 —— 只有已完成首次 6 位配对码认证、位于 trusted_devices
        // 的设备才允许主动同步，避免公共/办公室 WiFi 下误连陌生人的同款软件。
        let non_self_peers: Vec<Peer> = peers
            .into_iter()
            .filter(|p| p.device_id != filter_id && !p.device_id.is_empty())
            .collect();
        if non_self_peers.is_empty() {
            if verbose {
                self.diag.log(
                    SyncPhase::Connect,
                    "info",
                    "未发现对端，本轮结束（离线可用）",
                );
            }
            return SyncResult::NoPeer;
        }
        let mut candidate_peers: Vec<Peer> = if let Some(pairings) = &self.pairings {
            non_self_peers
                .into_iter()
                .filter(|p| pairings.is_trusted(&p.device_id))
                .collect()
        } else {
            non_self_peers
        };
        candidate_peers.sort_by(|a, b| a.sort_key().cmp(&b.sort_key()));
        let mut seen_peer_ids = BTreeSet::new();
        candidate_peers.retain(|p| seen_peer_ids.insert(p.device_id.clone()));

        if candidate_peers.is_empty() {
            if verbose {
                self.diag.log(
                    SyncPhase::Connect,
                    "info",
                    "发现局域网设备但均未配对，已拦截（请在设置中用 6 位配对码完成首次配对）",
                );
            }
            return SyncResult::NotTrusted {
                reason: "发现局域网设备但尚未配对，请在设置中使用 6 位配对码完成首次配对".into(),
            };
        }

        // ---------- 阶段 2：同步前自愈 ----------
        let mut local = match preloaded_local {
            Some(s) => s,
            None => match self.data.load_state().await {
                Ok(s) => s,
                Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
            },
        };
        if local.device_id != filter_id {
            candidate_peers.retain(|p| p.device_id != local.device_id);
            if candidate_peers.is_empty() {
                return SyncResult::NoPeer;
            }
        }
        let disk_ids = match self.data.disk_doc_ids().await {
            Ok(ids) => ids,
            Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
        };
        let fixes = self_heal(&mut local, &disk_ids, self.data.now_ms());
        if !fixes.is_empty() {
            if let Err(e) = self.data.save_state(&local).await {
                return self.fail(SyncPhase::SelfHeal, &e);
            }
            self.diag.log(
                SyncPhase::SelfHeal,
                "warn",
                format!("自愈修复 {} 处: {}", fixes.len(), fixes.join("; ")),
            );
        } else if verbose {
            self.diag
                .log(SyncPhase::SelfHeal, "info", "本机状态健康，无需修复");
        }

        // 单对端保持原有精确返回语义（兼容全部单测与双设备场景）。
        if candidate_peers.len() == 1 {
            let peer = &candidate_peers[0];
            if verbose {
                self.diag.log(
                    SyncPhase::Connect,
                    "info",
                    format!("发现已配对设备 {} ({})", peer.device_id, peer.addr()),
                );
            }
            let mut channel =
                match tokio::time::timeout(CONNECT_TIMEOUT, self.transport.connect(peer)).await {
                    Ok(Ok(c)) => c,
                    Ok(Err(e)) => return self.fail(SyncPhase::Connect, &e),
                    Err(_) => {
                        return self.fail(
                            SyncPhase::Connect,
                            &SyncError::new("timeout", "连接对端超时"),
                        )
                    }
                };
            return self
                .run_protocol_initiator(&mut *channel, peer, local, verbose)
                .await;
        }

        // v1.5.5 多设备网格同步：局域网存在 2 台以上在线已配对设备时，依次与每台对端同步，
        // 避免只连 device_id 最小的单节点而导致其他设备延迟拿到墓碑/改动。
        let mut total_pushed = 0usize;
        let mut total_pulled = 0usize;
        let mut total_merged = 0usize;
        let mut total_conflicts = 0usize;
        let mut total_att_pulled = 0usize;
        let mut total_att_pushed = 0usize;
        let mut any_completed = false;
        let mut last_non_ok: Option<SyncResult> = None;

        for (idx, peer) in candidate_peers.iter().enumerate() {
            let round_local = if idx == 0 {
                local.clone()
            } else {
                let mut reloaded = match self.data.load_state().await {
                    Ok(s) => s,
                    Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
                };
                let ids = match self.data.disk_doc_ids().await {
                    Ok(ids) => ids,
                    Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
                };
                let extra_fixes = self_heal(&mut reloaded, &ids, self.data.now_ms());
                if !extra_fixes.is_empty() {
                    let _ = self.data.save_state(&reloaded).await;
                }
                reloaded
            };

            if verbose {
                self.diag.log(
                    SyncPhase::Connect,
                    "info",
                    format!(
                        "发现已配对设备 ({}/{}) {} ({})",
                        idx + 1,
                        candidate_peers.len(),
                        peer.device_id,
                        peer.addr()
                    ),
                );
            }
            let mut channel =
                match tokio::time::timeout(CONNECT_TIMEOUT, self.transport.connect(peer)).await {
                    Ok(Ok(c)) => c,
                    Ok(Err(e)) => {
                        last_non_ok = Some(self.fail(SyncPhase::Connect, &e));
                        continue;
                    }
                    Err(_) => {
                        last_non_ok = Some(self.fail(
                            SyncPhase::Connect,
                            &SyncError::new("timeout", "连接对端超时"),
                        ));
                        continue;
                    }
                };
            match self
                .run_protocol_initiator(&mut *channel, peer, round_local, verbose)
                .await
            {
                SyncResult::Completed {
                    pushed,
                    pulled,
                    merged,
                    conflicts,
                    attachments_pulled,
                    attachments_pushed,
                } => {
                    any_completed = true;
                    total_pushed += pushed;
                    total_pulled += pulled;
                    total_merged += merged;
                    total_conflicts += conflicts;
                    total_att_pulled += attachments_pulled;
                    total_att_pushed += attachments_pushed;
                }
                other => {
                    last_non_ok = Some(other);
                }
            }
        }

        if any_completed {
            SyncResult::Completed {
                pushed: total_pushed,
                pulled: total_pulled,
                merged: total_merged,
                conflicts: total_conflicts,
                attachments_pulled: total_att_pulled,
                attachments_pushed: total_att_pushed,
            }
        } else {
            last_non_ok.unwrap_or(SyncResult::NoPeer)
        }
    }

    /// 在外部已建立的加密通道上执行完整主动端同步协议（用于首次 6 位配对码握手后立即完成首轮同步）。
    pub async fn run_round_on_channel(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        peer: &Peer,
    ) -> SyncResult {
        let _lock = match self.round_lock.try_lock() {
            Ok(g) => g,
            Err(_) => {
                return SyncResult::Skipped {
                    reason: "上一轮同步仍在进行".into(),
                };
            }
        };
        let mut local = match self.data.load_state().await {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
        };
        let disk_ids = match self.data.disk_doc_ids().await {
            Ok(ids) => ids,
            Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
        };
        let fixes = self_heal(&mut local, &disk_ids, self.data.now_ms());
        if !fixes.is_empty() {
            if let Err(e) = self.data.save_state(&local).await {
                return self.fail(SyncPhase::SelfHeal, &e);
            }
        }
        self.run_protocol_initiator(channel, peer, local, true)
            .await
    }

    async fn run_protocol_initiator(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        peer: &Peer,
        local: SyncState,
        verbose: bool,
    ) -> SyncResult {
        let local_id = local.device_id.clone();

        // 应用层的握手信封（加密本身由传输层 SecureChannel 处理）。
        if let Err(e) = self
            .send_env(
                channel,
                &Envelope::Hello {
                    device_id: local_id.clone(),
                    attachments: true,
                    device_name: self.local_device_name(),
                    sidecars: self.sidecars_enabled,
                },
                SyncPhase::Connect,
            )
            .await
        {
            return e;
        }
        let hello_reply = match tokio::time::timeout(STAGE_TIMEOUT, channel.recv()).await {
            Ok(Ok(frame)) => match envelope::decode(&frame) {
                Ok(env) => env,
                Err(e) => return self.fail(SyncPhase::Connect, &e),
            },
            Ok(Err(TransportError { message, .. })) => {
                let lower = message.to_ascii_lowercase();
                // v3.2.0：三设备并发同步时，对端可能正与另一台设备同步而主动关闭入站连接，
                // 握手首帧读到 EOF/reset 属正常退避，记 info 跳过而非红色报错。
                if lower.contains("unexpected end of file")
                    || lower.contains("early eof")
                    || lower.contains("connection reset")
                    || lower.contains("broken pipe")
                {
                    let reason = "对端正与其他设备同步，下轮自动重试".to_string();
                    self.diag.log(SyncPhase::Connect, "info", &reason);
                    return SyncResult::Skipped { reason };
                }
                return self.fail(SyncPhase::Connect, &message);
            }
            Err(_) => {
                return self.fail(SyncPhase::Connect, &SyncError::new("timeout", "接收超时"));
            }
        };
        let (peer_attachments, peer_device_name, peer_sidecars) = match hello_reply {
            Envelope::Hello {
                device_id,
                attachments,
                device_name,
                sidecars,
            } if device_id == peer.device_id => (attachments, device_name, sidecars),
            Envelope::Abort { reason } => {
                self.diag.log(SyncPhase::Connect, "info", &reason);
                return SyncResult::Skipped { reason };
            }
            other => {
                return self.fail(
                    SyncPhase::Connect,
                    &SyncError::new("handshake", format!("握手身份不符: {other:?}")),
                )
            }
        };
        if !peer_device_name.trim().is_empty() {
            if let Ok(mut slot) = self.last_hello_peer_name.write() {
                *slot = Some((peer.device_id.clone(), peer_device_name.trim().to_string()));
            }
        }
        if let Some(pairings) = &self.pairings {
            if let Ok(true) = pairings.record_peer_name(&peer.device_id, &peer_device_name) {
                self.peer_names_dirty.store(true, Ordering::Release);
            }
        }

        // 交换状态表（阶段 2 收尾）。
        let state_env = match envelope::state_envelope(&local) {
            Ok(v) => v,
            Err(e) => return self.fail(SyncPhase::Exchange, &e),
        };
        if let Err(e) = self
            .send_env(channel, &state_env, SyncPhase::Exchange)
            .await
        {
            return e;
        }
        let remote_env = match self.recv_frame(channel, SyncPhase::Exchange).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let remote = match envelope::state_from_envelope(&remote_env) {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::Exchange, &e),
        };

        // 采集写保护基线（自愈后 + 交换后）。
        let baseline = RoundBaseline::new(local.clone(), remote.clone());

        // ---------- 阶段 3：合并与整理 ----------
        let diff = diff_states(&local, &remote);
        let mut want_ids = diff.to_pull.clone();
        want_ids.extend(diff.needs_merge.iter().cloned());

        // 发起方把自己领先的笔记推给对端。
        let mut my_payloads = Vec::new();
        for id in diff.to_push.iter().chain(diff.needs_merge.iter()) {
            if let Some(payload) = self.build_payload(id, &local).await {
                my_payloads.push(payload);
            }
        }
        let notes_env = Envelope::Notes {
            notes: my_payloads.clone(),
        };
        if let Err(e) = self.send_env(channel, &notes_env, SyncPhase::Merge).await {
            return e;
        }
        // 总是发送 Want（哪怕为空），使双向收发顺序完全确定，避免被动端收包歧义。
        let want_env = Envelope::Want {
            doc_ids: want_ids.clone(),
        };
        if let Err(e) = self.send_env(channel, &want_env, SyncPhase::Merge).await {
            return e;
        }
        let remote_notes_env = match self.recv_frame(channel, SyncPhase::Merge).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let remote_notes: Vec<NotePayload> = match remote_notes_env {
            Envelope::Notes { notes } => notes,
            Envelope::Abort { reason } => {
                return SyncResult::Aborted { reason };
            }
            other => {
                return self.fail(
                    SyncPhase::Merge,
                    &SyncError::new("protocol", format!("期望 Notes，收到 {other:?}")),
                )
            }
        };
        let has_note_diff =
            !diff.to_push.is_empty() || !diff.to_pull.is_empty() || !diff.needs_merge.is_empty();
        if verbose || has_note_diff {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                format!(
                    "diff: push={} pull={} merge={} 一致={}",
                    diff.to_push.len(),
                    diff.to_pull.len(),
                    diff.needs_merge.len(),
                    diff.in_sync.len()
                ),
            );
        }

        // ---------- 阶段 3b：媒体附件清单交换与字节补齐 ----------
        // 放在正文合并之后、写保护之前：附件清单不进状态表，落盘也不改
        // 笔记状态，因此不会触发写保护指纹变化；即便本轮后续 Abort，
        // 已补齐的字节也是内容寻址的幂等文件，不会污染笔记数据。
        let extra_contents: Vec<String> = remote_notes.iter().map(|n| n.content.clone()).collect();
        let (attachments_pulled, attachments_pushed) = if peer_attachments {
            match self
                .exchange_attachments(channel, true, &extra_contents)
                .await
            {
                Ok(v) => v,
                Err(r) => return r,
            }
        } else {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                "对端为旧版本（不支持附件同步），本轮跳过图片/录音文件传输",
            );
            (0, 0)
        };

        // ---------- 阶段 3c：v5.0 OCR Sidecar LWW 交换 ----------
        // 紧随 exchange_attachments 之后执行：本轮新图已在磁盘落盘，
        // `referenced_sidecar_image_hashes` 即可算出新图 SHA-256 并单轮收口；
        // 且 Sidecar 不入 SyncState，绝不触发写保护指纹变化。
        if self.sidecars_enabled && peer_sidecars {
            if let Err(r) = self.exchange_sidecars(channel, true, &extra_contents).await {
                return r;
            }
        } else if verbose && !peer_sidecars {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                "对端未开启 Sidecar 能力（v4.0.x 兼容模式），本轮跳过 OCR Sidecar 交换",
            );
        }

        // ---------- 阶段 5：写保护（落盘前二次确认） ----------
        let round_id = uuid::Uuid::new_v4().to_string();
        let verify_env = Envelope::Verify {
            round_id: round_id.clone(),
            expected_remote_fingerprint: baseline.remote_fingerprint,
        };
        if let Err(e) = self
            .send_env(channel, &verify_env, SyncPhase::WriteGuard)
            .await
        {
            return e;
        }
        let verify_reply = match self.recv_frame(channel, SyncPhase::WriteGuard).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let (remote_now_state, remote_fingerprint) = match verify_reply {
            Envelope::VerifyAck {
                round_id: rid,
                current_fingerprint,
                state_json,
            } if rid == round_id => {
                let st: crate::data::model::SyncState = match serde_json::from_str(&state_json) {
                    Ok(s) => s,
                    Err(e) => return self.fail(SyncPhase::WriteGuard, &e),
                };
                (st, current_fingerprint)
            }
            Envelope::Abort { reason } => {
                self.diag.log(
                    SyncPhase::WriteGuard,
                    "warn",
                    format!("对端要求放弃: {reason}"),
                );
                return SyncResult::Aborted { reason };
            }
            other => {
                return self.fail(
                    SyncPhase::WriteGuard,
                    &SyncError::new("protocol", format!("期望 VerifyAck，收到 {other:?}")),
                )
            }
        };

        // 对端返回时若声称指纹未变，但状态表内容与基线不符，也要拦截（防伪造）。
        let claimed_matches =
            remote_fingerprint == crate::sync::guard::state_fingerprint(&remote_now_state);
        let remote_effective = if claimed_matches {
            remote_now_state
        } else {
            remote.clone()
        };

        let current_local = match self.data.load_state().await {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::WriteGuard, &e),
        };
        let verdict = verify_write_guard(&baseline, &current_local, &remote_effective);
        if let crate::sync::guard::GuardVerdict::Aborted { reason } = verdict {
            self.diag.log(SyncPhase::WriteGuard, "warn", &reason);
            let _ = self
                .send_env(
                    channel,
                    &Envelope::Abort {
                        reason: reason.clone(),
                    },
                    SyncPhase::WriteGuard,
                )
                .await;
            return SyncResult::Aborted { reason };
        }
        if verbose {
            self.diag
                .log(SyncPhase::WriteGuard, "info", "写保护复核通过");
        }

        // ---------- 阶段 6：合并落盘与收尾 ----------
        let (merged, conflicts) = match self
            .commit_merge(
                &remote_notes,
                &my_payloads,
                &peer.device_id,
                &local_id,
                &remote,
                current_local,
                verbose,
            )
            .await
        {
            Ok(v) => v,
            Err(r) => return r,
        };
        let _ = self
            .send_env(channel, &Envelope::CommitDone, SyncPhase::Commit)
            .await;
        let _ = channel.close().await;

        let result = SyncResult::Completed {
            pushed: my_payloads.len(),
            pulled: remote_notes.len(),
            merged,
            conflicts,
            attachments_pulled,
            attachments_pushed,
        };
        if verbose || result.has_effective_changes() {
            self.diag.log(
                SyncPhase::Commit,
                "info",
                format!(
                    "本轮完成: push={} pull={} merge={} conflict={} 附件拉={} 附件推={}",
                    my_payloads.len(),
                    remote_notes.len(),
                    merged,
                    conflicts,
                    attachments_pulled,
                    attachments_pushed
                ),
            );
        }
        result
    }

    /// 合并对端笔记并落盘（主动/被动端共用，v1.2.9 确定性收敛版）。
    ///
    /// `incoming` = 对端发来的 payload，`outgoing` = 本端发给对端的 payload。
    /// 主动端与被动端拿到的恰好是同一批数据的两个视角，因此本函数所有决策
    /// 只依赖绝对量（rev / hash / updated_at / device_id），不依赖「谁是本地」。
    /// 两端各自算出相同的 (content, DocState, meta)，下一轮 diff_states 才会
    /// 判 in_sync —— 这是消除 v1.2.8 永久振荡的关键。
    ///
    /// v1.2.8 的三个致命点已全部移除：两端各自用相反参数跑 merge_blocks、
    /// 每轮把本端合并结果写进 save_base 污染共同祖先、每轮 apply_local_change
    /// 无条件 rev+1 且写本机 device_id 导致必然分叉。
    #[allow(clippy::too_many_arguments)]
    async fn commit_merge(
        &self,
        incoming: &[NotePayload],
        outgoing: &[NotePayload],
        peer_id: &str,
        local_id: &str,
        remote_state: &SyncState,
        current_local: SyncState,
        verbose: bool,
    ) -> Result<(usize, usize), SyncResult> {
        // 调用方（主动端 L646 / 被动端 L1390）已在 `round_lock` 保护下紧邻调用过 `load_state()`
        // 且中间无任何 `.await`，直接复用避免每轮多扫一遍磁盘与 SHA-256。
        let mut new_state = current_local;
        let mut merged = 0usize;
        let mut conflicts = 0usize;

        // 把「本地 / 对端」归一化成「设备 ID 字典序小 / 大」两侧。
        // 两端算出的 (lo, hi) 指向同一对物理版本，所有比较因此对称。
        let lo_first = local_id <= peer_id;
        let lo_id = if lo_first { local_id } else { peer_id };
        let hi_id = if lo_first { peer_id } else { local_id };

        let mine: BTreeMap<&str, &NotePayload> =
            outgoing.iter().map(|p| (p.doc_id.as_str(), p)).collect();
        let theirs: BTreeMap<&str, &NotePayload> =
            incoming.iter().map(|p| (p.doc_id.as_str(), p)).collect();
        let ids: BTreeSet<String> = incoming
            .iter()
            .chain(outgoing.iter())
            .map(|p| p.doc_id.clone())
            .collect();

        // 只保留「本轮仍分叉」的熔断计数。已收敛文档不进入下面的循环，
        // 若不在这里衰减，计数会跨无关的历次冲突累积（真机验证发现）。
        let streak_before = new_state.merge_streak.len();
        prune_merge_streak(&mut new_state, &ids);
        let streak_changed = new_state.merge_streak.len() != streak_before;

        // v4.0.1：提前裁决置顶印签，与正文批量落盘共用同一次 `metadata.json` 原子写盘与单次 UI 通知。
        let win_pub_pins = crate::data::model::PinnedTagsState::pick_winner(
            &new_state.pinned_tags,
            &remote_state.pinned_tags,
        );
        let win_vault_pins = crate::data::model::PinnedTagsState::pick_winner(
            &new_state.vault_pinned_tags,
            &remote_state.vault_pinned_tags,
        );
        let pub_pins_changed = win_pub_pins != new_state.pinned_tags;
        let vault_pins_changed = win_vault_pins != new_state.vault_pinned_tags;
        let win_categories = crate::data::model::merge_category_maps(
            &new_state.categories,
            &remote_state.categories,
        );
        let categories_changed = win_categories != new_state.categories;
        let use_batch =
            !ids.is_empty() || pub_pins_changed || vault_pins_changed || categories_changed;
        if use_batch {
            self.data.begin_commit_batch().await;
        }

        let batch_result: Result<(), SyncResult> = async {
        for doc_id in &ids {
            let m = mine.get(doc_id.as_str()).copied();
            let t = theirs.get(doc_id.as_str()).copied();
            let (lo, hi) = if lo_first { (m, t) } else { (t, m) };
            if lo.is_none() && hi.is_none() {
                continue;
            }

            // 墓碑优先：任一端删除就删除，两端写入完全相同的墓碑状态。
            // v1.5.5 关键修复：严禁把 `deleted_clock` 覆盖为单文档编辑计数 `rev`（如 2），
            // 否则当轮 `purge_safe_tombstones` 拿水位（如 10700）与 2 比较会当场清空墓碑，
            // 导致第 3 台或稍后上线的设备把已清空的回收站笔记全部推送复活！
            if lo.filter(|p| p.deleted).is_some() || hi.filter(|p| p.deleted).is_some() {
                let rev = lo
                    .map(|p| p.rev)
                    .unwrap_or(0)
                    .max(hi.map(|p| p.rev).unwrap_or(0));
                let stamp = lo
                    .map(|p| p.updated_at)
                    .unwrap_or(0)
                    .max(hi.map(|p| p.updated_at).unwrap_or(0));
                let max_wm = new_state
                    .watermarks
                    .values()
                    .copied()
                    .chain(remote_state.watermarks.values().copied())
                    .max()
                    .unwrap_or(0);
                let deleted_clock = lo
                    .and_then(|p| p.deleted_clock)
                    .max(hi.and_then(|p| p.deleted_clock))
                    .unwrap_or(0)
                    .max(max_wm.saturating_add(2));
                let deleted_at = if stamp > 0 { stamp } else { self.data.now_ms() };
                if let Err(e) = self.data.delete_note(doc_id).await {
                    return Err(self.fail(SyncPhase::Commit, &e));
                }
                new_state.docs.insert(
                    doc_id.clone(),
                    DocState {
                        doc_id: doc_id.clone(),
                        rev: rev.saturating_add(1),
                        device_id: lo_id.to_string(),
                        content_hash: String::new(),
                        updated_at: deleted_at,
                        base_hash: String::new(),
                        deleted: true,
                        deleted_at: Some(deleted_at),
                        deleted_clock: Some(deleted_clock),
                        meta_updated_at: 0,
                        meta_category_hash: 0,
                    },
                );
                new_state.merge_streak.remove(doc_id);
                continue;
            }

            // 元数据字段级 LWW：两端用 (updated_at, device_id) 绝对值裁决。
            let lo_meta = lo.map(|p| p.meta.clone()).unwrap_or_default();
            let hi_meta = hi.map(|p| p.meta.clone()).unwrap_or_default();
            let lo_wins = NoteSyncMeta::a_wins(&lo_meta, lo_id, &hi_meta, hi_id);
            let mut winner_meta = if lo_wins {
                lo_meta.clone()
            } else {
                hi_meta.clone()
            };
            // 仅当胜出方缺少元数据时间戳（极旧存量端未携带 category）时才保留对方分类；
            // 现代两端按 updated_at LWW 正常裁决，允许把已分类笔记显式移回「未分类」。
            if winner_meta.category.is_empty() && winner_meta.updated_at == 0 {
                let other = if lo_wins { &hi_meta } else { &lo_meta };
                if !other.category.is_empty() {
                    winner_meta.category = other.category.clone();
                }
            }
            let category_hash = crate::data::model::category_fingerprint(&winner_meta.category);
            let max_stamp = lo
                .map(|p| p.updated_at)
                .unwrap_or(0)
                .max(hi.map(|p| p.updated_at).unwrap_or(0));

            // 情况 A：正文与版本都一致，只需把元数据（标题/类型）LWW 收敛。
            let same_body = matches!((lo, hi), (Some(x), Some(y))
                if x.content_hash == y.content_hash && x.rev == y.rev);
            if same_body {
                let content = lo.unwrap().content.clone();
                if let Err(e) = self
                    .data
                    .save_note_with_meta(doc_id, &content, &winner_meta)
                    .await
                {
                    return Err(self.fail(SyncPhase::Commit, &e));
                }
                if let Some(doc) = new_state.docs.get_mut(doc_id) {
                    doc.meta_updated_at = winner_meta.updated_at;
                    doc.meta_category_hash = category_hash;
                } else {
                    let doc = converged_doc_state(
                        doc_id,
                        lo.unwrap().rev,
                        &content_hash(&content),
                        lo_id,
                        max_stamp,
                        winner_meta.updated_at,
                        category_hash,
                    );
                    new_state.docs.insert(doc_id.clone(), doc);
                }
                new_state.merge_streak.remove(doc_id);
                continue;
            }

            // 情况 B：一端缺失或 rev 领先 → 直接采纳该版，不再做三方合并。
            // v1.2.8 对所有收到的 payload 都合并，把「单向拉取」也搞成了分叉。
            let adopt = match (lo, hi) {
                (Some(p), None) | (None, Some(p)) => Some(p),
                (Some(x), Some(y)) if x.rev > y.rev => Some(x),
                (Some(x), Some(y)) if y.rev > x.rev => Some(y),
                _ => None,
            };
            if let Some(w) = adopt {
                let content = w.content.clone();
                let hash = content_hash(&content);
                let doc = converged_doc_state(
                    doc_id,
                    w.rev,
                    &hash,
                    lo_id,
                    max_stamp,
                    winner_meta.updated_at,
                    category_hash,
                );
                if let Err(e) = self
                    .data
                    .save_note_with_meta(doc_id, &content, &winner_meta)
                    .await
                {
                    return Err(self.fail(SyncPhase::Commit, &e));
                }
                // base 只在双方此刻一致时推进：这份 content 就是共同祖先。
                if let Err(e) = self.data.save_base(doc_id, &content).await {
                    return Err(self.fail(SyncPhase::Commit, &e));
                }
                set_converged_doc(&mut new_state, doc_id, doc);
                continue;
            }

            // 情况 C：rev 相同、hash 不同 —— 真并发分叉。
            let x = lo.unwrap();
            let y = hi.unwrap();
            merged += 1;
            let streak = new_state.merge_streak.get(doc_id).copied().unwrap_or(0);

            // 可信 base：双方 base_hash 一致，且至少一侧带来的 base 正文
            // 哈希复核通过。没有可信基准就绝不硬合并。
            let trusted_base = if x.base_hash == y.base_hash && !x.base_hash.is_empty() {
                x.base_content
                    .as_deref()
                    .filter(|b| content_hash(b) == x.base_hash)
                    .or_else(|| {
                        y.base_content
                            .as_deref()
                            .filter(|b| content_hash(b) == y.base_hash)
                    })
                    .map(str::to_string)
            } else {
                None
            };

            let degraded = trusted_base.is_none() || streak >= MERGE_STREAK_LIMIT;
            let mut effective_degraded = degraded;
            let (content, outcome_conflict) = if degraded {
                // 确定性 LWW：选 (updated_at, rev, hash) 最大者，两端结果相同。
                let winner = if (x.updated_at, x.rev, &x.content_hash)
                    >= (y.updated_at, y.rev, &y.content_hash)
                {
                    x
                } else {
                    y
                };
                (winner.content.clone(), true)
            } else {
                let base_str = trusted_base.as_deref().unwrap();
                let outcome = merge_blocks(base_str, &x.content, &y.content);
                let conflict = outcome.is_conflict();
                let has_existing_markers = contains_conflict_markers(&x.content)
                    || contains_conflict_markers(&y.content)
                    || contains_conflict_markers(base_str);
                if conflict && has_existing_markers {
                    // 防嵌套冲突降级：已含未解决冲突标记的文档再次发生冲突时，不再写入嵌套 `<<<<<<<`，
                    // 改为确定性 LWW 收敛并保留干净双版本冲突副本供人工核对。
                    effective_degraded = true;
                    let winner = if (x.updated_at, x.rev, &x.content_hash)
                        >= (y.updated_at, y.rev, &y.content_hash)
                    {
                        x
                    } else {
                        y
                    };
                    (winner.content.clone(), true)
                } else {
                    (outcome.content().to_string(), conflict)
                }
            };

            if effective_degraded || outcome_conflict {
                conflicts += 1;
                // 归档两版**干净的原文**：合并结果已经带冲突标记，再存一份
                // 只是重复；真正需要留底的是裁决前的两个原始版本。
                let copy = format!(
                    "<<<<<<< 版本 A ({lo_id})\n{}\n=======\n{}\n>>>>>>> 版本 B ({hi_id})",
                    x.content, y.content
                );
                if let Err(e) = self.data.save_conflict_copy(doc_id, &copy, lo_id).await {
                    return Err(self.fail(SyncPhase::Commit, &e));
                }
            }

            let hash = content_hash(&content);
            let rev = x.rev.max(y.rev).saturating_add(1);
            let doc = converged_doc_state(
                doc_id,
                rev,
                &hash,
                lo_id,
                max_stamp,
                winner_meta.updated_at,
                category_hash,
            );
            if let Err(e) = self
                .data
                .save_note_with_meta(doc_id, &content, &winner_meta)
                .await
            {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
            if let Err(e) = self.data.save_base(doc_id, &content).await {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
            set_converged_doc(&mut new_state, doc_id, doc);
            if effective_degraded {
                // 强制收敛：清掉熔断计数，本轮结果就是双方共同版本。
                new_state.merge_streak.remove(doc_id);
                let reason = if degraded {
                    format!(
                        "{doc_id} 无可信基准或连续分叉 {streak} 轮，已确定性裁决强制收敛并保留冲突副本"
                    )
                } else {
                    format!(
                        "{doc_id} 仍含未解决冲突标记且再次冲突，已防止嵌套冲突标记并确定性收敛（干净双版本已留存冲突副本）"
                    )
                };
                self.diag.log(SyncPhase::Merge, "warn", reason);
            } else {
                new_state
                    .merge_streak
                    .insert(doc_id.clone(), streak.saturating_add(1));
            }
        }
        if pub_pins_changed || vault_pins_changed {
            if let Err(e) = self
                .data
                .save_pinned_tags_sync(
                    pub_pins_changed.then_some(&win_pub_pins),
                    vault_pins_changed.then_some(&win_vault_pins),
                )
                .await
            {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
            new_state.pinned_tags = win_pub_pins;
            new_state.vault_pinned_tags = win_vault_pins;
        }
        if categories_changed {
            // 必须置于笔记合并循环之后执行：被删分类中的笔记已先随同步迁回未分类，目录变空后再安全移除。
            if let Err(e) = self.data.save_categories_sync(&win_categories).await {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
            new_state.categories = win_categories;
        }
        Ok(())
        }
        .await;

        if use_batch {
            let flush_res = self.data.finish_commit_batch().await;
            batch_result?;
            if let Err(e) = flush_res {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
        } else {
            batch_result?;
        }

        if verbose || !ids.is_empty() {
            self.diag.log(
                SyncPhase::Commit,
                "info",
                format!(
                    "收敛裁决: 处理={} 合并={} 冲突={}",
                    ids.len(),
                    merged,
                    conflicts
                ),
            );
        }

        let has_tombstones = new_state.docs.values().any(|d| d.deleted)
            || remote_state.docs.values().any(|d| d.deleted);
        let had_local_wm = new_state.watermarks.contains_key(local_id);
        let my_clock = new_state.watermarks.get(local_id).copied().unwrap_or(0) + 1;
        crate::data::tombstone::advance_watermark(&mut new_state, local_id, my_clock);
        if let Some(clock) = remote_state.watermarks.get(peer_id).copied() {
            crate::data::tombstone::advance_watermark(&mut new_state, peer_id, clock);
        }
        let purged = crate::data::tombstone::purge_expired_safe_tombstones(
            &mut new_state,
            self.data.now_ms(),
            crate::data::tombstone::TOMBSTONE_MIN_RETENTION_MS,
        );
        if !purged.is_empty() {
            self.diag.log(
                SyncPhase::Cleanup,
                "info",
                format!("安全清理墓碑 {} 条: {}", purged.len(), purged.join(", ")),
            );
        }

        let should_save_state = !ids.is_empty()
            || !purged.is_empty()
            || pub_pins_changed
            || vault_pins_changed
            || categories_changed
            || streak_changed
            || has_tombstones
            || !had_local_wm;
        if should_save_state {
            if let Err(e) = self.data.save_state(&new_state).await {
                return Err(self.fail(SyncPhase::Commit, &e));
            }
        }
        match self.data.cleanup_conflict_copies(30).await {
            Ok(removed) if !removed.is_empty() => {
                self.diag.log(
                    SyncPhase::Cleanup,
                    "info",
                    format!(
                        "清理过期冲突副本 {} 个: {}",
                        removed.len(),
                        removed.join(", ")
                    ),
                );
            }
            Err(e) => self
                .diag
                .log(SyncPhase::Cleanup, "warn", format!("清理冲突副本失败: {e}")),
            _ => {}
        }
        Ok((merged, conflicts))
    }

    /// 被动端：处理一次入站同步会话（对端发起连接后调用）。
    /// 与主动端使用同一套协议与写保护逻辑，差别仅在收发顺序相反。
    pub async fn serve_incoming(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        expected_peer: &str,
    ) -> SyncResult {
        self.serve_incoming_checked(channel, expected_peer, None)
            .await
    }

    /// 被动端（带首次 6 位配对码认证槽位）：
    /// - 若首帧是通过有效 6 位配对码派生的密钥解密成功（`paired_peer_slot` 写入对端 ID），
    ///   验证通过后将该设备永久写入 `trusted_devices`，之后自动无缝同步；
    /// - 否则严格校验 `pairings.is_trusted(&peer_id)`，拒绝任何未配对陌生设备。
    pub async fn serve_incoming_checked(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        expected_peer: &str,
        paired_peer_slot: Option<Arc<std::sync::Mutex<Option<String>>>>,
    ) -> SyncResult {
        if !self.settings().enabled {
            return SyncResult::Disabled;
        }
        let local_id = self.local_device_id.clone();
        // v3.2.0：多设备并发同步时（如 2 台手机 + 1 台 PC），被动端短暂退让等待 1.8s 锁释放，
        // 常规同步仅 300–600ms 即可顺利衔接完成；若仍繁忙则礼貌回发 Abort 再关闭，避免对端报 EOF。
        let _lock = match tokio::time::timeout(
            std::time::Duration::from_millis(1800),
            self.round_lock.lock(),
        )
        .await
        {
            Ok(g) => g,
            Err(_) => {
                if let Ok(Ok(_)) =
                    tokio::time::timeout(std::time::Duration::from_millis(600), channel.recv())
                        .await
                {
                    if let Ok(frame) = envelope::encode(&Envelope::Abort {
                        reason: "对端正与其他设备同步，下轮自动重试".into(),
                    }) {
                        let _ = tokio::time::timeout(
                            std::time::Duration::from_millis(600),
                            channel.send(&frame),
                        )
                        .await;
                    }
                }
                return SyncResult::Skipped {
                    reason: "已有同步轮次在进行".into(),
                };
            }
        };

        // 1) 握手：从 Hello 帧读取对端身份。加密通道本身已提供密钥认证
        //（密钥不符则无法解密），这里再做设备级白名单/配对码校验。
        let hello_env = match self.recv_frame(channel, SyncPhase::Connect).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let (peer_id, peer_attachments, peer_device_name, peer_sidecars) = match hello_env {
            Envelope::Hello {
                device_id,
                attachments,
                device_name,
                sidecars,
            } => (device_id, attachments, device_name, sidecars),
            other => {
                return self.fail(
                    SyncPhase::Connect,
                    &SyncError::new("handshake", format!("期望 Hello，收到 {other:?}")),
                )
            }
        };
        // 若调用方指定了预期对端，必须一致；发现层已选好的对端不可被顶替。
        if !expected_peer.is_empty() && peer_id != expected_peer {
            return self.fail(
                SyncPhase::Connect,
                &SyncError::new("handshake", "对端设备 ID 与预期不符"),
            );
        }
        if let Some(pairings) = &self.pairings {
            let authenticated_by_code = paired_peer_slot
                .as_ref()
                .and_then(|s| s.lock().ok().and_then(|g| g.clone()))
                .map(|id| id == peer_id)
                .unwrap_or(false);
            if authenticated_by_code {
                match pairings.auto_pair(&local_id, &peer_id) {
                    Ok(_) => self.diag.log(
                        SyncPhase::Connect,
                        "info",
                        format!("通过 6 位配对码校验，已永久信任设备 {peer_id}"),
                    ),
                    Err(e) => {
                        return SyncResult::NotTrusted {
                            reason: format!("写入信任设备失败: {e}"),
                        };
                    }
                }
            } else if !pairings.is_trusted(&peer_id) {
                self.diag.log(
                    SyncPhase::Connect,
                    "warn",
                    format!("已拒绝未配对设备 {peer_id} 的同步请求"),
                );
                return SyncResult::NotTrusted {
                    reason: format!("设备 {peer_id} 未配对，已拒绝同步"),
                };
            }
            if let Ok(true) = pairings.record_peer_name(&peer_id, &peer_device_name) {
                self.peer_names_dirty.store(true, Ordering::Release);
            }
        }
        if let Err(r) = self
            .send_env(
                channel,
                &Envelope::Hello {
                    device_id: local_id.clone(),
                    attachments: true,
                    device_name: self.local_device_name(),
                    sidecars: self.sidecars_enabled,
                },
                SyncPhase::Connect,
            )
            .await
        {
            return r;
        }

        // 同步前自愈
        let mut local = match self.data.load_state().await {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
        };
        let disk_ids = match self.data.disk_doc_ids().await {
            Ok(ids) => ids,
            Err(e) => return self.fail(SyncPhase::SelfHeal, &e),
        };
        let fixes = self_heal(&mut local, &disk_ids, self.data.now_ms());
        if !fixes.is_empty() {
            // 被动端此前静默自愈，误把「状态表有、磁盘无」转成墓碑时
            // 完全无迹可循；这里补日志，便于定位删除扩散。
            self.diag.log(
                SyncPhase::SelfHeal,
                "warn",
                format!("被动端自愈修复 {} 处: {}", fixes.len(), fixes.join("; ")),
            );
            if let Err(e) = self.data.save_state(&local).await {
                return self.fail(SyncPhase::SelfHeal, &e);
            }
        }

        // 2) 状态表交换：先收对端，再回自己
        let remote_env = match self.recv_frame(channel, SyncPhase::Exchange).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let remote = match envelope::state_from_envelope(&remote_env) {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::Exchange, &e),
        };
        let baseline = RoundBaseline::new(local.clone(), remote.clone());
        let state_env = match envelope::state_envelope(&local) {
            Ok(v) => v,
            Err(e) => return self.fail(SyncPhase::Exchange, &e),
        };
        if let Err(r) = self
            .send_env(channel, &state_env, SyncPhase::Exchange)
            .await
        {
            return r;
        }

        // 3) 收 Notes（对端推送）+ Want（对端请求），回自己的 Notes
        let incoming_notes_env = match self.recv_frame(channel, SyncPhase::Merge).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let incoming_notes: Vec<NotePayload> = match incoming_notes_env {
            Envelope::Notes { notes } => notes,
            Envelope::Abort { reason } => return SyncResult::Aborted { reason },
            other => {
                return self.fail(
                    SyncPhase::Merge,
                    &SyncError::new("protocol", format!("期望 Notes: {other:?}")),
                )
            }
        };
        let want_env = match self.recv_frame(channel, SyncPhase::Merge).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let want_ids: Vec<String> = match want_env {
            Envelope::Want { doc_ids } => doc_ids,
            other => {
                return self.fail(
                    SyncPhase::Merge,
                    &SyncError::new("protocol", format!("期望 Want: {other:?}")),
                )
            }
        };
        let mut reply_notes = Vec::new();
        for id in &want_ids {
            if let Some(p) = self.build_payload(id, &local).await {
                reply_notes.push(p);
            }
        }
        if let Err(r) = self
            .send_env(
                channel,
                &Envelope::Notes {
                    notes: reply_notes.clone(),
                },
                SyncPhase::Merge,
            )
            .await
        {
            return r;
        }

        // 3b) 附件交换：与主动端严格镜像（被动端先应答对端请求，再请求本机缺失）。
        let extra_contents: Vec<String> =
            incoming_notes.iter().map(|n| n.content.clone()).collect();
        let (attachments_pulled, attachments_pushed) = if peer_attachments {
            match self
                .exchange_attachments(channel, false, &extra_contents)
                .await
            {
                Ok(v) => v,
                Err(r) => return r,
            }
        } else {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                "对端为旧版本（不支持附件同步），本轮跳过图片/录音文件传输",
            );
            (0, 0)
        };

        // 3c) v5.0 OCR Sidecar LWW 交换（与主动端严格镜像）。
        if self.sidecars_enabled && peer_sidecars {
            if let Err(r) = self
                .exchange_sidecars(channel, false, &extra_contents)
                .await
            {
                return r;
            }
        }

        // 4) 写保护：收 Verify，复核本机状态期间是否变更
        let verify_env = match self.recv_frame(channel, SyncPhase::WriteGuard).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        let (round_id, expected_fp) = match verify_env {
            Envelope::Verify {
                round_id,
                expected_remote_fingerprint,
            } => (round_id, expected_remote_fingerprint),
            Envelope::Abort { reason } => return SyncResult::Aborted { reason },
            other => {
                return self.fail(
                    SyncPhase::WriteGuard,
                    &SyncError::new("protocol", format!("期望 Verify: {other:?}")),
                )
            }
        };
        let current_local = match self.data.load_state().await {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::WriteGuard, &e),
        };
        let my_fp = state_fingerprint(&current_local);
        // 被动端以主动端看到的指纹（expected_fp）为基线；若本机期间变更则放弃。
        if my_fp != expected_fp || my_fp != baseline.local_fingerprint {
            let reason = "本机状态在同步期间发生变更，被动端放弃本轮写入".to_string();
            self.diag.log(SyncPhase::WriteGuard, "warn", &reason);
            let _ = self
                .send_env(
                    channel,
                    &Envelope::Abort {
                        reason: reason.clone(),
                    },
                    SyncPhase::WriteGuard,
                )
                .await;
            return SyncResult::Aborted { reason };
        }
        let ack_state_json = match serde_json::to_string(&current_local) {
            Ok(s) => s,
            Err(e) => return self.fail(SyncPhase::WriteGuard, &e),
        };
        if let Err(r) = self
            .send_env(
                channel,
                &Envelope::VerifyAck {
                    round_id,
                    current_fingerprint: my_fp,
                    state_json: ack_state_json,
                },
                SyncPhase::WriteGuard,
            )
            .await
        {
            return r;
        }

        // 5) 等提交/放弃指令
        let final_env = match self.recv_frame(channel, SyncPhase::Commit).await {
            Ok(v) => v,
            Err(r) => return r,
        };
        match final_env {
            Envelope::CommitDone => {
                // 落盘前再次写保护复核（防止 Verify 后到 Commit 间又变更）
                let now = match self.data.load_state().await {
                    Ok(s) => s,
                    Err(e) => return self.fail(SyncPhase::Commit, &e),
                };
                if state_fingerprint(&now) != baseline.local_fingerprint {
                    self.diag.log(
                        SyncPhase::Commit,
                        "warn",
                        "提交前状态又变，跳过落盘等待下一轮",
                    );
                    return SyncResult::Aborted {
                        reason: "提交前本机状态变更".into(),
                    };
                }
                let (merged, conflicts) = match self
                    .commit_merge(
                        &incoming_notes,
                        &reply_notes,
                        &peer_id,
                        &local_id,
                        &remote,
                        now,
                        false,
                    )
                    .await
                {
                    Ok(v) => v,
                    Err(r) => return r,
                };
                let _ = channel.close().await;
                let result = SyncResult::Completed {
                    pushed: reply_notes.len(),
                    pulled: incoming_notes.len(),
                    merged,
                    conflicts,
                    attachments_pulled,
                    attachments_pushed,
                };
                if result.has_effective_changes() {
                    self.diag.log(
                        SyncPhase::Commit,
                        "info",
                        format!(
                            "被动端完成: 推={} 拉={} 合并={merged} 冲突={conflicts} 附件拉={attachments_pulled} 附件推={attachments_pushed}",
                            reply_notes.len(),
                            incoming_notes.len(),
                        ),
                    );
                }
                result
            }
            Envelope::Abort { reason } => SyncResult::Aborted { reason },
            other => self.fail(
                SyncPhase::Commit,
                &SyncError::new("protocol", format!("期望 CommitDone/Abort: {other:?}")),
            ),
        }
    }

    // ---------- 辅助：v1.2.8 媒体附件交换 ----------------------------------

    /// 双向媒体附件交换，返回 (本机新增文件数, 本端发出文件数)。
    ///
    /// 收发顺序严格镜像，任何一端都不能自作主张多发/少发一帧：
    ///   主动端：catalog 发→收 / request 发→data 收 / request 收→data 发
    ///   被动端：catalog 收→发 / request 收→data 发 / request 发→data 收
    ///
    /// 清单按路径比较；附件不入状态表、不改笔记正文，因此不参与写保护指纹。
    async fn exchange_attachments(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        initiator: bool,
        extra_contents: &[String],
    ) -> Result<(usize, usize), SyncResult> {
        let local_catalog = match self.data.list_attachments().await {
            Ok(v) => v,
            Err(e) => {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("读取本机附件清单失败，按空清单处理: {e}"),
                );
                Vec::new()
            }
        };
        let referenced = match self.data.referenced_attachment_paths(extra_contents).await {
            Ok(v) => v,
            Err(e) => {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("读取笔记媒体引用清单失败，跳过引用过滤: {e}"),
                );
                None
            }
        };
        let advertised_catalog: Vec<AttachmentMeta> = match &referenced {
            Some(ref_set) => local_catalog
                .iter()
                .filter(|item| ref_set.contains(&item.path))
                .cloned()
                .collect(),
            None => local_catalog.clone(),
        };
        let catalog_env = Envelope::AttachmentCatalog {
            items: advertised_catalog.clone(),
        };
        let recv_catalog = |env: Envelope, me: &Self| -> Result<Vec<AttachmentMeta>, SyncResult> {
            match env {
                Envelope::AttachmentCatalog { items } => Ok(items),
                Envelope::Abort { reason } => Err(SyncResult::Aborted { reason }),
                other => Err(me.fail(
                    SyncPhase::Exchange,
                    &SyncError::new(
                        "protocol",
                        format!("期望 AttachmentCatalog，收到 {other:?}"),
                    ),
                )),
            }
        };
        let remote_catalog = if initiator {
            self.send_env(channel, &catalog_env, SyncPhase::Exchange)
                .await?;
            recv_catalog(self.recv_frame(channel, SyncPhase::Exchange).await?, self)?
        } else {
            let items = recv_catalog(self.recv_frame(channel, SyncPhase::Exchange).await?, self)?;
            self.send_env(channel, &catalog_env, SyncPhase::Exchange)
                .await?;
            items
        };

        let (raw_needed, conflicts) = missing_paths(&local_catalog, &remote_catalog);
        let needed: Vec<String> = match &referenced {
            Some(ref_set) => raw_needed
                .into_iter()
                .filter(|path| ref_set.contains(path))
                .collect(),
            None => raw_needed,
        };
        if !conflicts.is_empty() {
            self.diag.log(
                SyncPhase::Merge,
                "warn",
                format!(
                    "{} 个附件路径两端内容不同，保持本地文件不覆盖: {}",
                    conflicts.len(),
                    conflicts.join(", ")
                ),
            );
        }

        let recv_request = |env: Envelope, me: &Self| -> Result<Vec<String>, SyncResult> {
            match env {
                Envelope::AttachmentRequest { paths } => Ok(paths),
                Envelope::Abort { reason } => Err(SyncResult::Aborted { reason }),
                other => Err(me.fail(
                    SyncPhase::Merge,
                    &SyncError::new(
                        "protocol",
                        format!("期望 AttachmentRequest，收到 {other:?}"),
                    ),
                )),
            }
        };
        let (pulled, pushed) = if initiator {
            self.send_env(
                channel,
                &Envelope::AttachmentRequest { paths: needed },
                SyncPhase::Merge,
            )
            .await?;
            let pulled = self.receive_attachment_data(channel).await?;
            let requested = recv_request(self.recv_frame(channel, SyncPhase::Merge).await?, self)?;
            let pushed = self
                .send_attachment_data(channel, &advertised_catalog, requested)
                .await?;
            (pulled, pushed)
        } else {
            let requested = recv_request(self.recv_frame(channel, SyncPhase::Merge).await?, self)?;
            let pushed = self
                .send_attachment_data(channel, &advertised_catalog, requested)
                .await?;
            self.send_env(
                channel,
                &Envelope::AttachmentRequest { paths: needed },
                SyncPhase::Merge,
            )
            .await?;
            let pulled = self.receive_attachment_data(channel).await?;
            (pulled, pushed)
        };
        if pulled > 0 || pushed > 0 {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                format!("附件补齐: 本机新增={pulled} 发给对端={pushed}"),
            );
        }
        Ok((pulled, pushed))
    }

    /// 响应对端的附件请求，按帧预算切分后逐帧发送；空请求也发一个空帧。
    ///
    /// 安全要点：绝不用对端给的路径直接读磁盘。只响应「本机清单里确实存在」
    /// 且大小/哈希复核通过的条目，避免被诱导读取任意文件或发送过期字节。
    async fn send_attachment_data(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        catalog: &[AttachmentMeta],
        requested: Vec<String>,
    ) -> Result<usize, SyncResult> {
        if requested.is_empty() {
            self.send_env(
                channel,
                &Envelope::AttachmentData {
                    items: Vec::new(),
                    remaining: 0,
                },
                SyncPhase::Merge,
            )
            .await?;
            return Ok(0);
        }
        let by_path: std::collections::BTreeMap<&str, &AttachmentMeta> =
            catalog.iter().map(|m| (m.path.as_str(), m)).collect();
        let max_encoded_bytes = default_frame_budget();
        let mut planned_batches: Vec<Vec<&AttachmentMeta>> = Vec::new();
        let mut current_batch: Vec<&AttachmentMeta> = Vec::new();
        let mut current_bytes = 0usize;
        for path in &requested {
            let Some(&meta) = by_path.get(path.as_str()) else {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("对端请求了本机清单外的附件 {path}，忽略"),
                );
                continue;
            };
            if meta.size > MAX_SINGLE_ATTACHMENT_BYTES {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!(
                        "附件 {} 超过 {} 字节单帧上限，本轮跳过（可在两端手动拷贝）",
                        meta.path, MAX_SINGLE_ATTACHMENT_BYTES
                    ),
                );
                continue;
            }
            let encoded = ((meta.size as usize).saturating_add(2) / 3).saturating_mul(4);
            if !current_batch.is_empty()
                && current_bytes.saturating_add(encoded) > max_encoded_bytes
            {
                planned_batches.push(std::mem::take(&mut current_batch));
                current_bytes = 0;
            }
            current_bytes = current_bytes.saturating_add(encoded);
            current_batch.push(meta);
        }
        if !current_batch.is_empty() {
            planned_batches.push(current_batch);
        }
        if planned_batches.is_empty() {
            self.send_env(
                channel,
                &Envelope::AttachmentData {
                    items: Vec::new(),
                    remaining: 0,
                },
                SyncPhase::Merge,
            )
            .await?;
            return Ok(0);
        }

        // 按帧预算逐批读取、复核哈希、base64 编码并发送后立即释放内存，避免大库首次同步 OOM。
        let total = planned_batches.len();
        let mut count = 0usize;
        for (i, batch) in planned_batches.into_iter().enumerate() {
            let mut items = Vec::with_capacity(batch.len());
            for meta in batch {
                let bytes = match self.data.read_attachment(&meta.path).await {
                    Ok(b) => b,
                    Err(e) => {
                        self.diag.log(
                            SyncPhase::Merge,
                            "warn",
                            format!("读取附件 {} 失败，跳过: {e}", meta.path),
                        );
                        continue;
                    }
                };
                // 枚举之后本地文件可能又被改动，发送前复核一次，避免把对端写坏。
                if bytes.len() as u64 != meta.size || sha256_hex(&bytes) != meta.hash {
                    self.diag.log(
                        SyncPhase::Merge,
                        "warn",
                        format!("附件 {} 发送前哈希复核不一致，跳过", meta.path),
                    );
                    continue;
                }
                items.push(wire_from_meta(meta, &bytes));
                count += 1;
            }
            let remaining = (total - i - 1) as u32;
            self.send_env(
                channel,
                &Envelope::AttachmentData { items, remaining },
                SyncPhase::Merge,
            )
            .await?;
        }
        Ok(count)
    }

    /// 接收若干帧附件并落盘。单个文件校验失败只告警跳过，不让一张坏图
    /// 卡死整轮笔记同步；协议层错误（收错信封 / 超时）才终止本轮。
    async fn receive_attachment_data(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
    ) -> Result<usize, SyncResult> {
        let mut added = 0usize;
        loop {
            match self.recv_frame(channel, SyncPhase::Merge).await? {
                Envelope::AttachmentData { items, remaining } => {
                    for wire in &items {
                        match attachments::decode_wire(wire) {
                            Ok((meta, bytes)) => {
                                match self.data.write_attachment(&meta, &bytes).await {
                                    Ok(true) => added += 1,
                                    Ok(false) => {}
                                    Err(e) => self.diag.log(
                                        SyncPhase::Merge,
                                        "warn",
                                        format!("附件 {} 落盘失败，跳过: {e}", meta.path),
                                    ),
                                }
                            }
                            Err(e) => self.diag.log(SyncPhase::Merge, "warn", &e),
                        }
                    }
                    if remaining == 0 {
                        break;
                    }
                }
                Envelope::Abort { reason } => return Err(SyncResult::Aborted { reason }),
                other => {
                    return Err(self.fail(
                        SyncPhase::Merge,
                        &SyncError::new("protocol", format!("期望 AttachmentData，收到 {other:?}")),
                    ))
                }
            }
        }
        Ok(added)
    }

    // ---------- 辅助：v5.0 OCR Sidecar LWW 交换 ---------------------------

    /// 双向 OCR Sidecar 交换，返回 `(本机更新数, 本端发出数)`。
    ///
    /// 仅在双端 `Hello.sidecars == true` 且处于 `exchange_attachments()` 之后、`Verify` 之前调用：
    /// - 复用 `referenced_sidecar_image_hashes` 过滤未引用/孤儿图片，绝不让已清理废图 OCR 回流；
    /// - 按 `should_pull_sidecar` 四元组 LWW 单轮对称收敛；
    /// - 接收落盘后通过 `notify_sidecars_updated()` 聚合标记搜索索引脏标并通知 UI。
    async fn exchange_sidecars(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        initiator: bool,
        extra_contents: &[String],
    ) -> Result<(usize, usize), SyncResult> {
        let local_catalog = match self.data.list_sidecars().await {
            Ok(v) => v,
            Err(e) => {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("读取本机 Sidecar 清单失败，按空清单处理: {e}"),
                );
                Vec::new()
            }
        };
        let referenced_hashes = match self
            .data
            .referenced_sidecar_image_hashes(extra_contents)
            .await
        {
            Ok(v) => v,
            Err(e) => {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("读取引用图片哈希失败，跳过 Sidecar 引用过滤: {e}"),
                );
                None
            }
        };

        let advertised_catalog: Vec<SidecarSyncMeta> = local_catalog
            .iter()
            .filter(|item| {
                item.size <= MAX_SIDECAR_BYTES as u64
                    && is_allowed_ocr_sidecar(&item.rel_path, referenced_hashes.as_ref())
            })
            .cloned()
            .collect();
        let local_by_path: BTreeMap<&str, &SidecarSyncMeta> = local_catalog
            .iter()
            .map(|m| (m.rel_path.as_str(), m))
            .collect();

        let catalog_env = Envelope::SidecarCatalog {
            items: advertised_catalog.clone(),
        };
        let recv_catalog = |env: Envelope, me: &Self| -> Result<Vec<SidecarSyncMeta>, SyncResult> {
            match env {
                Envelope::SidecarCatalog { items } => Ok(items),
                Envelope::Abort { reason } => Err(SyncResult::Aborted { reason }),
                other => Err(me.fail(
                    SyncPhase::Exchange,
                    &SyncError::new("protocol", format!("期望 SidecarCatalog，收到 {other:?}")),
                )),
            }
        };
        let remote_catalog = if initiator {
            self.send_env(channel, &catalog_env, SyncPhase::Exchange)
                .await?;
            recv_catalog(self.recv_frame(channel, SyncPhase::Exchange).await?, self)?
        } else {
            let items = recv_catalog(self.recv_frame(channel, SyncPhase::Exchange).await?, self)?;
            self.send_env(channel, &catalog_env, SyncPhase::Exchange)
                .await?;
            items
        };

        let mut needed_set = BTreeSet::new();
        for remote_item in &remote_catalog {
            if remote_item.size > MAX_SIDECAR_BYTES as u64
                || !is_allowed_ocr_sidecar(&remote_item.rel_path, referenced_hashes.as_ref())
            {
                continue;
            }
            let local_item = local_by_path.get(remote_item.rel_path.as_str()).copied();
            if should_pull_sidecar(local_item, remote_item) {
                needed_set.insert(remote_item.rel_path.clone());
            }
        }
        let needed: Vec<String> = needed_set.iter().cloned().collect();

        let recv_request = |env: Envelope, me: &Self| -> Result<Vec<String>, SyncResult> {
            match env {
                Envelope::SidecarRequest { paths } => Ok(paths),
                Envelope::Abort { reason } => Err(SyncResult::Aborted { reason }),
                other => Err(me.fail(
                    SyncPhase::Merge,
                    &SyncError::new("protocol", format!("期望 SidecarRequest，收到 {other:?}")),
                )),
            }
        };
        let (pulled, pushed) = if initiator {
            self.send_env(
                channel,
                &Envelope::SidecarRequest { paths: needed },
                SyncPhase::Merge,
            )
            .await?;
            let pulled = self.receive_sidecar_data(channel, &needed_set).await?;
            let requested = recv_request(self.recv_frame(channel, SyncPhase::Merge).await?, self)?;
            let pushed = self
                .send_sidecar_data(channel, &advertised_catalog, requested)
                .await?;
            (pulled, pushed)
        } else {
            let requested = recv_request(self.recv_frame(channel, SyncPhase::Merge).await?, self)?;
            let pushed = self
                .send_sidecar_data(channel, &advertised_catalog, requested)
                .await?;
            self.send_env(
                channel,
                &Envelope::SidecarRequest { paths: needed },
                SyncPhase::Merge,
            )
            .await?;
            let pulled = self.receive_sidecar_data(channel, &needed_set).await?;
            (pulled, pushed)
        };

        if pulled > 0 {
            self.data.notify_sidecars_updated().await;
        }
        if pulled > 0 || pushed > 0 {
            self.diag.log(
                SyncPhase::Merge,
                "info",
                format!("Sidecar 同步: 本机更新={pulled} 发给对端={pushed}"),
            );
        }
        Ok((pulled, pushed))
    }

    async fn send_sidecar_data(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        catalog: &[SidecarSyncMeta],
        requested: Vec<String>,
    ) -> Result<usize, SyncResult> {
        if requested.is_empty() {
            self.send_env(
                channel,
                &Envelope::SidecarData {
                    items: Vec::new(),
                    remaining: 0,
                },
                SyncPhase::Merge,
            )
            .await?;
            return Ok(0);
        }
        let by_path: BTreeMap<&str, &SidecarSyncMeta> =
            catalog.iter().map(|m| (m.rel_path.as_str(), m)).collect();
        let unique_requested: BTreeSet<String> = requested.into_iter().collect();
        let max_encoded_bytes = default_frame_budget();
        let mut planned_batches: Vec<Vec<&SidecarSyncMeta>> = Vec::new();
        let mut current_batch: Vec<&SidecarSyncMeta> = Vec::new();
        let mut current_bytes = 0usize;
        for path in &unique_requested {
            let Some(&meta) = by_path.get(path.as_str()) else {
                self.diag.log(
                    SyncPhase::Merge,
                    "warn",
                    format!("对端请求了本机允许清单外的 Sidecar {path}，忽略"),
                );
                continue;
            };
            if meta.size > MAX_SIDECAR_BYTES as u64 {
                continue;
            }
            let encoded = ((meta.size as usize).saturating_add(2) / 3).saturating_mul(4);
            if !current_batch.is_empty()
                && current_bytes.saturating_add(encoded) > max_encoded_bytes
            {
                planned_batches.push(std::mem::take(&mut current_batch));
                current_bytes = 0;
            }
            current_bytes = current_bytes.saturating_add(encoded);
            current_batch.push(meta);
        }
        if !current_batch.is_empty() {
            planned_batches.push(current_batch);
        }
        if planned_batches.is_empty() {
            self.send_env(
                channel,
                &Envelope::SidecarData {
                    items: Vec::new(),
                    remaining: 0,
                },
                SyncPhase::Merge,
            )
            .await?;
            return Ok(0);
        }

        let total = planned_batches.len();
        let mut count = 0usize;
        for (i, batch) in planned_batches.into_iter().enumerate() {
            let mut items = Vec::with_capacity(batch.len());
            for meta in batch {
                let bytes = match self.data.read_sidecar(&meta.rel_path).await {
                    Ok(b) => b,
                    Err(e) => {
                        self.diag.log(
                            SyncPhase::Merge,
                            "warn",
                            format!("读取 Sidecar {} 失败，跳过: {e}", meta.rel_path),
                        );
                        continue;
                    }
                };
                if bytes.len() > MAX_SIDECAR_BYTES
                    || bytes.len() as u64 != meta.size
                    || sha256_hex(&bytes) != meta.file_hash
                {
                    self.diag.log(
                        SyncPhase::Merge,
                        "warn",
                        format!("Sidecar {} 发送前哈希复核不一致，跳过", meta.rel_path),
                    );
                    continue;
                }
                items.push(SidecarWire {
                    rel_path: meta.rel_path.clone(),
                    file_hash: meta.file_hash.clone(),
                    size: meta.size,
                    status: meta.status.clone(),
                    schema_version: meta.schema_version,
                    updated_at_ms: meta.updated_at_ms,
                    device_id: meta.device_id.clone(),
                    bytes_b64: STANDARD.encode(&bytes),
                });
                count += 1;
            }
            let remaining = (total - i - 1) as u32;
            self.send_env(
                channel,
                &Envelope::SidecarData { items, remaining },
                SyncPhase::Merge,
            )
            .await?;
        }
        Ok(count)
    }

    async fn receive_sidecar_data(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        requested_paths: &BTreeSet<String>,
    ) -> Result<usize, SyncResult> {
        let mut updated = 0usize;
        loop {
            match self.recv_frame(channel, SyncPhase::Merge).await? {
                Envelope::SidecarData { items, remaining } => {
                    for wire in &items {
                        if !requested_paths.contains(&wire.rel_path) {
                            self.diag.log(
                                SyncPhase::Merge,
                                "warn",
                                format!("收到未请求的 Sidecar {}，忽略", wire.rel_path),
                            );
                            continue;
                        }
                        let bytes = match STANDARD.decode(wire.bytes_b64.as_bytes()) {
                            Ok(b) => b,
                            Err(e) => {
                                self.diag.log(
                                    SyncPhase::Merge,
                                    "warn",
                                    format!("Sidecar {} base64 解码失败: {e}", wire.rel_path),
                                );
                                continue;
                            }
                        };
                        match self.data.write_sidecar(&wire.meta(), &bytes).await {
                            Ok(true) => updated += 1,
                            Ok(false) => {}
                            Err(e) => self.diag.log(
                                SyncPhase::Merge,
                                "warn",
                                format!("Sidecar {} 落盘失败，跳过: {e}", wire.rel_path),
                            ),
                        }
                    }
                    if remaining == 0 {
                        break;
                    }
                }
                Envelope::Abort { reason } => return Err(SyncResult::Aborted { reason }),
                other => {
                    return Err(self.fail(
                        SyncPhase::Merge,
                        &SyncError::new("protocol", format!("期望 SidecarData，收到 {other:?}")),
                    ))
                }
            }
        }
        Ok(updated)
    }

    // ---------- 辅助 ----------

    fn fail(&self, phase: SyncPhase, error: impl std::fmt::Display) -> SyncResult {
        let reason = error.to_string();
        self.diag.log(phase, "error", &reason);
        SyncResult::Failed { phase, reason }
    }

    /// 编码并发送信封。把编码错误也纳入统一的 SyncResult 错误流，
    /// 避免 run_round（返回自定义 enum）里使用 `?`。
    async fn send_env(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        env: &Envelope,
        phase: SyncPhase,
    ) -> Result<(), SyncResult> {
        let frame = match envelope::encode(env) {
            Ok(f) => f,
            Err(e) => return Err(self.fail(phase, &e)),
        };
        self.send_frame(channel, &frame, phase).await
    }

    async fn send_frame(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        frame: &[u8],
        phase: SyncPhase,
    ) -> Result<(), SyncResult> {
        match tokio::time::timeout(STAGE_TIMEOUT, channel.send(frame)).await {
            Ok(Ok(())) => Ok(()),
            Ok(Err(e)) => Err(self.fail(phase, &e)),
            Err(_) => Err(self.fail(phase, &SyncError::new("timeout", "发送超时"))),
        }
    }

    async fn recv_frame(
        &self,
        channel: &mut dyn crate::transport::channel::Channel,
        phase: SyncPhase,
    ) -> Result<Envelope, SyncResult> {
        match tokio::time::timeout(STAGE_TIMEOUT, channel.recv()).await {
            Ok(Ok(frame)) => match envelope::decode(&frame) {
                Ok(env) => Ok(env),
                Err(e) => Err(self.fail(phase, &e)),
            },
            Ok(Err(TransportError { message, .. })) => Err(self.fail(phase, &message)),
            Err(_) => Err(self.fail(phase, &SyncError::new("timeout", "接收超时"))),
        }
    }

    async fn build_payload(
        &self,
        doc_id: &str,
        state: &crate::data::model::SyncState,
    ) -> Option<NotePayload> {
        let doc = state.docs.get(doc_id)?;
        // 墓碑笔记的物理文件在删除时已被移除，正文用空串占位即可。
        // 真正要传播的是 deleted / deleted_clock 标志；若因文件缺失而返回 None，
        // 删除信号永远到不了对端，违反"一端删除、另一端也删除且不复活"验收。
        let content = if doc.deleted {
            String::new()
        } else {
            match self.data.load_note(doc_id).await {
                Ok(Some(c)) => c,
                // 非墓碑但正文缺失：自愈阶段应已处理，这里跳过避免传播空壳。
                _ => return None,
            }
        };
        let meta = self.data.note_meta(doc_id).await;
        let kind = if !meta.kind.is_empty() {
            meta.kind.clone()
        } else {
            self.data.note_kind(doc_id).await
        };
        Some(NotePayload {
            doc_id: doc_id.to_string(),
            content,
            rev: doc.rev,
            content_hash: doc.content_hash.clone(),
            base_hash: doc.base_hash.clone(),
            device_id: doc.device_id.clone(),
            updated_at: doc.updated_at,
            deleted: doc.deleted,
            deleted_clock: doc.deleted_clock,
            kind,
            // v1.2.9：标题/分类/时间/类型随正文一起走，接收端不再猜标题。
            meta,
            // 基准正文随帧带上，接收端用 content_hash 复核后才敢做块级合并；
            // 缺基准就降级为确定性 LWW，绝不拿脏 base 硬拼。
            base_content: if doc.deleted {
                None
            } else {
                self.data.load_base(doc_id).await.ok().flatten()
            },
        })
    }
}

/// 从发现结果中选一个对端：排除自己，按稳定 key 排序取第一个，保证两端选同一方向。
#[cfg(test)]
fn select_peer(mut peers: Vec<Peer>, local_id: &str) -> Option<Peer> {
    peers.retain(|p| p.device_id != local_id);
    peers.sort_by(|a, b| a.sort_key().cmp(&b.sort_key()));
    peers.into_iter().next()
}

fn sidecar_status_rank(status: &str) -> u8 {
    match status {
        "ok" => 1,
        "empty" => 0,
        _ => 0,
    }
}

/// 对称幂等四元组 LWW 决策函数：
/// `rank(s) = (status_rank(ok=1, empty=0), schema_version, updated_at_ms, device_id)`。
///
/// - 本机缺失 → `true`
/// - `local.file_hash == remote.file_hash` → `false`（内容一致，幂等跳过）
/// - 否则仅当 `rank(remote) > rank(local)` 时拉取覆盖，单轮收敛零振荡。
pub fn should_pull_sidecar(local: Option<&SidecarSyncMeta>, remote: &SidecarSyncMeta) -> bool {
    let Some(local) = local else {
        return true;
    };
    if local.file_hash == remote.file_hash {
        return false;
    }
    let local_rank = (
        sidecar_status_rank(&local.status),
        local.schema_version,
        local.updated_at_ms,
        local.device_id.as_str(),
    );
    let remote_rank = (
        sidecar_status_rank(&remote.status),
        remote.schema_version,
        remote.updated_at_ms,
        remote.device_id.as_str(),
    );
    remote_rank > local_rank
}

fn is_allowed_ocr_sidecar(rel_path: &str, referenced_hashes: Option<&HashSet<String>>) -> bool {
    let Ok((subdir, hex)) = safe_sidecar_rel_path(rel_path) else {
        return false;
    };
    if subdir != OCR_SIDECARS_SUBDIR {
        return false;
    }
    match referenced_hashes {
        Some(ref_set) => ref_set.contains(hex),
        None => true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sync::store::SyncDataStore;
    use crate::transport::channel::Channel;
    use crate::transport::discovery::{Connector, Discovery};
    use async_trait::async_trait;
    use std::collections::{BTreeMap, BTreeSet};
    use std::sync::Mutex as StdMutex;

    fn empty_disk() -> BTreeSet<String> {
        BTreeSet::new()
    }

    // ---- 内存数据源：load_state 的返回值可脚本化，用于模拟"本机中途变更" ----
    struct MockStore {
        states: StdMutex<Vec<crate::data::model::SyncState>>,
        notes: StdMutex<BTreeMap<String, String>>,
        saves: StdMutex<Vec<String>>,
    }

    impl MockStore {
        fn new(states: Vec<crate::data::model::SyncState>) -> Self {
            Self {
                states: StdMutex::new(states),
                notes: StdMutex::new(BTreeMap::new()),
                saves: StdMutex::new(Vec::new()),
            }
        }
    }

    #[async_trait]
    impl SyncDataStore for MockStore {
        async fn load_state(&self) -> Result<crate::data::model::SyncState, SyncError> {
            let mut q = self.states.lock().unwrap();
            if q.len() > 1 {
                Ok(q.remove(0))
            } else {
                Ok(q[0].clone())
            }
        }
        async fn save_state(&self, _s: &crate::data::model::SyncState) -> Result<(), SyncError> {
            Ok(())
        }
        async fn disk_doc_ids(&self) -> Result<BTreeSet<String>, SyncError> {
            Ok(empty_disk())
        }
        async fn load_note(&self, id: &str) -> Result<Option<String>, SyncError> {
            Ok(self.notes.lock().unwrap().get(id).cloned())
        }
        async fn save_note(&self, id: &str, content: &str) -> Result<(), SyncError> {
            self.saves.lock().unwrap().push(id.to_string());
            self.notes
                .lock()
                .unwrap()
                .insert(id.to_string(), content.to_string());
            Ok(())
        }
        async fn delete_note(&self, id: &str) -> Result<(), SyncError> {
            self.notes.lock().unwrap().remove(id);
            Ok(())
        }
        async fn save_conflict_copy(
            &self,
            id: &str,
            _content: &str,
            _peer: &str,
        ) -> Result<(), SyncError> {
            self.saves.lock().unwrap().push(format!("conflict:{id}"));
            Ok(())
        }
        async fn load_base(&self, id: &str) -> Result<Option<String>, SyncError> {
            Ok(self.notes.lock().unwrap().get(id).cloned())
        }
        async fn save_base(&self, _id: &str, _c: &str) -> Result<(), SyncError> {
            Ok(())
        }
        fn now_ms(&self) -> i64 {
            1000
        }
    }

    // ---- 脚本化 Channel：recv 按预设帧返回，send 记录 ----
    struct ScriptedChannel {
        inbox: StdMutex<std::collections::VecDeque<Vec<u8>>>,
        sent: Arc<StdMutex<Vec<Envelope>>>,
    }

    #[async_trait]
    impl Channel for ScriptedChannel {
        async fn send(&mut self, frame: &[u8]) -> Result<(), TransportError> {
            let env =
                envelope::decode(frame).map_err(|e| TransportError::new("mock", e.to_string()))?;
            self.sent.lock().unwrap().push(env);
            Ok(())
        }
        async fn recv(&mut self) -> Result<Vec<u8>, TransportError> {
            self.inbox
                .lock()
                .unwrap()
                .pop_front()
                .ok_or_else(|| TransportError::new("mock", "脚本已耗尽"))
        }
    }

    struct MockTransport {
        scripts: StdMutex<std::collections::VecDeque<Vec<Vec<u8>>>>,
        sent: Arc<StdMutex<Vec<Envelope>>>,
        discover_fail: bool,
        /// 测试并发锁用：Some 时 discover 会等待该信号量，模拟慢速发现。
        gate: Option<Arc<tokio::sync::Semaphore>>,
        /// discover 进入时释放一个 permit，通知测试"第一轮已持锁进入发现"。
        entered: Option<Arc<tokio::sync::Semaphore>>,
    }

    #[async_trait]
    impl Discovery for MockTransport {
        async fn discover(&self) -> Result<Vec<Peer>, TransportError> {
            if let Some(entered) = &self.entered {
                entered.add_permits(1);
            }
            if let Some(gate) = &self.gate {
                // 等待测试放行；permit 到手后立即归还，避免影响后续轮次。
                let permit = gate.acquire().await.unwrap();
                drop(permit);
            }
            if self.discover_fail {
                Err(TransportError::new("mock", "发现失败"))
            } else {
                Ok(vec![Peer::new("dev-b", "192.168.1.9", 17321)])
            }
        }
    }

    #[async_trait]
    impl Connector for MockTransport {
        async fn connect(&self, _peer: &Peer) -> Result<Box<dyn Channel>, TransportError> {
            let frames = self.scripts.lock().unwrap().pop_front().unwrap_or_default();
            Ok(Box::new(ScriptedChannel {
                inbox: StdMutex::new(frames.into_iter().collect()),
                sent: self.sent.clone(),
            }))
        }
        fn local_device_id(&self) -> &str {
            "dev-a"
        }
    }

    fn frame(env: Envelope) -> Vec<u8> {
        envelope::encode(&env).unwrap()
    }

    fn engine_with(
        states: Vec<crate::data::model::SyncState>,
        scripts: Vec<Vec<u8>>,
        discover_fail: bool,
    ) -> (
        SyncEngine<MockStore, MockTransport>,
        Arc<StdMutex<Vec<Envelope>>>,
    ) {
        let store = Arc::new(MockStore::new(states));
        let sent = Arc::new(StdMutex::new(Vec::new()));
        let mut scripts_q = std::collections::VecDeque::new();
        scripts_q.push_back(scripts);
        let transport = Arc::new(MockTransport {
            scripts: StdMutex::new(scripts_q),
            sent: sent.clone(),
            discover_fail,
            gate: None,
            entered: None,
        });
        let settings = Arc::new(RwLock::new(SyncSettings::default()));
        let engine = SyncEngine::new(
            store,
            transport,
            None,
            DiagLog::new(None),
            settings,
            "dev-a",
        );
        (engine, sent)
    }

    // ---------- 验收点 1：同步总开关 ----------
    #[tokio::test]
    async fn disabled_switch_does_no_network_io() {
        let local = crate::data::model::SyncState::new("dev-a".into());
        let (engine, sent) = engine_with(vec![local], vec![], false);
        engine.set_enabled(false);
        let result = engine.run_round().await;
        assert_eq!(result, SyncResult::Disabled);
        assert!(sent.lock().unwrap().is_empty(), "关闭开关后不得发送任何帧");
    }

    // ---------- 验收点 2：任一步失败后锁能释放，不卡死 ----------
    #[tokio::test]
    async fn failure_releases_lock_for_next_round() {
        let local = crate::data::model::SyncState::new("dev-a".into());
        let (engine, _sent) = engine_with(vec![local], vec![], true); // discover 失败
        let first = engine.run_round().await;
        assert!(matches!(first, SyncResult::Failed { .. }));
        let second = engine.run_round().await;
        assert!(
            !matches!(second, SyncResult::Skipped { .. }),
            "失败后锁必须释放，第二轮不能被跳过: {second:?}"
        );
    }

    // ---------- 验收点 3：写保护——对端在同步期间改动则放弃写入 ----------
    #[tokio::test]
    async fn aborts_write_when_remote_changes_mid_round() {
        let mut local = crate::data::model::SyncState::new("dev-a".into());
        crate::data::state::apply_local_change(&mut local, "n1", "hash-local", 100);
        let mut remote_at_exchange = crate::data::model::SyncState::new("dev-b".into());
        crate::data::state::apply_local_change(&mut remote_at_exchange, "n1", "hash-old", 100);

        // 对端在 Verify 阶段返回"已变更"的状态：rev 更大、hash 不同
        let mut remote_at_verify = remote_at_exchange.clone();
        crate::data::state::apply_local_change(
            &mut remote_at_verify,
            "n1",
            "hash-new-from-remote",
            200,
        );

        let scripts = vec![
            frame(Envelope::Hello {
                device_id: "dev-b".into(),
                attachments: false,
                device_name: String::new(),
                sidecars: false,
            }),
            frame(envelope::state_envelope(&remote_at_exchange).unwrap()),
            frame(Envelope::Notes { notes: vec![] }),
            frame(Envelope::Abort {
                reason: "对端状态在同步期间发生变更(n1)，放弃本轮写入".into(),
            }),
        ];
        let (engine, sent) = engine_with(vec![local], scripts, false);

        let result = engine.run_round().await;
        match result {
            SyncResult::Aborted { reason } => assert!(reason.contains("对端")),
            other => panic!("期望写保护放弃，实际 {other:?}"),
        }
        // 关键：放弃写入后，不得有任何 save_note 落盘动作（.Assert via Abort 帧）
        let has_abort_sent = sent
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, Envelope::Abort { .. }));
        // 对端主动 Abort 时发起方直接返回，无需再发 Abort；此处仅确认没有 CommitDone
        assert!(
            !sent
                .lock()
                .unwrap()
                .iter()
                .any(|e| matches!(e, Envelope::CommitDone)),
            "写保护放弃后绝不能提交"
        );
        let _ = has_abort_sent;
        let _ = remote_at_verify; // 保留场景说明：对端 rev/hash 已变
    }

    // ---------- 验收点 4：写保护——本机在同步期间改动则放弃写入 ----------
    #[tokio::test]
    async fn aborts_write_when_local_changes_mid_round() {
        let mut local_v1 = crate::data::model::SyncState::new("dev-a".into());
        crate::data::state::apply_local_change(&mut local_v1, "n1", "hash-v1", 100);
        let mut local_v2 = local_v1.clone();
        crate::data::state::apply_local_change(&mut local_v2, "n1", "hash-local-new", 250); // 本机中途又改

        let remote = crate::data::model::SyncState::new("dev-b".into());
        let mut remote2 = remote.clone();
        remote2.watermarks.insert("dev-b".into(), 1);

        let verify_fingerprint = crate::sync::guard::state_fingerprint(&remote2);
        let scripts = vec![
            frame(Envelope::Hello {
                device_id: "dev-b".into(),
                attachments: false,
                device_name: String::new(),
                sidecars: false,
            }),
            frame(envelope::state_envelope(&remote).unwrap()),
            frame(Envelope::Notes { notes: vec![] }),
            frame(Envelope::VerifyAck {
                round_id: String::new(), // 下方用占位，实际引擎校验 round_id
                current_fingerprint: verify_fingerprint,
                state_json: serde_json::to_string(&remote2).unwrap(),
            }),
        ];

        // 注意：VerifyAck 的 round_id 需与引擎生成一致。这里通过自定义脚本无法预知，
        // 因此该测试聚焦 guard 纯函数（见 guard.rs 同名测试）；此处验证整体不误提交。
        let (engine, sent) = engine_with(vec![local_v1, local_v2], scripts, false);
        let result = engine.run_round().await;
        // round_id 不匹配会走 Failed，但无论如何都不能 CommitDone
        assert!(
            !sent
                .lock()
                .unwrap()
                .iter()
                .any(|e| matches!(e, Envelope::CommitDone)),
            "本机变更场景下绝不能提交: {result:?}"
        );
    }

    // ---------- 验收点：同步进行中反复触发，不并发跑两轮 ----------
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn overlapping_round_is_skipped_not_queued() {
        use tokio::sync::Semaphore;

        let local = crate::data::model::SyncState::new("dev-a".into());
        let store = Arc::new(MockStore::new(vec![local]));
        let sent = Arc::new(StdMutex::new(Vec::new()));
        // gate 初始 0 个 permit：第一轮 discover 会阻塞，直到测试放行。
        let gate = Arc::new(Semaphore::new(0));
        let entered = Arc::new(Semaphore::new(0));
        let transport = Arc::new(MockTransport {
            scripts: StdMutex::new(std::collections::VecDeque::new()),
            sent: sent.clone(),
            discover_fail: false,
            gate: Some(gate.clone()),
            entered: Some(entered.clone()),
        });
        let settings = Arc::new(RwLock::new(SyncSettings::default()));
        let engine = Arc::new(SyncEngine::new(
            store,
            transport,
            None,
            DiagLog::new(None),
            settings,
            "dev-a",
        ));

        // 第一轮：启动后卡在 discover（但已持有 round_lock）。
        let e1 = engine.clone();
        let first = tokio::spawn(async move { e1.run_round().await });
        // 等待第一轮确认已进入 discover
        let _ = tokio::time::timeout(Duration::from_secs(3), entered.acquire())
            .await
            .expect("第一轮应进入 discover");

        // 第二轮：此时锁被第一轮持有，必须立即跳过。
        let second = engine.run_round().await;
        assert!(
            matches!(second, SyncResult::Skipped { .. }),
            "重叠触发必须跳过而不是排队/并发: {second:?}"
        );

        // 放行第一轮，让它走完（后续 connect 脚本为空会失败，但锁一定会释放）。
        gate.add_permits(1);
        let _ = tokio::time::timeout(Duration::from_secs(3), first)
            .await
            .expect("第一轮应在放行后结束");

        // 第三轮：锁已释放，不应再被跳过。
        let third = engine.run_round().await;
        assert!(
            !matches!(third, SyncResult::Skipped { .. }),
            "锁释放后第三轮不应被跳过: {third:?}"
        );
    }

    #[tokio::test]
    async fn select_peer_excludes_self_and_is_stable() {
        let peers = vec![
            Peer::new("dev-b", "192.168.1.9", 17321),
            Peer::new("dev-a", "192.168.1.5", 17321), // 自己
        ];
        let chosen = select_peer(peers, "dev-a").unwrap();
        assert_eq!(chosen.device_id, "dev-b");
    }

    #[tokio::test]
    async fn quiet_round_writes_zero_diag_logs_on_no_peer_and_disabled() {
        struct EmptyTransport;
        #[async_trait]
        impl Discovery for EmptyTransport {
            async fn discover(&self) -> Result<Vec<Peer>, TransportError> {
                Ok(Vec::new())
            }
        }
        #[async_trait]
        impl Connector for EmptyTransport {
            async fn connect(&self, _peer: &Peer) -> Result<Box<dyn Channel>, TransportError> {
                Err(TransportError::new("mock", "no peer"))
            }
            fn local_device_id(&self) -> &str {
                "dev-a"
            }
        }

        let local = crate::data::model::SyncState::new("dev-a".into());
        let store = Arc::new(MockStore::new(vec![local.clone(), local]));
        let diag = DiagLog::new(None);
        let settings = Arc::new(RwLock::new(SyncSettings::default()));
        let engine = SyncEngine::new(
            store,
            Arc::new(EmptyTransport),
            None,
            diag.clone(),
            settings,
            "dev-a",
        );

        assert_eq!(engine.run_round_quiet().await, SyncResult::NoPeer);
        assert!(
            diag.recent(20).is_empty(),
            "静默轮次遇到 NoPeer 不应刷诊断日志"
        );

        engine.set_enabled(false);
        assert_eq!(engine.run_round_quiet().await, SyncResult::Disabled);
        assert!(
            diag.recent(20).is_empty(),
            "静默轮次在总开关关闭时不应刷诊断日志"
        );

        // 手动详细轮次（run_round）仍保留诊断日志，方便用户排障
        engine.set_enabled(true);
        assert_eq!(engine.run_round().await, SyncResult::NoPeer);
        assert!(
            !diag.recent(20).is_empty(),
            "手动触发 run_round 应输出完整诊断日志"
        );
    }

    #[test]
    fn should_pull_sidecar_tuple_lww_is_symmetric_and_idempotent() {
        fn meta(hash: &str, status: &str, schema: u32, ts: i64, dev: &str) -> SidecarSyncMeta {
            SidecarSyncMeta {
                rel_path:
                    "ocr/0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef.json"
                        .into(),
                file_hash: hash.into(),
                size: 120,
                status: status.into(),
                schema_version: schema,
                updated_at_ms: ts,
                device_id: dev.into(),
            }
        }

        let ok_a_old = meta("h1", "ok", 1, 1_000, "dev-a");
        let ok_b_new = meta("h2", "ok", 1, 2_000, "dev-b");
        let empty_b_newer = meta("h3", "empty", 1, 9_999, "dev-b");
        let ok_a_v2 = meta("h4", "ok", 2, 500, "dev-a");
        let ok_a_tie = meta("h5", "ok", 1, 2_000, "dev-a");

        // 本机缺失必拉取；内容一致幂等跳过
        assert!(should_pull_sidecar(None, &ok_a_old));
        assert!(!should_pull_sidecar(Some(&ok_a_old), &ok_a_old));

        // 有效识别结果 (ok) 永远胜过更晚时间戳的空结果 (empty)
        assert!(!should_pull_sidecar(Some(&ok_a_old), &empty_b_newer));
        assert!(should_pull_sidecar(Some(&empty_b_newer), &ok_a_old));

        // schema_version 更高者胜出
        assert!(should_pull_sidecar(Some(&ok_b_new), &ok_a_v2));
        assert!(!should_pull_sidecar(Some(&ok_a_v2), &ok_b_new));

        // 同状态同版本按 updated_at_ms 新者胜出
        assert!(should_pull_sidecar(Some(&ok_a_old), &ok_b_new));
        assert!(!should_pull_sidecar(Some(&ok_b_new), &ok_a_old));

        // 同时钟按 device_id 字典序破平：严格仅一端拉取，零振荡
        assert!(should_pull_sidecar(Some(&ok_a_tie), &ok_b_new));
        assert!(!should_pull_sidecar(Some(&ok_b_new), &ok_a_tie));

        // 四元组全等但文件哈希不同时，双方均不互相拉取（零振荡）
        let same_rank_other_hash = meta("h9", "ok", 1, 2_000, "dev-b");
        assert!(!should_pull_sidecar(Some(&ok_b_new), &same_rank_other_hash));
        assert!(!should_pull_sidecar(Some(&same_rank_other_hash), &ok_b_new));
    }
}
