//! 图片附件存储（需求 3.1）：独立文件 + 内容哈希命名 + 原图保留 + base64 迁移。
//!
//! 图片统一放在 data_dir/attachments/，笔记正文用 `/attachments/<sha256>.<ext>` 引用；
//! 相同内容只会存一份（天然去重），同步时按 content_hash 增量判重。

use std::{fs, path::PathBuf};

use base64::{engine::general_purpose::STANDARD, Engine as _};

use crate::data::{error::DataError, hash::attachment_hash};

pub const ATTACHMENTS_DIR: &str = "attachments";
pub const ORIGINALS_DIR: &str = "originals";
pub const ANNOTATIONS_DIR: &str = "annotations";
pub const MAX_ANNOTATION_DOC_BYTES: usize = 2 * 1024 * 1024;

/// 附件存储（纯文件 IO，无网络依赖）。
pub struct AttachmentStore {
    data_dir: PathBuf,
}

impl AttachmentStore {
    pub fn new(data_dir: PathBuf) -> Self {
        Self { data_dir }
    }

    pub fn attachments_dir(&self) -> PathBuf {
        self.data_dir.join(ATTACHMENTS_DIR)
    }

    pub fn originals_dir(&self) -> PathBuf {
        self.attachments_dir().join(ORIGINALS_DIR)
    }

    pub fn annotations_dir(&self) -> PathBuf {
        self.attachments_dir().join(ANNOTATIONS_DIR)
    }

    /// 写入图片字节，返回正文引用 `/attachments/<hash>.<ext>`。相同内容返回相同引用。
    pub fn put(&self, bytes: &[u8], ext: &str) -> Result<String, DataError> {
        fs::create_dir_all(self.attachments_dir())?;
        let hash = attachment_hash(bytes);
        let ext = sanitize_ext(ext);
        let file_name = if ext.is_empty() {
            hash
        } else {
            format!("{hash}.{ext}")
        };
        let path = self.attachments_dir().join(&file_name);
        if !path.exists() {
            fs::write(&path, bytes)?;
        }
        Ok(format!("/{ATTACHMENTS_DIR}/{file_name}"))
    }

    /// 读取附件字节。reference 形如 `/attachments/xxx.png` 或 `xxx.png`。
    ///
    /// 兼容旧版图片布局：v1.2.5 之前插入的图片存在 `images/_shared/` 或
    /// `images/<note_id>/`，正文只写了相对路径，从未迁移到 attachments/。
    /// 预览层能按 data_dir 拼出 URL 正常显示，但图片编辑器走 `attachments_get`
    /// 读字节，旧引用会 ENOENT。这里按布局分流，让旧图也能点开编辑。
    pub fn get(&self, reference: &str) -> Result<Vec<u8>, DataError> {
        // 整串校验，拒绝任何路径穿越序列（如 /attachments/../../secret）
        if reference.contains("..") || reference.contains('\\') || reference.contains('\0') {
            return Err(DataError::new(
                "invalidAttachmentRef",
                format!("非法的附件引用: {reference}"),
            ));
        }
        let normalized = reference.trim_start_matches('/');
        if let Some(rel) = normalized.strip_prefix("images/") {
            if rel.is_empty() || rel.ends_with('/') {
                return Err(DataError::new(
                    "invalidAttachmentRef",
                    format!("非法的图片引用: {reference}"),
                ));
            }
            return Ok(fs::read(self.data_dir.join("images").join(rel))?);
        }
        // v3.0.0：放行 audio/<note_id>/<uuid>.<ext>，供自定义清透宣纸语音条通过 Blob URL 播放，
        // 彻底绕开 Android WebView asset:// 协议 Range 206 卡死在 0:00 的系统局限。
        if let Some(rel) = normalized.strip_prefix("audio/") {
            if rel.is_empty() || rel.ends_with('/') {
                return Err(DataError::new(
                    "invalidAttachmentRef",
                    format!("非法的音频引用: {reference}"),
                ));
            }
            return Ok(fs::read(self.data_dir.join("audio").join(rel))?);
        }
        let name = normalized.rsplit('/').next().unwrap_or("");
        if !is_safe_file_name(name) {
            return Err(DataError::new(
                "invalidAttachmentRef",
                format!("非法的附件引用: {reference}"),
            ));
        }
        Ok(fs::read(self.attachments_dir().join(name))?)
    }

    /// 编辑前保存原图到 originals/，供"恢复原图"使用。同名原图只写一次。
    pub fn save_original(&self, name: &str, bytes: &[u8]) -> Result<PathBuf, DataError> {
        fs::create_dir_all(self.originals_dir())?;
        let safe_name = sanitize_file_name(name);
        let path = self.originals_dir().join(&safe_name);
        if !path.exists() {
            fs::write(&path, bytes)?;
        }
        Ok(path)
    }

    /// 恢复原图字节。
    pub fn restore_original(&self, name: &str) -> Result<Vec<u8>, DataError> {
        let safe_name = sanitize_file_name(name);
        Ok(fs::read(self.originals_dir().join(safe_name))?)
    }

    /// 原子覆盖保存矢量标注 sidecar JSON 至 `attachments/annotations/<safe_name>.json`（不同步）。
    pub fn save_annotations(&self, name: &str, json: &str) -> Result<PathBuf, DataError> {
        if json.trim().is_empty() || json.len() > MAX_ANNOTATION_DOC_BYTES {
            return Err(DataError::new(
                "invalidAnnotationDoc",
                "标注 JSON 为空或超过 2MB 上限",
            ));
        }
        fs::create_dir_all(self.annotations_dir())?;
        let file_name = annotation_file_name(name);
        let path = self.annotations_dir().join(&file_name);
        let tmp_name = format!(
            ".{file_name}.{}.{}.tmp",
            std::process::id(),
            uuid::Uuid::new_v4().simple()
        );
        let tmp_path = self.annotations_dir().join(tmp_name);
        fs::write(&tmp_path, json.as_bytes())?;
        if fs::rename(&tmp_path, &path).is_err() {
            let write_res = fs::write(&path, json.as_bytes());
            let _ = fs::remove_file(&tmp_path);
            write_res?;
        }
        Ok(path)
    }

    /// 读取矢量标注 sidecar JSON，不存在时返回 `Ok(None)`。
    pub fn load_annotations(&self, name: &str) -> Result<Option<String>, DataError> {
        let path = self.annotations_dir().join(annotation_file_name(name));
        if !path.is_file() {
            return Ok(None);
        }
        Ok(Some(fs::read_to_string(path)?))
    }

    /// 删除矢量标注 sidecar JSON，返回是否实际删除了文件。
    pub fn delete_annotations(&self, name: &str) -> Result<bool, DataError> {
        let path = self.annotations_dir().join(annotation_file_name(name));
        if !path.is_file() {
            return Ok(false);
        }
        fs::remove_file(path)?;
        Ok(true)
    }

    /// 把正文里已有的 base64 图片迁移为独立附件引用。
    /// 读取时 base64 仍可正常显示（不破坏旧数据），用户编辑该图时才调用本方法迁移。
    pub fn migrate_base64_refs(&self, markdown: &str) -> Result<String, DataError> {
        let mut out = String::with_capacity(markdown.len());
        let mut rest = markdown;

        while let Some(pos) = rest.find("data:image/") {
            out.push_str(&rest[..pos]);
            let after = &rest[pos..];

            let mime_end = after.find(';').unwrap_or(after.len());
            let mime = &after["data:image/".len()..mime_end];
            let ext = ext_from_mime(mime);

            let Some(b64_pos) = after.find(";base64,") else {
                // 非 base64 的 data URI，原样保留剩余内容
                out.push_str(after);
                rest = "";
                break;
            };
            let data_part = &after[b64_pos + ";base64,".len()..];
            let data_len = data_part
                .bytes()
                .take_while(|byte| is_base64_byte(*byte))
                .count();
            let encoded = &data_part[..data_len];
            let decoded = STANDARD
                .decode(encoded)
                .map_err(|error| DataError::new("invalidBase64", error.to_string()))?;

            let reference = self.put(&decoded, ext)?;
            out.push_str(&reference);
            rest = &data_part[data_len..];
        }

        out.push_str(rest);
        Ok(out)
    }
}

fn sanitize_ext(ext: &str) -> String {
    ext.trim()
        .trim_start_matches('.')
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(8)
        .collect::<String>()
        .to_ascii_lowercase()
}

fn ext_from_mime(mime: &str) -> &'static str {
    match mime.to_ascii_lowercase().as_str() {
        "png" | "x-png" => "png",
        "jpeg" | "jpg" => "jpg",
        "gif" => "gif",
        "webp" => "webp",
        "bmp" => "bmp",
        "svg+xml" => "svg",
        _ => "bin",
    }
}

fn is_base64_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'+' || byte == b'/' || byte == b'='
}

fn annotation_file_name(name: &str) -> String {
    let safe = sanitize_file_name(name);
    if safe.to_ascii_lowercase().ends_with(".json") {
        safe
    } else {
        format!("{safe}.json")
    }
}

fn sanitize_file_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or(name);
    let cleaned: String = base
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect();
    if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        "unnamed".to_string()
    } else {
        cleaned
    }
}

fn is_safe_file_name(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains("..")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_data_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "floral-attachments-{name}-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4().simple()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn get_reads_legacy_images_shared_layout_for_image_editor() {
        // v1.2.5 之前插入的图片在 data_dir/images/_shared/，正文引用
        // `images/_shared/<hash>.png`。预览按 data_dir 拼 URL 能显示，但点击
        // 进图片编辑器时 attachments_get 只查 attachments/ → ENOENT。
        let dir = temp_data_dir("legacy");
        let shared = dir.join("images").join("_shared");
        fs::create_dir_all(&shared).unwrap();
        fs::write(shared.join("a.png"), b"legacy-png-bytes").unwrap();
        let store = AttachmentStore::new(dir.clone());

        assert_eq!(
            store.get("images/_shared/a.png").unwrap(),
            b"legacy-png-bytes"
        );
        assert_eq!(
            store.get("/images/_shared/a.png").unwrap(),
            b"legacy-png-bytes"
        );
        assert!(store.get("images/_shared/../secret.png").is_err());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn put_deduplicates_by_content_hash() {
        let dir = temp_data_dir("dedup");
        let store = AttachmentStore::new(dir.clone());
        let bytes = b"\x89PNG fake image data";

        let ref_a = store.put(bytes, "png").unwrap();
        let ref_b = store.put(bytes, "png").unwrap();
        assert_eq!(ref_a, ref_b);
        assert!(ref_a.starts_with("/attachments/"));
        assert!(ref_a.ends_with(".png"));

        let ref_other = store.put(b"different bytes", "png").unwrap();
        assert_ne!(ref_a, ref_other);

        let files: Vec<_> = fs::read_dir(store.attachments_dir())
            .unwrap()
            .filter_map(Result::ok)
            .collect();
        assert_eq!(files.len(), 2, "相同内容只应落一份文件");
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn get_round_trip_and_rejects_path_traversal() {
        let dir = temp_data_dir("get");
        let store = AttachmentStore::new(dir.clone());
        let reference = store.put(b"image-bytes", "webp").unwrap();

        assert_eq!(store.get(&reference).unwrap(), b"image-bytes");
        assert_eq!(
            store
                .get("/attachments/../../secrets.txt")
                .unwrap_err()
                .code,
            "invalidAttachmentRef"
        );
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn originals_can_be_saved_and_restored() {
        let dir = temp_data_dir("originals");
        let store = AttachmentStore::new(dir.clone());
        let original = b"original image bytes";

        store.save_original("photo.webp", original).unwrap();
        assert_eq!(store.restore_original("photo.webp").unwrap(), original);
        // 同名原图不覆盖（保留第一次保存的版本）
        store.save_original("photo.webp", b"edited bytes").unwrap();
        assert_eq!(store.restore_original("photo.webp").unwrap(), original);

        assert!(store.originals_dir().ends_with("attachments/originals"));
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn annotations_save_load_overwrite_and_delete() {
        let dir = temp_data_dir("annotations");
        let store = AttachmentStore::new(dir.clone());

        assert_eq!(store.load_annotations("missing.png").unwrap(), None);
        assert!(!store.delete_annotations("missing.png").unwrap());

        let saved_path = store
            .save_annotations("../../dir/photo.png", r#"{"version":1,"objects":[]}"#)
            .unwrap();
        assert!(saved_path.starts_with(store.annotations_dir()));
        assert_eq!(
            saved_path.file_name().and_then(|s| s.to_str()),
            Some("photo.png.json")
        );
        assert_eq!(
            store.load_annotations("photo.png").unwrap().as_deref(),
            Some(r#"{"version":1,"objects":[]}"#)
        );

        // 同名键应覆盖更新而非像 originals 一样跳过
        store
            .save_annotations(
                "photo.png",
                r#"{"version":1,"rotationSteps":1,"objects":[]}"#,
            )
            .unwrap();
        assert_eq!(
            store.load_annotations("photo.png.json").unwrap().as_deref(),
            Some(r#"{"version":1,"rotationSteps":1,"objects":[]}"#)
        );

        assert!(store.delete_annotations("photo.png").unwrap());
        assert_eq!(store.load_annotations("photo.png").unwrap(), None);
        assert!(!store.delete_annotations("photo.png").unwrap());
        assert!(store.save_annotations("photo.png", "   ").is_err());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn migrates_base64_image_to_attachment_reference() {
        let dir = temp_data_dir("migrate");
        let store = AttachmentStore::new(dir.clone());
        let markdown = "正文\n\n![图](data:image/png;base64,aGVsbG8=)\n\n后面";

        let migrated = store.migrate_base64_refs(markdown).unwrap();
        assert!(migrated.contains("/attachments/"));
        assert!(!migrated.contains("data:image"));
        assert!(migrated.contains("正文"));
        assert!(migrated.contains("后面"));

        // 解码后内容正确落盘
        let reference = migrated
            .split("/attachments/")
            .nth(1)
            .unwrap()
            .split(')')
            .next()
            .unwrap();
        assert_eq!(
            store.get(&format!("/attachments/{reference}")).unwrap(),
            b"hello"
        );
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn migrates_multiple_base64_images_in_one_document() {
        let dir = temp_data_dir("multi");
        let store = AttachmentStore::new(dir.clone());
        let markdown = "![a](data:image/png;base64,YQ==) 和 ![b](data:image/webp;base64,Yg==)";

        let migrated = store.migrate_base64_refs(markdown).unwrap();
        assert_eq!(migrated.matches("/attachments/").count(), 2);
        let _ = fs::remove_dir_all(dir);
    }
}
