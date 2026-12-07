import { invoke } from "@tauri-apps/api/core";

/** Uint8Array → base64（分块，避免大图把参数数组撑爆调用栈）。 */
function toBase64(data: Uint8Array): string {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < data.length; i += chunk) {
    binary += String.fromCharCode(...data.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export async function saveImage(
  noteId: string,
  data: Uint8Array,
  extension: string,
): Promise<string> {
  // 桌面端优先走 raw payload（元数据走 headers），避免二进制经 JSON
  // 数字数组序列化造成的巨大瞬时内存开销。
  try {
    return await invoke<string>("images_save", data, {
      headers: { "x-note-id": noteId, "x-image-ext": extension },
    });
  } catch (rawError) {
    // Android WebView 的 IPC 不支持 raw binary body：改用普通参数命令。
    // 这样移动端「插入图片」才能真正把字节写到本地数据目录。
    try {
      return await invoke<string>("images_save_base64", {
        noteId,
        extension,
        dataB64: toBase64(data),
      });
    } catch (fallbackError) {
      throw new Error(`图片保存失败（raw: ${String(rawError)}；base64: ${String(fallbackError)}）`);
    }
  }
}

export function saveImageFromPath(noteId: string, filePath: string): Promise<string> {
  return invoke("images_save_from_path", { noteId, filePath });
}

export function getImagesBaseDir(): Promise<string> {
  return invoke("images_get_base_dir");
}

export function cleanUnusedImages(noteId: string, content: string): Promise<string[]> {
  return invoke("images_clean_unused", { noteId, content });
}

export interface CleanAllUnusedImagesResult {
  scannedNotes: number;
  removedCount: number;
  removedOrphanDirs: number;
}

export function cleanAllUnusedImages(): Promise<CleanAllUnusedImagesResult> {
  return invoke("images_clean_all_unused");
}
