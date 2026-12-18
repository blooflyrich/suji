import { t, type TFunction } from "i18next";
import { invoke } from "@tauri-apps/api/core";
import type {
  Note,
  NoteMetadata,
  NotePrivacy,
  NoteSearchHit,
  NoteSearchHitV2,
  OcrBackfillStatus,
  OcrSidecarV1,
  SaveNoteRequest,
  SearchNotesV2Request,
  TagMutationResult,
} from "./types";

interface SerializedAppError {
  code?: unknown;
  message?: unknown;
  details?: unknown;
}

type ErrorDetails = Record<string, string>;

const LOCALIZED_ERROR_CODES = new Set([
  "categoryAlreadyExists",
  "categoryNameEmpty",
  "categoryNameInvalidChars",
  "categoryNotFound",
  "corruptSnapshot",
  "desktopConfig",
  "duplicateShortcut",
  "invalidMcpCategory",
  "invalidMcpPort",
  "mcpBindFailed",
  "mcpNotInitialized",
  "missingMcpToken",
  "noPool",
  "noteNotFound",
  "ocrLanguagePackMissing",
  "ocrModelMissing",
  "snapshotNotFound",
  "unsupportedFile",
  "unsupportedPlatform",
  "unsupportedShortcut",
]);

export function listNotes(): Promise<NoteMetadata[]> {
  return invoke("notes_list");
}

export function getNote(id: string): Promise<Note> {
  return invoke("notes_get", { id });
}

export function createNote(request: SaveNoteRequest): Promise<Note> {
  return invoke("notes_create", { request });
}

export function updateNote(id: string, request: SaveNoteRequest): Promise<Note> {
  return invoke("notes_update", { id, request });
}

export function deleteNote(id: string): Promise<void> {
  return invoke("notes_delete", { id });
}

/** v1.3.0 回收站：删除默认软删，这里是回收站列表 / 恢复 / 彻底删除。 */
export function listTrashNotes(): Promise<NoteMetadata[]> {
  return invoke("notes_trash_list");
}

export function restoreNote(id: string): Promise<void> {
  return invoke("notes_restore", { id });
}

export function purgeNote(id: string): Promise<void> {
  return invoke("notes_purge", { id });
}

export function purgeNotesBatch(ids: string[]): Promise<number> {
  return invoke("notes_purge_batch", { ids });
}

export function emptyTrash(): Promise<number> {
  return invoke("notes_trash_empty");
}

export function restoreNotesBatch(ids: string[]): Promise<number> {
  return invoke("notes_restore_batch", { ids });
}

export function searchNotes(query: string): Promise<NoteSearchHit[]> {
  return invoke("notes_search", { query });
}

export function searchNotesV2(request: SearchNotesV2Request): Promise<NoteSearchHitV2[]> {
  return invoke("notes_search_v2", { request });
}

export function ocrGetForImage(mediaRef: string): Promise<OcrSidecarV1 | null> {
  return invoke("ocr_get_for_image", { mediaRef });
}

export function ocrRunForImage(mediaRef: string, force = false): Promise<OcrSidecarV1> {
  return invoke("ocr_run_for_image", { mediaRef, force });
}

export function ocrRunForNote(noteId: string, force = false): Promise<OcrSidecarV1[]> {
  return invoke("ocr_run_for_note", { noteId, force });
}

export function ocrBackfillStatus(): Promise<OcrBackfillStatus> {
  return invoke("ocr_backfill_status");
}

export function ocrReprocessLegacy(): Promise<OcrBackfillStatus> {
  return invoke("ocr_reprocess_legacy");
}

export function moveNoteCategory(id: string, category: string): Promise<NoteMetadata> {
  return invoke("notes_move_category", { id, category });
}

export function togglePinNote(id: string): Promise<NoteMetadata> {
  return invoke("notes_toggle_pin", { id });
}

export function setNoteTags(id: string, tags: string[]): Promise<NoteMetadata> {
  return invoke("notes_set_tags", { id, tags });
}

export function getPinnedTags(vaultOnly: boolean): Promise<string[]> {
  return invoke("tags_get_pinned", { vaultOnly });
}

export function setPinnedTags(tags: string[], vaultOnly: boolean): Promise<string[]> {
  return invoke("tags_set_pinned", { tags, vaultOnly });
}

export function renameGlobalTag(
  oldTag: string,
  newTag: string,
  includeChildren: boolean,
  vaultOnly: boolean,
): Promise<TagMutationResult> {
  return invoke("tags_rename", { oldTag, newTag, includeChildren, vaultOnly });
}

export function deleteGlobalTag(
  tag: string,
  includeChildren: boolean,
  vaultOnly: boolean,
): Promise<TagMutationResult> {
  return invoke("tags_delete", { tag, includeChildren, vaultOnly });
}

export function setNotePrivacy(id: string, privacy: NotePrivacy): Promise<NoteMetadata> {
  return invoke("notes_set_privacy", { id, privacy });
}

export function listCategories(): Promise<string[]> {
  return invoke("categories_list");
}

export function createCategory(name: string): Promise<void> {
  return invoke("categories_create", { name });
}

export function renameCategory(oldName: string, newName: string): Promise<void> {
  return invoke("categories_rename", { oldName, newName });
}

export function deleteCategory(name: string): Promise<void> {
  return invoke("categories_delete", { name });
}

export function readExternalFile(path: string): Promise<string> {
  return invoke("read_external_file", { path });
}

export function saveExternalFile(path: string, content: string): Promise<void> {
  return invoke("save_external_file", { path, content });
}

export function getFileModifiedTime(path: string): Promise<number> {
  return invoke("get_file_modified_time", { path });
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function normalizeErrorDetails(value: unknown): ErrorDetails {
  if (!isRecord(value)) {
    return {};
  }

  const details: ErrorDetails = {};
  for (const [key, entry] of Object.entries(value)) {
    if (typeof entry === "string") {
      details[key] = entry;
    }
  }

  return details;
}

function parseAppError(error: unknown): {
  code?: string;
  message?: string;
  details: ErrorDetails;
} | null {
  if (!isRecord(error)) {
    return null;
  }

  return {
    code: typeof error.code === "string" ? error.code : undefined,
    message: typeof error.message === "string" ? error.message : undefined,
    details: normalizeErrorDetails(error.details),
  };
}

function shortcutFieldLabel(field: string | undefined, translate: TFunction): string | null {
  if (field === "globalShortcut") {
    return translate("settings.quickNoteShortcut", { defaultValue: "呼出小窗快捷键" });
  }

  if (field === "toggleVisibilityShortcut") {
    return translate("settings.visibilityShortcut", { defaultValue: "显示/隐藏窗口快捷键" });
  }

  return null;
}

function getLocalizedAppErrorMessage(
  appError: ReturnType<typeof parseAppError>,
  translate: TFunction,
): string | null {
  if (!appError?.code) {
    return null;
  }

  switch (appError.code) {
    case "unsupportedFile":
      return translate("errors.unsupportedFile", { defaultValue: "只支持导入 .md 文件" });
    case "categoryNameEmpty":
      return translate("errors.categoryNameEmpty", { defaultValue: "分类名不能为空" });
    case "categoryNameInvalidChars":
      return translate("errors.categoryNameInvalidChars", {
        defaultValue: "分类名不能包含特殊字符",
      });
    case "categoryNotFound":
      if (!appError.details.category) {
        return appError.message ?? null;
      }
      return translate("errors.categoryNotFound", {
        category: appError.details.category,
        defaultValue: "分类「{{category}}」不存在",
      });
    case "categoryAlreadyExists":
      if (!appError.details.category) {
        return appError.message ?? null;
      }
      return translate("errors.categoryAlreadyExists", {
        category: appError.details.category,
        defaultValue: "分类「{{category}}」已存在",
      });
    case "noteNotFound":
      return translate("errors.noteNotFound", { defaultValue: "找不到该笔记" });
    case "ocrLanguagePackMissing":
      return translate("errors.ocrLanguagePackMissing", {
        defaultValue: "系统未安装简体中文 OCR 语言包",
      });
    case "ocrModelMissing":
      return translate("errors.ocrModelMissing", {
        defaultValue: "未找到本地 RapidOCR PP-OCRv5 模型文件",
      });
    case "invalidMcpPort":
      return translate("errors.invalidMcpPort", {
        defaultValue: "MCP 监听端口须为 1024–65535 之间的整数",
      });
    case "invalidMcpCategory":
      return translate("errors.invalidMcpCategory", {
        defaultValue: "默认写入分类路径格式无效",
      });
    case "missingMcpToken":
      return translate("errors.missingMcpToken", {
        defaultValue: "开启本地 MCP 服务前需要先生成访问令牌",
      });
    case "mcpBindFailed":
      return translate("errors.mcpBindFailed", {
        defaultValue: "无法在 127.0.0.1 绑定本地 MCP 端口，请更换端口后重试",
      });
    case "mcpNotInitialized":
      return translate("errors.mcpNotInitialized", {
        defaultValue: "本地 MCP 服务尚未就绪",
      });
    case "snapshotNotFound":
      return translate("errors.snapshotNotFound", {
        defaultValue: "找不到该历史快照",
      });
    case "corruptSnapshot":
      return translate("errors.corruptSnapshot", {
        defaultValue: "快照文件已损坏，无法读取",
      });
    case "unsupportedPlatform":
      return translate("errors.unsupportedPlatform", {
        defaultValue: "当前平台不支持此功能",
      });
    case "duplicateShortcut":
      return translate("errors.duplicateShortcut", {
        defaultValue: "显示/隐藏窗口快捷键不能与呼出小窗快捷键重复",
      });
    case "unsupportedShortcut": {
      const fieldLabel = shortcutFieldLabel(appError.details.field, translate);
      if (!fieldLabel) {
        return translate("errors.unsupportedShortcutGeneric", {
          defaultValue: "快捷键配置无效",
        });
      }
      return translate("errors.unsupportedShortcut", {
        field: fieldLabel,
        defaultValue: "{{field}} 配置无效",
      });
    }
    case "desktopConfig":
      return translate("errors.desktopConfig", { defaultValue: "桌面配置更新失败" });
    case "noPool":
      return translate("errors.noPool", { defaultValue: "便签窗口池尚未初始化" });
    default:
      return null;
  }
}

function parseSerializedAppErrorDetails(code: string, rawMessage: string): ErrorDetails {
  switch (code) {
    case "categoryNotFound":
    case "categoryAlreadyExists": {
      const categoryMatch = /^分类「(.+)」(?:不存在|已存在)$/.exec(rawMessage);
      return categoryMatch ? { category: categoryMatch[1] } : {};
    }
    default:
      return {};
  }
}

function parseSerializedAppError(message: string, translate: TFunction): string | null {
  const match = /^([A-Za-z][A-Za-z0-9]*):\s+(.+)$/.exec(message);
  if (!match) {
    return null;
  }

  const [, code, rawMessage] = match;
  if (!LOCALIZED_ERROR_CODES.has(code)) {
    return null;
  }

  return getLocalizedAppErrorMessage(
    { code, message: rawMessage, details: parseSerializedAppErrorDetails(code, rawMessage) },
    translate,
  );
}

export function getErrorMessage(error: unknown, translate: TFunction = t): string {
  if (typeof error === "string") {
    return parseSerializedAppError(error, translate) ?? error;
  }

  const appError = parseAppError(error);
  const localizedMessage = getLocalizedAppErrorMessage(appError, translate);
  if (localizedMessage) {
    return localizedMessage;
  }

  if (appError?.message) {
    return appError.message;
  }

  if (error && typeof error === "object" && "message" in error) {
    return String((error as SerializedAppError).message);
  }

  return translate("common.operationFailed", { defaultValue: "操作失败" });
}
