/** 图片编辑器与后端的桥接：全部走 M2 已注册的附件命令，走同一条同步通道。 */
import { convertFileSrc, invoke } from "@tauri-apps/api/core";

/** 保存编辑结果（独立文件，content-hash 命名去重）。返回相对引用如 /attachments/xxx.webp */
export function saveAttachment(data: Uint8Array, extension: string): Promise<string> {
  return invoke<string>("attachments_save", data, {
    headers: {
      "x-attachment-ext": encodeURIComponent(extension),
    },
  });
}

/** 读取附件字节（raw binary IPC）。reference 为正文中的相对引用。 */
export async function getAttachment(reference: string): Promise<Uint8Array> {
  const buf = await invoke<ArrayBuffer>("attachments_get", { reference });
  return new Uint8Array(buf);
}

/** 编辑前保存原图到 originals/，供"恢复原图"使用（raw binary IPC）。 */
export function saveOriginal(name: string, data: Uint8Array): Promise<string> {
  return invoke<string>("attachments_save_original", data, {
    headers: {
      "x-attachment-name": encodeURIComponent(name),
    },
  });
}

/** 恢复原图字节（raw binary IPC）。 */
export async function restoreOriginal(name: string): Promise<Uint8Array> {
  const buf = await invoke<ArrayBuffer>("attachments_restore_original", { name });
  return new Uint8Array(buf);
}

/** 覆盖保存矢量标注 sidecar JSON 至 attachments/annotations/（不同步）。 */
export function saveAnnotations(name: string, json: string): Promise<string> {
  return invoke<string>("attachments_save_annotations", { name, json });
}

/** 读取矢量标注 sidecar JSON（不存在时返回 null）。 */
export function loadAnnotations(name: string): Promise<string | null> {
  return invoke<string | null>("attachments_load_annotations", { name });
}

/** 删除矢量标注 sidecar JSON。 */
export function deleteAnnotations(name: string): Promise<boolean> {
  return invoke<boolean>("attachments_delete_annotations", { name });
}

/** 把指定笔记正文里的 base64 图片迁移为独立附件引用，返回迁移后的正文。 */
export function migrateImages(noteId: string): Promise<string> {
  return invoke<{ content: string }>("notes_migrate_images", { id: noteId }).then(
    (note) => note.content,
  );
}

/** 把附件引用解析为可在 <img>/Konva.Image 中加载的 src。 */
export function resolveAttachmentSrc(reference: string, imageBaseDir?: string): string {
  if (reference.startsWith("data:")) return reference; // 旧 base64 兼容
  if (/^https?:\/\//i.test(reference)) return reference;
  const name = reference.split("/").pop() ?? reference;
  if (imageBaseDir) {
    return convertFileSrc(`${imageBaseDir.replace(/[\\/]+$/, "")}/attachments/${name}`);
  }
  return reference;
}

/** Uint8Array → 同源 Blob Object URL（零 base64 编码开销，Konva/Canvas 同源不污染）。调用方需在适当时机 revokeObjectURL。 */
export function bytesToObjectUrl(bytes: Uint8Array, mime = "image/png"): string {
  const copy = bytes.slice();
  return URL.createObjectURL(new Blob([copy], { type: mime }));
}

/** Uint8Array → data URL（兼容旧调用）。 */
export function bytesToDataUrl(bytes: Uint8Array, mime = "image/png"): string {
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return `data:${mime};base64,${btoa(binary)}`;
}

/** 从 data URL / 文件路径提取扩展名。 */
export function extensionFromSource(src: string): string {
  if (src.startsWith("data:image/")) {
    const m = src.match(/^data:image\/(\w+)/i);
    if (m) return m[1].toLowerCase() === "jpeg" ? "jpg" : m[1].toLowerCase();
  }
  const m = src.match(/\.(\w{3,4})(?:$|\?)/);
  return m ? m[1].toLowerCase() : "png";
}
