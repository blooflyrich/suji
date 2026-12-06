import { invoke } from "@tauri-apps/api/core";
import { getAttachment } from "../imageEditor/api";

export interface CopyImageSource {
  /** 笔记内原始相对引用（如 `images/...`、`/attachments/...`、`data:image/...` 或远端 URL） */
  rawSrc?: string | null;
  /** 已解析为 WebView 可访问的 URL（如 `asset://...`、`http://asset.localhost/...`、`data:...`、`https://...`） */
  resolvedSrc?: string | null;
  /** 页面中已渲染的 `<img>` 节点（兜底来源） */
  imgEl?: HTMLImageElement | null;
}

const LOCAL_ATTACHMENT_RE = /^\/?(?:images|attachments)\//i;

export function isLocalAttachmentRef(src: string): boolean {
  return LOCAL_ATTACHMENT_RE.test(src.trim());
}

function guessMimeFromRef(src: string): string {
  const lower = src.toLowerCase();
  if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
  if (lower.endsWith(".webp")) return "image/webp";
  if (lower.endsWith(".gif")) return "image/gif";
  if (lower.endsWith(".bmp")) return "image/bmp";
  if (lower.endsWith(".svg")) return "image/svg+xml";
  return "image/png";
}

async function fetchImageBlob(url: string): Promise<Blob> {
  const response = await fetch(url);
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`);
  }
  const blob = await response.blob();
  if (blob.size === 0) {
    throw new Error("empty image blob");
  }
  return blob;
}

async function loadImageBlob(source: CopyImageSource): Promise<Blob | null> {
  const raw = source.rawSrc?.trim() ?? "";
  const resolved =
    source.resolvedSrc?.trim() || source.imgEl?.currentSrc || source.imgEl?.src || "";

  if (raw.startsWith("data:image/")) {
    return fetchImageBlob(raw);
  }
  if (resolved) {
    try {
      return await fetchImageBlob(resolved);
    } catch {
      // 跨域远端图或协议限制时，本地图回退后端 attachments_get，远端图回退 DOM <img>
    }
  }
  if (raw && isLocalAttachmentRef(raw)) {
    const bytes = await getAttachment(raw);
    return new Blob([bytes.slice()], { type: guessMimeFromRef(raw) });
  }
  return null;
}

function loadHtmlImageFromBlob(blob: Blob): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const objectUrl = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = () => {
      URL.revokeObjectURL(objectUrl);
      resolve(img);
    };
    img.onerror = () => {
      URL.revokeObjectURL(objectUrl);
      reject(new Error("failed to decode image blob"));
    };
    img.src = objectUrl;
  });
}

async function renderToCanvas(source: CopyImageSource): Promise<HTMLCanvasElement> {
  const blob = await loadImageBlob(source);
  const canvas = document.createElement("canvas");
  const ctx = canvas.getContext("2d");
  if (!ctx) {
    throw new Error("canvas 2d context unavailable");
  }

  if (blob) {
    const isSvg = blob.type === "image/svg+xml";
    if (!isSvg && typeof createImageBitmap === "function") {
      try {
        const bitmap = await createImageBitmap(blob);
        try {
          canvas.width = bitmap.width;
          canvas.height = bitmap.height;
          ctx.drawImage(bitmap, 0, 0);
          return canvas;
        } finally {
          bitmap.close();
        }
      } catch {
        // 回退 HTMLImageElement 解码
      }
    }
    const decoded = await loadHtmlImageFromBlob(blob);
    const width = decoded.naturalWidth || decoded.width;
    const height = decoded.naturalHeight || decoded.height;
    if (width <= 0 || height <= 0) {
      throw new Error("decoded image has invalid dimensions");
    }
    canvas.width = width;
    canvas.height = height;
    ctx.drawImage(decoded, 0, 0, width, height);
    return canvas;
  }

  const imgEl = source.imgEl;
  if (imgEl && imgEl.complete && imgEl.naturalWidth > 0 && imgEl.naturalHeight > 0) {
    canvas.width = imgEl.naturalWidth;
    canvas.height = imgEl.naturalHeight;
    ctx.drawImage(imgEl, 0, 0);
    return canvas;
  }

  throw new Error("无法读取图片像素数据");
}

function canvasToPngBlob(canvas: HTMLCanvasElement): Promise<Blob> {
  return new Promise((resolve, reject) => {
    canvas.toBlob((blob) => {
      if (blob) resolve(blob);
      else reject(new Error("failed to encode png blob"));
    }, "image/png");
  });
}

export function extractCopyableImageSource(imgEl: HTMLImageElement): CopyImageSource {
  const rawSrc =
    imgEl.getAttribute("data-floral-raw-src") ||
    imgEl.getAttribute("data-floral-src") ||
    imgEl.getAttribute("data-floral-image") ||
    imgEl.getAttribute("src") ||
    "";
  return {
    rawSrc,
    resolvedSrc: imgEl.currentSrc || imgEl.src || "",
    imgEl,
  };
}

/**
 * 将笔记图片写入系统剪贴板（PC 桌面端）：
 * 1. 通过 Canvas 解码为标准 RGBA 并走 Tauri `images_copy_rgba` raw binary IPC 写入原生系统剪贴板
 *    （免受 WebView2 异步读图后临时用户手势失效、CORS 污染与 JSON 字节数组膨胀影响）；
 * 2. 非 Tauri 环境自动回退 `navigator.clipboard.write` PNG 写入。
 */
export async function copyImageToClipboard(source: CopyImageSource): Promise<void> {
  const canvas = await renderToCanvas(source);
  const ctx = canvas.getContext("2d");
  if (!ctx || canvas.width <= 0 || canvas.height <= 0) {
    throw new Error("无效的图片尺寸");
  }

  const imageData = ctx.getImageData(0, 0, canvas.width, canvas.height);
  const rgba = new Uint8Array(
    imageData.data.buffer,
    imageData.data.byteOffset,
    imageData.data.byteLength,
  );

  try {
    await invoke<void>("images_copy_rgba", rgba, {
      headers: {
        "x-image-width": String(canvas.width),
        "x-image-height": String(canvas.height),
      },
    });
    return;
  } catch (nativeErr) {
    if (typeof ClipboardItem !== "undefined" && navigator.clipboard?.write) {
      const pngBlob = await canvasToPngBlob(canvas);
      await navigator.clipboard.write([new ClipboardItem({ "image/png": pngBlob })]);
      return;
    }
    throw nativeErr;
  }
}
