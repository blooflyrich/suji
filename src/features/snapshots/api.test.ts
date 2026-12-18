import { invoke } from "@tauri-apps/api/core";
import { beforeEach, describe, expect, test, vi } from "vitest";
import { getNoteContextMenuItems } from "../notes/noteContextMenu";
import type { Note } from "../notes/types";
import { getNoteSnapshot, listNoteSnapshots, restoreNoteSnapshot } from "./api";
import {
  computeSnapshotMetaChanges,
  diffLines,
  normalizeSnapshotContentForDisplay,
  snapshotSourceLabelKey,
} from "./diff";
import type { NoteSnapshot, NoteSnapshotMeta } from "./types";

vi.mock("@tauri-apps/api/core", () => ({
  invoke: vi.fn(),
}));

const mockedInvoke = vi.mocked(invoke);

describe("snapshots api and diff utilities", () => {
  beforeEach(() => {
    mockedInvoke.mockReset();
  });

  test("invokes snapshots_list, snapshots_get, and snapshots_restore", async () => {
    const metas: NoteSnapshotMeta[] = [
      {
        snapshotId: "1765540000000_abcd1234_mcp_append",
        noteId: "n1",
        createdAtMs: 1765540000000,
        source: "mcp_append",
        actor: "mcp:antigravity",
        title: "周报",
        category: "工作",
        kind: "markdown",
        tags: ["周报"],
        contentHash: "hash",
        byteSize: 128,
      },
    ];
    mockedInvoke.mockResolvedValueOnce(metas);
    await expect(listNoteSnapshots("n1")).resolves.toBe(metas);
    expect(mockedInvoke).toHaveBeenLastCalledWith("snapshots_list", { noteId: "n1" });

    const detail: NoteSnapshot = {
      ...metas[0],
      privacy: "",
      content: "第一行\n第二行",
    };
    mockedInvoke.mockResolvedValueOnce(detail);
    await expect(getNoteSnapshot("n1", metas[0].snapshotId)).resolves.toBe(detail);
    expect(mockedInvoke).toHaveBeenLastCalledWith("snapshots_get", {
      noteId: "n1",
      snapshotId: metas[0].snapshotId,
    });

    const restored: Note = {
      id: "n1",
      title: "周报",
      fileName: "n1.md",
      category: "工作",
      createdAt: "2026-12-12T10:00:00Z",
      updatedAt: "2026-12-13T10:00:00Z",
      wordCount: 5,
      content: "第一行\n第二行",
      kind: "markdown",
      tags: ["周报"],
      privacy: "",
    };
    mockedInvoke.mockResolvedValueOnce(restored);
    await expect(restoreNoteSnapshot("n1", metas[0].snapshotId)).resolves.toBe(restored);
    expect(mockedInvoke).toHaveBeenLastCalledWith("snapshots_restore", {
      noteId: "n1",
      snapshotId: metas[0].snapshotId,
    });
  });

  test("computes line diffs and normalizes plain HTML for display", () => {
    const identical = diffLines("alpha\nbeta", "alpha\nbeta");
    expect(identical.identical).toBe(true);
    expect(identical.addedCount).toBe(0);
    expect(identical.removedCount).toBe(0);

    const changed = diffLines("alpha\nold-line\ngamma", "alpha\nnew-line\ngamma\nextra");
    expect(changed.identical).toBe(false);
    expect(changed.addedCount).toBe(1);
    expect(changed.removedCount).toBe(2);
    expect(changed.lines.some((l) => l.kind === "added" && l.text === "old-line")).toBe(true);
    expect(changed.lines.some((l) => l.kind === "removed" && l.text === "new-line")).toBe(true);

    const plainNormalized = normalizeSnapshotContentForDisplay(
      '<p>第一段 &amp; 示例</p><img src="images/n1/a.png"><div><ul><li>条目一</li></ul></div>',
      "plain",
    );
    expect(plainNormalized).toContain("第一段 & 示例");
    expect(plainNormalized).toContain("[图片]");
    expect(plainNormalized).toContain("• 条目一");
  });

  test("compares snapshot metadata and maps source keys", () => {
    expect(
      computeSnapshotMetaChanges(
        { title: "旧标题", category: "工作", tags: ["a", "b"] },
        { title: "新标题", category: "生活", tags: ["b", "a"] },
      ),
    ).toEqual({
      titleChanged: true,
      categoryChanged: true,
      tagsChanged: false,
    });

    expect(snapshotSourceLabelKey("mcp_append").key).toBe("snapshots.sourceMcpAppend");
    expect(snapshotSourceLabelKey("pre_restore").key).toBe("snapshots.sourcePreRestore");
    expect(snapshotSourceLabelKey("custom").key).toBe("snapshots.sourceUnknown");

    const menuActions = getNoteContextMenuItems(undefined, false, "").map((i) => i.action);
    expect(menuActions).toContain("history");
  });
});
