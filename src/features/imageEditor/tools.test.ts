import { describe, expect, it } from "vitest";
import {
  DEFAULT_TOOL,
  TOOL_ORDER,
  TOOL_USAGE_STORAGE_KEY,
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
  shouldStartDrawing,
  toolAfterDraw,
  toolAfterEscape,
  undoHistory,
  HISTORY_LIMIT,
} from "./tools";

describe("工具状态机（需求 3.3）", () => {
  it("选择工具排第一且为默认", () => {
    expect(TOOL_ORDER[0]).toBe("select");
    expect(DEFAULT_TOOL).toBe("select");
  });

  it("只有绘制工具左键才落笔，选择工具永不落笔", () => {
    expect(isDrawingTool("select")).toBe(false);
    for (const tool of [
      "brush",
      "highlighter",
      "arrow",
      "rect",
      "ellipse",
      "text",
      "step",
      "mosaic",
    ] as const) {
      expect(isDrawingTool(tool)).toBe(true);
    }
    expect(shouldStartDrawing("select", true)).toBe(false);
    expect(shouldStartDrawing("brush", true)).toBe(true);
    expect(nextStepNumber([])).toBe(1);
    expect(nextStepNumber([1, 2, 4])).toBe(5);
  });

  it("选择工具下点选对象：普通点击单选，Shift 追加/取消", () => {
    expect(applyObjectSelection(new Set(), "a", false)).toEqual(new Set(["a"]));
    const withA = new Set(["a"]);
    expect(applyObjectSelection(withA, "b", true)).toEqual(new Set(["a", "b"]));
    expect(applyObjectSelection(new Set(["a", "b"]), "a", true)).toEqual(new Set(["b"]));
    expect(applyObjectSelection(new Set(["a", "b"]), "a", false)).toEqual(new Set(["a"]));
  });

  it("每次绘制完成自动切回选择工具（关键体验）", () => {
    for (const tool of ["brush", "arrow", "rect", "ellipse", "text"] as const) {
      expect(toolAfterDraw(tool)).toBe("select");
    }
  });

  it("Esc 无条件回到选择工具", () => {
    for (const tool of TOOL_ORDER) {
      expect(toolAfterEscape(tool)).toBe("select");
    }
  });

  it("Delete 只删除选中对象，保留其余", () => {
    const all = ["a", "b", "c"];
    expect(deleteSelected(all, new Set(["b"]))).toEqual(["a", "c"]);
    expect(deleteSelected(all, new Set(["a", "c"]))).toEqual(["b"]);
    expect(deleteSelected(all, new Set())).toEqual(all);
  });

  it("框选命中相交对象，支持负向拖拽（从右下往左上）", () => {
    const boxes = [
      { id: "in", box: { x: 10, y: 10, width: 20, height: 20 } },
      { id: "out", box: { x: 200, y: 200, width: 20, height: 20 } },
    ];
    expect(marqueeSelect(boxes, { x: 0, y: 0, width: 50, height: 50 }, false)).toEqual(
      new Set(["in"]),
    );
    // 负向框选：起点 (60,60) 拖到 (0,0)
    expect(marqueeSelect(boxes, { x: 60, y: 60, width: -60, height: -60 }, false)).toEqual(
      new Set(["in"]),
    );
    // Shift 框选在已有选集基础上追加
    expect(
      marqueeSelect(boxes, { x: 0, y: 0, width: 50, height: 50 }, true, new Set(["existing"])),
    ).toEqual(new Set(["existing", "in"]));
  });
});

describe("撤销 / 重做历史", () => {
  const a = [{ id: "a" }];
  const ab = [{ id: "a" }, { id: "b" }];

  it("初始状态无可撤销/可重做", () => {
    const h = createHistory(a);
    expect(canUndo(h)).toBe(false);
    expect(canRedo(h)).toBe(false);
    expect(h.present).toBe(a);
  });

  it("提交后逐步撤销，再逐步重做，内容完全一致", () => {
    let h = commitHistory(createHistory(a), ab);
    expect(canUndo(h)).toBe(true);
    expect(h.present).toEqual(ab);
    h = undoHistory(h);
    expect(h.present).toEqual(a);
    expect(canRedo(h)).toBe(true);
    h = redoHistory(h);
    expect(h.present).toEqual(ab);
    expect(canRedo(h)).toBe(false);
  });

  it("撤销后产生新提交会清空 redo 栈（分支不残留）", () => {
    let h = commitHistory(createHistory(a), ab);
    h = undoHistory(h);
    h = commitHistory(h, [{ id: "c" }]);
    expect(canRedo(h)).toBe(false);
    expect(undoHistory(h).present).toEqual(a);
  });

  it("内容未变的提交不产生空快照，也不清空 redo 栈", () => {
    const h0 = commitHistory(createHistory(a), ab);
    const undone = undoHistory(h0);
    const again = commitHistory(undone, [...a]);
    expect(again).toBe(undone);
    expect(canRedo(again)).toBe(true);
  });

  it("边界：空栈撤销/重做是幂等的，历史不超过上限", () => {
    const empty = createHistory(a);
    expect(undoHistory(empty)).toBe(empty);
    expect(redoHistory(empty)).toBe(empty);
    let h = createHistory<number[]>([]);
    for (let i = 1; i <= HISTORY_LIMIT + 10; i += 1) {
      h = commitHistory(h, [i]);
    }
    expect(h.past.length).toBe(HISTORY_LIMIT);
  });
});

describe("工具栏按使用频率自动调整", () => {
  it("「选择」永远固定在第一位，其余按频次降序且同频次维持默认顺序", () => {
    expect(getOrderedTools({})).toEqual([...TOOL_ORDER]);
    const ordered = getOrderedTools({ mosaic: 5, text: 5, arrow: 2 });
    expect(ordered[0]).toBe("select");
    expect(ordered.slice(1, 4)).toEqual(["text", "mosaic", "arrow"]);
    expect(ordered.slice(4)).toEqual(["brush", "highlighter", "rect", "ellipse", "step"]);
  });

  it("选择工具不计次，绘制工具正常累加并支持本地持久化与损坏数据容错", () => {
    const u0 = incrementToolUsage({}, "select");
    expect(u0).toEqual({});
    const u1 = incrementToolUsage(incrementToolUsage(u0, "rect"), "rect");
    expect(u1.rect).toBe(2);

    const store = new Map<string, string>();
    Object.defineProperty(globalThis, "localStorage", {
      configurable: true,
      value: {
        getItem: (k: string) => store.get(k) ?? null,
        setItem: (k: string, v: string) => {
          store.set(k, v);
        },
      },
    });
    saveToolUsage(u1);
    expect(loadToolUsage()).toEqual({ rect: 2 });

    store.set(TOOL_USAGE_STORAGE_KEY, "{bad-json");
    expect(loadToolUsage()).toEqual({});
  });
});
