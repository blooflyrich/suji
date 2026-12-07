//! Android JNI 原生桥接层：把纯 Rust 核心引擎 `suji-core` 直接暴露给 Kotlin / Jetpack Compose。
//!
//! 特点：
//! - 进程内直接 C-ABI 调用（微秒级），零 WebView、零 JS 序列化、零 IPC 跳数；
//! - 图片/音频写入支持 `jbyteArray` 原始字节直传，彻底告别 Base64 膨胀；
//! - 启动阶段 `nativeInit` 与 `nativeStartSync` 解耦，首帧列表读盘不受局域网协议栈阻塞；
//! - Rust 同步事件（`notes-changed` / `sync-started` / `sync-progress` / `sync-peers-changed`）
//!   经 `JavaVM` 直接推送到 Kotlin `CoreEventCallback` -> `SharedFlow`。

use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use serde::Serialize;

use suji_core::app_log;
use suji_core::services::backup;
use suji_core::services::notes::{default_store, AppConfig, AppError, Note, SaveNoteRequest};
use suji_core::sync_runtime::{NoopEventSink, SyncEventSink, SyncRuntime};

struct AndroidCoreState {
    rt: tokio::runtime::Runtime,
    sync_runtime: Option<Arc<SyncRuntime>>,
    sink: Arc<dyn SyncEventSink>,
    data_dir: PathBuf,
    cache_dir: PathBuf,
}

static CORE: OnceLock<AndroidCoreState> = OnceLock::new();

struct JniEventSink {
    jvm: JavaVM,
    callback: GlobalRef,
}

impl SyncEventSink for JniEventSink {
    fn emit(&self, event: &str, payload: &str) {
        let Ok(mut env) = self.jvm.attach_current_thread_as_daemon() else {
            return;
        };
        let Ok(j_event) = env.new_string(event) else {
            return;
        };
        let Ok(j_payload) = env.new_string(payload) else {
            return;
        };
        let _ = env.call_method(
            self.callback.as_obj(),
            "onCoreEvent",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            &[JValue::Object(&j_event), JValue::Object(&j_payload)],
        );
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
    }
}

#[derive(Serialize)]
struct OkResp<T: Serialize> {
    ok: T,
}

#[derive(Serialize)]
struct ErrResp<'a> {
    err: ErrBody<'a>,
}

#[derive(Serialize)]
struct ErrBody<'a> {
    code: &'a str,
    message: &'a str,
}

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn ok_json<T: Serialize>(env: &mut JNIEnv, value: T) -> jstring {
    let s = serde_json::to_string(&OkResp { ok: value })
        .unwrap_or_else(|e| format!(r#"{{"err":{{"code":"serialize","message":"{}"}}}}"#, e));
    to_jstring(env, &s)
}

fn err_json(env: &mut JNIEnv, code: &str, message: &str) -> jstring {
    let s = serde_json::to_string(&ErrResp {
        err: ErrBody { code, message },
    })
    .unwrap_or_else(|_| {
        r#"{"err":{"code":"internal","message":"serialization failed"}}"#.to_string()
    });
    to_jstring(env, &s)
}

fn app_result_json<T: Serialize>(env: &mut JNIEnv, res: Result<T, AppError>) -> jstring {
    match res {
        Ok(v) => ok_json(env, v),
        Err(e) => err_json(env, &e.code, &e.message),
    }
}

fn str_result_json<T: Serialize>(env: &mut JNIEnv, res: Result<T, String>) -> jstring {
    match res {
        Ok(v) => ok_json(env, v),
        Err(e) => err_json(env, "syncError", &e),
    }
}

fn get_string(env: &mut JNIEnv, js: &JString) -> Result<String, AppError> {
    env.get_string(js)
        .map(Into::into)
        .map_err(|e| AppError::new("jni", format!("invalid string argument: {e}")))
}

fn notify_changed() {
    if let Some(core) = CORE.get() {
        core.sink.emit("notes-changed", "");
        if let Some(rt) = &core.sync_runtime {
            rt.notify_local_change();
        }
    }
}

fn get_note_with_migration(id: &str) -> Result<Note, AppError> {
    let store = default_store()?;
    let note = store.read_note(id)?;
    if suji_core::services::notes::needs_image_migration(&note.kind, &note.content) {
        if let Ok(migrated) = store.migrate_note_images_from_note(note.clone()) {
            return Ok(migrated);
        }
    }
    Ok(note)
}

// =========================================================================
// 生命周期初始化
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeInit(
    mut env: JNIEnv,
    _cls: JClass,
    data_dir_j: JString,
    cache_dir_j: JString,
    device_model_j: JString,
    callback_obj: JObject,
) -> jstring {
    if CORE.get().is_some() {
        return ok_json(&mut env, true);
    }

    let data_dir_str = match get_string(&mut env, &data_dir_j) {
        Ok(s) => s,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let cache_dir_str = match get_string(&mut env, &cache_dir_j) {
        Ok(s) => s,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let device_model = get_string(&mut env, &device_model_j).unwrap_or_default();

    let data_dir = PathBuf::from(&data_dir_str);
    let cache_dir = PathBuf::from(&cache_dir_str);
    let _ = std::fs::create_dir_all(&data_dir);
    let _ = std::fs::create_dir_all(data_dir.join("notes"));
    let _ = std::fs::create_dir_all(data_dir.join("config"));
    let _ = std::fs::create_dir_all(data_dir.join("sync"));

    // 与旧版 v3.2.2 完全一致的数据目录布局（/data/user/0/com.suji.notes）
    std::env::set_var("SUJI_DATA_DIR", &data_dir);
    std::env::set_var("SUJI_CONFIG_DIR", data_dir.join("config"));

    app_log::install_panic_hook();
    app_log::init_file_logging(data_dir.clone());
    app_log::info(format!("Android 原生核心初始化完成: data_dir={data_dir:?}"));

    if !device_model.trim().is_empty() {
        let _ = std::fs::write(
            data_dir.join("sync").join("local-device-model.txt"),
            device_model.trim(),
        );
    }

    let sink: Arc<dyn SyncEventSink> = if !callback_obj.is_null() {
        match (env.get_java_vm(), env.new_global_ref(&callback_obj)) {
            (Ok(jvm), Ok(callback)) => Arc::new(JniEventSink { jvm, callback }),
            _ => Arc::new(NoopEventSink),
        }
    } else {
        Arc::new(NoopEventSink)
    };

    let rt = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("suji-core-io")
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => return err_json(&mut env, "runtime", &format!("tokio init failed: {e}")),
    };

    let sync_runtime = match SyncRuntime::new(sink.clone(), rt.handle().clone()) {
        Ok(sr) => Some(Arc::new(sr)),
        Err(e) => {
            app_log::error(format!("SyncRuntime 初始化失败: {e}"));
            None
        }
    };

    let _ = CORE.set(AndroidCoreState {
        rt,
        sync_runtime,
        sink,
        data_dir,
        cache_dir,
    });

    ok_json(&mut env, true)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeStartSync(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    if let Some(core) = CORE.get() {
        if let Some(sr) = &core.sync_runtime {
            sr.start();
            return ok_json(&mut env, true);
        }
    }
    err_json(
        &mut env,
        "notInitialized",
        "core or sync runtime not initialized",
    )
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeDataDir(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let dir = CORE
        .get()
        .map(|c| c.data_dir.to_string_lossy().to_string())
        .or_else(|| {
            default_store()
                .ok()
                .map(|s| s.data_dir().to_string_lossy().to_string())
        })
        .unwrap_or_default();
    to_jstring(&mut env, &dir)
}

// =========================================================================
// 笔记 CRUD / 回收站 / 搜索 / 标签 / 置顶 / 隐私
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesList(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = default_store().and_then(|s| s.list_notes());
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesGet(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
) -> jstring {
    let res = get_string(&mut env, &id_j).and_then(|id| get_note_with_migration(&id));
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesCreate(
    mut env: JNIEnv,
    _cls: JClass,
    req_json_j: JString,
) -> jstring {
    let res = get_string(&mut env, &req_json_j)
        .and_then(|raw| serde_json::from_str::<SaveNoteRequest>(&raw).map_err(AppError::from))
        .and_then(|req| default_store()?.create_note(req));
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesUpdate(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
    req_json_j: JString,
) -> jstring {
    let res = (|| -> Result<Note, AppError> {
        let id = get_string(&mut env, &id_j)?;
        let raw = get_string(&mut env, &req_json_j)?;
        let req: SaveNoteRequest = serde_json::from_str(&raw)?;
        default_store()?.update_note(&id, req)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesDelete(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
) -> jstring {
    let res = get_string(&mut env, &id_j).and_then(|id| default_store()?.soft_delete_note(&id));
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res.map(|_| true))
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesTrashList(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = default_store().and_then(|s| s.list_trash_notes());
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesRestore(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
) -> jstring {
    let res = get_string(&mut env, &id_j).and_then(|id| default_store()?.restore_note(&id));
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res.map(|_| true))
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesRestoreBatch(
    mut env: JNIEnv,
    _cls: JClass,
    ids_json_j: JString,
) -> jstring {
    let res = get_string(&mut env, &ids_json_j)
        .and_then(|raw| serde_json::from_str::<Vec<String>>(&raw).map_err(AppError::from))
        .and_then(|ids| default_store()?.restore_notes_batch(&ids));
    if matches!(res, Ok(n) if n > 0) {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesPurge(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
) -> jstring {
    let res = (|| -> Result<bool, AppError> {
        let id = get_string(&mut env, &id_j)?;
        let store = default_store()?;
        store.delete_note(&id)?;
        suji_core::record_local_deletion(&store, &id);
        Ok(true)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesPurgeBatch(
    mut env: JNIEnv,
    _cls: JClass,
    ids_json_j: JString,
) -> jstring {
    let res = (|| -> Result<usize, AppError> {
        let raw = get_string(&mut env, &ids_json_j)?;
        let ids: Vec<String> = serde_json::from_str(&raw)?;
        let store = default_store()?;
        let purged = store.delete_notes_batch(&ids)?;
        if !purged.is_empty() {
            suji_core::record_local_deletions(&store, &purged);
        }
        Ok(purged.len())
    })();
    if matches!(res, Ok(n) if n > 0) {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesTrashEmpty(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = (|| -> Result<usize, AppError> {
        let store = default_store()?;
        let purged = store.empty_trash()?;
        if !purged.is_empty() {
            suji_core::record_local_deletions(&store, &purged);
        }
        Ok(purged.len())
    })();
    if matches!(res, Ok(n) if n > 0) {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesSearch(
    mut env: JNIEnv,
    _cls: JClass,
    query_j: JString,
) -> jstring {
    let res = get_string(&mut env, &query_j).and_then(|q| default_store()?.search_notes(&q));
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesMoveCategory(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
    category_j: JString,
) -> jstring {
    let res = (|| {
        let id = get_string(&mut env, &id_j)?;
        let cat = get_string(&mut env, &category_j)?;
        default_store()?.move_note_to_category(&id, &cat)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesTogglePin(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
) -> jstring {
    let res = get_string(&mut env, &id_j).and_then(|id| default_store()?.toggle_pin(&id));
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesSetTags(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
    tags_json_j: JString,
) -> jstring {
    let res = (|| {
        let id = get_string(&mut env, &id_j)?;
        let raw = get_string(&mut env, &tags_json_j)?;
        let tags: Vec<String> = serde_json::from_str(&raw)?;
        default_store()?.set_tags(&id, tags)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeTagsGetPinned(
    mut env: JNIEnv,
    _cls: JClass,
    vault_only: jboolean,
) -> jstring {
    let res = default_store().and_then(|s| s.get_pinned_tags(vault_only != JNI_FALSE));
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeTagsSetPinned(
    mut env: JNIEnv,
    _cls: JClass,
    tags_json_j: JString,
    vault_only: jboolean,
) -> jstring {
    let res = (|| {
        let raw = get_string(&mut env, &tags_json_j)?;
        let tags: Vec<String> = serde_json::from_str(&raw)?;
        default_store()?.set_pinned_tags(tags, vault_only != JNI_FALSE)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeTagsRename(
    mut env: JNIEnv,
    _cls: JClass,
    old_tag_j: JString,
    new_tag_j: JString,
    include_children: jboolean,
    vault_only: jboolean,
) -> jstring {
    let res = (|| {
        let old_tag = get_string(&mut env, &old_tag_j)?;
        let new_tag = get_string(&mut env, &new_tag_j)?;
        default_store()?.rename_tag(
            &old_tag,
            &new_tag,
            include_children != JNI_FALSE,
            vault_only != JNI_FALSE,
        )
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeTagsDelete(
    mut env: JNIEnv,
    _cls: JClass,
    tag_j: JString,
    include_children: jboolean,
    vault_only: jboolean,
) -> jstring {
    let res = (|| {
        let tag = get_string(&mut env, &tag_j)?;
        default_store()?.delete_tag(&tag, include_children != JNI_FALSE, vault_only != JNI_FALSE)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesSetPrivacy(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
    privacy_j: JString,
) -> jstring {
    let res = (|| {
        let id = get_string(&mut env, &id_j)?;
        let privacy = get_string(&mut env, &privacy_j)?;
        default_store()?.set_privacy(&id, &privacy)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesImportMarkdown(
    mut env: JNIEnv,
    _cls: JClass,
    path_j: JString,
    category_j: JString,
) -> jstring {
    let res = (|| {
        let path = get_string(&mut env, &path_j)?;
        let cat = get_string(&mut env, &category_j)?;
        default_store()?.import_markdown_file(&PathBuf::from(path), &cat)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeNotesExportMarkdown(
    mut env: JNIEnv,
    _cls: JClass,
    id_j: JString,
    path_j: JString,
) -> jstring {
    let res = (|| {
        let id = get_string(&mut env, &id_j)?;
        let path = get_string(&mut env, &path_j)?;
        default_store()?.export_markdown_file(&id, &PathBuf::from(path))
    })();
    app_result_json(&mut env, res.map(|_| true))
}

// =========================================================================
// 分类管理
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeCategoriesList(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = default_store().and_then(|s| s.list_categories());
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeCategoriesCreate(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jstring {
    let res = get_string(&mut env, &name_j).and_then(|n| default_store()?.create_category(&n));
    if res.is_ok() {
        if let Some(core) = CORE.get() {
            core.sink.emit("notes-changed", "");
        }
    }
    app_result_json(&mut env, res.map(|_| true))
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeCategoriesRename(
    mut env: JNIEnv,
    _cls: JClass,
    old_j: JString,
    new_j: JString,
) -> jstring {
    let res = (|| {
        let old_name = get_string(&mut env, &old_j)?;
        let new_name = get_string(&mut env, &new_j)?;
        default_store()?.rename_category(&old_name, &new_name)
    })();
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res.map(|_| true))
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeCategoriesDelete(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jstring {
    let res = get_string(&mut env, &name_j).and_then(|n| default_store()?.delete_category(&n));
    if res.is_ok() {
        notify_changed();
    }
    app_result_json(&mut env, res.map(|_| true))
}

// =========================================================================
// 媒体与附件（零 Base64 直传 ByteArray / 路径）
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeImagesSaveBytes(
    mut env: JNIEnv,
    _cls: JClass,
    note_id_j: JString,
    ext_j: JString,
    bytes_j: JByteArray,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let note_id = get_string(&mut env, &note_id_j)?;
        let ext = get_string(&mut env, &ext_j)?;
        let bytes = env
            .convert_byte_array(&bytes_j)
            .map_err(|e| AppError::new("jni", format!("byte array failed: {e}")))?;
        default_store()?.save_image(&note_id, &bytes, &ext)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeImagesSaveFromPath(
    mut env: JNIEnv,
    _cls: JClass,
    note_id_j: JString,
    path_j: JString,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let note_id = get_string(&mut env, &note_id_j)?;
        let file_path = get_string(&mut env, &path_j)?;
        let path = PathBuf::from(&file_path);
        let ext = path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("png")
            .to_string();
        default_store()?.save_image_from_path(&note_id, &path, &ext)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeImagesCleanUnused(
    mut env: JNIEnv,
    _cls: JClass,
    note_id_j: JString,
    content_j: JString,
) -> jstring {
    let res = (|| {
        let note_id = get_string(&mut env, &note_id_j)?;
        let content = get_string(&mut env, &content_j)?;
        default_store()?.clean_unused_images(&note_id, &content)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeImagesCleanAllUnused(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = (|| default_store()?.clean_all_unused_images())();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAudioSaveBytes(
    mut env: JNIEnv,
    _cls: JClass,
    note_id_j: JString,
    ext_j: JString,
    bytes_j: JByteArray,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let note_id = get_string(&mut env, &note_id_j)?;
        let ext = get_string(&mut env, &ext_j)?;
        let bytes = env
            .convert_byte_array(&bytes_j)
            .map_err(|e| AppError::new("jni", format!("byte array failed: {e}")))?;
        default_store()?.save_audio(&note_id, &bytes, &ext)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAudioSaveFromPath(
    mut env: JNIEnv,
    _cls: JClass,
    note_id_j: JString,
    path_j: JString,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let note_id = get_string(&mut env, &note_id_j)?;
        let file_path = get_string(&mut env, &path_j)?;
        let path = PathBuf::from(&file_path);
        let ext = path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("m4a")
            .to_string();
        default_store()?.save_audio_from_path(&note_id, &path, &ext)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAttachmentsSaveOriginal(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
    bytes_j: JByteArray,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let name = get_string(&mut env, &name_j)?;
        let bytes = env
            .convert_byte_array(&bytes_j)
            .map_err(|e| AppError::new("jni", format!("byte array failed: {e}")))?;
        default_store()?.save_original_image(&name, &bytes)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAttachmentsRestoreOriginal(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jbyteArray {
    let Ok(name) = get_string(&mut env, &name_j) else {
        return std::ptr::null_mut();
    };
    let Ok(store) = default_store() else {
        return std::ptr::null_mut();
    };
    let Ok(bytes) = store.restore_original_image(&name) else {
        return std::ptr::null_mut();
    };
    env.byte_array_from_slice(&bytes)
        .map(|arr| arr.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAttachmentsSaveAnnotations(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
    json_j: JString,
) -> jstring {
    let res = (|| -> Result<String, AppError> {
        let name = get_string(&mut env, &name_j)?;
        let json = get_string(&mut env, &json_j)?;
        default_store()?.save_image_annotations(&name, &json)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAttachmentsLoadAnnotations(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jstring {
    let Ok(name) = get_string(&mut env, &name_j) else {
        return std::ptr::null_mut();
    };
    let Ok(store) = default_store() else {
        return std::ptr::null_mut();
    };
    let Ok(Some(json)) = store.load_image_annotations(&name) else {
        return std::ptr::null_mut();
    };
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeAttachmentsDeleteAnnotations(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jstring {
    let res = (|| -> Result<bool, AppError> {
        let name = get_string(&mut env, &name_j)?;
        default_store()?.delete_image_annotations(&name)
    })();
    app_result_json(&mut env, res)
}

// =========================================================================
// 备份与配置
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeBackupExport(
    mut env: JNIEnv,
    _cls: JClass,
    dest_path_j: JString,
) -> jstring {
    let res = (|| -> Result<backup::BackupExportResult, AppError> {
        let store = default_store()?;
        let custom = get_string(&mut env, &dest_path_j).unwrap_or_default();
        let dest = if !custom.trim().is_empty() {
            PathBuf::from(custom.trim())
        } else {
            let base = CORE
                .get()
                .map(|c| c.cache_dir.clone())
                .unwrap_or_else(|| store.data_dir().to_path_buf());
            let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S");
            base.join("backups").join(format!("素记备份-{stamp}.zip"))
        };
        backup::export_backup_zip(store.data_dir(), &dest)
    })();
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeConfigGet(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = default_store().and_then(|s| s.load_config());
    app_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeConfigSave(
    mut env: JNIEnv,
    _cls: JClass,
    config_json_j: JString,
) -> jstring {
    let res = get_string(&mut env, &config_json_j)
        .and_then(|raw| serde_json::from_str::<AppConfig>(&raw).map_err(AppError::from))
        .and_then(|cfg| default_store()?.save_config(cfg));
    app_result_json(&mut env, res)
}

// =========================================================================
// 局域网 P2P 加密同步
// =========================================================================

fn with_sync<T, F>(f: F) -> Result<T, String>
where
    F: FnOnce(&AndroidCoreState, &SyncRuntime) -> Result<T, String>,
{
    let core = CORE.get().ok_or_else(|| "核心引擎尚未初始化".to_string())?;
    let sr = core
        .sync_runtime
        .as_ref()
        .ok_or_else(|| "同步引擎尚未初始化".to_string())?;
    f(core, sr)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncGetSettings(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = with_sync(|_, sr| Ok(sr.get_settings()));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncSetEnabled(
    mut env: JNIEnv,
    _cls: JClass,
    enabled: jboolean,
) -> jstring {
    let res = with_sync(|_, sr| sr.set_enabled(enabled == JNI_TRUE).map(|_| true));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncSetDebounce(
    mut env: JNIEnv,
    _cls: JClass,
    ms: jlong,
) -> jstring {
    let res = with_sync(|_, sr| sr.update_debounce(ms.max(200) as u64).map(|_| true));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncSetFallbackPoll(
    mut env: JNIEnv,
    _cls: JClass,
    secs: jlong,
) -> jstring {
    let res = with_sync(|_, sr| sr.update_fallback_poll_secs(secs.max(0) as u64));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncNotifyResume(
    mut env: JNIEnv,
    _cls: JClass,
    reason_j: JString,
) -> jstring {
    let reason = get_string(&mut env, &reason_j).unwrap_or_else(|_| "foreground".into());
    let res = with_sync(|_, sr| Ok(sr.notify_foreground_or_network_resume(&reason)));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncTrigger(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = with_sync(|core, sr| Ok(core.rt.block_on(sr.trigger())));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncGeneratePairCode(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = with_sync(|_, sr| Ok(sr.generate_code()));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncPair(
    mut env: JNIEnv,
    _cls: JClass,
    code_j: JString,
) -> jstring {
    let code = match get_string(&mut env, &code_j) {
        Ok(c) => c,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let res = with_sync(|core, sr| core.rt.block_on(sr.pair(&code, None)));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncIsPaired(
    _env: JNIEnv,
    _cls: JClass,
) -> jboolean {
    let paired = with_sync(|_, sr| Ok(sr.is_paired())).unwrap_or(false);
    if paired {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncDeviceId(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let id = with_sync(|_, sr| Ok(sr.device_id())).unwrap_or_default();
    to_jstring(&mut env, &id)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncDeviceName(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let name = with_sync(|_, sr| Ok(sr.device_name())).unwrap_or_default();
    to_jstring(&mut env, &name)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncSetDeviceName(
    mut env: JNIEnv,
    _cls: JClass,
    name_j: JString,
) -> jstring {
    let name = match get_string(&mut env, &name_j) {
        Ok(n) => n,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let res = with_sync(|_, sr| sr.set_device_name(&name));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncTrustedDeviceInfos(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let res = with_sync(|_, sr| Ok(sr.trusted_device_infos()));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncRenamePeer(
    mut env: JNIEnv,
    _cls: JClass,
    peer_id_j: JString,
    alias_j: JString,
) -> jstring {
    let peer_id = match get_string(&mut env, &peer_id_j) {
        Ok(v) => v,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let alias = match get_string(&mut env, &alias_j) {
        Ok(v) => v,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let res = with_sync(|_, sr| sr.rename_peer(&peer_id, &alias).map(|_| true));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncUntrustDevice(
    mut env: JNIEnv,
    _cls: JClass,
    peer_id_j: JString,
) -> jstring {
    let peer_id = match get_string(&mut env, &peer_id_j) {
        Ok(v) => v,
        Err(e) => return err_json(&mut env, &e.code, &e.message),
    };
    let res = with_sync(|_, sr| sr.untrust_device(&peer_id).map(|_| true));
    str_result_json(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeSyncRecentLogs(
    mut env: JNIEnv,
    _cls: JClass,
    limit: jint,
) -> jstring {
    let n = limit.clamp(1, 200) as usize;
    let res = with_sync(|_, sr| Ok(sr.recent_logs(n)));
    str_result_json(&mut env, res)
}

// =========================================================================
// 日志与诊断报告
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeLog(
    mut env: JNIEnv,
    _cls: JClass,
    level_j: JString,
    msg_j: JString,
) {
    let level = get_string(&mut env, &level_j).unwrap_or_else(|_| "info".into());
    let msg = get_string(&mut env, &msg_j).unwrap_or_default();
    if !msg.is_empty() {
        app_log::log(&level, &msg);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suji_notes_core_SujiBridge_nativeDiagnosticsReport(
    mut env: JNIEnv,
    _cls: JClass,
) -> jstring {
    let mut extra = String::new();
    extra.push_str("运行架构: Android Pure Native (Jetpack Compose + suji-core JNI)\n");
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
    if let Some(core) = CORE.get() {
        if let Some(sr) = &core.sync_runtime {
            let s = sr.get_settings();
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
            extra.push_str(&format!("已自动连接: {}\n", sr.is_paired()));
            extra.push_str(&format!("设备名称: {}\n", sr.device_name()));
            extra.push_str(&format!("设备 ID: {}\n", sr.device_id()));
            extra.push_str("\n===== 同步诊断日志 =====\n");
            for e in sr.recent_logs(100) {
                extra.push_str(&format!(
                    "[{}] [{}] [{}] {}\n",
                    e.at, e.level, e.phase, e.message
                ));
            }
        }
    }
    let report = app_log::report(&extra);
    to_jstring(&mut env, &report)
}
