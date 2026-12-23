pub use suji_core::{
    app_log, data, json_io, locales, mcp, search, services, sync, sync_runtime, transport,
};
pub mod sync_app;

/// 将 `tauri::Error` 转为共享 `AppError`（避免在跨 crate 处违反 Rust 孤儿规则）。
pub(crate) fn tauri_err(error: tauri::Error) -> services::notes::AppError {
    services::notes::AppError::new("tauri", error.to_string())
}

// 桌面专属模块：托盘/全局快捷键/多窗口/自动更新/WinRT OCR/本地 MCP HTTP 服务在 Android 上不编译。
#[cfg(not(target_os = "android"))]
pub mod desktop;
#[cfg(not(target_os = "android"))]
pub mod mcp_http;
#[cfg(not(target_os = "android"))]
pub mod ocr_rapid;
#[cfg(not(target_os = "android"))]
pub mod ocr_win;
#[cfg(not(target_os = "android"))]
pub mod updater;

use locales::Locale;
use services::notes::{
    default_store, AppConfig, AppError, CleanAllUnusedImagesResult, Note, NoteMetadata,
    NoteSearchHit, SaveNoteRequest, TagMutationResult,
};
#[cfg(not(target_os = "android"))]
use std::{env, io::Write};
use std::{fs, path::PathBuf};
use suji_core::data::sidecars::OcrSidecarV1;
use suji_core::search::{NoteSearchHitV2, SearchNotesV2Request};
use suji_core::services::snapshots::{NoteSnapshot, NoteSnapshotMeta};
use tauri::{AppHandle, Emitter, Manager};

#[tauri::command]
fn app_name() -> Result<String, AppError> {
    let locale = Locale::from_tag(&default_store()?.load_config()?.locale);
    Ok(locales::app_name(locale).to_string())
}

/// 前端判断「哪些能力在当前平台可用」的单一事实来源。
///
/// 桌面专属能力（多窗口、全局快捷键、托盘、应用内更新）在 Android 上不编译，
/// 前端必须据此跳过相关调用；否则会出现 `Command xxx not found`。
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct RuntimeCapabilities {
    platform: &'static str,
    mobile: bool,
    desktop_features: bool,
    in_app_updates: bool,
}

#[tauri::command]
fn runtime_capabilities() -> RuntimeCapabilities {
    if cfg!(target_os = "android") {
        RuntimeCapabilities {
            platform: "android",
            mobile: true,
            desktop_features: false,
            in_app_updates: false,
        }
    } else {
        RuntimeCapabilities {
            platform: "desktop",
            mobile: false,
            desktop_features: true,
            in_app_updates: true,
        }
    }
}

/// v3.1.1：读取系统动态主题主色（Windows 10/11 从 DWM 注册表提取壁纸/系统强调色；
/// Android 端经原生 `FloralFloating.getMonetSeedHex()` 同步直取 Material You 壁纸色）。
#[tauri::command]
fn system_accent_color() -> Option<String> {
    #[cfg(target_os = "windows")]
    {
        use windows_sys::Win32::Foundation::ERROR_SUCCESS;
        use windows_sys::Win32::System::Registry::{
            RegGetValueW, HKEY_CURRENT_USER, RRF_RT_REG_DWORD,
        };

        fn read_dwm_dword(value_name: &str) -> Option<u32> {
            let subkey: Vec<u16> = "Software\\Microsoft\\Windows\\DWM\0"
                .encode_utf16()
                .collect();
            let val: Vec<u16> = format!("{value_name}\0").encode_utf16().collect();
            let mut data: u32 = 0;
            let mut size: u32 = std::mem::size_of::<u32>() as u32;
            let status = unsafe {
                RegGetValueW(
                    HKEY_CURRENT_USER,
                    subkey.as_ptr(),
                    val.as_ptr(),
                    RRF_RT_REG_DWORD,
                    std::ptr::null_mut(),
                    (&mut data as *mut u32).cast(),
                    &mut size,
                )
            };
            if status == ERROR_SUCCESS {
                Some(data)
            } else {
                None
            }
        }

        // AccentColor 按 0xAABBGGRR 存储（Windows 10/11 实时跟随壁纸自动取色）
        if let Some(abgr) = read_dwm_dword("AccentColor") {
            let r = (abgr & 0xFF) as u8;
            let g = ((abgr >> 8) & 0xFF) as u8;
            let b = ((abgr >> 16) & 0xFF) as u8;
            if (r, g, b) != (0, 0, 0) {
                return Some(format!("#{r:02x}{g:02x}{b:02x}"));
            }
        }
        // 回退读取 ColorizationColor（按 0xAARRGGBB 存储）
        if let Some(argb) = read_dwm_dword("ColorizationColor") {
            let r = ((argb >> 16) & 0xFF) as u8;
            let g = ((argb >> 8) & 0xFF) as u8;
            let b = (argb & 0xFF) as u8;
            if (r, g, b) != (0, 0, 0) {
                return Some(format!("#{r:02x}{g:02x}{b:02x}"));
            }
        }
        None
    }
    #[cfg(not(target_os = "windows"))]
    {
        None
    }
}

async fn run_blocking<T, F>(f: F) -> Result<T, AppError>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, AppError> + Send + 'static,
{
    tauri::async_runtime::spawn_blocking(f)
        .await
        .map_err(|e| AppError::new("taskJoin", format!("后台任务执行中断: {e}")))?
}

#[tauri::command]
async fn notes_list() -> Result<Vec<NoteMetadata>, AppError> {
    run_blocking(|| default_store()?.list_notes()).await
}

#[tauri::command]
async fn notes_get(id: String) -> Result<Note, AppError> {
    run_blocking(move || {
        let store = default_store()?;
        let note = store.read_note(&id)?;
        // 旧数据把图片写成 HTML `<img src="images/_shared/...">` 或内联 base64，
        // 读取时一次性转成短 Markdown 引用（精准判定避免正常图片笔记每次二次读盘）。
        if services::notes::needs_image_migration(&note.kind, &note.content) {
            if let Ok(migrated) = store.migrate_note_images_from_note(note.clone()) {
                return Ok(migrated);
            }
            // 迁移失败不阻断阅读：保留原文，渲染层仍会尝试显示 data: 图片。
        }
        Ok(note)
    })
    .await
}

/// 笔记本地变更后通知同步层（去抖触发）。同步运行时未初始化时静默跳过。
/// 桌面与手机一致：编辑笔记后自动同步，无需用户点「立即同步」。
pub(crate) fn notify_sync_of_local_change(app: &AppHandle) {
    if let Some(runtime) = app.try_state::<sync_app::SyncRuntime>() {
        runtime.notify_local_change();
    }
}

pub(crate) fn notify_ocr_worker(app: &AppHandle) {
    #[cfg(not(target_os = "android"))]
    if let Some(ocr) = app.try_state::<ocr_win::OcrRuntime>() {
        ocr.notify_scan();
    }
    #[cfg(target_os = "android")]
    let _ = app;
}

fn record_local_deletion(store: &crate::services::notes::NoteStore, id: &str) {
    suji_core::record_local_deletion(store, id);
}

fn record_local_deletions(store: &crate::services::notes::NoteStore, ids: &[String]) {
    suji_core::record_local_deletions(store, ids);
}

#[derive(Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct NotesChangedPayload {
    #[serde(skip_serializing_if = "Option::is_none")]
    source_window: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    note_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    updated_at: Option<chrono::DateTime<chrono::Utc>>,
}

pub(crate) fn emit_notes_changed(
    app: &AppHandle,
    window: Option<&tauri::WebviewWindow>,
    note_id: Option<String>,
    updated_at: Option<chrono::DateTime<chrono::Utc>>,
) {
    let payload = NotesChangedPayload {
        source_window: window.map(|w| w.label().to_string()),
        note_id,
        updated_at,
    };
    let _ = app.emit("notes-changed", payload);
}

#[tauri::command]
async fn notes_create(
    app: AppHandle,
    window: tauri::WebviewWindow,
    request: SaveNoteRequest,
) -> Result<Note, AppError> {
    let note = run_blocking(move || default_store()?.create_note(request)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(note.id.clone()),
        Some(note.updated_at),
    );
    notify_sync_of_local_change(&app);
    notify_ocr_worker(&app);
    Ok(note)
}

#[tauri::command]
async fn notes_update(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
    request: SaveNoteRequest,
) -> Result<Note, AppError> {
    let note = run_blocking(move || default_store()?.update_note(&id, request)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(note.id.clone()),
        Some(note.updated_at),
    );
    notify_sync_of_local_change(&app);
    notify_ocr_worker(&app);
    Ok(note)
}

/// v1.3.0：删除默认进回收站（软删除）。正文、图片、分类都保留，
/// 只推进元数据 LWW 时钟，由同步层把 `deletedAt` 传播到对端。
#[tauri::command]
async fn notes_delete(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
) -> Result<(), AppError> {
    let note_id = id.clone();
    run_blocking(move || default_store()?.soft_delete_note(&id)).await?;
    emit_notes_changed(&app, Some(&window), Some(note_id), None);
    notify_sync_of_local_change(&app);
    Ok(())
}

#[tauri::command]
async fn notes_trash_list() -> Result<Vec<NoteMetadata>, AppError> {
    run_blocking(|| default_store()?.list_trash_notes()).await
}

/// 从回收站恢复：清标记并推进时钟，按普通元数据变更同步给对端。
#[tauri::command]
async fn notes_restore(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
) -> Result<(), AppError> {
    let note_id = id.clone();
    run_blocking(move || default_store()?.restore_note(&id)).await?;
    emit_notes_changed(&app, Some(&window), Some(note_id), None);
    notify_sync_of_local_change(&app);
    Ok(())
}

/// 彻底删除：物理移除正文/图片，并写显式墓碑让对端同步移除。
/// 这是唯一仍走墓碑链路的删除路径，绝不从「文件消失」反推删除。
#[tauri::command]
async fn notes_purge(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
) -> Result<(), AppError> {
    let note_id = id.clone();
    run_blocking(move || {
        let store = default_store()?;
        store.delete_note(&id)?;
        record_local_deletion(&store, &id);
        Ok(())
    })
    .await?;
    emit_notes_changed(&app, Some(&window), Some(note_id), None);
    notify_sync_of_local_change(&app);
    Ok(())
}

#[tauri::command]
async fn notes_purge_batch(
    app: AppHandle,
    window: tauri::WebviewWindow,
    ids: Vec<String>,
) -> Result<usize, AppError> {
    let purged_len = run_blocking(move || {
        let store = default_store()?;
        let purged = store.delete_notes_batch(&ids)?;
        if !purged.is_empty() {
            record_local_deletions(&store, &purged);
        }
        Ok(purged.len())
    })
    .await?;
    if purged_len > 0 {
        emit_notes_changed(&app, Some(&window), None, None);
        notify_sync_of_local_change(&app);
    }
    Ok(purged_len)
}

#[tauri::command]
async fn notes_trash_empty(
    app: AppHandle,
    window: tauri::WebviewWindow,
) -> Result<usize, AppError> {
    let purged_len = run_blocking(|| {
        let store = default_store()?;
        let purged = store.empty_trash()?;
        if !purged.is_empty() {
            record_local_deletions(&store, &purged);
        }
        Ok(purged.len())
    })
    .await?;
    if purged_len > 0 {
        emit_notes_changed(&app, Some(&window), None, None);
        notify_sync_of_local_change(&app);
    }
    Ok(purged_len)
}

#[tauri::command]
async fn notes_restore_batch(
    app: AppHandle,
    window: tauri::WebviewWindow,
    ids: Vec<String>,
) -> Result<usize, AppError> {
    let restored = run_blocking(move || default_store()?.restore_notes_batch(&ids)).await?;
    if restored > 0 {
        emit_notes_changed(&app, Some(&window), None, None);
        notify_sync_of_local_change(&app);
    }
    Ok(restored)
}

#[tauri::command]
async fn notes_search(query: String) -> Result<Vec<NoteSearchHit>, AppError> {
    run_blocking(move || default_store()?.search_notes(&query)).await
}

#[tauri::command]
async fn notes_search_v2(request: SearchNotesV2Request) -> Result<Vec<NoteSearchHitV2>, AppError> {
    run_blocking(move || default_store()?.search_notes_v2(&request.into_search_query())).await
}

#[tauri::command]
async fn ocr_get_for_image(media_ref: String) -> Result<Option<OcrSidecarV1>, AppError> {
    run_blocking(move || default_store()?.load_ocr_by_ref_or_sha256(&media_ref)).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn ocr_run_for_image(
    app: AppHandle,
    media_ref: String,
    force: Option<bool>,
) -> Result<OcrSidecarV1, AppError> {
    let ocr = app
        .try_state::<ocr_win::OcrRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("ocrNotInitialized", "OCR 运行时尚未初始化"))?;
    let app_clone = app.clone();
    run_blocking(move || ocr.run_for_image(&app_clone, &media_ref, force.unwrap_or(false))).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn ocr_run_for_note(
    app: AppHandle,
    note_id: String,
    force: Option<bool>,
) -> Result<Vec<OcrSidecarV1>, AppError> {
    let ocr = app
        .try_state::<ocr_win::OcrRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("ocrNotInitialized", "OCR 运行时尚未初始化"))?;
    let app_clone = app.clone();
    run_blocking(move || ocr.run_for_note(&app_clone, &note_id, force.unwrap_or(false))).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn ocr_backfill_status(app: AppHandle) -> Result<ocr_win::OcrBackfillStatus, AppError> {
    let ocr = app
        .try_state::<ocr_win::OcrRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("ocrNotInitialized", "OCR 运行时尚未初始化"))?;
    run_blocking(move || ocr.status()).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn ocr_reprocess_legacy(app: AppHandle) -> Result<ocr_win::OcrBackfillStatus, AppError> {
    let ocr = app
        .try_state::<ocr_win::OcrRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("ocrNotInitialized", "OCR 运行时尚未初始化"))?;
    let app_clone = app.clone();
    run_blocking(move || ocr.reprocess_legacy(&app_clone)).await
}

#[tauri::command]
async fn snapshots_list(note_id: String) -> Result<Vec<NoteSnapshotMeta>, AppError> {
    run_blocking(move || default_store()?.list_note_snapshots(&note_id)).await
}

#[tauri::command]
async fn snapshots_get(note_id: String, snapshot_id: String) -> Result<NoteSnapshot, AppError> {
    run_blocking(move || default_store()?.get_note_snapshot(&note_id, &snapshot_id)).await
}

#[tauri::command]
async fn snapshots_restore(
    app: AppHandle,
    window: tauri::WebviewWindow,
    note_id: String,
    snapshot_id: String,
) -> Result<Note, AppError> {
    let note = run_blocking(move || {
        default_store()?.restore_note_snapshot(&note_id, &snapshot_id, "user")
    })
    .await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(note.id.clone()),
        Some(note.updated_at),
    );
    notify_sync_of_local_change(&app);
    notify_ocr_worker(&app);
    Ok(note)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_get_config() -> Result<mcp::McpConfig, AppError> {
    run_blocking(|| {
        let store = default_store()?;
        mcp::load_mcp_config(store.config_dir())
    })
    .await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_save_config(
    app: AppHandle,
    config: mcp::McpConfig,
) -> Result<mcp::McpConfig, AppError> {
    let saved = run_blocking(move || {
        let store = default_store()?;
        mcp::save_mcp_config(store.config_dir(), config)
    })
    .await?;
    if let Some(mcp_rt) = app
        .try_state::<mcp_http::McpHttpRuntime>()
        .map(|s| s.inner().clone())
    {
        let app_clone = app.clone();
        let cfg_clone = saved.clone();
        run_blocking(move || {
            mcp_rt.reload(&app_clone, cfg_clone)?;
            Ok(())
        })
        .await?;
    }
    Ok(saved)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_get_status(app: AppHandle) -> Result<mcp_http::McpStatus, AppError> {
    let mcp_rt = app
        .try_state::<mcp_http::McpHttpRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("mcpNotInitialized", "MCP 运行时尚未初始化"))?;
    run_blocking(move || Ok(mcp_rt.status())).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_regenerate_token(app: AppHandle) -> Result<mcp::McpConfig, AppError> {
    let updated = run_blocking(|| {
        let store = default_store()?;
        mcp::regenerate_mcp_token(store.config_dir())
    })
    .await?;
    if updated.enabled {
        if let Some(mcp_rt) = app
            .try_state::<mcp_http::McpHttpRuntime>()
            .map(|s| s.inner().clone())
        {
            let app_clone = app.clone();
            let cfg_clone = updated.clone();
            run_blocking(move || {
                mcp_rt.reload(&app_clone, cfg_clone)?;
                Ok(())
            })
            .await?;
        }
    }
    Ok(updated)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_get_client_config(app: AppHandle) -> Result<mcp::McpClientConfigBundle, AppError> {
    let mcp_rt = app
        .try_state::<mcp_http::McpHttpRuntime>()
        .map(|s| s.inner().clone())
        .ok_or_else(|| AppError::new("mcpNotInitialized", "MCP 运行时尚未初始化"))?;
    run_blocking(move || mcp_rt.client_config_bundle()).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn mcp_list_audit(limit: Option<usize>) -> Result<Vec<mcp::McpAuditEntry>, AppError> {
    run_blocking(move || {
        let store = default_store()?;
        mcp::McpAuditLog::from_data_dir(store.data_dir()).list_recent(limit.unwrap_or(50))
    })
    .await
}

#[tauri::command]
async fn notes_import_markdown(
    app: AppHandle,
    window: tauri::WebviewWindow,
    path: String,
    category: Option<String>,
) -> Result<Note, AppError> {
    let note = run_blocking(move || {
        default_store()?.import_markdown_file(&PathBuf::from(path), &category.unwrap_or_default())
    })
    .await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(note.id.clone()),
        Some(note.updated_at),
    );
    notify_sync_of_local_change(&app);
    notify_ocr_worker(&app);
    Ok(note)
}

#[tauri::command]
async fn notes_export_markdown(id: String, path: String) -> Result<(), AppError> {
    run_blocking(move || default_store()?.export_markdown_file(&id, &PathBuf::from(path))).await
}

/// 一键导出全量备份压缩包（标准 ZIP）：
/// - 桌面端由前端文件保存对话框指定 `target_path`；
/// - Android 端传入 `None`，自动写到应用缓存目录 `backups/素记备份-YYYYMMDD-HHmmss.zip`，
///   再由原生 FileProvider 调起系统分享/保存面板，无需申请存储权限。
#[tauri::command]
async fn backup_export(
    app: AppHandle,
    target_path: Option<String>,
) -> Result<services::backup::BackupExportResult, AppError> {
    let cache_dir = app.path().app_cache_dir().ok();
    run_blocking(move || {
        let store = default_store()?;
        let dest = match target_path
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        {
            Some(custom) => PathBuf::from(custom),
            None => {
                let base = cache_dir.unwrap_or_else(|| store.data_dir().to_path_buf());
                let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S");
                base.join("backups").join(format!("素记备份-{stamp}.zip"))
            }
        };
        let result = services::backup::export_backup_zip(store.data_dir(), &dest)?;
        app_log::info(format!(
            "全量备份导出完成: path={}, files={}, bytes={}",
            result.path, result.file_count, result.archive_bytes
        ));
        Ok(result)
    })
    .await
}

/// v1.8.0：导出「素记长图」高清 PNG 海报。
/// - 桌面端传入系统保存对话框选定的路径；
/// - Android 端传入 `None`，自动写到 `app_cache_dir/posters/素记长图-YYYYMMDD-HHmmss.png` 并由原生分享面板保存/分享。
#[tauri::command]
async fn poster_export_png(
    app: AppHandle,
    png_base64: String,
    target_path: Option<String>,
) -> Result<String, AppError> {
    let cache_dir = app.path().app_cache_dir().ok();
    run_blocking(move || {
        use base64::Engine as _;
        let stripped = png_base64
            .trim()
            .strip_prefix("data:image/png;base64,")
            .unwrap_or(png_base64.trim());
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(stripped)
            .map_err(|e| AppError {
                code: "invalidPosterData".into(),
                message: format!("长图编码解析失败: {e}"),
                details: Default::default(),
            })?;
        let store = default_store()?;
        let dest = match target_path
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        {
            Some(custom) => PathBuf::from(custom),
            None => {
                let base = cache_dir.unwrap_or_else(|| store.data_dir().to_path_buf());
                let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S");
                base.join("posters").join(format!("素记长图-{stamp}.png"))
            }
        };
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::write(&dest, &bytes)?;
        Ok(dest.to_string_lossy().to_string())
    })
    .await
}

#[tauri::command]
async fn read_external_file(path: String) -> Result<String, AppError> {
    run_blocking(move || {
        std::fs::read_to_string(&path).map_err(|e| AppError {
            code: "io".into(),
            message: e.to_string(),
            details: Default::default(),
        })
    })
    .await
}

#[tauri::command]
async fn get_file_modified_time(path: String) -> Result<f64, AppError> {
    run_blocking(move || {
        let metadata = std::fs::metadata(&path).map_err(|e| AppError {
            code: "io".into(),
            message: e.to_string(),
            details: Default::default(),
        })?;
        let modified = metadata.modified().map_err(|e| AppError {
            code: "io".into(),
            message: e.to_string(),
            details: Default::default(),
        })?;
        let duration = modified
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default();
        Ok(duration.as_secs_f64() * 1000.0)
    })
    .await
}

#[tauri::command]
async fn save_external_file(path: String, content: String) -> Result<(), AppError> {
    run_blocking(move || {
        if let Some(parent) = PathBuf::from(&path).parent() {
            std::fs::create_dir_all(parent).map_err(|e| AppError {
                code: "io".into(),
                message: e.to_string(),
                details: Default::default(),
            })?;
        }
        std::fs::write(&path, content).map_err(|e| AppError {
            code: "io".into(),
            message: e.to_string(),
            details: Default::default(),
        })
    })
    .await
}

#[tauri::command]
async fn categories_list() -> Result<Vec<String>, AppError> {
    run_blocking(|| default_store()?.list_categories()).await
}

#[tauri::command]
async fn categories_create(
    app: AppHandle,
    window: tauri::WebviewWindow,
    name: String,
) -> Result<(), AppError> {
    run_blocking(move || default_store()?.create_category(&name)).await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(())
}

#[tauri::command]
async fn categories_rename(
    app: AppHandle,
    window: tauri::WebviewWindow,
    old_name: String,
    new_name: String,
) -> Result<(), AppError> {
    run_blocking(move || default_store()?.rename_category(&old_name, &new_name)).await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(())
}

#[tauri::command]
async fn categories_delete(
    app: AppHandle,
    window: tauri::WebviewWindow,
    name: String,
) -> Result<(), AppError> {
    run_blocking(move || default_store()?.delete_category(&name)).await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(())
}

#[tauri::command]
async fn notes_move_category(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
    category: String,
) -> Result<NoteMetadata, AppError> {
    let result =
        run_blocking(move || default_store()?.move_note_to_category(&id, &category)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(result.id.clone()),
        Some(result.updated_at),
    );
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn notes_toggle_pin(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
) -> Result<NoteMetadata, AppError> {
    let result = run_blocking(move || default_store()?.toggle_pin(&id)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(result.id.clone()),
        Some(result.updated_at),
    );
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn notes_set_tags(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
    tags: Vec<String>,
) -> Result<NoteMetadata, AppError> {
    let result = run_blocking(move || default_store()?.set_tags(&id, tags)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(result.id.clone()),
        Some(result.updated_at),
    );
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn tags_get_pinned(vault_only: bool) -> Result<Vec<String>, AppError> {
    run_blocking(move || default_store()?.get_pinned_tags(vault_only)).await
}

#[tauri::command]
async fn tags_set_pinned(
    app: AppHandle,
    window: tauri::WebviewWindow,
    tags: Vec<String>,
    vault_only: bool,
) -> Result<Vec<String>, AppError> {
    let result = run_blocking(move || default_store()?.set_pinned_tags(tags, vault_only)).await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn tags_rename(
    app: AppHandle,
    window: tauri::WebviewWindow,
    old_tag: String,
    new_tag: String,
    include_children: bool,
    vault_only: bool,
) -> Result<TagMutationResult, AppError> {
    let result = run_blocking(move || {
        default_store()?.rename_tag(&old_tag, &new_tag, include_children, vault_only)
    })
    .await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn tags_delete(
    app: AppHandle,
    window: tauri::WebviewWindow,
    tag: String,
    include_children: bool,
    vault_only: bool,
) -> Result<TagMutationResult, AppError> {
    let result =
        run_blocking(move || default_store()?.delete_tag(&tag, include_children, vault_only))
            .await?;
    emit_notes_changed(&app, Some(&window), None, None);
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn notes_set_privacy(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
    privacy: String,
) -> Result<NoteMetadata, AppError> {
    let result = run_blocking(move || default_store()?.set_privacy(&id, &privacy)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(result.id.clone()),
        Some(result.updated_at),
    );
    notify_sync_of_local_change(&app);
    Ok(result)
}

#[tauri::command]
async fn images_save(app: AppHandle, request: tauri::ipc::Request<'_>) -> Result<String, AppError> {
    // 前端以 raw payload 直传图片字节流（noteId / 扩展名走 headers），
    // 先提取 owned bytes 再转入 spawn_blocking 避免阻塞 WebView2 UI 线程。
    let tauri::ipc::InvokeBody::Raw(data) = request.body() else {
        return Err(AppError {
            code: "invalidPayload".into(),
            message: "images_save expects a raw binary payload".into(),
            details: Default::default(),
        });
    };
    let header = |name: &str| -> Result<String, AppError> {
        request
            .headers()
            .get(name)
            .and_then(|value| value.to_str().ok())
            .map(str::to_string)
            .ok_or_else(|| AppError {
                code: "invalidPayload".into(),
                message: format!("missing {name} header"),
                details: Default::default(),
            })
    };
    let note_id = header("x-note-id")?;
    let extension = header("x-image-ext")?;
    let bytes = data.clone();
    let res =
        run_blocking(move || default_store()?.save_image(&note_id, &bytes, &extension)).await?;
    notify_ocr_worker(&app);
    Ok(res)
}

/// Android WebView 的 IPC 不支持 raw binary body（`images_save` 会失败）。
/// 提供 base64 参数版本作为回退；桌面端仍走 raw payload，零拷贝更省内存。
#[tauri::command]
async fn images_save_base64(
    app: AppHandle,
    note_id: String,
    extension: String,
    data_b64: String,
) -> Result<String, AppError> {
    let res = run_blocking(move || {
        use base64::{engine::general_purpose::STANDARD, Engine as _};
        let data = STANDARD.decode(data_b64.as_bytes()).map_err(|e| AppError {
            code: "invalidPayload".into(),
            message: format!("图片数据解码失败: {e}"),
            details: Default::default(),
        })?;
        default_store()?.save_image(&note_id, &data, &extension)
    })
    .await?;
    notify_ocr_worker(&app);
    Ok(res)
}

/// v1.2.8：录音 / 音频文件写盘。Android WebView 不支持 Tauri raw payload，
/// 因此与图片一样统一走 base64 命令，桌面/Android 双端注册。
#[tauri::command]
async fn audio_save_base64(
    note_id: String,
    extension: String,
    data_b64: String,
) -> Result<String, AppError> {
    run_blocking(move || {
        use base64::{engine::general_purpose::STANDARD, Engine as _};
        let data = STANDARD.decode(data_b64.as_bytes()).map_err(|e| AppError {
            code: "invalidPayload".into(),
            message: format!("音频数据解码失败: {e}"),
            details: Default::default(),
        })?;
        default_store()?.save_audio(&note_id, &data, &extension)
    })
    .await
}

#[tauri::command]
async fn images_save_from_path(
    app: AppHandle,
    note_id: String,
    file_path: String,
) -> Result<String, AppError> {
    let res = run_blocking(move || {
        let path = PathBuf::from(&file_path);
        let extension = path
            .extension()
            .and_then(|ext| ext.to_str())
            .unwrap_or("png")
            .to_string();
        default_store()?.save_image_from_path(&note_id, &path, &extension)
    })
    .await?;
    notify_ocr_worker(&app);
    Ok(res)
}

#[tauri::command]
async fn audio_save_from_path(note_id: String, file_path: String) -> Result<String, AppError> {
    run_blocking(move || {
        let path = PathBuf::from(&file_path);
        let extension = path
            .extension()
            .and_then(|ext| ext.to_str())
            .unwrap_or("m4a")
            .to_string();
        default_store()?.save_audio_from_path(&note_id, &path, &extension)
    })
    .await
}

#[tauri::command]
async fn images_get_base_dir() -> Result<String, AppError> {
    run_blocking(|| {
        let store = default_store()?;
        store
            .data_dir()
            .to_str()
            .map(str::to_string)
            .ok_or_else(|| AppError {
                code: "path".into(),
                message: "invalid data dir path".into(),
                details: Default::default(),
            })
    })
    .await
}

#[tauri::command]
async fn images_clean_unused(note_id: String, content: String) -> Result<Vec<String>, AppError> {
    run_blocking(move || default_store()?.clean_unused_images(&note_id, &content)).await
}

#[tauri::command]
async fn images_clean_all_unused() -> Result<CleanAllUnusedImagesResult, AppError> {
    run_blocking(|| default_store()?.clean_all_unused_images()).await
}

#[cfg(target_os = "windows")]
fn enumerate_windows_fonts() -> Vec<String> {
    use std::collections::BTreeSet;
    use windows_sys::Win32::Foundation::{LPARAM, TRUE};
    use windows_sys::Win32::Graphics::Gdi::{
        EnumFontFamiliesExW, GetDC, ReleaseDC, DEFAULT_CHARSET, LOGFONTW, TEXTMETRICW,
    };

    unsafe extern "system" fn enum_font_proc(
        lpelfe: *const LOGFONTW,
        _lpntme: *const TEXTMETRICW,
        _font_type: u32,
        lparam: LPARAM,
    ) -> i32 {
        if lpelfe.is_null() || lparam == 0 {
            return TRUE;
        }
        let set = &mut *(lparam as *mut BTreeSet<String>);
        let face = &(*lpelfe).lfFaceName;
        let len = face.iter().position(|&c| c == 0).unwrap_or(face.len());
        let name = String::from_utf16_lossy(&face[..len]).trim().to_string();
        // 跳过空名称与 GDI 竖排字体（以 `@` 开头）
        if !name.is_empty() && !name.starts_with('@') {
            set.insert(name);
        }
        1
    }

    let mut fonts = BTreeSet::<String>::new();
    unsafe {
        let hdc = GetDC(std::ptr::null_mut());
        if !hdc.is_null() {
            let mut lf: LOGFONTW = std::mem::zeroed();
            lf.lfCharSet = DEFAULT_CHARSET;
            EnumFontFamiliesExW(
                hdc,
                &lf,
                Some(enum_font_proc),
                (&mut fonts as *mut BTreeSet<String>) as LPARAM,
                0,
            );
            ReleaseDC(std::ptr::null_mut(), hdc);
        }
    }
    let mut list: Vec<String> = fonts.into_iter().collect();
    list.sort_by_key(|a| a.to_lowercase());
    list
}

#[tauri::command]
async fn system_list_fonts() -> Result<Vec<String>, AppError> {
    #[cfg(target_os = "windows")]
    {
        run_blocking(|| Ok(enumerate_windows_fonts())).await
    }
    #[cfg(not(target_os = "windows"))]
    {
        Ok(Vec::new())
    }
}

#[cfg(all(test, target_os = "windows"))]
mod font_tests {
    use super::enumerate_windows_fonts;

    #[test]
    fn enumerates_windows_system_fonts_without_vertical_aliases() {
        let fonts = enumerate_windows_fonts();
        assert!(!fonts.is_empty(), "Windows 系统字体列表不应为空");
        assert!(fonts.iter().all(|f| !f.is_empty() && !f.starts_with('@')));
    }
}

/// 将前端解码后的 RGBA 像素以 raw binary payload 直接写入桌面系统剪贴板，
/// 避免 WebView2 异步读图后临时手势失效、跨域 Canvas 限制或 JSON 字节数组序列化卡顿。
#[tauri::command]
async fn images_copy_rgba(
    app: AppHandle,
    request: tauri::ipc::Request<'_>,
) -> Result<(), AppError> {
    #[cfg(target_os = "android")]
    {
        let _ = (app, request);
        Err(AppError {
            code: "unsupported".into(),
            message: "Android 端暂不支持通过桌面命令复制图片".into(),
            details: Default::default(),
        })
    }
    #[cfg(not(target_os = "android"))]
    {
        use tauri_plugin_clipboard_manager::ClipboardExt as _;
        let tauri::ipc::InvokeBody::Raw(data) = request.body() else {
            return Err(AppError {
                code: "invalidPayload".into(),
                message: "images_copy_rgba expects a raw binary payload".into(),
                details: Default::default(),
            });
        };
        let parse_dim = |name: &str| -> Result<u32, AppError> {
            let raw = request
                .headers()
                .get(name)
                .and_then(|value| value.to_str().ok())
                .ok_or_else(|| AppError {
                    code: "invalidPayload".into(),
                    message: format!("missing {name} header"),
                    details: Default::default(),
                })?;
            let dim = raw.parse::<u32>().map_err(|_| AppError {
                code: "invalidPayload".into(),
                message: format!("invalid {name} header"),
                details: Default::default(),
            })?;
            if dim == 0 || dim > 32_768 {
                return Err(AppError {
                    code: "invalidPayload".into(),
                    message: format!("out-of-range {name}: {dim}"),
                    details: Default::default(),
                });
            }
            Ok(dim)
        };
        let width = parse_dim("x-image-width")?;
        let height = parse_dim("x-image-height")?;
        let expected_len = (width as usize)
            .checked_mul(height as usize)
            .and_then(|px| px.checked_mul(4))
            .ok_or_else(|| AppError {
                code: "invalidPayload".into(),
                message: "image dimensions overflow".into(),
                details: Default::default(),
            })?;
        const MAX_CLIPBOARD_RGBA_BYTES: usize = 128 * 1024 * 1024;
        if expected_len > MAX_CLIPBOARD_RGBA_BYTES || data.len() != expected_len {
            return Err(AppError {
                code: "invalidPayload".into(),
                message: format!(
                    "RGBA buffer size mismatch or exceeds limit: got {}, expected {expected_len}",
                    data.len()
                ),
                details: Default::default(),
            });
        }
        let rgba = data.clone();
        run_blocking(move || {
            let image = tauri::image::Image::new_owned(rgba, width, height);
            app.clipboard().write_image(&image).map_err(|err| AppError {
                code: "clipboard".into(),
                message: format!("写入系统剪贴板图片失败: {err}"),
                details: Default::default(),
            })
        })
        .await
    }
}

// ===== 数据层附件命令（attachments/ 独立文件 + 原图保留 + base64 迁移）=====
// 桌面端全部走 raw binary IPC（`tauri::ipc::Request` / `tauri::ipc::Response`），
// 消除 `Array.from(Uint8Array)` 与 JSON 数字数组 4~5 倍体积膨胀及主线程解析卡顿。

fn percent_decode_header(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| input.to_string())
}

#[tauri::command]
async fn attachments_save(
    app: AppHandle,
    request: tauri::ipc::Request<'_>,
) -> Result<String, AppError> {
    let tauri::ipc::InvokeBody::Raw(data) = request.body() else {
        return Err(AppError {
            code: "invalidPayload".into(),
            message: "attachments_save expects a raw binary payload".into(),
            details: Default::default(),
        });
    };
    let extension = request
        .headers()
        .get("x-attachment-ext")
        .and_then(|v| v.to_str().ok())
        .map(percent_decode_header)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AppError {
            code: "invalidPayload".into(),
            message: "missing x-attachment-ext header".into(),
            details: Default::default(),
        })?;
    let bytes = data.clone();
    let res = run_blocking(move || default_store()?.save_attachment(&bytes, &extension)).await?;
    notify_ocr_worker(&app);
    Ok(res)
}

#[tauri::command]
async fn attachments_get(reference: String) -> Result<tauri::ipc::Response, AppError> {
    let bytes = run_blocking(move || default_store()?.get_attachment(&reference)).await?;
    Ok(tauri::ipc::Response::new(bytes))
}

#[tauri::command]
async fn attachments_save_original(request: tauri::ipc::Request<'_>) -> Result<String, AppError> {
    let tauri::ipc::InvokeBody::Raw(data) = request.body() else {
        return Err(AppError {
            code: "invalidPayload".into(),
            message: "attachments_save_original expects a raw binary payload".into(),
            details: Default::default(),
        });
    };
    let name = request
        .headers()
        .get("x-attachment-name")
        .and_then(|v| v.to_str().ok())
        .map(percent_decode_header)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AppError {
            code: "invalidPayload".into(),
            message: "missing x-attachment-name header".into(),
            details: Default::default(),
        })?;
    let bytes = data.clone();
    run_blocking(move || default_store()?.save_original_image(&name, &bytes)).await
}

#[tauri::command]
async fn attachments_restore_original(name: String) -> Result<tauri::ipc::Response, AppError> {
    let bytes = run_blocking(move || default_store()?.restore_original_image(&name)).await?;
    Ok(tauri::ipc::Response::new(bytes))
}

#[tauri::command]
async fn attachments_save_annotations(name: String, json: String) -> Result<String, AppError> {
    run_blocking(move || default_store()?.save_image_annotations(&name, &json)).await
}

#[tauri::command]
async fn attachments_load_annotations(name: String) -> Result<Option<String>, AppError> {
    run_blocking(move || default_store()?.load_image_annotations(&name)).await
}

#[tauri::command]
async fn attachments_delete_annotations(name: String) -> Result<bool, AppError> {
    run_blocking(move || default_store()?.delete_image_annotations(&name)).await
}

#[tauri::command]
async fn notes_migrate_images(
    app: AppHandle,
    window: tauri::WebviewWindow,
    id: String,
) -> Result<Note, AppError> {
    let note = run_blocking(move || default_store()?.migrate_note_images(&id)).await?;
    emit_notes_changed(
        &app,
        Some(&window),
        Some(note.id.clone()),
        Some(note.updated_at),
    );
    notify_sync_of_local_change(&app);
    Ok(note)
}

// ---------- 局域网同步命令（桌面与 Android 双端通用）----------

#[tauri::command]
fn sync_get_settings(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
) -> sync::model::SyncSettings {
    runtime.get_settings()
}

#[tauri::command]
fn sync_set_enabled(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    enabled: bool,
) -> Result<(), String> {
    runtime.set_enabled(enabled)
}

#[tauri::command]
fn sync_set_debounce(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    ms: u64,
) -> Result<(), String> {
    runtime.update_debounce(ms)
}

#[tauri::command]
fn sync_set_fallback_poll(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    secs: u64,
) -> Result<u64, String> {
    runtime.update_fallback_poll_secs(secs)
}

#[tauri::command]
fn sync_notify_resume(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    reason: Option<String>,
) -> bool {
    runtime.notify_foreground_or_network_resume(reason.as_deref().unwrap_or("foreground"))
}

/// 手动触发一轮同步并**返回结果**：前端据此显示「成功/无对端/失败原因」，
/// 不再像旧版那样点了只弹「已触发一轮同步」、实际结果只躺在日志里。
#[tauri::command]
async fn sync_trigger(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
) -> Result<sync::model::SyncResult, String> {
    Ok(runtime.trigger().await)
}

/// 已自动连接的局域网设备（无感同步的状态展示用）。
#[tauri::command]
fn sync_trusted_devices(runtime: tauri::State<'_, sync_app::SyncRuntime>) -> Vec<String> {
    runtime.trusted_devices()
}

/// 已配对设备完整摘要（ID + 自动同步的设备名 + 自定义备注名）。
#[tauri::command]
fn sync_trusted_device_infos(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
) -> Vec<transport::pairing::TrustedDeviceInfo> {
    runtime.trusted_device_infos()
}

/// 为指定已配对设备设置本地备注名（空串清除备注）。
#[tauri::command]
fn sync_rename_peer(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    peer_id: String,
    alias: String,
) -> Result<(), String> {
    runtime.rename_peer(&peer_id, &alias)
}

#[tauri::command]
fn sync_untrust_device(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    peer_id: String,
) -> Result<(), String> {
    runtime.untrust_device(&peer_id)
}

#[tauri::command]
fn sync_generate_pair_code(runtime: tauri::State<'_, sync_app::SyncRuntime>) -> String {
    runtime.generate_code()
}

/// 配对：`peerId` 可选，缺省时后端自动从局域网发现取对端真实 device_id。
/// 返回实际配对上的对端 ID，便于用户确认没有配错对象。
#[tauri::command]
async fn sync_pair(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    code: String,
    peer_id: Option<String>,
) -> Result<String, String> {
    runtime.pair(&code, peer_id.as_deref()).await
}

#[tauri::command]
fn sync_is_paired(runtime: tauri::State<'_, sync_app::SyncRuntime>) -> bool {
    runtime.is_paired()
}

#[tauri::command]
fn sync_device_id(runtime: tauri::State<'_, sync_app::SyncRuntime>) -> String {
    runtime.device_id()
}

#[tauri::command]
fn sync_device_name(runtime: tauri::State<'_, sync_app::SyncRuntime>) -> String {
    runtime.device_name()
}

#[tauri::command]
fn sync_set_device_name(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    name: String,
) -> Result<String, String> {
    runtime.set_device_name(&name)
}

#[tauri::command]
fn sync_recent_logs(
    runtime: tauri::State<'_, sync_app::SyncRuntime>,
    n: Option<usize>,
) -> Vec<sync::diag::DiagEntry> {
    runtime.recent_logs(n.unwrap_or(50))
}

// ---------- 诊断日志（供用户一键导出排障）----------

/// 前端把关键错误上报到全局应用日志（落 stderr + 内存环形缓冲）。
#[tauri::command]
fn log_error(message: String, level: Option<String>) {
    app_log::log(level.as_deref().unwrap_or("error"), &message);
}

/// 生成诊断报告：系统信息 + 数据目录 + 同步设置/日志 + 应用日志。
#[tauri::command]
async fn diagnostics_report(app: AppHandle) -> String {
    tauri::async_runtime::spawn_blocking(move || {
        let mut extra = String::new();

        // 数据目录与配置目录路径、可写性。
        match default_store() {
            Ok(store) => {
                extra.push_str(&format!("数据目录: {:?}\n", store.data_dir()));
                extra.push_str(&format!("配置目录: {:?}\n", store.config_dir()));
                let writable = store.data_dir().join(".write_test");
                let w = match std::fs::write(&writable, b"ok") {
                    Ok(_) => {
                        let _ = std::fs::remove_file(&writable);
                        "可写 ✓".to_string()
                    }
                    Err(e) => format!("不可写 ✗ ({e})"),
                };
                extra.push_str(&format!("数据目录可写性: {w}\n"));
                let notes = store
                    .data_dir()
                    .join("notes")
                    .read_dir()
                    .map(|d| d.count())
                    .unwrap_or(0);
                extra.push_str(&format!("笔记数量(文件): {notes}\n"));
            }
            Err(e) => extra.push_str(&format!("数据目录获取失败: {e}\n")),
        }

        // 同步状态与诊断日志。
        if let Some(rt) = app.try_state::<sync_app::SyncRuntime>() {
            let s = rt.get_settings();
            extra.push_str(&format!("同步开关: {}\n", s.enabled));
            extra.push_str(&format!("去抖(ms): {}\n", s.debounce_ms));
            extra.push_str(&format!(
                "低频兜底: {}\n",
                if s.fallback_poll_secs == 0 {
                    "关闭（纯事件驱动）".to_string()
                } else {
                    format!("每 {} 秒", s.fallback_poll_secs)
                }
            ));
            extra.push_str("局域网端口: UDP 17320 / TCP 17321（入站）\n");
            extra.push_str("若长期搜不到设备: 请检查 Windows 防火墙是否已放行上述端口入站\n");
            extra.push_str(&format!("已自动连接: {}\n", rt.is_paired()));
            extra.push_str(&format!("设备名称: {}\n", rt.device_name()));
            extra.push_str(&format!("设备 ID: {}\n", rt.device_id()));
            let trusted_infos = rt.trusted_device_infos();
            extra.push_str(&format!(
                "已信任设备: {}\n",
                if trusted_infos.is_empty() {
                    "（无）".to_string()
                } else {
                    trusted_infos
                        .iter()
                        .map(|p| {
                            let label = if !p.alias.is_empty() {
                                p.alias.as_str()
                            } else if !p.name.is_empty() {
                                p.name.as_str()
                            } else {
                                ""
                            };
                            if label.is_empty() {
                                p.id.clone()
                            } else {
                                format!("{label} ({})", p.id)
                            }
                        })
                        .collect::<Vec<_>>()
                        .join(", ")
                }
            ));
            extra.push_str("\n===== 同步诊断日志 =====\n");
            for e in rt.recent_logs(100) {
                extra.push_str(&format!(
                    "[{}] [{}] [{}] {}\n",
                    e.at, e.level, e.phase, e.message
                ));
            }
        }

        app_log::report(&extra)
    })
    .await
    .unwrap_or_default()
}

#[tauri::command]
async fn config_get() -> Result<AppConfig, AppError> {
    run_blocking(|| default_store()?.load_config()).await
}

#[tauri::command]
async fn copy_background_image(_app: AppHandle, source_path: String) -> Result<String, AppError> {
    run_blocking(move || {
        let source = PathBuf::from(source_path.trim());
        if !source.is_file() {
            return Err(AppError {
                code: "invalidSource".into(),
                message: "background image source not found".into(),
                details: Default::default(),
            });
        }

        let store = default_store()?;
        let dir = store.data_dir().join("backgrounds");
        fs::create_dir_all(&dir)?;

        let old_config = store.load_config()?;
        if !old_config.background_image_path.is_empty() {
            let old_path = PathBuf::from(&old_config.background_image_path);
            if old_path.starts_with(&dir) && old_path.is_file() {
                let _ = fs::remove_file(&old_path);
            }
        }

        let ext = source
            .extension()
            .and_then(|value| value.to_str())
            .filter(|value| !value.is_empty())
            .unwrap_or("png");
        let dest = dir.join(format!("bg-{}.{}", uuid::Uuid::new_v4(), ext));
        fs::copy(&source, &dest)?;

        dest.to_str().map(str::to_string).ok_or_else(|| AppError {
            code: "path".into(),
            message: "invalid destination path".into(),
            details: Default::default(),
        })
    })
    .await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn config_save(app: AppHandle, config: AppConfig) -> Result<AppConfig, AppError> {
    let store = default_store()?;
    let previous = store.load_config()?;
    desktop::apply_runtime_config(&app, &previous, &config).map_err(|error| {
        match error.downcast::<AppError>() {
            Ok(app_error) => *app_error,
            Err(error) => AppError {
                code: "desktopConfig".into(),
                message: error.to_string(),
                details: Default::default(),
            },
        }
    })?;
    let saved = store.save_config(config)?;
    let shell_changed = previous.locale != saved.locale
        || previous.close_to_tray != saved.close_to_tray
        || previous.autostart != saved.autostart
        || previous.global_shortcut != saved.global_shortcut
        || previous.toggle_visibility_shortcut != saved.toggle_visibility_shortcut;
    if shell_changed {
        if let Err(error) = desktop::refresh_shell_state(&app, &saved) {
            eprintln!("failed to refresh desktop shell state: {error}");
        }
    }
    let _ = app.emit("config-changed", &saved);
    if saved.auto_ocr_enabled {
        if let Some(ocr) = app.try_state::<ocr_win::OcrRuntime>() {
            if !previous.auto_ocr_enabled {
                ocr.reset_language_pack_check_and_scan();
            } else {
                ocr.notify_scan();
            }
        }
    }
    Ok(saved)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn config_migrate_data_dir(
    app: AppHandle,
    new_data_dir: String,
) -> Result<AppConfig, AppError> {
    let (actual_dir, config) = run_blocking(move || {
        let store = default_store()?;
        let selected = PathBuf::from(new_data_dir.trim());
        let new_store = store.switch_or_migrate_data_to(&selected)?;
        let actual_dir = new_store.data_dir().to_path_buf();
        let config = new_store.load_config()?;
        Ok((actual_dir, config))
    })
    .await?;

    let scope = app.asset_protocol_scope();
    let _ = scope.allow_directory(actual_dir.join("images"), true);
    let _ = scope.allow_directory(actual_dir.join("backgrounds"), true);
    let _ = scope.allow_directory(actual_dir.join("attachments"), true);
    let _ = scope.allow_directory(actual_dir.join("audio"), true);

    let _ = app.emit("config-changed", &config);
    Ok(config)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn global_shortcut_check(
    app: AppHandle,
    shortcut: String,
) -> Result<desktop::ShortcutCheckResult, AppError> {
    desktop::check_global_shortcut(&app, &shortcut)
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn start_shortcut_recording(app: AppHandle) -> Result<(), AppError> {
    desktop::start_shortcut_recording(&app).map_err(|error| AppError {
        code: "shortcutRecording".into(),
        message: error.to_string(),
        details: Default::default(),
    })
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn stop_shortcut_recording(app: AppHandle) -> Result<(), AppError> {
    desktop::stop_shortcut_recording(&app).map_err(|error| AppError {
        code: "shortcutRecording".into(),
        message: error.to_string(),
        details: Default::default(),
    })
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn open_notepad_window(
    app: AppHandle,
    note_id: Option<String>,
    bounds: Option<desktop::WindowBounds>,
) -> Result<String, AppError> {
    desktop::open_notepad_window(app, note_id, bounds).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn recycle_notepad_window(app: AppHandle, label: String) -> Result<(), AppError> {
    desktop::recycle_notepad_window(&app, &label)
}

/// Pre-shift the window by `(dx, dy)` logical px before starting an OS drag,
/// so a JS-side deadzone (e.g. tile double-click-to-edit) does not leave the
/// window lagging the cursor by the deadzone displacement.
#[cfg(not(target_os = "android"))]
#[tauri::command]
fn start_window_drag_with_offset(
    window: tauri::WebviewWindow,
    dx: f64,
    dy: f64,
) -> Result<(), AppError> {
    let scale = window.scale_factor().map_err(tauri_err)?;
    let pos = window.outer_position().map_err(tauri_err)?;
    let next_x = pos.x + (dx * scale).round() as i32;
    let next_y = pos.y + (dy * scale).round() as i32;
    window
        .set_position(tauri::PhysicalPosition::new(next_x, next_y))
        .map_err(tauri_err)?;
    window.start_dragging().map_err(tauri_err)?;
    Ok(())
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn open_tile_window(
    app: AppHandle,
    note_id: String,
    bounds: Option<desktop::WindowBounds>,
) -> Result<String, AppError> {
    desktop::open_tile_window(app, note_id, bounds).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn toggle_tile_window(
    app: AppHandle,
    note_id: String,
    bounds: Option<desktop::WindowBounds>,
) -> Result<bool, AppError> {
    desktop::toggle_tile_window(app, note_id, bounds).await
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
async fn open_note_in_editor(app: AppHandle, note_id: String) -> Result<(), AppError> {
    desktop::show_main_window(&app)?;
    let _ = app.emit("open-note", &note_id);
    Ok(())
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn take_startup_file() -> Option<String> {
    desktop::take_startup_file()
}

#[cfg(not(target_os = "android"))]
fn cli_version_or_help_requested() -> bool {
    env::args().any(|arg| matches!(arg.as_str(), "--version" | "-V" | "--help" | "-h"))
}

#[cfg(all(windows, not(target_os = "android")))]
fn ensure_console() {
    use windows_sys::Win32::System::Console::{AllocConsole, AttachConsole, ATTACH_PARENT_PROCESS};

    unsafe {
        if AttachConsole(ATTACH_PARENT_PROCESS) == 0 {
            let _ = AllocConsole();
        }
    }
}

#[cfg(all(not(windows), not(target_os = "android")))]
fn ensure_console() {}

#[cfg(not(target_os = "android"))]
fn flush_attached_console_stdout() {
    let _ = std::io::stdout().flush();
}

#[cfg(not(target_os = "android"))]
fn print_cli_version() {
    let _ = writeln!(std::io::stdout(), "suji {}", env!("CARGO_PKG_VERSION"));
    flush_attached_console_stdout();
}

#[cfg(not(target_os = "android"))]
fn print_cli_help() {
    let _ = writeln!(
        std::io::stdout(),
        "suji {}\nSuji - lightweight local note app\n\nUSAGE:\n    suji [OPTIONS]\n\nOPTIONS:\n    -V, --version\n            Print version\n    -h, --help\n            Print help",
        env!("CARGO_PKG_VERSION"),
    );
    flush_attached_console_stdout();
}

#[cfg(not(target_os = "android"))]
pub fn try_exit_for_cli_version_or_help() {
    if !cli_version_or_help_requested() {
        return;
    }

    ensure_console();

    let wants_version = env::args().any(|arg| arg == "--version" || arg == "-V");
    let wants_help = env::args().any(|arg| arg == "--help" || arg == "-h");

    if wants_version {
        print_cli_version();
        std::process::exit(0);
    }

    if wants_help {
        print_cli_help();
        std::process::exit(0);
    }

    std::process::exit(0);
}

#[cfg(not(target_os = "android"))]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_cli::init())
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            if let Some(file_path) = desktop::extract_file_arg(&args) {
                let _ = app.emit("open-external-file", file_path);
            }
            let _ = desktop::show_main_window(app);
        }))
        .setup(|app| {
            app_log::install_panic_hook();
            if let Ok(store) = default_store() {
                let data = store.data_dir();
                app_log::init_file_logging(data.to_path_buf());
                let scope = app.asset_protocol_scope();
                let _ = scope.allow_directory(data.join("images"), true);
                let _ = scope.allow_directory(data.join("backgrounds"), true);
                let _ = scope.allow_directory(data.join("attachments"), true);
                let _ = scope.allow_directory(data.join("audio"), true);
            }
            let updater_state = updater::UpdaterState::new(app.package_info().version.to_string());
            if let Err(error) = updater_state.initialize() {
                eprintln!("failed to initialize updater infrastructure: {error}");
            }
            app.manage(updater_state);
            // MSIX installs are updated by the Microsoft Store; the scheduler
            // must never drive in-app updates against a read-only package.
            if !updater::platform::has_package_identity() {
                updater::start_auto_check_scheduler(app.handle().clone());
            }
            // 局域网同步运行时：总开关开启时启动发现/监听并触发首轮同步。
            match sync_app::SyncRuntime::new(app.handle().clone()) {
                Ok(rt) => {
                    rt.start();
                    app.manage(rt);
                }
                Err(e) => eprintln!("failed to init sync runtime: {e}"),
            }
            let ocr_rt = ocr_win::OcrRuntime::new();
            ocr_rt.start(app.handle().clone());
            app.manage(ocr_rt);
            let mcp_rt = mcp_http::McpHttpRuntime::new();
            mcp_rt.start(app.handle().clone());
            app.manage(mcp_rt);
            desktop::setup_desktop(app)?;
            Ok(())
        })
        .on_window_event(desktop::handle_window_event)
        .invoke_handler(tauri::generate_handler![
            app_name,
            runtime_capabilities,
            system_accent_color,
            notes_list,
            notes_get,
            notes_create,
            notes_update,
            notes_delete,
            notes_trash_list,
            notes_restore,
            notes_restore_batch,
            notes_purge,
            notes_purge_batch,
            notes_trash_empty,
            notes_search,
            notes_search_v2,
            ocr_get_for_image,
            ocr_run_for_image,
            ocr_run_for_note,
            ocr_backfill_status,
            ocr_reprocess_legacy,
            snapshots_list,
            snapshots_get,
            snapshots_restore,
            mcp_get_config,
            mcp_save_config,
            mcp_get_status,
            mcp_regenerate_token,
            mcp_get_client_config,
            mcp_list_audit,
            notes_import_markdown,
            notes_export_markdown,
            backup_export,
            poster_export_png,
            notes_move_category,
            notes_toggle_pin,
            notes_set_tags,
            tags_get_pinned,
            tags_set_pinned,
            tags_rename,
            tags_delete,
            notes_set_privacy,
            read_external_file,
            save_external_file,
            get_file_modified_time,
            categories_list,
            categories_create,
            categories_rename,
            categories_delete,
            images_save,
            images_save_base64,
            audio_save_base64,
            audio_save_from_path,
            images_save_from_path,
            images_get_base_dir,
            images_clean_unused,
            images_clean_all_unused,
            images_copy_rgba,
            system_list_fonts,
            attachments_save,
            attachments_get,
            attachments_save_original,
            attachments_restore_original,
            attachments_save_annotations,
            attachments_load_annotations,
            attachments_delete_annotations,
            notes_migrate_images,
            log_error,
            diagnostics_report,
            sync_get_settings,
            sync_set_enabled,
            sync_set_debounce,
            sync_set_fallback_poll,
            sync_notify_resume,
            sync_trigger,
            sync_generate_pair_code,
            sync_pair,
            sync_is_paired,
            sync_device_id,
            sync_device_name,
            sync_set_device_name,
            sync_trusted_devices,
            sync_trusted_device_infos,
            sync_rename_peer,
            sync_untrust_device,
            sync_recent_logs,
            config_get,
            copy_background_image,
            config_save,
            config_migrate_data_dir,
            global_shortcut_check,
            start_shortcut_recording,
            stop_shortcut_recording,
            open_notepad_window,
            recycle_notepad_window,
            start_window_drag_with_offset,
            open_tile_window,
            toggle_tile_window,
            open_note_in_editor,
            updater::commands::update_status,
            updater::commands::update_settings_get,
            updater::commands::update_settings_save,
            updater::commands::update_mirror_chyan_cdk_set,
            updater::commands::update_mirror_chyan_cdk_clear,
            updater::commands::update_mirror_chyan_cdk_get,
            updater::commands::update_check,
            updater::commands::update_download,
            updater::commands::update_install,
            updater::commands::update_install_prepare_report,
            updater::commands::update_cancel,
            take_startup_file
        ])
        .build(tauri::generate_context!())
        .expect("error while building tauri application")
        .run(move |app_handle, event| {
            if let tauri::RunEvent::Exit = event {
                if let Some(mcp_rt) = app_handle.try_state::<mcp_http::McpHttpRuntime>() {
                    mcp_rt.stop();
                }
                if let Some(sync_rt) = app_handle.try_state::<sync_app::SyncRuntime>() {
                    sync_rt.stop();
                }
            }
            #[cfg(target_os = "macos")]
            if let tauri::RunEvent::Reopen {
                has_visible_windows,
                ..
            } = event
            {
                if !has_visible_windows {
                    if let Err(error) = desktop::show_main_window(app_handle) {
                        eprintln!("failed to show main window on dock click: {error}");
                    }
                }
            }
        });
}

// ---------------------------------------------------------------------------
// Android 命令兼容层
//
// 前端是同一份代码，所有 invoke("xxx") 在两端都必须能找到对应命令。
// 桌面专属能力在移动端统一返回 `unsupportedOnMobile`，而不是让 Tauri 抛
// `Command xxx not found`（后者无法区分「漏注册」与「功能本就不支持」）。
// 契约由 scripts/check-command-parity.mjs 在每次 npm run build 时强制校验。
// ---------------------------------------------------------------------------

#[cfg(target_os = "android")]
fn mobile_unsupported(feature: &str) -> AppError {
    AppError {
        code: "unsupportedOnMobile".into(),
        message: format!("{feature} is only available on desktop"),
        details: Default::default(),
    }
}

/// Android 保存设置：只落盘，不刷新桌面 shell（托盘/快捷键/多窗口）状态。
/// 命令名与桌面端 `config_save` 保持一致，前端无需为此分叉。
#[cfg(target_os = "android")]
#[tauri::command]
fn config_save(app: AppHandle, config: AppConfig) -> Result<AppConfig, AppError> {
    let saved = default_store()?.save_config(config)?;
    let _ = app.emit("config-changed", &saved);
    Ok(saved)
}

/// Android 没有「通过文件启动应用」的入口，返回 null 表示无待打开的外部文件。
#[cfg(target_os = "android")]
#[tauri::command]
fn take_startup_file() -> Option<String> {
    None
}

/// 桌面专属命令在移动端的兜底实现：命令存在，但明确告知前端该能力不可用。
/// 这些命令均不接受参数，Tauri 会忽略前端传入的多余字段。
#[cfg(target_os = "android")]
macro_rules! mobile_unsupported_commands {
    ($($name:ident),+ $(,)?) => {
        $(
            #[tauri::command]
            fn $name() -> Result<(), AppError> {
                Err(mobile_unsupported(stringify!($name)))
            }
        )+
    };
}

#[cfg(target_os = "android")]
mobile_unsupported_commands!(
    ocr_run_for_image,
    ocr_run_for_note,
    ocr_backfill_status,
    ocr_reprocess_legacy,
    mcp_get_config,
    mcp_save_config,
    mcp_get_status,
    mcp_regenerate_token,
    mcp_get_client_config,
    mcp_list_audit,
    config_migrate_data_dir,
    global_shortcut_check,
    start_shortcut_recording,
    stop_shortcut_recording,
    open_notepad_window,
    recycle_notepad_window,
    start_window_drag_with_offset,
    open_tile_window,
    toggle_tile_window,
    open_note_in_editor,
    update_status,
    update_settings_get,
    update_settings_save,
    update_mirror_chyan_cdk_set,
    update_mirror_chyan_cdk_clear,
    update_mirror_chyan_cdk_get,
    update_check,
    update_download,
    update_install,
    update_install_prepare_report,
    update_cancel,
);

#[cfg(target_os = "android")]
#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            app_log::install_panic_hook();
            // Android 上 dirs::document_dir()/current_dir() 返回的可能是只读路径，
            // 必须在任何 store/sync 初始化之前，把数据目录指向应用私有可写目录，
            // 否则 create_dir_all/write 会报 "Read-only file system (os error 30)"。
            if let Ok(data_dir) = app.path().app_data_dir() {
                let _ = std::fs::create_dir_all(&data_dir);
                std::env::set_var("SUJI_DATA_DIR", &data_dir);
                std::env::set_var("SUJI_CONFIG_DIR", data_dir.join("config"));
                app_log::init_file_logging(data_dir.clone());
                app_log::info(format!("Android 数据目录设置为: {data_dir:?}"));
            } else {
                app_log::error("Android app_data_dir() 获取失败，数据目录可能只读");
            }
            // 将笔记图片目录加入 asset 协议作用域，供前端 <img> 加载。
            match default_store() {
                Ok(store) => {
                    let data = store.data_dir();
                    app_log::info(format!("运行时数据目录: {data:?}"));
                    if let Err(e) = std::fs::create_dir_all(data.join("notes")) {
                        app_log::error(format!("创建 notes 目录失败: {e}"));
                    }
                    let scope = app.asset_protocol_scope();
                    let _ = scope.allow_directory(data.join("images"), true);
                    let _ = scope.allow_directory(data.join("backgrounds"), true);
                    let _ = scope.allow_directory(data.join("attachments"), true);
                    let _ = scope.allow_directory(data.join("audio"), true);
                }
                Err(e) => app_log::error(format!("获取 NoteStore 失败: {e}")),
            }
            // 移动端策略：打开 App 时初始化并同步一次（不常驻后台）。
            match sync_app::SyncRuntime::new(app.handle().clone()) {
                Ok(rt) => {
                    app_log::info("同步运行时初始化成功");
                    rt.start();
                    app.manage(rt);
                }
                Err(e) => app_log::error(format!("同步运行时初始化失败: {e}")),
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            app_name,
            runtime_capabilities,
            system_accent_color,
            notes_list,
            notes_get,
            notes_create,
            notes_update,
            notes_delete,
            notes_trash_list,
            notes_restore,
            notes_restore_batch,
            notes_purge,
            notes_purge_batch,
            notes_trash_empty,
            notes_search,
            notes_search_v2,
            ocr_get_for_image,
            ocr_run_for_image,
            ocr_run_for_note,
            ocr_backfill_status,
            ocr_reprocess_legacy,
            snapshots_list,
            snapshots_get,
            snapshots_restore,
            mcp_get_config,
            mcp_save_config,
            mcp_get_status,
            mcp_regenerate_token,
            mcp_get_client_config,
            mcp_list_audit,
            notes_import_markdown,
            notes_export_markdown,
            backup_export,
            poster_export_png,
            notes_move_category,
            notes_toggle_pin,
            notes_set_tags,
            tags_get_pinned,
            tags_set_pinned,
            tags_rename,
            tags_delete,
            notes_set_privacy,
            read_external_file,
            save_external_file,
            get_file_modified_time,
            categories_list,
            categories_create,
            categories_rename,
            categories_delete,
            images_save,
            images_save_base64,
            audio_save_base64,
            audio_save_from_path,
            images_save_from_path,
            images_get_base_dir,
            images_clean_unused,
            images_clean_all_unused,
            images_copy_rgba,
            system_list_fonts,
            attachments_save,
            attachments_get,
            attachments_save_original,
            attachments_restore_original,
            attachments_save_annotations,
            attachments_load_annotations,
            attachments_delete_annotations,
            notes_migrate_images,
            log_error,
            diagnostics_report,
            sync_get_settings,
            sync_set_enabled,
            sync_set_debounce,
            sync_set_fallback_poll,
            sync_notify_resume,
            sync_trigger,
            sync_generate_pair_code,
            sync_pair,
            sync_is_paired,
            sync_device_id,
            sync_device_name,
            sync_set_device_name,
            sync_trusted_devices,
            sync_trusted_device_infos,
            sync_rename_peer,
            sync_untrust_device,
            sync_recent_logs,
            config_get,
            config_save,
            copy_background_image,
            take_startup_file,
            config_migrate_data_dir,
            global_shortcut_check,
            start_shortcut_recording,
            stop_shortcut_recording,
            open_notepad_window,
            recycle_notepad_window,
            start_window_drag_with_offset,
            open_tile_window,
            toggle_tile_window,
            open_note_in_editor,
            update_status,
            update_settings_get,
            update_settings_save,
            update_mirror_chyan_cdk_set,
            update_mirror_chyan_cdk_clear,
            update_mirror_chyan_cdk_get,
            update_check,
            update_download,
            update_install,
            update_install_prepare_report,
            update_cancel
        ])
        .run(tauri::generate_context!())
        .expect("error while building tauri application");
}
