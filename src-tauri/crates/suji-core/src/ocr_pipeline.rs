//! Cross-platform RapidOCR (PP-OCRv5 mobile) pure-Rust pre/post-processing pipeline
//! and official model asset specifications.
//!
//! Designed to stay 100% platform-agnostic (zero native/C++ dependencies) so both
//! Windows (`ort`) and Android (`onnxruntime-android`) share identical slicing,
//! DBNet box extraction, perspective/bilinear crop, CTC decoding, and reading-order sorting.

use serde::{Deserialize, Serialize};

use crate::data::sidecars::OcrLineBox;

pub const RAPID_OCR_ENGINE_ID: &str = "rapidocr-ppocrv5";
pub const PPOCRV5_MODEL_VERSION: &str = "ppocrv5-mobile-v3.10.0";

pub const PPOCRV5_DET_FILENAME: &str = "ch_PP-OCRv5_det_mobile.onnx";
pub const PPOCRV5_DET_SHA256: &str =
    "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae";
pub const PPOCRV5_DET_URL: &str =
    "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/det/ch_PP-OCRv5_det_mobile.onnx";

pub const PPOCRV5_REC_FILENAME: &str = "ch_PP-OCRv5_rec_mobile.onnx";
pub const PPOCRV5_REC_SHA256: &str =
    "5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5";
pub const PPOCRV5_REC_URL: &str =
    "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/rec/ch_PP-OCRv5_rec_mobile.onnx";

pub const DEFAULT_DET_LIMIT_SIDE_LEN: u32 = 1280;
pub const DEFAULT_REC_IMG_HEIGHT: u32 = 48;
pub const DEFAULT_REC_BATCH_SIZE: usize = 6;
pub const DEFAULT_TEXT_SCORE_THRESHOLD: f32 = 0.5;
pub const LONG_SLICE_HEIGHT: u32 = 1280;
pub const LONG_SLICE_OVERLAP: u32 = 200;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OcrModelAssetSpec {
    pub id: &'static str,
    pub filename: &'static str,
    pub sha256: &'static str,
    pub url: &'static str,
}

pub fn ppocrv5_model_specs() -> [OcrModelAssetSpec; 2] {
    [
        OcrModelAssetSpec {
            id: "det",
            filename: PPOCRV5_DET_FILENAME,
            sha256: PPOCRV5_DET_SHA256,
            url: PPOCRV5_DET_URL,
        },
        OcrModelAssetSpec {
            id: "rec",
            filename: PPOCRV5_REC_FILENAME,
            sha256: PPOCRV5_REC_SHA256,
            url: PPOCRV5_REC_URL,
        },
    ]
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VerticalSlice {
    pub y_start: u32,
    pub y_end: u32,
}

/// Plans vertical overlapping slices for tall screenshots so small Chinese text is never downscaled into blur.
pub fn plan_vertical_slices(img_w: u32, img_h: u32) -> Vec<VerticalSlice> {
    if img_h == 0 || img_w == 0 {
        return Vec::new();
    }
    let aspect = img_h as f32 / img_w as f32;
    let is_long = img_h > 1920 || (img_h > 1600 && aspect > 1.8);
    if !is_long || img_h <= LONG_SLICE_HEIGHT {
        return vec![VerticalSlice {
            y_start: 0,
            y_end: img_h,
        }];
    }

    let stride = LONG_SLICE_HEIGHT.saturating_sub(LONG_SLICE_OVERLAP).max(1);
    let mut slices = Vec::new();
    let mut y = 0u32;
    loop {
        let end = y.saturating_add(LONG_SLICE_HEIGHT);
        if end >= img_h {
            let start = img_h.saturating_sub(LONG_SLICE_HEIGHT);
            if slices
                .last()
                .is_none_or(|prev: &VerticalSlice| prev.y_start != start || prev.y_end != img_h)
            {
                slices.push(VerticalSlice {
                    y_start: start,
                    y_end: img_h,
                });
            }
            break;
        }
        slices.push(VerticalSlice {
            y_start: y,
            y_end: end,
        });
        y = y.saturating_add(stride);
    }
    slices
}

#[derive(Debug, Clone, Copy)]
pub struct DbNetConfig {
    pub limit_side_len: u32,
    pub thresh: f32,
    pub box_thresh: f32,
    pub max_candidates: usize,
    pub unclip_ratio: f32,
    pub use_dilation: bool,
    pub min_box_size: f32,
}

impl Default for DbNetConfig {
    fn default() -> Self {
        Self {
            limit_side_len: DEFAULT_DET_LIMIT_SIDE_LEN,
            thresh: 0.3,
            box_thresh: 0.5,
            max_candidates: 1000,
            unclip_ratio: 1.6,
            use_dilation: true,
            min_box_size: 3.0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct QuadBox {
    /// Ordered as `[TL, TR, BR, BL]` in slice pixel coordinates.
    pub points: [[f32; 2]; 4],
    pub score: f32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RawOcrLine {
    pub text: String,
    pub confidence: f32,
    /// `[x, y, w, h]` in full-image pixel coordinates.
    pub abs_bbox: [f32; 4],
    /// Distance in pixels from the nearest clipped slice boundary (`f32::MAX` if unclipped).
    pub edge_margin: f32,
}

/// Computes DBNet input `(width, height)` as multiples of 32 while capping the longest edge.
pub fn compute_det_resize_dims(src_w: u32, src_h: u32, limit_side_len: u32) -> (u32, u32) {
    let w = src_w.max(1);
    let h = src_h.max(1);
    let max_dim = w.max(h);
    let ratio = if max_dim > limit_side_len.max(32) {
        limit_side_len.max(32) as f32 / max_dim as f32
    } else {
        1.0
    };
    let round32 = |v: f32| -> u32 {
        let r = ((v / 32.0).round() as u32).saturating_mul(32);
        r.max(32)
    };
    (round32(w as f32 * ratio), round32(h as f32 * ratio))
}

/// Bilinearly resizes an interleaved RGB8 buffer (`src_w * src_h * 3`) to `(dst_w, dst_h)`.
pub fn resize_rgb_bilinear(src: &[u8], src_w: u32, src_h: u32, dst_w: u32, dst_h: u32) -> Vec<u8> {
    let dw = dst_w.max(1) as usize;
    let dh = dst_h.max(1) as usize;
    let sw = src_w.max(1) as usize;
    let sh = src_h.max(1) as usize;
    if src.len() < sw * sh * 3 {
        return vec![0u8; dw * dh * 3];
    }
    if sw == dw && sh == dh {
        return src[..sw * sh * 3].to_vec();
    }

    let mut out = vec![0u8; dw * dh * 3];
    let scale_x = sw as f32 / dw as f32;
    let scale_y = sh as f32 / dh as f32;

    for y in 0..dh {
        let fy = ((y as f32 + 0.5) * scale_y - 0.5).clamp(0.0, (sh - 1) as f32);
        let y0 = fy.floor() as usize;
        let y1 = (y0 + 1).min(sh - 1);
        let wy = fy - y0 as f32;

        for x in 0..dw {
            let fx = ((x as f32 + 0.5) * scale_x - 0.5).clamp(0.0, (sw - 1) as f32);
            let x0 = fx.floor() as usize;
            let x1 = (x0 + 1).min(sw - 1);
            let wx = fx - x0 as f32;

            let idx00 = (y0 * sw + x0) * 3;
            let idx10 = (y0 * sw + x1) * 3;
            let idx01 = (y1 * sw + x0) * 3;
            let idx11 = (y1 * sw + x1) * 3;
            let dst_idx = (y * dw + x) * 3;

            for c in 0..3 {
                let top = src[idx00 + c] as f32 * (1.0 - wx) + src[idx10 + c] as f32 * wx;
                let bot = src[idx01 + c] as f32 * (1.0 - wx) + src[idx11 + c] as f32 * wx;
                let val = top * (1.0 - wy) + bot * wy;
                out[dst_idx + c] = val.round().clamp(0.0, 255.0) as u8;
            }
        }
    }
    out
}

/// Converts RGB8 HWC bytes into RapidOCR's normalized BGR CHW `[1, 3, H, W]` tensor.
pub fn rgb_to_det_chw_bgr(rgb: &[u8], w: u32, h: u32) -> Vec<f32> {
    let plane = w as usize * h as usize;
    let mut out = vec![0.0f32; 3 * plane];
    let (b_plane, rest) = out.split_at_mut(plane);
    let (g_plane, r_plane) = rest.split_at_mut(plane);

    for (i, px) in rgb.chunks_exact(3).take(plane).enumerate() {
        r_plane[i] = (px[0] as f32 / 255.0 - 0.5) / 0.5;
        g_plane[i] = (px[1] as f32 / 255.0 - 0.5) / 0.5;
        b_plane[i] = (px[2] as f32 / 255.0 - 0.5) / 0.5;
    }
    out
}

/// Sorts DBNet oriented boxes in strict total reading order: top-to-bottom by top-left `y`,
/// then linearly grouped into rows (anchor `|y - row_anchor_y| <= 10px`) sorted left-to-right.
fn sort_dbnet_boxes_reading_order(boxes: &mut [QuadBox]) {
    if boxes.len() <= 1 {
        return;
    }
    boxes.sort_by(|a, b| {
        a.points[0][1]
            .total_cmp(&b.points[0][1])
            .then_with(|| a.points[0][0].total_cmp(&b.points[0][0]))
    });
    let mut row_start = 0usize;
    let mut row_anchor_y = boxes[0].points[0][1];
    for i in 1..boxes.len() {
        let y = boxes[i].points[0][1];
        if !((y - row_anchor_y).abs() <= 10.0) {
            boxes[row_start..i].sort_by(|a, b| {
                a.points[0][0]
                    .total_cmp(&b.points[0][0])
                    .then_with(|| a.points[0][1].total_cmp(&b.points[0][1]))
            });
            row_start = i;
            row_anchor_y = y;
        }
    }
    boxes[row_start..].sort_by(|a, b| {
        a.points[0][0]
            .total_cmp(&b.points[0][0])
            .then_with(|| a.points[0][1].total_cmp(&b.points[0][1]))
    });
}

/// Sorts merged OCR lines in strict total reading order: top-to-bottom by center `cy`,
/// then linearly grouped into rows (anchor `|cy - row_anchor_cy| <= min_h * 0.55`) sorted left-to-right.
fn sort_raw_lines_reading_order(kept: &mut [RawOcrLine]) {
    if kept.len() <= 1 {
        return;
    }
    let line_cy = |l: &RawOcrLine| l.abs_bbox[1] + l.abs_bbox[3] * 0.5;
    kept.sort_by(|a, b| {
        line_cy(a)
            .total_cmp(&line_cy(b))
            .then_with(|| a.abs_bbox[0].total_cmp(&b.abs_bbox[0]))
            .then_with(|| a.abs_bbox[1].total_cmp(&b.abs_bbox[1]))
    });
    let mut row_start = 0usize;
    let mut row_anchor_cy = line_cy(&kept[0]);
    let mut row_anchor_h = kept[0].abs_bbox[3].max(1.0);
    for i in 1..kept.len() {
        let cy = line_cy(&kept[i]);
        let h = kept[i].abs_bbox[3].max(1.0);
        let thresh = row_anchor_h.min(h) * 0.55;
        if !((cy - row_anchor_cy).abs() <= thresh) {
            kept[row_start..i].sort_by(|a, b| {
                a.abs_bbox[0]
                    .total_cmp(&b.abs_bbox[0])
                    .then_with(|| line_cy(a).total_cmp(&line_cy(b)))
            });
            row_start = i;
            row_anchor_cy = cy;
            row_anchor_h = h;
        }
    }
    kept[row_start..].sort_by(|a, b| {
        a.abs_bbox[0]
            .total_cmp(&b.abs_bbox[0])
            .then_with(|| line_cy(a).total_cmp(&line_cy(b)))
    });
}

/// Extracts oriented text boxes from a DBNet probability map `[map_h, map_w]`.
pub fn extract_dbnet_boxes(
    prob_map: &[f32],
    map_w: usize,
    map_h: usize,
    orig_w: f32,
    orig_h: f32,
    cfg: &DbNetConfig,
) -> Vec<QuadBox> {
    if map_w == 0 || map_h == 0 || prob_map.len() < map_w * map_h {
        return Vec::new();
    }
    let total = map_w * map_h;
    let mut raw_mask = vec![0u8; total];
    for i in 0..total {
        if prob_map[i] >= cfg.thresh {
            raw_mask[i] = 1;
        }
    }

    let work_mask = if cfg.use_dilation {
        let mut dilated = vec![0u8; total];
        for y in 0..map_h {
            let y0 = y.saturating_sub(1);
            let y1 = (y + 1).min(map_h - 1);
            for x in 0..map_w {
                if raw_mask[y * map_w + x] == 0 {
                    continue;
                }
                let x0 = x.saturating_sub(1);
                let x1 = (x + 1).min(map_w - 1);
                for yy in y0..=y1 {
                    let row = yy * map_w;
                    for xx in x0..=x1 {
                        dilated[row + xx] = 1;
                    }
                }
            }
        }
        dilated
    } else {
        raw_mask.clone()
    };

    let mut visited = vec![0u8; total];
    let mut queue: Vec<(usize, usize)> = Vec::new();
    let mut boxes = Vec::new();
    let scale_x = orig_w / map_w as f32;
    let scale_y = orig_h / map_h as f32;

    for sy in 0..map_h {
        for sx in 0..map_w {
            let start_idx = sy * map_w + sx;
            if work_mask[start_idx] == 0 || visited[start_idx] != 0 {
                continue;
            }
            visited[start_idx] = 1;
            queue.clear();
            queue.push((sx, sy));

            let mut head = 0usize;
            let mut min_x = sx;
            let mut max_x = sx;
            let mut min_y = sy;
            let mut max_y = sy;
            let mut raw_sum = 0.0f32;
            let mut raw_count = 0usize;
            let mut all_sum = 0.0f32;

            while head < queue.len() {
                let (cx, cy) = queue[head];
                head += 1;
                let idx = cy * map_w + cx;
                let p = prob_map[idx];
                all_sum += p;
                if raw_mask[idx] != 0 {
                    raw_sum += p;
                    raw_count += 1;
                }
                min_x = min_x.min(cx);
                max_x = max_x.max(cx);
                min_y = min_y.min(cy);
                max_y = max_y.max(cy);

                let y0 = cy.saturating_sub(1);
                let y1 = (cy + 1).min(map_h - 1);
                let x0 = cx.saturating_sub(1);
                let x1 = (cx + 1).min(map_w - 1);
                for ny in y0..=y1 {
                    for nx in x0..=x1 {
                        let nidx = ny * map_w + nx;
                        if work_mask[nidx] != 0 && visited[nidx] == 0 {
                            visited[nidx] = 1;
                            queue.push((nx, ny));
                        }
                    }
                }
            }

            if queue.len() < 9 || (max_x - min_x + 1) < 3 || (max_y - min_y + 1) < 3 {
                continue;
            }
            let score = if raw_count > 0 {
                raw_sum / raw_count as f32
            } else {
                all_sum / queue.len() as f32
            };
            if score < cfg.box_thresh {
                continue;
            }

            // Collect boundary points of the component to keep convex hull O(P log P) tiny.
            let mut boundary = Vec::new();
            for &(px, py) in &queue {
                let is_edge = px == 0
                    || px + 1 == map_w
                    || py == 0
                    || py + 1 == map_h
                    || work_mask[py * map_w + px - 1] == 0
                    || work_mask[py * map_w + px + 1] == 0
                    || work_mask[(py - 1) * map_w + px] == 0
                    || work_mask[(py + 1) * map_w + px] == 0;
                if is_edge {
                    boundary.push([px as f32 + 0.5, py as f32 + 0.5]);
                }
            }

            let Some(rect_pts) = min_area_rect_unclipped(&boundary, cfg.unclip_ratio) else {
                continue;
            };

            let mut scaled = [[0.0f32; 2]; 4];
            for (i, pt) in rect_pts.iter().enumerate() {
                scaled[i] = [
                    (pt[0] * scale_x).clamp(0.0, orig_w),
                    (pt[1] * scale_y).clamp(0.0, orig_h),
                ];
            }
            let ordered = order_quad_points(scaled);
            let top_w = dist_2d(ordered[0], ordered[1]);
            let bot_w = dist_2d(ordered[3], ordered[2]);
            let left_h = dist_2d(ordered[0], ordered[3]);
            let right_h = dist_2d(ordered[1], ordered[2]);
            if top_w.max(bot_w) < cfg.min_box_size || left_h.max(right_h) < cfg.min_box_size {
                continue;
            }

            boxes.push(QuadBox {
                points: ordered,
                score,
            });
            if boxes.len() >= cfg.max_candidates {
                break;
            }
        }
        if boxes.len() >= cfg.max_candidates {
            break;
        }
    }

    sort_dbnet_boxes_reading_order(&mut boxes);
    boxes
}

fn dist_2d(a: [f32; 2], b: [f32; 2]) -> f32 {
    let dx = a[0] - b[0];
    let dy = a[1] - b[1];
    (dx * dx + dy * dy).sqrt()
}

fn convex_hull(points: &[[f32; 2]]) -> Vec<[f32; 2]> {
    if points.len() <= 2 {
        return points.to_vec();
    }
    let mut pts = points.to_vec();
    pts.sort_by(|a, b| a[0].total_cmp(&b[0]).then_with(|| a[1].total_cmp(&b[1])));
    pts.dedup_by(|a, b| (a[0] - b[0]).abs() < 1e-4 && (a[1] - b[1]).abs() < 1e-4);
    if pts.len() <= 2 {
        return pts;
    }

    let cross = |o: [f32; 2], a: [f32; 2], b: [f32; 2]| -> f32 {
        (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
    };

    let mut lower = Vec::with_capacity(pts.len());
    for &p in &pts {
        while lower.len() >= 2 && cross(lower[lower.len() - 2], lower[lower.len() - 1], p) <= 0.0 {
            lower.pop();
        }
        lower.push(p);
    }

    let mut upper = Vec::with_capacity(pts.len());
    for &p in pts.iter().rev() {
        while upper.len() >= 2 && cross(upper[upper.len() - 2], upper[upper.len() - 1], p) <= 0.0 {
            upper.pop();
        }
        upper.push(p);
    }

    lower.pop();
    upper.pop();
    lower.extend(upper);
    lower
}

fn min_area_rect_unclipped(points: &[[f32; 2]], unclip_ratio: f32) -> Option<[[f32; 2]; 4]> {
    let hull = convex_hull(points);
    if hull.is_empty() {
        return None;
    }
    if hull.len() == 1 {
        return None;
    }

    let mut best_area = f32::MAX;
    let mut best_params = None;

    for i in 0..hull.len() {
        let a = hull[i];
        let b = hull[(i + 1) % hull.len()];
        let edge_x = b[0] - a[0];
        let edge_y = b[1] - a[1];
        let len = (edge_x * edge_x + edge_y * edge_y).sqrt();
        if len < 1e-5 {
            continue;
        }
        let ux = edge_x / len;
        let uy = edge_y / len;
        let vx = -uy;
        let vy = ux;

        let mut min_u = f32::MAX;
        let mut max_u = f32::MIN;
        let mut min_v = f32::MAX;
        let mut max_v = f32::MIN;

        for p in &hull {
            let pu = p[0] * ux + p[1] * uy;
            let pv = p[0] * vx + p[1] * vy;
            min_u = min_u.min(pu);
            max_u = max_u.max(pu);
            min_v = min_v.min(pv);
            max_v = max_v.max(pv);
        }

        let w = (max_u - min_u).max(1.0);
        let h = (max_v - min_v).max(1.0);
        let area = w * h;
        if area < best_area {
            best_area = area;
            best_params = Some((ux, uy, vx, vy, min_u, max_u, min_v, max_v, w, h));
        }
    }

    let (ux, uy, vx, vy, min_u, max_u, min_v, max_v, w, h) = best_params?;
    let perim = 2.0 * (w + h);
    let expand = if perim > 1e-5 {
        (w * h) * unclip_ratio / perim
    } else {
        0.0
    };
    let u0 = min_u - expand;
    let u1 = max_u + expand;
    let v0 = min_v - expand;
    let v1 = max_v + expand;

    let project_back = |u: f32, v: f32| -> [f32; 2] { [u * ux + v * vx, u * uy + v * vy] };
    Some([
        project_back(u0, v0),
        project_back(u1, v0),
        project_back(u1, v1),
        project_back(u0, v1),
    ])
}

/// Orders 4 vertices as `[TL, TR, BR, BL]` matching RapidOCR `order_points_clockwise`.
pub fn order_quad_points(pts: [[f32; 2]; 4]) -> [[f32; 2]; 4] {
    let mut x_sorted = pts;
    x_sorted.sort_by(|a, b| a[0].total_cmp(&b[0]).then_with(|| a[1].total_cmp(&b[1])));

    let (tl, bl) = if x_sorted[0][1] <= x_sorted[1][1] {
        (x_sorted[0], x_sorted[1])
    } else {
        (x_sorted[1], x_sorted[0])
    };
    let (tr, br) = if x_sorted[2][1] <= x_sorted[3][1] {
        (x_sorted[2], x_sorted[3])
    } else {
        (x_sorted[3], x_sorted[2])
    };
    [tl, tr, br, bl]
}

/// Extracts an upright RGB8 crop from `src_rgb` over an oriented `QuadBox` using bilinear sampling.
/// Automatically rotates vertical text crops (`h / w >= 1.5`) 90 degrees counterclockwise.
pub fn crop_quad_rgb(
    src_rgb: &[u8],
    src_w: u32,
    src_h: u32,
    quad: &QuadBox,
) -> (Vec<u8>, u32, u32) {
    let [tl, tr, br, bl] = quad.points;
    let crop_w = dist_2d(tl, tr).max(dist_2d(bl, br)).round().max(1.0) as u32;
    let crop_h = dist_2d(tl, bl).max(dist_2d(tr, br)).round().max(1.0) as u32;

    let sw = src_w.max(1) as usize;
    let sh = src_h.max(1) as usize;
    let cw = crop_w as usize;
    let ch = crop_h as usize;

    let mut out = vec![0u8; cw * ch * 3];
    if src_rgb.len() < sw * sh * 3 {
        return (out, crop_w, crop_h);
    }

    for y in 0..ch {
        let v = if ch > 1 {
            y as f32 / (ch - 1) as f32
        } else {
            0.5
        };
        for x in 0..cw {
            let u = if cw > 1 {
                x as f32 / (cw - 1) as f32
            } else {
                0.5
            };

            let sx = (1.0 - u) * (1.0 - v) * tl[0]
                + u * (1.0 - v) * tr[0]
                + u * v * br[0]
                + (1.0 - u) * v * bl[0];
            let sy = (1.0 - u) * (1.0 - v) * tl[1]
                + u * (1.0 - v) * tr[1]
                + u * v * br[1]
                + (1.0 - u) * v * bl[1];

            let clamped_x = sx.clamp(0.0, (sw - 1) as f32);
            let clamped_y = sy.clamp(0.0, (sh - 1) as f32);
            let x0 = clamped_x.floor() as usize;
            let x1 = (x0 + 1).min(sw - 1);
            let y0 = clamped_y.floor() as usize;
            let y1 = (y0 + 1).min(sh - 1);
            let wx = clamped_x - x0 as f32;
            let wy = clamped_y - y0 as f32;

            let i00 = (y0 * sw + x0) * 3;
            let i10 = (y0 * sw + x1) * 3;
            let i01 = (y1 * sw + x0) * 3;
            let i11 = (y1 * sw + x1) * 3;
            let dst = (y * cw + x) * 3;

            for c in 0..3 {
                let top = src_rgb[i00 + c] as f32 * (1.0 - wx) + src_rgb[i10 + c] as f32 * wx;
                let bot = src_rgb[i01 + c] as f32 * (1.0 - wx) + src_rgb[i11 + c] as f32 * wx;
                out[dst + c] = (top * (1.0 - wy) + bot * wy).round().clamp(0.0, 255.0) as u8;
            }
        }
    }

    if crop_h as f32 / crop_w.max(1) as f32 >= 1.5 {
        let mut rot = vec![0u8; cw * ch * 3];
        // Rotate 90 degrees CCW: new_w = ch, new_h = cw; dst(ny, nx) = src(nx, ch - 1 - ny) -> Wait:
        // Standard CCW 90 deg: (x, y) -> (y, cw - 1 - x) so new row ny = cw - 1 - x, new col nx = y.
        for y in 0..ch {
            for x in 0..cw {
                let ny = cw - 1 - x;
                let nx = y;
                let s = (y * cw + x) * 3;
                let d = (ny * ch + nx) * 3;
                rot[d..d + 3].copy_from_slice(&out[s..s + 3]);
            }
        }
        return (rot, crop_h, crop_w);
    }

    (out, crop_w, crop_h)
}

/// Builds a batch recognition tensor `[B, 3, target_h, batch_w]` in normalized BGR CHW order.
/// Returns `(tensor_data, batch_size, batch_width)`.
pub fn build_rec_batch_chw_bgr(
    crops: &[(Vec<u8>, u32, u32)],
    target_h: u32,
) -> (Vec<f32>, usize, usize) {
    let b = crops.len();
    if b == 0 {
        return (Vec::new(), 0, 0);
    }
    let th = target_h.max(8);
    let min_ratio = 320.0f32 / th as f32;
    let mut max_ratio = min_ratio;
    for (_, w, h) in crops {
        let r = (*w).max(1) as f32 / (*h).max(1) as f32;
        if r > max_ratio {
            max_ratio = r;
        }
    }
    let batch_w = ((th as f32 * max_ratio).ceil() as u32).clamp(32, 2048);
    let bw = batch_w as usize;
    let bh = th as usize;
    let plane = bh * bw;
    let sample_stride = 3 * plane;
    let mut out = vec![0.0f32; b * sample_stride];

    for (idx, (rgb, cw, ch)) in crops.iter().enumerate() {
        let ratio = (*cw).max(1) as f32 / (*ch).max(1) as f32;
        let resized_w = ((th as f32 * ratio).ceil() as u32).clamp(1, batch_w);
        let resized = resize_rgb_bilinear(rgb, *cw, *ch, resized_w, th);
        let rw = resized_w as usize;

        let sample_slice = &mut out[idx * sample_stride..(idx + 1) * sample_stride];
        let (b_plane, rest) = sample_slice.split_at_mut(plane);
        let (g_plane, r_plane) = rest.split_at_mut(plane);

        for y in 0..bh {
            for x in 0..rw {
                let s = (y * rw + x) * 3;
                let d = y * bw + x;
                r_plane[d] = (resized[s] as f32 / 255.0 - 0.5) / 0.5;
                g_plane[d] = (resized[s + 1] as f32 / 255.0 - 0.5) / 0.5;
                b_plane[d] = (resized[s + 2] as f32 / 255.0 - 0.5) / 0.5;
            }
        }
    }

    (out, b, bw)
}

/// Builds RapidOCR's CTC character lookup table from the ONNX model's `character` metadata string.
/// Mirrors `CTCLabelDecode`: lines -> append `" "` -> insert `"blank"` at index `0`.
pub fn build_ctc_charset(raw_metadata_character: &str) -> Vec<String> {
    let mut chars: Vec<String> = raw_metadata_character
        .lines()
        .map(|line| line.trim_end_matches('\r').to_string())
        .collect();
    chars.push(" ".to_string());
    chars.insert(0, "blank".to_string());
    chars
}

/// Greedy CTC decoder for a single sample's logits `[seq_len, num_classes]`.
/// Returns `(decoded_text, mean_token_confidence)`.
pub fn ctc_greedy_decode(
    logits: &[f32],
    seq_len: usize,
    num_classes: usize,
    charset: &[String],
) -> (String, f32) {
    if seq_len == 0 || num_classes == 0 || logits.len() < seq_len * num_classes {
        return (String::new(), 0.0);
    }

    let mut out = String::new();
    let mut prev_idx: Option<usize> = None;
    let mut score_sum = 0.0f32;
    let mut score_count = 0usize;

    for t in 0..seq_len {
        let row = &logits[t * num_classes..(t + 1) * num_classes];
        let mut best_idx = 0usize;
        let mut best_val = f32::NEG_INFINITY;
        for (c, &val) in row.iter().enumerate() {
            if val > best_val {
                best_val = val;
                best_idx = c;
            }
        }

        if best_idx != 0 && prev_idx != Some(best_idx) {
            if let Some(ch) = charset.get(best_idx) {
                out.push_str(ch);
                score_sum += best_val;
                score_count += 1;
            }
        }
        prev_idx = Some(best_idx);
    }

    let mean_score = if score_count > 0 {
        score_sum / score_count as f32
    } else {
        0.0
    };
    (out.trim().to_string(), mean_score)
}

fn overlap_ratio(a0: f32, a1: f32, b0: f32, b1: f32) -> f32 {
    let inter = (a1.min(b1) - a0.max(b0)).max(0.0);
    let min_len = (a1 - a0).min(b1 - b0).max(1e-3);
    inter / min_len
}

fn is_better_line(candidate: &RawOcrLine, incumbent: &RawOcrLine) -> bool {
    let cand_away = candidate.edge_margin >= 24.0;
    let inc_away = incumbent.edge_margin >= 24.0;
    if cand_away != inc_away {
        return cand_away;
    }
    let cand_chars = candidate.text.chars().count();
    let inc_chars = incumbent.text.chars().count();
    if cand_chars != inc_chars {
        return cand_chars > inc_chars;
    }
    candidate.confidence > incumbent.confidence
}

/// Deduplicates overlapping slice detections and sorts lines into top-to-bottom, left-to-right reading order.
pub fn merge_and_sort_sliced_lines(
    lines: Vec<RawOcrLine>,
    img_w: f32,
    img_h: f32,
) -> Vec<OcrLineBox> {
    let mut kept: Vec<RawOcrLine> = Vec::with_capacity(lines.len());
    for cand in lines {
        if cand.text.trim().is_empty() || !cand.abs_bbox.iter().all(|v| v.is_finite()) {
            continue;
        }
        let cx0 = cand.abs_bbox[0];
        let cy0 = cand.abs_bbox[1];
        let cx1 = cx0 + cand.abs_bbox[2];
        let cy1 = cy0 + cand.abs_bbox[3];

        let dup_idx = kept.iter().position(|inc| {
            let ix0 = inc.abs_bbox[0];
            let iy0 = inc.abs_bbox[1];
            let ix1 = ix0 + inc.abs_bbox[2];
            let iy1 = iy0 + inc.abs_bbox[3];
            let y_ov = overlap_ratio(cy0, cy1, iy0, iy1);
            let x_ov = overlap_ratio(cx0, cx1, ix0, ix1);
            y_ov >= 0.5 && x_ov >= 0.5
        });

        match dup_idx {
            Some(idx) => {
                if is_better_line(&cand, &kept[idx]) {
                    kept[idx] = cand;
                }
            }
            None => kept.push(cand),
        }
    }

    sort_raw_lines_reading_order(&mut kept);

    let safe_w = img_w.max(1.0);
    let safe_h = img_h.max(1.0);
    kept.into_iter()
        .map(|item| {
            let x = (item.abs_bbox[0] / safe_w).clamp(0.0, 1.0);
            let y = (item.abs_bbox[1] / safe_h).clamp(0.0, 1.0);
            let w = (item.abs_bbox[2] / safe_w).clamp(0.0, 1.0 - x);
            let h = (item.abs_bbox[3] / safe_h).clamp(0.0, 1.0 - y);
            OcrLineBox {
                text: item.text,
                bbox: Some([x, y, w, h]),
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vertical_slicing_keeps_normal_images_whole_and_slices_long_screenshots_with_overlap() {
        assert_eq!(
            plan_vertical_slices(1920, 1080),
            vec![VerticalSlice {
                y_start: 0,
                y_end: 1080
            }]
        );
        assert_eq!(
            plan_vertical_slices(1080, 1800),
            vec![VerticalSlice {
                y_start: 0,
                y_end: 1800
            }]
        );

        let slices = plan_vertical_slices(1080, 3000);
        assert_eq!(
            slices,
            vec![
                VerticalSlice {
                    y_start: 0,
                    y_end: 1280
                },
                VerticalSlice {
                    y_start: 1080,
                    y_end: 2360
                },
                VerticalSlice {
                    y_start: 1720,
                    y_end: 3000
                },
            ]
        );
    }

    #[test]
    fn det_resize_and_bgr_normalization_match_rapidocr_contract() {
        assert_eq!(compute_det_resize_dims(1920, 1080, 1280), (1280, 736));
        assert_eq!(compute_det_resize_dims(800, 600, 1280), (800, 608));
        assert_eq!(compute_det_resize_dims(10, 10, 1280), (32, 32));

        // 1x1 pure red pixel RGB(255, 0, 0) -> BGR [-1.0, -1.0, +1.0]
        let tensor = rgb_to_det_chw_bgr(&[255, 0, 0], 1, 1);
        assert_eq!(tensor.len(), 3);
        assert!((tensor[0] - (-1.0)).abs() < 1e-5); // B
        assert!((tensor[1] - (-1.0)).abs() < 1e-5); // G
        assert!((tensor[2] - 1.0).abs() < 1e-5); // R
    }

    #[test]
    fn dbnet_extracts_oriented_box_and_crops_cleanly() {
        let map_w = 64usize;
        let map_h = 64usize;
        let mut prob = vec![0.0f32; map_w * map_h];
        for y in 20..30 {
            for x in 12..44 {
                prob[y * map_w + x] = 0.92;
            }
        }
        let boxes = extract_dbnet_boxes(&prob, map_w, map_h, 128.0, 128.0, &DbNetConfig::default());
        assert_eq!(boxes.len(), 1);
        let b = &boxes[0];
        assert!(b.score > 0.85);
        // Unclip expands box beyond initial [24..88, 40..60]
        assert!(b.points[0][0] < 24.0);
        assert!(b.points[1][0] > 88.0);
        assert!(b.points[0][1] < 40.0);
        assert!(b.points[3][1] > 60.0);

        // Crop from synthetic RGB image
        let src = vec![200u8; 128 * 128 * 3];
        let (crop, cw, ch) = crop_quad_rgb(&src, 128, 128, b);
        assert!(cw > 60 && ch > 20);
        assert_eq!(crop.len(), cw as usize * ch as usize * 3);
    }

    #[test]
    fn rec_batch_and_ctc_decoder_handle_blank_duplicates_and_space() {
        let charset = build_ctc_charset("素\r\n记\nA\n");
        assert_eq!(charset, vec!["blank", "素", "记", "A", " "]);

        // Timesteps: [素, 素, blank, 记, space, A] -> "素记 A"
        let num_classes = charset.len();
        let seq = [1usize, 1, 0, 2, 4, 3];
        let mut logits = vec![0.01f32; seq.len() * num_classes];
        for (t, &cls) in seq.iter().enumerate() {
            logits[t * num_classes + cls] = 0.95;
        }
        let (text, conf) = ctc_greedy_decode(&logits, seq.len(), num_classes, &charset);
        assert_eq!(text, "素记 A");
        assert!((conf - 0.95).abs() < 1e-5);

        let (batch_data, b, bw) =
            build_rec_batch_chw_bgr(&[(vec![255u8; 40 * 20 * 3], 40, 20)], 48);
        assert_eq!(b, 1);
        assert_eq!(bw, 320);
        assert_eq!(batch_data.len(), 3 * 48 * 320);
    }

    #[test]
    fn slice_merger_deduplicates_overlaps_and_sorts_reading_order() {
        let merged = merge_and_sort_sliced_lines(
            vec![
                RawOcrLine {
                    text: "第一行".into(),
                    confidence: 0.96,
                    abs_bbox: [20.0, 40.0, 200.0, 32.0],
                    edge_margin: f32::MAX,
                },
                RawOcrLine {
                    text: "接缝截断".into(),
                    confidence: 0.85,
                    abs_bbox: [20.0, 1230.0, 200.0, 32.0],
                    edge_margin: 8.0, // near slice seam
                },
                RawOcrLine {
                    text: "接缝截断完整内容".into(),
                    confidence: 0.93,
                    abs_bbox: [20.0, 1232.0, 240.0, 32.0],
                    edge_margin: 150.0, // interior of next slice
                },
                RawOcrLine {
                    text: "右栏".into(),
                    confidence: 0.90,
                    abs_bbox: [300.0, 42.0, 120.0, 30.0],
                    edge_margin: f32::MAX,
                },
            ],
            1000.0,
            2000.0,
        );

        assert_eq!(merged.len(), 3);
        assert_eq!(merged[0].text, "第一行");
        assert_eq!(merged[1].text, "右栏");
        assert_eq!(merged[2].text, "接缝截断完整内容");
    }

    #[test]
    fn reading_order_sort_never_panics_on_staggered_cycles_or_nan() {
        let make_box = |x: f32, y: f32| QuadBox {
            points: [[x, y], [x + 40.0, y], [x + 40.0, y + 20.0], [x, y + 20.0]],
            score: 0.9,
        };
        let mut cycle_boxes = vec![
            make_box(300.0, 100.0),
            make_box(200.0, 108.0),
            make_box(100.0, 115.0),
            make_box(f32::NAN, f32::NAN),
        ];
        for idx in 0..120 {
            let y = 200.0 + idx as f32 * 4.0;
            let x = if idx % 3 == 0 {
                320.0
            } else if idx % 3 == 1 {
                160.0
            } else {
                40.0
            };
            cycle_boxes.push(make_box(x, y));
        }
        sort_dbnet_boxes_reading_order(&mut cycle_boxes);
        assert_eq!(cycle_boxes.len(), 124);
        assert!((cycle_boxes[0].points[0][1] - 108.0).abs() < 1e-4);
        assert!((cycle_boxes[0].points[0][0] - 200.0).abs() < 1e-4);
        assert!((cycle_boxes[1].points[0][1] - 100.0).abs() < 1e-4);
        assert!((cycle_boxes[1].points[0][0] - 300.0).abs() < 1e-4);
        assert!((cycle_boxes[2].points[0][1] - 115.0).abs() < 1e-4);
        assert!((cycle_boxes[2].points[0][0] - 100.0).abs() < 1e-4);

        let mut cycle_lines = vec![
            RawOcrLine {
                text: "A".into(),
                confidence: 0.9,
                abs_bbox: [300.0, 85.0, 60.0, 30.0], // cy=100
                edge_margin: f32::MAX,
            },
            RawOcrLine {
                text: "B".into(),
                confidence: 0.9,
                abs_bbox: [200.0, 97.0, 60.0, 30.0], // cy=112
                edge_margin: f32::MAX,
            },
            RawOcrLine {
                text: "C".into(),
                confidence: 0.9,
                abs_bbox: [100.0, 109.0, 60.0, 30.0], // cy=124
                edge_margin: f32::MAX,
            },
            RawOcrLine {
                text: "NaN".into(),
                confidence: 0.9,
                abs_bbox: [f32::NAN, 30.0, 40.0, 20.0],
                edge_margin: f32::MAX,
            },
        ];
        for idx in 0..120 {
            let y = 220.0 + idx as f32 * 6.0;
            let x = match idx % 3 {
                0 => 400.0,
                1 => 220.0,
                _ => 20.0,
            };
            cycle_lines.push(RawOcrLine {
                text: format!("L{idx}"),
                confidence: 0.9,
                abs_bbox: [x, y, 50.0, 30.0],
                edge_margin: f32::MAX,
            });
        }
        let mut raw_with_nan = cycle_lines.clone();
        sort_raw_lines_reading_order(&mut raw_with_nan);
        assert_eq!(raw_with_nan.len(), 124);

        let merged = merge_and_sort_sliced_lines(cycle_lines, 1000.0, 2000.0);
        assert_eq!(merged.len(), 123);
        assert!(merged.iter().all(|item| {
            item.bbox.is_some_and(|[x, y, w, h]| {
                x.is_finite() && y.is_finite() && w.is_finite() && h.is_finite()
            })
        }));
    }

    #[test]
    fn extract_dbnet_boxes_handles_multi_row_staggered_probability_map() {
        let map_w = 240usize;
        let map_h = 240usize;
        let mut prob = vec![0.0f32; map_w * map_h];
        // 12 staggered text blobs across 4 rows with 5-8px vertical offsets
        for idx in 0..12 {
            let row = idx / 3;
            let col = idx % 3;
            let y0 = 16 + row * 48 + (2 - col) * 6;
            let x0 = 16 + col * 72;
            for y in y0..y0 + 10 {
                for x in x0..x0 + 44 {
                    prob[y * map_w + x] = 0.94;
                }
            }
        }
        let boxes = extract_dbnet_boxes(&prob, map_w, map_h, 480.0, 480.0, &DbNetConfig::default());
        assert_eq!(boxes.len(), 12);
    }
}
