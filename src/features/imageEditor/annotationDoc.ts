import { computeEditorTextLayout, estimateFallbackTextLine } from "./textLayout";

/**
 * 双端统一矢量标注 Sidecar（AnnotationDocV1）与缩放/矩形归一化纯函数模块。
 *
 * 零 Konva / DOM 依赖，既供 PC `ImageEditor` / `ImageLightbox` / `MainWindow` 使用，
 * 也保证与 Android `AnnotationDocCodec.kt` 字段与坐标语义 100% 一致。
 */

export type AnnotationKind =
  | "brush"
  | "highlighter"
  | "arrow"
  | "rect"
  | "ellipse"
  | "text"
  | "step"
  | "mosaic";

export interface AnnotationDocPointV1 {
  x: number;
  y: number;
}

export interface AnnotationDocObjectV1 {
  id: string;
  kind: AnnotationKind;
  color: string;
  widthFraction: number;
  points: AnnotationDocPointV1[];
  text?: string;
  textBg?: boolean;
  stepNumber?: number;
  scale?: number;
  scaleX?: number;
  scaleY?: number;
  rotation?: number;
  anchor?: "topLeft" | "center";
}

export interface AnnotationDocV1 {
  version: 1;
  rotationSteps: number;
  baseKey?: string;
  objects: AnnotationDocObjectV1[];
}

export interface ImageBox {
  left: number;
  top: number;
  width: number;
  height: number;
}

export interface EditorObjectLike {
  id: string;
  kind: AnnotationKind;
  points?: number[];
  x?: number;
  y?: number;
  width?: number;
  height?: number;
  text?: string;
  textBg?: boolean;
  stepNumber?: number;
  stroke: string;
  strokeWidth: number;
  rotation?: number;
  scaleX?: number;
  scaleY?: number;
}

const VALID_KINDS: ReadonlySet<string> = new Set<AnnotationKind>([
  "brush",
  "highlighter",
  "arrow",
  "rect",
  "ellipse",
  "text",
  "step",
  "mosaic",
]);

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v));
}

function finiteOr(v: unknown, fallback: number): number {
  return typeof v === "number" && Number.isFinite(v) ? v : fallback;
}

/** 安全归一化矩形，同时防御负宽高与 NaN/Infinity（根治 Konva 负圆角抛 IndexSizeError）。 */
export function safeNormalizeRect(x: number, y: number, w: number, h: number) {
  const sx = finiteOr(x, 0);
  const sy = finiteOr(y, 0);
  const sw = finiteOr(w, 0);
  const sh = finiteOr(h, 0);
  return {
    x: sw < 0 ? sx + sw : sx,
    y: sh < 0 ? sy + sh : sy,
    width: Math.max(0, Math.abs(sw)),
    height: Math.max(0, Math.abs(sh)),
  };
}

/** 扁平化附件键（与 Android `AnnotatorSpec.backupKeyForImageRef` 1:1 对齐）。 */
export function backupKeyForImageRef(imageRef: string): string {
  const cleaned = imageRef
    .trim()
    .replace(/^[/\\]+/, "")
    .replace(/[/\\]/g, "_")
    .replace(/[^\w.-]/g, "_");
  return cleaned || "unnamed.png";
}

/** 取末段文件名并清洗（兼容存量按 basename 存放的 originals）。 */
export function basenameForImageRef(imageRef: string): string {
  const base = imageRef.trim().split(/[/\\]/).pop() ?? "";
  const cleaned = base.replace(/[^\w.-]/g, "_");
  return cleaned || "unnamed.png";
}

/** 返回去重后的候选查询键列表（扁平键优先，basename 回退）。 */
export function annotationKeyCandidates(imageRef: string): string[] {
  const primary = backupKeyForImageRef(imageRef);
  const fallback = basenameForImageRef(imageRef);
  return primary === fallback ? [primary] : [primary, fallback];
}

/** 为基于旧烘图/裁剪图二次加注保存的底图键名（不覆盖真原图）。 */
export function baseBackupKeyForImageRef(keyOrRef: string): string {
  return `base_${basenameForImageRef(keyOrRef)}`;
}

/** 基于文件头魔数推断真实 MIME，避免 `.png` 标注图还原 `.jpg` 真原图时 MIME 错配。 */
export function detectImageMime(bytes: Uint8Array, fallbackExt = "png"): string {
  if (
    bytes.length >= 4 &&
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47
  ) {
    return "image/png";
  }
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return "image/jpeg";
  }
  if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    return "image/webp";
  }
  if (
    bytes.length >= 4 &&
    bytes[0] === 0x47 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x38
  ) {
    return "image/gif";
  }
  const cleanExt = fallbackExt.toLowerCase();
  if (cleanExt === "jpg" || cleanExt === "jpeg") return "image/jpeg";
  if (cleanExt === "webp") return "image/webp";
  if (cleanExt === "gif") return "image/gif";
  return "image/png";
}

/** 计算当前旋转角度下底图在 Stage 内的实际包围矩形。 */
export function getRotatedImageBox(
  drawSize: { width: number; height: number },
  stageSize: { width: number; height: number },
  rotationDeg: number,
): ImageBox {
  const rad = (rotationDeg * Math.PI) / 180;
  const absCos = Math.abs(Math.cos(rad));
  const absSin = Math.abs(Math.sin(rad));
  const width = Math.max(1, drawSize.width * absCos + drawSize.height * absSin);
  const height = Math.max(1, drawSize.width * absSin + drawSize.height * absCos);
  return {
    left: (stageSize.width - width) / 2,
    top: (stageSize.height - height) / 2,
    width,
    height,
  };
}

function normalizeColorHex(color: string): string {
  const trimmed = color.trim();
  if (/^#[0-9a-fA-F]{6}$/.test(trimmed)) return trimmed.toLowerCase();
  if (/^#[0-9a-fA-F]{3}$/.test(trimmed)) {
    const r = trimmed[1];
    const g = trimmed[2];
    const b = trimmed[3];
    return `#${r}${r}${g}${g}${b}${b}`.toLowerCase();
  }
  if (/^#[0-9a-fA-F]{8}$/.test(trimmed)) {
    return `#${trimmed.slice(3)}`.toLowerCase();
  }
  return "#d93829";
}

/** 将 Konva 节点局部坐标 (lx, ly) 经节点变换矩阵映射到 Stage 绝对坐标。 */
function transformNodePoint(
  lx: number,
  ly: number,
  ox: number,
  oy: number,
  scaleX: number,
  scaleY: number,
  rotationDeg: number,
): { x: number; y: number } {
  const sx = lx * scaleX;
  const sy = ly * scaleY;
  const rad = (rotationDeg * Math.PI) / 180;
  const c = Math.cos(rad);
  const s = Math.sin(rad);
  return {
    x: ox + sx * c - sy * s,
    y: oy + sx * s + sy * c,
  };
}

function toNormalizedPoint(px: number, py: number, box: ImageBox): AnnotationDocPointV1 {
  return {
    x: clamp((px - box.left) / Math.max(1, box.width), -0.5, 1.5),
    y: clamp((py - box.top) / Math.max(1, box.height), -0.5, 1.5),
  };
}

function fromNormalizedPoint(pt: AnnotationDocPointV1, box: ImageBox): { x: number; y: number } {
  return {
    x: box.left + pt.x * box.width,
    y: box.top + pt.y * box.height,
  };
}

/** 把 PC `EditorObject[]` 序列化为跨端统一 `AnnotationDocV1`。 */
export function serializeEditorObjectsToDoc(
  objects: readonly EditorObjectLike[],
  imageBox: ImageBox,
  rotationSteps: number,
  baseKey?: string,
): AnnotationDocV1 {
  const minSide = Math.max(1, Math.min(imageBox.width, imageBox.height));
  const normSteps = ((Math.round(rotationSteps) % 4) + 4) % 4;
  const out: AnnotationDocObjectV1[] = [];

  for (const obj of objects) {
    const ox = finiteOr(obj.x, 0);
    const oy = finiteOr(obj.y, 0);
    const sx = finiteOr(obj.scaleX, 1);
    const sy = finiteOr(obj.scaleY, 1);
    const rot = finiteOr(obj.rotation, 0);
    const widthFraction = clamp(finiteOr(obj.strokeWidth, 4) / minSide, 0.001, 0.25);
    const color = normalizeColorHex(obj.stroke || "#d93829");

    if (obj.kind === "brush" || obj.kind === "highlighter" || obj.kind === "arrow") {
      const pts = obj.points ?? [];
      const normPts: AnnotationDocPointV1[] = [];
      for (let i = 0; i + 1 < pts.length; i += 2) {
        const mapped = transformNodePoint(pts[i], pts[i + 1], ox, oy, sx, sy, rot);
        normPts.push(toNormalizedPoint(mapped.x, mapped.y, imageBox));
      }
      if (normPts.length === 0) continue;
      out.push({
        id: obj.id,
        kind: obj.kind,
        color,
        widthFraction,
        points: normPts,
      });
      continue;
    }

    if (obj.kind === "rect" || obj.kind === "mosaic") {
      const norm = safeNormalizeRect(ox, oy, (obj.width ?? 0) * sx, (obj.height ?? 0) * sy);
      const p0 = toNormalizedPoint(norm.x, norm.y, imageBox);
      const p1 = toNormalizedPoint(norm.x + norm.width, norm.y + norm.height, imageBox);
      out.push({
        id: obj.id,
        kind: obj.kind,
        color,
        widthFraction,
        points: [p0, p1],
        ...(Math.abs(rot) > 0.01 ? { rotation: rot } : {}),
      });
      continue;
    }

    if (obj.kind === "ellipse") {
      // Konva Ellipse 以中心 (ox + w/2, oy + h/2) 为变换原点
      const w = Math.abs(finiteOr(obj.width, 0));
      const h = Math.abs(finiteOr(obj.height, 0));
      const cx = ox + w / 2;
      const cy = oy + h / 2;
      const halfW = (w * Math.abs(sx)) / 2;
      const halfH = (h * Math.abs(sy)) / 2;
      const p0 = toNormalizedPoint(cx - halfW, cy - halfH, imageBox);
      const p1 = toNormalizedPoint(cx + halfW, cy + halfH, imageBox);
      out.push({
        id: obj.id,
        kind: "ellipse",
        color,
        widthFraction,
        points: [p0, p1],
        ...(Math.abs(rot) > 0.01 ? { rotation: rot } : {}),
      });
      continue;
    }

    if (obj.kind === "step") {
      const p = toNormalizedPoint(ox, oy, imageBox);
      const avgScale = (Math.abs(sx) + Math.abs(sy)) / 2;
      out.push({
        id: obj.id,
        kind: "step",
        color,
        widthFraction,
        points: [p],
        stepNumber: Math.max(1, Math.round(finiteOr(obj.stepNumber, 1))),
        ...(Math.abs(avgScale - 1) > 0.005 ? { scale: avgScale } : {}),
        ...(Math.abs(sx - 1) > 0.005 ? { scaleX: sx } : {}),
        ...(Math.abs(sy - 1) > 0.005 ? { scaleY: sy } : {}),
        ...(Math.abs(rot) > 0.01 ? { rotation: rot } : {}),
      });
      continue;
    }

    if (obj.kind === "text") {
      const p = toNormalizedPoint(ox, oy, imageBox);
      const avgScale = (Math.abs(sx) + Math.abs(sy)) / 2;
      out.push({
        id: obj.id,
        kind: "text",
        color,
        widthFraction,
        points: [p],
        text: obj.text ?? "",
        textBg: obj.textBg !== false,
        anchor: "topLeft",
        ...(Math.abs(avgScale - 1) > 0.005 ? { scale: avgScale } : {}),
        ...(Math.abs(sx - 1) > 0.005 ? { scaleX: sx } : {}),
        ...(Math.abs(sy - 1) > 0.005 ? { scaleY: sy } : {}),
        ...(Math.abs(rot) > 0.01 ? { rotation: rot } : {}),
      });
    }
  }

  return {
    version: 1,
    rotationSteps: normSteps,
    ...(baseKey ? { baseKey } : {}),
    objects: out,
  };
}

/** 将 `AnnotationDocV1` 反序列化为当前舞台尺寸下的 `EditorObjectLike[]`。 */
export function deserializeDocToEditorObjects(
  doc: AnnotationDocV1,
  imageBox: ImageBox,
): EditorObjectLike[] {
  const minSide = Math.max(1, Math.min(imageBox.width, imageBox.height));
  const out: EditorObjectLike[] = [];

  for (const obj of doc.objects) {
    if (!obj || !Array.isArray(obj.points) || obj.points.length === 0) continue;
    const strokeWidth = clamp(Math.round(obj.widthFraction * minSide * 10) / 10, 1, 64);
    const stroke = normalizeColorHex(obj.color || "#d93829");

    if (obj.kind === "brush" || obj.kind === "highlighter" || obj.kind === "arrow") {
      const flat: number[] = [];
      for (const pt of obj.points) {
        const mapped = fromNormalizedPoint(pt, imageBox);
        flat.push(mapped.x, mapped.y);
      }
      if (obj.kind === "arrow" && flat.length < 4) continue;
      out.push({
        id: obj.id,
        kind: obj.kind,
        x: 0,
        y: 0,
        points: flat,
        stroke,
        strokeWidth,
      });
      continue;
    }

    if (obj.kind === "rect" || obj.kind === "ellipse" || obj.kind === "mosaic") {
      if (obj.points.length < 2) continue;
      const a = fromNormalizedPoint(obj.points[0], imageBox);
      const b = fromNormalizedPoint(obj.points[obj.points.length - 1], imageBox);
      const norm = safeNormalizeRect(a.x, a.y, b.x - a.x, b.y - a.y);
      out.push({
        id: obj.id,
        kind: obj.kind,
        x: norm.x,
        y: norm.y,
        width: norm.width,
        height: norm.height,
        stroke,
        strokeWidth,
        ...(typeof obj.rotation === "number" ? { rotation: obj.rotation } : {}),
      });
      continue;
    }

    if (obj.kind === "step") {
      const p = fromNormalizedPoint(obj.points[0], imageBox);
      const fallbackScale = finiteOr(obj.scale, 1);
      out.push({
        id: obj.id,
        kind: "step",
        x: p.x,
        y: p.y,
        stepNumber: Math.max(1, Math.round(finiteOr(obj.stepNumber, 1))),
        stroke,
        strokeWidth,
        scaleX: finiteOr(obj.scaleX, fallbackScale),
        scaleY: finiteOr(obj.scaleY, fallbackScale),
        ...(typeof obj.rotation === "number" ? { rotation: obj.rotation } : {}),
      });
      continue;
    }

    if (obj.kind === "text") {
      const textValue = typeof obj.text === "string" ? obj.text : "";
      if (!textValue) continue;
      const p = fromNormalizedPoint(obj.points[0], imageBox);
      const fallbackScale = finiteOr(obj.scale, 1);
      const textBg = obj.textBg !== false;
      // 兼容 Android 端以文本中心保存的 anchor="center"，使用统一排版几何居中换算
      const layout = computeEditorTextLayout(
        { text: textValue, strokeWidth, textBg },
        estimateFallbackTextLine,
      );
      const sx = finiteOr(obj.scaleX, fallbackScale);
      const sy = finiteOr(obj.scaleY, fallbackScale);
      const offsetX = obj.anchor === "center" ? -(layout.boxWidth * sx) / 2 : 0;
      const offsetY = obj.anchor === "center" ? -(layout.boxHeight * sy) / 2 : 0;
      out.push({
        id: obj.id,
        kind: "text",
        x: p.x + offsetX,
        y: p.y + offsetY,
        text: textValue,
        textBg,
        stroke,
        strokeWidth,
        scaleX: sx,
        scaleY: sy,
        ...(typeof obj.rotation === "number" ? { rotation: obj.rotation } : {}),
      });
    }
  }

  return out;
}

/** 严格解析 sidecar JSON；版本不匹配或损坏时静默返回 null，绝不阻断打开图片。 */
export function parseAnnotationDoc(raw: string | null | undefined): AnnotationDocV1 | null {
  if (!raw || !raw.trim()) return null;
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return null;
    const obj = parsed as Record<string, unknown>;
    if (obj.version !== 1 || !Array.isArray(obj.objects)) return null;

    const rotationSteps = ((Math.round(finiteOr(obj.rotationSteps, 0)) % 4) + 4) % 4;
    const baseKey =
      typeof obj.baseKey === "string" && obj.baseKey.trim().length > 0
        ? obj.baseKey.trim()
        : undefined;

    const objects: AnnotationDocObjectV1[] = [];
    for (const item of obj.objects) {
      if (!item || typeof item !== "object" || Array.isArray(item)) continue;
      const rec = item as Record<string, unknown>;
      if (typeof rec.id !== "string" || !rec.id) continue;
      if (typeof rec.kind !== "string" || !VALID_KINDS.has(rec.kind)) continue;
      if (!Array.isArray(rec.points)) continue;

      const points: AnnotationDocPointV1[] = [];
      let badPoint = false;
      for (const p of rec.points) {
        if (!p || typeof p !== "object" || Array.isArray(p)) {
          badPoint = true;
          break;
        }
        const pt = p as Record<string, unknown>;
        if (
          typeof pt.x !== "number" ||
          !Number.isFinite(pt.x) ||
          typeof pt.y !== "number" ||
          !Number.isFinite(pt.y)
        ) {
          badPoint = true;
          break;
        }
        points.push({ x: pt.x, y: pt.y });
      }
      if (badPoint || points.length === 0) continue;

      objects.push({
        id: rec.id,
        kind: rec.kind as AnnotationKind,
        color: typeof rec.color === "string" ? normalizeColorHex(rec.color) : "#d93829",
        widthFraction: clamp(finiteOr(rec.widthFraction, 0.01), 0.001, 0.25),
        points,
        ...(typeof rec.text === "string" ? { text: rec.text } : {}),
        ...(typeof rec.textBg === "boolean" ? { textBg: rec.textBg } : {}),
        ...(typeof rec.stepNumber === "number" && Number.isFinite(rec.stepNumber)
          ? { stepNumber: rec.stepNumber }
          : {}),
        ...(typeof rec.scale === "number" && Number.isFinite(rec.scale)
          ? { scale: rec.scale }
          : {}),
        ...(typeof rec.scaleX === "number" && Number.isFinite(rec.scaleX)
          ? { scaleX: rec.scaleX }
          : {}),
        ...(typeof rec.scaleY === "number" && Number.isFinite(rec.scaleY)
          ? { scaleY: rec.scaleY }
          : {}),
        ...(typeof rec.rotation === "number" && Number.isFinite(rec.rotation)
          ? { rotation: rec.rotation }
          : {}),
        ...(rec.anchor === "topLeft" || rec.anchor === "center" ? { anchor: rec.anchor } : {}),
      });
    }

    return {
      version: 1,
      rotationSteps,
      ...(baseKey ? { baseKey } : {}),
      objects,
    };
  } catch {
    return null;
  }
}

/** 指数平滑滚轮缩放（50%–400% 等任意区间），非零 delta 至少推进 0.01。 */
export function computeNextZoom(
  currentZoom: number,
  deltaY: number,
  minZoom: number,
  maxZoom: number,
): number {
  if (!Number.isFinite(deltaY) || deltaY === 0) {
    return clamp(currentZoom, minZoom, maxZoom);
  }
  const clampedDelta = clamp(deltaY, -180, 180);
  const factor = Math.exp(-clampedDelta * 0.0022);
  let next = Math.round(currentZoom * factor * 100) / 100;
  if (next === Math.round(currentZoom * 100) / 100) {
    next = Math.round((currentZoom + (deltaY < 0 ? 0.01 : -0.01)) * 100) / 100;
  }
  return clamp(next, minZoom, maxZoom);
}

/** 计算灯箱围绕光标指针（相对舞台中心坐标 pointerX/pointerY）的缩放与平移偏移。 */
export function computeAnchoredLightboxZoom(params: {
  currentScale: number;
  currentOffset: { x: number; y: number };
  deltaY: number;
  pointerRelCenterX: number;
  pointerRelCenterY: number;
  viewportWidth: number;
  viewportHeight: number;
  minScale?: number;
  maxScale?: number;
}): { scale: number; offset: { x: number; y: number } } {
  const minScale = params.minScale ?? 1;
  const maxScale = params.maxScale ?? 5;
  const nextScale = computeNextZoom(params.currentScale, params.deltaY, minScale, maxScale);
  if (nextScale <= 1.02) {
    return { scale: 1, offset: { x: 0, y: 0 } };
  }
  const ratio = nextScale / Math.max(0.01, params.currentScale);
  const rawX =
    params.pointerRelCenterX - (params.pointerRelCenterX - params.currentOffset.x) * ratio;
  const rawY =
    params.pointerRelCenterY - (params.pointerRelCenterY - params.currentOffset.y) * ratio;
  const maxPanX = ((nextScale - 1) * Math.max(320, params.viewportWidth)) / 2 + 80;
  const maxPanY = ((nextScale - 1) * Math.max(240, params.viewportHeight)) / 2 + 80;
  return {
    scale: nextScale,
    offset: {
      x: clamp(rawX, -maxPanX, maxPanX),
      y: clamp(rawY, -maxPanY, maxPanY),
    },
  };
}

/** 按 Stage 笔触粗细计算精细马赛克像素块大小（细 4px / 中 6px / 粗 9px），并保护窄条至少保留 2 格。 */
export function computeMosaicBlockSize(strokeWidth: number, width: number, height: number): number {
  const safeStroke = finiteOr(strokeWidth, 4);
  const target = Math.max(4, Math.min(10, Math.round(2.5 + safeStroke * 0.8)));
  const minDim = Math.min(Math.max(4, finiteOr(width, 4)), Math.max(4, finiteOr(height, 4)));
  const maxForBox = Math.max(3, Math.floor(minDim / 2));
  return Math.max(3, Math.min(target, maxForBox));
}
