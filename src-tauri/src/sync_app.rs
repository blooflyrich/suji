//! Tauri 集成胶水层：将共享的 `suji_core::sync_runtime::SyncRuntime` 适配到 Tauri `AppHandle`。

use std::ops::Deref;
use std::sync::Arc;

use tauri::{AppHandle, Emitter};

use suji_core::sync_runtime::{SyncEventSink, SyncRuntime as CoreSyncRuntime};

struct TauriSyncEventSink(AppHandle);

impl SyncEventSink for TauriSyncEventSink {
    fn emit(&self, event: &str, payload: &str) {
        if payload.is_empty() {
            let _ = self.0.emit(event, ());
        } else {
            let _ = self.0.emit(event, payload);
        }
        #[cfg(not(target_os = "android"))]
        if event == "notes-changed" {
            use tauri::Manager;
            if let Some(ocr) = self.0.try_state::<crate::ocr_win::OcrRuntime>() {
                ocr.notify_scan();
            }
        }
    }
}

pub struct SyncRuntime(CoreSyncRuntime);

impl SyncRuntime {
    pub fn new(app: AppHandle) -> Result<Self, String> {
        let sink: Arc<dyn SyncEventSink> = Arc::new(TauriSyncEventSink(app));
        let handle = tauri::async_runtime::handle().inner().clone();
        Ok(Self(CoreSyncRuntime::new(sink, handle)?))
    }
}

impl Deref for SyncRuntime {
    type Target = CoreSyncRuntime;
    fn deref(&self) -> &Self::Target {
        &self.0
    }
}
