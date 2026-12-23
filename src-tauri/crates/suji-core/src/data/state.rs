//! 同步状态表持久化与变更操作（需求 2.2 / 2.3）。
//!
//! 全部是本地文件 IO + 纯计算：不引入 socket、IP、连接状态等任何网络概念。

use std::{
    collections::BTreeSet,
    fs,
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock},
};

use uuid::Uuid;

use crate::data::error::DataError;
use crate::data::model::{DocState, StateDiff, SyncState, SYNC_STATE_VERSION};

fn state_io_lock() -> &'static Mutex<()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(()))
}

/// 状态表存储（对应 sync-state.json）。
#[derive(Clone)]
pub struct SyncStateStore {
    path: PathBuf,
}

impl SyncStateStore {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// 读取状态表；文件不存在时生成设备 UUID 并初始化落盘。
    /// 若文件里 deviceId 为空，自愈补一个（脏状态不往外传播）。
    pub fn load_or_init(&self) -> Result<SyncState, DataError> {
        let _guard = state_io_lock().lock().unwrap_or_else(|e| e.into_inner());
        self.load_or_init_unlocked()
    }

    fn load_or_init_unlocked(&self) -> Result<SyncState, DataError> {
        if !self.path.exists() {
            let state = SyncState::new(Uuid::new_v4().to_string());
            self.save_unlocked(&state)?;
            return Ok(state);
        }
        let bytes = fs::read(&self.path)?;
        let mut state: SyncState = serde_json::from_slice(&bytes)?;
        if state.device_id.trim().is_empty() {
            state.device_id = Uuid::new_v4().to_string();
            self.save_unlocked(&state)?;
        }
        state.version = SYNC_STATE_VERSION;
        Ok(state)
    }

    /// 原子写入（独立唯一临时文件 + rename），避免并发写互相踩踏损坏状态表。
    pub fn save(&self, state: &SyncState) -> Result<(), DataError> {
        let _guard = state_io_lock().lock().unwrap_or_else(|e| e.into_inner());
        self.save_unlocked(state)
    }

    /// 在进程互斥锁下执行「读-改-写」，供显式墓碑登记等并发路径安全使用。
    pub fn update_atomic<F>(&self, mutate: F) -> Result<SyncState, DataError>
    where
        F: FnOnce(&mut SyncState),
    {
        let _guard = state_io_lock().lock().unwrap_or_else(|e| e.into_inner());
        let mut state = self.load_or_init_unlocked()?;
        mutate(&mut state);
        self.save_unlocked(&state)?;
        Ok(state)
    }

    /// 保存同步状态并保留磁盘上并发写入的更新墓碑（防止同步 commit_merge 覆盖用户刚刚彻底删除的笔记墓碑）。
    pub fn save_preserving_newer_tombstones(&self, state: &SyncState) -> Result<(), DataError> {
        let _guard = state_io_lock().lock().unwrap_or_else(|e| e.into_inner());
        let mut merged = state.clone();
        if self.path.exists() {
            if let Ok(bytes) = fs::read(&self.path) {
                if let Ok(on_disk) = serde_json::from_slice::<SyncState>(&bytes) {
                    for (doc_id, disk_doc) in on_disk.docs {
                        if !disk_doc.deleted {
                            continue;
                        }
                        let should_preserve = match merged.docs.get(&doc_id) {
                            None => true,
                            Some(cur) if !cur.deleted => {
                                disk_doc.deleted_at.unwrap_or(disk_doc.updated_at) >= cur.updated_at
                            }
                            Some(cur) => {
                                disk_doc.deleted_at.unwrap_or(0) > cur.deleted_at.unwrap_or(0)
                            }
                        };
                        if should_preserve {
                            merged.docs.insert(doc_id, disk_doc);
                        }
                    }
                    merged.pinned_tags = crate::data::model::PinnedTagsState::pick_winner(
                        &merged.pinned_tags,
                        &on_disk.pinned_tags,
                    );
                    merged.vault_pinned_tags = crate::data::model::PinnedTagsState::pick_winner(
                        &merged.vault_pinned_tags,
                        &on_disk.vault_pinned_tags,
                    );
                    merged.categories = crate::data::model::merge_category_maps(
                        &merged.categories,
                        &on_disk.categories,
                    );
                }
            }
        }
        self.save_unlocked(&merged)
    }

    fn save_unlocked(&self, state: &SyncState) -> Result<(), DataError> {
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent)?;
        }
        let file_name = self
            .path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("state.json");
        let temp_path = self.path.with_file_name(format!(
            ".{file_name}.{}.{}.tmp",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        let bytes = serde_json::to_vec_pretty(state)?;
        if let Err(err) =
            fs::write(&temp_path, bytes).and_then(|_| fs::rename(&temp_path, &self.path))
        {
            let _ = fs::remove_file(&temp_path);
            return Err(err.into());
        }
        Ok(())
    }

    /// 取本机设备 ID（首次调用会初始化并持久化）。
    pub fn device_id(&self) -> Result<String, DataError> {
        Ok(self.load_or_init()?.device_id)
    }
}

/// 应用一次本地内容变更：rev +1，刷新哈希/时间戳/设备，base_hash 保留至同步收敛。
pub fn apply_local_change(state: &mut SyncState, doc_id: &str, new_hash: &str, now_ms: i64) {
    let device = state.device_id.clone();
    let entry = state
        .docs
        .entry(doc_id.to_string())
        .or_insert_with(|| DocState {
            doc_id: doc_id.to_string(),
            rev: 0,
            device_id: device.clone(),
            content_hash: String::new(),
            updated_at: now_ms,
            base_hash: String::new(),
            deleted: false,
            deleted_at: None,
            deleted_clock: None,
            meta_updated_at: 0,
            meta_category_hash: 0,
        });
    entry.rev += 1;
    entry.device_id = device;
    entry.content_hash = new_hash.to_string();
    entry.updated_at = now_ms;
    // 首次记录没有基准，用当前内容作为初始 base
    if entry.base_hash.is_empty() {
        entry.base_hash = new_hash.to_string();
    }
}

/// 标记删除为墓碑（不物理移除记录）。
pub fn mark_deleted(
    state: &mut SyncState,
    doc_id: &str,
    now_ms: i64,
    local_clock: u64,
    old_hash: &str,
) {
    apply_local_change(state, doc_id, old_hash, now_ms);
    if let Some(entry) = state.docs.get_mut(doc_id) {
        entry.deleted = true;
        entry.deleted_at = Some(now_ms);
        entry.deleted_clock = Some(local_clock);
    }
}

/// 同步收敛后更新共同基准哈希。
pub fn mark_converged(state: &mut SyncState, doc_id: &str, hash: &str) {
    if let Some(entry) = state.docs.get_mut(doc_id) {
        entry.base_hash = hash.to_string();
    }
}

/// v1.2.9：构造「两端共同版本」的状态条目。
///
/// 与 `apply_local_change` 的区别至关重要：后者会无条件 `rev += 1` 并写入
/// **本机** device_id / now_ms，两端各自调用必然得到不同的状态，下一轮
/// `diff_states` 又判分叉 —— 这正是 v1.2.8 每轮 `merge=1` 永不收敛的根因。
/// 这里由双方协商出的绝对量（max(rev)+1 / 共同 hash / 约定 device_id）
/// 直接赋值，保证两端写入逐字节相同的条目。
pub fn converged_doc_state(
    doc_id: &str,
    rev: u64,
    content_hash: &str,
    device_id: &str,
    updated_at: i64,
    meta_updated_at: i64,
    meta_category_hash: u64,
) -> DocState {
    DocState {
        doc_id: doc_id.to_string(),
        rev,
        device_id: device_id.to_string(),
        content_hash: content_hash.to_string(),
        updated_at,
        // 两端此刻内容一致，这个版本就是下一轮三方合并的共同祖先。
        base_hash: content_hash.to_string(),
        deleted: false,
        deleted_at: None,
        deleted_clock: None,
        meta_updated_at,
        meta_category_hash,
    }
}

/// 把某个文档直接设为两端共同版本，并清除熔断计数。
pub fn set_converged_doc(state: &mut SyncState, doc_id: &str, doc: DocState) {
    state.docs.insert(doc_id.to_string(), doc);
    state.merge_streak.remove(doc_id);
}

/// v1.2.9：熔断计数只描述「连续分叉轮」。
///
/// `commit_merge` 每轮只处理本轮发生交换的文档（`active_docs`），已收敛文档
/// 根本不会进入循环。若不清掉它们的旧计数，计数会跨互不相关的历次冲突
/// 一直累积，第三次分叉就被误判为连续分叉而降级成 LWW 裁决。
pub fn prune_merge_streak(state: &mut SyncState, active_docs: &BTreeSet<String>) {
    state.merge_streak.retain(|id, _| active_docs.contains(id));
}

/// 同步前自愈（需求 2.5 阶段 1）：根据磁盘实际存在的 doc_id 集合纠正状态表。
/// 返回人类可读的修复记录，便于写入诊断日志。
///
/// - 状态表有、磁盘无、且非墓碑 → 转为墓碑（避免幽灵记录传播）；
/// - 墓碑存在、磁盘文件又出现 → 撤销墓碑（解除矛盾）；
/// - 磁盘有、状态表无 → 补建初始状态；
/// - base_hash 为空 → 用 content_hash 回填。
pub fn self_heal(
    state: &mut SyncState,
    disk_doc_ids: &BTreeSet<String>,
    now_ms: i64,
) -> Vec<String> {
    let mut fixes = Vec::new();

    for (id, doc) in state.docs.iter_mut() {
        if !disk_doc_ids.contains(id) && !doc.deleted {
            doc.deleted = true;
            doc.deleted_at = Some(now_ms);
            doc.deleted_clock = Some(doc.rev);
            doc.rev += 1;
            fixes.push(format!("{id}: 磁盘文件缺失，已转为墓碑"));
        }
        if doc.deleted && disk_doc_ids.contains(id) {
            doc.deleted = false;
            doc.deleted_at = None;
            doc.deleted_clock = None;
            doc.rev += 1;
            fixes.push(format!("{id}: 墓碑与现存文件矛盾，已撤销墓碑"));
        }
        if !doc.deleted && doc.base_hash.is_empty() && !doc.content_hash.is_empty() {
            doc.base_hash = doc.content_hash.clone();
            fixes.push(format!("{id}: base_hash 缺失，已用 content_hash 回填"));
        }
    }

    for id in disk_doc_ids {
        if !state.docs.contains_key(id) {
            state.docs.insert(
                id.clone(),
                DocState {
                    doc_id: id.clone(),
                    rev: 1,
                    device_id: state.device_id.clone(),
                    content_hash: String::new(),
                    updated_at: now_ms,
                    base_hash: String::new(),
                    deleted: false,
                    deleted_at: None,
                    deleted_clock: None,
                    meta_updated_at: 0,
                    meta_category_hash: 0,
                },
            );
            fixes.push(format!("{id}: 磁盘有文件但状态表缺失，已补建状态"));
        }
    }

    fixes
}

/// 比较两端状态表，得出需要传输的文档集合。
/// 规则：本地领先 → push；对端领先 → pull；rev 相同但哈希不同 → 需三方合并。
pub fn diff_states(local: &SyncState, remote: &SyncState) -> StateDiff {
    let mut diff = StateDiff::default();
    let all_ids: BTreeSet<&str> = local
        .docs
        .keys()
        .chain(remote.docs.keys())
        .map(String::as_str)
        .collect();

    for id in all_ids {
        match (local.docs.get(id), remote.docs.get(id)) {
            (Some(_), None) => diff.to_push.push(id.to_string()),
            (None, Some(_)) => diff.to_pull.push(id.to_string()),
            (Some(l), Some(r)) => {
                // v1.5.5 墓碑优先且两端均已删除时直接判一致：
                // 避免「一端彻底删除（墓碑）、另一端仍有更高 rev 活副本」时被 rev 大小误判为拉取复活，
                // 也避免两端都是墓碑时反复互推。
                if l.deleted && r.deleted {
                    diff.in_sync.push(id.to_string());
                } else if l.deleted && !r.deleted {
                    diff.to_push.push(id.to_string());
                } else if !l.deleted && r.deleted {
                    diff.to_pull.push(id.to_string());
                } else if l.rev == r.rev
                    && l.content_hash == r.content_hash
                    && l.meta_updated_at == r.meta_updated_at
                    && l.meta_category_hash == r.meta_category_hash
                {
                    diff.in_sync.push(id.to_string());
                } else if l.rev > r.rev {
                    diff.to_push.push(id.to_string());
                } else if r.rev > l.rev {
                    diff.to_pull.push(id.to_string());
                } else {
                    // rev 相同但内容哈希不同：并发分叉，必须走三方合并
                    diff.needs_merge.push(id.to_string());
                }
            }
            (None, None) => unreachable!(),
        }
    }
    diff
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::data::hash::content_hash;

    fn temp_state_path(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "floral-sync-state-{name}-{}-{}.json",
            std::process::id(),
            Uuid::new_v4().simple()
        ))
    }

    #[test]
    fn load_or_init_persists_stable_device_id() {
        let path = temp_state_path("device");
        let store = SyncStateStore::new(path.clone());
        let first = store.load_or_init().unwrap();
        assert_eq!(first.device_id.len(), 36); // UUID v4
        assert!(path.exists());

        let second = store.load_or_init().unwrap();
        assert_eq!(first.device_id, second.device_id);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn save_and_load_round_trip_preserves_docs_and_watermarks() {
        let path = temp_state_path("roundtrip");
        let store = SyncStateStore::new(path.clone());
        let mut state = SyncState::new("dev-a".into());
        apply_local_change(&mut state, "note-1", &content_hash("hello"), 1000);
        state.watermarks.insert("dev-a".into(), 5);
        state.watermarks.insert("dev-b".into(), 3);
        store.save(&state).unwrap();

        let loaded = store.load_or_init().unwrap();
        assert_eq!(loaded, state);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn local_change_increments_rev_and_keeps_base_until_converged() {
        let mut state = SyncState::new("dev-a".into());
        let h1 = content_hash("v1");
        apply_local_change(&mut state, "n1", &h1, 100);
        assert_eq!(state.docs["n1"].rev, 1);
        assert_eq!(state.docs["n1"].base_hash, h1);

        let h2 = content_hash("v2");
        apply_local_change(&mut state, "n1", &h2, 200);
        assert_eq!(state.docs["n1"].rev, 2);
        assert_eq!(state.docs["n1"].content_hash, h2);
        assert_eq!(state.docs["n1"].base_hash, h1, "未收敛前 base 不应变化");

        mark_converged(&mut state, "n1", &h2);
        assert_eq!(state.docs["n1"].base_hash, h2);
    }

    #[test]
    fn mark_deleted_creates_tombstone_with_clock() {
        let mut state = SyncState::new("dev-a".into());
        apply_local_change(&mut state, "n1", &content_hash("x"), 100);
        mark_deleted(&mut state, "n1", 200, 7, &content_hash("x"));

        let doc = &state.docs["n1"];
        assert!(doc.is_tombstone());
        assert_eq!(doc.deleted_at, Some(200));
        assert_eq!(doc.deleted_clock, Some(7));
    }

    // ---------- 验收点：同步前自愈（脏状态不传播） ----------
    #[test]
    fn self_heal_repairs_missing_file_tombstone_conflict_and_empty_base() {
        let mut state = SyncState::new("dev-a".into());
        apply_local_change(&mut state, "on-disk", &content_hash("a"), 100);
        apply_local_change(&mut state, "deleted-but-on-disk", &content_hash("b"), 100);
        mark_deleted(
            &mut state,
            "deleted-but-on-disk",
            200,
            3,
            &content_hash("b"),
        );
        apply_local_change(&mut state, "ghost", &content_hash("c"), 100);
        state.docs.get_mut("ghost").unwrap().base_hash.clear();
        state.docs.get_mut("on-disk").unwrap().base_hash.clear();

        let disk: BTreeSet<String> = ["on-disk", "deleted-but-on-disk", "new-on-disk"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        let fixes = self_heal(&mut state, &disk, 300);

        // ghost：磁盘无文件且非墓碑 → 转墓碑
        assert!(state.docs["ghost"].is_tombstone());
        // 墓碑矛盾：磁盘又有文件 → 撤销墓碑
        assert!(!state.docs["deleted-but-on-disk"].is_tombstone());
        // 磁盘有状态表无 → 补建
        assert!(state.docs.contains_key("new-on-disk"));
        // base_hash 为空 → 回填
        assert!(!state.docs["on-disk"].base_hash.is_empty());
        assert!(fixes.len() >= 4);
    }

    // ---------- 状态表 diff ----------
    #[test]
    fn diff_states_classifies_push_pull_insync_and_fork() {
        let mut local = SyncState::new("dev-a".into());
        let mut remote = SyncState::new("dev-b".into());

        // push-me：本地 rev=2 领先对端 rev=1
        apply_local_change(&mut local, "push-me", "h1", 90);
        apply_local_change(&mut local, "push-me", "h2", 100);
        apply_local_change(&mut remote, "push-me", "h1", 90);

        // pull-me：对端 rev=2 领先本地 rev=1
        apply_local_change(&mut remote, "pull-me", "h1", 90);
        apply_local_change(&mut remote, "pull-me", "h2", 100);
        apply_local_change(&mut local, "pull-me", "h1", 90);

        apply_local_change(&mut local, "same", "h", 100);
        apply_local_change(&mut remote, "same", "h", 100);

        apply_local_change(&mut local, "fork", "h", 100);
        apply_local_change(&mut remote, "fork", "h", 100);
        local.docs.get_mut("fork").unwrap().content_hash = "local-h".into();
        remote.docs.get_mut("fork").unwrap().content_hash = "remote-h".into();

        // 仅本地有
        apply_local_change(&mut local, "local-only", "h", 100);
        // 仅对端有
        apply_local_change(&mut remote, "remote-only", "h", 100);

        let diff = diff_states(&local, &remote);
        assert!(diff.to_push.contains(&"push-me".to_string()));
        assert!(diff.to_push.contains(&"local-only".to_string()));
        assert!(diff.to_pull.contains(&"pull-me".to_string()));
        assert!(diff.to_pull.contains(&"remote-only".to_string()));
        assert!(diff.in_sync.contains(&"same".to_string()));
        assert!(diff.needs_merge.contains(&"fork".to_string()));
    }

    #[test]
    fn diff_states_detects_divergent_content_even_with_higher_local_rev() {
        // 两端 rev 相同 → needs_merge；rev 不同 → 高者领先（写入保护依赖此判定）
        let mut local = SyncState::new("dev-a".into());
        let mut remote = SyncState::new("dev-b".into());
        apply_local_change(&mut local, "n", "h1", 100);
        apply_local_change(&mut remote, "n", "h2", 100);

        let diff = diff_states(&local, &remote);
        assert!(diff.needs_merge.contains(&"n".to_string()));
    }

    // ---------- v1.2.9 确定性收敛 ----------
    #[test]
    fn converged_doc_state_is_byte_identical_on_both_devices() {
        let a = converged_doc_state("n1", 7, "h", "dev-a", 123, 456, 0);
        let b = converged_doc_state("n1", 7, "h", "dev-a", 123, 456, 0);
        assert_eq!(a, b);
        assert_eq!(a.base_hash, "h", "两端一致的版本就是新的共同祖先");
        assert_eq!(a.meta_updated_at, 456);
        assert!(!a.deleted);
    }

    #[test]
    fn diff_states_detects_metadata_only_divergence() {
        let mut local = SyncState::new("dev-a".into());
        let mut remote = SyncState::new("dev-b".into());
        apply_local_change(&mut local, "n1", "same-hash", 100);
        apply_local_change(&mut remote, "n1", "same-hash", 100);
        local.docs.get_mut("n1").unwrap().meta_updated_at = 100;
        remote.docs.get_mut("n1").unwrap().meta_updated_at = 200;

        let diff = diff_states(&local, &remote);
        assert!(
            diff.needs_merge.contains(&"n1".to_string()),
            "正文相同但只在一端改了标题，也必须触发同步"
        );
        assert!(!diff.in_sync.contains(&"n1".to_string()));
    }

    #[test]
    fn diff_states_detects_category_only_divergence() {
        let mut local = SyncState::new("dev-a".into());
        let mut remote = SyncState::new("dev-b".into());
        apply_local_change(&mut local, "n1", "same-hash", 100);
        apply_local_change(&mut remote, "n1", "same-hash", 100);
        local.docs.get_mut("n1").unwrap().meta_category_hash =
            crate::data::model::category_fingerprint("交易笔记/Brahim/基础课程");
        remote.docs.get_mut("n1").unwrap().meta_category_hash =
            crate::data::model::category_fingerprint("");

        let diff = diff_states(&local, &remote);
        assert!(
            diff.needs_merge.contains(&"n1".to_string()),
            "只改分类也必须触发同步"
        );
        assert!(!diff.in_sync.contains(&"n1".to_string()));
        assert_eq!(
            crate::data::model::category_fingerprint("A/B/C"),
            crate::data::model::category_fingerprint("A/B/C"),
            "分类指纹必须两端确定性一致"
        );
    }

    #[test]
    fn set_converged_doc_replaces_state_and_clears_streak() {
        let mut state = SyncState::new("dev-a".into());
        apply_local_change(&mut state, "n1", "old", 100);
        state.merge_streak.insert("n1".into(), 3);
        let doc = converged_doc_state("n1", 9, "new", "dev-a", 200, 300, 0);
        set_converged_doc(&mut state, "n1", doc.clone());
        assert_eq!(state.docs["n1"], doc);
        assert!(state.merge_streak.is_empty(), "收敛后熔断计数必须清零");
    }

    #[test]
    fn prune_merge_streak_only_keeps_docs_still_forked_this_round() {
        let mut state = SyncState::new("dev-a".into());
        state.merge_streak.insert("still-forked".into(), 1);
        state.merge_streak.insert("quiet-now".into(), 2);
        let active: BTreeSet<String> = ["still-forked".to_string()].into_iter().collect();

        prune_merge_streak(&mut state, &active);
        assert_eq!(state.merge_streak.get("still-forked"), Some(&1));
        assert!(
            !state.merge_streak.contains_key("quiet-now"),
            "已收敛文档的旧计数必须衰减，不能跨无关冲突累积"
        );

        // 连续两轮都没有交换时计数归零，下一次真分叉从 0 重新计。
        prune_merge_streak(&mut state, &BTreeSet::new());
        assert!(state.merge_streak.is_empty());
    }

    #[test]
    fn diff_states_tombstone_always_beats_higher_rev_and_two_tombstones_are_in_sync() {
        let mut local = SyncState::new("dev-a".into());
        let mut remote = SyncState::new("dev-b".into());

        // 本地已彻底删除（rev=2 墓碑），对端仍是 rev=10 的旧活副本：必须推送墓碑而不是拉取复活
        mark_deleted(&mut local, "purged-a", 2000, 500, "");
        for i in 0..10 {
            apply_local_change(&mut remote, "purged-a", &format!("h{i}"), 1000 + i);
        }

        // 两端都已是墓碑，即使 rev 不同也应判为 in_sync，不再重复传输
        mark_deleted(&mut local, "both-gone", 2000, 500, "");
        mark_deleted(&mut remote, "both-gone", 2000, 500, "");
        remote.docs.get_mut("both-gone").unwrap().rev = 9;

        let diff = diff_states(&local, &remote);
        assert!(diff.to_push.contains(&"purged-a".to_string()));
        assert!(!diff.to_pull.contains(&"purged-a".to_string()));
        assert!(diff.in_sync.contains(&"both-gone".to_string()));
    }
}
