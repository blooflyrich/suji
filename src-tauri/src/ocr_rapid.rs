//! Desktop RapidOCR (PP-OCRv5 mobile) inference engine powered by ONNX Runtime (`ort`).
//!
//! Asset resolution order:
//! 1. `SUJI_OCR_ASSET_DIR` environment override;
//! 2. Executable directory (`<exe_dir>/suji_onnxruntime.dll` + `<exe_dir>/ocr-models/ppocrv5/*.onnx`);
//! 3. Dev cache directory (`<manifest_dir>/ocr-bundle/...`);
//! 4. User config directory (`<config_dir>/suji_onnxruntime.dll` + `ocr-models/ppocrv5/*.onnx`).

use std::io::Cursor;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

use chrono::Utc;
use image::metadata::Orientation;
use image::{DynamicImage, ImageDecoder, ImageReader, RgbImage};
use ort::session::builder::GraphOptimizationLevel;
use ort::session::Session;
use ort::value::Tensor;
use suji_core::data::sidecars::{OcrLineBox, OcrSidecarV1, OCR_SIDECAR_SCHEMA_VERSION};
use suji_core::ocr_pipeline::{
    build_ctc_charset, build_rec_batch_chw_bgr, compute_det_resize_dims, crop_quad_rgb,
    ctc_greedy_decode, extract_dbnet_boxes, merge_and_sort_sliced_lines, plan_vertical_slices,
    resize_rgb_bilinear, rgb_to_det_chw_bgr, DbNetConfig, QuadBox, RawOcrLine,
    DEFAULT_REC_BATCH_SIZE, DEFAULT_REC_IMG_HEIGHT, DEFAULT_TEXT_SCORE_THRESHOLD,
    PPOCRV5_DET_FILENAME, PPOCRV5_MODEL_VERSION, PPOCRV5_REC_FILENAME, RAPID_OCR_ENGINE_ID,
};
use suji_core::services::notes::{default_store, AppError};

const MAX_OCR_IMAGE_BYTES: usize = 50 * 1024 * 1024;
const OCR_MODEL_SUBDIR: &str = "ocr-models/ppocrv5";

#[derive(Debug, Clone)]
pub struct RapidOcrAssets {
    pub ort_dylib_path: PathBuf,
    pub det_model_path: PathBuf,
    pub rec_model_path: PathBuf,
}

fn check_asset_root(root: &Path) -> Option<RapidOcrAssets> {
    let dll_name = if cfg!(target_os = "windows") {
        "suji_onnxruntime.dll"
    } else if cfg!(target_os = "macos") {
        "libonnxruntime.dylib"
    } else {
        "libonnxruntime.so"
    };
    let ort_dylib_path = root.join(dll_name);
    let models_dir = root.join(OCR_MODEL_SUBDIR);
    let det_model_path = models_dir.join(PPOCRV5_DET_FILENAME);
    let rec_model_path = models_dir.join(PPOCRV5_REC_FILENAME);
    if ort_dylib_path.is_file() && det_model_path.is_file() && rec_model_path.is_file() {
        Some(RapidOcrAssets {
            ort_dylib_path,
            det_model_path,
            rec_model_path,
        })
    } else {
        None
    }
}

pub fn resolve_rapid_ocr_assets() -> Option<RapidOcrAssets> {
    if let Ok(override_dir) = std::env::var("SUJI_OCR_ASSET_DIR") {
        let p = PathBuf::from(override_dir.trim());
        if let Some(found) = check_asset_root(&p) {
            return Some(found);
        }
    }

    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            if let Some(found) = check_asset_root(dir) {
                return Some(found);
            }
        }
    }

    let manifest_bundle = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("ocr-bundle");
    if let Some(found) = check_asset_root(&manifest_bundle) {
        return Some(found);
    }

    if let Ok(store) = default_store() {
        if let Some(found) = check_asset_root(store.config_dir()) {
            return Some(found);
        }
    }

    None
}

pub fn is_ready() -> bool {
    resolve_rapid_ocr_assets().is_some()
}

pub fn model_version() -> &'static str {
    PPOCRV5_MODEL_VERSION
}

struct RapidOcrSessions {
    det: Session,
    rec: Session,
}

struct RapidOcrEngine {
    sessions: Mutex<RapidOcrSessions>,
    charset: Vec<String>,
}

static ENGINE_CELL: OnceLock<Result<RapidOcrEngine, String>> = OnceLock::new();

fn ort_err(stage: &str, err: ort::Error) -> AppError {
    AppError::new("ocrRapidFailed", format!("{stage}: {err}"))
}

fn get_or_init_engine() -> Result<&'static RapidOcrEngine, AppError> {
    let res = ENGINE_CELL.get_or_init(|| {
        let assets = resolve_rapid_ocr_assets()
            .ok_or_else(|| "找不到 RapidOCR PP-OCRv5 模型或 ONNX Runtime 动态库".to_string())?;

        let _ = ort::init_from(assets.ort_dylib_path.to_string_lossy().as_ref())
            .commit()
            .map_err(|e| format!("初始化 ONNX Runtime 失败: {e}"))?;

        let threads = std::thread::available_parallelism()
            .map(|n| (n.get() / 2).clamp(1, 4))
            .unwrap_or(2);

        let det = Session::builder()
            .and_then(|b| b.with_optimization_level(GraphOptimizationLevel::Level3))
            .and_then(|b| b.with_intra_threads(threads))
            .and_then(|b| b.commit_from_file(&assets.det_model_path))
            .map_err(|e| format!("加载 PP-OCRv5 det 模型失败: {e}"))?;

        let rec = Session::builder()
            .and_then(|b| b.with_optimization_level(GraphOptimizationLevel::Level3))
            .and_then(|b| b.with_intra_threads(threads))
            .and_then(|b| b.commit_from_file(&assets.rec_model_path))
            .map_err(|e| format!("加载 PP-OCRv5 rec 模型失败: {e}"))?;

        let charset = {
            let metadata = rec
                .metadata()
                .map_err(|e| format!("读取 PP-OCRv5 rec 模型元数据失败: {e}"))?;
            let raw_chars = metadata
                .custom("character")
                .map_err(|e| format!("读取内嵌词典失败: {e}"))?
                .ok_or_else(|| "PP-OCRv5 rec 模型缺少内嵌 character 词典".to_string())?;
            build_ctc_charset(&raw_chars)
        };

        Ok(RapidOcrEngine {
            sessions: Mutex::new(RapidOcrSessions { det, rec }),
            charset,
        })
    });

    match res {
        Ok(engine) => Ok(engine),
        Err(msg) => Err(AppError::new("ocrModelMissing", msg.clone())),
    }
}

/// Decodes image bytes, applies EXIF orientation, and composites transparency onto white paper.
fn decode_rgb_with_exif(bytes: &[u8]) -> Result<RgbImage, AppError> {
    let reader = ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|e| AppError::new("ocrDecodeFailed", format!("无法识别图片格式: {e}")))?;
    let mut decoder = reader
        .into_decoder()
        .map_err(|e| AppError::new("ocrDecodeFailed", format!("创建图片解码器失败: {e}")))?;
    let orientation = decoder.orientation().unwrap_or(Orientation::NoTransforms);
    let mut img = DynamicImage::from_decoder(decoder)
        .map_err(|e| AppError::new("ocrDecodeFailed", format!("解码图片像素失败: {e}")))?;
    img.apply_orientation(orientation);

    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    let mut rgb = RgbImage::new(w, h);
    for (dst, src) in rgb
        .as_mut()
        .chunks_exact_mut(3)
        .zip(rgba.as_raw().chunks_exact(4))
    {
        let a = src[3] as u16;
        if a == 255 {
            dst[0] = src[0];
            dst[1] = src[1];
            dst[2] = src[2];
        } else if a == 0 {
            dst[0] = 255;
            dst[1] = 255;
            dst[2] = 255;
        } else {
            let inv = 255 - a;
            dst[0] = ((src[0] as u16 * a + 255 * inv) / 255) as u8;
            dst[1] = ((src[1] as u16 * a + 255 * inv) / 255) as u8;
            dst[2] = ((src[2] as u16 * a + 255 * inv) / 255) as u8;
        }
    }
    Ok(rgb)
}

fn quad_axis_bbox(quad: &QuadBox, y_offset: f32) -> [f32; 4] {
    let mut min_x = f32::MAX;
    let mut min_y = f32::MAX;
    let mut max_x = f32::MIN;
    let mut max_y = f32::MIN;
    for pt in quad.points {
        min_x = min_x.min(pt[0]);
        min_y = min_y.min(pt[1]);
        max_x = max_x.max(pt[0]);
        max_y = max_y.max(pt[1]);
    }
    [
        min_x,
        min_y + y_offset,
        (max_x - min_x).max(1.0),
        (max_y - min_y).max(1.0),
    ]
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

    let rgb = decode_rgb_with_exif(bytes)?;
    let (img_w, img_h) = rgb.dimensions();
    if img_w == 0 || img_h == 0 {
        return Err(AppError::new("ocrInvalidImage", "图片尺寸无效"));
    }

    let engine = get_or_init_engine()?;

    let slices = plan_vertical_slices(img_w, img_h);
    let det_cfg = DbNetConfig::default();
    let full_raw = rgb.as_raw();
    let row_bytes = img_w as usize * 3;
    let mut all_raw_lines: Vec<RawOcrLine> = Vec::new();

    for slice in slices {
        let slice_h = slice.y_end.saturating_sub(slice.y_start);
        if slice_h == 0 {
            continue;
        }
        let start_byte = slice.y_start as usize * row_bytes;
        let end_byte = slice.y_end as usize * row_bytes;
        let slice_rgb = &full_raw[start_byte..end_byte];

        let (det_w, det_h) = compute_det_resize_dims(img_w, slice_h, det_cfg.limit_side_len);
        let det_resized = resize_rgb_bilinear(slice_rgb, img_w, slice_h, det_w, det_h);
        let det_tensor_data = rgb_to_det_chw_bgr(&det_resized, det_w, det_h);
        let det_input =
            Tensor::from_array(([1usize, 3, det_h as usize, det_w as usize], det_tensor_data))
                .map_err(|e| ort_err("构建 det 输入张量失败", e))?;

        let (prob_vec, map_h, map_w) = {
            let mut sessions = engine
                .sessions
                .lock()
                .map_err(|_| AppError::new("ocrLock", "RapidOCR 引擎锁中毒"))?;
            let outputs = sessions
                .det
                .run(ort::inputs![det_input])
                .map_err(|e| ort_err("执行 PP-OCRv5 det 推理失败", e))?;
            let (shape, data) = outputs[0]
                .try_extract_tensor::<f32>()
                .map_err(|e| ort_err("读取 det 输出张量失败", e))?;
            if shape.len() < 4 {
                return Err(AppError::new("ocrRapidFailed", "det 输出维度异常"));
            }
            let mh = shape[2] as usize;
            let mw = shape[3] as usize;
            (data.to_vec(), mh, mw)
        };

        let boxes = extract_dbnet_boxes(
            &prob_vec,
            map_w,
            map_h,
            img_w as f32,
            slice_h as f32,
            &det_cfg,
        );
        if boxes.is_empty() {
            continue;
        }

        let mut crops = Vec::with_capacity(boxes.len());
        for q in &boxes {
            crops.push(crop_quad_rgb(slice_rgb, img_w, slice_h, q));
        }

        for chunk_start in (0..boxes.len()).step_by(DEFAULT_REC_BATCH_SIZE) {
            let chunk_end = (chunk_start + DEFAULT_REC_BATCH_SIZE).min(boxes.len());
            let (batch_data, batch_n, batch_w) =
                build_rec_batch_chw_bgr(&crops[chunk_start..chunk_end], DEFAULT_REC_IMG_HEIGHT);
            if batch_n == 0 {
                continue;
            }
            let rec_input = Tensor::from_array((
                [batch_n, 3, DEFAULT_REC_IMG_HEIGHT as usize, batch_w],
                batch_data,
            ))
            .map_err(|e| ort_err("构建 rec 输入张量失败", e))?;

            let (logits_vec, seq_len, num_classes) = {
                let mut sessions = engine
                    .sessions
                    .lock()
                    .map_err(|_| AppError::new("ocrLock", "RapidOCR 引擎锁中毒"))?;
                let outputs = sessions
                    .rec
                    .run(ort::inputs![rec_input])
                    .map_err(|e| ort_err("执行 PP-OCRv5 rec 推理失败", e))?;
                let (shape, data) = outputs[0]
                    .try_extract_tensor::<f32>()
                    .map_err(|e| ort_err("读取 rec 输出张量失败", e))?;
                if shape.len() != 3 {
                    return Err(AppError::new("ocrRapidFailed", "rec 输出维度异常"));
                }
                (data.to_vec(), shape[1] as usize, shape[2] as usize)
            };

            let sample_stride = seq_len * num_classes;
            for local_i in 0..batch_n {
                let offset = local_i * sample_stride;
                if offset + sample_stride > logits_vec.len() {
                    break;
                }
                let (text, conf) = ctc_greedy_decode(
                    &logits_vec[offset..offset + sample_stride],
                    seq_len,
                    num_classes,
                    &engine.charset,
                );
                if text.is_empty() || conf < DEFAULT_TEXT_SCORE_THRESHOLD {
                    continue;
                }
                let quad = &boxes[chunk_start + local_i];
                let abs_bbox = quad_axis_bbox(quad, slice.y_start as f32);
                let rel_cy = (abs_bbox[1] - slice.y_start as f32) + abs_bbox[3] * 0.5;
                let top_margin = if slice.y_start == 0 { f32::MAX } else { rel_cy };
                let bot_margin = if slice.y_end >= img_h {
                    f32::MAX
                } else {
                    slice_h as f32 - rel_cy
                };

                all_raw_lines.push(RawOcrLine {
                    text,
                    confidence: conf,
                    abs_bbox,
                    edge_margin: top_margin.min(bot_margin),
                });
            }
        }
    }

    let lines: Vec<OcrLineBox> =
        merge_and_sort_sliced_lines(all_raw_lines, img_w as f32, img_h as f32);
    let full_text = lines
        .iter()
        .map(|l| l.text.as_str())
        .collect::<Vec<_>>()
        .join("\n");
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
        engine: RAPID_OCR_ENGINE_ID.to_string(),
        language: "zh-Hans".to_string(),
        updated_at_ms: Utc::now().timestamp_millis(),
        device_id: device_id.to_string(),
        text: full_text,
        lines,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn synthetic_image_rapidocr_runs_cleanly_when_bundle_present() {
        if !is_ready() {
            return;
        }
        let mut img = RgbImage::from_pixel(160, 64, image::Rgb([255, 255, 255]));
        for y in 20..44 {
            for x in 24..136 {
                img.put_pixel(x, y, image::Rgb([24, 24, 24]));
            }
        }
        let mut png_bytes = Vec::new();
        DynamicImage::ImageRgb8(img)
            .write_to(&mut Cursor::new(&mut png_bytes), image::ImageFormat::Png)
            .expect("encode synthetic png");
        let sidecar = recognize_image_bytes(&png_bytes, &"a".repeat(64), "test-pc")
            .expect("synthetic rapidocr inference failed");
        assert_eq!(sidecar.engine, RAPID_OCR_ENGINE_ID);
    }

    #[test]
    #[ignore = "live benchmark against local user image library"]
    fn real_rapidocr_inference_and_winrt_comparison_when_bundle_present() {
        if !is_ready() {
            eprintln!("[ocr_rapid] ocr-bundle not staged; skipping live inference test.");
            return;
        }

        let sample_dir = PathBuf::from(r"E:\Y\Documents\素记\images");
        if !sample_dir.is_dir() {
            return;
        }
        let mut image_files = Vec::new();
        if let Ok(entries) = std::fs::read_dir(&sample_dir) {
            for entry in entries.flatten() {
                let p = entry.path();
                if p.is_dir() {
                    if let Ok(sub) = std::fs::read_dir(&p) {
                        for f in sub.flatten() {
                            let fp = f.path();
                            if fp.is_file() {
                                image_files.push(fp);
                            }
                        }
                    }
                }
            }
        }
        image_files.sort_by_key(|p| {
            std::fs::metadata(p)
                .and_then(|m| m.modified())
                .unwrap_or(std::time::SystemTime::UNIX_EPOCH)
        });
        image_files.reverse();

        for img_path in image_files.into_iter().take(3) {
            let Ok(bytes) = std::fs::read(&img_path) else {
                continue;
            };
            let sha = suji_core::data::hash::sha256_hex(&bytes);
            let t0 = std::time::Instant::now();
            let rapid = recognize_image_bytes(&bytes, &sha, "test-pc").expect("rapidocr failed");
            let rapid_ms = t0.elapsed().as_millis();

            let t1 = std::time::Instant::now();
            let winrt = crate::ocr_win::recognize_with_winrt_for_test(&bytes, &sha, "test-pc");
            let winrt_ms = t1.elapsed().as_millis();

            println!(
                "\n=== SAMPLE: {} ({} B) ===",
                img_path.display(),
                bytes.len()
            );
            println!(
                "[RapidOCR PP-OCRv5] status={} lines={} time={}ms\n{}",
                rapid.status,
                rapid.lines.len(),
                rapid_ms,
                rapid.text
            );
            match winrt {
                Ok(w) => println!(
                    "[WinRT] status={} lines={} time={}ms\n{}",
                    w.status,
                    w.lines.len(),
                    winrt_ms,
                    w.text
                ),
                Err(e) => println!("[WinRT] error={e}"),
            }
        }
    }
}
