import { useMemo, useState, useEffect } from "react";
import { createPortal } from "react-dom";
import type { TFunction } from "i18next";
import { convertFileSrc } from "@tauri-apps/api/core";
import type { NoteMetadata, NotePrivacy } from "../features/notes/types";
import {
  displayPreview,
  formatShortDate,
  getDisplayTitle,
  shouldShowNoteCover,
} from "../features/notes/noteUtils";
import { resolveMarkdownImageSrc } from "../features/markdown/imageSrc";
import { getTagStyleVars } from "../features/tags/tagUtils";

interface MobileNoteActionSheetProps {
  note: NoteMetadata | null;
  imageBaseDir?: string;
  t: TFunction;
  onClose: () => void;
  onSetPrivacy: (noteId: string, privacy: NotePrivacy) => void;
  onTogglePin: (noteId: string) => void;
  onOpenTags: (noteId: string) => void;
  onRequestMoveCategory: (noteId: string) => void;
  onOpenPoster: (note: NoteMetadata) => void;
  onExportNote: (note: NoteMetadata) => void;
  onDeleteNote: (noteId: string) => void;
}

/**
 * v3.1.2：方案 2A — Apple iOS 原生悬浮聚焦液态玻璃长按菜单。
 * - 背景柔和虚化，点击空白处即退（无冗余横条与关闭 ×）；
 * - 上方聚焦浮起当前笔记的迷你液态玻璃预览卡；
 * - 下方紧贴 260px 宽 4 层光学液态玻璃悬浮菜单，分组清晰、未激活态一律中性无绿色误导。
 */
export function MobileNoteActionSheet({
  note,
  imageBaseDir,
  t,
  onClose,
  onSetPrivacy,
  onTogglePin,
  onOpenTags,
  onRequestMoveCategory,
  onOpenPoster,
  onExportNote,
  onDeleteNote,
}: MobileNoteActionSheetProps) {
  const [imgFailed, setImgFailed] = useState(false);
  const hasLeadingCover = note ? shouldShowNoteCover(note) : false;

  const coverUrl = useMemo(() => {
    if (!hasLeadingCover || !note?.coverImage) return "";
    return resolveMarkdownImageSrc(note.coverImage, imageBaseDir, convertFileSrc);
  }, [hasLeadingCover, note?.coverImage, imageBaseDir]);

  useEffect(() => {
    setImgFailed(false);
  }, [coverUrl]);

  if (!note) return null;

  const isMasked = note.privacy === "masked";
  const isVault = note.privacy === "vault";
  const titleText = getDisplayTitle(note, t);
  const showCover = Boolean(!isMasked && coverUrl && !imgFailed);
  const previewText =
    displayPreview(note.preview) ||
    (note.hasAudio ? "语音记录" : t("common.blankNote", { defaultValue: "空白笔记" }));
  const visibleTags = (note.tags ?? []).slice(0, 3);

  return createPortal(
    <div
      className="fixed inset-0 z-[9995] flex flex-col items-center justify-center px-5 py-6 bg-ink/28 backdrop-blur-md animate-fade-in"
      onClick={onClose}
    >
      <div
        className="w-full max-w-[300px] max-h-[88vh] flex flex-col items-center gap-3 overflow-y-auto scrollbar-hidden"
        onClick={(e) => e.stopPropagation()}
      >
        {/* 上方：聚焦浮起的当前笔记迷你液态玻璃预览卡 */}
        <div className="suji-context-pop floral-apple-card w-full rounded-[22px] overflow-hidden border border-paper-deep/45 shadow-xl shrink-0">
          {showCover && (
            <div className="w-full max-h-[118px] overflow-hidden bg-paper-deep/25 border-b border-paper-deep/30">
              <img
                src={coverUrl}
                alt=""
                onError={() => setImgFailed(true)}
                className="w-full h-full max-h-[118px] object-cover block"
              />
            </div>
          )}
          <div className="px-3.5 py-3 space-y-1.5">
            <div className="flex items-start justify-between gap-2">
              <h3 className="text-[14px] font-display font-semibold text-ink leading-snug line-clamp-2 min-w-0">
                {titleText}
              </h3>
              {(isMasked || isVault) && (
                <span className="inline-flex items-center gap-0.5 px-1.5 py-[2px] rounded-full bg-bamboo-mist/90 text-bamboo text-[10px] font-body shrink-0">
                  {isVault ? "暗匣" : "防窥"}
                </span>
              )}
            </div>

            {isMasked ? (
              <div className="suji-masked-seal px-2.5 py-2 rounded-xl text-[11px] font-body text-bamboo/90 text-center">
                私密内容已隐藏
              </div>
            ) : (
              <p className="text-[11.5px] font-body text-ink-faint leading-relaxed line-clamp-2">
                {previewText}
              </p>
            )}

            {visibleTags.length > 0 && (
              <div className="flex flex-wrap items-center gap-1 pt-0.5">
                {visibleTags.map((tag) => (
                  <span
                    key={tag}
                    style={getTagStyleVars(tag)}
                    className="floral-tag-pill inline-flex items-center gap-0.5 h-[19px] px-1.5 rounded-full text-[9.5px] font-body leading-[1.35]"
                  >
                    <span className="floral-tag-dot w-1 h-1 rounded-full shrink-0" />
                    <span className="truncate leading-[1.35] max-w-[84px]">{tag}</span>
                  </span>
                ))}
              </div>
            )}

            <div className="flex items-center justify-between text-[10px] font-mono text-ink-ghost pt-1 border-t border-paper-deep/25">
              <span className="truncate max-w-[170px] font-body">{note.category || "未分类"}</span>
              <span className="tabular-nums shrink-0">
                {formatShortDate(note.updatedAt)} · {note.wordCount} 字
              </span>
            </div>
          </div>
        </div>

        {/* 下方：Apple 风格 4 层光学液态玻璃悬浮菜单（无 ×、无横条、无生硬网格线） */}
        <div
          className="suji-context-pop suji-glass-context-menu w-[262px] overflow-hidden shrink-0"
          style={{ animationDelay: "28ms" }}
        >
          {/* 第 1 组：私密防窥与暗匣（仅真正激活态亮竹青 ✓，未激活一律中性无绿底） */}
          <div className="py-1">
            <button
              type="button"
              onClick={() => {
                onClose();
                onSetPrivacy(note.id, isMasked ? "" : "masked");
              }}
              className="w-full px-4 py-2.5 flex items-center justify-between gap-2.5 text-left active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <span
                className={`inline-flex items-center gap-2.5 text-[13.5px] font-body ${
                  isMasked ? "text-bamboo font-medium" : "text-ink"
                }`}
              >
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.85"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  className={isMasked ? "text-bamboo" : "text-ink-faint"}
                >
                  <path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94" />
                  <path d="M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19" />
                  <line x1="1" y1="1" x2="23" y2="23" />
                </svg>
                <span>{isMasked ? "取消防窥隐藏" : "防窥隐藏"}</span>
              </span>
              {isMasked && (
                <span className="inline-flex items-center gap-0.5 text-[11px] font-body text-bamboo shrink-0">
                  <span>已开启</span>
                  <svg
                    width="12"
                    height="12"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2.6"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <polyline points="20 6 9 17 4 12" />
                  </svg>
                </span>
              )}
            </button>

            <div className="mx-4 border-t border-paper-deep/25" />

            <button
              type="button"
              onClick={() => {
                onClose();
                onSetPrivacy(note.id, isVault ? "" : "vault");
              }}
              className="w-full px-4 py-2.5 flex items-center justify-between gap-2.5 text-left active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <span
                className={`inline-flex items-center gap-2.5 text-[13.5px] font-body ${
                  isVault ? "text-bamboo font-medium" : "text-ink"
                }`}
              >
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.85"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  className={isVault ? "text-bamboo" : "text-ink-faint"}
                >
                  <rect x="4" y="11" width="16" height="10" rx="2.5" />
                  <path d="M8 11V7a4 4 0 0 1 8 0v4" />
                </svg>
                <span>{isVault ? "移出私密暗匣" : "移入私密暗匣"}</span>
              </span>
              {isVault && (
                <span className="inline-flex items-center gap-0.5 text-[11px] font-body text-bamboo shrink-0">
                  <span>暗匣中</span>
                  <svg
                    width="12"
                    height="12"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2.6"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <polyline points="20 6 9 17 4 12" />
                  </svg>
                </span>
              )}
            </button>
          </div>

          <div className="h-[5px] bg-paper-deep/22" />

          {/* 第 2 组：整理与分享 */}
          <div className="py-1">
            <button
              type="button"
              onClick={() => {
                onClose();
                onTogglePin(note.id);
              }}
              className="w-full px-4 py-2.5 flex items-center justify-between gap-2.5 text-left text-[13.5px] font-body text-ink active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <span className="inline-flex items-center gap-2.5">
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill={note.pinned ? "currentColor" : "none"}
                  stroke="currentColor"
                  strokeWidth="1.85"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  className={note.pinned ? "text-bamboo -rotate-12" : "text-ink-faint -rotate-12"}
                >
                  <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
                </svg>
                <span>{note.pinned ? "取消置顶" : "置顶笔记"}</span>
              </span>
            </button>

            <div className="mx-4 border-t border-paper-deep/22" />

            <button
              type="button"
              onClick={() => {
                onClose();
                onOpenTags(note.id);
              }}
              className="w-full px-4 py-2.5 flex items-center gap-2.5 text-left text-[13.5px] font-body text-ink active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="text-ink-faint"
              >
                <path d="M20.59 13.41l-7.17 7.17a2 2 0 0 1-2.83 0L2 12V2h10l8.59 8.59a2 2 0 0 1 0 2.82z" />
                <line x1="7" y1="7" x2="7.01" y2="7" />
              </svg>
              <span>管理印签</span>
            </button>

            <div className="mx-4 border-t border-paper-deep/22" />

            <button
              type="button"
              onClick={() => {
                onClose();
                onRequestMoveCategory(note.id);
              }}
              className="w-full px-4 py-2.5 flex items-center gap-2.5 text-left text-[13.5px] font-body text-ink active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="text-ink-faint"
              >
                <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
              </svg>
              <span>移动分类</span>
            </button>

            <div className="mx-4 border-t border-paper-deep/22" />

            <button
              type="button"
              onClick={() => {
                onClose();
                onOpenPoster(note);
              }}
              className="w-full px-4 py-2.5 flex items-center gap-2.5 text-left text-[13.5px] font-body text-ink active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="text-ink-faint"
              >
                <rect x="4" y="3" width="16" height="18" rx="2.5" />
                <line x1="8" y1="8" x2="16" y2="8" />
                <line x1="8" y1="12" x2="14" y2="12" />
                <path d="M12 16v3m-1.5-1.5L12 19l1.5-1.5" />
              </svg>
              <span>生成素记长图</span>
            </button>

            <div className="mx-4 border-t border-paper-deep/22" />

            <button
              type="button"
              onClick={() => {
                onClose();
                onExportNote(note);
              }}
              className="w-full px-4 py-2.5 flex items-center gap-2.5 text-left text-[13.5px] font-body text-ink active:bg-bamboo-mist/55 transition-colors cursor-pointer"
            >
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="text-ink-faint"
              >
                <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
                <polyline points="7 10 12 15 17 10" />
                <line x1="12" y1="15" x2="12" y2="3" />
              </svg>
              <span>导出 Markdown</span>
            </button>
          </div>

          <div className="h-[5px] bg-paper-deep/22" />

          {/* 第 3 组：危险操作 */}
          <div className="py-1">
            <button
              type="button"
              onClick={() => {
                onClose();
                onDeleteNote(note.id);
              }}
              className="w-full px-4 py-2.5 flex items-center gap-2.5 text-left text-[13.5px] font-body text-red-500 active:bg-danger-bg transition-colors cursor-pointer"
            >
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.85"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6M10 11v5M14 11v5" />
              </svg>
              <span>移入回收站</span>
            </button>
          </div>
        </div>
      </div>
    </div>,
    document.body,
  );
}
