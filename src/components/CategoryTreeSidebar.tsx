import { memo, useEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, MouseEvent, ReactNode } from "react";
import type { TFunction } from "i18next";
import { convertFileSrc } from "@tauri-apps/api/core";
import type { NoteMetadata } from "../features/notes/types";
import { resolveMarkdownImageSrc } from "../features/markdown/imageSrc";
import { getTagPigment, getTagStyleVars } from "../features/tags/tagUtils";
import {
  deriveCardFallbackPrismRgb,
  harmonizeGlassTintRgb,
  parseHexRgb,
} from "../features/settings/monet";
import { getActiveAccentHex } from "../features/settings/theme";
import { triggerNativeHaptic } from "../features/platform/floatingBubble";
import {
  categoryAncestors,
  displayPreview,
  formatShortDate,
  formatTime,
  getDisplayTitle,
  isTallPortraitAspect,
  shouldShowNoteCover,
  type CategoryNode,
} from "../features/notes/noteUtils";

let cachedSidebarHighlightQuery = "";
let cachedSidebarHighlightRegex: RegExp | null = null;

function getSidebarHighlightRegex(query?: string): RegExp | null {
  const normalized = (query ?? "").trim();
  if (!normalized) return null;
  if (normalized === cachedSidebarHighlightQuery) return cachedSidebarHighlightRegex;
  const terms = normalized.split(/\s+/u).filter(Boolean);
  if (terms.length === 0) {
    cachedSidebarHighlightQuery = normalized;
    cachedSidebarHighlightRegex = null;
    return null;
  }
  const escaped = terms.map((term) => term.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  cachedSidebarHighlightQuery = normalized;
  cachedSidebarHighlightRegex = new RegExp(`(${escaped.join("|")})`, "giu");
  return cachedSidebarHighlightRegex;
}

function renderHighlightedText(text: string, query?: string): ReactNode {
  if (!text) return text;
  const regex = getSidebarHighlightRegex(query);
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

const SWIPE_ACTION_WIDTH = 172;

interface NoteListCardProps {
  note: NoteMetadata;
  isSelected: boolean;
  isHovered?: boolean;
  themeKey?: string;
  compact?: boolean;
  showCategoryBadge?: boolean;
  snippetOverride?: string;
  ocrMatched?: boolean;
  highlightQuery?: string;
  imageBaseDir?: string;
  isMobile?: boolean;
  swipedOpen?: boolean;
  onSwipeOpenChange?: (id: string | null) => void;
  onTogglePin?: (id: string) => void;
  onRequestMoveCategory?: (id: string) => void;
  onRequestDelete?: (id: string) => void;
  t: TFunction;
  onSelect: (id: string) => void;
  onContextMenu: (event: MouseEvent<HTMLElement>, noteId: string) => void;
  onHoverChange?: (id: string | null) => void;
}

/**
 * 侧栏单篇笔记卡片（v1.6.0 / v2.1.0 性能优化）：
 * - 含图笔记右侧自动渲染柔和圆角首图缩略图；
 * - 置顶笔记显示细腻竹青图钉标识；
 * - 纯 CSS hover 与 React.memo 隔离悬停及打字期整树重渲染，动态按需启用 will-change。
 */
export const NoteListCard = memo(function NoteListCard({
  note,
  isSelected,
  isHovered = false,
  themeKey = "",
  compact = false,
  showCategoryBadge = false,
  snippetOverride,
  ocrMatched = false,
  highlightQuery,
  imageBaseDir,
  isMobile = false,
  swipedOpen = false,
  onSwipeOpenChange,
  onTogglePin,
  onRequestMoveCategory,
  onRequestDelete,
  t,
  onSelect,
  onContextMenu,
}: NoteListCardProps) {
  const previewText =
    displayPreview(snippetOverride ?? note.preview) ||
    t("common.blankNote", { defaultValue: "空白笔记" });
  const isPlain = note.kind === "plain";
  const [thumbFailed, setThumbFailed] = useState(false);
  const [isTallThumb, setIsTallThumb] = useState(false);
  const hasLeadingCover = shouldShowNoteCover(note);

  const coverUrl = useMemo(() => {
    if (!hasLeadingCover || !note.coverImage) return "";
    return resolveMarkdownImageSrc(note.coverImage, imageBaseDir, convertFileSrc);
  }, [hasLeadingCover, note.coverImage, imageBaseDir]);

  useEffect(() => {
    setThumbFailed(false);
    setIsTallThumb(false);
  }, [coverUrl]);

  const swipeEnabled = Boolean(isMobile && onTogglePin && onRequestMoveCategory && onRequestDelete);
  const cardRef = useRef<HTMLDivElement>(null);
  const [dragOffset, setDragOffset] = useState<number | null>(null);
  const suppressClickRef = useRef(false);

  const swipedOpenRef = useRef(swipedOpen);
  swipedOpenRef.current = swipedOpen;
  const onSwipeOpenChangeRef = useRef(onSwipeOpenChange);
  onSwipeOpenChangeRef.current = onSwipeOpenChange;

  useEffect(() => {
    if (!isMobile) return;
    const el = cardRef.current;
    if (!el) return;

    let active = false;
    let locked: "none" | "horizontal" | "vertical" = "none";
    let startX = 0;
    let startY = 0;
    let startTime = 0;
    let baseOffset = 0;
    let currentOffset = 0;
    let longPressTimer: number | null = null;

    const clearLongPress = () => {
      if (longPressTimer !== null) {
        window.clearTimeout(longPressTimer);
        longPressTimer = null;
      }
    };

    const onTouchStart = (e: TouchEvent) => {
      if (e.touches.length !== 1) return;
      const touch = e.touches[0];
      active = true;
      locked = "none";
      startX = touch.clientX;
      startY = touch.clientY;
      startTime = performance.now();
      baseOffset = swipeEnabled && swipedOpenRef.current ? -SWIPE_ACTION_WIDTH : 0;
      currentOffset = baseOffset;
      clearLongPress();
      if (!swipedOpenRef.current) {
        longPressTimer = window.setTimeout(() => {
          longPressTimer = null;
          if (!active || locked !== "none") return;
          active = false;
          suppressClickRef.current = true;
          triggerNativeHaptic("light");
          el.dispatchEvent(
            new window.MouseEvent("contextmenu", {
              bubbles: true,
              cancelable: true,
              clientX: startX,
              clientY: startY,
            }),
          );
          window.setTimeout(() => {
            suppressClickRef.current = false;
          }, 360);
        }, 420);
      }
    };

    const onTouchMove = (e: TouchEvent) => {
      if (!active || e.touches.length !== 1) return;
      const touch = e.touches[0];
      const dx = touch.clientX - startX;
      const dy = touch.clientY - startY;

      if (Math.hypot(dx, dy) > 9) {
        clearLongPress();
      }
      if (!swipeEnabled) return;

      if (locked === "none") {
        if (Math.hypot(dx, dy) < 7) return;
        const axisRatio = swipedOpenRef.current ? 0.8 : 1.15;
        if (Math.abs(dx) >= Math.abs(dy) * axisRatio) {
          // 未展开时右滑不抢手势；已展开时允许极顺滑地右滑关闭
          if (!swipedOpenRef.current && dx > 0) {
            locked = "vertical";
            return;
          }
          locked = "horizontal";
        } else {
          locked = "vertical";
          return;
        }
      }

      if (locked !== "horizontal") return;
      e.preventDefault();
      suppressClickRef.current = true;
      const raw = baseOffset + dx;
      const clamped = Math.max(-SWIPE_ACTION_WIDTH - 14, Math.min(0, raw));
      currentOffset = clamped;
      setDragOffset(clamped);
    };

    const onTouchEnd = () => {
      clearLongPress();
      if (!active) return;
      const wasHorizontal = locked === "horizontal";
      active = false;
      locked = "none";
      if (!wasHorizontal) return;

      const delta = currentOffset - baseOffset;
      const elapsed = Math.max(1, performance.now() - startTime);
      const velocity = Math.abs(delta) / elapsed;
      const wasOpen = baseOffset < 0;

      // 方向感知 + 轻滑速度感知：左滑展开利落，右滑收起轻轻一拨立刻归位不碍手
      const shouldOpen = wasOpen
        ? !(
            delta >= 26 ||
            (delta >= 12 && velocity >= 0.18) ||
            currentOffset > -SWIPE_ACTION_WIDTH + 28
          )
        : currentOffset <= -48 || (delta <= -22 && velocity >= 0.25);

      setDragOffset(null);
      onSwipeOpenChangeRef.current?.(shouldOpen ? note.id : null);
      window.setTimeout(() => {
        suppressClickRef.current = false;
      }, 120);
    };

    el.addEventListener("touchstart", onTouchStart, { passive: true });
    el.addEventListener("touchmove", onTouchMove, { passive: false });
    el.addEventListener("touchend", onTouchEnd, { passive: true });
    el.addEventListener("touchcancel", onTouchEnd, { passive: true });
    return () => {
      clearLongPress();
      el.removeEventListener("touchstart", onTouchStart);
      el.removeEventListener("touchmove", onTouchMove);
      el.removeEventListener("touchend", onTouchEnd);
      el.removeEventListener("touchcancel", onTouchEnd);
    };
  }, [isMobile, swipeEnabled, note.id]);

  const translateX = dragOffset !== null ? dragOffset : swipedOpen ? -SWIPE_ACTION_WIDTH : 0;
  const revealSwipeActions = swipedOpen || (dragOffset !== null && dragOffset < -1);
  const isMasked = note.privacy === "masked";
  const isVaultNote = note.privacy === "vault";
  const showThumb = Boolean(!isMasked && coverUrl && !thumbFailed);
  const cardRefractRgb = useMemo(() => {
    void themeKey;
    const isDark =
      typeof document !== "undefined" &&
      document.documentElement.getAttribute("data-theme") === "dark";
    const tags = note.tags ?? [];
    if (tags.length > 0) {
      const pigment = getTagPigment(tags[0]);
      const [pr, pg, pb] = parseHexRgb(isDark ? pigment.dark : pigment.light);
      return harmonizeGlassTintRgb(pr, pg, pb, isDark);
    }
    return deriveCardFallbackPrismRgb(note.id, getActiveAccentHex(), isDark);
  }, [note.id, note.tags, themeKey]);

  const cardInner = (
    <div
      ref={cardRef}
      draggable={!isMobile}
      onDragStart={(e) => {
        e.dataTransfer.setData("text/plain", note.id);
        e.dataTransfer.effectAllowed = "move";
      }}
      onClick={() => {
        if (suppressClickRef.current) return;
        if (swipedOpen) {
          onSwipeOpenChange?.(null);
          return;
        }
        onSelect(note.id);
      }}
      onContextMenu={(event) => onContextMenu(event, note.id)}
      style={
        swipeEnabled
          ? ({
              "--card-refract-rgb": cardRefractRgb,
              contain: "layout style",
              transform: `translate3d(${translateX}px, 0, 0)`,
              transition:
                dragOffset !== null ? "none" : "transform 200ms cubic-bezier(0.22, 1, 0.36, 1)",
              willChange: dragOffset !== null ? "transform" : undefined,
            } as CSSProperties)
          : ({
              "--card-refract-rgb": cardRefractRgb,
              contain: "layout style paint",
              contentVisibility: "auto",
              containIntrinsicSize: compact ? "auto 56px" : "auto 68px",
            } as CSSProperties)
      }
      className={`w-full text-left rounded-2xl transition-[background-color,box-shadow,border-color] duration-150 ease-out cursor-pointer group relative ${
        compact ? "px-2.5 py-2" : "px-3 py-2.5"
      } ${
        isSelected
          ? swipeEnabled
            ? "bg-bamboo-mist/92 ring-1 ring-bamboo/22 shadow-[0_3px_12px_rgba(45,90,61,0.10)]"
            : "bg-bamboo-mist/88 ring-1 ring-bamboo/20 shadow-[0_2px_10px_rgba(45,90,61,0.08)]"
          : isHovered
            ? swipeEnabled
              ? "bg-cloud/90 shadow-[0_2px_8px_var(--color-shadow)]"
              : "bg-cloud/78 shadow-[0_2px_8px_var(--color-shadow)]"
            : swipeEnabled
              ? "floral-apple-card"
              : "bg-transparent hover:bg-cloud/70"
      }`}
    >
      <div
        className={`absolute left-0 top-1/2 -translate-y-1/2 w-[3px] rounded-r-full bg-bamboo transition-[height,opacity] duration-150 ${
          isSelected ? "h-5 opacity-100" : "h-0 opacity-0"
        }`}
      />
      <div className="flex items-center gap-2.5 min-w-0">
        <div className="flex-1 min-w-0">
          <div className="flex items-center justify-between gap-1.5 mb-0.5">
            <div className="flex items-center gap-1 min-w-0">
              {note.pinned ? (
                <svg
                  width="11"
                  height="11"
                  viewBox="0 0 24 24"
                  fill="currentColor"
                  className="text-bamboo shrink-0 -rotate-12"
                  aria-label={t("noteMenu.pinned", { defaultValue: "已置顶" })}
                >
                  <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
                </svg>
              ) : null}
              <span
                className={`text-[13px] font-display font-medium truncate transition-colors duration-150 ${
                  isSelected ? "text-bamboo" : "text-ink-soft group-hover:text-ink"
                }`}
              >
                {renderHighlightedText(getDisplayTitle(note, t), highlightQuery)}
              </span>
            </div>
            <span className="text-[10px] text-ink-ghost font-mono tabular-nums shrink-0">
              {formatShortDate(note.updatedAt)}
            </span>
          </div>
          {isMasked ? (
            <p className="text-[11px] text-bamboo/80 leading-relaxed flex items-center gap-1">
              <svg
                width="10"
                height="10"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2.2"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="shrink-0"
              >
                <rect x="4" y="11" width="16" height="10" rx="2" />
                <path d="M8 11V7a4 4 0 0 1 8 0v4" />
              </svg>
              <span>私密内容已隐藏</span>
            </p>
          ) : (
            <p className="text-[11px] text-ink-ghost leading-relaxed line-clamp-2 group-hover:text-ink-faint transition-colors duration-150">
              {renderHighlightedText(previewText, highlightQuery)}
            </p>
          )}
          {(note.tags?.length ?? 0) > 0 ? (
            <div className="flex flex-wrap items-center gap-1 mt-1">
              {(note.tags ?? []).slice(0, 2).map((tag) => (
                <span
                  key={tag}
                  style={getTagStyleVars(tag)}
                  className="floral-tag-pill inline-flex items-center gap-0.5 h-[18px] px-1.5 rounded-full text-[9px] font-body leading-[1.35] max-w-[92px]"
                >
                  <span className="floral-tag-dot w-1 h-1 rounded-full shrink-0" />
                  <span className="truncate leading-[1.35]">{tag}</span>
                </span>
              ))}
              {(note.tags?.length ?? 0) > 2 ? (
                <span className="text-[9px] font-mono text-ink-ghost">
                  +{(note.tags?.length ?? 0) - 2}
                </span>
              ) : null}
            </div>
          ) : null}
          <div className="flex items-center gap-1.5 mt-1.5 min-w-0">
            <span className="text-[10px] text-ink-ghost/70 font-mono tabular-nums shrink-0">
              {formatTime(note.updatedAt)}
            </span>
            <span className="text-[10px] text-ink-ghost/40 shrink-0">·</span>
            <span className="text-[10px] text-ink-ghost/70 font-mono tabular-nums shrink-0">
              {t("common.wordCount", {
                count: note.wordCount,
                defaultValue: "{{count}} 字",
              })}
            </span>
            {isMasked || isVaultNote ? (
              <span
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full text-[9px] leading-none font-body bg-bamboo-mist/90 text-bamboo shrink-0"
                title={isVaultNote ? "位于私密暗匣" : "列表防窥遮罩"}
              >
                <span>{isVaultNote ? "暗匣" : "防窥"}</span>
              </span>
            ) : null}
            {note.hasAudio && !isMasked ? (
              <span
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full text-[9px] leading-none font-body bg-bamboo-mist/85 text-bamboo shrink-0"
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
                className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full text-[9px] leading-none font-body bg-bamboo-mist/90 text-bamboo shrink-0"
                title={t("search.ocrMatchBadge", { defaultValue: "图中文字" })}
              >
                <span>{t("search.ocrMatchBadge", { defaultValue: "图中文字" })}</span>
              </span>
            ) : null}
            {isPlain ? (
              <span
                className="inline-flex items-center leading-none px-1.5 py-[2px] rounded text-[9px] font-body bg-bamboo/10 text-bamboo/75 shrink-0"
                title={t("main.sidebar.kindPlain", { defaultValue: "普通笔记" })}
              >
                {t("main.sidebar.kindPlainBadge", { defaultValue: "富文本" })}
              </span>
            ) : null}
            {showCategoryBadge && note.category ? (
              <span
                className="ml-auto inline-flex items-center leading-none truncate max-w-[100px] px-1.5 py-[2px] rounded bg-paper-deep/45 text-[9.5px] font-body text-bamboo/75"
                title={note.category}
              >
                {note.category.split("/").pop()}
              </span>
            ) : null}
          </div>
        </div>
        {showThumb ? (
          <div
            className={`shrink-0 overflow-hidden rounded-lg bg-paper-warm/80 ring-1 ring-paper-deep/55 ${
              compact ? "w-11 h-11" : "w-[52px] h-[52px]"
            }`}
          >
            <img
              src={coverUrl}
              alt=""
              loading="lazy"
              decoding="async"
              onLoad={(e) => {
                const el = e.currentTarget;
                if (el.naturalWidth > 0 && el.naturalHeight > 0) {
                  setIsTallThumb(isTallPortraitAspect(el.naturalWidth / el.naturalHeight));
                }
              }}
              onError={() => setThumbFailed(true)}
              className={`w-full h-full object-cover block ${
                isTallThumb ? "object-[50%_15%]" : "object-center"
              }`}
            />
          </div>
        ) : null}
      </div>
    </div>
  );

  if (!swipeEnabled) {
    return cardInner;
  }

  return (
    <div className="relative overflow-hidden rounded-2xl">
      <div
        aria-hidden={!revealSwipeActions}
        className="absolute inset-y-0 right-0 flex items-stretch gap-1 pl-2 pr-1 py-0.5 transition-opacity duration-120"
        style={{
          width: `${SWIPE_ACTION_WIDTH}px`,
          opacity: revealSwipeActions ? 1 : 0,
          visibility: revealSwipeActions ? "visible" : "hidden",
          pointerEvents: swipedOpen ? "auto" : "none",
        }}
      >
        <button
          type="button"
          onClick={(e) => {
            e.stopPropagation();
            onSwipeOpenChange?.(null);
            onTogglePin?.(note.id);
          }}
          className="flex-1 flex flex-col items-center justify-center gap-0.5 rounded-lg bg-bamboo text-cloud text-[10.5px] font-body cursor-pointer"
        >
          <svg width="13" height="13" viewBox="0 0 24 24" fill="currentColor">
            <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
          </svg>
          <span>{note.pinned ? "取消" : "置顶"}</span>
        </button>
        <button
          type="button"
          onClick={(e) => {
            e.stopPropagation();
            onSwipeOpenChange?.(null);
            onRequestMoveCategory?.(note.id);
          }}
          className="flex-1 flex flex-col items-center justify-center gap-0.5 rounded-lg bg-[#b48322] text-white text-[10.5px] font-body cursor-pointer"
        >
          <svg
            width="13"
            height="13"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
          </svg>
          <span>分类</span>
        </button>
        <button
          type="button"
          onClick={(e) => {
            e.stopPropagation();
            onSwipeOpenChange?.(null);
            onRequestDelete?.(note.id);
          }}
          className="flex-1 flex flex-col items-center justify-center gap-0.5 rounded-lg bg-[#c94a3d] text-white text-[10.5px] font-body cursor-pointer"
        >
          <svg
            width="13"
            height="13"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <polyline points="3 6 5 6 21 6" />
            <path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2" />
          </svg>
          <span>删除</span>
        </button>
      </div>
      {cardInner}
    </div>
  );
});

interface PinnedNotesSectionProps {
  notes: NoteMetadata[];
  selectedId: string | null;
  hoveredId?: string | null;
  themeKey?: string;
  searchQuery?: string;
  searchSnippets?: Map<string, string>;
  searchOcrMatchIds?: Set<string>;
  imageBaseDir?: string;
  isMobile?: boolean;
  swipedNoteId?: string | null;
  onSwipeOpenChange?: (id: string | null) => void;
  onTogglePin?: (id: string) => void;
  onRequestMoveCategory?: (id: string) => void;
  onRequestDelete?: (id: string) => void;
  t: TFunction;
  onSelectNote: (id: string) => void;
  onOpenNoteMenu: (event: MouseEvent<HTMLElement>, noteId: string) => void;
  onHoverNoteChange?: (id: string | null) => void;
}

/** v1.6.0 置顶笔记独立分组：停驻列表最上方，双端同步。 */
export const PinnedNotesSection = memo(function PinnedNotesSection({
  notes,
  selectedId,
  hoveredId = null,
  themeKey = "",
  searchQuery,
  searchSnippets,
  searchOcrMatchIds,
  imageBaseDir,
  isMobile,
  swipedNoteId,
  onSwipeOpenChange,
  onTogglePin,
  onRequestMoveCategory,
  onRequestDelete,
  t,
  onSelectNote,
  onOpenNoteMenu,
  onHoverNoteChange,
}: PinnedNotesSectionProps) {
  if (notes.length === 0) return null;

  return (
    <div className="mb-2 pb-2 border-b border-paper-deep/35">
      <div className="flex items-center justify-between px-3 pb-1 text-[10px] font-mono text-bamboo/75 tracking-wider">
        <span className="inline-flex items-center gap-1">
          <svg
            width="10"
            height="10"
            viewBox="0 0 24 24"
            fill="currentColor"
            className="-rotate-12"
          >
            <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
          </svg>
          {t("main.pinned.title", { defaultValue: "置顶" })}
        </span>
        <span className="tabular-nums">{notes.length}</span>
      </div>
      <div className="space-y-0.5">
        {notes.map((note) => (
          <NoteListCard
            key={note.id}
            note={note}
            isSelected={note.id === selectedId}
            isHovered={note.id === hoveredId}
            themeKey={themeKey}
            showCategoryBadge
            snippetOverride={searchSnippets?.get(note.id)}
            ocrMatched={note.privacy !== "masked" && Boolean(searchOcrMatchIds?.has(note.id))}
            highlightQuery={searchQuery}
            imageBaseDir={imageBaseDir}
            isMobile={isMobile}
            swipedOpen={swipedNoteId === note.id}
            onSwipeOpenChange={onSwipeOpenChange}
            onTogglePin={onTogglePin}
            onRequestMoveCategory={onRequestMoveCategory}
            onRequestDelete={onRequestDelete}
            t={t}
            onSelect={onSelectNote}
            onContextMenu={onOpenNoteMenu}
            onHoverChange={onHoverNoteChange}
          />
        ))}
      </div>
    </div>
  );
});

interface CategoryBreadcrumbBarProps {
  activeCategory: string;
  onSelectCategory: (category: string) => void;
  t: TFunction;
}

/** 可逐级点击跳回父级的路径面包屑条（借鉴 Bear / Notion / Craft）。 */
export function CategoryBreadcrumbBar({
  activeCategory,
  onSelectCategory,
  t,
}: CategoryBreadcrumbBarProps) {
  if (!activeCategory) return null;
  const ancestors = categoryAncestors(activeCategory);

  return (
    <div className="mx-3 mb-2 flex items-center gap-1 px-2.5 py-1.5 rounded-xl bg-bamboo-mist/65 border border-bamboo/18">
      <div className="flex-1 min-w-0 flex flex-wrap items-center gap-0.5 text-[11px] font-body">
        <button
          type="button"
          onClick={() => onSelectCategory("")}
          className="px-1 py-0.5 rounded text-ink-faint hover:text-bamboo hover:bg-bamboo/10 transition-colors cursor-pointer"
        >
          {t("main.category.allShort", { defaultValue: "全部" })}
        </button>
        {ancestors.map((path, index) => {
          const name = path.split("/").pop() ?? path;
          const isLast = index === ancestors.length - 1;
          return (
            <span key={path} className="inline-flex items-center gap-0.5 min-w-0">
              <span className="text-bamboo/35 select-none text-[10px]">›</span>
              {isLast ? (
                <span
                  className="px-1 py-0.5 rounded font-medium text-bamboo truncate max-w-[140px]"
                  title={path}
                >
                  {name}
                </span>
              ) : (
                <button
                  type="button"
                  onClick={() => onSelectCategory(path)}
                  className="px-1 py-0.5 rounded text-ink-soft hover:text-bamboo hover:bg-bamboo/10 transition-colors truncate max-w-[96px] cursor-pointer"
                  title={path}
                >
                  {name}
                </button>
              )}
            </span>
          );
        })}
      </div>
      <button
        type="button"
        onClick={() => onSelectCategory("")}
        className="w-5 h-5 shrink-0 flex items-center justify-center rounded-md text-bamboo/60 hover:text-bamboo hover:bg-bamboo/15 transition-colors cursor-pointer"
        title={t("main.category.allNotes", { defaultValue: "全部笔记" })}
        aria-label={t("main.category.allNotes", { defaultValue: "全部笔记" })}
      >
        <svg
          width="11"
          height="11"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2.5"
          strokeLinecap="round"
        >
          <path d="M18 6L6 18M6 6l12 12" />
        </svg>
      </button>
    </div>
  );
}

interface CategoryTreeSectionProps {
  tree: CategoryNode[];
  notesByCategory: Map<string, NoteMetadata[]>;
  selectedId: string | null;
  hoveredId?: string | null;
  themeKey?: string;
  activeCategory: string;
  collapsedCategories: Set<string>;
  forceExpandPaths: Set<string>;
  dragOverCategory: string | null;
  renamingCategory: string | null;
  renameCategoryValue: string;
  creatingSubcategoryParent: string | null;
  subcategoryInputValue: string;
  isMobile: boolean;
  searchQuery?: string;
  searchSnippets?: Map<string, string>;
  searchOcrMatchIds?: Set<string>;
  imageBaseDir?: string;
  swipedNoteId?: string | null;
  onSwipeOpenChange?: (id: string | null) => void;
  onTogglePin?: (id: string) => void;
  onRequestMoveCategory?: (id: string) => void;
  onRequestDelete?: (id: string) => void;
  t: TFunction;
  onToggleCollapse: (path: string) => void;
  onToggleFilter: (path: string) => void;
  onOpenCategoryMenu: (event: MouseEvent<HTMLElement>, path: string) => void;
  onDragOverCategory: (path: string | null) => void;
  onDropNoteToCategory: (noteId: string, category: string) => void;
  onRenameValueChange: (value: string) => void;
  onCommitRename: (oldPath: string) => void;
  onCancelRename: () => void;
  onStartCreateSubcategory: (parentPath: string) => void;
  onCreateNoteInCategory?: (categoryPath: string) => void;
  onSubcategoryInputChange: (value: string) => void;
  onCommitCreateSubcategory: (parentPath: string) => void;
  onCancelCreateSubcategory: () => void;
  onSelectNote: (id: string) => void;
  onOpenNoteMenu: (event: MouseEvent<HTMLElement>, noteId: string) => void;
  onHoverNoteChange?: (id: string | null) => void;
}

/**
 * v1.3.8 / v1.6.0：嵌套式分类目录树（含首图缩略图、置顶标与移动端左滑快捷操作）。
 */
export const CategoryTreeSection = memo(function CategoryTreeSection({
  tree,
  notesByCategory,
  selectedId,
  hoveredId = null,
  themeKey = "",
  activeCategory,
  collapsedCategories,
  forceExpandPaths,
  dragOverCategory,
  renamingCategory,
  renameCategoryValue,
  creatingSubcategoryParent,
  subcategoryInputValue,
  isMobile,
  searchQuery,
  searchSnippets,
  searchOcrMatchIds,
  imageBaseDir,
  swipedNoteId,
  onSwipeOpenChange,
  onTogglePin,
  onRequestMoveCategory,
  onRequestDelete,
  t,
  onToggleCollapse,
  onToggleFilter,
  onOpenCategoryMenu,
  onDragOverCategory,
  onDropNoteToCategory,
  onRenameValueChange,
  onCommitRename,
  onCancelRename,
  onStartCreateSubcategory,
  onCreateNoteInCategory,
  onSubcategoryInputChange,
  onCommitCreateSubcategory,
  onCancelCreateSubcategory,
  onSelectNote,
  onOpenNoteMenu,
  onHoverNoteChange,
}: CategoryTreeSectionProps) {
  const filterLabel = t("main.category.filterBy", { defaultValue: "只看这个分类" });
  const newSubLabel = t("main.category.newSubcategory", { defaultValue: "新建子分类" });
  const newNoteHereLabel = t("main.category.newNoteHere", { defaultValue: "在此分类新建笔记" });

  const renderNode = (node: CategoryNode) => {
    const directNotes = notesByCategory.get(node.path) ?? [];
    const isCreatingChildHere = creatingSubcategoryParent === node.path;
    const isCollapsed =
      !isCreatingChildHere &&
      !forceExpandPaths.has(node.path) &&
      collapsedCategories.has(node.path);
    const isFiltering = activeCategory === node.path;
    const isDragTarget = dragOverCategory === node.path;
    const hasChildren = node.children.length > 0;
    const isTrulyEmpty = !hasChildren && directNotes.length === 0 && !isCreatingChildHere;

    return (
      <div key={node.path} className="select-none">
        <div
          className={`flex items-center gap-1.5 rounded-lg px-2 transition-all duration-150 ease-out cursor-pointer group/cat ${
            isMobile ? "min-h-[38px] py-1.5" : "py-1.5"
          } ${
            isDragTarget
              ? "bg-bamboo/15 ring-1 ring-bamboo/35"
              : isFiltering
                ? "bg-bamboo-mist/85 text-bamboo ring-1 ring-bamboo/18"
                : !isCollapsed && node.depth === 0
                  ? "bg-paper-warm/55 hover:bg-paper-warm/90"
                  : "hover:bg-paper-warm/75"
          }`}
          title={node.path}
          onClick={() => onToggleCollapse(node.path)}
          onContextMenu={(e) => onOpenCategoryMenu(e, node.path)}
          onDragOver={(e) => {
            e.preventDefault();
            e.dataTransfer.dropEffect = "move";
            onDragOverCategory(node.path);
          }}
          onDragLeave={(e) => {
            if (!e.currentTarget.contains(e.relatedTarget as Node)) {
              onDragOverCategory(null);
            }
          }}
          onDrop={(e) => {
            e.preventDefault();
            onDragOverCategory(null);
            const noteId = e.dataTransfer.getData("text/plain");
            if (noteId) onDropNoteToCategory(noteId, node.path);
          }}
        >
          <svg
            width="11"
            height="11"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2.4"
            strokeLinecap="round"
            strokeLinejoin="round"
            className={`shrink-0 transition-transform duration-200 ${
              isFiltering ? "text-bamboo" : "text-ink-ghost group-hover/cat:text-bamboo/70"
            } ${isCollapsed ? "" : "rotate-90"}`}
          >
            <polyline points="9 18 15 12 9 6" />
          </svg>

          {isCollapsed ? (
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="1.8"
              strokeLinecap="round"
              strokeLinejoin="round"
              className={`shrink-0 transition-colors duration-150 ${
                isFiltering ? "text-bamboo" : "text-bamboo/60 group-hover/cat:text-bamboo/85"
              }`}
            >
              <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
            </svg>
          ) : (
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="1.8"
              strokeLinecap="round"
              strokeLinejoin="round"
              className="shrink-0 text-bamboo/85 transition-colors duration-150"
            >
              <path d="M2 6a2 2 0 0 1 2-2h5l2 2h9a2 2 0 0 1 2 2v1H2V6z" />
              <path d="M2 9h20l-2 10a2 2 0 0 1-2 1.6H6a2 2 0 0 1-2-1.6L2 9z" />
            </svg>
          )}

          {renamingCategory === node.path ? (
            <input
              type="text"
              autoFocus
              value={renameCategoryValue}
              onChange={(e) => onRenameValueChange(e.target.value)}
              onKeyDown={(e) => {
                e.stopPropagation();
                if (e.key === "Enter") onCommitRename(node.path);
                if (e.key === "Escape") onCancelRename();
              }}
              onBlur={() => onCommitRename(node.path)}
              onClick={(e) => e.stopPropagation()}
              className="flex-1 min-w-0 px-1.5 py-0.5 text-[11.5px] font-body text-ink bg-cloud border border-bamboo/40 rounded"
            />
          ) : (
            <div className="flex-1 min-w-0 flex items-center gap-1.5">
              <span
                className={`truncate transition-colors duration-150 ${
                  node.depth === 0 ? "text-[12.5px] font-medium" : "text-[12px] font-normal"
                } ${
                  isFiltering ? "text-bamboo font-medium" : "text-ink-soft group-hover/cat:text-ink"
                }`}
              >
                {node.name}
              </span>
              <span
                className={`shrink-0 min-w-[18px] text-center px-1.5 py-[1px] rounded-full text-[10px] font-mono tabular-nums transition-colors duration-150 ${
                  isFiltering
                    ? "bg-bamboo/18 text-bamboo"
                    : node.totalCount > 0
                      ? "bg-bamboo/8 text-ink-faint/80"
                      : "text-ink-ghost/60"
                }`}
              >
                {node.totalCount}
              </span>
            </div>
          )}

          <div className="flex items-center gap-1 shrink-0">
            {onCreateNoteInCategory && (
              <button
                type="button"
                onClick={(e) => {
                  e.stopPropagation();
                  onCreateNoteInCategory(node.path);
                }}
                className={`w-[26px] h-[26px] flex items-center justify-center rounded-lg text-ink-ghost/85 hover:text-bamboo hover:bg-bamboo-mist/70 active:scale-95 transition-all duration-150 cursor-pointer ${
                  isMobile
                    ? "opacity-85"
                    : "opacity-0 group-hover/cat:opacity-100 focus:opacity-100"
                }`}
                title={newNoteHereLabel}
                aria-label={newNoteHereLabel}
              >
                <svg
                  width="13.5"
                  height="13.5"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.85"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                >
                  <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
                  <polyline points="14 2 14 8 20 8" />
                  <line x1="12" y1="12" x2="12" y2="18" />
                  <line x1="9" y1="15" x2="15" y2="15" />
                </svg>
              </button>
            )}
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                onStartCreateSubcategory(node.path);
              }}
              className={`w-[26px] h-[26px] flex items-center justify-center rounded-lg text-ink-ghost/85 hover:text-bamboo hover:bg-bamboo-mist/70 active:scale-95 transition-all duration-150 cursor-pointer ${
                isMobile ? "opacity-85" : "opacity-0 group-hover/cat:opacity-100 focus:opacity-100"
              }`}
              title={newSubLabel}
              aria-label={newSubLabel}
            >
              <svg
                width="13.5"
                height="13.5"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M12 10v6M9 13h6" />
                <path d="M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z" />
              </svg>
            </button>

            <button
              type="button"
              data-testid={`category-filter-${node.path}`}
              onClick={(e) => {
                e.stopPropagation();
                onToggleFilter(node.path);
              }}
              className={`w-[26px] h-[26px] flex items-center justify-center rounded-lg active:scale-95 cursor-pointer transition-all duration-150 ${
                isFiltering
                  ? "bg-bamboo/18 text-bamboo opacity-100"
                  : isMobile
                    ? "text-ink-ghost/85 opacity-85 hover:text-bamboo hover:bg-bamboo-mist/70"
                    : "text-ink-ghost/85 opacity-0 group-hover/cat:opacity-100 focus:opacity-100 hover:text-bamboo hover:bg-bamboo-mist/70"
              }`}
              title={isFiltering ? `${filterLabel}（再次点击取消）` : filterLabel}
              aria-label={isFiltering ? `${filterLabel}（再次点击取消）` : filterLabel}
              aria-pressed={isFiltering}
            >
              <svg
                width="13.5"
                height="13.5"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M3 5h18l-7 8v6l-4 2v-8L3 5z" />
              </svg>
            </button>
          </div>
        </div>

        <div className={`category-body ${isCollapsed ? "" : "expanded"}`}>
          <div className="category-body-inner">
            {(!isCollapsed || isCreatingChildHere) && (
              <div
                className={`ml-[13px] pl-2.5 mt-0.5 mb-1 border-l transition-colors duration-150 space-y-0.5 ${
                  isDragTarget ? "border-bamboo/45" : "border-bamboo/15 hover:border-bamboo/30"
                }`}
                onDragOver={(e) => {
                  e.preventDefault();
                  e.dataTransfer.dropEffect = "move";
                  onDragOverCategory(node.path);
                }}
                onDragLeave={(e) => {
                  if (!e.currentTarget.contains(e.relatedTarget as Node)) {
                    onDragOverCategory(null);
                  }
                }}
                onDrop={(e) => {
                  e.preventDefault();
                  onDragOverCategory(null);
                  const noteId = e.dataTransfer.getData("text/plain");
                  if (noteId) onDropNoteToCategory(noteId, node.path);
                }}
              >
                {isCreatingChildHere && (
                  <div className="py-1 pr-1">
                    <input
                      type="text"
                      autoFocus
                      value={subcategoryInputValue}
                      onChange={(e) => onSubcategoryInputChange(e.target.value)}
                      onKeyDown={(e) => {
                        e.stopPropagation();
                        if (e.key === "Enter") onCommitCreateSubcategory(node.path);
                        if (e.key === "Escape") onCancelCreateSubcategory();
                      }}
                      onBlur={() => onCommitCreateSubcategory(node.path)}
                      placeholder={t("main.category.subcategoryPlaceholder", {
                        parent: node.name,
                        defaultValue: "在「{{parent}}」下新建子分类…",
                      })}
                      className="w-full px-2 h-7 rounded-lg text-[11.5px] font-body text-ink bg-cloud border border-bamboo/35 placeholder:text-ink-ghost/65"
                    />
                  </div>
                )}

                {node.children.map((child) => renderNode(child))}

                {directNotes.map((note) => (
                  <NoteListCard
                    key={note.id}
                    note={note}
                    isSelected={note.id === selectedId}
                    isHovered={note.id === hoveredId}
                    themeKey={themeKey}
                    compact
                    showCategoryBadge={false}
                    snippetOverride={searchSnippets?.get(note.id)}
                    ocrMatched={
                      note.privacy !== "masked" && Boolean(searchOcrMatchIds?.has(note.id))
                    }
                    highlightQuery={searchQuery}
                    imageBaseDir={imageBaseDir}
                    isMobile={isMobile}
                    swipedOpen={swipedNoteId === note.id}
                    onSwipeOpenChange={onSwipeOpenChange}
                    onTogglePin={onTogglePin}
                    onRequestMoveCategory={onRequestMoveCategory}
                    onRequestDelete={onRequestDelete}
                    t={t}
                    onSelect={onSelectNote}
                    onContextMenu={onOpenNoteMenu}
                    onHoverChange={onHoverNoteChange}
                  />
                ))}

                {isTrulyEmpty ? (
                  <div className="px-2 py-2 text-[11px] text-ink-ghost/55 font-body">
                    {t("main.category.emptyFolder", { defaultValue: "空文件夹" })}
                  </div>
                ) : null}
              </div>
            )}
          </div>
        </div>
      </div>
    );
  };

  return <div className="space-y-0.5 px-1">{tree.map((node) => renderNode(node))}</div>;
});
