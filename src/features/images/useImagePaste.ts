import { useCallback, useRef } from "react";
import type { TFunction } from "i18next";
import { saveImage } from "./api";
import { readNativeClipboardImage } from "../platform/floatingBubble";

const MAX_IMAGE_SIZE = 20 * 1024 * 1024; // 20 MB

const MIME_TO_EXT: Record<string, string> = {
  "image/png": "png",
  "image/jpeg": "jpg",
  "image/jpg": "jpg",
  "image/gif": "gif",
  "image/webp": "webp",
  "image/bmp": "bmp",
  "image/svg+xml": "svg",
};

const EXT_TO_MIME: Record<string, string> = {
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  gif: "image/gif",
  webp: "image/webp",
  bmp: "image/bmp",
  svg: "image/svg+xml",
};

function inferImageExtension(file: File): string | null {
  if (file.type && file.type.toLowerCase() in MIME_TO_EXT) {
    return MIME_TO_EXT[file.type.toLowerCase()];
  }
  if (file.type && file.type.toLowerCase().startsWith("image/")) {
    const sub = file.type.toLowerCase().split("/")[1]?.split("+")[0];
    if (sub === "jpeg") return "jpg";
    if (sub) return sub;
  }
  const extMatch = file.name.toLowerCase().match(/\.([a-z0-9]+)$/);
  if (extMatch && extMatch[1] in EXT_TO_MIME) {
    return extMatch[1] === "jpeg" ? "jpg" : extMatch[1];
  }
  return null;
}

function dataUrlToImageFile(dataUrl: string, idx: number): File | null {
  const match = dataUrl.match(/^data:(image\/[a-z0-9.+-]+);base64,([A-Za-z0-9+/=\s]+)$/i);
  if (!match) return null;
  const mime = match[1].toLowerCase();
  const ext = MIME_TO_EXT[mime];
  if (!ext) return null;
  try {
    const bin = atob(match[2].replace(/\s+/g, ""));
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i += 1) {
      bytes[i] = bin.charCodeAt(i);
    }
    return new File([bytes], `pasted-${Date.now()}-${idx}.${ext}`, { type: mime });
  } catch {
    return null;
  }
}

/**
 * 统一从剪贴板 / 拖拽 DataTransfer 中提取图片文件：
 * 1. 优先读取 `items`（兼容标准桌面与浏览器）；
 * 2. 仅当 `items` 未产出图片时，回退读取 `files`（避免 Chromium / WebView2 同时在
 *    `items` 与 `files` 里给出不同 `lastModified` 的同一份剪贴板截图，导致一次粘贴出两张图）；
 * 3. 若仍无图片，回退解析 `text/html` 中的 `<img src="data:image/...">`。
 */
export function extractClipboardImageFiles(dataTransfer: DataTransfer | null): File[] {
  if (!dataTransfer) return [];
  const files: File[] = [];
  const seen = new Set<string>();

  const pushUnique = (file: File | null) => {
    if (!file) return;
    const ext = inferImageExtension(file);
    if (!ext) return;
    // 不纳入 lastModified：Chromium 对剪贴板动态生成的 File 每次访问都会刷新时间戳
    const key = `${file.name}:${file.size}:${file.type.toLowerCase()}`;
    if (seen.has(key)) return;
    seen.add(key);
    files.push(file);
  };

  if (dataTransfer.items) {
    for (let i = 0; i < dataTransfer.items.length; i += 1) {
      const item = dataTransfer.items[i];
      if (item.kind === "file") {
        pushUnique(item.getAsFile());
      }
    }
  }
  if (files.length === 0 && dataTransfer.files) {
    for (let i = 0; i < dataTransfer.files.length; i += 1) {
      pushUnique(dataTransfer.files[i] ?? null);
    }
  }
  if (files.length === 0) {
    const html = dataTransfer.getData("text/html");
    if (html && /data:image\//i.test(html)) {
      const regex = /<img\b[^>]*\bsrc=["'](data:image\/[^"']+)["']/gi;
      let match: RegExpExecArray | null;
      let idx = 0;
      while ((match = regex.exec(html)) !== null) {
        const file = dataUrlToImageFile(match[1], idx++);
        if (file) files.push(file);
      }
    }
  }
  return files;
}

interface UseImagePasteOptions {
  noteId: string | null;
  textareaRef: React.RefObject<HTMLTextAreaElement | null>;
  setContent: (content: string) => void;
  markDirty: () => void;
  onEnsureNoteSaved: () => Promise<string | null>;
  disabled?: boolean;
  onError?: (message: string) => void;
  t?: TFunction;
  /** 自定义插入（v1.2.8 普通笔记富文本）：提供时不再往 textarea 写 Markdown 源码。 */
  insert?: (relativePaths: string[]) => void;
}

async function processImageFile(file: File, noteId: string, t?: TFunction): Promise<string | null> {
  if (file.size > MAX_IMAGE_SIZE) {
    throw new Error(
      t?.("errors.imageTooLarge", { defaultValue: "图片文件过大（上限 20 MB）" }) ??
        "图片文件过大（上限 20 MB）",
    );
  }

  const ext = inferImageExtension(file);
  if (!ext) return null;

  const buffer = await file.arrayBuffer();
  return saveImage(noteId, new Uint8Array(buffer), ext);
}

const BARE_TASK_PREFIX_RE = /^\s*(?:>\s*)*(?:[-*+]|\d+[.)])\s+\[[ xX]\]\s*$/;

export function insertTextAtCursor(
  textarea: HTMLTextAreaElement,
  setContent: (value: string) => void,
  text: string,
) {
  const start = textarea.selectionStart ?? textarea.value.length;
  const end = textarea.selectionEnd ?? start;
  const before = textarea.value.slice(0, start);
  const after = textarea.value.slice(end);
  const lineBefore = before.slice(before.lastIndexOf("\n") + 1);
  const leading = BARE_TASK_PREFIX_RE.test(lineBefore)
    ? /[ \t]$/.test(lineBefore)
      ? ""
      : " "
    : before.length > 0 && !before.endsWith("\n")
      ? "\n"
      : "";
  const insertion = leading + text + "\n";

  textarea.focus();
  let inserted = false;
  try {
    inserted = document.execCommand("insertText", false, insertion);
  } catch {
    inserted = false;
  }
  if (inserted && textarea.value === before + insertion + after) {
    setContent(textarea.value);
    return;
  }
  // 部分 Android WebView 的 execCommand 不可用或返回值不可靠：
  // 直接拼值并同步 React 状态，保证插图后正文一定落到编辑器里。
  const next = before + insertion + after;
  textarea.value = next;
  const caret = before.length + insertion.length;
  textarea.setSelectionRange(caret, caret);
  setContent(next);
}

export function useImagePaste({
  noteId,
  textareaRef,
  setContent,
  markDirty,
  onEnsureNoteSaved,
  disabled,
  onError,
  t,
  insert,
}: UseImagePasteOptions) {
  const processingRef = useRef(false);

  const processFiles = useCallback(
    async (files: File[]) => {
      if (processingRef.current || files.length === 0) return;
      processingRef.current = true;

      try {
        let resolvedId = noteId;
        if (!resolvedId) {
          resolvedId = await onEnsureNoteSaved();
          if (!resolvedId) return;
        }

        const textarea = textareaRef.current;
        // 普通笔记没有 textarea，靠 insert 回调把 <img> 插进 contenteditable。
        if (!textarea && !insert) return;

        const savedPaths: string[] = [];
        for (const file of files) {
          const relativePath = await processImageFile(file, resolvedId, t);
          if (relativePath) savedPaths.push(relativePath);
        }

        if (savedPaths.length > 0) {
          if (insert) {
            insert(savedPaths);
          } else if (textarea) {
            insertTextAtCursor(
              textarea,
              setContent,
              savedPaths.map((path) => `![](${path})`).join("\n"),
            );
          }
          markDirty();
        }
      } catch (error) {
        const fallback =
          t?.("errors.imagePasteFailed", { defaultValue: "图片粘贴失败" }) ?? "图片粘贴失败";
        const message =
          error instanceof Error
            ? error.message
            : typeof error === "string"
              ? error
              : `${fallback}：${String(error ?? "")}`;
        onError?.(message);
      } finally {
        processingRef.current = false;
      }
    },
    [noteId, textareaRef, setContent, markDirty, onEnsureNoteSaved, onError, t, insert],
  );

  const handlePaste = useCallback(
    (event: React.ClipboardEvent<HTMLTextAreaElement>) => {
      if (disabled) return;
      const files = extractClipboardImageFiles(event.clipboardData);
      if (files.length > 0) {
        event.preventDefault();
        void processFiles(files);
        return;
      }
      // Android 键盘「系统粘贴图片」在 WebView 中常不填 JS clipboardData，回退到原生剪贴板读图
      const plain = event.clipboardData.getData("text/plain");
      if (!plain) {
        const nativeFile = readNativeClipboardImage();
        if (nativeFile) {
          event.preventDefault();
          void processFiles([nativeFile]);
        }
      }
    },
    [disabled, processFiles],
  );

  const handleDrop = useCallback(
    (event: React.DragEvent<HTMLTextAreaElement>) => {
      if (disabled) return;
      const files = extractClipboardImageFiles(event.dataTransfer);
      if (files.length === 0) return;
      event.preventDefault();
      void processFiles(files);
    },
    [disabled, processFiles],
  );

  const handleDragOver = useCallback(
    (event: React.DragEvent<HTMLTextAreaElement>) => {
      if (disabled) return;
      const hasImage = Array.from(event.dataTransfer.items).some(
        (item) => item.kind === "file" && (item.type.startsWith("image/") || item.type === ""),
      );
      if (hasImage) {
        event.preventDefault();
        event.dataTransfer.dropEffect = "copy";
      }
    },
    [disabled],
  );

  // processFiles 同时供剪贴板粘贴、拖放与工具栏「插入图片 / 粘贴图片」按钮复用。
  return { handlePaste, handleDrop, handleDragOver, processFiles };
}
