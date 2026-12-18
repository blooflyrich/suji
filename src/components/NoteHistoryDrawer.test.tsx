import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, test, vi } from "vitest";
import { NoteHistoryDrawer } from "./NoteHistoryDrawer";
import type { NoteSnapshot, NoteSnapshotMeta } from "../features/snapshots/types";

vi.mock("@tauri-apps/api/event", () => ({
  listen: vi.fn(() => Promise.resolve(() => {})),
}));

vi.mock("@tauri-apps/plugin-clipboard-manager", () => ({
  writeText: vi.fn(() => Promise.resolve()),
}));

const sampleMetas: NoteSnapshotMeta[] = [
  {
    snapshotId: "1765540000000_abcd1234_mcp_append",
    noteId: "n1",
    createdAtMs: 1765540000000,
    source: "mcp_append",
    actor: "mcp:antigravity",
    title: "迭代周报",
    category: "工作",
    kind: "markdown",
    tags: ["周报"],
    contentHash: "abc",
    byteSize: 2048,
  },
];

const sampleDetail: NoteSnapshot = {
  ...sampleMetas[0],
  privacy: "",
  content: "# 迭代周报\n旧版本内容",
};

describe("NoteHistoryDrawer", () => {
  test("renders nothing when closed", () => {
    const markup = renderToStaticMarkup(
      <NoteHistoryDrawer
        open={false}
        noteId="n1"
        noteTitle="迭代周报"
        currentContent="# 迭代周报\n最新内容"
        currentCategory="工作"
        currentTags={["周报"]}
        currentKind="markdown"
        onRestored={vi.fn()}
        onClose={vi.fn()}
      />,
    );
    expect(markup).toBe("");
  });

  test("renders empty state when note has no snapshots", () => {
    const markup = renderToStaticMarkup(
      <NoteHistoryDrawer
        open
        noteId="n1"
        noteTitle="迭代周报"
        currentContent="正文"
        currentCategory=""
        currentTags={[]}
        currentKind="markdown"
        initialSnapshots={[]}
        onRestored={vi.fn()}
        onClose={vi.fn()}
      />,
    );

    expect(markup).toContain("历史快照");
    expect(markup).toContain("暂无历史快照");
  });

  test("renders diff comparison and restore controls for selected snapshot", () => {
    const markup = renderToStaticMarkup(
      <NoteHistoryDrawer
        open
        noteId="n1"
        noteTitle="迭代周报（新）"
        currentContent={"# 迭代周报\n当前追加的新段落"}
        currentCategory="工作/复盘"
        currentTags={["周报", "AI整理"]}
        currentKind="markdown"
        initialSnapshots={sampleMetas}
        initialSelectedSnapshot={sampleDetail}
        initialTab="diff"
        onRestored={vi.fn()}
        onClose={vi.fn()}
      />,
    );

    expect(markup).toContain("MCP 追加");
    expect(markup).toContain("mcp:antigravity");
    expect(markup).toContain("标题变更：迭代周报 → 迭代周报（新）");
    expect(markup).toContain("分类变更：工作 → 工作/复盘");
    expect(markup).toContain("印签已变化");
    expect(markup).toContain("旧版本内容");
    expect(markup).toContain("当前追加的新段落");
    expect(markup).toContain("回滚到此版本");
  });

  test("renders full snapshot preview tab", () => {
    const markup = renderToStaticMarkup(
      <NoteHistoryDrawer
        open
        noteId="n1"
        noteTitle="迭代周报"
        currentContent="当前内容"
        currentCategory="工作"
        currentTags={["周报"]}
        currentKind="markdown"
        initialSnapshots={sampleMetas}
        initialSelectedSnapshot={sampleDetail}
        initialTab="preview"
        onRestored={vi.fn()}
        onClose={vi.fn()}
      />,
    );

    expect(markup).toContain("# 迭代周报\n旧版本内容");
    expect(markup).toContain("复制快照正文");
  });
});
