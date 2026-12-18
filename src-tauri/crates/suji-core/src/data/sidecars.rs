//! 多模态可同步 Sidecar 存储（v5.0+）：`data_dir/attachments/ocr/<sha256>.json` 等。
//!
//! 设计约束：
//! - 按图片/媒体字节内容 SHA-256（64 位小写十六进制）寻址，避免同一张图在多篇笔记重复识别；
//! - 图片经过涂鸦标注或裁剪后哈希变化，自动失效重识；
//! - 严格独立于 `AttachmentStore::safe_media_path()`，绝不让 JSON 混入旧版媒体同步通道；
//! - 单文件上限 512 KB，写盘采用缓冲原子临时文件 + `fs::rename`。

use std::{
    collections::HashSet,
    fs,
    path::{Path, PathBuf},
};

use serde::{Deserialize, Serialize};

use crate::data::{attachments::ATTACHMENTS_DIR, error::DataError, hash::sha256_file_cached};

pub const OCR_SIDECARS_SUBDIR: &str = "ocr";
pub const TRANSCRIPTS_SIDECARS_SUBDIR: &str = "transcripts";
pub const MAX_SIDECAR_BYTES: usize = 512 * 1024;
pub const OCR_SIDECAR_SCHEMA_VERSION: u32 = 1;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OcrLineBox {
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bbox: Option<[f32; 4]>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OcrSidecarV1 {
    pub schema_version: u32,
    pub kind: String,
    pub media_sha256: String,
    pub status: String,
    pub engine: String,
    #[serde(default)]
    pub language: String,
    pub updated_at_ms: i64,
    #[serde(default)]
    pub device_id: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub lines: Vec<OcrLineBox>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SidecarSyncMeta {
    pub rel_path: String,
    pub file_hash: String,
    pub size: u64,
    pub status: String,
    pub schema_version: u32,
    pub updated_at_ms: i64,
    pub device_id: String,
}

/// 校验是否为合法的 64 位小写十六进制 SHA-256 字符串。
pub fn is_valid_sha256_hex(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// 校验 Sidecar 相对路径，仅允许 `ocr/<64-hex>.json` 或 `transcripts/<64-hex>.json`。
/// 返回 `(subdir, sha256_hex)`。
pub fn safe_sidecar_rel_path(rel: &str) -> Result<(&str, &str), DataError> {
    let reject = |reason: &str| {
        DataError::new(
            "invalidSidecarPath",
            format!("非法的 Sidecar 路径 {rel:?}: {reason}"),
        )
    };
    if rel.is_empty()
        || rel.len() > 96
        || rel.contains("..")
        || rel.contains('\\')
        || rel.contains('\0')
        || rel.starts_with('/')
    {
        return Err(reject("路径格式不合法"));
    }
    let Some((subdir, file_name)) = rel.split_once('/') else {
        return Err(reject("缺少子目录层级"));
    };
    if file_name.contains('/') {
        return Err(reject("不允许额外子目录"));
    }
    if subdir != OCR_SIDECARS_SUBDIR && subdir != TRANSCRIPTS_SIDECARS_SUBDIR {
        return Err(reject("仅支持 ocr/ 或 transcripts/ 子目录"));
    }
    if file_name.starts_with('.') || file_name.ends_with(".tmp") {
        return Err(reject("拒绝隐藏或临时文件"));
    }
    let Some(hex) = file_name.strip_suffix(".json") else {
        return Err(reject("仅允许 .json 扩展名"));
    };
    if !is_valid_sha256_hex(hex) {
        return Err(reject("文件名必须为 64 位小写十六进制 SHA-256"));
    }
    Ok((subdir, hex))
}

pub struct SidecarStore {
    data_dir: PathBuf,
}

impl SidecarStore {
    pub fn new(data_dir: PathBuf) -> Self {
        Self { data_dir }
    }

    pub fn attachments_dir(&self) -> PathBuf {
        self.data_dir.join(ATTACHMENTS_DIR)
    }

    pub fn ocr_dir(&self) -> PathBuf {
        self.attachments_dir().join(OCR_SIDECARS_SUBDIR)
    }

    pub fn ocr_file_path(&self, media_sha256: &str) -> Result<PathBuf, DataError> {
        if !is_valid_sha256_hex(media_sha256) {
            return Err(DataError::new(
                "invalidSidecarPath",
                format!("非法的媒体 SHA-256: {media_sha256:?}"),
            ));
        }
        Ok(self.ocr_dir().join(format!("{media_sha256}.json")))
    }

    pub fn abs_path_for_rel(&self, rel_path: &str) -> Result<PathBuf, DataError> {
        let (subdir, hex) = safe_sidecar_rel_path(rel_path)?;
        Ok(self
            .attachments_dir()
            .join(subdir)
            .join(format!("{hex}.json")))
    }

    /// 原子保存 OCR Sidecar（`attachments/ocr/<sha256>.json`）。
    pub fn save_ocr(&self, sidecar: &OcrSidecarV1) -> Result<PathBuf, DataError> {
        validate_ocr_sidecar(sidecar, None)?;
        let path = self.ocr_file_path(&sidecar.media_sha256)?;
        let bytes = serde_json::to_vec_pretty(sidecar)?;
        if bytes.len() > MAX_SIDECAR_BYTES {
            return Err(DataError::new(
                "sidecarTooLarge",
                format!(
                    "OCR Sidecar 体积 {} 字节超过 {} 上限",
                    bytes.len(),
                    MAX_SIDECAR_BYTES
                ),
            ));
        }
        atomic_write_bytes(&path, &bytes)?;
        Ok(path)
    }

    /// 读取 OCR Sidecar，不存在返回 `Ok(None)`。
    pub fn load_ocr(&self, media_sha256: &str) -> Result<Option<OcrSidecarV1>, DataError> {
        let path = self.ocr_file_path(media_sha256)?;
        if !path.is_file() {
            return Ok(None);
        }
        let bytes = fs::read(&path)?;
        if bytes.len() > MAX_SIDECAR_BYTES {
            return Err(DataError::new(
                "sidecarTooLarge",
                "OCR Sidecar 文件超过上限",
            ));
        }
        let parsed: OcrSidecarV1 = serde_json::from_slice(&bytes)?;
        validate_ocr_sidecar(&parsed, Some(media_sha256))?;
        Ok(Some(parsed))
    }

    /// 删除指定图片的 OCR Sidecar，返回是否实际删除。
    pub fn delete_ocr(&self, media_sha256: &str) -> Result<bool, DataError> {
        let path = self.ocr_file_path(media_sha256)?;
        if !path.is_file() {
            return Ok(false);
        }
        fs::remove_file(path)?;
        Ok(true)
    }

    /// 枚举全部本机 OCR Sidecar 的同步元数据（按 `rel_path` 升序排列）。
    pub fn list_ocr_sync_metas(&self) -> Result<Vec<SidecarSyncMeta>, DataError> {
        let dir = self.ocr_dir();
        if !dir.is_dir() {
            return Ok(Vec::new());
        }
        let mut out = Vec::new();
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let name = entry.file_name().to_string_lossy().to_string();
            let rel_path = format!("{OCR_SIDECARS_SUBDIR}/{name}");
            let Ok((_, hex)) = safe_sidecar_rel_path(&rel_path) else {
                continue;
            };
            let Ok(bytes) = fs::read(&path) else {
                continue;
            };
            if bytes.len() > MAX_SIDECAR_BYTES {
                continue;
            }
            let Ok(parsed) = serde_json::from_slice::<OcrSidecarV1>(&bytes) else {
                continue;
            };
            if validate_ocr_sidecar(&parsed, Some(hex)).is_err() {
                continue;
            }
            let Ok((file_hash, size)) = sha256_file_cached(&path) else {
                continue;
            };
            out.push(SidecarSyncMeta {
                rel_path,
                file_hash,
                size,
                status: parsed.status,
                schema_version: parsed.schema_version,
                updated_at_ms: parsed.updated_at_ms,
                device_id: parsed.device_id,
            });
        }
        out.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
        Ok(out)
    }

    /// 读取 Sidecar 原始字节，供同步发送使用。
    pub fn read_raw_sidecar(&self, rel_path: &str) -> Result<Vec<u8>, DataError> {
        let path = self.abs_path_for_rel(rel_path)?;
        let bytes = fs::read(path)?;
        if bytes.len() > MAX_SIDECAR_BYTES {
            return Err(DataError::new(
                "sidecarTooLarge",
                "Sidecar 超过 512 KB 上限",
            ));
        }
        Ok(bytes)
    }

    /// 校验并写入对端同步过来的 Sidecar 字节；若内容与本机完全相同则幂等返回 `Ok(false)`。
    pub fn write_raw_sidecar(&self, rel_path: &str, bytes: &[u8]) -> Result<bool, DataError> {
        let (subdir, hex) = safe_sidecar_rel_path(rel_path)?;
        if bytes.len() > MAX_SIDECAR_BYTES {
            return Err(DataError::new(
                "sidecarTooLarge",
                "Sidecar 超过 512 KB 上限",
            ));
        }
        if subdir == OCR_SIDECARS_SUBDIR {
            let parsed: OcrSidecarV1 = serde_json::from_slice(bytes)?;
            validate_ocr_sidecar(&parsed, Some(hex))?;
        } else {
            return Err(DataError::new(
                "unsupportedSidecarKind",
                format!("暂不支持写入 {subdir}/ Sidecar"),
            ));
        }

        let path = self.abs_path_for_rel(rel_path)?;
        if path.is_file() {
            if let Ok(existing) = fs::read(&path) {
                if existing == bytes {
                    return Ok(false);
                }
            }
        }
        atomic_write_bytes(&path, bytes)?;
        Ok(true)
    }

    /// 清理不再被任何活跃/回收站笔记媒体引用的孤儿 OCR Sidecar，返回删除个数。
    pub fn clean_orphan_ocr_sidecars(
        &self,
        active_image_hashes: &HashSet<String>,
    ) -> Result<usize, DataError> {
        let dir = self.ocr_dir();
        if !dir.is_dir() {
            return Ok(0);
        }
        let mut removed = 0usize;
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let name = entry.file_name().to_string_lossy().to_string();
            let rel_path = format!("{OCR_SIDECARS_SUBDIR}/{name}");
            let Ok((_, hex)) = safe_sidecar_rel_path(&rel_path) else {
                continue;
            };
            if !active_image_hashes.contains(hex) && fs::remove_file(&path).is_ok() {
                removed += 1;
            }
        }
        Ok(removed)
    }
}

fn validate_ocr_sidecar(
    sidecar: &OcrSidecarV1,
    expected_sha256: Option<&str>,
) -> Result<(), DataError> {
    if sidecar.schema_version != OCR_SIDECAR_SCHEMA_VERSION {
        return Err(DataError::new(
            "invalidSidecarSchema",
            format!("不支持的 OCR Sidecar 版本: {}", sidecar.schema_version),
        ));
    }
    if sidecar.kind != OCR_SIDECARS_SUBDIR {
        return Err(DataError::new(
            "invalidSidecarSchema",
            format!("非法的 OCR Sidecar 类型: {:?}", sidecar.kind),
        ));
    }
    if !is_valid_sha256_hex(&sidecar.media_sha256) {
        return Err(DataError::new(
            "invalidSidecarSchema",
            format!("非法的 mediaSha256: {:?}", sidecar.media_sha256),
        ));
    }
    if let Some(expected) = expected_sha256 {
        if sidecar.media_sha256 != expected {
            return Err(DataError::new(
                "sidecarHashMismatch",
                format!(
                    "OCR Sidecar mediaSha256 {:?} 与文件名 {:?} 不一致",
                    sidecar.media_sha256, expected
                ),
            ));
        }
    }
    if sidecar.status != "ok" && sidecar.status != "empty" {
        return Err(DataError::new(
            "invalidSidecarSchema",
            format!("非法的 OCR 状态: {:?}", sidecar.status),
        ));
    }
    Ok(())
}

fn atomic_write_bytes(path: &Path, bytes: &[u8]) -> Result<(), DataError> {
    let Some(parent) = path.parent() else {
        return Err(DataError::new("invalidSidecarPath", "缺少父目录"));
    };
    fs::create_dir_all(parent)?;
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("sidecar.json");
    let tmp_name = format!(
        ".{file_name}.{}.{}.tmp",
        std::process::id(),
        uuid::Uuid::new_v4().simple()
    );
    let tmp_path = parent.join(tmp_name);
    fs::write(&tmp_path, bytes)?;
    if fs::rename(&tmp_path, path).is_err() {
        let write_res = fs::write(path, bytes);
        let _ = fs::remove_file(&tmp_path);
        write_res?;
    }
    crate::data::hash::invalidate_file_hash(path);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::data::hash::sha256_hex;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "suji-sidecars-{tag}-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4().simple()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn sample_ocr(hex: &str, text: &str, status: &str) -> OcrSidecarV1 {
        OcrSidecarV1 {
            schema_version: OCR_SIDECAR_SCHEMA_VERSION,
            kind: OCR_SIDECARS_SUBDIR.into(),
            media_sha256: hex.into(),
            status: status.into(),
            engine: "winrt-ocr".into(),
            language: "zh-Hans".into(),
            updated_at_ms: 1_765_540_000_000,
            device_id: "dev-a".into(),
            text: text.into(),
            lines: vec![OcrLineBox {
                text: text.into(),
                bbox: Some([0.1, 0.2, 0.8, 0.05]),
            }],
        }
    }

    #[test]
    fn save_load_delete_ocr_round_trip() {
        let dir = temp_dir("roundtrip");
        let store = SidecarStore::new(dir.clone());
        let hex = sha256_hex(b"image-bytes-a");
        let ocr = sample_ocr(&hex, "发票报销金额 328 元", "ok");

        let saved_path = store.save_ocr(&ocr).unwrap();
        assert!(
            saved_path.ends_with(format!("attachments\\ocr\\{hex}.json"))
                || saved_path.ends_with(format!("attachments/ocr/{hex}.json"))
        );

        let loaded = store.load_ocr(&hex).unwrap().expect("must exist");
        assert_eq!(loaded, ocr);

        assert!(store.delete_ocr(&hex).unwrap());
        assert!(!store.delete_ocr(&hex).unwrap());
        assert!(store.load_ocr(&hex).unwrap().is_none());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn rejects_invalid_paths_oversize_and_hash_mismatch() {
        let dir = temp_dir("rejects");
        let store = SidecarStore::new(dir.clone());
        let hex = sha256_hex(b"a");
        let upper = hex.to_ascii_uppercase();

        assert!(safe_sidecar_rel_path(&format!("ocr/{upper}.json")).is_err());
        assert!(safe_sidecar_rel_path(&format!("ocr/../{hex}.json")).is_err());
        assert!(safe_sidecar_rel_path(&format!("/ocr/{hex}.json")).is_err());
        assert!(safe_sidecar_rel_path(&format!("ocr\\{hex}.json")).is_err());
        assert!(safe_sidecar_rel_path(&format!("annotations/{hex}.json")).is_err());
        assert!(safe_sidecar_rel_path(&format!("ocr/{hex}.json.tmp")).is_err());

        let big_text = "x".repeat(MAX_SIDECAR_BYTES + 64);
        assert!(store.save_ocr(&sample_ocr(&hex, &big_text, "ok")).is_err());

        let other_hex = sha256_hex(b"b");
        let mismatch_bytes = serde_json::to_vec(&sample_ocr(&other_hex, "hello", "ok")).unwrap();
        assert!(store
            .write_raw_sidecar(&format!("ocr/{hex}.json"), &mismatch_bytes)
            .is_err());

        let valid_bytes = serde_json::to_vec(&sample_ocr(&hex, "hello", "ok")).unwrap();
        assert!(store
            .write_raw_sidecar(&format!("ocr/{hex}.json"), &valid_bytes)
            .unwrap());
        assert!(!store
            .write_raw_sidecar(&format!("ocr/{hex}.json"), &valid_bytes)
            .unwrap());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn list_metas_sorted_skips_tmp_and_clean_orphans_works() {
        let dir = temp_dir("list-clean");
        let store = SidecarStore::new(dir.clone());
        let h1 = sha256_hex(b"one");
        let h2 = sha256_hex(b"two");
        store.save_ocr(&sample_ocr(&h1, "keep", "ok")).unwrap();
        store.save_ocr(&sample_ocr(&h2, "", "empty")).unwrap();

        // 模拟中断留下的临时文件与非规范文件名
        fs::write(store.ocr_dir().join(format!(".{h1}.tmp")), b"broken").unwrap();
        fs::write(store.ocr_dir().join("bad.json"), b"{}").unwrap();

        let metas = store.list_ocr_sync_metas().unwrap();
        assert_eq!(metas.len(), 2);
        assert!(metas[0].rel_path < metas[1].rel_path);

        let mut active = HashSet::new();
        active.insert(h1.clone());
        let removed = store.clean_orphan_ocr_sidecars(&active).unwrap();
        assert_eq!(removed, 1);
        assert!(store.load_ocr(&h1).unwrap().is_some());
        assert!(store.load_ocr(&h2).unwrap().is_none());

        let _ = fs::remove_dir_all(dir);
    }
}
