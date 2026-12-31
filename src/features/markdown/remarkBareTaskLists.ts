import type { ListItem, Root } from "mdast";
import type { Plugin } from "unified";
import { visit } from "unist-util-visit";

const BARE_TASK_TEXT_RE = /^\[([ xX])\]$/;
const VALID_NEXT_NODE_TYPES = new Set(["image", "imageReference", "html", "break"]);

/**
 * 补齐 GFM `remark-gfm` 无法识别裸待办标记的边界：
 * - `- [ ]\n\n![](...)`（空段落后另起图片）
 * - `- [ ]![](...)`（标记紧贴图片无空格）
 * - `- [ ]`（孤立空待办）
 * 将其归一化为标准 `listItem.checked` 并剔除 `[ ]` 字面文本及紧随的单次软换行，
 * 避免预览退化为 `• [ ]` 圆点列表。必须置于 `remarkGfm` 之后、`remarkAlerts` / `remarkBreaks` 之前。
 */
const remarkBareTaskLists: Plugin<[], Root> = () => (tree) => {
  visit(tree, "listItem", (node: ListItem) => {
    if (node.checked != null) return;
    const firstBlock = node.children[0];
    if (!firstBlock || firstBlock.type !== "paragraph") return;
    const firstInline = firstBlock.children[0];
    if (!firstInline || firstInline.type !== "text") return;
    const match = firstInline.value.match(BARE_TASK_TEXT_RE);
    if (!match) return;

    const nextInline = firstBlock.children[1];
    if (nextInline && !VALID_NEXT_NODE_TYPES.has(nextInline.type)) return;

    node.checked = match[1].toLowerCase() === "x";
    firstBlock.children.shift();
    if (firstBlock.children[0]?.type === "break") {
      firstBlock.children.shift();
    }
    if (firstBlock.children.length === 0) {
      node.children.shift();
    }
  });
};

export default remarkBareTaskLists;
