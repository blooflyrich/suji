/**
 * 图片编辑画布（v1.3.9：借鉴 Snipaste / PixPin / Excalidraw / Flameshot）。
 *
 * 面向日常笔记批注与修改的精炼工具集：
 * - 默认「选择/指针」工具（V）：点选/拖动、控制点缩放旋转、Shift 多选、框选、Delete 删除；
 * - 标注工具：画笔(B)、荧光笔(H)、箭头(A)、矩形(R)、椭圆(O)、文字(T，支持高对比底色)、
 *   自动递增序号标 ①②③(N)、马赛克遮挡(M)；
 * - 辅助能力：6 色一键色板 + 3 档粗细圆点 + 选中对象实时改色/改粗细 + 连续标注锁定 +
 *   缩放 + 90° 旋转 + 可视化裁剪 + 50 步撤销重做 + 恢复原图 + 完整触控支持。
 */
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import "./ImageEditor.css";
import Konva from "konva";
import type { KonvaEventObject } from "konva/lib/Node";
import {
  Arrow,
  Circle,
  Group,
  Image as KImage,
  Layer,
  Line,
  Rect,
  Ellipse,
  Shape,
  Stage,
  Text,
  Transformer,
} from "react-konva";
import {
  computeEditorTextFontSize,
  computeEditorTextLayout,
  EDITOR_TEXT_FONT_WEIGHT,
  EDITOR_TEXT_LINE_HEIGHT,
  isLightColorHex,
  normalizeTextEditorObject,
  resolveEditorTextFontFamily,
  type EditorTextLayout,
} from "./textLayout";
import {
  computeMosaicBlockSize,
  computeNextZoom,
  deserializeDocToEditorObjects,
  getRotatedImageBox,
  safeNormalizeRect,
  serializeEditorObjectsToDoc,
  type AnnotationDocV1,
} from "./annotationDoc";
import {
  DEFAULT_TOOL,
  applyObjectSelection,
  canRedo,
  canUndo,
  commitHistory,
  createHistory,
  deleteSelected,
  getOrderedTools,
  incrementToolUsage,
  isDrawingTool,
  loadToolUsage,
  marqueeSelect,
  nextStepNumber,
  redoHistory,
  saveToolUsage,
  toolAfterDraw,
  toolAfterEscape,
  undoHistory,
  type EditorTool,
  type History,
  type Point,
  type ToolUsageCounts,
} from "./tools";

export interface EditorObject {
  id: string;
  kind: "brush" | "highlighter" | "arrow" | "rect" | "ellipse" | "text" | "step" | "mosaic";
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

export interface ImageEditorSaveMeta {
  annotationDoc: AnnotationDocV1 | null;
  didCrop: boolean;
}

export interface ImageEditorProps {
  /** 底图 data URL（已由 api.resolveAttachmentSrc / bytesToDataUrl 解析）。 */
  imageSrc: string;
  /** 初始对象（恢复会话时用）。 */
  initialObjects?: EditorObject[];
  /** 方案 3-A：本地矢量 Sidecar 文档（配合真原图实现二次编辑）。 */
  initialDoc?: AnnotationDocV1 | null;
  /** 原地恢复原图版本号，递增时清空画布矢量、旋转与裁剪状态留在当前工作台。 */
  restoreRevision?: number;
  /** 保存回调：拿到合成后的 PNG data URL、对象快照与矢量 Sidecar 元数据。 */
  onSave: (pngDataUrl: string, objects: EditorObject[], meta?: ImageEditorSaveMeta) => void;
  onCancel: () => void;
  /** 恢复原图回调（存在原图时才提供）。 */
  onRestoreOriginal?: () => void;
}

const TOOL_META: Record<EditorTool, { label: string; shortcut: string }> = {
  select: { label: "选择", shortcut: "V" },
  brush: { label: "画笔", shortcut: "B" },
  highlighter: { label: "荧光笔", shortcut: "H" },
  arrow: { label: "箭头", shortcut: "A" },
  rect: { label: "矩形", shortcut: "R" },
  ellipse: { label: "椭圆", shortcut: "O" },
  text: { label: "文字", shortcut: "T" },
  step: { label: "序号", shortcut: "N" },
  mosaic: { label: "马赛克", shortcut: "M" },
};

const COLOR_SWATCHES = [
  { hex: "#d93829", label: "朱砂红" },
  { hex: "#e6a23c", label: "琥珀黄" },
  { hex: "#2d7a4d", label: "竹青绿" },
  { hex: "#2563eb", label: "晴空蓝" },
  { hex: "#1f2421", label: "墨黑" },
  { hex: "#ffffff", label: "纯白" },
] as const;

const STROKE_PRESETS = [
  { width: 2, dot: 5, label: "细 (2px)" },
  { width: 4, dot: 9, label: "中 (4px)" },
  { width: 8, dot: 13, label: "粗 (8px)" },
] as const;

const MIN_ZOOM = 0.5;
const MAX_ZOOM = 4.0;

function safeCornerRadius(width: number, height: number, target = 2): number {
  const halfMin = Math.min(Math.max(0, width), Math.max(0, height)) / 2;
  if (!Number.isFinite(halfMin) || halfMin <= 0) return 0;
  return Math.max(0, Math.min(target, halfMin));
}

function safePositive(v: number | undefined, fallback = 0): number {
  return typeof v === "number" && Number.isFinite(v) ? Math.max(0, v) : fallback;
}

let objectSeq = 0;
function nextId(): string {
  objectSeq += 1;
  return `obj-${Date.now()}-${objectSeq}`;
}

/** 从底图采样生成真实像素块马赛克离屏画布，用于遮挡隐私信息。 */
function buildMosaicCanvas(
  image: HTMLImageElement | null,
  drawSize: { width: number; height: number },
  stageSize: { width: number; height: number },
  rotation: number,
  rect: { x: number; y: number; width: number; height: number },
  strokeWidth = 4,
): HTMLCanvasElement | null {
  const w = Math.max(4, Math.round(rect.width));
  const h = Math.max(4, Math.round(rect.height));
  if (typeof document === "undefined") return null;

  const out = document.createElement("canvas");
  out.width = w;
  out.height = h;
  const ctx = out.getContext("2d");
  if (!ctx) return null;

  const blockSize = computeMosaicBlockSize(strokeWidth, w, h);
  const smallW = Math.max(2, Math.ceil(w / blockSize));
  const smallH = Math.max(2, Math.ceil(h / blockSize));

  if (image) {
    const sample = document.createElement("canvas");
    sample.width = w;
    sample.height = h;
    const sctx = sample.getContext("2d");
    if (sctx) {
      sctx.fillStyle = "#e8e2d2";
      sctx.fillRect(0, 0, w, h);
      sctx.save();
      sctx.translate(stageSize.width / 2 - rect.x, stageSize.height / 2 - rect.y);
      sctx.rotate((rotation * Math.PI) / 180);
      sctx.drawImage(
        image,
        -drawSize.width / 2,
        -drawSize.height / 2,
        drawSize.width,
        drawSize.height,
      );
      sctx.restore();

      const tiny = document.createElement("canvas");
      tiny.width = smallW;
      tiny.height = smallH;
      const tctx = tiny.getContext("2d");
      if (tctx) {
        tctx.imageSmoothingEnabled = true;
        tctx.drawImage(sample, 0, 0, w, h, 0, 0, smallW, smallH);
        ctx.imageSmoothingEnabled = false;
        ctx.drawImage(tiny, 0, 0, smallW, smallH, 0, 0, w, h);
        return out;
      }
    }
  }

  // 兜底棋盘格马赛克
  for (let y = 0; y < h; y += blockSize) {
    for (let x = 0; x < w; x += blockSize) {
      const dark = ((Math.floor(x / blockSize) + Math.floor(y / blockSize)) & 1) === 0;
      ctx.fillStyle = dark ? "#c9c4b8" : "#e3ded2";
      ctx.fillRect(x, y, blockSize, blockSize);
    }
  }
  return out;
}

function ToolIcon({ tool }: { tool: EditorTool }) {
  switch (tool) {
    case "select":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M5 3l14 9-7 2-3 7z" />
        </svg>
      );
    case "brush":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M12 20h9" />
          <path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z" />
        </svg>
      );
    case "highlighter":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M9 11l-6 6v3h9l3-3" />
          <path d="M22 12l-4.6 4.6a2 2 0 0 1-2.8 0l-5.2-5.2a2 2 0 0 1 0-2.8L14 4" />
        </svg>
      );
    case "arrow":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <line x1="5" y1="19" x2="19" y2="5" />
          <polyline points="10 5 19 5 19 14" />
        </svg>
      );
    case "rect":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <rect x="4" y="5" width="16" height="14" rx="2" />
        </svg>
      );
    case "ellipse":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <ellipse cx="12" cy="12" rx="9" ry="6.5" />
        </svg>
      );
    case "text":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2.2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <polyline points="4 7 4 4 20 4 20 7" />
          <line x1="9" y1="20" x2="15" y2="20" />
          <line x1="12" y1="4" x2="12" y2="20" />
        </svg>
      );
    case "step":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <circle cx="12" cy="12" r="9" />
          <path d="M11 9l1.5-1.5V16" />
        </svg>
      );
    case "mosaic":
      return (
        <svg
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <rect x="3" y="3" width="6" height="6" fill="currentColor" opacity="0.7" />
          <rect x="9" y="9" width="6" height="6" fill="currentColor" opacity="0.7" />
          <rect x="15" y="3" width="6" height="6" fill="currentColor" opacity="0.35" />
          <rect x="3" y="15" width="6" height="6" fill="currentColor" opacity="0.35" />
          <rect x="15" y="15" width="6" height="6" fill="currentColor" opacity="0.7" />
        </svg>
      );
  }
}

export function ImageEditor({
  imageSrc,
  initialObjects = [],
  initialDoc = null,
  restoreRevision = 0,
  onSave,
  onCancel,
  onRestoreOriginal,
}: ImageEditorProps) {
  const [tool, setTool] = useState<EditorTool>(DEFAULT_TOOL);
  const [toolUsage, setToolUsage] = useState<ToolUsageCounts>(() => loadToolUsage());
  const orderedTools = useMemo(() => getOrderedTools(toolUsage), [toolUsage]);
  const recordToolUsage = useCallback((usedTool: EditorTool) => {
    if (usedTool === "select") return;
    setToolUsage((prev) => {
      const next = incrementToolUsage(prev, usedTool);
      saveToolUsage(next);
      return next;
    });
  }, []);
  const [keepToolLocked, setKeepToolLocked] = useState(false);
  const [history, setHistory] = useState<History<EditorObject[]>>(() =>
    createHistory(initialObjects),
  );
  const objects = history.present;
  const commitObjects = useCallback((next: EditorObject[]) => {
    setHistory((h) => commitHistory(h, next));
  }, []);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [stroke, setStroke] = useState("#d93829");
  const [strokeWidth, setStrokeWidth] = useState(4);
  const [zoom, setZoom] = useState(1);
  const zoomRef = useRef(zoom);
  zoomRef.current = zoom;
  const [drawing, setDrawing] = useState<EditorObject | null>(null);
  const [marquee, setMarquee] = useState<{
    start: Point;
    current: Point;
    shiftKey: boolean;
    baseSelection: Set<string>;
  } | null>(null);
  const [crop, setCrop] = useState(false);
  const [cropRect, setCropRect] = useState<{
    x: number;
    y: number;
    width: number;
    height: number;
  } | null>(null);
  const [rotation, setRotation] = useState(() =>
    initialDoc ? (((Math.round(initialDoc.rotationSteps) % 4) + 4) % 4) * 90 : 0,
  );
  const hydratedDocRef = useRef<AnnotationDocV1 | null>(null);
  const lastRestoreRevisionRef = useRef(restoreRevision);

  /** 文字输入浮层：新建时 id 为空，双击已有文字时带上对象 id 与其样式。 */
  const [textEdit, setTextEdit] = useState<{
    x: number;
    y: number;
    value: string;
    textBg: boolean;
    stroke: string;
    strokeWidth: number;
    id?: string;
  } | null>(null);
  const [fontReadyTick, setFontReadyTick] = useState(0);
  useEffect(() => {
    if (typeof document === "undefined" || !document.fonts) return;
    let active = true;
    const bump = () => {
      if (active) setFontReadyTick((v) => v + 1);
    };
    void document.fonts.ready.then(bump);
    document.fonts.addEventListener?.("loadingdone", bump);
    return () => {
      active = false;
      document.fonts.removeEventListener?.("loadingdone", bump);
    };
  }, []);
  const editorTextFontFamily = useMemo(
    () => (fontReadyTick >= 0 ? resolveEditorTextFontFamily() : resolveEditorTextFontFamily()),
    [fontReadyTick],
  );
  const textInputRef = useRef<HTMLTextAreaElement>(null);
  const editorRootRef = useRef<HTMLDivElement>(null);
  const viewportRef = useRef<HTMLDivElement>(null);
  const wrapRef = useRef<HTMLDivElement>(null);
  const pendingZoomAnchorRef = useRef<{
    stageX: number;
    stageY: number;
    vpX: number;
    vpY: number;
  } | null>(null);

  const stageRef = useRef<Konva.Stage>(null);
  const trRef = useRef<Konva.Transformer>(null);
  const imageNodeRef = useRef<Konva.Image>(null);
  const layerRef = useRef<Konva.Layer>(null);
  const cropLayerRef = useRef<Konva.Layer>(null);
  const cropRectRef = useRef<Konva.Rect>(null);
  const cropTrRef = useRef<Konva.Transformer>(null);
  const [image, setImage] = useState<HTMLImageElement | null>(null);
  const [drawSize, setDrawSize] = useState({ width: 720, height: 520 });
  const [stageSize, setStageSize] = useState({ width: 720, height: 520 });

  const openTextEdit = (
    x: number,
    y: number,
    value = "",
    id?: string,
    textBg = true,
    targetStroke = stroke,
    targetStrokeWidth = strokeWidth,
  ) => {
    setTextEdit({
      x,
      y,
      value,
      textBg,
      stroke: targetStroke,
      strokeWidth: targetStrokeWidth,
      id,
    });
  };

  const textEditOpen = textEdit !== null;
  useEffect(() => {
    if (textEditOpen) {
      textInputRef.current?.focus();
      textInputRef.current?.select();
    }
  }, [textEditOpen]);

  const finishTextEdit = useCallback(
    (accept: boolean) => {
      if (!textEdit) return;
      const value = textEdit.value.trim();
      if (!accept) {
        setTextEdit(null);
        if (!keepToolLocked) {
          setTool(toolAfterDraw(tool));
        }
        return;
      }
      if (textEdit.id) {
        if (value) {
          commitObjects(
            objects.map((o) =>
              o.id === textEdit.id
                ? normalizeTextEditorObject({ ...o, text: value, textBg: textEdit.textBg })
                : o,
            ),
          );
          setSelected(new Set([textEdit.id]));
        } else {
          commitObjects(objects.filter((o) => o.id !== textEdit.id));
          setSelected(new Set());
        }
        setTextEdit(null);
        setTool(toolAfterDraw(tool));
        return;
      }
      if (value) {
        const obj = normalizeTextEditorObject<EditorObject>({
          id: nextId(),
          kind: "text",
          x: textEdit.x,
          y: textEdit.y,
          text: value,
          textBg: textEdit.textBg,
          stroke: textEdit.stroke,
          strokeWidth: textEdit.strokeWidth,
        });
        commitObjects([...objects, obj]);
        recordToolUsage("text");
        // 默认放完文字立刻切回「选择」指针并选中该文字（方便直接拖移/缩放），
        // 仅在显式开启「连续」锁定时保持文字工具并清空选中，杜绝调节框与新建输入框同时弹出。
        if (keepToolLocked) {
          setSelected(new Set());
        } else {
          setSelected(new Set([obj.id]));
          setTool(toolAfterDraw(tool));
        }
      } else if (!keepToolLocked) {
        setTool(toolAfterDraw(tool));
      }
      setTextEdit(null);
    },
    [textEdit, tool, keepToolLocked, objects, commitObjects, recordToolUsage],
  );

  // 加载底图
  useEffect(() => {
    const img = new window.Image();
    img.crossOrigin = "anonymous";
    img.onload = () => {
      setImage(img);
    };
    img.src = imageSrc;
  }, [imageSrc]);

  // 响应式计算画布尺寸与旋转外接盒，大屏更舒展、小屏不溢出，且 90°/270° 绝不裁边
  useEffect(() => {
    if (!image) return;
    const rad = (rotation * Math.PI) / 180;
    const absCos = Math.abs(Math.cos(rad));
    const absSin = Math.abs(Math.sin(rad));
    const rawW = Math.max(1, image.width);
    const rawH = Math.max(1, image.height);
    const boundW = rawW * absCos + rawH * absSin;
    const boundH = rawW * absSin + rawH * absCos;
    const vw = typeof window !== "undefined" ? window.innerWidth : 1080;
    const vh = typeof window !== "undefined" ? window.innerHeight : 760;
    const maxW = Math.max(300, Math.min(vw - 48, 1020));
    const maxH = Math.max(240, Math.min(vh - 190, 640));
    const scale = Math.min(maxW / boundW, maxH / boundH, 1);
    const nextDrawW = Math.max(1, Math.round(rawW * scale));
    const nextDrawH = Math.max(1, Math.round(rawH * scale));
    const nextStageW = Math.max(280, Math.round(boundW * scale));
    const nextStageH = Math.max(200, Math.round(boundH * scale));
    const nextDrawSize = {
      width:
        image.width >= 280 || image.height >= 200
          ? nextDrawW
          : Math.max(nextDrawW, Math.round(nextStageW * (rawW / boundW))),
      height:
        image.width >= 280 || image.height >= 200
          ? nextDrawH
          : Math.max(nextDrawH, Math.round(nextStageH * (rawH / boundH))),
    };
    const nextStageSize = { width: nextStageW, height: nextStageH };
    setDrawSize(nextDrawSize);
    setStageSize(nextStageSize);

    // 必须在底图真实尺寸算定后再水合 initialDoc，避免使用占位 720x520 导致坐标错位
    if (initialDoc && hydratedDocRef.current !== initialDoc) {
      hydratedDocRef.current = initialDoc;
      const box = getRotatedImageBox(nextDrawSize, nextStageSize, rotation);
      const restored = deserializeDocToEditorObjects(initialDoc, box) as EditorObject[];
      setHistory(createHistory(restored));
      setSelected(new Set());
    }
  }, [image, rotation, initialDoc]);

  // 裁剪框初始化与夹紧
  useEffect(() => {
    if (!crop) {
      setCropRect(null);
      return;
    }
    setCropRect((prev) => {
      if (!prev) {
        const x = Math.round(stageSize.width * 0.1);
        const y = Math.round(stageSize.height * 0.1);
        return {
          x,
          y,
          width: Math.max(32, stageSize.width - x * 2),
          height: Math.max(32, stageSize.height - y * 2),
        };
      }
      const x = Math.min(Math.max(0, prev.x), Math.max(0, stageSize.width - 32));
      const y = Math.min(Math.max(0, prev.y), Math.max(0, stageSize.height - 32));
      return {
        x,
        y,
        width: Math.min(Math.max(32, prev.width), stageSize.width - x),
        height: Math.min(Math.max(32, prev.height), stageSize.height - y),
      };
    });
  }, [crop, stageSize.width, stageSize.height]);

  useEffect(() => {
    if (!crop || !cropTrRef.current || !cropRectRef.current) return;
    cropTrRef.current.nodes([cropRectRef.current]);
    cropTrRef.current.getLayer()?.batchDraw();
  }, [crop, cropRect]);

  useEffect(() => {
    layerRef.current?.batchDraw();
  }, [objects, drawing, tool, zoom, fontReadyTick]);

  // 原地「恢复原图」触发：清空矢量层、裁剪与旋转状态，留在编辑器内继续标注或点保存
  useEffect(() => {
    if (restoreRevision <= 0 || restoreRevision === lastRestoreRevisionRef.current) return;
    lastRestoreRevisionRef.current = restoreRevision;
    hydratedDocRef.current = null;
    pendingZoomAnchorRef.current = null;
    setHistory(createHistory([]));
    setSelected(new Set());
    setDrawing(null);
    setMarquee(null);
    setTextEdit(null);
    setCrop(false);
    setCropRect(null);
    setRotation(0);
    setZoom(1);
    layerRef.current?.batchDraw();
  }, [restoreRevision]);

  // 原生非被动 wheel 监听：仅在 Ctrl/Meta + 滚轮时阻止 WebView2 整页缩放并围绕光标缩放（50%–400%）
  useEffect(() => {
    const root = editorRootRef.current;
    if (!root) return;
    const onWheel = (e: WheelEvent) => {
      if (!(e.ctrlKey || e.metaKey)) return;
      e.preventDefault();
      e.stopPropagation();
      const prevZoom = zoomRef.current;
      const nextZoom = computeNextZoom(prevZoom, e.deltaY, MIN_ZOOM, MAX_ZOOM);
      if (nextZoom === prevZoom) return;

      const vp = viewportRef.current;
      const wrap = wrapRef.current;
      if (vp && wrap) {
        const vpRect = vp.getBoundingClientRect();
        const wrapRect = wrap.getBoundingClientRect();
        pendingZoomAnchorRef.current = {
          stageX: (e.clientX - wrapRect.left) / prevZoom,
          stageY: (e.clientY - wrapRect.top) / prevZoom,
          vpX: e.clientX - vpRect.left,
          vpY: e.clientY - vpRect.top,
        };
      }
      setZoom(nextZoom);
    };
    root.addEventListener("wheel", onWheel, { passive: false });
    return () => root.removeEventListener("wheel", onWheel);
  }, []);

  // 缩放后同帧校正滚动位置，将锚点画布像素钉在光标正下方
  useLayoutEffect(() => {
    const anchor = pendingZoomAnchorRef.current;
    if (!anchor) return;
    pendingZoomAnchorRef.current = null;
    const vp = viewportRef.current;
    const wrap = wrapRef.current;
    if (!vp || !wrap) return;
    const vpRect = vp.getBoundingClientRect();
    const wrapRect = wrap.getBoundingClientRect();
    const wrapContentLeft = wrapRect.left - vpRect.left + vp.scrollLeft;
    const wrapContentTop = wrapRect.top - vpRect.top + vp.scrollTop;
    vp.scrollLeft = Math.max(0, wrapContentLeft + anchor.stageX * zoom - anchor.vpX);
    vp.scrollTop = Math.max(0, wrapContentTop + anchor.stageY * zoom - anchor.vpY);
  }, [zoom, stageSize.width, stageSize.height]);

  // Transformer 仅在选择模式下跟随选中对象，绘制模式下彻底隐藏，防止控制点误触与新建标注冲突
  useEffect(() => {
    if (!trRef.current || !layerRef.current) return;
    if (crop || tool !== "select") {
      trRef.current.nodes([]);
      trRef.current.getLayer()?.batchDraw();
      return;
    }
    const nodes = layerRef.current
      .find((node: Konva.Node) => typeof node.id() === "string" && selected.has(node.id()))
      .filter((node) => node.getClassName() !== "Transformer");
    trRef.current.nodes(nodes);
    trRef.current.forceUpdate();
    trRef.current.getLayer()?.batchDraw();
  }, [selected, objects, crop, tool, fontReadyTick]);

  // 为每个文字对象预计算统一光学居中排版（带底色与无底色共享完全一致的盒体与字重）
  const textLayouts = useMemo(() => {
    const map = new Map<string, EditorTextLayout>();
    if (fontReadyTick < 0) return map;
    for (const o of objects) {
      if (o.kind !== "text") continue;
      map.set(
        o.id,
        computeEditorTextLayout({
          text: o.text ?? "",
          strokeWidth: o.strokeWidth,
          textBg: o.textBg !== false,
          fontFamily: editorTextFontFamily,
        }),
      );
    }
    return map;
  }, [objects, editorTextFontFamily, fontReadyTick]);

  // 为每个马赛克对象生成像素块离屏画布
  const mosaicCanvases = useMemo(() => {
    const map = new Map<string, HTMLCanvasElement>();
    for (const o of objects) {
      if (o.kind !== "mosaic") continue;
      const norm = safeNormalizeRect(o.x ?? 0, o.y ?? 0, o.width ?? 24, o.height ?? 24);
      const canvas = buildMosaicCanvas(image, drawSize, stageSize, rotation, norm, o.strokeWidth);
      if (canvas) map.set(o.id, canvas);
    }
    return map;
  }, [objects, image, drawSize, stageSize, rotation]);

  const pointerPos = useCallback((): Point => {
    const stage = stageRef.current;
    if (!stage) return { x: 0, y: 0 };
    const p = stage.getPointerPosition();
    if (!p) return { x: 0, y: 0 };
    return { x: p.x / zoom, y: p.y / zoom };
  }, [zoom]);

  const objectBoxes = useMemo(
    () =>
      objects.map((o) => {
        if (
          (o.kind === "brush" || o.kind === "highlighter" || o.kind === "arrow") &&
          o.points &&
          o.points.length >= 2
        ) {
          const ox = o.x ?? 0;
          const oy = o.y ?? 0;
          let minX = Infinity;
          let maxX = -Infinity;
          let minY = Infinity;
          let maxY = -Infinity;
          for (let i = 0; i + 1 < o.points.length; i += 2) {
            const px = ox + o.points[i];
            const py = oy + o.points[i + 1];
            if (px < minX) minX = px;
            if (px > maxX) maxX = px;
            if (py < minY) minY = py;
            if (py > maxY) maxY = py;
          }
          return {
            id: o.id,
            box: {
              x: minX,
              y: minY,
              width: Math.max(4, maxX - minX),
              height: Math.max(4, maxY - minY),
            },
          };
        }
        if (o.kind === "step") {
          return {
            id: o.id,
            box: {
              x: (o.x ?? 0) - 16,
              y: (o.y ?? 0) - 16,
              width: 32,
              height: 32,
            },
          };
        }
        if (o.kind === "text") {
          const tl = textLayouts.get(o.id);
          return {
            id: o.id,
            box: {
              x: o.x ?? 0,
              y: o.y ?? 0,
              width: (tl?.boxWidth ?? 48) * Math.abs(o.scaleX ?? 1),
              height: (tl?.boxHeight ?? 28) * Math.abs(o.scaleY ?? 1),
            },
          };
        }
        return {
          id: o.id,
          box: {
            x: o.x ?? 0,
            y: o.y ?? 0,
            width: o.width ?? 10,
            height: o.height ?? 10,
          },
        };
      }),
    [objects, textLayouts],
  );

  const handleColorChange = (nextHex: string) => {
    setStroke(nextHex);
    if (selected.size > 0) {
      commitObjects(objects.map((o) => (selected.has(o.id) ? { ...o, stroke: nextHex } : o)));
    }
  };

  const handleStrokeWidthChange = (nextWidth: number) => {
    setStrokeWidth(nextWidth);
    if (selected.size > 0) {
      commitObjects(
        objects.map((o) => (selected.has(o.id) ? { ...o, strokeWidth: nextWidth } : o)),
      );
    }
  };

  const handleDeleteSelected = useCallback(() => {
    if (selected.size === 0) return;
    const remaining = deleteSelected(
      objects.map((o) => o.id),
      selected,
    );
    if (remaining.length !== objects.length) {
      commitObjects(objects.filter((o) => !selected.has(o.id)));
    }
    setSelected(new Set());
  }, [selected, objects, commitObjects]);

  const handlePointerDown = (e: KonvaEventObject<MouseEvent | TouchEvent>) => {
    if (textEdit || crop) return;
    const cls = e.target.getClassName();
    const parentCls = e.target.getParent()?.getClassName?.() ?? "";
    // 点在 Transformer 控制点/旋转柄上时交由 Konva 原生变形处理，绝不清空选区、不框选、也不新建文字/图形
    if (cls === "Transformer" || parentCls === "Transformer") {
      return;
    }
    const pos = pointerPos();
    const targetIsStage = e.target === e.target.getStage() || e.target === imageNodeRef.current;
    const shift = "shiftKey" in e.evt ? e.evt.shiftKey : false;

    if (tool === "select") {
      // 若点在 Group/Label 子节点上，向上找到带业务 id 的节点
      let node: Konva.Node | null = e.target;
      while (node && !node.id() && node !== e.target.getStage()) {
        node = node.getParent();
      }
      const id = node?.id() ?? "";
      if (targetIsStage || !id) {
        const baseSelection = shift ? new Set(selected) : new Set<string>();
        setSelected(baseSelection);
        setMarquee({ start: pos, current: pos, shiftKey: shift, baseSelection });
      } else {
        setSelected(applyObjectSelection(selected, id, shift));
      }
      layerRef.current?.batchDraw();
      return;
    }

    // 触屏绘制时阻止页面跟着滚动
    if ("touches" in e.evt) {
      e.evt.preventDefault();
    }

    if (tool === "brush" || tool === "highlighter") {
      setDrawing({
        id: nextId(),
        kind: tool,
        points: [pos.x, pos.y],
        stroke,
        strokeWidth,
      });
    } else if (tool === "text") {
      e.evt?.preventDefault?.();
      openTextEdit(pos.x, pos.y);
    } else if (tool === "step") {
      const nextNum = nextStepNumber(
        objects.filter((o) => o.kind === "step").map((o) => o.stepNumber ?? 0),
      );
      const obj: EditorObject = {
        id: nextId(),
        kind: "step",
        x: pos.x,
        y: pos.y,
        stepNumber: nextNum,
        stroke,
        strokeWidth,
      };
      commitObjects([...objects, obj]);
      recordToolUsage("step");
      setSelected(new Set());
      if (!keepToolLocked) {
        setTool(toolAfterDraw(tool));
      }
    } else if (tool === "arrow") {
      // 箭头点位使用舞台绝对坐标，节点 x/y 必须恒为 0，否则提交后会产生双倍起点漂移
      setDrawing({
        id: nextId(),
        kind: "arrow",
        x: 0,
        y: 0,
        points: [pos.x, pos.y, pos.x, pos.y],
        stroke,
        strokeWidth,
      });
    } else {
      setDrawing({
        id: nextId(),
        kind: tool,
        x: pos.x,
        y: pos.y,
        width: 0,
        height: 0,
        points: [pos.x, pos.y],
        stroke,
        strokeWidth,
      });
    }
  };

  const handlePointerMove = (e: KonvaEventObject<MouseEvent | TouchEvent>) => {
    if ((drawing || marquee) && "touches" in e.evt) {
      e.evt.preventDefault();
    }
    const pos = pointerPos();
    if (marquee) {
      setMarquee({ ...marquee, current: pos });
      setSelected(
        marqueeSelect(
          objectBoxes,
          {
            x: marquee.start.x,
            y: marquee.start.y,
            width: pos.x - marquee.start.x,
            height: pos.y - marquee.start.y,
          },
          marquee.shiftKey,
          marquee.baseSelection,
        ),
      );
      return;
    }
    if (!drawing) return;
    if (drawing.kind === "brush" || drawing.kind === "highlighter") {
      setDrawing({ ...drawing, points: [...(drawing.points ?? []), pos.x, pos.y] });
    } else if (drawing.kind === "arrow") {
      const sx = drawing.points?.[0] ?? 0;
      const sy = drawing.points?.[1] ?? 0;
      setDrawing({ ...drawing, x: 0, y: 0, points: [sx, sy, pos.x, pos.y] });
    } else {
      setDrawing({
        ...drawing,
        width: pos.x - (drawing.x ?? 0),
        height: pos.y - (drawing.y ?? 0),
      });
    }
  };

  const handlePointerUp = () => {
    if (marquee) {
      setMarquee(null);
      return;
    }
    if (drawing) {
      const arrowPts = drawing.points ?? [];
      const valid =
        ((drawing.kind === "brush" || drawing.kind === "highlighter") && arrowPts.length >= 4) ||
        (drawing.kind === "arrow" &&
          arrowPts.length === 4 &&
          Math.hypot(arrowPts[2] - arrowPts[0], arrowPts[3] - arrowPts[1]) > 4) ||
        ((drawing.kind === "rect" || drawing.kind === "ellipse" || drawing.kind === "mosaic") &&
          Math.abs(drawing.width ?? 0) > 4 &&
          Math.abs(drawing.height ?? 0) > 4);
      if (valid) {
        let finalized = drawing;
        if (drawing.kind === "arrow") {
          finalized = { ...drawing, x: 0, y: 0 };
        } else if (
          drawing.kind === "rect" ||
          drawing.kind === "ellipse" ||
          drawing.kind === "mosaic"
        ) {
          const norm = safeNormalizeRect(
            drawing.x ?? 0,
            drawing.y ?? 0,
            drawing.width ?? 0,
            drawing.height ?? 0,
          );
          finalized = { ...drawing, ...norm };
        }
        commitObjects([...objects, finalized]);
        recordToolUsage(drawing.kind);
        setSelected(new Set());
      }
      setDrawing(null);
      if (!keepToolLocked) {
        setTool(toolAfterDraw(tool));
      }
      layerRef.current?.batchDraw();
    }
  };

  // 键盘快捷键：V/B/H/A/R/O/T/N/M 切工具、Ctrl+Z/Y 撤销重做、Delete 删除、Esc 退出
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (textEdit) {
        if (e.key === "Escape") {
          e.preventDefault();
          finishTextEdit(false);
        }
        return;
      }
      const target = e.target as HTMLElement | null;
      if (
        target &&
        (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.isContentEditable)
      ) {
        return;
      }

      const mod = e.ctrlKey || e.metaKey;
      const key = e.key.toLowerCase();
      if (mod && key === "z") {
        e.preventDefault();
        setHistory((h) => (e.shiftKey ? redoHistory(h) : undoHistory(h)));
        setSelected(new Set());
        return;
      }
      if (mod && key === "y") {
        e.preventDefault();
        setHistory((h) => redoHistory(h));
        setSelected(new Set());
        return;
      }
      if (mod && (key === "=" || key === "+" || key === "-" || key === "_" || key === "0")) {
        e.preventDefault();
        if (key === "0") {
          setZoom(1);
        } else if (key === "=" || key === "+") {
          setZoom((z) => Math.min(MAX_ZOOM, Math.round((z + 0.25) * 100) / 100));
        } else {
          setZoom((z) => Math.max(MIN_ZOOM, Math.round((z - 0.25) * 100) / 100));
        }
        return;
      }
      if (e.key === "Escape") {
        if (crop) {
          setCrop(false);
        } else {
          setTool(toolAfterEscape(tool));
          setSelected(new Set());
        }
        return;
      }
      if (e.key === "Delete" || e.key === "Backspace") {
        if (selected.size > 0) {
          e.preventDefault();
          handleDeleteSelected();
        }
        return;
      }
      if (!mod && !e.altKey) {
        const shortcutMap: Record<string, EditorTool> = {
          v: "select",
          b: "brush",
          h: "highlighter",
          a: "arrow",
          r: "rect",
          o: "ellipse",
          t: "text",
          n: "step",
          m: "mosaic",
        };
        const mapped = shortcutMap[key];
        if (mapped) {
          setCrop(false);
          if (mapped !== "select") setSelected(new Set());
          setTool(mapped);
        }
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [tool, selected, textEdit, crop, finishTextEdit, handleDeleteSelected]);

  const commitTransform = () => {
    const layer = layerRef.current;
    if (!layer) return;
    commitObjects(
      objects.map((o) => {
        const node = layer.findOne(`#${o.id}`) as Konva.Node | undefined;
        if (!node) return o;
        const nextX = o.kind === "ellipse" ? node.x() - (o.width ?? 0) / 2 : node.x();
        const nextY = o.kind === "ellipse" ? node.y() - (o.height ?? 0) / 2 : node.y();
        return {
          ...o,
          x: nextX,
          y: nextY,
          rotation: node.rotation(),
          scaleX: node.scaleX(),
          scaleY: node.scaleY(),
        };
      }),
    );
  };

  const handleSave = () => {
    const stage = stageRef.current;
    if (!stage) return;
    trRef.current?.nodes([]);
    cropLayerRef.current?.visible(false);
    layerRef.current?.draw();
    cropLayerRef.current?.draw();
    const isCrop = Boolean(crop && cropRect);
    const exportConfig: Parameters<Konva.Stage["toDataURL"]>[0] =
      isCrop && cropRect
        ? {
            x: Math.round(cropRect.x * zoom),
            y: Math.round(cropRect.y * zoom),
            width: Math.max(1, Math.round(cropRect.width * zoom)),
            height: Math.max(1, Math.round(cropRect.height * zoom)),
            pixelRatio: 2 / zoom,
          }
        : { pixelRatio: 2 / zoom };
    const dataUrl = stage.toDataURL(exportConfig);
    cropLayerRef.current?.visible(true);
    cropLayerRef.current?.draw();

    const rotationSteps = ((Math.round(rotation / 90) % 4) + 4) % 4;
    const annotationDoc = isCrop
      ? null
      : objects.length === 0 && rotationSteps === 0
        ? null
        : serializeEditorObjectsToDoc(
            objects,
            getRotatedImageBox(drawSize, stageSize, rotation),
            rotationSteps,
          );
    onSave(dataUrl, objects, { annotationDoc, didCrop: isCrop });
  };

  return (
    <div className="image-editor" ref={editorRootRef} role="dialog" aria-label="图片编辑器">
      {/* 顶部悬浮主工具栏 */}
      <div className="image-editor-topbar">
        <div className="image-editor-tools" role="toolbar" aria-label="标注工具">
          {orderedTools.map((t) => (
            <button
              type="button"
              key={t}
              className={`image-editor-btn ${!crop && tool === t ? "active" : ""}`}
              onClick={() => {
                setCrop(false);
                if (t !== "select") setSelected(new Set());
                setTool(t);
              }}
              title={`${TOOL_META[t].label} (${TOOL_META[t].shortcut})`}
              aria-label={TOOL_META[t].label}
            >
              <ToolIcon tool={t} />
              <span className="image-editor-tool-label">{TOOL_META[t].label}</span>
            </button>
          ))}
        </div>

        <div className="image-editor-utility">
          <button
            type="button"
            className="image-editor-btn"
            title="撤销 (Ctrl+Z)"
            aria-label="撤销"
            disabled={!canUndo(history)}
            onClick={() => {
              setHistory((h) => undoHistory(h));
              setSelected(new Set());
            }}
          >
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M3 7v6h6" />
              <path d="M21 17a9 9 0 0 0-9-9 9 9 0 0 0-6 2.3L3 13" />
            </svg>
          </button>
          <button
            type="button"
            className="image-editor-btn"
            title="重做 (Ctrl+Shift+Z)"
            aria-label="重做"
            disabled={!canRedo(history)}
            onClick={() => {
              setHistory((h) => redoHistory(h));
              setSelected(new Set());
            }}
          >
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M21 7v6h-6" />
              <path d="M3 17a9 9 0 0 1 9-9 9 9 0 0 1 6 2.3L21 13" />
            </svg>
          </button>
          <button
            type="button"
            className="image-editor-btn danger"
            title="删除选中标注 (Delete)"
            aria-label="删除选中标注"
            disabled={selected.size === 0}
            onClick={handleDeleteSelected}
          >
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <polyline points="3 6 5 6 21 6" />
              <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
            </svg>
          </button>

          <span className="image-editor-divider" />

          <button
            type="button"
            className="image-editor-btn"
            onClick={() => setRotation((r) => (r + 90) % 360)}
            title={`顺时针旋转 90°（当前 ${rotation}°）`}
            aria-label="旋转90°"
          >
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8" />
              <path d="M21 3v5h-5" />
            </svg>
            <span className="image-editor-tool-label">旋转</span>
          </button>
          <button
            type="button"
            className={`image-editor-btn ${crop ? "active" : ""}`}
            onClick={() => setCrop((c) => !c)}
            title="裁剪图片区域"
            aria-label="裁剪"
          >
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M6.13 1L6 16a2 2 0 0 0 2 2h15" />
              <path d="M1 6.13L16 6a2 2 0 0 1 2 2v15" />
            </svg>
            <span className="image-editor-tool-label">裁剪</span>
          </button>
          {onRestoreOriginal && (
            <button
              type="button"
              className="image-editor-btn"
              onClick={onRestoreOriginal}
              title="恢复未编辑前的原图"
            >
              恢复原图
            </button>
          )}
        </div>

        <div className="image-editor-actions">
          <button type="button" className="image-editor-btn subtle" onClick={onCancel}>
            取消
          </button>
          <button type="button" className="image-editor-btn primary" onClick={handleSave}>
            保存
          </button>
        </div>
      </div>

      {crop && cropRect && (
        <div className="image-editor-crop-banner">
          <span>
            裁剪模式 · {Math.round(cropRect.width)} × {Math.round(cropRect.height)}{" "}
            px（拖动边框调整，点保存生效）
          </span>
          <button type="button" onClick={() => setCrop(false)}>
            退出裁剪
          </button>
        </div>
      )}

      {/* 中央画布区 */}
      <div className="image-editor-stage-viewport" ref={viewportRef}>
        <div className="image-editor-canvas-wrap" ref={wrapRef}>
          <Stage
            ref={stageRef}
            width={Math.round(stageSize.width * zoom)}
            height={Math.round(stageSize.height * zoom)}
            scaleX={zoom}
            scaleY={zoom}
            onMouseDown={handlePointerDown}
            onMouseMove={handlePointerMove}
            onMouseUp={handlePointerUp}
            onMouseLeave={handlePointerUp}
            onTouchStart={handlePointerDown}
            onTouchMove={handlePointerMove}
            onTouchEnd={handlePointerUp}
            style={{
              cursor: crop
                ? "default"
                : tool === "text"
                  ? "text"
                  : isDrawingTool(tool)
                    ? "crosshair"
                    : "default",
            }}
          >
            <Layer>
              {image && (
                <KImage
                  ref={imageNodeRef}
                  image={image}
                  width={drawSize.width}
                  height={drawSize.height}
                  rotation={rotation}
                  offsetX={drawSize.width / 2}
                  offsetY={drawSize.height / 2}
                  x={stageSize.width / 2}
                  y={stageSize.height / 2}
                />
              )}
            </Layer>
            <Layer ref={layerRef}>
              {objects.map((o) => {
                const common = {
                  id: o.id,
                  x: o.x ?? 0,
                  y: o.y ?? 0,
                  stroke: o.stroke,
                  strokeWidth: o.strokeWidth,
                  rotation: o.rotation ?? 0,
                  scaleX: o.scaleX ?? 1,
                  scaleY: o.scaleY ?? 1,
                  draggable: tool === "select",
                  onClick: (e: KonvaEventObject<MouseEvent>) => {
                    if (tool !== "select") return;
                    e.cancelBubble = true;
                  },
                  onTap: (e: KonvaEventObject<TouchEvent>) => {
                    if (tool !== "select") return;
                    e.cancelBubble = true;
                  },
                  onTransformEnd: commitTransform,
                  onDragEnd: commitTransform,
                };
                if (o.kind === "brush") {
                  return (
                    <Line
                      key={o.id}
                      {...common}
                      points={o.points ?? []}
                      hitStrokeWidth={Math.max(16, o.strokeWidth * 3)}
                      lineCap="round"
                      lineJoin="round"
                      tension={0.4}
                    />
                  );
                }
                if (o.kind === "highlighter") {
                  return (
                    <Line
                      key={o.id}
                      {...common}
                      points={o.points ?? []}
                      strokeWidth={Math.max(12, o.strokeWidth * 4.5)}
                      hitStrokeWidth={Math.max(20, o.strokeWidth * 4.5)}
                      opacity={0.36}
                      lineCap="round"
                      lineJoin="round"
                      tension={0.35}
                    />
                  );
                }
                if (o.kind === "arrow") {
                  return (
                    <Arrow
                      key={o.id}
                      {...common}
                      fill={o.stroke}
                      points={o.points ?? [0, 0, 10, 10]}
                      hitStrokeWidth={Math.max(16, o.strokeWidth * 3)}
                      pointerLength={Math.max(10, o.strokeWidth * 3)}
                      pointerWidth={Math.max(10, o.strokeWidth * 2.8)}
                    />
                  );
                }
                if (o.kind === "rect") {
                  const rectNorm = safeNormalizeRect(
                    o.x ?? 0,
                    o.y ?? 0,
                    o.width ?? 0,
                    o.height ?? 0,
                  );
                  return (
                    <Rect
                      key={o.id}
                      {...common}
                      x={rectNorm.x}
                      y={rectNorm.y}
                      width={rectNorm.width}
                      height={rectNorm.height}
                      hitStrokeWidth={Math.max(16, o.strokeWidth * 3)}
                      cornerRadius={safeCornerRadius(rectNorm.width, rectNorm.height, 2)}
                    />
                  );
                }
                if (o.kind === "ellipse") {
                  const rx = safePositive((o.width ?? 0) / 2, 0);
                  const ry = safePositive((o.height ?? 0) / 2, 0);
                  return (
                    <Ellipse
                      key={o.id}
                      {...common}
                      x={(o.x ?? 0) + (o.width ?? 0) / 2}
                      y={(o.y ?? 0) + (o.height ?? 0) / 2}
                      radiusX={rx > 0 ? rx : Math.abs(rx)}
                      radiusY={ry > 0 ? ry : Math.abs(ry)}
                      hitStrokeWidth={Math.max(16, o.strokeWidth * 3)}
                    />
                  );
                }
                if (o.kind === "mosaic") {
                  const mosaicNorm = safeNormalizeRect(
                    o.x ?? 0,
                    o.y ?? 0,
                    o.width ?? 24,
                    o.height ?? 24,
                  );
                  const mosaicCanvas = mosaicCanvases.get(o.id);
                  return mosaicCanvas ? (
                    <KImage
                      key={o.id}
                      id={o.id}
                      image={mosaicCanvas}
                      x={mosaicNorm.x}
                      y={mosaicNorm.y}
                      width={mosaicNorm.width}
                      height={mosaicNorm.height}
                      rotation={o.rotation ?? 0}
                      scaleX={o.scaleX ?? 1}
                      scaleY={o.scaleY ?? 1}
                      draggable={tool === "select"}
                      onClick={common.onClick}
                      onTap={common.onTap}
                      onTransformEnd={commitTransform}
                      onDragEnd={commitTransform}
                    />
                  ) : (
                    <Rect
                      key={o.id}
                      {...common}
                      x={mosaicNorm.x}
                      y={mosaicNorm.y}
                      stroke="rgba(0,0,0,0.2)"
                      strokeWidth={1}
                      fill="rgba(180,180,175,0.85)"
                      width={mosaicNorm.width}
                      height={mosaicNorm.height}
                    />
                  );
                }
                if (o.kind === "step") {
                  const numColor = o.stroke.toLowerCase() === "#ffffff" ? "#1f2421" : "#ffffff";
                  return (
                    <Group
                      key={o.id}
                      id={o.id}
                      x={o.x ?? 0}
                      y={o.y ?? 0}
                      rotation={o.rotation ?? 0}
                      scaleX={o.scaleX ?? 1}
                      scaleY={o.scaleY ?? 1}
                      draggable={tool === "select"}
                      onClick={common.onClick}
                      onTap={common.onTap}
                      onTransformEnd={commitTransform}
                      onDragEnd={commitTransform}
                    >
                      <Circle
                        radius={15}
                        fill={o.stroke}
                        stroke="#ffffff"
                        strokeWidth={2}
                        shadowColor="rgba(0,0,0,0.3)"
                        shadowBlur={5}
                        shadowOffsetY={1}
                      />
                      <Text
                        text={String(o.stepNumber ?? 1)}
                        x={-15}
                        y={-8}
                        width={30}
                        align="center"
                        fontSize={16}
                        fontStyle="bold"
                        fill={numColor}
                        listening={false}
                      />
                    </Group>
                  );
                }
                // text：带底色与无底色统一使用 <Group> + 同尺寸盒体 + 纯填充光学居中绘制（零文字描边）
                const useBg = o.textBg !== false;
                const isLightText = isLightColorHex(o.stroke);
                const textLayout =
                  textLayouts.get(o.id) ??
                  computeEditorTextLayout({
                    text: o.text ?? "",
                    strokeWidth: o.strokeWidth,
                    textBg: useBg,
                    fontFamily: editorTextFontFamily,
                  });
                const cardW = Math.max(1, textLayout.boxWidth - textLayout.cardBorderWidth);
                const cardH = Math.max(1, textLayout.boxHeight - textLayout.cardBorderWidth);
                const handleEditThisText = () => {
                  if (tool !== "select") return;
                  openTextEdit(
                    o.x ?? 0,
                    o.y ?? 0,
                    o.text ?? "",
                    o.id,
                    useBg,
                    o.stroke,
                    o.strokeWidth,
                  );
                };
                return (
                  <Group
                    key={o.id}
                    id={o.id}
                    x={o.x ?? 0}
                    y={o.y ?? 0}
                    rotation={o.rotation ?? 0}
                    scaleX={o.scaleX ?? 1}
                    scaleY={o.scaleY ?? 1}
                    draggable={tool === "select"}
                    onClick={common.onClick}
                    onTap={common.onTap}
                    onDblClick={handleEditThisText}
                    onDblTap={handleEditThisText}
                    onTransformEnd={commitTransform}
                    onDragEnd={commitTransform}
                  >
                    {useBg ? (
                      <Rect
                        x={textLayout.cardInset}
                        y={textLayout.cardInset}
                        width={cardW}
                        height={cardH}
                        fill={isLightText ? "rgba(26,28,26,0.82)" : "rgba(255,253,248,0.92)"}
                        stroke={o.stroke}
                        strokeWidth={textLayout.cardBorderWidth}
                        cornerRadius={safeCornerRadius(cardW, cardH, textLayout.cornerRadius)}
                        shadowColor="rgba(0,0,0,0.16)"
                        shadowBlur={6}
                        shadowOffsetY={1}
                      />
                    ) : (
                      <Rect
                        x={0}
                        y={0}
                        width={textLayout.boxWidth}
                        height={textLayout.boxHeight}
                        fill="rgba(0,0,0,0)"
                      />
                    )}
                    <Shape
                      width={textLayout.boxWidth}
                      height={textLayout.boxHeight}
                      listening={false}
                      sceneFunc={(ctx) => {
                        ctx.setAttr("font", textLayout.canvasFont);
                        ctx.setAttr("fillStyle", o.stroke);
                        ctx.setAttr("textAlign", "left");
                        ctx.setAttr("textBaseline", "alphabetic");
                        for (let i = 0; i < textLayout.lines.length; i += 1) {
                          ctx.fillText(
                            textLayout.lines[i],
                            textLayout.textX,
                            textLayout.lineBaselinesY[i],
                          );
                        }
                      }}
                    />
                  </Group>
                );
              })}

              {/* 正在绘制中的实时预览 */}
              {drawing && drawing.kind === "brush" && (
                <Line
                  points={drawing.points ?? []}
                  stroke={drawing.stroke}
                  strokeWidth={drawing.strokeWidth}
                  lineCap="round"
                  lineJoin="round"
                  tension={0.4}
                  listening={false}
                />
              )}
              {drawing && drawing.kind === "highlighter" && (
                <Line
                  points={drawing.points ?? []}
                  stroke={drawing.stroke}
                  strokeWidth={Math.max(12, drawing.strokeWidth * 4.5)}
                  opacity={0.36}
                  lineCap="round"
                  lineJoin="round"
                  tension={0.35}
                  listening={false}
                />
              )}
              {drawing && drawing.kind === "arrow" && (
                <Arrow
                  points={drawing.points ?? []}
                  stroke={drawing.stroke}
                  fill={drawing.stroke}
                  strokeWidth={drawing.strokeWidth}
                  pointerLength={Math.max(10, drawing.strokeWidth * 3)}
                  pointerWidth={Math.max(10, drawing.strokeWidth * 2.8)}
                  listening={false}
                />
              )}
              {drawing &&
                drawing.kind === "rect" &&
                (() => {
                  const previewRect = safeNormalizeRect(
                    drawing.x ?? 0,
                    drawing.y ?? 0,
                    drawing.width ?? 0,
                    drawing.height ?? 0,
                  );
                  return (
                    <Rect
                      x={previewRect.x}
                      y={previewRect.y}
                      width={previewRect.width}
                      height={previewRect.height}
                      stroke={drawing.stroke}
                      strokeWidth={drawing.strokeWidth}
                      cornerRadius={safeCornerRadius(previewRect.width, previewRect.height, 2)}
                      listening={false}
                    />
                  );
                })()}
              {drawing &&
                drawing.kind === "ellipse" &&
                (() => {
                  const previewBox = safeNormalizeRect(
                    drawing.x ?? 0,
                    drawing.y ?? 0,
                    drawing.width ?? 0,
                    drawing.height ?? 0,
                  );
                  const rx = previewBox.width / 2;
                  const ry = previewBox.height / 2;
                  if (rx <= 0 || ry <= 0) return null;
                  return (
                    <Ellipse
                      x={previewBox.x + rx}
                      y={previewBox.y + ry}
                      radiusX={rx}
                      radiusY={ry}
                      stroke={drawing.stroke}
                      strokeWidth={drawing.strokeWidth}
                      listening={false}
                    />
                  );
                })()}
              {drawing &&
                drawing.kind === "mosaic" &&
                (() => {
                  const previewMosaic = safeNormalizeRect(
                    drawing.x ?? 0,
                    drawing.y ?? 0,
                    drawing.width ?? 0,
                    drawing.height ?? 0,
                  );
                  return (
                    <Rect
                      x={previewMosaic.x}
                      y={previewMosaic.y}
                      width={previewMosaic.width}
                      height={previewMosaic.height}
                      stroke="#ffffff"
                      strokeWidth={1.5}
                      dash={[5, 4]}
                      fill="rgba(45, 90, 61, 0.22)"
                      listening={false}
                    />
                  );
                })()}

              {marquee && (
                <Rect
                  x={Math.min(marquee.start.x, marquee.current.x)}
                  y={Math.min(marquee.start.y, marquee.current.y)}
                  width={Math.abs(marquee.current.x - marquee.start.x)}
                  height={Math.abs(marquee.current.y - marquee.start.y)}
                  stroke="#3b82f6"
                  strokeWidth={1}
                  dash={[4, 4]}
                  fill="rgba(59,130,246,0.08)"
                />
              )}
              <Transformer
                ref={trRef}
                rotateEnabled
                enabledAnchors={[
                  "top-left",
                  "top-right",
                  "bottom-left",
                  "bottom-right",
                  "middle-left",
                  "middle-right",
                  "top-center",
                  "bottom-center",
                ]}
                boundBoxFunc={(oldBox, newBox) =>
                  newBox.width < 8 || newBox.height < 8 ? oldBox : newBox
                }
              />
            </Layer>
            {crop && cropRect && (
              <Layer ref={cropLayerRef}>
                <Rect
                  x={0}
                  y={0}
                  width={Math.max(0, stageSize.width)}
                  height={Math.max(0, cropRect.y)}
                  fill="rgba(0,0,0,0.45)"
                  listening={false}
                />
                <Rect
                  x={0}
                  y={cropRect.y + cropRect.height}
                  width={Math.max(0, stageSize.width)}
                  height={Math.max(0, stageSize.height - cropRect.y - cropRect.height)}
                  fill="rgba(0,0,0,0.45)"
                  listening={false}
                />
                <Rect
                  x={0}
                  y={cropRect.y}
                  width={Math.max(0, cropRect.x)}
                  height={Math.max(0, cropRect.height)}
                  fill="rgba(0,0,0,0.45)"
                  listening={false}
                />
                <Rect
                  x={cropRect.x + cropRect.width}
                  y={cropRect.y}
                  width={Math.max(0, stageSize.width - cropRect.x - cropRect.width)}
                  height={Math.max(0, cropRect.height)}
                  fill="rgba(0,0,0,0.45)"
                  listening={false}
                />
                <Rect
                  ref={cropRectRef}
                  x={cropRect.x}
                  y={cropRect.y}
                  width={cropRect.width}
                  height={cropRect.height}
                  stroke="#ffffff"
                  strokeWidth={1.5}
                  dash={[6, 4]}
                  draggable
                  dragBoundFunc={(pos) => ({
                    x: Math.min(Math.max(0, pos.x), Math.max(0, stageSize.width - cropRect.width)),
                    y: Math.min(
                      Math.max(0, pos.y),
                      Math.max(0, stageSize.height - cropRect.height),
                    ),
                  })}
                  onDragEnd={(e) => {
                    const nx = Math.min(
                      Math.max(0, e.target.x()),
                      Math.max(0, stageSize.width - cropRect.width),
                    );
                    const ny = Math.min(
                      Math.max(0, e.target.y()),
                      Math.max(0, stageSize.height - cropRect.height),
                    );
                    setCropRect((prev) => (prev ? { ...prev, x: nx, y: ny } : prev));
                  }}
                  onTransformEnd={() => {
                    const node = cropRectRef.current;
                    if (!node) return;
                    const rawW = node.width() * node.scaleX();
                    const rawH = node.height() * node.scaleY();
                    node.scaleX(1);
                    node.scaleY(1);
                    const nx = Math.min(Math.max(0, node.x()), Math.max(0, stageSize.width - 32));
                    const ny = Math.min(Math.max(0, node.y()), Math.max(0, stageSize.height - 32));
                    const nw = Math.min(Math.max(32, rawW), stageSize.width - nx);
                    const nh = Math.min(Math.max(32, rawH), stageSize.height - ny);
                    node.position({ x: nx, y: ny });
                    node.size({ width: nw, height: nh });
                    setCropRect({ x: nx, y: ny, width: nw, height: nh });
                  }}
                />
                <Transformer
                  ref={cropTrRef}
                  rotateEnabled={false}
                  keepRatio={false}
                  enabledAnchors={[
                    "top-left",
                    "top-center",
                    "top-right",
                    "middle-left",
                    "middle-right",
                    "bottom-left",
                    "bottom-center",
                    "bottom-right",
                  ]}
                  boundBoxFunc={(oldBox, newBox) => {
                    if (newBox.width < 32 || newBox.height < 32) return oldBox;
                    if (
                      newBox.x < 0 ||
                      newBox.y < 0 ||
                      newBox.x + newBox.width > stageSize.width ||
                      newBox.y + newBox.height > stageSize.height
                    ) {
                      return oldBox;
                    }
                    return newBox;
                  }}
                />
              </Layer>
            )}
          </Stage>
        </div>
      </div>

      {/* 底部悬浮风格坞 */}
      <div className="image-editor-bottombar">
        <div className="image-editor-swatches" role="group" aria-label="快捷颜色">
          {COLOR_SWATCHES.map((swatch) => (
            <button
              key={swatch.hex}
              type="button"
              className={`image-editor-swatch ${stroke.toLowerCase() === swatch.hex ? "active" : ""}`}
              style={{ backgroundColor: swatch.hex }}
              title={swatch.label}
              aria-label={swatch.label}
              onClick={() => handleColorChange(swatch.hex)}
            />
          ))}
          <label className="image-editor-color-custom" title="自定义颜色">
            <input
              type="color"
              value={stroke}
              onChange={(e) => handleColorChange(e.target.value)}
            />
          </label>
        </div>

        <span className="image-editor-divider" />

        <div className="image-editor-sizes" role="group" aria-label="笔触粗细">
          {STROKE_PRESETS.map((preset) => (
            <button
              key={preset.width}
              type="button"
              className={`image-editor-size-btn ${strokeWidth === preset.width ? "active" : ""}`}
              title={preset.label}
              aria-label={preset.label}
              onClick={() => handleStrokeWidthChange(preset.width)}
            >
              <span
                className="image-editor-size-dot"
                style={{ width: `${preset.dot}px`, height: `${preset.dot}px` }}
              />
            </button>
          ))}
        </div>

        <span className="image-editor-divider" />

        <button
          type="button"
          className={`image-editor-btn ${keepToolLocked ? "active" : ""}`}
          style={{ height: "28px", padding: "0 9px", fontSize: "11.5px" }}
          onClick={() => setKeepToolLocked((v) => !v)}
          title={
            keepToolLocked
              ? "已开启连续标注（画完保持当前工具，点此关闭）"
              : "开启连续标注（画完不自动切回选择工具，适合批量标序号/箭头）"
          }
          aria-pressed={keepToolLocked}
        >
          <svg
            width="12"
            height="12"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2.1"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            {keepToolLocked ? (
              <>
                <rect x="5" y="11" width="14" height="10" rx="2" />
                <path d="M8 11V7a4 4 0 0 1 8 0v4" />
              </>
            ) : (
              <>
                <rect x="5" y="11" width="14" height="10" rx="2" />
                <path d="M8 11V7a4 4 0 0 1 7.5-1.9" />
              </>
            )}
          </svg>
          <span>连续</span>
        </button>

        <span className="image-editor-divider" />

        <div className="image-editor-zoom">
          <button
            type="button"
            onClick={() => setZoom((z) => Math.max(MIN_ZOOM, Math.round((z - 0.25) * 100) / 100))}
            title="缩小 (Ctrl+滚轮)"
            aria-label="缩小"
          >
            −
          </button>
          <button
            type="button"
            style={{ width: "auto", padding: "0 5px", fontSize: "11px" }}
            onClick={() => setZoom(1)}
            title="重置为 100%"
          >
            {Math.round(zoom * 100)}%
          </button>
          <button
            type="button"
            onClick={() => setZoom((z) => Math.min(MAX_ZOOM, Math.round((z + 0.25) * 100) / 100))}
            title="放大 (Ctrl+滚轮)"
            aria-label="放大"
          >
            +
          </button>
        </div>
      </div>

      {/* 文字输入浮层：portal 到 body 居中，字重/字号/行高/颜色与提交后渲染态 1:1 对齐 */}
      {textEdit
        ? createPortal(
            (() => {
              const editFontSize = computeEditorTextFontSize(textEdit.strokeWidth);
              const editIsLight = isLightColorHex(textEdit.stroke);
              return (
                <div className="image-editor-text-overlay">
                  <textarea
                    ref={textInputRef}
                    className={`image-editor-text-input ${editIsLight ? "is-dark-surface" : ""}`}
                    value={textEdit.value}
                    placeholder="输入批注文字…"
                    spellCheck={false}
                    style={{
                      fontFamily: editorTextFontFamily,
                      fontWeight: EDITOR_TEXT_FONT_WEIGHT,
                      fontSize: `${editFontSize}px`,
                      lineHeight: EDITOR_TEXT_LINE_HEIGHT,
                      color: textEdit.stroke,
                      background: textEdit.textBg
                        ? editIsLight
                          ? "rgba(26,28,26,0.82)"
                          : "rgba(255,253,248,0.92)"
                        : editIsLight
                          ? "rgba(26,28,26,0.68)"
                          : "rgba(255,253,248,0.55)",
                      borderColor: textEdit.textBg
                        ? textEdit.stroke
                        : "var(--color-paper-deep, #d8cfb8)",
                    }}
                    onChange={(e) =>
                      setTextEdit((prev) => (prev ? { ...prev, value: e.target.value } : prev))
                    }
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && !e.shiftKey) {
                        e.preventDefault();
                        finishTextEdit(true);
                      }
                    }}
                  />
                  <div className="image-editor-text-footer">
                    <label
                      className="image-editor-text-toggle"
                      onMouseDown={(e) => e.preventDefault()}
                    >
                      <input
                        type="checkbox"
                        checked={textEdit.textBg}
                        onChange={(e) =>
                          setTextEdit((prev) =>
                            prev ? { ...prev, textBg: e.target.checked } : prev,
                          )
                        }
                      />
                      <span>底色卡片</span>
                    </label>
                    <div className="image-editor-text-actions">
                      <button
                        type="button"
                        onMouseDown={(e) => e.preventDefault()}
                        onClick={() => finishTextEdit(false)}
                      >
                        取消
                      </button>
                      <button
                        type="button"
                        className="primary"
                        onMouseDown={(e) => e.preventDefault()}
                        onClick={() => finishTextEdit(true)}
                      >
                        确定
                      </button>
                    </div>
                  </div>
                </div>
              );
            })(),
            document.body,
          )
        : null}

      <div className="image-editor-hint">
        当前：<strong>{TOOL_META[tool].label}</strong>
        {textEdit
          ? " · Enter 确认，Shift+Enter 换行，Esc 取消"
          : tool === "select"
            ? " · 拖动/缩放对象，双击文字改字，点下方色块可实时改色，Delete 删除，Ctrl+Z 撤销"
            : tool === "step"
              ? " · 点击画布放置自动递增序号 ①②③"
              : tool === "mosaic"
                ? " · 拖拽矩形区域对隐私信息打码"
                : tool === "text"
                  ? keepToolLocked
                    ? " · 连续模式：点击画布连续放置文字，按 Esc 或 V 返回选择工具"
                    : " · 点击画布输入文字，确认后自动切回选择工具可拖动缩放"
                  : keepToolLocked
                    ? " · 连续标注模式已锁定，按 Esc 或 V 返回选择工具"
                    : " · 拖拽绘制，完成后自动切回选择工具（可点底部「连续」锁定）"}
      </div>
    </div>
  );
}
