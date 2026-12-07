import type { NoteMetadata } from "./types";

const SNAPSHOT_STORAGE_KEY = "suji-notes-snapshot-v1";
const MAX_SNAPSHOT_NOTES = 120;

export interface StartupNotesSnapshot {
  notes: NoteMetadata[];
  categories: string[];
  savedAt: number;
}

/**
 * v3.2.0：冷启动首帧元数据快照缓存（安全脱敏版）：
 * - 严禁写入 privacy === "vault"（暗匣私密笔记），确保落锁态与冷启第 0ms 零泄露；
 * - 对 privacy === "masked"（防窥遮罩笔记）剥离 preview 与 coverImage，仅保留安全标题；
 * - React 首帧即可同步画出完整瀑布流卡片墙，Rust listNotes() 返回后再无缝静默对账。
 */
export function sanitizeNotesForSnapshot(notes: NoteMetadata[]): NoteMetadata[] {
  const out: NoteMetadata[] = [];
  for (const note of notes) {
    if (!note || typeof note.id !== "string" || !note.id) continue;
    if (note.privacy === "vault") continue;
    if (note.privacy === "masked") {
      out.push({
        ...note,
        preview: "",
        coverImage: undefined,
        coverIsLeading: undefined,
      });
    } else {
      out.push({
        ...note,
        preview: typeof note.preview === "string" ? note.preview.slice(0, 200) : "",
      });
    }
    if (out.length >= MAX_SNAPSHOT_NOTES) break;
  }
  return out;
}

export function loadStartupSnapshot(): StartupNotesSnapshot | null {
  try {
    if (typeof localStorage === "undefined") return null;
    const raw = localStorage.getItem(SNAPSHOT_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<StartupNotesSnapshot> | null;
    if (!parsed || !Array.isArray(parsed.notes) || !Array.isArray(parsed.categories)) {
      return null;
    }
    const notes = sanitizeNotesForSnapshot(parsed.notes as NoteMetadata[]);
    const categories = parsed.categories.filter(
      (c): c is string => typeof c === "string" && c.trim().length > 0,
    );
    return {
      notes,
      categories,
      savedAt: typeof parsed.savedAt === "number" ? parsed.savedAt : 0,
    };
  } catch {
    return null;
  }
}

export function saveStartupSnapshot(notes: NoteMetadata[], categories: string[]): void {
  try {
    if (typeof localStorage === "undefined") return;
    const payload: StartupNotesSnapshot = {
      notes: sanitizeNotesForSnapshot(notes),
      categories: categories.filter((c) => typeof c === "string" && c.trim().length > 0),
      savedAt: Date.now(),
    };
    localStorage.setItem(SNAPSHOT_STORAGE_KEY, JSON.stringify(payload));
  } catch {
    // 忽略配额或无痕环境异常
  }
}
