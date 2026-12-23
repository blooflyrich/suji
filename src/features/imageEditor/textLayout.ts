/**
 * 图片编辑器文字排版、光学居中与归一化纯函数模块（零 React / Konva 运行时依赖）。
 *
 * 与 Android 原生端 `ImageAnnotatorDrawScratch.kt` 对齐同一套视觉契约：
 * - 带底色与无底色共享完全一致的字号、字重、内边距、外接盒体与光学居中基线；
 * - 文字本体绝不叠加描边（`textStrokeWidth === 0`），避免无底色文字显粗；
 * - 通过 `actualBoundingBox*` 计算真实墨迹包围盒，消除中文/混排下 `textBaseline="middle"` 偏心。
 */

export const EDITOR_TEXT_FONT_WEIGHT = 600;
export const EDITOR_TEXT_LINE_HEIGHT = 1.24;
export const EDITOR_TEXT_PAD_X_RATIO = 0.52;
export const EDITOR_TEXT_PAD_Y_RATIO = 0.34;
export const EDITOR_TEXT_CORNER_RADIUS_RATIO = 0.32;
export const EDITOR_TEXT_BORDER_WIDTH = 1;
export const EDITOR_TEXT_REFERENCE_SAMPLE = "国Hg";
export const DEFAULT_EDITOR_TEXT_FONT_FAMILY =
  '"HarmonyOS Sans SC", -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif';

export interface TextLineMetrics {
  /** 排印前进宽度（px）。 */
  advanceWidth: number;
  /** 墨迹上沿相对 alphabetic 基线的有符号偏移（通常为负数）。 */
  inkTop: number;
  /** 墨迹下沿相对 alphabetic 基线的有符号偏移（通常为正数）。 */
  inkBottom: number;
  /** 墨迹左沿相对 left-align 绘制原点的偏移。 */
  inkLeft: number;
  /** 墨迹右沿相对 left-align 绘制原点的偏移。 */
  inkRight: number;
  /** 是否取得了有效墨迹包围盒。 */
  hasInkBounds: boolean;
}

export type TextLineMeasurer = (
  line: string,
  fontSize: number,
  canvasFont: string,
) => TextLineMetrics;

export interface EditorTextLayoutParams {
  text: string;
  strokeWidth: number;
  textBg?: boolean;
  fontFamily?: string;
}

export interface EditorTextLayout {
  lines: string[];
  fontSize: number;
  fontWeight: number;
  fontFamily: string;
  canvasFont: string;
  lineHeightPx: number;
  padX: number;
  padY: number;
  boxWidth: number;
  boxHeight: number;
  textX: number;
  lineBaselinesY: number[];
  cardBorderWidth: number;
  cardInset: number;
  cornerRadius: number;
  textStrokeWidth: 0;
  inkBox: {
    left: number;
    top: number;
    right: number;
    bottom: number;
  };
}

let cachedMeasureContext: CanvasRenderingContext2D | null | undefined;

function getMeasureContext(): CanvasRenderingContext2D | null {
  if (cachedMeasureContext !== undefined) return cachedMeasureContext;
  if (typeof document === "undefined" || typeof document.createElement !== "function") {
    cachedMeasureContext = null;
    return null;
  }
  try {
    const canvas = document.createElement("canvas");
    cachedMeasureContext = canvas.getContext("2d");
  } catch {
    cachedMeasureContext = null;
  }
  return cachedMeasureContext;
}

/** Rec.709 相对亮度判定（与 Android `AnnotatorSpec.isLightColor` 1:1 对齐）。 */
export function isLightColorHex(hex: string): boolean {
  const raw = hex.trim().replace(/^#/, "");
  let rgbHex = "d93829";
  if (/^[0-9a-fA-F]{6}$/.test(raw)) {
    rgbHex = raw;
  } else if (/^[0-9a-fA-F]{3}$/.test(raw)) {
    rgbHex = `${raw[0]}${raw[0]}${raw[1]}${raw[1]}${raw[2]}${raw[2]}`;
  } else if (/^[0-9a-fA-F]{8}$/.test(raw)) {
    rgbHex = raw.slice(2);
  }
  const r = Number.parseInt(rgbHex.slice(0, 2), 16);
  const g = Number.parseInt(rgbHex.slice(2, 4), 16);
  const b = Number.parseInt(rgbHex.slice(4, 6), 16);
  return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255 > 0.65;
}

/** 统一计算文字字号（细 2 -> 17px、中 4 -> 20px、粗 8 -> 26px）。 */
export function computeEditorTextFontSize(strokeWidth: number): number {
  const safeStroke = Number.isFinite(strokeWidth) ? strokeWidth : 4;
  return Math.max(16, 14 + safeStroke * 1.5);
}

/** 读取全局 `--font-body`，无 DOM 或空值时回退至默认字体栈。 */
export function resolveEditorTextFontFamily(): string {
  if (typeof document === "undefined" || typeof getComputedStyle !== "function") {
    return DEFAULT_EDITOR_TEXT_FONT_FAMILY;
  }
  const value = getComputedStyle(document.documentElement).getPropertyValue("--font-body").trim();
  return value || DEFAULT_EDITOR_TEXT_FONT_FAMILY;
}

/** 构造与内联编辑浮层完全一致的 Canvas 2D font 字符串。 */
export function buildEditorCanvasFont(
  fontSize: number,
  fontFamily: string = DEFAULT_EDITOR_TEXT_FONT_FAMILY,
): string {
  return `${EDITOR_TEXT_FONT_WEIGHT} ${fontSize}px ${fontFamily}`;
}

/** 无 Canvas 环境（如 Node 单测、Sidecar 估算）下的纯数学度量回退。 */
export function estimateFallbackTextLine(line: string, fontSize: number): TextLineMetrics {
  let units = 0;
  for (const ch of line) {
    units += ch.charCodeAt(0) > 127 ? 1 : 0.6;
  }
  const advanceWidth = units * fontSize;
  const hasInkBounds = line.trim().length > 0;
  return {
    advanceWidth,
    inkTop: -fontSize * 0.78,
    inkBottom: fontSize * 0.14,
    inkLeft: 0,
    inkRight: advanceWidth,
    hasInkBounds,
  };
}

/** 使用离屏 Canvas 2D 实测单行文字的排印宽与真实墨迹包围盒。 */
export function measureCanvasTextLine(
  line: string,
  fontSize: number,
  canvasFont: string,
): TextLineMetrics {
  const ctx = getMeasureContext();
  if (!ctx) return estimateFallbackTextLine(line, fontSize);

  ctx.save();
  ctx.font = canvasFont;
  ctx.textBaseline = "alphabetic";
  ctx.textAlign = "left";
  const m = ctx.measureText(line);
  ctx.restore();

  if (line.length > 0 && (!Number.isFinite(m.width) || m.width <= 0)) {
    return estimateFallbackTextLine(line, fontSize);
  }

  const rawInkTop = Number.isFinite(m.actualBoundingBoxAscent)
    ? -m.actualBoundingBoxAscent
    : Number.NaN;
  const rawInkBottom = Number.isFinite(m.actualBoundingBoxDescent)
    ? m.actualBoundingBoxDescent
    : Number.NaN;
  const hasInkBounds =
    line.trim().length > 0 &&
    Number.isFinite(rawInkTop) &&
    Number.isFinite(rawInkBottom) &&
    rawInkBottom > rawInkTop;

  const fallbackAscent =
    Number.isFinite(m.fontBoundingBoxAscent) && m.fontBoundingBoxAscent > 0
      ? m.fontBoundingBoxAscent
      : fontSize * 0.78;
  const fallbackDescent =
    Number.isFinite(m.fontBoundingBoxDescent) && m.fontBoundingBoxDescent > 0
      ? m.fontBoundingBoxDescent
      : fontSize * 0.14;

  const inkTop = hasInkBounds ? rawInkTop : -fallbackAscent;
  const inkBottom = hasInkBounds ? rawInkBottom : fallbackDescent;
  const inkLeft =
    hasInkBounds && Number.isFinite(m.actualBoundingBoxLeft) ? -m.actualBoundingBoxLeft : 0;
  const inkRight =
    hasInkBounds && Number.isFinite(m.actualBoundingBoxRight) ? m.actualBoundingBoxRight : m.width;

  return {
    advanceWidth: m.width,
    inkTop,
    inkBottom,
    inkLeft,
    inkRight,
    hasInkBounds,
  };
}

/** 计算 PC 端文字对象的统一盒体几何、内缩边框与光学居中基线。 */
export function computeEditorTextLayout(
  params: EditorTextLayoutParams,
  measurer: TextLineMeasurer = measureCanvasTextLine,
): EditorTextLayout {
  const normalized = params.text.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const splitLines = normalized.split("\n");
  const lines = splitLines.length > 0 ? splitLines : [""];
  const fontSize = computeEditorTextFontSize(params.strokeWidth);
  const fontFamily = params.fontFamily?.trim() || DEFAULT_EDITOR_TEXT_FONT_FAMILY;
  const canvasFont = buildEditorCanvasFont(fontSize, fontFamily);
  const lineHeightPx = fontSize * EDITOR_TEXT_LINE_HEIGHT;

  const measured = lines.map((line) => measurer(line, fontSize, canvasFont));
  let cachedRef: TextLineMetrics | null = null;
  const getRef = (): TextLineMetrics => {
    if (!cachedRef) {
      cachedRef = measurer(EDITOR_TEXT_REFERENCE_SAMPLE, fontSize, canvasFont);
    }
    return cachedRef;
  };

  let maxLineWidth = fontSize;
  let minInkLeft = Number.POSITIVE_INFINITY;
  let maxInkRight = Number.NEGATIVE_INFINITY;
  let hasAnyInkHorizontal = false;

  for (let i = 0; i < measured.length; i += 1) {
    const m = measured[i];
    const hasHorizontalInk = m.hasInkBounds && m.inkRight > m.inkLeft;
    const inkWidth = hasHorizontalInk ? m.inkRight - m.inkLeft : m.advanceWidth;
    const lineWidth = Math.max(m.advanceWidth, inkWidth);
    if (lineWidth > maxLineWidth) maxLineWidth = lineWidth;
    if (lines[i].trim().length > 0 && hasHorizontalInk) {
      hasAnyInkHorizontal = true;
      if (m.inkLeft < minInkLeft) minInkLeft = m.inkLeft;
      if (m.inkRight > maxInkRight) maxInkRight = m.inkRight;
    }
  }

  const padX = fontSize * EDITOR_TEXT_PAD_X_RATIO;
  const boxWidth = maxLineWidth + padX * 2;
  const textX =
    hasAnyInkHorizontal && maxInkRight - minInkLeft <= maxLineWidth + 0.5
      ? boxWidth / 2 - (minInkLeft + maxInkRight) / 2
      : padX;

  const lastIdx = lines.length - 1;
  const firstInkTop =
    lines[0].trim().length > 0 && measured[0].hasInkBounds ? measured[0].inkTop : getRef().inkTop;
  const lastInkBottom =
    lines[lastIdx].trim().length > 0 && measured[lastIdx].hasInkBounds
      ? measured[lastIdx].inkBottom
      : getRef().inkBottom;

  const inkBlockHeight = Math.max(0, lastIdx * lineHeightPx + (lastInkBottom - firstInkTop));
  const contentHeight = Math.max(lines.length * lineHeightPx, inkBlockHeight);
  const padY = fontSize * EDITOR_TEXT_PAD_Y_RATIO;
  const boxHeight = contentHeight + padY * 2;

  const firstBaselineY = boxHeight / 2 - (lastIdx * lineHeightPx + firstInkTop + lastInkBottom) / 2;
  const lineBaselinesY = lines.map((_, i) => firstBaselineY + i * lineHeightPx);

  const useBg = params.textBg !== false;
  const cardBorderWidth = useBg ? EDITOR_TEXT_BORDER_WIDTH : 0;
  const cardInset = cardBorderWidth / 2;
  const cornerRadius = Math.min(
    Math.round(fontSize * EDITOR_TEXT_CORNER_RADIUS_RATIO * 10) / 10,
    Math.min(boxWidth, boxHeight) / 2,
  );

  const effectiveMinInkLeft = hasAnyInkHorizontal ? minInkLeft : 0;
  const effectiveMaxInkRight = hasAnyInkHorizontal ? maxInkRight : maxLineWidth;

  return {
    lines,
    fontSize,
    fontWeight: EDITOR_TEXT_FONT_WEIGHT,
    fontFamily,
    canvasFont,
    lineHeightPx,
    padX,
    padY,
    boxWidth,
    boxHeight,
    textX,
    lineBaselinesY,
    cardBorderWidth,
    cardInset,
    cornerRadius,
    textStrokeWidth: 0,
    inkBox: {
      left: textX + effectiveMinInkLeft,
      top: lineBaselinesY[0] + firstInkTop,
      right: textX + effectiveMaxInkRight,
      bottom: lineBaselinesY[lastIdx] + lastInkBottom,
    },
  };
}

/** 归一化文字标注对象：清除历史硬编码的 `width`/`height`（如 220/28）并规范 `textBg`。 */
export function normalizeTextEditorObject<
  T extends { kind: string; width?: number; height?: number; textBg?: boolean },
>(obj: T): T {
  if (obj.kind !== "text") return obj;
  return {
    ...obj,
    width: undefined,
    height: undefined,
    textBg: obj.textBg !== false,
  };
}
