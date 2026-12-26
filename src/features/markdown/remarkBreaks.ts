import type { Break, Node, Parent, PhrasingContent, Root, Text } from "mdast";
import type { Plugin } from "unified";
import { visit } from "unist-util-visit";

export interface RemarkBreaksOptions {
  /** 是否将 HTML `<img>` / `<audio>` 视为块级媒体并剔除紧贴其前后的单个结构性软换行。默认 `true`。 */
  htmlMedia?: boolean;
}

const NEWLINE_RE = /[ \t]*\r?\n/g;
const WHITESPACE_ONLY_RE = /^[ \t]*$/;
const HTML_MEDIA_START_RE = /^<(?:img|audio)\b[^>]*\/?>(?:\s*<\/audio>)?$/i;
const HTML_MEDIA_END_RE =
  /^<img\b[^>]*\/?>$|^<audio\b[^>]*\/>$|^<\/audio>$|^<audio\b[\s\S]*<\/audio>$/i;
const WRAPPER_TYPES = new Set(["link", "linkReference", "strong", "emphasis", "delete"]);

function isWhitespaceText(node: Node | undefined): boolean {
  return node?.type === "text" && WHITESPACE_ONLY_RE.test((node as Text).value);
}

function isBlockMediaNode(
  node: Node | undefined,
  boundary: "before" | "after",
  htmlMedia: boolean,
): boolean {
  if (!node) return false;
  if (node.type === "image" || node.type === "imageReference") return true;
  if (htmlMedia && node.type === "html") {
    const raw = ((node as { value?: unknown }).value as string | undefined)?.trim() ?? "";
    return boundary === "before" ? HTML_MEDIA_START_RE.test(raw) : HTML_MEDIA_END_RE.test(raw);
  }
  if (WRAPPER_TYPES.has(node.type) && "children" in node) {
    const meaningful = ((node as Parent).children as Node[]).filter((c) => !isWhitespaceText(c));
    return (
      meaningful.length > 0 && meaningful.every((c) => isBlockMediaNode(c, boundary, htmlMedia))
    );
  }
  return false;
}

function pruneBreaksAdjacentToBlockMedia(children: Node[], htmlMedia: boolean): void {
  let i = 0;
  while (i < children.length) {
    if (children[i].type !== "break") {
      i += 1;
      continue;
    }

    const breakIndices: number[] = [];
    let j = i;
    while (j < children.length && (children[j].type === "break" || isWhitespaceText(children[j]))) {
      if (children[j].type === "break") breakIndices.push(j);
      j += 1;
    }

    let prevIdx = i - 1;
    while (prevIdx >= 0 && isWhitespaceText(children[prevIdx])) prevIdx -= 1;
    const prevNode = prevIdx >= 0 ? children[prevIdx] : undefined;
    const nextNode = j < children.length ? children[j] : undefined;

    if (
      breakIndices.length > 0 &&
      (isBlockMediaNode(prevNode, "after", htmlMedia) ||
        isBlockMediaNode(nextNode, "before", htmlMedia))
    ) {
      // 仅剔除 1 个结构性换行：单换行彻底归零，连续硬换行保留其余显式空行
      children.splice(breakIndices[0], 1);
      i = j - 1;
    } else {
      i = j;
    }
  }
}

/**
 * 将 Markdown 段落/列表/引用内的单次换行（soft break）转为 `<br />`（hard break）。
 * 解决用户编辑 `1.xxx\n2.xxx\n3.xxx` 时预览区被 CommonMark 合并成同一行的问题，
 * 同时剔除紧贴块级图片/音频前后的单个冗余 `<br />`，消除图文幽灵空行。
 * 必须放在 `remarkAlerts` 之后，避免拆散 `[!NOTE]\n` 提示块标记。
 */
const remarkBreaks: Plugin<[RemarkBreaksOptions?], Root> = (options) => {
  const htmlMedia = options?.htmlMedia ?? true;
  return (tree) => {
    visit(tree, "text", (node: Text, index, parent) => {
      if (!parent || typeof index !== "number") return;
      if (!node.value.includes("\n")) return;

      const parts: PhrasingContent[] = [];
      let lastIndex = 0;
      NEWLINE_RE.lastIndex = 0;

      let match: RegExpExecArray | null;
      while ((match = NEWLINE_RE.exec(node.value)) !== null) {
        if (match.index > lastIndex) {
          parts.push({ type: "text", value: node.value.slice(lastIndex, match.index) });
        }
        parts.push({ type: "break" } satisfies Break);
        lastIndex = match.index + match[0].length;
      }

      if (lastIndex < node.value.length) {
        parts.push({ type: "text", value: node.value.slice(lastIndex) });
      }

      if (parts.length > 0) {
        parent.children.splice(index, 1, ...(parts as typeof parent.children));
        return index + parts.length;
      }
      return undefined;
    });

    visit(tree, (node) => {
      if (!("children" in node) || !Array.isArray(node.children)) return;
      if (!node.children.some((child) => child.type === "break")) return;
      pruneBreaksAdjacentToBlockMedia(node.children, htmlMedia);
    });
  };
};

export default remarkBreaks;
