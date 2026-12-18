//! MCP 不可绕过硬编码隐私与权限阀门（PolicyGate）。
//!
//! 铁律：
//! 1. 任何 `privacy == "vault"` 或已软删除（`deleted_at.is_some()`）的笔记在 MCP 层面物理不可见；
//! 2. `privacy == "masked"` 且 `!config.allow_masked` 时同样彻底隐身；
//! 3. 以上不可见笔记一律统一返回 `note_not_found`（严禁返回 `permission_denied` 泄露 ID 存在性）；
//! 4. 写操作必须满足 `config.mode == SafeWrite` 且目标为公开未删除笔记（`masked` 即使可读也禁止写入）。

use crate::{
    mcp::config::{McpConfig, McpMode},
    services::notes::{normalize_privacy, AppError, NoteMetadata, NoteStore},
};

pub const MASKED_PLACEHOLDER: &str = "私密内容已隐藏";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct McpToolError {
    pub code: String,
    pub message: String,
}

impl McpToolError {
    pub fn new(code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
        }
    }

    /// 统一未找到错误：对不存在、软删除、暗匣(`vault`)与未授权防窥(`masked`)返回完全相同的错误体，
    /// 彻底杜绝通过错误码或文案反推暗匣笔记 ID 是否存在。
    pub fn note_not_found() -> Self {
        Self::new("note_not_found", "Note not found")
    }

    pub fn invalid_params(msg: impl Into<String>) -> Self {
        Self::new("invalid_params", msg)
    }

    pub fn mode_readonly() -> Self {
        Self::new("mode_readonly", "当前 MCP 处于只读模式，禁止写入操作")
    }

    pub fn write_not_allowed(msg: impl Into<String>) -> Self {
        Self::new("write_not_allowed", msg)
    }

    pub fn snapshot_failed(msg: impl Into<String>) -> Self {
        Self::new("snapshot_failed", msg)
    }

    pub fn internal(err: AppError) -> Self {
        Self::new(err.code, err.message)
    }
}

pub struct PolicyGate;

impl PolicyGate {
    /// 判断单篇笔记元数据在当前 MCP 配置下是否允许暴露给外部客户端。
    pub fn is_note_visible(meta: &NoteMetadata, config: &McpConfig) -> bool {
        if meta.deleted_at.is_some() {
            return false;
        }
        match normalize_privacy(&meta.privacy).as_str() {
            "vault" => false,
            "masked" => config.allow_masked,
            _ => true,
        }
    }

    pub fn is_masked(meta: &NoteMetadata) -> bool {
        normalize_privacy(&meta.privacy) == "masked"
    }

    /// 读取路径脱敏摘要：防窥笔记恒返回 `"私密内容已隐藏"`。
    pub fn sanitize_preview(meta: &NoteMetadata) -> String {
        if Self::is_masked(meta) {
            MASKED_PLACEHOLDER.to_string()
        } else {
            meta.preview.clone()
        }
    }

    /// 读取前权限校验：不可见一律返回 `note_not_found`。
    pub fn check_note_read(
        store: &NoteStore,
        config: &McpConfig,
        id: &str,
    ) -> Result<NoteMetadata, McpToolError> {
        let trimmed = id.trim();
        if trimmed.is_empty() {
            return Err(McpToolError::note_not_found());
        }
        let meta = store
            .find_note_metadata(trimmed)
            .map_err(McpToolError::internal)?;
        let Some(meta) = meta else {
            return Err(McpToolError::note_not_found());
        };
        if !Self::is_note_visible(&meta, config) {
            return Err(McpToolError::note_not_found());
        }
        Ok(meta)
    }

    /// 写入模式门禁。
    pub fn check_write_mode(config: &McpConfig) -> Result<(), McpToolError> {
        if config.mode != McpMode::SafeWrite {
            return Err(McpToolError::mode_readonly());
        }
        Ok(())
    }

    /// 写入既有笔记前权限校验：仅放行公开且未删除的笔记。
    pub fn check_note_write(
        store: &NoteStore,
        config: &McpConfig,
        id: &str,
    ) -> Result<NoteMetadata, McpToolError> {
        Self::check_write_mode(config)?;
        let trimmed = id.trim();
        if trimmed.is_empty() {
            return Err(McpToolError::note_not_found());
        }
        let meta = store
            .find_note_metadata(trimmed)
            .map_err(McpToolError::internal)?;
        let Some(meta) = meta else {
            return Err(McpToolError::note_not_found());
        };
        if meta.deleted_at.is_some() {
            return Err(McpToolError::note_not_found());
        }
        match normalize_privacy(&meta.privacy).as_str() {
            "vault" => Err(McpToolError::note_not_found()),
            "masked" => {
                if !config.allow_masked {
                    Err(McpToolError::note_not_found())
                } else {
                    Err(McpToolError::write_not_allowed(
                        "防窥保护笔记禁止通过 MCP 修改",
                    ))
                }
            }
            _ => Ok(meta),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Utc;

    fn meta(id: &str, privacy: &str, deleted: bool) -> NoteMetadata {
        let now = Utc::now();
        NoteMetadata {
            id: id.into(),
            title: "T".into(),
            file_name: format!("{id}.md"),
            category: String::new(),
            created_at: now,
            updated_at: now,
            word_count: 1,
            preview: "secret".into(),
            kind: "markdown".into(),
            deleted_at: deleted.then_some(1000),
            pinned: false,
            cover_image: None,
            cover_is_leading: None,
            tags: Vec::new(),
            tags_initialized: true,
            todo_tag_initialized: true,
            media_meta_initialized: true,
            has_audio: false,
            privacy: privacy.into(),
        }
    }

    #[test]
    fn policy_gate_visibility_matrix() {
        let cfg_strict = McpConfig::default();
        let cfg_masked = McpConfig {
            allow_masked: true,
            ..Default::default()
        };

        assert!(PolicyGate::is_note_visible(
            &meta("p", "", false),
            &cfg_strict
        ));
        assert!(!PolicyGate::is_note_visible(
            &meta("d", "", true),
            &cfg_strict
        ));
        assert!(!PolicyGate::is_note_visible(
            &meta("v", "vault", false),
            &cfg_strict
        ));
        assert!(!PolicyGate::is_note_visible(
            &meta("v", "vault", false),
            &cfg_masked
        ));
        assert!(!PolicyGate::is_note_visible(
            &meta("m", "masked", false),
            &cfg_strict
        ));
        assert!(PolicyGate::is_note_visible(
            &meta("m", "masked", false),
            &cfg_masked
        ));
        assert_eq!(
            PolicyGate::sanitize_preview(&meta("m", "masked", false)),
            MASKED_PLACEHOLDER
        );
    }
}
