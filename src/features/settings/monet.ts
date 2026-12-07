import { invoke } from "@tauri-apps/api/core";
import { getNativeMonetSeedHex } from "../platform/floatingBubble";

export interface OrientalMonetPalette {
  mode: "light" | "dark";
  seedHex: string;
  paper: string;
  paperWarm: string;
  paperDeep: string;
  ink: string;
  inkSoft: string;
  inkFaint: string;
  inkGhost: string;
  bamboo: string;
  bambooLight: string;
  bambooMist: string;
  bambooGlow: string;
  stone: string;
  cloud: string;
  /** 供液态玻璃焦散、边沿折射与暗匣氛围使用的 "r, g, b" 字符串 */
  accentRgb: string;
  /** 暖/冷互补微光（用于无封面图卡片顶部天光与底部折射形成真实棱镜色温差） */
  prismWarmRgb: string;
  prismCoolRgb: string;
}

export interface DesignerMonetPreset {
  id: string;
  name: string;
  subtitle: string;
  hex: string;
}

/** v3.2.2：8 款画廊级低饱和东方矿物色谱（无截断二字雅名，深浅纸色均温润耐看）。 */
export const DESIGNER_MONET_PRESETS: readonly DesignerMonetPreset[] = [
  { id: "mist-pine", name: "松雾", subtitle: "清雅苔绿", hex: "#627868" },
  { id: "slate-blue", name: "远山", subtitle: "雾岚黛蓝", hex: "#56728c" },
  { id: "mocha", name: "摩卡", subtitle: "温润暖棕", hex: "#8c6d58" },
  { id: "terracotta", name: "陶土", subtitle: "窑变赤陶", hex: "#a86452" },
  { id: "smoked-plum", name: "烟梅", subtitle: "柔雾蔷薇", hex: "#9e6978" },
  { id: "wisteria", name: "暮岚", subtitle: "静谧紫藤", hex: "#776b94" },
  { id: "amber", name: "琥珀", subtitle: "檀香鎏金", hex: "#a18452" },
  { id: "graphite", name: "钛墨", subtitle: "极简石墨", hex: "#5e6268" },
] as const;

const DEFAULT_SEED_HEX = "#56728c";
const STORAGE_KEY = "suji-monet-seed-hex";
const MANUAL_STORAGE_KEY = "suji-monet-manual-seed-hex";

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v));
}

export function normalizeHexColor(value?: string | null): string | null {
  if (!value) return null;
  const trimmed = value.trim().toLowerCase();
  if (/^#[0-9a-f]{6}$/.test(trimmed)) return trimmed;
  if (/^[0-9a-f]{6}$/.test(trimmed)) return `#${trimmed}`;
  return null;
}

export function parseHexRgb(hex: string): [number, number, number] {
  const normalized = normalizeHexColor(hex) ?? DEFAULT_SEED_HEX;
  const n = Number.parseInt(normalized.slice(1), 16);
  return [(n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff];
}

export function rgbToHex(r: number, g: number, b: number): string {
  const toHex = (c: number) => clamp(Math.round(c), 0, 255).toString(16).padStart(2, "0");
  return `#${toHex(r)}${toHex(g)}${toHex(b)}`;
}

/** 精确 RGB 线性混色（weight = 0 返回原纸色，weight = 1 返回目标莫奈色）。 */
export function mixHexColors(baseHex: string, targetHex: string, weight: number): string {
  const w = clamp(weight, 0, 1);
  const [br, bg, bb] = parseHexRgb(baseHex);
  const [tr, tg, tb] = parseHexRgb(targetHex);
  return rgbToHex(br + (tr - br) * w, bg + (tg - bg) * w, bb + (tb - bb) * w);
}

export interface PaperSurfaceColors {
  paper: string;
  paperWarm: string;
  paperDeep: string;
  ink: string;
  inkSoft: string;
  inkFaint: string;
  inkGhost: string;
  stone: string;
  cloud: string;
}

/** 在所选 5 款静态东方纸色上混入柔和莫奈纸染，同时严格维持浅/深明度与对比度区分。 */
export function buildMonetTintedPaperSurface(
  base: PaperSurfaceColors,
  monet: OrientalMonetPalette,
): PaperSurfaceColors {
  return {
    paper: mixHexColors(base.paper, monet.paper, 0.62),
    paperWarm: mixHexColors(base.paperWarm, monet.paperWarm, 0.62),
    paperDeep: mixHexColors(base.paperDeep, monet.paperDeep, 0.62),
    ink: mixHexColors(base.ink, monet.ink, 0.35),
    inkSoft: mixHexColors(base.inkSoft, monet.inkSoft, 0.35),
    inkFaint: mixHexColors(base.inkFaint, monet.inkFaint, 0.35),
    inkGhost: mixHexColors(base.inkGhost, monet.inkGhost, 0.35),
    stone: mixHexColors(base.stone, monet.stone, 0.35),
    cloud: mixHexColors(base.cloud, monet.cloud, 0.45),
  };
}

/** RGB (0–255) -> HSL (h: 0–360, s: 0–100, l: 0–100) */
export function rgbToHsl(r: number, g: number, b: number): [number, number, number] {
  const rn = clamp(r, 0, 255) / 255;
  const gn = clamp(g, 0, 255) / 255;
  const bn = clamp(b, 0, 255) / 255;
  const max = Math.max(rn, gn, bn);
  const min = Math.min(rn, gn, bn);
  const l = (max + min) / 2;
  const d = max - min;
  if (d === 0) return [0, 0, l * 100];
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
  let h = 0;
  if (max === rn) h = (gn - bn) / d + (gn < bn ? 6 : 0);
  else if (max === gn) h = (bn - rn) / d + 2;
  else h = (rn - gn) / d + 4;
  return [(h * 60 + 360) % 360, s * 100, l * 100];
}

/** HSL (h: 0–360, s: 0–100, l: 0–100) -> RGB (0–255) */
export function hslToRgb(h: number, s: number, l: number): [number, number, number] {
  const hn = ((h % 360) + 360) % 360;
  const sn = clamp(s, 0, 100) / 100;
  const ln = clamp(l, 0, 100) / 100;
  if (sn === 0) {
    const v = Math.round(ln * 255);
    return [v, v, v];
  }
  const q = ln < 0.5 ? ln * (1 + sn) : ln + sn - ln * sn;
  const p = 2 * ln - q;
  const hue2rgb = (t: number) => {
    let tt = t;
    if (tt < 0) tt += 1;
    if (tt > 1) tt -= 1;
    if (tt < 1 / 6) return p + (q - p) * 6 * tt;
    if (tt < 1 / 2) return q;
    if (tt < 2 / 3) return p + (q - p) * (2 / 3 - tt) * 6;
    return p;
  };
  const hUnit = hn / 360;
  return [
    Math.round(hue2rgb(hUnit + 1 / 3) * 255),
    Math.round(hue2rgb(hUnit) * 255),
    Math.round(hue2rgb(hUnit - 1 / 3) * 255),
  ];
}

export function hslToHex(h: number, s: number, l: number): string {
  const [r, g, b] = hslToRgb(h, s, l);
  return rgbToHex(r, g, b);
}

function hslHex(h: number, s: number, l: number): string {
  return hslToHex(h, s, l);
}

function hslRgbStr(h: number, s: number, l: number): string {
  const [r, g, b] = hslToRgb(h, s, l);
  return `${r}, ${g}, ${b}`;
}

/**
 * v3.2.1「彩笺莫奈」东方低饱和矿物护栏算法：
 * - 忠实保留壁纸或自选色的真实色相（摩卡暖棕 / 远山雾蓝 / 烟熏玫瑰 / 赤陶红等绝不漂绿）；
 * - 若壁纸或自选色为极简无彩色（如三星 #5E5E5F 钛空石墨灰，rawS < 6%），
 *   生成纯净高级的「钛空石墨 · 极简黑白墨韵」，绝不强行拐成竹青绿！
 * - 浅色模式锁定 96% 高明度淡彩宣纸，深色模式锁定 12% 静谧暗墨底。
 */
export function buildOrientalMonetPalette(
  seedHex: string | null | undefined,
  mode: "light" | "dark",
): OrientalMonetPalette {
  const normalized = normalizeHexColor(seedHex) ?? DEFAULT_SEED_HEX;
  const [r, g, b] = parseHexRgb(normalized);
  const [rawH, rawS] = rgbToHsl(r, g, b);
  const isAchromatic = rawS < 6;

  if (isAchromatic) {
    // 极简无彩色（钛空石墨 / 铅灰 / 黑白壁纸）：保留冷暖倾向但不强塞绿色！
    const neutralH = rawS >= 1.5 ? rawH : 215;
    if (mode === "dark") {
      return {
        mode: "dark",
        seedHex: normalized,
        paper: hslHex(neutralH, 4, 11.5),
        paperWarm: hslHex(neutralH, 4, 15.5),
        paperDeep: hslHex(neutralH, 5, 22.0),
        ink: hslHex(neutralH, 4, 92.0),
        inkSoft: hslHex(neutralH, 4, 74.0),
        inkFaint: hslHex(neutralH, 4, 56.0),
        inkGhost: hslHex(neutralH, 4, 42.0),
        bamboo: hslHex(neutralH, 8, 72.0),
        bambooLight: hslHex(neutralH, 8, 80.0),
        bambooMist: hslHex(neutralH, 6, 20.0),
        bambooGlow: hslHex(neutralH, 7, 26.0),
        stone: hslHex(neutralH, 4, 58.0),
        cloud: hslHex(neutralH, 4, 9.2),
        accentRgb: hslRgbStr(neutralH, 10, 68),
        prismWarmRgb: hslRgbStr(36, 12, 64),
        prismCoolRgb: hslRgbStr(215, 14, 62),
      };
    }
    return {
      mode: "light",
      seedHex: normalized,
      paper: hslHex(neutralH, 4, 96.6),
      paperWarm: hslHex(neutralH, 5, 93.2),
      paperDeep: hslHex(neutralH, 6, 87.4),
      ink: hslHex(neutralH, 6, 11.5),
      inkSoft: hslHex(neutralH, 5, 25.0),
      inkFaint: hslHex(neutralH, 4, 44.0),
      inkGhost: hslHex(neutralH, 4, 60.0),
      bamboo: hslHex(neutralH, 9, 31.0),
      bambooLight: hslHex(neutralH, 8, 40.0),
      bambooMist: hslHex(neutralH, 6, 90.5),
      bambooGlow: hslHex(neutralH, 8, 84.0),
      stone: hslHex(neutralH, 4, 44.0),
      cloud: hslHex(neutralH, 3, 99.4),
      accentRgb: hslRgbStr(neutralH, 10, 46),
      prismWarmRgb: hslRgbStr(34, 14, 54),
      prismCoolRgb: hslRgbStr(215, 16, 52),
    };
  }

  const effectiveH = rawH;
  const effectiveS = rawS;

  // 黄/黄绿色相在浅底上天生偏亮，略降明度保足 WCAG 文字可读性
  const isBrightYellowBand = effectiveH >= 42 && effectiveH <= 98;
  const accentLightL = isBrightYellowBand ? 31 : 35;

  const prismWarmH = (effectiveH + 26) % 360;
  const prismCoolH = (effectiveH + 332) % 360;

  if (mode === "dark") {
    const paperS = clamp(effectiveS * 0.28, 9, 19);
    const accentS = clamp(effectiveS * 0.82, 28, 56);
    return {
      mode: "dark",
      seedHex: normalized,
      paper: hslHex(effectiveH, paperS, 12.2),
      paperWarm: hslHex(effectiveH, clamp(paperS + 2, 10, 21), 16.2),
      paperDeep: hslHex(effectiveH, clamp(paperS + 3, 11, 23), 22.8),
      ink: hslHex(effectiveH, clamp(paperS * 0.7, 5, 13), 91.5),
      inkSoft: hslHex(effectiveH, clamp(paperS * 0.65, 5, 12), 74.0),
      inkFaint: hslHex(effectiveH, clamp(paperS * 0.55, 4, 10), 56.0),
      inkGhost: hslHex(effectiveH, clamp(paperS * 0.45, 4, 9), 42.0),
      bamboo: hslHex(effectiveH, accentS, 65),
      bambooLight: hslHex(effectiveH, clamp(accentS + 4, 32, 60), 74),
      bambooMist: hslHex(effectiveH, clamp(effectiveS * 0.4, 14, 28), 19.5),
      bambooGlow: hslHex(effectiveH, clamp(effectiveS * 0.45, 16, 32), 25.5),
      stone: hslHex(effectiveH, clamp(paperS * 0.55, 5, 12), 57.0),
      cloud: hslHex(effectiveH, clamp(paperS * 0.9, 7, 15), 9.6),
      accentRgb: hslRgbStr(effectiveH, clamp(accentS + 8, 34, 62), 64),
      prismWarmRgb: hslRgbStr(prismWarmH, clamp(accentS + 6, 30, 56), 62),
      prismCoolRgb: hslRgbStr(prismCoolH, clamp(accentS + 6, 30, 56), 60),
    };
  }

  const paperS = clamp(effectiveS * 0.34, 10, 21);
  const accentS = clamp(effectiveS * 0.85, 26, 52);
  return {
    mode: "light",
    seedHex: normalized,
    paper: hslHex(effectiveH, paperS, 96.2),
    paperWarm: hslHex(effectiveH, clamp(paperS + 3, 13, 24), 92.8),
    paperDeep: hslHex(effectiveH, clamp(paperS + 3, 13, 24), 87.2),
    ink: hslHex(effectiveH, clamp(paperS * 0.7, 7, 16), 11.8),
    inkSoft: hslHex(effectiveH, clamp(paperS * 0.65, 7, 15), 24.5),
    inkFaint: hslHex(effectiveH, clamp(paperS * 0.55, 5, 13), 43.5),
    inkGhost: hslHex(effectiveH, clamp(paperS * 0.45, 5, 11), 60.0),
    bamboo: hslHex(effectiveH, accentS, accentLightL),
    bambooLight: hslHex(effectiveH, clamp(accentS - 2, 24, 50), accentLightL + 8),
    bambooMist: hslHex(effectiveH, clamp(effectiveS * 0.48, 18, 36), 90.2),
    bambooGlow: hslHex(effectiveH, clamp(effectiveS * 0.52, 20, 40), 84.5),
    stone: hslHex(effectiveH, clamp(paperS * 0.5, 6, 13), 42.0),
    cloud: hslHex(effectiveH, clamp(paperS * 0.6, 6, 14), 99.2),
    accentRgb: hslRgbStr(effectiveH, clamp(accentS + 10, 32, 58), 45),
    prismWarmRgb: hslRgbStr(prismWarmH, clamp(accentS + 8, 30, 54), 50),
    prismCoolRgb: hslRgbStr(prismCoolH, clamp(accentS + 8, 30, 54), 48),
  };
}

/** 将任意提取到的主色（如封面图平均色或标签色）柔化为适合液态玻璃折射的 "r, g, b"。 */
export function harmonizeGlassTintRgb(r: number, g: number, b: number, isDark = false): string {
  const [h, s] = rgbToHsl(r, g, b);
  const safeH = s < 8 ? 144 : h;
  const safeS = clamp(s < 8 ? 30 : s * 0.85, 30, 62);
  const safeL = isDark ? 62 : 48;
  return hslRgbStr(safeH, safeS, safeL);
}

/** 按稳定字符串哈希微偏移主题主色相（±18°），让无主图卡片也呈现细腻独特的棱镜色泽。 */
export function deriveCardFallbackPrismRgb(
  seedKey: string,
  baseHex: string,
  isDark = false,
): string {
  let hash = 0;
  for (let i = 0; i < seedKey.length; i += 1) {
    hash = (hash * 31 + seedKey.charCodeAt(i)) | 0;
  }
  const hueOffset = (Math.abs(hash) % 37) - 18; // -18° ~ +18°
  const [r, g, b] = parseHexRgb(baseHex);
  const [h, s] = rgbToHsl(r, g, b);
  const safeH = ((s < 8 ? 144 : h) + hueOffset + 360) % 360;
  const safeS = clamp(s < 8 ? 34 : s * 0.85, 32, 58);
  const safeL = isDark ? 63 : 47;
  return hslRgbStr(safeH, safeS, safeL);
}

export function getManualMonetSeedHex(): string | null {
  try {
    return normalizeHexColor(localStorage.getItem(MANUAL_STORAGE_KEY));
  } catch {
    return null;
  }
}

export function setManualMonetSeedHex(hex: string | null): void {
  try {
    if (!hex) {
      localStorage.removeItem(MANUAL_STORAGE_KEY);
      return;
    }
    const normalized = normalizeHexColor(hex);
    if (normalized) {
      localStorage.setItem(MANUAL_STORAGE_KEY, normalized);
    }
  } catch {
    // 忽略受限环境
  }
}

export function getCachedMonetSeedHex(): string {
  // 若用户在设置页手动指定了自定义彩笺色，优先尊重用户选择
  const manual = getManualMonetSeedHex();
  if (manual) return manual;
  // Android 原生壁纸取色同步桥优先：首帧就能拿到实时壁纸莫奈色
  const nativeHex = getNativeMonetSeedHex();
  if (nativeHex) {
    setCachedMonetSeedHex(nativeHex);
    return nativeHex;
  }
  try {
    const cached = normalizeHexColor(localStorage.getItem(STORAGE_KEY));
    if (cached) return cached;
  } catch {
    // 忽略受限环境
  }
  return DEFAULT_SEED_HEX;
}

export function setCachedMonetSeedHex(hex: string): void {
  const normalized = normalizeHexColor(hex);
  if (!normalized) return;
  try {
    localStorage.setItem(STORAGE_KEY, normalized);
  } catch {
    // 忽略受限环境
  }
}

/** 异步拉取桌面端（Windows DWM）或 Android 原生系统莫奈主色并写入缓存；forceWallpaper=true 时清除手动色覆盖。 */
export async function refreshSystemMonetSeedHex(forceWallpaper = false): Promise<string> {
  if (forceWallpaper) {
    setManualMonetSeedHex(null);
  } else {
    const manual = getManualMonetSeedHex();
    if (manual) return manual;
  }
  const nativeHex = getNativeMonetSeedHex();
  if (nativeHex) {
    setCachedMonetSeedHex(nativeHex);
    return nativeHex;
  }
  try {
    const fromRust = await invoke<string | null>("system_accent_color");
    const normalized = normalizeHexColor(fromRust);
    if (normalized) {
      setCachedMonetSeedHex(normalized);
      return normalized;
    }
  } catch {
    // 非 Tauri 环境或无系统色时保持缓存/默认
  }
  return getCachedMonetSeedHex();
}
