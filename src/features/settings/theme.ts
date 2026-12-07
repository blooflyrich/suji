import type { FontChoice, PaperTexture, PaperThemeId, ThemeOption } from "./types";
import { syncFloatingCardTheme, syncNativeThemeMode } from "../platform/floatingBubble";
import {
  buildOrientalMonetPalette,
  getCachedMonetSeedHex,
  parseHexRgb,
  rgbToHsl,
  hslToRgb,
} from "./monet";

export interface PaperThemeMeta {
  id: PaperThemeId;
  name: string;
  subtitle: string;
  mode: "light" | "dark";
  /** 是否自动随日夜与系统壁纸动态取色（莫奈主题） */
  dynamic?: boolean;
  paper: string;
  paperWarm: string;
  paperDeep: string;
  ink: string;
  inkSoft: string;
  accent: string;
  accentMist: string;
  cloud: string;
}

/** v1.7.0 / v3.1.1：五套东方宣纸 + 第 6 套「莫奈（跟随壁纸）」动态纸色，全端与悬浮窗/桌面磁贴联动。 */
export const PAPER_THEMES: readonly PaperThemeMeta[] = [
  {
    id: "xuan",
    name: "宣纸",
    subtitle: "暖白竹青",
    mode: "light",
    paper: "#f6f3ec",
    paperWarm: "#f0ebe0",
    paperDeep: "#e8e1d3",
    ink: "#1a1a18",
    inkSoft: "#3d3d38",
    accent: "#2d5a3d",
    accentMist: "#e8f0eb",
    cloud: "#ffffff",
  },
  {
    id: "frost",
    name: "霜白",
    subtitle: "天青月白",
    mode: "light",
    paper: "#f6f8fb",
    paperWarm: "#edf1f7",
    paperDeep: "#dde4ee",
    ink: "#18202b",
    inkSoft: "#394452",
    accent: "#2b5b7a",
    accentMist: "#e4eef5",
    cloud: "#ffffff",
  },
  {
    id: "bamboo-mist",
    name: "竹露",
    subtitle: "浅青护眼",
    mode: "light",
    paper: "#eef4ef",
    paperWarm: "#e3ede5",
    paperDeep: "#cfe0d3",
    ink: "#1a241d",
    inkSoft: "#384a3d",
    accent: "#24593c",
    accentMist: "#dcebe0",
    cloud: "#f8fcf9",
  },
  {
    id: "parchment-dark",
    name: "暖羊皮",
    subtitle: "夜读暖暗",
    mode: "dark",
    paper: "#25211c",
    paperWarm: "#302b24",
    paperDeep: "#423b32",
    ink: "#ece5d8",
    inkSoft: "#c2b9aa",
    accent: "#68b584",
    accentMist: "#223328",
    cloud: "#1e1b17",
  },
  {
    id: "pine-ink",
    name: "松烟墨",
    subtitle: "深邃暗黑",
    mode: "dark",
    paper: "#191b1d",
    paperWarm: "#222528",
    paperDeep: "#32363b",
    ink: "#e5e7eb",
    inkSoft: "#b4b9c0",
    accent: "#4faa70",
    accentMist: "#192c21",
    cloud: "#131517",
  },
  {
    id: "monet",
    name: "莫奈",
    subtitle: "随壁纸日夜",
    mode: "light",
    dynamic: true,
    paper: "#f4f5f2",
    paperWarm: "#eaece7",
    paperDeep: "#dce0d8",
    ink: "#1a1c19",
    inkSoft: "#3d423c",
    accent: "#2d5a3d",
    accentMist: "#e5ede7",
    cloud: "#fcfdfb",
  },
] as const;

const PAPER_THEME_MAP = new Map<PaperThemeId, PaperThemeMeta>(
  PAPER_THEMES.map((item) => [item.id, item]),
);

const MONET_CSS_VAR_NAMES = [
  "--color-paper",
  "--color-paper-warm",
  "--color-paper-deep",
  "--color-ink",
  "--color-ink-soft",
  "--color-ink-faint",
  "--color-ink-ghost",
  "--color-bamboo",
  "--color-bamboo-light",
  "--color-bamboo-mist",
  "--color-bamboo-glow",
  "--color-stone",
  "--color-cloud",
] as const;

export function normalizePaperTheme(value?: string | null): PaperThemeId {
  if (value && PAPER_THEME_MAP.has(value as PaperThemeId)) {
    return value as PaperThemeId;
  }
  return "xuan";
}

function getCurrentResolvedModeFallback(): "light" | "dark" {
  if (typeof document !== "undefined") {
    const attr = document.documentElement.getAttribute("data-theme");
    if (attr === "dark" || attr === "light") return attr;
  }
  if (
    typeof window !== "undefined" &&
    window.matchMedia?.("(prefers-color-scheme: dark)").matches
  ) {
    return "dark";
  }
  return "light";
}

export function getPaperThemeMeta(
  id?: string | null,
  preferredMode?: "light" | "dark",
): PaperThemeMeta {
  const normalized = normalizePaperTheme(id);
  if (normalized === "monet") {
    const mode = preferredMode ?? getCurrentResolvedModeFallback();
    const p = buildOrientalMonetPalette(getCachedMonetSeedHex(), mode);
    return {
      id: "monet",
      name: "莫奈",
      subtitle: mode === "dark" ? "墨韵随壁纸" : "彩宣随壁纸",
      mode,
      dynamic: true,
      paper: p.paper,
      paperWarm: p.paperWarm,
      paperDeep: p.paperDeep,
      ink: p.ink,
      inkSoft: p.inkSoft,
      accent: p.bamboo,
      accentMist: p.bambooMist,
      cloud: p.cloud,
    };
  }
  return PAPER_THEME_MAP.get(normalized) ?? PAPER_THEMES[0];
}

/** 读取当前生效主题主色（供液态玻璃无封面卡片和谐棱镜折射使用）。 */
export function getActiveAccentHex(): string {
  if (typeof document !== "undefined") {
    const paperId = document.documentElement.getAttribute("data-paper-theme");
    const mode = getCurrentResolvedModeFallback();
    return getPaperThemeMeta(paperId, mode).accent;
  }
  return "#2d5a3d";
}

function resolveMode(option: ThemeOption): "light" | "dark" {
  if (option === "system") {
    return typeof window !== "undefined" &&
      window.matchMedia("(prefers-color-scheme: dark)").matches
      ? "dark"
      : "light";
  }
  return option;
}

export function resolvePaperThemeForMode(
  option: ThemeOption,
  paperTheme?: PaperThemeId | string,
): { resolvedMode: "light" | "dark"; resolvedPaper: PaperThemeId } {
  const resolvedMode = resolveMode(option);
  const normalized = normalizePaperTheme(paperTheme);
  if (normalized === "monet") {
    return { resolvedMode, resolvedPaper: "monet" };
  }
  const meta = getPaperThemeMeta(normalized, resolvedMode);
  if (meta.mode === resolvedMode) {
    return { resolvedMode, resolvedPaper: meta.id };
  }
  return {
    resolvedMode,
    resolvedPaper: resolvedMode === "dark" ? "pine-ink" : "xuan",
  };
}

export function normalizePaperTexture(value?: string | null): PaperTexture {
  if (value === "off" || value === "subtle" || value === "rich") return value;
  return "subtle";
}

export function applyPaperTexture(texture?: PaperTexture | string | null): void {
  const stored =
    texture ??
    (typeof localStorage !== "undefined" ? localStorage.getItem("paper-texture") : null) ??
    "subtle";
  const resolved = normalizePaperTexture(stored);
  try {
    localStorage.setItem("paper-texture", resolved);
  } catch {
    // 忽略无痕或受限环境异常
  }
  document.documentElement.setAttribute("data-paper-texture", resolved);
}

/** v3.0.3：开关瀑布流与列表卡片的「液态玻璃（Liquid Glass）」半透明折射质感。 */
export function applyLiquidGlassCards(enabled?: boolean | null): void {
  const resolved =
    typeof enabled === "boolean"
      ? enabled
      : typeof localStorage !== "undefined" && localStorage.getItem("card-glass") === "on";
  const attr = resolved ? "on" : "off";
  try {
    localStorage.setItem("card-glass", attr);
  } catch {
    // 忽略无痕或受限环境异常
  }
  document.documentElement.setAttribute("data-card-glass", attr);
}

export function applyTheme(
  option: ThemeOption,
  paperTheme?: PaperThemeId | string,
  paperTexture?: PaperTexture | string,
): void {
  const root = document.documentElement;
  const storedPaper =
    paperTheme ??
    (typeof localStorage !== "undefined" ? localStorage.getItem("paper-theme") : null) ??
    "xuan";
  const normalizedPaper = normalizePaperTheme(storedPaper);
  const { resolvedMode, resolvedPaper } = resolvePaperThemeForMode(option, normalizedPaper);
  const meta = getPaperThemeMeta(resolvedPaper, resolvedMode);
  applyPaperTexture(paperTexture);

  // 写入或清理「彩笺莫奈」动态 CSS 变量，并为全部 6 套纸色同步液态玻璃棱镜折射三色。
  if (resolvedPaper === "monet") {
    const seed = getCachedMonetSeedHex();
    const p = buildOrientalMonetPalette(seed, resolvedMode);
    const pLight = resolvedMode === "light" ? p : buildOrientalMonetPalette(seed, "light");
    const pDark = resolvedMode === "dark" ? p : buildOrientalMonetPalette(seed, "dark");
    root.style.setProperty("--color-paper", p.paper);
    root.style.setProperty("--color-paper-warm", p.paperWarm);
    root.style.setProperty("--color-paper-deep", p.paperDeep);
    root.style.setProperty("--color-ink", p.ink);
    root.style.setProperty("--color-ink-soft", p.inkSoft);
    root.style.setProperty("--color-ink-faint", p.inkFaint);
    root.style.setProperty("--color-ink-ghost", p.inkGhost);
    root.style.setProperty("--color-bamboo", p.bamboo);
    root.style.setProperty("--color-bamboo-light", p.bambooLight);
    root.style.setProperty("--color-bamboo-mist", p.bambooMist);
    root.style.setProperty("--color-bamboo-glow", p.bambooGlow);
    root.style.setProperty("--color-stone", p.stone);
    root.style.setProperty("--color-cloud", p.cloud);
    root.style.setProperty("--suji-accent-rgb", p.accentRgb);
    root.style.setProperty("--suji-prism-warm-rgb", p.prismWarmRgb);
    root.style.setProperty("--suji-prism-cool-rgb", p.prismCoolRgb);
    try {
      localStorage.setItem("suji-monet-paper-hex", p.paper);
      localStorage.setItem("suji-monet-paper-hex-light", pLight.paper);
      localStorage.setItem("suji-monet-paper-hex-dark", pDark.paper);
    } catch {
      // 忽略异常
    }
  } else {
    for (const varName of MONET_CSS_VAR_NAMES) {
      root.style.removeProperty(varName);
    }
    const [ar, ag, ab] = parseHexRgb(meta.accent);
    const [ah, as, al] = rgbToHsl(ar, ag, ab);
    const [wr, wg, wb] = hslToRgb(
      (ah + 28) % 360,
      Math.min(56, as + 8),
      resolvedMode === "dark" ? 62 : 50,
    );
    const [cr, cg, cb] = hslToRgb(
      (ah + 332) % 360,
      Math.min(56, as + 8),
      resolvedMode === "dark" ? 60 : Math.max(44, al + 6),
    );
    root.style.setProperty("--suji-accent-rgb", `${ar}, ${ag}, ${ab}`);
    root.style.setProperty("--suji-prism-warm-rgb", `${wr}, ${wg}, ${wb}`);
    root.style.setProperty("--suji-prism-cool-rgb", `${cr}, ${cg}, ${cb}`);
  }

  try {
    localStorage.setItem("theme-option", option);
    localStorage.setItem("theme-resolved", resolvedMode);
    localStorage.setItem("paper-theme", normalizedPaper);
    localStorage.setItem("paper-theme-resolved", resolvedPaper);
  } catch {
    // 无痕或受限环境下忽略 localStorage 异常
  }

  const isAndroidUa = typeof navigator !== "undefined" && /Android/i.test(navigator.userAgent);
  const changed =
    root.getAttribute("data-theme") !== resolvedMode ||
    root.getAttribute("data-paper-theme") !== resolvedPaper;
  if (changed) {
    // v3.2.1：移动端禁用全树 `*` theme-transition 避免切纸色时重绘 1500+ 节点阴影引发剧烈卡顿，直切瞬达 120fps
    if (!isAndroidUa) {
      root.classList.add("theme-transition");
      setTimeout(() => root.classList.remove("theme-transition"), 360);
    }
    root.setAttribute("data-theme", resolvedMode);
    root.setAttribute("data-paper-theme", resolvedPaper);
  } else if (!root.hasAttribute("data-paper-theme")) {
    root.setAttribute("data-paper-theme", resolvedPaper);
  }

  if (isAndroidUa) {
    root.style.backgroundColor = meta.paper;
  }

  syncFloatingCardTheme({
    paper: meta.paper,
    paperWarm: meta.paperWarm,
    paperDeep: meta.paperDeep,
    ink: meta.ink,
    inkSoft: meta.inkSoft,
    accent: meta.accent,
    accentMist: meta.accentMist,
    isDark: resolvedMode === "dark",
  });
  syncNativeThemeMode(option);
}

let systemListener: (() => void) | null = null;

export function watchSystemTheme(
  option: ThemeOption,
  paperTheme?: PaperThemeId | string,
): () => void {
  if (systemListener) {
    systemListener();
    systemListener = null;
  }

  if (option !== "system") return () => {};

  const mql = window.matchMedia("(prefers-color-scheme: dark)");
  const handler = () => applyTheme("system", paperTheme);
  mql.addEventListener("change", handler);

  const cleanup = () => {
    mql.removeEventListener("change", handler);
    // 仅当自己仍是当前单例时才清空全局引用；否则会把后来者
    // （如设置面板刚注册的监听）的注销入口抹掉，造成监听泄漏
    if (systemListener === cleanup) {
      systemListener = null;
    }
  };
  systemListener = cleanup;
  return cleanup;
}

const SYSTEM_FONT_STACK =
  '-apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif';
const SERIF_FONT_STACK =
  '"Source Han Serif SC", "Songti SC", "Noto Serif CJK SC", "STSong", "SimSun", Georgia, serif';
const CSS_GENERIC_FONTS = new Set([
  "serif",
  "sans-serif",
  "monospace",
  "cursive",
  "fantasy",
  "system-ui",
  "ui-sans-serif",
  "ui-serif",
  "ui-monospace",
  "ui-rounded",
]);

export function sanitizeCustomFontList(raw: string | undefined): string {
  const cleaned = (raw ?? "").replace(/[;{}\r\n]/g, "").trim();
  if (!cleaned) return "";
  const parts = cleaned
    .split(",")
    .map((item) =>
      item
        .trim()
        .replace(/^["']+|["']+$/g, "")
        .replace(/["'\\]/g, "")
        .trim(),
    )
    .filter(Boolean);
  if (parts.length === 0) return "";
  return parts
    .map((name) => {
      const lower = name.toLowerCase();
      if (CSS_GENERIC_FONTS.has(lower)) return lower;
      return `"${name}"`;
    })
    .join(", ");
}

/** 计算指定字体选择对应的 CSS font-family；返回 null 表示使用默认鸿蒙黑体变量。 */
export function resolveFontStack(
  fontChoice: FontChoice | string | undefined,
  customFontFamily?: string,
): string | null {
  if (fontChoice === "system") return SYSTEM_FONT_STACK;
  if (fontChoice === "serif") return SERIF_FONT_STACK;
  if (fontChoice === "custom") {
    const custom = sanitizeCustomFontList(customFontFamily);
    if (!custom) return null;
    return `${custom}, ${SYSTEM_FONT_STACK}`;
  }
  return null;
}

/** 将全局字体偏好同步至根节点 CSS 变量（不覆盖代码块 --font-mono）。 */
export function applyFontConfig(
  fontChoice: FontChoice | string | undefined,
  customFontFamily?: string,
): void {
  if (typeof document === "undefined") return;
  const root = document.documentElement;
  const stack = resolveFontStack(fontChoice, customFontFamily);
  if (stack) {
    root.style.setProperty("--font-body", stack);
    root.style.setProperty("--font-display", stack);
  } else {
    root.style.removeProperty("--font-body");
    root.style.removeProperty("--font-display");
  }
}
