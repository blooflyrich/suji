use crate::data::attachments::AttachmentStore;
use crate::data::hash::{invalidate_file_hash, sha256_file_cached, sha256_hex};
use crate::data::model::{AttachmentMeta, CategorySyncEntry, NoteSyncMeta, PinnedTagsState};
use crate::data::sidecars::{OcrSidecarV1, SidecarStore};
use crate::data::state::SyncStateStore;
use crate::json_io::write_json_atomic;
use crate::search::{
    execute_search, mark_dirty_all, mark_dirty_doc, parse_search_query, NoteSearchHitV2,
    SearchQuery, SearchScope,
};
use crate::services::snapshots::{NoteSnapshot, NoteSnapshotMeta, SnapshotStore};
use chrono::{DateTime, TimeZone, Utc};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    env, fmt, fs, io,
    path::{Component, Path, PathBuf},
    sync::{OnceLock, RwLock},
    time::UNIX_EPOCH,
};
use uuid::Uuid;

const MAX_STORE_CACHE_ENTRIES: usize = 64;
const MAX_INLINE_COVER_DATA_URI_BYTES: usize = 8192;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct FileStamp {
    len: u64,
    modified_ns: u128,
}

fn read_file_stamp(path: &Path) -> Option<FileStamp> {
    let meta = fs::metadata(path).ok()?;
    let modified_ns = meta
        .modified()
        .ok()?
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_nanos();
    Some(FileStamp {
        len: meta.len(),
        modified_ns,
    })
}

fn config_cache() -> &'static RwLock<HashMap<PathBuf, (FileStamp, AppConfig)>> {
    static CACHE: OnceLock<RwLock<HashMap<PathBuf, (FileStamp, AppConfig)>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(HashMap::new()))
}

fn metadata_cache() -> &'static RwLock<HashMap<PathBuf, (FileStamp, MetadataFile)>> {
    static CACHE: OnceLock<RwLock<HashMap<PathBuf, (FileStamp, MetadataFile)>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(HashMap::new()))
}

fn update_config_cache(path: &Path, config: &AppConfig) {
    let Ok(mut cache) = config_cache().write() else {
        return;
    };
    if let Some(stamp) = read_file_stamp(path) {
        if cache.len() >= MAX_STORE_CACHE_ENTRIES && !cache.contains_key(path) {
            cache.clear();
        }
        cache.insert(path.to_path_buf(), (stamp, config.clone()));
    } else {
        cache.remove(path);
    }
}

fn invalidate_metadata_cache(path: &Path) {
    if let Ok(mut cache) = metadata_cache().write() {
        cache.remove(path);
    }
}

fn update_metadata_cache(path: &Path, metadata: &MetadataFile) {
    let Ok(mut cache) = metadata_cache().write() else {
        return;
    };
    if let Some(stamp) = read_file_stamp(path) {
        if cache.len() >= MAX_STORE_CACHE_ENTRIES && !cache.contains_key(path) {
            cache.clear();
        }
        cache.insert(path.to_path_buf(), (stamp, metadata.clone()));
    } else {
        cache.remove(path);
    }
}

fn contains_ascii_ignore_case(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() {
        return true;
    }
    haystack
        .windows(needle.len())
        .any(|win| win.eq_ignore_ascii_case(needle))
}

#[cfg(target_os = "macos")]
const DEFAULT_MACOS_GLOBAL_SHORTCUT: &str = "Command+Option+N";
#[cfg(target_os = "macos")]
const LEGACY_MACOS_GLOBAL_SHORTCUTS: [&str; 5] = [
    "Option+Space",
    "Alt+Space",
    "Ctrl+Option+Space",
    "Control+Option+Space",
    "Ctrl+Alt+Space",
];
const MACOS_SHORTCUT_MIGRATION_MARKER: &str = ".macos-shortcut-default-v3";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    #[serde(default = "default_locale")]
    pub locale: String,
    // 读入时可缺省（旧 config 无此字段），但返回前端前必在 load_config / save_config
    // 中被设为 Some。不加 skip_serializing_if：保证 dataDir 字段始终序列化输出，
    // 与前端 `dataDir: string` 契约一致，避免 None 时省略字段导致前端收到 undefined
    #[serde(default)]
    pub data_dir: Option<String>,
    pub global_shortcut: String,
    pub close_to_tray: bool,
    pub autostart: bool,
    pub default_view_mode: String,
    #[serde(default = "default_note_auto_save")]
    pub note_auto_save: bool,
    #[serde(default = "default_note_surface_auto_save")]
    pub note_surface_auto_save: bool,
    #[serde(default = "default_tile_color")]
    pub tile_color: String,
    #[serde(default = "default_tile_color_mode")]
    pub tile_color_mode: String,
    #[serde(default = "default_theme")]
    pub theme: String,
    #[serde(default = "default_paper_theme")]
    pub paper_theme: String,
    #[serde(default = "default_accent_mode")]
    pub accent_mode: String,
    #[serde(default)]
    pub monet_tint_paper: bool,
    #[serde(default = "default_paper_texture")]
    pub paper_texture: String,
    #[serde(default)]
    pub liquid_glass_cards: bool,
    /// v3.1.0：是否在顶栏显示私密暗匣快捷锁图标（默认隐藏，保持界面无痕极简）。
    #[serde(default)]
    pub show_vault_topbar_button: bool,
    /// v3.1.0：本机暗匣独立 PIN 码的加盐 SHA-256 哈希（空字符串表示尚未设置）。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub vault_pin_hash: String,
    #[serde(default = "default_note_kind")]
    pub default_note_kind: String,
    #[serde(default = "default_reading_width")]
    pub reading_width: String,
    #[serde(default = "default_font_size")]
    pub font_size: u32,
    #[serde(default = "default_font_choice")]
    pub font_choice: String,
    #[serde(default)]
    pub custom_font_family: String,
    #[serde(default = "default_surface_font_size")]
    pub surface_font_size: u32,
    #[serde(default = "default_tab_indent_size")]
    pub tab_indent_size: u32,
    #[serde(default = "default_external_file_auto_save")]
    pub external_file_auto_save: bool,
    #[serde(default)]
    pub background_image_path: String,
    #[serde(default = "default_background_fit")]
    pub background_fit: String,
    #[serde(default = "default_background_dim")]
    pub background_dim: f64,
    #[serde(default = "default_background_blur")]
    pub background_blur: f64,
    #[serde(default = "default_background_scale")]
    pub background_scale: f64,
    #[serde(default = "default_background_position")]
    pub background_position_x: f64,
    #[serde(default = "default_background_position")]
    pub background_position_y: f64,
    #[serde(default = "default_remember_surface_size")]
    pub remember_surface_size: bool,
    #[serde(default = "default_tile_ctrl_close")]
    pub tile_ctrl_close: bool,
    #[serde(default)]
    pub tile_double_click_to_edit: bool,
    #[serde(default)]
    pub tile_save_returns_to_pin: bool,
    #[serde(default)]
    pub tile_render_markdown: bool,
    #[serde(default = "default_render_html_markdown")]
    pub render_html_markdown: bool,
    #[serde(default = "default_split_scroll_sync")]
    pub split_scroll_sync: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub surface_width: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub surface_height: Option<u32>,
    #[serde(default = "default_toggle_visibility_shortcut")]
    pub toggle_visibility_shortcut: String,
    #[serde(default = "default_open_at_cursor")]
    pub open_at_cursor: bool,
    #[serde(default = "default_true")]
    pub auto_ocr_enabled: bool,
    // Legacy fields — read from old config, never written back
    #[serde(default, skip_serializing)]
    pub notes_dir: Option<String>,
    #[serde(default, skip_serializing)]
    pub last_known_base_dir: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SaveNoteRequest {
    pub title: String,
    pub content: String,
    #[serde(default)]
    pub category: String,
    /// 笔记类型：`markdown`（默认，源码编辑）或 `plain`（普通笔记，富文本内联图片）。
    /// 空字符串视为未指定，保留原有类型，兼容 v1.2.7 及更早前端。
    #[serde(default)]
    pub kind: String,
}

/// 归一化笔记类型，杜绝任意字符串进入渲染分支。
pub fn normalize_kind(kind: &str) -> String {
    if kind == "plain" {
        "plain".to_string()
    } else {
        "markdown".to_string()
    }
}

/// 归一化隐私级别：仅允许 ""（普通）/ "masked"（防窥遮罩）/ "vault"（暗匣隐匿）。
pub fn normalize_privacy(privacy: &str) -> String {
    match privacy.trim() {
        "masked" => "masked".to_string(),
        "vault" => "vault".to_string(),
        _ => String::new(),
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NoteMetadata {
    pub id: String,
    pub title: String,
    pub file_name: String,
    #[serde(default)]
    pub category: String,
    pub created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    pub word_count: usize,
    pub preview: String,
    #[serde(default)]
    pub kind: String,
    /// v1.3.0 回收站：软删除时间（Unix 毫秒）；None 表示正常笔记。
    /// 软删笔记仍留在 metadata.json 与 notes/ 中，正文照常参与同步。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deleted_at: Option<i64>,
    /// v1.6.0 笔记置顶状态（跨端 LWW 同步）。
    #[serde(default)]
    pub pinned: bool,
    /// v1.6.0 列表首图缩略图引用（如 `images/...` 或 `/attachments/...`），仅用于 UI 预览加速。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cover_image: Option<String>,
    /// v4.0.4：首图是否位于正文头部（跳过重复首行标题后首图前非空白字符 ≤ 30 字）。
    /// 仅本地 metadata.json 持久化用于双端零读盘封面判定，严禁纳入同步线协议与 state_fingerprint。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cover_is_leading: Option<bool>,
    /// v1.9.0 印签（标签）：支持显式增删与正文 `#标签` 自动解析，随 LWW 跨端同步。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
    /// v1.9.1：标记该笔记已完成标签初始化或人工编辑；一旦置 true，清空全部标签也不会再被旧文 `#标签` 自动复活。
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub tags_initialized: bool,
    /// v4.0.1：标记该笔记已完成存量清单「待办」自动印签初始化（仅本地持久化，不影响跨端同步协议）。
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub todo_tag_initialized: bool,
    /// v4.0.2：标记该笔记已完成首图封面与语音标记检测（仅本地持久化，避免 list_notes 每次全盘读 .md）。
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub media_meta_initialized: bool,
    /// v3.0.0：笔记是否包含语音录音（用于瀑布流/列表卡片渲染音频小徽章与声波视觉标识）。
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub has_audio: bool,
    /// v3.1.0：隐私级别：""（普通）/ "masked"（列表防窥遮罩）/ "vault"（私密暗匣），随 LWW 跨端同步。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub privacy: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Note {
    pub id: String,
    pub title: String,
    pub file_name: String,
    #[serde(default)]
    pub category: String,
    pub created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    pub word_count: usize,
    pub content: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub privacy: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NoteSearchHit {
    pub id: String,
    pub snippet: String,
    pub score: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TagMutationResult {
    pub affected_notes: usize,
    pub pinned_tags: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CleanAllUnusedImagesResult {
    pub scanned_notes: usize,
    pub removed_count: usize,
    pub removed_orphan_dirs: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AppError {
    pub code: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub details: BTreeMap<String, String>,
}

impl AppError {
    pub fn new(code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
            details: BTreeMap::new(),
        }
    }

    fn with_detail(mut self, key: impl Into<String>, value: impl Into<String>) -> Self {
        self.details.insert(key.into(), value.into());
        self
    }

    fn note_not_found(id: &str) -> Self {
        Self::new("noteNotFound", format!("Note {id} was not found")).with_detail("noteId", id)
    }

    fn unsupported_file() -> Self {
        Self::new("unsupportedFile", "只支持导入 .md 文件")
    }

    fn category_name_empty() -> Self {
        Self::new("categoryNameEmpty", "分类名不能为空")
    }

    fn category_name_invalid_chars() -> Self {
        Self::new("categoryNameInvalidChars", "分类名不能包含特殊字符")
    }

    fn category_not_found(name: &str) -> Self {
        Self::new("categoryNotFound", format!("分类「{name}」不存在")).with_detail("category", name)
    }

    fn category_already_exists(name: &str) -> Self {
        Self::new("categoryAlreadyExists", format!("分类「{name}」已存在"))
            .with_detail("category", name)
    }

    fn tag_name_empty() -> Self {
        Self::new("tagNameEmpty", "印签名不能为空")
    }
}

impl fmt::Display for AppError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for AppError {}

impl From<io::Error> for AppError {
    fn from(error: io::Error) -> Self {
        Self::new("io", error.to_string())
    }
}

impl From<serde_json::Error> for AppError {
    fn from(error: serde_json::Error) -> Self {
        Self::new("json", error.to_string())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub(crate) struct MetadataFile {
    pub(crate) notes: Vec<NoteMetadata>,
    #[serde(default, skip_serializing_if = "PinnedTagsState::is_empty_default")]
    pinned_tags_state: PinnedTagsState,
    #[serde(default, skip_serializing_if = "PinnedTagsState::is_empty_default")]
    vault_pinned_tags_state: PinnedTagsState,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    category_states: BTreeMap<String, CategorySyncEntry>,
}

/// 单遍同步磁盘对账条目（避免把全部正文同时驻留内存及 4 次重复解析 metadata.json）。
pub(crate) struct SyncDiskEntry {
    pub id: String,
    pub content_hash: String,
    pub meta_updated_at: i64,
    pub meta_category_hash: u64,
}

pub(crate) struct SyncStateInputs {
    pub entries: Vec<SyncDiskEntry>,
    pub public_pinned_tags: PinnedTagsState,
    pub vault_pinned_tags: PinnedTagsState,
    pub categories: BTreeMap<String, CategorySyncEntry>,
}

#[derive(Debug, Clone)]
pub struct NoteStore {
    config_dir: PathBuf,
    data_dir: PathBuf,
}

pub fn default_store() -> Result<NoteStore, AppError> {
    let config_dir = default_config_dir()?;
    let data_dir = resolve_data_dir(&config_dir)?;
    Ok(NoteStore::new(config_dir, data_dir))
}

pub fn default_config_dir() -> Result<PathBuf, AppError> {
    if let Ok(path) =
        env::var("SUJI_CONFIG_DIR").or_else(|_| env::var("FLORAL_NOTEPAPER_CONFIG_DIR"))
    {
        let trimmed = path.trim();
        if !trimmed.is_empty() {
            return Ok(PathBuf::from(trimmed));
        }
    }
    if let Some(dir) = dirs::config_dir() {
        return Ok(dir.join("suji"));
    }
    Ok(env::current_dir()?.join("suji"))
}

fn default_data_dir() -> Result<PathBuf, AppError> {
    if let Ok(path) = env::var("SUJI_DATA_DIR").or_else(|_| env::var("FLORAL_NOTEPAPER_DATA_DIR")) {
        let trimmed = path.trim();
        if !trimmed.is_empty() {
            return Ok(PathBuf::from(trimmed));
        }
    }

    #[cfg(target_os = "macos")]
    if let Some(dir) = dirs::data_dir() {
        return Ok(dir.join("素记"));
    }

    if let Some(dir) = dirs::document_dir() {
        return Ok(dir.join("素记"));
    }

    Ok(env::current_dir()?.join("data"))
}

fn resolve_data_dir(config_dir: &Path) -> Result<PathBuf, AppError> {
    if let Ok(path) = env::var("SUJI_DATA_DIR").or_else(|_| env::var("FLORAL_NOTEPAPER_DATA_DIR")) {
        let trimmed = path.trim();
        if !trimmed.is_empty() {
            return Ok(PathBuf::from(trimmed));
        }
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct PartialConfig {
        data_dir: Option<String>,
        notes_dir: Option<String>,
    }

    fn data_dir_from_partial(partial: &PartialConfig) -> Option<PathBuf> {
        if let Some(ref data_dir) = partial.data_dir {
            return Some(PathBuf::from(data_dir));
        }
        if let Some(ref notes_dir) = partial.notes_dir {
            return Some(data_dir_from_notes_dir(notes_dir));
        }
        None
    }

    let config_path = config_dir.join("config.json");
    if let Some(stamp) = read_file_stamp(&config_path) {
        if let Ok(cache) = config_cache().read() {
            if let Some((cached_stamp, cached_cfg)) = cache.get(&config_path) {
                if *cached_stamp == stamp {
                    if let Some(ref data_dir) = cached_cfg.data_dir {
                        return Ok(PathBuf::from(data_dir));
                    }
                }
            }
        }
        if let Ok(content) = fs::read_to_string(&config_path) {
            if let Ok(partial) = serde_json::from_str::<PartialConfig>(strip_utf8_bom(&content)) {
                if let Some(dir) = data_dir_from_partial(&partial) {
                    return Ok(dir);
                }
            }
        }
    }

    for old_dir in known_data_migration_candidates() {
        let old_config = old_dir.join("config.json");
        if !old_config.exists() {
            continue;
        }
        if let Ok(content) = fs::read_to_string(&old_config) {
            if let Ok(partial) = serde_json::from_str::<PartialConfig>(strip_utf8_bom(&content)) {
                if let Some(dir) = data_dir_from_partial(&partial) {
                    return Ok(dir);
                }
            }
        }
        return Ok(old_dir);
    }

    default_data_dir()
}

fn data_dir_from_notes_dir(notes_dir: &str) -> PathBuf {
    let path = Path::new(notes_dir);
    if path.file_name().and_then(|n| n.to_str()) == Some("notes") {
        if let Some(parent) = path.parent() {
            return parent.to_path_buf();
        }
    }
    path.to_path_buf()
}

const DATA_DIR_ITEMS: [&str; 7] = [
    "metadata.json",
    "notes",
    "images",
    "backgrounds",
    "attachments",
    "audio",
    "sync",
];

// 旧版无论 notesDir 指向哪里，metadata.json、images、backgrounds 都固定存放在旧主目录；
// 数据目录解析到其他位置时必须一并带走，否则笔记内图片引用全部失效、created_at 丢失
fn migrate_legacy_aux_data(legacy_base_dir: &Path, data_dir: &Path) {
    for item in ["metadata.json", "images", "backgrounds"] {
        let src = legacy_base_dir.join(item);
        let dst = data_dir.join(item);
        if !src.exists() || dst.exists() {
            continue;
        }
        if let Err(error) = move_path(&src, &dst) {
            eprintln!(
                "failed to migrate legacy {item} from {} to {}: {}",
                legacy_base_dir.display(),
                data_dir.display(),
                error.message
            );
        }
    }
}

// v1.0.4 之前没有 ensure_notes_suffix，自定义笔记目录下 .md 直接位于目录顶层、
// 分类是顶层子目录；新布局要求笔记位于 data_dir/notes 下，这里按旧 metadata 归位
fn rescue_loose_legacy_notes(legacy_base_dir: &Path, data_dir: &Path) {
    let notes_dir = data_dir.join("notes");
    let tracked = fs::read_to_string(legacy_base_dir.join("metadata.json"))
        .ok()
        .and_then(|content| serde_json::from_str::<MetadataFile>(&content).ok());

    match tracked {
        Some(metadata) => {
            for note in &metadata.notes {
                let (src, dst) = if note.category.is_empty() {
                    (
                        data_dir.join(&note.file_name),
                        notes_dir.join(&note.file_name),
                    )
                } else {
                    (
                        data_dir.join(&note.category).join(&note.file_name),
                        notes_dir.join(&note.category).join(&note.file_name),
                    )
                };
                move_loose_note_file(&src, &dst);
            }
        }
        None => {
            // 旧 metadata 缺失时退化为整层扫描，与旧版重建逻辑一致：所有 .md 均视为笔记
            move_loose_note_files_in(data_dir, &notes_dir);
            let Ok(entries) = fs::read_dir(data_dir) else {
                return;
            };
            for entry in entries.filter_map(|entry| entry.ok()) {
                let path = entry.path();
                if !path.is_dir() {
                    continue;
                }
                let name = entry.file_name().to_string_lossy().to_string();
                // 点前缀目录是 VCS / 应用配置（.git、.obsidian 等），绝非用户分类，
                // 连同保留目录一并跳过，避免把无关目录的 .md 误搬成笔记
                if name.starts_with('.')
                    || matches!(
                        name.as_str(),
                        "notes"
                            | "images"
                            | "backgrounds"
                            | "attachments"
                            | "audio"
                            | "sync"
                            | "updates"
                    )
                {
                    continue;
                }
                move_loose_note_files_in(&path, &notes_dir.join(&name));
            }
        }
    }
}

fn move_loose_note_files_in(from: &Path, to: &Path) {
    let Ok(entries) = fs::read_dir(from) else {
        return;
    };
    for entry in entries.filter_map(|entry| entry.ok()) {
        let path = entry.path();
        if !path.is_file() || path.extension().and_then(|ext| ext.to_str()) != Some("md") {
            continue;
        }
        move_loose_note_file(&path, &to.join(entry.file_name()));
    }
}

// legacy 数据搬运：尽力而为，单个文件失败不中断整体迁移，故吞掉错误。
// 与下方 move_path 的"错误传播"语义刻意相反——调用方需据此选择
fn move_loose_note_file(src: &Path, dst: &Path) {
    if !src.is_file() || dst.exists() {
        return;
    }
    if let Some(parent) = dst.parent() {
        if fs::create_dir_all(parent).is_err() {
            return;
        }
    }
    if fs::rename(src, dst).is_err() && fs::copy(src, dst).is_ok() {
        let _ = fs::remove_file(src);
    }
}

// 关键路径搬运（aux data / 目录迁移）：失败必须向上传播，
// 与上方 move_loose_note_file 的"静默吞错"语义刻意相反
fn move_path(src: &Path, dst: &Path) -> Result<(), AppError> {
    if src.is_dir() {
        return move_or_copy_dir(src, dst);
    }
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)?;
    }
    if fs::rename(src, dst).is_err() {
        fs::copy(src, dst)?;
        fs::remove_file(src)?;
    }
    Ok(())
}

fn remap_path_prefix(path_str: &str, old_base: &Path, new_base: &Path) -> String {
    if path_str.is_empty() {
        return String::new();
    }
    match Path::new(path_str).strip_prefix(old_base) {
        Ok(relative) => new_base.join(relative).to_string_lossy().to_string(),
        Err(_) => path_str.to_string(),
    }
}

// 仅用于路径比较：解析符号链接并统一表示。Windows 上 fs::canonicalize 返回
// \\?\ verbatim 前缀，而 fallback 分支拿不到该前缀；若一边规范化成功、另一边走
// fallback，starts_with 前缀比较会失配，导致嵌套目录保护被绕过。这里统一剥离
// verbatim 前缀，保证两条路径处于同一表示空间
fn canonical_for_compare(path: &Path) -> PathBuf {
    fn strip_verbatim(path: PathBuf) -> PathBuf {
        let text = path.to_string_lossy();
        if let Some(rest) = text.strip_prefix(r"\\?\") {
            // UNC verbatim 前缀 \\?\UNC\server\share → \\server\share
            if let Some(unc) = rest.strip_prefix(r"UNC\") {
                return PathBuf::from(format!(r"\\{unc}"));
            }
            return PathBuf::from(rest);
        }
        path
    }

    if let Ok(canonical) = fs::canonicalize(path) {
        return strip_verbatim(canonical);
    }
    if let (Some(parent), Some(name)) = (path.parent(), path.file_name()) {
        if let Ok(parent) = fs::canonicalize(parent) {
            return strip_verbatim(parent).join(name);
        }
    }
    path.to_path_buf()
}

// `trash` uses IFileOperation on Windows. Native ARM64 processes launched from
// an MSIX package can fail that COM-backed path with 0x80070002 even though the
// file exists. SHFileOperationW is exported directly by shell32.dll and keeps
// the same Recycle Bin semantics when FOF_ALLOWUNDO is set, without activating
// the failing COM class.
#[cfg(target_os = "windows")]
fn recycle_path(path: &Path) -> Result<(), AppError> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::UI::Shell::{
        SHFileOperationW, FOF_ALLOWUNDO, FOF_NO_UI, FOF_WANTNUKEWARNING, FO_DELETE, SHFILEOPSTRUCTW,
    };

    // Relative paths are not thread-safe with SHFileOperationW. NoteStore
    // normally supplies absolute paths, but keep the platform boundary safe
    // for callers created by tests or environment overrides as well.
    let full_path = if path.is_absolute() {
        path.to_path_buf()
    } else {
        env::current_dir()?.join(path)
    };

    // SHFileOperationW expects a list terminated by an extra NUL, even when it
    // contains only one path.
    let source = full_path
        .as_os_str()
        .encode_wide()
        .chain(std::iter::repeat_n(0, 2))
        .collect::<Vec<_>>();
    let mut operation = SHFILEOPSTRUCTW {
        hwnd: std::ptr::null_mut(),
        wFunc: FO_DELETE,
        pFrom: source.as_ptr(),
        pTo: std::ptr::null(),
        fFlags: (FOF_ALLOWUNDO | FOF_NO_UI | FOF_WANTNUKEWARNING) as u16,
        fAnyOperationsAborted: 0,
        hNameMappings: std::ptr::null_mut(),
        lpszProgressTitle: std::ptr::null(),
    };

    // SAFETY: every pointer in `operation` is either null or points to storage
    // that remains alive for the duration of this synchronous call. `source`
    // has the required double-NUL terminator.
    let result = unsafe { SHFileOperationW(&mut operation) };
    if result != 0 {
        return Err(AppError::new(
            "trash",
            format!("移入回收站失败: Windows Shell 错误 0x{result:08X}"),
        )
        .with_detail("path", full_path.display().to_string())
        .with_detail("windowsCode", format!("0x{result:08X}")));
    }
    if operation.fAnyOperationsAborted != 0 {
        return Err(AppError::new("trash", "移入回收站失败: 操作已取消")
            .with_detail("path", full_path.display().to_string()));
    }
    Ok(())
}

// Android 没有系统回收站 API（trash crate 不支持该目标），直接删除文件。
// 花笺在移动端的删除语义与桌面一致：笔记数据以文件为粒度，同步层用墓碑保证不复活。
#[cfg(target_os = "android")]
fn recycle_path(path: &Path) -> Result<(), AppError> {
    if path.is_dir() {
        fs::remove_dir_all(path).map_err(|error| {
            AppError::new("io", format!("删除失败: {error}"))
                .with_detail("path", path.display().to_string())
        })
    } else {
        fs::remove_file(path).map_err(|error| {
            AppError::new("io", format!("删除失败: {error}"))
                .with_detail("path", path.display().to_string())
        })
    }
}

#[cfg(all(not(target_os = "windows"), not(target_os = "android")))]
fn recycle_path(path: &Path) -> Result<(), AppError> {
    trash::delete(path).map_err(|error| {
        AppError::new("trash", format!("移入回收站失败: {error}"))
            .with_detail("path", path.display().to_string())
    })
}

/// v1.3.0：分类路径校验。允许 `A/B/C` 多级，但仍拒绝路径穿越与平台分隔符。
/// 目录由 `fs::create_dir_all` 创建，笔记正文落在 `notes/<路径>/<文件名>`。
pub(crate) fn is_valid_category_path(name: &str) -> bool {
    if name.is_empty()
        || name.starts_with('/')
        || name.starts_with('\\')
        || name.contains('\\')
        || name.contains(':')
        || name.contains("..")
        || name.contains('\0')
    {
        return false;
    }
    name.split('/').all(|segment| {
        let trimmed = segment.trim();
        !trimmed.is_empty() && trimmed != "." && !trimmed.starts_with('.')
    })
}

/// 递归收集 notes/ 下的分类目录，统一用 `/` 表达相对路径（Windows 也用 `/`）。
fn collect_category_dirs(root: &Path, prefix: &str, out: &mut Vec<String>) -> std::io::Result<()> {
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        if !entry.path().is_dir() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.starts_with('.') {
            continue;
        }
        let path = if prefix.is_empty() {
            name.clone()
        } else {
            format!("{prefix}/{name}")
        };
        out.push(path.clone());
        collect_category_dirs(&entry.path(), &path, out)?;
    }
    Ok(())
}

/// 返回分类路径的逐级祖先（含自身），例如 `"A/B/C"` → `["A", "A/B", "A/B/C"]`。
fn category_ancestors_inclusive(name: &str) -> Vec<String> {
    if !is_valid_category_path(name) {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut acc = String::new();
    for seg in name.split('/') {
        if !acc.is_empty() {
            acc.push('/');
        }
        acc.push_str(seg);
        out.push(acc.clone());
    }
    out
}

/// 记录分类（及其全部祖先）为活跃态，推进单调 LWW 时钟以击败历史删除墓碑。
fn record_category_active_in_memory(
    metadata_file: &mut MetadataFile,
    name: &str,
    now_ms: i64,
    device_id: &str,
) -> bool {
    let ancestors = category_ancestors_inclusive(name);
    if ancestors.is_empty() {
        return false;
    }
    let mut changed = false;
    for cat in ancestors {
        let prev_ms = metadata_file
            .category_states
            .get(&cat)
            .map(|e| e.updated_at)
            .unwrap_or(0);
        let next = CategorySyncEntry {
            deleted: false,
            updated_at: now_ms.max(prev_ms.saturating_add(1)),
            device_id: device_id.to_string(),
        };
        let entry = metadata_file.category_states.entry(cat).or_default();
        if *entry != next {
            *entry = next;
            changed = true;
        }
    }
    changed
}

/// 记录分类及其全部已知子分类为删除墓碑（推进单调 LWW 时钟）。
fn record_category_deleted_in_memory(
    metadata_file: &mut MetadataFile,
    name: &str,
    extra_subpaths: &[String],
    now_ms: i64,
    device_id: &str,
) -> bool {
    if !is_valid_category_path(name) {
        return false;
    }
    let child_prefix = format!("{name}/");
    let mut targets: BTreeSet<String> = BTreeSet::new();
    targets.insert(name.to_string());
    for sub in extra_subpaths {
        if is_valid_category_path(sub) && (sub == name || sub.starts_with(&child_prefix)) {
            targets.insert(sub.clone());
        }
    }
    for existing in metadata_file.category_states.keys() {
        if existing == name || existing.starts_with(&child_prefix) {
            targets.insert(existing.clone());
        }
    }
    let mut changed = false;
    for cat in targets {
        let prev_ms = metadata_file
            .category_states
            .get(&cat)
            .map(|e| e.updated_at)
            .unwrap_or(0);
        let next = CategorySyncEntry {
            deleted: true,
            updated_at: now_ms.max(prev_ms.saturating_add(1)),
            device_id: device_id.to_string(),
        };
        let entry = metadata_file.category_states.entry(cat).or_default();
        if *entry != next {
            *entry = next;
            changed = true;
        }
    }
    changed
}

/// 递归核验某个被墓碑标记删除的分类目录是否可以安全移除（绝对零误删文件、符号链接、受保护笔记目录或更新的活跃子分类）。
fn dir_is_safe_to_remove_for_sync(
    dir: &Path,
    cat_rel: &str,
    delete_entry: &CategorySyncEntry,
    states: &BTreeMap<String, CategorySyncEntry>,
    protected: &BTreeSet<String>,
) -> bool {
    let Ok(entries) = fs::read_dir(dir) else {
        return false;
    };
    for entry in entries {
        let Ok(entry) = entry else {
            return false;
        };
        let path = entry.path();
        let Ok(ft) = entry.file_type() else {
            return false;
        };
        // 严禁跟随符号链接或删除任何非目录文件（含隐藏文件）。
        if ft.is_symlink() || !ft.is_dir() {
            return false;
        }
        let child_name = entry.file_name().to_string_lossy().to_string();
        let child_rel = format!("{cat_rel}/{child_name}");
        if protected.contains(&child_rel) {
            return false;
        }
        if let Some(child_state) = states.get(&child_rel) {
            if !child_state.deleted && !CategorySyncEntry::a_wins(delete_entry, child_state) {
                return false;
            }
        }
        if !dir_is_safe_to_remove_for_sync(&path, &child_rel, delete_entry, states, protected) {
            return false;
        }
    }
    true
}

fn paths_refer_to_same_entry(first: &Path, second: &Path) -> bool {
    if first == second {
        return true;
    }
    match (fs::canonicalize(first), fs::canonicalize(second)) {
        (Ok(first), Ok(second)) => first == second,
        _ => false,
    }
}

fn known_data_migration_candidates() -> Vec<PathBuf> {
    known_data_migration_candidates_for(env::var("HOME").ok(), env::var("USERPROFILE").ok())
}

fn known_data_migration_candidates_for(
    home: Option<String>,
    userprofile: Option<String>,
) -> Vec<PathBuf> {
    let mut candidates = Vec::new();
    if let Some(home) = home {
        let home = PathBuf::from(home);
        candidates.push(home.join("Documents").join("花笺"));
        candidates.push(
            home.join("Library")
                .join("Application Support")
                .join("花笺"),
        );
    }
    if let Some(profile) = userprofile {
        let profile = PathBuf::from(profile);
        candidates.push(profile.join("Documents").join("花笺"));
    }

    candidates
}

fn move_or_copy_dir(from: &Path, to: &Path) -> Result<(), AppError> {
    if fs::rename(from, to).is_ok() {
        return Ok(());
    }
    // cross-filesystem fallback
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)?;
    }
    copy_dir_recursive(from, to)?;
    fs::remove_dir_all(from)?;
    Ok(())
}

fn copy_dir_recursive(from: &Path, to: &Path) -> Result<(), AppError> {
    // 拒绝把目录复制进自身子目录：否则递归无限展开、磁盘耗尽。
    // migrate_data_to 上层已用 canonical_for_compare 拦截，这里做底层兜底，
    // 与 updater::helper 的同名实现保持一致的自递归防护
    if to.starts_with(from) && to != from {
        return Err(AppError::new("unsafePath", "目标目录不能位于源目录内部"));
    }
    fs::create_dir_all(to)?;
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        let target = to.join(entry.file_name());
        if entry.file_type()?.is_dir() {
            copy_dir_recursive(&entry.path(), &target)?;
        } else {
            fs::copy(entry.path(), &target)?;
        }
    }
    Ok(())
}

fn is_filesystem_root(path: &Path) -> bool {
    let path = path.to_string_lossy();
    let trimmed = path.trim_end_matches(['/', '\\']);
    if trimmed.is_empty() {
        return true;
    }
    // Windows drive root: "C:" or "D:" etc.
    if trimmed.len() == 2 {
        let bytes = trimmed.as_bytes();
        if bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
            return true;
        }
    }
    false
}

fn is_safe_data_dir(path: &Path) -> Result<(), AppError> {
    if is_filesystem_root(path) {
        return Err(AppError::new(
            "unsafePath",
            "不能将磁盘根目录设为数据目录，请选择一个子文件夹",
        ));
    }

    let normalized = path.to_string_lossy().to_lowercase();
    let blocked = [
        "\\windows",
        "\\program files",
        "\\program files (x86)",
        "\\system32",
        "\\syswow64",
    ];
    for suffix in &blocked {
        if normalized.ends_with(suffix) {
            return Err(AppError::new(
                "unsafePath",
                format!("不能将系统目录「{}」设为数据目录", path.display()),
            ));
        }
    }

    let real_components = path
        .components()
        .filter(|c| matches!(c, Component::Normal(_)))
        .count();
    if real_components == 0 {
        return Err(AppError::new(
            "unsafePath",
            "数据目录路径不合法，请选择一个具体的文件夹",
        ));
    }

    Ok(())
}

impl NoteStore {
    pub fn new(config_dir: PathBuf, data_dir: PathBuf) -> Self {
        Self {
            config_dir,
            data_dir,
        }
    }

    pub fn data_dir(&self) -> &Path {
        &self.data_dir
    }

    pub fn config_dir(&self) -> &Path {
        &self.config_dir
    }

    pub fn metadata_path(&self) -> PathBuf {
        self.data_dir.join("metadata.json")
    }

    pub fn config_path(&self) -> PathBuf {
        self.config_dir.join("config.json")
    }

    #[cfg(target_os = "macos")]
    fn macos_shortcut_migration_path(&self) -> PathBuf {
        self.config_dir.join(MACOS_SHORTCUT_MIGRATION_MARKER)
    }

    pub fn load_config(&self) -> Result<AppConfig, AppError> {
        let path = self.config_path();
        let expected_data_dir = self.data_dir.to_string_lossy().to_string();
        if let Some(stamp) = read_file_stamp(&path) {
            if let Ok(cache) = config_cache().read() {
                if let Some((cached_stamp, cached_cfg)) = cache.get(&path) {
                    if *cached_stamp == stamp
                        && cached_cfg.data_dir.as_deref() == Some(expected_data_dir.as_str())
                        && self.data_dir.join("notes").is_dir()
                    {
                        return Ok(cached_cfg.clone());
                    }
                }
            }
        }

        self.ensure_config_dir()?;
        if !path.exists() {
            self.migrate_config_from_legacy()?;
        }
        if !path.exists() {
            let config = self.default_config();
            self.save_config(config.clone())?;
            self.mark_macos_shortcut_migration_handled()?;
            return Ok(config);
        }

        let raw = fs::read_to_string(&path)?;
        let mut config: AppConfig = serde_json::from_str(strip_utf8_bom(&raw))?;
        let orig_data_dir = config.data_dir.clone();
        let orig_tab_indent = config.tab_indent_size;
        // config 中记录的 dataDir 是上次运行时数据所在位置；若本次 resolve 出的
        // self.data_dir 与之不同（如 FLORAL_NOTEPAPER_DATA_DIR 被改），尝试搬运旧数据
        self.migrate_data_dir_if_relocated(&mut config);
        let expected_opt = Some(expected_data_dir);
        config.data_dir = expected_opt.clone();
        config.tab_indent_size = config.tab_indent_size.clamp(1, 8);
        let mut dirty = orig_data_dir != expected_opt || orig_tab_indent != config.tab_indent_size;
        if normalize_appearance_config(&mut config) {
            dirty = true;
        }
        fs::create_dir_all(self.data_dir.join("notes"))?;
        if self.migrate_macos_shortcut_default(&mut config)? {
            dirty = true;
        }
        if dirty {
            write_json_atomic(&path, &config)?;
        }
        update_config_cache(&path, &config);
        Ok(config)
    }

    pub fn save_config(&self, mut config: AppConfig) -> Result<AppConfig, AppError> {
        self.ensure_config_dir()?;
        config.data_dir = Some(self.data_dir.to_string_lossy().to_string());
        config.tab_indent_size = config.tab_indent_size.clamp(1, 8);
        normalize_appearance_config(&mut config);
        is_safe_data_dir(&self.data_dir)?;
        fs::create_dir_all(self.data_dir.join("notes"))?;
        let path = self.config_path();
        write_json_atomic(&path, &config)?;
        update_config_cache(&path, &config);
        Ok(config)
    }

    pub fn list_notes(&self) -> Result<Vec<NoteMetadata>, AppError> {
        let mut metadata_file = self.ensure_storage_and_load_metadata()?;
        let mut metadata_dirty = false;
        let mut existing = vec![false; metadata_file.notes.len()];
        // v1.6.0 / v1.9.1 / v3.0.0 / v4.0.1 / v4.0.2：对存量旧 metadata.json 一次性被动补齐
        // 首图封面、语音标记、正文 `#标签` 与未完成清单「待办」印签。
        // 仅在完整 metadata_file 上原地补标（完整保留回收站条目）且不推进 updated_at，
        // 补齐后置位 media_meta_initialized / tags_initialized / todo_tag_initialized，避免后续重复读盘。
        for (idx, note) in metadata_file.notes.iter_mut().enumerate() {
            if note.deleted_at.is_some() {
                continue;
            }
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if !path.exists() {
                continue;
            }
            existing[idx] = true;
            let needs_media = !note.media_meta_initialized;
            let needs_cover_leading = note.cover_image.is_some() && note.cover_is_leading.is_none();
            if note.cover_image.is_none() && note.cover_is_leading.is_some() {
                note.cover_is_leading = None;
                metadata_dirty = true;
            }
            let needs_tags = !note.tags_initialized && note.tags.is_empty();
            let needs_todo_init = !note.todo_tag_initialized;
            if needs_media || needs_cover_leading || needs_tags || needs_todo_init {
                if let Ok(raw) = fs::read_to_string(&path) {
                    if needs_media {
                        if note.cover_image.is_none() {
                            let (cover, leading) = extract_cover_meta(&raw, &note.title);
                            note.cover_image = cover;
                            note.cover_is_leading = leading;
                        } else if note.cover_is_leading.is_none() {
                            note.cover_is_leading =
                                Some(is_leading_cover_in_content(&raw, &note.title));
                        }
                        if !note.has_audio && extract_has_audio(&raw) {
                            note.has_audio = true;
                        }
                        note.media_meta_initialized = true;
                        metadata_dirty = true;
                    } else if needs_cover_leading {
                        note.cover_is_leading =
                            Some(is_leading_cover_in_content(&raw, &note.title));
                        metadata_dirty = true;
                    }
                    let mut cached_inline: Option<Vec<String>> = None;
                    if needs_tags {
                        let inline = extract_inline_tags(&raw);
                        if !inline.is_empty() {
                            note.tags = inline.clone();
                        }
                        cached_inline = Some(inline);
                        note.tags_initialized = true;
                        metadata_dirty = true;
                    }
                    if needs_todo_init {
                        let stats = extract_checklist_stats(&raw, &note.kind);
                        let inline_has_todo = match &cached_inline {
                            Some(inline) => inline.iter().any(|t| t == AUTO_TODO_TAG),
                            None => extract_inline_tags(&raw).iter().any(|t| t == AUTO_TODO_TAG),
                        };
                        if stats.has_unchecked() {
                            if !note.tags.iter().any(|t| t == AUTO_TODO_TAG) {
                                note.tags.push(AUTO_TODO_TAG.to_string());
                                note.tags = normalize_tags(std::mem::take(&mut note.tags));
                            }
                            note.tags_initialized = true;
                        } else if stats.all_completed()
                            && !inline_has_todo
                            && note.tags.iter().any(|t| t == AUTO_TODO_TAG)
                        {
                            note.tags.retain(|t| t != AUTO_TODO_TAG);
                            note.tags_initialized = true;
                        }
                        note.todo_tag_initialized = true;
                        metadata_dirty = true;
                    }
                }
            }
        }
        if metadata_dirty {
            let _ = self.save_metadata(&metadata_file);
        }
        let mut metadata: Vec<NoteMetadata> = metadata_file
            .notes
            .into_iter()
            .zip(existing)
            .filter_map(|(note, exists)| (note.deleted_at.is_none() && exists).then_some(note))
            .collect();
        metadata.sort_by(|a, b| {
            b.pinned
                .cmp(&a.pinned)
                .then_with(|| b.updated_at.cmp(&a.updated_at))
        });
        Ok(metadata)
    }

    /// v1.6.0 切换笔记置顶状态：同步推进元数据 LWW 时钟，确保置顶/取消置顶自动同步至对端。
    pub fn toggle_pin(&self, id: &str) -> Result<NoteMetadata, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let now_ms = Utc::now().timestamp_millis();
        let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
        note.pinned = !note.pinned;
        note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
        let updated = note.clone();
        self.save_metadata(&metadata_file)?;
        Ok(updated)
    }

    /// v1.9.0 更新笔记印签（标签）：规范化去重并推进元数据 LWW 时钟，自动跨端同步。
    /// v1.9.1：显式标记 `tags_initialized = true`，即使用户将标签清空为 `[]` 也会落盘并阻止旧文 `#标签` 复活。
    pub fn set_tags(&self, id: &str, tags: Vec<String>) -> Result<NoteMetadata, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let normalized = normalize_tags(tags);
        if note.tags != normalized || !note.tags_initialized || !note.todo_tag_initialized {
            let now_ms = Utc::now().timestamp_millis();
            let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
            note.tags = normalized;
            note.tags_initialized = true;
            note.todo_tag_initialized = true;
            note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
            let updated = note.clone();
            self.save_metadata(&metadata_file)?;
            return Ok(updated);
        }
        Ok(note.clone())
    }

    pub fn local_device_id(&self) -> String {
        SyncStateStore::new(self.data_dir.join("sync").join("state.json"))
            .device_id()
            .unwrap_or_default()
    }

    /// v4.0.1：读取指定作用域（公开主页 / 私密暗匣）的置顶印签有序列表。
    pub fn get_pinned_tags(&self, vault_only: bool) -> Result<Vec<String>, AppError> {
        self.ensure_storage()?;
        let metadata_file = self.load_metadata()?;
        let state = if vault_only {
            &metadata_file.vault_pinned_tags_state
        } else {
            &metadata_file.pinned_tags_state
        };
        Ok(normalize_pinned_tags(state.tags.iter().cloned()))
    }

    /// v4.0.1：设置指定作用域的置顶印签有序列表，推进单调 LWW 时钟并随局域网自动跨设备同步。
    pub fn set_pinned_tags(
        &self,
        tags: Vec<String>,
        vault_only: bool,
    ) -> Result<Vec<String>, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let normalized = normalize_pinned_tags(tags);
        let now_ms = Utc::now().timestamp_millis();
        let device_id = self.local_device_id();
        let slot = if vault_only {
            &mut metadata_file.vault_pinned_tags_state
        } else {
            &mut metadata_file.pinned_tags_state
        };
        if slot.tags != normalized || slot.updated_at == 0 {
            slot.tags = normalized.clone();
            slot.updated_at = now_ms.max(slot.updated_at + 1);
            slot.device_id = device_id;
            self.save_metadata(&metadata_file)?;
        }
        Ok(normalized)
    }

    /// v4.0.1：在指定作用域（公开主页 / 私密暗匣）全局重命名或合并印签。
    /// - 严格隔离暗匣与回收站：普通主页绝不触碰暗匣笔记，暗匣绝不触碰公开笔记，软删笔记一律跳过；
    /// - `include_children = true` 时按路径段联动改名子印签（如 `交易` → `投资` 同步把 `交易/早盘` 改为 `投资/早盘`）；
    /// - 目标印签已存在时自动去重合并，并按单调 LWW 时钟推进 `updated_at` 实现跨端同步，绝不篡改笔记正文。
    pub fn rename_tag(
        &self,
        old_tag: &str,
        new_tag: &str,
        include_children: bool,
        vault_only: bool,
    ) -> Result<TagMutationResult, AppError> {
        self.ensure_storage()?;
        let old_clean = sanitize_single_tag(old_tag).ok_or_else(AppError::tag_name_empty)?;
        let new_clean = sanitize_single_tag(new_tag).ok_or_else(AppError::tag_name_empty)?;
        let mut metadata_file = self.load_metadata()?;
        if old_clean == new_clean {
            let pinned_tags = if vault_only {
                normalize_pinned_tags(metadata_file.vault_pinned_tags_state.tags.iter().cloned())
            } else {
                normalize_pinned_tags(metadata_file.pinned_tags_state.tags.iter().cloned())
            };
            return Ok(TagMutationResult {
                affected_notes: 0,
                pinned_tags,
            });
        }

        let old_segments_lower: Vec<String> =
            old_clean.split('/').map(|s| s.to_lowercase()).collect();
        let now = Utc::now();
        let now_ms = now.timestamp_millis();
        let mut affected_notes = 0usize;
        let mut dirty = false;

        for note in &mut metadata_file.notes {
            if note.deleted_at.is_some() {
                continue;
            }
            let in_vault = normalize_privacy(&note.privacy) == "vault";
            if in_vault != vault_only {
                continue;
            }
            if note.tags.is_empty() {
                continue;
            }
            let rewritten: Vec<String> = note
                .tags
                .iter()
                .filter_map(|t| {
                    rewrite_tag_for_rename(t, &old_segments_lower, &new_clean, include_children)
                })
                .collect();
            let next_tags = normalize_tags(rewritten);
            if next_tags != note.tags {
                note.tags = next_tags;
                note.tags_initialized = true;
                note.todo_tag_initialized = true;
                let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or(now);
                affected_notes += 1;
                dirty = true;
            }
        }

        let device_id = self.local_device_id();
        let slot = if vault_only {
            &mut metadata_file.vault_pinned_tags_state
        } else {
            &mut metadata_file.pinned_tags_state
        };
        let next_pinned = normalize_pinned_tags(slot.tags.iter().filter_map(|t| {
            rewrite_tag_for_rename(t, &old_segments_lower, &new_clean, include_children)
        }));
        if next_pinned != slot.tags {
            slot.tags = next_pinned.clone();
            slot.updated_at = now_ms.max(slot.updated_at + 1);
            slot.device_id = device_id;
            dirty = true;
        }
        let final_pinned = slot.tags.clone();

        if dirty {
            self.save_metadata(&metadata_file)?;
        }
        Ok(TagMutationResult {
            affected_notes,
            pinned_tags: final_pinned,
        })
    }

    /// v4.0.1：在指定作用域全局移除印签（仅移除笔记上的印签标签，绝不删除笔记正文）。
    pub fn delete_tag(
        &self,
        tag: &str,
        include_children: bool,
        vault_only: bool,
    ) -> Result<TagMutationResult, AppError> {
        self.ensure_storage()?;
        let clean = sanitize_single_tag(tag).ok_or_else(AppError::tag_name_empty)?;
        let target_segments_lower: Vec<String> =
            clean.split('/').map(|s| s.to_lowercase()).collect();
        let mut metadata_file = self.load_metadata()?;
        let now = Utc::now();
        let now_ms = now.timestamp_millis();
        let mut affected_notes = 0usize;
        let mut dirty = false;

        for note in &mut metadata_file.notes {
            if note.deleted_at.is_some() {
                continue;
            }
            let in_vault = normalize_privacy(&note.privacy) == "vault";
            if in_vault != vault_only {
                continue;
            }
            if note.tags.is_empty() {
                continue;
            }
            let next_tags = normalize_tags(
                note.tags
                    .iter()
                    .filter(|t| {
                        !matches_tag_for_delete(t, &target_segments_lower, include_children)
                    })
                    .cloned(),
            );
            if next_tags != note.tags {
                note.tags = next_tags;
                note.tags_initialized = true;
                note.todo_tag_initialized = true;
                let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or(now);
                affected_notes += 1;
                dirty = true;
            }
        }

        let device_id = self.local_device_id();
        let slot = if vault_only {
            &mut metadata_file.vault_pinned_tags_state
        } else {
            &mut metadata_file.pinned_tags_state
        };
        let next_pinned = normalize_pinned_tags(
            slot.tags
                .iter()
                .filter(|t| !matches_tag_for_delete(t, &target_segments_lower, include_children))
                .cloned(),
        );
        if next_pinned != slot.tags {
            slot.tags = next_pinned.clone();
            slot.updated_at = now_ms.max(slot.updated_at + 1);
            slot.device_id = device_id;
            dirty = true;
        }
        let final_pinned = slot.tags.clone();

        if dirty {
            self.save_metadata(&metadata_file)?;
        }
        Ok(TagMutationResult {
            affected_notes,
            pinned_tags: final_pinned,
        })
    }

    /// 供 `FsSyncStore` 读取当前公开/暗匣置顶印签状态表。
    pub fn sync_pinned_tags(&self) -> (PinnedTagsState, PinnedTagsState) {
        match self.load_metadata() {
            Ok(meta) => (meta.pinned_tags_state, meta.vault_pinned_tags_state),
            Err(_) => (PinnedTagsState::default(), PinnedTagsState::default()),
        }
    }

    pub(crate) fn sync_apply_pinned_tags_in_memory(
        metadata_file: &mut MetadataFile,
        public_state: Option<&PinnedTagsState>,
        vault_state: Option<&PinnedTagsState>,
    ) -> bool {
        let mut changed = false;
        if let Some(incoming) = public_state {
            let mut normalized = incoming.clone();
            normalized.tags = normalize_pinned_tags(normalized.tags);
            let winner =
                PinnedTagsState::pick_winner(&metadata_file.pinned_tags_state, &normalized);
            if winner != metadata_file.pinned_tags_state {
                metadata_file.pinned_tags_state = winner;
                changed = true;
            }
        }
        if let Some(incoming) = vault_state {
            let mut normalized = incoming.clone();
            normalized.tags = normalize_pinned_tags(normalized.tags);
            let winner =
                PinnedTagsState::pick_winner(&metadata_file.vault_pinned_tags_state, &normalized);
            if winner != metadata_file.vault_pinned_tags_state {
                metadata_file.vault_pinned_tags_state = winner;
                changed = true;
            }
        }
        changed
    }

    /// 供 `FsSyncStore` 落盘对端胜出的置顶印签状态（按确定性 LWW 复核，返回是否发生实际变更）。
    pub fn sync_apply_pinned_tags(
        &self,
        public_state: Option<&PinnedTagsState>,
        vault_state: Option<&PinnedTagsState>,
    ) -> Result<bool, AppError> {
        let mut metadata_file = self.load_metadata()?;
        let changed =
            Self::sync_apply_pinned_tags_in_memory(&mut metadata_file, public_state, vault_state);
        if changed {
            self.save_metadata(&metadata_file)?;
        }
        Ok(changed)
    }

    /// v5.0.x：在调用方持有的 `MetadataFile` 上合并分类增删改 LWW 状态并安全同步磁盘目录。
    /// 返回 `(metadata_dirty, ui_visible_changed)`。
    pub(crate) fn sync_apply_categories_in_memory(
        &self,
        metadata_file: &mut MetadataFile,
        incoming: &BTreeMap<String, CategorySyncEntry>,
    ) -> Result<(bool, bool), AppError> {
        let mut meta_dirty = false;
        let mut ui_changed = false;

        // 1) 构造受保护分类集合（覆盖公开、防窥、暗匣与回收站全部笔记及其逐级祖先）。
        let mut protected: BTreeSet<String> = BTreeSet::new();
        for note in &metadata_file.notes {
            for anc in category_ancestors_inclusive(&note.category) {
                protected.insert(anc);
            }
        }

        // 2) 按确定性 LWW 合并对端合法分类状态。
        for (cat, remote_entry) in incoming {
            if !is_valid_category_path(cat) {
                continue;
            }
            match metadata_file.category_states.get(cat) {
                Some(local_entry) => {
                    let winner = CategorySyncEntry::pick_winner(local_entry, remote_entry);
                    if winner != *local_entry {
                        metadata_file.category_states.insert(cat.clone(), winner);
                        meta_dirty = true;
                    }
                }
                None => {
                    metadata_file
                        .category_states
                        .insert(cat.clone(), remote_entry.clone());
                    meta_dirty = true;
                }
            }
        }

        // 3) 祖先删除向下传播（仅影响非受保护且被更新祖先墓碑击败的子分类）。
        let snapshot: BTreeMap<String, CategorySyncEntry> = metadata_file.category_states.clone();
        for (cat, entry) in &snapshot {
            if entry.deleted || protected.contains(cat) {
                continue;
            }
            let ancestors = category_ancestors_inclusive(cat);
            let mut propagated: Option<CategorySyncEntry> = None;
            for anc in ancestors.iter().take(ancestors.len().saturating_sub(1)) {
                if let Some(anc_entry) = snapshot.get(anc) {
                    if anc_entry.deleted && CategorySyncEntry::a_wins(anc_entry, entry) {
                        propagated = match propagated {
                            Some(cur) => Some(CategorySyncEntry::pick_winner(&cur, anc_entry)),
                            None => Some(anc_entry.clone()),
                        };
                    }
                }
            }
            if let Some(winner) = propagated {
                if metadata_file.category_states.get(cat) != Some(&winner) {
                    metadata_file.category_states.insert(cat.clone(), winner);
                    meta_dirty = true;
                }
            }
        }

        let notes_dir = self.notes_dir();
        fs::create_dir_all(&notes_dir)?;
        let canon_notes = fs::canonicalize(&notes_dir).unwrap_or_else(|_| notes_dir.clone());

        // 4) 创建阶段：按路径长度升序补齐全部活跃或受笔记保护的分类目录。
        let mut to_create: Vec<String> = metadata_file
            .category_states
            .iter()
            .filter(|(cat, entry)| {
                is_valid_category_path(cat) && (!entry.deleted || protected.contains(*cat))
            })
            .map(|(cat, _)| cat.clone())
            .collect();
        to_create.sort_by_key(|c| (c.len(), c.clone()));
        for cat in to_create {
            let path = notes_dir.join(&cat);
            if !path.exists() {
                fs::create_dir_all(&path)?;
                ui_changed = true;
            }
        }

        // 5) 删除阶段：按深度与路径长度降序移除已标删且完全为空的安全目录。
        let states_final = metadata_file.category_states.clone();
        let mut to_delete: Vec<(String, CategorySyncEntry)> = states_final
            .iter()
            .filter(|(cat, entry)| {
                is_valid_category_path(cat) && entry.deleted && !protected.contains(*cat)
            })
            .map(|(cat, entry)| (cat.clone(), entry.clone()))
            .collect();
        to_delete.sort_by(|(a, _), (b, _)| {
            let da = a.split('/').count();
            let db = b.split('/').count();
            db.cmp(&da)
                .then_with(|| b.len().cmp(&a.len()))
                .then_with(|| a.cmp(b))
        });
        for (cat, delete_entry) in to_delete {
            let path = notes_dir.join(&cat);
            if !path.exists() || !path.is_dir() {
                continue;
            }
            let Ok(meta) = fs::symlink_metadata(&path) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                continue;
            }
            let canon_cat = fs::canonicalize(&path).unwrap_or_else(|_| path.clone());
            if !canon_cat.starts_with(&canon_notes) || canon_cat == canon_notes {
                continue;
            }
            if dir_is_safe_to_remove_for_sync(&path, &cat, &delete_entry, &states_final, &protected)
            {
                fs::remove_dir_all(&path)?;
                ui_changed = true;
            }
        }

        Ok((meta_dirty, ui_changed))
    }

    /// 供 `FsSyncStore` 落盘收敛后的分类目录状态（返回 UI 列表是否发生可见变更）。
    pub fn sync_apply_categories(
        &self,
        incoming: &BTreeMap<String, CategorySyncEntry>,
    ) -> Result<bool, AppError> {
        let mut metadata_file = self.load_metadata()?;
        let (meta_dirty, ui_changed) =
            self.sync_apply_categories_in_memory(&mut metadata_file, incoming)?;
        if meta_dirty {
            self.save_metadata(&metadata_file)?;
        }
        Ok(ui_changed)
    }

    /// v3.1.0 设置笔记隐私级别（"" 普通 / "masked" 防窥遮罩 / "vault" 私密暗匣）：
    /// 推进元数据 LWW 时钟，确保两端同步自动隐入暗匣或套上防窥遮罩。
    pub fn set_privacy(&self, id: &str, privacy: &str) -> Result<NoteMetadata, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let normalized = normalize_privacy(privacy);
        if note.privacy != normalized {
            let now_ms = Utc::now().timestamp_millis();
            let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
            note.privacy = normalized;
            note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
            let updated = note.clone();
            self.save_metadata(&metadata_file)?;
            return Ok(updated);
        }
        Ok(note.clone())
    }

    /// v1.3.0 回收站：列出软删除笔记。正文、图片、分类全部保留在原地，
    /// 因此同步快照仍能扫到它们，两端回收站内容天然一致。
    pub fn list_trash_notes(&self) -> Result<Vec<NoteMetadata>, AppError> {
        self.ensure_storage()?;
        let mut metadata = self.load_metadata()?.notes;
        metadata.retain(|note| {
            note.deleted_at.is_some()
                && self
                    .note_path_in_category(&note.file_name, &note.category)
                    .exists()
        });
        metadata.sort_by_key(|note| std::cmp::Reverse(note.deleted_at.unwrap_or(0)));
        Ok(metadata)
    }

    /// v1.3.0 软删除：只打标记并推进 LWW 时钟，绝不碰正文与图片。
    /// 同步层通过 `NoteSyncMeta.deleted_at` + `meta_updated_at` 把状态传到对端。
    pub fn soft_delete_note(&self, id: &str) -> Result<(), AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let now_ms = Utc::now().timestamp_millis();
        // 时钟必须严格大于既有 updatedAt，否则 LWW 无法判定这次删除胜过旧状态。
        let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
        note.deleted_at = Some(clock_ms);
        note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
        self.save_metadata(&metadata_file)?;
        Ok(())
    }

    /// v1.3.0 恢复：清标记并推进时钟，作为一次普通元数据变更同步给对端。
    pub fn restore_note(&self, id: &str) -> Result<(), AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let now_ms = Utc::now().timestamp_millis();
        let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
        note.deleted_at = None;
        note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
        self.save_metadata(&metadata_file)?;
        Ok(())
    }

    pub fn read_note(&self, id: &str) -> Result<Note, AppError> {
        let metadata_file = self.ensure_storage_and_load_metadata()?;
        let metadata = metadata_file
            .notes
            .into_iter()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let content = fs::read_to_string(
            self.note_path_in_category(&metadata.file_name, &metadata.category),
        )?;
        let mut tags = if !metadata.tags_initialized && metadata.tags.is_empty() {
            extract_inline_tags(&content)
        } else {
            metadata.tags
        };
        if !metadata.todo_tag_initialized {
            let stats = extract_checklist_stats(&content, &metadata.kind);
            let inline_has_todo = extract_inline_tags(&content)
                .iter()
                .any(|t| t == AUTO_TODO_TAG);
            if stats.has_unchecked() && !tags.iter().any(|t| t == AUTO_TODO_TAG) {
                tags.push(AUTO_TODO_TAG.to_string());
                tags = normalize_tags(tags);
            } else if stats.all_completed() && !inline_has_todo {
                tags.retain(|t| t != AUTO_TODO_TAG);
            }
        }
        Ok(Note {
            id: metadata.id,
            title: metadata.title,
            file_name: metadata.file_name,
            category: metadata.category,
            created_at: metadata.created_at,
            updated_at: metadata.updated_at,
            word_count: metadata.word_count,
            content,
            kind: metadata.kind,
            pinned: metadata.pinned,
            tags,
            privacy: normalize_privacy(&metadata.privacy),
        })
    }

    pub fn create_note(&self, request: SaveNoteRequest) -> Result<Note, AppError> {
        let mut metadata_file = self.ensure_storage_and_load_metadata()?;
        let id = Uuid::new_v4().to_string();
        let now = Utc::now();
        let file_name = self.file_name_for(&id, &request.title);
        let word_count = count_words(&request.content);
        let category = request.category.clone();
        let note_path = self.note_path_in_category(&file_name, &category);
        if let Some(parent) = note_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let normalized_kind = normalize_kind(&request.kind);
        let initial_tags = extract_initial_tags(&request.content, &normalized_kind);
        let (cover_image, cover_is_leading) = extract_cover_meta(&request.content, &request.title);
        let metadata = NoteMetadata {
            id: id.clone(),
            title: request.title,
            file_name: file_name.clone(),
            category: category.clone(),
            created_at: now,
            updated_at: now,
            word_count,
            preview: preview(&request.content),
            kind: normalized_kind,
            deleted_at: None,
            pinned: false,
            cover_image,
            cover_is_leading,
            tags: initial_tags.clone(),
            tags_initialized: true,
            todo_tag_initialized: true,
            media_meta_initialized: true,
            has_audio: extract_has_audio(&request.content),
            privacy: String::new(),
        };

        fs::write(&note_path, &request.content)?;
        invalidate_file_hash(&note_path);
        metadata_file.notes.push(metadata.clone());
        if !category.is_empty() {
            let device_id = self.local_device_id();
            record_category_active_in_memory(
                &mut metadata_file,
                &category,
                now.timestamp_millis(),
                &device_id,
            );
        }
        self.save_metadata(&metadata_file)?;

        Ok(Note {
            id,
            title: metadata.title,
            file_name,
            category,
            created_at: now,
            updated_at: now,
            word_count,
            content: request.content,
            kind: metadata.kind.clone(),
            pinned: false,
            tags: initial_tags,
            privacy: String::new(),
        })
    }

    pub fn update_note(&self, id: &str, request: SaveNoteRequest) -> Result<Note, AppError> {
        let mut metadata_file = self.ensure_storage_and_load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;

        let old_file_name = note.file_name.clone();
        let old_category = note.category.clone();
        let old_kind = note.kind.clone();
        let was_todo_initialized = note.todo_tag_initialized;
        let old_path = self.note_path_in_category(&old_file_name, &old_category);
        let old_content = fs::read_to_string(&old_path).unwrap_or_default();
        let prev_inline_tags = extract_inline_tags(&old_content);
        let next_inline_tags = extract_inline_tags(&request.content);
        let next_kind = if !request.kind.is_empty() {
            normalize_kind(&request.kind)
        } else {
            old_kind.clone()
        };
        let prev_checklist = extract_checklist_stats(&old_content, &old_kind);
        let next_checklist = extract_checklist_stats(&request.content, &next_kind);

        let new_file_name = self.file_name_for(id, &request.title);
        let new_category = request.category.clone();
        // 与 set_tags/toggle_pin/set_privacy 一致采用单调 LWW 时钟，防止 PC 与手机存在数秒时钟偏差时
        // 后编辑一端的 updated_at 反而落后于旧版，导致同步元数据回退或被对端误判为旧回声。
        let now_ms = Utc::now().timestamp_millis();
        let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
        let now = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
        let word_count = count_words(&request.content);

        let new_path = self.note_path_in_category(&new_file_name, &new_category);
        if let Some(parent) = new_path.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::write(&new_path, &request.content)?;
        invalidate_file_hash(&new_path);
        let replaced_path =
            (old_file_name != new_file_name || old_category != new_category).then_some(old_path);

        note.title = request.title;
        note.file_name = new_file_name.clone();
        note.category = new_category.clone();
        note.updated_at = now;
        note.word_count = word_count;
        note.preview = preview(&request.content);
        let (next_cover, next_cover_is_leading) = extract_cover_meta(&request.content, &note.title);
        note.cover_image = next_cover;
        note.cover_is_leading = next_cover_is_leading;
        note.has_audio = extract_has_audio(&request.content);
        let merged_inline =
            merge_manual_and_inline_tags(&note.tags, &prev_inline_tags, &next_inline_tags);
        note.tags = reconcile_todo_tag(
            merged_inline,
            prev_checklist,
            next_checklist,
            &next_inline_tags,
            was_todo_initialized,
        );
        note.tags_initialized = true;
        note.todo_tag_initialized = true;
        note.media_meta_initialized = true;
        // 旧前端不传 kind（空串），此时保持原类型，避免把普通笔记降级成 Markdown。
        note.kind = next_kind;

        let result = Note {
            id: note.id.clone(),
            title: note.title.clone(),
            file_name: note.file_name.clone(),
            category: new_category,
            created_at: note.created_at,
            updated_at: note.updated_at,
            word_count: note.word_count,
            content: request.content,
            kind: note.kind.clone(),
            pinned: note.pinned,
            tags: note.tags.clone(),
            privacy: normalize_privacy(&note.privacy),
        };

        self.save_metadata(&metadata_file)?;

        // A title/category change replaces the storage path; it is not a user
        // deletion. The new file and metadata are already durable, so cleanup
        // of the stale copy must not turn a successful save into "保存失败".
        // Canonical comparison also prevents a case-only rename on Windows
        // from deleting the newly written file through its old spelling.
        if let Some(old_path) = replaced_path {
            if old_path.exists() && !paths_refer_to_same_entry(&old_path, &new_path) {
                let _ = recycle_path(&old_path);
                invalidate_file_hash(&old_path);
            }
        }
        Ok(result)
    }

    pub fn delete_note(&self, id: &str) -> Result<(), AppError> {
        let mut metadata_file = self.ensure_storage_and_load_metadata()?;
        let index = metadata_file
            .notes
            .iter()
            .position(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;
        let metadata = metadata_file.notes.remove(index);
        let path = self.note_path_in_category(&metadata.file_name, &metadata.category);
        if path.exists() {
            recycle_path(&path)?;
            invalidate_file_hash(&path);
        }
        self.save_metadata(&metadata_file)?;
        let _ = self.delete_note_images(id);
        let _ = self.snapshot_store().delete_note_snapshots(id);
        Ok(())
    }

    /// v5.0 全文索引检索（结构化查询 + 字段加权 BM25 + 严格隐私隔离）。
    pub fn search_notes_v2(&self, query: &SearchQuery) -> Result<Vec<NoteSearchHitV2>, AppError> {
        execute_search(self, query)
    }

    /// v5.0 解析混写检索表达式并执行检索。
    pub fn search_notes_parsed(
        &self,
        raw_query: &str,
        scope: SearchScope,
    ) -> Result<Vec<NoteSearchHitV2>, AppError> {
        let query = parse_search_query(raw_query, scope);
        execute_search(self, &query)
    }

    /// v1.5.3 全文检索（v5.0 起底层委托给 CJK 倒排索引 + BM25 引擎，100% 保留兼容签名与隐私语义）。
    pub fn search_notes(&self, query: &str) -> Result<Vec<NoteSearchHit>, AppError> {
        let hits = self.search_notes_parsed(query, SearchScope::Public)?;
        Ok(hits
            .into_iter()
            .map(|h| NoteSearchHit {
                id: h.id,
                snippet: h.snippet,
                score: h.score,
            })
            .collect())
    }

    /// v1.5.3 回收站批量彻底删除：一次读盘写盘移除多篇笔记，返回实际彻底删除的笔记 ID 列表。
    pub fn delete_notes_batch(&self, ids: &[String]) -> Result<Vec<String>, AppError> {
        self.ensure_storage()?;
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        let target: std::collections::HashSet<&str> = ids.iter().map(String::as_str).collect();
        let mut metadata_file = self.load_metadata()?;
        let mut removed = Vec::new();
        let mut kept = Vec::with_capacity(metadata_file.notes.len());
        for note in metadata_file.notes.drain(..) {
            if target.contains(note.id.as_str()) {
                removed.push(note);
            } else {
                kept.push(note);
            }
        }
        if removed.is_empty() {
            return Ok(Vec::new());
        }
        metadata_file.notes = kept;
        let mut purged_ids = Vec::with_capacity(removed.len());
        for note in removed {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if path.exists() {
                let _ = recycle_path(&path);
            }
            let _ = self.delete_note_images(&note.id);
            let _ = self.snapshot_store().delete_note_snapshots(&note.id);
            purged_ids.push(note.id);
        }
        self.save_metadata(&metadata_file)?;
        Ok(purged_ids)
    }

    /// v1.5.3 一键清空回收站：物理彻底删除全部处于软删除状态的笔记，返回被删除的笔记 ID 列表。
    pub fn empty_trash(&self) -> Result<Vec<String>, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let mut removed = Vec::new();
        let mut kept = Vec::with_capacity(metadata_file.notes.len());
        for note in metadata_file.notes.drain(..) {
            if note.deleted_at.is_some() {
                removed.push(note);
            } else {
                kept.push(note);
            }
        }
        if removed.is_empty() {
            return Ok(Vec::new());
        }
        metadata_file.notes = kept;
        let mut purged_ids = Vec::with_capacity(removed.len());
        for note in removed {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if path.exists() {
                let _ = recycle_path(&path);
            }
            let _ = self.delete_note_images(&note.id);
            let _ = self.snapshot_store().delete_note_snapshots(&note.id);
            purged_ids.push(note.id);
        }
        self.save_metadata(&metadata_file)?;
        Ok(purged_ids)
    }

    /// v1.5.3 回收站批量恢复：一次推进全部目标笔记 LWW 时钟并清除 deletedAt。
    pub fn restore_notes_batch(&self, ids: &[String]) -> Result<usize, AppError> {
        self.ensure_storage()?;
        if ids.is_empty() {
            return Ok(0);
        }
        let target: std::collections::HashSet<&str> = ids.iter().map(String::as_str).collect();
        let mut metadata_file = self.load_metadata()?;
        let now_ms = Utc::now().timestamp_millis();
        let mut count = 0usize;
        for note in metadata_file.notes.iter_mut() {
            if target.contains(note.id.as_str()) && note.deleted_at.is_some() {
                let clock_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                note.deleted_at = None;
                note.updated_at = Self::ms_to_datetime(clock_ms).unwrap_or_else(Utc::now);
                count += 1;
            }
        }
        if count > 0 {
            self.save_metadata(&metadata_file)?;
        }
        Ok(count)
    }

    // ===== 同步桥接（v1.2.7）=====
    // 同步引擎原先使用 data_dir/sync/docs/<id>.md 作为正文副本，但 UI 读的是
    // notes/ + metadata.json。两套数据从未联动，导致 state.docs 恒为空、
    // 每轮 diff 全 0（「同步成功」却一条笔记也不传）。这里把正文读写直接
    // 接到 NoteStore 的主存储，让同步与 UI 始终看到同一份数据。
    // 刻意不调用 ensure_storage()：它会读写 config.json 并可能触发目录迁移，
    // 同步后台每 12s 一轮，不应产生这类副作用。

    /// 列出磁盘上真实存在的笔记 (doc_id, 正文)，供单测与兼容调用使用。
    #[cfg(test)]
    pub(crate) fn sync_snapshot(&self) -> Result<Vec<(String, String)>, AppError> {
        let metadata = self.load_metadata()?;
        let mut out = Vec::with_capacity(metadata.notes.len());
        for note in metadata.notes {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if let Ok(content) = fs::read_to_string(&path) {
                out.push((note.id, content));
            }
        }
        Ok(out)
    }

    /// 单遍收集同步对账所需的全部磁盘状态：仅解析一次 `metadata.json`，
    /// 按 `(len, mtime_ns)` 缓存流式计算 `.md` 内容 SHA-256，不把全部正文同时驻留内存。
    pub(crate) fn sync_state_inputs(&self) -> Result<SyncStateInputs, AppError> {
        let metadata = self.load_metadata()?;
        let mut entries = Vec::with_capacity(metadata.notes.len());
        for note in metadata.notes {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            let Ok((content_hash, _)) = sha256_file_cached(&path) else {
                continue;
            };
            entries.push(SyncDiskEntry {
                id: note.id,
                content_hash,
                meta_updated_at: note.updated_at.timestamp_millis(),
                meta_category_hash: crate::data::model::category_fingerprint(&note.category),
            });
        }
        let mut categories = metadata.category_states;
        let notes_dir = self.notes_dir();
        if notes_dir.exists() {
            let mut disk_dirs = Vec::new();
            if collect_category_dirs(&notes_dir, "", &mut disk_dirs).is_ok() {
                for dir in disk_dirs {
                    if is_valid_category_path(&dir) {
                        // 存量未记录过的磁盘目录统一使用静态基线 updated_at = 1，
                        // 绝不使用 Utc::now()，避免旧端目录在同步时击败对端的真实删除墓碑。
                        categories.entry(dir).or_insert(CategorySyncEntry {
                            deleted: false,
                            updated_at: 1,
                            device_id: String::new(),
                        });
                    }
                }
            }
        }
        Ok(SyncStateInputs {
            entries,
            public_pinned_tags: metadata.pinned_tags_state,
            vault_pinned_tags: metadata.vault_pinned_tags_state,
            categories,
        })
    }

    /// 读取单篇正文；笔记不存在时返回 None（区别于读取失败）。
    pub(crate) fn sync_read(&self, id: &str) -> Result<Option<String>, AppError> {
        let metadata = self.load_metadata()?;
        let Some(note) = metadata.notes.into_iter().find(|n| n.id == id) else {
            return Ok(None);
        };
        let path = self.note_path_in_category(&note.file_name, &note.category);
        if !path.exists() {
            return Ok(None);
        }
        Ok(Some(fs::read_to_string(&path)?))
    }

    /// 把同步合并结果写回用户真正看到的笔记（无元数据的旧路径）。
    /// 保留给本地测试与 v1.2.8 兼容调用；正式同步走 `sync_write_with_meta`。
    pub(crate) fn sync_write(&self, id: &str, content: &str) -> Result<(), AppError> {
        self.sync_write_with_meta(id, content, None).map(|_| ())
    }

    /// v1.2.9：带元数据写回。
    ///
    /// `meta` 是引擎按字段级 LWW 裁决出的**胜者**（两端算出的结果相同），
    /// 因此这里直接采用它的标题 / 创建时间 / 类型 / LWW 时钟，不再从正文
    /// 首行猜标题，更不会写死「同步笔记」。
    ///
    /// 两个关键点：
    /// - `updated_at` 绝不能设成 `Utc::now()`：那会让 LWW 时钟被「最后同步
    ///   的一端」不断刷新，两端又开始互顶。同步落盘只采用胜者自带的时钟。
    /// - v1.3.0：采用胜者 `category` 时**同步搬文件**到新分类目录。
    ///   旧版刻意不改分类，导致 PC 上真实存在的多级分类永远同步不到手机，
    ///   手机端只能看到一堆平铺笔记。
    pub(crate) fn sync_write_with_meta(
        &self,
        id: &str,
        content: &str,
        meta: Option<&NoteSyncMeta>,
    ) -> Result<bool, AppError> {
        let mut metadata_file = self.load_metadata()?;
        let (meta_dirty, ui_changed) =
            self.sync_apply_write_in_memory(&mut metadata_file, id, content, meta)?;
        if meta_dirty || ui_changed {
            self.save_metadata(&metadata_file)?;
        }
        Ok(ui_changed)
    }

    /// 在调用方持有的 `MetadataFile` 上执行单篇同步写盘（正文原子写盘 + 内存元数据更新），
    /// 返回 `(metadata_dirty, ui_visible_changed)`，供批量 `commit_merge` 末尾合并写一次 `metadata.json`。
    pub(crate) fn sync_apply_write_in_memory(
        &self,
        metadata_file: &mut MetadataFile,
        id: &str,
        content: &str,
        meta: Option<&NoteSyncMeta>,
    ) -> Result<(bool, bool), AppError> {
        let notes_dir = self.notes_dir();
        fs::create_dir_all(&notes_dir)?;
        let now = Utc::now();
        let plain = sync_plain_text(content);
        let winner = meta.filter(|m| m.updated_at > 0);

        let mut dirty_metadata = false;
        let mut ui_meta_changed = false;
        let path = if let Some(note) = metadata_file.notes.iter_mut().find(|n| n.id == id) {
            // 分类决定文件所在子目录，必须在改任何元数据前按原值定路径。
            let mut path = self.note_path_in_category(&note.file_name, &note.category);
            let new_word_count = count_words(content);
            let new_preview: String = plain.chars().take(80).collect();
            let effective_title = winner
                .map(|m| Self::fallback_title(m.title.trim(), &plain))
                .unwrap_or_else(|| note.title.clone());
            let (new_cover, new_cover_is_leading) = extract_cover_meta(content, &effective_title);
            let new_has_audio = extract_has_audio(content);
            if note.word_count != new_word_count {
                note.word_count = new_word_count;
                dirty_metadata = true;
                ui_meta_changed = true;
            }
            if note.preview != new_preview {
                note.preview = new_preview;
                dirty_metadata = true;
                ui_meta_changed = true;
            }
            if note.cover_image != new_cover || note.cover_is_leading != new_cover_is_leading {
                note.cover_image = new_cover;
                note.cover_is_leading = new_cover_is_leading;
                dirty_metadata = true;
                ui_meta_changed = true;
            }
            if note.has_audio != new_has_audio {
                note.has_audio = new_has_audio;
                dirty_metadata = true;
                ui_meta_changed = true;
            }
            if !note.media_meta_initialized {
                note.media_meta_initialized = true;
                dirty_metadata = true;
            }

            if let Some(m) = winner {
                let title = Self::fallback_title(m.title.trim(), &plain);
                let kind = normalize_kind(&m.kind);
                let created = Self::ms_to_datetime(m.created_at).unwrap_or(note.created_at);
                let updated = Self::ms_to_datetime(m.updated_at).unwrap_or(note.updated_at);
                if note.title != title {
                    note.title = title;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                if note.kind != kind {
                    note.kind = kind;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                if note.created_at != created {
                    note.created_at = created;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                if note.updated_at != updated {
                    note.updated_at = updated;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                // v1.3.0：回收站状态随字段级 LWW 一起同步，胜者时钟即删除/恢复时钟。
                let deleted_at = (m.deleted_at > 0).then_some(m.deleted_at);
                if note.deleted_at != deleted_at {
                    note.deleted_at = deleted_at;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                // v1.6.0：置顶状态随字段级 LWW 一起同步。
                if note.pinned != m.pinned {
                    note.pinned = m.pinned;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                // v1.9.1：印签（标签）随字段级 LWW 完整同步，尊重显式清空（不再把空集合重新复活为正文旧标签）。
                let synced_tags = normalize_tags(m.tags.clone());
                if note.tags != synced_tags || !note.tags_initialized || !note.todo_tag_initialized
                {
                    if note.tags != synced_tags {
                        ui_meta_changed = true;
                    }
                    note.tags = synced_tags;
                    note.tags_initialized = true;
                    note.todo_tag_initialized = true;
                    dirty_metadata = true;
                }
                // v3.1.0：隐私级别（普通 / 防窥遮罩 / 私密暗匣）随字段级 LWW 跨端同步。
                let synced_privacy = normalize_privacy(&m.privacy);
                if note.privacy != synced_privacy {
                    note.privacy = synced_privacy;
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
                // v1.3.0：分类跨端同步。只改 metadata 不搬文件会让下一篇正文
                // 读不到，因此这里把正文从旧目录迁到胜者分类对应目录。
                if note.category != m.category {
                    let old_path = path.clone();
                    let new_path = self.note_path_in_category(&note.file_name, &m.category);
                    if let Some(parent) = new_path.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    if old_path != new_path && old_path.exists() {
                        if new_path.exists() {
                            let _ = fs::remove_file(&new_path);
                        }
                        if fs::rename(&old_path, &new_path).is_err() {
                            // 跨设备/占用导致 rename 失败时退回复制 + 删除。
                            if fs::copy(&old_path, &new_path).is_ok() {
                                let _ = fs::remove_file(&old_path);
                            }
                        }
                        invalidate_file_hash(&old_path);
                        invalidate_file_hash(&new_path);
                    }
                    path = new_path;
                    note.category = m.category.clone();
                    dirty_metadata = true;
                    ui_meta_changed = true;
                }
            } else if note.title.contains('<')
                || note.title.contains("![](")
                || note.title.trim().is_empty()
            {
                // 旧端 / 无元数据：只自愈历史脏标题，不推进 LWW 时钟。
                note.title = Self::fallback_title("", &plain);
                dirty_metadata = true;
                ui_meta_changed = true;
            }
            path
        } else {
            let title = winner
                .map(|m| Self::fallback_title(m.title.trim(), &plain))
                .unwrap_or_else(|| Self::fallback_title("", &plain));
            let file_name = format!("{id}.md");
            // v1.3.0：新建笔记也要带着胜者分类，否则手机新建的分类笔记
            // 同步到 PC 后会落到「未分类」。
            let category = winner.map(|m| m.category.clone()).unwrap_or_default();
            let created = winner
                .and_then(|m| Self::ms_to_datetime(m.created_at))
                .unwrap_or(now);
            let updated = winner
                .and_then(|m| Self::ms_to_datetime(m.updated_at))
                .unwrap_or(now);
            let synced_kind = winner
                .map(|m| normalize_kind(&m.kind))
                .unwrap_or_else(|| "markdown".to_string());
            let (cover_image, cover_is_leading) = extract_cover_meta(content, &title);
            metadata_file.notes.push(NoteMetadata {
                id: id.to_string(),
                title,
                file_name: file_name.clone(),
                category: category.clone(),
                created_at: created,
                updated_at: updated,
                word_count: count_words(content),
                preview: plain.chars().take(80).collect(),
                kind: synced_kind.clone(),
                deleted_at: winner.and_then(|m| (m.deleted_at > 0).then_some(m.deleted_at)),
                pinned: winner.map(|m| m.pinned).unwrap_or(false),
                cover_image,
                cover_is_leading,
                tags: winner
                    .map(|m| normalize_tags(m.tags.clone()))
                    .unwrap_or_else(|| extract_initial_tags(content, &synced_kind)),
                tags_initialized: true,
                todo_tag_initialized: true,
                media_meta_initialized: true,
                has_audio: extract_has_audio(content),
                privacy: winner
                    .map(|m| normalize_privacy(&m.privacy))
                    .unwrap_or_default(),
            });
            dirty_metadata = true;
            ui_meta_changed = true;
            self.note_path_in_category(&file_name, &category)
        };
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        // 无变化时不写盘、不触发 notes-changed，避免后台同步刷新 UI。
        // **文件不存在必须视为有变化**：空正文的新笔记也必须真实创建正文文件。
        let file_exists = path.exists();
        let old_content = if file_exists {
            fs::read_to_string(&path).unwrap_or_default()
        } else {
            String::new()
        };
        let body_changed = !file_exists || old_content != content;
        if body_changed {
            // 原子替换：使用独立唯一临时文件，避免同步后台与编辑器同写时互相踩踏。
            let file_name = path
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("note.md");
            let tmp = path.with_file_name(format!(
                ".{file_name}.{}.{}.tmp",
                std::process::id(),
                Uuid::new_v4().simple()
            ));
            if let Err(err) = fs::write(&tmp, content).and_then(|_| fs::rename(&tmp, &path)) {
                let _ = fs::remove_file(&tmp);
                return Err(err.into());
            }
            invalidate_file_hash(&path);
        }
        mark_dirty_doc(&self.data_dir, id);
        Ok((dirty_metadata, ui_meta_changed || body_changed))
    }

    /// 同步侧读取完整元数据（含 LWW 时钟）。
    pub(crate) fn sync_get_meta(&self, id: &str) -> NoteSyncMeta {
        self.load_metadata()
            .ok()
            .and_then(|m| m.notes.into_iter().find(|n| n.id == id))
            .map(|n| NoteSyncMeta {
                title: n.title,
                category: n.category,
                created_at: n.created_at.timestamp_millis(),
                updated_at: n.updated_at.timestamp_millis(),
                kind: normalize_kind(&n.kind),
                deleted_at: n.deleted_at.unwrap_or(0),
                pinned: n.pinned,
                tags: n.tags,
                privacy: normalize_privacy(&n.privacy),
            })
            .unwrap_or_default()
    }

    /// 标题兜底：优先用同步带来的真实标题，其次正文首行，最后「未命名笔记」。
    /// 不再使用固定的「同步笔记」——那正是用户反馈的问题。
    fn fallback_title(candidate: &str, plain: &str) -> String {
        if !candidate.is_empty() {
            return candidate.chars().take(60).collect();
        }
        let first = plain
            .lines()
            .map(str::trim)
            .find(|line| !line.is_empty())
            .unwrap_or("");
        let title: String = first.chars().take(60).collect();
        if title.is_empty() {
            "未命名笔记".to_string()
        } else {
            title
        }
    }

    fn ms_to_datetime(ms: i64) -> Option<DateTime<Utc>> {
        if ms <= 0 {
            return None;
        }
        Utc.timestamp_millis_opt(ms).single()
    }

    /// 同步层读取笔记类型。历史 metadata 缺字段时按 Markdown 处理。
    pub(crate) fn sync_get_kind(&self, id: &str) -> String {
        self.load_metadata()
            .ok()
            .and_then(|m| m.notes.into_iter().find(|n| n.id == id).map(|n| n.kind))
            .filter(|k| !k.is_empty())
            .unwrap_or_else(|| "markdown".to_string())
    }

    /// 同步落盘后写入对端声明的类型。空值表示旧版对端，不覆盖本机已有类型。
    pub(crate) fn sync_set_kind(&self, id: &str, kind: &str) -> Result<(), AppError> {
        if kind.is_empty() {
            return Ok(());
        }
        let normalized = normalize_kind(kind);
        let mut metadata_file = self.load_metadata()?;
        if let Some(note) = metadata_file.notes.iter_mut().find(|n| n.id == id) {
            if note.kind != normalized {
                note.kind = normalized;
                self.save_metadata(&metadata_file)?;
            }
        }
        Ok(())
    }

    /// 磁盘上真实存在的笔记 id（只判断文件存在，不读取内容）。
    /// 供同步自愈使用：文件被其他进程短暂占用而读失败时，不应被误判为「已删除」。
    pub(crate) fn sync_doc_ids(&self) -> Result<Vec<String>, AppError> {
        let metadata = self.load_metadata()?;
        Ok(metadata
            .notes
            .into_iter()
            .filter(|note| {
                self.note_path_in_category(&note.file_name, &note.category)
                    .exists()
            })
            .map(|note| note.id)
            .collect())
    }

    /// 同步侧物理删除：不进回收站（删除由墓碑机制负责传播），同时移除元数据与图片目录。
    /// 返回 `Ok(true)` 表示本机确实移除了该笔记，`Ok(false)` 表示本机原本就已不存在。
    pub(crate) fn sync_delete(&self, id: &str) -> Result<bool, AppError> {
        let mut metadata_file = self.load_metadata()?;
        let removed = self.sync_apply_delete_in_memory(&mut metadata_file, id)?;
        if removed {
            self.save_metadata(&metadata_file)?;
        }
        Ok(removed)
    }

    pub(crate) fn sync_apply_delete_in_memory(
        &self,
        metadata_file: &mut MetadataFile,
        id: &str,
    ) -> Result<bool, AppError> {
        let Some(index) = metadata_file.notes.iter().position(|n| n.id == id) else {
            return Ok(false);
        };
        let note = metadata_file.notes.remove(index);
        let path = self.note_path_in_category(&note.file_name, &note.category);
        if path.exists() {
            fs::remove_file(&path)?;
            invalidate_file_hash(&path);
        }
        let _ = self.delete_note_images(id);
        mark_dirty_doc(&self.data_dir, id);
        Ok(true)
    }

    // ===== 数据层附件能力（attachments/ 独立文件 + content hash 判重）=====
    // 旧的 images/{note_id}/ 逻辑完整保留以兼容历史数据与前端现有调用，
    // 新能力供后续图片编辑器与局域网增量同步使用。

    /// 取数据层附件存储（路径与本 NoteStore 的数据目录一致）。
    pub fn attachment_store(&self) -> AttachmentStore {
        AttachmentStore::new(self.data_dir.clone())
    }

    /// 保存独立附件到 attachments/，返回正文引用 `/attachments/<sha256>.<ext>`。
    /// 相同字节只落一份文件，同步时可按 content_hash 增量判重。
    pub fn save_attachment(&self, data: &[u8], extension: &str) -> Result<String, AppError> {
        self.ensure_storage()?;
        const ALLOWED_EXTENSIONS: &[&str] = &["png", "jpg", "jpeg", "gif", "webp", "bmp", "svg"];
        let ext = extension.to_ascii_lowercase();
        if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
            return Err(AppError::new(
                "unsupportedImageFormat",
                format!("不支持的图片格式: {ext}"),
            ));
        }
        self.attachment_store()
            .put(data, &ext)
            .map_err(|error| AppError::new("attachmentSaveFailed", error.message))
    }

    /// 读取附件字节（拒绝路径穿越）。
    pub fn get_attachment(&self, reference: &str) -> Result<Vec<u8>, AppError> {
        self.attachment_store()
            .get(reference)
            .map_err(|error| AppError::new("attachmentReadFailed", error.message))
    }

    /// 编辑前保存原图到 attachments/originals/，返回文件路径。
    pub fn save_original_image(&self, name: &str, data: &[u8]) -> Result<String, AppError> {
        self.attachment_store()
            .save_original(name, data)
            .map(|path| path.to_string_lossy().to_string())
            .map_err(|error| AppError::new("originalSaveFailed", error.message))
    }

    /// 恢复原图字节（"恢复原图"入口）。
    pub fn restore_original_image(&self, name: &str) -> Result<Vec<u8>, AppError> {
        self.attachment_store()
            .restore_original(name)
            .map_err(|error| AppError::new("originalReadFailed", error.message))
    }

    /// 保存矢量标注 sidecar JSON 至 `attachments/annotations/`（不参与局域网同步）。
    pub fn save_image_annotations(&self, name: &str, json: &str) -> Result<String, AppError> {
        self.attachment_store()
            .save_annotations(name, json)
            .map(|path| path.to_string_lossy().to_string())
            .map_err(|error| AppError::new("annotationSaveFailed", error.message))
    }

    /// 读取矢量标注 sidecar JSON，不存在返回 `Ok(None)`。
    pub fn load_image_annotations(&self, name: &str) -> Result<Option<String>, AppError> {
        self.attachment_store()
            .load_annotations(name)
            .map_err(|error| AppError::new("annotationReadFailed", error.message))
    }

    /// 删除矢量标注 sidecar JSON。
    pub fn delete_image_annotations(&self, name: &str) -> Result<bool, AppError> {
        self.attachment_store()
            .delete_annotations(name)
            .map_err(|error| AppError::new("annotationDeleteFailed", error.message))
    }

    /// 兼容旧数据的图片引用迁移：
    /// 1. `<img src="images/_shared/...">` → `![](images/_shared/...)`（旧版 HTML 图片）；
    /// 2. 内联 `data:image/...;base64` → 内容哈希命名的独立附件短引用。
    /// 两步都是幂等纯转换，两端各自迁移后正文一致，不会制造同步冲突。
    pub fn migrate_note_images(&self, id: &str) -> Result<Note, AppError> {
        let note = self.read_note(id)?;
        self.migrate_note_images_from_note(note)
    }

    /// 复用已读取的 `Note` 执行幂等图片引用迁移，避免 `notes_get` 二次读盘与多次解析 `metadata.json`。
    pub fn migrate_note_images_from_note(&self, note: Note) -> Result<Note, AppError> {
        // v1.2.8：普通笔记的正文就是富文本 HTML 片段，`<p>/<img>/<audio>`
        // 是内容而不是需要清理的编辑器残留。绝不能走 Markdown 化迁移，
        // 否则用户打开一次笔记，内联图片和排版就被改坏并写回磁盘。
        if note.kind == "plain" {
            return Ok(note);
        }
        let without_html_tags = migrate_html_image_tags(&note.content);
        let without_html = cleanup_html_markup(&without_html_tags);
        let isolated = isolate_markdown_images(&without_html);
        let migrated = self
            .attachment_store()
            .migrate_base64_refs(&isolated)
            .map_err(|error| AppError::new("imageMigrationFailed", error.message))?;
        // 最终输出统一规范化空行，保证整条迁移链幂等：第二次读不会再写盘，
        // 两端各自迁移后正文完全一致，不制造同步冲突。
        let normalized = normalize_blank_lines(&migrated);
        if normalized == note.content {
            return Ok(note);
        }
        let id = note.id.clone();
        self.update_note(
            &id,
            SaveNoteRequest {
                kind: note.kind,
                title: note.title,
                content: normalized,
                category: note.category,
            },
        )
    }

    pub fn images_dir(&self, note_id: &str) -> PathBuf {
        self.data_dir.join("images").join(note_id)
    }

    /// 录音文件按笔记分组，与 images/ 并列：正文只引用 `audio/<note_id>/...`，
    /// 字节由 v1.2.8 附件同步通道跨端补齐（安全路径白名单已放行 audio/）。
    pub fn audio_dir(&self, note_id: &str) -> PathBuf {
        self.data_dir.join("audio").join(note_id)
    }

    /// 保存一段录音字节，返回正文可引用的相对路径。
    pub fn save_audio(
        &self,
        note_id: &str,
        data: &[u8],
        extension: &str,
    ) -> Result<String, AppError> {
        self.ensure_storage()?;
        self.find_metadata(note_id)?;
        // note_id 会拼进路径，来自前端不可信；只接受 UUID/字母数字，杜绝穿越。
        if note_id.is_empty()
            || note_id.len() > 200
            || !note_id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(AppError::new("invalidNoteId", "非法笔记 ID"));
        }
        const ALLOWED_EXTENSIONS: &[&str] = &[
            "webm", "m4a", "mp3", "wav", "ogg", "oga", "opus", "aac", "3gp", "amr", "mp4",
        ];
        let ext = extension.to_ascii_lowercase();
        if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
            return Err(AppError::new(
                "unsupportedAudioFormat",
                format!("不支持的音频格式: {ext}"),
            ));
        }
        let dir = self.audio_dir(note_id);
        fs::create_dir_all(&dir)?;
        let file_name = format!("{}.{}", Uuid::new_v4(), ext);
        fs::write(dir.join(&file_name), data)?;
        Ok(format!("audio/{note_id}/{file_name}"))
    }

    /// 从本地文件路径直拷录音到 `audio/<note_id>/`，避免整文件读入内存。
    pub fn save_audio_from_path(
        &self,
        note_id: &str,
        source_path: &Path,
        extension: &str,
    ) -> Result<String, AppError> {
        let metadata_file = self.ensure_storage_and_load_metadata()?;
        if !metadata_file.notes.iter().any(|note| note.id == note_id) {
            return Err(AppError::note_not_found(note_id));
        }
        if note_id.is_empty()
            || note_id.len() > 200
            || !note_id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(AppError::new("invalidNoteId", "非法笔记 ID"));
        }
        const ALLOWED_EXTENSIONS: &[&str] = &[
            "webm", "m4a", "mp3", "wav", "ogg", "oga", "opus", "aac", "3gp", "amr", "mp4",
        ];
        let ext = extension.to_ascii_lowercase();
        if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
            return Err(AppError::new(
                "unsupportedAudioFormat",
                format!("不支持的音频格式: {ext}"),
            ));
        }
        let dir = self.audio_dir(note_id);
        fs::create_dir_all(&dir)?;
        let file_name = format!("{}.{}", Uuid::new_v4(), ext);
        let dest = dir.join(&file_name);
        fs::copy(source_path, &dest)?;
        invalidate_file_hash(&dest);
        Ok(format!("audio/{note_id}/{file_name}"))
    }

    pub fn save_image(
        &self,
        note_id: &str,
        data: &[u8],
        extension: &str,
    ) -> Result<String, AppError> {
        self.ensure_storage()?;
        self.find_metadata(note_id)?;

        const ALLOWED_EXTENSIONS: &[&str] = &["png", "jpg", "jpeg", "gif", "webp", "bmp", "svg"];
        let ext = extension.to_ascii_lowercase();
        if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
            return Err(AppError::new(
                "unsupportedImageFormat",
                format!("不支持的图片格式: {ext}"),
            ));
        }

        let dir = self.images_dir(note_id);
        fs::create_dir_all(&dir)?;

        let file_name = format!("{}.{}", Uuid::new_v4(), ext);
        let dest = dir.join(&file_name);
        fs::write(&dest, data)?;
        invalidate_file_hash(&dest);

        Ok(format!("images/{note_id}/{file_name}"))
    }

    /// 从本地文件路径直拷图片到 `images/<note_id>/`，避免整文件读入内存。
    pub fn save_image_from_path(
        &self,
        note_id: &str,
        source_path: &Path,
        extension: &str,
    ) -> Result<String, AppError> {
        let metadata_file = self.ensure_storage_and_load_metadata()?;
        if !metadata_file.notes.iter().any(|note| note.id == note_id) {
            return Err(AppError::note_not_found(note_id));
        }
        const ALLOWED_EXTENSIONS: &[&str] = &["png", "jpg", "jpeg", "gif", "webp", "bmp", "svg"];
        let ext = extension.to_ascii_lowercase();
        if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
            return Err(AppError::new(
                "unsupportedImageFormat",
                format!("不支持的图片格式: {ext}"),
            ));
        }
        let dir = self.images_dir(note_id);
        fs::create_dir_all(&dir)?;
        let file_name = format!("{}.{}", Uuid::new_v4(), ext);
        let dest = dir.join(&file_name);
        fs::copy(source_path, &dest)?;
        invalidate_file_hash(&dest);
        Ok(format!("images/{note_id}/{file_name}"))
    }

    /// 同步认可的媒体根目录。图片与录音共用一条附件通道，正文引用原样保留：
    ///   - `images/_shared/<sha256>.png`、`images/<note_id>/<uuid>.png`
    ///   - `attachments/<sha256>.<ext>`（图片编辑器保存结果与 base64 读时迁移产物；排除 `originals/` 与 `annotations/`）
    ///   - `audio/<note_id>/<uuid>.webm`（录音 / 插入的音频文件）
    pub(crate) fn sync_media_roots(&self) -> [(&'static str, PathBuf); 3] {
        [
            ("images", self.data_dir.join("images")),
            ("attachments", self.data_dir.join("attachments")),
            ("audio", self.data_dir.join("audio")),
        ]
    }

    /// 校验同步用的媒体相对路径，返回拼接后的绝对路径。
    ///
    /// 这是不可信输入（来自对端设备）：必须杜绝 `..`、绝对路径、Windows
    /// 分隔符与奇怪字符，否则一次同步就能写到笔记目录之外的任意位置。
    /// 扩展名白名单按前缀区分，避免音频目录下塞进可执行文件。
    pub(crate) fn safe_media_path(&self, rel: &str) -> Result<PathBuf, AppError> {
        const IMAGE_EXT: &[&str] = &["png", "jpg", "jpeg", "gif", "webp", "bmp", "svg"];
        const AUDIO_EXT: &[&str] = &[
            "webm", "m4a", "mp3", "wav", "ogg", "oga", "opus", "aac", "3gp", "amr", "mp4",
        ];
        let reject = |reason: &str| {
            AppError::new(
                "invalidAttachmentPath",
                format!("非法媒体路径 {rel:?}: {reason}"),
            )
        };
        if rel.is_empty() || rel.len() > 300 || rel.contains('\\') || rel.starts_with('/') {
            return Err(reject("路径格式不合法"));
        }
        let parts: Vec<&str> = rel.split('/').collect();
        if parts.len() < 2 || parts.len() > 3 {
            return Err(reject("必须位于媒体根目录下且不超过两级"));
        }
        let allowed = match parts[0] {
            "images" => IMAGE_EXT,
            "attachments" => {
                if parts.len() != 2 {
                    return Err(reject(
                        "attachments 下只允许单层图片文件，不跨端同步 originals/ 与 annotations/",
                    ));
                }
                IMAGE_EXT
            }
            "audio" => AUDIO_EXT,
            _ => return Err(reject("只允许 images/、attachments/ 或 audio/ 前缀")),
        };
        for part in &parts[1..] {
            if part.is_empty()
                || *part == "."
                || *part == ".."
                || !part
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
            {
                return Err(reject("路径段含非法字符"));
            }
        }
        let file_name = parts[parts.len() - 1];
        let ext = file_name
            .rsplit_once('.')
            .map(|(_, e)| e.to_ascii_lowercase())
            .unwrap_or_default();
        if !allowed.contains(&ext.as_str()) {
            return Err(reject("扩展名不在白名单"));
        }
        if file_name.starts_with('.') || file_name.ends_with(".tmp") {
            return Err(reject("不接受隐藏文件或临时文件"));
        }
        Ok(parts
            .iter()
            .fold(self.data_dir.clone(), |acc, part| acc.join(part)))
    }

    /// 枚举本机 `images/`、`attachments/` 与 `audio/` 下所有媒体，生成同步清单（路径 + 内容哈希 + 大小）。
    /// 结果按路径排序，保证两端清单比较确定；读取失败的单文件跳过而不中断整轮。
    pub fn sync_list_media(&self) -> Result<Vec<AttachmentMeta>, AppError> {
        let mut out = Vec::new();
        for (prefix, root) in self.sync_media_roots() {
            if !root.exists() {
                continue;
            }
            let mut stack = vec![(root.clone(), String::new())];
            while let Some((dir, rel_dir)) = stack.pop() {
                let entries = fs::read_dir(&dir)?;
                for entry in entries {
                    let entry = entry?;
                    let path = entry.path();
                    let name = entry.file_name().to_string_lossy().to_string();
                    if name.starts_with('.') || name.ends_with(".tmp") {
                        continue;
                    }
                    let rel_part = if rel_dir.is_empty() {
                        name.clone()
                    } else {
                        format!("{rel_dir}/{name}")
                    };
                    if path.is_dir() {
                        // images/ 与 audio/ 允许根目录下再有一层（_shared 或 note_id）；
                        // attachments/ 只同步顶层内容寻址图片，跳过 originals/ 与 annotations/ 子目录。
                        if prefix != "attachments" && rel_dir.is_empty() {
                            stack.push((path, rel_part));
                        }
                        continue;
                    }
                    if !path.is_file() {
                        continue;
                    }
                    let rel = format!("{prefix}/{rel_part}");
                    // 用同一套白名单过滤，避免把历史遗留的怪文件带进协议。
                    if self.safe_media_path(&rel).is_err() {
                        continue;
                    }
                    let (hash, size) = match sha256_file_cached(&path) {
                        Ok(v) => v,
                        Err(_) => continue,
                    };
                    let ext = name
                        .rsplit_once('.')
                        .map(|(_, e)| e.to_ascii_lowercase())
                        .unwrap_or_default();
                    out.push(AttachmentMeta {
                        path: rel,
                        hash,
                        size,
                        ext,
                    });
                }
            }
        }
        out.sort_by(|a, b| a.path.cmp(&b.path));
        Ok(out)
    }

    /// 读取一个媒体附件的原始字节（同步发送用）。
    pub fn sync_read_media(&self, rel: &str) -> Result<Vec<u8>, AppError> {
        let path = self.safe_media_path(rel)?;
        Ok(fs::read(path)?)
    }

    /// 落盘对端发来的媒体附件，返回是否真的新增了文件。
    ///
    /// 落盘前强制校验 SHA-256 与字节数，防止传输损坏或被篡改；
    /// 已存在且哈希一致时直接返回 false（幂等，不重写、不触发 UI 刷新）。
    /// 同名但内容不同时不覆盖本地文件，明确报错交给诊断日志暴露。
    pub fn sync_write_media(&self, meta: &AttachmentMeta, bytes: &[u8]) -> Result<bool, AppError> {
        let path = self.safe_media_path(&meta.path)?;
        let actual_hash = sha256_hex(bytes);
        if actual_hash != meta.hash || bytes.len() as u64 != meta.size {
            return Err(AppError::new(
                "attachmentHashMismatch",
                format!(
                    "媒体 {} 校验失败：声明 {}/{} 字节，实际 {}/{} 字节",
                    meta.path,
                    meta.hash,
                    meta.size,
                    actual_hash,
                    bytes.len()
                ),
            ));
        }
        let ext = meta
            .path
            .rsplit_once('.')
            .map(|(_, e)| e.to_ascii_lowercase())
            .unwrap_or_default();
        if !ext.is_empty() && ext != meta.ext.to_ascii_lowercase() {
            return Err(AppError::new(
                "invalidAttachmentPath",
                format!("媒体 {} 的扩展名与元数据不一致", meta.path),
            ));
        }
        if path.exists() {
            let (existing_hash, _) = sha256_file_cached(&path)?;
            if existing_hash == meta.hash {
                return Ok(false);
            }
            return Err(AppError::new(
                "attachmentConflict",
                format!("媒体 {} 本地已存在且内容不同，拒绝覆盖", meta.path),
            ));
        }
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let file_name = path.file_name().and_then(|n| n.to_str()).unwrap_or("media");
        let tmp = path.with_file_name(format!(
            ".{file_name}.{}.{}.tmp",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        if let Err(err) = fs::write(&tmp, bytes).and_then(|_| fs::rename(&tmp, &path)) {
            let _ = fs::remove_file(&tmp);
            return Err(err.into());
        }
        invalidate_file_hash(&path);
        Ok(true)
    }

    pub fn delete_note_images(&self, note_id: &str) -> Result<(), AppError> {
        let dir = self.images_dir(note_id);
        if dir.exists() {
            fs::remove_dir_all(&dir)?;
        }
        Ok(())
    }

    pub fn clean_unused_images(
        &self,
        note_id: &str,
        content: &str,
    ) -> Result<Vec<String>, AppError> {
        let dir = self.images_dir(note_id);
        if !dir.exists() {
            return Ok(Vec::new());
        }

        let mut removed = Vec::new();
        let mut remaining = 0usize;
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let file_name = entry.file_name().to_string_lossy().to_string();
            let relative = format!("images/{note_id}/{file_name}");
            if !content.contains(&relative) {
                fs::remove_file(&path)?;
                removed.push(file_name);
            } else {
                remaining += 1;
            }
        }

        if remaining == 0 {
            let _ = fs::remove_dir(&dir);
        }

        Ok(removed)
    }

    /// 收集当前所有现存笔记（含活跃、回收站与暗匣）及附加正文中引用的相对媒体路径。
    ///
    /// 用于同步阶段过滤已废弃但尚未清理的磁盘图片，以及全库安全清理时识别跨笔记引用。
    pub fn collect_referenced_media_paths(
        &self,
        extra_contents: &[String],
    ) -> Result<BTreeSet<String>, AppError> {
        let metadata_file = self.ensure_storage_and_load_metadata()?;
        let mut referenced = BTreeSet::new();
        for note in &metadata_file.notes {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if let Ok(content) = fs::read_to_string(&path) {
                collect_referenced_media_into(&content, &mut referenced);
            }
        }
        for content in extra_contents {
            collect_referenced_media_into(content, &mut referenced);
        }
        Ok(referenced)
    }

    /// 扫描全库活跃笔记的 `images/<note_id>/` 目录与已彻底不存在笔记的孤立图片子目录，
    /// 安全删除正文不再引用的残留图片，绝不触碰回收站笔记、跨笔记引用、`attachments/originals/` 与 `audio/`，
    /// 且严禁推进任何笔记的 `updated_at`。
    pub fn clean_all_unused_images(&self) -> Result<CleanAllUnusedImagesResult, AppError> {
        let metadata_file = self.ensure_storage_and_load_metadata()?;
        let mut known_ids: HashSet<String> = HashSet::with_capacity(metadata_file.notes.len());
        let mut active_notes: Vec<(String, String)> = Vec::new();
        let mut referenced = BTreeSet::new();

        for note in &metadata_file.notes {
            known_ids.insert(note.id.clone());
            let path = self.note_path_in_category(&note.file_name, &note.category);
            let content = fs::read_to_string(&path).unwrap_or_default();
            if !content.is_empty() {
                collect_referenced_media_into(&content, &mut referenced);
            }
            if note.deleted_at.is_none() {
                active_notes.push((note.id.clone(), content));
            }
        }

        let mut removed_count = 0usize;
        let mut removed_orphan_dirs = 0usize;

        for (note_id, content) in &active_notes {
            let dir = self.images_dir(note_id);
            if !dir.is_dir() {
                continue;
            }
            let mut remaining = 0usize;
            for entry in fs::read_dir(&dir)? {
                let entry = entry?;
                let path = entry.path();
                if !path.is_file() {
                    continue;
                }
                let file_name = entry.file_name().to_string_lossy().to_string();
                let relative = format!("images/{note_id}/{file_name}");
                let is_used = referenced.contains(&relative) || content.contains(&relative);
                if !is_used {
                    fs::remove_file(&path)?;
                    invalidate_file_hash(&path);
                    removed_count += 1;
                } else {
                    remaining += 1;
                }
            }
            if remaining == 0 {
                let _ = fs::remove_dir(&dir);
            }
        }

        let images_root = self.data_dir.join("images");
        if images_root.is_dir() {
            for entry in fs::read_dir(&images_root)? {
                let entry = entry?;
                let dir = entry.path();
                if !dir.is_dir() {
                    continue;
                }
                let dir_name = entry.file_name().to_string_lossy().to_string();
                if dir_name == "_shared"
                    || dir_name.starts_with('.')
                    || known_ids.contains(&dir_name)
                {
                    continue;
                }
                let mut remaining = 0usize;
                for file_entry in fs::read_dir(&dir)? {
                    let file_entry = file_entry?;
                    let path = file_entry.path();
                    if !path.is_file() {
                        remaining += 1;
                        continue;
                    }
                    let file_name = file_entry.file_name().to_string_lossy().to_string();
                    let relative = format!("images/{dir_name}/{file_name}");
                    if !referenced.contains(&relative) {
                        fs::remove_file(&path)?;
                        invalidate_file_hash(&path);
                        removed_count += 1;
                    } else {
                        remaining += 1;
                    }
                }
                if remaining == 0 && fs::remove_dir(&dir).is_ok() {
                    removed_orphan_dirs += 1;
                }
            }
        }

        // 同步清理已无任何活跃/回收站笔记引用的孤儿 OCR Sidecar（保护 originals/ 与 audio/）
        if let Ok(active_hashes) = self.collect_image_hashes_from_refs(&referenced) {
            let _ = self
                .sidecar_store()
                .clean_orphan_ocr_sidecars(&active_hashes);
            mark_dirty_all(&self.data_dir);
        }

        Ok(CleanAllUnusedImagesResult {
            scanned_notes: active_notes.len(),
            removed_count,
            removed_orphan_dirs,
        })
    }

    // ===== v5.0 Sidecar 与防误改快照门面 =====

    pub fn sidecar_store(&self) -> SidecarStore {
        SidecarStore::new(self.data_dir.clone())
    }

    pub fn snapshot_store(&self) -> SnapshotStore {
        SnapshotStore::new(self.data_dir.clone())
    }

    pub(crate) fn resolve_existing_media_path(&self, media_ref: &str) -> Option<PathBuf> {
        let trimmed = media_ref.trim();
        if trimmed.is_empty()
            || trimmed.contains("..")
            || trimmed.contains('\\')
            || trimmed.contains('\0')
        {
            return None;
        }
        let normalized = trimmed.trim_start_matches('/');
        if normalized.starts_with("images/")
            || normalized.starts_with("attachments/")
            || normalized.starts_with("audio/")
        {
            let mut candidate = self.data_dir.clone();
            for seg in normalized.split('/') {
                if seg.is_empty() || seg == "." || seg == ".." {
                    return None;
                }
                candidate.push(seg);
            }
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        None
    }

    fn collect_image_hashes_from_refs(
        &self,
        refs: &BTreeSet<String>,
    ) -> Result<HashSet<String>, AppError> {
        let mut hashes = HashSet::new();
        for rel in refs {
            if !(rel.starts_with("images/") || rel.starts_with("attachments/")) {
                continue;
            }
            if let Some(abs) = self.resolve_existing_media_path(rel) {
                if let Ok((sha, _)) = sha256_file_cached(&abs) {
                    hashes.insert(sha);
                }
            }
        }
        Ok(hashes)
    }

    pub fn collect_referenced_image_hashes(
        &self,
        extra_contents: &[String],
    ) -> Result<HashSet<String>, AppError> {
        let refs = self.collect_referenced_media_paths(extra_contents)?;
        self.collect_image_hashes_from_refs(&refs)
    }

    pub fn save_ocr_sidecar(&self, sidecar: &OcrSidecarV1) -> Result<PathBuf, AppError> {
        let path = self
            .sidecar_store()
            .save_ocr(sidecar)
            .map_err(|e| AppError::new(e.code, e.message))?;
        mark_dirty_all(&self.data_dir);
        Ok(path)
    }

    pub fn load_ocr_sidecar(&self, media_sha256: &str) -> Result<Option<OcrSidecarV1>, AppError> {
        self.sidecar_store()
            .load_ocr(media_sha256)
            .map_err(|e| AppError::new(e.code, e.message))
    }

    pub fn delete_ocr_sidecar(&self, media_sha256: &str) -> Result<bool, AppError> {
        let deleted = self
            .sidecar_store()
            .delete_ocr(media_sha256)
            .map_err(|e| AppError::new(e.code, e.message))?;
        if deleted {
            mark_dirty_all(&self.data_dir);
        }
        Ok(deleted)
    }

    pub fn load_ocr_for_media_ref(
        &self,
        media_ref: &str,
    ) -> Result<Option<OcrSidecarV1>, AppError> {
        let Some((_, sha)) = self.resolve_image_ref_with_sha256(media_ref)? else {
            return Ok(None);
        };
        self.load_ocr_sidecar(&sha)
    }

    pub fn resolve_image_ref_with_sha256(
        &self,
        media_ref: &str,
    ) -> Result<Option<(PathBuf, String)>, AppError> {
        let trimmed = media_ref.trim();
        if trimmed.is_empty()
            || trimmed.contains("..")
            || trimmed.contains('\\')
            || trimmed.contains('\0')
        {
            return Ok(None);
        }
        let check_normalized = |cand: &str| -> Option<PathBuf> {
            let norm = cand.trim_start_matches('/');
            if !(norm.starts_with("images/") || norm.starts_with("attachments/")) {
                return None;
            }
            if norm.starts_with("attachments/ocr/")
                || norm.starts_with("attachments/annotations/")
                || norm.starts_with("attachments/originals/")
            {
                return None;
            }
            let lower = norm.to_ascii_lowercase();
            if lower.ends_with(".json")
                || lower.ends_with(".m4a")
                || lower.ends_with(".mp3")
                || lower.ends_with(".wav")
                || lower.ends_with(".ogg")
                || lower.ends_with(".webm")
                || lower.ends_with(".aac")
                || lower.ends_with(".flac")
            {
                return None;
            }
            self.resolve_existing_media_path(norm)
        };
        let abs = check_normalized(trimmed).or_else(|| {
            percent_decode_utf8(trimmed).and_then(|decoded| check_normalized(&decoded))
        });
        let Some(abs) = abs else {
            return Ok(None);
        };
        let (sha, _) = sha256_file_cached(&abs)?;
        Ok(Some((abs, sha)))
    }

    pub fn load_ocr_by_ref_or_sha256(&self, key: &str) -> Result<Option<OcrSidecarV1>, AppError> {
        let trimmed = key.trim();
        if crate::data::sidecars::is_valid_sha256_hex(trimmed) {
            return self.load_ocr_sidecar(trimmed);
        }
        self.load_ocr_for_media_ref(trimmed)
    }

    pub fn list_note_image_refs(
        &self,
        note_id: &str,
    ) -> Result<Vec<(String, PathBuf, String)>, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        let is_active = metadata
            .notes
            .iter()
            .any(|n| n.id == note_id && n.deleted_at.is_none());
        if !is_active {
            return Err(AppError::note_not_found(note_id));
        }
        let note = self.read_note(note_id)?;
        let mut refs = BTreeSet::new();
        collect_referenced_media_into(&note.content, &mut refs);
        let mut out = Vec::new();
        let mut seen_sha = HashSet::new();
        for rel in refs {
            if let Ok(Some((abs, sha))) = self.resolve_image_ref_with_sha256(&rel) {
                if seen_sha.insert(sha.clone()) {
                    out.push((rel, abs, sha));
                }
            }
        }
        Ok(out)
    }

    pub fn list_pending_ocr_images(&self, limit: usize) -> Result<Vec<PendingOcrImage>, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        let mut active_notes: Vec<&NoteMetadata> = metadata
            .notes
            .iter()
            .filter(|n| n.deleted_at.is_none())
            .collect();
        active_notes.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));

        let sidecars = self.sidecar_store();
        let mut out: Vec<PendingOcrImage> = Vec::new();
        let mut index_by_sha: HashMap<String, usize> = HashMap::new();
        let mut skipped_shas: HashSet<String> = HashSet::new();

        for note in active_notes {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if !path.is_file() {
                continue;
            }
            let Ok(content) = fs::read_to_string(&path) else {
                continue;
            };
            let mut refs = BTreeSet::new();
            collect_referenced_media_into(&content, &mut refs);
            for rel in refs {
                let Ok(Some((abs, sha))) = self.resolve_image_ref_with_sha256(&rel) else {
                    continue;
                };
                if skipped_shas.contains(&sha) {
                    continue;
                }
                if let Some(&idx) = index_by_sha.get(&sha) {
                    if !out[idx].note_ids.contains(&note.id) {
                        out[idx].note_ids.push(note.id.clone());
                    }
                    continue;
                }
                if matches!(sidecars.load_ocr(&sha), Ok(Some(_))) {
                    skipped_shas.insert(sha);
                    continue;
                }
                if limit > 0 && out.len() >= limit {
                    continue;
                }
                let idx = out.len();
                index_by_sha.insert(sha.clone(), idx);
                out.push(PendingOcrImage {
                    media_ref: rel,
                    abs_path: abs.to_string_lossy().to_string(),
                    media_sha256: sha,
                    note_ids: vec![note.id.clone()],
                });
            }
        }
        Ok(out)
    }

    pub fn ocr_library_summary(&self) -> Result<OcrLibrarySummary, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        let sidecars = self.sidecar_store();
        let mut unique_shas = HashSet::new();
        let mut completed_images = 0usize;
        let mut legacy_engine_images = 0usize;

        for note in metadata.notes.iter().filter(|n| n.deleted_at.is_none()) {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if !path.is_file() {
                continue;
            }
            let Ok(content) = fs::read_to_string(&path) else {
                continue;
            };
            let mut refs = BTreeSet::new();
            collect_referenced_media_into(&content, &mut refs);
            for rel in refs {
                let Ok(Some((_, sha))) = self.resolve_image_ref_with_sha256(&rel) else {
                    continue;
                };
                if unique_shas.insert(sha.clone()) {
                    if let Ok(Some(sidecar)) = sidecars.load_ocr(&sha) {
                        completed_images += 1;
                        if sidecar.engine != crate::ocr_pipeline::RAPID_OCR_ENGINE_ID {
                            legacy_engine_images += 1;
                        }
                    }
                }
            }
        }

        let total_images = unique_shas.len();
        Ok(OcrLibrarySummary {
            total_images,
            completed_images,
            pending_images: total_images.saturating_sub(completed_images),
            legacy_engine_images,
        })
    }

    pub fn list_legacy_ocr_images(
        &self,
        target_engine: &str,
        limit: usize,
    ) -> Result<Vec<PendingOcrImage>, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        let mut active_notes: Vec<&NoteMetadata> = metadata
            .notes
            .iter()
            .filter(|n| n.deleted_at.is_none())
            .collect();
        active_notes.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));

        let sidecars = self.sidecar_store();
        let mut out: Vec<PendingOcrImage> = Vec::new();
        let mut index_by_sha: HashMap<String, usize> = HashMap::new();
        let mut skipped_shas: HashSet<String> = HashSet::new();

        for note in active_notes {
            let path = self.note_path_in_category(&note.file_name, &note.category);
            if !path.is_file() {
                continue;
            }
            let Ok(content) = fs::read_to_string(&path) else {
                continue;
            };
            let mut refs = BTreeSet::new();
            collect_referenced_media_into(&content, &mut refs);
            for rel in refs {
                let Ok(Some((abs, sha))) = self.resolve_image_ref_with_sha256(&rel) else {
                    continue;
                };
                if skipped_shas.contains(&sha) {
                    continue;
                }
                if let Some(&idx) = index_by_sha.get(&sha) {
                    if !out[idx].note_ids.contains(&note.id) {
                        out[idx].note_ids.push(note.id.clone());
                    }
                    continue;
                }
                let Ok(Some(existing)) = sidecars.load_ocr(&sha) else {
                    skipped_shas.insert(sha);
                    continue;
                };
                if existing.engine == target_engine {
                    skipped_shas.insert(sha);
                    continue;
                }
                if limit > 0 && out.len() >= limit {
                    continue;
                }
                let idx = out.len();
                index_by_sha.insert(sha.clone(), idx);
                out.push(PendingOcrImage {
                    media_ref: rel,
                    abs_path: abs.to_string_lossy().to_string(),
                    media_sha256: sha,
                    note_ids: vec![note.id.clone()],
                });
            }
        }
        Ok(out)
    }

    pub fn clean_orphan_ocr_sidecars(&self) -> Result<usize, AppError> {
        let hashes = self.collect_referenced_image_hashes(&[])?;
        let removed = self
            .sidecar_store()
            .clean_orphan_ocr_sidecars(&hashes)
            .map_err(|e| AppError::new(e.code, e.message))?;
        if removed > 0 {
            mark_dirty_all(&self.data_dir);
        }
        Ok(removed)
    }

    pub fn create_note_snapshot(
        &self,
        id: &str,
        source: &str,
        actor: &str,
    ) -> Result<NoteSnapshotMeta, AppError> {
        let note = self.read_note(id)?;
        self.snapshot_store().create_snapshot(&note, source, actor)
    }

    pub fn list_note_snapshots(&self, id: &str) -> Result<Vec<NoteSnapshotMeta>, AppError> {
        self.snapshot_store().list_snapshots(id)
    }

    pub fn get_note_snapshot(&self, id: &str, snapshot_id: &str) -> Result<NoteSnapshot, AppError> {
        self.snapshot_store().get_snapshot(id, snapshot_id)
    }

    /// 回滚至指定本地快照：先同步保存当前状态的 `"pre_restore"` 快照，再恢复标题/正文/分类/类型与标签；
    /// 绝不降低笔记当前的 `privacy` 防护等级。返回 `(恢复后的笔记, 预备快照元数据)`。
    pub fn restore_note_snapshot_with_backup(
        &self,
        id: &str,
        snapshot_id: &str,
        actor: &str,
    ) -> Result<(Note, NoteSnapshotMeta), AppError> {
        let current = self.read_note(id)?;
        let snap = self.snapshot_store().get_snapshot(id, snapshot_id)?;
        let backup = self
            .snapshot_store()
            .create_snapshot(&current, "pre_restore", actor)?;
        self.update_note(
            id,
            SaveNoteRequest {
                title: snap.title,
                content: snap.content,
                category: snap.category,
                kind: snap.kind,
            },
        )?;
        self.set_tags(id, snap.tags)?;
        let restored = self.read_note(id)?;
        Ok((restored, backup))
    }

    /// 回滚至指定本地快照：先同步保存当前状态的 `"pre_restore"` 快照，再恢复标题/正文/分类/类型与标签；
    /// 绝不降低笔记当前的 `privacy` 防护等级。
    pub fn restore_note_snapshot(
        &self,
        id: &str,
        snapshot_id: &str,
        actor: &str,
    ) -> Result<Note, AppError> {
        self.restore_note_snapshot_with_backup(id, snapshot_id, actor)
            .map(|(note, _)| note)
    }

    /// 查找单篇笔记原始元数据（含软删、暗匣、防窥，供底层策略阀门精确裁决）。
    pub fn find_note_metadata(&self, id: &str) -> Result<Option<NoteMetadata>, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        Ok(metadata.notes.into_iter().find(|n| n.id == id))
    }

    /// 返回全部笔记原始元数据（含软删、暗匣、防窥，仅供底层策略层聚合过滤）。
    pub fn list_all_metadata_raw(&self) -> Result<Vec<NoteMetadata>, AppError> {
        let metadata = self.ensure_storage_and_load_metadata()?;
        Ok(metadata.notes)
    }

    pub fn import_markdown_file(&self, path: &Path, category: &str) -> Result<Note, AppError> {
        if !is_markdown_path(path) {
            return Err(AppError::unsupported_file());
        }

        let content = fs::read_to_string(path)?;
        let title = imported_markdown_title(path, &content);
        self.create_note(SaveNoteRequest {
            kind: String::new(),
            title,
            content,
            category: category.to_string(),
        })
    }

    pub fn export_markdown_file(&self, id: &str, path: &Path) -> Result<(), AppError> {
        let note = self.read_note(id)?;
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::write(path, note.content)?;
        Ok(())
    }

    pub fn list_categories(&self) -> Result<Vec<String>, AppError> {
        let notes_dir = self.notes_dir();
        fs::create_dir_all(&notes_dir)?;
        let mut categories = Vec::new();
        collect_category_dirs(&notes_dir, "", &mut categories)?;
        categories.sort();
        Ok(categories)
    }

    pub fn create_category(&self, name: &str) -> Result<(), AppError> {
        let name = name.trim();
        if name.is_empty() {
            return Err(AppError::category_name_empty());
        }
        if !is_valid_category_path(name) {
            return Err(AppError::category_name_invalid_chars());
        }
        let notes_dir = self.notes_dir();
        let path = notes_dir.join(name);
        fs::create_dir_all(&path)?;
        let mut metadata_file = self.load_metadata()?;
        let now_ms = Utc::now().timestamp_millis();
        let device_id = self.local_device_id();
        if record_category_active_in_memory(&mut metadata_file, name, now_ms, &device_id) {
            self.save_metadata(&metadata_file)?;
        }
        Ok(())
    }

    pub fn rename_category(&self, old_name: &str, new_name: &str) -> Result<(), AppError> {
        let new_name = new_name.trim();
        if new_name.is_empty() {
            return Err(AppError::category_name_empty());
        }
        if !is_valid_category_path(new_name) {
            return Err(AppError::category_name_invalid_chars());
        }
        let notes_dir = self.notes_dir();
        let old_path = notes_dir.join(old_name);
        let new_path = notes_dir.join(new_name);
        if let Some(parent) = new_path.parent() {
            fs::create_dir_all(parent)?;
        }
        if !old_path.exists() {
            return Err(AppError::category_not_found(old_name));
        }
        if new_path.exists() {
            return Err(AppError::category_already_exists(new_name));
        }
        let mut old_subpaths = Vec::new();
        let _ = collect_category_dirs(&old_path, old_name, &mut old_subpaths);
        fs::rename(&old_path, &new_path)?;

        let mut metadata_file = self.load_metadata()?;
        let now = Utc::now();
        let now_ms = now.timestamp_millis();
        let device_id = self.local_device_id();
        let child_prefix = format!("{old_name}/");
        for note in &mut metadata_file.notes {
            let next_cat = if note.category == old_name {
                Some(new_name.to_string())
            } else {
                note.category
                    .strip_prefix(&child_prefix)
                    .map(|tail| format!("{new_name}/{tail}"))
            };
            if let Some(cat) = next_cat {
                note.category = cat;
                // 与 move_note_to_category 一致：分类重命名必须推进 LWW 时钟，
                // 否则设备 ID 较小的一端在同步时会被对端的旧分类名反向覆盖。
                let next_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                note.updated_at = Self::ms_to_datetime(next_ms).unwrap_or(now);
            }
        }
        record_category_deleted_in_memory(
            &mut metadata_file,
            old_name,
            &old_subpaths,
            now_ms,
            &device_id,
        );
        record_category_active_in_memory(&mut metadata_file, new_name, now_ms, &device_id);
        for sub in &old_subpaths {
            if let Some(tail) = sub.strip_prefix(&child_prefix) {
                let mapped = format!("{new_name}/{tail}");
                record_category_active_in_memory(&mut metadata_file, &mapped, now_ms, &device_id);
            }
        }
        self.save_metadata(&metadata_file)?;
        Ok(())
    }

    pub fn delete_category(&self, name: &str) -> Result<(), AppError> {
        let name = name.trim();
        if name.is_empty() {
            return Err(AppError::category_name_empty());
        }
        if !is_valid_category_path(name) {
            return Err(AppError::category_name_invalid_chars());
        }
        let notes_dir = self.notes_dir();
        let category_path = notes_dir.join(name);
        let dir_exists = category_path.exists();
        let now = Utc::now();
        let now_ms = now.timestamp_millis();
        let device_id = self.local_device_id();
        let mut old_subpaths = Vec::new();

        if dir_exists {
            // Safety: ensure the category path is actually inside notes_dir
            let canon_notes = fs::canonicalize(&notes_dir).unwrap_or_else(|_| notes_dir.clone());
            let canon_cat =
                fs::canonicalize(&category_path).unwrap_or_else(|_| category_path.clone());
            if !canon_cat.starts_with(&canon_notes) || canon_cat == canon_notes {
                return Err(AppError::new(
                    "unsafePath",
                    format!(
                        "拒绝删除「{}」：路径不在数据目录内",
                        category_path.display()
                    ),
                ));
            }
            let _ = collect_category_dirs(&category_path, name, &mut old_subpaths);

            // Move all notes in this category to uncategorized (root)
            let mut metadata_file = self.load_metadata()?;
            let child_prefix = format!("{name}/");
            for note in &mut metadata_file.notes {
                if note.category == name || note.category.starts_with(&child_prefix) {
                    let old_path = self.note_path_in_category(&note.file_name, &note.category);
                    let new_path = notes_dir.join(&note.file_name);
                    if old_path.exists() && old_path != new_path {
                        if let Some(parent) = new_path.parent() {
                            fs::create_dir_all(parent)?;
                        }
                        fs::rename(&old_path, &new_path)?;
                    }
                    note.category = String::new();
                    let next_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                    note.updated_at = Self::ms_to_datetime(next_ms).unwrap_or(now);
                }
            }
            record_category_deleted_in_memory(
                &mut metadata_file,
                name,
                &old_subpaths,
                now_ms,
                &device_id,
            );
            self.save_metadata(&metadata_file)?;

            // Move to recycle bin instead of permanent deletion.
            recycle_path(&category_path)?;
        } else {
            // Directory already gone (manually deleted outside the app);
            // clean up any stale metadata references and persist deletion tombstone.
            let mut metadata_file = self.load_metadata()?;
            let child_prefix = format!("{name}/");
            for note in &mut metadata_file.notes {
                if note.category == name || note.category.starts_with(&child_prefix) {
                    note.category = String::new();
                    let next_ms = now_ms.max(note.updated_at.timestamp_millis() + 1);
                    note.updated_at = Self::ms_to_datetime(next_ms).unwrap_or(now);
                }
            }
            record_category_deleted_in_memory(
                &mut metadata_file,
                name,
                &old_subpaths,
                now_ms,
                &device_id,
            );
            self.save_metadata(&metadata_file)?;
        }
        Ok(())
    }

    pub fn move_note_to_category(
        &self,
        id: &str,
        new_category: &str,
    ) -> Result<NoteMetadata, AppError> {
        self.ensure_storage()?;
        let mut metadata_file = self.load_metadata()?;
        let note = metadata_file
            .notes
            .iter_mut()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))?;

        let old_category = note.category.clone();
        if old_category == new_category {
            return Ok(note.clone());
        }

        let old_path = self.note_path_in_category(&note.file_name, &old_category);
        let new_path = self.note_path_in_category(&note.file_name, new_category);
        if let Some(parent) = new_path.parent() {
            fs::create_dir_all(parent)?;
        }
        if old_path.exists() {
            fs::rename(&old_path, &new_path)?;
        }

        note.category = new_category.to_string();
        // v1.3.0：分类变更必须推进 LWW 时钟，否则两端判 in_sync，改动传不过去。
        let now = Utc::now();
        let next_ms = now
            .timestamp_millis()
            .max(note.updated_at.timestamp_millis() + 1);
        note.updated_at = Self::ms_to_datetime(next_ms).unwrap_or(now);
        let result = note.clone();
        if !new_category.is_empty() {
            let device_id = self.local_device_id();
            record_category_active_in_memory(&mut metadata_file, new_category, next_ms, &device_id);
        }
        self.save_metadata(&metadata_file)?;
        Ok(result)
    }

    fn default_config(&self) -> AppConfig {
        AppConfig {
            locale: default_locale(),
            data_dir: Some(self.data_dir.to_string_lossy().to_string()),
            #[cfg(target_os = "macos")]
            global_shortcut: DEFAULT_MACOS_GLOBAL_SHORTCUT.into(),
            #[cfg(not(target_os = "macos"))]
            global_shortcut: "Ctrl+Space".into(),
            close_to_tray: true,
            autostart: false,
            default_view_mode: "split".into(),
            note_auto_save: true,
            note_surface_auto_save: true,
            tile_color: default_tile_color(),
            tile_color_mode: default_tile_color_mode(),
            theme: default_theme(),
            paper_theme: default_paper_theme(),
            accent_mode: default_accent_mode(),
            monet_tint_paper: false,
            paper_texture: default_paper_texture(),
            liquid_glass_cards: false,
            show_vault_topbar_button: false,
            vault_pin_hash: String::new(),
            default_note_kind: default_note_kind(),
            reading_width: default_reading_width(),
            font_size: default_font_size(),
            font_choice: default_font_choice(),
            custom_font_family: String::new(),
            surface_font_size: default_surface_font_size(),
            tab_indent_size: default_tab_indent_size(),
            external_file_auto_save: default_external_file_auto_save(),
            background_image_path: String::new(),
            background_fit: default_background_fit(),
            background_dim: default_background_dim(),
            background_blur: default_background_blur(),
            background_scale: default_background_scale(),
            background_position_x: default_background_position(),
            background_position_y: default_background_position(),
            remember_surface_size: default_remember_surface_size(),
            tile_ctrl_close: default_tile_ctrl_close(),
            tile_double_click_to_edit: false,
            tile_save_returns_to_pin: false,
            tile_render_markdown: false,
            render_html_markdown: default_render_html_markdown(),
            split_scroll_sync: true,
            surface_width: None,
            surface_height: None,
            toggle_visibility_shortcut: default_toggle_visibility_shortcut(),
            open_at_cursor: default_open_at_cursor(),
            auto_ocr_enabled: default_true(),
            notes_dir: None,
            last_known_base_dir: None,
        }
    }

    #[cfg(not(test))]
    fn migrate_config_from_legacy(&self) -> Result<(), AppError> {
        self.migrate_config_from_candidates(&known_data_migration_candidates())
    }

    #[cfg(test)]
    fn migrate_config_from_legacy(&self) -> Result<(), AppError> {
        // Unit tests build stores under temporary directories. Never let an
        // empty fixture fall through to production candidate discovery, which
        // could move a developer's real notes into that temporary directory.
        Ok(())
    }

    fn migrate_config_from_candidates(&self, candidates: &[PathBuf]) -> Result<(), AppError> {
        if self.config_path().exists() {
            return Ok(());
        }
        for old_dir in candidates {
            let old_config = old_dir.join("config.json");
            if !old_config.exists() {
                continue;
            }
            eprintln!(
                "migrating config from {} to {}",
                old_dir.display(),
                self.config_dir.display()
            );
            let old_str = fs::read_to_string(&old_config)?;
            let mut config: AppConfig = serde_json::from_str(&old_str)?;
            let resolved_data_dir = config
                .notes_dir
                .as_deref()
                .map(data_dir_from_notes_dir)
                .unwrap_or_else(|| old_dir.clone());

            // notesDir 不带 notes 后缀（v1.0.0–v1.0.3 的自定义目录），
            // 笔记散落在该目录顶层，先归位到 notes/ 子目录
            let notes_dir_is_loose = config
                .notes_dir
                .as_deref()
                .map(|nd| Path::new(nd) == resolved_data_dir.as_path())
                .unwrap_or(false);
            if notes_dir_is_loose {
                rescue_loose_legacy_notes(old_dir, &resolved_data_dir);
            }

            if resolved_data_dir != *old_dir {
                migrate_legacy_aux_data(old_dir, &resolved_data_dir);
            }

            config.background_image_path =
                remap_path_prefix(&config.background_image_path, old_dir, &resolved_data_dir);
            config.data_dir = Some(resolved_data_dir.to_string_lossy().to_string());
            config.notes_dir = None;
            config.last_known_base_dir = None;
            fs::create_dir_all(&self.config_dir)?;
            write_json_atomic(&self.config_path(), &config)?;
            let marker = old_dir.join(MACOS_SHORTCUT_MIGRATION_MARKER);
            if marker.exists() {
                let _ = fs::copy(
                    &marker,
                    self.config_dir.join(MACOS_SHORTCUT_MIGRATION_MARKER),
                );
            }
            return Ok(());
        }
        Ok(())
    }

    fn ensure_config_dir(&self) -> Result<(), AppError> {
        fs::create_dir_all(&self.config_dir)?;
        Ok(())
    }

    fn ensure_data_dir(&self) -> Result<(), AppError> {
        fs::create_dir_all(&self.data_dir)?;
        Ok(())
    }

    #[cfg(target_os = "macos")]
    fn migrate_macos_shortcut_default(&self, config: &mut AppConfig) -> Result<bool, AppError> {
        let migration_path = self.macos_shortcut_migration_path();
        if migration_path.exists() {
            return Ok(false);
        }

        let should_migrate = LEGACY_MACOS_GLOBAL_SHORTCUTS
            .iter()
            .any(|shortcut| shortcuts_equal(shortcut, &config.global_shortcut));
        if should_migrate {
            config.global_shortcut = DEFAULT_MACOS_GLOBAL_SHORTCUT.into();
        }

        self.mark_macos_shortcut_migration_handled()?;
        Ok(should_migrate)
    }

    #[cfg(not(target_os = "macos"))]
    fn migrate_macos_shortcut_default(&self, _config: &mut AppConfig) -> Result<bool, AppError> {
        Ok(false)
    }

    #[cfg(target_os = "macos")]
    fn mark_macos_shortcut_migration_handled(&self) -> Result<(), AppError> {
        fs::write(self.macos_shortcut_migration_path(), "done")?;
        Ok(())
    }

    #[cfg(not(target_os = "macos"))]
    fn mark_macos_shortcut_migration_handled(&self) -> Result<(), AppError> {
        Ok(())
    }

    fn ensure_storage(&self) -> Result<(), AppError> {
        self.ensure_storage_and_load_metadata().map(|_| ())
    }

    pub(crate) fn ensure_storage_and_load_metadata(&self) -> Result<MetadataFile, AppError> {
        self.ensure_data_dir()?;
        let _config = self.load_config()?;
        let notes_dir = self.notes_dir();
        if !notes_dir.is_dir() {
            fs::create_dir_all(&notes_dir)?;
        }
        if !self.metadata_path().exists() {
            let metadata = self.rebuild_metadata()?;
            self.save_metadata(&metadata)?;
            return Ok(metadata);
        }
        let metadata = self.load_metadata()?;
        if metadata.notes.is_empty() && self.notes_dir_has_md_files() {
            let rebuilt = self.rebuild_metadata()?;
            self.save_metadata(&rebuilt)?;
            return Ok(rebuilt);
        }
        Ok(metadata)
    }

    fn notes_dir(&self) -> PathBuf {
        self.data_dir.join("notes")
    }

    pub(crate) fn note_path_in_category(&self, file_name: &str, category: &str) -> PathBuf {
        let notes_dir = self.notes_dir();
        if category.is_empty() {
            notes_dir.join(file_name)
        } else {
            notes_dir.join(category).join(file_name)
        }
    }

    fn find_metadata(&self, id: &str) -> Result<NoteMetadata, AppError> {
        self.load_metadata()?
            .notes
            .into_iter()
            .find(|note| note.id == id)
            .ok_or_else(|| AppError::note_not_found(id))
    }

    fn file_name_for(&self, id: &str, title: &str) -> String {
        let safe_title = safe_file_stem(title);
        if safe_title.is_empty() {
            format!("{id}.md")
        } else {
            format!("{id}_{safe_title}.md")
        }
    }

    /// v1.3.7：按 `id` 去重元数据条目，不删除任何磁盘 `.md` 文件。
    /// 历史上改标题残留多个 `<uuid>_*.md` 后触发重建，会在 `metadata.json` 中产生
    /// 同 ID 的多条记录，既导致前端点击其中一条时 `getNote(id)` 读回另一条并触发
    /// 列表重复渲染，也会导致 `sync_get_meta` 与 `sync_meta_clocks` 取到不同条目而
    /// 反复触发 `push/pull` 振荡。去重保留「文件存在 > 更新时间更新 > 非空分类 > 标题更长」
    /// 的唯一权威条目。
    fn dedup_metadata_notes(&self, notes: Vec<NoteMetadata>) -> (Vec<NoteMetadata>, bool) {
        let mut seen: HashSet<&str> = HashSet::with_capacity(notes.len());
        if notes.iter().all(|n| seen.insert(n.id.as_str())) {
            return (notes, false);
        }
        drop(seen);

        let mut by_id: BTreeMap<String, usize> = BTreeMap::new();
        let mut out: Vec<NoteMetadata> = Vec::with_capacity(notes.len());
        let mut changed = false;

        for candidate in notes {
            if let Some(&idx) = by_id.get(&candidate.id) {
                changed = true;
                let current = &out[idx];
                let current_key = (
                    self.note_path_in_category(&current.file_name, &current.category)
                        .exists(),
                    current.updated_at,
                    !current.category.is_empty(),
                    current.title.len(),
                );
                let candidate_key = (
                    self.note_path_in_category(&candidate.file_name, &candidate.category)
                        .exists(),
                    candidate.updated_at,
                    !candidate.category.is_empty(),
                    candidate.title.len(),
                );
                if candidate_key > current_key {
                    out[idx] = candidate;
                }
            } else {
                by_id.insert(candidate.id.clone(), out.len());
                out.push(candidate);
            }
        }
        (out, changed)
    }

    pub(crate) fn load_metadata(&self) -> Result<MetadataFile, AppError> {
        self.ensure_data_dir()?;
        let path = self.metadata_path();
        let Some(stamp) = read_file_stamp(&path) else {
            invalidate_metadata_cache(&path);
            let rebuilt = self.rebuild_metadata()?;
            self.save_metadata(&rebuilt)?;
            return Ok(rebuilt);
        };
        if let Ok(cache) = metadata_cache().read() {
            if let Some((cached_stamp, cached)) = cache.get(&path) {
                if *cached_stamp == stamp {
                    return Ok(cached.clone());
                }
            }
        }

        let raw = fs::read_to_string(&path)?;
        match serde_json::from_str::<MetadataFile>(strip_utf8_bom(&raw)) {
            Ok(mut metadata) => {
                let (deduped, changed) = self.dedup_metadata_notes(metadata.notes);
                metadata.notes = deduped;
                if changed {
                    // 自愈一次落盘：后续读取 changed=false，不产生额外写盘。
                    let _ = self.save_metadata(&metadata);
                } else {
                    update_metadata_cache(&path, &metadata);
                }
                Ok(metadata)
            }
            Err(_) => {
                invalidate_metadata_cache(&path);
                // 备份损坏文件再重建：rebuild 从文件系统推断 created_at / 分类，
                // 与原始数据可能不一致，保留原件供事后取证分析
                let corrupt_name = format!(
                    "metadata.corrupt-{}.json",
                    Utc::now().format("%Y%m%d%H%M%S")
                );
                if let Err(error) = fs::rename(&path, self.data_dir.join(&corrupt_name)) {
                    eprintln!(
                        "failed to back up corrupt metadata {}: {error}",
                        path.display()
                    );
                }
                let rebuilt = self.rebuild_metadata()?;
                self.save_metadata(&rebuilt)?;
                Ok(rebuilt)
            }
        }
    }

    pub(crate) fn save_metadata(&self, metadata: &MetadataFile) -> Result<(), AppError> {
        self.save_metadata_inner(metadata)
    }

    fn save_metadata_inner(&self, metadata: &MetadataFile) -> Result<(), AppError> {
        self.ensure_data_dir()?;
        let path = self.metadata_path();
        write_json_atomic(&path, metadata)?;
        let mut seen: HashSet<&str> = HashSet::with_capacity(metadata.notes.len());
        if metadata.notes.iter().all(|n| seen.insert(n.id.as_str())) {
            update_metadata_cache(&path, metadata);
        } else {
            invalidate_metadata_cache(&path);
        }
        mark_dirty_all(&self.data_dir);
        Ok(())
    }

    fn notes_dir_has_md_files(&self) -> bool {
        // 递归扫描：笔记按分类存放在子目录中（notes/工作/x.md），
        // 只看根目录会漏掉所有已分类笔记，导致 rebuild_metadata 被错误跳过
        fn dir_has_md(dir: &Path) -> bool {
            let Ok(entries) = fs::read_dir(dir) else {
                return false;
            };
            entries.filter_map(|e| e.ok()).any(|entry| {
                let path = entry.path();
                if path.is_dir() {
                    dir_has_md(&path)
                } else {
                    path.extension().and_then(|ext| ext.to_str()) == Some("md")
                }
            })
        }
        dir_has_md(&self.notes_dir())
    }

    fn rebuild_metadata(&self) -> Result<MetadataFile, AppError> {
        let notes_dir = self.notes_dir();
        fs::create_dir_all(&notes_dir)?;
        let mut notes = Vec::new();

        self.scan_dir_for_notes(&notes_dir, "", &mut notes)?;

        // v1.3.0 起分类支持 A/B/C 多级子目录，必须递归枚举全部层级，
        // 否则 metadata.json 损坏重建时会丢掉二级及以上子目录中的笔记。
        let mut categories = Vec::new();
        collect_category_dirs(&notes_dir, "", &mut categories)?;
        for category in categories {
            self.scan_dir_for_notes(&notes_dir.join(&category), &category, &mut notes)?;
        }

        let (deduped, _) = self.dedup_metadata_notes(notes);
        Ok(MetadataFile {
            notes: deduped,
            ..Default::default()
        })
    }

    fn scan_dir_for_notes(
        &self,
        dir: &Path,
        category: &str,
        notes: &mut Vec<NoteMetadata>,
    ) -> Result<(), AppError> {
        for entry in fs::read_dir(dir)? {
            let entry = entry?;
            let path = entry.path();
            if path.extension().and_then(|extension| extension.to_str()) != Some("md") {
                continue;
            }

            let file_name = entry.file_name().to_string_lossy().to_string();
            let Some(id) = id_from_file_name(&file_name) else {
                continue;
            };
            let content = fs::read_to_string(&path).unwrap_or_default();
            let title = infer_title(&file_name, &content);
            let modified = entry
                .metadata()
                .and_then(|metadata| metadata.modified())
                .map(DateTime::<Utc>::from)
                .unwrap_or_else(|_| Utc::now());

            let (cover_image, cover_is_leading) = extract_cover_meta(&content, &title);
            notes.push(NoteMetadata {
                id,
                title,
                file_name,
                category: category.to_string(),
                created_at: modified,
                updated_at: modified,
                word_count: count_words(&content),
                preview: preview(&content),
                kind: "markdown".to_string(),
                deleted_at: None,
                pinned: false,
                cover_image,
                cover_is_leading,
                tags: extract_initial_tags(&content, "markdown"),
                tags_initialized: true,
                todo_tag_initialized: true,
                media_meta_initialized: true,
                has_audio: extract_has_audio(&content),
                privacy: String::new(),
            });
        }
        Ok(())
    }

    /// 判断目录是否已存在笔记库（已有 metadata.json 或 notes/ 子目录）。
    pub fn looks_like_note_library(path: &Path) -> bool {
        path.join("metadata.json").is_file() || path.join("notes").is_dir()
    }

    /// 计算用户在设置中选择目录后的实际数据目录：
    /// 1. 若所选目录本身已存在笔记库（含 metadata.json 或 notes/）→ 直接使用该目录，绝不套娃子目录；
    /// 2. 若所选目录不是磁盘根目录，且为空文件夹或目录名本身即为「素记」/「suji」→ 直接使用该目录；
    /// 3. 若所选目录是含其他杂物的非空父目录或磁盘根目录 → 自动在其下建立 `素记` 子目录（移除历史 `floral` 遗留）。
    pub fn resolve_selected_data_dir(selected: &Path) -> PathBuf {
        if Self::looks_like_note_library(selected) {
            return selected.to_path_buf();
        }
        let is_root = is_filesystem_root(selected);
        let dir_name = selected
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .trim();
        let named_suji = dir_name == "素记" || dir_name.eq_ignore_ascii_case("suji");
        let is_empty_dir = selected.is_dir()
            && fs::read_dir(selected)
                .map(|mut it| it.next().is_none())
                .unwrap_or(false);
        if !is_root && (named_suji || is_empty_dir) {
            return selected.to_path_buf();
        }
        selected.join("素记")
    }

    /// 切换或迁移数据目录：
    /// - 目标目录已包含既有笔记库时，仅切换配置指向该目录并完整保留两边数据（绝不拿空库覆盖旧笔记）；
    /// - 目标目录为全新空白目录时，将当前笔记与媒体原子迁移至目标目录。
    pub fn switch_or_migrate_data_to(&self, selected: &Path) -> Result<NoteStore, AppError> {
        let target = Self::resolve_selected_data_dir(selected);
        is_safe_data_dir(&target)?;
        let canonical_target = canonical_for_compare(&target);
        let canonical_current = canonical_for_compare(&self.data_dir);
        if canonical_target == canonical_current {
            return Ok(self.clone());
        }
        if Self::looks_like_note_library(&target) {
            let new_store = NoteStore::new(self.config_dir.clone(), target.clone());
            let mut config = new_store.load_config()?;
            config.data_dir = Some(target.to_string_lossy().to_string());
            new_store.save_config(config)?;
            new_store.ensure_storage()?;
            return Ok(new_store);
        }
        self.migrate_data_to(&target)
    }

    pub fn migrate_data_to(&self, new_data_dir: &Path) -> Result<NoteStore, AppError> {
        is_safe_data_dir(new_data_dir)?;
        let canonical_new = canonical_for_compare(new_data_dir);
        let canonical_current = canonical_for_compare(&self.data_dir);
        if canonical_new == canonical_current {
            return Ok(self.clone());
        }
        // 目标位于当前数据目录内部时，notes/images 等会被搬进自己的子目录，
        // 复制阶段自我递归、清理阶段连带删除新目录，必须拒绝
        if canonical_new.starts_with(&canonical_current) {
            return Err(AppError::new(
                "unsafePath",
                "新数据目录不能位于当前数据目录内部，请选择其他位置",
            ));
        }
        fs::create_dir_all(new_data_dir)?;

        // 第一阶段：只复制不删除。中途失败时源数据完好、配置不变，重试时覆盖续传
        for item in DATA_DIR_ITEMS {
            let src = self.data_dir.join(item);
            let dst = new_data_dir.join(item);
            if !src.exists() {
                continue;
            }
            if src.is_dir() {
                copy_dir_recursive(&src, &dst)?;
            } else {
                fs::copy(&src, &dst)?;
            }
        }

        // 第二阶段：切换配置指向新目录（提交点）
        invalidate_metadata_cache(&self.metadata_path());
        let new_store = NoteStore::new(self.config_dir.clone(), new_data_dir.to_path_buf());
        let mut config = new_store.load_config()?;
        config.background_image_path =
            remap_path_prefix(&config.background_image_path, &self.data_dir, new_data_dir);
        config.data_dir = Some(new_data_dir.to_string_lossy().to_string());
        new_store.save_config(config)?;

        // 第三阶段：清理旧位置。失败只会留下冗余副本，不影响新目录的数据，
        // 但需记录日志：否则用户可能困惑哪份是权威数据
        for item in DATA_DIR_ITEMS {
            let src = self.data_dir.join(item);
            if src.is_dir() {
                if let Err(error) = fs::remove_dir_all(&src) {
                    eprintln!(
                        "data migrated, but failed to clean up old directory {}: {error}",
                        src.display()
                    );
                }
            } else if src.is_file() {
                if let Err(error) = fs::remove_file(&src) {
                    eprintln!(
                        "data migrated, but failed to clean up old file {}: {error}",
                        src.display()
                    );
                }
            }
        }

        Ok(new_store)
    }

    // 跨重启自动迁移：config 持久化的 dataDir 与本次 resolve 的 self.data_dir 不一致时
    // （典型为修改 FLORAL_NOTEPAPER_DATA_DIR 环境变量），把旧位置数据搬到新位置。
    // 关键不变量：仅当新位置尚无用户数据时才迁移，否则保留两边、不合并，避免交叉污染。
    // 失败不阻断启动——记录日志后继续，旧数据仍在原地不会丢失
    fn migrate_data_dir_if_relocated(&self, config: &mut AppConfig) {
        let Some(ref last_dir) = config.data_dir else {
            return;
        };
        let old_dir = PathBuf::from(last_dir);
        if canonical_for_compare(&old_dir) == canonical_for_compare(&self.data_dir) {
            return;
        }
        if !old_dir.exists() {
            return;
        }
        match self.data_dir_has_user_data() {
            Ok(true) | Err(_) => return,
            Ok(false) => {}
        }
        eprintln!(
            "data dir relocated, migrating from {} to {}",
            old_dir.display(),
            self.data_dir.display()
        );
        for item in DATA_DIR_ITEMS {
            let src = old_dir.join(item);
            let dst = self.data_dir.join(item);
            if !src.exists() || dst.exists() {
                continue;
            }
            if let Err(error) = move_path(&src, &dst) {
                eprintln!(
                    "failed to migrate {item} from {} to {}: {}",
                    old_dir.display(),
                    self.data_dir.display(),
                    error.message
                );
            }
        }
        config.background_image_path =
            remap_path_prefix(&config.background_image_path, &old_dir, &self.data_dir);
    }

    // 新数据目录是否已有用户数据（config.json 不算，它属于配置目录、且可能与数据目录重合）
    fn data_dir_has_user_data(&self) -> Result<bool, AppError> {
        if !self.data_dir.exists() {
            return Ok(false);
        }
        for entry in fs::read_dir(&self.data_dir)? {
            let entry = entry?;
            let file_name = entry.file_name();
            let Some(name) = file_name.to_str() else {
                return Ok(true);
            };
            if name == "config.json" || name == MACOS_SHORTCUT_MIGRATION_MARKER {
                continue;
            }
            return Ok(true);
        }
        Ok(false)
    }
}

#[cfg(target_os = "macos")]
fn shortcuts_equal(left: &str, right: &str) -> bool {
    fn normalize(value: &str) -> String {
        value
            .chars()
            .filter(|ch| !ch.is_whitespace())
            .flat_map(|ch| ch.to_lowercase())
            .collect()
    }

    normalize(left) == normalize(right)
}

pub(crate) fn strip_utf8_bom(text: &str) -> &str {
    text.trim_start_matches('\u{feff}')
}

fn safe_file_stem(title: &str) -> String {
    let mut stem = String::new();
    let mut last_was_separator = false;

    for ch in title.trim().chars() {
        let should_separate = ch.is_whitespace()
            || matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*')
            || ch.is_control();

        if should_separate {
            if !stem.is_empty() && !last_was_separator {
                stem.push('_');
                last_was_separator = true;
            }
            continue;
        }

        stem.push(ch);
        last_was_separator = false;
        if stem.chars().count() >= 48 {
            break;
        }
    }

    stem.trim_matches('_').to_string()
}

fn count_words(content: &str) -> usize {
    content.chars().filter(|ch| !ch.is_whitespace()).count()
}

fn preview(content: &str) -> String {
    // v1.2.8：普通笔记正文是 HTML 片段，Markdown 笔记也可能含图片语法。
    // 先剥成纯文本，避免列表摘要里出现 `<p>` 或 `![](images/...)` 这类代码。
    sync_plain_text(content)
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .take(80)
        .collect()
}

/// 同步侧生成标题/摘要用的纯文本：剥离 HTML 标签与 Markdown 图片语法。
/// 旧笔记正文常是 HTML 与 Markdown 混排，直接截取会把 `<p><br></p>`、
/// `![](images/_shared/xxx.png)` 当成标题显示在列表里。
pub(crate) fn sync_plain_text(content: &str) -> String {
    let mut out = String::with_capacity(content.len());
    let mut chars = content.chars().peekable();
    let mut in_html_tag = false;
    while let Some(ch) = chars.next() {
        if in_html_tag {
            if ch == '>' {
                in_html_tag = false;
            }
            continue;
        }
        match ch {
            '<' => in_html_tag = true,
            // Markdown 图片 ![alt](url)：整段丢弃，用「图片」占位。
            '!' if chars.peek() == Some(&'[') => {
                chars.next();
                let mut depth = 1usize;
                while let Some(c) = chars.next() {
                    if c == '[' {
                        depth += 1;
                    } else if c == ']' {
                        depth -= 1;
                        if depth == 0 {
                            break;
                        }
                    }
                }
                if chars.peek() == Some(&'(') {
                    chars.next();
                    let mut parens = 1usize;
                    while let Some(c) = chars.next() {
                        if c == '(' {
                            parens += 1;
                        } else if c == ')' {
                            parens -= 1;
                            if parens == 0 {
                                break;
                            }
                        }
                    }
                }
                out.push_str(" [图片] ");
            }
            '`' => {}
            '\n' | '\r' => out.push(' '),
            c if c.is_whitespace() => {
                if !out.ends_with(' ') {
                    out.push(' ');
                }
            }
            c => out.push(c),
        }
    }
    let cleaned = out
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&");
    cleaned.split_whitespace().collect::<Vec<_>>().join(" ")
}

const MAX_NOTE_TAGS: usize = 20;
const MAX_TAG_CHARS: usize = 32;

fn is_tag_body_char(c: char) -> bool {
    c.is_alphanumeric() || c == '_' || c == '-' || c == '/' || c == '／'
}

fn is_hex_color_like(tag: &str) -> bool {
    matches!(tag.len(), 3 | 4 | 6 | 8) && tag.chars().all(|c| c.is_ascii_hexdigit())
}

pub(crate) fn sanitize_single_tag(raw: &str) -> Option<String> {
    let trimmed = raw
        .trim()
        .trim_start_matches(['#', '＃'])
        .trim()
        .trim_matches(['/', '／']);
    if trimmed.is_empty() {
        return None;
    }
    let mut normalized = String::new();
    let mut prev_slash = false;
    let mut count = 0usize;
    for ch in trimmed.chars() {
        if ch == '/' || ch == '／' {
            if prev_slash || normalized.is_empty() {
                continue;
            }
            prev_slash = true;
            normalized.push('/');
            count += 1;
        } else if is_tag_body_char(ch) {
            prev_slash = false;
            normalized.push(ch);
            count += 1;
        } else {
            break;
        }
        if count >= MAX_TAG_CHARS {
            break;
        }
    }
    let cleaned = normalized.trim_matches('/').to_string();
    if cleaned.is_empty() {
        return None;
    }
    Some(cleaned)
}

/// v1.9.0：规范化标签列表（去重、忽略大小写冲突、保留首次大小写、上限 20 个）。
pub(crate) fn normalize_tags<I>(raw: I) -> Vec<String>
where
    I: IntoIterator<Item = String>,
{
    let mut seen = BTreeSet::new();
    let mut out = Vec::new();
    for item in raw {
        if let Some(tag) = sanitize_single_tag(&item) {
            let key = tag.to_lowercase();
            if seen.insert(key) {
                out.push(tag);
                if out.len() >= MAX_NOTE_TAGS {
                    break;
                }
            }
        }
    }
    out
}

const MAX_PINNED_TAGS: usize = 64;

/// v4.0.1：规范化置顶印签有序列表（保留用户排序、大小写不敏感去重、上限 64 个）。
pub(crate) fn normalize_pinned_tags<I>(raw: I) -> Vec<String>
where
    I: IntoIterator<Item = String>,
{
    let mut seen = BTreeSet::new();
    let mut out = Vec::new();
    for item in raw {
        if let Some(tag) = sanitize_single_tag(&item) {
            let key = tag.to_lowercase();
            if seen.insert(key) {
                out.push(tag);
                if out.len() >= MAX_PINNED_TAGS {
                    break;
                }
            }
        }
    }
    out
}

fn rewrite_tag_for_rename(
    raw_tag: &str,
    old_segments_lower: &[String],
    new_tag: &str,
    include_children: bool,
) -> Option<String> {
    let clean = sanitize_single_tag(raw_tag)?;
    let segs: Vec<&str> = clean.split('/').collect();
    if segs.len() < old_segments_lower.len() {
        return Some(clean);
    }
    let prefix_matches = segs
        .iter()
        .zip(old_segments_lower.iter())
        .all(|(seg, target)| seg.to_lowercase() == *target);
    if !prefix_matches {
        return Some(clean);
    }
    if segs.len() == old_segments_lower.len() {
        return sanitize_single_tag(new_tag);
    }
    if !include_children {
        return Some(clean);
    }
    let tail = segs[old_segments_lower.len()..].join("/");
    sanitize_single_tag(&format!("{new_tag}/{tail}"))
}

fn matches_tag_for_delete(
    raw_tag: &str,
    target_segments_lower: &[String],
    include_children: bool,
) -> bool {
    let Some(clean) = sanitize_single_tag(raw_tag) else {
        return false;
    };
    let segs: Vec<&str> = clean.split('/').collect();
    if segs.len() < target_segments_lower.len() {
        return false;
    }
    if !include_children && segs.len() != target_segments_lower.len() {
        return false;
    }
    segs.iter()
        .zip(target_segments_lower.iter())
        .all(|(seg, target)| seg.to_lowercase() == *target)
}

fn strip_urls_for_tags(plain: &str) -> String {
    let chars: Vec<char> = plain.chars().collect();
    let mut out = String::with_capacity(plain.len());
    let mut i = 0usize;
    while i < chars.len() {
        let match_len = if starts_with_ascii_ignore_case(&chars[i..], "https://") {
            8
        } else if starts_with_ascii_ignore_case(&chars[i..], "http://") {
            7
        } else {
            0
        };
        if match_len > 0 {
            out.push(' ');
            i += match_len;
            while i < chars.len() && !is_url_terminator_for_tags(chars[i]) {
                i += 1;
            }
            continue;
        }
        out.push(chars[i]);
        i += 1;
    }
    out
}

fn starts_with_ascii_ignore_case(chars: &[char], prefix: &str) -> bool {
    let len = prefix.len();
    chars.len() >= len
        && chars[..len]
            .iter()
            .zip(prefix.bytes())
            .all(|(ch, b)| ch.is_ascii() && (*ch as u8).eq_ignore_ascii_case(&b))
}

fn is_url_terminator_for_tags(ch: char) -> bool {
    ch.is_whitespace()
        || matches!(
            ch,
            ')' | ']'
                | '>'
                | '"'
                | '\''
                | '）'
                | '】'
                | '》'
                | '，'
                | '。'
                | '、'
                | '；'
                | '！'
                | '？'
        )
}

/// v1.9.0：从 Markdown / HTML 富文本正文中自动解析 `#标签`（支持层级 `#交易/复盘`）。
/// 自动避开围栏代码块、行内代码、Markdown 标题（`# 标题`）、HTML 标签属性（如 `color:#fff`）、URL 锚点与十六进制色值。
pub(crate) fn extract_inline_tags(content: &str) -> Vec<String> {
    let mut cleaned = String::with_capacity(content.len());
    let mut in_fence = false;
    for line in content.lines() {
        let trimmed_start = line.trim_start();
        if trimmed_start.starts_with("```") || trimmed_start.starts_with("~~~") {
            in_fence = !in_fence;
            cleaned.push('\n');
            continue;
        }
        if in_fence {
            cleaned.push('\n');
            continue;
        }
        // 跳过 Markdown ATX 标题行首的 `# ` / `## ` 前缀，保留标题正文后半段可能出现的 `#标签`
        let mut rest = trimmed_start;
        let hashes = rest.bytes().take_while(|&b| b == b'#').count();
        if (1..=6).contains(&hashes) {
            let after = &rest[hashes..];
            if after.is_empty() || after.starts_with(' ') || after.starts_with('\t') {
                rest = after.trim_start();
            }
        }
        cleaned.push_str(rest);
        cleaned.push('\n');
    }

    // 剥离 HTML 标签与行内反引号代码，避免 `<span style="color:#f6f3ec">` 或 `` `#demo` `` 误触发
    let mut plain = String::with_capacity(cleaned.len());
    let mut in_html = false;
    let mut in_code = false;
    for ch in cleaned.chars() {
        if in_html {
            if ch == '>' {
                in_html = false;
                plain.push(' ');
            }
            continue;
        }
        if ch == '<' && !in_code {
            in_html = true;
            plain.push(' ');
            continue;
        }
        if ch == '`' {
            in_code = !in_code;
            plain.push(' ');
            continue;
        }
        if !in_code {
            plain.push(ch);
        }
    }

    let plain_no_urls = strip_urls_for_tags(&plain);
    let chars: Vec<char> = plain_no_urls.chars().collect();
    let mut found = Vec::new();
    let mut i = 0usize;
    while i < chars.len() {
        if chars[i] != '#' && chars[i] != '＃' {
            i += 1;
            continue;
        }
        let prev_ok = i == 0
            || chars[i - 1].is_whitespace()
            || !chars[i - 1].is_ascii()
            || matches!(
                chars[i - 1],
                '(' | '[' | '{' | ',' | ';' | ':' | '!' | '?' | '"' | '\'' | ')' | ']' | '}'
            );
        if !prev_ok || i + 1 >= chars.len() {
            i += 1;
            continue;
        }
        let first = chars[i + 1];
        if !first.is_alphanumeric() {
            i += 1;
            continue;
        }
        let mut j = i + 1;
        while j < chars.len() && is_tag_body_char(chars[j]) {
            j += 1;
        }
        let candidate: String = chars[i + 1..j].iter().collect();
        let trimmed = candidate.trim_matches(['/', '／']);
        // 跳过纯数字序号（如 `(#4)`、`#1`、`#42`）与十六进制色值（如 `#f6f3ec`）
        let all_ascii_digits = trimmed.chars().all(|c| c.is_ascii_digit());
        if !trimmed.is_empty() && !all_ascii_digits && !is_hex_color_like(trimmed) {
            found.push(trimmed.to_string());
        }
        i = j;
    }

    normalize_tags(found)
}

/// 合并已有显式标签与正文 `#标签` 的增量变化（真差分）：
/// 仅移除正文中新删掉的 `#标签`、仅追加正文中新写入的 `#标签`；
/// 用户曾主动点 × 删除过的标签即使仍留在正文中也绝不再复活。
fn merge_manual_and_inline_tags(
    current: &[String],
    prev_inline: &[String],
    next_inline: &[String],
) -> Vec<String> {
    let prev_keys: BTreeSet<String> = prev_inline.iter().map(|t| t.to_lowercase()).collect();
    let next_keys: BTreeSet<String> = next_inline.iter().map(|t| t.to_lowercase()).collect();
    let removed_keys: BTreeSet<String> = prev_keys.difference(&next_keys).cloned().collect();

    let mut merged: Vec<String> = current
        .iter()
        .filter(|t| !removed_keys.contains(&t.to_lowercase()))
        .cloned()
        .collect();
    for tag in next_inline {
        if !prev_keys.contains(&tag.to_lowercase()) {
            merged.push(tag.clone());
        }
    }
    normalize_tags(merged)
}

fn percent_decode_utf8(input: &str) -> Option<String> {
    if !input.contains('%') {
        return None;
    }
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    let mut changed = false;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (
                (bytes[i + 1] as char).to_digit(16),
                (bytes[i + 2] as char).to_digit(16),
            ) {
                out.push(((hi << 4) | lo) as u8);
                i += 3;
                changed = true;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    if !changed {
        return None;
    }
    String::from_utf8(out).ok()
}

pub(crate) fn collect_referenced_media_into(content: &str, out: &mut BTreeSet<String>) {
    const PREFIXES: &[&str] = &["images/", "attachments/", "audio/"];
    if !PREFIXES.iter().any(|p| content.contains(p)) {
        return;
    }
    let bytes = content.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        let Some(matched_prefix) = PREFIXES
            .iter()
            .find(|p| bytes[i..].starts_with(p.as_bytes()))
        else {
            i += 1;
            continue;
        };
        let prev_ok = i == 0
            || matches!(
                bytes[i - 1],
                b'/' | b'(' | b'<' | b'"' | b'\'' | b'=' | b':' | b' ' | b'\t' | b'\n' | b'\r'
            );
        if !prev_ok {
            i += matched_prefix.len();
            continue;
        }
        let mut end = i + matched_prefix.len();
        while end < bytes.len()
            && !matches!(
                bytes[end],
                b')' | b'"' | b'\'' | b'>' | b'<' | b'\r' | b'\n' | b'\t' | b';'
            )
        {
            end += 1;
        }
        if let Ok(raw_slice) = std::str::from_utf8(&bytes[i..end]) {
            let normalized = raw_slice
                .trim_end()
                .replace('\\', "/")
                .trim_start_matches('/')
                .to_string();
            if normalized.len() > matched_prefix.len() {
                if let Some(decoded) = percent_decode_utf8(&normalized) {
                    out.insert(decoded);
                }
                out.insert(normalized);
            }
        }
        i = end;
    }
}

/// 从多篇笔记正文中提取引用的相对媒体路径集合（`images/...`、`attachments/...`、`audio/...`）。
pub fn collect_referenced_media_from_contents<'a>(
    contents: impl IntoIterator<Item = &'a str>,
) -> BTreeSet<String> {
    let mut out = BTreeSet::new();
    for content in contents {
        collect_referenced_media_into(content, &mut out);
    }
    out
}

/// v4.0.1：未完成清单自动印签名称（与双端预置印签一致）。
pub const AUTO_TODO_TAG: &str = "待办";

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(crate) struct ChecklistStats {
    pub unchecked: usize,
    pub checked: usize,
}

impl ChecklistStats {
    pub(crate) fn has_unchecked(self) -> bool {
        self.unchecked > 0
    }

    pub(crate) fn all_completed(self) -> bool {
        self.unchecked == 0 && self.checked > 0
    }
}

/// v4.0.1：解析 Markdown 正文中的 GFM 待办清单完成度（自动跳过围栏代码块与普通富文本笔记）。
/// 兼容无序（`-`/`*`/`+`）、有序（`1.`/`1)`）、嵌套缩进与引用块（`> - [ ]`）内的任务项，
/// 要求 `]` 后为行尾或空白字符，避免将 `- [x](https://...)` 链接误判为待办清单。
pub(crate) fn extract_checklist_stats(content: &str, kind: &str) -> ChecklistStats {
    if normalize_kind(kind) == "plain" {
        return ChecklistStats::default();
    }
    let mut stats = ChecklistStats::default();
    let mut fence: Option<(u8, usize)> = None;

    for raw_line in content.lines() {
        let mut rest = raw_line.trim_start_matches([' ', '\t']);
        if let Some((fence_ch, fence_len)) = fence {
            let leading = rest.bytes().take_while(|&b| b == fence_ch).count();
            if leading >= fence_len && rest[leading..].trim().is_empty() {
                fence = None;
            }
            continue;
        } else if rest.starts_with("```") || rest.starts_with("~~~") {
            let fence_ch = rest.as_bytes()[0];
            let fence_len = rest.bytes().take_while(|&b| b == fence_ch).count();
            fence = Some((fence_ch, fence_len));
            continue;
        }

        while let Some(after_quote) = rest.strip_prefix('>') {
            rest = after_quote.trim_start_matches([' ', '\t']);
        }

        let after_marker = match rest.as_bytes().first().copied() {
            Some(b'-' | b'*' | b'+') => {
                let tail = &rest[1..];
                if tail.starts_with(' ') || tail.starts_with('\t') {
                    Some(tail.trim_start_matches([' ', '\t']))
                } else {
                    None
                }
            }
            Some(first) if first.is_ascii_digit() => {
                let digits = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
                if (1..=9).contains(&digits) {
                    let after_digits = &rest[digits..];
                    if after_digits.starts_with('.') || after_digits.starts_with(')') {
                        let tail = &after_digits[1..];
                        if tail.starts_with(' ') || tail.starts_with('\t') {
                            Some(tail.trim_start_matches([' ', '\t']))
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                } else {
                    None
                }
            }
            _ => None,
        };

        let Some(after_marker) = after_marker else {
            continue;
        };

        let bytes = after_marker.as_bytes();
        if bytes.len() < 3 || bytes[0] != b'[' || bytes[2] != b']' {
            continue;
        }
        if !after_marker[3..]
            .chars()
            .next()
            .map_or(true, char::is_whitespace)
        {
            continue;
        }
        match bytes[1] {
            b' ' => stats.unchecked += 1,
            b'x' | b'X' => stats.checked += 1,
            _ => {}
        }
    }

    stats
}

fn extract_initial_tags(content: &str, kind: &str) -> Vec<String> {
    let mut tags = extract_inline_tags(content);
    if extract_checklist_stats(content, kind).has_unchecked()
        && !tags.iter().any(|t| t == AUTO_TODO_TAG)
    {
        tags.push(AUTO_TODO_TAG.to_string());
    }
    normalize_tags(tags)
}

/// 根据待办清单状态差分维护「待办」自动印签：
/// - 从无未完成清单变为有未完成清单、或新增了未完成项、或存量笔记首次初始化 → 自动打标「待办」；
/// - 清单全部完成（checked > 0 && unchecked == 0）或原本的未完成清单被全部清空 → 自动去标「待办」（正文显式写 `#待办` 除外）；
/// - 无清单笔记手动打的「待办」以及用户在未完成项数未增加时手动 × 删掉的「待办」均严格尊重，不误删、不反复复活。
fn reconcile_todo_tag(
    mut tags: Vec<String>,
    prev_checklist: ChecklistStats,
    next_checklist: ChecklistStats,
    next_inline_tags: &[String],
    was_todo_initialized: bool,
) -> Vec<String> {
    let has_inline_todo = next_inline_tags.iter().any(|t| t == AUTO_TODO_TAG);
    if next_checklist.has_unchecked() {
        if !was_todo_initialized
            || !prev_checklist.has_unchecked()
            || next_checklist.unchecked > prev_checklist.unchecked
        {
            if !tags.iter().any(|t| t == AUTO_TODO_TAG) {
                tags.push(AUTO_TODO_TAG.to_string());
            }
        }
    } else if next_checklist.all_completed()
        || (prev_checklist.has_unchecked() && !next_checklist.has_unchecked())
    {
        if !has_inline_todo {
            tags.retain(|t| t != AUTO_TODO_TAG);
        }
    }
    normalize_tags(tags)
}

const LEADING_COVER_TEXT_CHAR_LIMIT: usize = 30;

fn is_leading_block_break_tag(tag_inner: &str) -> bool {
    let trimmed = tag_inner.trim_start();
    let after_slash = trimmed.strip_prefix('/').unwrap_or(trimmed).trim_start();
    let name: String = after_slash
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric())
        .collect();
    if name.is_empty() {
        return false;
    }
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "div" | "p" | "br" | "li" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6"
    )
}

fn is_prefix_within_leading_cover_limit(prefix: &str, title: &str) -> bool {
    // 1:1 对齐 Android CoverMetaCache.isLeadingCoverInContent（UTF-8 字符级安全扫描，严禁固定字节切片）
    let mut normalized = String::with_capacity(prefix.len());
    let mut chars = prefix.char_indices().peekable();
    while let Some((idx, ch)) = chars.next() {
        if ch == '<' {
            if let Some(rel_end) = prefix[idx + 1..].find('>') {
                let inner = &prefix[idx + 1..idx + 1 + rel_end];
                normalized.push(if is_leading_block_break_tag(inner) {
                    '\n'
                } else {
                    ' '
                });
                let close_idx = idx + 1 + rel_end;
                while let Some(&(next_idx, _)) = chars.peek() {
                    if next_idx <= close_idx {
                        chars.next();
                    } else {
                        break;
                    }
                }
                continue;
            }
        }
        normalized.push(ch);
    }

    let decoded = normalized
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&");

    let clean_title = title.trim();
    let lines: Vec<String> = decoded
        .lines()
        .map(|line| {
            line.trim()
                .trim_start_matches(|c: char| {
                    matches!(c, '#' | '>' | '*' | '-' | '+' | '`') || c.is_whitespace()
                })
                .trim()
                .to_string()
        })
        .filter(|line| !line.is_empty())
        .collect();

    let effective_lines = if !clean_title.is_empty()
        && lines
            .first()
            .is_some_and(|first| first.to_lowercase() == clean_title.to_lowercase())
    {
        &lines[1..]
    } else {
        &lines[..]
    };

    let leading_non_ws_chars: usize = effective_lines
        .iter()
        .map(|line| line.chars().filter(|c| !c.is_whitespace()).count())
        .sum();
    leading_non_ws_chars <= LEADING_COVER_TEXT_CHAR_LIMIT
}

fn is_leading_cover_in_content(content: &str, title: &str) -> bool {
    extract_cover_meta(content, title).1.unwrap_or(false)
}

fn extract_cover_meta(content: &str, title: &str) -> (Option<String>, Option<bool>) {
    match extract_cover_image_with_offset(content) {
        Some((src, offset)) => {
            let leading = is_prefix_within_leading_cover_limit(&content[..offset], title);
            (Some(src), Some(leading))
        }
        None => (None, None),
    }
}

#[cfg(test)]
fn extract_cover_image(content: &str) -> Option<String> {
    extract_cover_image_with_offset(content).map(|(src, _)| src)
}

fn extract_cover_image_with_offset(content: &str) -> Option<(String, usize)> {
    fn valid_src(raw: &str) -> Option<String> {
        let trimmed = raw
            .trim()
            .trim_matches(|c| c == '"' || c == '\'' || c == '<' || c == '>');
        if trimmed.is_empty() {
            return None;
        }
        // Markdown 允许 `![](path "title")`，取第一个空白前的实际路径（data URI 除外）
        let url = if trimmed.starts_with("data:") {
            trimmed
        } else {
            trimmed.split_whitespace().next().unwrap_or("")
        };
        if url.is_empty() {
            return None;
        }
        let lower = url.to_ascii_lowercase();
        if lower.starts_with("data:image/") {
            if url.len() > MAX_INLINE_COVER_DATA_URI_BYTES {
                return None;
            }
            return Some(url.to_string());
        }
        if lower.starts_with("images/")
            || lower.starts_with("/images/")
            || lower.starts_with("attachments/")
            || lower.starts_with("/attachments/")
            || lower.starts_with("http://")
            || lower.starts_with("https://")
        {
            Some(url.to_string())
        } else {
            None
        }
    }

    fn extract_attr(tag: &str, name: &str) -> Option<String> {
        let lower = tag.to_ascii_lowercase();
        let needle = format!("{name}=");
        let mut search_from = 0usize;
        while let Some(rel) = lower[search_from..].find(&needle) {
            let start = search_from + rel;
            let prev_ok = start == 0
                || tag.as_bytes()[start - 1].is_ascii_whitespace()
                || tag.as_bytes()[start - 1] == b'<';
            if !prev_ok {
                search_from = start + needle.len();
                continue;
            }
            let val_start = start + needle.len();
            let rest = tag[val_start..].trim_start();
            if let Some(first) = rest.chars().next() {
                if first == '"' || first == '\'' {
                    let after_quote = &rest[1..];
                    if let Some(end_q) = after_quote.find(first) {
                        return Some(after_quote[..end_q].to_string());
                    }
                } else {
                    let end = rest
                        .find(|c: char| c.is_ascii_whitespace() || c == '>' || c == '/')
                        .unwrap_or(rest.len());
                    return Some(rest[..end].to_string());
                }
            }
            break;
        }
        None
    }

    let bytes = content.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        // 1) Markdown 图片：![...](url)
        if bytes[i] == b'!' && i + 1 < bytes.len() && bytes[i + 1] == b'[' {
            let mut j = i + 2;
            let mut depth = 1usize;
            while j < bytes.len() && depth > 0 {
                if bytes[j] == b'[' {
                    depth += 1;
                } else if bytes[j] == b']' {
                    depth -= 1;
                }
                j += 1;
            }
            if depth == 0 && j < bytes.len() && bytes[j] == b'(' {
                let url_start = j + 1;
                let mut k = url_start;
                let mut parens = 1usize;
                while k < bytes.len() && parens > 0 {
                    if bytes[k] == b'(' {
                        parens += 1;
                    } else if bytes[k] == b')' {
                        parens -= 1;
                    }
                    k += 1;
                }
                if parens == 0 && k > url_start {
                    if let Some(src) = valid_src(&content[url_start..k - 1]) {
                        return Some((src, i));
                    }
                }
                i = k;
                continue;
            }
        }
        // 2) HTML <img ...>（按字节切片比对，避免 `<a中>` 落入多字节 UTF-8 中间引发 panic）
        if bytes[i] == b'<'
            && i + 4 < bytes.len()
            && bytes[i + 1..i + 4].eq_ignore_ascii_case(b"img")
            && bytes[i + 4].is_ascii_whitespace()
        {
            if let Some(rel_end) = content[i..].find('>') {
                let tag = &content[i..=i + rel_end];
                for attr in ["data-floral-src", "data-floral-image", "src"] {
                    if let Some(raw) = extract_attr(tag, attr) {
                        if let Some(src) = valid_src(&raw) {
                            return Some((src, i));
                        }
                    }
                }
                i += rel_end + 1;
                continue;
            }
        }
        i += 1;
    }
    None
}

/// v3.0.0：判断正文是否包含内嵌语音录音（`<audio ...>` 标签或 `audio/...` 本地录音引用）。
fn extract_has_audio(content: &str) -> bool {
    let bytes = content.as_bytes();
    contains_ascii_ignore_case(bytes, b"<audio") || contains_ascii_ignore_case(bytes, b"audio/")
}

fn id_from_file_name(file_name: &str) -> Option<String> {
    let stem = file_name.strip_suffix(".md")?;
    Some(
        stem.split_once('_')
            .map(|(id, _)| id.to_string())
            .unwrap_or_else(|| stem.to_string()),
    )
}

fn infer_title(file_name: &str, content: &str) -> String {
    if let Some(title) = content
        .lines()
        .find_map(|line| line.trim().strip_prefix("# ").map(str::trim))
        .filter(|title| !title.is_empty())
    {
        return title.to_string();
    }

    let stem = file_name.strip_suffix(".md").unwrap_or(file_name);
    stem.split_once('_')
        .map(|(_, title)| title.replace('_', " "))
        .unwrap_or_default()
}

fn is_markdown_path(path: &Path) -> bool {
    path.extension()
        .and_then(|extension| extension.to_str())
        .map(|extension| extension.eq_ignore_ascii_case("md"))
        .unwrap_or(false)
}

fn imported_markdown_title(path: &Path, content: &str) -> String {
    let first_line = content.lines().next().unwrap_or_default();
    let first_line = first_line.trim_start_matches('\u{feff}').trim_start();

    if let Some(title) = first_line
        .strip_prefix("# ")
        .map(str::trim)
        .filter(|title| !title.is_empty())
    {
        return title.to_string();
    }

    path.file_stem()
        .and_then(|file_stem| file_stem.to_str())
        .map(str::trim)
        .filter(|title| !title.is_empty())
        .unwrap_or("导入笔记")
        .to_string()
}

fn default_note_auto_save() -> bool {
    true
}

fn default_note_surface_auto_save() -> bool {
    true
}

fn default_tile_color() -> String {
    "#f6f3ec".into()
}

fn default_tile_color_mode() -> String {
    "system".into()
}

fn default_theme() -> String {
    "system".into()
}

fn default_paper_theme() -> String {
    "xuan".into()
}

fn default_accent_mode() -> String {
    "paper".into()
}

const STATIC_PAPER_THEMES: [&str; 5] =
    ["xuan", "frost", "bamboo-mist", "parchment-dark", "pine-ink"];

/// Stage C3：纸色与「莫奈彩韵」解耦并无损迁移旧配置 `paperTheme == "monet"`。
pub(crate) fn normalize_appearance_config(config: &mut AppConfig) -> bool {
    let mut changed = false;
    let is_dark = config.theme == "dark";
    let fallback_paper = if is_dark { "pine-ink" } else { "xuan" };

    if config.paper_theme == "monet" {
        config.paper_theme = fallback_paper.into();
        config.accent_mode = "monet".into();
        changed = true;
    } else if !STATIC_PAPER_THEMES.contains(&config.paper_theme.as_str()) {
        config.paper_theme = fallback_paper.into();
        changed = true;
    }

    if config.accent_mode != "paper" && config.accent_mode != "monet" {
        config.accent_mode = default_accent_mode();
        changed = true;
    }

    changed
}

fn default_paper_texture() -> String {
    "subtle".into()
}

fn default_note_kind() -> String {
    "markdown".into()
}

fn default_reading_width() -> String {
    "comfortable".into()
}

fn default_font_size() -> u32 {
    14
}

fn default_font_choice() -> String {
    "harmony".into()
}

fn default_surface_font_size() -> u32 {
    14
}

fn default_tab_indent_size() -> u32 {
    2
}

fn default_external_file_auto_save() -> bool {
    true
}

fn default_background_fit() -> String {
    "cover".into()
}

fn default_background_dim() -> f64 {
    0.25
}

fn default_background_blur() -> f64 {
    0.0
}

fn default_background_scale() -> f64 {
    1.0
}

fn default_background_position() -> f64 {
    50.0
}

fn default_remember_surface_size() -> bool {
    true
}

fn default_tile_ctrl_close() -> bool {
    true
}

fn default_split_scroll_sync() -> bool {
    true
}

fn default_toggle_visibility_shortcut() -> String {
    String::new()
}

fn default_open_at_cursor() -> bool {
    true
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PendingOcrImage {
    pub media_ref: String,
    pub abs_path: String,
    pub media_sha256: String,
    pub note_ids: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OcrLibrarySummary {
    pub total_images: usize,
    pub completed_images: usize,
    pub pending_images: usize,
    #[serde(default)]
    pub legacy_engine_images: usize,
}

fn default_locale() -> String {
    "zh-CN".into()
}

fn default_render_html_markdown() -> bool {
    true
}

/// 旧版（含参考实现）把粘贴的图片写成 HTML `<img src="images/_shared/...">`。
/// 在「编辑」视图里它是一大串代码；关闭 HTML 渲染时预览也会把它当纯文本。
/// 读取笔记时把本地图片标签转成等价的 Markdown 图片语法：编辑器只剩短引用，
/// 预览直接出图。转换是纯字符串、幂等，两端各自执行后正文一致，不制造同步冲突。
fn migrate_html_image_tags(content: &str) -> String {
    let lower = content.to_ascii_lowercase();
    let mut out = String::with_capacity(content.len());
    let mut cursor = 0usize;
    while let Some(offset) = lower[cursor..].find("<img") {
        let start = cursor + offset;
        // 只处理真正的 <img ...> 标签，跳过 <image> 之类的误匹配。
        let after_tag_name = lower.as_bytes().get(start + 4).copied();
        if !matches!(
            after_tag_name,
            Some(b' ' | b'\t' | b'\r' | b'\n' | b'/' | b'>')
        ) {
            out.push_str(&content[cursor..start + 4]);
            cursor = start + 4;
            continue;
        }
        let Some(end_offset) = lower[start..].find('>') else {
            break;
        };
        let end = start + end_offset + 1;
        let tag = &content[start..end];
        // v3.0.3：用户在 Markdown 预览中主动拖拽缩放图片后会持久化为 `<img ... width="XX%" />`；
        // 读取迁移时必须保留带百分比宽度的主动缩放标签，绝不能抹回 `![]()` 导致刚调好的比例被还原。
        let has_explicit_percent_width = html_attr(tag, "width")
            .map(|w| is_percent_width_attr(&w))
            .unwrap_or(false);
        if !has_explicit_percent_width {
            if let Some(src) = html_attr(tag, "src").filter(|value| is_local_image_ref(value)) {
                let alt = html_attr(tag, "alt").unwrap_or_default();
                out.push_str(&content[cursor..start]);
                // 前后空行：旧笔记里 <img> 常夹在 <div>/<p> 中间，Markdown 会把整行当
                // HTML 块、把 ![]() 当纯文本。独立成段后 react-markdown 才会渲染成图片。
                out.push_str(&format!("\n\n![{alt}]({src})\n\n"));
                cursor = end;
                continue;
            }
        }
        out.push_str(&content[cursor..end]);
        cursor = end;
    }
    out.push_str(&content[cursor..]);
    out
}

fn is_percent_width_attr(value: &str) -> bool {
    let trimmed = value.trim();
    let Some(num) = trimmed.strip_suffix('%') else {
        return false;
    };
    !num.is_empty()
        && num
            .parse::<f64>()
            .is_ok_and(|v| v.is_finite() && v > 0.0 && v <= 100.0)
}

fn is_local_image_ref(src: &str) -> bool {
    let value = src.trim().replace('\\', "/");
    let lower = value.to_ascii_lowercase();
    lower.starts_with("images/")
        || lower.starts_with("/images/")
        || lower.starts_with("attachments/")
        || lower.starts_with("/attachments/")
}

/// 把夹在 HTML/正文里的本地 Markdown 图片引用拆成独立段落。
///
/// 旧版笔记常是 `<div>文字![](images/_shared/a.png)文字</div>`：CommonMark 把
/// 整行判为 HTML 块，其中的 `![]()` 只是普通文本，预览仍显示「一串代码」。
/// 逐行扫描本地图片引用，与前后文字用空行分隔；已经是独立图片行的保持不变。
/// 纯字符串变换、幂等，两端结果一致。
fn isolate_markdown_images(content: &str) -> String {
    let mut out = String::with_capacity(content.len() + 32);
    for (index, line) in content.split('\n').enumerate() {
        if index > 0 {
            out.push('\n');
        }
        let mut segments: Vec<&str> = Vec::new();
        let mut cursor = 0usize;
        let mut text_start = 0usize;
        let mut found = false;
        while let Some(offset) = line[cursor..].find("![") {
            let start = cursor + offset;
            let Some(alt_offset) = line[start..].find("](") else {
                break;
            };
            let alt_end = start + alt_offset;
            let Some(paren_offset) = line[alt_end + 2..].find(')') else {
                break;
            };
            let end = alt_end + 2 + paren_offset + 1;
            let image = &line[start..end];
            cursor = end;
            if !is_local_image_ref_token(image) {
                continue;
            }
            found = true;
            let before = line[text_start..start].trim();
            if !before.is_empty() {
                segments.push(before);
            }
            segments.push(image);
            text_start = end;
        }
        if !found {
            out.push_str(line);
            continue;
        }
        let tail = line[text_start..].trim();
        if !tail.is_empty() {
            segments.push(tail);
        }
        out.push_str(&segments.join("\n\n"));
    }
    out
}

fn is_local_image_ref_token(image: &str) -> bool {
    image.contains("images/") || image.contains("attachments/") || image.contains("data:image/")
}

fn has_non_isolated_local_image(content: &str) -> bool {
    for line in content.split('\n') {
        if !line.contains("![") {
            continue;
        }
        let mut cursor = 0usize;
        let mut text_start = 0usize;
        let mut count = 0usize;
        let mut single_token = "";
        while let Some(offset) = line[cursor..].find("![") {
            let start = cursor + offset;
            let Some(alt_offset) = line[start..].find("](") else {
                break;
            };
            let alt_end = start + alt_offset;
            let Some(paren_offset) = line[alt_end + 2..].find(')') else {
                break;
            };
            let end = alt_end + 2 + paren_offset + 1;
            let image = &line[start..end];
            cursor = end;
            if !is_local_image_ref_token(image) {
                continue;
            }
            if !line[text_start..start].trim().is_empty() {
                return true;
            }
            count += 1;
            if count > 1 {
                return true;
            }
            single_token = image;
            text_start = end;
        }
        if count == 1 && (!line[text_start..].trim().is_empty() || line != single_token) {
            return true;
        }
    }
    false
}

fn is_legacy_cleanup_tag_name(name: &str) -> bool {
    matches!(
        name,
        "br" | "p"
            | "/p"
            | "div"
            | "/div"
            | "section"
            | "/section"
            | "blockquote"
            | "/blockquote"
            | "hr"
            | "h1"
            | "/h1"
            | "h2"
            | "/h2"
            | "h3"
            | "/h3"
            | "h4"
            | "/h4"
            | "h5"
            | "/h5"
            | "h6"
            | "/h6"
            | "span"
            | "/span"
            | "u"
            | "/u"
            | "b"
            | "/b"
            | "strong"
            | "/strong"
            | "i"
            | "/i"
            | "em"
            | "/em"
            | "font"
            | "/font"
            | "center"
            | "/center"
            | "mark"
            | "/mark"
    )
}

fn has_legacy_cleanup_html_tag(content: &str) -> bool {
    let bytes = content.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'<' {
            if let Some(rel) = content[i..].find('>') {
                let tag = &content[i..=i + rel];
                if is_legacy_cleanup_tag_name(html_tag_name(tag).as_str()) {
                    return true;
                }
                i += rel + 1;
                continue;
            }
            return false;
        }
        i += 1;
    }
    false
}

/// 精准判断 Markdown 笔记在 `notes_get` 打开时是否确实需要跑旧版图片/HTML 迁移，
/// 避免每篇已含正常独立 `![](images/...)` 的笔记每次打开都二次读盘并跑 5 遍全文变换。
pub fn needs_image_migration(kind: &str, content: &str) -> bool {
    if kind == "plain" {
        return false;
    }
    if content.contains("data:image/") || contains_ascii_ignore_case(content.as_bytes(), b"<img") {
        return true;
    }
    if !(content.contains("images/") || content.contains("attachments/")) {
        return false;
    }
    content.contains("&nbsp;")
        || content.contains("\n\n\n")
        || has_legacy_cleanup_html_tag(content)
        || has_non_isolated_local_image(content)
}

/// 把 3 个及以上连续换行折叠成 2 个（空行规范化）。
///
/// 必须一次到位且幂等：早期实现用 `replace("\n\n\n\n", "\n\n")`，遇到 6 个
/// 换行会先变 4 个、再变 2 个，导致每次读笔记内容都变、反复写盘并制造同步冲突。
fn normalize_blank_lines(content: &str) -> String {
    let mut out = String::with_capacity(content.len());
    let mut newline_run = 0usize;
    for ch in content.chars() {
        if ch == '\n' {
            newline_run += 1;
            if newline_run <= 2 {
                out.push('\n');
            }
        } else {
            newline_run = 0;
            out.push(ch);
        }
    }
    out
}

/// 取 HTML 标签名（含闭合斜杠），小写。非标签返回空串。
fn html_tag_name(tag: &str) -> String {
    let inner = tag
        .trim_start_matches('<')
        .trim_end_matches('>')
        .trim_end_matches('/')
        .trim();
    let closing = inner.starts_with('/');
    let raw = inner.trim_start_matches('/');
    let name: String = raw
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric())
        .collect::<String>()
        .to_ascii_lowercase();
    if name.is_empty() {
        return String::new();
    }
    if closing {
        format!("/{name}")
    } else {
        name
    }
}

/// 把旧版笔记里残留的 HTML 排版标签转成等价的 Markdown / 空行。
///
/// 编辑区是原生 textarea，`<p>文字</p><div><br></div>` 在用户眼里就是「一堆代码」。
/// 上一版只把 `<img>` 换成 `![]()`，其余标签仍在，所以编辑区始终不干净。
/// 这里按标签名做无损语义转换：块级 → 空行，`<br>` → 换行，纯样式内联标签
/// （span/u/b/strong/i/em/font/center/mark）→ 直接丢弃只留文字；无法识别的标签
/// （table/自定义标签/注释）原样保留，避免破坏用户手写内容。
/// 纯字符串变换、幂等，两端各自执行结果一致。
fn cleanup_html_markup(content: &str) -> String {
    let mut out = String::with_capacity(content.len());
    let mut i = 0usize;
    while i < content.len() {
        if content.as_bytes()[i] == b'<' {
            if let Some(rel) = content[i..].find('>') {
                let end = i + rel + 1;
                let tag = &content[i..end];
                match html_tag_name(tag).as_str() {
                    "br" => out.push('\n'),
                    "p" | "/p" | "div" | "/div" | "section" | "/section" | "blockquote"
                    | "/blockquote" | "hr" | "h1" | "/h1" | "h2" | "/h2" | "h3" | "/h3" | "h4"
                    | "/h4" | "h5" | "/h5" | "h6" | "/h6" => out.push_str("\n\n"),
                    "span" | "/span" | "u" | "/u" | "b" | "/b" | "strong" | "/strong" | "i"
                    | "/i" | "em" | "/em" | "font" | "/font" | "center" | "/center" | "mark"
                    | "/mark" => {}
                    _ => out.push_str(tag),
                }
                i = end;
                continue;
            }
        }
        let ch = content[i..].chars().next().unwrap_or('\n');
        out.push(ch);
        i += ch.len_utf8();
    }
    normalize_blank_lines(&out.replace("&nbsp;", " "))
}

/// 从 HTML 标签里读取属性值（支持单/双引号）。校验前导词边界 + 属性名 + '='，
/// 避免把 `srcset`、`data-floral-src` 或 `data-floral-image` 误判为 `src`。
fn html_attr(tag: &str, name: &str) -> Option<String> {
    let lower = tag.to_ascii_lowercase();
    let mut pos = 0usize;
    while let Some(offset) = lower[pos..].find(name) {
        let at = pos + offset;
        let valid_boundary = at > 0
            && matches!(
                tag.as_bytes()[at - 1],
                b' ' | b'\t' | b'\r' | b'\n' | b'"' | b'\'' | b'/'
            );
        if valid_boundary && tag.as_bytes().get(at + name.len()).copied() == Some(b'=') {
            let rest = tag.get(at + name.len() + 1..)?.trim_start();
            let quote = rest.chars().next()?;
            if quote == '"' || quote == '\'' {
                let inner = rest.get(1..)?;
                if let Some(end) = inner.find(quote) {
                    return Some(inner[..end].to_string());
                }
            }
        }
        pos = at + name.len();
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, path::PathBuf};

    fn test_root(name: &str) -> PathBuf {
        let base = std::env::var_os("FLORAL_NOTEPAPER_TEST_TEMP_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|| std::env::temp_dir().join("floral-notepaper-rust-tests"));
        let root = base.join(name);
        if root.exists() {
            fs::remove_dir_all(&root).expect("remove stale test root");
        }
        fs::create_dir_all(&root).expect("create test root");
        root
    }

    fn test_store(name: &str) -> NoteStore {
        let root = test_root(name);
        let store = NoteStore::new(root.clone(), root);
        // Seed an isolated config before exercising storage. Without this,
        // load_config performs the production legacy scan and can migrate a
        // developer's real 花笺 data into the test directory on macOS.
        write_json_atomic(&store.config_path(), &store.default_config())
            .expect("seed isolated test config");
        store
    }

    /// v1.3.0：软删除必须保留正文与同步快照，恢复后回到主列表。
    #[test]
    fn soft_delete_keeps_body_for_sync_and_restore_clears_marker() {
        let store = test_store("soft-delete-recycle");
        let created = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "回收站笔记".into(),
                content: "正文必须保留".into(),
                category: String::new(),
            })
            .expect("create note");
        let id = created.id.clone();

        store.soft_delete_note(&id).expect("soft delete");
        assert!(store.list_notes().unwrap().is_empty(), "软删后主列表应为空");
        assert_eq!(store.list_trash_notes().unwrap().len(), 1);
        let snapshot = store.sync_snapshot().expect("sync snapshot");
        assert!(
            snapshot
                .iter()
                .any(|(doc_id, body)| doc_id == &id && body == "正文必须保留"),
            "软删笔记正文必须仍参与同步，否则对端回收站拿不到正文"
        );
        let meta = store.sync_get_meta(&id);
        assert!(meta.deleted_at > 0, "删除标记要写进同步元数据");
        assert!(
            meta.updated_at > created.updated_at.timestamp_millis(),
            "LWW 时钟必须推进"
        );

        store.restore_note(&id).expect("restore");
        assert_eq!(store.list_notes().unwrap().len(), 1);
        assert!(store.list_trash_notes().unwrap().is_empty());
        assert_eq!(store.sync_get_meta(&id).deleted_at, 0);
        assert!(
            store.sync_get_meta(&id).updated_at > meta.updated_at,
            "恢复也要推进时钟"
        );
    }

    /// v1.3.0：分类路径允许多级，但拒绝路径穿越。
    #[test]
    fn multi_level_categories_are_enumerated_and_paths_stay_safe() {
        let store = test_store("multi-level-category");
        store
            .create_category("交易笔记/Brahim/基础课程")
            .expect("nested category");
        let categories = store.list_categories().expect("list categories");
        assert!(categories.contains(&"交易笔记".to_string()));
        assert!(categories.contains(&"交易笔记/Brahim".to_string()));
        assert!(categories.contains(&"交易笔记/Brahim/基础课程".to_string()));
        assert!(
            store.create_category("交易笔记/../越界").is_err(),
            "必须拒绝 .. 路径穿越"
        );
        assert!(
            store.create_category("C:////Windows").is_err(),
            "必须拒绝 Windows 分隔符"
        );

        let created = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "多级分类笔记".into(),
                content: "hello".into(),
                category: "交易笔记/Brahim/基础课程".into(),
            })
            .expect("create nested note");
        let path = store.note_path_in_category(&created.file_name, &created.category);
        assert!(path.exists(), "正文应落在多级子目录");
        assert_eq!(
            store.list_notes().unwrap()[0].category,
            "交易笔记/Brahim/基础课程"
        );
    }

    #[test]
    fn creates_updates_reads_and_deletes_markdown_notes() {
        let store = test_store("crud");

        let created = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "A/B:Test".into(),
                content: "hello\nworld".into(),
                category: String::new(),
            })
            .expect("create note");

        assert_eq!(created.title, "A/B:Test");
        assert_eq!(created.content, "hello\nworld");
        assert_eq!(created.word_count, 10);
        assert!(created.file_name.ends_with(".md"));
        assert!(created.file_name.contains("A_B_Test"));

        let loaded = store.read_note(&created.id).expect("read note");
        assert_eq!(loaded, created);

        let listed = store.list_notes().expect("list notes");
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].id, created.id);
        assert_eq!(listed[0].preview, "hello world");

        let updated = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    kind: String::new(),
                    title: "".into(),
                    content: "# 新标题\nsecond line".into(),
                    category: String::new(),
                },
            )
            .expect("update note");

        assert_eq!(updated.title, "");
        assert_eq!(updated.content, "# 新标题\nsecond line");
        assert_ne!(updated.file_name, created.file_name);

        store.delete_note(&created.id).expect("delete note");
        assert!(store.read_note(&created.id).is_err());
        assert!(store.list_notes().expect("list after delete").is_empty());
    }

    #[test]
    fn rebuilds_metadata_when_metadata_json_is_corrupt() {
        let store = test_store("repair");
        let first = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "第一条".into(),
                content: "# 第一条\n正文".into(),
                category: String::new(),
            })
            .expect("create first");
        let second = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "第二条".into(),
                content: "第二条正文".into(),
                category: String::new(),
            })
            .expect("create second");

        fs::write(store.metadata_path(), "{ broken json").expect("corrupt metadata");

        let repaired = store.list_notes().expect("repair metadata");
        let ids: Vec<_> = repaired.iter().map(|note| note.id.as_str()).collect();

        assert_eq!(repaired.len(), 2);
        assert!(ids.contains(&first.id.as_str()));
        assert!(ids.contains(&second.id.as_str()));

        // 损坏文件被备份保留，供事后取证分析
        let corrupt_backup = fs::read_dir(store.data_dir())
            .expect("read data dir")
            .filter_map(|entry| entry.ok())
            .any(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with("metadata.corrupt-")
            });
        assert!(corrupt_backup, "corrupt metadata should be backed up");
    }

    #[test]
    fn reads_and_writes_config_json() {
        let store = test_store("config");
        fs::create_dir_all(store.config_dir.as_path()).expect("create config dir");
        write_json_atomic(&store.config_path(), &store.default_config())
            .expect("write default config");

        let default_config = store.load_config().expect("load default config");
        #[cfg(target_os = "macos")]
        assert_eq!(default_config.global_shortcut, "Command+Option+N");
        #[cfg(not(target_os = "macos"))]
        assert_eq!(default_config.global_shortcut, "Ctrl+Space");
        assert!(default_config.note_auto_save);
        assert!(default_config.note_surface_auto_save);
        assert_eq!(default_config.tile_color, "#f6f3ec");
        assert_eq!(default_config.tile_color_mode, "system");
        assert!(!default_config.tile_double_click_to_edit);
        assert!(!default_config.tile_save_returns_to_pin);
        assert_eq!(default_config.theme, "system");
        assert_eq!(default_config.locale, "zh-CN");
        assert_eq!(
            default_config.data_dir.as_deref(),
            Some(store.data_dir().to_string_lossy().as_ref())
        );

        let mut saved = AppConfig {
            locale: "en-US".into(),
            data_dir: None,
            global_shortcut: "Alt+Space".into(),
            close_to_tray: false,
            autostart: true,
            default_view_mode: "preview".into(),
            note_auto_save: false,
            note_surface_auto_save: false,
            tile_color: "#efe8dc".into(),
            tile_color_mode: "custom".into(),
            theme: "dark".into(),
            paper_theme: "pine-ink".into(),
            accent_mode: "paper".into(),
            monet_tint_paper: false,
            paper_texture: "subtle".into(),
            liquid_glass_cards: false,
            show_vault_topbar_button: false,
            vault_pin_hash: String::new(),
            default_note_kind: "markdown".into(),
            reading_width: "comfortable".into(),
            font_size: 16,
            font_choice: "harmony".into(),
            custom_font_family: String::new(),
            surface_font_size: 16,
            tab_indent_size: 2,
            external_file_auto_save: true,
            background_image_path: String::new(),
            background_fit: "cover".into(),
            background_dim: 0.25,
            background_blur: 0.0,
            background_scale: 1.0,
            background_position_x: 50.0,
            background_position_y: 50.0,
            remember_surface_size: true,
            tile_ctrl_close: true,
            tile_double_click_to_edit: true,
            tile_save_returns_to_pin: true,
            tile_render_markdown: false,
            render_html_markdown: default_render_html_markdown(),
            split_scroll_sync: true,
            surface_width: None,
            surface_height: None,
            toggle_visibility_shortcut: String::new(),
            notes_dir: None,
            last_known_base_dir: None,
            open_at_cursor: true,
            auto_ocr_enabled: true,
        };

        store.save_config(saved.clone()).expect("save config");

        let loaded = store.load_config().expect("reload config");
        saved.data_dir = Some(store.data_dir().to_string_lossy().to_string());
        assert_eq!(loaded, saved);
    }

    #[test]
    fn data_migration_candidates_include_legacy_chinese_dirs() {
        let candidates = known_data_migration_candidates_for(
            Some("/Users/alice".into()),
            Some(r"C:\Users\Alice".into()),
        );

        assert!(candidates.contains(&PathBuf::from("/Users/alice").join("Documents").join("花笺")));
        assert!(candidates.contains(
            &PathBuf::from("/Users/alice")
                .join("Library")
                .join("Application Support")
                .join("花笺")
        ));
        assert!(candidates.contains(
            &PathBuf::from(r"C:\Users\Alice")
                .join("Documents")
                .join("花笺")
        ));
    }

    #[test]
    fn loads_legacy_config_with_note_surface_auto_save_enabled() {
        let store = test_store("legacy-config");
        let notes_dir = store.data_dir().join("notes");
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        fs::write(
            store.config_path(),
            format!(
                r#"{{
  "notesDir": "{}",
  "globalShortcut": "Ctrl+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split"
}}"#,
                notes_dir.to_string_lossy().replace('\\', "\\\\")
            ),
        )
        .expect("write legacy config");

        let loaded = store.load_config().expect("load legacy config");

        assert!(loaded.note_auto_save);
        assert!(loaded.note_surface_auto_save);
        assert_eq!(loaded.tile_color, "#f6f3ec");
        assert_eq!(loaded.tile_color_mode, "system");
        assert!(!loaded.tile_double_click_to_edit);
        assert!(!loaded.tile_save_returns_to_pin);
        assert_eq!(loaded.theme, "system");
        assert_eq!(loaded.locale, "zh-CN");
        assert_eq!(loaded.font_size, 14);
        assert_eq!(loaded.surface_font_size, 14);
    }

    fn legacy_config_json(notes_dir: &Path, background_image_path: &str) -> String {
        format!(
            r#"{{
  "notesDir": "{}",
  "globalShortcut": "Ctrl+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split",
  "backgroundImagePath": "{}"
}}"#,
            notes_dir.to_string_lossy().replace('\\', "\\\\"),
            background_image_path.replace('\\', "\\\\")
        )
    }

    #[test]
    fn migrates_legacy_aux_data_when_notes_dir_was_customized() {
        let root = test_root("legacy-aux-migration");
        let old_dir = root.join("old-base");
        let custom_dir = root.join("custom");
        let custom_notes = custom_dir.join("notes");
        fs::create_dir_all(&custom_notes).expect("create custom notes dir");
        fs::write(custom_notes.join("id-1_笔记.md"), "# 标题\n内容").expect("write note");

        fs::create_dir_all(old_dir.join("images").join("id-1")).expect("create images dir");
        fs::write(old_dir.join("images").join("id-1").join("p.png"), b"png").expect("write image");
        fs::create_dir_all(old_dir.join("backgrounds")).expect("create backgrounds dir");
        fs::write(old_dir.join("backgrounds").join("bg-1.png"), b"bg").expect("write background");
        fs::write(old_dir.join("metadata.json"), r#"{"notes":[]}"#).expect("write metadata");
        let old_background = old_dir.join("backgrounds").join("bg-1.png");
        fs::write(
            old_dir.join("config.json"),
            legacy_config_json(&custom_notes, &old_background.to_string_lossy()),
        )
        .expect("write legacy config");

        let store = NoteStore::new(root.join("appdata"), custom_dir.clone());
        store
            .migrate_config_from_candidates(std::slice::from_ref(&old_dir))
            .expect("migrate legacy config");

        assert!(custom_dir.join("metadata.json").exists());
        assert!(custom_dir
            .join("images")
            .join("id-1")
            .join("p.png")
            .exists());
        assert!(custom_dir.join("backgrounds").join("bg-1.png").exists());
        assert!(!old_dir.join("metadata.json").exists());
        assert!(!old_dir.join("images").exists());
        assert!(!old_dir.join("backgrounds").exists());

        let migrated: AppConfig =
            serde_json::from_str(&fs::read_to_string(store.config_path()).expect("read config"))
                .expect("parse migrated config");
        assert_eq!(
            migrated.data_dir.as_deref(),
            Some(custom_dir.to_string_lossy().as_ref())
        );
        assert_eq!(
            migrated.background_image_path,
            custom_dir
                .join("backgrounds")
                .join("bg-1.png")
                .to_string_lossy()
        );
    }

    #[test]
    fn rescues_loose_notes_from_pre_suffix_custom_dir() {
        let root = test_root("legacy-loose-notes");
        let old_dir = root.join("old-base");
        // v1.0.0–v1.0.3 自定义目录不带 notes 后缀，笔记直接位于目录顶层
        let custom_dir = root.join("custom");
        fs::create_dir_all(custom_dir.join("工作")).expect("create category dir");
        fs::write(custom_dir.join("id-1_第一篇.md"), "# 第一篇").expect("write loose note");
        fs::write(custom_dir.join("工作").join("id-2_第二篇.md"), "# 第二篇")
            .expect("write category note");
        fs::write(custom_dir.join("无关文件.md"), "未被跟踪").expect("write untracked file");

        fs::create_dir_all(&old_dir).expect("create old base");
        fs::write(
            old_dir.join("metadata.json"),
            r#"{"notes":[
  {"id":"id-1","title":"第一篇","fileName":"id-1_第一篇.md","category":"","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-02T00:00:00Z","wordCount":3,"preview":"第一篇"},
  {"id":"id-2","title":"第二篇","fileName":"id-2_第二篇.md","category":"工作","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z","wordCount":3,"preview":"第二篇"}
]}"#,
        )
        .expect("write legacy metadata");
        fs::write(
            old_dir.join("config.json"),
            legacy_config_json(&custom_dir, ""),
        )
        .expect("write legacy config");

        let store = NoteStore::new(root.join("appdata"), custom_dir.clone());
        store
            .migrate_config_from_candidates(std::slice::from_ref(&old_dir))
            .expect("migrate legacy config");

        assert!(custom_dir.join("notes").join("id-1_第一篇.md").exists());
        assert!(custom_dir
            .join("notes")
            .join("工作")
            .join("id-2_第二篇.md")
            .exists());
        assert!(!custom_dir.join("id-1_第一篇.md").exists());
        // metadata 未跟踪的文件留在原处
        assert!(custom_dir.join("无关文件.md").exists());
        // metadata.json 一并迁入新数据目录，created_at 不丢失
        assert!(custom_dir.join("metadata.json").exists());

        let notes = store.list_notes().expect("list notes after migration");
        assert_eq!(notes.len(), 2);
        let first = notes
            .iter()
            .find(|note| note.id == "id-1")
            .expect("find first note");
        assert_eq!(first.created_at.to_rfc3339(), "2026-01-01T00:00:00+00:00");
    }

    #[test]
    fn rescues_loose_notes_by_scanning_when_metadata_missing() {
        let root = test_root("legacy-loose-notes-scan");
        let old_dir = root.join("old-base");
        let custom_dir = root.join("custom");
        fs::create_dir_all(custom_dir.join("分类")).expect("create category dir");
        fs::write(custom_dir.join("id-1_散落.md"), "# 散落").expect("write loose note");
        fs::write(custom_dir.join("分类").join("id-2_归类.md"), "# 归类")
            .expect("write category note");

        fs::create_dir_all(&old_dir).expect("create old base");
        fs::write(
            old_dir.join("config.json"),
            legacy_config_json(&custom_dir, ""),
        )
        .expect("write legacy config");

        let store = NoteStore::new(root.join("appdata"), custom_dir.clone());
        store
            .migrate_config_from_candidates(std::slice::from_ref(&old_dir))
            .expect("migrate legacy config");

        assert!(custom_dir.join("notes").join("id-1_散落.md").exists());
        assert!(custom_dir
            .join("notes")
            .join("分类")
            .join("id-2_归类.md")
            .exists());
    }

    // 模拟 FLORAL_NOTEPAPER_DATA_DIR 改向新空目录：旧位置数据应自动迁移过来
    #[test]
    fn relocates_data_when_target_dir_is_empty() {
        let root = test_root("relocate-empty");
        let config_dir = root.join("config");
        let old_data = root.join("old");
        let new_data = root.join("new");

        // 在旧位置创建一条笔记，并把 config 持久化为指向旧位置
        let old_store = NoteStore::new(config_dir.clone(), old_data.clone());
        let created = old_store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "重定位".into(),
                content: "# 重定位\n正文".into(),
                category: String::new(),
            })
            .expect("create note in old dir");
        old_store.load_config().expect("persist old config");

        // 新 store 共享同一 config 目录，但 data_dir 指向新空目录
        let new_store = NoteStore::new(config_dir.clone(), new_data.clone());
        let notes = new_store.list_notes().expect("list after relocate");

        assert_eq!(notes.len(), 1);
        assert_eq!(notes[0].id, created.id);
        assert!(new_data.join("metadata.json").exists());
        assert!(!old_data.join("metadata.json").exists());

        let config: AppConfig = serde_json::from_str(
            &fs::read_to_string(new_store.config_path()).expect("read config"),
        )
        .expect("parse config");
        assert_eq!(
            config.data_dir.as_deref(),
            Some(new_data.to_string_lossy().as_ref())
        );
    }

    // 新位置已有用户数据时绝不合并，保留两边，防止交叉污染
    #[test]
    fn does_not_merge_relocated_data_into_non_empty_target() {
        let root = test_root("relocate-non-empty");
        let config_dir = root.join("config");
        let old_data = root.join("old");
        let new_data = root.join("new");

        let old_store = NoteStore::new(config_dir.clone(), old_data.clone());
        old_store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "旧数据".into(),
                content: "旧正文".into(),
                category: String::new(),
            })
            .expect("create old note");
        old_store.load_config().expect("persist old config");

        // 新位置已有独立笔记
        let seed_store = NoteStore::new(root.join("seed-config"), new_data.clone());
        let kept = seed_store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "新数据".into(),
                content: "新正文".into(),
                category: String::new(),
            })
            .expect("create new note");

        let new_store = NoteStore::new(config_dir.clone(), new_data.clone());
        let notes = new_store.list_notes().expect("list after relocate");

        // 只保留新位置原有数据，旧数据未被搬入合并
        assert_eq!(notes.len(), 1);
        assert_eq!(notes[0].id, kept.id);
        // 旧数据原地保留，未丢失
        assert!(old_data.join("metadata.json").exists());
    }

    #[test]
    fn migrate_data_to_moves_items_and_updates_config() {
        let root = test_root("migrate-data-dir");
        let config_dir = root.join("config");
        let data_dir = root.join("data");
        let store = NoteStore::new(config_dir.clone(), data_dir.clone());
        fs::create_dir_all(&config_dir).expect("create config dir");
        write_json_atomic(&store.config_path(), &store.default_config())
            .expect("write default config");
        let note = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "迁移测试".into(),
                content: "# 迁移测试\n正文".into(),
                category: String::new(),
            })
            .expect("create note");

        let target = root.join("target");
        let new_store = store.migrate_data_to(&target).expect("migrate data dir");

        assert_eq!(new_store.data_dir(), target.as_path());
        assert!(target.join("metadata.json").exists());
        assert!(target.join("notes").exists());
        assert!(!data_dir.join("metadata.json").exists());
        assert!(!data_dir.join("notes").exists());

        let notes = new_store.list_notes().expect("list notes after migration");
        assert_eq!(notes.len(), 1);
        assert_eq!(notes[0].id, note.id);

        let config: AppConfig =
            serde_json::from_str(&fs::read_to_string(store.config_path()).expect("read config"))
                .expect("parse config");
        assert_eq!(
            config.data_dir.as_deref(),
            Some(target.to_string_lossy().as_ref())
        );
    }

    #[test]
    fn migrate_data_to_rejects_target_inside_current_data_dir() {
        let root = test_root("migrate-nested-reject");
        let config_dir = root.join("config");
        let data_dir = root.join("data");
        let store = NoteStore::new(config_dir.clone(), data_dir.clone());
        fs::create_dir_all(&config_dir).expect("create config dir");
        write_json_atomic(&store.config_path(), &store.default_config())
            .expect("write default config");
        store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "防护测试".into(),
                content: "正文".into(),
                category: String::new(),
            })
            .expect("create note");

        let error = store
            .migrate_data_to(&data_dir.join("notes").join("floral"))
            .expect_err("target inside data dir must be rejected");
        assert_eq!(error.code, "unsafePath");

        // 数据未被破坏，配置仍指向原目录
        assert!(data_dir.join("notes").exists());
        assert!(data_dir.join("metadata.json").exists());
        let config: AppConfig =
            serde_json::from_str(&fs::read_to_string(store.config_path()).expect("read config"))
                .expect("parse config");
        assert_eq!(
            config.data_dir.as_deref(),
            Some(data_dir.to_string_lossy().as_ref())
        );
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn migrates_legacy_macos_shortcut_default_once() {
        let store = test_store("legacy-macos-shortcut");
        let notes_dir = store.data_dir().join("notes");
        fs::create_dir_all(store.data_dir()).expect("create base dir");
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        fs::write(
            store.config_path(),
            format!(
                r#"{{
  "notesDir": "{}",
  "globalShortcut": "Option+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split"
}}"#,
                notes_dir.to_string_lossy().replace('\\', "\\\\")
            ),
        )
        .expect("write legacy config");

        let migrated = store.load_config().expect("load legacy config");

        assert_eq!(migrated.global_shortcut, "Command+Option+N");
        assert!(store.macos_shortcut_migration_path().exists());

        let mut manual = migrated;
        manual.global_shortcut = "Option+Space".into();
        store
            .save_config(manual.clone())
            .expect("save manual config");

        let loaded = store.load_config().expect("reload manual config");
        assert_eq!(loaded.global_shortcut, "Option+Space");
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn migrates_previous_macos_shortcut_default() {
        let store = test_store("previous-macos-shortcut");
        let notes_dir = store.data_dir().join("notes");
        fs::create_dir_all(store.data_dir()).expect("create base dir");
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        fs::write(
            store.config_path(),
            format!(
                r#"{{
  "notesDir": "{}",
  "globalShortcut": "Ctrl+Option+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split"
}}"#,
                notes_dir.to_string_lossy().replace('\\', "\\\\")
            ),
        )
        .expect("write previous config");

        let migrated = store.load_config().expect("load previous config");

        assert_eq!(migrated.global_shortcut, "Command+Option+N");
        assert!(store.macos_shortcut_migration_path().exists());
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn leaves_custom_macos_shortcut_unchanged() {
        let store = test_store("custom-macos-shortcut");
        let notes_dir = store.data_dir().join("notes");
        fs::create_dir_all(store.data_dir()).expect("create base dir");
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        fs::write(
            store.config_path(),
            format!(
                r#"{{
  "notesDir": "{}",
  "globalShortcut": "Command+K",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split"
}}"#,
                notes_dir.to_string_lossy().replace('\\', "\\\\")
            ),
        )
        .expect("write custom config");

        let loaded = store.load_config().expect("load custom config");

        assert_eq!(loaded.global_shortcut, "Command+K");
        assert!(store.macos_shortcut_migration_path().exists());
    }

    #[test]
    fn imports_markdown_heading_title_without_stripping_content() {
        let root = test_root("import-heading-title");
        let source_path = root.join("外部文件.md");
        let source_content = "# 导入标题\n正文第一行\n正文第二行";
        fs::write(&source_path, source_content).expect("write source markdown");
        let store_path = root.join("store");
        let store = NoteStore::new(store_path.clone(), store_path);

        let imported = store
            .import_markdown_file(&source_path, "")
            .expect("import markdown");

        assert_eq!(imported.title, "导入标题");
        assert_eq!(imported.content, source_content);
        assert_eq!(
            store
                .read_note(&imported.id)
                .expect("read imported")
                .content,
            source_content
        );
    }

    #[test]
    fn imports_markdown_title_from_file_name_without_heading() {
        let root = test_root("import-file-title");
        let source_path = root.join("会议记录.md");
        let source_content = "正文第一行\n# 不是第一行标题";
        fs::write(&source_path, source_content).expect("write source markdown");
        let store_path = root.join("store");
        let store = NoteStore::new(store_path.clone(), store_path);

        let imported = store
            .import_markdown_file(&source_path, "")
            .expect("import markdown");

        assert_eq!(imported.title, "会议记录");
        assert_eq!(imported.content, source_content);
    }

    #[test]
    fn exports_markdown_file_without_rewriting_content() {
        let root = test_root("export-markdown");
        let store_path = root.join("store");
        let store = NoteStore::new(store_path.clone(), store_path);
        let content = "# 原始标题\n正文\n- 列表";
        let note = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "导出标题".into(),
                content: content.into(),
                category: String::new(),
            })
            .expect("create note");
        let export_path = root.join("exports").join("导出.md");

        store
            .export_markdown_file(&note.id, &export_path)
            .expect("export markdown");

        assert_eq!(
            fs::read_to_string(export_path).expect("read exported markdown"),
            content
        );
    }

    // ===== M2: 附件独立存储与 base64 迁移 =====

    #[test]
    fn saves_and_reads_standalone_attachments_with_dedup() {
        let store = test_store("attachments-standalone");
        let bytes = b"\x89PNG\r\n fake image";

        let ref_a = store
            .save_attachment(bytes, "png")
            .expect("save attachment");
        let ref_b = store
            .save_attachment(bytes, "PNG")
            .expect("save attachment again");
        assert_eq!(ref_a, ref_b, "相同内容应去重为同一引用");
        assert!(ref_a.starts_with("/attachments/"));
        assert_eq!(store.get_attachment(&ref_a).expect("get attachment"), bytes);

        let other = store.save_attachment(b"other", "webp").expect("save other");
        assert_ne!(ref_a, other);
        assert!(store.get_attachment("/attachments/../../secret").is_err());
    }

    #[test]
    fn migrates_legacy_base64_image_in_note_to_attachment() {
        let store = test_store("attachments-migrate");
        let note = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "含旧图".into(),
                content: "![图](data:image/png;base64,aGVsbG8=)".into(),
                category: String::new(),
            })
            .expect("create note");

        let migrated = store
            .migrate_note_images(&note.id)
            .expect("migrate note images");
        assert!(migrated.content.contains("/attachments/"));
        assert!(!migrated.content.contains("data:image"));

        // 迁移后的引用能读回原字节，且落盘正文已更新
        let reference = migrated
            .content
            .split("/attachments/")
            .nth(1)
            .unwrap()
            .split(')')
            .next()
            .unwrap();
        assert_eq!(
            store
                .get_attachment(&format!("/attachments/{reference}"))
                .expect("get migrated attachment"),
            b"hello"
        );
        assert_eq!(
            store.read_note(&note.id).expect("read note").content,
            migrated.content
        );
    }

    #[test]
    fn preserves_original_image_for_restore() {
        let store = test_store("attachments-original");
        store
            .save_original_image("photo.png", b"original-bytes")
            .expect("save original");
        assert_eq!(
            store
                .restore_original_image("photo.png")
                .expect("restore original"),
            b"original-bytes"
        );
    }

    #[test]
    fn migrates_legacy_html_image_tags_to_isolated_markdown_paragraphs() {
        let input = r#"<div>文字<img src="images/_shared/c647dba2.png" data-floral-image="images/_shared/c647dba2.png" style="width:240px">尾</div>"#;
        let migrated = migrate_html_image_tags(input);
        // 图片前后必须有空行，否则 CommonMark 会把整行当 HTML 块，![]() 只是纯文本。
        assert!(migrated.contains("\n\n![](images/_shared/c647dba2.png)\n\n"));
        assert!(migrated.contains("<div>文字"));
        assert!(migrated.contains("尾</div>"));
        let normalized = isolate_markdown_images(&migrated);
        assert_eq!(isolate_markdown_images(&normalized), normalized);
    }

    #[test]
    fn html_image_migration_is_idempotent_and_keeps_surrounding_text() {
        let input = "区间文字<img src=\"images/_shared/a.jpg\" style=\"width:240px\">\n后续段落";
        let once = migrate_html_image_tags(input);
        assert!(once.contains("区间文字"));
        assert!(once.contains("后续段落"));
        assert_eq!(migrate_html_image_tags(&once), once);
    }

    #[test]
    fn html_image_migration_handles_alt_single_quotes_and_multiple_tags() {
        let input = "<img alt='图表一' src='images/_shared/a.png'><img src=\"attachments/b.webp\">";
        let migrated = migrate_html_image_tags(input);
        assert!(migrated.contains("![图表一](images/_shared/a.png)"));
        assert!(migrated.contains("![](attachments/b.webp)"));
        assert_eq!(migrated.matches("![").count(), 2);
    }

    #[test]
    fn html_image_migration_keeps_remote_images_untouched() {
        let input = "<img src=\"https://example.com/a.png\" srcset=\"x\">";
        assert_eq!(migrate_html_image_tags(input), input);
    }

    #[test]
    fn html_image_migration_preserves_resized_percent_width_tags() {
        let input = "- [x] 标题\n\n<img src=\"images/n1/a.png\" data-floral-image=\"images/n1/a.png\" width=\"65%\" />\n\n后文";
        assert_eq!(migrate_html_image_tags(input), input);
        assert_eq!(cleanup_html_markup(input), input);
    }

    #[test]
    fn isolates_markdown_images_embedded_in_html_lines() {
        // 这是 v1.2.5 首版迁移后的真实形态：![]() 与 HTML 挤在同一行 → 预览仍是代码。
        let input = "<div>2. 有效区间</div><div>![](images/_shared/a.png)![](images/_shared/b.png)<p></p></div>";
        let once = isolate_markdown_images(input);
        assert!(once.contains("\n\n![](images/_shared/a.png)\n\n"));
        assert!(once.contains("\n\n![](images/_shared/b.png)\n\n"));
        assert_eq!(isolate_markdown_images(&once), once, "规范化必须幂等");
    }

    #[test]
    fn keeps_already_isolated_images_untouched() {
        let input = "前文\n\n![](images/_shared/a.png)\n\n后文";
        assert_eq!(isolate_markdown_images(input), input);
    }

    #[test]
    fn cleanup_html_markup_turns_legacy_editor_code_into_readable_markdown() {
        let input = concat!(
            "<p>和高级课程第14节课结合理解</p><p><br></p><div>2. 有效区间：",
            "<u>灰绿色块</u><span style=\"color:red\">标记</span></div>"
        );
        let cleaned = cleanup_html_markup(input);
        assert!(
            !cleaned.contains('<'),
            "编辑区不应再出现 HTML 标签: {cleaned}"
        );
        assert!(cleaned.contains("和高级课程第14节课结合理解"));
        assert!(cleaned.contains("2. 有效区间：灰绿色块标记"));
        assert_eq!(cleanup_html_markup(&cleaned), cleaned, "清理必须幂等");
    }

    #[test]
    fn cleanup_html_markup_keeps_unknown_tags_and_chinese_intact() {
        let input = "<table><tr><td>单元格</td></tr></table><!-- 注释 -->文字";
        let cleaned = cleanup_html_markup(input);
        assert!(cleaned.contains("<table>"), "无法识别的标签原样保留");
        assert!(cleaned.contains("单元格"));
        assert!(cleaned.contains("文字"));
    }

    #[test]
    fn full_legacy_note_migration_leaves_only_clean_markdown() {
        let input = concat!(
            "<p>区间说明</p><p><br></p><div><img src=\"images/_shared/a.png\" ",
            "style=\"width:240px\"></div><div>2. 有效区间</div>"
        );
        let step1 = migrate_html_image_tags(input);
        let step2 = cleanup_html_markup(&step1);
        let step3 = isolate_markdown_images(&step2);
        assert!(step3.contains("区间说明"));
        assert!(step3.contains("2. 有效区间"));
        assert!(step3.contains("![](images/_shared/a.png)"));
        assert!(!step3.contains("<p>"), "不应残留 HTML 标签: {step3}");
        assert_eq!(
            isolate_markdown_images(&cleanup_html_markup(&migrate_html_image_tags(&step3))),
            step3,
            "整条迁移链必须幂等"
        );
    }

    #[test]
    fn render_html_markdown_defaults_to_true_for_new_configs() {
        assert!(default_render_html_markdown());
        let store = test_store("default-config-html");
        assert!(store.default_config().render_html_markdown);
    }

    #[test]
    fn rebuild_metadata_recovers_multi_level_nested_category_notes() {
        let store = test_store("repair-nested-categories");
        let deep = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "深层分类笔记".into(),
                content: "# 深层分类笔记\n内容".into(),
                category: "交易笔记/Brahim/基础课程".into(),
            })
            .expect("create nested note");

        fs::write(store.metadata_path(), "corrupted").expect("corrupt metadata");
        let repaired = store.list_notes().expect("repair nested metadata");
        assert_eq!(repaired.len(), 1);
        assert_eq!(repaired[0].id, deep.id);
        assert_eq!(repaired[0].category, "交易笔记/Brahim/基础课程");
    }

    #[test]
    fn rename_and_delete_category_advance_note_lww_clock() {
        let store = test_store("category-lww-clock");
        let created = store
            .create_note(SaveNoteRequest {
                kind: String::new(),
                title: "分类时钟测试".into(),
                content: "正文".into(),
                category: "A/B".into(),
            })
            .expect("create categorized note");
        let clock0 = store.sync_get_meta(&created.id).updated_at;

        store
            .rename_category("A", "X")
            .expect("rename parent category");
        let meta1 = store.sync_get_meta(&created.id);
        assert_eq!(meta1.category, "X/B");
        assert!(meta1.updated_at > clock0, "重命名分类必须推进 LWW 时钟");

        store.delete_category("X").expect("delete parent category");
        let meta2 = store.sync_get_meta(&created.id);
        assert_eq!(meta2.category, "");
        assert!(
            meta2.updated_at > meta1.updated_at,
            "删除分类也必须推进 LWW 时钟"
        );
    }

    #[test]
    fn sync_list_media_includes_edited_attachments_and_skips_originals() {
        let store = test_store("sync-media-attachments");
        let ref_path = store
            .save_attachment(b"\x89PNG-edited", "png")
            .expect("save attachment");
        store
            .save_original_image("backup.png", b"\x89PNG-original")
            .expect("save original");
        store
            .save_image_annotations(
                "backup.png",
                r#"{"version":1,"rotationSteps":0,"objects":[]}"#,
            )
            .expect("save annotation sidecar");

        let list = store.sync_list_media().expect("list media");
        let rel = ref_path.trim_start_matches('/');
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].path, rel);
        assert!(store
            .safe_media_path("attachments/originals/backup.png")
            .is_err());
        assert!(store
            .safe_media_path("attachments/annotations/backup.png.json")
            .is_err());

        // clean_all_unused_images 不应触碰 attachments/annotations/
        let _ = store.clean_all_unused_images().expect("clean all unused");
        assert!(store
            .load_image_annotations("backup.png")
            .expect("load sidecar")
            .is_some());
    }

    #[test]
    fn migrate_data_to_includes_attachments_audio_and_sync_dirs() {
        let root = test_root("migrate-all-dirs");
        let config_dir = root.join("config");
        let data_dir = root.join("data");
        let store = NoteStore::new(config_dir.clone(), data_dir.clone());
        fs::create_dir_all(&config_dir).expect("create config dir");
        write_json_atomic(&store.config_path(), &store.default_config()).expect("seed config");

        let note = store
            .create_note(SaveNoteRequest {
                kind: "plain".into(),
                title: "全量迁移".into(),
                content: "<p>hi</p>".into(),
                category: String::new(),
            })
            .expect("create note");
        let att_ref = store
            .save_attachment(b"\x89PNG-att", "png")
            .expect("save att");
        let audio_rel = store
            .save_audio(&note.id, b"WEBM-audio", "webm")
            .expect("save audio");
        fs::create_dir_all(data_dir.join("sync")).expect("create sync dir");
        fs::write(
            data_dir.join("sync").join("state.json"),
            r#"{"version":1,"deviceId":"d1"}"#,
        )
        .expect("write sync state");

        let target = root.join("migrated");
        let new_store = store.migrate_data_to(&target).expect("migrate all");
        assert_eq!(
            new_store
                .get_attachment(&att_ref)
                .expect("att after migrate"),
            b"\x89PNG-att"
        );
        assert!(target.join(&audio_rel).exists());
        assert!(target.join("sync").join("state.json").exists());
    }

    #[test]
    fn html_attr_ignores_data_floral_src_when_reading_src() {
        let tag =
            r#"<img data-floral-src="http://asset.localhost/foo" src="images/_shared/real.png">"#;
        assert_eq!(
            html_attr(tag, "src").as_deref(),
            Some("images/_shared/real.png")
        );
    }

    #[test]
    fn load_metadata_deduplicates_duplicate_ids_keeping_newest() {
        let store = test_store("dedup-metadata-ids");
        let notes_dir = store.notes_dir();
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        let id = "d090d2bc-15f5-4f31-8a17-f80d5b836968";
        let old_file = format!("{id}_同步笔记.md");
        let new_file = format!("{id}_空白笔记.md");
        fs::write(notes_dir.join(&old_file), "内容").expect("write old");
        fs::write(notes_dir.join(&new_file), "内容").expect("write new");

        let older = Utc
            .timestamp_millis_opt(1_795_273_088_000)
            .single()
            .unwrap();
        let newer = Utc
            .timestamp_millis_opt(1_795_352_301_000)
            .single()
            .unwrap();
        let meta = MetadataFile {
            notes: vec![
                NoteMetadata {
                    id: id.into(),
                    title: "同步笔记".into(),
                    file_name: old_file,
                    category: String::new(),
                    created_at: older,
                    updated_at: older,
                    word_count: 2,
                    preview: "内容".into(),
                    kind: "markdown".into(),
                    deleted_at: None,
                    pinned: false,
                    cover_image: None,
                    cover_is_leading: None,
                    tags: Vec::new(),
                    tags_initialized: false,
                    todo_tag_initialized: false,
                    media_meta_initialized: false,
                    has_audio: false,
                    privacy: String::new(),
                },
                NoteMetadata {
                    id: id.into(),
                    title: "空白笔记".into(),
                    file_name: new_file.clone(),
                    category: String::new(),
                    created_at: newer,
                    updated_at: newer,
                    word_count: 2,
                    preview: "内容".into(),
                    kind: "markdown".into(),
                    deleted_at: None,
                    pinned: false,
                    cover_image: None,
                    cover_is_leading: None,
                    tags: Vec::new(),
                    tags_initialized: false,
                    todo_tag_initialized: false,
                    media_meta_initialized: false,
                    has_audio: false,
                    privacy: String::new(),
                },
            ],
            ..Default::default()
        };
        store.save_metadata(&meta).expect("write dup metadata");

        let listed = store.list_notes().expect("list deduped");
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].title, "空白笔记");
        assert_eq!(listed[0].file_name, new_file);
        // 磁盘上 metadata.json 也应已自愈去重，而原 .md 文件完好保留。
        let persisted: MetadataFile =
            serde_json::from_str(&fs::read_to_string(store.metadata_path()).unwrap()).unwrap();
        assert_eq!(persisted.notes.len(), 1);
        assert!(notes_dir.join(format!("{id}_同步笔记.md")).exists());
    }

    #[test]
    fn rebuild_metadata_deduplicates_multiple_files_with_same_id() {
        let store = test_store("rebuild-dedup-ids");
        let notes_dir = store.notes_dir();
        fs::create_dir_all(&notes_dir).expect("create notes dir");
        let id = "d5a7bd3a-5461-4ff5-b16a-3a836f1a2720";
        fs::write(notes_dir.join(format!("{id}_旧标题.md")), "正文").expect("write old");
        fs::write(notes_dir.join(format!("{id}_新标题.md")), "正文").expect("write new");

        let listed = store.list_notes().expect("rebuild and list");
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].id, id);
    }

    #[test]
    fn extract_inline_tags_handles_chinese_hierarchy_and_ignores_code_and_colors() {
        let content = "\
# 一级标题
## 二级标题
今日复盘 #交易/早盘 与 #灵感，忽略纯数字序号（#4）与 #12、颜色 #f6f3ec 和 #fff，
跳过链接 https://example.com/page#anchor 和行内 `#代码标签`
<span style=\"color:#191b1d\">富文本里的 #摘录</span>
```
#代码块注释不应识别
```";
        let tags = extract_inline_tags(content);
        assert_eq!(tags, vec!["交易/早盘", "灵感", "摘录"]);
    }

    #[test]
    fn extract_inline_tags_supports_cjk_adjacent_hash_and_fullwidth_ime_marks() {
        assert_eq!(
            extract_inline_tags("今天想到一个点子#灵感/随笔"),
            vec!["灵感/随笔"]
        );
        assert_eq!(extract_inline_tags("测试！#灵感/随笔"), vec!["灵感/随笔"]);
        assert_eq!(extract_inline_tags("测试 ＃灵感/随笔"), vec!["灵感/随笔"]);
        assert_eq!(extract_inline_tags("测试 #灵感／随笔"), vec!["灵感/随笔"]);
        assert_eq!(
            extract_inline_tags("<div>明天写#灵感/随笔</div>"),
            vec!["灵感/随笔"]
        );
        assert_eq!(
            extract_inline_tags("参考 https://zh.wikipedia.org/wiki/苹果#历史，顺便记 #灵感/随笔"),
            vec!["灵感/随笔"]
        );
        assert!(extract_inline_tags("C#9 与 foo#bar 以及 #12 和 #fff 还有 # 一级标题").is_empty());
    }

    #[test]
    fn set_tags_and_update_note_preserve_manual_tags_and_never_resurrect_deleted_inline_tags() {
        let store = test_store("tags-manual-and-inline");
        let created = store
            .create_note(SaveNoteRequest {
                title: "复盘笔记".into(),
                content: "今天看盘 #早盘".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .expect("create note");
        assert_eq!(created.tags, vec!["早盘"]);

        // 手动再贴一个显式标签「核心」，同时把正文的「早盘」删掉
        let updated_meta = store
            .set_tags(&created.id, vec!["#核心".into(), "核心".into()])
            .expect("set tags");
        assert_eq!(updated_meta.tags, vec!["核心"]);

        // 修改正文（#早盘 仍在正文里），刚被手动删掉的「早盘」绝不可复活，新增 #午盘 正常识别
        let saved = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "复盘笔记".into(),
                    content: "今天看盘 #早盘 下午加了 #午盘".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("update note");
        assert_eq!(saved.tags, vec!["核心", "午盘"]);

        // 清空全部标签后，list_notes / get_note 均保持空列表，不复活任何正文标签
        let cleared = store.set_tags(&created.id, Vec::new()).expect("clear tags");
        assert!(cleared.tags.is_empty());
        assert!(store.list_notes().unwrap()[0].tags.is_empty());
        assert!(store.read_note(&created.id).unwrap().tags.is_empty());

        // 重新贴「核心」并验证全文检索命中 #核心
        store
            .set_tags(&created.id, vec!["核心".into()])
            .expect("re-tag");
        let hits = store.search_notes("#核心").expect("search by tag");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].id, created.id);
    }

    #[test]
    fn extract_checklist_stats_handles_gfm_variants_and_ignores_code_links_and_plain() {
        let md = "\
# 清单测试
- [ ] 未完成一
  * [X] 已完成缩进
> + [ ] 引用内未完成
1. [x] 有序已完成
- [x](https://example.com) 这不是待办而是链接
- [ ]
```markdown
- [ ] 代码块里不算待办
- [x] 代码块里不算已完成
```";
        let stats = extract_checklist_stats(md, "markdown");
        assert_eq!(
            stats,
            ChecklistStats {
                unchecked: 3,
                checked: 2,
            }
        );
        // 普通富文本笔记不参与 Markdown 清单打标
        assert_eq!(
            extract_checklist_stats("<p>- [ ] 普通笔记文本</p>", "plain"),
            ChecklistStats::default()
        );
    }

    #[test]
    fn auto_todo_tag_lifecycle_adds_removes_and_respects_manual_tags() {
        let store = test_store("auto-todo-lifecycle");

        // 1. 新建含未完成清单的笔记 → 自动打标「待办」
        let created = store
            .create_note(SaveNoteRequest {
                title: "购物清单".into(),
                content: "- [ ] 买牛奶\n- [ ] 买鸡蛋".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .expect("create checklist note");
        assert_eq!(created.tags, vec!["待办"]);

        // 2. 完成其中一项仍有未完成项 → 保留「待办」
        let partial = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "- [x] 买牛奶\n- [ ] 买鸡蛋".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("partial check");
        assert_eq!(partial.tags, vec!["待办"]);

        // 3. 全部清单完成 → 自动去标「待办」
        let all_done = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "- [x] 买牛奶\n- [x] 买鸡蛋".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("all checked");
        assert!(all_done.tags.is_empty());

        // 4. 反勾选一项变回未完成 → 自动重新打标「待办」
        let reopened = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "- [x] 买牛奶\n- [ ] 买鸡蛋".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("reopen task");
        assert_eq!(reopened.tags, vec!["待办"]);

        // 5. 用户手动 × 去掉「待办」后修改无关文案 → 不反复复活；新增新未完成项时重新打标
        store
            .set_tags(&created.id, vec!["生活".into()])
            .expect("manual remove todo");
        let minor_edit = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "补充说明\n- [x] 买牛奶\n- [ ] 买鸡蛋".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("minor edit");
        assert_eq!(minor_edit.tags, vec!["生活"]);

        let added_task = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "补充说明\n- [x] 买牛奶\n- [ ] 买鸡蛋\n- [ ] 买面包".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("add another task");
        assert_eq!(added_task.tags, vec!["生活", "待办"]);

        // 6. 删除全部清单项 → 自动去标「待办」且保留其他手动标签
        let removed_list = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "纯文本记录".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("remove checklist");
        assert_eq!(removed_list.tags, vec!["生活"]);

        // 7. 无清单笔记手动贴「待办」→ 编辑正文后绝不误删
        store
            .set_tags(&created.id, vec!["生活".into(), "待办".into()])
            .expect("manual todo on plain md");
        let manual_preserved = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "购物清单".into(),
                    content: "纯文本记录，再加一句".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("preserve manual todo");
        assert_eq!(manual_preserved.tags, vec!["生活", "待办"]);
    }

    #[test]
    fn list_notes_backfills_legacy_checklist_todo_tag_once_without_moving_timestamps_or_dropping_trash(
    ) {
        let store = test_store("legacy-todo-backfill");
        let notes_dir = store.notes_dir();
        fs::create_dir_all(&notes_dir).expect("create notes dir");

        let open_id = "11111111-1111-4111-8111-111111111111";
        let done_id = "22222222-2222-4222-8222-222222222222";
        let trash_id = "33333333-3333-4333-8333-333333333333";
        fs::write(
            notes_dir.join(format!("{open_id}_open.md")),
            "- [ ] 遗留任务",
        )
        .unwrap();
        fs::write(notes_dir.join(format!("{done_id}_done.md")), "- [x] 已完成").unwrap();
        fs::write(
            notes_dir.join(format!("{trash_id}_trash.md")),
            "- [ ] 回收站",
        )
        .unwrap();

        let old_ts = DateTime::parse_from_rfc3339("2026-01-01T00:00:00Z")
            .unwrap()
            .with_timezone(&Utc);
        let legacy_meta = MetadataFile {
            notes: vec![
                NoteMetadata {
                    id: open_id.into(),
                    title: "open".into(),
                    file_name: format!("{open_id}_open.md"),
                    category: String::new(),
                    created_at: old_ts,
                    updated_at: old_ts,
                    word_count: 4,
                    preview: "遗留任务".into(),
                    kind: "markdown".into(),
                    deleted_at: None,
                    pinned: false,
                    cover_image: None,
                    cover_is_leading: None,
                    tags: vec!["工作".into()],
                    tags_initialized: true,
                    todo_tag_initialized: false,
                    media_meta_initialized: false,
                    has_audio: false,
                    privacy: String::new(),
                },
                NoteMetadata {
                    id: done_id.into(),
                    title: "done".into(),
                    file_name: format!("{done_id}_done.md"),
                    category: String::new(),
                    created_at: old_ts,
                    updated_at: old_ts,
                    word_count: 3,
                    preview: "已完成".into(),
                    kind: "markdown".into(),
                    deleted_at: None,
                    pinned: false,
                    cover_image: None,
                    cover_is_leading: None,
                    tags: vec!["待办".into()],
                    tags_initialized: true,
                    todo_tag_initialized: false,
                    media_meta_initialized: false,
                    has_audio: false,
                    privacy: String::new(),
                },
                NoteMetadata {
                    id: trash_id.into(),
                    title: "trash".into(),
                    file_name: format!("{trash_id}_trash.md"),
                    category: String::new(),
                    created_at: old_ts,
                    updated_at: old_ts,
                    word_count: 3,
                    preview: "回收站".into(),
                    kind: "markdown".into(),
                    deleted_at: Some(1_700_000_000_000),
                    pinned: false,
                    cover_image: None,
                    cover_is_leading: None,
                    tags: Vec::new(),
                    tags_initialized: true,
                    todo_tag_initialized: false,
                    media_meta_initialized: false,
                    has_audio: false,
                    privacy: String::new(),
                },
            ],
            ..Default::default()
        };
        store
            .save_metadata(&legacy_meta)
            .expect("write legacy metadata");

        let listed = store.list_notes().expect("list notes");
        let open_meta = listed.iter().find(|n| n.id == open_id).expect("open note");
        let done_meta = listed.iter().find(|n| n.id == done_id).expect("done note");
        assert_eq!(open_meta.tags, vec!["工作", "待办"]);
        assert_eq!(open_meta.updated_at, old_ts, "被动补标不得改变原有更新时间");
        assert!(done_meta.tags.is_empty(), "存量全部完成清单应自动去标");
        // 回收站软删条目必须完整保留
        let trash = store.list_trash_notes().expect("trash preserved");
        assert_eq!(trash.len(), 1);
        assert_eq!(trash[0].id, trash_id);

        // 用户手动移除「待办」后，再次 list_notes 绝不复活
        store
            .set_tags(open_id, vec!["工作".into()])
            .expect("remove todo");
        let listed_again = store.list_notes().expect("list again");
        let open_again = listed_again.iter().find(|n| n.id == open_id).unwrap();
        assert_eq!(open_again.tags, vec!["工作"]);
    }

    #[test]
    fn update_note_advances_updated_at_monotonically_under_clock_skew() {
        let store = test_store("monotonic-update-clock");
        let created = store
            .create_note(SaveNoteRequest {
                title: "时钟测试".into(),
                content: "- [ ] 任务".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .expect("create note");

        // 模拟另一台设备时钟快了 60 秒并已同步写入本地 metadata
        let future_ts = Utc::now() + chrono::Duration::seconds(60);
        let mut meta = store.load_metadata().expect("load metadata");
        meta.notes[0].updated_at = future_ts;
        store.save_metadata(&meta).expect("save future timestamp");

        let updated = store
            .update_note(
                &created.id,
                SaveNoteRequest {
                    title: "时钟测试".into(),
                    content: "- [x] 任务".into(),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .expect("update note");
        assert!(
            updated.updated_at.timestamp_millis() > future_ts.timestamp_millis(),
            "update_note 必须严格推进 LWW 时钟以抵抗跨端时钟偏差"
        );
        assert!(updated.tags.is_empty());
    }

    #[test]
    fn rename_and_delete_tag_respects_hierarchy_merge_vault_and_trash_boundaries() {
        let store = test_store("tag-manage-boundaries");
        let n_pub1 = store
            .create_note(SaveNoteRequest {
                title: "公开1".into(),
                content: "正文1".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let n_pub2 = store
            .create_note(SaveNoteRequest {
                title: "公开2".into(),
                content: "正文2".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let n_vault = store
            .create_note(SaveNoteRequest {
                title: "暗匣1".into(),
                content: "秘密".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let n_trash = store
            .create_note(SaveNoteRequest {
                title: "回收站1".into(),
                content: "旧文".into(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();

        store
            .set_tags(
                &n_pub1.id,
                vec!["交易".into(), "交易/早盘".into(), "投资".into()],
            )
            .unwrap();
        store
            .set_tags(&n_pub2.id, vec!["交易/复盘".into(), "日常".into()])
            .unwrap();
        store.set_privacy(&n_vault.id, "vault").unwrap();
        store
            .set_tags(&n_vault.id, vec!["交易".into(), "交易/早盘".into()])
            .unwrap();
        store.set_tags(&n_trash.id, vec!["交易".into()]).unwrap();
        store.soft_delete_note(&n_trash.id).unwrap();

        store
            .set_pinned_tags(
                vec!["交易".into(), "交易/早盘".into(), "日常".into()],
                false,
            )
            .unwrap();
        store.set_pinned_tags(vec!["交易".into()], true).unwrap();

        // 1) 公开作用域重命名 交易 -> 投资（联动子印签且自动合并去重）
        let renamed = store.rename_tag("交易", "投资", true, false).unwrap();
        assert_eq!(renamed.affected_notes, 2);
        assert_eq!(renamed.pinned_tags, vec!["投资", "投资/早盘", "日常"]);

        let listed = store.list_notes().unwrap();
        let pub1 = listed.iter().find(|n| n.id == n_pub1.id).unwrap();
        let pub2 = listed.iter().find(|n| n.id == n_pub2.id).unwrap();
        let vault = listed.iter().find(|n| n.id == n_vault.id).unwrap();
        assert_eq!(pub1.tags, vec!["投资", "投资/早盘"]);
        assert_eq!(pub2.tags, vec!["投资/复盘", "日常"]);
        // 暗匣与回收站笔记的印签与暗匣置顶均不得被公开操作波及
        assert_eq!(vault.tags, vec!["交易", "交易/早盘"]);
        assert_eq!(store.get_pinned_tags(true).unwrap(), vec!["交易"]);
        let trash = store.list_trash_notes().unwrap();
        assert_eq!(trash[0].tags, vec!["交易"]);

        // 2) 公开作用域删除 投资（含子印签）：仅移除标签，绝不删除笔记正文
        let deleted = store.delete_tag("投资", true, false).unwrap();
        assert_eq!(deleted.affected_notes, 2);
        assert_eq!(deleted.pinned_tags, vec!["日常"]);
        let listed_after = store.list_notes().unwrap();
        assert_eq!(listed_after.len(), 3);
        assert!(listed_after
            .iter()
            .find(|n| n.id == n_pub1.id)
            .unwrap()
            .tags
            .is_empty());
        assert_eq!(
            listed_after
                .iter()
                .find(|n| n.id == n_pub2.id)
                .unwrap()
                .tags,
            vec!["日常"]
        );
        assert_eq!(
            listed_after
                .iter()
                .find(|n| n.id == n_vault.id)
                .unwrap()
                .tags,
            vec!["交易", "交易/早盘"]
        );

        // 3) 暗匣作用域独立重命名仅作用于暗匣笔记与暗匣置顶
        let vault_renamed = store.rename_tag("交易", "私密计划", true, true).unwrap();
        assert_eq!(vault_renamed.affected_notes, 1);
        assert_eq!(vault_renamed.pinned_tags, vec!["私密计划"]);
        assert_eq!(store.get_pinned_tags(false).unwrap(), vec!["日常"]);
    }

    #[test]
    fn list_notes_marks_media_and_empty_tags_initialized_without_advancing_clock() {
        let dir = std::env::temp_dir().join(format!(
            "suji-media-meta-init-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        let store = NoteStore::new(dir.clone(), dir.clone());
        fs::create_dir_all(store.notes_dir()).unwrap();

        let id = "11111111-1111-4111-8111-111111111111";
        let trash_id = "22222222-2222-4222-8222-222222222222";
        let old_ts = DateTime::parse_from_rfc3339("2026-01-01T00:00:00Z")
            .unwrap()
            .with_timezone(&Utc);
        let file_name = format!("{id}_plain.md");
        fs::write(
            store.notes_dir().join(&file_name),
            "纯文字笔记无图无音频无标签",
        )
        .unwrap();
        fs::write(store.notes_dir().join(format!("{trash_id}_t.md")), "回收站").unwrap();
        store
            .save_metadata(&MetadataFile {
                notes: vec![
                    NoteMetadata {
                        id: id.into(),
                        title: "plain".into(),
                        file_name,
                        category: String::new(),
                        created_at: old_ts,
                        updated_at: old_ts,
                        word_count: 10,
                        preview: "纯文字".into(),
                        kind: "markdown".into(),
                        deleted_at: None,
                        pinned: false,
                        cover_image: None,
                        cover_is_leading: None,
                        tags: Vec::new(),
                        tags_initialized: false,
                        todo_tag_initialized: true,
                        media_meta_initialized: false,
                        has_audio: false,
                        privacy: String::new(),
                    },
                    NoteMetadata {
                        id: trash_id.into(),
                        title: "trash".into(),
                        file_name: format!("{trash_id}_t.md"),
                        category: String::new(),
                        created_at: old_ts,
                        updated_at: old_ts,
                        word_count: 3,
                        preview: "回收站".into(),
                        kind: "markdown".into(),
                        deleted_at: Some(1_700_000_000_000),
                        pinned: false,
                        cover_image: None,
                        cover_is_leading: None,
                        tags: Vec::new(),
                        tags_initialized: true,
                        todo_tag_initialized: true,
                        media_meta_initialized: false,
                        has_audio: false,
                        privacy: String::new(),
                    },
                ],
                ..Default::default()
            })
            .unwrap();

        let listed = store.list_notes().unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].updated_at, old_ts, "补标绝不能推进 updated_at");
        assert!(listed[0].media_meta_initialized);
        assert!(listed[0].tags_initialized);
        assert_eq!(
            store.list_trash_notes().unwrap().len(),
            1,
            "回收站条目必须完整保留"
        );

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn extract_cover_image_handles_multibyte_utf8_and_caps_inline_data_uri() {
        // 含 `<a中>` 时绝不能因 UTF-8 字节边界切片 panic
        assert_eq!(extract_cover_image("测试 <a中> 和 <中文> 文本"), None);
        assert_eq!(
            extract_cover_image("前言\n<IMG src=\"images/n1/a.png\">\n"),
            Some("images/n1/a.png".to_string())
        );
        let tiny_data = "data:image/png;base64,iVBORw0KGgo=";
        assert_eq!(
            extract_cover_image(&format!("![]({tiny_data})")),
            Some(tiny_data.to_string())
        );
        let huge_data = format!("data:image/png;base64,{}", "A".repeat(9000));
        assert_eq!(extract_cover_image(&format!("![]({huge_data})")), None);
        assert!(extract_has_audio("听一段 <AUDIO src=\"x\">"));
        assert!(extract_has_audio("![](AUDIO/n1/clip.m4a)"));
        assert!(!extract_has_audio("普通纯文本"));
    }

    #[test]
    fn needs_image_migration_skips_clean_markdown_images() {
        assert!(!needs_image_migration(
            "plain",
            "<img src=\"images/a.png\">"
        ));
        assert!(!needs_image_migration(
            "markdown",
            "# 标题\n\n![](images/n1/photo.png)\n\n正文"
        ));
        assert!(!needs_image_migration(
            "markdown",
            "![说明](/attachments/abc.webp)"
        ));
        assert!(needs_image_migration(
            "markdown",
            "前文 ![](images/n1/photo.png) 后文"
        ));
        assert!(needs_image_migration(
            "markdown",
            "<IMG src=\"images/n1/a.png\" />"
        ));
        assert!(needs_image_migration(
            "markdown",
            "![](data:image/png;base64,abc)"
        ));
        assert!(needs_image_migration(
            "markdown",
            "<p>旧文</p>\n![](images/n1/a.png)"
        ));
    }

    #[test]
    fn clean_all_unused_images_respects_trash_cross_refs_and_removes_orphans() {
        let store = test_store("clean-all-unused");
        let keep_note = store
            .create_note(SaveNoteRequest {
                title: "保留笔记".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let used_ref = store
            .save_image(&keep_note.id, b"used-bytes", "png")
            .unwrap();
        let unused_ref = store
            .save_image(&keep_note.id, b"unused-bytes", "png")
            .unwrap();
        let encoded_ref = format!("images/{}/space%20file.png", keep_note.id);
        fs::write(
            store.images_dir(&keep_note.id).join("space file.png"),
            b"space-bytes",
        )
        .unwrap();
        let updated_keep = store
            .update_note(
                &keep_note.id,
                SaveNoteRequest {
                    title: "保留笔记".into(),
                    content: format!("![]({used_ref})\n![](<{encoded_ref}>)"),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();

        // 回收站笔记里的未引用/已引用图片均不可触碰
        let trash_note = store
            .create_note(SaveNoteRequest {
                title: "回收站笔记".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let trash_unused = store
            .save_image(&trash_note.id, b"trash-bytes", "png")
            .unwrap();
        store.soft_delete_note(&trash_note.id).unwrap();

        // 跨笔记引用：目录归属于 other_id，但正文被 keep_note 或另一篇引用
        let cross_ref_note = store
            .create_note(SaveNoteRequest {
                title: "引用者".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let cross_owner = store
            .create_note(SaveNoteRequest {
                title: "被引用原主".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let cross_img = store
            .save_image(&cross_owner.id, b"cross-bytes", "png")
            .unwrap();
        store
            .update_note(
                &cross_ref_note.id,
                SaveNoteRequest {
                    title: "引用者".into(),
                    content: format!("<img src=\"{cross_img}\">"),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();

        // 彻底不存在对应笔记的孤立图片目录
        let orphan_dir = store.data_dir.join("images").join("deleted-forever-note");
        fs::create_dir_all(&orphan_dir).unwrap();
        fs::write(orphan_dir.join("ghost.png"), b"ghost").unwrap();

        let res = store.clean_all_unused_images().unwrap();
        assert_eq!(res.scanned_notes, 3);
        assert_eq!(
            res.removed_count, 2,
            "仅删除活跃笔记的 unused_ref 与孤立 ghost.png"
        );
        assert_eq!(res.removed_orphan_dirs, 1);

        assert!(store.data_dir.join(&used_ref).exists());
        assert!(store
            .images_dir(&keep_note.id)
            .join("space file.png")
            .exists());
        assert!(!store.data_dir.join(&unused_ref).exists());
        assert!(store.data_dir.join(&trash_unused).exists());
        assert!(store.data_dir.join(&cross_img).exists());
        assert!(!orphan_dir.exists());

        // 绝不推进任何笔记的 updated_at
        let after_keep = store.read_note(&keep_note.id).unwrap();
        assert_eq!(after_keep.updated_at, updated_keep.updated_at);
    }

    #[test]
    fn app_config_defaults_font_choice_when_missing_in_legacy_json() {
        let legacy = r#"{
            "locale":"zh-CN",
            "globalShortcut":"Ctrl+Space",
            "closeToTray":true,
            "autostart":false,
            "defaultViewMode":"split"
        }"#;
        let parsed: AppConfig = serde_json::from_str(legacy).unwrap();
        assert_eq!(parsed.font_choice, "harmony");
        assert_eq!(parsed.custom_font_family, "");
    }

    #[test]
    fn extract_cover_meta_detects_leading_and_trailing_covers() {
        assert_eq!(
            extract_cover_meta("![](images/n1/a.png)", ""),
            (Some("images/n1/a.png".to_string()), Some(true))
        );
        assert_eq!(
            extract_cover_meta("# 周报\n\n![](images/n1/a.png)", "周报"),
            (Some("images/n1/a.png".to_string()), Some(true))
        );
        assert_eq!(
            extract_cover_meta(
                "- [ ] pc这里为什么是空白的预览图。\n![](images/n1/a.png)",
                "bug-12.7.1"
            ),
            (Some("images/n1/a.png".to_string()), Some(true))
        );
        let trailing = concat!(
            "- [x] 经常性点击清理未使用图片，有20张\n",
            "- [x] 图片编辑工具底下那一排，第一个【选择】可以固定第一个。\n",
            "- [x] pc上设置里面增加字体自定义的选项\n",
            "- [x] 图中标题下方的时间，字数，分类层级，显示不整齐\n",
            "![](images/n1/trailing.jpg)"
        );
        assert_eq!(
            extract_cover_meta(trailing, "bug-12.6.1"),
            (Some("images/n1/trailing.jpg".to_string()), Some(false))
        );
        assert_eq!(
            extract_cover_meta(
                "<div><p>标题</p><img src=\"images/n1/b.png\"></div>",
                "标题"
            ),
            (Some("images/n1/b.png".to_string()), Some(true))
        );
        assert_eq!(
            extract_cover_meta("中文测试 <a中> 边界\n![](images/n1/c.png)", ""),
            (Some("images/n1/c.png".to_string()), Some(true))
        );
        assert_eq!(extract_cover_meta("纯文本无封面", "无图"), (None, None));
    }

    #[test]
    fn list_notes_backfills_cover_is_leading_once_without_moving_timestamps_or_dropping_trash() {
        let dir = std::env::temp_dir().join(format!(
            "suji-cover-leading-backfill-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        let store = NoteStore::new(dir.clone(), dir.clone());
        fs::create_dir_all(store.notes_dir()).unwrap();

        let lead_id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        let trail_id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
        let trash_id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
        let old_ts = DateTime::parse_from_rfc3339("2026-01-01T00:00:00Z")
            .unwrap()
            .with_timezone(&Utc);
        fs::write(
            store.notes_dir().join(format!("{lead_id}_lead.md")),
            "# lead\n![](images/lead.png)",
        )
        .unwrap();
        fs::write(
            store.notes_dir().join(format!("{trail_id}_trail.md")),
            "- [x] 这里有足够长的前导文字超过三十个非空白字符以验证非首部封面判定\n![](images/trail.png)",
        )
        .unwrap();
        fs::write(
            store.notes_dir().join(format!("{trash_id}_trash.md")),
            "回收站",
        )
        .unwrap();

        store
            .save_metadata(&MetadataFile {
                notes: vec![
                    NoteMetadata {
                        id: lead_id.into(),
                        title: "lead".into(),
                        file_name: format!("{lead_id}_lead.md"),
                        category: String::new(),
                        created_at: old_ts,
                        updated_at: old_ts,
                        word_count: 10,
                        preview: String::new(),
                        kind: "markdown".into(),
                        deleted_at: None,
                        pinned: false,
                        cover_image: Some("images/lead.png".into()),
                        cover_is_leading: None,
                        tags: Vec::new(),
                        tags_initialized: true,
                        todo_tag_initialized: true,
                        media_meta_initialized: true,
                        has_audio: false,
                        privacy: String::new(),
                    },
                    NoteMetadata {
                        id: trail_id.into(),
                        title: "trail".into(),
                        file_name: format!("{trail_id}_trail.md"),
                        category: String::new(),
                        created_at: old_ts,
                        updated_at: old_ts,
                        word_count: 40,
                        preview: String::new(),
                        kind: "markdown".into(),
                        deleted_at: None,
                        pinned: false,
                        cover_image: Some("images/trail.png".into()),
                        cover_is_leading: None,
                        tags: Vec::new(),
                        tags_initialized: true,
                        todo_tag_initialized: true,
                        media_meta_initialized: true,
                        has_audio: false,
                        privacy: String::new(),
                    },
                    NoteMetadata {
                        id: trash_id.into(),
                        title: "trash".into(),
                        file_name: format!("{trash_id}_trash.md"),
                        category: String::new(),
                        created_at: old_ts,
                        updated_at: old_ts,
                        word_count: 3,
                        preview: "回收站".into(),
                        kind: "markdown".into(),
                        deleted_at: Some(1_700_000_000_000),
                        pinned: false,
                        cover_image: None,
                        cover_is_leading: None,
                        tags: Vec::new(),
                        tags_initialized: true,
                        todo_tag_initialized: true,
                        media_meta_initialized: true,
                        has_audio: false,
                        privacy: String::new(),
                    },
                ],
                ..Default::default()
            })
            .unwrap();

        let listed = store.list_notes().unwrap();
        assert_eq!(listed.len(), 2);
        let lead = listed.iter().find(|n| n.id == lead_id).unwrap();
        let trail = listed.iter().find(|n| n.id == trail_id).unwrap();
        assert_eq!(lead.cover_is_leading, Some(true));
        assert_eq!(trail.cover_is_leading, Some(false));
        assert_eq!(lead.updated_at, old_ts);
        assert_eq!(trail.updated_at, old_ts);
        assert_eq!(store.list_trash_notes().unwrap().len(), 1);

        let meta_path = dir.join("metadata.json");
        let saved_json = fs::read_to_string(&meta_path).unwrap();
        let reparsed: MetadataFile = serde_json::from_str(&saved_json).unwrap();
        let disk_trail = reparsed.notes.iter().find(|n| n.id == trail_id).unwrap();
        assert_eq!(disk_trail.cover_is_leading, Some(false));
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn migrates_legacy_monet_paper_theme_losslessly_and_roundtrips_accent_fields() {
        let store_light = test_store("monet-migrate-light");
        fs::create_dir_all(store_light.data_dir().join("notes")).unwrap();
        fs::write(
            store_light.config_path(),
            r#"{
  "globalShortcut": "Ctrl+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split",
  "theme": "light",
  "paperTheme": "monet"
}"#,
        )
        .unwrap();
        let cfg_light = store_light.load_config().expect("load light legacy monet");
        assert_eq!(cfg_light.paper_theme, "xuan");
        assert_eq!(cfg_light.accent_mode, "monet");
        assert!(!cfg_light.monet_tint_paper);
        let persisted_raw = fs::read_to_string(store_light.config_path()).unwrap();
        assert!(persisted_raw.contains(r#""paperTheme": "xuan""#));
        assert!(persisted_raw.contains(r#""accentMode": "monet""#));

        let store_dark = test_store("monet-migrate-dark");
        fs::create_dir_all(store_dark.data_dir().join("notes")).unwrap();
        fs::write(
            store_dark.config_path(),
            r#"{
  "globalShortcut": "Ctrl+Space",
  "closeToTray": true,
  "autostart": false,
  "defaultViewMode": "split",
  "theme": "dark",
  "paperTheme": "monet"
}"#,
        )
        .unwrap();
        let cfg_dark = store_dark.load_config().expect("load dark legacy monet");
        assert_eq!(cfg_dark.paper_theme, "pine-ink");
        assert_eq!(cfg_dark.accent_mode, "monet");
        assert!(!cfg_dark.monet_tint_paper);

        let mut custom = store_light.default_config();
        custom.paper_theme = "frost".into();
        custom.accent_mode = "monet".into();
        custom.monet_tint_paper = true;
        let saved = store_light.save_config(custom).expect("save custom accent");
        assert_eq!(saved.paper_theme, "frost");
        assert_eq!(saved.accent_mode, "monet");
        assert!(saved.monet_tint_paper);
        let reloaded = store_light.load_config().expect("reload custom accent");
        assert_eq!(reloaded, saved);
    }

    #[test]
    fn search_v2_supports_cjk_structured_filters_ocr_privacy_and_rebuild() {
        let store = test_store("search-v2-full");

        // 1. 公开笔记：含标题、正文、OCR 图片、待办与多级印签
        let pub_note = store
            .create_note(SaveNoteRequest {
                title: "季度复盘".into(),
                content: "今天定位了 bug-12.7.1 渲染问题\n- [ ] 补写回归用例\n![](images/placeholder/demo.png)"
                    .into(),
                category: "工作/前端".into(),
                kind: "markdown".into(),
            })
            .unwrap();
        let img_rel = store
            .save_image(&pub_note.id, b"fake-png-bytes-for-ocr", "png")
            .unwrap();
        let pub_note = store
            .update_note(
                &pub_note.id,
                SaveNoteRequest {
                    title: "季度复盘".into(),
                    content: format!(
                        "今天定位了 bug-12.7.1 渲染问题\n- [ ] 补写回归用例\n![]({img_rel})"
                    ),
                    category: "工作/前端".into(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();
        store
            .set_tags(&pub_note.id, vec!["交易/早盘".into(), "待办".into()])
            .unwrap();

        let img_abs = store.resolve_existing_media_path(&img_rel).unwrap();
        let (img_sha, _) = sha256_file_cached(&img_abs).unwrap();
        store
            .save_ocr_sidecar(&OcrSidecarV1 {
                schema_version: 1,
                kind: "ocr".into(),
                media_sha256: img_sha.clone(),
                status: "ok".into(),
                engine: "winrt-ocr".into(),
                language: "zh-Hans".into(),
                updated_at_ms: 1_765_540_000_000,
                device_id: "dev-pc".into(),
                text: "发票报销验证码 X9981".into(),
                lines: vec![],
            })
            .unwrap();

        // 同名不同前缀分类："工作室" 不应被 cat:工作 误命中
        let other_cat = store
            .create_note(SaveNoteRequest {
                title: "渲染草稿".into(),
                content: "渲染细节".into(),
                category: "工作室".into(),
                kind: "markdown".into(),
            })
            .unwrap();

        // 2. 防窥笔记（masked）：仅标题/分类/印签可搜，正文与图片 OCR 绝不泄露也不落盘进索引缓存
        let masked_note = store
            .create_note(SaveNoteRequest {
                title: "银行卡备忘".into(),
                content: "防窥绝密口令 SECRET_ALPHA_999".into(),
                category: "生活".into(),
                kind: "markdown".into(),
            })
            .unwrap();
        let masked_img = store
            .save_image(&masked_note.id, b"masked-secret-image-bytes", "png")
            .unwrap();
        let masked_abs = store.resolve_existing_media_path(&masked_img).unwrap();
        let (masked_sha, _) = sha256_file_cached(&masked_abs).unwrap();
        store
            .update_note(
                &masked_note.id,
                SaveNoteRequest {
                    title: "银行卡备忘".into(),
                    content: format!("防窥绝密口令 SECRET_ALPHA_999\n![]({masked_img})"),
                    category: "生活".into(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();
        store
            .save_ocr_sidecar(&OcrSidecarV1 {
                schema_version: 1,
                kind: "ocr".into(),
                media_sha256: masked_sha.clone(),
                status: "ok".into(),
                engine: "winrt-ocr".into(),
                language: "zh-Hans".into(),
                updated_at_ms: 1_765_540_000_000,
                device_id: "dev-pc".into(),
                text: "MASKED_OCR_TOKEN_777".into(),
                lines: vec![],
            })
            .unwrap();
        store.set_privacy(&masked_note.id, "masked").unwrap();

        // 3. 暗匣笔记（vault）：Public 彻底隐身，仅 VaultOnly 可搜
        let vault_note = store
            .create_note(SaveNoteRequest {
                title: "暗匣密钥".into(),
                content: "VAULT_SECRET_TOKEN_XYZ".into(),
                category: "".into(),
                kind: "markdown".into(),
            })
            .unwrap();
        store.set_privacy(&vault_note.id, "vault").unwrap();

        // A. CJK 单字 / 双字 / 英文编号命中 & 标题权重优先
        let hits_single = store
            .search_notes_parsed("复", SearchScope::Public)
            .unwrap();
        assert_eq!(hits_single.len(), 1);
        assert_eq!(hits_single[0].id, pub_note.id);
        assert!(hits_single[0]
            .matched_sources
            .contains(&crate::search::MatchSource::Title));

        let hits_bug = store
            .search_notes_parsed("bug-12.7.1", SearchScope::Public)
            .unwrap();
        assert_eq!(hits_bug.len(), 1);

        // B. 结构化筛选：父印签匹配、分类段级边界、has:ocr、has:todo
        let hits_cat = store
            .search_notes_parsed("渲染 cat:工作 has:todo #交易", SearchScope::Public)
            .unwrap();
        assert_eq!(hits_cat.len(), 1);
        assert_eq!(hits_cat[0].id, pub_note.id);
        assert_ne!(hits_cat[0].id, other_cat.id);

        // C. OCR 文本合并检索（命中 MatchSource::Ocr 与图片路径）
        let hits_ocr = store
            .search_notes_parsed("X9981 has:ocr", SearchScope::Public)
            .unwrap();
        assert_eq!(hits_ocr.len(), 1);
        assert_eq!(hits_ocr[0].id, pub_note.id);
        assert!(hits_ocr[0]
            .matched_sources
            .contains(&crate::search::MatchSource::Ocr));
        assert_eq!(
            hits_ocr[0].matched_media_path.as_deref(),
            Some(img_rel.as_str())
        );

        // D. 隐私隔离：Public 搜不到 vault，且搜不到 masked 正文与 masked OCR；
        //    搜 masked 标题返回「私密内容已隐藏」，且磁盘索引文件绝不含防窥正文/OCR
        assert!(store
            .search_notes_parsed("VAULT_SECRET_TOKEN_XYZ", SearchScope::Public)
            .unwrap()
            .is_empty());
        assert!(store
            .search_notes_parsed("SECRET_ALPHA_999", SearchScope::Public)
            .unwrap()
            .is_empty());
        assert!(store
            .search_notes_parsed("MASKED_OCR_TOKEN_777", SearchScope::Public)
            .unwrap()
            .is_empty());

        let masked_title_hits = store
            .search_notes_parsed("银行卡", SearchScope::Public)
            .unwrap();
        assert_eq!(masked_title_hits.len(), 1);
        assert_eq!(masked_title_hits[0].snippet, "私密内容已隐藏");

        let vault_hits = store
            .search_notes_parsed("VAULT_SECRET_TOKEN_XYZ", SearchScope::VaultOnly)
            .unwrap();
        assert_eq!(vault_hits.len(), 1);
        assert_eq!(vault_hits[0].id, vault_note.id);

        let cache_path = store.data_dir().join("cache").join("search_index_v1.json");
        let cache_raw = fs::read_to_string(&cache_path).unwrap();
        assert!(!cache_raw.contains("SECRET_ALPHA_999"));
        assert!(!cache_raw.contains("MASKED_OCR_TOKEN_777"));

        // E. 索引损坏自愈：破坏磁盘缓存 + 清除内存脏状态后应静默重建
        fs::write(&cache_path, "{corrupt-json").unwrap();
        crate::search::mark_dirty_all(store.data_dir());
        assert_eq!(
            store
                .search_notes_parsed("X9981", SearchScope::Public)
                .unwrap()
                .len(),
            1
        );

        // F. 同毫秒立即修改后再搜不陈旧
        store
            .update_note(
                &pub_note.id,
                SaveNoteRequest {
                    title: "季度复盘".into(),
                    content: format!("已更新为 INSTANT_FRESH_WORD\n![]({img_rel})"),
                    category: "工作/前端".into(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();
        assert_eq!(
            store
                .search_notes_parsed("INSTANT_FRESH_WORD", SearchScope::Public)
                .unwrap()
                .len(),
            1
        );

        // G. sync_list_media 绝不放行 attachments/ocr/
        let synced_media = store.sync_list_media().unwrap();
        assert!(synced_media.iter().all(|m| !m.path.contains("ocr/")));
        assert!(store
            .safe_media_path(&format!("attachments/ocr/{img_sha}.json"))
            .is_err());

        // H. 快照创建、pre_restore 二次保护、保留 vault 隐私 & 彻底删除连带清快照
        let snap_meta = store
            .create_note_snapshot(&vault_note.id, "mcp_append", "mcp:test")
            .unwrap();
        store
            .update_note(
                &vault_note.id,
                SaveNoteRequest {
                    title: "暗匣密钥".into(),
                    content: "被误改后的内容".into(),
                    category: "".into(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();
        let restored = store
            .restore_note_snapshot(&vault_note.id, &snap_meta.snapshot_id, "user")
            .unwrap();
        assert_eq!(restored.content, "VAULT_SECRET_TOKEN_XYZ");
        assert_eq!(restored.privacy, "vault", "恢复快照绝不可降级当前隐私级别");
        assert_eq!(store.list_note_snapshots(&vault_note.id).unwrap().len(), 2);

        store.delete_note(&vault_note.id).unwrap();
        assert!(store
            .list_note_snapshots(&vault_note.id)
            .unwrap()
            .is_empty());

        // I. clean_all_unused_images 连带清理孤儿 OCR JSON 并保留活跃 OCR
        let orphan_sha = sha256_hex(b"orphan-image-no-longer-referenced");
        store
            .save_ocr_sidecar(&OcrSidecarV1 {
                schema_version: 1,
                kind: "ocr".into(),
                media_sha256: orphan_sha.clone(),
                status: "ok".into(),
                engine: "winrt-ocr".into(),
                language: "zh-Hans".into(),
                updated_at_ms: 1_765_540_000_000,
                device_id: "dev-pc".into(),
                text: "已删除图片的文字".into(),
                lines: vec![],
            })
            .unwrap();
        store.clean_all_unused_images().unwrap();
        assert!(store.load_ocr_sidecar(&orphan_sha).unwrap().is_none());
        assert!(store.load_ocr_sidecar(&img_sha).unwrap().is_some());

        // J. AppConfig 向后兼容缺省 auto_ocr_enabled = true；待识字队列去重且跳过 ok/empty
        let legacy_cfg: AppConfig = serde_json::from_str(
            r#"{
                "globalShortcut": "Ctrl+Space",
                "closeToTray": true,
                "autostart": false,
                "defaultViewMode": "split"
            }"#,
        )
        .unwrap();
        assert!(legacy_cfg.auto_ocr_enabled);

        let img_b_ref = store.save_attachment(b"png-bytes-b", "png").unwrap();
        let img_c_ref = store.save_attachment(b"png-bytes-c", "png").unwrap();
        let img_b_sha = sha256_hex(b"png-bytes-b");
        let img_c_sha = sha256_hex(b"png-bytes-c");
        let note_dup_a = store
            .create_note(SaveNoteRequest {
                title: "重复图A".into(),
                content: format!("![]({img_b_ref})\n![]({img_c_ref})"),
                category: "".into(),
                kind: "markdown".into(),
            })
            .unwrap();
        let note_dup_b = store
            .create_note(SaveNoteRequest {
                title: "重复图B".into(),
                content: format!("![]({img_b_ref})"),
                category: "".into(),
                kind: "markdown".into(),
            })
            .unwrap();
        // 为 img_c 写入 status="empty" 哨兵，验证不会再次出现在 pending 队列
        store
            .save_ocr_sidecar(&OcrSidecarV1 {
                schema_version: 1,
                kind: "ocr".into(),
                media_sha256: img_c_sha,
                status: "empty".into(),
                engine: "winrt-ocr".into(),
                language: "zh-Hans".into(),
                updated_at_ms: 1_765_540_000_001,
                device_id: "dev-pc".into(),
                text: String::new(),
                lines: vec![],
            })
            .unwrap();

        let pending = store.list_pending_ocr_images(10).unwrap();
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].media_sha256, img_b_sha);
        assert!(pending[0].note_ids.contains(&note_dup_a.id));
        assert!(pending[0].note_ids.contains(&note_dup_b.id));

        let summary = store.ocr_library_summary().unwrap();
        assert_eq!(summary.total_images, 4);
        assert_eq!(summary.completed_images, 3);
        assert_eq!(summary.pending_images, 1);
        assert_eq!(summary.legacy_engine_images, 3);

        let legacy = store
            .list_legacy_ocr_images(crate::ocr_pipeline::RAPID_OCR_ENGINE_ID, 10)
            .unwrap();
        assert_eq!(legacy.len(), 3);

        // 限制 limit=1 仅返回 1 项且保持有序
        assert_eq!(store.list_pending_ocr_images(1).unwrap().len(), 1);

        // SearchNotesV2Request 端到端校验 + masked 笔记绝不命中 MatchSource::Ocr
        let v2_req = crate::search::SearchNotesV2Request {
            query: "X9981".into(),
            has_ocr: Some(true),
            limit: Some(5),
            ..Default::default()
        };
        let v2_hits = store.search_notes_v2(&v2_req.into_search_query()).unwrap();
        assert_eq!(v2_hits.len(), 1);
        assert_eq!(v2_hits[0].id, pub_note.id);
        assert!(v2_hits[0]
            .matched_sources
            .contains(&crate::search::MatchSource::Ocr));
        assert!(store
            .search_notes_v2(
                &crate::search::SearchNotesV2Request {
                    query: "MASKED_OCR_TOKEN_777".into(),
                    ..Default::default()
                }
                .into_search_query()
            )
            .unwrap()
            .is_empty());
    }
}
