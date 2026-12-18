/** v1.2.8：markdown = 源码编辑（默认，兼容历史笔记）；plain = 普通笔记（富文本、图片内联显示）。 */
export type NoteKind = "markdown" | "plain";

/** v3.1.0：隐私级别："" 普通 / "masked" 列表防窥遮罩 / "vault" 私密暗匣隐匿（跨端同步）。 */
export type NotePrivacy = "" | "masked" | "vault";

export interface NoteMetadata {
  id: string;
  title: string;
  fileName: string;
  category: string;
  createdAt: string;
  updatedAt: string;
  wordCount: number;
  preview: string;
  /** 旧版数据可能缺该字段，读取时按 markdown 处理。 */
  kind?: NoteKind;
  /** v1.3.0 回收站：软删除时间（Unix 毫秒）；缺失表示正常笔记。 */
  deletedAt?: number | null;
  /** v1.6.0 笔记置顶状态（跨端同步）。 */
  pinned?: boolean;
  /** v1.6.0 列表首图缩略图引用（如 `images/...` 或 `/attachments/...`）。 */
  coverImage?: string | null;
  /** v4.0.4 首图是否位于正文头部（跳过重复首行标题后首图前非空白字符 ≤ 30 字）。 */
  coverIsLeading?: boolean | null;
  /** v1.9.0 印签（标签）：支持显式增删与正文 `#标签` 自动解析，跨端同步。 */
  tags?: string[];
  /** v3.0.0 是否包含语音录音（用于列表与瀑布流卡片显示声波徽章）。 */
  hasAudio?: boolean;
  /** v3.1.0 隐私级别："" 普通 / "masked" 防窥遮罩 / "vault" 私密暗匣。 */
  privacy?: NotePrivacy;
}

export interface Note extends Omit<NoteMetadata, "preview" | "coverImage" | "coverIsLeading"> {
  content: string;
}

export interface SaveNoteRequest {
  title: string;
  content: string;
  category: string;
  kind?: NoteKind;
}

export interface ExternalFile {
  id: string;
  title: string;
  filePath: string;
}

export interface NoteSearchHit {
  id: string;
  snippet: string;
  score: number;
}

export type SearchScope = "public" | "vault_only";

export type MatchSource = "title" | "tag" | "category" | "body" | "ocr" | "transcript";

export interface SearchNotesV2Request {
  query: string;
  scope?: SearchScope;
  tags?: string[];
  categoryPrefix?: string;
  kind?: NoteKind;
  hasImage?: boolean;
  hasAudio?: boolean;
  hasOcr?: boolean;
  hasTodo?: boolean;
  afterMs?: number;
  beforeMs?: number;
  limit?: number;
}

export interface NoteSearchHitV2 {
  id: string;
  snippet: string;
  score: number;
  matchedSources: MatchSource[];
  matchedMediaPath?: string;
}

export interface OcrLineBox {
  text: string;
  bbox?: [number, number, number, number];
}

export interface OcrSidecarV1 {
  schemaVersion: number;
  kind: string;
  mediaSha256: string;
  status: "ok" | "empty";
  engine: string;
  language: string;
  updatedAtMs: number;
  deviceId: string;
  text: string;
  lines: OcrLineBox[];
}

export interface OcrBackfillStatus {
  supported: boolean;
  enabled: boolean;
  running: boolean;
  totalImages: number;
  completedImages: number;
  pendingImages: number;
  sessionProcessed: number;
  sessionFailed: number;
  languagePackMissing: boolean;
  availableLanguages: string[];
  lastError?: string | null;
  activeEngine?: string;
  rapidOcrReady?: boolean;
  rapidOcrModelVersion?: string;
  legacyEngineImages?: number;
  reprocessingLegacy?: boolean;
}

export interface TagMutationResult {
  affectedNotes: number;
  pinnedTags: string[];
}
