//! Windows 离线图片 OCR 引擎与低优先级后台识别队列（`Windows.Media.Ocr`）。
//!
//! 约束：
//! - 100% 本地离线调用 WinRT `Windows.Media.Ocr`，零云端请求；
//! - 超长竖屏截图自动按 `OcrEngine::MaxImageDimension()` 等比缩放后再送入识别，防止识别失败；
//! - 识别结果经过中文字符间多余空格清洗后写入 `attachments/ocr/<sha256>.json`，
//!   并触发 `SyncRuntime::notify_local_change()` 回流至局域网已配对设备；
//! - 缺失简体中文 OCR 语言包时返回明确错误码 `ocrLanguagePackMissing` 并暂停后台重试。

use std::collections::HashSet;
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering},
    Arc, Condvar, Mutex,
};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use suji_core::app_log;
use suji_core::data::sidecars::{OcrLineBox, OcrSidecarV1, OCR_SIDECAR_SCHEMA_VERSION};
use suji_core::ocr_pipeline::RAPID_OCR_ENGINE_ID;
use suji_core::services::notes::{default_store, AppError};
use tauri::{AppHandle, Emitter, Manager};

const MAX_OCR_IMAGE_BYTES: usize = 50 * 1024 * 1024;
const STARTUP_SCAN_DELAY: Duration = Duration::from_secs(3);
const BETWEEN_IMAGE_SLEEP: Duration = Duration::from_millis(300);
const BATCH_LIMIT: usize = 64;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OcrBackfillStatus {
    pub supported: bool,
    pub enabled: bool,
    pub running: bool,
    pub total_images: usize,
    pub completed_images: usize,
    pub pending_images: usize,
    pub session_processed: usize,
    pub session_failed: usize,
    pub language_pack_missing: bool,
    pub available_languages: Vec<String>,
    pub last_error: Option<String>,
    #[serde(default)]
    pub active_engine: String,
    #[serde(default)]
    pub rapid_ocr_ready: bool,
    #[serde(default)]
    pub rapid_ocr_model_version: String,
    #[serde(default)]
    pub legacy_engine_images: usize,
    #[serde(default)]
    pub reprocessing_legacy: bool,
}

fn is_cjk_or_cjk_punct(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3000..=0x303F   // CJK 标点符号
            | 0x3400..=0x4DBF // CJK 扩展 A
            | 0x4E00..=0x9FFF // CJK 基本汉字
            | 0xF900..=0xFAFF // CJK 兼容汉字
            | 0xFF00..=0xFFEF // 全角 ASCII/标点
    )
}

/// 清洗 WinRT `OcrLine::Text()` 在连续汉字间插入的半角空格（保留英文单词与数字间距）。
pub fn normalize_winrt_ocr_line(raw: &str) -> String {
    let chars: Vec<char> = raw.chars().collect();
    let mut out = String::with_capacity(raw.len());
    let mut i = 0usize;
    let mut prev_non_space: Option<char> = None;

    while i < chars.len() {
        let ch = chars[i];
        if ch.is_whitespace() {
            let mut j = i + 1;
            while j < chars.len() && chars[j].is_whitespace() {
                j += 1;
            }
            let next_non_space = chars.get(j).copied();
            if let (Some(prev), Some(next)) = (prev_non_space, next_non_space) {
                if !(is_cjk_or_cjk_punct(prev) && is_cjk_or_cjk_punct(next)) {
                    out.push(' ');
                }
            }
            i = j;
            continue;
        }
        out.push(ch);
        prev_non_space = Some(ch);
        i += 1;
    }

    out.trim().to_string()
}

#[cfg(target_os = "windows")]
mod winrt_impl {
    use super::*;
    use chrono::Utc;
    use windows::core::Interface;
    use windows::Globalization::Language;
    use windows::Graphics::Imaging::{
        BitmapAlphaMode, BitmapDecoder, BitmapInterpolationMode, BitmapPixelFormat,
        BitmapTransform, ColorManagementMode, ExifOrientationMode,
    };
    use windows::Media::Ocr::OcrEngine;
    use windows::Storage::Streams::{DataWriter, IOutputStream, InMemoryRandomAccessStream};

    struct ComInitGuard {
        should_uninit: bool,
    }

    impl ComInitGuard {
        fn enter() -> Self {
            static MTA_ANCHOR: std::sync::Once = std::sync::Once::new();
            MTA_ANCHOR.call_once(|| {
                #[link(name = "ole32")]
                extern "system" {
                    fn CoIncrementMTAUsage(p_cookie: *mut *mut core::ffi::c_void) -> i32;
                }
                let mut cookie: *mut core::ffi::c_void = core::ptr::null_mut();
                unsafe {
                    let _ = CoIncrementMTAUsage(&mut cookie);
                }
            });
            #[link(name = "ole32")]
            extern "system" {
                fn CoInitializeEx(pv_reserved: *mut core::ffi::c_void, dw_co_init: u32) -> i32;
            }
            const COINIT_MULTITHREADED: u32 = 0x0;
            const S_OK: i32 = 0;
            const S_FALSE: i32 = 1;
            let hr = unsafe { CoInitializeEx(core::ptr::null_mut(), COINIT_MULTITHREADED) };
            Self {
                should_uninit: hr == S_OK || hr == S_FALSE,
            }
        }
    }

    impl Drop for ComInitGuard {
        fn drop(&mut self) {
            #[link(name = "ole32")]
            extern "system" {
                fn CoUninitialize();
            }
            if self.should_uninit {
                unsafe { CoUninitialize() };
            }
        }
    }

    pub fn list_available_ocr_languages() -> Vec<String> {
        let _com = ComInitGuard::enter();
        let Ok(langs) = OcrEngine::AvailableRecognizerLanguages() else {
            return Vec::new();
        };
        let mut out = Vec::new();
        let count = langs.Size().unwrap_or(0);
        for i in 0..count {
            if let Ok(lang) = langs.GetAt(i) {
                if let Ok(tag) = lang.LanguageTag() {
                    let s = tag.to_string();
                    if !s.is_empty() {
                        out.push(s);
                    }
                }
            }
        }
        out
    }

    fn select_chinese_ocr_engine() -> Result<(OcrEngine, String), AppError> {
        let tags = list_available_ocr_languages();
        let preferred = ["zh-hans-cn", "zh-hans", "zh-cn"];
        let selected_tag = preferred
            .iter()
            .find_map(|p| tags.iter().find(|t| t.eq_ignore_ascii_case(p)).cloned())
            .or_else(|| {
                tags.iter()
                    .find(|t| t.to_ascii_lowercase().starts_with("zh-"))
                    .cloned()
            });

        let Some(tag) = selected_tag else {
            return Err(AppError::new(
                "ocrLanguagePackMissing",
                "系统未安装简体中文 OCR 语言包，请在 Windows「设置 → 时间和语言 → 语言和区域」中添加简体中文语言功能后重试",
            ));
        };

        let lang = Language::CreateLanguage(&windows::core::HSTRING::from(&tag))
            .map_err(|e| AppError::new("ocrEngineInit", format!("创建中文语言实例失败: {e}")))?;
        let engine = OcrEngine::TryCreateFromLanguage(&lang).map_err(|e| {
            AppError::new(
                "ocrLanguagePackMissing",
                format!("无法初始化中文 OCR 引擎 ({tag}): {e}"),
            )
        })?;
        Ok((engine, tag))
    }

    fn win_err(stage: &str, err: windows::core::Error) -> AppError {
        AppError::new("ocrFailed", format!("{stage}: {err}"))
    }

    pub fn recognize_image_bytes(
        bytes: &[u8],
        media_sha256: &str,
        device_id: &str,
    ) -> Result<OcrSidecarV1, AppError> {
        if bytes.is_empty() {
            return Err(AppError::new("ocrInvalidImage", "图片文件为空"));
        }
        if bytes.len() > MAX_OCR_IMAGE_BYTES {
            return Err(AppError::new("ocrImageTooLarge", "图片超过 50 MB OCR 上限"));
        }

        let _com = ComInitGuard::enter();
        let (engine, language) = select_chinese_ocr_engine()?;

        let stream = InMemoryRandomAccessStream::new().map_err(|e| win_err("创建内存流失败", e))?;
        let out_stream: IOutputStream = stream
            .cast()
            .map_err(|e| win_err("转换内存输出流失败", e))?;
        let writer = DataWriter::CreateDataWriter(&out_stream)
            .map_err(|e| win_err("创建流写入器失败", e))?;
        writer
            .WriteBytes(bytes)
            .map_err(|e| win_err("写入图片字节失败", e))?;
        writer
            .StoreAsync()
            .map_err(|e| win_err("提交图片字节失败", e))?
            .get()
            .map_err(|e| win_err("等待流存储失败", e))?;
        writer
            .FlushAsync()
            .map_err(|e| win_err("刷新流失败", e))?
            .get()
            .map_err(|e| win_err("等待流刷新失败", e))?;
        let _ = writer
            .DetachStream()
            .map_err(|e| win_err("分离内存流失败", e))?;
        stream.Seek(0).map_err(|e| win_err("重置流偏移失败", e))?;

        let decoder = BitmapDecoder::CreateAsync(&stream)
            .map_err(|e| win_err("创建图像解码器失败", e))?
            .get()
            .map_err(|e| win_err("解码图像失败", e))?;

        // WinRT WIC BitmapTransform 在 ExifOrientationMode 之前执行，须使用未旋转前的 PixelWidth/Height
        let raw_w = decoder
            .PixelWidth()
            .map_err(|e| win_err("读取图像宽度失败", e))?;
        let raw_h = decoder
            .PixelHeight()
            .map_err(|e| win_err("读取图像高度失败", e))?;
        let max_dim = OcrEngine::MaxImageDimension().unwrap_or(2600).max(512);

        let transform = BitmapTransform::new().map_err(|e| win_err("创建图像变换失败", e))?;
        if raw_w > max_dim || raw_h > max_dim {
            let longest = raw_w.max(raw_h) as f64;
            let scale = (max_dim as f64) / longest;
            let scaled_w = ((raw_w as f64) * scale).round().max(1.0) as u32;
            let scaled_h = ((raw_h as f64) * scale).round().max(1.0) as u32;
            transform
                .SetScaledWidth(scaled_w)
                .map_err(|e| win_err("设置缩放宽度失败", e))?;
            transform
                .SetScaledHeight(scaled_h)
                .map_err(|e| win_err("设置缩放高度失败", e))?;
            transform
                .SetInterpolationMode(BitmapInterpolationMode::Fant)
                .map_err(|e| win_err("设置缩放插值失败", e))?;
        }

        let bitmap = decoder
            .GetSoftwareBitmapTransformedAsync(
                BitmapPixelFormat::Bgra8,
                BitmapAlphaMode::Premultiplied,
                &transform,
                ExifOrientationMode::RespectExifOrientation,
                ColorManagementMode::DoNotColorManage,
            )
            .map_err(|e| win_err("请求位图转换失败", e))?
            .get()
            .map_err(|e| win_err("生成位图失败", e))?;

        let sb_w = bitmap
            .PixelWidth()
            .map_err(|e| win_err("读取位图宽度失败", e))?
            .max(1) as f32;
        let sb_h = bitmap
            .PixelHeight()
            .map_err(|e| win_err("读取位图高度失败", e))?
            .max(1) as f32;

        let result = engine
            .RecognizeAsync(&bitmap)
            .map_err(|e| win_err("启动 OCR 识别失败", e))?
            .get()
            .map_err(|e| win_err("OCR 识别失败", e))?;

        let win_lines = result.Lines().map_err(|e| win_err("读取 OCR 行失败", e))?;
        let line_count = win_lines.Size().unwrap_or(0);
        let mut lines = Vec::with_capacity(line_count as usize);
        let mut text_lines = Vec::with_capacity(line_count as usize);

        for i in 0..line_count {
            let Ok(line) = win_lines.GetAt(i) else {
                continue;
            };
            let raw_text = line.Text().map(|s| s.to_string()).unwrap_or_default();
            let clean_text = normalize_winrt_ocr_line(&raw_text);
            if clean_text.is_empty() {
                continue;
            }
            let bbox = compute_line_bbox(&line, sb_w, sb_h);
            text_lines.push(clean_text.clone());
            lines.push(OcrLineBox {
                text: clean_text,
                bbox,
            });
        }

        let full_text = text_lines.join("\n");
        let status = if full_text.trim().is_empty() {
            "empty".to_string()
        } else {
            "ok".to_string()
        };

        Ok(OcrSidecarV1 {
            schema_version: OCR_SIDECAR_SCHEMA_VERSION,
            kind: "ocr".to_string(),
            media_sha256: media_sha256.to_string(),
            status,
            engine: "winrt-ocr".to_string(),
            language,
            updated_at_ms: Utc::now().timestamp_millis(),
            device_id: device_id.to_string(),
            text: full_text,
            lines,
        })
    }

    fn compute_line_bbox(
        line: &windows::Media::Ocr::OcrLine,
        img_w: f32,
        img_h: f32,
    ) -> Option<[f32; 4]> {
        let words = line.Words().ok()?;
        let count = words.Size().ok()?;
        if count == 0 {
            return None;
        }
        let mut min_x = f32::MAX;
        let mut min_y = f32::MAX;
        let mut max_x = f32::MIN;
        let mut max_y = f32::MIN;
        for idx in 0..count {
            if let Ok(word) = words.GetAt(idx) {
                if let Ok(rect) = word.BoundingRect() {
                    min_x = min_x.min(rect.X);
                    min_y = min_y.min(rect.Y);
                    max_x = max_x.max(rect.X + rect.Width);
                    max_y = max_y.max(rect.Y + rect.Height);
                }
            }
        }
        if min_x >= max_x || min_y >= max_y {
            return None;
        }
        let x = (min_x / img_w).clamp(0.0, 1.0);
        let y = (min_y / img_h).clamp(0.0, 1.0);
        let w = ((max_x - min_x) / img_w).clamp(0.0, 1.0 - x);
        let h = ((max_y - min_y) / img_h).clamp(0.0, 1.0 - y);
        Some([x, y, w, h])
    }
}

#[cfg(not(target_os = "windows"))]
mod winrt_impl {
    use super::*;

    pub fn list_available_ocr_languages() -> Vec<String> {
        Vec::new()
    }

    pub fn recognize_image_bytes(
        _bytes: &[u8],
        _media_sha256: &str,
        _device_id: &str,
    ) -> Result<OcrSidecarV1, AppError> {
        Err(AppError::new(
            "unsupportedPlatform",
            "当前桌面平台暂不支持 WinRT 离线 OCR",
        ))
    }
}

struct OcrWorkerInner {
    wake_lock: Mutex<u64>,
    wake_cv: Condvar,
    running: AtomicBool,
    reprocess_legacy_requested: AtomicBool,
    language_pack_missing: AtomicBool,
    session_processed: AtomicUsize,
    session_failed: AtomicUsize,
    last_error: Mutex<Option<String>>,
    failed_shas: Mutex<HashSet<String>>,
}

#[cfg(test)]
pub fn recognize_with_winrt_for_test(
    bytes: &[u8],
    media_sha256: &str,
    device_id: &str,
) -> Result<OcrSidecarV1, AppError> {
    winrt_impl::recognize_image_bytes(bytes, media_sha256, device_id)
}

fn panic_payload_msg(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "未知内部异常".to_string()
    }
}

fn recognize_guarded<F>(f: F) -> Result<OcrSidecarV1, AppError>
where
    F: FnOnce() -> Result<OcrSidecarV1, AppError>,
{
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(res) => res,
        Err(payload) => {
            let msg = panic_payload_msg(payload);
            app_log::error(format!("OCR 单图识别捕获 panic，已安全隔离: {msg}"));
            Err(AppError::new(
                "ocrPanic",
                format!("图片 OCR 内部异常: {msg}"),
            ))
        }
    }
}

struct OcrRunStateGuard<'a, F: FnMut()> {
    inner: &'a OcrWorkerInner,
    marked_running: bool,
    on_reset: F,
}

impl<'a, F: FnMut()> OcrRunStateGuard<'a, F> {
    fn new(inner: &'a OcrWorkerInner, on_reset: F) -> Self {
        Self {
            inner,
            marked_running: false,
            on_reset,
        }
    }

    fn mark_running(&mut self) -> bool {
        if !self.marked_running {
            self.marked_running = true;
            self.inner.running.store(true, Ordering::SeqCst);
            return true;
        }
        false
    }
}

impl<F: FnMut()> Drop for OcrRunStateGuard<'_, F> {
    fn drop(&mut self) {
        let panicked = std::thread::panicking();
        if panicked {
            self.inner
                .reprocess_legacy_requested
                .store(false, Ordering::SeqCst);
        }
        if self.marked_running || panicked {
            self.inner.running.store(false, Ordering::SeqCst);
            (self.on_reset)();
        }
    }
}

fn recognize_best_available(
    bytes: &[u8],
    media_sha256: &str,
    device_id: &str,
) -> Result<OcrSidecarV1, AppError> {
    if crate::ocr_rapid::is_ready() {
        match crate::ocr_rapid::recognize_image_bytes(bytes, media_sha256, device_id) {
            Ok(sidecar) => return Ok(sidecar),
            Err(err) => {
                if err.code == "ocrInvalidImage" || err.code == "ocrImageTooLarge" {
                    return Err(err);
                }
                app_log::log(
                    "warn",
                    format!("RapidOCR 识别失败，尝试回退系统 OCR: {err}"),
                );
                if cfg!(target_os = "windows") {
                    if let Ok(fallback) =
                        winrt_impl::recognize_image_bytes(bytes, media_sha256, device_id)
                    {
                        return Ok(fallback);
                    }
                }
                return Err(err);
            }
        }
    }
    winrt_impl::recognize_image_bytes(bytes, media_sha256, device_id)
}

#[derive(Clone)]
pub struct OcrRuntime {
    inner: Arc<OcrWorkerInner>,
}

impl Default for OcrRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl OcrRuntime {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(OcrWorkerInner {
                wake_lock: Mutex::new(0),
                wake_cv: Condvar::new(),
                running: AtomicBool::new(false),
                reprocess_legacy_requested: AtomicBool::new(false),
                language_pack_missing: AtomicBool::new(false),
                session_processed: AtomicUsize::new(0),
                session_failed: AtomicUsize::new(0),
                last_error: Mutex::new(None),
                failed_shas: Mutex::new(HashSet::new()),
            }),
        }
    }

    pub fn notify_scan(&self) {
        if let Ok(mut seq) = self.inner.wake_lock.lock() {
            *seq = seq.wrapping_add(1);
            self.inner.wake_cv.notify_all();
        }
    }

    pub fn reset_language_pack_check_and_scan(&self) {
        self.inner
            .language_pack_missing
            .store(false, Ordering::SeqCst);
        if let Ok(mut err) = self.inner.last_error.lock() {
            *err = None;
        }
        if let Ok(mut failed) = self.inner.failed_shas.lock() {
            failed.clear();
        }
        self.notify_scan();
    }

    pub fn reprocess_legacy(&self, app: &AppHandle) -> Result<OcrBackfillStatus, AppError> {
        if !crate::ocr_rapid::is_ready() {
            return Err(AppError::new(
                "ocrModelMissing",
                "未找到本地 RapidOCR PP-OCRv5 模型，请确认应用目录包含 suji_onnxruntime.dll 与 ocr-models/ppocrv5 模型文件",
            ));
        }
        self.inner
            .reprocess_legacy_requested
            .store(true, Ordering::SeqCst);
        self.inner
            .language_pack_missing
            .store(false, Ordering::SeqCst);
        if let Ok(mut err) = self.inner.last_error.lock() {
            *err = None;
        }
        if let Ok(mut failed) = self.inner.failed_shas.lock() {
            failed.clear();
        }
        self.notify_scan();
        let _ = app.emit("ocr-status-changed", ());
        self.status()
    }

    #[cfg(target_os = "windows")]
    pub fn start(&self, app: AppHandle) {
        let inner = self.inner.clone();
        let _ = std::thread::Builder::new()
            .name("suji-ocr-win".into())
            .spawn(move || {
                lower_current_thread_priority();
                std::thread::sleep(STARTUP_SCAN_DELAY);
                let mut seen_seq = 0u64;
                loop {
                    if let Err(payload) =
                        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                            run_pending_batch(&inner, &app);
                        }))
                    {
                        let msg = panic_payload_msg(payload);
                        app_log::error(format!("OCR 后台扫描循环捕获异常并安全恢复: {msg}"));
                        inner.running.store(false, Ordering::SeqCst);
                        inner
                            .reprocess_legacy_requested
                            .store(false, Ordering::SeqCst);
                        if let Ok(mut last) = inner.last_error.lock() {
                            *last = Some(format!("OCR 后台扫描异常: {msg}"));
                        }
                        let _ = app.emit("ocr-status-changed", ());
                    }
                    let Ok(mut guard) = inner.wake_lock.lock() else {
                        break;
                    };
                    while *guard == seen_seq {
                        let Ok(next_guard) = inner.wake_cv.wait(guard) else {
                            return;
                        };
                        guard = next_guard;
                    }
                    seen_seq = *guard;
                }
            });
    }

    #[cfg(not(target_os = "windows"))]
    pub fn start(&self, _app: AppHandle) {}

    pub fn run_for_image(
        &self,
        app: &AppHandle,
        media_ref: &str,
        force: bool,
    ) -> Result<OcrSidecarV1, AppError> {
        let store = default_store()?;
        let Some((abs, sha)) = store.resolve_image_ref_with_sha256(media_ref)? else {
            return Err(AppError::new("mediaNotFound", "找不到目标图片文件"));
        };
        if !force {
            if let Some(existing) = store.load_ocr_sidecar(&sha)? {
                return Ok(existing);
            }
        }
        let bytes = std::fs::read(&abs)?;
        let device_id = store.local_device_id();
        match recognize_guarded(|| recognize_best_available(&bytes, &sha, &device_id)) {
            Ok(sidecar) => {
                store.save_ocr_sidecar(&sidecar)?;
                self.inner
                    .language_pack_missing
                    .store(false, Ordering::SeqCst);
                self.inner.session_processed.fetch_add(1, Ordering::Relaxed);
                if let Ok(mut failed) = self.inner.failed_shas.lock() {
                    failed.remove(&sha);
                }
                if let Ok(mut err) = self.inner.last_error.lock() {
                    *err = None;
                }
                if let Some(sync_rt) = app.try_state::<crate::sync_app::SyncRuntime>() {
                    sync_rt.notify_local_change();
                }
                let _ = app.emit("ocr-status-changed", ());
                Ok(sidecar)
            }
            Err(err) => {
                if err.code == "ocrLanguagePackMissing" {
                    self.inner
                        .language_pack_missing
                        .store(true, Ordering::SeqCst);
                }
                if let Ok(mut last) = self.inner.last_error.lock() {
                    *last = Some(err.message.clone());
                }
                let _ = app.emit("ocr-status-changed", ());
                Err(err)
            }
        }
    }

    pub fn run_for_note(
        &self,
        app: &AppHandle,
        note_id: &str,
        force: bool,
    ) -> Result<Vec<OcrSidecarV1>, AppError> {
        let store = default_store()?;
        let refs = store.list_note_image_refs(note_id)?;
        let device_id = store.local_device_id();
        let mut results = Vec::with_capacity(refs.len());
        let mut saved_any = false;

        for (_, abs, sha) in refs {
            if !force {
                if let Some(existing) = store.load_ocr_sidecar(&sha)? {
                    results.push(existing);
                    continue;
                }
            }
            let bytes = std::fs::read(&abs)?;
            match recognize_guarded(|| recognize_best_available(&bytes, &sha, &device_id)) {
                Ok(sidecar) => {
                    store.save_ocr_sidecar(&sidecar)?;
                    saved_any = true;
                    self.inner
                        .language_pack_missing
                        .store(false, Ordering::SeqCst);
                    self.inner.session_processed.fetch_add(1, Ordering::Relaxed);
                    results.push(sidecar);
                }
                Err(err) => {
                    if err.code == "ocrLanguagePackMissing" {
                        self.inner
                            .language_pack_missing
                            .store(true, Ordering::SeqCst);
                    }
                    if let Ok(mut last) = self.inner.last_error.lock() {
                        *last = Some(err.message.clone());
                    }
                    let _ = app.emit("ocr-status-changed", ());
                    return Err(err);
                }
            }
        }

        if saved_any {
            if let Some(sync_rt) = app.try_state::<crate::sync_app::SyncRuntime>() {
                sync_rt.notify_local_change();
            }
            let _ = app.emit("ocr-status-changed", ());
        }
        Ok(results)
    }

    pub fn status(&self) -> Result<OcrBackfillStatus, AppError> {
        let store = default_store()?;
        let enabled = store.load_config()?.auto_ocr_enabled;
        let summary = store.ocr_library_summary()?;
        let rapid_ready = crate::ocr_rapid::is_ready();
        let available_languages = if rapid_ready {
            vec!["zh-Hans".to_string(), "en".to_string()]
        } else {
            winrt_impl::list_available_ocr_languages()
        };
        let supported = rapid_ready || cfg!(target_os = "windows");
        let missing_lang = if rapid_ready {
            self.inner
                .language_pack_missing
                .store(false, Ordering::SeqCst);
            false
        } else if cfg!(target_os = "windows") {
            let has_zh = available_languages
                .iter()
                .any(|t| t.to_ascii_lowercase().starts_with("zh-"));
            self.inner
                .language_pack_missing
                .store(!has_zh, Ordering::SeqCst);
            !has_zh
        } else {
            false
        };
        let active_engine = if rapid_ready {
            RAPID_OCR_ENGINE_ID.to_string()
        } else if cfg!(target_os = "windows") {
            "winrt-ocr".to_string()
        } else {
            "unavailable".to_string()
        };
        let last_error = self.inner.last_error.lock().ok().and_then(|g| g.clone());

        Ok(OcrBackfillStatus {
            supported,
            enabled,
            running: self.inner.running.load(Ordering::Relaxed),
            total_images: summary.total_images,
            completed_images: summary.completed_images,
            pending_images: summary.pending_images,
            session_processed: self.inner.session_processed.load(Ordering::Relaxed),
            session_failed: self.inner.session_failed.load(Ordering::Relaxed),
            language_pack_missing: missing_lang,
            available_languages,
            last_error,
            active_engine,
            rapid_ocr_ready: rapid_ready,
            rapid_ocr_model_version: crate::ocr_rapid::model_version().to_string(),
            legacy_engine_images: summary.legacy_engine_images,
            reprocessing_legacy: self
                .inner
                .reprocess_legacy_requested
                .load(Ordering::Relaxed),
        })
    }
}

#[cfg(target_os = "windows")]
fn lower_current_thread_priority() {
    use windows_sys::Win32::System::Threading::{
        GetCurrentThread, SetThreadPriority, THREAD_PRIORITY_BELOW_NORMAL,
    };
    unsafe {
        let _ = SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);
    }
}

#[cfg(target_os = "windows")]
fn run_pending_batch(inner: &Arc<OcrWorkerInner>, app: &AppHandle) {
    let Ok(store) = default_store() else {
        return;
    };
    let device_id = store.local_device_id();
    let app_for_drop = app.clone();
    let mut state_guard = OcrRunStateGuard::new(inner, move || {
        let _ = app_for_drop.emit("ocr-status-changed", ());
    });

    loop {
        let auto_enabled = store
            .load_config()
            .map(|c| c.auto_ocr_enabled)
            .unwrap_or(false);
        let rapid_ready = crate::ocr_rapid::is_ready();
        let reprocess_legacy =
            rapid_ready && inner.reprocess_legacy_requested.load(Ordering::SeqCst);

        if !reprocess_legacy
            && (!auto_enabled
                || (!rapid_ready && inner.language_pack_missing.load(Ordering::SeqCst)))
        {
            break;
        }

        let failed_snapshot: HashSet<String> = inner
            .failed_shas
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default();

        let pending_runnable: Vec<_> = if auto_enabled
            && (rapid_ready || !inner.language_pack_missing.load(Ordering::SeqCst))
        {
            store
                .list_pending_ocr_images(BATCH_LIMIT)
                .unwrap_or_default()
                .into_iter()
                .filter(|item| !failed_snapshot.contains(&item.media_sha256))
                .collect()
        } else {
            Vec::new()
        };

        let (runnable, running_legacy_mode) = if !pending_runnable.is_empty() {
            (pending_runnable, false)
        } else if reprocess_legacy {
            let legacy_runnable: Vec<_> = store
                .list_legacy_ocr_images(RAPID_OCR_ENGINE_ID, BATCH_LIMIT)
                .unwrap_or_default()
                .into_iter()
                .filter(|item| !failed_snapshot.contains(&item.media_sha256))
                .collect();
            if legacy_runnable.is_empty() {
                inner
                    .reprocess_legacy_requested
                    .store(false, Ordering::SeqCst);
                let _ = app.emit("ocr-status-changed", ());
                break;
            }
            (legacy_runnable, true)
        } else {
            break;
        };

        if state_guard.mark_running() {
            let _ = app.emit("ocr-status-changed", ());
        }

        let mut batch_processed = 0usize;
        for item in runnable {
            if !running_legacy_mode
                && !store
                    .load_config()
                    .map(|c| c.auto_ocr_enabled)
                    .unwrap_or(false)
            {
                break;
            }
            let Ok(bytes) = std::fs::read(&item.abs_path) else {
                inner.session_failed.fetch_add(1, Ordering::Relaxed);
                if let Ok(mut failed) = inner.failed_shas.lock() {
                    failed.insert(item.media_sha256);
                }
                let _ = app.emit("ocr-status-changed", ());
                continue;
            };
            let rec_res = if running_legacy_mode {
                recognize_guarded(|| {
                    crate::ocr_rapid::recognize_image_bytes(&bytes, &item.media_sha256, &device_id)
                })
            } else {
                recognize_guarded(|| {
                    recognize_best_available(&bytes, &item.media_sha256, &device_id)
                })
            };
            match rec_res {
                Ok(sidecar) => {
                    if let Err(e) = store.save_ocr_sidecar(&sidecar) {
                        app_log::error(format!("保存 OCR Sidecar 失败: {e}"));
                    } else {
                        batch_processed += 1;
                        inner.session_processed.fetch_add(1, Ordering::Relaxed);
                        let _ = app.emit("ocr-status-changed", ());
                    }
                }
                Err(err) => {
                    if err.code == "ocrLanguagePackMissing" {
                        inner.language_pack_missing.store(true, Ordering::SeqCst);
                        if let Ok(mut last) = inner.last_error.lock() {
                            *last = Some(err.message);
                        }
                        break;
                    }
                    inner.session_failed.fetch_add(1, Ordering::Relaxed);
                    if let Ok(mut failed) = inner.failed_shas.lock() {
                        failed.insert(item.media_sha256);
                    }
                    if let Ok(mut last) = inner.last_error.lock() {
                        *last = Some(err.message);
                    }
                    let _ = app.emit("ocr-status-changed", ());
                }
            }
            std::thread::sleep(BETWEEN_IMAGE_SLEEP);
        }

        if batch_processed > 0 {
            if let Some(sync_rt) = app.try_state::<crate::sync_app::SyncRuntime>() {
                sync_rt.notify_local_change();
            }
        } else {
            if running_legacy_mode {
                inner
                    .reprocess_legacy_requested
                    .store(false, Ordering::SeqCst);
            }
            break;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_winrt_cjk_inter_character_spaces_only() {
        assert_eq!(
            normalize_winrt_ocr_line("发 票 报 销 金 额 328 元"),
            "发票报销金额 328 元"
        );
        assert_eq!(
            normalize_winrt_ocr_line("React 19 与 WebView2 性 能 优 化"),
            "React 19 与 WebView2 性能优化"
        );
        assert_eq!(
            normalize_winrt_ocr_line("  hello   world  2026  "),
            "hello world 2026"
        );
        assert_eq!(
            normalize_winrt_ocr_line("测 试 ： （ 全 角 ） 标 点 ！"),
            "测试：（全角）标点！"
        );
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn windows_ocr_language_probe_never_panics() {
        let langs = winrt_impl::list_available_ocr_languages();
        // CI/本机可能未装中文语言包，只要枚举函数平稳返回即可
        assert!(langs.iter().all(|l| !l.trim().is_empty()));
    }

    #[test]
    fn recognize_guarded_converts_panic_to_ocr_panic_error() {
        let err = recognize_guarded(|| -> Result<OcrSidecarV1, AppError> {
            panic!("synthetic ocr panic");
        })
        .expect_err("panic must be converted to AppError");
        assert_eq!(err.code, "ocrPanic");
        assert!(err.message.contains("synthetic ocr panic"));
    }

    #[test]
    fn running_state_guard_resets_flags_even_on_panic_unwind() {
        let rt = OcrRuntime::new();
        rt.inner
            .reprocess_legacy_requested
            .store(true, Ordering::SeqCst);
        let reset_calls = std::sync::Arc::new(AtomicUsize::new(0));
        let reset_calls_ref = reset_calls.clone();

        let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let mut guard = OcrRunStateGuard::new(&rt.inner, move || {
                reset_calls_ref.fetch_add(1, Ordering::SeqCst);
            });
            assert!(guard.mark_running());
            assert!(rt.inner.running.load(Ordering::SeqCst));
            panic!("simulated batch panic");
        }));

        assert!(res.is_err());
        assert!(!rt.inner.running.load(Ordering::SeqCst));
        assert!(!rt.inner.reprocess_legacy_requested.load(Ordering::SeqCst));
        assert_eq!(reset_calls.load(Ordering::SeqCst), 1);
    }
}
