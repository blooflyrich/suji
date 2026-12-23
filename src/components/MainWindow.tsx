import {
  lazy,
  Suspense,
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import type { MouseEvent, ChangeEvent } from "react";
import { createPortal } from "react-dom";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { emit, listen, type UnlistenFn } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { exportMarkdownNote, importMarkdownNote } from "../features/importExport/api";
import { MarkdownPreviewLazy as MarkdownPreview } from "../features/markdown/MarkdownPreviewLazy";
import { showToast } from "./Toast";
import {
  createScrollSyncMap,
  interpolateScrollOffset,
  measureBlockOffsets,
  measurePreviewBlockOffsets,
  tagPreviewBlocks,
  type ScrollSyncMap,
} from "../features/markdown/scrollSync";
import {
  chooseDataDirectory,
  getConfig,
  migrateDataDir,
  normalizeViewMode,
  saveConfig,
} from "../features/settings/api";
import type { AppConfig, PaperThemeId, ReadingWidth, ViewMode } from "../features/settings/types";
import { applyTheme, getPaperThemeMeta, watchSystemTheme } from "../features/settings/theme";
import { exportFullBackup, formatByteSize } from "../features/backup/api";
import { NoteCardWall } from "./NoteCardWall";
import { TagFilterRibbon } from "./TagFilterRibbon";
import { TagManageModal, type TagManageAction } from "./TagManageModal";
import { NoteTagBar } from "./NoteTagBar";
import {
  collectTagStats,
  filterNotesByTags,
  movePinnedTag,
  normalizeTagList,
  remapActiveTagsAfterDelete,
  remapActiveTagsAfterRename,
  togglePinnedTagList,
} from "../features/tags/tagUtils";
import {
  SelectionFormatBar,
  SlashCommandPopup,
  type SelectionFormatAction,
} from "./EditorAssistOverlays";
import {
  MARKDOWN_SLASH_COMMANDS,
  detectSlashTrigger,
  filterSlashCommands,
  loadSlashUsage,
  measureTextareaCaret,
  recordSlashUsage,
  type MarkdownSlashAction,
  type SlashCommandItem,
  type SlashUsageMap,
} from "../features/editor/slashCommands";
import type { PosterNoteInput } from "../features/poster/posterRenderer";

const TEXT_ENCODER = new TextEncoder();

const MARKDOWN_SELECTION_ACTIONS: readonly SelectionFormatAction[] = [
  { id: "bold", label: "B", title: "粗体", className: "font-bold" },
  { id: "italic", label: "I", title: "斜体", className: "italic" },
  { id: "heading", label: "H", title: "标题", className: "font-bold" },
  { id: "code", label: "<>", title: "行内代码", className: "font-mono text-[10px]" },
  { id: "quote", label: "❝", title: "引用" },
  { id: "inlineMath", label: "∑", title: "行内公式", className: "font-mono text-[11px]" },
];
import { normalizeTileColor } from "../features/settings/tileColor";
import { getUpdateStatus, reportInstallPreparation } from "../features/update/api";
import {
  ABOUT_UPDATE_LABEL_DURATION_MS,
  applyAboutUpdateStatus,
  createAboutUpdateReminderState,
  dismissAboutUpdateReminderText,
  type AboutUpdateReminderState,
} from "../features/update/presentation";
import type {
  UpdateErrorPayload,
  UpdateInstallPrepareRequest,
  UpdateState,
} from "../features/update/types";
import { BackgroundLayer } from "./BackgroundLayer";
import { POPUP_VIEWPORT_MARGIN, useViewportPopupPosition } from "./popupPosition";
import { SlidingButtonGroup } from "./SlidingButtonGroup";
import {
  CategoryBreadcrumbBar,
  CategoryTreeSection,
  NoteListCard,
  PinnedNotesSection,
} from "./CategoryTreeSidebar";
import {
  collapseToFloatingBubble,
  isFloatingBubbleEnabled,
  isFloatingBubbleSupported,
  isNativeBiometricAvailable,
  quickTextToPlainHtml,
  readClipboardImageFiles,
  requestNativeBiometricAuth,
  setNativeSecureScreen,
  takePendingAndroidShortcut,
  takePendingQuickNotes,
  triggerNativeHaptic,
  type AndroidShortcutAction,
} from "../features/platform/floatingBubble";
import { useMobileRubberBand } from "../features/platform/useMobileRubberBand";
import {
  BackToTopButton,
  readScrollViewportMetrics,
  resolveCombinedBackToTopVisible,
} from "./BackToTopButton";
import { RecordingPill } from "./RecordingPill";
import { SujiLogo } from "./SujiLogo";
import {
  createNote,
  createCategory,
  deleteCategory,
  deleteGlobalTag,
  deleteNote,
  getErrorMessage,
  getFileModifiedTime,
  getNote,
  getPinnedTags,
  listCategories,
  listNotes,
  moveNoteCategory,
  purgeNote,
  readExternalFile,
  renameCategory,
  renameGlobalTag,
  saveExternalFile,
  searchNotesV2,
  setNotePrivacy,
  setNoteTags,
  setPinnedTags,
  togglePinNote,
  updateNote,
} from "../features/notes/api";
import { cleanUnusedImages, saveImageFromPath } from "../features/images/api";
import { useImagePaste, insertTextAtCursor } from "../features/images/useImagePaste";
import { useImageBaseDir } from "../features/images/useImageBaseDir";
import type { NoteKind } from "../features/notes/types";
import { RichTextEditor, type RichTextEditorHandle } from "../features/plainNote/RichTextEditor";
import { mediaSnippet } from "../features/plainNote/html";
import {
  createRichHistory,
  pushRichHistory,
  redoRichHistory,
  undoRichHistory,
  type RichHistoryState,
} from "../features/plainNote/history";
import { audioExtensionFromFile, saveAudio, saveAudioFromPath } from "../features/media/audio";
import { useAudioRecorder } from "../features/media/useAudioRecorder";
import {
  bytesToObjectUrl,
  deleteAnnotations,
  extensionFromSource,
  getAttachment,
  loadAnnotations,
  restoreOriginal,
  saveAnnotations,
  saveAttachment,
  saveOriginal,
} from "../features/imageEditor/api";
import {
  annotationKeyCandidates,
  backupKeyForImageRef,
  baseBackupKeyForImageRef,
  basenameForImageRef,
  detectImageMime,
  parseAnnotationDoc,
  type AnnotationDocV1,
} from "../features/imageEditor/annotationDoc";
import type { ImageEditorSaveMeta } from "../features/imageEditor/ImageEditor";
import {
  describeSyncResult,
  getSyncSettings,
  getTrustedDevices,
  logError,
  triggerSync,
  type SyncResult,
} from "../features/sync/api";
import { getRuntimeCapabilities, useRuntimeCapabilities } from "../features/platform/capabilities";
import type {
  ExternalFile,
  Note,
  NoteMetadata,
  NotePrivacy,
  NoteSearchHitV2,
} from "../features/notes/types";
import {
  buildCategoryTree,
  categoryAncestors,
  countNoteChars,
  displayPreview,
  extractAllImageSrcs,
  filterNotes,
  filterNotesByCategory,
  flattenCategoryTree,
  formatShortDate,
  formatTime,
  metadataFromNote,
} from "../features/notes/noteUtils";
import {
  getNoteContextMenuItems,
  type NoteContextMenuAction,
} from "../features/notes/noteContextMenu";
import { openNotepadWindow, takeStartupFile, toggleTileWindow } from "../features/windows/api";
import {
  closeCurrentWindow,
  minimizeCurrentWindow,
  toggleMaximizeCurrentWindow,
  isCurrentWindowMaximized,
  startCurrentWindowDrag,
} from "../features/windows/controls";
import {
  TILE_WINDOW_CLOSED_EVENT,
  TILE_WINDOW_UNPINNED_EVENT,
  syncPinnedTileIds,
} from "../features/windows/tileWindowEvents";

import { AboutPanel, preloadAboutVersion } from "./AboutPanel";
import { SettingsPanel } from "./SettingsPanel";
import type { VaultModalMode } from "./VaultLockModal";
import { MobileNoteActionSheet } from "./MobileNoteActionSheet";
import { NotePrivacyPill } from "./NotePrivacyPill";
import { refreshSystemMonetSeedHex, setCachedMonetSeedHex } from "../features/settings/monet";
import { useMobileSwipeBack } from "../features/platform/useMobileSwipeBack";
import { loadStartupSnapshot, saveStartupSnapshot } from "../features/notes/snapshotCache";

// v3.2.0：非首屏重型弹窗与 Konva 画布按需懒加载，显著压缩冷启动首包 JS 解析耗时
const LazyImageEditor = lazy(() =>
  import("../features/imageEditor/ImageEditor").then((m) => ({ default: m.ImageEditor })),
);
const LazyImageLightbox = lazy(() =>
  import("../features/imageEditor/ImageLightbox").then((m) => ({ default: m.ImageLightbox })),
);
const LazyPosterExportModal = lazy(() =>
  import("./PosterExportModal").then((m) => ({ default: m.PosterExportModal })),
);
const LazyCommandPalette = lazy(() =>
  import("./CommandPalette").then((m) => ({ default: m.CommandPalette })),
);
const LazyTrashPanel = lazy(() => import("./TrashPanel").then((m) => ({ default: m.TrashPanel })));
const LazyCategoryBrowser = lazy(() =>
  import("./CategoryBrowser").then((m) => ({ default: m.CategoryBrowser })),
);
const LazyQuickTagModal = lazy(() =>
  import("./QuickTagModal").then((m) => ({ default: m.QuickTagModal })),
);
const LazyVaultLockModal = lazy(() =>
  import("./VaultLockModal").then((m) => ({ default: m.VaultLockModal })),
);
const LazyNoteHistoryDrawer = lazy(() =>
  import("./NoteHistoryDrawer").then((m) => ({ default: m.NoteHistoryDrawer })),
);

type SaveState = "idle" | "dirty" | "saving" | "saved" | "error";
type SidePanelMode = "about" | "settings";

const EMPTY_TAGS: string[] = [];

function isSameNoteMetadata(a: NoteMetadata, b: NoteMetadata): boolean {
  if (a === b) return true;
  if (
    a.id !== b.id ||
    a.title !== b.title ||
    a.preview !== b.preview ||
    a.updatedAt !== b.updatedAt ||
    a.wordCount !== b.wordCount ||
    Boolean(a.pinned) !== Boolean(b.pinned) ||
    (a.category ?? "") !== (b.category ?? "") ||
    (a.privacy ?? "") !== (b.privacy ?? "") ||
    (a.coverImage ?? "") !== (b.coverImage ?? "") ||
    (a.coverIsLeading ?? null) !== (b.coverIsLeading ?? null) ||
    Boolean(a.hasAudio) !== Boolean(b.hasAudio) ||
    (a.kind ?? "markdown") !== (b.kind ?? "markdown")
  ) {
    return false;
  }
  const aTags = a.tags ?? EMPTY_TAGS;
  const bTags = b.tags ?? EMPTY_TAGS;
  if (aTags.length !== bTags.length) return false;
  for (let i = 0; i < aTags.length; i += 1) {
    if (aTags[i] !== bTags[i]) return false;
  }
  return true;
}

interface NoteMenuState {
  x: number;
  y: number;
  noteId: string;
}

interface CategoryMenuState {
  x: number;
  y: number;
  category: string;
}

type FormatAction =
  | "todo"
  | "bold"
  | "italic"
  | "heading"
  | "hr"
  | "ul"
  | "ol"
  | "code"
  | "quote"
  | "inlineMath"
  | "blockMath";

function applyFormat(
  textarea: HTMLTextAreaElement,
  action: FormatAction,
  translate: TFunction,
  setContent: (v: string) => void,
  markDirty: () => void,
) {
  const { selectionStart: start, selectionEnd: end, value } = textarea;
  const selected = value.slice(start, end);
  const before = value.slice(0, start);
  const after = value.slice(end);

  const lineStart = before.lastIndexOf("\n") + 1;
  const currentLine = before.slice(lineStart);

  let result: string;
  let cursorStart: number;
  let cursorEnd: number;

  switch (action) {
    case "todo": {
      if (selected.includes("\n")) {
        const lines = selected
          .split("\n")
          .map((l) => `- [ ] ${l}`)
          .join("\n");
        result = before + lines + after;
        cursorStart = start;
        cursorEnd = start + lines.length;
      } else {
        const needsNewline = currentLine.trim().length > 0 && !selected;
        const prefix = needsNewline ? "\n- [ ] " : "- [ ] ";
        const item = `${prefix}${selected}`;
        result = before + item + after;
        cursorStart = start + prefix.length;
        cursorEnd = cursorStart + selected.length;
      }
      break;
    }
    case "bold": {
      const fallback = translate("main.formatSample.boldText", { defaultValue: "粗体文本" });
      const wrapped = `**${selected || fallback}**`;
      result = before + wrapped + after;
      cursorStart = start + 2;
      cursorEnd = cursorStart + (selected || fallback).length;
      break;
    }
    case "italic": {
      const fallback = translate("main.formatSample.italicText", { defaultValue: "斜体文本" });
      const wrapped = `*${selected || fallback}*`;
      result = before + wrapped + after;
      cursorStart = start + 1;
      cursorEnd = cursorStart + (selected || fallback).length;
      break;
    }
    case "heading": {
      const prefix = currentLine.match(/^(#{1,5})\s/);
      if (prefix) {
        const newLevel = prefix[1].length < 5 ? "#".repeat(prefix[1].length + 1) : "#";
        const beforeLine = value.slice(0, lineStart);
        const afterPrefix = value.slice(lineStart + prefix[0].length);
        result = beforeLine + newLevel + " " + afterPrefix;
        const offset = newLevel.length + 1 - prefix[0].length;
        cursorStart = start + offset;
        cursorEnd = end + offset;
      } else if (currentLine.length > 0 && start === end) {
        result = value.slice(0, lineStart) + "## " + value.slice(lineStart);
        cursorStart = start + 3;
        cursorEnd = cursorStart;
      } else if (selected) {
        result = before + `## ${selected}` + after;
        cursorStart = start + 3;
        cursorEnd = cursorStart + selected.length;
      } else {
        result =
          before +
          `## ${translate("main.formatSample.headingText", { defaultValue: "标题" })}` +
          after;
        cursorStart = start + 3;
        cursorEnd = cursorStart + 2;
      }
      break;
    }
    case "hr": {
      const newlineBefore = before.endsWith("\n") || before === "" ? "" : "\n";
      const newlineAfter = after.startsWith("\n") || after === "" ? "" : "\n";
      result = before + `${newlineBefore}---${newlineAfter}` + after;
      cursorStart = cursorEnd = before.length + newlineBefore.length + 3;
      break;
    }
    case "ul": {
      if (selected.includes("\n")) {
        const lines = selected
          .split("\n")
          .map((l) => `- ${l}`)
          .join("\n");
        result = before + lines + after;
        cursorStart = start;
        cursorEnd = start + lines.length;
      } else {
        const fallback = translate("main.formatSample.listItem", { defaultValue: "列表项" });
        const item = `- ${selected || fallback}`;
        result = before + item + after;
        cursorStart = start + 2;
        cursorEnd = cursorStart + (selected || fallback).length;
      }
      break;
    }
    case "ol": {
      if (selected.includes("\n")) {
        const lines = selected
          .split("\n")
          .map((l, i) => `${i + 1}. ${l}`)
          .join("\n");
        result = before + lines + after;
        cursorStart = start;
        cursorEnd = start + lines.length;
      } else {
        const fallback = translate("main.formatSample.listItem", { defaultValue: "列表项" });
        const item = `1. ${selected || fallback}`;
        result = before + item + after;
        cursorStart = start + 3;
        cursorEnd = cursorStart + (selected || fallback).length;
      }
      break;
    }
    case "code": {
      if (selected.includes("\n")) {
        const wrapped = "```\n" + selected + "\n```";
        result = before + wrapped + after;
        cursorStart = start + 4;
        cursorEnd = cursorStart + selected.length;
      } else {
        const fallback = translate("main.formatSample.codeText", { defaultValue: "代码" });
        const wrapped = `\`${selected || fallback}\``;
        result = before + wrapped + after;
        cursorStart = start + 1;
        cursorEnd = cursorStart + (selected || fallback).length;
      }
      break;
    }
    case "quote": {
      if (selected.includes("\n")) {
        const lines = selected
          .split("\n")
          .map((l) => `> ${l}`)
          .join("\n");
        result = before + lines + after;
        cursorStart = start;
        cursorEnd = start + lines.length;
      } else {
        const fallback = translate("main.formatSample.quoteText", { defaultValue: "引用文本" });
        const item = `> ${selected || fallback}`;
        result = before + item + after;
        cursorStart = start + 2;
        cursorEnd = cursorStart + (selected || fallback).length;
      }
      break;
    }
    case "inlineMath": {
      const wrapped = `$${selected || "E=mc^2"}$`;
      result = before + wrapped + after;
      cursorStart = start + 1;
      cursorEnd = cursorStart + (selected || "E=mc^2").length;
      break;
    }
    case "blockMath": {
      const wrapped = `\n$$\n${selected || "x^2 + y^2 = r^2"}\n$$\n`;
      result = before + wrapped + after;
      cursorStart = start + 4;
      cursorEnd = cursorStart + (selected || "x^2 + y^2 = r^2").length;
      break;
    }
  }

  // Selecting the whole value scrolls the textarea to the top; capture the
  // scroll offset so we can restore the viewport after replacing the content.
  const previousScrollTop = textarea.scrollTop;
  textarea.focus();
  textarea.setSelectionRange(0, value.length);
  document.execCommand("insertText", false, result);
  setContent(result);
  markDirty();
  requestAnimationFrame(() => {
    textarea.setSelectionRange(cursorStart, cursorEnd);
    textarea.scrollTop = previousScrollTop;
  });
}

function runEditorCommand(textarea: HTMLTextAreaElement | null, command: "undo" | "redo"): boolean {
  if (!textarea || textarea.disabled) return false;
  textarea.focus();
  return document.execCommand(command);
}

export function pinTileButtonTitle(isPinned: boolean): string {
  return isPinned ? "取消钉屏" : "钉到屏幕";
}

function isNoteBodyEmpty(raw: string, kind: NoteKind): boolean {
  const trimmed = raw.replace(/[\u200B\uFEFF\u00A0]/g, "").trim();
  if (!trimmed) return true;
  if (kind === "plain") {
    if (/<(?:img|audio|video|iframe|hr)\b/i.test(trimmed)) return false;
    const plainText = trimmed
      .replace(/<[^>]+>/g, "")
      .replace(/&nbsp;|&#160;/gi, " ")
      .replace(/[\u200B\uFEFF\u00A0]/g, "")
      .trim();
    return plainText.length === 0;
  }
  return false;
}

/**
 * v1.3.4：冷启动首帧就绪后撤除 Android 原生启动挡板，避免黑白爆闪。桌面端无桥则空操作。
 */
function releaseFrameGuard(): void {
  const bridge = (window as Window & { FloralFrameGuard?: { release?: () => void } })
    .FloralFrameGuard;
  if (!bridge?.release) return;
  try {
    bridge.release();
  } catch {
    // 静默降级：Kotlin 侧另有 2500ms 兜底。
  }
}

interface LoadEpoch {
  // 开始一次新的异步加载，返回本次 epoch token；之后用 isCurrent 校验是否仍然有效
  bump: () => number;
  // 只读取当前 epoch 而不自增：用于"记录事件到达瞬间的代次，期间若发生切换则过期"
  peek: () => number;
  // 异步完成后调用：仅当期间未发生新的 bump（用户未切换/重载）时为 true
  isCurrent: (token: number) => boolean;
}

// 统一封装"加载竞态守卫"：每次切换/加载笔记自增 epoch，异步结果回来后用
// isCurrent 判断是否过期。集中此处后，新增异步加载路径只需 bump/isCurrent 两步，
// 避免裸 ref 在多处内联导致的"忘记连线 → stale 结果覆盖新选中"竞态回归
function useLoadEpoch(): LoadEpoch {
  const ref = useRef(0);
  return useMemo<LoadEpoch>(
    () => ({
      bump: () => (ref.current += 1),
      peek: () => ref.current,
      isCurrent: (token: number) => ref.current === token,
    }),
    [],
  );
}

interface MainWindowProps {
  initialSettingsOpen?: boolean;
  initialConfig?: AppConfig;
}

export function MainWindow({
  initialSettingsOpen = false,
  initialConfig = undefined,
}: MainWindowProps = {}) {
  const { t } = useTranslation();
  const capabilities = useRuntimeCapabilities();
  const startupSnapshot = useMemo(() => loadStartupSnapshot(), []);
  const [notes, setNotes] = useState<NoteMetadata[]>(() => startupSnapshot?.notes ?? []);
  const [externalFiles, setExternalFiles] = useState<ExternalFile[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");
  /** v2.2.0：移动端底部玻璃胶囊内联搜索输入框引用。 */
  const mobileSearchInputRef = useRef<HTMLInputElement>(null);
  /** v1.5.3 / v5.0：Rust 全文与 OCR 检索结果（匹配标题/分类/印签/正文/OCR 并带命中来源）。 */
  const [fullTextHits, setFullTextHits] = useState<NoteSearchHitV2[] | null>(null);
  const [ocrSearchTick, setOcrSearchTick] = useState(0);
  const searchQueryLiveRef = useRef("");
  searchQueryLiveRef.current = searchQuery;
  const searchSeqRef = useRef(0);
  /** v1.5.4：移动端预览页 1:1 跟手滑动返回所需的 DOM 引用（零文字浮层、纯 GPU 动画）。 */
  const mobileRootRef = useRef<HTMLDivElement>(null);
  const sidebarRef = useRef<HTMLDivElement>(null);
  const sidebarInnerRef = useRef<HTMLDivElement>(null);
  const lastRefreshAtRef = useRef<number>(0);
  const mdSelectionRafRef = useRef<number>(0);
  const configEmitTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const hasOpenPopupMenuRef = useRef(false);
  const editorPaneRef = useRef<HTMLDivElement>(null);
  /** v2.3.0：移动端全屏子页（设置 / 关于 / 回收站 / 分类浏览）左滑返回手势引用与冷启动入场阶段。 */
  const aboutSwipeRef = useRef<HTMLDivElement>(null);
  const settingsSwipeRef = useRef<HTMLDivElement>(null);
  const subpageOverlayRef = useRef<HTMLDivElement>(null);
  const [coldLaunchPhase, setColdLaunchPhase] = useState<"boot" | "ready">("boot");
  const [viewMode, setViewMode] = useState<ViewMode>(
    normalizeViewMode(initialConfig?.defaultViewMode ?? "split"),
  );
  const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
  /** 手机端使用「列表页 ↔ 笔记页」单页导航，避免桌面两栏被挤到 100px 宽。 */
  const [mobilePane, setMobilePane] = useState<"list" | "editor">("list");
  const isMobile = capabilities.mobile;
  const [content, setContent] = useState("");
  /** 图片编辑会话：src 为正文中的原始引用，dataUrl 为加载后的底图（Blob URL 或 data URL）。
   * originalBytes 改为按需拉取（保存/恢复原图时再查 originals/），打开画布仅读 1 次 raw binary。 */
  const [imageEditSession, setImageEditSession] = useState<{
    src: string;
    dataUrl: string;
    isObjectUrl?: boolean;
    hasOriginal: boolean;
    currentBytes?: Uint8Array;
    originalBytes?: Uint8Array;
    hadOriginalBackup?: boolean;
    loadedFromOriginal?: boolean;
    canvasBaseKey?: string | null;
    initialDoc?: AnnotationDocV1 | null;
    restoreRevision?: number;
  } | null>(null);
  useEffect(() => {
    if (!imageEditSession?.isObjectUrl) return;
    const url = imageEditSession.dataUrl;
    return () => {
      URL.revokeObjectURL(url);
    };
  }, [imageEditSession]);
  /** v1.6.0：图片灯箱预览会话，先高清缩放查看，再按需一键进入编辑标注。 */
  const [lightboxSession, setLightboxSession] = useState<{
    images: string[];
    index: number;
  } | null>(null);
  /** v1.6.0：移动端列表当前左滑展开的笔记 ID。 */
  const [swipedNoteId, setSwipedNoteId] = useState<string | null>(null);
  /** v1.6.0：移动端底部「移分类」抽屉的目标笔记 ID。 */
  const [mobileMoveCategoryNoteId, setMobileMoveCategoryNoteId] = useState<string | null>(null);
  /** v2.2.0：移动端精简编辑页顶栏右上角 `···` 更多菜单。 */
  const [mobileEditorMoreOpen, setMobileEditorMoreOpen] = useState(false);
  const mobileEditorMoreRef = useRef<HTMLDivElement>(null);
  const mobileSyncPopoverRef = useRef<HTMLDivElement>(null);
  /** v1.6.0：移动端底部悬浮新建胶囊的向上展开菜单。 */
  const [mobileFabMenuOpen, setMobileFabMenuOpen] = useState(false);
  /** v1.6.0：移动端预览页底部悬浮工具胶囊（向下滚动时平滑隐退，向上滚动时浮现）。 */
  const [mobilePreviewCapsuleHidden, setMobilePreviewCapsuleHidden] = useState(false);
  const lastPreviewScrollTopRef = useRef(0);
  const mobileFabMenuRef = useRef<HTMLDivElement>(null);
  /** v1.7.0：PC 端 Ctrl+K 全局全文快搜与命令面板。 */
  const [commandPaletteOpen, setCommandPaletteOpen] = useState(false);
  /** v3.1.0：私密防窥与暗匣状态。落锁时主列表/搜索/分类彻底隔离 privacy === "vault" 笔记。 */
  const [vaultOpen, setVaultOpen] = useState(false);
  const [vaultModal, setVaultModal] = useState<{
    mode: VaultModalMode;
    contextHint?: string | null;
  } | null>(null);
  const [mobileActionSheetNoteId, setMobileActionSheetNoteId] = useState<string | null>(null);
  const [monetRevision, setMonetRevision] = useState(0);
  const [logoRipple, setLogoRipple] = useState(false);
  const vaultOpenRef = useRef(vaultOpen);
  vaultOpenRef.current = vaultOpen;
  const pendingVaultActionRef = useRef<(() => void) | null>(null);
  const logoLongPressTimerRef = useRef<number | null>(null);
  const logoRippleTimerRef = useRef<number | null>(null);
  const deepPullWrapRef = useRef<HTMLDivElement>(null);
  const deepPullTextRef = useRef<HTMLSpanElement>(null);
  const deepPullIconRef = useRef<HTMLSpanElement>(null);
  const handleToggleVaultRef = useRef<() => void>(() => undefined);
  /** v1.8.0：列表视图 ↔ 双列图文卡片墙视图切换。 */
  const [listLayout, setListLayout] = useState<"list" | "wall">(() => {
    try {
      return localStorage.getItem("floral-list-layout") === "wall" ? "wall" : "list";
    } catch {
      return "list";
    }
  });
  /** v1.8.0：锤子风格「花笺长图」海报预览与导出弹窗。 */
  const [posterNote, setPosterNote] = useState<PosterNoteInput | null>(null);
  /** v5.0：本地历史快照对比与一键回滚抽屉会话。 */
  const [historyDrawerSession, setHistoryDrawerSession] = useState<{
    noteId: string;
    initialSnapshotId?: string | null;
  } | null>(null);
  /** v1.8.0：Markdown 编辑器选中文字浮动格式条与 `/` 斜杠命令菜单。 */
  const [mdSelectionBarRect, setMdSelectionBarRect] = useState<{
    left: number;
    top: number;
    bottom: number;
  } | null>(null);
  const [mdSlashMenu, setMdSlashMenu] = useState<{
    start: number;
    end: number;
    query: string;
    anchor: { left: number; top: number; height: number };
  } | null>(null);
  const [mdSlashIndex, setMdSlashIndex] = useState(0);
  const [mdSlashUsage, setMdSlashUsage] = useState<SlashUsageMap>(() => loadSlashUsage("markdown"));
  const mdSlashItems = useMemo(
    () =>
      mdSlashMenu
        ? filterSlashCommands(MARKDOWN_SLASH_COMMANDS, mdSlashMenu.query, mdSlashUsage)
        : [],
    [mdSlashMenu, mdSlashUsage],
  );
  /** v1.7.0：顶栏静默同步呼吸微灯状态与浮窗。 */
  const [syncPopoverOpen, setSyncPopoverOpen] = useState(false);
  const syncPopoverRef = useRef<HTMLDivElement>(null);
  const [syncStatus, setSyncStatus] = useState<{
    enabled: boolean;
    syncing: boolean;
    trustedCount: number;
    lastResult: SyncResult | null;
    lastAt: number | null;
  }>({
    enabled: true,
    syncing: false,
    trustedCount: 0,
    lastResult: null,
    lastAt: null,
  });
  const [title, setTitle] = useState("");
  /** v1.2.8：当前笔记类型。plain 走富文本编辑器，图片内联显示。 */
  const [noteKind, setNoteKind] = useState<NoteKind>("markdown");
  /** 新建笔记时选择类型的下拉菜单。 */
  const [newNoteMenuOpen, setNewNoteMenuOpen] = useState(false);
  const [saveState, setSaveState] = useState<SaveState>("idle");
  const [isLoading, setIsLoading] = useState(true);
  const [noteMenu, setNoteMenu] = useState<NoteMenuState | null>(null);
  const [noteMenuClosing, setNoteMenuClosing] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(initialSettingsOpen);
  const [aboutOpen, setAboutOpen] = useState(false);
  const [mountedSidePanel, setMountedSidePanel] = useState<SidePanelMode | null>(
    initialSettingsOpen && initialConfig ? "settings" : null,
  );
  const [sidePanelContentVisible, setSidePanelContentVisible] = useState(
    Boolean(initialSettingsOpen && initialConfig),
  );
  // v3.2.1：错峰分级离屏预热（先轻量关于页 100ms → 再设置页 300ms），
  // 且不再使用 visibility:hidden 销毁 GPU 图层，令首次点开关于/设置页 0ms 满帧滑入。
  const [aboutPrewarmed, setAboutPrewarmed] = useState(false);
  const [settingsPrewarmed, setSettingsPrewarmed] = useState(false);
  const [mobileOverlayCovered, setMobileOverlayCovered] = useState(false);
  const freshDraftNoteIdRef = useRef<string | null>(null);
  const mobileEditorBarRef = useRef<HTMLDivElement>(null);
  const mobileHomeBarRef = useRef<HTMLDivElement>(null);
  const [aboutUpdateReminder, setAboutUpdateReminder] = useState<AboutUpdateReminderState>(() =>
    createAboutUpdateReminderState(null),
  );
  const [settingsConfig, setSettingsConfig] = useState<AppConfig | null>(initialConfig ?? null);
  const settingsConfigRef = useRef<AppConfig | null>(settingsConfig);
  settingsConfigRef.current = settingsConfig;
  const lastSavedDefaultViewModeRef = useRef<ViewMode>(
    normalizeViewMode(initialConfig?.defaultViewMode ?? "split"),
  );
  /** v1.8.1：移动端双指捏合实时缩放正文字号时的轻量数值徽标。 */
  const [pinchZoomBadge, setPinchZoomBadge] = useState<number | null>(null);
  const pinchBadgeTimerRef = useRef<number | null>(null);
  const [savedDataDir, setSavedDataDir] = useState<string | null>(initialConfig?.dataDir ?? null);
  const [noteTransitionKey, setNoteTransitionKey] = useState(0);
  const noteSwitchEpochRef = useRef(0);
  /** 正文首帧就绪后撤除原生启动挡板；epoch 防止快速连切时旧回调误触发。 */
  const handleContentReady = useCallback(() => {
    const epoch = noteSwitchEpochRef.current;
    requestAnimationFrame(() => {
      requestAnimationFrame(() => {
        if (noteSwitchEpochRef.current === epoch) {
          releaseFrameGuard();
        }
      });
    });
  }, []);
  const [deleteConfirm, setDeleteConfirm] = useState(false);
  const [deleteExiting, setDeleteExiting] = useState(false);
  const [pinnedTileIds, setPinnedTileIds] = useState<Set<string>>(new Set());
  const [categories, setCategories] = useState<string[]>(() => startupSnapshot?.categories ?? []);
  // v3.2.1：用冷启快照同步初始化目录折叠态（移动端默认收起全部各级分类），
  // 彻底根治列表模式下冷启第 0 帧先展开整棵分类树、200ms 后瞬间收起产生的闪烁残影。
  const [collapsedCategories, setCollapsedCategories] = useState<Set<string>>(() => {
    if (!startupSnapshot || startupSnapshot.notes.length === 0) return new Set();
    const initialTree = buildCategoryTree(startupSnapshot.notes, startupSnapshot.categories);
    const initialCollapsed = new Set<string>();
    for (const node of flattenCategoryTree(initialTree)) {
      if (capabilities.mobile || node.children.length === 0) {
        initialCollapsed.add(node.path);
      }
    }
    return initialCollapsed;
  });
  const [activeCategory, setActiveCategory] = useState<string>("");
  const [activeTags, setActiveTags] = useState<string[]>([]);
  const [tagMultiSelect, setTagMultiSelect] = useState(false);
  const [pinnedTags, setPinnedTagsState] = useState<string[]>([]);
  const [tagManageAction, setTagManageAction] = useState<TagManageAction | null>(null);
  const [quickTagNoteId, setQuickTagNoteId] = useState<string | null>(null);
  /** v1.3.0 / v2.3.1：分类浏览 / 回收站覆盖层，采用与设置/关于完全一致的状态驱动 GPU 进退场，确保左滑返回手感统一。 */
  const [categoryBrowserOpen, setCategoryBrowserOpen] = useState(false);
  const [trashOpen, setTrashOpen] = useState(false);
  const [mountedSubpage, setMountedSubpage] = useState<"trash" | "categories" | null>(null);
  const [subpageContentVisible, setSubpageContentVisible] = useState(false);
  const mountedSubpageRef = useRef<"trash" | "categories" | null>(mountedSubpage);
  mountedSubpageRef.current = mountedSubpage;
  const [showCategoryInput, setShowCategoryInput] = useState(false);
  const [categoryInputValue, setCategoryInputValue] = useState("");
  const [creatingSubcategoryParent, setCreatingSubcategoryParent] = useState<string | null>(null);
  const [subcategoryInputValue, setSubcategoryInputValue] = useState("");
  const [noteMenuMode, setNoteMenuMode] = useState<"main" | "move">("main");
  const [renamingCategory, setRenamingCategory] = useState<string | null>(null);
  const [renameCategoryValue, setRenameCategoryValue] = useState("");
  const [dragOverCategory, setDragOverCategory] = useState<string | null>(null);
  const [settingsOverlay, setSettingsOverlay] = useState(() =>
    typeof window !== "undefined" ? window.innerWidth < 1080 : true,
  );
  const [sidebarWidth, setSidebarWidth] = useState(280);
  const [isResizingSidebar, setIsResizingSidebar] = useState(false);
  const [splitRatio, setSplitRatio] = useState(0.5);
  const [isResizingSplit, setIsResizingSplit] = useState(false);
  const splitContainerRef = useRef<HTMLDivElement>(null);
  const [categoryMenu, setCategoryMenu] = useState<CategoryMenuState | null>(null);
  const [categoryMenuClosing, setCategoryMenuClosing] = useState(false);
  const [categoryMenuConfirmDelete, setCategoryMenuConfirmDelete] = useState(false);
  const [categoryMenuHoverSuppressed, setCategoryMenuHoverSuppressed] = useState(false);
  const { popupRef: noteMenuRef, popupPosition: noteMenuPosition } = useViewportPopupPosition(
    noteMenu,
    `${noteMenuMode}:${categories.length}`,
  );
  const { popupRef: categoryMenuRef, popupPosition: categoryMenuPosition } =
    useViewportPopupPosition(categoryMenu, categoryMenuConfirmDelete);
  const newNoteMenuRef = useRef<HTMLDivElement>(null);
  const contentRef = useRef<HTMLTextAreaElement>(null);
  const markdownHistoryRef = useRef<RichHistoryState>(createRichHistory(""));
  const windowLabelRef = useRef("main");
  const previewScrollRef = useRef<HTMLDivElement>(null);
  const plainScrollRef = useRef<HTMLDivElement>(null);
  const [showBackToTop, setShowBackToTop] = useState(false);
  const backToTopRafRef = useRef<number>(0);
  const scrollSyncSuppressUntilRef = useRef<number>(0);
  const scrollMaps = useRef<{
    editorToPreview: ScrollSyncMap;
    previewToEditor: ScrollSyncMap;
  } | null>(null);
  const scrollSource = useRef<"editor" | "preview" | null>(null);
  const scrollSyncRafRef = useRef<number>(0);
  const scrollReleaseRafRef = useRef<number>(0);
  const measureDebounceRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const measureRafRef = useRef<number>(0);
  const measureControllerRef = useRef<AbortController | null>(null);
  const prevSelectedIdRef = useRef(selectedId);
  const externalFileMtimeRef = useRef<number>(0);
  const lastExternalSaveRef = useRef<number>(0);
  const imageBaseDir = useImageBaseDir();
  const saveStateRef = useRef(saveState);
  const isMacOS = useMemo(() => {
    return (
      typeof navigator !== "undefined" &&
      (/Mac|iPhone|iPad/.test(navigator.platform) || navigator.userAgent.includes("Mac"))
    );
  }, []);
  saveStateRef.current = saveState;
  const selectedIdRef = useRef(selectedId);
  selectedIdRef.current = selectedId;
  const contentValueRef = useRef(content);
  contentValueRef.current = content;
  const titleValueRef = useRef(title);
  titleValueRef.current = title;
  const noteKindRef = useRef<NoteKind>(noteKind);
  noteKindRef.current = noteKind;
  const notesRef = useRef(notes);
  notesRef.current = notes;
  const externalFilesRef = useRef(externalFiles);
  externalFilesRef.current = externalFiles;
  // 每次"应用/切换当前笔记"都会自增；异步加载完成后若 epoch 已变化，说明用户
  // 已切换到别处，该次结果直接丢弃，避免旧的加载结果覆盖新选中的笔记
  const loadEpoch = useLoadEpoch();
  // 串行化所有保存请求，避免自动保存与切换触发的保存并发写同一篇笔记
  const saveQueueRef = useRef<Promise<unknown>>(Promise.resolve());
  const lastLocalSaveRef = useRef<{ id: string; updatedAt: string } | null>(null);

  const selectedNote = useMemo(
    () => notes.find((note) => note.id === selectedId) ?? null,
    [notes, selectedId],
  );
  const selectedNoteRef = useRef(selectedNote);
  selectedNoteRef.current = selectedNote;

  const selectedExternalFile = useMemo(
    () => externalFiles.find((f) => f.id === selectedId) ?? null,
    [externalFiles, selectedId],
  );
  const updateStatusHydratedRef = useRef(false);

  const isExternal = selectedExternalFile !== null;
  const isExternalRef = useRef(isExternal);
  isExternalRef.current = isExternal;

  const noteMenuTarget = useMemo(
    () => notes.find((note) => note.id === noteMenu?.noteId) ?? null,
    [noteMenu?.noteId, notes],
  );
  const mobileMoveCategoryNote = useMemo(
    () => notes.find((note) => note.id === mobileMoveCategoryNoteId) ?? null,
    [mobileMoveCategoryNoteId, notes],
  );
  const noteContextMenuItems = useMemo(
    () =>
      getNoteContextMenuItems(t, Boolean(noteMenuTarget?.pinned), noteMenuTarget?.privacy ?? ""),
    [t, noteMenuTarget?.pinned, noteMenuTarget?.privacy],
  );
  const saveStateLabel = useMemo<Record<SaveState, string>>(
    () => ({
      idle: t("main.statusBar.saveState.idle", { defaultValue: "未选择" }),
      dirty: t("main.statusBar.saveState.dirty", { defaultValue: "未保存" }),
      saving: t("main.statusBar.saveState.saving", { defaultValue: "保存中" }),
      saved: t("main.statusBar.saveState.saved", { defaultValue: "已保存" }),
      error: t("main.statusBar.saveState.error", { defaultValue: "保存失败" }),
    }),
    [t],
  );
  const toolbarButtons = useMemo<
    { label: string; title: string; style: string; action: FormatAction }[]
  >(
    () => [
      {
        label: "B",
        title: t("main.toolbar.bold", { defaultValue: "粗体" }),
        style: "font-bold",
        action: "bold",
      },
      {
        label: "I",
        title: t("main.toolbar.italic", { defaultValue: "斜体" }),
        style: "italic",
        action: "italic",
      },
      {
        label: "H",
        title: t("main.toolbar.heading", { defaultValue: "标题" }),
        style: "font-bold",
        action: "heading",
      },
      {
        label: "—",
        title: t("main.toolbar.hr", { defaultValue: "分割线" }),
        style: "",
        action: "hr",
      },
      {
        label: "•",
        title: t("main.toolbar.ul", { defaultValue: "无序列表" }),
        style: "",
        action: "ul",
      },
      {
        label: "1.",
        title: t("main.toolbar.ol", { defaultValue: "有序列表" }),
        style: "font-mono text-[9px]",
        action: "ol",
      },
      {
        label: "<>",
        title: t("main.toolbar.code", { defaultValue: "代码" }),
        style: "font-mono text-[9px]",
        action: "code",
      },
      {
        label: "❝",
        title: t("main.toolbar.quote", { defaultValue: "引用" }),
        style: "",
        action: "quote",
      },
      {
        label: "∑",
        title: t("main.toolbar.inlineMath", { defaultValue: "行内公式" }),
        style: "font-mono text-[11px]",
        action: "inlineMath",
      },
      {
        label: "∫",
        title: t("main.toolbar.blockMath", { defaultValue: "块级公式" }),
        style: "font-mono text-[11px]",
        action: "blockMath",
      },
    ],
    [t],
  );
  const viewModeOptions = useMemo(
    () => [
      {
        value: "edit" as ViewMode,
        label: t("settings.defaultView.edit", { defaultValue: "编辑" }),
      },
      {
        value: "split" as ViewMode,
        label: t("settings.defaultView.split", { defaultValue: "分栏" }),
      },
      {
        value: "preview" as ViewMode,
        label: t("settings.defaultView.preview", { defaultValue: "预览" }),
      },
    ],
    [t],
  );
  /**
   * 手机没有「分栏」：默认视图为分栏时降级为预览（打开笔记就能直接看到图片），
   * 用户仍可通过工具栏切到编辑。桌面端保持原样。
   */
  const renderMode: ViewMode = isMobile ? (viewMode === "edit" ? "edit" : "preview") : viewMode;
  const syncUpdateStatus = useCallback((nextStatus: UpdateState) => {
    const shouldHydrate = !updateStatusHydratedRef.current;
    if (shouldHydrate) {
      updateStatusHydratedRef.current = true;
    }

    setAboutUpdateReminder((current) =>
      shouldHydrate
        ? createAboutUpdateReminderState(nextStatus)
        : applyAboutUpdateStatus(current, nextStatus),
    );
  }, []);
  const visibleSidePanel: SidePanelMode | null = aboutOpen
    ? "about"
    : settingsOpen && settingsConfig
      ? "settings"
      : null;
  const sidePanelExpanded = visibleSidePanel !== null;
  const openAboutPanel = useCallback(() => {
    setSettingsOpen(false);
    setAboutOpen(true);
    setAboutUpdateReminder((current) => dismissAboutUpdateReminderText(current));
  }, []);

  useEffect(() => {
    let cancelled = false;
    let unlisten: (() => void) | undefined;
    void listen("ocr-status-changed", () => {
      if (!cancelled && searchQueryLiveRef.current.trim()) {
        setOcrSearchTick((t) => t + 1);
      }
    }).then((fn) => {
      if (cancelled) fn();
      else unlisten = fn;
    });
    return () => {
      cancelled = true;
      unlisten?.();
    };
  }, []);

  useEffect(() => {
    const trimmed = searchQuery.trim();
    const seq = ++searchSeqRef.current;
    if (!trimmed) {
      setFullTextHits(null);
      return;
    }
    const timer = window.setTimeout(() => {
      void searchNotesV2({
        query: trimmed,
        scope: vaultOpen ? "vault_only" : "public",
      })
        .then((hits) => {
          if (searchSeqRef.current === seq) {
            setFullTextHits(hits);
          }
        })
        .catch(() => {
          if (searchSeqRef.current === seq) {
            setFullTextHits(null);
          }
        });
    }, 90);
    return () => window.clearTimeout(timer);
  }, [searchQuery, notes, vaultOpen, ocrSearchTick]);

  const { searchSnippets, searchOcrMatchIds } = useMemo(() => {
    const snippets = new Map<string, string>();
    const ocrIds = new Set<string>();
    const maskedIds = new Set(notes.filter((n) => n.privacy === "masked").map((n) => n.id));
    if (fullTextHits) {
      for (const hit of fullTextHits) {
        if (maskedIds.has(hit.id)) continue;
        if (hit.snippet) snippets.set(hit.id, hit.snippet);
        if (hit.matchedSources.includes("ocr")) ocrIds.add(hit.id);
      }
    }
    return { searchSnippets: snippets, searchOcrMatchIds: ocrIds };
  }, [fullTextHits, notes]);

  const vaultCount = useMemo(
    () => notes.filter((note) => note.privacy === "vault").length,
    [notes],
  );

  const scopedNotes = useMemo(
    () =>
      vaultOpen
        ? notes.filter((note) => note.privacy === "vault")
        : notes.filter((note) => note.privacy !== "vault"),
    [notes, vaultOpen],
  );

  const allTagStats = useMemo(() => collectTagStats(scopedNotes), [scopedNotes]);

  const deferredSearchQuery = useDeferredValue(searchQuery);

  const notesBeforeTagFilter = useMemo(() => {
    const trimmed = deferredSearchQuery.trim();
    if (!trimmed) {
      return filterNotesByCategory(scopedNotes, activeCategory);
    }
    if (fullTextHits !== null) {
      const byId = new Map(scopedNotes.map((n) => [n.id, n]));
      const seen = new Set<string>();
      const matched: NoteMetadata[] = [];
      for (const hit of fullTextHits) {
        const note = byId.get(hit.id);
        if (note && !seen.has(note.id)) {
          seen.add(note.id);
          matched.push(note);
        }
      }
      // 补齐本地刚修改尚未落盘的标题/预览瞬时匹配（防窥笔记在 filterNotes 中已自动跳过正文摘要）
      for (const note of filterNotes(scopedNotes, trimmed)) {
        if (!seen.has(note.id)) {
          seen.add(note.id);
          matched.push(note);
        }
      }
      return filterNotesByCategory(matched, activeCategory);
    }
    return filterNotesByCategory(filterNotes(scopedNotes, trimmed), activeCategory);
  }, [scopedNotes, deferredSearchQuery, fullTextHits, activeCategory]);

  const ribbonTagStats = useMemo(
    () => collectTagStats(notesBeforeTagFilter),
    [notesBeforeTagFilter],
  );

  const filteredNotes = useMemo(
    () => filterNotesByTags(notesBeforeTagFilter, activeTags),
    [notesBeforeTagFilter, activeTags],
  );

  const pinnedFilteredNotes = useMemo(
    () =>
      filteredNotes
        .filter((note) => Boolean(note.pinned))
        .sort((a, b) => b.updatedAt.localeCompare(a.updatedAt)),
    [filteredNotes],
  );

  const unpinnedFilteredNotes = useMemo(
    () => filteredNotes.filter((note) => !note.pinned),
    [filteredNotes],
  );

  const fullCategoryTree = useMemo(
    () => buildCategoryTree(scopedNotes, categories),
    [scopedNotes, categories],
  );

  const flatCategories = useMemo(() => flattenCategoryTree(fullCategoryTree), [fullCategoryTree]);

  const sidebarTree = useMemo(() => {
    const trimmedQuery = deferredSearchQuery.trim();
    if (trimmedQuery || activeTags.length > 0 || vaultOpen) {
      return buildCategoryTree(unpinnedFilteredNotes, []);
    }
    if (activeCategory) {
      const prefix = `${activeCategory}/`;
      const scopedCategories = categories.filter(
        (cat) => cat === activeCategory || cat.startsWith(prefix),
      );
      return buildCategoryTree(unpinnedFilteredNotes, scopedCategories);
    }
    return buildCategoryTree(unpinnedFilteredNotes, categories);
  }, [
    unpinnedFilteredNotes,
    categories,
    activeCategory,
    deferredSearchQuery,
    activeTags,
    vaultOpen,
  ]);

  const notesByCategory = useMemo(() => {
    const map = new Map<string, NoteMetadata[]>();
    for (const note of unpinnedFilteredNotes) {
      const key = note.category || "";
      const list = map.get(key);
      if (list) list.push(note);
      else map.set(key, [note]);
    }
    for (const list of map.values()) {
      list.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt));
    }
    return map;
  }, [unpinnedFilteredNotes]);

  const uncategorizedNotes = useMemo(() => notesByCategory.get("") ?? [], [notesByCategory]);

  const allSidebarCategoryPaths = useMemo(
    () => flattenCategoryTree(sidebarTree).map((node) => node.path),
    [sidebarTree],
  );

  const forceExpandPaths = useMemo(() => {
    const set = new Set<string>();
    if (searchQuery.trim() || activeTags.length > 0) {
      for (const path of allSidebarCategoryPaths) set.add(path);
    }
    return set;
  }, [searchQuery, activeTags, allSidebarCategoryPaths]);

  const selectActiveCategory = useCallback((nextCategory: string) => {
    setActiveCategory(nextCategory);
    if (nextCategory) {
      setCollapsedCategories((prev) => {
        const next = new Set(prev);
        for (const anc of categoryAncestors(nextCategory)) next.delete(anc);
        return next;
      });
    }
  }, []);

  const allCategoriesExpanded = useMemo(
    () =>
      allSidebarCategoryPaths.length > 0 &&
      allSidebarCategoryPaths.every((path) => !collapsedCategories.has(path)),
    [allSidebarCategoryPaths, collapsedCategories],
  );

  // v2.2.0：用 (selectedId, content) 复合对做延迟，彻底杜绝切换笔记第一帧渲染上一篇内容！
  // - 同篇笔记连续打字：沿用 useDeferredValue + 90ms 分栏节流保持零卡顿；
  // - 切换到新笔记瞬间：deferredPair.id !== selectedId，立即同步渲染新笔记正文，零旧帧残留。
  const contentPair = useMemo(() => ({ id: selectedId, content }), [selectedId, content]);
  const deferredContentPair = useDeferredValue(contentPair);
  const deferredContent =
    deferredContentPair.id === selectedId ? deferredContentPair.content : content;

  const [splitPreviewState, setSplitPreviewState] = useState<{
    id: string | null;
    content: string;
  }>({ id: selectedId, content });
  useEffect(() => {
    // 非分栏模式下直接跳过，消除编辑/预览单栏打字时每次击键额外触发一次全量重渲染
    if (viewMode !== "split") return;
    if (splitPreviewState.id !== selectedId) {
      setSplitPreviewState({ id: selectedId, content });
      return;
    }
    const timer = window.setTimeout(() => {
      // 避免预览侧刚提交（如拖拽缩放图片/勾选待办）后，滞后的 deferredContent 90ms 后把最新正文覆盖回旧版
      setSplitPreviewState((prev) =>
        prev.id === selectedId && prev.content === contentValueRef.current
          ? prev
          : { id: selectedId, content: deferredContent },
      );
    }, 90);
    return () => window.clearTimeout(timer);
  }, [deferredContent, content, selectedId, viewMode, splitPreviewState.id]);

  // 纯预览模式下无需经 useDeferredValue 延迟，确保勾选待办与图片拖拽缩放立即同步不回弹
  const effectivePreviewContent =
    viewMode === "split"
      ? splitPreviewState.id === selectedId
        ? splitPreviewState.content
        : content
      : content;

  const defaultNoteKind: NoteKind =
    settingsConfig?.defaultNoteKind === "plain" ? "plain" : "markdown";

  const lineCount = useMemo(() => deferredContent.split("\n").length, [deferredContent]);
  const byteSize = useMemo(
    () => (TEXT_ENCODER.encode(deferredContent).length / 1024).toFixed(1),
    [deferredContent],
  );
  const charCount = useMemo(() => countNoteChars(deferredContent), [deferredContent]);

  const applyNote = useCallback(
    (note: Note) => {
      // 立刻同步各 ref，保证保存快照与守卫在下一次渲染前就能读到最新值
      loadEpoch.bump();
      selectedIdRef.current = note.id;
      titleValueRef.current = note.title;
      contentValueRef.current = note.content;
      saveStateRef.current = "saved";
      setSelectedId(note.id);
      setTitle(note.title);
      setContent(note.content);
      markdownHistoryRef.current = createRichHistory(note.content);
      const kind: NoteKind = note.kind === "plain" ? "plain" : "markdown";
      noteKindRef.current = kind;
      setNoteKind(kind);
      setSaveState("saved");
      setNoteTransitionKey((k) => k + 1);
    },
    [loadEpoch],
  );

  const dedupNotesById = useCallback((items: NoteMetadata[]) => {
    const seen = new Set<string>();
    const unique: NoteMetadata[] = [];
    for (const item of items) {
      if (seen.has(item.id)) continue;
      seen.add(item.id);
      unique.push(item);
    }
    return unique;
  }, []);

  const replaceNoteMetadata = useCallback((note: Note | NoteMetadata) => {
    const metadata: NoteMetadata = "content" in note ? metadataFromNote(note) : note;
    setNotes((current) => {
      const existing = current.find((item) => item.id === metadata.id);
      if (existing && isSameNoteMetadata(existing, metadata)) {
        return current;
      }
      const rest = current.filter((item) => item.id !== metadata.id);
      return [metadata, ...rest].sort((left, right) => {
        const pinDiff = Number(Boolean(right.pinned)) - Number(Boolean(left.pinned));
        if (pinDiff !== 0) return pinDiff;
        return right.updatedAt.localeCompare(left.updatedAt);
      });
    });
  }, []);

  const loadNote = useCallback(
    async (id: string, onApplied?: () => void): Promise<boolean> => {
      const epoch = loadEpoch.bump();
      const note = await getNote(id);
      // 加载期间用户又切换/加载了别的笔记，丢弃本次结果
      if (!loadEpoch.isCurrent(epoch)) return false;
      applyNote(note);
      replaceNoteMetadata(note);
      onApplied?.();
      return true;
    },
    [applyNote, replaceNoteMetadata, loadEpoch],
  );

  const refreshNotes = useCallback(async () => {
    lastRefreshAtRef.current = Date.now();
    const [loadedNotes, loadedCategories, loadedPinnedTags] = await Promise.all([
      listNotes(),
      listCategories(),
      getPinnedTags(vaultOpenRef.current).catch(() => [] as string[]),
    ]);
    const uniqueNotes = dedupNotesById(loadedNotes);
    setNotes((current) => {
      if (current.length === 0) return uniqueNotes;
      const prevById = new Map(current.map((item) => [item.id, item]));
      let changed = current.length !== uniqueNotes.length;
      const merged = uniqueNotes.map((item, idx) => {
        const prev = prevById.get(item.id);
        if (prev && isSameNoteMetadata(prev, item)) {
          if (current[idx] !== prev) changed = true;
          return prev;
        }
        changed = true;
        return item;
      });
      return changed ? merged : current;
    });
    setCategories((prev) =>
      prev.length === loadedCategories.length && prev.every((v, i) => v === loadedCategories[i])
        ? prev
        : loadedCategories,
    );
    setPinnedTagsState((prev) =>
      prev.length === loadedPinnedTags.length && prev.every((v, i) => v === loadedPinnedTags[i])
        ? prev
        : loadedPinnedTags,
    );
    return uniqueNotes;
  }, [dedupNotesById]);

  useEffect(() => {
    let cancelled = false;
    void getPinnedTags(vaultOpen)
      .then((loaded) => {
        if (!cancelled) setPinnedTagsState(loaded);
      })
      .catch(() => {
        if (!cancelled) setPinnedTagsState([]);
      });
    return () => {
      cancelled = true;
    };
  }, [vaultOpen]);

  const clearCurrentNote = useCallback(() => {
    loadEpoch.bump();
    selectedIdRef.current = null;
    titleValueRef.current = "";
    contentValueRef.current = "";
    saveStateRef.current = "idle";
    setSelectedId(null);
    setTitle("");
    setContent("");
    noteKindRef.current = "markdown";
    setNoteKind("markdown");
    setSaveState("idle");
  }, [loadEpoch]);

  const loadExternalFile = useCallback(
    async (filePath: string) => {
      const epoch = loadEpoch.bump();
      try {
        const [fileContent, mtime] = await Promise.all([
          readExternalFile(filePath),
          getFileModifiedTime(filePath),
        ]);
        const fileName = filePath.split(/[\\/]/).pop() ?? filePath;
        const displayTitle = fileName.replace(/\.(md|txt)$/i, "");

        setExternalFiles((current) => {
          if (current.some((f) => f.id === filePath)) {
            return current;
          }
          return [
            ...current,
            {
              id: filePath,
              title: displayTitle,
              filePath,
            },
          ];
        });

        if (!loadEpoch.isCurrent(epoch)) return;
        selectedIdRef.current = filePath;
        titleValueRef.current = displayTitle;
        contentValueRef.current = fileContent;
        saveStateRef.current = "saved";
        setSelectedId(filePath);
        setTitle(displayTitle);
        setContent(fileContent);
        setSaveState("saved");
        setNoteTransitionKey((k) => k + 1);
        externalFileMtimeRef.current = mtime;
      } catch (error) {
        showToast(getErrorMessage(error));
      }
    },
    [loadEpoch],
  );

  useEffect(() => {
    try {
      windowLabelRef.current = getCurrentWindow().label;
    } catch {
      windowLabelRef.current = "main";
    }
  }, []);

  useEffect(() => {
    let cancelled = false;

    async function bootstrap() {
      setIsLoading(true);
      try {
        const [loadedConfig, loadedNotes, loadedCategories, caps] = await Promise.all([
          getConfig(),
          listNotes(),
          listCategories(),
          getRuntimeCapabilities(),
        ]);
        if (cancelled) return;
        setSettingsConfig(loadedConfig);
        setSavedDataDir(loadedConfig.dataDir);
        const initialDefaultView = normalizeViewMode(loadedConfig.defaultViewMode);
        lastSavedDefaultViewModeRef.current = initialDefaultView;
        setViewMode(initialDefaultView);
        const uniqueLoadedNotes = dedupNotesById(loadedNotes);
        setNotes(uniqueLoadedNotes);
        setCategories(loadedCategories);
        saveStartupSnapshot(uniqueLoadedNotes, loadedCategories);
        // 移动端（App）进入时默认收起全部各级分类，保持首屏列表清爽紧凑；
        // 桌面端保留展开含子目录的分支节点、折叠叶子文件夹。
        const initialTree = buildCategoryTree(uniqueLoadedNotes, loadedCategories);
        const initialCollapsed = new Set<string>();
        for (const node of flattenCategoryTree(initialTree)) {
          if (caps.mobile || node.children.length === 0) {
            initialCollapsed.add(node.path);
          }
        }
        setCollapsedCategories(initialCollapsed);
        const firstVisibleNote = uniqueLoadedNotes.find((n) => n.privacy !== "vault");
        if (firstVisibleNote) {
          if (caps.mobile) {
            // v3.2.2：移动端冷启动停留在列表/瀑布流页，不自动选中首篇笔记，
            // 避免首张卡片在启动后突然变成选中深色态，用户主动点击某篇笔记时再加载。
            clearCurrentNote();
          } else {
            const note = await getNote(firstVisibleNote.id);
            if (!cancelled) applyNote(note);
          }
        } else {
          clearCurrentNote();
        }

        // 桌面专属的「通过文件启动」检查是可选步骤，必须与核心加载隔离：
        // 它的失败不能顶掉笔记/配置/分类的首屏加载，也不能伪装成整体启动失败。
        try {
          if (!cancelled && caps.desktopFeatures) {
            const startupFile = await takeStartupFile();
            if (!cancelled && startupFile) {
              await loadExternalFile(startupFile);
            }
          }
        } catch (error) {
          if (!cancelled) showToast(getErrorMessage(error));
        }
      } catch (error) {
        const msg = getErrorMessage(error);
        // 落盘诊断日志，便于用户一键导出排障（如 Android 只读文件系统错误）。
        void logError(`启动加载失败: ${msg}`);
        if (!cancelled) showToast(msg);
      } finally {
        if (!cancelled) setIsLoading(false);
      }
    }

    void bootstrap();
    return () => {
      cancelled = true;
    };
  }, [applyNote, clearCurrentNote, dedupNotesById]);

  useEffect(() => {
    let active = true;
    let disposed = false;
    let disposeEvents: (() => void) | null = null;

    const bindEvents = async () => {
      const unlistenFns: UnlistenFn[] = [];
      const disposeAll = () => {
        for (const unlisten of unlistenFns.splice(0)) {
          unlisten();
        }
      };

      try {
        unlistenFns.push(
          await listen<UpdateState>("update://checking", (event) => {
            if (!active) return;
            syncUpdateStatus(event.payload);
          }),
        );

        unlistenFns.push(
          await listen<UpdateState>("update://checked", (event) => {
            if (!active) return;
            syncUpdateStatus(event.payload);
          }),
        );

        unlistenFns.push(
          await listen<UpdateState>("update://download-finished", (event) => {
            if (!active) return;
            syncUpdateStatus(event.payload);
          }),
        );

        unlistenFns.push(
          await listen<UpdateState>("update://install-finished", (event) => {
            if (!active) return;
            syncUpdateStatus(event.payload);
          }),
        );

        unlistenFns.push(
          await listen("update://error", () => {
            if (!active) return;
            void getUpdateStatus()
              .then((status) => {
                if (!active) return;
                syncUpdateStatus(status);
              })
              .catch((error) => {
                console.error("failed to refresh update status after error event", error);
              });
          }),
        );

        unlistenFns.push(
          await listen<UpdateErrorPayload>("update://auto-check-error", (event) => {
            if (!active) return;
            console.error("automatic update check failed", event.payload);
            void getUpdateStatus()
              .then((status) => {
                if (!active) return;
                syncUpdateStatus(status);
              })
              .catch((error) => {
                console.error("failed to refresh update status after automatic check error", error);
              });
          }),
        );

        return disposeAll;
      } catch (error) {
        disposeAll();
        console.error("failed to bind update event listeners", error);
        return () => undefined;
      }
    };

    // 应用内更新只存在于桌面端；移动端直接跳过命令调用与事件订阅，
    // 避免每轮启动都产生 Command not found 的噪声。
    void (async () => {
      const caps = await getRuntimeCapabilities();
      if (disposed || !active || !caps.inAppUpdates) return;

      void getUpdateStatus()
        .then((status) => {
          if (!active) return;
          syncUpdateStatus(status);
        })
        .catch((error) => {
          console.error("failed to load update status", error);
        });

      const dispose = await bindEvents();
      if (disposed) dispose();
      else disposeEvents = dispose;
    })();

    return () => {
      disposed = true;
      active = false;
      disposeEvents?.();
    };
  }, [syncUpdateStatus]);

  useEffect(() => {
    if (!aboutUpdateReminder.showText) return;
    const timer = window.setTimeout(() => {
      setAboutUpdateReminder((current) => dismissAboutUpdateReminderText(current));
    }, ABOUT_UPDATE_LABEL_DURATION_MS);
    return () => window.clearTimeout(timer);
  }, [aboutUpdateReminder.showText]);
  const visibleSubpage: "trash" | "categories" | null = trashOpen
    ? "trash"
    : categoryBrowserOpen
      ? "categories"
      : null;

  useEffect(() => {
    if (visibleSubpage) {
      setMountedSubpage(visibleSubpage);
      setSubpageContentVisible(false);

      let frame2 = 0;
      const frame1 = window.requestAnimationFrame(() => {
        frame2 = window.requestAnimationFrame(() => {
          setSubpageContentVisible(true);
        });
      });

      return () => {
        window.cancelAnimationFrame(frame1);
        if (frame2) window.cancelAnimationFrame(frame2);
      };
    }

    setSubpageContentVisible(false);
    const prevMounted = mountedSubpageRef.current;
    if (!prevMounted) return;

    const timer = window.setTimeout(() => {
      setMountedSubpage((current) => (current === prevMounted ? null : current));
    }, 300);

    return () => window.clearTimeout(timer);
  }, [visibleSubpage]);

  const mountedSidePanelRef = useRef<SidePanelMode | null>(mountedSidePanel);
  mountedSidePanelRef.current = mountedSidePanel;
  const aboutPrewarmedRef = useRef(aboutPrewarmed);
  aboutPrewarmedRef.current = aboutPrewarmed;
  const settingsPrewarmedRef = useRef(settingsPrewarmed);
  settingsPrewarmedRef.current = settingsPrewarmed;

  useEffect(() => {
    if (visibleSidePanel) {
      const alreadyWarm =
        (visibleSidePanel === "about" && aboutPrewarmedRef.current) ||
        (visibleSidePanel === "settings" && settingsPrewarmedRef.current) ||
        mountedSidePanelRef.current === visibleSidePanel;
      setMountedSidePanel(visibleSidePanel);
      if (alreadyWarm) {
        // 面板已完成离屏预热并保活在渲染树中：直接同帧翻开 GPU 滑入，消灭首开延迟
        setSidePanelContentVisible(true);
        return;
      }
      setSidePanelContentVisible(false);

      // 未及预热（冷启后极短时间内点击）：单帧 rAF 确保首帧合成后再启动平滑滑入
      const frame1 = window.requestAnimationFrame(() => {
        setSidePanelContentVisible(true);
      });

      return () => {
        window.cancelAnimationFrame(frame1);
      };
    }

    setSidePanelContentVisible(false);
    // 已预热面板仍由 aboutPrewarmed/settingsPrewarmed 保持挂载，此处延迟清空 mountedSidePanel
    // 以便关闭过渡结束后自动切为 visibility: hidden 释放闲置 GPU 合成层。
    const prevMounted = mountedSidePanelRef.current;
    if (!prevMounted) return;

    const timer = window.setTimeout(() => {
      setMountedSidePanel((current) => (current === prevMounted ? null : current));
    }, 320);

    return () => window.clearTimeout(timer);
  }, [visibleSidePanel]);

  useEffect(() => {
    const unlisten = listen<{
      sourceWindow?: string;
      noteId?: string;
      updatedAt?: string;
    } | null>("notes-changed", (event) => {
      const payload = event.payload;
      // 若本次 notes-changed 是本窗口刚刚保存完成的回声（来源窗口与 (noteId, updatedAt) 均匹配），
      // 元数据已由 replaceNoteMetadata 同步完毕，直接跳过整轮 listNotes / listCategories / getNote。
      if (
        payload?.sourceWindow &&
        windowLabelRef.current &&
        payload.sourceWindow === windowLabelRef.current &&
        payload.noteId &&
        payload.updatedAt &&
        lastLocalSaveRef.current?.id === payload.noteId &&
        lastLocalSaveRef.current.updatedAt === payload.updatedAt
      ) {
        return;
      }

      // 记录事件到达时的 epoch；其间用户一旦切换/加载了笔记，本次同步即过期，
      // 不再用过期的列表快照去改选中或回填内容，避免把选中"拉回"刚保存的旧笔记
      const epochAtEvent = loadEpoch.peek();
      const isStale = () => !loadEpoch.isCurrent(epochAtEvent);
      void refreshNotes()
        .then((loaded) => {
          if (isStale()) return;
          const currentId = selectedIdRef.current;
          if (!currentId) return;
          const currentMeta = loaded.find((n) => n.id === currentId);
          if (currentMeta) {
            // 若本次 notes-changed 只是本窗口刚刚保存完成的回声，跳过重复 getNote 回灌，
            // 避免打断预览区交互状态或触发整篇图片节点无谓重排。
            const isOwnSaveEcho =
              lastLocalSaveRef.current?.id === currentId &&
              lastLocalSaveRef.current.updatedAt === currentMeta.updatedAt;
            if (
              !isOwnSaveEcho &&
              saveStateRef.current !== "dirty" &&
              saveStateRef.current !== "saving"
            ) {
              void getNote(currentId)
                .then((note) => {
                  if (isStale()) return;
                  if (selectedIdRef.current !== currentId) return;
                  if (saveStateRef.current === "dirty" || saveStateRef.current === "saving") {
                    return;
                  }
                  const nextKind: NoteKind = note.kind === "plain" ? "plain" : "markdown";
                  const bodyChanged =
                    note.title !== titleValueRef.current ||
                    note.content !== contentValueRef.current ||
                    nextKind !== noteKindRef.current;
                  if (!bodyChanged) return;
                  titleValueRef.current = note.title;
                  contentValueRef.current = note.content;
                  noteKindRef.current = nextKind;
                  saveStateRef.current = "saved";
                  setTitle(note.title);
                  setContent(note.content);
                  setSplitPreviewState({ id: currentId, content: note.content });
                  setNoteKind(nextKind);
                  setSaveState("saved");
                })
                .catch(() => undefined);
            }
          } else if (selectedNoteRef.current) {
            if (loaded[0]) {
              void loadNote(loaded[0].id);
            } else {
              clearCurrentNote();
            }
          }
        })
        .catch(() => undefined);
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [refreshNotes, loadNote, clearCurrentNote, loadEpoch]);

  useEffect(() => {
    function handleFocus() {
      // 节流窗口获焦刷新（15s 冷却），避免频繁 Alt-Tab 触发全量列表重拉
      if (Date.now() - lastRefreshAtRef.current < 15_000) return;
      void refreshNotes();
    }
    window.addEventListener("focus", handleFocus);
    return () => window.removeEventListener("focus", handleFocus);
  }, [refreshNotes]);

  useEffect(() => {
    const onResize = () => setSettingsOverlay(window.innerWidth < 1080);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);

  useEffect(() => {
    const unlisten = listen<string>("open-external-file", (event) => {
      void loadExternalFile(event.payload);
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [loadExternalFile]);

  useEffect(() => {
    const TEXT_RE = /\.(md|markdown|txt)$/i;
    const IMAGE_RE = /\.(png|jpe?g|gif|webp|bmp|svg)$/i;

    const unlisten = getCurrentWindow().onDragDropEvent((event) => {
      if (event.payload.type !== "drop") return;
      const textPaths: string[] = [];
      const imagePaths: string[] = [];

      for (const p of event.payload.paths) {
        if (TEXT_RE.test(p)) textPaths.push(p);
        else if (IMAGE_RE.test(p)) imagePaths.push(p);
      }

      for (const p of textPaths) {
        void loadExternalFile(p);
      }

      if (imagePaths.length > 0 && selectedIdRef.current && !isExternalRef.current) {
        const noteId = selectedIdRef.current;
        void (async () => {
          try {
            const rels = await Promise.all(imagePaths.map((p) => saveImageFromPath(noteId, p)));
            if (noteKindRef.current === "plain") {
              const html = rels.map((rel) => mediaSnippet("image", rel)).join("");
              if (richEditorRef.current) {
                richEditorRef.current.insertHtml(html);
              } else {
                setContent((prev) => {
                  const next = prev + html;
                  contentValueRef.current = next;
                  return next;
                });
              }
            } else {
              const markdown = rels.map((rel) => `![](${rel})`).join("\n");
              const textarea = contentRef.current;
              if (textarea) {
                insertTextAtCursor(textarea, setContent, markdown);
              } else {
                setContent((prev) => {
                  const prefix = prev.length > 0 && !prev.endsWith("\n") ? "\n\n" : "";
                  const next = `${prev}${prefix}${markdown}\n`;
                  contentValueRef.current = next;
                  return next;
                });
              }
            }
            saveStateRef.current = "dirty";
            setSaveState("dirty");
          } catch (error) {
            showToast(getErrorMessage(error));
          }
        })();
      }
    });

    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [loadExternalFile, setContent]);

  useEffect(() => {
    const unlisten = listen<string>("open-note", (event) => {
      void loadNote(event.payload);
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [loadNote]);

  useEffect(() => {
    const unlisten = listen("open-about-panel", () => {
      openAboutPanel();
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [openAboutPanel]);

  useEffect(() => {
    const unlisten = listen<string>("shortcut-register-failed", (event) => {
      showToast(event.payload, "warning");
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    const unlisten = listen<string>(TILE_WINDOW_CLOSED_EVENT, (event) => {
      setPinnedTileIds((previous) => syncPinnedTileIds(previous, event.payload, false));
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    const unlisten = listen<string>(TILE_WINDOW_UNPINNED_EVENT, (event) => {
      setPinnedTileIds((previous) => syncPinnedTileIds(previous, event.payload, false));
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    if (!selectedExternalFile) return;

    const interval = window.setInterval(async () => {
      // 窗口隐藏（托盘/最小化）时跳过探测，恢复可见后 1s 内自动追上
      if (document.visibilityState === "hidden") return;
      if (Date.now() - lastExternalSaveRef.current < 2000) return;
      try {
        const mtime = await getFileModifiedTime(selectedExternalFile.filePath);
        if (selectedIdRef.current !== selectedExternalFile.id) return;
        if (mtime !== externalFileMtimeRef.current) {
          externalFileMtimeRef.current = mtime;
          const fileContent = await readExternalFile(selectedExternalFile.filePath);
          if (selectedIdRef.current !== selectedExternalFile.id) return;
          contentValueRef.current = fileContent;
          saveStateRef.current = "saved";
          setContent(fileContent);
          setSaveState("saved");
        }
      } catch {
        // file may have been deleted or become inaccessible
      }
    }, 1000);

    return () => window.clearInterval(interval);
  }, [selectedExternalFile]);

  useEffect(() => {
    function isInsideContextMenu(target: EventTarget | null) {
      const node = target as Node | null;
      if (!node) return false;
      return Boolean(
        noteMenuRef.current?.contains(node) || categoryMenuRef.current?.contains(node),
      );
    }

    function closeMenus(event?: globalThis.MouseEvent | globalThis.TouchEvent) {
      const target = event?.target ?? null;
      if (!event || !isInsideContextMenu(target)) {
        setNoteMenuClosing(true);
        setCategoryMenuClosing(true);
      }
      if (!event || !newNoteMenuRef.current || !newNoteMenuRef.current.contains(target as Node)) {
        setNewNoteMenuOpen(false);
      }
      if (
        !event ||
        !mobileFabMenuRef.current ||
        !mobileFabMenuRef.current.contains(target as Node)
      ) {
        setMobileFabMenuOpen(false);
      }
      if (
        !event ||
        !mobileEditorMoreRef.current ||
        !mobileEditorMoreRef.current.contains(target as Node)
      ) {
        setMobileEditorMoreOpen(false);
      }
      if (
        !event ||
        ((!syncPopoverRef.current || !syncPopoverRef.current.contains(target as Node)) &&
          (!mobileSyncPopoverRef.current || !mobileSyncPopoverRef.current.contains(target as Node)))
      ) {
        setSyncPopoverOpen(false);
      }
    }

    // 瀑布流/列表滚动或滚轮滚动时立刻收起长按/右键操作菜单（无菜单展开时跳过，避免滚动触发 setState）
    function handleScrollClose(event: Event) {
      if (!hasOpenPopupMenuRef.current) return;
      if (isInsideContextMenu(event.target)) return;
      setNoteMenuClosing(true);
      setCategoryMenuClosing(true);
    }

    function handleKeyDown(event: KeyboardEvent) {
      if (event.key === "Escape") closeMenus();
    }

    document.addEventListener("mousedown", closeMenus);
    document.addEventListener("touchstart", closeMenus, { passive: true });
    document.addEventListener("keydown", handleKeyDown);
    window.addEventListener("scroll", handleScrollClose, { capture: true, passive: true });
    window.addEventListener("wheel", handleScrollClose, { passive: true });
    return () => {
      document.removeEventListener("mousedown", closeMenus);
      document.removeEventListener("touchstart", closeMenus);
      document.removeEventListener("keydown", handleKeyDown);
      window.removeEventListener("scroll", handleScrollClose, true);
      window.removeEventListener("wheel", handleScrollClose);
    };
  }, [noteMenuRef, categoryMenuRef]);

  useEffect(() => {
    if (!noteMenuClosing || !noteMenu) return;
    const timer = window.setTimeout(() => {
      setNoteMenu(null);
      setNoteMenuClosing(false);
      setNoteMenuMode("main");
    }, 150);
    return () => window.clearTimeout(timer);
  }, [noteMenuClosing, noteMenu]);

  useEffect(() => {
    if (!categoryMenuClosing || !categoryMenu) return;
    const timer = window.setTimeout(() => {
      setCategoryMenu(null);
      setCategoryMenuClosing(false);
      setCategoryMenuConfirmDelete(false);
      setCategoryMenuHoverSuppressed(false);
    }, 150);
    return () => window.clearTimeout(timer);
  }, [categoryMenuClosing, categoryMenu]);

  useEffect(() => {
    if (!categoryMenuHoverSuppressed || !categoryMenu) return;
    const releaseHover = () => setCategoryMenuHoverSuppressed(false);
    window.addEventListener("mousemove", releaseHover, { once: true });
    window.addEventListener("mousedown", releaseHover, { once: true });
    return () => {
      window.removeEventListener("mousemove", releaseHover);
      window.removeEventListener("mousedown", releaseHover);
    };
  }, [categoryMenuHoverSuppressed, categoryMenu]);

  const switchCategoryMenuPanel = useCallback((confirmDelete: boolean) => {
    setCategoryMenuHoverSuppressed(true);
    setCategoryMenuConfirmDelete(confirmDelete);
    (document.activeElement as HTMLElement | null)?.blur();
  }, []);

  const performSave = useCallback(
    async (force: boolean): Promise<boolean> => {
      // 非强制保存（自动保存、切换前保存）在没有未保存修改时直接视为成功
      if (!force && saveStateRef.current !== "dirty") return true;
      const id = selectedIdRef.current;
      if (!id) return false;

      // 在保存瞬间对当前笔记做快照；之后用户切换笔记不影响本次写入的内容，
      // 保存完成后也只在"仍停留在这篇笔记"时才更新保存状态
      const titleSnapshot = titleValueRef.current;
      const contentSnapshot = contentValueRef.current;

      // v3.2.2：新建空白草稿在用户真正输入标题/正文、加标签或置顶前，绝不因误触编辑或自动保存落盘
      if (
        freshDraftNoteIdRef.current === id &&
        !externalFilesRef.current.some((file) => file.id === id)
      ) {
        const meta = notesRef.current.find((note) => note.id === id);
        const hasMetadataSignal =
          Boolean(meta?.pinned) ||
          (meta?.tags?.length ?? 0) > 0 ||
          meta?.privacy === "masked" ||
          meta?.privacy === "vault";
        if (
          !hasMetadataSignal &&
          titleSnapshot.trim().length === 0 &&
          isNoteBodyEmpty(contentSnapshot, noteKindRef.current)
        ) {
          saveStateRef.current = "idle";
          setSaveState("idle");
          return true;
        }
      }
      const stillCurrent = () => selectedIdRef.current === id;
      const settleSaveState = (state: SaveState) => {
        if (!stillCurrent()) return;
        saveStateRef.current = state;
        setSaveState(state);
      };

      const externalFile = externalFilesRef.current.find((file) => file.id === id) ?? null;

      settleSaveState("saving");
      try {
        if (externalFile) {
          await saveExternalFile(externalFile.filePath, contentSnapshot);
          lastExternalSaveRef.current = Date.now();
          const mtime = await getFileModifiedTime(externalFile.filePath);
          if (stillCurrent()) {
            externalFileMtimeRef.current = mtime;
          }
          settleSaveState(contentValueRef.current === contentSnapshot ? "saved" : "dirty");
        } else {
          const category = notesRef.current.find((note) => note.id === id)?.category ?? "";
          const note = await updateNote(id, {
            title: titleSnapshot,
            content: contentSnapshot,
            category,
            kind: noteKindRef.current,
          });
          lastLocalSaveRef.current = { id: note.id, updatedAt: note.updatedAt };
          replaceNoteMetadata(note);
          const contentChanged =
            contentValueRef.current !== contentSnapshot || titleValueRef.current !== titleSnapshot;
          settleSaveState(contentChanged ? "dirty" : "saved");
        }
        return true;
      } catch (error) {
        settleSaveState("error");
        showToast(getErrorMessage(error));
        return false;
      }
    },
    [replaceNoteMetadata],
  );

  const saveCurrentNote = useCallback(
    (force = false): Promise<boolean> => {
      // 普通笔记在高速打字期间防抖回写：任何保存或切笔记动作前先同步冲刷 DOM，确保零丢字
      richEditorRef.current?.flush();
      const run = saveQueueRef.current.then(() => performSave(force));
      saveQueueRef.current = run.catch(() => undefined);
      return run;
    },
    [performSave],
  );

  useEffect(() => {
    const unlisten = listen<UpdateInstallPrepareRequest>("update://prepare-install", (event) => {
      const respond = async () => {
        const windowLabel = windowLabelRef.current;
        // 无未保存修改时直接上报就绪：避免排进 saveQueueRef，被正在执行的
        // 防抖自动保存拖住、不必要地延迟安装准备响应
        if (saveStateRef.current !== "dirty") {
          await reportInstallPreparation(event.payload.requestId, windowLabel, "ready");
          return;
        }
        const saved = await saveCurrentNote();
        await reportInstallPreparation(
          event.payload.requestId,
          windowLabel,
          saved ? "ready" : "failed",
          saved
            ? undefined
            : t("settings.update.error.installSaveFailed", {
                defaultValue: "安装前自动保存失败，请先处理当前笔记后重试",
              }),
        );
      };

      void respond().catch(async (error) => {
        await reportInstallPreparation(
          event.payload.requestId,
          windowLabelRef.current,
          "failed",
          error instanceof Error
            ? error.message
            : t("settings.update.error.installSaveFailed", {
                defaultValue: "安装前自动保存失败，请先处理当前笔记后重试",
              }),
        ).catch(() => undefined);
      });
    });
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, [saveCurrentNote, t]);

  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent) {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "s") {
        event.preventDefault();
        void saveCurrentNote(true);
        return;
      }
      if (!isMobile && (event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "k") {
        event.preventDefault();
        setCommandPaletteOpen((open) => !open);
        return;
      }
      if (
        !isMobile &&
        (event.ctrlKey || event.metaKey) &&
        event.shiftKey &&
        event.key.toLowerCase() === "l"
      ) {
        event.preventDefault();
        handleToggleVaultRef.current();
      }
    }

    document.addEventListener("keydown", handleKeyDown);
    return () => document.removeEventListener("keydown", handleKeyDown);
  }, [isMobile, saveCurrentNote]);

  /** v1.7.0：顶栏静默同步呼吸微灯——监听同步启动、结果与信任设备变化。 */
  useEffect(() => {
    let active = true;
    const refreshSyncMeta = () => {
      void Promise.all([getSyncSettings(), getTrustedDevices()])
        .then(([settings, devices]) => {
          if (!active) return;
          setSyncStatus((prev) => ({
            ...prev,
            enabled: settings.enabled,
            trustedCount: devices.length,
          }));
        })
        .catch(() => undefined);
    };
    refreshSyncMeta();

    const unlistenStart = listen("sync-started", () => {
      if (!active) return;
      setSyncStatus((prev) => ({ ...prev, syncing: true }));
    });
    const unlistenProgress = listen<string>("sync-progress", (event) => {
      if (!active) return;
      let parsed: SyncResult | null = null;
      try {
        parsed = JSON.parse(event.payload) as SyncResult;
      } catch {
        parsed = null;
      }
      setSyncStatus((prev) => ({
        ...prev,
        syncing: false,
        lastResult: parsed ?? prev.lastResult,
        lastAt: Date.now(),
      }));
    });
    const unlistenPeers = listen("sync-peers-changed", () => {
      refreshSyncMeta();
    });

    return () => {
      active = false;
      void unlistenStart.then((fn) => fn());
      void unlistenProgress.then((fn) => fn());
      void unlistenPeers.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    if (!selectedId || saveState !== "dirty") return undefined;
    if (isExternal) {
      if (!settingsConfig?.externalFileAutoSave) return undefined;
    } else {
      if (!settingsConfig?.noteAutoSave) return undefined;
    }

    const timer = window.setTimeout(() => {
      void saveCurrentNote();
    }, 900);

    return () => window.clearTimeout(timer);
  }, [
    // content 与 title 用于在持续输入时不断重置防抖计时器
    content,
    title,
    isExternal,
    saveCurrentNote,
    saveState,
    selectedId,
    settingsConfig?.noteAutoSave,
    settingsConfig?.externalFileAutoSave,
  ]);

  const resetMobileViewModeToDefault = useCallback(() => {
    if (!isMobile) return;
    setViewMode(normalizeViewMode(settingsConfig?.defaultViewMode ?? "split"));
  }, [isMobile, settingsConfig?.defaultViewMode]);

  /** v3.2.0：从预览切换进编辑时自动将光标定位于正文最末尾并滚到底部，方便顺手续写。 */
  const focusEditorAtEnd = useCallback(() => {
    requestAnimationFrame(() => {
      if (noteKindRef.current === "plain" && !isExternalRef.current) {
        richEditorRef.current?.focusEnd();
        return;
      }
      const el = contentRef.current;
      if (!el) return;
      el.focus();
      const end = el.value.length;
      try {
        el.setSelectionRange(end, end);
      } catch {
        // 忽略个别 WebView 选区异常
      }
      el.scrollTop = el.scrollHeight;
    });
  }, []);

  /**
   * v3.2.0：移动端跟手滑动返回时，驱动顶栏 1:1 跟手交叉淡化（笔记编辑栏 ↔ 首页栏），
   * 全程纯 GPU transform + opacity，无 React 重渲染，松手无突兀跳变。
   */
  const applySwipeTitlebarProgress = useCallback((progress: number, transition?: string) => {
    const p = Math.max(0, Math.min(1, progress));
    const editorBar = mobileEditorBarRef.current;
    const homeBar = mobileHomeBarRef.current;
    if (editorBar) {
      editorBar.style.transition = transition ?? "none";
      editorBar.style.opacity = String(Math.max(0, 1 - p * 1.35));
      editorBar.style.transform = `translate3d(${p * 14}px, 0, 0)`;
    }
    if (homeBar) {
      homeBar.style.transition = transition ?? "none";
      homeBar.style.opacity = String(Math.min(1, Math.max(0, (p - 0.08) / 0.72)));
      homeBar.style.transform = `translate3d(${(1 - p) * -10}px, 0, 0)`;
    }
  }, []);

  const clearSwipeTitlebarStyles = useCallback(() => {
    const editorBar = mobileEditorBarRef.current;
    const homeBar = mobileHomeBarRef.current;
    if (editorBar) {
      editorBar.style.transition = "";
      editorBar.style.opacity = "";
      editorBar.style.transform = "";
    }
    if (homeBar) {
      homeBar.style.transition = "";
      homeBar.style.opacity = "";
      homeBar.style.transform = "";
    }
  }, []);

  // v3.2.1：每次切换页面或选中笔记时强制复位顶栏行内样式，杜绝异常路径下顶栏残留透明（变白）或重影
  useEffect(() => {
    if (!isMobile) return;
    clearSwipeTitlebarStyles();
  }, [isMobile, mobilePane, selectedId, clearSwipeTitlebarStyles]);

  /**
   * v3.2.2：自动清理误点新建或误触编辑但无实际内容的纯空白草稿：
   * - 同步先冲刷富文本未回写缓冲，严防真实打字在返回瞬间丢字；
   * - 若用户已主动置顶、贴标签或设隐私保护则保留；
   * - 将 purgeNote 串行排入 saveQueueRef，彻底杜绝与自动保存并发竞态复活空白笔记。
   */
  const discardEmptyFreshDraftIfNeeded = useCallback(
    async (clearSelectionAfter = false): Promise<boolean> => {
      const draftId = freshDraftNoteIdRef.current;
      if (!draftId || selectedIdRef.current !== draftId || isExternalRef.current) {
        return false;
      }
      if (noteKindRef.current === "plain") {
        richEditorRef.current?.flush();
      }
      const meta = notesRef.current.find((item) => item.id === draftId);
      const hasMetadataSignal =
        Boolean(meta?.pinned) ||
        (meta?.tags?.length ?? 0) > 0 ||
        meta?.privacy === "masked" ||
        meta?.privacy === "vault";
      const isBlank =
        !hasMetadataSignal &&
        titleValueRef.current.trim().length === 0 &&
        isNoteBodyEmpty(contentValueRef.current, noteKindRef.current);
      freshDraftNoteIdRef.current = null;
      if (!isBlank) {
        return false;
      }
      saveStateRef.current = "idle";
      setSaveState("idle");
      setNotes((prev) => prev.filter((item) => item.id !== draftId));
      if (clearSelectionAfter) {
        clearCurrentNote();
      }
      const purgeRun = saveQueueRef.current.then(async () => {
        try {
          await purgeNote(draftId);
        } catch {
          // 静默兜底：即使磁盘已被同步清理也不阻塞返回
        }
      });
      saveQueueRef.current = purgeRun.catch(() => undefined);
      await purgeRun;
      return true;
    },
    [clearCurrentNote],
  );

  const returnToMobileList = useCallback(() => {
    // v3.2.2：必须在卸载编辑页（setMobilePane("list")）之前同步冲刷富文本 110ms 防抖缓冲，
    // 既避免真实笔记末尾字符丢失，也确保空白草稿判定基于最新内容。
    if (noteKindRef.current === "plain") {
      richEditorRef.current?.flush();
    }
    setMobileEditorMoreOpen(false);
    setDeleteConfirm(false);
    resetMobileViewModeToDefault();
    const discardPromise = discardEmptyFreshDraftIfNeeded(true);
    setMobilePane("list");
    void discardPromise.then((discarded) => {
      if (!discarded) {
        void saveCurrentNote();
      }
    });
  }, [discardEmptyFreshDraftIfNeeded, saveCurrentNote, resetMobileViewModeToDefault]);

  /**
   * v1.5.4：移动端 Markdown 预览页丝滑跟手滑动返回（左滑为主、兼容右滑）。
   * 直接操作 GPU transform，不触发每帧 React 重渲染，无任何文字浮层；
   * 拖动时底层笔记列表平滑显现缩放，松手达到距离或速度阈值后 190ms 丝滑滑出返回列表。
   */
  useEffect(() => {
    if (
      !isMobile ||
      mobilePane !== "editor" ||
      noteKind === "plain" ||
      isExternal ||
      renderMode !== "preview"
    ) {
      return;
    }
    const editorPane = editorPaneRef.current;
    if (!editorPane) return;

    let active = false;
    let animating = false;
    let locked: "none" | "horizontal" | "vertical" = "none";
    let startX = 0;
    let startY = 0;
    let lastX = 0;
    let startTime = 0;
    let finishTimer: number | null = null;

    const clearStyles = () => {
      const root = mobileRootRef.current;
      const sidebar = sidebarRef.current;
      root?.removeAttribute("data-swiping-back");
      editorPane.style.transition = "";
      editorPane.style.transform = "";
      editorPane.style.opacity = "";
      if (sidebar) {
        sidebar.style.transition = "";
        sidebar.style.transform = "";
        sidebar.style.opacity = "";
      }
      clearSwipeTitlebarStyles();
    };

    const onTouchStart = (event: globalThis.TouchEvent) => {
      if (animating || event.touches.length !== 1) return;
      const selection = window.getSelection?.()?.toString();
      if (selection && selection.length > 0) return;

      let el = event.target as HTMLElement | null;
      while (el && el !== editorPane) {
        const tag = el.tagName;
        if (
          tag === "AUDIO" ||
          tag === "INPUT" ||
          tag === "TEXTAREA" ||
          tag === "BUTTON" ||
          tag === "A" ||
          el.classList.contains("floral-editor-toolbar") ||
          el.classList.contains("floral-floating-capsule")
        ) {
          return;
        }
        if (el.scrollWidth > el.clientWidth + 6) return;
        el = el.parentElement;
      }

      const touch = event.touches[0];
      active = true;
      locked = "none";
      startX = touch.clientX;
      startY = touch.clientY;
      lastX = touch.clientX;
      startTime = performance.now();
    };

    const onTouchMove = (event: globalThis.TouchEvent) => {
      if (!active || animating) return;
      if (event.touches.length !== 1) {
        if (locked === "horizontal") {
          clearStyles();
        }
        active = false;
        locked = "none";
        return;
      }
      const touch = event.touches[0];
      const dx = touch.clientX - startX;
      const dy = touch.clientY - startY;

      if (locked === "none") {
        if (Math.hypot(dx, dy) < 8) return;
        if (Math.abs(dx) >= Math.abs(dy) * 1.15) {
          locked = "horizontal";
          mobileRootRef.current?.setAttribute("data-swiping-back", "true");
          (document.activeElement as HTMLElement | null)?.blur?.();
          setMobileEditorMoreOpen(false);
          setSyncPopoverOpen(false);
          window.dispatchEvent(new Event("suji-dismiss-floating-menus"));
        } else {
          locked = "vertical";
          return;
        }
      }

      if (locked !== "horizontal") return;
      event.preventDefault();
      lastX = touch.clientX;

      const width = editorPane.offsetWidth || window.innerWidth || 390;
      const progress = Math.min(1, Math.abs(dx) / width);
      editorPane.style.transition = "none";
      editorPane.style.transform = `translate3d(${dx}px, 0, 0)`;
      editorPane.style.opacity = String(1 - 0.08 * progress);

      const sidebar = sidebarRef.current;
      if (sidebar) {
        sidebar.style.transition = "none";
        sidebar.style.transform = `scale(${0.965 + 0.035 * progress})`;
        sidebar.style.opacity = String(0.72 + 0.28 * progress);
      }
      applySwipeTitlebarProgress(progress);
    };

    const finishSwipe = () => {
      if (!active) return;
      const wasHorizontal = locked === "horizontal";
      active = false;
      locked = "none";
      if (!wasHorizontal) return;

      const dx = lastX - startX;
      const elapsed = Math.max(1, performance.now() - startTime);
      const velocity = Math.abs(dx) / elapsed;
      const shouldReturn = Math.abs(dx) >= 56 || (Math.abs(dx) >= 24 && velocity >= 0.3);

      const sidebar = sidebarRef.current;
      animating = true;

      if (shouldReturn) {
        const sign = dx < 0 ? -1 : 1;
        editorPane.style.transition =
          "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 190ms ease-out";
        editorPane.style.transform = `translate3d(${sign * 100}%, 0, 0)`;
        editorPane.style.opacity = "0.9";
        if (sidebar) {
          sidebar.style.transition =
            "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 190ms ease-out";
          sidebar.style.transform = "scale(1)";
          sidebar.style.opacity = "1";
        }
        applySwipeTitlebarProgress(
          1,
          "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 175ms ease-out",
        );
        finishTimer = window.setTimeout(() => {
          finishTimer = null;
          animating = false;
          // 先保持滑出态隐藏并切回列表，等 React 提交 data-mobile-pane="list" 后再清样式，彻底杜绝 1 帧闪回刷新
          editorPane.style.opacity = "0";
          editorPane.style.pointerEvents = "none";
          returnToMobileList();
          requestAnimationFrame(() => {
            requestAnimationFrame(() => {
              editorPane.style.pointerEvents = "";
              clearStyles();
            });
          });
        }, 195);
      } else {
        editorPane.style.transition =
          "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 200ms ease-out";
        editorPane.style.transform = "translate3d(0, 0, 0)";
        editorPane.style.opacity = "1";
        if (sidebar) {
          sidebar.style.transition =
            "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 200ms ease-out";
          sidebar.style.transform = "scale(0.965)";
          sidebar.style.opacity = "0.72";
        }
        applySwipeTitlebarProgress(
          0,
          "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 180ms ease-out",
        );
        finishTimer = window.setTimeout(() => {
          finishTimer = null;
          animating = false;
          clearStyles();
        }, 205);
      }
    };

    editorPane.addEventListener("touchstart", onTouchStart, { passive: true });
    editorPane.addEventListener("touchmove", onTouchMove, { passive: false });
    editorPane.addEventListener("touchend", finishSwipe, { passive: true });
    editorPane.addEventListener("touchcancel", finishSwipe, { passive: true });

    return () => {
      if (finishTimer !== null) window.clearTimeout(finishTimer);
      editorPane.removeEventListener("touchstart", onTouchStart);
      editorPane.removeEventListener("touchmove", onTouchMove);
      editorPane.removeEventListener("touchend", finishSwipe);
      editorPane.removeEventListener("touchcancel", finishSwipe);
      clearStyles();
    };
  }, [
    isMobile,
    mobilePane,
    noteKind,
    isExternal,
    renderMode,
    returnToMobileList,
    applySwipeTitlebarProgress,
    clearSwipeTitlebarStyles,
  ]);

  const handleNewNote = async (kind?: NoteKind, targetCategory?: string) => {
    const resolvedKind: NoteKind = kind ?? defaultNoteKind;
    setSwipedNoteId(null);
    setMobileFabMenuOpen(false);
    setMobileEditorMoreOpen(false);
    setNewNoteMenuOpen(false);
    const discarded = await discardEmptyFreshDraftIfNeeded(false);
    if (!discarded) {
      await saveCurrentNote();
    }
    const category = targetCategory !== undefined ? targetCategory : activeCategory;
    try {
      let note = await createNote({ title: "", content: "", category, kind: resolvedKind });
      if (vaultOpenRef.current) {
        const meta = await setNotePrivacy(note.id, "vault");
        note = { ...note, privacy: meta.privacy, updatedAt: meta.updatedAt };
      }
      if (category) {
        setCollapsedCategories((prev) => {
          const next = new Set(prev);
          for (const ancestor of categoryAncestors(category)) next.delete(ancestor);
          return next;
        });
      }
      replaceNoteMetadata(note);
      // 原子批次提交新笔记与切页，确保移动端进入编辑页第一帧就是空白新笔记，零旧笔记残留
      applyNote(note);
      freshDraftNoteIdRef.current = note.id;
      if (isMobile) {
        if (resolvedKind === "markdown") setViewMode("edit");
        setMobilePane("editor");
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const [floatingBubbleActive, setFloatingBubbleActive] = useState(
    () => isFloatingBubbleSupported() && isFloatingBubbleEnabled(),
  );

  useEffect(() => {
    if (!isMobile || !isFloatingBubbleSupported()) return;
    const sync = () => setFloatingBubbleActive(isFloatingBubbleEnabled());
    sync();
    window.addEventListener("floral-floating-changed", sync);
    window.addEventListener("focus", sync);
    return () => {
      window.removeEventListener("floral-floating-changed", sync);
      window.removeEventListener("focus", sync);
    };
  }, [isMobile]);

  const handleCollapseToBubble = useCallback(async () => {
    await saveCurrentNote(true);
    collapseToFloatingBubble();
  }, [saveCurrentNote]);

  const processedQuickIdsRef = useRef<Set<string>>(new Set());

  /**
   * v1.5.0：Android FV 风格悬浮窗 / 截图速记 / 系统「分享图片到花笺」统一入库入口。
   * - 支持纯文字、纯截图、图文混排；
   * - `openEditor: false`（用户在悬浮窗直接点「保存」留在原应用）：静默入库并触发同步，不打断界面；
   * - `openEditor: true`（点「全屏编辑」或系统分享图片）：入库并立即打开编辑器。
   */
  const drainQuickCaptureQueue = useCallback(async () => {
    const items = takePendingQuickNotes();
    if (items.length === 0) return;
    for (const item of items) {
      if (item.id) {
        if (processedQuickIdsRef.current.has(item.id)) continue;
        processedQuickIdsRef.current.add(item.id);
      }
      const trimmed = item.text.trim();
      const customTitle = item.title?.trim() ?? "";
      const imagePaths = item.imagePaths ?? [];
      const audioPaths = item.audioPaths ?? [];

      if (item.openEditor) {
        setSettingsOpen(false);
        setAboutOpen(false);
        setTrashOpen(false);
        setCategoryBrowserOpen(false);
        setNoteMenu(null);
        setCategoryMenu(null);
        setNewNoteMenuOpen(false);
      }

      // v1.5.2：悬浮窗打开/编辑/追加已有笔记
      if (item.targetNoteId) {
        try {
          if (item.openEditor) {
            await saveCurrentNote();
          }
          let existing = await getNote(item.targetNoteId);
          const isPlainExisting = existing.kind === "plain";
          const hasEditPayload =
            item.updateMode !== "open" &&
            (Boolean(customTitle && customTitle !== existing.title) ||
              Boolean(trimmed) ||
              imagePaths.length > 0 ||
              audioPaths.length > 0);

          if (hasEditPayload) {
            const mediaSnippets: string[] = [];
            for (const rawPath of imagePaths) {
              try {
                const rel = await saveImageFromPath(existing.id, rawPath);
                if (rel) {
                  mediaSnippets.push(isPlainExisting ? mediaSnippet("image", rel) : `![](${rel})`);
                }
              } catch (err) {
                void logError(`悬浮窗图片入库失败(${rawPath}): ${getErrorMessage(err)}`);
              }
            }
            for (const rawPath of audioPaths) {
              try {
                const rel = await saveAudioFromPath(existing.id, rawPath);
                if (rel) {
                  mediaSnippets.push(
                    isPlainExisting
                      ? mediaSnippet("audio", rel)
                      : `<audio controls src="${rel}"></audio>`,
                  );
                }
              } catch (err) {
                void logError(`悬浮窗音频入库失败(${rawPath}): ${getErrorMessage(err)}`);
              }
            }

            let nextContent = existing.content;
            if (item.updateMode === "replace") {
              if (isPlainExisting) {
                const textHtml = trimmed ? quickTextToPlainHtml(trimmed) : "";
                const mediaHtml = mediaSnippets.join("");
                nextContent = mediaHtml
                  ? textHtml
                    ? `${textHtml}<div><br></div>${mediaHtml}<div><br></div>`
                    : `${mediaHtml}<div><br></div>`
                  : textHtml;
              } else {
                const mediaMd = mediaSnippets.join("\n\n");
                nextContent = mediaMd ? (trimmed ? `${trimmed}\n\n${mediaMd}` : mediaMd) : trimmed;
              }
            } else {
              // append 模式：无损保留原笔记已有图片/录音/格式，在末尾追加新文字与新媒体
              if (isPlainExisting) {
                const parts: string[] = [];
                if (existing.content.trim()) parts.push(existing.content);
                if (trimmed) parts.push(quickTextToPlainHtml(trimmed));
                if (mediaSnippets.length > 0) parts.push(mediaSnippets.join(""));
                nextContent = parts.join("<div><br></div>");
              } else {
                const parts: string[] = [];
                if (existing.content.trim()) parts.push(existing.content.trimEnd());
                if (trimmed) parts.push(trimmed);
                if (mediaSnippets.length > 0) parts.push(mediaSnippets.join("\n\n"));
                nextContent = parts.join("\n\n");
              }
            }

            existing = await updateNote(existing.id, {
              title: customTitle || existing.title,
              content: nextContent,
              category: existing.category,
              kind: existing.kind,
            });
          }

          replaceNoteMetadata(existing);
          if (item.openEditor || selectedIdRef.current === existing.id) {
            applyNote(existing);
            if (item.openEditor) {
              if (isMobile) setMobilePane("editor");
              requestAnimationFrame(() => {
                if (existing.kind === "plain") richEditorRef.current?.focus();
                else contentRef.current?.focus();
              });
            }
          }
        } catch (error) {
          showToast(getErrorMessage(error));
        }
        continue;
      }

      // 纯打开空白编辑器且当前正是一篇空白普通笔记：直接复用，避免垃圾空白笔记
      if (
        item.openEditor &&
        !customTitle &&
        !trimmed &&
        imagePaths.length === 0 &&
        audioPaths.length === 0 &&
        selectedIdRef.current &&
        !isExternalRef.current &&
        noteKindRef.current === "plain" &&
        !titleValueRef.current.trim() &&
        !contentValueRef.current.trim()
      ) {
        if (isMobile) setMobilePane("editor");
        requestAnimationFrame(() => richEditorRef.current?.focus());
        continue;
      }

      const firstLine = trimmed.split(/\r?\n/)[0]?.trim() ?? "";
      const noteTitle = customTitle || (firstLine ? firstLine.slice(0, 24) : "");
      try {
        if (item.openEditor) {
          await saveCurrentNote();
        }
        const initialHtml = trimmed ? quickTextToPlainHtml(trimmed) : "";
        let note = await createNote({
          title: noteTitle,
          content: initialHtml,
          category: "",
          kind: "plain",
        });

        if (imagePaths.length > 0 || audioPaths.length > 0) {
          const mediaFragments: string[] = [];
          for (const rawPath of imagePaths) {
            try {
              const rel = await saveImageFromPath(note.id, rawPath);
              if (rel) mediaFragments.push(mediaSnippet("image", rel));
            } catch (err) {
              void logError(`悬浮窗图片入库失败(${rawPath}): ${getErrorMessage(err)}`);
            }
          }
          for (const rawPath of audioPaths) {
            try {
              const rel = await saveAudioFromPath(note.id, rawPath);
              if (rel) mediaFragments.push(mediaSnippet("audio", rel));
            } catch (err) {
              void logError(`悬浮窗音频入库失败(${rawPath}): ${getErrorMessage(err)}`);
            }
          }
          if (mediaFragments.length > 0) {
            const mediaHtml = mediaFragments.join("");
            const combined = initialHtml
              ? `${mediaHtml}<div><br></div>${initialHtml}`
              : `${mediaHtml}<div><br></div>`;
            note = await updateNote(note.id, {
              title: note.title,
              content: combined,
              category: note.category,
              kind: "plain",
            });
          }
        }

        replaceNoteMetadata(note);
        if (item.openEditor) {
          applyNote(note);
          if (!noteTitle && !initialHtml && imagePaths.length === 0 && audioPaths.length === 0) {
            freshDraftNoteIdRef.current = note.id;
          }
          if (isMobile) setMobilePane("editor");
          requestAnimationFrame(() => richEditorRef.current?.focus());
        }
      } catch (error) {
        showToast(getErrorMessage(error));
      }
    }
  }, [applyNote, isMobile, replaceNoteMetadata, saveCurrentNote]);

  useEffect(() => {
    if (!isMobile) return;
    const host = window as Window & { __floralQuickCapture?: () => void };
    host.__floralQuickCapture = () => {
      void drainQuickCaptureQueue();
    };
    void drainQuickCaptureQueue();
    return () => {
      delete host.__floralQuickCapture;
    };
  }, [isMobile, drainQuickCaptureQueue]);

  /**
   * v1.4.1：Android 硬件返回键 / 侧滑返回手势统一入口。
   * 通过 ref 持有最新回调并常驻挂在 window.__floralBack，避免状态切换重渲染瞬间
   * 出现 window.__floralBack 被短暂 delete 导致误退回桌面的竞态。
   */
  const backHandlerRef = useRef<() => boolean>(() => false);
  const recordingGuardRef = useRef<{
    isRecording: boolean;
    getElapsedMs: () => number;
    cancel: () => void;
  }>({
    isRecording: false,
    getElapsedMs: () => 0,
    cancel: () => {},
  });
  backHandlerRef.current = () => {
    if (recordingGuardRef.current.isRecording) {
      if (recordingGuardRef.current.getElapsedMs() < 3000) {
        recordingGuardRef.current.cancel();
        showToast("已取消录音", "info");
      } else {
        showToast("正在录音中，请点击底部「完成」或「取消」", "info");
      }
      return true;
    }
    if (vaultModal) {
      setVaultModal(null);
      return true;
    }
    const backInterceptEvent = new Event("suji-back-intercept", { cancelable: true });
    window.dispatchEvent(backInterceptEvent);
    if (backInterceptEvent.defaultPrevented) return true;
    if (mobileActionSheetNoteId) {
      setMobileActionSheetNoteId(null);
      return true;
    }
    if (imageEditSession) {
      setImageEditSession(null);
      return true;
    }
    if (posterNote) {
      setPosterNote(null);
      return true;
    }
    if (historyDrawerSession) {
      setHistoryDrawerSession(null);
      return true;
    }
    if (quickTagNoteId) {
      setQuickTagNoteId(null);
      return true;
    }
    if (lightboxSession) {
      setLightboxSession(null);
      return true;
    }
    if (commandPaletteOpen) {
      setCommandPaletteOpen(false);
      return true;
    }
    if (mdSlashMenu) {
      setMdSlashMenu(null);
      return true;
    }
    if (syncPopoverOpen) {
      setSyncPopoverOpen(false);
      return true;
    }
    if (mobileEditorMoreOpen) {
      setMobileEditorMoreOpen(false);
      return true;
    }
    if (mobileMoveCategoryNoteId) {
      setMobileMoveCategoryNoteId(null);
      return true;
    }
    if (mobileFabMenuOpen) {
      setMobileFabMenuOpen(false);
      return true;
    }
    if (swipedNoteId) {
      setSwipedNoteId(null);
      return true;
    }
    if (noteMenu) {
      setNoteMenu(null);
      return true;
    }
    if (categoryMenu) {
      setCategoryMenu(null);
      return true;
    }
    if (newNoteMenuOpen) {
      setNewNoteMenuOpen(false);
      return true;
    }
    if (deleteConfirm) {
      setDeleteConfirm(false);
      return true;
    }
    const blurActive = () => {
      if (document.activeElement instanceof HTMLElement) {
        document.activeElement.blur();
      }
    };
    if (settingsOpen) {
      blurActive();
      setSettingsOpen(false);
      return true;
    }
    if (aboutOpen) {
      blurActive();
      setAboutOpen(false);
      return true;
    }
    if (trashOpen) {
      blurActive();
      setTrashOpen(false);
      return true;
    }
    if (categoryBrowserOpen) {
      blurActive();
      setCategoryBrowserOpen(false);
      return true;
    }
    if (searchQuery) {
      setSearchQuery("");
      return true;
    }
    if (activeTags.length > 0) {
      setActiveTags([]);
      return true;
    }
    if (activeCategory) {
      setActiveCategory("");
      return true;
    }
    if (mobilePane === "editor") {
      returnToMobileList();
      return true;
    }
    if (vaultOpen) {
      handleToggleVaultRef.current();
      return true;
    }
    return false;
  };

  useEffect(() => {
    if (!isMobile) return;
    const host = window as Window & { __floralBack?: () => boolean };
    host.__floralBack = () => backHandlerRef.current();
    return () => {
      delete host.__floralBack;
    };
  }, [isMobile]);

  const openCategoryBrowser = () => {
    if (isMobile && document.activeElement instanceof HTMLElement) document.activeElement.blur();
    if (isMobile && mobilePane === "editor") {
      void discardEmptyFreshDraftIfNeeded(true);
    }
    setSettingsOpen(false);
    setAboutOpen(false);
    setTrashOpen(false);
    setCategoryBrowserOpen(true);
    if (isMobile) setMobilePane("list");
  };

  const openTrash = () => {
    if (isMobile && document.activeElement instanceof HTMLElement) document.activeElement.blur();
    if (isMobile && mobilePane === "editor") {
      void discardEmptyFreshDraftIfNeeded(true);
    }
    setSettingsOpen(false);
    setAboutOpen(false);
    setCategoryBrowserOpen(false);
    setTrashOpen(true);
    if (isMobile) setMobilePane("list");
  };

  const handleOpenSettings = async () => {
    if (isMobile && document.activeElement instanceof HTMLElement) document.activeElement.blur();
    setTrashOpen(false);
    setCategoryBrowserOpen(false);
    if (settingsOpen) {
      setSettingsOpen(false);
      return;
    }
    setSettingsOpen(true);
    setAboutOpen(false);
    if (settingsConfig) return;
    try {
      const config = await getConfig();
      setSettingsConfig(config);
      setSavedDataDir(config.dataDir);
      const nextDefaultView = normalizeViewMode(config.defaultViewMode);
      lastSavedDefaultViewModeRef.current = nextDefaultView;
      setViewMode(nextDefaultView);
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleMigrateDataDir = async () => {
    if (!settingsConfig) return;
    try {
      const dir = await chooseDataDirectory();
      if (!dir) return;
      const confirmed = window.confirm(
        t("settings.dataDir.confirmTarget", {
          dir,
          defaultValue:
            "确定将数据目录切换至「{{dir}}」吗？\n· 若该目录已有笔记库，将直接读取（不会覆盖原数据）；\n· 若为非空父目录，将在其下自动建立「素记」子文件夹存放数据。",
        }),
      );
      if (!confirmed) return;
      const savedConfig = await migrateDataDir(dir);
      setSettingsConfig(savedConfig);
      setSavedDataDir(savedConfig.dataDir);
      const loadedNotes = await refreshNotes();
      if (loadedNotes[0]) {
        await loadNote(loadedNotes[0].id);
      } else {
        clearCurrentNote();
      }
      showToast(
        `数据目录已切换至 ${savedConfig.dataDir}（若已开启局域网同步，重启素记后立即按新目录同步）`,
        "info",
      );
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const settingsSaveTimer = useRef<ReturnType<typeof setTimeout> | null>(null);

  const persistSettings = useCallback(
    (nextConfig: AppConfig) => {
      if (settingsSaveTimer.current) {
        clearTimeout(settingsSaveTimer.current);
      }
      settingsSaveTimer.current = setTimeout(async () => {
        const previousDataDir = savedDataDir ?? nextConfig.dataDir;
        const normalizedConfig = {
          ...nextConfig,
          defaultViewMode: normalizeViewMode(nextConfig.defaultViewMode),
          tileColor: normalizeTileColor(nextConfig.tileColor),
        };
        try {
          const savedConfig = await saveConfig(normalizedConfig);
          setSettingsConfig(savedConfig);
          setSavedDataDir(savedConfig.dataDir);
          const nextDefaultView = normalizeViewMode(savedConfig.defaultViewMode);
          // 仅当用户在设置中修改了「默认视图」时才同步切换当前视图，避免切黄金版心/纸色/字号时把预览页强行弹回分栏
          if (nextDefaultView !== lastSavedDefaultViewModeRef.current) {
            lastSavedDefaultViewModeRef.current = nextDefaultView;
            setViewMode(nextDefaultView);
          }

          if (savedConfig.dataDir !== previousDataDir) {
            const loadedNotes = await refreshNotes();
            const firstScoped = loadedNotes.find((n) =>
              vaultOpenRef.current ? n.privacy === "vault" : n.privacy !== "vault",
            );
            if (firstScoped) {
              await loadNote(firstScoped.id);
            } else {
              clearCurrentNote();
            }
          }
        } catch (error) {
          showToast(getErrorMessage(error));
        }
      }, 300);
    },
    [savedDataDir, refreshNotes, loadNote, clearCurrentNote],
  );

  const handleSettingsChange = useCallback(
    (nextConfig: AppConfig) => {
      setSettingsConfig(nextConfig);
      if (configEmitTimerRef.current) {
        clearTimeout(configEmitTimerRef.current);
      }
      configEmitTimerRef.current = setTimeout(() => {
        configEmitTimerRef.current = null;
        void emit("config-changed", nextConfig);
      }, 120);
      persistSettings(nextConfig);
    },
    [persistSettings],
  );

  useEffect(() => {
    return () => {
      if (configEmitTimerRef.current) {
        clearTimeout(configEmitTimerRef.current);
        configEmitTimerRef.current = null;
      }
      if (mdSelectionRafRef.current) {
        cancelAnimationFrame(mdSelectionRafRef.current);
        mdSelectionRafRef.current = 0;
      }
    };
  }, []);

  const handleQuickTriggerSync = useCallback(async () => {
    setSyncStatus((prev) => ({ ...prev, syncing: true }));
    try {
      const result = await triggerSync();
      setSyncStatus((prev) => ({
        ...prev,
        syncing: false,
        lastResult: result,
        lastAt: Date.now(),
      }));
      showToast(describeSyncResult(result), result.status === "failed" ? "error" : "info");
    } catch (error) {
      setSyncStatus((prev) => ({ ...prev, syncing: false }));
      showToast(getErrorMessage(error), "error");
    }
  }, []);

  const handleQuickSelectPaperTheme = useCallback(
    (paperTheme: PaperThemeId) => {
      const meta = getPaperThemeMeta(paperTheme);
      const nextMode = meta.mode;
      const paperTexture = settingsConfig?.paperTexture;
      const accentMode = settingsConfig?.accentMode;
      const monetTintPaper = settingsConfig?.monetTintPaper;
      applyTheme(nextMode, paperTheme, paperTexture, accentMode, monetTintPaper);
      watchSystemTheme(nextMode, paperTheme, paperTexture, accentMode, monetTintPaper);
      if (settingsConfig) {
        handleSettingsChange({
          ...settingsConfig,
          theme: nextMode,
          paperTheme,
        });
      } else {
        void getConfig()
          .then((cfg) =>
            handleSettingsChange({
              ...cfg,
              theme: meta.mode,
              paperTheme,
            }),
          )
          .catch(() => undefined);
      }
      showToast(`已切换纸色：${meta.name}（${meta.subtitle}）`, "info");
    },
    [handleSettingsChange, settingsConfig],
  );

  const handleToggleReadingWidth = useCallback(() => {
    const current: ReadingWidth = settingsConfig?.readingWidth === "full" ? "full" : "comfortable";
    const next: ReadingWidth = current === "comfortable" ? "full" : "comfortable";
    if (settingsConfig) {
      handleSettingsChange({ ...settingsConfig, readingWidth: next });
    } else {
      void getConfig()
        .then((cfg) => handleSettingsChange({ ...cfg, readingWidth: next }))
        .catch(() => undefined);
    }
    showToast(
      next === "comfortable" ? "已开启黄金阅读版心（760px 居中）" : "已切换为铺满窗口",
      "info",
    );
  }, [handleSettingsChange, settingsConfig]);

  const toggleListLayout = useCallback(() => {
    setListLayout((prev) => {
      const next = prev === "list" ? "wall" : "list";
      try {
        localStorage.setItem("floral-list-layout", next);
      } catch {
        // 忽略受限环境
      }
      return next;
    });
  }, []);

  const handleOpenHistoryForNote = useCallback(
    async (targetNoteId?: string, initialSnapshotId?: string) => {
      const targetId = targetNoteId ?? selectedIdRef.current;
      if (!targetId) return;
      if (targetNoteId) {
        setSettingsOpen(false);
      }
      if (targetId !== selectedIdRef.current) {
        await handleSelectNoteRef.current(targetId);
        if (selectedIdRef.current !== targetId) return;
      }
      setHistoryDrawerSession({
        noteId: targetId,
        initialSnapshotId: initialSnapshotId ?? null,
      });
    },
    [],
  );

  const handleSnapshotRestored = useCallback(
    (restored: Note) => {
      lastLocalSaveRef.current = { id: restored.id, updatedAt: restored.updatedAt };
      if (selectedIdRef.current === restored.id) {
        applyNote(restored);
        setSplitPreviewState({ id: restored.id, content: restored.content });
      }
      replaceNoteMetadata(restored);
      void refreshNotes();
    },
    [applyNote, refreshNotes, replaceNoteMetadata],
  );

  const handleOpenPosterForNote = useCallback(async (noteMeta?: NoteMetadata | null) => {
    const targetId = noteMeta?.id ?? selectedIdRef.current;
    if (!targetId) return;
    if (targetId === selectedIdRef.current) {
      setPosterNote({
        title: titleValueRef.current,
        content: contentValueRef.current,
        kind: noteKindRef.current === "plain" ? "plain" : "markdown",
        category: selectedNoteRef.current?.category ?? "",
        tags: selectedNoteRef.current?.tags ?? [],
        updatedAt: selectedNoteRef.current?.updatedAt,
        wordCount: countNoteChars(contentValueRef.current),
      });
      return;
    }
    try {
      const full = await getNote(targetId);
      setPosterNote({
        title: full.title,
        content: full.content,
        kind: full.kind === "plain" ? "plain" : "markdown",
        category: full.category,
        tags: full.tags ?? [],
        updatedAt: full.updatedAt,
        wordCount: full.wordCount,
      });
    } catch (error) {
      showToast(getErrorMessage(error), "error");
    }
  }, []);

  const handleQuickExportBackup = useCallback(async () => {
    try {
      const res = await exportFullBackup(isMobile);
      if (!res) return;
      showToast(
        `备份完成（共 ${res.fileCount} 个文件，${formatByteSize(res.archiveBytes)}）`,
        "info",
      );
    } catch (error) {
      showToast(getErrorMessage(error), "error");
    }
  }, [isMobile]);

  const useGoldenMeasure =
    !isMobile &&
    renderMode !== "split" &&
    (settingsConfig?.readingWidth ?? "comfortable") === "comfortable";

  const handleMigrateDataDirRef = useRef(handleMigrateDataDir);
  handleMigrateDataDirRef.current = handleMigrateDataDir;
  const onSettingsMigrateDataDir = useCallback(() => {
    void handleMigrateDataDirRef.current();
  }, []);

  const handleCloseSettings = useCallback(() => {
    setSettingsOpen(false);
  }, []);

  const handleOpenAbout = useCallback(() => {
    if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
    setTrashOpen(false);
    setCategoryBrowserOpen(false);
    setAboutOpen((open) => {
      const nextOpen = !open;
      if (nextOpen) {
        setSettingsOpen(false);
        setAboutUpdateReminder((current) => dismissAboutUpdateReminderText(current));
      }
      return nextOpen;
    });
  }, []);

  const handleCloseAbout = useCallback(() => {
    setAboutOpen(false);
  }, []);

  const handleCloseSubpageOverlay = useCallback(() => {
    setTrashOpen(false);
    setCategoryBrowserOpen(false);
  }, []);

  useMobileSwipeBack({
    enabled: isMobile && visibleSidePanel === "about",
    panelRef: aboutSwipeRef,
    onClose: handleCloseAbout,
  });
  useMobileSwipeBack({
    enabled: isMobile && visibleSidePanel === "settings",
    panelRef: settingsSwipeRef,
    onClose: handleCloseSettings,
  });
  useMobileSwipeBack({
    enabled: isMobile && visibleSubpage !== null && mountedSubpage === visibleSubpage,
    panelRef: subpageOverlayRef,
    onClose: handleCloseSubpageOverlay,
  });

  const handleImportNote = async () => {
    try {
      const discarded = await discardEmptyFreshDraftIfNeeded(false);
      if (!discarded) {
        const saved = await saveCurrentNote();
        if (!saved) return;
      }

      const note = await importMarkdownNote(activeCategory);
      if (!note) return;

      replaceNoteMetadata(note);
      applyNote(note);
      if (isMobile) {
        resetMobileViewModeToDefault();
        setMobilePane("editor");
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleSelectNote = async (id: string) => {
    setNewNoteMenuOpen(false);
    setMobileFabMenuOpen(false);
    setMobileEditorMoreOpen(false);
    setSwipedNoteId(null);
    setDeleteConfirm(false);
    if (id === selectedId) {
      if (isMobile) {
        resetMobileViewModeToDefault();
        setMobilePane("editor");
      }
      return;
    }
    ++noteSwitchEpochRef.current;
    // 若上一篇是刚新建且完全空白的草稿，直接静默丢弃；否则排队落盘
    const discarded = await discardEmptyFreshDraftIfNeeded(false);
    if (!discarded) {
      await saveCurrentNote();
    }

    setIsLoading(true);
    try {
      // v2.2.0：先读完目标笔记，再在同一 React 渲染批次中同步切到编辑页并挂载新笔记，
      // 彻底根治「打开新笔记第一帧一定闪现上一篇视觉残留」的问题。
      await loadNote(id, () => {
        if (isMobile) {
          resetMobileViewModeToDefault();
          setMobilePane("editor");
        }
      });
    } catch (error) {
      showToast(getErrorMessage(error));
    } finally {
      setIsLoading(false);
    }
  };

  const handleSelectExternalFile = async (id: string) => {
    setNewNoteMenuOpen(false);
    setMobileEditorMoreOpen(false);
    if (id === selectedId) {
      if (isMobile) {
        resetMobileViewModeToDefault();
        setMobilePane("editor");
      }
      return;
    }
    setDeleteConfirm(false);
    const discarded = await discardEmptyFreshDraftIfNeeded(false);
    if (!discarded) {
      await saveCurrentNote();
    }

    const file = externalFiles.find((f) => f.id === id);
    if (!file) return;

    setIsLoading(true);
    const epoch = loadEpoch.bump();
    try {
      const [fileContent, mtime] = await Promise.all([
        readExternalFile(file.filePath),
        getFileModifiedTime(file.filePath),
      ]);
      if (!loadEpoch.isCurrent(epoch)) return;
      selectedIdRef.current = id;
      titleValueRef.current = file.title;
      contentValueRef.current = fileContent;
      saveStateRef.current = "saved";
      setSelectedId(id);
      setTitle(file.title);
      setContent(fileContent);
      setSaveState("saved");
      setNoteTransitionKey((k) => k + 1);
      externalFileMtimeRef.current = mtime;
      if (isMobile) {
        resetMobileViewModeToDefault();
        setMobilePane("editor");
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    } finally {
      setIsLoading(false);
    }
  };

  const handleRemoveExternalFile = async (id: string) => {
    if (selectedId === id && saveState === "dirty") {
      const shouldSave = window.confirm(
        t("main.confirm.unsavedExternalFile", {
          title: title || t("common.untitledFile", { defaultValue: "未命名文件" }),
          defaultValue: "「{{title}}」有未保存的更改，是否保存到原文件？",
        }),
      );
      if (shouldSave) {
        const saved = await saveCurrentNote();
        if (!saved) return;
      }
    }
    setExternalFiles((current) => current.filter((f) => f.id !== id));
    if (selectedId === id) {
      clearCurrentNote();
    }
  };

  const handleDeleteNote = async (noteId = selectedId) => {
    if (!noteId) return;

    setDeleteConfirm(false);
    setMobileEditorMoreOpen(false);
    try {
      await deleteNote(noteId);
      const remaining = await refreshNotes();
      if (noteId === selectedId && isMobile) {
        setMobilePane("list");
      }
      const nextScoped = remaining.find((n) =>
        vaultOpenRef.current ? n.privacy === "vault" : n.privacy !== "vault",
      );
      if (noteId === selectedId && nextScoped) {
        await loadNote(nextScoped.id);
      } else if (noteId === selectedId) {
        clearCurrentNote();
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleOpenNoteMenu = useCallback(
    (event: MouseEvent<HTMLElement>, noteId: string) => {
      event.preventDefault();
      event.stopPropagation();

      if (isMobile) {
        setSwipedNoteId(null);
        setMobileActionSheetNoteId(noteId);
        return;
      }

      setNoteMenuClosing(false);
      setNoteMenu({
        x: event.clientX,
        y: event.clientY,
        noteId,
      });
    },
    [isMobile],
  );

  const handleExportNote = async (note: NoteMetadata) => {
    try {
      if (note.id === selectedId) {
        const saved = await saveCurrentNote();
        if (!saved) return;
      }

      await exportMarkdownNote({
        id: note.id,
        title: note.id === selectedId ? title : note.title,
      });
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleTogglePin = useCallback(
    async (noteId: string) => {
      setSwipedNoteId(null);
      try {
        const updated = await togglePinNote(noteId);
        setNotes((current) => {
          const rest = current.filter((item) => item.id !== updated.id);
          return [updated, ...rest].sort((left, right) => {
            const pinDiff = Number(Boolean(right.pinned)) - Number(Boolean(left.pinned));
            if (pinDiff !== 0) return pinDiff;
            return right.updatedAt.localeCompare(left.updatedAt);
          });
        });
        showToast(
          updated.pinned
            ? t("main.pinned.pinnedToast", { defaultValue: "已置顶笔记" })
            : t("main.pinned.unpinnedToast", { defaultValue: "已取消置顶" }),
          "info",
        );
      } catch (error) {
        showToast(getErrorMessage(error), "error");
      }
    },
    [t],
  );

  const handleToggleTagFilter = useCallback((tag: string, forceMulti: boolean) => {
    const key = tag.toLowerCase();
    setActiveTags((prev) => {
      const exists = prev.some((t) => t.toLowerCase() === key);
      if (forceMulti) {
        return exists ? prev.filter((t) => t.toLowerCase() !== key) : [...prev, tag];
      }
      if (prev.length === 1 && exists) {
        return [];
      }
      return [tag];
    });
  }, []);

  const handleSetNoteTags = useCallback(async (noteId: string, nextTags: string[]) => {
    const normalized = normalizeTagList(nextTags);
    setNotes((current) =>
      current.map((item) => (item.id === noteId ? { ...item, tags: normalized } : item)),
    );
    try {
      const updated = await setNoteTags(noteId, normalized);
      setNotes((current) =>
        current.map((item) => (item.id === updated.id ? { ...item, ...updated } : item)),
      );
    } catch (error) {
      showToast(getErrorMessage(error), "error");
    }
  }, []);

  const handleTogglePinTag = useCallback(
    async (tag: string) => {
      const wasPinned = pinnedTags.some((item) => item.toLowerCase() === tag.toLowerCase());
      const next = togglePinnedTagList(pinnedTags, tag);
      setPinnedTagsState(next);
      try {
        const persisted = await setPinnedTags(next, vaultOpen);
        setPinnedTagsState(persisted);
        showToast(
          wasPinned
            ? t("tags.toastUnpinned", { tag, defaultValue: `已取消置顶「#${tag}」` })
            : t("tags.toastPinned", { tag, defaultValue: `已置顶印签「#${tag}」` }),
          "info",
        );
      } catch (error) {
        setPinnedTagsState(pinnedTags);
        showToast(
          t("tags.actionFailed", {
            reason: getErrorMessage(error),
            defaultValue: `印签操作失败：${getErrorMessage(error)}`,
          }),
          "error",
        );
      }
    },
    [pinnedTags, vaultOpen, t],
  );

  const handleMovePinnedTag = useCallback(
    async (tag: string, delta: -1 | 1) => {
      const next = movePinnedTag(pinnedTags, tag, delta);
      if (next.length === pinnedTags.length && next.every((v, i) => v === pinnedTags[i])) {
        return;
      }
      setPinnedTagsState(next);
      try {
        const persisted = await setPinnedTags(next, vaultOpen);
        setPinnedTagsState(persisted);
      } catch (error) {
        setPinnedTagsState(pinnedTags);
        showToast(
          t("tags.actionFailed", {
            reason: getErrorMessage(error),
            defaultValue: `印签操作失败：${getErrorMessage(error)}`,
          }),
          "error",
        );
      }
    },
    [pinnedTags, vaultOpen, t],
  );

  const handleConfirmRenameTag = useCallback(
    async (oldTag: string, newTag: string, includeChildren: boolean, isMerge: boolean) => {
      try {
        const result = await renameGlobalTag(oldTag, newTag, includeChildren, vaultOpen);
        setPinnedTagsState(result.pinnedTags);
        setActiveTags((prev) => remapActiveTagsAfterRename(prev, oldTag, newTag, includeChildren));
        await refreshNotes();
        showToast(
          isMerge
            ? t("tags.toastMerged", {
                tag: newTag,
                count: result.affectedNotes,
                defaultValue: `已合并到「#${newTag}」（更新 ${result.affectedNotes} 篇）`,
              })
            : t("tags.toastRenamed", {
                tag: newTag,
                count: result.affectedNotes,
                defaultValue: `已重命名为「#${newTag}」（更新 ${result.affectedNotes} 篇）`,
              }),
          "info",
        );
      } catch (error) {
        showToast(
          t("tags.actionFailed", {
            reason: getErrorMessage(error),
            defaultValue: `印签操作失败：${getErrorMessage(error)}`,
          }),
          "error",
        );
      }
    },
    [vaultOpen, refreshNotes, t],
  );

  const handleConfirmDeleteTag = useCallback(
    async (tag: string, includeChildren: boolean) => {
      try {
        const result = await deleteGlobalTag(tag, includeChildren, vaultOpen);
        setPinnedTagsState(result.pinnedTags);
        setActiveTags((prev) => remapActiveTagsAfterDelete(prev, tag, includeChildren));
        await refreshNotes();
        showToast(
          t("tags.toastDeleted", {
            tag,
            count: result.affectedNotes,
            defaultValue: `已移除印签「#${tag}」（更新 ${result.affectedNotes} 篇）`,
          }),
          "info",
        );
      } catch (error) {
        showToast(
          t("tags.actionFailed", {
            reason: getErrorMessage(error),
            defaultValue: `印签操作失败：${getErrorMessage(error)}`,
          }),
          "error",
        );
      }
    },
    [vaultOpen, refreshNotes, t],
  );

  const triggerLogoRipple = useCallback(() => {
    setLogoRipple(false);
    if (logoRippleTimerRef.current !== null) {
      window.clearTimeout(logoRippleTimerRef.current);
    }
    requestAnimationFrame(() => {
      setLogoRipple(true);
      logoRippleTimerRef.current = window.setTimeout(() => {
        logoRippleTimerRef.current = null;
        setLogoRipple(false);
      }, 620);
    });
  }, []);

  const enterVaultUnlocked = useCallback(
    (afterUnlock?: () => void) => {
      setVaultModal(null);
      setVaultOpen(true);
      setActiveCategory("");
      setActiveTags([]);
      setSearchQuery("");
      setSettingsOpen(false);
      setAboutOpen(false);
      setTrashOpen(false);
      setCategoryBrowserOpen(false);
      setCommandPaletteOpen(false);
      if (isMobile) {
        setMobilePane("list");
      } else {
        const firstVault = notesRef.current.find((n) => n.privacy === "vault");
        if (firstVault) {
          void loadNote(firstVault.id);
        } else {
          clearCurrentNote();
        }
      }
      showToast("私密暗匣已开启 · 切后台自动落锁", "info");
      afterUnlock?.();
    },
    [clearCurrentNote, isMobile, loadNote],
  );

  const handleLockVault = useCallback(
    (silent = false) => {
      if (!vaultOpenRef.current) return;
      void discardEmptyFreshDraftIfNeeded(false).then((discarded) => {
        if (!discarded) {
          void saveCurrentNote();
        }
      });
      setVaultOpen(false);
      setActiveCategory("");
      setActiveTags([]);
      setSearchQuery("");
      setNoteMenu(null);
      setMobileEditorMoreOpen(false);
      setCommandPaletteOpen(false);
      if (selectedNoteRef.current?.privacy === "vault") {
        clearCurrentNote();
        if (isMobile) {
          setMobilePane("list");
        } else {
          const firstNormal = notesRef.current.find((n) => n.privacy !== "vault");
          if (firstNormal) {
            void loadNote(firstNormal.id);
          }
        }
      }
      if (!silent) {
        showToast("暗匣已落锁", "info");
      }
    },
    [clearCurrentNote, discardEmptyFreshDraftIfNeeded, isMobile, loadNote, saveCurrentNote],
  );

  const handleRequestOpenVault = useCallback(async () => {
    if (vaultOpenRef.current) {
      handleLockVault(false);
      return;
    }
    const pinHash = settingsConfigRef.current?.vaultPinHash ?? "";
    if (!pinHash) {
      pendingVaultActionRef.current = () => enterVaultUnlocked();
      setVaultModal({
        mode: "setup",
        contextHint: "首次开启私密暗匣，请先设置 4–6 位独立 PIN 码",
      });
      return;
    }
    if (isMobile && isNativeBiometricAvailable()) {
      const res = await requestNativeBiometricAuth("开启素记暗匣", "验证指纹或面容以进入私密暗匣");
      if (res.ok) {
        triggerNativeHaptic("confirm");
        enterVaultUnlocked();
        return;
      }
      if (res.reason === "user_cancelled") {
        return;
      }
    }
    setVaultModal({ mode: "unlock" });
  }, [enterVaultUnlocked, handleLockVault, isMobile]);

  handleToggleVaultRef.current = () => {
    void handleRequestOpenVault();
  };

  const handleRequestSetupOrChangePin = useCallback(() => {
    pendingVaultActionRef.current = null;
    const hasPin = Boolean(settingsConfigRef.current?.vaultPinHash);
    setVaultModal({ mode: hasPin ? "change" : "setup" });
  }, []);

  const handleSaveVaultPinHash = useCallback(
    (nextHash: string) => {
      const currentCfg = settingsConfigRef.current;
      if (currentCfg) {
        handleSettingsChange({ ...currentCfg, vaultPinHash: nextHash });
      } else {
        void getConfig()
          .then((cfg) => handleSettingsChange({ ...cfg, vaultPinHash: nextHash }))
          .catch(() => undefined);
      }
      const hadPin = Boolean(currentCfg?.vaultPinHash);
      setVaultModal(null);
      showToast(hadPin ? "暗匣 PIN 码已更新" : "暗匣 PIN 码已设置", "info");
      const pending = pendingVaultActionRef.current;
      pendingVaultActionRef.current = null;
      pending?.();
    },
    [handleSettingsChange],
  );

  const applyNotePrivacy = useCallback(
    async (noteId: string, nextPrivacy: NotePrivacy) => {
      try {
        if (noteId === selectedIdRef.current) {
          await saveCurrentNote();
        }
        const updated = await setNotePrivacy(noteId, nextPrivacy);
        replaceNoteMetadata(updated);

        if (nextPrivacy === "vault" && !vaultOpenRef.current) {
          if (noteId === selectedIdRef.current) {
            clearCurrentNote();
            if (isMobile) {
              setMobilePane("list");
            } else {
              const nextNormal = notesRef.current.find(
                (n) => n.id !== noteId && n.privacy !== "vault",
              );
              if (nextNormal) void loadNote(nextNormal.id);
            }
          }
          showToast("已移入私密暗匣（主列表已彻底隐藏）", "info");
        } else if (nextPrivacy === "" && vaultOpenRef.current) {
          if (noteId === selectedIdRef.current) {
            clearCurrentNote();
            if (isMobile) {
              setMobilePane("list");
            } else {
              const nextVault = notesRef.current.find(
                (n) => n.id !== noteId && n.privacy === "vault",
              );
              if (nextVault) void loadNote(nextVault.id);
            }
          }
          showToast("已移出暗匣，回到常规列表", "info");
        } else if (nextPrivacy === "masked") {
          showToast("已开启防窥模式（列表隐藏正文与封面）", "info");
        } else {
          showToast("已取消私密防窥", "info");
        }
      } catch (error) {
        showToast(getErrorMessage(error), "error");
      }
    },
    [clearCurrentNote, isMobile, loadNote, replaceNoteMetadata, saveCurrentNote],
  );

  const handleSetNotePrivacy = useCallback(
    (noteId: string, nextPrivacy: NotePrivacy) => {
      if (nextPrivacy === "vault" && !settingsConfigRef.current?.vaultPinHash) {
        pendingVaultActionRef.current = () => {
          void applyNotePrivacy(noteId, "vault");
        };
        setVaultModal({
          mode: "setup",
          contextHint: "首次将笔记移入暗匣，请先设置 4–6 位独立 PIN 码",
        });
        return;
      }
      void applyNotePrivacy(noteId, nextPrivacy);
    },
    [applyNotePrivacy],
  );

  /** v3.1.0：暗匣视觉氛围（data-vault-mode）、Android FLAG_SECURE 防截屏与切后台自动落锁。 */
  useEffect(() => {
    const root = document.documentElement;
    if (vaultOpen) {
      root.dataset.vaultMode = "open";
    } else {
      delete root.dataset.vaultMode;
    }
    return () => {
      delete root.dataset.vaultMode;
    };
  }, [vaultOpen]);

  useEffect(() => {
    if (!isMobile) return;
    const isPrivateActive =
      vaultOpen ||
      (mobilePane === "editor" &&
        (selectedNote?.privacy === "vault" || selectedNote?.privacy === "masked"));
    setNativeSecureScreen(isPrivateActive);
    return () => {
      setNativeSecureScreen(false);
    };
  }, [isMobile, vaultOpen, mobilePane, selectedNote?.privacy]);

  useEffect(() => {
    const onBackground = () => {
      if (vaultOpenRef.current) {
        handleLockVault(true);
      }
    };
    const onVisibility = () => {
      if (document.hidden && vaultOpenRef.current) {
        handleLockVault(true);
      }
    };
    window.addEventListener("suji-app-background", onBackground);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("suji-app-background", onBackground);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [handleLockVault]);

  const handleNoteMenuAction = (action: NoteContextMenuAction) => {
    const note = noteMenuTarget;
    if (!note) return;

    if (action === "pin") {
      setNoteMenuClosing(true);
      void handleTogglePin(note.id);
      return;
    }

    if (action === "mask") {
      setNoteMenuClosing(true);
      handleSetNotePrivacy(note.id, note.privacy === "masked" ? "" : "masked");
      return;
    }

    if (action === "vault") {
      setNoteMenuClosing(true);
      handleSetNotePrivacy(note.id, note.privacy === "vault" ? "" : "vault");
      return;
    }

    if (action === "tags") {
      setNoteMenuClosing(true);
      setQuickTagNoteId(note.id);
      return;
    }

    if (action === "poster") {
      setNoteMenuClosing(true);
      void handleOpenPosterForNote(note);
      return;
    }

    if (action === "history") {
      setNoteMenuClosing(true);
      void handleOpenHistoryForNote(note.id);
      return;
    }

    if (action === "export") {
      setNoteMenuClosing(true);
      void handleExportNote(note);
      return;
    }

    if (action === "move") {
      setNoteMenuMode("move");
      return;
    }

    setNoteMenuClosing(true);
    void handleDeleteNote(note.id);
  };

  const handleMoveNote = async (noteId: string, targetCategory: string) => {
    setNoteMenuClosing(true);
    setMobileMoveCategoryNoteId(null);
    setSwipedNoteId(null);
    try {
      await moveNoteCategory(noteId, targetCategory);
      await refreshNotes();
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleCreateCategory = async () => {
    const name = categoryInputValue.trim().replace(/^\/+|\/+$/g, "");
    if (!name) {
      setShowCategoryInput(false);
      return;
    }
    try {
      await createCategory(name);
      await refreshNotes();
      setCollapsedCategories((prev) => {
        const next = new Set(prev);
        for (const ancestor of categoryAncestors(name)) next.delete(ancestor);
        return next;
      });
      setShowCategoryInput(false);
      setCategoryInputValue("");
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleCreateSubcategory = async (parentPath: string) => {
    const childName = subcategoryInputValue.trim().replace(/^\/+|\/+$/g, "");
    if (!childName) {
      setCreatingSubcategoryParent(null);
      setSubcategoryInputValue("");
      return;
    }
    const fullPath = `${parentPath}/${childName}`;
    try {
      await createCategory(fullPath);
      await refreshNotes();
      setCollapsedCategories((prev) => {
        const next = new Set(prev);
        for (const ancestor of categoryAncestors(fullPath)) next.delete(ancestor);
        return next;
      });
      setCreatingSubcategoryParent(null);
      setSubcategoryInputValue("");
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const toggleAllCategories = () => {
    if (allCategoriesExpanded) {
      setCollapsedCategories(new Set(allSidebarCategoryPaths));
    } else {
      setCollapsedCategories(new Set());
    }
  };

  const handleRenameCategory = async (oldName: string) => {
    const newName = renameCategoryValue.trim();
    if (!newName || newName === oldName) {
      setRenamingCategory(null);
      return;
    }

    try {
      await renameCategory(oldName, newName);
      await refreshNotes();
      const childPrefix = `${oldName}/`;
      setActiveCategory((current) => {
        if (current === oldName) return newName;
        if (current.startsWith(childPrefix))
          return `${newName}/${current.slice(childPrefix.length)}`;
        return current;
      });
      setCollapsedCategories((prev) => {
        const next = new Set<string>();
        for (const cat of prev) {
          if (cat === oldName) next.add(newName);
          else if (cat.startsWith(childPrefix))
            next.add(`${newName}/${cat.slice(childPrefix.length)}`);
          else next.add(cat);
        }
        return next;
      });
      setRenamingCategory(null);
      setRenameCategoryValue("");
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleDeleteCategory = async (name: string) => {
    try {
      await deleteCategory(name);
      await refreshNotes();
      if (activeCategory === name || activeCategory.startsWith(`${name}/`)) {
        setActiveCategory("");
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const toggleCategoryCollapse = useCallback((category: string) => {
    setCollapsedCategories((prev) => {
      const next = new Set(prev);
      if (next.has(category)) {
        next.delete(category);
      } else {
        next.add(category);
      }
      return next;
    });
  }, []);

  const markDirty = useCallback(() => {
    // 用 ref 判断：在空白态直接插图/录音自动新建笔记时，applyNote 已更新 ref，
    // 但当前异步帧内 selectedId state 尚未重渲染，读旧闭包会漏标 dirty 导致不自动保存。
    if (!selectedIdRef.current) return;
    saveStateRef.current = "dirty";
    setSaveState("dirty");
  }, []);

  /** v1.6.0：点击图片先打开高清缩放灯箱，支持双指/滚轮缩放与多图切换，再按需一键进标注编辑器。 */
  const handleOpenImageLightbox = useCallback((clickedSrc: string) => {
    const extracted = extractAllImageSrcs(contentValueRef.current);
    const images = extracted.length > 0 ? [...extracted] : [clickedSrc];
    let index = images.indexOf(clickedSrc);
    if (index < 0) {
      images.push(clickedSrc);
      index = images.length - 1;
    }
    setLightboxSession({ images, index });
  }, []);

  /**
   * v1.8.1（响应 11.29g #4）：移动端统一双指手势分发器。
   * - 通过两指位移向量同向/反向与间距变化精确区分「双指平行左/右滑返回」与「双指捏合缩放」：
   *   1) 双指间距变化 ≥ 16px（或两指反向移动且间距变化 ≥ 12px）→ 立即锁定为「捏合缩放」：
   *      - 若手指落在图片上 → 直接唤起高清图片灯箱（1×~5× 自由双指缩放）
   *      - 若手指落在正文上 → 实时平滑缩放笔记字号（11px ~ 28px），显示悬浮字号胶囊，松手后落盘保存
   *   2) 普通笔记或 Markdown 编辑模式下，两指同向水平滑行（dx0 * dx1 > 0 且间距变化 ≤ 18px）→ 锁定为「双指滑出返回」：
   *      - 1:1 GPU 跟手滑出；退出时先透明隐藏再切列表并延后清样式，彻底消除 1 帧闪烁/刷新感。
   */
  useEffect(() => {
    if (!isMobile || mobilePane !== "editor" || isExternal) return;
    const editorPane = editorPaneRef.current;
    if (!editorPane) return;

    const allowTwoFingerSwipe = noteKind === "plain" || renderMode === "edit";

    let active = false;
    let animating = false;
    let mode: "none" | "swipe" | "pinch-text" | "pinch-image" | "ignore" = "none";
    let startX0 = 0;
    let startY0 = 0;
    let startX1 = 0;
    let startY1 = 0;
    let startMidX = 0;
    let startMidY = 0;
    let startDist = 0;
    let lastMidX = 0;
    let startTime = 0;
    let startFontSize = 14;
    let lastAppliedFontSize = 14;
    let pinchImgSrc: string | null = null;
    let finishTimer: number | null = null;

    const showPinchBadge = (size: number) => {
      setPinchZoomBadge(size);
      if (pinchBadgeTimerRef.current) clearTimeout(pinchBadgeTimerRef.current);
      pinchBadgeTimerRef.current = setTimeout(() => {
        setPinchZoomBadge(null);
      }, 900);
    };

    const clearStyles = () => {
      const root = mobileRootRef.current;
      const sidebar = sidebarRef.current;
      root?.removeAttribute("data-swiping-back");
      editorPane.style.transition = "";
      editorPane.style.transform = "";
      editorPane.style.opacity = "";
      if (sidebar) {
        sidebar.style.transition = "";
        sidebar.style.transform = "";
        sidebar.style.opacity = "";
      }
      clearSwipeTitlebarStyles();
    };

    const findImageSrc = (touch: Touch): string | null => {
      const el = (touch.target as HTMLElement | null)?.closest?.("img") as HTMLImageElement | null;
      if (!el) return null;
      return (
        el.getAttribute("data-floral-raw-src") ||
        el.getAttribute("data-floral-image") ||
        el.getAttribute("src") ||
        null
      );
    };

    const onTouchStart = (event: globalThis.TouchEvent) => {
      if (animating || event.touches.length !== 2) return;
      const t0 = event.touches[0];
      const t1 = event.touches[1];
      active = true;
      mode = "none";
      startX0 = t0.clientX;
      startY0 = t0.clientY;
      startX1 = t1.clientX;
      startY1 = t1.clientY;
      startMidX = (t0.clientX + t1.clientX) / 2;
      startMidY = (t0.clientY + t1.clientY) / 2;
      startDist = Math.max(12, Math.hypot(t0.clientX - t1.clientX, t0.clientY - t1.clientY));
      lastMidX = startMidX;
      startTime = performance.now();
      startFontSize = settingsConfigRef.current?.fontSize ?? 14;
      lastAppliedFontSize = startFontSize;
      pinchImgSrc = findImageSrc(t0) || findImageSrc(t1);
    };

    const onTouchMove = (event: globalThis.TouchEvent) => {
      if (!active || animating || event.touches.length !== 2) return;
      const t0 = event.touches[0];
      const t1 = event.touches[1];
      const dx0 = t0.clientX - startX0;
      const dx1 = t1.clientX - startX1;
      const dy0 = t0.clientY - startY0;
      const dy1 = t1.clientY - startY1;
      const midX = (t0.clientX + t1.clientX) / 2;
      const midY = (t0.clientY + t1.clientY) / 2;
      const dist = Math.hypot(t0.clientX - t1.clientX, t0.clientY - t1.clientY);
      const distDelta = dist - startDist;
      const midDx = midX - startMidX;
      const midDy = midY - startMidY;

      if (mode === "none") {
        // 双指移动期间先阻止浏览器默认捏合行为，确保 WebView 绝不接管成整页缩放
        if (Math.abs(distDelta) >= 6) {
          event.preventDefault();
        }
        const fingersOpposite = dx0 * dx1 < -16 || dy0 * dy1 < -16;
        if (Math.abs(distDelta) >= 16 || (fingersOpposite && Math.abs(distDelta) >= 12)) {
          if (pinchImgSrc && distDelta > 0) {
            mode = "pinch-image";
            event.preventDefault();
            handleOpenImageLightbox(pinchImgSrc);
            active = false;
            return;
          }
          mode = "pinch-text";
        } else if (
          allowTwoFingerSwipe &&
          dx0 * dx1 > 0 &&
          Math.abs(distDelta) <= 18 &&
          Math.abs(midDx) >= 12 &&
          Math.abs(midDx) >= Math.abs(midDy) * 1.15
        ) {
          mode = "swipe";
          mobileRootRef.current?.setAttribute("data-swiping-back", "true");
          (document.activeElement as HTMLElement | null)?.blur?.();
          setMobileEditorMoreOpen(false);
          setSyncPopoverOpen(false);
          window.dispatchEvent(new Event("suji-dismiss-floating-menus"));
        } else if (
          Math.abs(midDy) >= 18 &&
          Math.abs(midDy) > Math.abs(midDx) * 1.3 &&
          Math.abs(distDelta) < 12
        ) {
          mode = "ignore";
          return;
        } else {
          return;
        }
      }

      if (mode === "pinch-text") {
        event.preventDefault();
        // v1.9.0：对称线性阻尼控制（每拉动约 26px 顺滑调整 1px 字号），放大与缩小一样线性可控
        const deltaPx = Math.round(distDelta / 26);
        const nextSize = Math.max(11, Math.min(28, startFontSize + deltaPx));
        if (nextSize !== lastAppliedFontSize) {
          lastAppliedFontSize = nextSize;
          setSettingsConfig((prev) => (prev ? { ...prev, fontSize: nextSize } : prev));
        }
        showPinchBadge(lastAppliedFontSize);
        return;
      }

      if (mode !== "swipe") return;
      event.preventDefault();
      lastMidX = midX;

      const width = editorPane.offsetWidth || window.innerWidth || 390;
      const progress = Math.min(1, Math.abs(midDx) / width);
      editorPane.style.transition = "none";
      editorPane.style.transform = `translate3d(${midDx}px, 0, 0)`;
      editorPane.style.opacity = String(1 - 0.08 * progress);

      const sidebar = sidebarRef.current;
      if (sidebar) {
        sidebar.style.transition = "none";
        sidebar.style.transform = `scale(${0.965 + 0.035 * progress})`;
        sidebar.style.opacity = String(0.72 + 0.28 * progress);
      }
      applySwipeTitlebarProgress(progress);
    };

    const finishGesture = (event: globalThis.TouchEvent) => {
      if (!active) return;
      if (event.touches.length >= 2) return;
      const finishedMode = mode;
      active = false;
      mode = "none";

      if (finishedMode === "pinch-text") {
        if (lastAppliedFontSize !== startFontSize && settingsConfigRef.current) {
          persistSettings({ ...settingsConfigRef.current, fontSize: lastAppliedFontSize });
        }
        return;
      }

      if (finishedMode !== "swipe") return;

      const dx = lastMidX - startMidX;
      const elapsed = Math.max(1, performance.now() - startTime);
      const velocity = Math.abs(dx) / elapsed;
      const shouldReturn = Math.abs(dx) >= 48 || (Math.abs(dx) >= 22 && velocity >= 0.24);

      const sidebar = sidebarRef.current;
      animating = true;

      if (shouldReturn) {
        (document.activeElement as HTMLElement | null)?.blur?.();
        const sign = dx < 0 ? -1 : 1;
        editorPane.style.transition =
          "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 190ms ease-out";
        editorPane.style.transform = `translate3d(${sign * 100}%, 0, 0)`;
        editorPane.style.opacity = "0.9";
        if (sidebar) {
          sidebar.style.transition =
            "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 190ms ease-out";
          sidebar.style.transform = "scale(1)";
          sidebar.style.opacity = "1";
        }
        applySwipeTitlebarProgress(
          1,
          "transform 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 175ms ease-out",
        );
        finishTimer = window.setTimeout(() => {
          finishTimer = null;
          animating = false;
          // 先保持滑出态透明隐藏并切回列表，等 React 提交 data-mobile-pane="list" 后再清样式，彻底杜绝 1 帧闪回刷新
          editorPane.style.opacity = "0";
          editorPane.style.pointerEvents = "none";
          returnToMobileList();
          requestAnimationFrame(() => {
            requestAnimationFrame(() => {
              editorPane.style.pointerEvents = "";
              clearStyles();
            });
          });
        }, 195);
      } else {
        editorPane.style.transition =
          "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 200ms ease-out";
        editorPane.style.transform = "translate3d(0, 0, 0)";
        editorPane.style.opacity = "1";
        if (sidebar) {
          sidebar.style.transition =
            "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 200ms ease-out";
          sidebar.style.transform = "scale(0.965)";
          sidebar.style.opacity = "0.72";
        }
        applySwipeTitlebarProgress(
          0,
          "transform 200ms cubic-bezier(0.22, 1, 0.36, 1), opacity 180ms ease-out",
        );
        finishTimer = window.setTimeout(() => {
          finishTimer = null;
          animating = false;
          clearStyles();
        }, 205);
      }
    };

    editorPane.addEventListener("touchstart", onTouchStart, { passive: true });
    editorPane.addEventListener("touchmove", onTouchMove, { passive: false });
    editorPane.addEventListener("touchend", finishGesture, { passive: true });
    editorPane.addEventListener("touchcancel", finishGesture, { passive: true });

    return () => {
      if (finishTimer !== null) window.clearTimeout(finishTimer);
      editorPane.removeEventListener("touchstart", onTouchStart);
      editorPane.removeEventListener("touchmove", onTouchMove);
      editorPane.removeEventListener("touchend", finishGesture);
      editorPane.removeEventListener("touchcancel", finishGesture);
      clearStyles();
    };
  }, [
    isMobile,
    mobilePane,
    noteKind,
    isExternal,
    renderMode,
    returnToMobileList,
    handleOpenImageLightbox,
    persistSettings,
    applySwipeTitlebarProgress,
    clearSwipeTitlebarStyles,
  ]);

  /** 点击预览中的图片：raw binary 读取后转 Blob Object URL 打开编辑画布（存在矢量 sidecar 时加载原图还原可编辑层）。 */
  const handleImageClick = useCallback(
    async (src: string) => {
      try {
        let dataUrl: string;
        let isObjectUrl = false;
        let currentBytes: Uint8Array | undefined;
        let diskOriginalBytes: Uint8Array | undefined;
        let loadedFromOriginal = false;
        let canvasBaseKey: string | null = null;
        let initialDoc: AnnotationDocV1 | null = null;
        const ext = extensionFromSource(src);

        if (/^data:image\//i.test(src)) {
          // 旧 base64 图片：直接作为底图；保存时会自动另存为独立附件（迁移）。
          dataUrl = src;
        } else {
          // 后端 attachments_get 已兼容旧版 `images/_shared/...` 布局并走 raw binary IPC。
          currentBytes = await getAttachment(src);
          const keyCandidates = annotationKeyCandidates(src);
          for (const key of keyCandidates) {
            try {
              const orig = await restoreOriginal(key);
              if (orig.length > 0) {
                diskOriginalBytes = orig;
                break;
              }
            } catch {
              // 继续尝试下一个候选键
            }
          }
          for (const key of keyCandidates) {
            try {
              const rawDoc = await loadAnnotations(key);
              const parsed = parseAnnotationDoc(rawDoc);
              if (parsed) {
                initialDoc = parsed;
                break;
              }
            } catch {
              // 忽略读取 sidecar 异常，稳妥退回纯图编辑
            }
          }

          let canvasBytes = currentBytes;
          if (initialDoc && (initialDoc.objects.length > 0 || initialDoc.rotationSteps % 4 !== 0)) {
            let baseBytes: Uint8Array | undefined;
            if (initialDoc.baseKey) {
              try {
                const candidate = await restoreOriginal(initialDoc.baseKey);
                if (candidate.length > 0) {
                  baseBytes = candidate;
                  canvasBaseKey = initialDoc.baseKey;
                }
              } catch {
                // 缺少局部 baseKey 时回退，不丢画面
              }
            } else if (diskOriginalBytes) {
              baseBytes = diskOriginalBytes;
            }
            if (baseBytes && baseBytes.length > 0) {
              canvasBytes = baseBytes;
              loadedFromOriginal = true;
            } else {
              initialDoc = null;
            }
          } else {
            initialDoc = null;
          }

          dataUrl = bytesToObjectUrl(canvasBytes, detectImageMime(canvasBytes, ext));
          isObjectUrl = true;
        }

        setImageEditSession({
          src,
          dataUrl,
          isObjectUrl,
          hasOriginal: true,
          currentBytes,
          originalBytes: diskOriginalBytes,
          hadOriginalBackup: Boolean(diskOriginalBytes),
          loadedFromOriginal,
          canvasBaseKey,
          initialDoc,
        });
      } catch (err) {
        showToast(
          `${t("imageEditor.loadFailed", { defaultValue: "加载图片失败" })}：${getErrorMessage(err)}`,
          "error",
        );
      }
    },
    [t],
  );

  /** 编辑器保存：edit 结果另存新附件，替换正文引用；按需读取历史原图并写入新键矢量 sidecar（方案 3-A）。 */
  const handleImageEditorSave = useCallback(
    async (pngDataUrl: string, _objects: unknown, meta?: ImageEditorSaveMeta) => {
      if (!imageEditSession) return;
      try {
        const base64 = pngDataUrl.split(",")[1] ?? "";
        const binary = atob(base64);
        const bytes = new Uint8Array(binary.length);
        for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);

        // v1.3.4：原图字节必须同时按「编辑后的新附件名」落一份；按需从 originals/ 读取历史真原图，
        // 若不存在则以本次打开时的 currentBytes 兜底。
        let originalBytes: Uint8Array | undefined = imageEditSession.originalBytes;
        if (!originalBytes) {
          for (const key of annotationKeyCandidates(imageEditSession.src)) {
            try {
              const fromDisk = await restoreOriginal(key);
              if (fromDisk.length > 0) {
                originalBytes = fromDisk;
                break;
              }
            } catch {
              // 无历史原图备份，继续查找或走当前图兜底
            }
          }
        }
        const hadOriginalBackup =
          Boolean(imageEditSession.hadOriginalBackup) || Boolean(originalBytes);
        if (!originalBytes) {
          if (imageEditSession.currentBytes) {
            originalBytes = imageEditSession.currentBytes;
          } else if (imageEditSession.src.startsWith("data:")) {
            const srcBinary = atob(imageEditSession.src.split(",")[1] ?? "");
            const out = new Uint8Array(srcBinary.length);
            for (let i = 0; i < srcBinary.length; i += 1) out[i] = srcBinary.charCodeAt(i);
            originalBytes = out;
          } else {
            originalBytes = await getAttachment(imageEditSession.src);
          }
        }
        const ref = await saveAttachment(bytes, "png");
        const newName = basenameForImageRef(ref);
        const newBackupKey = backupKeyForImageRef(ref);
        try {
          await saveOriginal(newName, originalBytes);
        } catch {
          // 原图保存失败不阻断编辑结果保存
        }

        if (meta?.didCrop || !meta?.annotationDoc) {
          void deleteAnnotations(newName).catch(() => {});
          if (newBackupKey !== newName) void deleteAnnotations(newBackupKey).catch(() => {});
        } else {
          let effectiveBaseKey: string | undefined;
          if (imageEditSession.loadedFromOriginal) {
            effectiveBaseKey = imageEditSession.canvasBaseKey ?? undefined;
          } else if (hadOriginalBackup && imageEditSession.currentBytes?.length) {
            const baseKey = baseBackupKeyForImageRef(newName);
            try {
              await saveOriginal(baseKey, imageEditSession.currentBytes);
              effectiveBaseKey = baseKey;
            } catch {
              // 若保存局部底图失败则跳过 sidecar 避免下次错位
              effectiveBaseKey = undefined;
            }
          }
          const shouldWriteSidecar =
            imageEditSession.loadedFromOriginal || !hadOriginalBackup || Boolean(effectiveBaseKey);
          if (shouldWriteSidecar) {
            const nextDoc: AnnotationDocV1 = {
              ...meta.annotationDoc,
              ...(effectiveBaseKey ? { baseKey: effectiveBaseKey } : {}),
            };
            try {
              await saveAnnotations(newName, JSON.stringify(nextDoc));
            } catch {
              // sidecar 写入失败不阻断主图保存
            }
          } else {
            void deleteAnnotations(newName).catch(() => {});
          }
        }

        // 替换正文中该图片的引用（第一个匹配），并同步 ref 避免立即 Ctrl+S 读到旧快照
        setContent((prev) => {
          const next = prev.replace(imageEditSession.src, ref);
          contentValueRef.current = next;
          return next;
        });
        markDirty();
        setImageEditSession(null);
        showToast(t("imageEditor.saved", { defaultValue: "图片已保存" }), "info");
      } catch (err) {
        showToast(getErrorMessage(err), "error");
      }
    },
    [imageEditSession, markDirty, t],
  );

  /** 恢复原图：按需读取 originals/ 字节（无历史备份时兜底当前图），原地刷新编辑器底图并清空标注层，不退出工作台。 */
  const handleImageEditorRestore = useCallback(async () => {
    if (!imageEditSession) return;
    try {
      let bytes: Uint8Array | undefined = imageEditSession.originalBytes;
      if (!bytes) {
        for (const key of annotationKeyCandidates(imageEditSession.src)) {
          try {
            const fromDisk = await restoreOriginal(key);
            if (fromDisk.length > 0) {
              bytes = fromDisk;
              break;
            }
          } catch {
            // 无历史备份时回退至打开时字节
          }
        }
      }
      if (!bytes) {
        if (imageEditSession.currentBytes) {
          bytes = imageEditSession.currentBytes;
        } else if (imageEditSession.src.startsWith("data:")) {
          const srcBinary = atob(imageEditSession.src.split(",")[1] ?? "");
          const out = new Uint8Array(srcBinary.length);
          for (let i = 0; i < srcBinary.length; i += 1) out[i] = srcBinary.charCodeAt(i);
          bytes = out;
        } else {
          bytes = await getAttachment(imageEditSession.src);
        }
      }
      const ext = extensionFromSource(imageEditSession.src);
      const nextDataUrl = bytesToObjectUrl(bytes, detectImageMime(bytes, ext));
      setImageEditSession((prev) =>
        prev
          ? {
              ...prev,
              dataUrl: nextDataUrl,
              isObjectUrl: true,
              originalBytes: bytes,
              hadOriginalBackup: true,
              loadedFromOriginal: true,
              canvasBaseKey: null,
              initialDoc: null,
              restoreRevision: (prev.restoreRevision ?? 0) + 1,
            }
          : null,
      );
      showToast(
        t("annotator.restoredStay", { defaultValue: "已恢复原图，可继续标注或点保存" }),
        "info",
      );
    } catch (err) {
      showToast(
        `${t("imageEditor.restoreFailed", { defaultValue: "恢复原图失败" })}：${getErrorMessage(err)}`,
        "error",
      );
    }
  }, [imageEditSession, t]);

  const ensureNoteSaved = useCallback(async (): Promise<string | null> => {
    if (selectedId) return selectedId;
    try {
      const note = await createNote({
        title,
        content,
        category: activeCategory,
        kind: noteKindRef.current,
      });
      replaceNoteMetadata(note);
      applyNote(note);
      return note.id;
    } catch {
      return null;
    }
  }, [selectedId, title, content, activeCategory, replaceNoteMetadata, applyNote]);

  /** 普通笔记的富文本编辑器句柄，供工具栏插入图片/录音。 */
  const richEditorRef = useRef<RichTextEditorHandle>(null);
  const isPlainNote = noteKind === "plain" && !isExternal;
  const insertImagePaths = useCallback((paths: string[]) => {
    const editor = richEditorRef.current;
    if (!editor) return;
    editor.insertHtml(paths.map((path) => mediaSnippet("image", path)).join(""));
  }, []);

  const recorder = useAudioRecorder();
  const [recordingMode, setRecordingMode] = useState<"append_note" | "quick_new">("append_note");
  const recordingModeRef = useRef<"append_note" | "quick_new">("append_note");
  recordingModeRef.current = recordingMode;

  recordingGuardRef.current = {
    isRecording: recorder.isRecording,
    getElapsedMs: recorder.getElapsedMs,
    cancel: recorder.cancel,
  };

  useEffect(() => {
    if (recorder.error) showToast(recorder.error, "error");
  }, [recorder.error]);

  /** v3.1.1：启动与切回前台时自动刷新系统莫奈壁纸色（Android 12+ / Windows DWM）。 */
  useEffect(() => {
    const syncMonet = (forcedSeed?: string) => {
      if (forcedSeed) {
        setCachedMonetSeedHex(forcedSeed);
      }
      const cfg = settingsConfigRef.current;
      if (
        cfg &&
        (cfg.accentMode === "monet" || (cfg.paperTheme as string | undefined) === "monet")
      ) {
        applyTheme(cfg.theme, cfg.paperTheme, cfg.paperTexture, cfg.accentMode, cfg.monetTintPaper);
      }
      setMonetRevision((v) => v + 1);
    };
    const refreshFromSystem = () => {
      void refreshSystemMonetSeedHex().then((seed) => {
        if (seed) syncMonet(seed);
      });
    };
    refreshFromSystem();
    const onMonetEvent = (event: Event) => {
      const detail = (event as CustomEvent<string>).detail;
      if (typeof detail === "string" && detail) {
        syncMonet(detail);
      }
    };
    window.addEventListener("suji-monet-changed", onMonetEvent);
    window.addEventListener("focus", refreshFromSystem);
    return () => {
      window.removeEventListener("suji-monet-changed", onMonetEvent);
      window.removeEventListener("focus", refreshFromSystem);
    };
  }, []);

  const mobileListScrollRef = useRef<HTMLDivElement>(null);
  const mobileListContentRef = useRef<HTMLDivElement>(null);
  useMobileRubberBand({
    enabled: isMobile && mobilePane === "list",
    scrollRef: mobileListScrollRef,
    contentRef: mobileListContentRef,
    maxPull: vaultOpen ? 58 : 104,
    deepPullHintRawPx: 115,
    deepPullTriggerRawPx: vaultOpen ? undefined : 320,
    onTopPullProgress: (pullPx, armed, rawPx) => {
      const wrap = deepPullWrapRef.current;
      if (!wrap) return;
      if (rawPx <= 0 || vaultOpenRef.current) {
        wrap.style.opacity = "0";
        wrap.style.transform = "translate3d(-50%, -10px, 0) scale(0.92)";
        wrap.dataset.armed = "false";
        return;
      }
      const ratio = Math.min(1, Math.max(0.18, (rawPx - 115) / (320 - 115)));
      wrap.style.opacity = String(ratio);
      wrap.style.transform = `translate3d(-50%, ${Math.round(Math.min(26, pullPx * 0.34))}px, 0) scale(${(0.9 + 0.1 * ratio).toFixed(3)})`;
      wrap.dataset.armed = armed ? "true" : "false";
      if (deepPullTextRef.current) {
        deepPullTextRef.current.textContent = armed ? "松手开启私密暗匣" : "继续深拉开启暗匣";
      }
      if (deepPullIconRef.current) {
        deepPullIconRef.current.textContent = armed ? "🔓" : "🔒";
      }
    },
    onDeepPullTrigger: () => {
      if (!vaultOpenRef.current) {
        void handleRequestOpenVault();
      }
    },
  });

  /** v3.2.2：暗匣列表与主列表共用 sidebarRef，不在空白底上水平拖走侧栏；改由顶栏「暗匣 · 落锁」与物理返回键干净落锁。 */
  useMobileSwipeBack({
    enabled: false,
    panelRef: sidebarRef,
    onClose: () => handleLockVault(false),
  });

  /** 两类笔记都能插入录音：普通笔记内联 <audio>，Markdown 笔记插入独立 HTML 块。 */
  const insertAudioPaths = useCallback(
    (paths: string[]) => {
      if (paths.length === 0) return;
      if (noteKindRef.current === "plain" && !isExternalRef.current) {
        richEditorRef.current?.insertHtml(
          paths.map((path) => mediaSnippet("audio", path)).join("<p><br></p>"),
        );
      } else {
        // CommonMark 会把含标签的整行当 HTML 块，必须用空行隔离成独立段落。
        const snippet = paths
          .map((path) => `\n\n<audio controls src="${path}"></audio>\n\n`)
          .join("");
        const textarea = contentRef.current;
        if (textarea) {
          insertTextAtCursor(textarea, setContent, snippet);
        } else {
          setContent((prev) => {
            const next = prev + snippet;
            contentValueRef.current = next;
            return next;
          });
        }
      }
      markDirty();
    },
    [markDirty],
  );

  const audioInputRef = useRef<HTMLInputElement>(null);
  const handlePickAudio = useCallback(() => {
    audioInputRef.current?.click();
  }, []);
  const handleAudioInputChange = useCallback(
    async (event: ChangeEvent<HTMLInputElement>) => {
      const files = Array.from(event.target.files ?? []).filter(
        (file) =>
          file.type.startsWith("audio/") ||
          /\.(webm|m4a|mp3|wav|ogg|oga|opus|aac|3gp|amr|mp4)$/i.test(file.name),
      );
      event.target.value = "";
      if (files.length === 0) return;
      try {
        const id = selectedId ?? (await ensureNoteSaved());
        if (!id) return;
        const paths: string[] = [];
        for (const file of files) {
          const bytes = new Uint8Array(await file.arrayBuffer());
          paths.push(await saveAudio(id, bytes, audioExtensionFromFile(file)));
        }
        insertAudioPaths(paths);
      } catch (error) {
        showToast(getErrorMessage(error), "error");
      }
    },
    [selectedId, ensureNoteSaved, insertAudioPaths],
  );

  const formatVoiceNoteTitle = useCallback(() => {
    const now = new Date();
    const pad = (n: number) => String(n).padStart(2, "0");
    return `语音随记 ${pad(now.getMonth() + 1)}-${pad(now.getDate())} ${pad(now.getHours())}:${pad(now.getMinutes())}`;
  }, []);

  const handleFinishRecording = useCallback(async () => {
    if (!recorder.isRecording) return;
    const mode = recordingModeRef.current;
    const result = await recorder.stop();
    if (!result) return;
    try {
      if (mode === "quick_new") {
        // 方案 A：原地快速录音，自动新建「语音随记」并落盘刷新列表，不打断当前页面浏览
        const voiceTitle = formatVoiceNoteTitle();
        const kind: NoteKind = defaultNoteKind === "plain" ? "plain" : "markdown";
        const created = await createNote({
          title: voiceTitle,
          content: "",
          category: activeCategory,
          kind,
        });
        if (vaultOpenRef.current) {
          await setNotePrivacy(created.id, "vault");
        }
        const audioPath = await saveAudio(created.id, result.bytes, result.extension);
        const body =
          kind === "plain"
            ? `${mediaSnippet("audio", audioPath)}<p><br></p>`
            : `<audio controls src="${audioPath}"></audio>\n`;
        const updated = await updateNote(created.id, {
          title: voiceTitle,
          content: body,
          category: activeCategory,
          kind,
        });
        const refreshed = await listNotes();
        setNotes(refreshed);
        // 桌面端若尚未选中任何笔记，自动打开刚录好的语音随记；移动端停留在列表顶部展示新卡片
        if (!isMobile && !selectedId) {
          applyNote(updated);
        }
        showToast("已保存语音随记 ✓", "info");
        return;
      }

      const id = selectedId ?? (await ensureNoteSaved());
      if (!id) return;
      const path = await saveAudio(id, result.bytes, result.extension);
      insertAudioPaths([path]);
      // 若处于 Markdown 预览页直接追加录音，立刻落盘并刷新左侧/瀑布流 hasAudio 标记
      if (renderMode === "preview" && !isPlainNote) {
        requestAnimationFrame(() => {
          void saveCurrentNote(true);
        });
      }
    } catch (error) {
      showToast(getErrorMessage(error), "error");
    }
  }, [
    recorder,
    formatVoiceNoteTitle,
    defaultNoteKind,
    activeCategory,
    isMobile,
    selectedId,
    applyNote,
    ensureNoteSaved,
    insertAudioPaths,
    renderMode,
    isPlainNote,
    saveCurrentNote,
  ]);

  const handleCancelRecording = useCallback(() => {
    recorder.cancel();
    showToast("已取消录音", "info");
  }, [recorder]);

  const handleStartQuickVoice = useCallback(async () => {
    if (recorder.isRecording) {
      await handleFinishRecording();
      return;
    }
    setRecordingMode("quick_new");
    recordingModeRef.current = "quick_new";
    await recorder.start();
  }, [recorder, handleFinishRecording]);

  const handleToggleRecording = useCallback(async () => {
    if (recorder.isRecording) {
      await handleFinishRecording();
      return;
    }
    setRecordingMode("append_note");
    recordingModeRef.current = "append_note";
    await recorder.start();
  }, [recorder, handleFinishRecording]);

  // v3.0.0：Android 桌面图标长按快捷方式监听（快速录音 / 新建笔记，冷启动与热启动双兜底）
  const shortcutHandlerRef = useRef<(action: AndroidShortcutAction) => boolean>(() => false);
  shortcutHandlerRef.current = (action: AndroidShortcutAction) => {
    setSettingsOpen(false);
    setAboutOpen(false);
    setTrashOpen(false);
    setCategoryBrowserOpen(false);
    setCommandPaletteOpen(false);
    setMobileFabMenuOpen(false);
    if (action === "quick_voice") {
      if (isMobile) setMobilePane("list");
      void handleStartQuickVoice();
      return true;
    }
    if (action === "quick_new_note") {
      void handleNewNote();
      return true;
    }
    return false;
  };

  useEffect(() => {
    if (!isMobile) return;
    const host = window as Window & {
      __sujiShortcut?: (action: AndroidShortcutAction) => boolean;
    };
    host.__sujiShortcut = (action) => shortcutHandlerRef.current(action);
    const pending = takePendingAndroidShortcut();
    let rafId: number | null = null;
    if (pending) {
      // v3.0.2：取消原 280ms 人为等待，首帧立即执行桌面快捷方式动作（如快速录音）
      rafId = window.requestAnimationFrame(() => {
        shortcutHandlerRef.current(pending);
      });
    }
    return () => {
      if (rafId !== null) window.cancelAnimationFrame(rafId);
      delete host.__sujiShortcut;
    };
  }, [isMobile]);

  const {
    handlePaste: imagePasteHandler,
    handleDrop: imageDropHandler,
    handleDragOver: imageDragOverHandler,
    processFiles: processImageFiles,
  } = useImagePaste({
    noteId: selectedId,
    textareaRef: contentRef,
    setContent,
    markDirty,
    onEnsureNoteSaved: ensureNoteSaved,
    disabled: isExternal,
    onError: showToast,
    t,
    // 只有普通笔记才接管插入；Markdown 笔记仍写 ![](images/...) 源码。
    insert: isPlainNote ? insertImagePaths : undefined,
  });

  // 移动端没有剪贴板/拖放入口，工具栏通过系统文件选择器插入图片。
  // 复用 useImagePaste 的 processFiles，写盘与正文引用格式与桌面完全一致。
  const imageInputRef = useRef<HTMLInputElement>(null);
  const handlePickImages = useCallback(() => {
    imageInputRef.current?.click();
  }, []);
  const handleImageInputChange = useCallback(
    (event: ChangeEvent<HTMLInputElement>) => {
      const files = Array.from(event.target.files ?? []).filter((file) =>
        file.type.startsWith("image/"),
      );
      // 清空 value，允许连续选择同一个文件。
      event.target.value = "";
      if (files.length > 0) void processImageFiles(files);
    },
    [processImageFiles],
  );

  const handlePasteClipboardImage = useCallback(async () => {
    if (isExternal) return;
    try {
      const files = await readClipboardImageFiles();
      if (files.length === 0) {
        showToast(
          t("main.toolbar.noClipboardImage", { defaultValue: "剪贴板中未检测到图片" }),
          "info",
        );
        return;
      }
      await processImageFiles(files);
    } catch (error) {
      showToast(getErrorMessage(error), "error");
    }
  }, [isExternal, processImageFiles, t]);

  const updateMarkdownSelectionBar = useCallback(() => {
    if (mdSelectionRafRef.current) {
      cancelAnimationFrame(mdSelectionRafRef.current);
    }
    mdSelectionRafRef.current = requestAnimationFrame(() => {
      mdSelectionRafRef.current = 0;
      const textarea = contentRef.current;
      if (!textarea || isPlainNote || !selectedId) {
        setMdSelectionBarRect(null);
        return;
      }
      const { selectionStart: start, selectionEnd: end } = textarea;
      if (end <= start || !textarea.value.slice(start, end).trim()) {
        setMdSelectionBarRect(null);
        return;
      }
      const startCoords = measureTextareaCaret(textarea, start);
      const endCoords = measureTextareaCaret(textarea, end);
      const left =
        Math.abs(startCoords.top - endCoords.top) < startCoords.height
          ? (startCoords.left + endCoords.left) / 2
          : startCoords.left + 48;
      setMdSelectionBarRect({
        left,
        top: Math.min(startCoords.top, endCoords.top),
        bottom: Math.max(startCoords.top, endCoords.top) + startCoords.height,
      });
    });
  }, [isPlainNote, selectedId]);

  const applyMarkdownSlashCommand = useCallback(
    (item: SlashCommandItem<MarkdownSlashAction>) => {
      setMdSlashUsage((prev) => recordSlashUsage("markdown", item.id, prev));
      const textarea = contentRef.current;
      const trigger = mdSlashMenu;
      setMdSlashMenu(null);
      if (!textarea || !trigger) return;

      const value = textarea.value;
      const before = value.slice(0, trigger.start);
      const after = value.slice(trigger.end);

      const replaceWith = (snippet: string, caretOffsetInSnippet?: number) => {
        const nextVal = before + snippet + after;
        const caret = before.length + (caretOffsetInSnippet ?? snippet.length);
        markdownHistoryRef.current = pushRichHistory(markdownHistoryRef.current, nextVal, {
          coalesce: false,
        });
        contentValueRef.current = nextVal;
        setContent(nextVal);
        markDirty();
        requestAnimationFrame(() => {
          textarea.focus();
          textarea.setSelectionRange(caret, caret);
        });
      };

      if (item.id === "image") {
        replaceWith("");
        handlePickImages();
        return;
      }
      if (item.id === "pasteImage") {
        replaceWith("");
        void handlePasteClipboardImage();
        return;
      }
      if (item.id === "audio") {
        replaceWith("");
        void handleToggleRecording();
        return;
      }
      if (item.id === "todo") {
        replaceWith("- [ ] ");
        return;
      }
      if (item.id === "tip") {
        replaceWith("> [!TIP]\n> ");
        return;
      }
      if (item.id === "warning") {
        replaceWith("> [!WARNING]\n> ");
        return;
      }
      if (item.id === "table") {
        replaceWith("| 列 1 | 列 2 |\n| --- | --- |\n| 内容 | 内容 |\n", 2);
        return;
      }
      if (item.id === "code") {
        replaceWith("```\n\n```", 4);
        return;
      }
      if (item.id === "math") {
        replaceWith("$$\n\n$$", 3);
        return;
      }
      if (item.id === "hr") {
        replaceWith("\n---\n");
      }
    },
    [handlePasteClipboardImage, handlePickImages, handleToggleRecording, markDirty, mdSlashMenu],
  );

  const handleCleanUnusedImages = async () => {
    if (!selectedId || isExternal) return;
    try {
      const removed = await cleanUnusedImages(selectedId, content);
      if (removed.length > 0) {
        showToast(
          t("main.images.cleaned", {
            count: removed.length,
            defaultValue: "已清理 {{count}} 张图片",
          }),
          "info",
        );
      } else {
        showToast(t("main.images.cleanedNone", { defaultValue: "没有需要清理的图片" }), "info");
      }
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const handleUndo = () => {
    if (!selectedId) return;
    if (isPlainNote) {
      richEditorRef.current?.undo();
      return;
    }
    const prev = undoRichHistory(markdownHistoryRef.current);
    if (prev.html !== null) {
      markdownHistoryRef.current = prev.state;
      contentValueRef.current = prev.html;
      setContent(prev.html);
      markDirty();
      return;
    }
    const textarea = contentRef.current;
    if (runEditorCommand(textarea, "undo")) {
      setContent(textarea?.value ?? content);
      markDirty();
    }
  };

  const handleRedo = () => {
    if (!selectedId) return;
    if (isPlainNote) {
      richEditorRef.current?.redo();
      return;
    }
    const next = redoRichHistory(markdownHistoryRef.current);
    if (next.html !== null) {
      markdownHistoryRef.current = next.state;
      contentValueRef.current = next.html;
      setContent(next.html);
      markDirty();
      return;
    }
    const textarea = contentRef.current;
    if (runEditorCommand(textarea, "redo")) {
      setContent(textarea?.value ?? content);
      markDirty();
    }
  };

  const handleOpenNotepad = async () => {
    try {
      await openNotepadWindow();
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const [isMaximized, setIsMaximized] = useState(false);

  useEffect(() => {
    // Android WebView 不是可拖动/可最大化的桌面窗口，跳过窗口 API。
    if (capabilities.mobile) return;
    void isCurrentWindowMaximized()
      .then(setIsMaximized)
      .catch(() => undefined);
    let resizeTimer: ReturnType<typeof setTimeout> | null = null;
    const unlisten = getCurrentWindow().onResized(() => {
      if (resizeTimer) clearTimeout(resizeTimer);
      resizeTimer = setTimeout(() => {
        resizeTimer = null;
        void isCurrentWindowMaximized()
          .then(setIsMaximized)
          .catch(() => undefined);
      }, 120);
    });
    return () => {
      if (resizeTimer) clearTimeout(resizeTimer);
      void unlisten.then((fn) => fn());
    };
  }, [capabilities.mobile]);

  useEffect(() => {
    if (!isResizingSidebar) return;

    document.body.style.userSelect = "none";
    document.body.style.cursor = "col-resize";

    let rafId = 0;
    let latestWidth = sidebarWidth;
    const onMouseMove = (e: globalThis.MouseEvent) => {
      latestWidth = Math.min(Math.max(e.clientX, 180), 500);
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        const w = `${latestWidth}px`;
        if (sidebarRef.current) sidebarRef.current.style.width = w;
        if (sidebarInnerRef.current) sidebarInnerRef.current.style.width = w;
      });
    };
    const onMouseUp = () => {
      setSidebarWidth(latestWidth);
      setIsResizingSidebar(false);
    };

    document.addEventListener("mousemove", onMouseMove);
    document.addEventListener("mouseup", onMouseUp);
    return () => {
      if (rafId) cancelAnimationFrame(rafId);
      document.removeEventListener("mousemove", onMouseMove);
      document.removeEventListener("mouseup", onMouseUp);
      document.body.style.userSelect = "";
      document.body.style.cursor = "";
    };
  }, [isResizingSidebar]);

  useEffect(() => {
    if (!isResizingSplit) return;

    document.body.style.userSelect = "none";
    document.body.style.cursor = "col-resize";

    let rafId = 0;
    let latestRatio = splitRatio;
    const onMouseMove = (e: globalThis.MouseEvent) => {
      const container = splitContainerRef.current;
      if (!container) return;
      const rect = container.getBoundingClientRect();
      if (rect.width <= 0) return;
      latestRatio = Math.min(Math.max((e.clientX - rect.left) / rect.width, 0.2), 0.8);
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        splitContainerRef.current?.style.setProperty("--split-ratio", `${latestRatio * 100}%`);
      });
    };
    const onMouseUp = () => {
      splitContainerRef.current?.style.removeProperty("--split-ratio");
      setSplitRatio(latestRatio);
      setIsResizingSplit(false);
    };

    document.addEventListener("mousemove", onMouseMove);
    document.addEventListener("mouseup", onMouseUp);
    return () => {
      if (rafId) cancelAnimationFrame(rafId);
      document.removeEventListener("mousemove", onMouseMove);
      document.removeEventListener("mouseup", onMouseUp);
      document.body.style.userSelect = "";
      document.body.style.cursor = "";
    };
  }, [isResizingSplit]);

  const cancelScrollMeasurement = useCallback(() => {
    if (measureDebounceRef.current) clearTimeout(measureDebounceRef.current);
    cancelAnimationFrame(measureRafRef.current);
    measureControllerRef.current?.abort();
  }, []);

  const cancelScheduledScrollSync = useCallback(() => {
    cancelAnimationFrame(scrollSyncRafRef.current);
    cancelAnimationFrame(scrollReleaseRafRef.current);
    scrollSyncRafRef.current = 0;
    scrollReleaseRafRef.current = 0;
    scrollSource.current = null;
  }, []);

  const scrollSyncEnabled = settingsConfig?.splitScrollSync ?? true;

  const scheduleScrollMeasurement = useCallback(
    (delayMs: number) => {
      if (viewMode !== "split" || !scrollSyncEnabled) return;
      if (!contentRef.current || !previewScrollRef.current) return;

      // 布局和测量稳定前先清空旧偏移量
      scrollMaps.current = null;
      cancelScrollMeasurement();

      const controller = new AbortController();
      measureControllerRef.current = controller;

      const measure = async () => {
        const textarea = contentRef.current;
        const preview = previewScrollRef.current;
        if (!textarea || !preview) return;

        const editorOffsets = await measureBlockOffsets(
          contentValueRef.current,
          textarea,
          controller.signal,
        );
        if (controller.signal.aborted) return;

        tagPreviewBlocks(preview);
        const previewOffsets = measurePreviewBlockOffsets(preview);
        const editorMaxScroll = Math.max(0, textarea.scrollHeight - textarea.clientHeight);
        const previewMaxScroll = Math.max(0, preview.scrollHeight - preview.clientHeight);
        scrollMaps.current = {
          editorToPreview: createScrollSyncMap(
            editorOffsets,
            previewOffsets,
            editorMaxScroll,
            previewMaxScroll,
          ),
          previewToEditor: createScrollSyncMap(
            previewOffsets,
            editorOffsets,
            previewMaxScroll,
            editorMaxScroll,
          ),
        };
      };

      const runAfterLayout = () => {
        measureRafRef.current = requestAnimationFrame(() => {
          void measure();
        });
      };

      if (delayMs > 0) {
        measureDebounceRef.current = setTimeout(runAfterLayout, delayMs);
      } else {
        runAfterLayout();
      }
    },
    [cancelScrollMeasurement, scrollSyncEnabled, viewMode],
  );

  // 切换笔记时通过 rAF 测量（不阻塞首帧渲染），编辑时 debounce 避免频繁重排
  useEffect(() => {
    if (viewMode !== "split" || !scrollSyncEnabled) {
      scrollMaps.current = null;
      cancelScrollMeasurement();
      cancelScheduledScrollSync();
      return;
    }

    const isNoteSwitch = prevSelectedIdRef.current !== selectedId;
    prevSelectedIdRef.current = selectedId;
    scheduleScrollMeasurement(isNoteSwitch ? 0 : 250);

    return () => {
      cancelScrollMeasurement();
    };
  }, [
    cancelScrollMeasurement,
    cancelScheduledScrollSync,
    content,
    scrollSyncEnabled,
    scheduleScrollMeasurement,
    selectedId,
    settingsConfig?.fontSize,
    settingsConfig?.renderHtmlMarkdown,
    splitRatio,
    viewMode,
  ]);

  useEffect(() => {
    if (viewMode !== "split") return;

    const observedElements: Element[] = [];
    if (splitContainerRef.current) observedElements.push(splitContainerRef.current);
    if (contentRef.current) observedElements.push(contentRef.current);
    if (previewScrollRef.current) observedElements.push(previewScrollRef.current);
    const previewContent = previewScrollRef.current?.querySelector<HTMLElement>(".font-body");
    if (previewContent) observedElements.push(previewContent);

    if (typeof ResizeObserver === "undefined") {
      const handleResize = () => scheduleScrollMeasurement(120);
      window.addEventListener("resize", handleResize);
      return () => window.removeEventListener("resize", handleResize);
    }

    if (observedElements.length === 0) return;

    const observer = new ResizeObserver(() => {
      scheduleScrollMeasurement(120);
    });
    observedElements.forEach((element) => observer.observe(element));

    return () => observer.disconnect();
  }, [scheduleScrollMeasurement, viewMode]);

  // v2.4.0 / v3.2.0：冷启动单向零闪烁过渡——若移动端已有首帧元数据快照则第 0 帧立刻武装，
  // 让 Android 12+ 系统开屏直切已绘制好的瀑布流卡片；无快照时等待首屏数据就绪后再放行。
  const [coldLaunchArmed, setColdLaunchArmed] = useState(() =>
    Boolean(isMobile && startupSnapshot && startupSnapshot.notes.length > 0),
  );
  useEffect(() => {
    if (!isLoading && !coldLaunchArmed) {
      setColdLaunchArmed(true);
    }
  }, [isLoading, coldLaunchArmed]);

  // 首屏完成真实数据加载后，随笔记/分类变动静默刷新脱敏快照缓存，保障下次冷启第 0 帧即最新。
  useEffect(() => {
    if (isLoading) return;
    const timer = window.setTimeout(() => {
      saveStartupSnapshot(notes, categories);
    }, 350);
    return () => window.clearTimeout(timer);
  }, [isLoading, notes, categories]);

  useEffect(() => {
    if (!coldLaunchArmed) return;
    let cancelled = false;
    const waitFonts = (): Promise<void> => {
      const fontsReady =
        typeof document !== "undefined" && "fonts" in document ? document.fonts.ready : null;
      if (!fontsReady) return Promise.resolve();
      return Promise.race([
        fontsReady.then(() => undefined).catch(() => undefined),
        new Promise<void>((resolve) => window.setTimeout(resolve, 110)),
      ]);
    };

    if (!isMobile) {
      void waitFonts().then(() => {
        if (!cancelled) {
          requestAnimationFrame(() => {
            if (!cancelled) setColdLaunchPhase("ready");
          });
        }
      });
      return () => {
        cancelled = true;
      };
    }

    let triggered = false;
    const triggerReady = () => {
      if (triggered || cancelled) return;
      triggered = true;
      setColdLaunchPhase("ready");
    };

    window.addEventListener("floral-launch-reveal", triggerReady, { once: true });
    const fallbackTimer = window.setTimeout(triggerReady, 950);

    void waitFonts().then(() => {
      if (cancelled) return;
      // v3.2.0：与 Android 12+ OnPreDrawListener 协同防互锁：rAF 与 48ms 定时器竞速，
      // 确保系统开屏承接态不会因等待 WebView rAF 被延迟到超时上限。
      let released = false;
      const fireRelease = () => {
        if (released || cancelled) return;
        released = true;
        releaseFrameGuard();
      };
      requestAnimationFrame(() => {
        requestAnimationFrame(fireRelease);
      });
      window.setTimeout(fireRelease, 48);
    });

    return () => {
      cancelled = true;
      window.removeEventListener("floral-launch-reveal", triggerReady);
      window.clearTimeout(fallbackTimer);
    };
  }, [coldLaunchArmed, isMobile]);

  // v3.2.1：全屏抽屉完全滑入（260ms）后再隐藏底层列表，打开/关闭滑行期保持底层列表可见，
  // 彻底消灭点击信息/设置页第一帧列表骤然变白的撕裂闪烁。
  const anyMobileOverlayOpen =
    isMobile &&
    ((Boolean(visibleSidePanel) && sidePanelContentVisible) ||
      (Boolean(visibleSubpage) && subpageContentVisible));
  useEffect(() => {
    if (!anyMobileOverlayOpen) {
      setMobileOverlayCovered(false);
      return;
    }
    const timer = window.setTimeout(() => {
      setMobileOverlayCovered(true);
    }, 260);
    return () => window.clearTimeout(timer);
  }, [anyMobileOverlayOpen]);

  // v3.2.1：错峰离屏预热（100ms 轻挂关于页 → 300ms 挂设置页 → 1400ms 闲时再预载 628KB Markdown/KaTeX 块），
  // 避免大块解析与用户点击信息/设置页撞车掉帧。
  useEffect(() => {
    if (isLoading) return;
    const tAbout = window.setTimeout(() => {
      void preloadAboutVersion();
      setAboutPrewarmed(true);
    }, 100);
    const tSettings = window.setTimeout(() => {
      setSettingsPrewarmed(true);
    }, 300);
    const tMd = window.setTimeout(() => {
      void import("../features/markdown/MarkdownPreview");
    }, 1400);
    return () => {
      window.clearTimeout(tAbout);
      window.clearTimeout(tSettings);
      window.clearTimeout(tMd);
    };
  }, [isLoading]);

  const scheduleBackToTopEvaluation = useCallback(() => {
    if (backToTopRafRef.current) return;
    backToTopRafRef.current = requestAnimationFrame(() => {
      backToTopRafRef.current = 0;
      const viewports = isPlainNote
        ? [readScrollViewportMetrics(plainScrollRef.current)]
        : renderMode === "preview"
          ? [readScrollViewportMetrics(previewScrollRef.current)]
          : renderMode === "edit"
            ? [readScrollViewportMetrics(contentRef.current)]
            : [
                readScrollViewportMetrics(previewScrollRef.current),
                readScrollViewportMetrics(contentRef.current),
              ];

      if (
        scrollSyncSuppressUntilRef.current > 0 &&
        viewports.every((vp) => !vp || vp.scrollTop <= 2)
      ) {
        scrollSyncSuppressUntilRef.current = 0;
      }

      setShowBackToTop((prev) => {
        const next = resolveCombinedBackToTopVisible(viewports, prev);
        return prev === next ? prev : next;
      });
    });
  }, [isPlainNote, renderMode]);

  const handlePlainScroll = useCallback(() => {
    scheduleBackToTopEvaluation();
  }, [scheduleBackToTopEvaluation]);

  // Reset preview scroll & mobile floating capsule on note/mode switch
  useEffect(() => {
    if (previewScrollRef.current) {
      previewScrollRef.current.scrollTop = 0;
    }
    lastPreviewScrollTopRef.current = 0;
    scrollSyncSuppressUntilRef.current = 0;
    setMobilePreviewCapsuleHidden(false);
    setShowBackToTop(false);
    scheduleBackToTopEvaluation();
  }, [selectedId, mobilePane, renderMode, scheduleBackToTopEvaluation]);

  useEffect(() => {
    if (!selectedId || isLoading) {
      setShowBackToTop(false);
    }
    const onResize = () => scheduleBackToTopEvaluation();
    window.addEventListener("resize", onResize);
    return () => {
      window.removeEventListener("resize", onResize);
      cancelAnimationFrame(backToTopRafRef.current);
      backToTopRafRef.current = 0;
    };
  }, [selectedId, isLoading, scheduleBackToTopEvaluation]);

  const handleScrollToTop = useCallback(() => {
    const candidates: (HTMLElement | null)[] = isPlainNote
      ? [plainScrollRef.current]
      : renderMode === "preview"
        ? [previewScrollRef.current]
        : renderMode === "edit"
          ? [contentRef.current]
          : [previewScrollRef.current, contentRef.current];

    const targets = candidates.filter((el): el is HTMLElement => el !== null && el.scrollTop > 0);
    if (targets.length === 0) {
      setShowBackToTop(false);
      return;
    }

    if (targets.length > 1) {
      cancelScheduledScrollSync();
      scrollSyncSuppressUntilRef.current = performance.now() + 700;
    }

    for (const el of targets) {
      if (typeof el.scrollTo === "function") {
        el.scrollTo({ top: 0, behavior: "smooth" });
      } else {
        el.scrollTop = 0;
      }
    }
  }, [cancelScheduledScrollSync, isPlainNote, renderMode]);

  const releaseScrollSourceAfterPaint = useCallback((source: "editor" | "preview") => {
    cancelAnimationFrame(scrollReleaseRafRef.current);
    scrollReleaseRafRef.current = requestAnimationFrame(() => {
      scrollReleaseRafRef.current = requestAnimationFrame(() => {
        if (scrollSource.current === source) scrollSource.current = null;
        scrollReleaseRafRef.current = 0;
      });
    });
  }, []);

  const scheduleSyncedScroll = useCallback(
    (source: "editor" | "preview") => {
      if (scrollSyncRafRef.current) return;
      scrollSyncRafRef.current = requestAnimationFrame(() => {
        scrollSyncRafRef.current = 0;
        const textarea = contentRef.current;
        const preview = previewScrollRef.current;
        const maps = scrollMaps.current;
        if (!textarea || !preview || !maps || scrollSource.current !== source) return;

        if (source === "editor") {
          preview.scrollTop = interpolateScrollOffset(maps.editorToPreview, textarea.scrollTop);
        } else {
          textarea.scrollTop = interpolateScrollOffset(maps.previewToEditor, preview.scrollTop);
        }
        releaseScrollSourceAfterPaint(source);
      });
    },
    [releaseScrollSourceAfterPaint],
  );

  const handleEditorScroll = useCallback(() => {
    scheduleBackToTopEvaluation();
    if (performance.now() < scrollSyncSuppressUntilRef.current) return;
    if (viewMode !== "split" || !scrollSyncEnabled || !scrollMaps.current) return;
    if (scrollSource.current === "preview") return;

    scrollSource.current = "editor";
    cancelAnimationFrame(scrollReleaseRafRef.current);
    scrollReleaseRafRef.current = 0;
    scheduleSyncedScroll("editor");
  }, [scheduleBackToTopEvaluation, scheduleSyncedScroll, scrollSyncEnabled, viewMode]);

  const handlePreviewScroll = useCallback(() => {
    scheduleBackToTopEvaluation();
    if (isMobile && renderMode === "preview" && previewScrollRef.current) {
      const top = previewScrollRef.current.scrollTop;
      const delta = top - lastPreviewScrollTopRef.current;
      if (top < 24) {
        setMobilePreviewCapsuleHidden(false);
      } else if (delta > 16) {
        setMobilePreviewCapsuleHidden(true);
      } else if (delta < -12) {
        setMobilePreviewCapsuleHidden(false);
      }
      lastPreviewScrollTopRef.current = top;
    }

    if (performance.now() < scrollSyncSuppressUntilRef.current) return;
    if (viewMode !== "split" || !scrollSyncEnabled || !scrollMaps.current) return;
    if (scrollSource.current === "editor") return;

    scrollSource.current = "preview";
    cancelAnimationFrame(scrollReleaseRafRef.current);
    scrollReleaseRafRef.current = 0;
    scheduleSyncedScroll("preview");
  }, [
    isMobile,
    renderMode,
    scheduleBackToTopEvaluation,
    scheduleSyncedScroll,
    scrollSyncEnabled,
    viewMode,
  ]);

  useEffect(() => cancelScheduledScrollSync, [cancelScheduledScrollSync]);

  const handlePinEntry = async () => {
    if (!selectedId) return;
    const isPinned = pinnedTileIds.has(selectedId);
    if (!isPinned) {
      await saveCurrentNote();
    }
    try {
      const pinned = await toggleTileWindow(selectedId);
      setPinnedTileIds((previous) => {
        return syncPinnedTileIds(previous, selectedId, pinned);
      });
    } catch (error) {
      showToast(getErrorMessage(error));
    }
  };

  const selectedTilePinned = selectedId ? pinnedTileIds.has(selectedId) : false;

  const toggleMaximize = () => {
    void toggleMaximizeCurrentWindow().then(() => isCurrentWindowMaximized().then(setIsMaximized));
  };

  const handleTitleBarMouseDown = (event: MouseEvent<HTMLDivElement>) => {
    if (capabilities.mobile) return;
    if ((event.target as HTMLElement).closest("button, [data-no-window-drag]")) return;
    if (event.button !== 0) return;
    if (event.detail === 2) {
      toggleMaximize();
      return;
    }
    void startCurrentWindowDrag().catch(() => undefined);
  };

  const handleMinimize = () => {
    void minimizeCurrentWindow();
  };

  const handleMaximize = () => {
    toggleMaximize();
  };

  const handleClose = () => {
    void closeCurrentWindow();
  };
  const handleClearTags = useCallback(() => setActiveTags([]), []);
  const handleToggleTagMultiSelect = useCallback(() => setTagMultiSelect((prev) => !prev), []);
  const handleSelectNoteRef = useRef(handleSelectNote);
  handleSelectNoteRef.current = handleSelectNote;
  const handleTogglePinRef = useRef(handleTogglePin);
  handleTogglePinRef.current = handleTogglePin;
  const handleDeleteNoteRef = useRef(handleDeleteNote);
  handleDeleteNoteRef.current = handleDeleteNote;
  const handleImageClickRef = useRef(handleImageClick);
  handleImageClickRef.current = handleImageClick;
  const handleOpenImageLightboxRef = useRef(handleOpenImageLightbox);
  handleOpenImageLightboxRef.current = handleOpenImageLightbox;

  const onSidebarSelectNote = useCallback((id: string) => {
    void handleSelectNoteRef.current(id);
  }, []);
  const onSidebarTogglePin = useCallback((id: string) => {
    void handleTogglePinRef.current(id);
  }, []);
  const onSidebarRequestMoveCategory = useCallback((id: string) => {
    setSwipedNoteId(null);
    setMobileMoveCategoryNoteId(id);
  }, []);
  const onSidebarRequestDelete = useCallback((id: string) => {
    setSwipedNoteId(null);
    void handleDeleteNoteRef.current(id);
  }, []);
  const onPreviewImageClick = useCallback((src: string) => {
    handleOpenImageLightboxRef.current(src);
  }, []);
  const onPreviewImageEdit = useCallback((src: string) => {
    void handleImageClickRef.current(src);
  }, []);
  const effectivePreviewContentRef = useRef(effectivePreviewContent);
  effectivePreviewContentRef.current = effectivePreviewContent;
  const markDirtyRef = useRef(markDirty);
  markDirtyRef.current = markDirty;
  const handleContentReadyRef = useRef(handleContentReady);
  handleContentReadyRef.current = handleContentReady;
  const activeCategoryRef = useRef(activeCategory);
  activeCategoryRef.current = activeCategory;
  const isMobileRef = useRef(isMobile);
  isMobileRef.current = isMobile;
  const handleTogglePinTagRef = useRef(handleTogglePinTag);
  handleTogglePinTagRef.current = handleTogglePinTag;
  const handleMovePinnedTagRef = useRef(handleMovePinnedTag);
  handleMovePinnedTagRef.current = handleMovePinnedTag;
  const handleMoveNoteRef = useRef(handleMoveNote);
  handleMoveNoteRef.current = handleMoveNote;
  const handleRenameCategoryRef = useRef(handleRenameCategory);
  handleRenameCategoryRef.current = handleRenameCategory;
  const handleCreateSubcategoryRef = useRef(handleCreateSubcategory);
  handleCreateSubcategoryRef.current = handleCreateSubcategory;
  const handleNewNoteRef = useRef(handleNewNote);
  handleNewNoteRef.current = handleNewNote;
  const selectActiveCategoryRef = useRef(selectActiveCategory);
  selectActiveCategoryRef.current = selectActiveCategory;
  const handleSetNotePrivacyRef = useRef(handleSetNotePrivacy);
  handleSetNotePrivacyRef.current = handleSetNotePrivacy;
  const handleSetNoteTagsRef = useRef(handleSetNoteTags);
  handleSetNoteTagsRef.current = handleSetNoteTags;
  const handleToggleTagFilterRef = useRef(handleToggleTagFilter);
  handleToggleTagFilterRef.current = handleToggleTagFilter;
  const returnToMobileListRef = useRef(returnToMobileList);
  returnToMobileListRef.current = returnToMobileList;
  const processImageFilesRef = useRef(processImageFiles);
  processImageFilesRef.current = processImageFiles;
  const handlePasteClipboardImageRef = useRef(handlePasteClipboardImage);
  handlePasteClipboardImageRef.current = handlePasteClipboardImage;
  const handleToggleRecordingRef = useRef(handleToggleRecording);
  handleToggleRecordingRef.current = handleToggleRecording;
  const handleFinishRecordingRef = useRef(handleFinishRecording);
  handleFinishRecordingRef.current = handleFinishRecording;
  hasOpenPopupMenuRef.current = Boolean(noteMenu || categoryMenu);

  // 稳定回调适配器：避免向 React.memo 子树传入匿名箭头函数击穿缓存
  const onRibbonTogglePinTag = useCallback((tag: string) => {
    void handleTogglePinTagRef.current(tag);
  }, []);
  const onRibbonMovePinnedTag = useCallback((tag: string, delta: -1 | 1) => {
    void handleMovePinnedTagRef.current(tag, delta);
  }, []);
  const onRibbonRenameTag = useCallback((tag: string) => {
    setTagManageAction({ mode: "rename", tag });
  }, []);
  const onRibbonGroupTag = useCallback((tag: string) => {
    setTagManageAction({ mode: "group", tag });
  }, []);
  const onRibbonMergeTag = useCallback((tag: string) => {
    setTagManageAction({ mode: "merge", tag });
  }, []);
  const onRibbonDeleteTag = useCallback((tag: string) => {
    setTagManageAction({ mode: "delete", tag });
  }, []);
  const onCategoryToggleFilter = useCallback((path: string) => {
    selectActiveCategoryRef.current(activeCategoryRef.current === path ? "" : path);
  }, []);
  const onCategoryOpenMenu = useCallback((e: MouseEvent<HTMLElement>, path: string) => {
    e.preventDefault();
    e.stopPropagation();
    setCategoryMenu({ x: e.clientX, y: e.clientY, category: path });
    setCategoryMenuClosing(false);
    setCategoryMenuConfirmDelete(false);
  }, []);
  const onCategoryDropNote = useCallback((noteId: string, category: string) => {
    void handleMoveNoteRef.current(noteId, category);
  }, []);
  const onCategoryCommitRename = useCallback((oldPath: string) => {
    void handleRenameCategoryRef.current(oldPath);
  }, []);
  const onCategoryCancelRename = useCallback(() => {
    setRenamingCategory(null);
  }, []);
  const onCategoryStartCreateSub = useCallback((parentPath: string) => {
    setCreatingSubcategoryParent(parentPath);
    setSubcategoryInputValue("");
    setCollapsedCategories((prev) => {
      const next = new Set(prev);
      for (const anc of categoryAncestors(parentPath)) next.delete(anc);
      return next;
    });
  }, []);
  const onCategoryCreateNoteIn = useCallback((catPath: string) => {
    void handleNewNoteRef.current(undefined, catPath);
  }, []);
  const onCategoryCommitCreateSub = useCallback((parentPath: string) => {
    void handleCreateSubcategoryRef.current(parentPath);
  }, []);
  const onCategoryCancelCreateSub = useCallback(() => {
    setCreatingSubcategoryParent(null);
    setSubcategoryInputValue("");
  }, []);
  const onSelectedNotePrivacyChange = useCallback((next: NotePrivacy) => {
    const id = selectedIdRef.current;
    if (id) void handleSetNotePrivacyRef.current(id, next);
  }, []);
  const onSelectedNoteTagsChange = useCallback((nextTags: string[]) => {
    const id = selectedIdRef.current;
    if (id) void handleSetNoteTagsRef.current(id, nextTags);
  }, []);
  const onNoteTagBarClickTag = useCallback((tag: string) => {
    handleToggleTagFilterRef.current(tag, false);
    if (isMobileRef.current) {
      returnToMobileListRef.current();
    }
  }, []);
  const onRichEditorChange = useCallback((html: string) => {
    contentValueRef.current = html;
    setContent(html);
    markDirtyRef.current();
  }, []);
  const onRichEditorImageClick = useCallback((src: string) => {
    void handleImageClickRef.current(src);
  }, []);
  const onRichEditorImagePreview = useCallback((src: string) => {
    handleOpenImageLightboxRef.current(src);
  }, []);
  const onRichEditorPasteFiles = useCallback((files: File[]) => {
    void processImageFilesRef.current(files);
  }, []);
  const onRichEditorPasteClipboardImage = useCallback(() => {
    void handlePasteClipboardImageRef.current();
  }, []);
  const onRichEditorToggleRecording = useCallback(() => {
    void handleToggleRecordingRef.current();
  }, []);
  const onFinishRecordingStable = useCallback(() => {
    void handleFinishRecordingRef.current();
  }, []);

  const onPreviewContentChange = useCallback((nextContent: string) => {
    if (!selectedIdRef.current) return;
    contentValueRef.current = nextContent;
    effectivePreviewContentRef.current = nextContent;
    setContent(nextContent);
    setSplitPreviewState({ id: selectedIdRef.current, content: nextContent });
    markDirtyRef.current();
  }, []);
  const onPreviewContentReady = useCallback(() => {
    if (contentValueRef.current === effectivePreviewContentRef.current) {
      handleContentReadyRef.current();
    }
  }, []);

  const menuTargetNoteId = noteMenu?.noteId ?? null;

  const aboutButtonLabel = t("settings.update.title", { defaultValue: "更新" });
  const aboutButtonExpanded = aboutUpdateReminder.showText;
  const aboutButtonTitle = aboutUpdateReminder.hasPendingUpdate
    ? aboutButtonLabel
    : t("main.window.about", { defaultValue: "关于" });

  const mobileOverlaySettled = isMobile && mobileOverlayCovered;

  return (
    <div
      ref={mobileRootRef}
      className={`w-full h-full flex flex-col ${isMobile ? "floral-mobile" : ""} ${
        coldLaunchPhase === "boot" ? "floral-cold-boot" : "floral-cold-ready"
      }`}
      data-mobile-pane={isMobile ? mobilePane : undefined}
      data-mobile-overlay-open={mobileOverlaySettled ? "true" : undefined}
    >
      <div className="relative noise-bg bg-cloud overflow-hidden flex flex-col flex-1">
        <BackgroundLayer config={settingsConfig} />
        <div
          className={`floral-titlebar relative z-20 flex items-center justify-between h-11 bg-paper/84 backdrop-blur-md border-b border-paper-deep/25 shrink-0 select-none cursor-default ${
            isMacOS ? "pl-20 pr-5" : "pl-5 pr-0"
          }`}
          onMouseDown={handleTitleBarMouseDown}
        >
          {isMobile && mobilePane === "editor" ? (
            <>
              {/* v3.2.2：使用独立 React key 彻底阻断 editor ↔ list 切换时的 DOM 节点复用，
                  根治 mobileEditorBarRef 的行内 opacity:0 泄漏给主页右上角齿轮/信息/回收站变白消失；
                  同时移除 Tailwind v4 独立 translate 属性类 (-translate-x-3)，根治左滑结束「素记」12px 突变 */}
              <div
                key="mobile-titlebar-home-mirror"
                ref={mobileHomeBarRef}
                aria-hidden="true"
                className="pointer-events-none absolute inset-0 flex items-center justify-between pl-[14px] pr-[10px] opacity-0"
              >
                <div className="flex items-center gap-2.5 min-w-0">
                  <SujiLogo size={24} className="shrink-0" />
                  <span className="text-[18px] font-serif font-semibold text-ink tracking-wide leading-none">
                    素记
                  </span>
                  {vaultOpen && (
                    <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-bamboo/15 border border-bamboo/35 text-[11px] font-medium text-bamboo shrink-0">
                      暗匣 · 落锁
                    </span>
                  )}
                </div>
                <div className="flex items-center text-ink-faint">
                  {settingsConfig?.showVaultTopbarButton && !vaultOpen && (
                    <span className="w-10 h-11 flex items-center justify-center">
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="4" y="11" width="16" height="10" rx="2.5" />
                        <path d="M8 11V7a4 4 0 0 1 8 0v4" />
                      </svg>
                    </span>
                  )}
                  <span className="w-8 h-11 flex items-center justify-center">
                    <span
                      className={`w-[6.5px] h-[6.5px] rounded-full ${
                        syncStatus.syncing
                          ? "bg-bamboo"
                          : !syncStatus.enabled
                            ? "bg-amber-500/70"
                            : syncStatus.trustedCount > 0
                              ? "bg-bamboo/65"
                              : "bg-ink-ghost/55"
                      }`}
                    />
                  </span>
                  <span className="w-10 h-11 flex items-center justify-center">
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6M10 11v5M14 11v5" />
                    </svg>
                  </span>
                  <span className="w-10 h-11 flex items-center justify-center">
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <circle cx="12" cy="12" r="3" />
                      <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06A1.65 1.65 0 0 0 4.68 15a1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06A1.65 1.65 0 0 0 9 4.68a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06A1.65 1.65 0 0 0 19.4 9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z" />
                    </svg>
                  </span>
                  <span className="w-10 h-11 flex items-center justify-center">
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <circle cx="12" cy="12" r="10" />
                      <path d="M12 16v-4" />
                      <path d="M12 8h.01" />
                    </svg>
                  </span>
                </div>
              </div>
              <div
                key="mobile-titlebar-editor"
                ref={mobileEditorBarRef}
                className="relative z-10 w-full flex items-center justify-between"
              >
                <div className="flex items-center gap-1.5 min-w-0">
                  <button
                    type="button"
                    onClick={returnToMobileList}
                    className="floral-mobile-back h-9 pl-1 pr-2.5 -ml-1.5 inline-flex items-center gap-0.5 rounded-full text-bamboo hover:bg-bamboo-mist/40 cursor-pointer shrink-0"
                    title={t("main.window.backToNotes", { defaultValue: "返回笔记列表" })}
                    aria-label={t("main.window.backToNotes", { defaultValue: "返回笔记列表" })}
                  >
                    <svg
                      width="18"
                      height="18"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <path d="M15 18l-6-6 6-6" />
                    </svg>
                    <span className="text-[14px] font-body font-medium leading-none">笔记</span>
                  </button>
                  <span
                    key={saveState}
                    className={`inline-flex items-center gap-1 text-[10.5px] font-mono tabular-nums truncate ${
                      saveState === "error"
                        ? "text-red-400"
                        : saveState === "dirty"
                          ? "text-amber-500/80"
                          : "text-ink-ghost/75"
                    }`}
                  >
                    <span
                      className={`w-1.5 h-1.5 rounded-full shrink-0 ${
                        saveState === "error"
                          ? "bg-red-400"
                          : saveState === "dirty"
                            ? "bg-amber-500/80"
                            : saveState === "saving"
                              ? "bg-bamboo animate-pulse"
                              : "bg-bamboo/55"
                      }`}
                    />
                    <span>{saveStateLabel[saveState]}</span>
                  </span>
                </div>

                <div className="flex items-center gap-1 shrink-0">
                  {(isPlainNote || renderMode === "edit") && (
                    <>
                      <button
                        type="button"
                        onMouseDown={(event) => event.preventDefault()}
                        onClick={handleUndo}
                        disabled={!selectedId}
                        className="w-8 h-8 flex items-center justify-center rounded-full text-ink-soft hover:bg-paper-warm/70 cursor-pointer disabled:opacity-30"
                        title={t("main.editor.undoLabel", { defaultValue: "撤销" })}
                        aria-label={t("main.editor.undoLabel", { defaultValue: "撤销" })}
                      >
                        <svg
                          width="15"
                          height="15"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                        >
                          <path d="M9 14 4 9l5-5" />
                          <path d="M4 9h10a6 6 0 0 1 0 12h-1" />
                        </svg>
                      </button>
                      <button
                        type="button"
                        onMouseDown={(event) => event.preventDefault()}
                        onClick={handleRedo}
                        disabled={!selectedId}
                        className="w-8 h-8 flex items-center justify-center rounded-full text-ink-soft hover:bg-paper-warm/70 cursor-pointer disabled:opacity-30"
                        title={t("main.editor.redoLabel", { defaultValue: "重做" })}
                        aria-label={t("main.editor.redoLabel", { defaultValue: "重做" })}
                      >
                        <svg
                          width="15"
                          height="15"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                          style={{ transform: "scaleX(-1)" }}
                        >
                          <path d="M9 14 4 9l5-5" />
                          <path d="M4 9h10a6 6 0 0 1 0 12h-1" />
                        </svg>
                      </button>
                    </>
                  )}

                  {floatingBubbleActive && (
                    <button
                      type="button"
                      onClick={() => void handleCollapseToBubble()}
                      className="h-8 px-2.5 inline-flex items-center gap-1 rounded-full bg-bamboo-mist/85 text-bamboo text-[11.5px] font-medium cursor-pointer shrink-0"
                      title="保存并收起为桌面悬浮球"
                    >
                      <svg
                        width="12"
                        height="12"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <circle cx="12" cy="12" r="9" />
                        <path d="M9 12h6" />
                      </svg>
                      <span>悬浮球</span>
                    </button>
                  )}

                  {!isPlainNote && (
                    <button
                      type="button"
                      onClick={() => {
                        if (renderMode === "edit") {
                          (document.activeElement as HTMLElement | null)?.blur();
                          void saveCurrentNote();
                          setViewMode("preview");
                        } else {
                          setViewMode("edit");
                          focusEditorAtEnd();
                        }
                      }}
                      className={`h-8 px-3 rounded-full text-[12px] font-medium cursor-pointer shrink-0 ${
                        renderMode === "edit"
                          ? "bg-bamboo text-cloud"
                          : "bg-bamboo-mist/85 text-bamboo"
                      }`}
                    >
                      {renderMode === "edit"
                        ? t("settings.defaultView.preview", { defaultValue: "预览" })
                        : t("settings.defaultView.edit", { defaultValue: "编辑" })}
                    </button>
                  )}

                  <div ref={mobileEditorMoreRef} className="relative">
                    <button
                      type="button"
                      onClick={() => {
                        setDeleteConfirm(false);
                        setMobileEditorMoreOpen((open) => !open);
                      }}
                      className={`w-8 h-8 rounded-full flex items-center justify-center cursor-pointer transition-colors ${
                        mobileEditorMoreOpen
                          ? "bg-bamboo-mist text-bamboo"
                          : "text-ink-soft hover:bg-paper-warm/70"
                      }`}
                      title="更多操作"
                      aria-label="更多操作"
                    >
                      <svg
                        width="16"
                        height="16"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <circle cx="5" cy="12" r="1.4" fill="currentColor" />
                        <circle cx="12" cy="12" r="1.4" fill="currentColor" />
                        <circle cx="19" cy="12" r="1.4" fill="currentColor" />
                      </svg>
                    </button>
                    {mobileEditorMoreOpen && (
                      <div
                        className="animate-menu-enter floral-glass-pill fixed right-3 z-[9990] w-56 max-h-[calc(100dvh-96px)] overflow-y-auto rounded-2xl py-1.5"
                        style={{ top: "calc(var(--floral-safe-top, 28px) + 52px)" }}
                        onMouseDown={(e) => e.stopPropagation()}
                      >
                        <button
                          type="button"
                          disabled={!selectedId || saveState === "saving"}
                          onClick={() => {
                            setMobileEditorMoreOpen(false);
                            void saveCurrentNote(true);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 flex items-center justify-between cursor-pointer disabled:opacity-40"
                        >
                          <span>{t("common.save", { defaultValue: "立即保存" })}</span>
                          <span className="text-[11px] text-ink-ghost font-mono">
                            {saveStateLabel[saveState]}
                          </span>
                        </button>
                        <button
                          type="button"
                          disabled={!selectedId}
                          onClick={() => {
                            setMobileEditorMoreOpen(false);
                            void handleOpenPosterForNote();
                          }}
                          className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 flex items-center justify-between cursor-pointer disabled:opacity-40"
                        >
                          <span>生成素记长图</span>
                          <span className="text-[11px] text-ink-ghost">分享海报</span>
                        </button>
                        {selectedId && !isExternal && (
                          <>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                void handleTogglePin(selectedId);
                              }}
                              className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 cursor-pointer"
                            >
                              {selectedNote?.pinned
                                ? t("noteMenu.unpin", { defaultValue: "取消置顶" })
                                : t("noteMenu.pin", { defaultValue: "置顶笔记" })}
                            </button>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                setMobileMoveCategoryNoteId(selectedId);
                              }}
                              className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 cursor-pointer"
                            >
                              {t("noteMenu.moveToCategory", { defaultValue: "移动到分类" })}
                            </button>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                handleSetNotePrivacy(
                                  selectedId,
                                  selectedNote?.privacy === "masked" ? "" : "masked",
                                );
                              }}
                              className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 flex items-center justify-between cursor-pointer"
                            >
                              <span>
                                {selectedNote?.privacy === "masked"
                                  ? "取消防窥隐藏"
                                  : "防窥隐藏内容"}
                              </span>
                              <span className="text-[11px] text-ink-ghost">
                                {selectedNote?.privacy === "masked" ? "已开启" : "列表遮罩"}
                              </span>
                            </button>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                handleSetNotePrivacy(
                                  selectedId,
                                  selectedNote?.privacy === "vault" ? "" : "vault",
                                );
                              }}
                              className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-bamboo hover:bg-bamboo-mist/50 flex items-center justify-between cursor-pointer"
                            >
                              <span>
                                {selectedNote?.privacy === "vault"
                                  ? "移出私密暗匣"
                                  : "移入私密暗匣"}
                              </span>
                              <span className="text-[11px] text-bamboo/75">
                                {selectedNote?.privacy === "vault" ? "恢复显示" : "彻底隐藏"}
                              </span>
                            </button>
                            <div className="my-1 border-t border-paper-deep/30" />
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                handlePickImages();
                              }}
                              className="w-full px-3.5 py-2.5 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 cursor-pointer"
                            >
                              {t("main.toolbar.insertImage", { defaultValue: "插入图片" })}
                            </button>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                void handlePasteClipboardImage();
                              }}
                              className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 cursor-pointer"
                            >
                              {t("main.toolbar.pasteImage", { defaultValue: "粘贴剪贴板图片" })}
                            </button>
                            <button
                              type="button"
                              onClick={() => {
                                setMobileEditorMoreOpen(false);
                                void handleToggleRecording();
                              }}
                              className={`w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] hover:bg-bamboo-mist/50 cursor-pointer ${
                                recorder.isRecording ? "text-red-500 font-medium" : "text-ink-soft"
                              }`}
                            >
                              {recorder.isRecording
                                ? t("main.toolbar.stopRecording", { defaultValue: "停止录音" })
                                : t("main.toolbar.startRecording", { defaultValue: "开始录音" })}
                            </button>
                          </>
                        )}
                        <div className="my-1 border-t border-paper-deep/30" />
                        <button
                          type="button"
                          onClick={() => {
                            setMobileEditorMoreOpen(false);
                            setSyncPopoverOpen(true);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 flex items-center justify-between cursor-pointer"
                        >
                          <span>局域网同步</span>
                          <span
                            className={`w-2 h-2 rounded-full ${
                              syncStatus.syncing
                                ? "bg-bamboo animate-sync-breathe"
                                : !syncStatus.enabled
                                  ? "bg-amber-500"
                                  : syncStatus.trustedCount > 0
                                    ? "bg-bamboo"
                                    : "bg-ink-ghost/60"
                            }`}
                          />
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setMobileEditorMoreOpen(false);
                            void handleOpenSettings();
                          }}
                          className="w-full px-3.5 py-2.5 border-t border-paper-deep/20 text-left text-[13px] text-ink-soft hover:bg-bamboo-mist/50 cursor-pointer"
                        >
                          {t("main.window.settings", { defaultValue: "设置" })}
                        </button>
                        {selectedId && (
                          <>
                            <div className="my-1 border-t border-paper-deep/30" />
                            {deleteConfirm ? (
                              <div className="px-3.5 py-2 space-y-2">
                                <div className="text-[11.5px] text-red-500">
                                  {t("main.editor.confirmDelete", {
                                    defaultValue: "确认移入回收站？",
                                  })}
                                </div>
                                <div className="flex items-center gap-2">
                                  <button
                                    type="button"
                                    onClick={() => {
                                      setDeleteConfirm(false);
                                      setMobileEditorMoreOpen(false);
                                      void handleDeleteNote();
                                    }}
                                    className="flex-1 h-8 rounded-xl bg-red-500 text-white text-[12px] font-medium cursor-pointer"
                                  >
                                    {t("common.delete", { defaultValue: "移入回收站" })}
                                  </button>
                                  <button
                                    type="button"
                                    onClick={() => setDeleteConfirm(false)}
                                    className="px-3 h-8 rounded-xl bg-paper-warm text-ink-soft text-[12px] cursor-pointer"
                                  >
                                    {t("common.cancel", { defaultValue: "取消" })}
                                  </button>
                                </div>
                              </div>
                            ) : (
                              <button
                                type="button"
                                onClick={() => setDeleteConfirm(true)}
                                className="w-full px-3.5 py-2.5 text-left text-[13px] text-red-500 hover:bg-danger-bg cursor-pointer"
                              >
                                {t("noteMenu.delete", { defaultValue: "移入回收站" })}
                              </button>
                            )}
                          </>
                        )}
                      </div>
                    )}
                  </div>
                </div>
              </div>
            </>
          ) : (
            <>
              <div key="home-titlebar-left" className="flex items-center gap-2.5 min-w-0">
                <div
                  data-no-window-drag="true"
                  className="relative flex items-center gap-2.5 select-none cursor-pointer"
                  title={isMobile ? undefined : "双击可开启或落锁私密暗匣（Ctrl+Shift+L）"}
                  onMouseDown={!isMobile ? (e) => e.stopPropagation() : undefined}
                  onDoubleClick={
                    !isMobile
                      ? (e) => {
                          e.stopPropagation();
                          triggerLogoRipple();
                          void handleRequestOpenVault();
                        }
                      : undefined
                  }
                  onTouchStart={
                    isMobile
                      ? () => {
                          if (logoLongPressTimerRef.current !== null) {
                            window.clearTimeout(logoLongPressTimerRef.current);
                          }
                          logoLongPressTimerRef.current = window.setTimeout(() => {
                            logoLongPressTimerRef.current = null;
                            triggerNativeHaptic("confirm");
                            triggerLogoRipple();
                            void handleRequestOpenVault();
                          }, 460);
                        }
                      : undefined
                  }
                  onTouchEnd={
                    isMobile
                      ? () => {
                          if (logoLongPressTimerRef.current !== null) {
                            window.clearTimeout(logoLongPressTimerRef.current);
                            logoLongPressTimerRef.current = null;
                          }
                        }
                      : undefined
                  }
                  onTouchCancel={
                    isMobile
                      ? () => {
                          if (logoLongPressTimerRef.current !== null) {
                            window.clearTimeout(logoLongPressTimerRef.current);
                            logoLongPressTimerRef.current = null;
                          }
                        }
                      : undefined
                  }
                  onTouchMove={
                    isMobile
                      ? () => {
                          if (logoLongPressTimerRef.current !== null) {
                            window.clearTimeout(logoLongPressTimerRef.current);
                            logoLongPressTimerRef.current = null;
                          }
                        }
                      : undefined
                  }
                >
                  {logoRipple ? <span className="suji-logo-ripple" aria-hidden="true" /> : null}
                  <SujiLogo size={isMobile ? 24 : 20} className="shrink-0" />
                  <span
                    className={
                      isMobile
                        ? "text-[18px] font-serif font-semibold text-ink tracking-wide leading-none"
                        : "text-[15px] font-serif font-medium text-ink-soft tracking-wide leading-none"
                    }
                  >
                    素记
                  </span>
                </div>
                {vaultOpen ? (
                  <button
                    type="button"
                    onClick={() => handleLockVault(false)}
                    className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-bamboo/15 border border-bamboo/35 text-[11px] font-medium text-bamboo hover:bg-bamboo/25 transition-colors cursor-pointer shrink-0"
                    title="立即落锁暗匣"
                  >
                    <svg
                      width="11"
                      height="11"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.3"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <rect x="4" y="11" width="16" height="10" rx="2.5" />
                      <path d="M8 11V7a4 4 0 0 1 8 0v4" />
                    </svg>
                    <span>暗匣 · 落锁</span>
                  </button>
                ) : !isMobile ? (
                  <>
                    <span className="text-[11px] text-ink-ghost font-body leading-none translate-y-px">
                      —
                    </span>
                    <span
                      className="text-[11px] text-ink-faint font-body truncate max-w-[240px] leading-none translate-y-px"
                      title={t("main.header.currentNoteTitle", {
                        defaultValue: "当前笔记标题",
                      })}
                    >
                      {title ||
                        (selectedNote?.privacy === "masked"
                          ? t("common.privateNote", { defaultValue: "私密笔记" })
                          : displayPreview(selectedNote?.preview ?? "")) ||
                        t("common.untitledNote", { defaultValue: "无标题笔记" })}
                    </span>
                  </>
                ) : null}
              </div>
              <div key="home-titlebar-right" className="flex items-center">
                {settingsConfig?.showVaultTopbarButton && !vaultOpen && (
                  <button
                    type="button"
                    onClick={() => void handleRequestOpenVault()}
                    className="floral-titlebar-icon-btn w-10 h-11 flex items-center justify-center text-ink-ghost hover:text-bamboo hover:bg-paper-warm transition-all cursor-pointer"
                    title="开启私密暗匣"
                    aria-label="开启私密暗匣"
                  >
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <rect x="4" y="11" width="16" height="10" rx="2.5" />
                      <path d="M8 11V7a4 4 0 0 1 8 0v4" />
                    </svg>
                  </button>
                )}
                <div ref={syncPopoverRef} className="relative flex items-center">
                  <button
                    type="button"
                    onClick={() => setSyncPopoverOpen((open) => !open)}
                    className="floral-titlebar-icon-btn w-8 h-11 flex items-center justify-center hover:bg-paper-warm transition-colors cursor-pointer"
                    title={
                      syncStatus.syncing
                        ? "局域网同步中…"
                        : !syncStatus.enabled
                          ? "局域网同步已关闭"
                          : syncStatus.lastResult
                            ? describeSyncResult(syncStatus.lastResult)
                            : syncStatus.trustedCount > 0
                              ? `局域网同步就绪（已配对 ${syncStatus.trustedCount} 台设备）`
                              : "局域网同步待配对"
                    }
                    aria-label="同步状态"
                  >
                    <span
                      className={`w-[6.5px] h-[6.5px] rounded-full transition-colors ${
                        syncStatus.syncing
                          ? "bg-bamboo animate-sync-breathe"
                          : !syncStatus.enabled
                            ? "bg-amber-500/70"
                            : syncStatus.lastResult?.status === "failed" ||
                                syncStatus.lastResult?.status === "aborted"
                              ? "bg-red-400/85"
                              : syncStatus.trustedCount > 0
                                ? "bg-bamboo/65"
                                : "bg-ink-ghost/55"
                      }`}
                    />
                  </button>
                  {!isMobile && syncPopoverOpen && (
                    <div
                      className="animate-menu-enter floral-glass-pill absolute right-0 top-full mt-1.5 z-50 w-64 rounded-2xl p-3 space-y-2.5"
                      onMouseDown={(e) => e.stopPropagation()}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2 min-w-0">
                          <span
                            className={`w-2 h-2 rounded-full shrink-0 ${
                              syncStatus.syncing
                                ? "bg-bamboo animate-sync-breathe"
                                : !syncStatus.enabled
                                  ? "bg-amber-500"
                                  : syncStatus.lastResult?.status === "failed"
                                    ? "bg-red-400"
                                    : syncStatus.trustedCount > 0
                                      ? "bg-bamboo"
                                      : "bg-ink-ghost"
                            }`}
                          />
                          <span className="text-[12px] font-display font-medium text-ink truncate">
                            {syncStatus.syncing
                              ? "局域网同步中…"
                              : !syncStatus.enabled
                                ? "同步已关闭"
                                : syncStatus.trustedCount > 0
                                  ? `已配对 ${syncStatus.trustedCount} 台设备`
                                  : "局域网同步待配对"}
                          </span>
                        </div>
                        {syncStatus.lastAt && (
                          <span className="text-[10px] font-mono text-ink-ghost tabular-nums shrink-0">
                            {new Date(syncStatus.lastAt).toLocaleTimeString([], {
                              hour: "2-digit",
                              minute: "2-digit",
                              second: "2-digit",
                            })}
                          </span>
                        )}
                      </div>
                      <p className="text-[11px] text-ink-faint leading-relaxed">
                        {syncStatus.lastResult
                          ? describeSyncResult(syncStatus.lastResult)
                          : syncStatus.enabled
                            ? "同一 WiFi 下后台自动静默同步，无需云端与账号。"
                            : "可在设置中重新开启局域网同步。"}
                      </p>
                      <div className="flex items-center gap-1.5 pt-0.5">
                        <button
                          type="button"
                          disabled={syncStatus.syncing || !syncStatus.enabled}
                          onClick={() => void handleQuickTriggerSync()}
                          className="flex-1 h-7 rounded-lg bg-bamboo text-cloud text-[11px] font-medium hover:bg-bamboo-light transition-colors cursor-pointer disabled:opacity-45"
                        >
                          {syncStatus.syncing ? "同步中…" : "立即同步"}
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setSyncPopoverOpen(false);
                            void handleOpenSettings();
                          }}
                          className="h-7 px-2.5 rounded-lg border border-paper-deep/60 text-[11px] text-ink-soft hover:text-bamboo hover:border-bamboo/40 transition-colors cursor-pointer"
                        >
                          设置
                        </button>
                      </div>
                    </div>
                  )}
                </div>
                {!isMobile && (
                  <button
                    type="button"
                    onClick={openCategoryBrowser}
                    className="w-10 h-11 flex items-center justify-center text-ink-ghost hover:text-bamboo hover:bg-paper-warm transition-all cursor-pointer"
                    title={t("main.category.browserTitle", { defaultValue: "分类" })}
                    aria-label={t("main.category.browserTitle", { defaultValue: "分类" })}
                  >
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
                    </svg>
                  </button>
                )}
                <button
                  type="button"
                  onClick={openTrash}
                  className="floral-titlebar-icon-btn w-10 h-11 flex items-center justify-center text-ink-ghost hover:text-bamboo hover:bg-paper-warm transition-all cursor-pointer"
                  title={t("main.trash.title", { defaultValue: "回收站" })}
                  aria-label={t("main.trash.title", { defaultValue: "回收站" })}
                >
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6M10 11v5M14 11v5" />
                  </svg>
                </button>
                <button
                  onClick={() => void handleOpenNotepad()}
                  className="floral-desktop-only floral-titlebar-icon-btn w-10 h-11 flex items-center justify-center text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50 transition-all cursor-pointer"
                  title={t("main.window.quickNotepad", { defaultValue: "快捷便签" })}
                >
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <path d="M4 4h16v14H7l-3 3V4z" />
                    <path d="M8 9h8M8 13h5" />
                  </svg>
                </button>
                <button
                  onClick={() => void handleOpenSettings()}
                  className="floral-titlebar-icon-btn w-10 h-11 flex items-center justify-center text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer"
                  title={t("main.window.settings", { defaultValue: "设置" })}
                >
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <circle cx="12" cy="12" r="3" />
                    <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06A1.65 1.65 0 0 0 4.68 15a1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06A1.65 1.65 0 0 0 9 4.68a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06A1.65 1.65 0 0 0 19.4 9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z" />
                  </svg>
                </button>
                <button
                  onClick={handleOpenAbout}
                  className={`floral-titlebar-icon-btn h-11 flex items-center justify-center overflow-hidden text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-[width,padding,gap,background-color,color] duration-300 ease-[cubic-bezier(0.22,1,0.36,1)] cursor-pointer ${
                    aboutButtonExpanded ? "w-[72px] gap-1.5 px-3" : "w-10 gap-0 px-0"
                  }`}
                  title={aboutButtonTitle}
                  aria-label={aboutButtonTitle}
                >
                  {aboutUpdateReminder.hasPendingUpdate ? (
                    <svg
                      data-testid="main-about-update-icon"
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <circle cx="12" cy="12" r="9" />
                      <path d="M12 16V8" />
                      <path d="m8.5 11.5 3.5-3.5 3.5 3.5" />
                    </svg>
                  ) : (
                    <svg
                      data-testid="main-about-info-icon"
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <circle cx="12" cy="12" r="10" />
                      <path d="M12 16v-4" />
                      <path d="M12 8h.01" />
                    </svg>
                  )}
                  {aboutUpdateReminder.hasPendingUpdate ? (
                    <span
                      data-testid="main-about-update-label"
                      className={`overflow-hidden whitespace-nowrap text-[11px] font-body leading-none transition-[max-width,opacity,transform] duration-300 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                        aboutButtonExpanded
                          ? "max-w-[24px] translate-x-0 opacity-100"
                          : "max-w-0 translate-x-1 opacity-0"
                      }`}
                    >
                      {aboutButtonLabel}
                    </span>
                  ) : null}
                </button>

                {!isMacOS && !capabilities.mobile && (
                  <>
                    <div className="w-px h-4 bg-paper-deep/30 mx-0.5" />

                    <button
                      onClick={handleMinimize}
                      className="w-11 h-11 flex items-center justify-center text-ink-ghost hover:text-ink-soft hover:bg-paper-warm transition-all cursor-pointer"
                      title={t("main.window.minimize", { defaultValue: "最小化" })}
                    >
                      <svg width="12" height="12" viewBox="0 0 12 12">
                        <rect x="1" y="5.5" width="10" height="1" fill="currentColor" rx="0.5" />
                      </svg>
                    </button>
                    <button
                      onClick={handleMaximize}
                      className="w-11 h-11 flex items-center justify-center text-ink-ghost hover:text-ink-soft hover:bg-paper-warm transition-all cursor-pointer"
                      title={
                        isMaximized
                          ? t("main.window.restore", { defaultValue: "还原" })
                          : t("main.window.maximize", { defaultValue: "最大化" })
                      }
                    >
                      {isMaximized ? (
                        <svg
                          width="12"
                          height="12"
                          viewBox="0 0 12 12"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="1.2"
                        >
                          <rect x="3" y="3" width="7" height="7" rx="1" />
                          <path d="M3 5H2V2a1 1 0 0 1 1-1h5v1" />
                        </svg>
                      ) : (
                        <svg
                          width="12"
                          height="12"
                          viewBox="0 0 12 12"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="1.2"
                        >
                          <rect x="1.5" y="1.5" width="9" height="9" rx="1.5" />
                        </svg>
                      )}
                    </button>
                    <button
                      onClick={handleClose}
                      className="w-11 h-11 flex items-center justify-center text-ink-ghost hover:text-red-500 hover:bg-danger-bg transition-all cursor-pointer"
                      title={t("main.window.close", { defaultValue: "关闭" })}
                    >
                      <svg
                        width="12"
                        height="12"
                        viewBox="0 0 12 12"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="1.5"
                        strokeLinecap="round"
                      >
                        <path d="M2 2l8 8M10 2l-8 8" />
                      </svg>
                    </button>
                  </>
                )}
              </div>
            </>
          )}
        </div>
        {isMobile && syncPopoverOpen && (
          <div
            ref={mobileSyncPopoverRef}
            className="animate-menu-enter floral-glass-pill fixed left-3 right-3 mx-auto max-w-[340px] z-[9990] rounded-2xl p-3.5 space-y-2.5"
            style={{ top: "calc(var(--floral-safe-top, 28px) + 52px)" }}
            onMouseDown={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between gap-2">
              <div className="flex items-center gap-2 min-w-0">
                <span
                  className={`w-2 h-2 rounded-full shrink-0 ${
                    syncStatus.syncing
                      ? "bg-bamboo animate-sync-breathe"
                      : !syncStatus.enabled
                        ? "bg-amber-500"
                        : syncStatus.lastResult?.status === "failed"
                          ? "bg-red-400"
                          : syncStatus.trustedCount > 0
                            ? "bg-bamboo"
                            : "bg-ink-ghost"
                  }`}
                />
                <span className="text-[12.5px] font-display font-medium text-ink truncate">
                  {syncStatus.syncing
                    ? "局域网同步中…"
                    : !syncStatus.enabled
                      ? "同步已关闭"
                      : syncStatus.trustedCount > 0
                        ? `已配对 ${syncStatus.trustedCount} 台设备`
                        : "局域网同步待配对"}
                </span>
              </div>
              {syncStatus.lastAt && (
                <span className="text-[10px] font-mono text-ink-ghost tabular-nums shrink-0">
                  {new Date(syncStatus.lastAt).toLocaleTimeString([], {
                    hour: "2-digit",
                    minute: "2-digit",
                    second: "2-digit",
                  })}
                </span>
              )}
            </div>
            <p className="text-[11.5px] text-ink-faint leading-relaxed">
              {syncStatus.lastResult
                ? describeSyncResult(syncStatus.lastResult)
                : syncStatus.enabled
                  ? "同一 WiFi 下后台自动静默同步，无需云端与账号。"
                  : "可在设置中重新开启局域网同步。"}
            </p>
            <div className="flex items-center gap-2 pt-0.5">
              <button
                type="button"
                disabled={syncStatus.syncing || !syncStatus.enabled}
                onClick={() => void handleQuickTriggerSync()}
                className="flex-1 h-8 rounded-xl bg-bamboo text-cloud text-[12px] font-medium hover:bg-bamboo-light transition-colors cursor-pointer disabled:opacity-45"
              >
                {syncStatus.syncing ? "同步中…" : "立即同步"}
              </button>
              <button
                type="button"
                onClick={() => {
                  setSyncPopoverOpen(false);
                  void handleOpenSettings();
                }}
                className="h-8 px-4 rounded-xl border border-paper-deep/60 text-[12px] text-ink-soft hover:text-bamboo hover:border-bamboo/40 transition-colors cursor-pointer"
              >
                设置
              </button>
            </div>
          </div>
        )}

        <div className="floral-main-row relative z-10 flex flex-1 min-h-0">
          <div
            ref={sidebarRef}
            className={`floral-sidebar floral-paper-surface border-r border-paper-deep/25 bg-paper/45 shrink-0 overflow-hidden ${
              isResizingSidebar ? "transition-none" : "transition-[width] duration-200 ease-out"
            }`}
            style={{ width: sidebarCollapsed ? 0 : sidebarWidth }}
          >
            <div
              ref={sidebarInnerRef}
              className="floral-sidebar-inner relative flex flex-col h-full"
              style={{ width: `${sidebarWidth}px` }}
            >
              {!isMobile ? (
                <div className="px-3 pt-3 pb-2 shrink-0">
                  <div className="flex items-center gap-2 px-3 h-8 rounded-full bg-cloud/75 border border-paper-deep/35 shadow-[inset_0_1px_0_rgba(255,255,255,0.65)] focus-within:border-bamboo/40 focus-within:bg-cloud transition-all">
                    <svg
                      width="13"
                      height="13"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.5"
                      strokeLinecap="round"
                      className="text-ink-ghost shrink-0"
                    >
                      <circle cx="11" cy="11" r="8" />
                      <path d="m21 21-4.35-4.35" />
                    </svg>
                    <input
                      type="text"
                      value={searchQuery}
                      onChange={(event) => setSearchQuery(event.target.value)}
                      placeholder={t("main.sidebar.searchPlaceholder", {
                        defaultValue: "搜索笔记…",
                      })}
                      className="flex-1 text-[12px] font-body text-ink placeholder:text-ink-ghost/60 bg-transparent"
                    />
                    {searchQuery ? (
                      <button
                        onClick={() => setSearchQuery("")}
                        className="text-ink-ghost hover:text-ink-faint transition-colors cursor-pointer"
                        title={t("main.sidebar.clearSearch", { defaultValue: "清空搜索" })}
                      >
                        <svg
                          width="10"
                          height="10"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="3"
                          strokeLinecap="round"
                        >
                          <path d="M18 6L6 18M6 6l12 12" />
                        </svg>
                      </button>
                    ) : (
                      <button
                        type="button"
                        onClick={() => setCommandPaletteOpen(true)}
                        className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-paper-deep/50 text-[9.5px] font-mono text-ink-faint hover:text-bamboo hover:bg-bamboo-mist transition-colors cursor-pointer shrink-0"
                        title="打开全局快搜与命令面板（Ctrl+K）"
                      >
                        {isMacOS ? "⌘K" : "Ctrl K"}
                      </button>
                    )}
                  </div>
                </div>
              ) : (
                <div className="pt-1.5 shrink-0" />
              )}

              {!isMobile && (
                <div className="px-3 pb-2 shrink-0 space-y-1">
                  {/* v2.2.0：主按钮遵循全局「默认新建笔记类型」设置，旁边箭头可临时切换另一种格式。 */}
                  <div ref={newNoteMenuRef} className="relative">
                    <div className="flex items-center gap-1">
                      <button
                        onClick={() => void handleNewNote()}
                        className="min-w-0 flex-1 flex items-center gap-2 px-2.5 py-1.5 rounded-xl text-[12px] font-body text-bamboo hover:bg-bamboo-mist/60 transition-all cursor-pointer group"
                      >
                        <svg
                          width="13"
                          height="13"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.5"
                          strokeLinecap="round"
                          className="group-hover:rotate-90 transition-transform duration-200 shrink-0"
                        >
                          <path d="M12 5v14M5 12h14" />
                        </svg>
                        <span className="truncate">
                          {t("main.sidebar.newNote", { defaultValue: "新建笔记" })}
                        </span>
                      </button>
                      <button
                        type="button"
                        title={t("main.sidebar.chooseNoteKind", { defaultValue: "选择笔记类型" })}
                        onClick={() => setNewNoteMenuOpen((open) => !open)}
                        className="w-7 h-7 shrink-0 flex items-center justify-center rounded-xl text-[12px] text-bamboo hover:bg-bamboo-mist/60 transition-all cursor-pointer"
                      >
                        ▾
                      </button>
                      <button
                        type="button"
                        title={recorder.isRecording ? "结束语音速记" : "快速语音速记"}
                        aria-label={recorder.isRecording ? "结束语音速记" : "快速语音速记"}
                        onClick={() => void handleStartQuickVoice()}
                        className={`w-7 h-7 shrink-0 flex items-center justify-center rounded-xl transition-all cursor-pointer ${
                          recorder.isRecording
                            ? "bg-red-500 text-white shadow-xs"
                            : "text-bamboo hover:bg-bamboo-mist/60"
                        }`}
                      >
                        <svg
                          width="13.5"
                          height="13.5"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.1"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                        >
                          <rect x="9" y="2" width="6" height="12" rx="3" />
                          <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                        </svg>
                      </button>
                    </div>
                    {newNoteMenuOpen && (
                      <div className="animate-menu-enter floral-glass-pill absolute left-0 right-0 top-full mt-1 z-40 rounded-2xl py-1 overflow-hidden">
                        <button
                          type="button"
                          onClick={() => void handleNewNote("markdown")}
                          className="w-full text-left px-3 py-2 hover:bg-bamboo-mist/40 cursor-pointer"
                        >
                          <span className="flex items-center justify-between gap-1 text-[12px] text-ink-soft">
                            <span>
                              {t("main.sidebar.kindMarkdown", { defaultValue: "Markdown 笔记" })}
                            </span>
                            {defaultNoteKind === "markdown" && (
                              <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-bamboo/12 text-bamboo text-[9.5px] font-medium">
                                默认
                              </span>
                            )}
                          </span>
                          <span className="block text-[10px] text-ink-ghost/70">
                            {t("main.sidebar.kindMarkdownHint", {
                              defaultValue: "源码编辑，兼容已有笔记",
                            })}
                          </span>
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleNewNote("plain")}
                          className="w-full text-left px-3 py-2 border-t border-paper-deep/20 hover:bg-bamboo-mist/40 cursor-pointer"
                        >
                          <span className="flex items-center justify-between gap-1 text-[12px] text-ink-soft">
                            <span>{t("main.sidebar.kindPlain", { defaultValue: "普通笔记" })}</span>
                            {defaultNoteKind === "plain" && (
                              <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-bamboo/12 text-bamboo text-[9.5px] font-medium">
                                默认
                              </span>
                            )}
                          </span>
                          <span className="block text-[10px] text-ink-ghost/70">
                            {t("main.sidebar.kindPlainHint", {
                              defaultValue: "记事本式，图片直接显示",
                            })}
                          </span>
                        </button>
                      </div>
                    )}
                  </div>
                  <button
                    onClick={() => void handleImportNote()}
                    className="w-full flex items-center gap-2 px-2.5 py-1.5 rounded-lg text-[12px] font-body text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/50 transition-all cursor-pointer group"
                  >
                    <svg
                      width="13"
                      height="13"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <path d="M12 3v12" />
                      <path d="m7 10 5 5 5-5" />
                      <path d="M5 21h14" />
                    </svg>
                    <span>
                      {t("main.sidebar.importMarkdown", { defaultValue: "导入 Markdown" })}
                    </span>
                  </button>
                </div>
              )}

              <CategoryBreadcrumbBar
                activeCategory={activeCategory}
                onSelectCategory={selectActiveCategory}
                t={t}
              />

              <div className="flex items-center justify-between px-4 pb-1.5 shrink-0">
                <span className="text-[10.5px] text-ink-ghost font-mono tracking-wider">
                  {vaultOpen ? (
                    <span className="text-bamboo font-medium">
                      暗匣 · {filteredNotes.length} 篇私密笔记
                      {isMobile ? " · 左滑落锁" : ""}
                    </span>
                  ) : (
                    <>
                      {t("common.noteCount", {
                        count: filteredNotes.length,
                        defaultValue: "{{count}} 篇笔记",
                      })}
                      {externalFiles.length > 0
                        ? ` · ${t("common.externalFileCount", {
                            count: externalFiles.length,
                            defaultValue: "{{count}} 个外部文件",
                          })}`
                        : ""}
                    </>
                  )}
                </span>
                <div className="flex items-center gap-1">
                  {listLayout === "list" && allSidebarCategoryPaths.length > 0 && (
                    <button
                      type="button"
                      onClick={toggleAllCategories}
                      className="w-6 h-6 flex items-center justify-center rounded-md text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50 transition-colors cursor-pointer"
                      title={
                        allCategoriesExpanded
                          ? t("main.category.collapseAll", { defaultValue: "全部收起" })
                          : t("main.category.expandAll", { defaultValue: "全部展开" })
                      }
                      aria-label={
                        allCategoriesExpanded
                          ? t("main.category.collapseAll", { defaultValue: "全部收起" })
                          : t("main.category.expandAll", { defaultValue: "全部展开" })
                      }
                    >
                      <svg
                        width="12"
                        height="12"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.1"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        {allCategoriesExpanded ? (
                          <>
                            <polyline points="7 11 12 6 17 11" />
                            <polyline points="7 18 12 13 17 18" />
                          </>
                        ) : (
                          <>
                            <polyline points="7 6 12 11 17 6" />
                            <polyline points="7 13 12 18 17 13" />
                          </>
                        )}
                      </svg>
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={toggleListLayout}
                    className={`w-6 h-6 flex items-center justify-center rounded-md transition-colors cursor-pointer ${
                      listLayout === "wall"
                        ? "text-bamboo bg-bamboo-mist/70"
                        : "text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50"
                    }`}
                    title={listLayout === "wall" ? "切换为目录树清单" : "切换为双列图文卡片墙"}
                    aria-label={listLayout === "wall" ? "切换为目录树清单" : "切换为双列图文卡片墙"}
                  >
                    <svg
                      width="12"
                      height="12"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.1"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      {listLayout === "wall" ? (
                        <>
                          <line x1="4" y1="6" x2="20" y2="6" />
                          <line x1="4" y1="12" x2="20" y2="12" />
                          <line x1="4" y1="18" x2="20" y2="18" />
                        </>
                      ) : (
                        <>
                          <rect x="3" y="3" width="7.5" height="9" rx="1.5" />
                          <rect x="13.5" y="3" width="7.5" height="6" rx="1.5" />
                          <rect x="3" y="15" width="7.5" height="6" rx="1.5" />
                          <rect x="13.5" y="12" width="7.5" height="9" rx="1.5" />
                        </>
                      )}
                    </svg>
                  </button>
                  <button
                    onMouseDown={(e) => e.preventDefault()}
                    onClick={() => {
                      if (showCategoryInput && categoryInputValue.trim()) {
                        void handleCreateCategory();
                        return;
                      }
                      setShowCategoryInput(true);
                    }}
                    className="w-6 h-6 flex items-center justify-center rounded-md text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50 transition-colors cursor-pointer"
                    title={t("main.category.new", { defaultValue: "新建分类" })}
                    aria-label={t("main.category.new", { defaultValue: "新建分类" })}
                  >
                    <svg
                      width="12"
                      height="12"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.4"
                      strokeLinecap="round"
                    >
                      <path d="M12 5v14M5 12h14" />
                    </svg>
                  </button>
                </div>
              </div>

              {showCategoryInput && (
                <div className="px-3 pb-2 shrink-0">
                  <input
                    type="text"
                    autoFocus
                    value={categoryInputValue}
                    onChange={(e) => setCategoryInputValue(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") void handleCreateCategory();
                      if (e.key === "Escape") {
                        setShowCategoryInput(false);
                        setCategoryInputValue("");
                      }
                    }}
                    onBlur={() => void handleCreateCategory()}
                    placeholder={t("main.category.placeholder", {
                      defaultValue: "输入分类名…（A/B/C 可建多级）",
                    })}
                    className="w-full px-2.5 h-7 rounded-lg text-[12px] font-body text-ink bg-paper-warm/80 border border-paper-deep/40 focus:border-bamboo/30 placeholder:text-ink-ghost/60"
                  />
                </div>
              )}

              <TagFilterRibbon
                stats={ribbonTagStats}
                pinnedTags={pinnedTags}
                totalNoteCount={notesBeforeTagFilter.length}
                matchedNoteCount={filteredNotes.length}
                activeTags={activeTags}
                multiSelect={tagMultiSelect}
                isWallLayout={listLayout === "wall"}
                onToggleTag={handleToggleTagFilter}
                onClearTags={handleClearTags}
                onToggleMultiSelect={handleToggleTagMultiSelect}
                onTogglePinTag={onRibbonTogglePinTag}
                onMovePinnedTag={onRibbonMovePinnedTag}
                onRequestRenameTag={onRibbonRenameTag}
                onRequestGroupTag={onRibbonGroupTag}
                onRequestMergeTag={onRibbonMergeTag}
                onRequestDeleteTag={onRibbonDeleteTag}
              />

              <div
                ref={mobileListScrollRef}
                className={`suji-rubber-scroll relative flex-1 overflow-y-auto px-2 ${isMobile ? "pb-24" : "pb-2"}`}
                onScroll={() => {
                  if (swipedNoteId) setSwipedNoteId(null);
                  if (noteMenu) setNoteMenuClosing(true);
                  if (categoryMenu) setCategoryMenuClosing(true);
                }}
              >
                {isMobile && !vaultOpen && (
                  <div
                    ref={deepPullWrapRef}
                    data-armed="false"
                    className="pointer-events-none absolute left-1/2 top-0 z-10 flex items-center gap-1.5 px-3 py-1 rounded-full bg-cloud/88 border border-bamboo/30 text-[11px] font-medium text-bamboo shadow-sm backdrop-blur-md transition-[background-color,border-color] duration-150 data-[armed=true]:bg-bamboo data-[armed=true]:text-cloud data-[armed=true]:border-bamboo"
                    style={{
                      opacity: 0,
                      transform: "translate3d(-50%, -10px, 0) scale(0.92)",
                    }}
                  >
                    <span ref={deepPullIconRef} className="text-[11px] leading-none">
                      🔒
                    </span>
                    <span ref={deepPullTextRef} className="whitespace-nowrap">
                      继续下拉开启暗匣
                    </span>
                  </div>
                )}
                <div ref={mobileListContentRef} className="space-y-0.5">
                  {externalFiles.length > 0 && (
                    <>
                      <div className="px-3 py-1.5 text-[10px] text-ink-ghost/50 font-mono tracking-wider uppercase">
                        {t("main.externalFiles.title", { defaultValue: "外部文件" })}
                      </div>
                      {externalFiles.map((file) => {
                        const isSelected = file.id === selectedId;

                        return (
                          <button
                            key={file.id}
                            onClick={() => void handleSelectExternalFile(file.id)}
                            className={`w-full text-left rounded-xl px-3 py-2.5 transition-colors duration-150 cursor-pointer group relative ${
                              isSelected
                                ? "bg-bamboo-mist/70"
                                : "bg-transparent hover:bg-paper-warm/70"
                            }`}
                          >
                            <div
                              className={`absolute left-0 top-1/2 -translate-y-1/2 w-[3px] rounded-r-full bg-bamboo/60 transition-all duration-150 ${
                                isSelected ? "h-5 opacity-100" : "h-0 opacity-0"
                              }`}
                            />

                            <div className="flex items-baseline justify-between mb-0.5">
                              <span
                                className={`text-[13px] font-display font-medium truncate pr-2 transition-colors flex items-center gap-1.5 ${
                                  isSelected ? "text-bamboo" : "text-ink-soft"
                                }`}
                              >
                                <svg
                                  width="12"
                                  height="12"
                                  viewBox="0 0 24 24"
                                  fill="none"
                                  stroke="currentColor"
                                  strokeWidth="2"
                                  strokeLinecap="round"
                                  strokeLinejoin="round"
                                  className="shrink-0 opacity-60"
                                >
                                  <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
                                  <polyline points="14 2 14 8 20 8" />
                                </svg>
                                {file.title}
                              </span>
                              <button
                                onClick={(e) => {
                                  e.stopPropagation();
                                  handleRemoveExternalFile(file.id);
                                }}
                                className="opacity-0 group-hover:opacity-100 text-ink-ghost hover:text-red-400 transition-all p-0.5"
                                title={t("main.externalFiles.remove", {
                                  defaultValue: "从列表移除",
                                })}
                              >
                                <svg
                                  width="12"
                                  height="12"
                                  viewBox="0 0 24 24"
                                  fill="none"
                                  stroke="currentColor"
                                  strokeWidth="2"
                                  strokeLinecap="round"
                                >
                                  <line x1="18" y1="6" x2="6" y2="18" />
                                  <line x1="6" y1="6" x2="18" y2="18" />
                                </svg>
                              </button>
                            </div>

                            <p className="text-[11px] text-ink-ghost leading-relaxed line-clamp-2 group-hover:text-ink-faint transition-colors pl-[18px]">
                              {file.filePath}
                            </p>
                          </button>
                        );
                      })}
                    </>
                  )}

                  {listLayout === "wall" ? (
                    <NoteCardWall
                      notes={filteredNotes}
                      selectedId={isMobile ? null : selectedId}
                      isMobile={isMobile}
                      themeKey={`${settingsConfig?.theme ?? "system"}:${settingsConfig?.paperTheme ?? "xuan"}:${settingsConfig?.accentMode ?? "paper"}:${settingsConfig?.monetTintPaper ? "1" : "0"}:${monetRevision}`}
                      activeTags={activeTags}
                      imageBaseDir={imageBaseDir ?? undefined}
                      searchQuery={deferredSearchQuery}
                      searchSnippets={searchSnippets}
                      searchOcrMatchIds={searchOcrMatchIds}
                      t={t}
                      onSelectNote={onSidebarSelectNote}
                      onOpenNoteMenu={handleOpenNoteMenu}
                      onMobileLongPressNote={setMobileActionSheetNoteId}
                      onTogglePin={onSidebarTogglePin}
                      onTagClick={handleToggleTagFilter}
                      onClearTags={handleClearTags}
                    />
                  ) : (
                    <>
                      {pinnedFilteredNotes.length > 0 && (
                        <PinnedNotesSection
                          notes={pinnedFilteredNotes}
                          selectedId={isMobile ? null : selectedId}
                          hoveredId={menuTargetNoteId}
                          themeKey={`${settingsConfig?.theme ?? "system"}:${settingsConfig?.paperTheme ?? "xuan"}:${settingsConfig?.accentMode ?? "paper"}:${monetRevision}`}
                          searchQuery={deferredSearchQuery}
                          searchSnippets={searchSnippets}
                          searchOcrMatchIds={searchOcrMatchIds}
                          imageBaseDir={imageBaseDir ?? undefined}
                          isMobile={isMobile}
                          swipedNoteId={swipedNoteId}
                          onSwipeOpenChange={setSwipedNoteId}
                          onTogglePin={vaultOpen && isMobile ? undefined : onSidebarTogglePin}
                          onRequestMoveCategory={onSidebarRequestMoveCategory}
                          onRequestDelete={onSidebarRequestDelete}
                          t={t}
                          onSelectNote={onSidebarSelectNote}
                          onOpenNoteMenu={handleOpenNoteMenu}
                        />
                      )}

                      {sidebarTree.length > 0 && (
                        <div className="mb-2">
                          <CategoryTreeSection
                            tree={sidebarTree}
                            notesByCategory={notesByCategory}
                            selectedId={isMobile ? null : selectedId}
                            hoveredId={menuTargetNoteId}
                            themeKey={`${settingsConfig?.theme ?? "system"}:${settingsConfig?.paperTheme ?? "xuan"}:${settingsConfig?.accentMode ?? "paper"}:${monetRevision}`}
                            activeCategory={activeCategory}
                            collapsedCategories={collapsedCategories}
                            forceExpandPaths={forceExpandPaths}
                            dragOverCategory={dragOverCategory}
                            renamingCategory={renamingCategory}
                            renameCategoryValue={renameCategoryValue}
                            creatingSubcategoryParent={creatingSubcategoryParent}
                            subcategoryInputValue={subcategoryInputValue}
                            isMobile={isMobile}
                            searchQuery={deferredSearchQuery}
                            searchSnippets={searchSnippets}
                            searchOcrMatchIds={searchOcrMatchIds}
                            imageBaseDir={imageBaseDir ?? undefined}
                            swipedNoteId={swipedNoteId}
                            onSwipeOpenChange={setSwipedNoteId}
                            onTogglePin={vaultOpen && isMobile ? undefined : onSidebarTogglePin}
                            onRequestMoveCategory={onSidebarRequestMoveCategory}
                            onRequestDelete={onSidebarRequestDelete}
                            t={t}
                            onToggleCollapse={toggleCategoryCollapse}
                            onToggleFilter={onCategoryToggleFilter}
                            onOpenCategoryMenu={onCategoryOpenMenu}
                            onDragOverCategory={setDragOverCategory}
                            onDropNoteToCategory={onCategoryDropNote}
                            onRenameValueChange={setRenameCategoryValue}
                            onCommitRename={onCategoryCommitRename}
                            onCancelRename={onCategoryCancelRename}
                            onStartCreateSubcategory={onCategoryStartCreateSub}
                            onCreateNoteInCategory={onCategoryCreateNoteIn}
                            onSubcategoryInputChange={setSubcategoryInputValue}
                            onCommitCreateSubcategory={onCategoryCommitCreateSub}
                            onCancelCreateSubcategory={onCategoryCancelCreateSub}
                            onSelectNote={onSidebarSelectNote}
                            onOpenNoteMenu={handleOpenNoteMenu}
                          />
                        </div>
                      )}

                      {!activeCategory &&
                        (uncategorizedNotes.length > 0 || dragOverCategory === "") && (
                          <div
                            key="__uncategorized__"
                            className={`rounded-xl transition-all duration-150 ${
                              sidebarTree.length > 0
                                ? "pt-2 mt-1 border-t border-paper-deep/35"
                                : ""
                            } ${
                              dragOverCategory === "" ? "bg-bamboo/10 ring-1 ring-bamboo/25" : ""
                            }`}
                            onDragOver={(e) => {
                              e.preventDefault();
                              e.dataTransfer.dropEffect = "move";
                              setDragOverCategory("");
                            }}
                            onDragLeave={(e) => {
                              if (!e.currentTarget.contains(e.relatedTarget as Node)) {
                                setDragOverCategory(null);
                              }
                            }}
                            onDrop={(e) => {
                              e.preventDefault();
                              setDragOverCategory(null);
                              const noteId = e.dataTransfer.getData("text/plain");
                              if (noteId) void handleMoveNote(noteId, "");
                            }}
                          >
                            {sidebarTree.length > 0 && uncategorizedNotes.length > 0 && (
                              <div className="flex items-center justify-between px-3 pb-1 text-[10px] font-mono text-ink-ghost/75 tracking-wider">
                                <span>
                                  {t("main.category.uncategorized", { defaultValue: "未分类" })}
                                </span>
                                <span className="tabular-nums">{uncategorizedNotes.length}</span>
                              </div>
                            )}
                            <div className="space-y-0.5">
                              {uncategorizedNotes.map((note) => (
                                <NoteListCard
                                  key={note.id}
                                  note={note}
                                  isSelected={!isMobile && note.id === selectedId}
                                  isHovered={note.id === menuTargetNoteId}
                                  showCategoryBadge={false}
                                  snippetOverride={searchSnippets.get(note.id)}
                                  ocrMatched={
                                    note.privacy !== "masked" && searchOcrMatchIds.has(note.id)
                                  }
                                  highlightQuery={deferredSearchQuery}
                                  imageBaseDir={imageBaseDir ?? undefined}
                                  isMobile={isMobile}
                                  swipedOpen={swipedNoteId === note.id}
                                  onSwipeOpenChange={setSwipedNoteId}
                                  onTogglePin={
                                    vaultOpen && isMobile ? undefined : onSidebarTogglePin
                                  }
                                  onRequestMoveCategory={onSidebarRequestMoveCategory}
                                  onRequestDelete={onSidebarRequestDelete}
                                  t={t}
                                  onSelect={onSidebarSelectNote}
                                  onContextMenu={handleOpenNoteMenu}
                                />
                              ))}
                            </div>
                          </div>
                        )}
                    </>
                  )}

                  {!isLoading && filteredNotes.length === 0 && externalFiles.length === 0 && (
                    <div className="px-3 py-8 text-center text-[12px] text-ink-ghost leading-relaxed">
                      {searchQuery
                        ? t("main.search.noResults", { defaultValue: "没有匹配的笔记" })
                        : t("main.search.empty", { defaultValue: "还没有笔记" })}
                    </div>
                  )}
                </div>
              </div>

              {isMobile && mobilePane === "list" && (
                <div
                  ref={mobileFabMenuRef}
                  className="floral-mobile-bottom-dock floral-floating-capsule absolute left-3.5 right-3.5 bottom-3.5 z-25 flex flex-col items-end gap-2 pointer-events-none"
                >
                  {mobileFabMenuOpen && (
                    <div className="animate-menu-enter floral-glass-pill pointer-events-auto w-56 rounded-2xl py-1.5 overflow-hidden">
                      <button
                        type="button"
                        onClick={() => void handleNewNote("markdown")}
                        className="w-full text-left px-3.5 py-2.5 hover:bg-bamboo-mist/50 active:bg-bamboo-mist/70 cursor-pointer flex flex-col"
                      >
                        <span className="flex items-center justify-between gap-2 text-[13px] font-medium text-ink-soft">
                          <span>
                            {t("main.sidebar.kindMarkdown", { defaultValue: "Markdown 笔记" })}
                          </span>
                          {defaultNoteKind === "markdown" && (
                            <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-bamboo/12 text-bamboo text-[10px] font-medium">
                              默认
                            </span>
                          )}
                        </span>
                        <span className="text-[10.5px] text-ink-ghost/80 mt-0.5">
                          {t("main.sidebar.kindMarkdownHint", {
                            defaultValue: "源码编辑，兼容已有笔记",
                          })}
                        </span>
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleNewNote("plain")}
                        className="w-full text-left px-3.5 py-2.5 border-t border-paper-deep/25 hover:bg-bamboo-mist/50 active:bg-bamboo-mist/70 cursor-pointer flex flex-col"
                      >
                        <span className="flex items-center justify-between gap-2 text-[13px] font-medium text-ink-soft">
                          <span>{t("main.sidebar.kindPlain", { defaultValue: "普通笔记" })}</span>
                          {defaultNoteKind === "plain" && (
                            <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded-full bg-bamboo/12 text-bamboo text-[10px] font-medium">
                              默认
                            </span>
                          )}
                        </span>
                        <span className="text-[10.5px] text-ink-ghost/80 mt-0.5">
                          {t("main.sidebar.kindPlainHint", {
                            defaultValue: "记事本式，图片直接显示",
                          })}
                        </span>
                      </button>
                      <button
                        type="button"
                        onClick={() => {
                          setMobileFabMenuOpen(false);
                          void handleImportNote();
                        }}
                        className="w-full text-left px-3.5 py-2.5 border-t border-paper-deep/25 hover:bg-bamboo-mist/50 active:bg-bamboo-mist/70 cursor-pointer flex items-center gap-2 text-[12.5px] text-ink-faint"
                      >
                        <svg
                          width="13"
                          height="13"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.2"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                        >
                          <path d="M12 3v12" />
                          <path d="m7 10 5 5 5-5" />
                          <path d="M5 21h14" />
                        </svg>
                        <span>
                          {t("main.sidebar.importMarkdown", { defaultValue: "导入 Markdown" })}
                        </span>
                      </button>
                    </div>
                  )}
                  <div
                    className={`w-full flex items-center gap-2 pointer-events-auto transition-all duration-200 ${
                      recorder.isRecording
                        ? "opacity-0 translate-y-4 pointer-events-none"
                        : "opacity-100 translate-y-0"
                    }`}
                  >
                    <div className="floral-glass-pill floral-dock-pill flex-1 min-w-0 h-12 rounded-full pl-3.5 pr-1.5 flex items-center gap-2">
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.2"
                        strokeLinecap="round"
                        className="text-ink-ghost shrink-0"
                      >
                        <circle cx="11" cy="11" r="7.5" />
                        <path d="m20 20-3.8-3.8" />
                      </svg>
                      <input
                        ref={mobileSearchInputRef}
                        type="text"
                        value={searchQuery}
                        onChange={(event) => setSearchQuery(event.target.value)}
                        placeholder={t("main.sidebar.searchPlaceholder", {
                          defaultValue: "搜索笔记或 #标签…",
                        })}
                        className="flex-1 min-w-0 text-[13.5px] font-body text-ink placeholder:text-ink-ghost/70 bg-transparent outline-none"
                      />
                      {searchQuery ? (
                        <button
                          type="button"
                          onClick={() => setSearchQuery("")}
                          className="w-7 h-7 rounded-full flex items-center justify-center text-ink-ghost hover:text-ink-soft hover:bg-paper-warm/70 cursor-pointer shrink-0"
                          title={t("main.sidebar.clearSearch", { defaultValue: "清空搜索" })}
                          aria-label={t("main.sidebar.clearSearch", { defaultValue: "清空搜索" })}
                        >
                          <svg
                            width="11"
                            height="11"
                            viewBox="0 0 24 24"
                            fill="none"
                            stroke="currentColor"
                            strokeWidth="2.8"
                            strokeLinecap="round"
                          >
                            <path d="M18 6L6 18M6 6l12 12" />
                          </svg>
                        </button>
                      ) : null}
                      <span className="w-px h-5 bg-paper-deep/45 shrink-0" />
                      <button
                        type="button"
                        onClick={openCategoryBrowser}
                        className={`h-9 px-2.5 rounded-full inline-flex items-center gap-1 text-[12px] font-medium cursor-pointer shrink-0 max-w-[96px] ${
                          activeCategory
                            ? "bg-bamboo-mist text-bamboo"
                            : "text-ink-soft hover:bg-paper-warm/70"
                        }`}
                        title={t("main.category.browserTitle", { defaultValue: "分类" })}
                        aria-label={t("main.category.browserTitle", { defaultValue: "分类" })}
                      >
                        <svg
                          width="13.5"
                          height="13.5"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                          className="shrink-0"
                        >
                          <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
                        </svg>
                        <span className="truncate">
                          {activeCategory
                            ? activeCategory.split("/").pop()
                            : t("main.category.browserTitle", { defaultValue: "分类" })}
                        </span>
                      </button>
                    </div>
                    {/* v3.0.0 布局 1：独立圆形液态玻璃快速语音按钮（方案 A：原地开始录音不跳页） */}
                    <button
                      type="button"
                      onClick={() => void handleStartQuickVoice()}
                      className="floral-glass-pill w-12 h-12 rounded-full inline-flex items-center justify-center text-bamboo hover:bg-bamboo-mist/70 active:scale-94 transition-all cursor-pointer shrink-0"
                      title="快速录音"
                      aria-label="快速录音"
                    >
                      <svg
                        width="18"
                        height="18"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.1"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="9" y="2" width="6" height="12" rx="3" />
                        <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                      </svg>
                    </button>
                    <div className="floral-fab-btn h-12 rounded-full text-cloud inline-flex items-center shrink-0 overflow-hidden">
                      <button
                        type="button"
                        onClick={() => void handleNewNote()}
                        className="h-12 pl-4 pr-3 inline-flex items-center justify-center cursor-pointer"
                        title={t("main.sidebar.newNote", { defaultValue: "新建笔记" })}
                        aria-label={t("main.sidebar.newNote", { defaultValue: "新建笔记" })}
                      >
                        <svg
                          width="17"
                          height="17"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.5"
                          strokeLinecap="round"
                        >
                          <path d="M12 5v14M5 12h14" />
                        </svg>
                      </button>
                      <span className="w-px h-5 bg-cloud/25 shrink-0" />
                      <button
                        type="button"
                        onClick={() => setMobileFabMenuOpen((open) => !open)}
                        className="w-9 h-12 inline-flex items-center justify-center cursor-pointer"
                        title={t("main.sidebar.chooseNoteKind", { defaultValue: "选择笔记类型" })}
                        aria-label={t("main.sidebar.chooseNoteKind", {
                          defaultValue: "选择笔记类型",
                        })}
                      >
                        <svg
                          width="12"
                          height="12"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.4"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                          className={`transition-transform duration-200 ${mobileFabMenuOpen ? "rotate-180" : ""}`}
                        >
                          <polyline points="18 15 12 9 6 15" />
                        </svg>
                      </button>
                    </div>
                  </div>
                </div>
              )}
            </div>
          </div>

          {!sidebarCollapsed && (
            <div
              className={`floral-sidebar-resizer w-1 shrink-0 cursor-col-resize group relative ${isResizingSidebar ? "bg-bamboo/30" : "hover:bg-bamboo/20"} transition-colors`}
              onMouseDown={(e) => {
                e.preventDefault();
                setIsResizingSidebar(true);
              }}
            >
              <div
                className={`absolute inset-y-0 left-0 -right-1.5 ${isResizingSidebar ? "" : "group-hover:bg-bamboo/5"}`}
              />
            </div>
          )}

          {/* v1.3.1：min-h-0 让 flex 子项能收缩，否则长正文会把整列撑开，overflow 不生效。 */}
          <div
            ref={editorPaneRef}
            className="floral-editor-pane floral-paper-surface relative flex-1 flex flex-col min-w-0 min-h-0"
          >
            <input
              ref={imageInputRef}
              type="file"
              accept="image/*"
              multiple
              className="pointer-events-none"
              style={{
                position: "fixed",
                left: -9999,
                top: 0,
                width: 1,
                height: 1,
                opacity: 0,
              }}
              onChange={handleImageInputChange}
            />
            <input
              ref={audioInputRef}
              type="file"
              accept="audio/*"
              multiple
              className="pointer-events-none"
              style={{
                position: "fixed",
                left: -9999,
                top: 0,
                width: 1,
                height: 1,
                opacity: 0,
              }}
              onChange={(event) => void handleAudioInputChange(event)}
            />
            {!isMobile && (
              <div className="floral-editor-toolbar flex items-center justify-between gap-2 px-3 h-10 border-b border-paper-deep/20 shrink-0 bg-paper/35 backdrop-blur-xs overflow-x-auto">
                <div className="flex items-center gap-1 shrink-0">
                  <button
                    onClick={() => setSidebarCollapsed(!sidebarCollapsed)}
                    className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer shrink-0"
                    title={
                      sidebarCollapsed
                        ? t("main.window.expandSidebar", { defaultValue: "展开侧栏" })
                        : t("main.window.collapseSidebar", { defaultValue: "收起侧栏" })
                    }
                  >
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <rect x="3" y="3" width="18" height="18" rx="2" ry="2" />
                      <line x1="9" y1="3" x2="9" y2="21" />
                    </svg>
                  </button>

                  <div className="h-4 w-px bg-paper-deep/30 mx-1" />

                  <button
                    onClick={() => void handlePinEntry()}
                    disabled={!selectedId}
                    aria-label={pinTileButtonTitle(selectedTilePinned)}
                    className={`floral-desktop-only w-7 h-7 flex items-center justify-center rounded-lg transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed ${
                      selectedTilePinned
                        ? "text-bamboo bg-bamboo-mist/40 hover:text-red-400 hover:bg-danger-bg"
                        : "text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50"
                    }`}
                    title={pinTileButtonTitle(selectedTilePinned)}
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
                      <path d="M12 17v5" />
                      <path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 1 1 0 0 0 1-1V4a1 1 0 0 0-1-1H8a1 1 0 0 0-1 1v1a1 1 0 0 0 1 1 1 1 0 0 1 1 1z" />
                    </svg>
                  </button>

                  <button
                    onMouseDown={(event) => event.preventDefault()}
                    onClick={handleUndo}
                    disabled={!selectedId}
                    className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed"
                    title={t("main.editor.undo", { defaultValue: "撤销（Ctrl+Z）" })}
                    aria-label={t("main.editor.undoLabel", { defaultValue: "撤销" })}
                  >
                    <svg
                      data-testid="main-editor-undo-icon"
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                      aria-hidden="true"
                    >
                      <path d="M9 14 4 9l5-5" />
                      <path d="M4 9h10a6 6 0 0 1 0 12h-1" />
                    </svg>
                  </button>

                  <button
                    onMouseDown={(event) => event.preventDefault()}
                    onClick={handleRedo}
                    disabled={!selectedId}
                    className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed"
                    title={t("main.editor.redo", { defaultValue: "重做（Ctrl+Y）" })}
                    aria-label={t("main.editor.redoLabel", { defaultValue: "重做" })}
                  >
                    <svg
                      data-testid="main-editor-redo-icon"
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                      aria-hidden="true"
                      style={{ transform: "scaleX(-1)" }}
                    >
                      <path d="M9 14 4 9l5-5" />
                      <path d="M4 9h10a6 6 0 0 1 0 12h-1" />
                    </svg>
                  </button>

                  <button
                    onClick={() => void saveCurrentNote(true)}
                    disabled={!selectedId || saveState === "saving"}
                    className="px-2 h-7 flex items-center justify-center rounded-lg text-[11px] whitespace-nowrap shrink-0 text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed"
                    title={t("common.save", { defaultValue: "保存" })}
                  >
                    {t("common.save", { defaultValue: "保存" })}
                  </button>

                  <button
                    type="button"
                    onClick={() => void handleOpenPosterForNote()}
                    disabled={!selectedId}
                    className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50 transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed shrink-0"
                    title="生成素记长图海报"
                    aria-label="生成素记长图海报"
                  >
                    <svg
                      width="13.5"
                      height="13.5"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <rect x="4" y="3" width="16" height="18" rx="2.5" />
                      <line x1="8" y1="8" x2="16" y2="8" />
                      <line x1="8" y1="12" x2="14" y2="12" />
                      <path d="M12 16v3m-1.5-1.5L12 19l1.5-1.5" />
                    </svg>
                  </button>

                  {selectedNote && !isExternal && (
                    <button
                      type="button"
                      onClick={() => void handleOpenHistoryForNote(selectedNote.id)}
                      className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-bamboo hover:bg-bamboo-mist/50 transition-all cursor-pointer shrink-0"
                      title={t("snapshots.openHistory", { defaultValue: "查看历史快照" })}
                      aria-label={t("snapshots.openHistory", { defaultValue: "查看历史快照" })}
                    >
                      <svg
                        width="13.5"
                        height="13.5"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <circle cx="12" cy="12" r="9" />
                        <polyline points="12 7 12 12 15.5 14" />
                      </svg>
                    </button>
                  )}

                  {selectedNote && !isExternal && (
                    <NotePrivacyPill
                      privacy={selectedNote.privacy ?? ""}
                      isMobile={false}
                      iconOnly
                      onSelectPrivacy={(next) => handleSetNotePrivacy(selectedNote.id, next)}
                    />
                  )}

                  {deleteConfirm ? (
                    <div
                      className={`flex items-center gap-1 ml-1 ${deleteExiting ? "animate-delete-confirm-exit" : "animate-delete-confirm"}`}
                    >
                      <span className="text-[11px] text-red-400 whitespace-nowrap">
                        {t("main.editor.confirmDelete", { defaultValue: "移入回收站？" })}
                      </span>
                      <button
                        onMouseDown={(event) => event.preventDefault()}
                        onClick={() => {
                          setDeleteExiting(true);
                          setTimeout(() => {
                            setDeleteExiting(false);
                            setDeleteConfirm(false);
                            void handleDeleteNote();
                          }, 150);
                        }}
                        className="px-2 h-6 rounded-md text-[11px] text-white bg-red-500 hover:bg-red-600 transition-colors cursor-pointer whitespace-nowrap outline-none"
                      >
                        {t("common.delete", { defaultValue: "删除" })}
                      </button>
                      <button
                        onMouseDown={(event) => event.preventDefault()}
                        onClick={() => {
                          setDeleteExiting(true);
                          setTimeout(() => {
                            setDeleteExiting(false);
                            setDeleteConfirm(false);
                          }, 150);
                        }}
                        className="px-2 h-6 rounded-md text-[11px] text-ink-faint hover:text-ink-soft hover:bg-paper-warm transition-colors cursor-pointer outline-none"
                      >
                        {t("common.cancel", { defaultValue: "取消" })}
                      </button>
                    </div>
                  ) : (
                    <button
                      onClick={() => setDeleteConfirm(true)}
                      disabled={!selectedId}
                      className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-red-400 hover:bg-danger-bg transition-all cursor-pointer disabled:opacity-30 disabled:cursor-not-allowed"
                      title={t("noteMenu.delete", { defaultValue: "删除笔记" })}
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
                        <polyline points="3,6 5,6 21,6" />
                        <path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2" />
                      </svg>
                    </button>
                  )}
                </div>

                <div className="flex items-center gap-1.5 shrink-0">
                  {renderMode !== "split" && (
                    <button
                      type="button"
                      onClick={handleToggleReadingWidth}
                      className={`w-7 h-7 flex items-center justify-center rounded-lg transition-colors cursor-pointer shrink-0 ${
                        useGoldenMeasure
                          ? "text-bamboo bg-bamboo-mist/60 hover:bg-bamboo-mist"
                          : "text-ink-ghost hover:text-ink-soft hover:bg-paper-warm"
                      }`}
                      title={
                        useGoldenMeasure
                          ? "当前：黄金阅读版心（点击铺满窗口）"
                          : "当前：铺满窗口（点击切换黄金阅读版心）"
                      }
                      aria-label="切换阅读版心"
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
                        {useGoldenMeasure ? (
                          <>
                            <line x1="6" y1="5" x2="6" y2="19" />
                            <line x1="18" y1="5" x2="18" y2="19" />
                            <line x1="9.5" y1="9" x2="14.5" y2="9" />
                            <line x1="9.5" y1="12" x2="14.5" y2="12" />
                            <line x1="9.5" y1="15" x2="13" y2="15" />
                          </>
                        ) : (
                          <>
                            <line x1="3" y1="6" x2="21" y2="6" />
                            <line x1="3" y1="12" x2="21" y2="12" />
                            <line x1="3" y1="18" x2="17" y2="18" />
                          </>
                        )}
                      </svg>
                    </button>
                  )}
                  <SlidingButtonGroup
                    options={viewModeOptions}
                    value={viewMode}
                    onChange={setViewMode}
                    buttonClassName="px-2.5 py-1.5"
                  />
                </div>
              </div>
            )}

            {(!isMobile || mobilePane === "editor") && (
              <>
                <div
                  key={noteTransitionKey}
                  className={`floral-note-header animate-note-enter shrink-0 border-b border-paper-deep/15 ${
                    isMobile ? "px-5 pt-3.5 pb-2.5" : "px-6 pt-4 pb-2"
                  }`}
                >
                  <div className={useGoldenMeasure ? "max-w-[760px] mx-auto w-full" : "w-full"}>
                    <input
                      type="text"
                      value={title}
                      onChange={(event) => {
                        setTitle(event.target.value);
                        markDirty();
                      }}
                      onKeyDown={(event) => {
                        if (
                          event.key === "Enter" ||
                          (event.key === "Tab" && !event.shiftKey && !event.nativeEvent.isComposing)
                        ) {
                          event.preventDefault();
                          if (isPlainNote) {
                            richEditorRef.current?.focus();
                          } else if (renderMode === "preview") {
                            setViewMode("edit");
                            focusEditorAtEnd();
                          } else {
                            contentRef.current?.focus();
                          }
                        }
                      }}
                      placeholder={t("common.untitledNote", { defaultValue: "无标题笔记" })}
                      disabled={!selectedId}
                      className="w-full text-[21px] font-serif font-bold text-ink placeholder:text-ink-ghost/50 tracking-wide disabled:opacity-60"
                    />
                    <div className="floral-note-meta flex flex-wrap items-center gap-x-3 gap-y-1.5 mt-1.5">
                      <span className="text-[10px] text-ink-ghost font-mono tabular-nums truncate max-w-[200px]">
                        {selectedExternalFile
                          ? t("main.externalFile.label", {
                              path: selectedExternalFile.filePath,
                              defaultValue: "外部文件 · {{path}}",
                            })
                          : selectedNote
                            ? `${formatShortDate(selectedNote.updatedAt)} ${formatTime(selectedNote.updatedAt)}`
                            : "--"}
                      </span>
                      <span className="text-[10px] text-ink-ghost/40">·</span>
                      <span className="text-[10px] text-ink-ghost font-mono tabular-nums">
                        {t("common.wordCount", { count: charCount, defaultValue: "{{count}} 字" })}
                      </span>
                      <span className="text-[10px] text-ink-ghost/40">·</span>
                      <span
                        key={saveState}
                        className={`text-[10px] font-mono tabular-nums animate-status-fade ${
                          saveState === "error"
                            ? "text-red-400"
                            : saveState === "dirty"
                              ? "text-amber-500/70"
                              : "text-bamboo/60"
                        }`}
                      >
                        {saveStateLabel[saveState]}
                      </span>
                      {selectedNote?.pinned && !isExternal && (
                        <>
                          <span className="text-[10px] text-ink-ghost/40">·</span>
                          <button
                            type="button"
                            onClick={() => void handleTogglePin(selectedNote.id)}
                            className="inline-flex items-center leading-none gap-0.5 px-1.5 py-[2px] rounded-full bg-bamboo-mist/80 text-bamboo text-[10px] font-body cursor-pointer hover:bg-bamboo/15 transition-colors"
                            title={t("noteMenu.unpin", { defaultValue: "取消置顶" })}
                          >
                            <svg
                              width="9"
                              height="9"
                              viewBox="0 0 24 24"
                              fill="currentColor"
                              className="-rotate-12"
                            >
                              <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
                            </svg>
                            <span>{t("main.pinned.badge", { defaultValue: "已置顶" })}</span>
                          </button>
                        </>
                      )}
                      {selectedNote && !isExternal && (
                        <NotePrivacyPill
                          privacy={selectedNote.privacy ?? ""}
                          isMobile={isMobile}
                          onSelectPrivacy={onSelectedNotePrivacyChange}
                        />
                      )}
                    </div>
                    {selectedNote && !isExternal && (
                      <NoteTagBar
                        tags={selectedNote.tags?.length ? selectedNote.tags : EMPTY_TAGS}
                        allTagStats={allTagStats}
                        onChangeTags={onSelectedNoteTagsChange}
                        onClickTag={onNoteTagBarClickTag}
                      />
                    )}
                  </div>
                </div>

                <div
                  key={renderMode}
                  ref={splitContainerRef}
                  className="relative flex-1 flex min-h-0 animate-view-fade"
                >
                  {!selectedId && !isLoading ? (
                    <div className="flex-1 flex items-center justify-center text-[13px] text-ink-ghost">
                      {t("main.editor.emptyHint", { defaultValue: "选择或新建一篇笔记" })}
                    </div>
                  ) : (
                    <>
                      {(isPlainNote || renderMode === "edit" || renderMode === "split") && (
                        <div
                          className="flex flex-col min-h-0 shrink-0"
                          style={{
                            width:
                              !isPlainNote && renderMode === "split"
                                ? `var(--split-ratio, ${splitRatio * 100}%)`
                                : "100%",
                          }}
                        >
                          {!isMobile && (
                            <div className="flex items-center gap-0.5 px-4 pt-2 pb-1 shrink-0">
                              {isPlainNote ? (
                                <>
                                  {(
                                    [
                                      { label: "B", cmd: "bold", value: "", title: "加粗" },
                                      { label: "I", cmd: "italic", value: "", title: "斜体" },
                                      { label: "U", cmd: "underline", value: "", title: "下划线" },
                                      {
                                        label: "H",
                                        cmd: "formatBlock",
                                        value: "h2",
                                        title: "标题",
                                      },
                                      { label: "P", cmd: "formatBlock", value: "p", title: "正文" },
                                      {
                                        label: "•",
                                        cmd: "insertUnorderedList",
                                        value: "",
                                        title: "项目符号",
                                      },
                                    ] as const
                                  ).map((item) => (
                                    <button
                                      key={`${item.cmd}-${item.label}`}
                                      type="button"
                                      title={item.title}
                                      onMouseDown={(e) => e.preventDefault()}
                                      onClick={() => {
                                        richEditorRef.current?.focus();
                                        try {
                                          document.execCommand(item.cmd, false, item.value);
                                        } catch {
                                          // 个别 WebView 不支持某条命令，忽略即可，不影响正文。
                                        }
                                      }}
                                      className="w-6 h-6 flex items-center justify-center rounded text-[11px] text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer shrink-0"
                                    >
                                      {item.label}
                                    </button>
                                  ))}
                                </>
                              ) : (
                                toolbarButtons.map((button) => (
                                  <button
                                    key={button.label}
                                    title={button.title}
                                    onMouseDown={(e) => e.preventDefault()}
                                    onClick={() => {
                                      if (contentRef.current) {
                                        applyFormat(
                                          contentRef.current,
                                          button.action,
                                          t,
                                          setContent,
                                          markDirty,
                                        );
                                      }
                                    }}
                                    className={`w-6 h-6 flex items-center justify-center rounded text-[11px] text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer ${button.style}`}
                                  >
                                    {button.label}
                                  </button>
                                ))
                              )}
                              <button
                                type="button"
                                title={t("main.toolbar.insertImage", { defaultValue: "插入图片" })}
                                onMouseDown={(e) => e.preventDefault()}
                                onClick={handlePickImages}
                                disabled={isExternal}
                                className="w-6 h-6 flex items-center justify-center rounded text-[11px] text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-40 shrink-0"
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
                                  aria-hidden="true"
                                >
                                  <rect x="3" y="3" width="18" height="18" rx="2" />
                                  <circle cx="8.5" cy="8.5" r="1.5" />
                                  <path d="m21 15-5-5L5 21" />
                                </svg>
                              </button>
                              <button
                                type="button"
                                title={t("main.toolbar.pasteImage", {
                                  defaultValue: "粘贴剪贴板图片",
                                })}
                                onMouseDown={(e) => e.preventDefault()}
                                onClick={() => void handlePasteClipboardImage()}
                                disabled={isExternal}
                                className="w-6 h-6 flex items-center justify-center rounded text-[11px] text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-40 shrink-0"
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
                                  aria-hidden="true"
                                >
                                  <rect x="8" y="2" width="8" height="4" rx="1" />
                                  <path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2" />
                                  <path d="m8 16 2.5-2.5 2 2 3.5-3.5 2 2" />
                                </svg>
                              </button>
                              <button
                                type="button"
                                title={t("main.toolbar.insertAudio", {
                                  defaultValue: "插入录音文件",
                                })}
                                onMouseDown={(e) => e.preventDefault()}
                                onClick={handlePickAudio}
                                disabled={isExternal}
                                className="w-6 h-6 flex items-center justify-center rounded text-[11px] text-ink-ghost hover:text-ink-faint hover:bg-paper-warm transition-all cursor-pointer disabled:opacity-40 shrink-0"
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
                                  aria-hidden="true"
                                >
                                  <path d="M9 18V5l10-2v13" />
                                  <circle cx="6" cy="18" r="3" />
                                  <circle cx="16" cy="16" r="3" />
                                </svg>
                              </button>
                              <button
                                type="button"
                                title={
                                  recorder.isRecording
                                    ? t("main.toolbar.stopRecording", { defaultValue: "停止录音" })
                                    : t("main.toolbar.startRecording", { defaultValue: "开始录音" })
                                }
                                onMouseDown={(e) => e.preventDefault()}
                                onClick={() => void handleToggleRecording()}
                                disabled={isExternal}
                                className={`w-6 h-6 flex items-center justify-center rounded text-[11px] transition-all cursor-pointer disabled:opacity-40 shrink-0 ${
                                  recorder.isRecording
                                    ? "text-red-600 bg-red-50"
                                    : "text-ink-ghost hover:text-ink-faint hover:bg-paper-warm"
                                }`}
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
                                  aria-hidden="true"
                                >
                                  <rect x="9" y="2" width="6" height="12" rx="3" />
                                  <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                                </svg>
                              </button>
                            </div>
                          )}

                          {/* v1.3.1：外层负责高度约束，内层负责滚动；
                          v2.3.0：Markdown 编辑将内边距直接施加在 textarea 上，保证左右边距完全对称且滚动条紧贴边缘不漂浮。 */}
                          <div className="relative flex-1 min-h-0">
                            <div
                              key={selectedId ?? "empty"}
                              ref={plainScrollRef}
                              onScroll={isPlainNote ? handlePlainScroll : undefined}
                              className={`w-full h-full ${
                                isPlainNote
                                  ? `${isMobile ? "px-5 pt-2 pb-6" : "px-6 pb-4"} overflow-y-auto overscroll-contain`
                                  : "overflow-hidden"
                              }`}
                            >
                              <div
                                className={
                                  useGoldenMeasure
                                    ? isPlainNote
                                      ? "max-w-[760px] mx-auto w-full h-full"
                                      : "max-w-[808px] mx-auto w-full h-full"
                                    : "w-full h-full"
                                }
                              >
                                {isPlainNote ? (
                                  <RichTextEditor
                                    key={selectedId ?? "empty"}
                                    ref={richEditorRef}
                                    content={content}
                                    onChange={onRichEditorChange}
                                    imageBaseDir={imageBaseDir ?? undefined}
                                    fontSize={settingsConfig?.fontSize ?? 14}
                                    disabled={!selectedId}
                                    onImageClick={onRichEditorImageClick}
                                    onImagePreview={onRichEditorImagePreview}
                                    onPasteFiles={onRichEditorPasteFiles}
                                    onPickImages={handlePickImages}
                                    onPasteClipboardImage={onRichEditorPasteClipboardImage}
                                    onToggleRecording={onRichEditorToggleRecording}
                                    onContentReady={handleContentReady}
                                    placeholder={t("main.editor.contentPlaceholder", {
                                      defaultValue: "开始写作……（键入 / 可快捷插入）",
                                    })}
                                  />
                                ) : (
                                  <textarea
                                    ref={contentRef}
                                    data-tab-indent="true"
                                    value={content}
                                    onChange={(event) => {
                                      const nextVal = event.target.value;
                                      const lengthJump =
                                        Math.abs(nextVal.length - content.length) > 3;
                                      const coalesce = !lengthJump
                                        ? true
                                        : (content.match(/!\[[^\]]*\]\([^)]+\)/g) ?? []).length ===
                                          (nextVal.match(/!\[[^\]]*\]\([^)]+\)/g) ?? []).length;
                                      markdownHistoryRef.current = pushRichHistory(
                                        markdownHistoryRef.current,
                                        nextVal,
                                        { coalesce },
                                      );
                                      contentValueRef.current = nextVal;
                                      setContent(nextVal);
                                      markDirty();

                                      const caret = event.target.selectionStart ?? nextVal.length;
                                      const trigger = detectSlashTrigger(nextVal, caret);
                                      if (trigger) {
                                        const anchor = measureTextareaCaret(
                                          event.target,
                                          trigger.start,
                                        );
                                        setMdSlashMenu({ ...trigger, anchor });
                                        setMdSlashIndex(0);
                                        setMdSelectionBarRect(null);
                                      } else {
                                        setMdSlashMenu(null);
                                      }
                                    }}
                                    onKeyDown={(event) => {
                                      if (mdSlashMenu && mdSlashItems.length > 0) {
                                        if (event.key === "ArrowDown") {
                                          event.preventDefault();
                                          setMdSlashIndex((i) => (i + 1) % mdSlashItems.length);
                                          return;
                                        }
                                        if (event.key === "ArrowUp") {
                                          event.preventDefault();
                                          setMdSlashIndex(
                                            (i) =>
                                              (i - 1 + mdSlashItems.length) % mdSlashItems.length,
                                          );
                                          return;
                                        }
                                        if (event.key === "Enter" || event.key === "Tab") {
                                          event.preventDefault();
                                          const chosen =
                                            mdSlashItems[mdSlashIndex] ?? mdSlashItems[0];
                                          if (chosen) applyMarkdownSlashCommand(chosen);
                                          return;
                                        }
                                        if (event.key === "Escape") {
                                          event.preventDefault();
                                          setMdSlashMenu(null);
                                          return;
                                        }
                                      }
                                      const mod = event.ctrlKey || event.metaKey;
                                      if (!mod || event.altKey) return;
                                      const lower = event.key.toLowerCase();
                                      if (lower === "z" && !event.shiftKey) {
                                        const prev = undoRichHistory(markdownHistoryRef.current);
                                        if (prev.html !== null) {
                                          event.preventDefault();
                                          markdownHistoryRef.current = prev.state;
                                          contentValueRef.current = prev.html;
                                          setContent(prev.html);
                                          markDirty();
                                        }
                                      } else if (
                                        lower === "y" ||
                                        (lower === "z" && event.shiftKey)
                                      ) {
                                        const next = redoRichHistory(markdownHistoryRef.current);
                                        if (next.html !== null) {
                                          event.preventDefault();
                                          markdownHistoryRef.current = next.state;
                                          contentValueRef.current = next.html;
                                          setContent(next.html);
                                          markDirty();
                                        }
                                      }
                                    }}
                                    onSelect={updateMarkdownSelectionBar}
                                    onMouseUp={updateMarkdownSelectionBar}
                                    onKeyUp={updateMarkdownSelectionBar}
                                    onBlur={() => {
                                      setMdSelectionBarRect(null);
                                    }}
                                    onPaste={imagePasteHandler}
                                    onDrop={imageDropHandler}
                                    onDragOver={imageDragOverHandler}
                                    onScroll={() => {
                                      setMdSelectionBarRect(null);
                                      handleEditorScroll();
                                    }}
                                    className={`w-full h-full leading-[1.9] text-ink-soft font-body placeholder:text-ink-ghost/40 ${
                                      isMobile ? "px-5 pt-2.5 pb-8" : "px-6 pt-1 pb-6"
                                    }`}
                                    style={{
                                      fontSize: `${settingsConfig?.fontSize ?? 14}px`,
                                      tabSize: `var(--tab-indent-size, 2)`,
                                    }}
                                    placeholder={t("main.editor.contentPlaceholder", {
                                      defaultValue: "开始写作……（键入 / 可快捷插入）",
                                    })}
                                    spellCheck={false}
                                    disabled={!selectedId}
                                  />
                                )}
                              </div>
                            </div>
                          </div>
                        </div>
                      )}

                      {!isPlainNote && renderMode === "split" && (
                        <div
                          className={`w-2.5 ml-[2px] shrink-0 cursor-col-resize group relative flex items-center justify-center transition-colors ${
                            isResizingSplit ? "bg-bamboo/18" : "hover:bg-bamboo/10"
                          }`}
                          onMouseDown={(e) => {
                            e.preventDefault();
                            setIsResizingSplit(true);
                          }}
                        >
                          {/* 常驻清晰的宣纸/竹青中缝界线，分栏左右边界一目了然 */}
                          <div
                            className={`w-px h-full transition-colors duration-150 ${
                              isResizingSplit
                                ? "bg-bamboo/75"
                                : "bg-paper-deep group-hover:bg-bamboo/60"
                            }`}
                          />
                          <div
                            className={`absolute inset-y-0 left-0 -right-1 pointer-events-none ${isResizingSplit ? "" : "group-hover:bg-bamboo/5"}`}
                          />
                          {/* 常驻轻柔拖拽圆点指示器 */}
                          <div
                            className={`absolute z-10 flex flex-col gap-[3px] px-[2px] py-1.5 rounded-full bg-paper/90 border border-paper-deep/70 transition-all duration-150 ${
                              isResizingSplit
                                ? "opacity-100 border-bamboo/50"
                                : "opacity-65 group-hover:opacity-100 group-hover:border-bamboo/45"
                            }`}
                          >
                            <div
                              className={`w-[3px] h-[3px] rounded-full ${isResizingSplit ? "bg-bamboo" : "bg-ink-faint/70 group-hover:bg-bamboo"}`}
                            />
                            <div
                              className={`w-[3px] h-[3px] rounded-full ${isResizingSplit ? "bg-bamboo" : "bg-ink-faint/70 group-hover:bg-bamboo"}`}
                            />
                            <div
                              className={`w-[3px] h-[3px] rounded-full ${isResizingSplit ? "bg-bamboo" : "bg-ink-faint/70 group-hover:bg-bamboo"}`}
                            />
                          </div>
                        </div>
                      )}

                      {!isPlainNote && (renderMode === "preview" || renderMode === "split") && (
                        <div
                          className={`flex flex-col min-h-0 min-w-0 flex-1 ${
                            renderMode === "split" ? "bg-paper/35" : ""
                          }`}
                        >
                          {renderMode === "split" && (
                            <div className="px-4 pt-2.5 pb-1 shrink-0">
                              <span className="text-[10px] text-ink-ghost/60 font-mono tracking-widest uppercase">
                                {t("main.editor.previewLabel", { defaultValue: "Preview" })}
                              </span>
                            </div>
                          )}
                          <div
                            ref={previewScrollRef}
                            onScroll={handlePreviewScroll}
                            className={`flex-1 overflow-y-auto ${isMobile ? "px-5" : "px-6"} ${
                              isMobile && renderMode === "preview" ? "pb-24" : "pb-6"
                            } ${renderMode === "preview" ? "pt-3" : "pt-1"}`}
                          >
                            <div
                              className={
                                useGoldenMeasure ? "max-w-[760px] mx-auto w-full" : "w-full"
                              }
                            >
                              <MarkdownPreview
                                key={selectedId ?? "empty"}
                                content={effectivePreviewContent}
                                onContentChange={selectedId ? onPreviewContentChange : undefined}
                                fontSize={settingsConfig?.fontSize ?? 14}
                                renderHtml={
                                  settingsConfig?.renderHtmlMarkdown ||
                                  /<\s*(?:div|span|table|br|p|center|font|u|mark|img|audio|source|section|blockquote|h[1-6])\b/i.test(
                                    effectivePreviewContent,
                                  )
                                }
                                imageBaseDir={imageBaseDir ?? undefined}
                                onImageClick={onPreviewImageClick}
                                onImageEdit={selectedId ? onPreviewImageEdit : undefined}
                                onContentReady={onPreviewContentReady}
                              />
                            </div>
                          </div>
                        </div>
                      )}
                      <BackToTopButton
                        visible={
                          showBackToTop &&
                          !isLoading &&
                          Boolean(selectedId) &&
                          !recorder.isRecording
                        }
                        label={t("main.editor.backToTop", { defaultValue: "顶部" })}
                        title={t("main.editor.backToTopTitle", { defaultValue: "回到顶部" })}
                        isMobile={isMobile}
                        liftForBottomCapsule={
                          isMobile &&
                          !isPlainNote &&
                          renderMode === "preview" &&
                          !mobilePreviewCapsuleHidden &&
                          !recorder.isRecording
                        }
                        onClick={handleScrollToTop}
                      />
                    </>
                  )}
                </div>
              </>
            )}

            {isMobile &&
              mobilePane === "editor" &&
              selectedId &&
              !isExternal &&
              (isPlainNote || renderMode === "edit") && (
                <div className="floral-ime-toolbar shrink-0 h-11 px-2 items-center gap-1.5 border-t border-paper-deep/30 bg-cloud/92 backdrop-blur-md z-25">
                  <div className="floral-ime-toolbar-scroll flex-1 min-w-0 flex items-center gap-1 overflow-x-auto py-1">
                    {/* v3.0.0：将录音与插图前置到高频黄金位，一键直达 */}
                    {!isPlainNote && (
                      <button
                        type="button"
                        title="插入待办清单"
                        onMouseDown={(e) => e.preventDefault()}
                        onClick={() => {
                          if (contentRef.current) {
                            applyFormat(contentRef.current, "todo", t, setContent, markDirty);
                          }
                        }}
                        className="h-8 px-2.5 rounded-lg text-[12px] font-medium text-bamboo bg-bamboo-mist/75 hover:bg-bamboo-mist flex items-center gap-1 shrink-0 cursor-pointer"
                      >
                        <span>☑</span>
                        <span>待办</span>
                      </button>
                    )}
                    <button
                      type="button"
                      title={
                        recorder.isRecording
                          ? t("main.toolbar.stopRecording", { defaultValue: "停止录音" })
                          : t("main.toolbar.startRecording", { defaultValue: "开始录音" })
                      }
                      onMouseDown={(e) => e.preventDefault()}
                      onClick={() => void handleToggleRecording()}
                      className={`min-w-[34px] h-8 px-2 rounded-lg flex items-center justify-center shrink-0 cursor-pointer ${
                        recorder.isRecording
                          ? "bg-red-500 text-white"
                          : "text-bamboo bg-bamboo-mist/65 hover:bg-bamboo-mist"
                      }`}
                      aria-label={recorder.isRecording ? "停止录音" : "开始录音"}
                    >
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.1"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="9" y="2" width="6" height="12" rx="3" />
                        <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                      </svg>
                    </button>
                    <button
                      type="button"
                      title={t("main.toolbar.insertImage", { defaultValue: "插入图片" })}
                      onMouseDown={(e) => e.preventDefault()}
                      onClick={handlePickImages}
                      className="min-w-[34px] h-8 px-2 rounded-lg text-ink-soft bg-paper-warm/65 hover:bg-bamboo-mist/60 flex items-center justify-center shrink-0 cursor-pointer"
                      aria-label={t("main.toolbar.insertImage", { defaultValue: "插入图片" })}
                    >
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="3" y="3" width="18" height="18" rx="2" />
                        <circle cx="8.5" cy="8.5" r="1.5" />
                        <path d="m21 15-5-5L5 21" />
                      </svg>
                    </button>
                    {isPlainNote
                      ? (
                          [
                            { label: "B", cmd: "bold", value: "", title: "加粗", cls: "font-bold" },
                            { label: "I", cmd: "italic", value: "", title: "斜体", cls: "italic" },
                            {
                              label: "U",
                              cmd: "underline",
                              value: "",
                              title: "下划线",
                              cls: "underline",
                            },
                            {
                              label: "H",
                              cmd: "formatBlock",
                              value: "h2",
                              title: "标题",
                              cls: "font-semibold",
                            },
                            { label: "P", cmd: "formatBlock", value: "p", title: "正文", cls: "" },
                            {
                              label: "•",
                              cmd: "insertUnorderedList",
                              value: "",
                              title: "项目符号",
                              cls: "",
                            },
                          ] as const
                        ).map((item) => (
                          <button
                            key={`ime-${item.cmd}-${item.label}`}
                            type="button"
                            title={item.title}
                            onMouseDown={(e) => e.preventDefault()}
                            onClick={() => {
                              richEditorRef.current?.focus();
                              try {
                                document.execCommand(item.cmd, false, item.value);
                              } catch {
                                // 忽略个别 WebView 不支持的指令
                              }
                            }}
                            className={`min-w-[34px] h-8 px-2 rounded-lg text-[13px] text-ink-soft bg-paper-warm/65 hover:bg-bamboo-mist/60 flex items-center justify-center shrink-0 cursor-pointer ${item.cls}`}
                          >
                            {item.label}
                          </button>
                        ))
                      : toolbarButtons.map((button) => (
                          <button
                            key={`ime-${button.label}`}
                            type="button"
                            title={button.title}
                            onMouseDown={(e) => e.preventDefault()}
                            onClick={() => {
                              if (contentRef.current) {
                                applyFormat(
                                  contentRef.current,
                                  button.action,
                                  t,
                                  setContent,
                                  markDirty,
                                );
                              }
                            }}
                            className={`min-w-[34px] h-8 px-2 rounded-lg text-[12.5px] text-ink-soft bg-paper-warm/65 hover:bg-bamboo-mist/60 flex items-center justify-center shrink-0 cursor-pointer ${button.style}`}
                          >
                            {button.label}
                          </button>
                        ))}
                    <button
                      type="button"
                      title={t("main.toolbar.pasteImage", { defaultValue: "粘贴剪贴板图片" })}
                      onMouseDown={(e) => e.preventDefault()}
                      onClick={() => void handlePasteClipboardImage()}
                      className="min-w-[34px] h-8 px-2 rounded-lg text-ink-soft bg-paper-warm/65 hover:bg-bamboo-mist/60 flex items-center justify-center shrink-0 cursor-pointer"
                      aria-label={t("main.toolbar.pasteImage", { defaultValue: "粘贴剪贴板图片" })}
                    >
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="8" y="2" width="8" height="4" rx="1" />
                        <path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2" />
                        <path d="m8 16 2.5-2.5 2 2 3.5-3.5 2 2" />
                      </svg>
                    </button>
                  </div>
                  <button
                    type="button"
                    onMouseDown={(e) => e.preventDefault()}
                    onClick={() => {
                      (document.activeElement as HTMLElement | null)?.blur();
                      void saveCurrentNote();
                      if (!isPlainNote) setViewMode("preview");
                    }}
                    className="h-8 px-3 rounded-full bg-bamboo text-cloud text-[12px] font-medium shrink-0 cursor-pointer"
                  >
                    完成
                  </button>
                </div>
              )}

            {isMobile &&
              mobilePane === "editor" &&
              selectedId &&
              !isExternal &&
              !isPlainNote &&
              renderMode === "preview" && (
                <div
                  className={`floral-floating-capsule absolute bottom-4 left-1/2 -translate-x-1/2 z-20 transition-[transform,opacity] duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                    mobilePreviewCapsuleHidden || recorder.isRecording
                      ? "translate-y-[84px] opacity-0 pointer-events-none"
                      : "translate-y-0 opacity-100 pointer-events-auto"
                  }`}
                >
                  {/* v3.2.0：右手大拇指顺手布局，核心「编辑」置最右侧，并直达正文末尾续写 */}
                  <div className="floral-glass-pill inline-flex items-center gap-1 px-1.5 py-1.5 rounded-full">
                    <button
                      type="button"
                      onClick={() => setMobileMoveCategoryNoteId(selectedId)}
                      className="w-9 h-9 rounded-full text-ink-soft hover:bg-paper-warm inline-flex items-center justify-center cursor-pointer"
                      title={t("noteMenu.moveToCategory", { defaultValue: "移动到分类" })}
                      aria-label={t("noteMenu.moveToCategory", { defaultValue: "移动到分类" })}
                    >
                      <svg
                        width="14"
                        height="14"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
                      </svg>
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleTogglePin(selectedId)}
                      className={`h-9 px-3 rounded-full text-[12px] font-medium inline-flex items-center gap-1 cursor-pointer ${
                        selectedNote?.pinned
                          ? "bg-bamboo-mist text-bamboo"
                          : "text-ink-soft hover:bg-paper-warm"
                      }`}
                      title={
                        selectedNote?.pinned
                          ? t("noteMenu.unpin", { defaultValue: "取消置顶" })
                          : t("noteMenu.pin", { defaultValue: "置顶笔记" })
                      }
                    >
                      <svg
                        width="12"
                        height="12"
                        viewBox="0 0 24 24"
                        fill={selectedNote?.pinned ? "currentColor" : "none"}
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                        className="-rotate-12"
                      >
                        <path d="M16 3a1 1 0 0 1 .7.29l4 4a1 1 0 0 1-1.41 1.42L18 7.41l-4.3 4.3 1.3 5.2a1 1 0 0 1-1.67.95L9.8 14.33 5.2 18.93a1 1 0 1 1-1.41-1.41l4.6-4.6-3.53-3.53a1 1 0 0 1 .95-1.67l5.2 1.3L15.3 4.7l-1.29-1.29A1 1 0 0 1 16 3z" />
                      </svg>
                      <span>
                        {selectedNote?.pinned
                          ? t("main.pinned.badge", { defaultValue: "已置顶" })
                          : t("main.pinned.short", { defaultValue: "置顶" })}
                      </span>
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleToggleRecording()}
                      className="w-9 h-9 rounded-full text-bamboo hover:bg-bamboo-mist/70 inline-flex items-center justify-center cursor-pointer"
                      title={t("main.toolbar.startRecording", { defaultValue: "追加语音录音" })}
                      aria-label={t("main.toolbar.startRecording", {
                        defaultValue: "追加语音录音",
                      })}
                    >
                      <svg
                        width="14.5"
                        height="14.5"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.1"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <rect x="9" y="2" width="6" height="12" rx="3" />
                        <path d="M5 11a7 7 0 0 0 14 0M12 18v4" />
                      </svg>
                    </button>
                    <button
                      type="button"
                      onClick={() => {
                        setViewMode("edit");
                        focusEditorAtEnd();
                      }}
                      className="h-9 px-4 rounded-full bg-bamboo text-cloud text-[12.5px] font-medium inline-flex items-center gap-1.5 cursor-pointer"
                    >
                      <svg
                        width="13"
                        height="13"
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2.2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      >
                        <path d="M12 20h9" />
                        <path d="M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4Z" />
                      </svg>
                      <span>{t("settings.defaultView.edit", { defaultValue: "编辑" })}</span>
                    </button>
                  </div>
                </div>
              )}

            <div className="floral-status-bar flex items-center justify-between gap-3 px-4 h-7 border-t border-paper-deep/20 bg-paper/30 shrink-0 overflow-hidden whitespace-nowrap">
              <div className="flex items-center gap-3 min-w-0 shrink-0">
                <span className="text-[10px] text-ink-ghost font-mono tabular-nums">
                  {t("main.statusBar.lineNumber", {
                    count: lineCount,
                    defaultValue: "Ln {{count}}",
                  })}
                </span>
                <span className="text-[10px] text-ink-ghost/40">|</span>
                <span className="text-[10px] text-ink-ghost font-mono">
                  {t("main.statusBar.format", { defaultValue: "Markdown + LaTeX" })}
                </span>
              </div>
              <div className="flex items-center gap-3">
                {selectedId && !isExternal && content.includes("images/") && (
                  <>
                    <button
                      type="button"
                      onClick={() => void handleCleanUnusedImages()}
                      className="text-[10px] text-ink-ghost hover:text-bamboo font-mono cursor-pointer transition-colors"
                    >
                      {t("main.images.cleanUnused", { defaultValue: "清理未使用图片" })}
                    </button>
                    <span className="text-[10px] text-ink-ghost/40">|</span>
                  </>
                )}
                <span className="text-[10px] text-ink-ghost font-mono">
                  {t("main.statusBar.encoding", { defaultValue: "UTF-8" })}
                </span>
                <span className="text-[10px] text-ink-ghost/40">|</span>
                <span className="text-[10px] text-ink-ghost font-mono tabular-nums">
                  {t("main.statusBar.byteSize", { size: byteSize, defaultValue: "{{size}} KB" })}
                </span>
              </div>
            </div>
          </div>
          {visibleSidePanel && settingsOverlay && (
            <div
              className="absolute inset-0 z-20"
              onClick={visibleSidePanel === "about" ? handleCloseAbout : handleCloseSettings}
            />
          )}
          <div
            className={`floral-side-panel relative shrink-0 overflow-hidden h-full ${
              visibleSidePanel ? "floral-side-panel-open" : ""
            } ${sidePanelExpanded ? "border-l border-paper-deep/20" : "border-l-0"} ${
              settingsOverlay
                ? `absolute right-0 top-0 bottom-0 z-30 w-[360px] transition-transform duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                    visibleSidePanel
                      ? "translate-x-0 shadow-xl pointer-events-auto"
                      : "translate-x-full pointer-events-none"
                  }`
                : `transition-[width] duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                    sidePanelExpanded ? "w-[360px]" : "w-0"
                  }`
            }`}
          >
            <div
              ref={aboutSwipeRef}
              aria-hidden={visibleSidePanel !== "about"}
              style={{
                visibility:
                  visibleSidePanel === "about" || mountedSidePanel === "about"
                    ? "visible"
                    : "hidden",
              }}
              className={`absolute inset-0 w-[360px] h-full transition-[opacity,transform] duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                sidePanelContentVisible && visibleSidePanel === "about"
                  ? "floral-side-panel-visible translate-x-0 opacity-100"
                  : "pointer-events-none translate-x-6 opacity-0"
              }`}
            >
              {aboutPrewarmed || mountedSidePanel === "about" || visibleSidePanel === "about" ? (
                <AboutPanel onClose={handleCloseAbout} active={visibleSidePanel === "about"} />
              ) : null}
            </div>
            <div
              ref={settingsSwipeRef}
              aria-hidden={visibleSidePanel !== "settings"}
              style={{
                visibility:
                  visibleSidePanel === "settings" || mountedSidePanel === "settings"
                    ? "visible"
                    : "hidden",
              }}
              className={`absolute inset-0 w-[360px] h-full transition-[opacity,transform] duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                sidePanelContentVisible && visibleSidePanel === "settings"
                  ? "floral-side-panel-visible translate-x-0 opacity-100"
                  : "pointer-events-none translate-x-6 opacity-0"
              }`}
            >
              {(settingsPrewarmed ||
                mountedSidePanel === "settings" ||
                visibleSidePanel === "settings") &&
              settingsConfig ? (
                <SettingsPanel
                  config={settingsConfig}
                  onChange={handleSettingsChange}
                  onMigrateDataDir={onSettingsMigrateDataDir}
                  onClose={handleCloseSettings}
                  active={visibleSidePanel === "settings"}
                  vaultCount={vaultCount}
                  categories={categories}
                  onRequestOpenVault={handleRequestOpenVault}
                  onRequestSetupOrChangePin={handleRequestSetupOrChangePin}
                  onOpenNoteHistory={(noteId, snapshotId) =>
                    void handleOpenHistoryForNote(noteId, snapshotId)
                  }
                />
              ) : null}
            </div>
          </div>
          {mountedSubpage ? (
            <div className="absolute inset-0 z-50 overflow-hidden pointer-events-none">
              <div
                ref={subpageOverlayRef}
                className={`floral-subpage-panel floral-paper-surface absolute inset-0 flex flex-col bg-paper ${
                  subpageContentVisible && visibleSubpage === mountedSubpage
                    ? "translate-x-0 opacity-100 pointer-events-auto"
                    : "pointer-events-none translate-x-6 opacity-0"
                }`}
              >
                <Suspense fallback={null}>
                  {mountedSubpage === "trash" ? (
                    <LazyTrashPanel
                      onClose={() => setTrashOpen(false)}
                      onChanged={() => void refreshNotes()}
                      vaultOpen={vaultOpen}
                    />
                  ) : (
                    <LazyCategoryBrowser
                      notes={scopedNotes}
                      categories={categories}
                      activeCategory={activeCategory}
                      onSelect={selectActiveCategory}
                      onCreateNoteInCategory={(catPath) => void handleNewNote(undefined, catPath)}
                      onClose={() => setCategoryBrowserOpen(false)}
                    />
                  )}
                </Suspense>
              </div>
            </div>
          ) : null}
        </div>
      </div>
      {noteMenu && noteMenuTarget && (
        <div
          ref={noteMenuRef}
          className={`popup-menu fixed z-[9999] min-w-[168px] py-1.5 bg-cloud/95 backdrop-blur-sm border border-paper-deep/50 rounded-lg overflow-x-hidden overflow-y-auto select-none ${noteMenuClosing ? "animate-menu-exit" : "animate-menu-enter"}`}
          style={{
            left: noteMenuPosition?.x ?? noteMenu.x,
            top: noteMenuPosition?.y ?? noteMenu.y,
            maxWidth: `calc(100vw - ${POPUP_VIEWPORT_MARGIN * 2}px)`,
            maxHeight: `calc(100vh - ${POPUP_VIEWPORT_MARGIN * 2}px)`,
          }}
          onMouseDown={(event) => event.stopPropagation()}
        >
          {noteMenuMode === "main" ? (
            <div key="main" className="animate-menu-slide-right">
              {noteContextMenuItems.map((item, index) => (
                <button
                  key={item.action}
                  onClick={() => handleNoteMenuAction(item.action)}
                  className={`w-full flex items-center justify-between px-3 py-1.5 text-[12px] font-body transition-colors cursor-pointer ${
                    item.tone === "danger"
                      ? "text-red-400 hover:bg-danger-bg hover:text-red-500"
                      : "text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo"
                  } ${index > 0 ? "border-t border-paper-deep/20" : ""}`}
                >
                  <span>{item.label}</span>
                </button>
              ))}
            </div>
          ) : (
            <div key="move" className="animate-menu-slide-left">
              <button
                onClick={() => setNoteMenuMode("main")}
                className="w-full flex items-center gap-1.5 px-3 py-1.5 text-[12px] font-body text-ink-ghost hover:bg-paper-warm transition-colors cursor-pointer border-b border-paper-deep/20"
              >
                <svg
                  width="10"
                  height="10"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2.5"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                >
                  <polyline points="15 18 9 12 15 6" />
                </svg>
                <span>{t("common.back", { defaultValue: "返回" })}</span>
              </button>
              <button
                onClick={() => void handleMoveNote(noteMenuTarget.id, "")}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer"
              >
                {t("main.category.uncategorized", { defaultValue: "未分类" })}
              </button>
              {flatCategories.map((node) => (
                <button
                  key={node.path}
                  onClick={() => void handleMoveNote(noteMenuTarget.id, node.path)}
                  className="w-full flex items-center gap-1.5 text-left pr-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer"
                  style={{ paddingLeft: `${12 + node.depth * 14}px` }}
                  title={node.path}
                >
                  {node.depth > 0 ? (
                    <span className="text-bamboo/35 text-[10px] select-none shrink-0">└</span>
                  ) : null}
                  <span className="truncate">{node.name}</span>
                </button>
              ))}
            </div>
          )}
        </div>
      )}

      {categoryMenu && (
        <div
          ref={categoryMenuRef}
          className={`popup-menu fixed z-[9999] min-w-[140px] py-1.5 bg-cloud/95 backdrop-blur-sm border border-paper-deep/50 rounded-lg overflow-x-hidden overflow-y-auto select-none ${categoryMenuClosing ? "animate-menu-exit" : "animate-menu-enter"}`}
          data-hover-suppressed={categoryMenuHoverSuppressed ? "" : undefined}
          style={{
            left: categoryMenuPosition?.x ?? categoryMenu.x,
            top: categoryMenuPosition?.y ?? categoryMenu.y,
            maxWidth: `calc(100vw - ${POPUP_VIEWPORT_MARGIN * 2}px)`,
            maxHeight: `calc(100vh - ${POPUP_VIEWPORT_MARGIN * 2}px)`,
          }}
          onMouseDown={(event) => event.stopPropagation()}
        >
          {categoryMenuConfirmDelete ? (
            <div key="category-confirm" className="animate-menu-slide-left">
              <div className="px-3 py-1.5 text-[11px] font-body text-ink-faint border-b border-paper-deep/20">
                {t("main.category.confirmDelete", {
                  category: categoryMenu.category,
                  defaultValue: "确认删除「{{category}}」？",
                })}
              </div>
              <button
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => {
                  void handleDeleteCategory(categoryMenu.category);
                  setCategoryMenuClosing(true);
                }}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-red-400 hover:bg-danger-bg hover:text-red-500 transition-colors cursor-pointer outline-none"
              >
                {t("main.category.confirmDeleteAction", { defaultValue: "确认删除" })}
              </button>
              <button
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => switchCategoryMenuPanel(false)}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer outline-none"
              >
                {t("common.cancel", { defaultValue: "取消" })}
              </button>
            </div>
          ) : (
            <div key="category-main" className="animate-menu-slide-right">
              <button
                onClick={() => {
                  const target = categoryMenu.category;
                  setCategoryMenuClosing(true);
                  void handleNewNote(undefined, target);
                }}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer"
              >
                {t("main.category.newNoteHere", { defaultValue: "在此新建笔记" })}
              </button>
              <button
                onClick={() => {
                  const parentPath = categoryMenu.category;
                  setCategoryMenuClosing(true);
                  setCreatingSubcategoryParent(parentPath);
                  setSubcategoryInputValue("");
                  setCollapsedCategories((prev) => {
                    const next = new Set(prev);
                    for (const anc of categoryAncestors(parentPath)) next.delete(anc);
                    return next;
                  });
                }}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer border-t border-paper-deep/20"
              >
                {t("main.category.newSubcategory", { defaultValue: "新建子分类" })}
              </button>
              <button
                onClick={() => {
                  setCategoryMenuClosing(true);
                  setRenamingCategory(categoryMenu.category);
                  setRenameCategoryValue(categoryMenu.category);
                }}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-ink-soft hover:bg-bamboo-mist/60 hover:text-bamboo transition-colors cursor-pointer border-t border-paper-deep/20"
              >
                {t("main.category.rename", { defaultValue: "重命名" })}
              </button>
              <button
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => switchCategoryMenuPanel(true)}
                className="w-full text-left px-3 py-1.5 text-[12px] font-body text-red-400 hover:bg-danger-bg hover:text-red-500 transition-colors cursor-pointer border-t border-paper-deep/20 outline-none"
              >
                {t("main.category.delete", { defaultValue: "删除分类" })}
              </button>
            </div>
          )}
        </div>
      )}

      {mobileMoveCategoryNote &&
        createPortal(
          <div
            className="fixed inset-0 z-[9995] flex flex-col justify-end bg-black/38 backdrop-blur-[2px] animate-fade-in"
            onClick={() => setMobileMoveCategoryNoteId(null)}
          >
            <div
              className="animate-sheet-up bg-paper rounded-t-2xl border-t border-paper-deep/55 shadow-[0_-12px_36px_rgba(0,0,0,0.2)] max-h-[72vh] flex flex-col overflow-hidden"
              style={{ paddingBottom: "calc(var(--floral-safe-bottom, 12px) + 12px)" }}
              onClick={(e) => e.stopPropagation()}
            >
              <div className="flex justify-center pt-2.5 pb-1 shrink-0">
                <div className="w-9 h-1 rounded-full bg-ink-ghost/35" />
              </div>
              <div className="flex items-center justify-between px-4 pb-2.5 border-b border-paper-deep/30 shrink-0">
                <div className="min-w-0 pr-3">
                  <div className="text-[14px] font-display font-semibold text-ink">
                    {t("noteMenu.moveToCategory", { defaultValue: "移动到分类" })}
                  </div>
                  <div className="text-[11px] text-ink-ghost truncate mt-0.5">
                    {mobileMoveCategoryNote.title ||
                      displayPreview(mobileMoveCategoryNote.preview) ||
                      t("common.untitledNote", { defaultValue: "无标题笔记" })}
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => setMobileMoveCategoryNoteId(null)}
                  className="px-2.5 h-8 rounded-lg text-[12px] text-ink-faint hover:bg-paper-warm cursor-pointer shrink-0"
                >
                  {t("common.cancel", { defaultValue: "取消" })}
                </button>
              </div>
              <div className="flex-1 overflow-y-auto px-3 py-2 space-y-1">
                <button
                  type="button"
                  onClick={() => void handleMoveNote(mobileMoveCategoryNote.id, "")}
                  className={`w-full flex items-center justify-between px-3.5 py-2.5 rounded-xl text-[13px] font-body cursor-pointer ${
                    !mobileMoveCategoryNote.category
                      ? "bg-bamboo-mist text-bamboo font-medium"
                      : "text-ink-soft hover:bg-paper-warm"
                  }`}
                >
                  <span>{t("main.category.uncategorized", { defaultValue: "未分类" })}</span>
                  {!mobileMoveCategoryNote.category && (
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.4"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <polyline points="20 6 9 17 4 12" />
                    </svg>
                  )}
                </button>
                {flatCategories.map((node) => {
                  const isCurrent = mobileMoveCategoryNote.category === node.path;
                  return (
                    <button
                      key={node.path}
                      type="button"
                      onClick={() => void handleMoveNote(mobileMoveCategoryNote.id, node.path)}
                      className={`w-full flex items-center justify-between pr-3.5 py-2.5 rounded-xl text-[13px] font-body cursor-pointer ${
                        isCurrent
                          ? "bg-bamboo-mist text-bamboo font-medium"
                          : "text-ink-soft hover:bg-paper-warm"
                      }`}
                      style={{ paddingLeft: `${14 + node.depth * 16}px` }}
                    >
                      <span className="inline-flex items-center gap-1.5 min-w-0">
                        {node.depth > 0 && (
                          <span className="text-bamboo/40 text-[11px] shrink-0">└</span>
                        )}
                        <span className="truncate">{node.name}</span>
                      </span>
                      {isCurrent && (
                        <svg
                          width="14"
                          height="14"
                          viewBox="0 0 24 24"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.4"
                          strokeLinecap="round"
                          strokeLinejoin="round"
                          className="shrink-0"
                        >
                          <polyline points="20 6 9 17 4 12" />
                        </svg>
                      )}
                    </button>
                  );
                })}
              </div>
            </div>
          </div>,
          document.body,
        )}

      <SelectionFormatBar
        rect={!isPlainNote && !mdSlashMenu ? mdSelectionBarRect : null}
        actions={MARKDOWN_SELECTION_ACTIONS}
        onAction={(actionId) => {
          if (contentRef.current) {
            applyFormat(contentRef.current, actionId as FormatAction, t, setContent, markDirty);
            setMdSelectionBarRect(null);
          }
        }}
      />

      <SlashCommandPopup<MarkdownSlashAction>
        anchor={!isPlainNote && mdSlashMenu ? mdSlashMenu.anchor : null}
        items={mdSlashItems}
        usageCounts={mdSlashUsage}
        activeIndex={mdSlashIndex}
        onActiveIndexChange={setMdSlashIndex}
        onClose={() => setMdSlashMenu(null)}
        onSelect={applyMarkdownSlashCommand}
      />

      {commandPaletteOpen && (
        <Suspense fallback={null}>
          <LazyCommandPalette
            open={commandPaletteOpen}
            notes={scopedNotes}
            selectedId={selectedId}
            imageBaseDir={imageBaseDir ?? undefined}
            paperTheme={settingsConfig?.paperTheme}
            readingWidth={settingsConfig?.readingWidth ?? "comfortable"}
            vaultOpen={vaultOpen}
            t={t}
            onClose={() => setCommandPaletteOpen(false)}
            onSelectNote={(id) => void handleSelectNote(id)}
            onNewNote={(kind) => void handleNewNote(kind)}
            onQuickVoiceRecord={() => void handleStartQuickVoice()}
            onImportNote={() => void handleImportNote()}
            onExportBackup={() => void handleQuickExportBackup()}
            onExportPoster={selectedId ? () => void handleOpenPosterForNote() : undefined}
            onTriggerSync={() => void handleQuickTriggerSync()}
            onSelectPaperTheme={handleQuickSelectPaperTheme}
            onToggleReadingWidth={handleToggleReadingWidth}
            onToggleVault={() => void handleRequestOpenVault()}
            onOpenCategories={openCategoryBrowser}
            onOpenTrash={openTrash}
            onOpenSettings={() => void handleOpenSettings()}
            allTagStats={allTagStats}
            onFilterByTag={(tag) => {
              setActiveTags([tag]);
              setSidebarCollapsed(false);
            }}
          />
        </Suspense>
      )}

      {quickTagNoteId && (
        <Suspense fallback={null}>
          <LazyQuickTagModal
            note={notes.find((n) => n.id === quickTagNoteId) ?? null}
            allTagStats={allTagStats}
            onClose={() => setQuickTagNoteId(null)}
            onSaveTags={(noteId, nextTags) => void handleSetNoteTags(noteId, nextTags)}
          />
        </Suspense>
      )}

      {pinchZoomBadge !== null &&
        createPortal(
          <div className="pointer-events-none fixed left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2 z-[9994] px-3.5 py-1.5 rounded-full bg-ink/82 text-paper text-[13px] font-mono tabular-nums shadow-lg backdrop-blur-sm animate-fade-in">
            字号 {pinchZoomBadge}px
          </div>,
          document.body,
        )}

      {posterNote && (
        <Suspense fallback={null}>
          <LazyPosterExportModal
            note={posterNote}
            initialPaperTheme={settingsConfig?.paperTheme}
            isMobile={isMobile}
            onClose={() => setPosterNote(null)}
          />
        </Suspense>
      )}

      {historyDrawerSession && (
        <Suspense fallback={null}>
          <LazyNoteHistoryDrawer
            open
            noteId={historyDrawerSession.noteId}
            noteTitle={
              selectedId === historyDrawerSession.noteId
                ? title
                : (notes.find((n) => n.id === historyDrawerSession.noteId)?.title ?? "")
            }
            currentContent={selectedId === historyDrawerSession.noteId ? content : ""}
            currentCategory={
              selectedId === historyDrawerSession.noteId
                ? (selectedNote?.category ?? "")
                : (notes.find((n) => n.id === historyDrawerSession.noteId)?.category ?? "")
            }
            currentTags={
              selectedId === historyDrawerSession.noteId
                ? (selectedNote?.tags ?? [])
                : (notes.find((n) => n.id === historyDrawerSession.noteId)?.tags ?? [])
            }
            currentKind={
              selectedId === historyDrawerSession.noteId
                ? noteKind
                : (notes.find((n) => n.id === historyDrawerSession.noteId)?.kind ?? "markdown")
            }
            initialSnapshotId={historyDrawerSession.initialSnapshotId}
            onBeforeRestore={async () => {
              if (
                selectedIdRef.current === historyDrawerSession.noteId &&
                saveStateRef.current === "dirty"
              ) {
                await saveCurrentNote(true);
              }
            }}
            onRestored={handleSnapshotRestored}
            onClose={() => setHistoryDrawerSession(null)}
          />
        </Suspense>
      )}

      {lightboxSession && (
        <Suspense fallback={null}>
          <LazyImageLightbox
            images={lightboxSession.images}
            initialIndex={lightboxSession.index}
            imageBaseDir={imageBaseDir ?? undefined}
            isMobile={isMobile}
            onClose={() => setLightboxSession(null)}
            onEdit={
              !isExternal
                ? (rawSrc) => {
                    setLightboxSession(null);
                    void handleImageClick(rawSrc);
                  }
                : undefined
            }
          />
        </Suspense>
      )}

      {imageEditSession && (
        <Suspense fallback={null}>
          <LazyImageEditor
            imageSrc={imageEditSession.dataUrl}
            initialDoc={imageEditSession.initialDoc}
            restoreRevision={imageEditSession.restoreRevision}
            onSave={(pngDataUrl, objects, meta) =>
              void handleImageEditorSave(pngDataUrl, objects, meta)
            }
            onCancel={() => setImageEditSession(null)}
            onRestoreOriginal={imageEditSession.hasOriginal ? handleImageEditorRestore : undefined}
          />
        </Suspense>
      )}

      <MobileNoteActionSheet
        note={
          mobileActionSheetNoteId
            ? (notes.find((n) => n.id === mobileActionSheetNoteId) ?? null)
            : null
        }
        imageBaseDir={imageBaseDir ?? undefined}
        t={t}
        onClose={() => setMobileActionSheetNoteId(null)}
        onSetPrivacy={(noteId, privacy) => handleSetNotePrivacy(noteId, privacy)}
        onTogglePin={(noteId) => void handleTogglePin(noteId)}
        onOpenTags={(noteId) => setQuickTagNoteId(noteId)}
        onRequestMoveCategory={(noteId) => setMobileMoveCategoryNoteId(noteId)}
        onOpenPoster={(note) => void handleOpenPosterForNote(note)}
        onExportNote={(note) => void handleExportNote(note)}
        onDeleteNote={(noteId) => void handleDeleteNote(noteId)}
      />

      <TagManageModal
        action={tagManageAction}
        allTagStats={allTagStats}
        scopedNotes={scopedNotes}
        onClose={() => setTagManageAction(null)}
        onConfirmRename={handleConfirmRenameTag}
        onConfirmDelete={handleConfirmDeleteTag}
      />

      {vaultModal && (
        <Suspense fallback={null}>
          <LazyVaultLockModal
            mode={vaultModal.mode}
            storedPinHash={settingsConfig?.vaultPinHash}
            isMobile={isMobile}
            contextHint={vaultModal.contextHint}
            onUnlockSuccess={() => enterVaultUnlocked()}
            onSavePinHash={handleSaveVaultPinHash}
            onClose={() => {
              pendingVaultActionRef.current = null;
              setVaultModal(null);
            }}
          />
        </Suspense>
      )}

      {createPortal(
        <RecordingPill
          visible={recorder.isRecording}
          subscribeMeter={recorder.subscribeMeter}
          mode={recordingMode}
          isMobile={isMobile}
          onCancel={handleCancelRecording}
          onFinish={onFinishRecordingStable}
        />,
        document.body,
      )}
    </div>
  );
}
