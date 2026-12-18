//! 本地防误改快照服务（v5.0+）：`data_dir/history/<note_id>/<snapshot_id>.json`。
//!
//! 用途：
//! - 任何通过 MCP 修改已有笔记的操作（追加、改印签、勾待办等）及恢复快照操作之前，
//!   必须先同步落盘快照并确认写入成功，若快照落盘失败则中止写入；
//! - 纯本机保存，不进入局域网同步与 ZIP 备份（单篇上限 20 份 / 30 天 / 全库上限 50 MiB）；
//! - 笔记在回收站彻底物理删除时连带删除对应快照目录。

use std::{
    fs,
    path::{Path, PathBuf},
};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::{
    data::hash::content_hash,
    json_io::write_json_atomic,
    services::notes::{AppError, Note},
};

pub const HISTORY_DIR: &str = "history";
pub const MAX_SNAPSHOTS_PER_NOTE: usize = 20;
pub const SNAPSHOT_MAX_AGE_MS: i64 = 30 * 24 * 60 * 60 * 1000;
pub const MAX_TOTAL_HISTORY_BYTES: u64 = 50 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NoteSnapshotMeta {
    pub snapshot_id: String,
    pub note_id: String,
    pub created_at_ms: i64,
    pub source: String,
    pub actor: String,
    pub title: String,
    pub category: String,
    pub kind: String,
    #[serde(default)]
    pub tags: Vec<String>,
    pub content_hash: String,
    pub byte_size: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NoteSnapshot {
    pub snapshot_id: String,
    pub note_id: String,
    pub created_at_ms: i64,
    pub source: String,
    pub actor: String,
    pub title: String,
    pub category: String,
    pub kind: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub privacy: String,
    pub content_hash: String,
    pub content: String,
}

pub struct SnapshotStore {
    data_dir: PathBuf,
}

impl SnapshotStore {
    pub fn new(data_dir: PathBuf) -> Self {
        Self { data_dir }
    }

    pub fn history_dir(&self) -> PathBuf {
        self.data_dir.join(HISTORY_DIR)
    }

    pub fn note_history_dir(&self, note_id: &str) -> Result<PathBuf, AppError> {
        let safe_note_id = validate_safe_id(note_id, "noteId")?;
        Ok(self.history_dir().join(safe_note_id))
    }

    /// 同步原子写入一份本地防误改快照，并按默认上限执行容量与过期淘汰。
    pub fn create_snapshot(
        &self,
        note: &Note,
        source: &str,
        actor: &str,
    ) -> Result<NoteSnapshotMeta, AppError> {
        let safe_note_id = validate_safe_id(&note.id, "noteId")?;
        let now_ms = Utc::now().timestamp_millis();
        self.create_snapshot_at(note, source, actor, now_ms, true, safe_note_id)
    }

    fn create_snapshot_at(
        &self,
        note: &Note,
        source: &str,
        actor: &str,
        created_at_ms: i64,
        run_prune: bool,
        safe_note_id: &str,
    ) -> Result<NoteSnapshotMeta, AppError> {
        let safe_source = sanitize_source_tag(source);
        let nonce = &Uuid::new_v4().simple().to_string()[..8];
        let snapshot_id = format!("{created_at_ms}_{nonce}_{safe_source}");
        let note_dir = self.history_dir().join(safe_note_id);
        fs::create_dir_all(&note_dir)?;

        let snapshot = NoteSnapshot {
            snapshot_id: snapshot_id.clone(),
            note_id: safe_note_id.to_string(),
            created_at_ms,
            source: safe_source.clone(),
            actor: actor.trim().chars().take(80).collect(),
            title: note.title.clone(),
            category: note.category.clone(),
            kind: note.kind.clone(),
            tags: note.tags.clone(),
            privacy: note.privacy.clone(),
            content_hash: content_hash(&note.content),
            content: note.content.clone(),
        };

        let path = note_dir.join(format!("{snapshot_id}.json"));
        write_json_atomic(&path, &snapshot)?;
        let byte_size = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);

        if run_prune {
            let _ = self.prune_with_limits(
                created_at_ms,
                MAX_SNAPSHOTS_PER_NOTE,
                SNAPSHOT_MAX_AGE_MS,
                MAX_TOTAL_HISTORY_BYTES,
            );
        }

        Ok(snapshot_to_meta(&snapshot, byte_size))
    }

    /// 列出指定笔记的全部本地快照（按时间倒序）。
    pub fn list_snapshots(&self, note_id: &str) -> Result<Vec<NoteSnapshotMeta>, AppError> {
        let note_dir = self.note_history_dir(note_id)?;
        if !note_dir.is_dir() {
            return Ok(Vec::new());
        }
        let mut items = Vec::new();
        for entry in fs::read_dir(&note_dir)? {
            let entry = entry?;
            let path = entry.path();
            if !is_snapshot_json_file(&path) {
                continue;
            }
            let Ok(snap) = read_snapshot_file(&path) else {
                continue;
            };
            let byte_size = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            items.push(snapshot_to_meta(&snap, byte_size));
        }
        items.sort_by(|a, b| {
            b.created_at_ms
                .cmp(&a.created_at_ms)
                .then_with(|| b.snapshot_id.cmp(&a.snapshot_id))
        });
        Ok(items)
    }

    /// 读取单份快照完整内容。
    pub fn get_snapshot(&self, note_id: &str, snapshot_id: &str) -> Result<NoteSnapshot, AppError> {
        let note_dir = self.note_history_dir(note_id)?;
        let safe_snap_id = validate_safe_id(snapshot_id, "snapshotId")?;
        let path = note_dir.join(format!("{safe_snap_id}.json"));
        if !path.is_file() {
            return Err(AppError::new(
                "snapshotNotFound",
                format!("未找到快照: {safe_snap_id}"),
            ));
        }
        read_snapshot_file(&path)
    }

    /// 删除指定笔记的全部本地快照（彻底删除笔记时连带清理）。
    pub fn delete_note_snapshots(&self, note_id: &str) -> Result<(), AppError> {
        let note_dir = self.note_history_dir(note_id)?;
        if note_dir.exists() {
            fs::remove_dir_all(&note_dir)?;
        }
        Ok(())
    }

    /// 按「单篇上限 / 最长保留时间 / 全库总字节上限」执行淘汰，返回清理的快照文件数。
    pub fn prune_with_limits(
        &self,
        now_ms: i64,
        max_per_note: usize,
        max_age_ms: i64,
        max_total_bytes: u64,
    ) -> Result<usize, AppError> {
        let history_dir = self.history_dir();
        if !history_dir.is_dir() {
            return Ok(0);
        }

        #[derive(Clone)]
        struct EntryRec {
            path: PathBuf,
            note_dir: PathBuf,
            created_at_ms: i64,
            snapshot_id: String,
            byte_size: u64,
        }

        let mut removed = 0usize;
        let mut all_kept: Vec<EntryRec> = Vec::new();
        let cutoff_ms = now_ms.saturating_sub(max_age_ms.max(0));

        for note_entry in fs::read_dir(&history_dir)? {
            let note_entry = note_entry?;
            let note_dir = note_entry.path();
            if !note_dir.is_dir() {
                continue;
            }
            let mut per_note: Vec<EntryRec> = Vec::new();
            for snap_entry in fs::read_dir(&note_dir)? {
                let snap_entry = snap_entry?;
                let path = snap_entry.path();
                if !is_snapshot_json_file(&path) {
                    continue;
                }
                let byte_size = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
                let Ok(snap) = read_snapshot_file(&path) else {
                    continue;
                };
                if max_age_ms > 0 && snap.created_at_ms < cutoff_ms {
                    if fs::remove_file(&path).is_ok() {
                        removed += 1;
                    }
                    continue;
                }
                per_note.push(EntryRec {
                    path,
                    note_dir: note_dir.clone(),
                    created_at_ms: snap.created_at_ms,
                    snapshot_id: snap.snapshot_id,
                    byte_size,
                });
            }

            per_note.sort_by(|a, b| {
                b.created_at_ms
                    .cmp(&a.created_at_ms)
                    .then_with(|| b.snapshot_id.cmp(&a.snapshot_id))
            });
            for rec in per_note.drain(..).enumerate() {
                let (idx, item) = rec;
                if idx >= max_per_note {
                    if fs::remove_file(&item.path).is_ok() {
                        removed += 1;
                    }
                } else {
                    all_kept.push(item);
                }
            }
            cleanup_empty_dir(&note_dir);
        }

        let mut total_bytes: u64 = all_kept.iter().map(|r| r.byte_size).sum();
        if total_bytes > max_total_bytes {
            // 全库超限：按最旧优先淘汰
            all_kept.sort_by(|a, b| {
                a.created_at_ms
                    .cmp(&b.created_at_ms)
                    .then_with(|| a.snapshot_id.cmp(&b.snapshot_id))
            });
            for item in all_kept {
                if total_bytes <= max_total_bytes {
                    break;
                }
                if fs::remove_file(&item.path).is_ok() {
                    total_bytes = total_bytes.saturating_sub(item.byte_size);
                    removed += 1;
                    cleanup_empty_dir(&item.note_dir);
                }
            }
        }

        Ok(removed)
    }
}

fn snapshot_to_meta(snap: &NoteSnapshot, byte_size: u64) -> NoteSnapshotMeta {
    NoteSnapshotMeta {
        snapshot_id: snap.snapshot_id.clone(),
        note_id: snap.note_id.clone(),
        created_at_ms: snap.created_at_ms,
        source: snap.source.clone(),
        actor: snap.actor.clone(),
        title: snap.title.clone(),
        category: snap.category.clone(),
        kind: snap.kind.clone(),
        tags: snap.tags.clone(),
        content_hash: snap.content_hash.clone(),
        byte_size,
    }
}

fn validate_safe_id<'a>(raw: &'a str, field: &str) -> Result<&'a str, AppError> {
    if raw.is_empty()
        || raw.len() > 160
        || !raw
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err(AppError::new(
            "invalidId",
            format!("非法的 {field}: {raw:?}"),
        ));
    }
    Ok(raw)
}

fn sanitize_source_tag(source: &str) -> String {
    let cleaned: String = source
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(32)
        .collect();
    if cleaned.is_empty() {
        "manual".to_string()
    } else {
        cleaned
    }
}

fn is_snapshot_json_file(path: &Path) -> bool {
    if !path.is_file() {
        return false;
    }
    let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
        return false;
    };
    !name.starts_with('.') && name.ends_with(".json") && !name.ends_with(".tmp")
}

fn read_snapshot_file(path: &Path) -> Result<NoteSnapshot, AppError> {
    let raw = fs::read_to_string(path)?;
    serde_json::from_str::<NoteSnapshot>(&raw).map_err(|e| {
        AppError::new(
            "corruptSnapshot",
            format!("快照文件解析失败 {}: {e}", path.display()),
        )
    })
}

fn cleanup_empty_dir(dir: &Path) {
    if let Ok(mut rd) = fs::read_dir(dir) {
        if rd.next().is_none() {
            let _ = fs::remove_dir(dir);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Utc;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "suji-snapshots-{tag}-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn sample_note(id: &str, content: &str) -> Note {
        let now = Utc::now();
        Note {
            id: id.into(),
            title: "测试笔记".into(),
            file_name: format!("{id}_test.md"),
            category: "工作".into(),
            created_at: now,
            updated_at: now,
            word_count: content.chars().count(),
            content: content.into(),
            kind: "markdown".into(),
            pinned: false,
            tags: vec!["复盘".into()],
            privacy: String::new(),
        }
    }

    #[test]
    fn create_list_get_and_delete_snapshots_round_trip() {
        let dir = temp_dir("roundtrip");
        let store = SnapshotStore::new(dir.clone());
        let n1 = sample_note("note-1", "第一版正文");
        let n2 = sample_note("note-1", "第二版正文");

        let m1 = store
            .create_snapshot_at(&n1, "mcp_append", "mcp:antigravity", 1000, false, "note-1")
            .unwrap();
        let m2 = store
            .create_snapshot_at(&n2, "mcp_tags", "mcp:antigravity", 1000, false, "note-1")
            .unwrap();
        assert_ne!(m1.snapshot_id, m2.snapshot_id, "同毫秒连续创建不得冲突");

        let listed = store.list_snapshots("note-1").unwrap();
        assert_eq!(listed.len(), 2);

        let loaded = store.get_snapshot("note-1", &m1.snapshot_id).unwrap();
        assert_eq!(loaded.content, "第一版正文");
        assert_eq!(loaded.actor, "mcp:antigravity");

        assert!(store.list_snapshots("../escape").is_err());
        assert!(store.get_snapshot("note-1", "../bad").is_err());

        store.delete_note_snapshots("note-1").unwrap();
        assert!(store.list_snapshots("note-1").unwrap().is_empty());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn prunes_by_per_note_limit_age_and_total_bytes() {
        let dir = temp_dir("prune");
        let store = SnapshotStore::new(dir.clone());
        let note_a = sample_note("note-a", &"内容A".repeat(40));
        let note_b = sample_note("note-b", &"内容B".repeat(40));

        // 过期条目（ts = 100）+ note-a 3 条（ts = 1000, 2000, 3000）
        store
            .create_snapshot_at(&note_a, "mcp_append", "user", 100, false, "note-a")
            .unwrap();
        for ts in [1000i64, 2000, 3000] {
            store
                .create_snapshot_at(&note_a, "mcp_append", "user", ts, false, "note-a")
                .unwrap();
        }
        store
            .create_snapshot_at(&note_b, "mcp_append", "user", 2500, false, "note-b")
            .unwrap();

        // 限制：max_per_note = 2, max_age_ms = 2500（now = 3100 => cutoff = 600，清理 ts=100），总字节足够大
        let removed_first = store
            .prune_with_limits(3100, 2, 2500, 10 * 1024 * 1024)
            .unwrap();
        assert_eq!(removed_first, 2, "应清除 1 条过期 + 1 条超单篇上限");
        let list_a = store.list_snapshots("note-a").unwrap();
        assert_eq!(list_a.len(), 2);
        assert_eq!(list_a[0].created_at_ms, 3000);
        assert_eq!(list_a[1].created_at_ms, 2000);

        // 再用较小的 total_bytes 触发跨笔记最旧淘汰（保留最新一条）
        let keep_one_bytes = list_a[0].byte_size + 32;
        let removed_second = store
            .prune_with_limits(3100, 20, 100_000, keep_one_bytes)
            .unwrap();
        assert_eq!(removed_second, 2);
        let remaining_a = store.list_snapshots("note-a").unwrap();
        assert_eq!(remaining_a.len(), 1);
        assert_eq!(remaining_a[0].created_at_ms, 3000);
        assert!(store.list_snapshots("note-b").unwrap().is_empty());

        let _ = fs::remove_dir_all(dir);
    }
}
