import { t, type TFunction } from "i18next";
import type { Note, NoteMetadata } from "./types";

/**
 * 与 Rust `services/notes.rs::sync_plain_text()` 保持一致的纯文本提取：
 * 剥掉 HTML 标签、把 Markdown 图片 `![alt](url)` 换成 `[图片]`、去掉反引号、
 * 把换行与连续空白折叠成单个空格。
 *
 * 前后端必须用同一套规则：列表摘要在 `metadataFromNote()` 里由正文重算，
 * 若前端直接截取正文，点开笔记时 `[图片]` 就会跳回 `![](images/...)` 代码。
 */
function plainTextFromContent(content: string): string {
  const out: string[] = [];
  const chars = Array.from(content);
  let index = 0;
  let inHtmlTag = false;
  const pushSpace = () => {
    if (out.length > 0 && out[out.length - 1] !== " ") out.push(" ");
  };

  while (index < chars.length) {
    const ch = chars[index++];
    if (inHtmlTag) {
      if (ch === ">") inHtmlTag = false;
      continue;
    }
    if (ch === "<") {
      inHtmlTag = true;
      continue;
    }
    if (ch === "!" && chars[index] === "[") {
      index += 1;
      let brackets = 1;
      while (index < chars.length && brackets > 0) {
        const c = chars[index++];
        if (c === "[") brackets += 1;
        else if (c === "]") brackets -= 1;
      }
      if (chars[index] === "(") {
        index += 1;
        let parens = 1;
        while (index < chars.length && parens > 0) {
          const c = chars[index++];
          if (c === "(") parens += 1;
          else if (c === ")") parens -= 1;
        }
      }
      pushSpace();
      out.push("[图片]");
      pushSpace();
      continue;
    }
    if (ch === "`") continue;
    if (ch === "\n" || ch === "\r" || /\s/u.test(ch)) {
      pushSpace();
      continue;
    }
    out.push(ch);
  }

  return out
    .join("")
    .replace(/&nbsp;/gu, " ")
    .replace(/&lt;/gu, "<")
    .replace(/&gt;/gu, ">")
    .replace(/&amp;/gu, "&");
}

function compact(text: string): string {
  return text.split(/\s+/u).filter(Boolean).join(" ");
}

/** 由正文生成摘要，结果必须与后端 `preview()` 一致。 */
export function buildPreview(content: string): string {
  return Array.from(compact(plainTextFromContent(content)))
    .slice(0, 80)
    .join("");
}

/**
 * 渲染列表摘要前的最后一道兜底：即使 metadata.json 被旧版/其它程序写进
 * `![](images/...)`、`<img>` 或 HTML 标签，也一律显示成 `[图片]` 或纯文本。
 * 末尾被截断（`![](images/xxx` 没有右括号）的图片代码同样能识别。
 */
export function displayPreview(preview: string): string {
  if (!preview) return "";
  const cleaned = preview
    .replace(/!\[[^\]]*\]\([^)]*\)/gu, " [图片] ")
    .replace(/!\[[^\]]*\]\([^)]*$/gu, " [图片] ")
    .replace(/<img\b[^>]*>/giu, " [图片] ")
    .replace(/<[^>\n]*>/gu, " ")
    .replace(/&nbsp;/gu, " ")
    .replace(/&lt;/gu, "<")
    .replace(/&gt;/gu, ">")
    .replace(/&amp;/gu, "&");
  return compact(cleaned);
}

export function getDisplayTitle(
  note: Pick<NoteMetadata, "title" | "preview" | "privacy">,
  translate: TFunction = t,
): string {
  const title = note.title.trim();
  if (title) return title;

  if (note.privacy === "masked") {
    return translate("common.privateNote", { defaultValue: "私密笔记" });
  }

  const preview = displayPreview(note.preview);
  if (preview) return Array.from(preview).slice(0, 20).join("");

  return translate("common.untitledNote", { defaultValue: "无标题笔记" });
}

export function countNoteChars(content: string): number {
  let count = 0;
  for (const ch of content) {
    if (!/\s/.test(ch)) count++;
  }
  return count;
}

/**
 * v1.6.0：从 Markdown 或 HTML 富文本正文中按出现顺序提取全部图片引用（供灯箱画廊与列表封面缩略图复用）。
 */
export function extractAllImageSrcs(content: string): string[] {
  if (!content) return [];
  const results: string[] = [];
  const tokenRe = /!\[[^\]]*\]\(([^)\s]+)(?:\s+[^)]*)?\)|<img\b[^>]*>/giu;
  const attrRe =
    /(?:^|\s)(data-floral-src|data-floral-image|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/giu;

  let match: RegExpExecArray | null;
  while ((match = tokenRe.exec(content)) !== null) {
    let raw = "";
    if (match[1]) {
      raw = match[1].trim().replace(/^<|>$/g, "");
    } else {
      const tag = match[0];
      const attrs = new Map<string, string>();
      attrRe.lastIndex = 0;
      let am: RegExpExecArray | null;
      while ((am = attrRe.exec(tag)) !== null) {
        const key = am[1].toLowerCase();
        const val = (am[2] ?? am[3] ?? am[4] ?? "").trim();
        if (val && !attrs.has(key)) attrs.set(key, val);
      }
      raw =
        attrs.get("data-floral-src") ?? attrs.get("data-floral-image") ?? attrs.get("src") ?? "";
    }
    if (!raw) continue;
    const lower = raw.toLowerCase();
    if (
      lower.startsWith("images/") ||
      lower.startsWith("/images/") ||
      lower.startsWith("attachments/") ||
      lower.startsWith("/attachments/") ||
      lower.startsWith("data:image/") ||
      lower.startsWith("http://") ||
      lower.startsWith("https://")
    ) {
      results.push(raw);
    }
  }
  return results;
}

export const LEADING_COVER_CHAR_LIMIT = 30;
export const TALL_PORTRAIT_COVER_ASPECT = 0.72;

export function isTallPortraitAspect(aspect: number | null | undefined): boolean {
  return (
    typeof aspect === "number" &&
    Number.isFinite(aspect) &&
    aspect > 0 &&
    aspect < TALL_PORTRAIT_COVER_ASPECT
  );
}

const LEADING_IMG_TOKEN_RE = /!\[[^\]]*\]\(([^)\s]+)(?:\s+[^)]*)?\)|<img\b[^>]*>/iu;

/**
 * 1:1 对齐 Rust `extract_cover_meta` 与 Android `CoverMetaCache.isLeadingCoverInContent`：
 * 仅当首张有效图片前实际非空白文字 ≤ 30 字（自动跳过与笔记标题重复的首行）时返回 true。
 */
export function isLeadingCoverInContent(rawContent: string, noteTitle = ""): boolean {
  if (!rawContent || !rawContent.trim()) return false;
  const srcs = extractAllImageSrcs(rawContent);
  if (srcs.length === 0) return false;
  const firstSrc = srcs[0];
  let searchFrom = 0;
  let matchOffset = -1;
  while (searchFrom < rawContent.length) {
    const slice = rawContent.slice(searchFrom);
    const m = LEADING_IMG_TOKEN_RE.exec(slice);
    if (!m) break;
    const hitOffset = searchFrom + m.index;
    const token = m[0];
    if (token.includes(firstSrc) || extractAllImageSrcs(token).length > 0) {
      matchOffset = hitOffset;
      break;
    }
    searchFrom = hitOffset + Math.max(1, token.length);
  }
  if (matchOffset < 0) return false;

  const prefix = rawContent.slice(0, matchOffset);
  const cleanTitle = noteTitle.trim();
  const lines = prefix
    .replace(/<\/?(?:div|p|br|li|h[1-6])\b[^>]*>/giu, "\n")
    .replace(/<[^>]+>/gu, " ")
    .replace(/&nbsp;/gu, " ")
    .replace(/&lt;/gu, "<")
    .replace(/&gt;/gu, ">")
    .replace(/&amp;/gu, "&")
    .split(/\r?\n/u)
    .map((line) =>
      line
        .trim()
        .replace(/^[#>*\-+\s`]+/u, "")
        .trim(),
    )
    .filter(Boolean);

  const effectiveLines =
    cleanTitle && lines[0]?.toLowerCase() === cleanTitle.toLowerCase() ? lines.slice(1) : lines;
  let leadingChars = 0;
  for (const line of effectiveLines) {
    for (const ch of line) {
      if (!/\s/u.test(ch)) leadingChars += 1;
    }
  }
  return leadingChars <= LEADING_COVER_CHAR_LIMIT;
}

export function shouldShowNoteCover(
  note: Pick<NoteMetadata, "privacy" | "coverImage" | "coverIsLeading" | "preview">,
): boolean {
  if (note.privacy === "masked" || !note.coverImage) return false;
  if (typeof note.coverIsLeading === "boolean") return note.coverIsLeading;
  const cleanPreview = displayPreview(note.preview);
  if (!cleanPreview) return true;
  const idx = cleanPreview.indexOf("[图片]");
  return idx >= 0 && idx <= LEADING_COVER_CHAR_LIMIT;
}

export function extractFirstImageSrc(content: string): string | null {
  return extractAllImageSrcs(content)[0] ?? null;
}

export function metadataFromNote(note: Note): NoteMetadata {
  const coverImage = extractFirstImageSrc(note.content);
  return {
    id: note.id,
    title: note.title,
    fileName: note.fileName,
    category: note.category,
    createdAt: note.createdAt,
    updatedAt: note.updatedAt,
    wordCount: note.wordCount,
    preview: buildPreview(note.content),
    kind: note.kind,
    deletedAt: note.deletedAt ?? null,
    pinned: Boolean(note.pinned),
    coverImage,
    coverIsLeading: coverImage ? isLeadingCoverInContent(note.content, note.title) : null,
    tags: note.tags ?? [],
    privacy: note.privacy ?? "",
  };
}

/** v1.3.0：按分类路径筛选，选中父分类时包含所有子分类。 */
export function filterNotesByCategory(notes: NoteMetadata[], category: string): NoteMetadata[] {
  if (!category) return notes;
  const prefix = `${category}/`;
  return notes.filter((note) => note.category === category || note.category.startsWith(prefix));
}

/** v1.3.0：分类树节点。`A/B/C` 这类路径字符串按 `/` 拆成层级。 */
export interface CategoryNode {
  path: string;
  name: string;
  depth: number;
  ownCount: number;
  totalCount: number;
  children: CategoryNode[];
}

/**
 * 从真实笔记的 category 与后端列出的目录构造分类树。
 * 不做数据迁移：`category` 本来就是路径字符串，同步原样透传。
 */
export function buildCategoryTree(
  notes: NoteMetadata[],
  allCategories: string[] = [],
): CategoryNode[] {
  const paths = new Set<string>();
  const addPath = (value: string) => {
    const parts = value.split("/").filter(Boolean);
    for (let i = 1; i <= parts.length; i += 1) {
      paths.add(parts.slice(0, i).join("/"));
    }
  };
  for (const category of allCategories) addPath(category);
  for (const note of notes) addPath(note.category);

  const roots: CategoryNode[] = [];
  const byPath = new Map<string, CategoryNode>();
  for (const path of [...paths].sort()) {
    const parts = path.split("/");
    const node: CategoryNode = {
      path,
      name: parts[parts.length - 1],
      depth: parts.length - 1,
      ownCount: 0,
      totalCount: 0,
      children: [],
    };
    byPath.set(path, node);
    const parentPath = parts.slice(0, -1).join("/");
    const parent = parentPath ? byPath.get(parentPath) : undefined;
    if (parent) parent.children.push(node);
    else roots.push(node);
  }

  for (const note of notes) {
    const node = byPath.get(note.category);
    if (node) node.ownCount += 1;
  }
  const accumulate = (node: CategoryNode): number => {
    let total = node.ownCount;
    for (const child of node.children) total += accumulate(child);
    node.totalCount = total;
    return total;
  };
  for (const root of roots) accumulate(root);
  return roots;
}

/** 按深度优先顺序展平分类树，便于缩进下拉菜单与批量展开/收起。 */
export function flattenCategoryTree(roots: CategoryNode[]): CategoryNode[] {
  const flat: CategoryNode[] = [];
  const walk = (nodes: CategoryNode[]) => {
    for (const node of nodes) {
      flat.push(node);
      if (node.children.length > 0) walk(node.children);
    }
  };
  walk(roots);
  return flat;
}

/** 返回路径的所有祖先与自身路径，例如 `A/B/C` → `["A", "A/B", "A/B/C"]`。 */
export function categoryAncestors(category: string): string[] {
  const parts = category.split("/").filter(Boolean);
  const out: string[] = [];
  for (let i = 1; i <= parts.length; i += 1) {
    out.push(parts.slice(0, i).join("/"));
  }
  return out;
}

export interface CategoryGroup {
  category: string;
  notes: NoteMetadata[];
  latestUpdatedAt: string;
}

export function groupNotesByCategory(
  notes: NoteMetadata[],
  allCategories: string[] = [],
): CategoryGroup[] {
  const groups = new Map<string, NoteMetadata[]>();

  for (const cat of allCategories) {
    groups.set(cat, []);
  }

  for (const note of notes) {
    const key = note.category || "";
    const list = groups.get(key);
    if (list) {
      list.push(note);
    } else {
      groups.set(key, [note]);
    }
  }

  const result: CategoryGroup[] = [];
  for (const [category, categoryNotes] of groups) {
    categoryNotes.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt));
    result.push({
      category,
      notes: categoryNotes,
      latestUpdatedAt: categoryNotes[0]?.updatedAt ?? "",
    });
  }

  result.sort((a, b) => {
    if (!a.category) return 1;
    if (!b.category) return -1;
    const aEmpty = a.notes.length === 0;
    const bEmpty = b.notes.length === 0;
    if (aEmpty && !bEmpty) return -1;
    if (!aEmpty && bEmpty) return 1;
    return a.category.localeCompare(b.category);
  });
  return result;
}

export function filterNotes(notes: NoteMetadata[], query: string): NoteMetadata[] {
  const terms = query.trim().toLowerCase().split(/\s+/u).filter(Boolean);
  if (terms.length === 0) return notes;

  return notes.filter((note) => {
    const tagTokens = (note.tags ?? []).flatMap((tag) => [tag, `#${tag}`]);
    const haystack = [
      note.title,
      note.category,
      note.privacy === "masked" ? "" : note.preview,
      note.fileName,
      getDisplayTitle(note),
      ...tagTokens,
    ]
      .join(" ")
      .toLowerCase();
    return terms.every((term) => haystack.includes(term));
  });
}

export function formatShortDate(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "--";
  return `${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

export function formatTime(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "--:--";
  return `${String(date.getHours()).padStart(2, "0")}:${String(date.getMinutes()).padStart(2, "0")}`;
}
