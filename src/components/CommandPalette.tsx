import { useEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { createPortal } from "react-dom";
import type { TFunction } from "i18next";
import { convertFileSrc } from "@tauri-apps/api/core";
import { searchNotesV2 } from "../features/notes/api";
import type { NoteMetadata, NoteSearchHitV2 } from "../features/notes/types";
import {
  displayPreview,
  filterNotes,
  formatShortDate,
  getDisplayTitle,
  shouldShowNoteCover,
} from "../features/notes/noteUtils";
import { resolveMarkdownImageSrc } from "../features/markdown/imageSrc";
import { PAPER_THEMES, normalizePaperTheme } from "../features/settings/theme";
import type { PaperThemeId, ReadingWidth } from "../features/settings/types";
import type { TagStat } from "../features/tags/tagUtils";

export interface CommandPaletteAction {
  id: string;
  label: string;
  hint?: string;
  keywords: string;
  swatch?: { paper: string; accent: string; border: string };
  active?: boolean;
  onRun: () => void;
}

interface CommandPaletteProps {
  open: boolean;
  notes: NoteMetadata[];
  selectedId: string | null;
  imageBaseDir?: string;
  paperTheme?: PaperThemeId;
  readingWidth?: ReadingWidth;
  t: TFunction;
  onClose: () => void;
  onSelectNote: (id: string) => void;
  onNewNote: (kind: "markdown" | "plain") => void;
  onQuickVoiceRecord?: () => void;
  onImportNote: () => void;
  onExportBackup: () => void;
  onExportPoster?: () => void;
  onTriggerSync: () => void;
  onSelectPaperTheme: (themeId: PaperThemeId) => void;
  onToggleReadingWidth: () => void;
  onOpenCategories: () => void;
  onOpenTrash: () => void;
  onOpenSettings: () => void;
  vaultOpen?: boolean;
  onToggleVault?: () => void;
  allTagStats?: TagStat[];
  onFilterByTag?: (tag: string) => void;
}

type PaletteEntry =
  | { kind: "note"; id: string; note: NoteMetadata; snippet?: string; ocrMatched?: boolean }
  | { kind: "command"; id: string; command: CommandPaletteAction };

let cachedPaletteQuery = "";
let cachedPaletteRegex: RegExp | null = null;

function getPaletteHighlightRegex(query: string): RegExp | null {
  const normalized = query.trim();
  if (!normalized) return null;
  if (normalized === cachedPaletteQuery) return cachedPaletteRegex;
  const terms = normalized.split(/\s+/u).filter(Boolean);
  if (terms.length === 0) {
    cachedPaletteQuery = normalized;
    cachedPaletteRegex = null;
    return null;
  }
  const escaped = terms.map((term) => term.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  cachedPaletteQuery = normalized;
  cachedPaletteRegex = new RegExp(`(${escaped.join("|")})`, "giu");
  return cachedPaletteRegex;
}

function highlightQuery(text: string, query: string): ReactNode {
  if (!text) return text;
  const regex = getPaletteHighlightRegex(query);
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

/**
 * v1.7.0 桌面端 Ctrl+K 全局全文快搜与命令面板（借鉴 Obsidian / Raycast）：
 * - 默认模式即时检索全库标题/正文（接入 Rust `notes_search`）并高亮命中片段；
 * - 键入 `>` 或点选「指令」切入命令模式，键盘直达新建、切换 5 套东方纸色、同步、版心与备份。
 */
export function CommandPalette({
  open,
  notes,
  selectedId,
  imageBaseDir,
  paperTheme,
  readingWidth = "comfortable",
  t,
  onClose,
  onSelectNote,
  onNewNote,
  onQuickVoiceRecord,
  onImportNote,
  onExportBackup,
  onExportPoster,
  onTriggerSync,
  onSelectPaperTheme,
  onToggleReadingWidth,
  onOpenCategories,
  onOpenTrash,
  onOpenSettings,
  vaultOpen = false,
  onToggleVault,
  allTagStats = [],
  onFilterByTag,
}: CommandPaletteProps) {
  const [query, setQuery] = useState("");
  const [activeIndex, setActiveIndex] = useState(0);
  const [hits, setHits] = useState<NoteSearchHitV2[] | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const seqRef = useRef(0);

  const isCommandMode = query.trimStart().startsWith(">");
  const cleanQuery = isCommandMode ? query.trimStart().slice(1).trim() : query.trim();
  const activePaper = normalizePaperTheme(paperTheme);

  useEffect(() => {
    if (!open) {
      setQuery("");
      setActiveIndex(0);
      setHits(null);
      return;
    }
    requestAnimationFrame(() => inputRef.current?.focus());
  }, [open]);

  useEffect(() => {
    if (!open || isCommandMode || !cleanQuery) {
      setHits(null);
      return;
    }
    const seq = ++seqRef.current;
    const timer = window.setTimeout(() => {
      void searchNotesV2({
        query: cleanQuery,
        scope: vaultOpen ? "vault_only" : "public",
      })
        .then((res) => {
          if (seqRef.current === seq) setHits(res);
        })
        .catch(() => {
          if (seqRef.current === seq) setHits(null);
        });
    }, 60);
    return () => window.clearTimeout(timer);
  }, [open, isCommandMode, cleanQuery, vaultOpen]);

  const allCommands = useMemo<CommandPaletteAction[]>(() => {
    const base: CommandPaletteAction[] = [
      {
        id: "cmd-new-md",
        label: t("main.sidebar.kindMarkdown", { defaultValue: "新建 Markdown 笔记" }),
        hint: "源码 + 预览",
        keywords: "new markdown md 新建 笔记 写作",
        onRun: () => onNewNote("markdown"),
      },
      {
        id: "cmd-new-plain",
        label: t("main.sidebar.kindPlain", { defaultValue: "新建普通笔记" }),
        hint: "富文本，图片内联显示",
        keywords: "new plain rich 新建 普通 富文本 记事本",
        onRun: () => onNewNote("plain"),
      },
      {
        id: "cmd-sync-now",
        label: "立即执行局域网同步",
        hint: "与局域网已配对设备即时对齐",
        keywords: "sync lan 同步 局域网 刷新",
        onRun: onTriggerSync,
      },
      {
        id: "cmd-reading-width",
        label:
          readingWidth === "comfortable" ? "切换正文版心：铺满窗口" : "切换正文版心：黄金阅读版心",
        hint: readingWidth === "comfortable" ? "当前为 760px 居中版心" : "当前为铺满宽屏",
        keywords: "width reading measure 版心 居中 宽屏 阅读",
        onRun: onToggleReadingWidth,
      },
      ...PAPER_THEMES.map((palette) => ({
        id: `cmd-theme-${palette.id}`,
        label: `切换纸色：${palette.name}（${palette.subtitle}）`,
        hint: palette.mode === "dark" ? "暗色纸墨" : "浅色纸墨",
        keywords: `theme paper color 主题 纸色 ${palette.name} ${palette.subtitle} ${palette.id}`,
        swatch: {
          paper: palette.paper,
          accent: palette.accent,
          border: palette.paperDeep,
        },
        active: activePaper === palette.id,
        onRun: () => onSelectPaperTheme(palette.id),
      })),
      {
        id: "cmd-import",
        label: t("main.sidebar.importMarkdown", { defaultValue: "导入 Markdown 文件" }),
        keywords: "import md 导入",
        onRun: onImportNote,
      },
      {
        id: "cmd-backup",
        label: "导出全量 ZIP 备份",
        hint: "打包全部笔记、图片与录音",
        keywords: "backup zip export 备份 导出",
        onRun: onExportBackup,
      },
      ...(onQuickVoiceRecord
        ? [
            {
              id: "cmd-quick-voice",
              label: "快速语音速记",
              hint: "原地开始录音并自动生成语音随记",
              keywords: "voice audio record mic 语音 录音 速记 麦克风",
              onRun: onQuickVoiceRecord,
            },
          ]
        : []),
      ...(onExportPoster
        ? [
            {
              id: "cmd-poster",
              label: "生成当前笔记长图海报",
              hint: "素记纸墨排版 · 高清 PNG 保存或复制",
              keywords: "poster share image png 长图 海报 分享 图片",
              onRun: onExportPoster,
            },
          ]
        : []),
      {
        id: "cmd-categories",
        label: "打开分类浏览",
        keywords: "category folder 分类 目录",
        onRun: onOpenCategories,
      },
      {
        id: "cmd-trash",
        label: "打开回收站",
        keywords: "trash delete 回收站 恢复",
        onRun: onOpenTrash,
      },
      ...(onToggleVault
        ? [
            {
              id: "cmd-vault",
              label: vaultOpen ? "立即落锁私密暗匣" : "打开私密暗匣",
              hint: "Ctrl+Shift+L",
              keywords: "vault private lock secret 暗匣 私密 机密 密码 锁定",
              onRun: onToggleVault,
            },
          ]
        : []),
      {
        id: "cmd-settings",
        label: "打开应用设置",
        keywords: "settings preferences 设置 配置",
        onRun: onOpenSettings,
      },
      ...(onFilterByTag
        ? allTagStats.slice(0, 12).map((stat) => ({
            id: `cmd-tag-${stat.tag}`,
            label: `按印签筛选：#${stat.tag}`,
            hint: `${stat.count} 篇笔记`,
            keywords: `tag 印签 标签 #${stat.tag} ${stat.tag}`,
            swatch: {
              paper: stat.pigment.light,
              accent: stat.pigment.dark,
              border: stat.pigment.light,
            },
            onRun: () => onFilterByTag(stat.tag),
          }))
        : []),
    ];
    return base;
  }, [
    activePaper,
    allTagStats,
    onExportBackup,
    onExportPoster,
    onFilterByTag,
    onImportNote,
    onNewNote,
    onOpenCategories,
    onOpenSettings,
    onOpenTrash,
    onQuickVoiceRecord,
    onSelectPaperTheme,
    onToggleReadingWidth,
    onToggleVault,
    onTriggerSync,
    readingWidth,
    t,
    vaultOpen,
  ]);

  const entries = useMemo<PaletteEntry[]>(() => {
    if (isCommandMode) {
      const q = cleanQuery.toLowerCase();
      const filtered = q
        ? allCommands.filter(
            (c) =>
              c.label.toLowerCase().includes(q) ||
              (c.hint?.toLowerCase().includes(q) ?? false) ||
              c.keywords.toLowerCase().includes(q),
          )
        : allCommands;
      return filtered.map((command) => ({ kind: "command", id: command.id, command }));
    }

    if (!cleanQuery) {
      const topNotes: PaletteEntry[] = notes.slice(0, 8).map((note) => ({
        kind: "note",
        id: `note-${note.id}`,
        note,
      }));
      const quickCmds: PaletteEntry[] = allCommands.slice(0, 4).map((command) => ({
        kind: "command",
        id: command.id,
        command,
      }));
      return [...topNotes, ...quickCmds];
    }

    const byId = new Map(notes.map((n) => [n.id, n]));
    const seen = new Set<string>();
    const matchedNotes: PaletteEntry[] = [];

    if (hits) {
      for (const hit of hits) {
        const note = byId.get(hit.id);
        if (note && !seen.has(note.id)) {
          seen.add(note.id);
          const isMasked = note.privacy === "masked";
          matchedNotes.push({
            kind: "note",
            id: `note-${note.id}`,
            note,
            snippet: isMasked ? undefined : hit.snippet || undefined,
            ocrMatched: !isMasked && hit.matchedSources.includes("ocr"),
          });
        }
      }
    }
    for (const note of filterNotes(notes, cleanQuery)) {
      if (!seen.has(note.id)) {
        seen.add(note.id);
        matchedNotes.push({ kind: "note", id: `note-${note.id}`, note });
      }
    }

    const q = cleanQuery.toLowerCase();
    const matchedCommands: PaletteEntry[] = allCommands
      .filter((c) => c.label.toLowerCase().includes(q) || c.keywords.toLowerCase().includes(q))
      .slice(0, 4)
      .map((command) => ({ kind: "command", id: command.id, command }));

    return [...matchedNotes.slice(0, 12), ...matchedCommands];
  }, [allCommands, cleanQuery, hits, isCommandMode, notes]);

  useEffect(() => {
    setActiveIndex(0);
  }, [query, isCommandMode]);

  useEffect(() => {
    if (activeIndex >= entries.length && entries.length > 0) {
      setActiveIndex(entries.length - 1);
    }
  }, [activeIndex, entries.length]);

  useEffect(() => {
    if (!open) return;
    const activeEl = listRef.current?.querySelector<HTMLElement>(
      `[data-palette-idx="${activeIndex}"]`,
    );
    activeEl?.scrollIntoView({ block: "nearest" });
  }, [activeIndex, open]);

  const executeEntry = (entry: PaletteEntry | undefined) => {
    if (!entry) return;
    onClose();
    if (entry.kind === "note") {
      onSelectNote(entry.note.id);
    } else {
      entry.command.onRun();
    }
  };

  if (!open) return null;

  return createPortal(
    <div
      className="fixed inset-0 z-[9996] flex items-start justify-center pt-[12vh] px-4 bg-black/32 backdrop-blur-[2px] animate-fade-in"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="全局快搜与命令面板"
        className="animate-menu-enter w-full max-w-[560px] rounded-2xl bg-paper/96 backdrop-blur-md border border-paper-deep/70 shadow-[0_24px_64px_rgba(0,0,0,0.24)] overflow-hidden flex flex-col"
        onKeyDown={(e) => {
          if (e.key === "Escape") {
            e.preventDefault();
            onClose();
            return;
          }
          if (e.key === "ArrowDown") {
            e.preventDefault();
            if (entries.length > 0) setActiveIndex((i) => (i + 1) % entries.length);
            return;
          }
          if (e.key === "ArrowUp") {
            e.preventDefault();
            if (entries.length > 0)
              setActiveIndex((i) => (i - 1 + entries.length) % entries.length);
            return;
          }
          if (e.key === "Enter") {
            e.preventDefault();
            executeEntry(entries[activeIndex]);
          }
        }}
      >
        <div className="flex items-center gap-2.5 px-4 h-12 border-b border-paper-deep/45 bg-cloud/55">
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            className="text-bamboo shrink-0"
          >
            {isCommandMode ? (
              <polyline points="9 18 15 12 9 6" />
            ) : (
              <>
                <circle cx="11" cy="11" r="8" />
                <path d="m21 21-4.35-4.35" />
              </>
            )}
          </svg>
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder={
              isCommandMode
                ? "输入指令（切换纸色、同步、备份、新建…）"
                : "全文搜索笔记，或输入 > 执行快捷指令…"
            }
            className="flex-1 text-[13.5px] font-body text-ink placeholder:text-ink-ghost/70 bg-transparent"
          />
          <button
            type="button"
            onClick={() => {
              setQuery((prev) =>
                prev.trimStart().startsWith(">")
                  ? prev.trimStart().slice(1).trimStart()
                  : `> ${prev}`,
              );
              inputRef.current?.focus();
            }}
            className={`px-2 py-0.5 rounded-md text-[10.5px] font-mono transition-colors cursor-pointer shrink-0 ${
              isCommandMode
                ? "bg-bamboo text-cloud"
                : "bg-paper-warm text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/70"
            }`}
            title="切换指令模式"
          >
            &gt; 指令
          </button>
        </div>

        <div ref={listRef} className="max-h-[56vh] overflow-y-auto p-2 space-y-0.5">
          {entries.length === 0 ? (
            <div className="py-10 text-center text-[12.5px] text-ink-ghost">
              {isCommandMode ? "没有匹配的指令" : "没有匹配的笔记或正文内容"}
            </div>
          ) : (
            entries.map((entry, idx) => {
              const isActive = idx === activeIndex;
              const prevEntry = idx > 0 ? entries[idx - 1] : null;
              const showSectionHeader =
                (idx === 0 && entry.kind === "note") ||
                (entry.kind === "command" && prevEntry?.kind !== "command");

              return (
                <div key={entry.id}>
                  {showSectionHeader && (
                    <div className="px-2.5 pt-1.5 pb-1 text-[10px] font-mono tracking-wider text-ink-ghost/80 uppercase">
                      {entry.kind === "note"
                        ? cleanQuery
                          ? "全文检索结果"
                          : "置顶与最近笔记"
                        : "快捷指令"}
                    </div>
                  )}
                  {entry.kind === "note" ? (
                    <button
                      type="button"
                      data-palette-idx={idx}
                      onMouseEnter={() => setActiveIndex(idx)}
                      onClick={() => executeEntry(entry)}
                      className={`w-full flex items-center gap-2.5 px-2.5 py-2 rounded-xl text-left transition-colors cursor-pointer ${
                        isActive
                          ? "bg-bamboo-mist text-ink"
                          : "hover:bg-paper-warm/70 text-ink-soft"
                      }`}
                    >
                      <div className="flex-1 min-w-0">
                        <div className="flex items-center gap-1.5 min-w-0">
                          {entry.note.pinned && (
                            <span className="text-bamboo text-[10px] shrink-0" title="已置顶">
                              📌
                            </span>
                          )}
                          <span
                            className={`text-[13px] font-display font-medium truncate ${
                              isActive || entry.note.id === selectedId ? "text-bamboo" : "text-ink"
                            }`}
                          >
                            {highlightQuery(getDisplayTitle(entry.note, t), cleanQuery)}
                          </span>
                          {entry.ocrMatched && entry.note.privacy !== "masked" && (
                            <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-bamboo-mist/90 text-bamboo text-[9px] shrink-0">
                              {t("search.ocrMatchBadge", { defaultValue: "图中文字" })}
                            </span>
                          )}
                          {entry.note.category && (
                            <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded bg-paper-deep/50 text-[9.5px] text-bamboo/80 shrink-0 max-w-[110px] truncate">
                              {entry.note.category}
                            </span>
                          )}
                          <span className="ml-auto text-[10px] font-mono text-ink-ghost tabular-nums shrink-0">
                            {formatShortDate(entry.note.updatedAt)}
                          </span>
                        </div>
                        <p className="text-[11px] text-ink-faint truncate mt-0.5">
                          {entry.note.privacy === "masked"
                            ? "🔒 私密内容已隐藏"
                            : highlightQuery(
                                displayPreview(entry.snippet ?? entry.note.preview) || "空白笔记",
                                cleanQuery,
                              )}
                        </p>
                      </div>
                      {entry.note.coverImage && shouldShowNoteCover(entry.note) && (
                        <div className="w-8 h-8 rounded-md overflow-hidden shrink-0 bg-paper-warm ring-1 ring-paper-deep/50">
                          <img
                            src={resolveMarkdownImageSrc(
                              entry.note.coverImage,
                              imageBaseDir,
                              convertFileSrc,
                            )}
                            alt=""
                            className="w-full h-full object-cover block"
                          />
                        </div>
                      )}
                    </button>
                  ) : (
                    <button
                      type="button"
                      data-palette-idx={idx}
                      onMouseEnter={() => setActiveIndex(idx)}
                      onClick={() => executeEntry(entry)}
                      className={`w-full flex items-center justify-between gap-3 px-2.5 py-2 rounded-xl text-left transition-colors cursor-pointer ${
                        isActive
                          ? "bg-bamboo-mist text-bamboo"
                          : "hover:bg-paper-warm/70 text-ink-soft"
                      }`}
                    >
                      <div className="flex items-center gap-2.5 min-w-0">
                        {entry.command.swatch ? (
                          <span
                            className="w-4 h-4 rounded-full flex items-center justify-center border shrink-0"
                            style={{
                              backgroundColor: entry.command.swatch.paper,
                              borderColor: entry.command.swatch.border,
                            }}
                          >
                            <span
                              className="w-1.5 h-1.5 rounded-full"
                              style={{ backgroundColor: entry.command.swatch.accent }}
                            />
                          </span>
                        ) : (
                          <span className="w-4 h-4 rounded-md bg-bamboo/12 text-bamboo text-[10px] font-mono flex items-center justify-center shrink-0">
                            &gt;
                          </span>
                        )}
                        <div className="min-w-0">
                          <div className="text-[12.5px] font-body font-medium truncate">
                            {entry.command.label}
                          </div>
                          {entry.command.hint && (
                            <div className="text-[10.5px] text-ink-ghost truncate">
                              {entry.command.hint}
                            </div>
                          )}
                        </div>
                      </div>
                      {entry.command.active && (
                        <span className="text-[10.5px] font-mono text-bamboo shrink-0">当前 ✓</span>
                      )}
                    </button>
                  )}
                </div>
              );
            })
          )}
        </div>

        <div className="flex items-center justify-between px-4 py-2 border-t border-paper-deep/35 bg-paper-warm/45 text-[10px] font-mono text-ink-ghost">
          <div className="flex items-center gap-3">
            <span>↑↓ 选择</span>
            <span>Enter 确认</span>
            <span>&gt; 指令</span>
          </div>
          <span>Esc 关闭</span>
        </div>
      </div>
    </div>,
    document.body,
  );
}
