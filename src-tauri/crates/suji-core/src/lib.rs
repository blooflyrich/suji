pub mod app_log;
pub mod data;
pub mod json_io;
pub mod locales;
pub mod mcp;
pub mod ocr_pipeline;
pub mod search;
pub mod services;
pub mod sync;
pub mod sync_runtime;
pub mod transport;

use crate::data::state::{mark_deleted, SyncStateStore};
use crate::services::notes::NoteStore;

/// 显式记录单个本地永久删除墓碑：同步层据此把物理删除传播到对端。
pub fn record_local_deletion(store: &NoteStore, id: &str) {
    record_local_deletions(store, &[id.to_string()]);
}

/// 批量原子写入永久删除墓碑：一次读写 `sync/state.json`，避免清空回收站时多次写盘与后台同步竞态。
pub fn record_local_deletions(store: &NoteStore, ids: &[String]) {
    if ids.is_empty() {
        return;
    }
    let state_store = SyncStateStore::new(store.data_dir().join("sync").join("state.json"));
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let _ = state_store.update_atomic(|state| {
        // +2 留出一轮完整同步窗口，配合 30 天墓碑最小保留期彻底杜绝多端复活。
        let clock = state.watermarks.values().copied().max().unwrap_or(0) + 2;
        for id in ids {
            mark_deleted(state, id, now, clock, "");
        }
    });
}
