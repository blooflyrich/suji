import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, MouseEvent, ReactNode } from "react";
import type { TFunction } from "i18next";
import { convertFileSrc } from "@tauri-apps/api/core";
import type { NoteMetadata } from "../features/notes/types";
import { resolveMarkdownImageSrc } from "../features/markdown/imageSrc";
import {
  displayPreview,
  formatShortDate,
  getDisplayTitle,
  isTallPortraitAspect,
  shouldShowNoteCover,
} from "../features/notes/noteUtils";
import { getTagPigment, getTagStyleVars } from "../features/tags/tagUtils";
import {
  deriveCardFallbackPrismRgb,
  harmonizeGlassTintRgb,
  parseHexRgb,
} from "../features/settings/monet";
import { getActiveAccentHex } from "../features/settings/theme";
import { triggerNativeHaptic } from "../features/platform/floatingBubble";

/** v3.1.1 / v3.2.2：封面图原始主色与宽高比缓存，切回瀑布流第 0 帧即预留精确封面高度且深浅切换实时重算折射光。 */
const coverRawRgbCache = new Map<string, [number, number, number]>();
const coverAspectCache = new Map<string, number>();
let sharedSampleCanvas: HTMLCanvasElement | null = null;

function sampleImageRawRgb(
  img: HTMLImageElement,
  cacheKey: string,
): [number, number, number] | null {
  const cached = coverRawRgbCache.get(cacheKey);
  if (cached) return cached;
  try {
    if (!sharedSampleCanvas) {
      sharedSampleCanvas = document.createElement("canvas");
      sharedSampleCanvas.width = 12;
      sharedSampleCanvas.height = 12;
    }
    const ctx = sharedSampleCanvas.getContext("2d", { willReadFrequently: true });
    if (!ctx) return null;
    ctx.clearRect(0, 0, 12, 12);
    ctx.drawImage(img, 0, 0, 12, 12);
    const { data } = ctx.getImageData(0, 0, 12, 12);
    let rSum = 0;
    let gSum = 0;
    let bSum = 0;
    let weightSum = 0;
    for (let i = 0; i < data.length; i += 4) {
      const a = data[i + 3];
      if (a < 128) continue;
      const r = data[i];
      const g = data[i + 1];
      const b = data[i + 2];
      const max = Math.max(r, g, b);
      const min = Math.min(r, g, b);
      const chroma = max - min;
      // 跳过纯黑与纯白底像素，按色度加权提取封面最真实的色彩气质
      if (max < 24 || min > 236) continue;
      const w = 1 + (chroma / 255) * 4;
      rSum += r * w;
      gSum += g * w;
      bSum += b * w;
      weightSum += w;
    }
    if (weightSum <= 0) return null;
    const raw: [number, number, number] = [rSum / weightSum, gSum / weightSum, bSum / weightSum];
    if (coverRawRgbCache.size > 180) {
      const firstKey = coverRawRgbCache.keys().next().value;
      if (firstKey) coverRawRgbCache.delete(firstKey);
    }
    coverRawRgbCache.set(cacheKey, raw);
    return raw;
  } catch {
    return null;
  }
}

let cachedHighlightQuery = "";
let cachedHighlightRegex: RegExp | null = null;

function getHighlightRegex(query?: string): RegExp | null {
  const normalized = (query ?? "").trim();
  if (!normalized) return null;
  if (normalized === cachedHighlightQuery) return cachedHighlightRegex;
  const terms = normalized.split(/\s+/u).filter(Boolean);
  if (terms.length === 0) {
    cachedHighlightQuery = normalized;
    cachedHighlightRegex = null;
    return null;
  }
  const escaped = terms.map((term) => term.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  cachedHighlightQuery = normalized;
  cachedHighlightRegex = new RegExp(`(${escaped.join("|")})`, "giu");
  return cachedHighlightRegex;
}

function highlightText(text: string, query?: string): ReactNode {
  if (!text) return text;
  const regex = getHighlightRegex(query);
  if (!regex) return text;
  const parts = text.split(regex);
  if (parts.length <= 1) return text;
  return parts.map((part, idx) =>
    idx % 2 === 1 ? (
      <mark key={idx} className="bg-bamboo/18 text-bamboo font-medium rounded-[3px] px-0.5">
        {part}
      </mark>
    ) : (
      part
    ),
  );
}

interface WallCardProps {
  note: NoteMetadata;
  isSelected: boolean;
  isMobile?: boolean;
  themeKey?: string;
  activeTagSet: Set<string>;
  imageBaseDir?: string;
  searchQuery?: string;
  snippetOverride?: string;
  ocrMatched?: boolean;
  t: TFunction;
  onRegisterCard: (id: string, el: HTMLDivElement | null) => void;
  onSelect: (id: string) => void;
  onContextMenu: (event: MouseEvent<HTMLElement>, noteId: string) => void;
  onMobileLongPress?: (noteId: string) => void;
  onTogglePin: (id: string) => void;
  onTagClick?: (tag: string, forceMulti: boolean) => void;
}

const WallCard = memo(function WallCard({
  note,
  isSelected,
  isMobile = false,
  themeKey = "",
  activeTagSet,
  imageBaseDir,
  searchQuery,
  snippetOverride,
  ocrMatched = false,
  t,
  onRegisterCard,
  onSelect,
  onContextMenu,
  onMobileLongPress,
  onTogglePin,
  onTagClick,
}: WallCardProps) {
  const [imgFailed, setImgFailed] = useState(false);
  const hasLeadingCover = shouldShowNoteCover(note);
  const coverUrl = useMemo(() => {
    if (!hasLeadingCover || !note.coverImage) return "";
    return resolveMarkdownImageSrc(note.coverImage, imageBaseDir, convertFileSrc);
  }, [hasLeadingCover, note.coverImage, imageBaseDir]);
  const [coverRawRgb, setCoverRawRgb] = useState<[number, number, number] | null>(() =>
    coverUrl ? (coverRawRgbCache.get(coverUrl) ?? null) : null,
  );
  const [coverAspect, setCoverAspect] = useState<number>(() =>
    coverUrl ? (coverAspectCache.get(coverUrl) ?? 4 / 3) : 4 / 3,
  );
  const longPressTimerRef = useRef<number | null>(null);
  const longPressOriginRef = useRef<{ x: number; y: number } | null>(null);
  const suppressClickRef = useRef(false);

  useEffect(() => {
    setImgFailed(false);
    setCoverRawRgb(coverUrl ? (coverRawRgbCache.get(coverUrl) ?? null) : null);
    setCoverAspect(coverUrl ? (coverAspectCache.get(coverUrl) ?? 4 / 3) : 4 / 3);
  }, [coverUrl]);

  useEffect(() => {
    return () => {
      if (longPressTimerRef.current !== null) {
        window.clearTimeout(longPressTimerRef.current);
      }
    };
  }, []);

  const isMasked = note.privacy === "masked";
  const isVaultNote = note.privacy === "vault";
  const previewText =
    displayPreview(snippetOverride ?? note.preview) ||
    (note.hasAudio ? "语音记录" : t("common.blankNote", { defaultValue: "空白笔记" }));
  // v3.1.0：层级 A 防窥遮罩笔记绝不展示封面图与正文摘要，防止恢复码/密码截图在瀑布流暴露。
  const showCover = Boolean(!isMasked && coverUrl && !imgFailed);
  const isVoiceOnlyCard = Boolean(
    !isMasked && note.hasAudio && !showCover && !displayPreview(snippetOverride ?? note.preview),
  );
  const tags = note.tags ?? [];
  const visibleTags = tags.slice(0, 3);
  const extraTagCount = Math.max(0, tags.length - visibleTags.length);

  // v3.1.1 / v3.2.2：单卡液态玻璃折射光色随深浅主题与莫奈实时更新，有封面取封面主色，无封面取首枚印签或主题棱镜色
  const cardRefractRgb = useMemo(() => {
    void themeKey;
    const isDark =
      typeof document !== "undefined" &&
      document.documentElement.getAttribute("data-theme") === "dark";
    if (!isMasked && coverRawRgb) {
      return harmonizeGlassTintRgb(coverRawRgb[0], coverRawRgb[1], coverRawRgb[2], isDark);
    }
    if (tags.length > 0) {
      const pigment = getTagPigment(tags[0]);
      const [pr, pg, pb] = parseHexRgb(isDark ? pigment.dark : pigment.light);
      return harmonizeGlassTintRgb(pr, pg, pb, isDark);
    }
    return deriveCardFallbackPrismRgb(note.id, getActiveAccentHex(), isDark);
  }, [isMasked, coverRawRgb, tags, note.id, themeKey]);

  const cancelLongPress = useCallback(() => {
    if (longPressTimerRef.current !== null) {
      window.clearTimeout(longPressTimerRef.current);
      longPressTimerRef.current = null;
    }
    longPressOriginRef.current = null;
  }, []);

  const setCardRef = useCallback(
    (el: HTMLDivElement | null) => {
      onRegisterCard(note.id, el);
    },
    [note.id, onRegisterCard],
  );

  return (
    <div
      ref={setCardRef}
      role="button"
      tabIndex={0}
      style={{ "--card-refract-rgb": cardRefractRgb } as CSSProperties}
      onClick={() => {
        if (suppressClickRef.current) {
          suppressClickRef.current = false;
          return;
        }
        onSelect(note.id);
      }}
      onKeyDown={(e) => {
        if (e.key === "Enter" || e.key === " ") {
          e.preventDefault();
          onSelect(note.id);
        }
      }}
      onContextMenu={(e) => {
        if (isMobile && onMobileLongPress) {
          e.preventDefault();
          e.stopPropagation();
          onMobileLongPress(note.id);
          return;
        }
        onContextMenu(e, note.id);
      }}
      onTouchStart={
        isMobile && onMobileLongPress
          ? (e) => {
              if (e.touches.length !== 1) return;
              const t0 = e.touches[0];
              longPressOriginRef.current = { x: t0.clientX, y: t0.clientY };
              if (longPressTimerRef.current !== null) {
                window.clearTimeout(longPressTimerRef.current);
              }
              longPressTimerRef.current = window.setTimeout(() => {
                longPressTimerRef.current = null;
                suppressClickRef.current = true;
                triggerNativeHaptic("light");
                onMobileLongPress(note.id);
                window.setTimeout(() => {
                  suppressClickRef.current = false;
                }, 380);
              }, 420);
            }
          : undefined
      }
      onTouchMove={
        isMobile && onMobileLongPress
          ? (e) => {
              const origin = longPressOriginRef.current;
              if (!origin || e.touches.length !== 1) {
                cancelLongPress();
                return;
              }
              const t0 = e.touches[0];
              if (Math.hypot(t0.clientX - origin.x, t0.clientY - origin.y) > 10) {
                cancelLongPress();
              }
            }
          : undefined
      }
      onTouchEnd={isMobile && onMobileLongPress ? cancelLongPress : undefined}
      onTouchCancel={isMobile && onMobileLongPress ? cancelLongPress : undefined}
      className={`floral-wall-card group relative rounded-[18px] overflow-hidden text-left border transition-[transform,border-color,box-shadow,background-color] duration-150 cursor-pointer flex flex-col ${
        isSelected
          ? "bg-bamboo-mist/92 border-bamboo/35 shadow-[0_6px_20px_rgba(var(--suji-accent-rgb,45,90,61),0.14)]"
          : "floral-apple-card hover:border-bamboo/30 hover:shadow-[0_6px_18px_var(--color-shadow)]"
      }`}
    >
      {showCover && (
        <div
          className="w-full max-h-36 overflow-hidden bg-paper-deep/25 border-b border-paper-deep/35"
          style={{ aspectRatio: String(Math.max(1.05, Math.min(2.2, coverAspect))) }}
        >
          <img
            src={coverUrl}
            alt=""
            crossOrigin="anonymous"
            loading="lazy"
            decoding="async"
            onLoad={(e) => {
              const imgEl = e.currentTarget;
              if (imgEl.naturalWidth > 0 && imgEl.naturalHeight > 0) {
                const ratio = imgEl.naturalWidth / imgEl.naturalHeight;
                coverAspectCache.set(coverUrl, ratio);
                setCoverAspect(ratio);
              }
              if (
                typeof document !== "undefined" &&
                document.documentElement.getAttribute("data-card-glass") === "on"
              ) {
                const runSample = () => {
                  const raw = sampleImageRawRgb(imgEl, coverUrl);
                  if (raw) setCoverRawRgb(raw);
                };
                if (
                  typeof window !== "undefined" &&
                  typeof window.requestIdleCallback === "function"
                ) {
                  window.requestIdleCallback(runSample, { timeout: 300 });
                } else {
                  globalThis.setTimeout(runSample, 0);
                }
              }
            }}
            onError={() => setImgFailed(true)}
            className={`w-full h-full object-cover block group-hover:scale-[1.02] transition-transform duration-300 ${
              isTallPortraitAspect(coverAspect) ? "object-[50%_15%]" : "object-center"
            }`}
          />
        </div>
      )}

      <div className="p-2.5 flex flex-col gap-1.5">
        <div className="flex items-start justify-between gap-1">
          <h3
            className={`text-[12.5px] font-display font-semibold leading-snug line-clamp-2 min-w-0 ${
              isSelected ? "text-bamboo" : "text-ink"
            }`}
          >
            {highlightText(getDisplayTitle(note, t), searchQuery)}
          </h3>
          {(!isMobile || note.pinned) && (
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                onTogglePin(note.id);
              }}
              title={note.pinned ? "取消置顶" : "置顶笔记"}
              className={`w-5 h-5 rounded-md flex items-center justify-center shrink-0 transition-opacity cursor-pointer ${
                note.pinned
                  ? "text-bamboo opacity-100"
                  : "text-ink-ghost opacity-0 group-hover:opacity-80 hover:text-bamboo"
              }`}
            >
              <svg
                width="10"
                height="10"
                viewBox="0 0 24 24"
                fill={note.pinned ? "currentColor" : "none"}
                stroke="currentColor"
                strokeWidth="2.1"
                className="-rotate-12"
              >
                <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
              </svg>
            </button>
          )}
        </div>

        {isMasked ? (
          <div className="suji-masked-seal my-1 px-2.5 py-3 rounded-xl flex flex-col items-center justify-center gap-1 text-center select-none">
            <span className="w-6 h-6 rounded-full bg-bamboo-mist/90 text-bamboo flex items-center justify-center">
              <svg
                width="11"
                height="11"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2.1"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <rect x="4" y="11" width="16" height="10" rx="2.5" />
                <path d="M8 11V7a4 4 0 0 1 8 0v4" />
              </svg>
            </span>
            <span className="text-[10.5px] font-body font-medium text-bamboo/90">
              私密内容已隐藏
            </span>
            <span className="text-[9.5px] font-body text-ink-ghost">点开查看完整笔记</span>
          </div>
        ) : isVoiceOnlyCard ? (
          <div className="my-1 px-2.5 py-2 rounded-xl bg-bamboo-mist/55 border border-bamboo/15 flex items-center gap-2">
            <span className="w-6 h-6 rounded-full bg-bamboo/90 text-cloud flex items-center justify-center shrink-0">
              <svg
                width="10"
                height="10"
                viewBox="0 0 14 14"
                fill="currentColor"
                className="translate-x-[0.5px]"
              >
                <path d="M3 2.1c0-.76.82-1.23 1.48-.85l7.4 4.28a.98.98 0 0 1 0 1.7l-7.4 4.28A.98.98 0 0 1 3 10.66V2.1Z" />
              </svg>
            </span>
            <span className="flex-1 flex items-center gap-[3px] h-4" aria-hidden="true">
              {[0.38, 0.72, 0.5, 0.95, 0.62, 0.85, 0.42, 0.76, 0.52, 0.68, 0.35].map((h, i) => (
                <span
                  key={i}
                  className="flex-1 rounded-full bg-bamboo/55"
                  style={{ height: `${Math.round(h * 14)}px` }}
                />
              ))}
            </span>
          </div>
        ) : (
          <p
            className={`text-[11px] text-ink-faint leading-relaxed ${
              showCover ? "line-clamp-2" : "line-clamp-4"
            }`}
          >
            {highlightText(previewText, searchQuery)}
          </p>
        )}

        {visibleTags.length > 0 && (
          <div className="flex flex-wrap items-center gap-1 pt-0.5">
            {visibleTags.map((tag) => {
              const lower = tag.toLowerCase();
              const isMatched =
                activeTagSet.has(lower) || [...activeTagSet].some((a) => lower.startsWith(`${a}/`));
              return (
                <button
                  key={tag}
                  type="button"
                  data-active={isMatched ? "true" : undefined}
                  style={getTagStyleVars(tag)}
                  onClick={(e) => {
                    e.stopPropagation();
                    onTagClick?.(tag, e.ctrlKey || e.metaKey);
                  }}
                  title={`筛选 #${tag}`}
                  className="floral-tag-pill inline-flex items-center gap-0.5 h-[19px] px-1.5 rounded-full text-[9.5px] font-body leading-[1.35] max-w-[100px] transition-transform duration-150 active:scale-95 cursor-pointer"
                >
                  <span className="floral-tag-dot w-1 h-1 rounded-full shrink-0" />
                  <span className="truncate leading-[1.35]">{tag}</span>
                </button>
              );
            })}
            {extraTagCount > 0 && (
              <span className="text-[9px] font-mono text-ink-ghost px-0.5">+{extraTagCount}</span>
            )}
          </div>
        )}

        <div className="flex items-center justify-between gap-1 pt-1 mt-0.5 border-t border-paper-deep/30 text-[9.5px] font-mono text-ink-ghost">
          <div className="flex items-center gap-1 min-w-0">
            <span className="tabular-nums shrink-0">{formatShortDate(note.updatedAt)}</span>
            {isMasked || isVaultNote ? (
              <span
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full bg-bamboo-mist/90 text-bamboo font-body text-[9px] leading-none shrink-0"
                title={isVaultNote ? "位于私密暗匣" : "列表防窥遮罩"}
              >
                <svg
                  width="8"
                  height="8"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2.4"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                >
                  <rect x="4" y="11" width="16" height="10" rx="2" />
                  <path d="M8 11V7a4 4 0 0 1 8 0v4" />
                </svg>
                <span>{isVaultNote ? "暗匣" : "防窥"}</span>
              </span>
            ) : null}
            {note.hasAudio && !isMasked ? (
              <span
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full bg-bamboo-mist/85 text-bamboo font-body text-[9px] leading-none shrink-0"
                title="包含语音录音"
              >
                <svg
                  width="8.5"
                  height="8.5"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2.4"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                >
                  <rect x="9" y="2" width="6" height="12" rx="3" />
                  <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                </svg>
                <span>语音</span>
              </span>
            ) : null}
            {ocrMatched && !isMasked ? (
              <span
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full bg-bamboo-mist/90 text-bamboo font-body text-[9px] leading-none shrink-0"
                title={t("search.ocrMatchBadge", { defaultValue: "图中文字" })}
              >
                <span>{t("search.ocrMatchBadge", { defaultValue: "图中文字" })}</span>
              </span>
            ) : null}
          </div>
          {note.category ? (
            <span
              className="inline-flex items-center leading-none truncate max-w-[92px] px-1.5 py-[2px] rounded bg-paper-deep/45 font-body text-bamboo/80"
              title={note.category}
            >
              {note.category.split("/").pop()}
            </span>
          ) : (
            <span className="tabular-nums shrink-0">{note.wordCount} 字</span>
          )}
        </div>
      </div>
    </div>
  );
});

interface NoteCardWallProps {
  notes: NoteMetadata[];
  selectedId: string | null;
  isMobile?: boolean;
  themeKey?: string;
  activeTags?: string[];
  imageBaseDir?: string;
  searchQuery?: string;
  searchSnippets?: Map<string, string>;
  searchOcrMatchIds?: Set<string>;
  t: TFunction;
  onSelectNote: (id: string) => void;
  onOpenNoteMenu: (event: MouseEvent<HTMLElement>, noteId: string) => void;
  onMobileLongPressNote?: (noteId: string) => void;
  onTogglePin: (id: string) => void;
  onTagClick?: (tag: string, forceMulti: boolean) => void;
  onClearTags?: () => void;
}

export const PROGRESSIVE_WALL_THRESHOLD = 80;
export const PROGRESSIVE_WALL_BATCH_STEP = 60;

export function nextProgressiveLimit(
  current: number,
  total: number,
  step = PROGRESSIVE_WALL_BATCH_STEP,
): number {
  if (total <= PROGRESSIVE_WALL_THRESHOLD) return total;
  return Math.min(total, Math.max(PROGRESSIVE_WALL_THRESHOLD, current) + step);
}

/**
 * v1.9.0 双列图文卡片墙视图（真 GPU FLIP 丝滑重排 + 东方印签直达筛选）：
 * - 显式按「置顶优先 → 最新更新时间倒序」排列，再按预估高度均衡分配左右两列；
 * - 切换印签/分类筛选时，保留卡片以弹簧曲线从旧列位滑行至新列位，新入场卡片错峰轻柔浮现；
 * - 超过 80 篇时启用前缀切片 + 触底渐进挂载（每次 +60），大库冷启动不拖垮 WebView2 首帧。
 */
export const NoteCardWall = memo(function NoteCardWall({
  notes,
  selectedId,
  isMobile = false,
  themeKey = "",
  activeTags = [],
  imageBaseDir,
  searchQuery,
  searchSnippets,
  searchOcrMatchIds,
  t,
  onSelectNote,
  onOpenNoteMenu,
  onMobileLongPressNote,
  onTogglePin,
  onTagClick,
  onClearTags,
}: NoteCardWallProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const sentinelRef = useRef<HTMLDivElement>(null);
  const cardNodesRef = useRef<Map<string, HTMLDivElement>>(new Map());
  const prevRectsRef = useRef<Map<string, DOMRect>>(new Map());
  const prevIdsRef = useRef<Set<string>>(new Set());
  const hasMountedRef = useRef(false);
  const cleanupTimerRef = useRef<number | null>(null);
  const [visibleLimit, setVisibleLimit] = useState(PROGRESSIVE_WALL_THRESHOLD);

  const registerCard = useCallback((id: string, el: HTMLDivElement | null) => {
    if (el) cardNodesRef.current.set(id, el);
    else cardNodesRef.current.delete(id);
  }, []);

  const activeTagSet = useMemo(
    () => new Set(activeTags.map((tag) => tag.toLowerCase())),
    [activeTags],
  );

  const filterResetKey = `${(searchQuery ?? "").trim()}#${activeTags.join(",")}`;
  useEffect(() => {
    setVisibleLimit(PROGRESSIVE_WALL_THRESHOLD);
  }, [filterResetKey]);

  const ordered = useMemo(() => {
    return [...notes].sort((a, b) => {
      const pinDiff = Number(Boolean(b.pinned)) - Number(Boolean(a.pinned));
      if (pinDiff !== 0) return pinDiff;
      const timeDiff = b.updatedAt.localeCompare(a.updatedAt);
      if (timeDiff !== 0) return timeDiff;
      return a.id.localeCompare(b.id);
    });
  }, [notes]);

  const isProgressive = ordered.length > PROGRESSIVE_WALL_THRESHOLD;
  const visibleNotes = useMemo(
    () => (isProgressive ? ordered.slice(0, visibleLimit) : ordered),
    [isProgressive, ordered, visibleLimit],
  );
  const hasMore = visibleNotes.length < ordered.length;

  useEffect(() => {
    if (!hasMore) return;
    const el = sentinelRef.current;
    if (!el || typeof IntersectionObserver === "undefined") return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          setVisibleLimit((prev) => nextProgressiveLimit(prev, ordered.length));
        }
      },
      { rootMargin: "320px 0px" },
    );
    observer.observe(el);
    return () => observer.disconnect();
  }, [hasMore, ordered.length]);

  const [leftCol, rightCol, layoutKey] = useMemo(() => {
    const left: NoteMetadata[] = [];
    const right: NoteMetadata[] = [];
    let leftWeight = 0;
    let rightWeight = 0;
    for (const note of visibleNotes) {
      const tagWeight = (note.tags?.length ?? 0) > 0 ? 0.45 : 0;
      const hasCover = shouldShowNoteCover(note);
      const weight = (hasCover ? 3.2 : 1.8) + Math.min(1.5, note.preview.length / 80) + tagWeight;
      if (leftWeight <= rightWeight) {
        left.push(note);
        leftWeight += weight;
      } else {
        right.push(note);
        rightWeight += weight;
      }
    }
    const key = `${visibleNotes.map((n) => `${n.id}:${n.pinned ? 1 : 0}`).join("|")}#${activeTags.join(",")}`;
    return [left, right, key];
  }, [visibleNotes, activeTags]);

  // GPU FLIP 丝滑重排引擎：在浏览器绘制前测量新旧坐标，用单次批量回流驱动 60/120Hz 弹簧滑行
  useLayoutEffect(() => {
    if (cleanupTimerRef.current !== null) {
      window.clearTimeout(cleanupTimerRef.current);
      cleanupTimerRef.current = null;
    }

    const nodes = cardNodesRef.current;
    // 超 80 张卡片跳过 FLIP 测量，避免大库筛选触发昂贵批量回流
    if (nodes.size > 80) {
      for (const el of nodes.values()) {
        el.style.transition = "";
        el.style.transform = "";
        el.style.opacity = "";
      }
      prevRectsRef.current = new Map();
      prevIdsRef.current = new Set(nodes.keys());
      if (nodes.size > 0) hasMountedRef.current = true;
      return;
    }

    const nextRects = new Map<string, DOMRect>();
    const nextIds = new Set<string>();
    const viewportH = typeof window !== "undefined" ? window.innerHeight : 1200;

    // 读写严格分批：先批量清空行内变换，再仅对视口附近卡片记录坐标，避免离屏动画浪费
    for (const el of nodes.values()) {
      el.style.transition = "none";
      el.style.transform = "";
      el.style.opacity = "";
    }
    for (const [id, el] of nodes) {
      nextIds.add(id);
      const rect = el.getBoundingClientRect();
      if (rect.bottom >= -120 && rect.top <= viewportH + 120) {
        nextRects.set(id, rect);
      }
    }

    const prevRects = prevRectsRef.current;
    const prevIds = prevIdsRef.current;
    const moving: Array<{ el: HTMLDivElement; dx: number; dy: number }> = [];
    const entering: Array<{ el: HTMLDivElement; top: number; left: number }> = [];

    if (hasMountedRef.current && nodes.size > 0) {
      for (const [id, el] of nodes) {
        const nextRect = nextRects.get(id);
        if (!nextRect) continue;
        const prevRect = prevRects.get(id);
        if (prevRect && prevIds.has(id)) {
          const dx = prevRect.left - nextRect.left;
          const dy = prevRect.top - nextRect.top;
          if (Math.abs(dx) > 1 || Math.abs(dy) > 1) {
            el.style.transform = `translate3d(${dx}px, ${dy}px, 0)`;
            moving.push({ el, dx, dy });
          }
        } else {
          el.style.opacity = "0";
          el.style.transform = "translate3d(0, 14px, 0) scale(0.955)";
          entering.push({ el, top: nextRect.top, left: nextRect.left });
        }
      }

      // 按视觉从上到下、左右交替行序错峰，彻底避免「左列先亮、右列全空 140ms」的割裂感
      entering.sort((a, b) => {
        const rowDiff = Math.round(a.top / 36) - Math.round(b.top / 36);
        return rowDiff !== 0 ? rowDiff : a.left - b.left;
      });

      if (moving.length > 0 || entering.length > 0) {
        // 单次强制回流，让浏览器记住所有卡片的起始 Invert 状态
        void containerRef.current?.offsetHeight;

        for (const { el } of moving) {
          el.style.transition = "transform 340ms cubic-bezier(0.22, 1, 0.36, 1)";
          el.style.transform = "translate3d(0, 0, 0)";
        }
        entering.forEach(({ el }, index) => {
          const delay = Math.min(index * 18, 108);
          el.style.transition = `transform 280ms cubic-bezier(0.22, 1, 0.36, 1) ${delay}ms, opacity 220ms ease-out ${delay}ms`;
          el.style.opacity = "1";
          el.style.transform = "translate3d(0, 0, 0) scale(1)";
        });

        cleanupTimerRef.current = window.setTimeout(() => {
          cleanupTimerRef.current = null;
          for (const el of cardNodesRef.current.values()) {
            el.style.transition = "";
            el.style.transform = "";
            el.style.opacity = "";
          }
        }, 480);
      } else {
        for (const el of nodes.values()) {
          el.style.transition = "";
        }
      }
    } else {
      for (const el of nodes.values()) {
        el.style.transition = "";
      }
      // v3.0.2：仅在首批真实笔记卡片挂载后才开启 FLIP 过渡；冷启动由 [] -> 首批笔记同帧一次性就绪，零半屏空白闪烁
      if (nodes.size > 0) {
        hasMountedRef.current = true;
      }
    }

    prevRectsRef.current = nextRects;
    prevIdsRef.current = nextIds;

    return () => {
      if (cleanupTimerRef.current !== null) {
        window.clearTimeout(cleanupTimerRef.current);
        cleanupTimerRef.current = null;
      }
    };
  }, [layoutKey]);

  if (notes.length === 0) {
    if (activeTags.length > 0) {
      return (
        <div className="px-3 py-8 text-center animate-view-fade">
          <div className="inline-flex flex-col items-center gap-2 px-4 py-4 rounded-2xl bg-paper-warm/65 border border-paper-deep/45">
            <span className="text-[12px] text-ink-faint">当前印签组合下暂无笔记</span>
            {onClearTags && (
              <button
                type="button"
                onClick={onClearTags}
                className="px-3 py-1 rounded-full bg-bamboo text-cloud text-[11px] font-medium hover:bg-bamboo-light transition-colors cursor-pointer"
              >
                显示全部笔记
              </button>
            )}
          </div>
        </div>
      );
    }
    return null;
  }

  return (
    <div ref={containerRef} className="px-1 pt-0.5 pb-2">
      <div className="grid grid-cols-2 gap-2 items-start">
        <div className="flex flex-col gap-2 min-w-0">
          {leftCol.map((note) => (
            <WallCard
              key={note.id}
              note={note}
              isSelected={note.id === selectedId}
              isMobile={isMobile}
              themeKey={themeKey}
              activeTagSet={activeTagSet}
              imageBaseDir={imageBaseDir}
              searchQuery={searchQuery}
              snippetOverride={searchSnippets?.get(note.id)}
              ocrMatched={note.privacy !== "masked" && Boolean(searchOcrMatchIds?.has(note.id))}
              t={t}
              onRegisterCard={registerCard}
              onSelect={onSelectNote}
              onContextMenu={onOpenNoteMenu}
              onMobileLongPress={onMobileLongPressNote}
              onTogglePin={onTogglePin}
              onTagClick={onTagClick}
            />
          ))}
        </div>
        <div className="flex flex-col gap-2 min-w-0">
          {rightCol.map((note) => (
            <WallCard
              key={note.id}
              note={note}
              isSelected={note.id === selectedId}
              isMobile={isMobile}
              themeKey={themeKey}
              activeTagSet={activeTagSet}
              imageBaseDir={imageBaseDir}
              searchQuery={searchQuery}
              snippetOverride={searchSnippets?.get(note.id)}
              ocrMatched={note.privacy !== "masked" && Boolean(searchOcrMatchIds?.has(note.id))}
              t={t}
              onRegisterCard={registerCard}
              onSelect={onSelectNote}
              onContextMenu={onOpenNoteMenu}
              onMobileLongPress={onMobileLongPressNote}
              onTogglePin={onTogglePin}
              onTagClick={onTagClick}
            />
          ))}
        </div>
      </div>
      {hasMore && (
        <div ref={sentinelRef} className="pt-2.5 pb-1 flex justify-center">
          <button
            type="button"
            onClick={() => setVisibleLimit((prev) => nextProgressiveLimit(prev, ordered.length))}
            className="px-3 py-1 rounded-full bg-paper-warm/75 hover:bg-bamboo-mist/70 border border-paper-deep/50 text-[10.5px] font-body text-ink-faint hover:text-bamboo transition-colors cursor-pointer"
          >
            {t("cardWall.loadMore", {
              shown: visibleNotes.length,
              total: ordered.length,
              defaultValue: `已显示 ${visibleNotes.length} / ${ordered.length} 篇 · 点击加载更多`,
            })}
          </button>
        </div>
      )}
    </div>
  );
});
