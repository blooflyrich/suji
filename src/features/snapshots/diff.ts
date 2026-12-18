export type SnapshotDiffKind = "same" | "added" | "removed";

export interface SnapshotDiffLine {
  kind: SnapshotDiffKind;
  text: string;
  oldLine?: number;
  newLine?: number;
}

export interface SnapshotDiffResult {
  lines: SnapshotDiffLine[];
  addedCount: number;
  removedCount: number;
  identical: boolean;
}

export interface SnapshotMetaComparison {
  titleChanged: boolean;
  categoryChanged: boolean;
  tagsChanged: boolean;
}

const MAX_LCS_MATRIX_CELLS = 220_000;

export function normalizeSnapshotContentForDisplay(content: string, kind: string): string {
  const normalizedNewlines = content.replace(/\r\n?/g, "\n");
  if (kind !== "plain") {
    return normalizedNewlines;
  }

  // 普通笔记存储态为轻量 HTML，转为可读行文本方便与当前笔记做行级对比与预览
  return normalizedNewlines
    .replace(/<img\b[^>]*>/gi, "\n[图片]\n")
    .replace(/<audio\b[^>]*>[\s\S]*?<\/audio>/gi, "\n[录音]\n")
    .replace(/<hr\b[^>]*\/?>/gi, "\n---\n")
    .replace(/<br\s*\/?>/gi, "\n")
    .replace(/<\/(?:p|div|li|h[1-6]|blockquote|tr)>/gi, "\n")
    .replace(/<li\b[^>]*>/gi, "• ")
    .replace(/<[^>]+>/g, "")
    .replace(/&nbsp;|&#160;/gi, " ")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&amp;/gi, "&")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

function splitLinesForDiff(text: string): string[] {
  const clean = text.replace(/\r\n?/g, "\n");
  if (clean === "") return [];
  return clean.split("\n");
}

function fallbackTrimmedDiff(snapshotLines: string[], currentLines: string[]): SnapshotDiffResult {
  let prefix = 0;
  while (
    prefix < snapshotLines.length &&
    prefix < currentLines.length &&
    snapshotLines[prefix] === currentLines[prefix]
  ) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < snapshotLines.length - prefix &&
    suffix < currentLines.length - prefix &&
    snapshotLines[snapshotLines.length - 1 - suffix] ===
      currentLines[currentLines.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const lines: SnapshotDiffLine[] = [];
  for (let i = 0; i < prefix; i += 1) {
    lines.push({ kind: "same", text: snapshotLines[i], oldLine: i + 1, newLine: i + 1 });
  }
  const removedEnd = currentLines.length - suffix;
  for (let i = prefix; i < removedEnd; i += 1) {
    lines.push({ kind: "removed", text: currentLines[i], oldLine: i + 1 });
  }
  const addedEnd = snapshotLines.length - suffix;
  for (let i = prefix; i < addedEnd; i += 1) {
    lines.push({ kind: "added", text: snapshotLines[i], newLine: i + 1 });
  }
  for (let i = 0; i < suffix; i += 1) {
    const curIdx = currentLines.length - suffix + i;
    const snapIdx = snapshotLines.length - suffix + i;
    lines.push({
      kind: "same",
      text: snapshotLines[snapIdx],
      oldLine: curIdx + 1,
      newLine: snapIdx + 1,
    });
  }

  const addedCount = Math.max(0, addedEnd - prefix);
  const removedCount = Math.max(0, removedEnd - prefix);
  return {
    lines,
    addedCount,
    removedCount,
    identical: addedCount === 0 && removedCount === 0,
  };
}

/**
 * 对比「快照版本（target/new）」相对于「当前版本（base/old）」的差异：
 * - `removed`: 当前版本有、快照中没有的行（若回滚将被还原/移除）；
 * - `added`: 快照中保留、当前版本没有的行（若回滚将被恢复回来）。
 */
export function diffLines(snapshotText: string, currentText: string): SnapshotDiffResult {
  const snapLines = splitLinesForDiff(snapshotText);
  const curLines = splitLinesForDiff(currentText);

  if (snapLines.length === 0 && curLines.length === 0) {
    return { lines: [], addedCount: 0, removedCount: 0, identical: true };
  }

  if ((curLines.length + 1) * (snapLines.length + 1) > MAX_LCS_MATRIX_CELLS) {
    return fallbackTrimmedDiff(snapLines, curLines);
  }

  const rows = curLines.length;
  const cols = snapLines.length;
  const dp = new Int32Array((rows + 1) * (cols + 1));
  const stride = cols + 1;

  for (let i = rows - 1; i >= 0; i -= 1) {
    for (let j = cols - 1; j >= 0; j -= 1) {
      if (curLines[i] === snapLines[j]) {
        dp[i * stride + j] = dp[(i + 1) * stride + (j + 1)] + 1;
      } else {
        const down = dp[(i + 1) * stride + j];
        const right = dp[i * stride + (j + 1)];
        dp[i * stride + j] = down >= right ? down : right;
      }
    }
  }

  const lines: SnapshotDiffLine[] = [];
  let i = 0;
  let j = 0;
  let addedCount = 0;
  let removedCount = 0;

  while (i < rows && j < cols) {
    if (curLines[i] === snapLines[j]) {
      lines.push({ kind: "same", text: curLines[i], oldLine: i + 1, newLine: j + 1 });
      i += 1;
      j += 1;
    } else if (dp[(i + 1) * stride + j] >= dp[i * stride + (j + 1)]) {
      lines.push({ kind: "removed", text: curLines[i], oldLine: i + 1 });
      removedCount += 1;
      i += 1;
    } else {
      lines.push({ kind: "added", text: snapLines[j], newLine: j + 1 });
      addedCount += 1;
      j += 1;
    }
  }

  while (i < rows) {
    lines.push({ kind: "removed", text: curLines[i], oldLine: i + 1 });
    removedCount += 1;
    i += 1;
  }

  while (j < cols) {
    lines.push({ kind: "added", text: snapLines[j], newLine: j + 1 });
    addedCount += 1;
    j += 1;
  }

  return {
    lines,
    addedCount,
    removedCount,
    identical: addedCount === 0 && removedCount === 0,
  };
}

export function computeSnapshotMetaChanges(
  snapshot: { title: string; category: string; tags: string[] },
  current: { title: string; category: string; tags: string[] },
): SnapshotMetaComparison {
  const titleChanged = snapshot.title.trim() !== current.title.trim();
  const categoryChanged = snapshot.category.trim() !== current.category.trim();
  const snapTags = [...snapshot.tags].sort();
  const curTags = [...current.tags].sort();
  const tagsChanged =
    snapTags.length !== curTags.length || snapTags.some((tag, idx) => tag !== curTags[idx]);
  return { titleChanged, categoryChanged, tagsChanged };
}

export function snapshotSourceLabelKey(source: string): {
  key:
    | "snapshots.sourceMcpAppend"
    | "snapshots.sourceMcpTags"
    | "snapshots.sourceMcpTodo"
    | "snapshots.sourcePreRestore"
    | "snapshots.sourceManual"
    | "snapshots.sourceUnknown";
  defaultValue: string;
} {
  switch (source) {
    case "mcp_append":
      return { key: "snapshots.sourceMcpAppend", defaultValue: "MCP 追加" };
    case "mcp_tags":
      return { key: "snapshots.sourceMcpTags", defaultValue: "MCP 印签" };
    case "mcp_todo":
      return { key: "snapshots.sourceMcpTodo", defaultValue: "MCP 待办" };
    case "pre_restore":
      return { key: "snapshots.sourcePreRestore", defaultValue: "回滚前备份" };
    case "manual":
      return { key: "snapshots.sourceManual", defaultValue: "手动快照" };
    default:
      return { key: "snapshots.sourceUnknown", defaultValue: "本地快照" };
  }
}
