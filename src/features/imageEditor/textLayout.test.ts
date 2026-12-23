import { describe, expect, test } from "vitest";
import {
  computeEditorTextFontSize,
  computeEditorTextLayout,
  EDITOR_TEXT_FONT_WEIGHT,
  estimateFallbackTextLine,
  isLightColorHex,
  normalizeTextEditorObject,
  type TextLineMeasurer,
} from "./textLayout";

/**
 * 构造贴近真实 HarmonyOS Sans SC 的非对称墨迹度量器：
 * - 中文/全角标点右侧常含空白（如 `"！"`）；
 * - 大写英文偏上（`inkBottom = 0`）；
 * - 下伸字母（`g`/`y`）向下延伸；
 * - 横线 `---` 悬浮在中轴附近。
 */
const asymmetricMeasurer: TextLineMeasurer = (line, fontSize) => {
  if (!line.trim()) {
    return {
      advanceWidth: 0,
      inkTop: -fontSize * 0.78,
      inkBottom: fontSize * 0.14,
      inkLeft: 0,
      inkRight: 0,
      hasInkBounds: false,
    };
  }
  let adv = 0;
  for (const ch of line) {
    adv += ch.charCodeAt(0) > 127 ? fontSize : fontSize * 0.58;
  }
  if (line === "---") {
    return {
      advanceWidth: adv,
      inkTop: -fontSize * 0.42,
      inkBottom: -fontSize * 0.3,
      inkLeft: fontSize * 0.04,
      inkRight: adv - fontSize * 0.04,
      hasInkBounds: true,
    };
  }
  if (line === "ABC 123") {
    return {
      advanceWidth: adv,
      inkTop: -fontSize * 0.72,
      inkBottom: 0,
      inkLeft: fontSize * 0.02,
      inkRight: adv - fontSize * 0.02,
      hasInkBounds: true,
    };
  }
  if (line === "bug-gy") {
    return {
      advanceWidth: adv,
      inkTop: -fontSize * 0.72,
      inkBottom: fontSize * 0.22,
      inkLeft: fontSize * 0.02,
      inkRight: adv - fontSize * 0.02,
      hasInkBounds: true,
    };
  }
  if (line === "重要！") {
    return {
      advanceWidth: adv,
      inkTop: -fontSize * 0.82,
      inkBottom: fontSize * 0.08,
      inkLeft: fontSize * 0.04,
      inkRight: adv - fontSize * 0.52,
      hasInkBounds: true,
    };
  }
  return {
    advanceWidth: adv,
    inkTop: -fontSize * 0.8,
    inkBottom: fontSize * 0.1,
    inkLeft: fontSize * 0.03,
    inkRight: adv - fontSize * 0.03,
    hasInkBounds: true,
  };
};

describe("imageEditor textLayout", () => {
  test("textBg=true and textBg=false share exact box geometry, weight, and zero glyph stroke", () => {
    const samples = [
      "重点标注",
      "ABC 123",
      "bug-gy",
      "---",
      "重要！",
      "标题\n第二行 bug\n第三行重点",
    ];
    for (const strokeWidth of [2, 4, 8]) {
      for (const text of samples) {
        const withBg = computeEditorTextLayout(
          { text, strokeWidth, textBg: true, fontFamily: '"HarmonyOS Sans SC", sans-serif' },
          asymmetricMeasurer,
        );
        const noBg = computeEditorTextLayout(
          { text, strokeWidth, textBg: false, fontFamily: '"HarmonyOS Sans SC", sans-serif' },
          asymmetricMeasurer,
        );

        expect(withBg.boxWidth).toBe(noBg.boxWidth);
        expect(withBg.boxHeight).toBe(noBg.boxHeight);
        expect(withBg.padX).toBe(noBg.padX);
        expect(withBg.padY).toBe(noBg.padY);
        expect(withBg.fontSize).toBe(noBg.fontSize);
        expect(withBg.fontSize).toBe(computeEditorTextFontSize(strokeWidth));
        expect(withBg.fontWeight).toBe(EDITOR_TEXT_FONT_WEIGHT);
        expect(withBg.canvasFont).toBe(noBg.canvasFont);
        expect(withBg.textX).toBe(noBg.textX);
        expect(withBg.lineBaselinesY).toEqual(noBg.lineBaselinesY);
        expect(withBg.textStrokeWidth).toBe(0);
        expect(noBg.textStrokeWidth).toBe(0);
        // 卡片描边内缩后外沿严格等于 boxWidth / boxHeight
        expect(withBg.cardBorderWidth).toBe(1);
        expect(withBg.cardInset * 2 + (withBg.boxWidth - withBg.cardBorderWidth)).toBeCloseTo(
          withBg.boxWidth,
          6,
        );
        expect(noBg.cardBorderWidth).toBe(0);
        expect(noBg.cardInset).toBe(0);
      }
    }
  });

  test("optical vertical and horizontal centering stay within 0.01px inside box", () => {
    const samples = [
      "重点标注",
      "ABC 123",
      "bug-gy",
      "---",
      "重要！",
      "标题\n第二行 bug\n第三行重点",
    ];
    for (const text of samples) {
      const layout = computeEditorTextLayout(
        { text, strokeWidth: 4, textBg: true },
        asymmetricMeasurer,
      );
      const topMargin = layout.inkBox.top;
      const bottomMargin = layout.boxHeight - layout.inkBox.bottom;
      expect(Math.abs(topMargin - bottomMargin)).toBeLessThan(0.01);
      expect(topMargin).toBeGreaterThan(0);
      expect(bottomMargin).toBeGreaterThan(0);

      const leftMargin = layout.inkBox.left;
      const rightMargin = layout.boxWidth - layout.inkBox.right;
      expect(Math.abs(leftMargin - rightMargin)).toBeLessThan(0.01);
      expect(leftMargin).toBeGreaterThanOrEqual(layout.padX - 0.01);
      expect(rightMargin).toBeGreaterThanOrEqual(layout.padX - 0.01);
      expect(layout.inkBox.left).toBeGreaterThanOrEqual(0);
      expect(layout.inkBox.top).toBeGreaterThanOrEqual(0);
      expect(layout.inkBox.right).toBeLessThanOrEqual(layout.boxWidth);
      expect(layout.inkBox.bottom).toBeLessThanOrEqual(layout.boxHeight);
    }
  });

  test("auto-sizes content without hardcoded 220 width and normalizes legacy text objects", () => {
    const shortLayout = computeEditorTextLayout(
      { text: "短", strokeWidth: 4, textBg: false },
      asymmetricMeasurer,
    );
    const longLayout = computeEditorTextLayout(
      { text: "这是一段明显超过两百二十像素宽度的批注文字", strokeWidth: 4, textBg: false },
      asymmetricMeasurer,
    );
    expect(shortLayout.boxWidth).toBeLessThan(100);
    expect(longLayout.boxWidth).toBeGreaterThan(220);

    const legacyText: {
      id: string;
      kind: "text";
      x: number;
      y: number;
      width?: number;
      height?: number;
      text: string;
      textBg?: boolean;
      stroke: string;
      strokeWidth: number;
    } = {
      id: "t-old",
      kind: "text",
      x: 10,
      y: 20,
      width: 220,
      height: 28,
      text: "旧数据",
      stroke: "#d93829",
      strokeWidth: 4,
    };
    const normalized = normalizeTextEditorObject(legacyText);
    expect(normalized.width).toBeUndefined();
    expect(normalized.height).toBeUndefined();
    expect(normalized.textBg).toBe(true);

    const rectObj = {
      id: "r1",
      kind: "rect" as const,
      width: 120,
      height: 80,
      stroke: "#d93829",
      strokeWidth: 4,
    };
    expect(normalizeTextEditorObject(rectObj)).toBe(rectObj);
  });

  test("isLightColorHex and fallback measurer handle edge cases safely", () => {
    expect(isLightColorHex("#ffffff")).toBe(true);
    expect(isLightColorHex("#fff")).toBe(true);
    expect(isLightColorHex("#e6a23c")).toBe(true);
    expect(isLightColorHex("#1f2421")).toBe(false);
    expect(isLightColorHex("#d93829")).toBe(false);
    expect(isLightColorHex("#ffff0000")).toBe(false);

    const fallback = estimateFallbackTextLine("  ", 20);
    expect(fallback.hasInkBounds).toBe(false);
    const layout = computeEditorTextLayout(
      { text: "\n中\n", strokeWidth: 4, textBg: true },
      estimateFallbackTextLine,
    );
    expect(layout.lines).toHaveLength(3);
    expect(Number.isFinite(layout.boxHeight)).toBe(true);
    expect(layout.boxHeight).toBeGreaterThan(layout.fontSize * 3);
  });
});
