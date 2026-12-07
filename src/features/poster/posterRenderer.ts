import { invoke } from "@tauri-apps/api/core";
import { save } from "@tauri-apps/plugin-dialog";
import { extensionFromSource, getAttachment } from "../imageEditor/api";
import { getPaperThemeMeta, type PaperThemeMeta } from "../settings/theme";
import {
  buildMonetTintedPaperSurface,
  buildOrientalMonetPalette,
  getCachedMonetSeedHex,
} from "../settings/monet";
import type { PaperThemeId } from "../settings/types";
import { saveNativePosterToGallery, shareNativePosterImage } from "../platform/floatingBubble";
import { getTagPigment } from "../tags/tagUtils";

export interface PosterNoteInput {
  title: string;
  content: string;
  kind: "markdown" | "plain";
  category?: string;
  tags?: string[];
  updatedAt?: string;
  wordCount: number;
}

export type PosterSealStyle = "theme" | "cinnabar";
export type PosterWatermarkDensity = "light" | "medium" | "strong";

export interface PosterOptions {
  /** 底部落款文字；留空则隐藏左侧落款 */
  footerText: string;
  /** 右下角印章文字（建议 1-4 字）；留空则隐藏印章 */
  sealText: string;
  /** 印章配色风格：跟随主题主色，或传统朱砂红 */
  sealStyle: PosterSealStyle;
  /** 是否开启整页斜向平铺水印 */
  watermarkEnabled: boolean;
  /** 斜向平铺水印文字 */
  watermarkText: string;
  /** 斜向水印浓淡 */
  watermarkDensity: PosterWatermarkDensity;
  /** 是否叠加宣纸肌理与桑皮纤丝 */
  showPaperTexture: boolean;
  /** 是否显示日期时间 */
  showDate: boolean;
  /** 是否显示字数统计 */
  showWordCount: boolean;
  /** 是否在题眉下显示印签标签 */
  showTags: boolean;
}

export const DEFAULT_POSTER_OPTIONS: PosterOptions = {
  footerText: "素记 · 纯粹本地",
  sealText: "素记",
  sealStyle: "cinnabar",
  watermarkEnabled: false,
  watermarkText: "",
  watermarkDensity: "light",
  showPaperTexture: true,
  showDate: true,
  showWordCount: true,
  showTags: true,
};

const POSTER_OPTIONS_STORAGE_KEY = "floral-poster-options-v1";

export function normalizePosterOptions(raw?: Partial<PosterOptions> | null): PosterOptions {
  const sealStyle: PosterSealStyle = raw?.sealStyle === "theme" ? "theme" : "cinnabar";
  const watermarkDensity: PosterWatermarkDensity =
    raw?.watermarkDensity === "medium" || raw?.watermarkDensity === "strong"
      ? raw.watermarkDensity
      : "light";
  return {
    footerText:
      typeof raw?.footerText === "string"
        ? raw.footerText.slice(0, 48)
        : DEFAULT_POSTER_OPTIONS.footerText,
    sealText:
      typeof raw?.sealText === "string"
        ? raw.sealText.slice(0, 4)
        : DEFAULT_POSTER_OPTIONS.sealText,
    sealStyle,
    watermarkEnabled: Boolean(raw?.watermarkEnabled),
    watermarkText: typeof raw?.watermarkText === "string" ? raw.watermarkText.slice(0, 36) : "",
    watermarkDensity,
    showPaperTexture: raw?.showPaperTexture !== false,
    showDate: raw?.showDate !== false,
    showWordCount: raw?.showWordCount !== false,
    showTags: raw?.showTags !== false,
  };
}

export function loadPosterOptions(): PosterOptions {
  try {
    const raw = localStorage.getItem(POSTER_OPTIONS_STORAGE_KEY);
    if (!raw) return { ...DEFAULT_POSTER_OPTIONS };
    const parsed = JSON.parse(raw) as Partial<PosterOptions>;
    return normalizePosterOptions(parsed);
  } catch {
    return { ...DEFAULT_POSTER_OPTIONS };
  }
}

export function savePosterOptions(options: PosterOptions): void {
  try {
    localStorage.setItem(
      POSTER_OPTIONS_STORAGE_KEY,
      JSON.stringify(normalizePosterOptions(options)),
    );
  } catch {
    // 忽略受限环境下的持久化异常
  }
}

type PosterBlock =
  | { type: "heading"; level: number; text: string }
  | { type: "paragraph"; text: string }
  | { type: "quote"; text: string }
  | { type: "list"; prefix: string; text: string; checked?: boolean }
  | { type: "code"; text: string }
  | { type: "divider" }
  | { type: "image"; src: string; alt?: string };

function decodeHtmlEntities(input: string): string {
  return input
    .replace(/&nbsp;/gi, " ")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&amp;/gi, "&")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/gi, "'");
}

function stripInlineMarkdown(text: string): string {
  return text
    .replace(/!\[([^\]]*)\]\([^)]+\)/g, "")
    .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
    .replace(/\*\*(.+?)\*\*/g, "$1")
    .replace(/__(.+?)__/g, "$1")
    .replace(/\*(.+?)\*/g, "$1")
    .replace(/_(.+?)_/g, "$1")
    .replace(/~~(.+?)~~/g, "$1")
    .replace(/`([^`]+)`/g, "$1")
    .trim();
}

/** 将 Markdown 或普通笔记 HTML 解析为适合长图排版的块序列。 */
export function parsePosterBlocks(content: string, kind: "markdown" | "plain"): PosterBlock[] {
  const blocks: PosterBlock[] = [];

  if (kind === "plain") {
    // 把 HTML 拆分为图片与文本段落，保持图文交错顺序
    const normalized = content
      .replace(/<audio\b[^>]*>[\s\S]*?<\/audio>|<audio\b[^>]*>/gi, "\n[语音录音]\n")
      .replace(/<hr\b[^>]*\/?>/gi, "\n__FLORAL_HR__\n")
      .replace(/<\/(?:div|p|li|h[1-6]|blockquote)>/gi, "\n")
      .replace(/<br\s*\/?>/gi, "\n");

    const tokenRegex = /<img\b[^>]*>/gi;
    let lastIdx = 0;
    let match: RegExpExecArray | null;
    const pushTextChunk = (raw: string) => {
      const cleaned = decodeHtmlEntities(raw.replace(/<[^>]+>/g, ""));
      for (const line of cleaned.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed) continue;
        if (trimmed === "__FLORAL_HR__") {
          blocks.push({ type: "divider" });
        } else {
          blocks.push({ type: "paragraph", text: trimmed });
        }
      }
    };

    while ((match = tokenRegex.exec(normalized)) !== null) {
      if (match.index > lastIdx) {
        pushTextChunk(normalized.slice(lastIdx, match.index));
      }
      const tag = match[0];
      const srcMatch =
        tag.match(/data-floral-src=["']([^"']+)["']/i) ??
        tag.match(/data-floral-image=["']([^"']+)["']/i) ??
        tag.match(/\bsrc=["']([^"']+)["']/i);
      if (srcMatch?.[1]) {
        blocks.push({ type: "image", src: srcMatch[1].trim() });
      }
      lastIdx = match.index + tag.length;
    }
    if (lastIdx < normalized.length) {
      pushTextChunk(normalized.slice(lastIdx));
    }
    return blocks;
  }

  const lines = content.replace(/\r\n/g, "\n").split("\n");
  let inCode = false;
  let codeLines: string[] = [];

  for (const rawLine of lines) {
    const trimmed = rawLine.trim();
    if (trimmed.startsWith("```")) {
      if (inCode) {
        blocks.push({ type: "code", text: codeLines.join("\n") });
        codeLines = [];
        inCode = false;
      } else {
        inCode = true;
      }
      continue;
    }
    if (inCode) {
      codeLines.push(rawLine);
      continue;
    }
    if (!trimmed) continue;

    if (/^(?:---+|\*\*\*+|___+)$/.test(trimmed)) {
      blocks.push({ type: "divider" });
      continue;
    }

    const mdImg = trimmed.match(/^!\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)$/);
    if (mdImg) {
      blocks.push({ type: "image", src: mdImg[2], alt: mdImg[1] });
      continue;
    }

    const htmlImg = trimmed.match(
      /<img\b[^>]*\b(?:data-floral-src|data-floral-image|src)=["']([^"']+)["'][^>]*>/i,
    );
    if (htmlImg) {
      blocks.push({ type: "image", src: htmlImg[1] });
      continue;
    }

    if (/^<audio\b/i.test(trimmed)) {
      blocks.push({ type: "paragraph", text: "[语音录音]" });
      continue;
    }

    const headingMatch = trimmed.match(/^(#{1,3})\s+(.+)$/);
    if (headingMatch) {
      blocks.push({
        type: "heading",
        level: headingMatch[1].length,
        text: stripInlineMarkdown(headingMatch[2]),
      });
      continue;
    }

    const taskMatch = trimmed.match(/^[-*+]\s+\[([ xX])\]\s+(.+)$/);
    if (taskMatch) {
      const checked = taskMatch[1].toLowerCase() === "x";
      blocks.push({
        type: "list",
        prefix: checked ? "☑" : "☐",
        text: stripInlineMarkdown(taskMatch[2]),
        checked,
      });
      continue;
    }

    const ulMatch = trimmed.match(/^[-*+]\s+(.+)$/);
    if (ulMatch) {
      blocks.push({ type: "list", prefix: "•", text: stripInlineMarkdown(ulMatch[1]) });
      continue;
    }

    const olMatch = trimmed.match(/^(\d+\.)\s+(.+)$/);
    if (olMatch) {
      blocks.push({ type: "list", prefix: olMatch[1], text: stripInlineMarkdown(olMatch[2]) });
      continue;
    }

    const quoteMatch = trimmed.match(/^>\s*(.*)$/);
    if (quoteMatch) {
      const qText = quoteMatch[1].replace(/^\[![A-Z]+\]\s*/i, "").trim();
      if (qText) blocks.push({ type: "quote", text: stripInlineMarkdown(qText) });
      continue;
    }

    // 处理行内混排图片：提取图片并保留文字
    const inlineImgRegex = /!\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g;
    let m: RegExpExecArray | null;
    const foundImgs: string[] = [];
    while ((m = inlineImgRegex.exec(trimmed)) !== null) {
      foundImgs.push(m[2]);
    }
    const cleanText = stripInlineMarkdown(trimmed);
    if (cleanText) {
      blocks.push({ type: "paragraph", text: cleanText });
    }
    for (const src of foundImgs) {
      blocks.push({ type: "image", src });
    }
  }

  if (inCode && codeLines.length > 0) {
    blocks.push({ type: "code", text: codeLines.join("\n") });
  }
  return blocks;
}

async function loadImageUntainted(src: string): Promise<HTMLImageElement | null> {
  let objectUrl: string | null = null;
  try {
    let imgSrc = src;
    if (!/^data:image\//i.test(src) && !/^https?:\/\//i.test(src)) {
      const bytes = await getAttachment(src);
      const ext = extensionFromSource(src);
      objectUrl = URL.createObjectURL(
        new Blob([bytes.slice()], { type: `image/${ext === "jpg" ? "jpeg" : ext}` }),
      );
      imgSrc = objectUrl;
    }
    return await new Promise<HTMLImageElement | null>((resolve) => {
      const img = new Image();
      img.crossOrigin = "anonymous";
      img.onload = () => {
        if (objectUrl) URL.revokeObjectURL(objectUrl);
        resolve(img);
      };
      img.onerror = () => {
        if (objectUrl) URL.revokeObjectURL(objectUrl);
        resolve(null);
      };
      img.src = imgSrc;
    });
  } catch {
    if (objectUrl) URL.revokeObjectURL(objectUrl);
    return null;
  }
}

function wrapTextLines(ctx: CanvasRenderingContext2D, text: string, maxWidth: number): string[] {
  const lines: string[] = [];
  for (const rawParagraph of text.split("\n")) {
    if (!rawParagraph) {
      lines.push("");
      continue;
    }
    let current = "";
    for (const ch of Array.from(rawParagraph)) {
      const test = current + ch;
      if (ctx.measureText(test).width > maxWidth && current.length > 0) {
        lines.push(current);
        current = ch;
      } else {
        current = test;
      }
    }
    if (current) lines.push(current);
  }
  return lines;
}

function drawRoundedRect(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  r: number,
) {
  const radius = Math.min(r, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + radius, y);
  ctx.arcTo(x + w, y, x + w, y + h, radius);
  ctx.arcTo(x + w, y + h, x, y + h, radius);
  ctx.arcTo(x, y + h, x, y, radius);
  ctx.arcTo(x, y, x + w, y, radius);
  ctx.closePath();
}

function drawCornerMarks(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  color: string,
) {
  const offset = 12;
  const len = 11;
  ctx.save();
  ctx.strokeStyle = color;
  ctx.lineWidth = 1.2;
  ctx.lineCap = "round";
  ctx.lineJoin = "round";

  const drawCorner = (cx: number, cy: number, dx: number, dy: number) => {
    ctx.beginPath();
    ctx.moveTo(cx, cy + dy * len);
    ctx.lineTo(cx, cy);
    ctx.lineTo(cx + dx * len, cy);
    ctx.stroke();
  };
  drawCorner(x + offset, y + offset, 1, 1);
  drawCorner(x + w - offset, y + offset, -1, 1);
  drawCorner(x + offset, y + h - offset, 1, -1);
  drawCorner(x + w - offset, y + h - offset, -1, -1);
  ctx.restore();
}

/** 在整张通栏宣纸上绘制洁净通透的传统手工宣纸「竹帘细纹 + 竖向水线 + 顶部柔光天光」。 */
function drawXuanPaperTexture(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  isDark: boolean,
  paperDeep: string,
) {
  ctx.save();
  ctx.beginPath();
  ctx.rect(x, y, w, h);
  ctx.clip();

  // 1. 顶部温润漫射天光（让整张宣纸自然呼吸、绝不灰脏）
  const sheen = ctx.createRadialGradient(
    x + w * 0.5,
    y,
    20,
    x + w * 0.5,
    y + h * 0.22,
    Math.max(w, 680),
  );
  if (isDark) {
    sheen.addColorStop(0, "rgba(255, 255, 255, 0.038)");
    sheen.addColorStop(1, "rgba(255, 255, 255, 0)");
  } else {
    sheen.addColorStop(0, "rgba(255, 255, 255, 0.34)");
    sheen.addColorStop(1, "rgba(255, 255, 255, 0)");
  }
  ctx.fillStyle = sheen;
  ctx.fillRect(x, y, w, h);

  // 2. 手工竹帘细横纹（帘纹，每 6px 一道极清透同色系细线）
  ctx.save();
  ctx.strokeStyle = isDark ? "rgba(255, 255, 255, 0.024)" : paperDeep;
  ctx.globalAlpha = isDark ? 1 : 0.2;
  ctx.lineWidth = 0.65;
  ctx.beginPath();
  for (let ly = y + 6; ly < y + h; ly += 6) {
    ctx.moveTo(x, ly);
    ctx.lineTo(x + w, ly);
  }
  ctx.stroke();

  // 3. 宣纸传统竖向水线（链线，每 50px 一道极淡竖丝）
  ctx.globalAlpha = isDark ? 0.6 : 0.13;
  ctx.lineWidth = 0.55;
  ctx.beginPath();
  for (let lx = x + 38; lx < x + w; lx += 50) {
    ctx.moveTo(lx, y);
    ctx.lineTo(lx, y + h);
  }
  ctx.stroke();
  ctx.restore();

  ctx.restore();
}

/** 在整张宣纸内叠加防盗斜向平铺水印。 */
function drawDiagonalWatermark(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  text: string,
  density: PosterWatermarkDensity,
  isDark: boolean,
  bodyFont: string,
) {
  const clean = text.trim();
  if (!clean) return;

  const alphaMap: Record<PosterWatermarkDensity, number> = isDark
    ? { light: 0.065, medium: 0.115, strong: 0.185 }
    : { light: 0.055, medium: 0.095, strong: 0.16 };
  const alpha = alphaMap[density];

  ctx.save();
  ctx.beginPath();
  ctx.rect(x, y, w, h);
  ctx.clip();

  ctx.font = `500 18px ${bodyFont}`;
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  ctx.fillStyle = isDark ? `rgba(235, 229, 218, ${alpha})` : `rgba(42, 38, 32, ${alpha})`;

  const textWidth = Math.max(80, ctx.measureText(clean).width);
  const stepX = Math.max(210, textWidth + 92);
  const stepY = 152;
  const diag = Math.hypot(w, h);
  const cx = x + w / 2;
  const cy = y + h / 2;

  ctx.translate(cx, cy);
  ctx.rotate(-Math.PI / 6.4);

  let rowIdx = 0;
  for (let ry = -diag / 2 - stepY; ry <= diag / 2 + stepY; ry += stepY) {
    const offsetX = rowIdx % 2 === 0 ? 0 : stepX / 2;
    for (let rx = -diag / 2 - stepX; rx <= diag / 2 + stepX; rx += stepX) {
      ctx.fillText(clean, rx + offsetX, ry);
    }
    rowIdx += 1;
  }

  ctx.restore();
}

function formatPosterDate(iso?: string): string {
  const d = iso ? new Date(iso) : new Date();
  if (Number.isNaN(d.getTime())) return "";
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}.${pad(d.getMonth() + 1)}.${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export async function renderNotePoster(
  note: PosterNoteInput,
  paperThemeId: PaperThemeId,
  rawOptions?: Partial<PosterOptions>,
): Promise<{ dataUrl: string; width: number; height: number }> {
  const opts = normalizePosterOptions(rawOptions);
  const baseTheme: PaperThemeMeta = getPaperThemeMeta(paperThemeId);
  const accentMode =
    typeof document !== "undefined"
      ? document.documentElement.getAttribute("data-accent-mode")
      : null;
  const tintPaper =
    typeof document !== "undefined" &&
    document.documentElement.getAttribute("data-monet-tint-paper") === "on";
  const theme: PaperThemeMeta = (() => {
    if (accentMode !== "monet") return baseTheme;
    const p = buildOrientalMonetPalette(getCachedMonetSeedHex(), baseTheme.mode);
    const tinted = tintPaper ? buildMonetTintedPaperSurface(baseTheme, p) : null;
    return {
      ...baseTheme,
      ...tinted,
      accent: p.bamboo,
      accentLight: p.bambooLight,
      accentMist: p.bambooMist,
      accentGlow: p.bambooGlow,
    };
  })();
  const isDark = theme.mode === "dark";
  // v3.2.0：取消陈旧的双层外衬边（outerPad=0），采用通栏一体化东方卷轴宣纸排版，
  // 留白更舒展，内置细框与四季角标直接落于宣纸之上，视觉高级感大幅提升。
  const logicalWidth = 750;
  const frameInset = 22;
  const innerPadX = 56;
  const contentW = logicalWidth - innerPadX * 2;
  const scale = 2;

  const serifFont = '"Source Han Serif SC", "Songti SC", "Noto Serif CJK SC", Georgia, serif';
  const bodyFont = '"HarmonyOS Sans SC", "PingFang SC", "Microsoft YaHei", system-ui, sans-serif';
  const monoFont = '"JetBrains Mono", "SF Mono", Consolas, monospace';

  const blocks = parsePosterBlocks(note.content, note.kind);

  // 预加载文中所有图片（转为 untainted dataUrl，避免 canvas 污染）
  const loadedImages = new Map<string, HTMLImageElement>();
  const uniqueSrcs = Array.from(
    new Set(
      blocks
        .filter((b): b is Extract<PosterBlock, { type: "image" }> => b.type === "image")
        .map((b) => b.src),
    ),
  );
  await Promise.all(
    uniqueSrcs.map(async (src) => {
      const img = await loadImageUntainted(src);
      if (img) loadedImages.set(src, img);
    }),
  );

  // 第一遍：测量精确总高度
  const measureCanvas = document.createElement("canvas");
  measureCanvas.width = logicalWidth;
  measureCanvas.height = 100;
  const mctx = measureCanvas.getContext("2d");
  if (!mctx) throw new Error("无法创建长图渲染画布");

  const displayTitle = note.title.trim() || "无标题笔记";
  mctx.font = `700 31px ${serifFont}`;
  const titleLines = wrapTextLines(mctx, displayTitle, contentW);

  const metaParts: string[] = [];
  const dateText = opts.showDate ? formatPosterDate(note.updatedAt) : "";
  if (dateText) metaParts.push(dateText);
  if (note.category) metaParts.push(note.category);
  if (opts.showWordCount) metaParts.push(`${note.wordCount} 字`);

  const visibleTags = opts.showTags ? (note.tags ?? []).filter(Boolean).slice(0, 6) : [];
  type TagLayout = { text: string; color: string; x: number; y: number; w: number; h: number };
  const tagLayouts: TagLayout[] = [];
  const headerTop = 64;
  const metaY = headerTop + 20 + titleLines.length * 46 + 8;
  let dividerY = metaY + (metaParts.length > 0 ? 32 : 12);

  if (visibleTags.length > 0) {
    mctx.font = `500 12px ${bodyFont}`;
    const tagH = 24;
    const tagGapX = 8;
    const tagGapY = 8;
    let curX = 0;
    let curY = metaY + (metaParts.length > 0 ? 28 : 4);
    for (const tag of visibleTags) {
      const label = `#${tag}`;
      const pillW = Math.min(contentW, Math.ceil(mctx.measureText(label).width) + 20);
      if (curX > 0 && curX + pillW > contentW) {
        curX = 0;
        curY += tagH + tagGapY;
      }
      const pigment = getTagPigment(tag);
      tagLayouts.push({
        text: label,
        color: isDark ? pigment.dark : pigment.light,
        x: curX,
        y: curY,
        w: pillW,
        h: tagH,
      });
      curX += pillW + tagGapX;
    }
    dividerY = curY + tagH + 20;
  }

  type LayoutItem =
    | {
        kind: "heading";
        level: number;
        lines: string[];
        lineHeight: number;
        fontSize: number;
        y: number;
        h: number;
      }
    | { kind: "paragraph"; lines: string[]; y: number; h: number }
    | { kind: "quote"; lines: string[]; y: number; h: number }
    | { kind: "list"; prefix: string; lines: string[]; checked?: boolean; y: number; h: number }
    | { kind: "code"; lines: string[]; y: number; h: number }
    | { kind: "divider"; y: number; h: number }
    | { kind: "image"; img: HTMLImageElement; drawW: number; drawH: number; y: number; h: number };

  let y = dividerY + 28;
  const layoutItems: LayoutItem[] = [];

  for (const block of blocks) {
    if (block.type === "heading") {
      const fontSize = block.level === 1 ? 23 : block.level === 2 ? 20 : 18;
      const lineHeight = Math.round(fontSize * 1.56);
      mctx.font = `700 ${fontSize}px ${serifFont}`;
      const lines = wrapTextLines(mctx, block.text, contentW);
      y += 14;
      const h = lines.length * lineHeight;
      layoutItems.push({ kind: "heading", level: block.level, lines, lineHeight, fontSize, y, h });
      y += h + 14;
    } else if (block.type === "paragraph") {
      mctx.font = `400 17.5px ${bodyFont}`;
      const lines = wrapTextLines(mctx, block.text, contentW);
      const h = lines.length * 32;
      layoutItems.push({ kind: "paragraph", lines, y, h });
      y += h + 18;
    } else if (block.type === "quote") {
      mctx.font = `400 16px ${bodyFont}`;
      const lines = wrapTextLines(mctx, block.text, contentW - 34);
      const h = lines.length * 30 + 22;
      layoutItems.push({ kind: "quote", lines, y, h });
      y += h + 18;
    } else if (block.type === "list") {
      mctx.font = `400 17.5px ${bodyFont}`;
      const lines = wrapTextLines(mctx, block.text, contentW - 28);
      const h = lines.length * 31;
      layoutItems.push({ kind: "list", prefix: block.prefix, lines, checked: block.checked, y, h });
      y += h + 11;
    } else if (block.type === "code") {
      mctx.font = `400 13.5px ${monoFont}`;
      const lines = wrapTextLines(mctx, block.text, contentW - 30);
      const h = lines.length * 23 + 26;
      layoutItems.push({ kind: "code", lines, y, h });
      y += h + 18;
    } else if (block.type === "divider") {
      layoutItems.push({ kind: "divider", y, h: 28 });
      y += 28;
    } else if (block.type === "image") {
      const img = loadedImages.get(block.src);
      if (!img || !img.naturalWidth || !img.naturalHeight) continue;
      const drawW = Math.min(contentW, img.naturalWidth);
      const drawH = Math.min(860, Math.round((drawW / img.naturalWidth) * img.naturalHeight));
      const finalW = Math.round((drawH / img.naturalHeight) * img.naturalWidth);
      layoutItems.push({ kind: "image", img, drawW: finalW, drawH, y, h: drawH });
      y += drawH + 24;
    }
  }

  if (layoutItems.length === 0) {
    layoutItems.push({ kind: "paragraph", lines: ["（空白笔记）"], y, h: 32 });
    y += 50;
  }

  const trimmedFooter = opts.footerText.trim();
  const trimmedSeal = opts.sealText.trim().slice(0, 4);
  const hasFooterBar = Boolean(trimmedFooter || trimmedSeal);

  const footerTop = y + (hasFooterBar ? 28 : 16);
  const footerHeight = hasFooterBar ? 96 : 44;
  const totalHeight = Math.min(12000, Math.max(480, footerTop + footerHeight));

  // 第二遍：高分渲染到目标画布
  const canvas = document.createElement("canvas");
  canvas.width = logicalWidth * scale;
  canvas.height = totalHeight * scale;
  const ctx = canvas.getContext("2d");
  if (!ctx) throw new Error("无法创建高清长图上下文");
  ctx.scale(scale, scale);

  // 1. 通栏一体化宣纸底面（无割裂的外层异色衬边）
  ctx.fillStyle = theme.paper;
  ctx.fillRect(0, 0, logicalWidth, totalHeight);

  if (opts.showPaperTexture) {
    drawXuanPaperTexture(ctx, 0, 0, logicalWidth, totalHeight, isDark, theme.paperDeep);
  }

  // 2. 内嵌东方极细书笺框线 + 四角轻雅印标
  const frameW = logicalWidth - frameInset * 2;
  const frameH = totalHeight - frameInset * 2;
  ctx.save();
  ctx.globalAlpha = isDark ? 0.55 : 0.65;
  drawRoundedRect(ctx, frameInset, frameInset, frameW, frameH, 8);
  ctx.strokeStyle = theme.paperDeep;
  ctx.lineWidth = 1;
  ctx.stroke();
  ctx.restore();

  drawCornerMarks(ctx, frameInset, frameInset, frameW, frameH, `${theme.accent}70`);

  const contentX = innerPadX;

  // 3. 顶部主题细装饰条 + 思源宋体标题 + 元信息 + 印签
  ctx.fillStyle = theme.accent;
  drawRoundedRect(ctx, contentX, headerTop, 32, 3, 1.5);
  ctx.fill();

  ctx.fillStyle = theme.ink;
  ctx.font = `700 31px ${serifFont}`;
  ctx.textBaseline = "top";
  titleLines.forEach((line, idx) => {
    ctx.fillText(line, contentX, headerTop + 20 + idx * 46);
  });

  if (metaParts.length > 0) {
    ctx.fillStyle = isDark ? "#918c83" : "#8a8a80";
    ctx.font = `400 12.5px ${monoFont}`;
    ctx.fillText(metaParts.join("  ·  "), contentX, metaY);
  }

  if (tagLayouts.length > 0) {
    ctx.font = `500 12px ${bodyFont}`;
    for (const pill of tagLayouts) {
      const px = contentX + pill.x;
      ctx.save();
      drawRoundedRect(ctx, px, pill.y, pill.w, pill.h, 12);
      ctx.fillStyle = `${pill.color}16`;
      ctx.fill();
      ctx.strokeStyle = `${pill.color}42`;
      ctx.lineWidth = 0.9;
      ctx.stroke();
      ctx.fillStyle = pill.color;
      ctx.textBaseline = "middle";
      ctx.fillText(pill.text, px + 10, pill.y + pill.h / 2 + 0.5);
      ctx.restore();
    }
    ctx.textBaseline = "top";
  }

  // 标题底部双韵分隔线（左侧一点主题色缀饰 + 细宣线）
  ctx.save();
  ctx.fillStyle = theme.accent;
  ctx.globalAlpha = 0.72;
  ctx.beginPath();
  ctx.arc(contentX + 2.5, dividerY, 2.5, 0, Math.PI * 2);
  ctx.fill();
  ctx.globalAlpha = isDark ? 0.7 : 0.85;
  ctx.strokeStyle = theme.paperDeep;
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(contentX + 12, dividerY);
  ctx.lineTo(contentX + contentW, dividerY);
  ctx.stroke();
  ctx.restore();

  // 4. 正文与图片排版
  for (const item of layoutItems) {
    if (item.kind === "heading") {
      ctx.fillStyle = theme.ink;
      ctx.font = `700 ${item.fontSize}px ${serifFont}`;
      item.lines.forEach((line, idx) => {
        ctx.fillText(line, contentX, item.y + idx * item.lineHeight);
      });
    } else if (item.kind === "paragraph") {
      ctx.fillStyle = theme.inkSoft;
      ctx.font = `400 17.5px ${bodyFont}`;
      item.lines.forEach((line, idx) => {
        ctx.fillText(line, contentX, item.y + idx * 32);
      });
    } else if (item.kind === "quote") {
      drawRoundedRect(ctx, contentX, item.y, contentW, item.h, 10);
      ctx.fillStyle = theme.paperWarm;
      ctx.fill();
      ctx.fillStyle = theme.accent;
      drawRoundedRect(ctx, contentX, item.y, 3.5, item.h, 2);
      ctx.fill();
      ctx.fillStyle = theme.inkSoft;
      ctx.font = `400 16px ${bodyFont}`;
      item.lines.forEach((line, idx) => {
        ctx.fillText(line, contentX + 19, item.y + 11 + idx * 30);
      });
    } else if (item.kind === "list") {
      ctx.fillStyle = item.checked ? theme.accent : theme.inkSoft;
      ctx.font = `600 16px ${bodyFont}`;
      ctx.fillText(item.prefix, contentX, item.y + 1.5);
      ctx.save();
      if (item.checked) ctx.globalAlpha = 0.58;
      ctx.fillStyle = theme.inkSoft;
      ctx.font = `400 17.5px ${bodyFont}`;
      item.lines.forEach((line, idx) => {
        ctx.fillText(line, contentX + 26, item.y + idx * 31);
      });
      ctx.restore();
    } else if (item.kind === "code") {
      drawRoundedRect(ctx, contentX, item.y, contentW, item.h, 10);
      ctx.fillStyle = theme.paperWarm;
      ctx.fill();
      ctx.strokeStyle = theme.paperDeep;
      ctx.lineWidth = 1;
      ctx.stroke();
      ctx.fillStyle = theme.inkSoft;
      ctx.font = `400 13.5px ${monoFont}`;
      item.lines.forEach((line, idx) => {
        ctx.fillText(line, contentX + 15, item.y + 13 + idx * 23);
      });
    } else if (item.kind === "divider") {
      ctx.strokeStyle = theme.paperDeep;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(contentX + 48, item.y + 14);
      ctx.lineTo(contentX + contentW - 48, item.y + 14);
      ctx.stroke();
    } else if (item.kind === "image") {
      const imgX = contentX + Math.round((contentW - item.drawW) / 2);
      ctx.save();
      ctx.shadowColor = isDark ? "rgba(0, 0, 0, 0.35)" : "rgba(26, 26, 24, 0.08)";
      ctx.shadowBlur = 16;
      ctx.shadowOffsetY = 5;
      drawRoundedRect(ctx, imgX, item.y, item.drawW, item.drawH, 12);
      ctx.fillStyle = theme.paperWarm;
      ctx.fill();
      ctx.restore();

      ctx.save();
      drawRoundedRect(ctx, imgX, item.y, item.drawW, item.drawH, 12);
      ctx.clip();
      ctx.drawImage(item.img, imgX, item.y, item.drawW, item.drawH);
      ctx.restore();

      ctx.save();
      ctx.globalAlpha = isDark ? 0.5 : 0.72;
      drawRoundedRect(ctx, imgX, item.y, item.drawW, item.drawH, 12);
      ctx.strokeStyle = theme.paperDeep;
      ctx.lineWidth = 1;
      ctx.stroke();
      ctx.restore();
    }
  }

  // 5. 底部自定义落款与朱砂/主题印章
  if (hasFooterBar) {
    ctx.strokeStyle = theme.paperDeep;
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(contentX, footerTop);
    ctx.lineTo(contentX + contentW, footerTop);
    ctx.stroke();

    let sealWidthReserved = 0;
    if (trimmedSeal) {
      ctx.font = `700 13px ${serifFont}`;
      const sealW = Math.max(52, Math.ceil(ctx.measureText(trimmedSeal).width) + 22);
      const sealH = 28;
      const sealX = contentX + contentW - sealW;
      const sealY = footerTop + 22;
      sealWidthReserved = sealW + 16;

      const isCinnabar = opts.sealStyle === "cinnabar";
      const sealStroke = isCinnabar ? (isDark ? "#e06c64" : "#b93b32") : theme.accent;
      const sealBg = isCinnabar
        ? isDark
          ? "rgba(224, 108, 100, 0.14)"
          : "rgba(185, 59, 50, 0.08)"
        : theme.accentMist;

      ctx.save();
      drawRoundedRect(ctx, sealX, sealY, sealW, sealH, 6);
      ctx.fillStyle = sealBg;
      ctx.fill();
      ctx.strokeStyle = sealStroke;
      ctx.lineWidth = 1.3;
      ctx.stroke();

      // 朱砂双线内框，还原古籍印章气质
      if (isCinnabar) {
        drawRoundedRect(ctx, sealX + 2.5, sealY + 2.5, sealW - 5, sealH - 5, 4);
        ctx.strokeStyle = `${sealStroke}66`;
        ctx.lineWidth = 0.7;
        ctx.stroke();
      }

      ctx.fillStyle = sealStroke;
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillText(trimmedSeal, sealX + sealW / 2, sealY + sealH / 2 + 0.5);
      ctx.restore();
    }

    if (trimmedFooter) {
      ctx.save();
      ctx.fillStyle = isDark ? "#8d887e" : "#8a8a80";
      ctx.font = `400 12px ${bodyFont}`;
      ctx.textAlign = "left";
      ctx.textBaseline = "top";
      const maxFooterW = Math.max(120, contentW - sealWidthReserved);
      let footerLine = trimmedFooter;
      while (footerLine.length > 1 && ctx.measureText(footerLine).width > maxFooterW) {
        footerLine = `${footerLine.slice(0, -2)}…`;
      }
      ctx.fillText(footerLine, contentX, footerTop + 29);
      ctx.restore();
    }
  }

  // 6. 整页斜向平铺自定义水印（覆盖宣纸图文与插图）
  if (opts.watermarkEnabled && opts.watermarkText.trim()) {
    drawDiagonalWatermark(
      ctx,
      0,
      0,
      logicalWidth,
      totalHeight,
      opts.watermarkText,
      opts.watermarkDensity,
      isDark,
      bodyFont,
    );
  }

  return {
    dataUrl: canvas.toDataURL("image/png"),
    width: logicalWidth * scale,
    height: totalHeight * scale,
  };
}

export async function savePosterPng(
  dataUrl: string,
  title: string,
  isMobile: boolean,
): Promise<string | null> {
  let targetPath: string | null = null;
  if (!isMobile) {
    const safeTitle = (title.trim() || "素记长图").replace(/[\\/:*?"<>|]/g, "_").slice(0, 32);
    const chosen = await save({
      defaultPath: `${safeTitle}.png`,
      filters: [{ name: "PNG 长图", extensions: ["png"] }],
    });
    if (!chosen) return null;
    targetPath = chosen;
  }

  const savedPath = await invoke<string>("poster_export_png", {
    pngBase64: dataUrl,
    targetPath,
  });

  if (isMobile) {
    shareNativePosterImage(savedPath);
  }
  return savedPath;
}

/** v3.2.0：移动端直存系统相册（Pictures/素记/，免弹出分享面板），失败时自动回退系统分享。 */
export async function savePosterToGalleryPng(
  dataUrl: string,
): Promise<{ path: string; savedToGallery: boolean }> {
  const savedPath = await invoke<string>("poster_export_png", {
    pngBase64: dataUrl,
    targetPath: null,
  });
  const ok = saveNativePosterToGallery(savedPath);
  if (!ok) {
    shareNativePosterImage(savedPath);
  }
  return { path: savedPath, savedToGallery: ok };
}

/** v3.2.0：移动端一键调起系统分享菜单（微信 / QQ / 其他应用）。 */
export async function sharePosterPng(dataUrl: string): Promise<string> {
  const savedPath = await invoke<string>("poster_export_png", {
    pngBase64: dataUrl,
    targetPath: null,
  });
  shareNativePosterImage(savedPath);
  return savedPath;
}

export async function copyPosterToClipboard(dataUrl: string): Promise<void> {
  const res = await fetch(dataUrl);
  const blob = await res.blob();
  if (typeof ClipboardItem === "undefined" || !navigator.clipboard?.write) {
    throw new Error("当前环境不支持直接复制图片，请点击保存长图");
  }
  await navigator.clipboard.write([new ClipboardItem({ "image/png": blob })]);
}
