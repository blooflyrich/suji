import {
  forwardRef,
  memo,
  useCallback,
  useEffect,
  useImperativeHandle,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { createPortal } from "react-dom";
import { convertFileSrc } from "@tauri-apps/api/core";
import { toDisplayHtml, toStoredHtml } from "./html";
import { waitForImageReady } from "./imageDecodeCache";
import { attachAudioDurationFix } from "../media/audioDurationFix";
import { extractClipboardImageFiles } from "../images/useImagePaste";
import { readNativeClipboardImage } from "../platform/floatingBubble";
import {
  createRichHistory,
  pushRichHistory,
  redoRichHistory,
  undoRichHistory,
  type RichHistoryState,
} from "./history";
import {
  PLAIN_SLASH_COMMANDS,
  detectSlashTrigger,
  filterSlashCommands,
  loadSlashUsage,
  recordSlashUsage,
  type PlainSlashAction,
  type SlashCommandItem,
  type SlashUsageMap,
} from "../editor/slashCommands";
import {
  SelectionFormatBar,
  SlashCommandPopup,
  type SelectionFormatAction,
} from "../../components/EditorAssistOverlays";
import { InlineImageResizeOverlay } from "../../components/InlineImageResizeOverlay";
import { showToast } from "../../components/Toast";
import { copyImageToClipboard } from "../images/copyImage";
import { getErrorMessage } from "../notes/api";
import { parseImageWidthPercent } from "../markdown/imageResize";
import i18n from "../../locales";
import "./RichTextEditor.css";

const PLAIN_SELECTION_ACTIONS: readonly SelectionFormatAction[] = [
  { id: "bold", label: "B", title: "加粗", className: "font-bold" },
  { id: "italic", label: "I", title: "斜体", className: "italic" },
  { id: "underline", label: "U", title: "下划线", className: "underline" },
  { id: "strikeThrough", label: "S", title: "删除线", className: "line-through" },
  { id: "h2", label: "H", title: "标题", className: "font-bold" },
  { id: "quote", label: "❝", title: "引用" },
  { id: "clear", label: "清", title: "清除格式", className: "text-[10.5px]" },
];

export interface RichTextEditorHandle {
  /** 在当前光标处插入一段 HTML（图片 / 录音），自动转换为可显示的 asset URL。 */
  insertHtml: (fragment: string) => void;
  focus: () => void;
  /** 将光标直接定位到正文最末尾并滚到底部（用于预览切换编辑直达续写）。 */
  focusEnd: () => void;
  undo: () => boolean;
  redo: () => boolean;
  /** 立即冲刷尚未回写的防抖打字内容，确保保存或切笔记前零丢字。 */
  flush: () => void;
}

const TRAILING_LINE_ATTR = "data-floral-trailing";

function isSyntheticTrailingEmpty(node: Element | null): boolean {
  if (!node || !node.hasAttribute(TRAILING_LINE_ATTR)) return false;
  if (node.querySelector("img, audio")) return false;
  const text = (node.textContent ?? "").replace(/\u200B/g, "").trim();
  return text.length === 0;
}

/**
 * 解决「图片或录音在笔记最末尾时，点不到下方光标、无法新起一行打字」的痛点：
 * 若编辑区最后一个有意义的节点是 <img> 或 <audio>，自动补一个带哨兵属性的空行
 * `<div data-floral-trailing="1"><br></div>`；只要用户还没在里面输入文字，
 * readBack 读回存储态时会把它剥掉，绝不污染原笔记或触发无意义同步。
 */
function ensureTrailingEditableLine(root: HTMLElement): HTMLElement | null {
  const existing = root.lastElementChild;
  if (existing && existing.hasAttribute(TRAILING_LINE_ATTR)) {
    return existing as HTMLElement;
  }
  const lastLeaf = lastMeaningfulDescendant(root);
  if (!isMediaElement(lastLeaf)) return null;
  const line = document.createElement("div");
  line.setAttribute(TRAILING_LINE_ATTR, "1");
  line.appendChild(document.createElement("br"));
  root.appendChild(line);
  return line;
}

function placeCaretInside(node: Node, atEnd = true) {
  try {
    const range = document.createRange();
    if (
      node.nodeType === Node.ELEMENT_NODE &&
      (node as Element).childNodes.length === 1 &&
      (node as Element).firstChild?.nodeName === "BR"
    ) {
      range.setStart(node, 0);
      range.collapse(true);
    } else {
      range.selectNodeContents(node);
      range.collapse(!atEnd);
    }
    const sel = window.getSelection();
    sel?.removeAllRanges();
    sel?.addRange(range);
  } catch {
    // 忽略个别 WebView 选区异常
  }
}

type RichMediaElement = HTMLImageElement | HTMLAudioElement;

function isMediaElement(node: Node | null | undefined): node is RichMediaElement {
  if (!node || node.nodeType !== Node.ELEMENT_NODE) return false;
  const tag = (node as Element).tagName;
  return tag === "IMG" || tag === "AUDIO";
}

function isEmptyTextNode(node: Node): boolean {
  return node.nodeType === Node.TEXT_NODE && (node.textContent ?? "").replace(/\u200B/g, "") === "";
}

function lastMeaningfulDescendant(node: Node): Node | null {
  if (isMediaElement(node)) {
    return node;
  }
  let cur = node.lastChild;
  let skippedBr = false;
  while (cur) {
    if (isEmptyTextNode(cur)) {
      cur = cur.previousSibling;
      continue;
    }
    if (!skippedBr && cur.nodeType === Node.ELEMENT_NODE && (cur as Element).tagName === "BR") {
      skippedBr = true;
      cur = cur.previousSibling;
      continue;
    }
    return lastMeaningfulDescendant(cur);
  }
  return null;
}

function firstMeaningfulDescendant(node: Node): Node | null {
  if (isMediaElement(node)) {
    return node;
  }
  let cur = node.firstChild;
  let skippedBr = false;
  while (cur) {
    if (isEmptyTextNode(cur)) {
      cur = cur.nextSibling;
      continue;
    }
    if (!skippedBr && cur.nodeType === Node.ELEMENT_NODE && (cur as Element).tagName === "BR") {
      skippedBr = true;
      cur = cur.nextSibling;
      continue;
    }
    return firstMeaningfulDescendant(cur);
  }
  return null;
}

/**
 * 解决 contentEditable 在「图片或录音下方还有文字」时，光标停在文字行首按 Backspace
 * 或媒体元素前按 Delete 无法删除相邻 `<img>` / `<audio>` 的浏览器原生缺陷。
 */
function findAdjacentMediaForDeletion(
  root: HTMLElement,
  range: Range,
  direction: "backward" | "forward",
): RichMediaElement | null {
  if (!range.collapsed) return null;
  let container: Node = range.startContainer;
  let offset = range.startOffset;

  if (direction === "backward") {
    if (container.nodeType === Node.TEXT_NODE) {
      const before = (container.textContent ?? "").slice(0, offset).replace(/\u200B/g, "");
      if (before.length > 0) return null;
      const parent = container.parentNode;
      if (!parent) return null;
      offset = Array.prototype.indexOf.call(parent.childNodes, container);
      container = parent;
    }

    let curNode: Node = container;
    let curOffset = offset;
    while (curNode && root.contains(curNode)) {
      // 检查 curNode 内 curOffset 之前的兄弟节点（跳过空文本和单个分隔 <br>）
      let idx = curOffset - 1;
      let skippedBr = false;
      while (idx >= 0) {
        const prev = curNode.childNodes[idx];
        if (!prev || isEmptyTextNode(prev)) {
          idx -= 1;
          continue;
        }
        if (
          !skippedBr &&
          prev.nodeType === Node.ELEMENT_NODE &&
          (prev as Element).tagName === "BR"
        ) {
          skippedBr = true;
          idx -= 1;
          continue;
        }
        const leaf = lastMeaningfulDescendant(prev);
        if (isMediaElement(leaf)) {
          return leaf;
        }
        return null;
      }
      if (curNode === root) return null;
      const parent = curNode.parentNode;
      if (!parent) return null;
      curOffset = Array.prototype.indexOf.call(parent.childNodes, curNode);
      curNode = parent;
    }
    return null;
  }

  // direction === "forward" (Delete 键)
  if (container.nodeType === Node.TEXT_NODE) {
    const after = (container.textContent ?? "").slice(offset).replace(/\u200B/g, "");
    if (after.length > 0) return null;
    const parent = container.parentNode;
    if (!parent) return null;
    offset = Array.prototype.indexOf.call(parent.childNodes, container) + 1;
    container = parent;
  }

  let curNode: Node = container;
  let curOffset = offset;
  while (curNode && root.contains(curNode)) {
    let idx = curOffset;
    let skippedBr = false;
    while (idx < curNode.childNodes.length) {
      const next = curNode.childNodes[idx];
      if (!next || isEmptyTextNode(next)) {
        idx += 1;
        continue;
      }
      if (!skippedBr && next.nodeType === Node.ELEMENT_NODE && (next as Element).tagName === "BR") {
        skippedBr = true;
        idx += 1;
        continue;
      }
      const leaf = firstMeaningfulDescendant(next);
      if (isMediaElement(leaf)) {
        return leaf;
      }
      return null;
    }
    if (curNode === root) return null;
    const parent = curNode.parentNode;
    if (!parent) return null;
    curOffset = Array.prototype.indexOf.call(parent.childNodes, curNode) + 1;
    curNode = parent;
  }
  return null;
}

interface RichTextEditorProps {
  /** 存储态 HTML（相对路径引用），由父组件负责自动保存。 */
  content: string;
  onChange: (storedHtml: string) => void;
  imageBaseDir?: string;
  fontSize?: number;
  disabled?: boolean;
  onImageClick?: (storedSrc: string) => void;
  /** 点击悬浮工具栏「查看大图」进入灯箱缩放预览。 */
  onImagePreview?: (storedSrc: string) => void;
  /** 粘贴或拖入图片文件时交由外部落盘为独立图片，避免把巨型 base64 塞进正文。 */
  onPasteFiles?: (files: File[]) => void;
  /** v1.8.0：斜杠命令触发插图/贴图/录音回调。 */
  onPickImages?: () => void;
  onPasteClipboardImage?: () => void;
  onToggleRecording?: () => void;
  /** 正文写入 DOM 完成首帧后触发，用于撤掉切换遮罩（不再等大图解码）。 */
  onContentReady?: () => void;
  placeholder?: string;
}

/**
 * 「普通笔记」的记事本式编辑器：contenteditable，图片/录音直接内联显示，
 * 用户看不到 `![](images/...)` 这类源码。正文仍以 HTML 片段字符串保存，
 * 对同步层就是一段普通文本，content_hash / 状态表完全不用改。
 *
 * v1.3.9 图片交互升级：
 * - 单击图片选中并弹出独立悬浮操作栏（编辑标注 / 删除），不污染正文 HTML；
 * - 双击图片直接进入图片编辑器；
 * - 选中状态下按 Backspace / Delete，或在图片下方行首按 Backspace、图片前按 Delete，
 *   均能稳定删除该图片，解决「下方还有文字时无法删图」的问题。
 */
export const RichTextEditor = memo(
  forwardRef<RichTextEditorHandle, RichTextEditorProps>(function RichTextEditor(
    {
      content,
      onChange,
      imageBaseDir,
      fontSize = 14,
      disabled,
      onImageClick,
      onImagePreview,
      onPasteFiles,
      onPickImages,
      onPasteClipboardImage,
      onToggleRecording,
      onContentReady,
      placeholder,
    },
    ref,
  ) {
    const divRef = useRef<HTMLDivElement>(null);
    const lastEmitted = useRef<{ stored: string; base?: string } | null>(null);
    const historyRef = useRef<RichHistoryState>(createRichHistory(content));
    const mediaCountRef = useRef<number>(0);
    const contentReadyRef = useRef(onContentReady);
    contentReadyRef.current = onContentReady;

    const [selectionBarRect, setSelectionBarRect] = useState<{
      left: number;
      top: number;
      bottom: number;
    } | null>(null);
    const [slashMenu, setSlashMenu] = useState<{
      node: Text;
      start: number;
      end: number;
      query: string;
      anchor: { left: number; top: number; height: number };
    } | null>(null);
    const [slashIndex, setSlashIndex] = useState(0);
    const [plainSlashUsage, setPlainSlashUsage] = useState<SlashUsageMap>(() =>
      loadSlashUsage("plain"),
    );
    const pendingReadBackTimerRef = useRef<number | null>(null);
    const pendingReadBackDirtyRef = useRef(false);

    const slashItems = useMemo(
      () =>
        slashMenu
          ? filterSlashCommands(PLAIN_SLASH_COMMANDS, slashMenu.query, plainSlashUsage)
          : [],
      [slashMenu, plainSlashUsage],
    );

    const updateSelectionBar = useCallback(() => {
      if (disabled) {
        setSelectionBarRect(null);
        return;
      }
      const root = divRef.current;
      const sel = window.getSelection();
      if (!root || !sel || sel.rangeCount === 0 || sel.isCollapsed) {
        setSelectionBarRect(null);
        return;
      }
      const range = sel.getRangeAt(0);
      if (!root.contains(range.commonAncestorContainer) || !sel.toString().trim()) {
        setSelectionBarRect(null);
        return;
      }
      const rect = range.getBoundingClientRect();
      if (rect.width === 0 && rect.height === 0) {
        setSelectionBarRect(null);
        return;
      }
      setSelectionBarRect({
        left: rect.left + rect.width / 2,
        top: rect.top,
        bottom: rect.bottom,
      });
    }, [disabled]);

    useEffect(() => {
      let rafId = 0;
      const onSelChange = () => {
        if (rafId) return;
        rafId = requestAnimationFrame(() => {
          rafId = 0;
          updateSelectionBar();
        });
      };
      document.addEventListener("selectionchange", onSelChange);
      return () => {
        if (rafId) cancelAnimationFrame(rafId);
        document.removeEventListener("selectionchange", onSelChange);
      };
    }, [updateSelectionBar]);

    const detectPlainSlash = useCallback(() => {
      if (disabled) {
        setSlashMenu(null);
        return;
      }
      const root = divRef.current;
      const sel = window.getSelection();
      if (!root || !sel || sel.rangeCount === 0 || !sel.isCollapsed) {
        setSlashMenu(null);
        return;
      }
      const range = sel.getRangeAt(0);
      if (
        !root.contains(range.startContainer) ||
        range.startContainer.nodeType !== Node.TEXT_NODE
      ) {
        setSlashMenu(null);
        return;
      }
      const textNode = range.startContainer as Text;
      const trigger = detectSlashTrigger(textNode.data, range.startOffset);
      if (!trigger) {
        setSlashMenu(null);
        return;
      }
      const caretRect = range.getBoundingClientRect();
      const rootRect = root.getBoundingClientRect();
      setSlashMenu({
        node: textNode,
        start: trigger.start,
        end: trigger.end,
        query: trigger.query,
        anchor: {
          left: caretRect.width || caretRect.left ? caretRect.left : rootRect.left + 12,
          top: caretRect.height || caretRect.top ? caretRect.top : rootRect.top + 12,
          height: caretRect.height || 22,
        },
      });
      setSlashIndex(0);
    }, [disabled]);

    const selectedMediaRef = useRef<RichMediaElement | null>(null);
    const [selectedImageState, setSelectedImageState] = useState<{
      el: HTMLImageElement;
      src: string;
      widthPercent: number | null;
    } | null>(null);
    const [selectedAudioOverlay, setSelectedAudioOverlay] = useState<{
      src: string;
      top: number;
      left: number;
    } | null>(null);

    const clearSelectedMedia = useCallback(() => {
      if (selectedMediaRef.current) {
        selectedMediaRef.current.classList.remove("floral-rich-img-selected");
        selectedMediaRef.current = null;
      }
      setSelectedImageState(null);
      setSelectedAudioOverlay(null);
    }, []);

    const positionToolbarForAudio = useCallback(
      (el: HTMLAudioElement) => {
        if (!el.isConnected) {
          clearSelectedMedia();
          return;
        }
        const rect = el.getBoundingClientRect();
        if (rect.bottom < 0 || rect.top > window.innerHeight) {
          setSelectedAudioOverlay(null);
          return;
        }
        const stored = el.getAttribute("data-floral-src") ?? el.getAttribute("src") ?? "";
        const barWidth = 96;
        const top = Math.max(12, Math.min(window.innerHeight - 44, rect.top - 36));
        const left = Math.max(
          12,
          Math.min(window.innerWidth - barWidth - 12, rect.right - barWidth - 4),
        );
        setSelectedAudioOverlay({ src: stored, top, left });
      },
      [clearSelectedMedia],
    );

    const selectMediaElement = useCallback(
      (el: RichMediaElement) => {
        if (selectedMediaRef.current && selectedMediaRef.current !== el) {
          selectedMediaRef.current.classList.remove("floral-rich-img-selected");
        }
        selectedMediaRef.current = el;
        el.classList.add("floral-rich-img-selected");
        if (el.tagName === "AUDIO") {
          setSelectedImageState(null);
          positionToolbarForAudio(el as HTMLAudioElement);
        } else {
          setSelectedAudioOverlay(null);
          const img = el as HTMLImageElement;
          const stored = img.getAttribute("data-floral-src") ?? img.getAttribute("src") ?? "";
          setSelectedImageState({
            el: img,
            src: stored,
            widthPercent: parseImageWidthPercent(img.getAttribute("width"), img.style),
          });
        }
      },
      [positionToolbarForAudio],
    );

    const cancelPendingReadBack = useCallback(() => {
      if (pendingReadBackTimerRef.current !== null) {
        window.clearTimeout(pendingReadBackTimerRef.current);
        pendingReadBackTimerRef.current = null;
      }
      pendingReadBackDirtyRef.current = false;
    }, []);

    const readBack = useCallback(
      (options?: { coalesce?: boolean; recordHistory?: boolean }) => {
        cancelPendingReadBack();
        const el = divRef.current;
        if (!el) return;
        const lastEl = el.lastElementChild;
        let rawHtml: string;
        if (lastEl && lastEl.hasAttribute(TRAILING_LINE_ATTR)) {
          if (isSyntheticTrailingEmpty(lastEl)) {
            // 仅把未输入文字的哨兵末行剥离，避免整树 cloneNode(true) + 二次 innerHTML
            const fullHtml = el.innerHTML;
            const sentinelHtml = lastEl.outerHTML;
            if (!lastEl.nextSibling && fullHtml.endsWith(sentinelHtml)) {
              rawHtml = fullHtml.slice(0, fullHtml.length - sentinelHtml.length);
            } else {
              const parts: string[] = [];
              for (const child of Array.from(el.childNodes)) {
                if (child === lastEl) continue;
                if (child.nodeType === Node.ELEMENT_NODE) {
                  parts.push((child as Element).outerHTML);
                } else if (child.nodeType === Node.TEXT_NODE) {
                  parts.push(
                    (child.textContent ?? "")
                      .replace(/&/g, "&amp;")
                      .replace(/</g, "&lt;")
                      .replace(/>/g, "&gt;"),
                  );
                }
              }
              rawHtml = parts.join("");
            }
          } else {
            // 用户已在末行开始打字，转正为真实内容行后再单次读取 innerHTML
            lastEl.removeAttribute(TRAILING_LINE_ATTR);
            rawHtml = el.innerHTML;
          }
        } else {
          rawHtml = el.innerHTML;
        }
        let stored = toStoredHtml(rawHtml);
        if (/^(?:<p><br><\/p>|<div><br><\/div>|<br>)$/i.test(stored.trim())) {
          stored = "";
        }
        if (options?.recordHistory !== false) {
          historyRef.current = pushRichHistory(historyRef.current, stored, {
            coalesce: options?.coalesce ?? false,
          });
        }
        lastEmitted.current = { stored, base: imageBaseDir };
        onChange(stored);
      },
      [cancelPendingReadBack, imageBaseDir, onChange],
    );

    const flushPendingReadBack = useCallback(() => {
      if (pendingReadBackDirtyRef.current) {
        readBack({ coalesce: true, recordHistory: true });
      }
    }, [readBack]);

    /** 高频连续输入期间合并 110ms 内的 innerHTML 序列化与父级同步，保持零延迟打字手感。 */
    const scheduleTypingReadBack = useCallback(() => {
      pendingReadBackDirtyRef.current = true;
      if (pendingReadBackTimerRef.current !== null) {
        window.clearTimeout(pendingReadBackTimerRef.current);
      }
      pendingReadBackTimerRef.current = window.setTimeout(() => {
        pendingReadBackTimerRef.current = null;
        if (pendingReadBackDirtyRef.current) {
          pendingReadBackDirtyRef.current = false;
          readBack({ coalesce: true, recordHistory: true });
        }
      }, 110);
    }, [readBack]);

    const flushPendingReadBackRef = useRef(flushPendingReadBack);
    flushPendingReadBackRef.current = flushPendingReadBack;

    useEffect(() => {
      return () => {
        if (pendingReadBackTimerRef.current !== null) {
          window.clearTimeout(pendingReadBackTimerRef.current);
          pendingReadBackTimerRef.current = null;
        }
        // 卸载前同步冲刷 110ms 防抖内的最新打字内容，防止移动端快速点返回丢失末尾字符
        flushPendingReadBackRef.current();
      };
    }, []);

    const removeMediaElement = useCallback(
      (media: RichMediaElement) => {
        if (!media.isConnected) return;
        // 确保删前状态已在历史栈顶，避免刚打完字删录音时撤销把文字一起吃掉
        readBack({ coalesce: false, recordHistory: true });
        if (media.tagName === "AUDIO") {
          try {
            (media as HTMLAudioElement).pause();
          } catch {
            // 忽略暂停异常
          }
        }
        const parent = media.parentElement;
        media.remove();
        // 若删完媒体后父级块元素完全为空且不是根容器，移除空残留防止多余空行卡光标
        if (
          parent &&
          parent !== divRef.current &&
          parent.childNodes.length === 0 &&
          (parent.tagName === "DIV" || parent.tagName === "P")
        ) {
          parent.remove();
        }
        clearSelectedMedia();
        mediaCountRef.current = divRef.current?.querySelectorAll("img, audio").length ?? 0;
        readBack({ coalesce: false, recordHistory: true });
        // 删完媒体后立刻把焦点还给编辑区，保证用户随手按 Ctrl+Z 即可立刻撤销恢复图片/录音
        divRef.current?.focus();
      },
      [clearSelectedMedia, readBack],
    );

    const hydrateAudios = useCallback((root: HTMLElement) => {
      const audios = Array.from(root.querySelectorAll("audio"));
      for (const audio of audios) {
        audio.preload = "metadata";
        attachAudioDurationFix(audio);
      }
    }, []);

    const applySnapshotToDom = useCallback(
      (storedHtml: string) => {
        const el = divRef.current;
        if (!el) return;
        clearSelectedMedia();
        el.innerHTML = toDisplayHtml(storedHtml, imageBaseDir, convertFileSrc);
        hydrateAudios(el);
        ensureTrailingEditableLine(el);
        mediaCountRef.current = el.querySelectorAll("img, audio").length;
        for (const img of Array.from(el.querySelectorAll("img"))) {
          img.decoding = "async";
          img.loading = "lazy";
          img.style.opacity = "1";
          const pct = parseImageWidthPercent(img.getAttribute("width"));
          if (pct !== null) {
            img.style.width = `${pct}%`;
            img.style.maxHeight = "none";
            img.style.height = "auto";
          }
        }
        lastEmitted.current = { stored: storedHtml, base: imageBaseDir };
        onChange(storedHtml);
        // 把光标放到末尾，避免撤回后焦点丢失
        el.focus();
        try {
          const range = document.createRange();
          range.selectNodeContents(el);
          range.collapse(false);
          const sel = window.getSelection();
          sel?.removeAllRanges();
          sel?.addRange(range);
        } catch {
          // 忽略个别 WebView 选区异常
        }
      },
      [clearSelectedMedia, hydrateAudios, imageBaseDir, onChange],
    );

    const performUndo = useCallback((): boolean => {
      if (disabled) return false;
      flushPendingReadBack();
      const result = undoRichHistory(historyRef.current);
      if (result.html === null) return false;
      historyRef.current = result.state;
      applySnapshotToDom(result.html);
      return true;
    }, [applySnapshotToDom, disabled, flushPendingReadBack]);

    const performRedo = useCallback((): boolean => {
      if (disabled) return false;
      flushPendingReadBack();
      const result = redoRichHistory(historyRef.current);
      if (result.html === null) return false;
      historyRef.current = result.state;
      applySnapshotToDom(result.html);
      return true;
    }, [applySnapshotToDom, disabled, flushPendingReadBack]);

    // 全局兜底监听 Ctrl+Z / Ctrl+Y：点击图片悬浮栏「删除」后焦点可能落在编辑区外，
    // 只要当前焦点不在标题栏/搜索框等原生输入框内，就能直接按撤销键恢复图片或录音。
    useEffect(() => {
      if (disabled) return;
      const onGlobalKeyDown = (event: KeyboardEvent) => {
        const mod = event.ctrlKey || event.metaKey;
        if (!mod || event.altKey) return;
        const active = document.activeElement as HTMLElement | null;
        if (active && active !== divRef.current) {
          const tag = active.tagName;
          if (tag === "INPUT" || tag === "TEXTAREA" || active.isContentEditable) {
            return;
          }
        }
        const lower = event.key.toLowerCase();
        if (lower === "z" && !event.shiftKey) {
          if (performUndo()) event.preventDefault();
        } else if (lower === "y" || (lower === "z" && event.shiftKey)) {
          if (performRedo()) event.preventDefault();
        }
      };
      document.addEventListener("keydown", onGlobalKeyDown);
      return () => document.removeEventListener("keydown", onGlobalKeyDown);
    }, [disabled, performUndo, performRedo]);

    useEffect(() => {
      if (!selectedAudioOverlay) return;
      let rafId = 0;
      const syncPosition = () => {
        if (rafId) return;
        rafId = requestAnimationFrame(() => {
          rafId = 0;
          if (selectedMediaRef.current && selectedMediaRef.current.tagName === "AUDIO") {
            positionToolbarForAudio(selectedMediaRef.current as HTMLAudioElement);
          }
        });
      };
      const handleGlobalPointerDown = (event: globalThis.PointerEvent) => {
        const target = event.target as HTMLElement | null;
        if (!target) return;
        if (target === selectedMediaRef.current) return;
        if (target.closest(".floral-rich-img-toolbar")) return;
        clearSelectedMedia();
      };
      window.addEventListener("scroll", syncPosition, { capture: true, passive: true });
      window.addEventListener("resize", syncPosition, { passive: true });
      document.addEventListener("pointerdown", handleGlobalPointerDown);
      return () => {
        if (rafId) cancelAnimationFrame(rafId);
        window.removeEventListener("scroll", syncPosition, true);
        window.removeEventListener("resize", syncPosition);
        document.removeEventListener("pointerdown", handleGlobalPointerDown);
      };
    }, [selectedAudioOverlay, positionToolbarForAudio, clearSelectedMedia]);

    const handleCommitPlainImageWidth = useCallback(
      (nextWidthPercent: number | null) => {
        const img = selectedImageState?.el;
        if (!img || !img.isConnected) return;
        if (nextWidthPercent === null) {
          img.removeAttribute("width");
          img.removeAttribute("height");
          img.style.removeProperty("width");
          img.style.removeProperty("max-height");
          img.style.removeProperty("height");
        } else {
          img.setAttribute("width", `${nextWidthPercent}%`);
          img.removeAttribute("height");
          img.style.width = `${nextWidthPercent}%`;
          img.style.maxHeight = "none";
          img.style.height = "auto";
        }
        setSelectedImageState((prev) =>
          prev && prev.el === img ? { ...prev, widthPercent: nextWidthPercent } : prev,
        );
        readBack({ coalesce: false, recordHistory: true });
      },
      [selectedImageState, readBack],
    );

    useLayoutEffect(() => {
      const el = divRef.current;
      if (!el) return;
      if (lastEmitted.current?.stored === content && lastEmitted.current?.base === imageBaseDir) {
        return;
      }
      clearSelectedMedia();
      cancelPendingReadBack();
      // 若只是 imageBaseDir 延迟就绪或保存后事件回流同一内容，严禁清空撤销历史！
      const currentTop = historyRef.current.stack[historyRef.current.index];
      if (currentTop !== content) {
        historyRef.current = createRichHistory(content);
      }
      // v1.3.1：用 layout effect 保证浏览器首帧绘制前正文已经写进 DOM，
      // 否则 Android WebView 会先合成一个空白/旧帧，表现为切换笔记时闪现上一篇。
      el.innerHTML = toDisplayHtml(content, imageBaseDir, convertFileSrc);
      lastEmitted.current = { stored: content, base: imageBaseDir };
      hydrateAudios(el);
      ensureTrailingEditableLine(el);
      mediaCountRef.current = el.querySelectorAll("img, audio").length;

      // v1.3.4：正文（文字）写入后首帧就通知撤挡板，不再让整屏为一张大图陪等。
      // 图片改为「骨架占位 → 位图就绪淡入」的独立异步任务，不阻塞 onContentReady。
      // style 属性在 html.ts 白名单外，toStoredHtml() 会剥掉，绝不污染同步正文。
      const images = Array.from(el.querySelectorAll("img"));
      let cancelled = false;
      for (const img of images) {
        img.decoding = "async";
        img.loading = "lazy";
        const pct = parseImageWidthPercent(img.getAttribute("width"));
        if (pct !== null) {
          img.style.width = `${pct}%`;
          img.style.maxHeight = "none";
          img.style.height = "auto";
        }
        if (img.complete && img.naturalWidth > 0) continue; // 已缓存，直接可见
        img.style.opacity = "0";
        img.style.minHeight = "96px";
        img.style.background = "rgba(90,125,90,0.06)";
        img.style.transition = "opacity 120ms ease-out";
        void waitForImageReady(img).then(() => {
          if (!cancelled && img.isConnected) {
            img.style.opacity = "1";
            img.style.minHeight = "";
            img.style.background = "";
          }
        });
      }
      requestAnimationFrame(() => {
        if (!cancelled) contentReadyRef.current?.();
      });
      return () => {
        cancelled = true;
      };
    }, [content, imageBaseDir, clearSelectedMedia, hydrateAudios]);

    useImperativeHandle(
      ref,
      () => ({
        insertHtml(fragment: string) {
          const el = divRef.current;
          if (!el || disabled) return;
          clearSelectedMedia();
          el.focus();
          const display = toDisplayHtml(fragment, imageBaseDir, convertFileSrc);
          let inserted = false;
          try {
            inserted = document.execCommand("insertHTML", false, display);
          } catch {
            inserted = false;
          }
          if (!inserted) {
            // Android WebView 的 execCommand 可能不可用，回退到末尾追加。
            el.innerHTML = (el.innerHTML || "") + display;
          }
          hydrateAudios(el);
          mediaCountRef.current = el.querySelectorAll("img, audio").length;
          const trailingLine = ensureTrailingEditableLine(el);
          if (trailingLine) {
            placeCaretInside(trailingLine, true);
          }
          readBack({ coalesce: false, recordHistory: true });
        },
        focus() {
          divRef.current?.focus();
        },
        focusEnd() {
          const el = divRef.current;
          if (!el || disabled) return;
          el.focus();
          const trailingLine = ensureTrailingEditableLine(el);
          if (trailingLine) {
            placeCaretInside(trailingLine, true);
          } else {
            placeCaretInside(el, true);
          }
          el.scrollTop = el.scrollHeight;
        },
        undo() {
          return performUndo();
        },
        redo() {
          return performRedo();
        },
        flush() {
          flushPendingReadBack();
        },
      }),
      [
        imageBaseDir,
        disabled,
        clearSelectedMedia,
        hydrateAudios,
        readBack,
        performUndo,
        performRedo,
        flushPendingReadBack,
      ],
    );

    return (
      <>
        <div
          ref={divRef}
          className="floral-rich-editor"
          contentEditable={!disabled}
          suppressContentEditableWarning
          spellCheck={false}
          data-placeholder={placeholder}
          style={{ fontSize: `${fontSize}px` }}
          onInput={() => {
            if (selectedMediaRef.current && !selectedMediaRef.current.isConnected) {
              clearSelectedMedia();
            }
            const nextMediaCount = divRef.current?.querySelectorAll("img, audio").length ?? 0;
            const mediaChanged = nextMediaCount !== mediaCountRef.current;
            mediaCountRef.current = nextMediaCount;
            if (mediaChanged) {
              // 一旦图片或录音数量变化（如浏览器原生 Backspace/剪切删图），禁止与先前打字合并，
              // 强制立即独占一步撤销记录，确保按撤销键可 100% 恢复被删图片。
              readBack({ coalesce: false, recordHistory: true });
            } else {
              scheduleTypingReadBack();
            }
            detectPlainSlash();
          }}
          onBlur={() => {
            setSelectionBarRect(null);
            setSlashMenu(null);
            flushPendingReadBack();
          }}
          onKeyDown={(event) => {
            if (disabled) return;
            if (slashMenu && slashItems.length > 0) {
              if (event.key === "ArrowDown") {
                event.preventDefault();
                setSlashIndex((i) => (i + 1) % slashItems.length);
                return;
              }
              if (event.key === "ArrowUp") {
                event.preventDefault();
                setSlashIndex((i) => (i - 1 + slashItems.length) % slashItems.length);
                return;
              }
              if (event.key === "Enter" || event.key === "Tab") {
                event.preventDefault();
                const chosen = slashItems[slashIndex] ?? slashItems[0];
                if (chosen) {
                  const target = slashMenu;
                  setSlashMenu(null);
                  try {
                    const delRange = document.createRange();
                    delRange.setStart(target.node, target.start);
                    delRange.setEnd(target.node, Math.min(target.end, target.node.data.length));
                    const sel = window.getSelection();
                    sel?.removeAllRanges();
                    sel?.addRange(delRange);
                    delRange.deleteContents();
                  } catch {
                    // 忽略节点已失效
                  }
                  const runPlainAction = (id: PlainSlashAction) => {
                    if (id === "image") {
                      onPickImages?.();
                      return;
                    }
                    if (id === "pasteImage") {
                      onPasteClipboardImage?.();
                      return;
                    }
                    if (id === "audio") {
                      onToggleRecording?.();
                      return;
                    }
                    try {
                      if (id === "h2") document.execCommand("formatBlock", false, "h2");
                      else if (id === "quote")
                        document.execCommand("formatBlock", false, "blockquote");
                      else if (id === "ul") document.execCommand("insertUnorderedList", false, "");
                      else if (id === "hr") document.execCommand("insertHorizontalRule", false, "");
                    } catch {
                      // 忽略不支持命令
                    }
                    readBack({ coalesce: false, recordHistory: true });
                  };
                  runPlainAction(chosen.id);
                }
                return;
              }
              if (event.key === "Escape") {
                event.preventDefault();
                setSlashMenu(null);
                return;
              }
            }
            const mod = event.ctrlKey || event.metaKey;
            if (mod && !event.altKey) {
              const lower = event.key.toLowerCase();
              if (lower === "z" && !event.shiftKey) {
                event.preventDefault();
                performUndo();
                return;
              }
              if (lower === "y" || (lower === "z" && event.shiftKey)) {
                event.preventDefault();
                performRedo();
                return;
              }
            }
            if (event.key === "Escape" && selectedMediaRef.current) {
              event.preventDefault();
              clearSelectedMedia();
              return;
            }
            if (
              (event.key === "Enter" || event.key === "ArrowDown") &&
              selectedMediaRef.current &&
              selectedMediaRef.current.isConnected
            ) {
              event.preventDefault();
              const media = selectedMediaRef.current;
              clearSelectedMedia();
              const el = divRef.current;
              if (el) {
                const line = document.createElement("div");
                line.appendChild(document.createElement("br"));
                const anchor =
                  media.parentElement && media.parentElement !== el ? media.parentElement : media;
                anchor.insertAdjacentElement("afterend", line);
                el.focus();
                placeCaretInside(line, true);
                readBack({ coalesce: false, recordHistory: true });
              }
              return;
            }
            if (event.key === "Backspace" || event.key === "Delete") {
              if (selectedMediaRef.current && selectedMediaRef.current.isConnected) {
                event.preventDefault();
                removeMediaElement(selectedMediaRef.current);
                return;
              }
              const root = divRef.current;
              const sel = window.getSelection();
              if (root && sel && sel.rangeCount > 0) {
                const range = sel.getRangeAt(0);
                const adjacentMedia = findAdjacentMediaForDeletion(
                  root,
                  range,
                  event.key === "Backspace" ? "backward" : "forward",
                );
                if (adjacentMedia) {
                  event.preventDefault();
                  removeMediaElement(adjacentMedia);
                  return;
                }
              }
            }
          }}
          onMouseOver={(event) => {
            if (disabled) return;
            const target = event.target as HTMLElement | null;
            if (target?.tagName?.toLowerCase() === "audio") {
              selectMediaElement(target as HTMLAudioElement);
            }
          }}
          onClick={(event) => {
            const target = event.target as HTMLElement | null;
            const tag = target?.tagName?.toLowerCase();
            if (tag === "img") {
              event.stopPropagation();
              selectMediaElement(target as HTMLImageElement);
              return;
            }
            if (tag === "audio") {
              selectMediaElement(target as HTMLAudioElement);
              return;
            }
            if (selectedMediaRef.current) {
              clearSelectedMedia();
            }
            // 点击最末尾图片/录音下方的留白区域时，自动把光标落到可编辑新行
            const el = divRef.current;
            if (el && !disabled && target === el) {
              const trailing = ensureTrailingEditableLine(el);
              const lastVisible = trailing?.previousElementSibling ?? el.lastElementChild;
              if (trailing && lastVisible) {
                const rect = lastVisible.getBoundingClientRect();
                if (event.clientY >= rect.bottom - 4) {
                  el.focus();
                  placeCaretInside(trailing, true);
                }
              }
            }
          }}
          onDoubleClick={(event) => {
            const target = event.target as HTMLElement | null;
            if (target?.tagName?.toLowerCase() !== "img" || !onImageClick) return;
            const stored =
              target.getAttribute("data-floral-src") ?? target.getAttribute("src") ?? "";
            clearSelectedMedia();
            if (stored) onImageClick(stored);
          }}
          onPaste={(event) => {
            if (disabled) return;
            const imageFiles = extractClipboardImageFiles(event.clipboardData);
            if (imageFiles.length > 0 && onPasteFiles) {
              event.preventDefault();
              onPasteFiles(imageFiles);
              return;
            }
            const html = event.clipboardData.getData("text/html");
            const plain = event.clipboardData.getData("text/plain");
            // Android 键盘「系统粘贴图片」不会填入 JS clipboardData，回退读取原生剪贴板图片
            if (!html && !plain && onPasteFiles) {
              const nativeImg = readNativeClipboardImage();
              if (nativeImg) {
                event.preventDefault();
                onPasteFiles([nativeImg]);
                return;
              }
            }
            if (!html) return;
            event.preventDefault();
            try {
              document.execCommand("insertText", false, plain);
            } catch {
              const el = divRef.current;
              if (el) el.textContent = (el.textContent ?? "") + plain;
            }
            readBack();
          }}
          onDragOver={(event) => {
            if (disabled || !onPasteFiles) return;
            const hasImage = Array.from(event.dataTransfer.items).some(
              (item) =>
                item.kind === "file" && (item.type.startsWith("image/") || item.type === ""),
            );
            if (hasImage) {
              event.preventDefault();
              event.dataTransfer.dropEffect = "copy";
            }
          }}
          onDrop={(event) => {
            event.preventDefault();
            if (disabled || !onPasteFiles) return;
            const imageFiles = extractClipboardImageFiles(event.dataTransfer);
            if (imageFiles.length > 0) {
              onPasteFiles(imageFiles);
            }
          }}
        />
        <SelectionFormatBar
          rect={selectedImageState || selectedAudioOverlay || slashMenu ? null : selectionBarRect}
          actions={PLAIN_SELECTION_ACTIONS}
          onAction={(actionId) => {
            divRef.current?.focus();
            try {
              if (actionId === "h2") document.execCommand("formatBlock", false, "h2");
              else if (actionId === "quote")
                document.execCommand("formatBlock", false, "blockquote");
              else if (actionId === "clear") document.execCommand("removeFormat", false, "");
              else document.execCommand(actionId, false, "");
            } catch {
              // 忽略个别 WebView 不支持的命令
            }
            readBack({ coalesce: false, recordHistory: true });
            updateSelectionBar();
          }}
        />
        <SlashCommandPopup<PlainSlashAction>
          anchor={slashMenu ? slashMenu.anchor : null}
          items={slashItems}
          usageCounts={plainSlashUsage}
          activeIndex={slashIndex}
          onActiveIndexChange={setSlashIndex}
          onClose={() => setSlashMenu(null)}
          onSelect={(item: SlashCommandItem<PlainSlashAction>) => {
            setPlainSlashUsage((prev) => recordSlashUsage("plain", item.id, prev));
            const target = slashMenu;
            setSlashMenu(null);
            divRef.current?.focus();
            if (target) {
              try {
                const delRange = document.createRange();
                delRange.setStart(target.node, target.start);
                delRange.setEnd(target.node, Math.min(target.end, target.node.data.length));
                const sel = window.getSelection();
                sel?.removeAllRanges();
                sel?.addRange(delRange);
                delRange.deleteContents();
              } catch {
                // 忽略节点已失效
              }
            }
            if (item.id === "image") {
              onPickImages?.();
              return;
            }
            if (item.id === "pasteImage") {
              onPasteClipboardImage?.();
              return;
            }
            if (item.id === "audio") {
              onToggleRecording?.();
              return;
            }
            try {
              if (item.id === "h2") document.execCommand("formatBlock", false, "h2");
              else if (item.id === "quote")
                document.execCommand("formatBlock", false, "blockquote");
              else if (item.id === "ul") document.execCommand("insertUnorderedList", false, "");
              else if (item.id === "hr") document.execCommand("insertHorizontalRule", false, "");
            } catch {
              // 忽略不支持命令
            }
            readBack({ coalesce: false, recordHistory: true });
          }}
        />
        <InlineImageResizeOverlay
          imageEl={selectedImageState?.el ?? null}
          containerEl={divRef.current}
          canResize={!disabled}
          widthPercent={selectedImageState?.widthPercent ?? null}
          onCommitWidth={handleCommitPlainImageWidth}
          onCopy={
            selectedImageState
              ? async () => {
                  try {
                    await copyImageToClipboard({
                      rawSrc: selectedImageState.src,
                      resolvedSrc: selectedImageState.el.currentSrc || selectedImageState.el.src,
                      imgEl: selectedImageState.el,
                    });
                    showToast(i18n.t("imageEditor.copied", { defaultValue: "已复制图片" }), "info");
                  } catch (err) {
                    showToast(
                      `${i18n.t("imageEditor.copyFailed", { defaultValue: "复制图片失败" })}：${getErrorMessage(err)}`,
                      "error",
                    );
                  }
                }
              : undefined
          }
          onPreview={
            selectedImageState && onImagePreview
              ? () => {
                  const src = selectedImageState.src;
                  clearSelectedMedia();
                  if (src) onImagePreview(src);
                }
              : undefined
          }
          onEdit={
            selectedImageState && onImageClick
              ? () => {
                  const src = selectedImageState.src;
                  clearSelectedMedia();
                  if (src) onImageClick(src);
                }
              : undefined
          }
          onDelete={
            !disabled && selectedImageState
              ? () => {
                  if (selectedMediaRef.current) {
                    removeMediaElement(selectedMediaRef.current);
                  }
                }
              : undefined
          }
          onClose={clearSelectedMedia}
        />
        {selectedAudioOverlay && !disabled
          ? createPortal(
              <div
                className="floral-rich-img-toolbar"
                style={{
                  top: `${selectedAudioOverlay.top}px`,
                  left: `${selectedAudioOverlay.left}px`,
                }}
                onMouseDown={(e) => e.preventDefault()}
              >
                <button
                  type="button"
                  className="danger"
                  onClick={() => {
                    if (selectedMediaRef.current) {
                      removeMediaElement(selectedMediaRef.current);
                    }
                  }}
                  title="删除此录音（Backspace / Delete）"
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
                    <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
                    <path d="M10 11v6M14 11v6" />
                  </svg>
                  <span>删除录音</span>
                </button>
              </div>,
              document.body,
            )
          : null}
      </>
    );
  }),
);
