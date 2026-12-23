//! 同步数据落盘实现（SyncDataStore 的真实文件系统实现）。
//!
//! v1.2.7 起正文直接读写 UI 使用的 `notes/` + `metadata.json`，不再维护
//! `sync/docs/` 副本——此前两套数据从未联动，导致状态表 `docs` 恒为空、
//! 每轮同步都「成功」但 push/pull 全为 0，且对端写入的内容 UI 根本看不到。
//! 现在保留的专用目录：
//!   data_dir/sync/state.json            同步状态表
//!   data_dir/sync/base/{doc_id}.md      三方合并 base 快照
//!   data_dir/sync/conflicts/...         冲突副本（30 天清理）
//!
//! 全部是本地文件 IO，无任何网络依赖。

use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

use async_trait::async_trait;
use chrono::Utc;

use crate::data::hash::sha256_hex;
use crate::data::model::{
    AttachmentMeta, CategorySyncEntry, NoteSyncMeta, PinnedTagsState, SyncState,
};
use crate::data::sidecars::{
    safe_sidecar_rel_path, OcrSidecarV1, SidecarSyncMeta, MAX_SIDECAR_BYTES, OCR_SIDECARS_SUBDIR,
};
use crate::data::state::{apply_local_change, SyncStateStore};
use crate::services::notes::{MetadataFile, NoteStore};
use crate::sync::error::SyncError;
use crate::sync::store::SyncDataStore;

struct PendingSyncBatch {
    metadata: MetadataFile,
    meta_dirty: bool,
    ui_changed: bool,
}

async fn run_blocking<T, F>(f: F) -> Result<T, SyncError>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, SyncError> + Send + 'static,
{
    tokio::task::spawn_blocking(f)
        .await
        .map_err(|e| SyncError::new("io", format!("后台磁盘任务中断: {e}")))?
}

pub struct FsSyncStore {
    sync_dir: PathBuf,
    state_store: SyncStateStore,
    note_store: NoteStore,
    /// 合并结果落盘后通知 UI 刷新笔记列表（单测里为 None）。
    on_change: Option<Arc<dyn Fn() + Send + Sync>>,
    /// `commit_merge` 期间开启的批量提交缓冲，把 N 次 `metadata.json` 写盘与 N 次 UI 刷新合并为 1 次。
    pending_batch: Arc<Mutex<Option<PendingSyncBatch>>>,
}

impl FsSyncStore {
    pub fn new(data_dir: PathBuf, config_dir: PathBuf) -> Self {
        let sync_dir = data_dir.join("sync");
        let state_store = SyncStateStore::new(sync_dir.join("state.json"));
        let note_store = NoteStore::new(config_dir, data_dir);
        Self {
            sync_dir,
            state_store,
            note_store,
            on_change: None,
            pending_batch: Arc::new(Mutex::new(None)),
        }
    }

    pub fn with_on_change(mut self, callback: Arc<dyn Fn() + Send + Sync>) -> Self {
        self.on_change = Some(callback);
        self
    }

    pub fn sync_dir(&self) -> &Path {
        &self.sync_dir
    }

    fn base_dir(&self) -> PathBuf {
        self.sync_dir.join("base")
    }
    fn conflicts_dir(&self) -> PathBuf {
        self.sync_dir.join("conflicts")
    }

    fn notify_ui(&self) {
        if let Some(cb) = &self.on_change {
            cb();
        }
    }

    /// 校验 doc_id 只含安全字符，防止路径穿越（如 ../../etc）。
    fn safe_name(doc_id: &str) -> Result<&str, SyncError> {
        if doc_id.is_empty()
            || doc_id.len() > 200
            || !doc_id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(SyncError::new("doc_id", format!("非法 doc_id: {doc_id}")));
        }
        Ok(doc_id)
    }
}

#[async_trait]
impl SyncDataStore for FsSyncStore {
    /// 读取状态表，并做一次「磁盘 → 状态表」对账（在 `spawn_blocking` 中单遍完成，不阻塞 Tokio worker）。
    async fn load_state(&self) -> Result<SyncState, SyncError> {
        let state_store = self.state_store.clone();
        let note_store = self.note_store.clone();
        run_blocking(move || {
            let mut state = state_store.load_or_init()?;
            let inputs = note_store
                .sync_state_inputs()
                .map_err(|e| SyncError::new("data", e.message))?;
            let now = Utc::now().timestamp_millis();
            let mut changed = false;

            // 状态表有、磁盘却没有的「非墓碑」条目，绝不推断为用户删除。
            let disk_ids: BTreeSet<&str> = inputs.entries.iter().map(|e| e.id.as_str()).collect();
            let before = state.docs.len();
            state
                .docs
                .retain(|id, doc| doc.deleted || disk_ids.contains(id.as_str()));
            if state.docs.len() != before {
                changed = true;
            }

            for entry in &inputs.entries {
                let stale = match state.docs.get(&entry.id) {
                    None => true,
                    Some(doc) => doc.deleted || doc.content_hash != entry.content_hash,
                };
                if stale {
                    apply_local_change(&mut state, &entry.id, &entry.content_hash, now);
                    // 文件重新出现（例如对端撤销删除）：撤销墓碑，避免被当删除继续扩散。
                    if let Some(doc) = state.docs.get_mut(&entry.id) {
                        doc.deleted = false;
                        doc.deleted_at = None;
                        doc.deleted_clock = None;
                    }
                    changed = true;
                }
                if let Some(doc) = state.docs.get_mut(&entry.id) {
                    if doc.meta_updated_at != entry.meta_updated_at {
                        doc.meta_updated_at = entry.meta_updated_at;
                        changed = true;
                    }
                    if doc.meta_category_hash != entry.meta_category_hash {
                        doc.meta_category_hash = entry.meta_category_hash;
                        changed = true;
                    }
                }
            }
            if state.pinned_tags != inputs.public_pinned_tags {
                state.pinned_tags = inputs.public_pinned_tags;
                changed = true;
            }
            if state.vault_pinned_tags != inputs.vault_pinned_tags {
                state.vault_pinned_tags = inputs.vault_pinned_tags;
                changed = true;
            }
            if state.categories != inputs.categories {
                state.categories = inputs.categories;
                changed = true;
            }
            if changed {
                state_store.save(&state)?;
            }
            Ok(state)
        })
        .await
    }

    async fn save_state(&self, state: &SyncState) -> Result<(), SyncError> {
        let state_store = self.state_store.clone();
        let state_owned = state.clone();
        run_blocking(move || Ok(state_store.save_preserving_newer_tombstones(&state_owned)?)).await
    }

    async fn disk_doc_ids(&self) -> Result<BTreeSet<String>, SyncError> {
        let note_store = self.note_store.clone();
        run_blocking(move || {
            Ok(note_store
                .sync_doc_ids()
                .map_err(|e| SyncError::new("data", e.message))?
                .into_iter()
                .collect())
        })
        .await
    }

    async fn load_note(&self, doc_id: &str) -> Result<Option<String>, SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let note_store = self.note_store.clone();
        run_blocking(move || {
            note_store
                .sync_read(&name)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn save_note(&self, doc_id: &str, content: &str) -> Result<(), SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let content_owned = content.to_string();
        let note_store = self.note_store.clone();
        let pending_batch = self.pending_batch.clone();
        let should_notify = run_blocking(move || {
            let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(batch) = guard.as_mut() {
                let (meta_dirty, ui_changed) = note_store
                    .sync_apply_write_in_memory(&mut batch.metadata, &name, &content_owned, None)
                    .map_err(|e| SyncError::new("data", e.message))?;
                batch.meta_dirty |= meta_dirty;
                batch.ui_changed |= ui_changed;
                return Ok(false);
            }
            drop(guard);
            note_store
                .sync_write(&name, &content_owned)
                .map_err(|e| SyncError::new("data", e.message))?;
            Ok(true)
        })
        .await?;
        if should_notify {
            self.notify_ui();
        }
        Ok(())
    }

    async fn delete_note(&self, doc_id: &str) -> Result<(), SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let note_store = self.note_store.clone();
        let pending_batch = self.pending_batch.clone();
        let should_notify = run_blocking(move || {
            let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(batch) = guard.as_mut() {
                let removed = note_store
                    .sync_apply_delete_in_memory(&mut batch.metadata, &name)
                    .map_err(|e| SyncError::new("data", e.message))?;
                batch.meta_dirty |= removed;
                batch.ui_changed |= removed;
                return Ok(false);
            }
            drop(guard);
            note_store
                .sync_delete(&name)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await?;
        if should_notify {
            self.notify_ui();
        }
        Ok(())
    }

    async fn save_conflict_copy(
        &self,
        doc_id: &str,
        content: &str,
        peer_id: &str,
    ) -> Result<(), SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let safe_peer: String = peer_id
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() { c } else { '_' })
            .collect();
        let dir = self.conflicts_dir();
        let content_owned = content.to_string();
        run_blocking(move || {
            fs::create_dir_all(&dir).map_err(|e| SyncError::new("io", e.to_string()))?;
            let stamp = Utc::now().format("%Y%m%d-%H%M%S");
            let path = dir.join(format!("{name}_conflict_{safe_peer}_{stamp}.md"));
            fs::write(path, content_owned).map_err(|e| SyncError::new("io", e.to_string()))?;
            Ok(())
        })
        .await
    }

    async fn load_base(&self, doc_id: &str) -> Result<Option<String>, SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let path = self.base_dir().join(format!("{name}.md"));
        run_blocking(move || {
            if !path.exists() {
                return Ok(None);
            }
            Ok(Some(
                fs::read_to_string(path).map_err(|e| SyncError::new("io", e.to_string()))?,
            ))
        })
        .await
    }

    async fn save_base(&self, doc_id: &str, content: &str) -> Result<(), SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let dir = self.base_dir();
        let content_owned = content.to_string();
        run_blocking(move || {
            fs::create_dir_all(&dir).map_err(|e| SyncError::new("io", e.to_string()))?;
            let path = dir.join(format!("{name}.md"));
            fs::write(path, content_owned).map_err(|e| SyncError::new("io", e.to_string()))?;
            Ok(())
        })
        .await
    }

    async fn cleanup_conflict_copies(&self, max_age_days: u64) -> Result<Vec<String>, SyncError> {
        let dir = self.conflicts_dir();
        run_blocking(move || {
            if !dir.exists() {
                return Ok(Vec::new());
            }
            let max_age = std::time::Duration::from_secs(max_age_days.saturating_mul(24 * 3600));
            let now = std::time::SystemTime::now();
            let mut removed = Vec::new();
            for entry in fs::read_dir(&dir).map_err(|e| SyncError::new("io", e.to_string()))? {
                let entry = entry.map_err(|e| SyncError::new("io", e.to_string()))?;
                let path = entry.path();
                if !path.is_file() {
                    continue;
                }
                let age = path
                    .metadata()
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|m| now.duration_since(m).ok());
                if let Some(age) = age {
                    if age >= max_age {
                        let name = entry.file_name().to_string_lossy().to_string();
                        if fs::remove_file(&path).is_ok() {
                            removed.push(name);
                        }
                    }
                }
            }
            Ok(removed)
        })
        .await
    }

    async fn list_attachments(&self) -> Result<Vec<AttachmentMeta>, SyncError> {
        let note_store = self.note_store.clone();
        run_blocking(move || {
            note_store
                .sync_list_media()
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn referenced_attachment_paths(
        &self,
        extra_contents: &[String],
    ) -> Result<Option<BTreeSet<String>>, SyncError> {
        let note_store = self.note_store.clone();
        let extra_owned = extra_contents.to_vec();
        run_blocking(move || {
            note_store
                .collect_referenced_media_paths(&extra_owned)
                .map(Some)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn read_attachment(&self, path: &str) -> Result<Vec<u8>, SyncError> {
        let note_store = self.note_store.clone();
        let path_owned = path.to_string();
        run_blocking(move || {
            note_store
                .sync_read_media(&path_owned)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn write_attachment(
        &self,
        meta: &AttachmentMeta,
        bytes: &[u8],
    ) -> Result<bool, SyncError> {
        let note_store = self.note_store.clone();
        let meta_owned = meta.clone();
        let bytes_owned = bytes.to_vec();
        run_blocking(move || {
            note_store
                .sync_write_media(&meta_owned, &bytes_owned)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn list_sidecars(&self) -> Result<Vec<SidecarSyncMeta>, SyncError> {
        let note_store = self.note_store.clone();
        run_blocking(move || {
            note_store
                .sidecar_store()
                .list_ocr_sync_metas()
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn referenced_sidecar_image_hashes(
        &self,
        extra_contents: &[String],
    ) -> Result<Option<HashSet<String>>, SyncError> {
        let note_store = self.note_store.clone();
        let extra_owned = extra_contents.to_vec();
        run_blocking(move || {
            note_store
                .collect_referenced_image_hashes(&extra_owned)
                .map(Some)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn read_sidecar(&self, rel_path: &str) -> Result<Vec<u8>, SyncError> {
        let note_store = self.note_store.clone();
        let rel_owned = rel_path.to_string();
        run_blocking(move || {
            note_store
                .sidecar_store()
                .read_raw_sidecar(&rel_owned)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn write_sidecar(&self, meta: &SidecarSyncMeta, bytes: &[u8]) -> Result<bool, SyncError> {
        let note_store = self.note_store.clone();
        let meta_owned = meta.clone();
        let bytes_owned = bytes.to_vec();
        run_blocking(move || {
            let (subdir, hex) = safe_sidecar_rel_path(&meta_owned.rel_path)
                .map_err(|e| SyncError::new("sidecar", e.message))?;
            if subdir != OCR_SIDECARS_SUBDIR {
                return Err(SyncError::new(
                    "sidecar",
                    format!("暂不支持同步写入 {subdir}/ Sidecar"),
                ));
            }
            if bytes_owned.len() > MAX_SIDECAR_BYTES {
                return Err(SyncError::new("sidecar", "Sidecar 字节数超过 512 KB 上限"));
            }
            if bytes_owned.len() as u64 != meta_owned.size
                || sha256_hex(&bytes_owned) != meta_owned.file_hash
            {
                return Err(SyncError::new("sidecar", "Sidecar 字节数或哈希校验失败"));
            }
            let parsed: OcrSidecarV1 = serde_json::from_slice(&bytes_owned)
                .map_err(|e| SyncError::new("sidecar", format!("Sidecar JSON 解析失败: {e}")))?;
            if parsed.status != meta_owned.status
                || parsed.schema_version != meta_owned.schema_version
                || parsed.updated_at_ms != meta_owned.updated_at_ms
                || parsed.device_id != meta_owned.device_id
            {
                return Err(SyncError::new(
                    "sidecar",
                    "Sidecar 传输头元数据与 JSON 载荷不一致",
                ));
            }

            let sidecar_store = note_store.sidecar_store();
            // 落盘前再检查一次磁盘现状，防止后台 OCR 在同步中途产出更优结果被旧包回退。
            if let Ok(Some(cur)) = sidecar_store.load_ocr(hex) {
                let path = sidecar_store
                    .ocr_file_path(hex)
                    .map_err(|e| SyncError::new("sidecar", e.message))?;
                if let Ok((cur_hash, cur_size)) = crate::data::hash::sha256_file_cached(&path) {
                    let cur_meta = SidecarSyncMeta {
                        rel_path: meta_owned.rel_path.clone(),
                        file_hash: cur_hash,
                        size: cur_size,
                        status: cur.status,
                        schema_version: cur.schema_version,
                        updated_at_ms: cur.updated_at_ms,
                        device_id: cur.device_id,
                    };
                    if !crate::sync::engine::should_pull_sidecar(Some(&cur_meta), &meta_owned) {
                        return Ok(false);
                    }
                }
            }

            let wrote = sidecar_store
                .write_raw_sidecar(&meta_owned.rel_path, &bytes_owned)
                .map_err(|e| SyncError::new("sidecar", e.message))?;
            if wrote {
                crate::search::mark_dirty_all(note_store.data_dir());
            }
            Ok(wrote)
        })
        .await
    }

    async fn notify_sidecars_updated(&self) {
        crate::search::mark_dirty_all(self.note_store.data_dir());
        self.notify_ui();
    }

    async fn note_kind(&self, doc_id: &str) -> String {
        let note_store = self.note_store.clone();
        let id = doc_id.to_string();
        tokio::task::spawn_blocking(move || note_store.sync_get_kind(&id))
            .await
            .unwrap_or_else(|_| "markdown".to_string())
    }

    async fn save_note_kind(&self, doc_id: &str, kind: &str) -> Result<(), SyncError> {
        let note_store = self.note_store.clone();
        let id = doc_id.to_string();
        let kind_owned = kind.to_string();
        run_blocking(move || {
            note_store
                .sync_set_kind(&id, &kind_owned)
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await
    }

    async fn note_meta(&self, doc_id: &str) -> NoteSyncMeta {
        let Ok(name) = Self::safe_name(doc_id) else {
            return NoteSyncMeta::default();
        };
        let note_store = self.note_store.clone();
        let id = name.to_string();
        tokio::task::spawn_blocking(move || note_store.sync_get_meta(&id))
            .await
            .unwrap_or_default()
    }

    async fn save_note_with_meta(
        &self,
        doc_id: &str,
        content: &str,
        meta: &NoteSyncMeta,
    ) -> Result<(), SyncError> {
        let name = Self::safe_name(doc_id)?.to_string();
        let content_owned = content.to_string();
        let meta_owned = meta.clone();
        let note_store = self.note_store.clone();
        let pending_batch = self.pending_batch.clone();
        let should_notify = run_blocking(move || {
            let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(batch) = guard.as_mut() {
                let (meta_dirty, ui_changed) = note_store
                    .sync_apply_write_in_memory(
                        &mut batch.metadata,
                        &name,
                        &content_owned,
                        Some(&meta_owned),
                    )
                    .map_err(|e| SyncError::new("data", e.message))?;
                batch.meta_dirty |= meta_dirty;
                batch.ui_changed |= ui_changed;
                return Ok(false);
            }
            drop(guard);
            note_store
                .sync_write_with_meta(&name, &content_owned, Some(&meta_owned))
                .map_err(|e| SyncError::new("data", e.message))
        })
        .await?;
        // 只在真的改了正文或元数据时通知 UI，避免后台打断编辑。
        if should_notify {
            self.notify_ui();
        }
        Ok(())
    }

    async fn save_pinned_tags_sync(
        &self,
        public_state: Option<&PinnedTagsState>,
        vault_state: Option<&PinnedTagsState>,
    ) -> Result<bool, SyncError> {
        let note_store = self.note_store.clone();
        let pub_owned = public_state.cloned();
        let vault_owned = vault_state.cloned();
        let pending_batch = self.pending_batch.clone();
        let (changed, should_notify) = run_blocking(move || {
            let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(batch) = guard.as_mut() {
                let changed = NoteStore::sync_apply_pinned_tags_in_memory(
                    &mut batch.metadata,
                    pub_owned.as_ref(),
                    vault_owned.as_ref(),
                );
                batch.meta_dirty |= changed;
                batch.ui_changed |= changed;
                return Ok((changed, false));
            }
            drop(guard);
            let changed = note_store
                .sync_apply_pinned_tags(pub_owned.as_ref(), vault_owned.as_ref())
                .map_err(|e| SyncError::new("data", e.message))?;
            Ok((changed, changed))
        })
        .await?;
        if should_notify {
            self.notify_ui();
        }
        Ok(changed)
    }

    async fn save_categories_sync(
        &self,
        categories: &BTreeMap<String, CategorySyncEntry>,
    ) -> Result<bool, SyncError> {
        let note_store = self.note_store.clone();
        let cats_owned = categories.clone();
        let pending_batch = self.pending_batch.clone();
        let (ui_changed, should_notify) = run_blocking(move || {
            let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(batch) = guard.as_mut() {
                let (meta_dirty, ui_changed) = note_store
                    .sync_apply_categories_in_memory(&mut batch.metadata, &cats_owned)
                    .map_err(|e| SyncError::new("data", e.message))?;
                batch.meta_dirty |= meta_dirty;
                batch.ui_changed |= ui_changed;
                return Ok((ui_changed, false));
            }
            drop(guard);
            let ui_changed = note_store
                .sync_apply_categories(&cats_owned)
                .map_err(|e| SyncError::new("data", e.message))?;
            Ok((ui_changed, ui_changed))
        })
        .await?;
        if should_notify {
            self.notify_ui();
        }
        Ok(ui_changed)
    }

    async fn begin_commit_batch(&self) {
        let note_store = self.note_store.clone();
        let pending_batch = self.pending_batch.clone();
        let _ = tokio::task::spawn_blocking(move || {
            if let Ok(metadata) = note_store.load_metadata() {
                let mut guard = pending_batch.lock().unwrap_or_else(|e| e.into_inner());
                *guard = Some(PendingSyncBatch {
                    metadata,
                    meta_dirty: false,
                    ui_changed: false,
                });
            }
        })
        .await;
    }

    async fn finish_commit_batch(&self) -> Result<(), SyncError> {
        let note_store = self.note_store.clone();
        let pending_batch = self.pending_batch.clone();
        let should_notify = run_blocking(move || {
            let batch = pending_batch
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take();
            let Some(batch) = batch else {
                return Ok(false);
            };
            if batch.meta_dirty {
                note_store
                    .save_metadata(&batch.metadata)
                    .map_err(|e| SyncError::new("data", e.message))?;
            }
            Ok(batch.ui_changed)
        })
        .await?;
        if should_notify {
            self.notify_ui();
        }
        Ok(())
    }

    fn now_ms(&self) -> i64 {
        Utc::now().timestamp_millis()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "floral-fsstore-{tag}-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4().simple()
        ))
    }

    #[tokio::test]
    async fn save_load_delete_note_round_trip() {
        let dir = temp_dir("crud");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        store.save_note("note-1", "# 标题\n正文").await.unwrap();
        assert_eq!(
            store.load_note("note-1").await.unwrap().as_deref(),
            Some("# 标题\n正文")
        );
        let ids = store.disk_doc_ids().await.unwrap();
        assert!(ids.contains("note-1"));
        store.delete_note("note-1").await.unwrap();
        assert!(store.load_note("note-1").await.unwrap().is_none());
        let _ = fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn rejects_path_traversal_doc_id() {
        let dir = temp_dir("safe");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        assert!(store.save_note("../../etc/passwd", "x").await.is_err());
        assert!(store.load_note("a/b").await.is_err());
        let _ = fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn base_and_conflict_snapshots_are_written() {
        let dir = temp_dir("base");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        store.save_base("n1", "base content").await.unwrap();
        assert_eq!(
            store.load_base("n1").await.unwrap().as_deref(),
            Some("base content")
        );
        store
            .save_conflict_copy("n1", "conflict content", "dev-b")
            .await
            .unwrap();
        let conflicts: Vec<_> = fs::read_dir(store.conflicts_dir()).unwrap().collect();
        assert_eq!(conflicts.len(), 1);
        let _ = fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn cleanup_removes_old_conflict_copies() {
        let dir = temp_dir("cleanup");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        store
            .save_conflict_copy("n1", "old conflict", "dev-b")
            .await
            .unwrap();
        store
            .save_conflict_copy("n2", "another", "dev-c")
            .await
            .unwrap();
        // max_age_days=0 → 所有已存在的副本均应被清理
        let removed = store.cleanup_conflict_copies(0).await.unwrap();
        assert_eq!(removed.len(), 2);
        let remaining: Vec<_> = fs::read_dir(store.conflicts_dir()).unwrap().collect();
        assert!(remaining.is_empty());
        let _ = fs::remove_dir_all(dir);
    }

    /// v1.2.7 回归：真实笔记（notes/ + metadata.json）必须自动进入同步状态表，
    /// 且内容变化才递增 rev。这正是此前「每轮同步成功但 push/pull 全 0」的根因。
    #[tokio::test]
    async fn load_state_reconciles_real_notes_and_tracks_edits() {
        let dir = temp_dir("reconcile");
        let store = FsSyncStore::new(dir.clone(), dir.clone());

        // 模拟用户已有笔记（状态表此时完全没有记录）。
        store
            .note_store
            .sync_write("n-1", "# 标题\n原始内容")
            .unwrap();
        let state = store.load_state().await.unwrap();
        assert_eq!(state.docs.len(), 1, "已有笔记必须被登记进状态表");
        let doc = &state.docs["n-1"];
        assert_eq!(doc.rev, 1);
        assert_eq!(
            doc.content_hash,
            crate::data::hash::content_hash("# 标题\n原始内容")
        );
        assert!(!doc.deleted);
        assert_eq!(store.disk_doc_ids().await.unwrap().len(), 1);
        assert_eq!(
            store.load_note("n-1").await.unwrap().as_deref(),
            Some("# 标题\n原始内容")
        );

        // 内容未变：重复加载不得制造虚假变更。
        let again = store.load_state().await.unwrap();
        assert_eq!(again.docs["n-1"].rev, 1, "幂等对账不应递增 rev");

        // 本地编辑：rev +1 且哈希刷新，diff 才能识别为待推送。
        store
            .note_store
            .sync_write("n-1", "# 标题\n修改后")
            .unwrap();
        let edited = store.load_state().await.unwrap();
        assert_eq!(edited.docs["n-1"].rev, 2);
        assert_eq!(
            edited.docs["n-1"].content_hash,
            crate::data::hash::content_hash("# 标题\n修改后")
        );

        // 对端新建笔记写入后，UI 侧必须能读到。
        store.save_note("n-2", "来自对端").await.unwrap();
        assert_eq!(
            store.note_store.sync_read("n-2").unwrap().as_deref(),
            Some("来自对端")
        );
        assert_eq!(store.note_store.sync_snapshot().unwrap().len(), 2);

        // 删除后该文档从磁盘移除；再删掉 n-1 后磁盘集合为空。
        store.delete_note("n-2").await.unwrap();
        let remaining = store.disk_doc_ids().await.unwrap();
        assert!(!remaining.contains("n-2"));
        assert_eq!(remaining.len(), 1);
        store.delete_note("n-1").await.unwrap();
        assert!(store.disk_doc_ids().await.unwrap().is_empty());
        let _ = fs::remove_dir_all(dir);
    }

    /// v1.2.9 真机回归：空正文的新笔记也必须真实落盘。
    /// 只比内容会把「文件不存在 + 空内容」误判为无变化，导致正文文件
    /// 从未创建 → sync_snapshot 读不到 → 状态表被自愈清掉 → 每轮重复拉取。
    #[tokio::test]
    async fn empty_note_with_metadata_still_creates_body_file() {
        let dir = temp_dir("empty-note");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        let meta = NoteSyncMeta {
            title: "空正文笔记".into(),
            category: String::new(),
            created_at: 1_700_000_000_000,
            updated_at: 1_700_000_000_000,
            kind: "plain".into(),
            deleted_at: 0,
            pinned: false,
            tags: Vec::new(),
            privacy: String::new(),
        };
        store
            .save_note_with_meta("n-empty", "", &meta)
            .await
            .unwrap();
        assert_eq!(
            store.load_note("n-empty").await.unwrap().as_deref(),
            Some("")
        );
        assert!(store.disk_doc_ids().await.unwrap().contains("n-empty"));
        let state = store.load_state().await.unwrap();
        assert!(
            state.docs.contains_key("n-empty"),
            "空正文笔记必须留在状态表里，不能被自愈清掉"
        );
        assert_eq!(state.docs["n-empty"].meta_updated_at, 1_700_000_000_000);
        let again = store.load_state().await.unwrap();
        assert_eq!(
            again.docs["n-empty"].rev, state.docs["n-empty"].rev,
            "重复对账不得制造虚假变更"
        );
        let _ = fs::remove_dir_all(dir);
    }

    /// v1.2.8 回归：附件清单必须是「磁盘上真实存在的图片」，且落盘前
    /// 强制校验哈希、拒绝路径穿越、重复写入幂等。正文引用保持原样不动。
    #[tokio::test]
    async fn attachment_catalog_round_trip_hash_and_path_guards() {
        use crate::data::hash::sha256_hex;

        let dir_a = temp_dir("attach-a");
        let dir_b = temp_dir("attach-b");
        let store_a = FsSyncStore::new(dir_a.clone(), dir_a.clone());
        let store_b = FsSyncStore::new(dir_b.clone(), dir_b.clone());

        let bytes = b"fake-png-bytes-\x00\x01\x02".to_vec();
        let meta = AttachmentMeta {
            path: "images/_shared/abc123.png".into(),
            hash: sha256_hex(&bytes),
            size: bytes.len() as u64,
            ext: "png".into(),
        };

        // A 端原本无图；写入后清单出现该项，读取字节一致，重复写幂等。
        assert!(store_a.list_attachments().await.unwrap().is_empty());
        assert!(store_a.write_attachment(&meta, &bytes).await.unwrap());
        assert!(!store_a.write_attachment(&meta, &bytes).await.unwrap());
        let catalog = store_a.list_attachments().await.unwrap();
        assert_eq!(catalog.len(), 1);
        assert_eq!(catalog[0], meta);
        assert_eq!(store_a.read_attachment(&meta.path).await.unwrap(), bytes);

        // 哈希或字节数不符必须拒绝，避免传输损坏被静默落盘。
        let bad_hash = AttachmentMeta {
            hash: "deadbeef".into(),
            ..meta.clone()
        };
        assert!(store_a.write_attachment(&bad_hash, &bytes).await.is_err());
        let bad_size = AttachmentMeta {
            size: 1,
            ..meta.clone()
        };
        assert!(store_a.write_attachment(&bad_size, &bytes).await.is_err());

        // 对端路径是不可信输入，目录穿越/非法扩展名必须拒绝。
        for path in [
            "images/../../etc/passwd.png",
            "images/_shared/a\\b.png",
            "/images/x.png",
            "images/x.exe",
            "images/../notes/n1.md",
        ] {
            let evil = AttachmentMeta {
                path: path.into(),
                hash: sha256_hex(&bytes),
                size: bytes.len() as u64,
                ext: "png".into(),
            };
            assert!(
                store_b.write_attachment(&evil, &bytes).await.is_err(),
                "非法路径必须拒绝: {path}"
            );
        }

        // B 端通过同步接口补齐同一相对路径后，正文引用即可直接渲染。
        assert!(store_b.write_attachment(&meta, &bytes).await.unwrap());
        assert_eq!(store_b.read_attachment(&meta.path).await.unwrap(), bytes);
        assert_eq!(store_b.list_attachments().await.unwrap().len(), 1);
        assert_eq!(store_b.list_attachments().await.unwrap()[0], meta);

        let _ = fs::remove_dir_all(dir_a);
        let _ = fs::remove_dir_all(dir_b);
    }

    #[tokio::test]
    async fn sidecar_sync_round_trip_validates_guards_lww_and_marks_search_dirty() {
        use crate::data::sidecars::{OcrLineBox, OCR_SIDECAR_SCHEMA_VERSION};
        use crate::services::notes::SaveNoteRequest;
        use crate::sync::guard::state_fingerprint;

        let dir = temp_dir("sidecar-sync");
        let store = FsSyncStore::new(dir.clone(), dir.clone());
        let note_store = NoteStore::new(dir.clone(), dir.clone());

        let img_bytes = b"fake-invoice-image";
        let note = note_store
            .create_note(SaveNoteRequest {
                title: "报销单".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let rel_img = note_store.save_image(&note.id, img_bytes, "png").unwrap();
        let img_sha = sha256_hex(img_bytes);
        note_store
            .update_note(
                &note.id,
                SaveNoteRequest {
                    title: "报销单".into(),
                    content: format!("![图]({rel_img})"),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();

        // 先预热索引（此时尚无 OCR Sidecar，命中为 0）。
        assert!(note_store.search_notes("发票金额").unwrap().is_empty());
        let fp_before = state_fingerprint(&store.load_state().await.unwrap());

        let ok_sidecar = OcrSidecarV1 {
            schema_version: OCR_SIDECAR_SCHEMA_VERSION,
            kind: OCR_SIDECARS_SUBDIR.into(),
            media_sha256: img_sha.clone(),
            status: "ok".into(),
            engine: "winrt-ocr".into(),
            language: "zh-Hans".into(),
            updated_at_ms: 2_000,
            device_id: "dev-a".into(),
            text: "发票金额 668 元".into(),
            lines: vec![OcrLineBox {
                text: "发票金额 668 元".into(),
                bbox: None,
            }],
        };
        let ok_bytes = serde_json::to_vec_pretty(&ok_sidecar).unwrap();
        let ok_meta = SidecarSyncMeta {
            rel_path: format!("ocr/{img_sha}.json"),
            file_hash: sha256_hex(&ok_bytes),
            size: ok_bytes.len() as u64,
            status: "ok".into(),
            schema_version: 1,
            updated_at_ms: 2_000,
            device_id: "dev-a".into(),
        };

        // 首次写入成功、二次同内容幂等跳过。
        assert!(store.write_sidecar(&ok_meta, &ok_bytes).await.unwrap());
        assert!(!store.write_sidecar(&ok_meta, &ok_bytes).await.unwrap());

        // 写盘后立即触发 mark_dirty_all：检索立即可命中 OCR 文本，且状态指纹保持不变。
        assert_eq!(note_store.search_notes("发票金额").unwrap().len(), 1);
        assert_eq!(
            state_fingerprint(&store.load_state().await.unwrap()),
            fp_before,
            "Sidecar 写入绝不能改变 state_fingerprint"
        );

        // 更旧时间戳或更晚 empty 不能覆盖既有 ok Sidecar。
        let older_sidecar = OcrSidecarV1 {
            updated_at_ms: 1_000,
            text: "旧文本".into(),
            ..ok_sidecar.clone()
        };
        let older_bytes = serde_json::to_vec(&older_sidecar).unwrap();
        let older_meta = SidecarSyncMeta {
            file_hash: sha256_hex(&older_bytes),
            size: older_bytes.len() as u64,
            updated_at_ms: 1_000,
            ..ok_meta.clone()
        };
        assert!(!store
            .write_sidecar(&older_meta, &older_bytes)
            .await
            .unwrap());

        let newer_empty = OcrSidecarV1 {
            status: "empty".into(),
            updated_at_ms: 9_999,
            text: String::new(),
            lines: Vec::new(),
            ..ok_sidecar.clone()
        };
        let empty_bytes = serde_json::to_vec(&newer_empty).unwrap();
        let empty_meta = SidecarSyncMeta {
            file_hash: sha256_hex(&empty_bytes),
            size: empty_bytes.len() as u64,
            status: "empty".into(),
            updated_at_ms: 9_999,
            ..ok_meta.clone()
        };
        assert!(!store
            .write_sidecar(&empty_meta, &empty_bytes)
            .await
            .unwrap());
        assert_eq!(
            note_store.load_ocr_sidecar(&img_sha).unwrap().unwrap().text,
            "发票金额 668 元"
        );

        // 坏哈希 / 错字节数 / 头体不一致 / 路径穿越均必须被拒绝。
        let bad_hash = SidecarSyncMeta {
            file_hash: "0".repeat(64),
            ..ok_meta.clone()
        };
        assert!(store.write_sidecar(&bad_hash, &ok_bytes).await.is_err());

        let bad_size = SidecarSyncMeta {
            size: ok_meta.size + 1,
            ..ok_meta.clone()
        };
        assert!(store.write_sidecar(&bad_size, &ok_bytes).await.is_err());

        let spoofed_header = SidecarSyncMeta {
            updated_at_ms: 99_999,
            ..ok_meta.clone()
        };
        assert!(store
            .write_sidecar(&spoofed_header, &ok_bytes)
            .await
            .is_err());

        for bad_rel in [
            format!("ocr/../{img_sha}.json"),
            format!("transcripts/{img_sha}.json"),
            format!("annotations/{img_sha}.json"),
        ] {
            let bad_path_meta = SidecarSyncMeta {
                rel_path: bad_rel,
                ..ok_meta.clone()
            };
            assert!(store
                .write_sidecar(&bad_path_meta, &ok_bytes)
                .await
                .is_err());
        }

        // 旧媒体同步通道绝不放行 attachments/ocr/。
        assert!(note_store
            .safe_media_path(&format!("attachments/ocr/{img_sha}.json"))
            .is_err());
        assert!(store
            .list_attachments()
            .await
            .unwrap()
            .iter()
            .all(|m| !m.path.contains("ocr/")));
        assert!(note_store
            .sync_list_media()
            .unwrap()
            .iter()
            .all(|m| !m.path.contains("ocr/")));

        let _ = fs::remove_dir_all(dir);
    }
}
