import { describe, expect, test } from "vitest";
import {
  annotationKeyCandidates,
  backupKeyForImageRef,
  baseBackupKeyForImageRef,
  computeAnchoredLightboxZoom,
  computeMosaicBlockSize,
  computeNextZoom,
  deserializeDocToEditorObjects,
  detectImageMime,
  getRotatedImageBox,
  parseAnnotationDoc,
  safeNormalizeRect,
  serializeEditorObjectsToDoc,
  type EditorObjectLike,
} from "./annotationDoc";

describe("annotationDoc & zoom math", () => {
  test("safeNormalizeRect handles negative dimensions and NaN safely", () => {
    expect(safeNormalizeRect(100, 120, -40, -50)).toEqual({
      x: 60,
      y: 70,
      width: 40,
      height: 50,
    });
    expect(safeNormalizeRect(Number.NaN, 10, -5, Number.POSITIVE_INFINITY)).toEqual({
      x: -5,
      y: 10,
      width: 5,
      height: 0,
    });
  });

  test("serializes and deserializes all 8 annotation kinds accurately", () => {
    const box = getRotatedImageBox({ width: 800, height: 600 }, { width: 800, height: 600 }, 0);
    const objs: EditorObjectLike[] = [
      {
        id: "b1",
        kind: "brush",
        x: 20,
        y: 10,
        points: [80, 90, 200, 190],
        stroke: "#d93829",
        strokeWidth: 4,
      },
      {
        id: "h1",
        kind: "highlighter",
        points: [100, 100, 300, 100],
        stroke: "#e6a23c",
        strokeWidth: 6,
      },
      {
        id: "a1",
        kind: "arrow",
        x: 10,
        y: 20,
        points: [40, 40, 240, 140],
        stroke: "#2d7a4d",
        strokeWidth: 4,
      },
      {
        id: "r1",
        kind: "rect",
        x: 100,
        y: 120,
        width: 160,
        height: 80,
        scaleX: 1.5,
        scaleY: 0.5,
        stroke: "#2563eb",
        strokeWidth: 2,
      },
      {
        id: "e1",
        kind: "ellipse",
        x: 200,
        y: 200,
        width: 100,
        height: 60,
        scaleX: 1.2,
        scaleY: 1.5,
        stroke: "#1f2421",
        strokeWidth: 4,
      },
      {
        id: "t1",
        kind: "text",
        x: 320,
        y: 220,
        text: "关键批注",
        textBg: true,
        scaleX: 1.25,
        scaleY: 1.25,
        stroke: "#d93829",
        strokeWidth: 4,
      },
      {
        id: "s1",
        kind: "step",
        x: 450,
        y: 350,
        stepNumber: 3,
        scaleX: 1.4,
        scaleY: 1.4,
        stroke: "#ffffff",
        strokeWidth: 4,
      },
      {
        id: "m1",
        kind: "mosaic",
        x: 50,
        y: 400,
        width: 120,
        height: 90,
        stroke: "#1f2421",
        strokeWidth: 4,
      },
    ];

    const doc = serializeEditorObjectsToDoc(objs, box, 1, "base_demo.png");
    expect(doc.version).toBe(1);
    expect(doc.rotationSteps).toBe(1);
    expect(doc.baseKey).toBe("base_demo.png");
    expect(doc.objects).toHaveLength(8);

    const parsed = parseAnnotationDoc(JSON.stringify(doc));
    expect(parsed).not.toBeNull();
    const restored = deserializeDocToEditorObjects(parsed!, box);
    expect(restored).toHaveLength(8);

    // 画笔平移已烘焙进 points
    expect(restored[0].points?.[0]).toBeCloseTo(100, 4);
    expect(restored[0].points?.[1]).toBeCloseTo(100, 4);
    expect(restored[0].points?.[2]).toBeCloseTo(220, 4);
    expect(restored[0].points?.[3]).toBeCloseTo(200, 4);
    // 矩形折叠 scaleX/scaleY
    expect(restored[3].width).toBeCloseTo(240, 2);
    expect(restored[3].height).toBeCloseTo(40, 2);
    // 椭圆折叠 scaleX/scaleY
    expect(restored[4].width).toBeCloseTo(120, 2);
    expect(restored[4].height).toBeCloseTo(90, 2);
    // 文字与序号保留文本/缩放/编号
    expect(restored[5].text).toBe("关键批注");
    expect(restored[5].scaleX).toBeCloseTo(1.25, 2);
    expect(restored[6].stepNumber).toBe(3);
  });

  test("interoperates with Android center-anchored text and ignores malformed docs", () => {
    const androidJson = JSON.stringify({
      version: 1,
      rotationSteps: 2,
      objects: [
        {
          id: "t-android",
          kind: "text",
          color: "#2563eb",
          widthFraction: 0.01,
          points: [{ x: 0.5, y: 0.5 }],
          text: "Android",
          textBg: false,
          scale: 1,
          anchor: "center",
        },
      ],
    });
    const doc = parseAnnotationDoc(androidJson);
    expect(doc?.rotationSteps).toBe(2);
    const restored = deserializeDocToEditorObjects(doc!, {
      left: 0,
      top: 0,
      width: 1000,
      height: 800,
    });
    expect(restored).toHaveLength(1);
    expect(restored[0].textBg).toBe(false);
    expect(restored[0].width).toBeUndefined();
    expect(restored[0].height).toBeUndefined();
    expect(restored[0].x).toBeLessThan(500);
    expect(restored[0].y).toBeLessThan(400);

    // 同一中心锚点下，带底色与无底色反序列化出的左上角坐标必须完全一致
    const androidBgJson = JSON.stringify({
      version: 1,
      rotationSteps: 2,
      objects: [
        {
          id: "t-android-bg",
          kind: "text",
          color: "#2563eb",
          widthFraction: 0.01,
          points: [{ x: 0.5, y: 0.5 }],
          text: "Android",
          textBg: true,
          scale: 1,
          anchor: "center",
        },
      ],
    });
    const restoredBg = deserializeDocToEditorObjects(parseAnnotationDoc(androidBgJson)!, {
      left: 0,
      top: 0,
      width: 1000,
      height: 800,
    });
    expect(restoredBg[0].width).toBeUndefined();
    expect(restoredBg[0].height).toBeUndefined();
    expect(restoredBg[0].x).toBeCloseTo(restored[0].x!, 6);
    expect(restoredBg[0].y).toBeCloseTo(restored[0].y!, 6);

    expect(parseAnnotationDoc("{bad json")).toBeNull();
    expect(parseAnnotationDoc('{"version":2,"objects":[]}')).toBeNull();
  });

  test("key helpers and mime sniffer match cross-platform expectations", () => {
    expect(backupKeyForImageRef("/attachments/abc.png")).toBe("attachments_abc.png");
    expect(annotationKeyCandidates("/attachments/abc.png")).toEqual([
      "attachments_abc.png",
      "abc.png",
    ]);
    expect(baseBackupKeyForImageRef("/attachments/abc.png")).toBe("base_abc.png");
    expect(detectImageMime(new Uint8Array([0xff, 0xd8, 0xff, 0xe0]), "png")).toBe("image/jpeg");
    expect(detectImageMime(new Uint8Array([0x89, 0x50, 0x4e, 0x47]), "jpg")).toBe("image/png");
  });

  test("computeNextZoom and computeAnchoredLightboxZoom preserve bounds and cursor anchor", () => {
    expect(computeNextZoom(1, -120, 0.5, 4)).toBeGreaterThan(1);
    expect(computeNextZoom(3.95, -180, 0.5, 4)).toBe(4);
    expect(computeNextZoom(0.52, 180, 0.5, 4)).toBe(0.5);

    const zoomed = computeAnchoredLightboxZoom({
      currentScale: 1,
      currentOffset: { x: 0, y: 0 },
      deltaY: -120,
      pointerRelCenterX: 100,
      pointerRelCenterY: -50,
      viewportWidth: 1200,
      viewportHeight: 800,
    });
    expect(zoomed.scale).toBeGreaterThan(1);
    // 向右上方指针放大，图像应向左下方移动以维持光标下像素不动
    expect(zoomed.offset.x).toBeLessThan(0);
    expect(zoomed.offset.y).toBeGreaterThan(0);

    const reset = computeAnchoredLightboxZoom({
      currentScale: 1.08,
      currentOffset: { x: 40, y: -20 },
      deltaY: 120,
      pointerRelCenterX: 50,
      pointerRelCenterY: 50,
      viewportWidth: 1200,
      viewportHeight: 800,
    });
    expect(reset).toEqual({ scale: 1, offset: { x: 0, y: 0 } });
  });

  test("computeMosaicBlockSize stays fine-grained and arrow preserves exact origin", () => {
    expect(computeMosaicBlockSize(2, 120, 60)).toBe(4);
    expect(computeMosaicBlockSize(4, 120, 60)).toBe(6);
    expect(computeMosaicBlockSize(8, 120, 60)).toBe(9);
    expect(computeMosaicBlockSize(8, 10, 40)).toBe(5);

    const box = getRotatedImageBox({ width: 800, height: 600 }, { width: 800, height: 600 }, 0);
    const arrowDoc = serializeEditorObjectsToDoc(
      [
        {
          id: "arrow-exact",
          kind: "arrow",
          x: 0,
          y: 0,
          points: [120, 180, 460, 320],
          stroke: "#d93829",
          strokeWidth: 4,
        },
      ],
      box,
      0,
    );
    const restored = deserializeDocToEditorObjects(arrowDoc, box);
    expect(restored[0].x).toBe(0);
    expect(restored[0].y).toBe(0);
    expect(restored[0].points?.[0]).toBeCloseTo(120, 4);
    expect(restored[0].points?.[1]).toBeCloseTo(180, 4);
    expect(restored[0].points?.[2]).toBeCloseTo(460, 4);
    expect(restored[0].points?.[3]).toBeCloseTo(320, 4);
  });
});
