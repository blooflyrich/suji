//! 数据层核心数据结构：同步状态表、冲突描述、合并结果。
//!
//! 字段设计严格对应需求 2.2：
//!   doc_id | rev(单调递增) | device_id | content_hash | updated_at | deleted | base_hash

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const SYNC_STATE_VERSION: u32 = 1;

/// 一个本地媒体附件（图片 / 录音）的元数据，用于双端同步清单交换。
///
/// v1.2.8 采用「相对路径原样同步」：正文里的 `![](images/...)` 引用不做任何
/// 迁移或重写，对端把同一个相对路径下的字节补齐即可正常渲染。这样既不动
/// 笔记正文格式、不动 content_hash / 状态表，也兼容历史两种布局：
///   - `images/_shared/<sha256>.png`（旧笔记 / 图片编辑器）
///   - `images/<note_id>/<uuid>.png`（v1.2.7 起粘贴与移动端插图）
///   - `audio/<note_id>/<uuid>.webm`（v1.2.8 起录音 / 插入音频）
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentMeta {
    /// 相对 `data_dir` 的 POSIX 风格路径，恒以 `images/` 或 `audio/` 开头。
    pub path: String,
    /// 文件字节的 SHA-256（小写十六进制），接收端落盘前必须校验。
    pub hash: String,
    /// 文件字节数，用于分批与校验。
    pub size: u64,
    /// 小写扩展名（不含点），如 `png` / `jpg` / `webm`。
    pub ext: String,
}

/// 单帧附件负载的字节预算。JSON + base64 会膨胀约 4/3，留足余量后
/// 远低于 `sync::envelope::MAX_FRAME_BYTES`（32MB）。
pub const ATTACHMENT_FRAME_BUDGET: u64 = 4 * 1024 * 1024;

/// 随正文一起同步的笔记元数据（v1.2.9）。
///
/// 之前 `NotePayload` 只带 `content` + `kind`，接收端新建笔记时只能拿正文首行
/// 当标题、空正文就写死「同步笔记」，且已存在的笔记永不更新标题 —— 这就是
/// 用户看到的「手机新建的文本笔记同步到电脑变成固定的同步笔记」。
///
/// 标题/分类/类型采用**字段级 LWW**：updatedAt 大者胜；相等时按 deviceId
/// 字典序裁决。两端各自用绝对值比较，不需要知道谁是本地、谁是对端，
/// 因此能算出同一个赢家，不会互相「顶回来」。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct NoteSyncMeta {
    pub title: String,
    pub category: String,
    /// Unix 毫秒
    pub created_at: i64,
    /// 元数据最后修改时间（LWW 时钟，Unix 毫秒）
    pub updated_at: i64,
    /// markdown / plain
    pub kind: String,
    /// v1.3.0 回收站：软删除时间（Unix 毫秒），0 表示未删除。
    /// 复用字段级 LWW 与 `meta_updated_at` 时钟同步；彻底删除前正文与图片始终保留。
    #[serde(default)]
    pub deleted_at: i64,
    /// v1.6.0 笔记置顶：随字段级 LWW 一起跨端同步。
    #[serde(default)]
    pub pinned: bool,
    /// v1.9.0 印签（标签）：显式标签与正文 `#标签` 合并后的去重集合，随字段级 LWW 一起跨端同步。
    #[serde(default)]
    pub tags: Vec<String>,
    /// v3.1.0 隐私级别：""（普通）/ "masked"（列表防窥遮罩）/ "vault"（私密暗匣隐匿），随字段级 LWW 跨端同步。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub privacy: String,
}

impl NoteSyncMeta {
    /// 确定性 LWW：返回 true 表示 `a` 胜过 `b`。
    /// 时钟相等时用 deviceId 字典序兜底，绝不依赖两端本地时钟谁后写。
    pub fn a_wins(a: &Self, a_device: &str, b: &Self, b_device: &str) -> bool {
        (a.updated_at, a_device) > (b.updated_at, b_device)
    }
}

/// 单条笔记（或图片附件组）的同步状态。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DocState {
    /// 笔记稳定 ID（跨越改标题/改文件名不变）
    pub doc_id: String,
    /// 单调递增版本号，每次本地变更 +1
    pub rev: u64,
    /// 最后一次修改该笔记的设备 ID
    pub device_id: String,
    /// 当前正文内容哈希
    pub content_hash: String,
    /// 最后更新时间（Unix 毫秒）
    pub updated_at: i64,
    /// 上次两端一致时的内容哈希，作为三方合并基准
    pub base_hash: String,
    /// 墓碑标记：删除不移除记录，只置位
    #[serde(default)]
    pub deleted: bool,
    /// 删除时间（Unix 毫秒），供 UI 显示
    #[serde(default)]
    pub deleted_at: Option<i64>,
    /// 墓碑产生时本机的逻辑时钟（Water-mark），用于无中心协调的安全清理
    #[serde(default)]
    pub deleted_clock: Option<u64>,
    /// v1.2.9：元数据的 LWW 时钟（metadata.updatedAt）。
    /// 只改标题不改正文时，正文哈希不变；若状态表不记录这个时钟，
    /// 两端会判 in_sync，标题永远同步不过去。默认 0 兼容旧状态表。
    #[serde(default)]
    pub meta_updated_at: i64,
    /// v1.3.0：分类指纹，纳入 `diff_states` 让「只改分类」也能触发收敛。
    /// 有意**不**纳入 `state_fingerprint`，保持与旧版写保护算法兼容。
    #[serde(default)]
    pub meta_category_hash: u64,
}

/// 分类路径的确定性指纹（两端必须算出同一个值）。
pub fn category_fingerprint(category: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    category.hash(&mut h);
    h.finish()
}

impl DocState {
    /// 该条目是否为墓碑。
    pub fn is_tombstone(&self) -> bool {
        self.deleted
    }
}

fn is_zero_i64(value: &i64) -> bool {
    *value == 0
}

/// v4.0.1：主页置顶印签列表与确定性 LWW 时钟（支持公开/暗匣独立跨设备局域网同步）。
///
/// 采用 `(updated_at, device_id)` 确定性 LWW 裁决：
/// - 只要做过显式修改（含清空全部置顶），`updated_at > 0`，序列化后可覆盖对端旧列表防复活；
/// - 未初始化的旧端（缺省字段反序列化为 `updated_at == 0`）绝不覆盖新端已置顶数据。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct PinnedTagsState {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
    #[serde(default, skip_serializing_if = "is_zero_i64")]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub device_id: String,
}

impl PinnedTagsState {
    pub fn is_empty_default(&self) -> bool {
        self.updated_at == 0 && self.tags.is_empty() && self.device_id.is_empty()
    }

    pub fn a_wins(a: &Self, b: &Self) -> bool {
        (a.updated_at, a.device_id.as_str()) > (b.updated_at, b.device_id.as_str())
    }

    pub fn pick_winner(a: &Self, b: &Self) -> Self {
        if Self::a_wins(a, b) {
            a.clone()
        } else if Self::a_wins(b, a) {
            b.clone()
        } else if a.updated_at > 0 {
            a.clone()
        } else {
            b.clone()
        }
    }
}

/// v5.0.x：分类目录增删改 LWW 状态条目（支持跨设备局域网同步与删除墓碑传播）。
///
/// 采用 `(updated_at, device_id, deleted)` 确定性全序裁决：
/// - 删除分类写入 `deleted = true` 墓碑，防止对端仍存在的旧目录在同步时复活；
/// - 存量未记录过的磁盘目录在 `sync_state_inputs` 中以静态基线 `updated_at = 1` 参与比较，
///   确保任意真实删除（真实毫秒时间戳 `>> 1`）都能击败升级前旧端的存量空目录；
/// - 不纳入 `state_fingerprint()`，与 v4.0.x / v5.0.0 旧端完全向后兼容。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct CategorySyncEntry {
    #[serde(default)]
    pub deleted: bool,
    #[serde(default, skip_serializing_if = "is_zero_i64")]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub device_id: String,
}

impl CategorySyncEntry {
    pub fn a_wins(a: &Self, b: &Self) -> bool {
        (a.updated_at, a.device_id.as_str(), a.deleted)
            > (b.updated_at, b.device_id.as_str(), b.deleted)
    }

    pub fn pick_winner(a: &Self, b: &Self) -> Self {
        if Self::a_wins(a, b) {
            a.clone()
        } else if Self::a_wins(b, a) {
            b.clone()
        } else {
            a.clone()
        }
    }
}

/// 确定性合并两端分类状态表（对称幂等：`merge(A, B) == merge(B, A)`）。
pub fn merge_category_maps(
    a: &BTreeMap<String, CategorySyncEntry>,
    b: &BTreeMap<String, CategorySyncEntry>,
) -> BTreeMap<String, CategorySyncEntry> {
    let mut merged = BTreeMap::new();
    for (k, v) in a {
        merged.insert(k.clone(), v.clone());
    }
    for (k, v) in b {
        merged
            .entry(k.clone())
            .and_modify(|cur| *cur = CategorySyncEntry::pick_winner(cur, v))
            .or_insert_with(|| v.clone());
    }
    merged
}

/// 本机持久化的完整同步状态表（对应 sync-state.json）。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SyncState {
    pub version: u32,
    /// 本机设备 ID：首次启动生成并持久化
    pub device_id: String,
    /// doc_id -> 状态
    #[serde(default)]
    pub docs: BTreeMap<String, DocState>,
    /// 每台设备的 Water-mark 逻辑时钟：用于无中心协调地安全清理墓碑
    #[serde(default)]
    pub watermarks: BTreeMap<String, u64>,
    /// v1.2.9 熔断计数：同一 doc_id 连续发生并发分叉的轮数。
    /// 收敛后清零；超过阈值时强制退化为确定性 LWW + 冲突副本，
    /// 杜绝「两端各算各的、永远不收敛」的振荡。默认空兼容旧状态表。
    #[serde(default)]
    pub merge_streak: BTreeMap<String, u32>,
    /// v4.0.1：公开主页置顶印签有序列表及 LWW 时钟（不纳入写保护指纹，兼容旧端）。
    #[serde(default, skip_serializing_if = "PinnedTagsState::is_empty_default")]
    pub pinned_tags: PinnedTagsState,
    /// v4.0.1：私密暗匣置顶印签有序列表及 LWW 时钟（与公开作用域物理隔离，不纳入写保护指纹）。
    #[serde(default, skip_serializing_if = "PinnedTagsState::is_empty_default")]
    pub vault_pinned_tags: PinnedTagsState,
    /// v5.0.x：分类目录增删改 LWW 状态表（不纳入写保护指纹，兼容旧端）。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub categories: BTreeMap<String, CategorySyncEntry>,
}

impl SyncState {
    pub fn new(device_id: String) -> Self {
        Self {
            version: SYNC_STATE_VERSION,
            device_id,
            docs: BTreeMap::new(),
            watermarks: BTreeMap::new(),
            merge_streak: BTreeMap::new(),
            pinned_tags: PinnedTagsState::default(),
            vault_pinned_tags: PinnedTagsState::default(),
            categories: BTreeMap::new(),
        }
    }
}

/// 单个冲突块的三方内容快照。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ConflictBlock {
    /// 块在合并结果中的序号（0 基）
    pub index: usize,
    /// 基准版本（上次一致），块为新增时为 None
    pub base: Option<String>,
    pub local: Option<String>,
    pub remote: Option<String>,
}

/// 块级三方合并结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MergeOutcome {
    /// 自动合并成功，content 为最终正文
    Clean { content: String },
    /// 存在无法自动合并的块，content 内含双方改动（不覆盖任何一方）
    Conflict {
        content: String,
        conflicts: Vec<ConflictBlock>,
    },
}

impl MergeOutcome {
    pub fn content(&self) -> &str {
        match self {
            MergeOutcome::Clean { content } | MergeOutcome::Conflict { content, .. } => content,
        }
    }

    pub fn is_conflict(&self) -> bool {
        matches!(self, MergeOutcome::Conflict { .. })
    }
}

/// 状态表 diff 的结果：描述两端各自需要补齐的文档。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct StateDiff {
    /// 本地领先（或对端缺失），需要推送给对端的 doc_id
    pub to_push: Vec<String>,
    /// 对端领先（或本地缺失），需要从对端拉取的 doc_id
    pub to_pull: Vec<String>,
    /// 双方内容哈希一致，无需传输
    pub in_sync: Vec<String>,
    /// 双方 rev/content 分叉且无法通过版本判定，需要三方合并
    pub needs_merge: Vec<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn state(doc_id: &str, rev: u64, hash: &str, deleted: bool) -> DocState {
        DocState {
            doc_id: doc_id.into(),
            rev,
            device_id: "dev-a".into(),
            content_hash: hash.into(),
            updated_at: 1000,
            base_hash: "base".into(),
            deleted,
            deleted_at: if deleted { Some(1000) } else { None },
            deleted_clock: if deleted { Some(1) } else { None },
            meta_updated_at: 0,
            meta_category_hash: 0,
        }
    }

    #[test]
    fn tombstone_flag_reflects_deleted() {
        assert!(!state("d", 1, "h", false).is_tombstone());
        assert!(state("d", 2, "h", true).is_tombstone());
    }

    #[test]
    fn sync_state_defaults_are_empty() {
        let s = SyncState::new("dev-x".into());
        assert_eq!(s.version, SYNC_STATE_VERSION);
        assert!(s.docs.is_empty());
        assert!(s.watermarks.is_empty());
    }

    #[test]
    fn missing_deleted_fields_deserialize_with_defaults() {
        let json = r#"{"docId":"d","rev":1,"deviceId":"a","contentHash":"h","updatedAt":1,"baseHash":"b"}"#;
        let parsed: DocState = serde_json::from_str(json).unwrap();
        assert!(!parsed.deleted);
        assert_eq!(parsed.deleted_at, None);
    }

    #[test]
    fn category_sync_entry_lww_and_merge_are_symmetric() {
        let mut a = BTreeMap::new();
        let mut b = BTreeMap::new();
        a.insert(
            "老分类".to_string(),
            CategorySyncEntry {
                deleted: true,
                updated_at: 200,
                device_id: "dev-a".into(),
            },
        );
        b.insert(
            "老分类".to_string(),
            CategorySyncEntry {
                deleted: false,
                updated_at: 1,
                device_id: String::new(),
            },
        );
        b.insert(
            "新分类".to_string(),
            CategorySyncEntry {
                deleted: false,
                updated_at: 150,
                device_id: "dev-b".into(),
            },
        );

        let ab = merge_category_maps(&a, &b);
        let ba = merge_category_maps(&b, &a);
        assert_eq!(ab, ba);
        assert!(ab["老分类"].deleted);
        assert_eq!(ab["老分类"].updated_at, 200);
        assert!(!ab["新分类"].deleted);

        let json = serde_json::to_string(&CategorySyncEntry::default()).unwrap();
        let decoded: CategorySyncEntry = serde_json::from_str(&json).unwrap();
        assert_eq!(decoded, CategorySyncEntry::default());
        let old_state_json = r#"{"version":1,"deviceId":"dev-x","docs":{}}"#;
        let parsed_state: SyncState = serde_json::from_str(old_state_json).unwrap();
        assert!(parsed_state.categories.is_empty());
    }
}
