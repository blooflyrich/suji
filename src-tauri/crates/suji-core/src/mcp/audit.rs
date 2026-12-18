//! MCP 本地审计日志（`data_dir/sync/mcp-audit.log`）。
//!
//! 特性：
//! - 单行 JSON Lines 落盘，纯本机保存，不进入局域网同步与 ZIP 备份；
//! - 体积超过 `2 MiB` 自动滚动截断至最新约 `1 MiB` 完整记录；
//! - 绝不写入任何 Bearer Token、`masked` 正文或 `vault` 元信息。

use std::{
    fs::{self, OpenOptions},
    io::Write,
    path::{Path, PathBuf},
};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::services::notes::AppError;

pub const MCP_AUDIT_FILE_NAME: &str = "mcp-audit.log";
pub const MCP_AUDIT_MAX_BYTES: u64 = 2 * 1024 * 1024;
pub const MCP_AUDIT_KEEP_BYTES: usize = 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpAuditEntry {
    pub id: String,
    pub timestamp_ms: i64,
    pub tool: String,
    pub action: String,
    pub actor: String,
    pub ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub note_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot_id: Option<String>,
    pub summary: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
}

impl McpAuditEntry {
    pub fn new(
        tool: impl Into<String>,
        action: impl Into<String>,
        actor: impl Into<String>,
        ok: bool,
        summary: impl Into<String>,
    ) -> Self {
        Self {
            id: Uuid::new_v4().simple().to_string(),
            timestamp_ms: Utc::now().timestamp_millis(),
            tool: tool.into(),
            action: action.into(),
            actor: sanitize_actor(&actor.into()),
            ok,
            note_id: None,
            snapshot_id: None,
            summary: summary.into().chars().take(240).collect(),
            error_code: None,
        }
    }

    pub fn with_note(mut self, note_id: impl Into<String>) -> Self {
        self.note_id = Some(note_id.into());
        self
    }

    pub fn with_snapshot(mut self, snapshot_id: impl Into<String>) -> Self {
        self.snapshot_id = Some(snapshot_id.into());
        self
    }

    pub fn with_error_code(mut self, code: impl Into<String>) -> Self {
        self.error_code = Some(code.into());
        self
    }
}

fn sanitize_actor(raw: &str) -> String {
    let cleaned: String = raw
        .trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(80)
        .collect();
    if cleaned.is_empty() {
        "mcp".to_string()
    } else {
        cleaned
    }
}

#[derive(Debug, Clone)]
pub struct McpAuditLog {
    path: PathBuf,
}

impl McpAuditLog {
    pub fn from_data_dir(data_dir: &Path) -> Self {
        Self {
            path: data_dir.join("sync").join(MCP_AUDIT_FILE_NAME),
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn append(&self, entry: &McpAuditEntry) -> Result<(), AppError> {
        self.append_with_limits(entry, MCP_AUDIT_MAX_BYTES, MCP_AUDIT_KEEP_BYTES)
    }

    pub fn append_with_limits(
        &self,
        entry: &McpAuditEntry,
        max_bytes: u64,
        keep_bytes: usize,
    ) -> Result<(), AppError> {
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut line = serde_json::to_string(entry)?;
        line.push('\n');

        {
            let mut file = OpenOptions::new()
                .create(true)
                .append(true)
                .open(&self.path)?;
            file.write_all(line.as_bytes())?;
            file.flush()?;
        }

        if let Ok(meta) = fs::metadata(&self.path) {
            if meta.len() > max_bytes {
                let _ = self.truncate_to_tail(keep_bytes);
            }
        }
        Ok(())
    }

    fn truncate_to_tail(&self, keep_bytes: usize) -> Result<(), AppError> {
        let bytes = fs::read(&self.path)?;
        if bytes.len() <= keep_bytes {
            return Ok(());
        }
        let mut start = bytes.len().saturating_sub(keep_bytes);
        if let Some(nl_offset) = bytes[start..].iter().position(|&b| b == b'\n') {
            start += nl_offset + 1;
        }
        let tail = &bytes[start..];
        let tmp_path = self.path.with_file_name(format!(
            ".{}.{}.{}.tmp",
            MCP_AUDIT_FILE_NAME,
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        fs::write(&tmp_path, tail)?;
        if fs::rename(&tmp_path, &self.path).is_err() {
            let write_res = fs::write(&self.path, tail);
            let _ = fs::remove_file(&tmp_path);
            write_res?;
        }
        Ok(())
    }

    /// 倒序返回最近 `limit` 条审计记录（默认 50，上限 500）。
    pub fn list_recent(&self, limit: usize) -> Result<Vec<McpAuditEntry>, AppError> {
        if !self.path.is_file() {
            return Ok(Vec::new());
        }
        let cap = if limit == 0 { 50 } else { limit.min(500) };
        let content = fs::read_to_string(&self.path)?;
        let mut entries = Vec::new();
        for line in content.lines().rev() {
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Ok(parsed) = serde_json::from_str::<McpAuditEntry>(trimmed) {
                entries.push(parsed);
                if entries.len() >= cap {
                    break;
                }
            }
        }
        Ok(entries)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audit_append_list_and_roll_truncates() {
        let dir = std::env::temp_dir().join(format!(
            "suji-mcp-audit-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        let log = McpAuditLog::from_data_dir(&dir);
        for i in 0..30 {
            let entry = McpAuditEntry::new(
                "suji_append_note",
                "write",
                "mcp:test",
                true,
                format!("append #{i:03} padding-0123456789abcdefghijklmnopqrstuvwxyz"),
            )
            .with_note("n-1")
            .with_snapshot(format!("snap-{i}"));
            log.append_with_limits(&entry, 2048, 900).unwrap();
        }
        let size = fs::metadata(log.path()).unwrap().len();
        assert!(size <= 2048, "滚动截断后体积应可控: {size}");
        let recent = log.list_recent(10).unwrap();
        assert!(!recent.is_empty());
        assert!(recent[0].summary.contains("#029"));
        let _ = fs::remove_dir_all(&dir);
    }
}
