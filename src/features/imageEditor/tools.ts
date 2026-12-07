/**
 * 图片编辑器工具状态机（需求 3.3，用户特别强调的交互模型）。
 *
 * 纯函数模块，不依赖 Konva / DOM，可独立单测。核心规则：
 * 1. 工具栏第一个工具是「选择/指针」，且为默认工具；
 * 2. 选择工具下：左键点选对象、拖动移动（不落笔）、控制点缩放旋转、Delete 删除、Shift 多选、拖空白框选；
 * 3. 只有主动切到绘制类工具（画笔/箭头/矩形/椭圆/文字）后左键才落笔；
 * 4. 每次绘制完成，工具自动切回选择工具（避免接着想拖动却误放置）；
 * 5. Esc 回到选择工具；
 * 6. 绝不允许"左键永远在点选放置、画出来的东西拖不动"。
 */

export type EditorTool =
  | "select" // 选择/指针（默认）
  | "brush" // 画笔（涂鸦/手绘）
  | "highlighter" // 荧光笔（半透明宽笔触高亮重点）
  | "arrow" // 箭头标注
  | "rect" // 矩形框
  | "ellipse" // 椭圆框
  | "text" // 文字标签
  | "step" // 序号标 ①②③（步骤/要点批注）
  | "mosaic"; // 马赛克遮挡（打码隐私信息）

/** 工具栏顺序：选择工具永远排第一且为默认。 */
export const TOOL_ORDER: readonly EditorTool[] = [
  "select",
  "brush",
  "highlighter",
  "arrow",
  "rect",
  "ellipse",
  "text",
  "step",
  "mosaic",
] as const;

export const TOOL_USAGE_STORAGE_KEY = "suji_image_editor_tool_usage_v1";

export type ToolUsageCounts = Partial<Record<Exclude<EditorTool, "select">, number>>;

/** 返回按使用频率降序排列的工具顺序：「选择」永远排第 1，其余同频次保持默认顺序。 */
export function getOrderedTools(usage: ToolUsageCounts): EditorTool[] {
  const drawingTools = TOOL_ORDER.filter((t): t is Exclude<EditorTool, "select"> => t !== "select");
  const defaultRank = new Map<EditorTool, number>(TOOL_ORDER.map((t, idx) => [t, idx]));
  drawingTools.sort((a, b) => {
    const ca = Math.max(0, Number(usage[a]) || 0);
    const cb = Math.max(0, Number(usage[b]) || 0);
    if (cb !== ca) return cb - ca;
    return (defaultRank.get(a) ?? 0) - (defaultRank.get(b) ?? 0);
  });
  return ["select", ...drawingTools];
}

/** 仅在实际完成一次绘制/放置时累加绘制工具频次；忽略「选择」。 */
export function incrementToolUsage(usage: ToolUsageCounts, tool: EditorTool): ToolUsageCounts {
  if (tool === "select") return usage;
  const prev = Math.max(0, Number(usage[tool]) || 0);
  return { ...usage, [tool]: prev + 1 };
}

export function loadToolUsage(): ToolUsageCounts {
  try {
    if (typeof localStorage === "undefined") return {};
    const raw = localStorage.getItem(TOOL_USAGE_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return {};
    const clean: ToolUsageCounts = {};
    for (const tool of TOOL_ORDER) {
      if (tool === "select") continue;
      const val = (parsed as Record<string, unknown>)[tool];
      if (typeof val === "number" && Number.isFinite(val) && val > 0) {
        clean[tool] = Math.floor(val);
      }
    }
    return clean;
  } catch {
    return {};
  }
}

export function saveToolUsage(usage: ToolUsageCounts): void {
  try {
    if (typeof localStorage === "undefined") return;
    localStorage.setItem(TOOL_USAGE_STORAGE_KEY, JSON.stringify(usage));
  } catch {
    // 无痕或受限环境下忽略 localStorage 异常
  }
}

/** 计算下一个自动递增的序号标数字（取已有最大序号 + 1）。 */
export function nextStepNumber(existingNumbers: readonly number[]): number {
  let max = 0;
  for (const n of existingNumbers) {
    if (Number.isFinite(n) && n > max) max = Math.floor(n);
  }
  return max + 1;
}

export const DEFAULT_TOOL: EditorTool = "select";

/** 是否为绘制类工具（落笔/放置模式），只有这些工具下左键才新建对象。 */
export function isDrawingTool(tool: EditorTool): boolean {
  return tool !== "select";
}

/** 处理"选择工具"下的对象点击：结合 Shift 决定是追加多选还是单选。 */
export function applyObjectSelection(
  current: ReadonlySet<string>,
  objectId: string,
  shiftKey: boolean,
): Set<string> {
  const next = new Set(shiftKey ? current : []);
  if (shiftKey && next.has(objectId)) {
    // Shift + 已选中对象 → 取消选择
    next.delete(objectId);
  } else {
    next.add(objectId);
  }
  return next;
}

/**
 * 绘制完成后的工具切换：自动回到选择工具。
 * 这样绘制出的对象立即可被左键选中/拖动，不会出现"画完拖不动"。
 */
export function toolAfterDraw(_tool: EditorTool): EditorTool {
  return DEFAULT_TOOL;
}

/** Esc 键：无条件回到选择工具。 */
export function toolAfterEscape(_tool: EditorTool): EditorTool {
  return DEFAULT_TOOL;
}

/** Delete/Backspace：从选中集合删除对象，返回剩余对象 id 列表。 */
export function deleteSelected(allIds: readonly string[], selected: ReadonlySet<string>): string[] {
  return allIds.filter((id) => !selected.has(id));
}

/** 框选（拖动空白区域）：落在矩形内的对象被选中，Shift 时追加。 */
export interface Point {
  x: number;
  y: number;
}
export interface Rect {
  x: number;
  y: number;
  width: number;
  height: number;
}
export interface BoundingBox {
  id: string;
  box: Rect;
}

export function marqueeSelect(
  boxes: readonly BoundingBox[],
  marquee: Rect,
  shiftKey: boolean,
  current: ReadonlySet<string> = new Set(),
): Set<string> {
  const x1 = Math.min(marquee.x, marquee.x + marquee.width);
  const x2 = Math.max(marquee.x, marquee.x + marquee.width);
  const y1 = Math.min(marquee.y, marquee.y + marquee.height);
  const y2 = Math.max(marquee.y, marquee.y + marquee.height);
  const hit = new Set<string>(shiftKey ? current : []);
  for (const { id, box } of boxes) {
    const bx1 = Math.min(box.x, box.x + box.width);
    const bx2 = Math.max(box.x, box.x + box.width);
    const by1 = Math.min(box.y, box.y + box.height);
    const by2 = Math.max(box.y, box.y + box.height);
    // 相交即选中（宽松命中，符合画布框选手感）
    if (bx1 <= x2 && bx2 >= x1 && by1 <= y2 && by2 >= y1) {
      hit.add(id);
    }
  }
  return hit;
}

/** 判断一次鼠标按下是否应当"落笔新建对象"。选择工具下永远为 false。 */
export function shouldStartDrawing(tool: EditorTool, isEmptyArea: boolean): boolean {
  return isDrawingTool(tool) && isEmptyArea;
}

/**
 * 撤销/重做历史（纯函数，不依赖 DOM / Konva）。
 *
 * 快照就是对象数组本身：`present` 为当前画布内容，`past` 保存此前状态，
 * `future` 保存被撤销掉的状态。任何"新建 / 删除 / 移动 / 缩放 / 改文字"
 * 都必须经 `commitHistory` 才能进入历史，避免部分操作可撤销、部分不可撤销。
 */
export interface History<T> {
  past: T[];
  present: T;
  future: T[];
}

/** 最多保留 50 步，避免长会话里无限增长。 */
export const HISTORY_LIMIT = 50;

export function createHistory<T>(present: T): History<T> {
  return { past: [], present, future: [] };
}

function sameSnapshot<T>(a: T, b: T): boolean {
  // 对象数组规模很小（几十个标注），JSON 比较足够且不用引入结构共享依赖。
  return JSON.stringify(a) === JSON.stringify(b);
}

/** 提交一个新快照；内容未变时不产生历史记录，也不清空 redo 栈。 */
export function commitHistory<T>(history: History<T>, next: T): History<T> {
  if (sameSnapshot(history.present, next)) return history;
  return {
    past: [...history.past, history.present].slice(-HISTORY_LIMIT),
    present: next,
    future: [],
  };
}

export function canUndo<T>(history: History<T>): boolean {
  return history.past.length > 0;
}

export function canRedo<T>(history: History<T>): boolean {
  return history.future.length > 0;
}

export function undoHistory<T>(history: History<T>): History<T> {
  if (!canUndo(history)) return history;
  return {
    past: history.past.slice(0, -1),
    present: history.past[history.past.length - 1],
    future: [history.present, ...history.future],
  };
}

export function redoHistory<T>(history: History<T>): History<T> {
  if (!canRedo(history)) return history;
  return {
    past: [...history.past, history.present].slice(-HISTORY_LIMIT),
    present: history.future[0],
    future: history.future.slice(1),
  };
}
