import type { AccentMode, FontChoice, PaperTexture, PaperThemeId, ThemeOption } from "./types";
import { syncFloatingCardTheme, syncNativeThemeMode } from "../platform/floatingBubble";
import {
  buildMonetTintedPaperSurface,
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
  paper: string;
  paperWarm: string;
  paperDeep: string;
  ink: string;
  inkSoft: string;
  inkFaint: string;
  inkGhost: string;
  accent: string;
  accentLight: string;
  accentMist: string;
  accentGlow: string;
  stone: string;
  cloud: string;
}

/** 五套静态东方宣纸主题（与莫奈彩韵彻底解耦）。 */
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
    inkFaint: "#8a8a80",
    inkGhost: "#b8b8ae",
    accent: "#2d5a3d",
    accentLight: "#3a7a52",
    accentMist: "#e8f0eb",
    accentGlow: "#d4e8da",
    stone: "#6b6b62",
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
    inkFaint: "#7d8999",
    inkGhost: "#adb6c4",
    accent: "#2b5b7a",
    accentLight: "#3b7499",
    accentMist: "#e4eef5",
    accentGlow: "#d2e4f0",
    stone: "#647182",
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
    inkFaint: "#748879",
    inkGhost: "#a4b6a8",
    accent: "#24593c",
    accentLight: "#31734f",
    accentMist: "#dcebe0",
    accentGlow: "#c8e0cf",
    stone: "#5c7061",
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
    inkFaint: "#9a9184",
    inkGhost: "#756d62",
    accent: "#68b584",
    accentLight: "#7cc998",
    accentMist: "#223328",
    accentGlow: "#2b4233",
    stone: "#8f8679",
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
    inkFaint: "#888f99",
    inkGhost: "#646b75",
    accent: "#4faa70",
    accentLight: "#62c285",
    accentMist: "#192c21",
    accentGlow: "#213a2b",
    stone: "#838a94",
    cloud: "#131517",
  },
] as const;

const PAPER_THEME_MAP = new Map<PaperThemeId, PaperThemeMeta>(
  PAPER_THEMES.map((item) => [item.id, item]),
);

const MONET_SURFACE_CSS_VARS = [
  "--color-paper",
  "--color-paper-warm",
  "--color-paper-deep",
  "--color-ink",
  "--color-ink-soft",
  "--color-ink-faint",
  "--color-ink-ghost",
  "--color-stone",
  "--color-cloud",
] as const;

const MONET_ACCENT_CSS_VARS = [
  "--color-bamboo",
  "--color-bamboo-light",
  "--color-bamboo-mist",
  "--color-bamboo-glow",
] as const;

export function normalizePaperTheme(value?: string | null): PaperThemeId {
  if (value && PAPER_THEME_MAP.has(value as PaperThemeId)) {
    return value as PaperThemeId;
  }
  return "xuan";
}

export function normalizeAccentMode(value?: string | null): AccentMode {
  return value === "monet" ? "monet" : "paper";
}

export function migrateLegacyAppearance(input: {
  theme?: ThemeOption | string | null;
  paperTheme?: string | null;
  accentMode?: string | null;
  monetTintPaper?: boolean | null;
  systemDark?: boolean;
}): {
  paperTheme: PaperThemeId;
  accentMode: AccentMode;
  monetTintPaper: boolean;
  migrated: boolean;
} {
  const isDark = input.theme === "dark" || (input.theme === "system" && Boolean(input.systemDark));
  const rawPaper = input.paperTheme ?? undefined;
  const tint = Boolean(input.monetTintPaper);
  if (rawPaper === "monet") {
    return {
      paperTheme: isDark ? "pine-ink" : "xuan",
      accentMode: "monet",
      monetTintPaper: tint,
      migrated: true,
    };
  }
  if (rawPaper && PAPER_THEME_MAP.has(rawPaper as PaperThemeId)) {
    return {
      paperTheme: rawPaper as PaperThemeId,
      accentMode: normalizeAccentMode(input.accentMode),
      monetTintPaper: tint,
      migrated: false,
    };
  }
  return {
    paperTheme: isDark ? "pine-ink" : "xuan",
    accentMode: normalizeAccentMode(input.accentMode),
    monetTintPaper: tint,
    migrated: Boolean(rawPaper),
  };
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

export function getPaperThemeMeta(id?: string | null): PaperThemeMeta {
  const normalized = normalizePaperTheme(id);
  return PAPER_THEME_MAP.get(normalized) ?? PAPER_THEMES[0];
}

/** 读取当前生效主题主色（支持莫奈彩韵或当前纸色，供液态玻璃无封面卡片棱镜折射使用）。 */
export function getActiveAccentHex(): string {
  if (typeof document !== "undefined") {
    const accentMode = document.documentElement.getAttribute("data-accent-mode");
    const mode = getCurrentResolvedModeFallback();
    if (accentMode === "monet") {
      return buildOrientalMonetPalette(getCachedMonetSeedHex(), mode).bamboo;
    }
    const paperId = document.documentElement.getAttribute("data-paper-theme");
    return getPaperThemeMeta(paperId).accent;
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
  const migrated = migrateLegacyAppearance({
    theme: resolvedMode,
    paperTheme,
    systemDark: resolvedMode === "dark",
  });
  const meta = getPaperThemeMeta(migrated.paperTheme);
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
  accentMode?: AccentMode | string,
  monetTintPaper?: boolean,
): void {
  const root = document.documentElement;
  const resolvedMode = resolveMode(option);
  const storedPaper =
    paperTheme ??
    (typeof localStorage !== "undefined" ? localStorage.getItem("paper-theme") : null) ??
    "xuan";
  const storedAccentMode =
    accentMode ??
    (typeof localStorage !== "undefined" ? localStorage.getItem("accent-mode") : null) ??
    "paper";
  const storedTintPaper =
    typeof monetTintPaper === "boolean"
      ? monetTintPaper
      : typeof localStorage !== "undefined" && localStorage.getItem("monet-tint-paper") === "on";

  const migrated = migrateLegacyAppearance({
    theme: resolvedMode,
    paperTheme: storedPaper,
    accentMode: storedAccentMode,
    monetTintPaper: storedTintPaper,
    systemDark: resolvedMode === "dark",
  });
  const normalizedPaper = migrated.paperTheme;
  const { resolvedPaper } = resolvePaperThemeForMode(option, normalizedPaper);
  const resolvedAccentMode = migrated.accentMode;
  const resolvedTintPaper = migrated.monetTintPaper;
  const meta = getPaperThemeMeta(resolvedPaper);
  applyPaperTexture(paperTexture);

  let effectivePaper = meta.paper;
  let effectivePaperWarm = meta.paperWarm;
  let effectivePaperDeep = meta.paperDeep;
  let effectiveInk = meta.ink;
  let effectiveInkSoft = meta.inkSoft;
  let effectiveAccent = meta.accent;
  let effectiveAccentMist = meta.accentMist;

  if (resolvedAccentMode === "monet") {
    const seed = getCachedMonetSeedHex();
    const p = buildOrientalMonetPalette(seed, resolvedMode);
    root.style.setProperty("--color-bamboo", p.bamboo);
    root.style.setProperty("--color-bamboo-light", p.bambooLight);
    root.style.setProperty("--color-bamboo-mist", p.bambooMist);
    root.style.setProperty("--color-bamboo-glow", p.bambooGlow);
    root.style.setProperty("--suji-accent-rgb", p.accentRgb);
    root.style.setProperty("--suji-prism-warm-rgb", p.prismWarmRgb);
    root.style.setProperty("--suji-prism-cool-rgb", p.prismCoolRgb);
    effectiveAccent = p.bamboo;
    effectiveAccentMist = p.bambooMist;

    if (resolvedTintPaper) {
      const surface = buildMonetTintedPaperSurface(meta, p);
      root.style.setProperty("--color-paper", surface.paper);
      root.style.setProperty("--color-paper-warm", surface.paperWarm);
      root.style.setProperty("--color-paper-deep", surface.paperDeep);
      root.style.setProperty("--color-ink", surface.ink);
      root.style.setProperty("--color-ink-soft", surface.inkSoft);
      root.style.setProperty("--color-ink-faint", surface.inkFaint);
      root.style.setProperty("--color-ink-ghost", surface.inkGhost);
      root.style.setProperty("--color-stone", surface.stone);
      root.style.setProperty("--color-cloud", surface.cloud);
      effectivePaper = surface.paper;
      effectivePaperWarm = surface.paperWarm;
      effectivePaperDeep = surface.paperDeep;
      effectiveInk = surface.ink;
      effectiveInkSoft = surface.inkSoft;
      try {
        localStorage.setItem("suji-monet-paper-hex", surface.paper);
      } catch {
        // 忽略异常
      }
    } else {
      for (const varName of MONET_SURFACE_CSS_VARS) {
        root.style.removeProperty(varName);
      }
    }
  } else {
    for (const varName of MONET_SURFACE_CSS_VARS) {
      root.style.removeProperty(varName);
    }
    for (const varName of MONET_ACCENT_CSS_VARS) {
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
    localStorage.setItem("accent-mode", resolvedAccentMode);
    localStorage.setItem("monet-tint-paper", resolvedTintPaper ? "on" : "off");
  } catch {
    // 无痕或受限环境下忽略 localStorage 异常
  }

  const isAndroidUa = typeof navigator !== "undefined" && /Android/i.test(navigator.userAgent);
  const tintAttr = resolvedTintPaper ? "on" : "off";
  const changed =
    root.getAttribute("data-theme") !== resolvedMode ||
    root.getAttribute("data-paper-theme") !== resolvedPaper ||
    root.getAttribute("data-accent-mode") !== resolvedAccentMode ||
    root.getAttribute("data-monet-tint-paper") !== tintAttr;
  if (changed) {
    // v3.2.1：移动端禁用全树 `*` theme-transition 避免切纸色时重绘 1500+ 节点阴影引发剧烈卡顿，直切瞬达 120fps
    if (!isAndroidUa) {
      root.classList.add("theme-transition");
      setTimeout(() => root.classList.remove("theme-transition"), 360);
    }
    root.setAttribute("data-theme", resolvedMode);
    root.setAttribute("data-paper-theme", resolvedPaper);
    root.setAttribute("data-accent-mode", resolvedAccentMode);
    root.setAttribute("data-monet-tint-paper", tintAttr);
  } else if (!root.hasAttribute("data-paper-theme")) {
    root.setAttribute("data-paper-theme", resolvedPaper);
    root.setAttribute("data-accent-mode", resolvedAccentMode);
    root.setAttribute("data-monet-tint-paper", tintAttr);
  }

  if (isAndroidUa) {
    root.style.backgroundColor = effectivePaper;
  }

  syncFloatingCardTheme({
    paper: effectivePaper,
    paperWarm: effectivePaperWarm,
    paperDeep: effectivePaperDeep,
    ink: effectiveInk,
    inkSoft: effectiveInkSoft,
    accent: effectiveAccent,
    accentMist: effectiveAccentMist,
    isDark: resolvedMode === "dark",
  });
  syncNativeThemeMode(option);
}

let systemListener: (() => void) | null = null;

export function watchSystemTheme(
  option: ThemeOption,
  paperTheme?: PaperThemeId | string,
  paperTexture?: PaperTexture | string,
  accentMode?: AccentMode | string,
  monetTintPaper?: boolean,
): () => void {
  if (systemListener) {
    systemListener();
    systemListener = null;
  }

  if (option !== "system") return () => {};

  const mql = window.matchMedia("(prefers-color-scheme: dark)");
  const handler = () => applyTheme("system", paperTheme, paperTexture, accentMode, monetTintPaper);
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
