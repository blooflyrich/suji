//! M5 端到端双引擎联调（需求 6 验收标准）。
//!
//! 用一对内存全双工字节通道把两个【真实的】SyncEngine 连接起来：
//! 一台作为主动端跑 run_round()，另一台作为被动端跑 serve_incoming()。
//! 两端各有独立的内存数据源（模拟各自磁盘），完全走真实协议状态机、
//! 真实三方合并、真实写保护与墓碑逻辑——只是把 TCP 换成了内存管道。
//!
//! 覆盖验收标准：
//! - 双向自动同步收敛（两端各自新增 → 最终一致）
//! - 重复同步幂等（再跑一轮不产生额外写入/冲突）
//! - 删除不复活（一端删 → 另一端删，且不再回来）
//! - 同笔记不同段落自动合并 / 同段落冲突保留双方
//! - 同步总开关关闭 → Disabled，完全不联网

use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicI64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock};

use async_trait::async_trait;
use tokio::sync::mpsc;

use suji_lib::data::hash::{content_hash, sha256_hex};
use suji_lib::data::model::{AttachmentMeta, DocState, NoteSyncMeta, SyncState};
use suji_lib::data::sidecars::{
    OcrLineBox, OcrSidecarV1, OCR_SIDECARS_SUBDIR, OCR_SIDECAR_SCHEMA_VERSION,
};
use suji_lib::data::state::{apply_local_change, mark_deleted};
use suji_lib::services::notes::{NoteStore, SaveNoteRequest};
use suji_lib::sync::diag::DiagLog;
use suji_lib::sync::engine::SyncEngine;
use suji_lib::sync::envelope::{self, Envelope};
use suji_lib::sync::error::SyncError;
use suji_lib::sync::fs_store::FsSyncStore;
use suji_lib::sync::guard::state_fingerprint;
use suji_lib::sync::model::{SyncResult, SyncSettings};
use suji_lib::sync::store::SyncDataStore;
use suji_lib::transport::channel::Channel;
use suji_lib::transport::discovery::{Connector, Discovery};
use suji_lib::transport::error::TransportError;
use suji_lib::transport::pairing::{derive_pair_psk, derive_psk, PairingStore};
use suji_lib::transport::peer::Peer;

// ==================== 内存全双工通道 ====================

/// 一条内存全双工字节通道，实现传输层的 Channel trait（只搬字节，不解析语义）。
struct MemChannel {
    tx: mpsc::UnboundedSender<Vec<u8>>,
    rx: mpsc::UnboundedReceiver<Vec<u8>>,
}

#[async_trait]
impl Channel for MemChannel {
    async fn send(&mut self, bytes: &[u8]) -> Result<(), TransportError> {
        self.tx
            .send(bytes.to_vec())
            .map_err(|_| TransportError::new("mempipe", "对端已关闭"))
    }
    async fn recv(&mut self) -> Result<Vec<u8>, TransportError> {
        self.rx
            .recv()
            .await
            .ok_or_else(|| TransportError::new("mempipe", "通道已关闭"))
    }
}

fn mem_channel_pair() -> (MemChannel, MemChannel) {
    let (tx_ab, rx_ab) = mpsc::unbounded_channel();
    let (tx_ba, rx_ba) = mpsc::unbounded_channel();
    (
        MemChannel {
            tx: tx_ab,
            rx: rx_ba,
        }, // A 端：发往 B，收自 B
        MemChannel {
            tx: tx_ba,
            rx: rx_ab,
        }, // B 端：发往 A，收自 A
    )
}

// ==================== 内存数据源 ====================

struct MemInner {
    state: SyncState,
    notes: BTreeMap<String, String>,
    bases: BTreeMap<String, String>,
    conflicts: Vec<(String, String)>, // (doc_id, content)
}

/// 每台设备独立的内存数据源，实现编排层依赖的 SyncDataStore。
struct MemStore {
    inner: Arc<StdMutex<MemInner>>,
    clock: AtomicI64,
}

impl MemStore {
    fn new(device_id: &str) -> Self {
        Self {
            inner: Arc::new(StdMutex::new(MemInner {
                state: SyncState::new(device_id.into()),
                notes: BTreeMap::new(),
                bases: BTreeMap::new(),
                conflicts: Vec::new(),
            })),
            clock: AtomicI64::new(1_000),
        }
    }

    /// 模拟一次本地笔记新增/修改（走真实 apply_local_change 语义）。
    fn local_write(&self, doc_id: &str, content: &str) {
        let mut g = self.inner.lock().unwrap();
        let h = content_hash(content);
        apply_local_change(&mut g.state, doc_id, &h, self.clock.load(Ordering::SeqCst));
        g.notes.insert(doc_id.into(), content.into());
        if !g.bases.contains_key(doc_id) {
            g.bases.insert(doc_id.into(), content.into());
        }
        self.clock.fetch_add(1, Ordering::SeqCst);
    }

    /// 模拟一次本地删除（物理文件移除 + 状态表置墓碑）。
    fn local_delete(&self, doc_id: &str) {
        let mut g = self.inner.lock().unwrap();
        let h = g
            .state
            .docs
            .get(doc_id)
            .map(|d| d.content_hash.clone())
            .unwrap_or_default();
        let clock = g
            .state
            .watermarks
            .get(&g.state.device_id.clone())
            .copied()
            .unwrap_or(0)
            + 1;
        mark_deleted(
            &mut g.state,
            doc_id,
            self.clock.load(Ordering::SeqCst),
            clock,
            &h,
        );
        g.notes.remove(doc_id);
        self.clock.fetch_add(1, Ordering::SeqCst);
    }

    fn note(&self, doc_id: &str) -> Option<String> {
        self.inner.lock().unwrap().notes.get(doc_id).cloned()
    }

    fn conflict_count(&self) -> usize {
        self.inner.lock().unwrap().conflicts.len()
    }

    fn conflicts(&self) -> Vec<(String, String)> {
        self.inner.lock().unwrap().conflicts.clone()
    }

    fn doc(&self, doc_id: &str) -> Option<DocState> {
        self.inner.lock().unwrap().state.docs.get(doc_id).cloned()
    }
}

#[async_trait]
impl SyncDataStore for MemStore {
    async fn load_state(&self) -> Result<SyncState, SyncError> {
        Ok(self.inner.lock().unwrap().state.clone())
    }
    async fn save_state(&self, state: &SyncState) -> Result<(), SyncError> {
        self.inner.lock().unwrap().state = state.clone();
        Ok(())
    }
    async fn disk_doc_ids(&self) -> Result<BTreeSet<String>, SyncError> {
        Ok(self.inner.lock().unwrap().notes.keys().cloned().collect())
    }
    async fn load_note(&self, doc_id: &str) -> Result<Option<String>, SyncError> {
        Ok(self.note(doc_id))
    }
    async fn save_note(&self, doc_id: &str, content: &str) -> Result<(), SyncError> {
        self.inner
            .lock()
            .unwrap()
            .notes
            .insert(doc_id.into(), content.into());
        Ok(())
    }
    async fn delete_note(&self, doc_id: &str) -> Result<(), SyncError> {
        self.inner.lock().unwrap().notes.remove(doc_id);
        Ok(())
    }
    async fn save_conflict_copy(
        &self,
        doc_id: &str,
        content: &str,
        _peer_id: &str,
    ) -> Result<(), SyncError> {
        self.inner
            .lock()
            .unwrap()
            .conflicts
            .push((doc_id.into(), content.into()));
        Ok(())
    }
    async fn load_base(&self, doc_id: &str) -> Result<Option<String>, SyncError> {
        Ok(self.inner.lock().unwrap().bases.get(doc_id).cloned())
    }
    async fn save_base(&self, doc_id: &str, content: &str) -> Result<(), SyncError> {
        self.inner
            .lock()
            .unwrap()
            .bases
            .insert(doc_id.into(), content.into());
        Ok(())
    }
    fn now_ms(&self) -> i64 {
        self.clock.fetch_add(1, Ordering::SeqCst)
    }
}

// ==================== 内存传输层 ====================

/// 主动端 connect() 时把被动端通道压入这里，测试取出交给被动引擎 serve_incoming。
struct LoopbackHub {
    incoming: StdMutex<Vec<MemChannel>>,
    connect_calls: std::sync::atomic::AtomicUsize,
}

impl LoopbackHub {
    fn new() -> Self {
        Self {
            incoming: StdMutex::new(Vec::new()),
            connect_calls: std::sync::atomic::AtomicUsize::new(0),
        }
    }
}

struct MemTransport {
    device_id: String,
    peer: Peer,
    hub: Arc<LoopbackHub>,
}

#[async_trait]
impl Discovery for MemTransport {
    async fn discover(&self) -> Result<Vec<Peer>, TransportError> {
        Ok(vec![self.peer.clone()])
    }
}

#[async_trait]
impl Connector for MemTransport {
    async fn connect(&self, _peer: &Peer) -> Result<Box<dyn Channel>, TransportError> {
        self.hub.connect_calls.fetch_add(1, Ordering::SeqCst);
        let (a, b) = mem_channel_pair();
        self.hub.incoming.lock().unwrap().push(b);
        Ok(Box::new(a))
    }
    fn local_device_id(&self) -> &str {
        &self.device_id
    }
}

type Engine = SyncEngine<MemStore, MemTransport>;

/// 带真实 PairingStore 的引擎：用于验证「无任何用户输入也能自动建立信任」。
fn make_engine_with_pairings(
    device_id: &str,
    peer_id: &str,
    store: Arc<MemStore>,
    hub: Arc<LoopbackHub>,
    pairings: PairingStore,
) -> Arc<Engine> {
    let peer = Peer::new(peer_id, "127.0.0.1", 17321);
    let transport = Arc::new(MemTransport {
        device_id: device_id.into(),
        peer,
        hub,
    });
    let settings = Arc::new(RwLock::new(SyncSettings::default()));
    Arc::new(SyncEngine::new(
        store,
        transport,
        Some(pairings),
        DiagLog::new(None),
        settings,
        device_id,
    ))
}

fn make_engine(
    device_id: &str,
    peer_id: &str,
    store: Arc<MemStore>,
    hub: Arc<LoopbackHub>,
) -> Arc<Engine> {
    let peer = Peer::new(peer_id, "127.0.0.1", 17321);
    let transport = Arc::new(MemTransport {
        device_id: device_id.into(),
        peer,
        hub,
    });
    let settings = Arc::new(RwLock::new(SyncSettings::default()));
    Arc::new(SyncEngine::new(
        store,
        transport,
        None,
        DiagLog::new(None),
        settings,
        device_id,
    ))
}

/// 跑一整轮：主动端 run_round（后台任务）+ 被动端 serve_incoming（当前任务）。
async fn run_round(a: Arc<Engine>, b: Arc<Engine>, hub: &LoopbackHub) -> (SyncResult, SyncResult) {
    let a2 = a.clone();
    let a_task = tokio::spawn(async move { a2.run_round().await });
    // 等主动端 connect 产生的被动端通道就绪；若主动端未发起连接就提前退出则直接返回，避免死循环。
    let passive = loop {
        if let Some(ch) = hub.incoming.lock().unwrap().pop() {
            break ch;
        }
        if a_task.is_finished() {
            let a_result = a_task.await.unwrap();
            panic!("主动端未发起连接便提前返回: {a_result:?}");
        }
        tokio::task::yield_now().await;
    };
    let mut passive = passive;
    let b_result = b.serve_incoming(&mut passive, "dev-a").await;
    let a_result = a_task.await.unwrap();
    (a_result, b_result)
}

// ==================== 端到端场景 ====================

#[tokio::test]
async fn e2e_bidirectional_convergence() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));

    // 两端各自新增不同笔记。
    a_store.local_write("note-a", "来自 A 的内容\n\n第二段落");
    b_store.local_write("note-b", "来自 B 的内容");

    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());

    let (ra, rb) = run_round(a, b, &hub).await;
    assert!(
        matches!(ra, SyncResult::Completed { .. }),
        "主动端应完成一轮: {ra:?}"
    );
    assert!(
        matches!(rb, SyncResult::Completed { .. }),
        "被动端应完成一轮: {rb:?}"
    );

    // 双向收敛：两端都拥有对方的笔记，内容一致。
    assert_eq!(
        a_store.note("note-a"),
        b_store.note("note-a"),
        "note-a 两端内容应一致"
    );
    assert_eq!(
        a_store.note("note-b"),
        b_store.note("note-b"),
        "note-b 两端内容应一致"
    );
    assert!(a_store.note("note-b").is_some(), "A 应收到 B 的笔记");
    assert!(b_store.note("note-a").is_some(), "B 应收到 A 的笔记");
}

#[tokio::test]
async fn e2e_repeat_sync_is_idempotent() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    a_store.local_write("n1", "段落一\n\n段落二");
    b_store.local_write("n2", "另一个笔记");

    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());
    let _ = run_round(a.clone(), b.clone(), &hub).await;

    let snapshot_a = (a_store.note("n1"), a_store.note("n2"));
    let conflict_before = a_store.conflict_count() + b_store.conflict_count();

    // 再跑一轮：无新改动 → 不应产生额外写入或冲突。
    let (ra, rb) = run_round(a, b, &hub).await;
    assert!(
        matches!(ra, SyncResult::Completed { .. }) || matches!(ra, SyncResult::UpToDate),
        "第二轮应正常完成: {ra:?}"
    );
    let _ = rb;
    assert_eq!(
        snapshot_a,
        (a_store.note("n1"), a_store.note("n2")),
        "内容不应变化"
    );
    assert_eq!(
        a_store.conflict_count() + b_store.conflict_count(),
        conflict_before,
        "幂等：不应产生新冲突副本"
    );
}

#[tokio::test]
async fn e2e_deletion_does_not_resurrect() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    // 先让两端都有同一篇笔记。
    a_store.local_write("shared", "共享内容");
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());
    let _ = run_round(a.clone(), b.clone(), &hub).await;
    assert!(b_store.note("shared").is_some(), "首轮后 B 应有该笔记");

    // A 删除该笔记（物理文件移除 + 墓碑）。
    a_store.local_delete("shared");
    assert!(a_store.note("shared").is_none(), "A 本地已删");

    // 第二轮同步删除信号。
    let _ = run_round(a.clone(), b.clone(), &hub).await;
    assert!(b_store.note("shared").is_none(), "B 应同步删除（墓碑传播）");
    // 删除记录要么以墓碑形式留存，要么已被 purge_safe_tombstones 安全清理（doc 不存在）。
    // 两者都代表删除已正确传播；验收关注的是文件不复活，而非墓碑是否仍驻留。
    let doc_state = b_store.doc("shared");
    assert!(
        doc_state.is_none() || doc_state.map(|d| d.deleted).unwrap_or(false),
        "B 的 shared 记录应为墓碑或已被安全清理，不应是存活笔记"
    );

    // 第三轮：删除不应复活（关键验收点）。
    let _ = run_round(a, b, &hub).await;
    assert!(b_store.note("shared").is_none(), "删除不能被复活");
    // A 本地同样保持删除。
    assert!(a_store.note("shared").is_none(), "A 本地删除应保持");
}

#[tokio::test]
async fn e2e_auto_merge_different_paragraphs() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    // 共同祖先。
    a_store.local_write("doc", "第一段\n\n第二段\n\n第三段");
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());
    let _ = run_round(a.clone(), b.clone(), &hub).await;

    // 两端各改不同段落（rev 相同、哈希分叉 → needs_merge → 三方合并）。
    a_store.local_write("doc", "第一段（A改）\n\n第二段\n\n第三段");
    b_store.local_write("doc", "第一段\n\n第二段\n\n第三段（B改）");

    let _ = run_round(a.clone(), b.clone(), &hub).await;
    let merged_a = a_store.note("doc").unwrap();
    let merged_b = b_store.note("doc").unwrap();
    assert_eq!(merged_a, merged_b, "合并结果两端应一致");
    assert!(merged_a.contains("第一段（A改）"), "应保留 A 的改动");
    assert!(merged_a.contains("第三段（B改）"), "应保留 B 的改动");
    // 不同段落改动不应产生冲突副本。
    assert_eq!(a_store.conflict_count() + b_store.conflict_count(), 0);
}

#[tokio::test]
async fn e2e_offline_changes_backfill_after_reconnect() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    // 首轮：建立共同基准。
    a_store.local_write("base-note", "初始内容");
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());
    let _ = run_round(a.clone(), b.clone(), &hub).await;

    // —— 断网：不跑同步，两端各自离线操作 ——
    a_store.local_write("offline-from-a", "A 离线时新建");
    b_store.local_write("offline-from-b", "B 离线时新建");
    a_store.local_write("base-note", "A 离线修改了基准笔记");

    // 断言离线期间互不感知（各自本地独立可用）。
    assert!(b_store.note("offline-from-a").is_none());
    assert!(a_store.note("offline-from-b").is_none());

    // —— 重连：跑一轮，离线改动应全部补齐 ——
    let (ra, rb) = run_round(a.clone(), b.clone(), &hub).await;
    assert!(
        matches!(ra, SyncResult::Completed { .. }),
        "重连轮主动端应完成: {ra:?}"
    );
    let _ = rb;

    assert_eq!(
        a_store.note("offline-from-a"),
        b_store.note("offline-from-a")
    );
    assert_eq!(
        a_store.note("offline-from-b"),
        b_store.note("offline-from-b")
    );
    assert_eq!(
        a_store.note("offline-from-a").as_deref(),
        Some("A 离线时新建")
    );
    assert_eq!(
        b_store.note("offline-from-b").as_deref(),
        Some("B 离线时新建")
    );
    // 基准笔记的离线修改也应收敛到一致。
    assert_eq!(a_store.note("base-note"), b_store.note("base-note"));
}

#[tokio::test]
async fn e2e_conflict_keeps_both_sides() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    a_store.local_write("doc", "原始数据");
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());
    let _ = run_round(a.clone(), b.clone(), &hub).await;

    // 两端改同一段落为不同内容 → 冲突。
    a_store.local_write("doc", "A 的修改");
    b_store.local_write("doc", "B 的修改");
    let (ra, rb) = run_round(a.clone(), b.clone(), &hub).await;
    let _ = (ra, rb);

    assert!(a_store.conflict_count() > 0, "A 应生成冲突副本");
    assert!(b_store.conflict_count() > 0, "B 应生成冲突副本");
    let content = a_store.note("doc").unwrap();
    assert!(content.contains("A 的修改"), "正文保留 A 原改动");
    assert!(content.contains("B 的修改"), "正文保留 B 原改动");
    let all_conflicts = a_store.conflicts();
    assert!(all_conflicts
        .iter()
        .any(|(id, c)| id == "doc" && c.contains("A 的修改") && c.contains("B 的修改")));
}

#[tokio::test]
async fn e2e_master_switch_off_prevents_any_connection() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    a_store.local_write("n1", "内容");
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());

    // 关闭总开关后主动触发一轮：应直接 Disabled，不发起任何连接。
    a.set_enabled(false);
    let result = a.run_round().await;
    assert_eq!(result, SyncResult::Disabled, "总开关关闭应返回 Disabled");
    assert_eq!(
        hub.connect_calls.load(Ordering::SeqCst),
        0,
        "总开关关闭时不得发起任何连接"
    );
    assert!(b_store.note("n1").is_none(), "对端不应收到任何数据");

    // 被动端同样拒绝入站会话。
    a.set_enabled(true);
    let passive_result = {
        let (_, mut b_side) = mem_channel_pair();
        b.set_enabled(false);
        b.serve_incoming(&mut b_side, "dev-a").await
    };
    assert_eq!(
        passive_result,
        SyncResult::Disabled,
        "被动端总开关关闭也应拒绝"
    );
}

/// v1.4.0+ 安全白名单与 6 位配对码回归：
/// 1) 未配对的陌生设备在主动端被直接拦截返回 `NotTrusted`（零建连），被动端亦拒绝入站；
/// 2) 经 6 位一次性配对码认证后（双端对称派生相同配对密钥、入站通道携带 `paired_peer_slot`），
///    双端永久写入信任并派生出完全一致的 per-peer PSK，完成双向收敛且后续自动同步零冲突。
#[tokio::test]
async fn e2e_untrusted_peer_is_rejected_and_pair_code_grants_permanent_trust() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    a_store.local_write("note-a", "来自 A 的内容");
    b_store.local_write("note-b", "来自 B 的内容");

    let dir = std::env::temp_dir().join(format!(
        "floral-pair-whitelist-e2e-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let pa = PairingStore::new(dir.join("a-pairing.json"));
    let pb = PairingStore::new(dir.join("b-pairing.json"));
    assert!(
        pa.psk().is_none() && pb.psk().is_none(),
        "两端起始都没有凭据"
    );
    assert!(
        !pa.is_trusted("dev-b") && !pb.is_trusted("dev-a"),
        "两端起始都未互信"
    );

    // 长期 PSK 与一次性 6 位配对码 PSK 均与设备 ID 顺序无关。
    assert_eq!(derive_psk("dev-a", "dev-b"), derive_psk("dev-b", "dev-a"));
    assert_eq!(
        derive_pair_psk("482913", "dev-a", "dev-b"),
        derive_pair_psk("482913", "dev-b", "dev-a")
    );

    let a = make_engine_with_pairings("dev-a", "dev-b", a_store.clone(), hub.clone(), pa.clone());
    let b = make_engine_with_pairings("dev-b", "dev-a", b_store.clone(), hub.clone(), pb.clone());

    // 1) 尚未配对：主动端拦截且零建连，被动端亦拒绝未配对设备。
    let blocked = a.run_round().await;
    assert!(
        matches!(blocked, SyncResult::NotTrusted { .. }),
        "未配对设备应被主动端白名单拦截: {blocked:?}"
    );
    assert_eq!(
        hub.connect_calls.load(Ordering::SeqCst),
        0,
        "未配对不得发起任何建连"
    );

    let (mut fake_a, mut fake_b) = mem_channel_pair();
    let reject_task = tokio::spawn({
        let b2 = b.clone();
        async move { b2.serve_incoming(&mut fake_b, "dev-a").await }
    });
    let hello_bytes =
        suji_lib::sync::envelope::encode(&suji_lib::sync::envelope::Envelope::Hello {
            device_id: "dev-a".into(),
            attachments: true,
            device_name: "Device A".into(),
            sidecars: true,
        })
        .unwrap();
    fake_a.send(&hello_bytes).await.unwrap();
    let passive_blocked = reject_task.await.unwrap();
    assert!(
        matches!(passive_blocked, SyncResult::NotTrusted { .. }),
        "未配对设备应被被动端拒绝: {passive_blocked:?}"
    );

    // 2) 模拟 6 位配对码校验通过：A 侧先记信任并发起首轮，B 侧通过 paired_peer_slot 自动落盘永久信任。
    pa.auto_pair("dev-a", "dev-b").unwrap();
    let paired_slot = Arc::new(StdMutex::new(Some("dev-a".to_string())));
    let a2 = a.clone();
    let a_task = tokio::spawn(async move { a2.run_round().await });
    let mut passive = loop {
        if let Some(ch) = hub.incoming.lock().unwrap().pop() {
            break ch;
        }
        if a_task.is_finished() {
            let r = a_task.await.unwrap();
            panic!("配对后主动端未建连即返回: {r:?}");
        }
        tokio::task::yield_now().await;
    };
    let rb = b
        .serve_incoming_checked(&mut passive, "dev-a", Some(paired_slot))
        .await;
    let ra = a_task.await.unwrap();
    assert!(
        matches!(ra, SyncResult::Completed { .. }),
        "配对首轮主动端应完成: {ra:?}"
    );
    assert!(
        matches!(rb, SyncResult::Completed { .. }),
        "配对首轮被动端应完成: {rb:?}"
    );

    assert!(pa.is_trusted("dev-b"), "主动端应永久信任对端");
    assert!(pb.is_trusted("dev-a"), "被动端经配对码校验后应永久信任对端");
    assert_eq!(
        pa.psk_for("dev-a", "dev-b"),
        pb.psk_for("dev-b", "dev-a"),
        "两端每对端 PSK 必须一致"
    );
    assert_eq!(
        pa.psk_for("dev-a", "dev-b"),
        Some(derive_psk("dev-a", "dev-b")),
        "PSK 必须由两端设备 ID 确定性派生"
    );

    // 双向收敛，无多余冲突副本。
    assert_eq!(a_store.note("note-b"), b_store.note("note-b"));
    assert_eq!(a_store.note("note-a"), b_store.note("note-a"));
    assert_eq!(a_store.conflict_count(), 0, "不应产生冲突副本");
    assert_eq!(b_store.conflict_count(), 0, "不应产生冲突副本");

    // 3) 后续常规自动同步无需配对码槽位即可直接完成。
    let (ra2, rb2) = run_round(a, b, &hub).await;
    assert!(
        matches!(
            ra2,
            SyncResult::Completed {
                pushed: 0,
                pulled: 0,
                merged: 0,
                ..
            }
        ),
        "{ra2:?}"
    );
    assert!(matches!(rb2, SyncResult::Completed { .. }), "{rb2:?}");

    let _ = std::fs::remove_dir_all(&dir);
}

// ==================== v1.2.8：真实 FsSyncStore 媒体附件 e2e ====================
//
// 上面 8 个场景全部用内存 MemStore，v1.2.7 的「同步每轮 Completed 但
// diff 全 0」正是因为这种 mock 掩盖了主存储断链。附件同步必须再用一次
// 真实文件系统存储验证：正文引用、字节落盘、幂等、删除不误删。

type FsEngine = SyncEngine<FsSyncStore, MemTransport>;

fn make_fs_engine(
    device_id: &str,
    peer_id: &str,
    store: Arc<FsSyncStore>,
    hub: Arc<LoopbackHub>,
) -> Arc<FsEngine> {
    let peer = Peer::new(peer_id, "127.0.0.1", 17321);
    let transport = Arc::new(MemTransport {
        device_id: device_id.into(),
        peer,
        hub,
    });
    let settings = Arc::new(RwLock::new(SyncSettings::default()));
    Arc::new(SyncEngine::new(
        store,
        transport,
        None,
        DiagLog::new(None),
        settings,
        device_id,
    ))
}

async fn make_fs_engine_pair(
    a_store: Arc<FsSyncStore>,
    b_store: Arc<FsSyncStore>,
    hub: Arc<LoopbackHub>,
) -> (Arc<FsEngine>, Arc<FsEngine>, String) {
    // 使用每个真实 FsSyncStore 持久化的真实 device_id，确保握手 Hello 与预期对端一致。
    let a_id = a_store.load_state().await.unwrap().device_id;
    let b_id = b_store.load_state().await.unwrap().device_id;
    let a = make_fs_engine(&a_id, &b_id, a_store, hub.clone());
    let b = make_fs_engine(&b_id, &a_id, b_store, hub);
    (a, b, a_id)
}

async fn run_round_fs(
    a: Arc<FsEngine>,
    b: Arc<FsEngine>,
    expected_initiator_id: &str,
    hub: &LoopbackHub,
) -> (SyncResult, SyncResult) {
    let a2 = a.clone();
    let a_task = tokio::spawn(async move { a2.run_round().await });
    let passive = loop {
        if let Some(ch) = hub.incoming.lock().unwrap().pop() {
            break ch;
        }
        if a_task.is_finished() {
            let a_result = a_task.await.unwrap();
            panic!("FsSyncStore 主动端未发起连接即返回: {a_result:?}");
        }
        tokio::task::yield_now().await;
    };
    let mut passive = passive;
    let b_result = b.serve_incoming(&mut passive, expected_initiator_id).await;
    let a_result = a_task.await.unwrap();
    (a_result, b_result)
}

#[tokio::test]
async fn e2e_real_fs_store_syncs_image_and_audio_bytes() {
    let dir = std::env::temp_dir().join(format!(
        "floral-fs-attach-e2e-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4().simple()
    ));
    let dir_a = dir.join("a");
    let dir_b = dir.join("b");
    std::fs::create_dir_all(&dir_a).unwrap();
    std::fs::create_dir_all(&dir_b).unwrap();

    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(FsSyncStore::new(dir_a.clone(), dir_a.clone()));
    let b_store = Arc::new(FsSyncStore::new(dir_b.clone(), dir_b.clone()));

    let image = b"PNGDATA-\x00\x01\x02-fake-image".to_vec();
    let audio = b"WEBMDATA-\x00\x03\x04-fake-audio".to_vec();
    let image_meta = AttachmentMeta {
        path: "images/_shared/pic.png".into(),
        hash: sha256_hex(&image),
        size: image.len() as u64,
        ext: "png".into(),
    };
    let audio_meta = AttachmentMeta {
        path: "audio/note-a/rec.webm".into(),
        hash: sha256_hex(&audio),
        size: audio.len() as u64,
        ext: "webm".into(),
    };

    // A 端：真实笔记正文只引用相对路径，字节真实存在于各自媒体目录。
    let content =
        "![图片](images/_shared/pic.png)\n\n<audio controls src=\"audio/note-a/rec.webm\"></audio>";
    a_store.save_note("note-a", content).await.unwrap();
    assert!(a_store.write_attachment(&image_meta, &image).await.unwrap());
    assert!(a_store.write_attachment(&audio_meta, &audio).await.unwrap());
    assert_eq!(a_store.list_attachments().await.unwrap().len(), 2);

    // B 端起始既没有笔记，也没有任何附件文件。
    assert!(b_store.list_attachments().await.unwrap().is_empty());
    assert!(b_store.load_note("note-a").await.unwrap().is_none());

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;

    assert!(
        matches!(ra, SyncResult::Completed { .. }),
        "主动端应完成: {ra:?}"
    );
    assert!(
        matches!(rb, SyncResult::Completed { .. }),
        "被动端应完成: {rb:?}"
    );
    assert!(
        matches!(
            ra,
            SyncResult::Completed {
                attachments_pushed: 2,
                ..
            }
        ),
        "A 应发出 2 个媒体附件: {ra:?}"
    );
    assert!(
        matches!(
            rb,
            SyncResult::Completed {
                attachments_pulled: 2,
                ..
            }
        ),
        "B 应补齐 2 个媒体附件: {rb:?}"
    );

    // 正文引用一字不改，字节真实落到同一个相对路径（两端都能直接渲染）。
    assert_eq!(
        b_store.load_note("note-a").await.unwrap().as_deref(),
        Some(content),
        "同步不得改写正文里的图片/录音引用"
    );
    assert_eq!(
        b_store.read_attachment(&image_meta.path).await.unwrap(),
        image
    );
    assert_eq!(
        b_store.read_attachment(&audio_meta.path).await.unwrap(),
        audio
    );
    let b_catalog = b_store.list_attachments().await.unwrap();
    assert_eq!(b_catalog.len(), 2);
    assert!(b_catalog.contains(&image_meta) && b_catalog.contains(&audio_meta));

    // 第二轮：清单完全一致，附件不得重传。
    let (ra2, rb2) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        matches!(
            ra2,
            SyncResult::Completed {
                attachments_pushed: 0,
                ..
            }
        ),
        "第二轮不应重复推送附件: {ra2:?}"
    );
    assert!(
        matches!(
            rb2,
            SyncResult::Completed {
                attachments_pulled: 0,
                ..
            }
        ),
        "第二轮不应重复拉取附件: {rb2:?}"
    );

    // 删除笔记只移除正文文件，不连带删掉图片/录音字节。
    a_store.delete_note("note-a").await.unwrap();
    assert_eq!(
        a_store.list_attachments().await.unwrap().len(),
        2,
        "删除笔记不应误删媒体附件字节"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

/// 能力协商：一端是旧版（Hello 无 attachments 字段）时，新端必须整段跳过
/// 附件交换，保持旧协议帧顺序，不能因为多收/少收一帧把同步卡死。
#[tokio::test]
async fn e2e_old_peer_without_attachment_support_still_synchronizes() {
    // 直接验证信封层的向后兼容：老 JSON 缺字段时解析为 false。
    let old_hello = br#"{"kind":"hello","device_id":"dev-b"}"#;
    let env: suji_lib::sync::envelope::Envelope = serde_json::from_slice(old_hello).unwrap();
    match env {
        suji_lib::sync::envelope::Envelope::Hello {
            device_id,
            attachments,
            device_name,
            sidecars,
        } => {
            assert_eq!(device_id, "dev-b");
            assert!(!attachments, "旧端 Hello 缺字段时必须降级为不支持附件");
            assert!(device_name.is_empty(), "旧端 Hello 缺字段时设备名应为空串");
            assert!(!sidecars, "旧端 Hello 缺字段时必须降级为不支持 Sidecar");
        }
        other => panic!("解析出了错误的信封: {other:?}"),
    }
}

// ==================== v1.2.9：真实 FsSyncStore 收敛性 / 元数据同步 ===========
//
// 用户反馈的两个真实问题（v1.2.8 真机日志与数据已实锤）：
//   1. 两端每 14.5s 都来一轮 merge=1，push=1/pull=1 永不收敛（左脚踩右脚）；
//   2. 手机新建的文本笔记同步到 PC，标题固定变成「同步笔记」。
// 下面用真实文件系统存储 + 真实双引擎协议栈直接回归这两条，不用内存 mock。

fn fs_pair(tag: &str) -> (std::path::PathBuf, Arc<FsSyncStore>, Arc<FsSyncStore>) {
    let dir = std::env::temp_dir().join(format!(
        "floral-fs-{tag}-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4().simple()
    ));
    let dir_a = dir.join("a");
    let dir_b = dir.join("b");
    std::fs::create_dir_all(&dir_a).unwrap();
    std::fs::create_dir_all(&dir_b).unwrap();
    (
        dir,
        Arc::new(FsSyncStore::new(dir_a.clone(), dir_a)),
        Arc::new(FsSyncStore::new(dir_b.clone(), dir_b)),
    )
}

fn sample_meta(title: &str, clock: i64, kind: &str) -> NoteSyncMeta {
    NoteSyncMeta {
        title: title.into(),
        category: String::new(),
        created_at: 1_700_000_000_000,
        updated_at: clock,
        kind: kind.into(),
        deleted_at: 0,
        pinned: false,
        tags: Vec::new(),
        privacy: String::new(),
    }
}

#[tokio::test]
async fn e2e_real_fs_converges_after_concurrent_edits() {
    let (dir, a_store, b_store) = fs_pair("converge");
    let hub = Arc::new(LoopbackHub::new());
    let base_meta = sample_meta("并发笔记", 1_700_000_000_000, "markdown");
    let base_body = "第一段\n\n第二段\n\n第三段";
    a_store
        .save_note_with_meta("doc", base_body, &base_meta)
        .await
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (r1a, r1b) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(
        matches!(r1a, SyncResult::Completed { .. }),
        "首轮主动端: {r1a:?}"
    );
    assert!(
        matches!(r1b, SyncResult::Completed { .. }),
        "首轮被动端: {r1b:?}"
    );
    assert_eq!(
        b_store.load_note("doc").await.unwrap().as_deref(),
        Some(base_body)
    );

    // 两端同时改不同段落 + 各自改标题 → 真并发分叉（v1.2.8 在这里开始永久振荡）。
    let ma = sample_meta("A 的标题", 1_700_000_000_100, "markdown");
    let mb = sample_meta("B 的标题", 1_700_000_000_200, "markdown");
    a_store
        .save_note_with_meta("doc", "第一段（A改）\n\n第二段\n\n第三段", &ma)
        .await
        .unwrap();
    b_store
        .save_note_with_meta("doc", "第一段\n\n第二段\n\n第三段（B改）", &mb)
        .await
        .unwrap();

    let (r2a, r2b) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(
        matches!(r2a, SyncResult::Completed { merged: 1, .. }),
        "本轮应发生一次三方合并: {r2a:?}"
    );
    let _ = r2b;
    let body_a = a_store.load_note("doc").await.unwrap().unwrap();
    let body_b = b_store.load_note("doc").await.unwrap().unwrap();
    assert_eq!(body_a, body_b, "合并结果两端必须逐字节一致");
    assert!(body_a.contains("第一段（A改）") && body_a.contains("第三段（B改）"));
    assert_eq!(
        a_store.note_meta("doc").await.title,
        b_store.note_meta("doc").await.title,
        "标题 LWW 也必须收敛"
    );
    assert_eq!(a_store.note_meta("doc").await.title, "B 的标题");

    // 核心验收：后续连续多轮必须彻底静止，不能再 push/pull/merge 来回顶。
    for round in 3..=5 {
        let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
        match ra {
            SyncResult::Completed {
                pushed,
                pulled,
                merged,
                ..
            } => assert_eq!(
                (pushed, pulled, merged),
                (0, 0, 0),
                "第 {round} 轮仍在传输，同步没有收敛: {ra:?}"
            ),
            other => panic!("第 {round} 轮异常: {other:?}"),
        }
        assert!(
            matches!(rb, SyncResult::Completed { .. }),
            "第 {round} 轮被动端异常: {rb:?}"
        );
        assert_eq!(
            a_store.load_note("doc").await.unwrap(),
            b_store.load_note("doc").await.unwrap()
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_new_note_keeps_real_title_and_kind() {
    let (dir, a_store, b_store) = fs_pair("title");
    let hub = Arc::new(LoopbackHub::new());
    // 空正文的「文本笔记」：v1.2.8 会因为猜不到标题写死「同步笔记」。
    let meta = sample_meta("我的文本笔记", 1_700_000_000_000, "plain");
    a_store
        .save_note_with_meta("plain-note", "", &meta)
        .await
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "主动端: {ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "被动端: {rb:?}");

    let got = b_store.note_meta("plain-note").await;
    assert_eq!(
        got.title, "我的文本笔记",
        "标题必须随正文同步，不能变成同步笔记"
    );
    assert_ne!(got.title, "同步笔记");
    assert_eq!(got.kind, "plain", "普通笔记类型不能在对端被降级成 Markdown");
    assert_eq!(
        b_store.load_note("plain-note").await.unwrap().as_deref(),
        Some("")
    );

    let (ra2, _) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        matches!(
            ra2,
            SyncResult::Completed {
                pushed: 0,
                pulled: 0,
                merged: 0,
                ..
            }
        ),
        "第二轮必须已收敛: {ra2:?}"
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_title_only_edit_propagates_and_converges() {
    let (dir, a_store, b_store) = fs_pair("titleonly");
    let hub = Arc::new(LoopbackHub::new());
    let m0 = sample_meta("原标题", 1_700_000_000_000, "markdown");
    a_store
        .save_note_with_meta("doc", "正文不变", &m0)
        .await
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let _ = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert_eq!(b_store.note_meta("doc").await.title, "原标题");

    // 只改标题、正文一字不动：靠 meta_updated_at 触发同步。
    let m1 = sample_meta("手机改的新标题", 1_700_000_000_999, "markdown");
    a_store
        .save_note_with_meta("doc", "正文不变", &m1)
        .await
        .unwrap();
    let (r2a, _) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(
        matches!(r2a, SyncResult::Completed { .. }),
        "标题同步轮: {r2a:?}"
    );
    assert_eq!(b_store.note_meta("doc").await.title, "手机改的新标题");
    assert_eq!(a_store.note_meta("doc").await.title, "手机改的新标题");

    let (r3a, _) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        matches!(
            r3a,
            SyncResult::Completed {
                pushed: 0,
                pulled: 0,
                merged: 0,
                ..
            }
        ),
        "标题收敛后不得再传输: {r3a:?}"
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_store_syncs_edited_attachment_files_and_skips_originals() {
    let (dir, a_store, b_store) = fs_pair("edited-att");
    let hub = Arc::new(LoopbackHub::new());
    let edited = b"\x89PNG\r\n-edited-canvas-bytes".to_vec();
    let hash = sha256_hex(&edited);
    let att_meta = AttachmentMeta {
        path: format!("attachments/{hash}.png"),
        hash: hash.clone(),
        size: edited.len() as u64,
        ext: "png".into(),
    };
    let body = format!("![编辑后](/attachments/{hash}.png)");
    a_store.save_note("note-edited", &body).await.unwrap();
    assert!(a_store.write_attachment(&att_meta, &edited).await.unwrap());

    // 本机保留的 originals/ 原图备份不参与跨端附件广播。
    let orig_dir = dir.join("a").join("attachments").join("originals");
    std::fs::create_dir_all(&orig_dir).unwrap();
    std::fs::write(orig_dir.join("raw.png"), b"local-only-original").unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        matches!(
            ra,
            SyncResult::Completed {
                attachments_pushed: 1,
                ..
            }
        ),
        "{ra:?}"
    );
    assert!(
        matches!(
            rb,
            SyncResult::Completed {
                attachments_pulled: 1,
                ..
            }
        ),
        "{rb:?}"
    );
    assert_eq!(
        b_store.read_attachment(&att_meta.path).await.unwrap(),
        edited
    );
    assert!(!dir.join("b").join("attachments").join("originals").exists());

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_syncs_pinned_tags_lww_and_respects_vault_scope_and_empty_clear() {
    let (dir, a_store, b_store) = fs_pair("pinned-tags");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = suji_lib::services::notes::NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = suji_lib::services::notes::NoteStore::new(dir.join("b"), dir.join("b"));

    // 1) A 端分别置顶公开与暗匣印签（零笔记变更），B 端为空
    note_store_a
        .set_pinned_tags(vec!["复盘".into(), "工作/周报".into()], false)
        .unwrap();
    note_store_a
        .set_pinned_tags(vec!["私密".into()], true)
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "{ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "{rb:?}");

    assert_eq!(
        note_store_b.get_pinned_tags(false).unwrap(),
        vec!["复盘", "工作/周报"],
        "公开置顶印签及顺序必须同步到对端"
    );
    assert_eq!(
        note_store_b.get_pinned_tags(true).unwrap(),
        vec!["私密"],
        "暗匣置顶印签必须按独立作用域同步"
    );

    // 2) B 端重排公开置顶并清空暗匣置顶（带显式单调时钟，不得被 A 端旧非空列表复活）
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_b
        .set_pinned_tags(
            vec!["工作/周报".into(), "复盘".into(), "灵感".into()],
            false,
        )
        .unwrap();
    note_store_b.set_pinned_tags(Vec::new(), true).unwrap();

    let (ra2, rb2) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(matches!(ra2, SyncResult::Completed { .. }), "{ra2:?}");
    assert!(matches!(rb2, SyncResult::Completed { .. }), "{rb2:?}");

    assert_eq!(
        note_store_a.get_pinned_tags(false).unwrap(),
        vec!["工作/周报", "复盘", "灵感"],
        "重排后的置顶顺序应按 LWW 收敛回 A 端"
    );
    assert!(
        note_store_a.get_pinned_tags(true).unwrap().is_empty(),
        "显式清空全部置顶必须同步覆盖旧非空列表，绝不复活"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_syncs_category_create_delete_and_recreate() {
    let (dir, a_store, b_store) = fs_pair("category-crud");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = suji_lib::services::notes::NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = suji_lib::services::notes::NoteStore::new(dir.join("b"), dir.join("b"));

    // 1) A 端建空分类「灵感箱」及含笔记分类「待清理」→ 同步到 B
    note_store_a.create_category("灵感箱").unwrap();
    let note = note_store_a
        .create_note(suji_lib::services::notes::SaveNoteRequest {
            kind: "markdown".into(),
            title: "将被移出分类".into(),
            content: "测试正文".into(),
            category: "待清理".into(),
        })
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra1, rb1) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra1, SyncResult::Completed { .. }), "{ra1:?}");
    assert!(matches!(rb1, SyncResult::Completed { .. }), "{rb1:?}");
    assert!(note_store_b
        .list_categories()
        .unwrap()
        .contains(&"灵感箱".to_string()));
    assert!(note_store_b
        .list_categories()
        .unwrap()
        .contains(&"待清理".to_string()));

    // 2) A 端删除含笔记的分类「待清理」→ 同步后 B 端笔记移至未分类且目录消失
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_a.delete_category("待清理").unwrap();
    let (ra2, rb2) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra2, SyncResult::Completed { .. }), "{ra2:?}");
    assert!(matches!(rb2, SyncResult::Completed { .. }), "{rb2:?}");
    assert!(
        !note_store_b
            .list_categories()
            .unwrap()
            .contains(&"待清理".to_string()),
        "删除含笔记分类后对端空目录必须一并清理"
    );
    let b_note = note_store_b.read_note(&note.id).unwrap();
    assert_eq!(b_note.category, "", "被删分类下的笔记必须迁回未分类");

    // 3) B 端删除空分类「灵感箱」→ 同步后 A 端也被删除
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_b.delete_category("灵感箱").unwrap();
    let (ra3, rb3) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra3, SyncResult::Completed { .. }), "{ra3:?}");
    assert!(matches!(rb3, SyncResult::Completed { .. }), "{rb3:?}");
    assert!(
        !note_store_a
            .list_categories()
            .unwrap()
            .contains(&"灵感箱".to_string()),
        "对端删除空分类后本端也必须同步移除"
    );

    // 4) A 端重建「灵感箱」→ 同步后 B 端恢复（验证墓碑不卡死）
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_a.create_category("灵感箱").unwrap();
    let (ra4, rb4) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(matches!(ra4, SyncResult::Completed { .. }), "{ra4:?}");
    assert!(matches!(rb4, SyncResult::Completed { .. }), "{rb4:?}");
    assert!(
        note_store_b
            .list_categories()
            .unwrap()
            .contains(&"灵感箱".to_string()),
        "重新创建同名分类必须能击败旧删除墓碑并同步恢复"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_syncs_nested_category_delete_and_rename_without_ghost_dirs() {
    let (dir, a_store, b_store) = fs_pair("category-nested");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = suji_lib::services::notes::NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = suji_lib::services::notes::NoteStore::new(dir.join("b"), dir.join("b"));

    note_store_a.create_category("交易/基础/第一课").unwrap();
    let note = note_store_a
        .create_note(suji_lib::services::notes::SaveNoteRequest {
            kind: "markdown".into(),
            title: "多级分类笔记".into(),
            content: "多级测试".into(),
            category: "交易/基础/第一课".into(),
        })
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra1, rb1) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra1, SyncResult::Completed { .. }), "{ra1:?}");
    assert!(matches!(rb1, SyncResult::Completed { .. }), "{rb1:?}");
    assert_eq!(
        note_store_b.read_note(&note.id).unwrap().category,
        "交易/基础/第一课"
    );

    // 1) 重命名顶级目录「交易」→「复盘」，旧「交易」幽灵目录须彻底消失
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_a.rename_category("交易", "复盘").unwrap();
    let (ra2, rb2) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra2, SyncResult::Completed { .. }), "{ra2:?}");
    assert!(matches!(rb2, SyncResult::Completed { .. }), "{rb2:?}");
    let b_cats_after_rename = note_store_b.list_categories().unwrap();
    assert_eq!(
        note_store_b.read_note(&note.id).unwrap().category,
        "复盘/基础/第一课"
    );
    assert!(b_cats_after_rename.contains(&"复盘".to_string()));
    assert!(b_cats_after_rename.contains(&"复盘/基础/第一课".to_string()));
    assert!(
        !b_cats_after_rename
            .iter()
            .any(|c| c == "交易" || c.starts_with("交易/")),
        "重命名后旧多级分类目录不应残留为幽灵目录: {b_cats_after_rename:?}"
    );

    // 2) 删除整个「复盘」树，对端全部子目录须被清理且笔记安全移至未分类
    std::thread::sleep(std::time::Duration::from_millis(5));
    note_store_a.delete_category("复盘").unwrap();
    let (ra3, rb3) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(matches!(ra3, SyncResult::Completed { .. }), "{ra3:?}");
    assert!(matches!(rb3, SyncResult::Completed { .. }), "{rb3:?}");
    let b_cats_after_del = note_store_b.list_categories().unwrap();
    assert!(
        !b_cats_after_del
            .iter()
            .any(|c| c == "复盘" || c.starts_with("复盘/")),
        "删除顶级多级分类后对端全部子目录须清理: {b_cats_after_del:?}"
    );
    assert_eq!(note_store_b.read_note(&note.id).unwrap().category, "");

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_legacy_disk_category_deletion_wins_and_concurrent_note_is_preserved() {
    use suji_lib::data::model::CategorySyncEntry;
    use suji_lib::sync::guard::state_fingerprint;

    let (dir, a_store, b_store) = fs_pair("category-legacy-and-concurrent");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = suji_lib::services::notes::NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = suji_lib::services::notes::NoteStore::new(dir.join("b"), dir.join("b"));

    // 模拟升级前存量状态：直接在磁盘创建目录，不写 category_states
    std::fs::create_dir_all(dir.join("a/notes/老分类")).unwrap();
    std::fs::create_dir_all(dir.join("b/notes/老分类")).unwrap();
    std::fs::create_dir_all(dir.join("a/notes/冲突组")).unwrap();
    std::fs::create_dir_all(dir.join("b/notes/冲突组")).unwrap();

    // 验证修改 categories 不影响 state_fingerprint（向后兼容旧端写保护）
    let mut state_probe = a_store.load_state().await.unwrap();
    let fp_before = state_fingerprint(&state_probe);
    state_probe.categories.insert(
        "测试".into(),
        CategorySyncEntry {
            deleted: true,
            updated_at: 99999,
            device_id: "dev-test".into(),
        },
    );
    assert_eq!(
        state_fingerprint(&state_probe),
        fp_before,
        "categories 不应纳入 state_fingerprint 以保证旧端兼容"
    );

    // A 端删除「老分类」与「冲突组」，同时 B 端在「冲突组」下新建笔记
    note_store_a.delete_category("老分类").unwrap();
    note_store_a.delete_category("冲突组").unwrap();
    let concurrent_note = note_store_b
        .create_note(suji_lib::services::notes::SaveNoteRequest {
            kind: "markdown".into(),
            title: "并发新建".into(),
            content: "不可丢失".into(),
            category: "冲突组".into(),
        })
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store, b_store, hub.clone()).await;
    let (ra, rb) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "{ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "{rb:?}");

    assert!(
        !note_store_b
            .list_categories()
            .unwrap()
            .contains(&"老分类".to_string()),
        "真实删除墓碑必须击败存量未记录目录（updated_at = 1 基线）"
    );
    assert_eq!(
        note_store_a
            .read_note(&concurrent_note.id)
            .unwrap()
            .category,
        "冲突组",
        "并发新建笔记及所属分类必须受保护不被误删"
    );
    assert_eq!(
        note_store_b
            .read_note(&concurrent_note.id)
            .unwrap()
            .category,
        "冲突组"
    );
    assert!(note_store_b
        .list_categories()
        .unwrap()
        .contains(&"冲突组".to_string()));
    assert!(note_store_a
        .list_categories()
        .unwrap()
        .contains(&"冲突组".to_string()));

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_real_fs_filters_unreferenced_images_and_prevents_resurrection() {
    let (dir, a_store, b_store) = fs_pair("unreferenced-filter");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = suji_lib::services::notes::NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = suji_lib::services::notes::NoteStore::new(dir.join("b"), dir.join("b"));

    let note = note_store_a
        .create_note(suji_lib::services::notes::SaveNoteRequest {
            title: "附图笔记".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let active_rel = note_store_a
        .save_image(&note.id, b"active-image-bytes", "png")
        .unwrap();
    let waste_rel = note_store_a
        .save_image(&note.id, b"waste-image-bytes", "png")
        .unwrap();
    note_store_a
        .update_note(
            &note.id,
            suji_lib::services::notes::SaveNoteRequest {
                title: "附图笔记".into(),
                content: format!("![有效]({active_rel})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();

    // 1) A 端存在 1 张有效图 + 1 张未引用废图：同步后 B 端仅拉取有效图
    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(
        matches!(
            ra,
            SyncResult::Completed {
                attachments_pushed: 1,
                ..
            }
        ),
        "{ra:?}"
    );
    assert!(
        matches!(
            rb,
            SyncResult::Completed {
                attachments_pulled: 1,
                ..
            }
        ),
        "{rb:?}"
    );
    assert!(dir.join("b").join(&active_rel).exists());
    assert!(!dir.join("b").join(&waste_rel).exists());

    // 2) 模拟历史场景：B 端磁盘曾残留废图但执行了清理，A 端未清理；再次同步绝不回流废图
    let b_waste = dir.join("b").join(&waste_rel);
    std::fs::create_dir_all(b_waste.parent().unwrap()).unwrap();
    std::fs::write(&b_waste, b"waste-image-bytes").unwrap();
    let cleaned = note_store_b.clean_all_unused_images().unwrap();
    assert_eq!(cleaned.removed_count, 1);
    assert!(!b_waste.exists());

    let (ra2, rb2) = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        matches!(
            ra2,
            SyncResult::Completed {
                attachments_pushed: 0,
                ..
            }
        ),
        "{ra2:?}"
    );
    assert!(
        matches!(
            rb2,
            SyncResult::Completed {
                attachments_pulled: 0,
                ..
            }
        ),
        "{rb2:?}"
    );
    assert!(!b_waste.exists(), "未引用图片绝不能再次同步回流");

    let _ = std::fs::remove_dir_all(&dir);
}

// ==================== v5.0 Stage D1：OCR Sidecar LWW 同步 e2e ================

fn make_ocr_sidecar(
    media_sha256: &str,
    status: &str,
    text: &str,
    updated_at_ms: i64,
    device_id: &str,
) -> OcrSidecarV1 {
    OcrSidecarV1 {
        schema_version: OCR_SIDECAR_SCHEMA_VERSION,
        kind: OCR_SIDECARS_SUBDIR.into(),
        media_sha256: media_sha256.into(),
        status: status.into(),
        engine: if device_id.contains("win") || device_id == "dev-a" {
            "winrt-ocr".into()
        } else {
            "mlkit-ocr".into()
        },
        language: "zh-Hans".into(),
        updated_at_ms,
        device_id: device_id.into(),
        text: text.into(),
        lines: if text.is_empty() {
            Vec::new()
        } else {
            vec![OcrLineBox {
                text: text.into(),
                bbox: Some([0.05, 0.1, 0.9, 0.08]),
            }]
        },
    }
}

fn fs_pair_with_change_counters(
    tag: &str,
) -> (
    std::path::PathBuf,
    Arc<FsSyncStore>,
    Arc<FsSyncStore>,
    Arc<AtomicUsize>,
    Arc<AtomicUsize>,
) {
    let dir = std::env::temp_dir().join(format!(
        "floral-fs-{tag}-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4().simple()
    ));
    let dir_a = dir.join("a");
    let dir_b = dir.join("b");
    std::fs::create_dir_all(&dir_a).unwrap();
    std::fs::create_dir_all(&dir_b).unwrap();
    let count_a = Arc::new(AtomicUsize::new(0));
    let count_b = Arc::new(AtomicUsize::new(0));
    let ca = count_a.clone();
    let cb = count_b.clone();
    let store_a = Arc::new(
        FsSyncStore::new(dir_a.clone(), dir_a).with_on_change(Arc::new(move || {
            ca.fetch_add(1, Ordering::SeqCst);
        })),
    );
    let store_b = Arc::new(
        FsSyncStore::new(dir_b.clone(), dir_b).with_on_change(Arc::new(move || {
            cb.fetch_add(1, Ordering::SeqCst);
        })),
    );
    (dir, store_a, store_b, count_a, count_b)
}

#[tokio::test]
async fn e2e_v5_bidirectional_ocr_sidecar_sync_and_idempotency() {
    let (dir, a_store, b_store, count_a, count_b) = fs_pair_with_change_counters("d1-bidir");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = NoteStore::new(dir.join("b"), dir.join("b"));

    let img_a_bytes = b"png-bytes-from-a-invoice";
    let sha_a = sha256_hex(img_a_bytes);
    let note_a = note_store_a
        .create_note(SaveNoteRequest {
            title: "A 发票".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let rel_a = note_store_a
        .save_image(&note_a.id, img_a_bytes, "png")
        .unwrap();
    note_store_a
        .update_note(
            &note_a.id,
            SaveNoteRequest {
                title: "A 发票".into(),
                content: format!("![A图]({rel_a})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha_a,
            "ok",
            "A端识别的发票金额 FP-8889",
            1_765_540_001_000,
            "dev-a",
        ))
        .unwrap();

    let img_b_bytes = b"png-bytes-from-b-contract";
    let sha_b = sha256_hex(img_b_bytes);
    let note_b = note_store_b
        .create_note(SaveNoteRequest {
            title: "B 合同".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let rel_b = note_store_b
        .save_image(&note_b.id, img_b_bytes, "png")
        .unwrap();
    note_store_b
        .update_note(
            &note_b.id,
            SaveNoteRequest {
                title: "B 合同".into(),
                content: format!("![B图]({rel_b})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    note_store_b
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha_b,
            "ok",
            "B端识别的合同编号 HT-2026",
            1_765_540_002_000,
            "dev-b",
        ))
        .unwrap();

    // 同步前预热双端内存检索索引（尚未拥有对端 OCR）。
    assert!(note_store_a.search_notes("HT-2026").unwrap().is_empty());
    assert!(note_store_b.search_notes("FP-8889").unwrap().is_empty());

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "{ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "{rb:?}");

    // Round 1 结束即完成：笔记 + 图片 + OCR 双向收敛、搜索索引即时标脏、on_change 触发、旧媒体清单无 OCR。
    assert_eq!(
        note_store_a
            .load_ocr_sidecar(&sha_b)
            .unwrap()
            .expect("A 应收到 B 的 OCR")
            .text,
        "B端识别的合同编号 HT-2026"
    );
    assert_eq!(
        note_store_b
            .load_ocr_sidecar(&sha_a)
            .unwrap()
            .expect("B 应收到 A 的 OCR")
            .text,
        "A端识别的发票金额 FP-8889"
    );
    assert_eq!(note_store_a.search_notes("HT-2026").unwrap().len(), 1);
    assert_eq!(note_store_b.search_notes("FP-8889").unwrap().len(), 1);
    assert!(count_a.load(Ordering::SeqCst) >= 1);
    assert!(count_b.load(Ordering::SeqCst) >= 1);
    assert!(note_store_a
        .sync_list_media()
        .unwrap()
        .iter()
        .all(|m| !m.path.contains("ocr/")));
    assert!(note_store_b
        .sync_list_media()
        .unwrap()
        .iter()
        .all(|m| !m.path.contains("ocr/")));

    // Round 2：无变更重跑必须幂等静止，零 on_change。
    count_a.store(0, Ordering::SeqCst);
    count_b.store(0, Ordering::SeqCst);
    let (ra2, rb2) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(
        matches!(
            ra2,
            SyncResult::Completed {
                pushed: 0,
                pulled: 0,
                merged: 0,
                attachments_pulled: 0,
                attachments_pushed: 0,
                ..
            }
        ),
        "{ra2:?}"
    );
    assert!(matches!(rb2, SyncResult::Completed { .. }), "{rb2:?}");
    assert_eq!(count_a.load(Ordering::SeqCst), 0);
    assert_eq!(count_b.load(Ordering::SeqCst), 0);

    // Round 3：纯 OCR Sidecar 更新（不改笔记也不改图片）须独立同步到对端并刷新索引与 UI。
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha_a,
            "ok",
            "A端二次识别更正 999",
            1_765_540_005_000,
            "dev-a",
        ))
        .unwrap();
    let (ra3, rb3) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra3, SyncResult::Completed { .. }), "{ra3:?}");
    assert!(matches!(rb3, SyncResult::Completed { .. }), "{rb3:?}");
    assert_eq!(
        note_store_b.load_ocr_sidecar(&sha_a).unwrap().unwrap().text,
        "A端二次识别更正 999"
    );
    assert_eq!(note_store_b.search_notes("999").unwrap().len(), 1);
    assert!(count_b.load(Ordering::SeqCst) >= 1);

    // Round 4：再次完全幂等。
    count_a.store(0, Ordering::SeqCst);
    count_b.store(0, Ordering::SeqCst);
    let _ = run_round_fs(a, b, &a_id, &hub).await;
    assert_eq!(count_a.load(Ordering::SeqCst), 0);
    assert_eq!(count_b.load(Ordering::SeqCst), 0);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_v5_ocr_sidecar_lww_single_round_convergence_no_oscillation() {
    let (dir, a_store, b_store, count_a, count_b) = fs_pair_with_change_counters("d1-lww");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = NoteStore::new(dir.join("b"), dir.join("b"));

    let img1 = b"lww-image-1";
    let img2 = b"lww-image-2";
    let img3 = b"lww-image-3";
    let sha1 = sha256_hex(img1);
    let sha2 = sha256_hex(img2);
    let sha3 = sha256_hex(img3);

    let note = note_store_a
        .create_note(SaveNoteRequest {
            title: "多图冲突测试".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let r1 = note_store_a.save_image(&note.id, img1, "png").unwrap();
    let r2 = note_store_a.save_image(&note.id, img2, "png").unwrap();
    let r3 = note_store_a.save_image(&note.id, img3, "png").unwrap();
    note_store_a
        .update_note(
            &note.id,
            SaveNoteRequest {
                title: "多图冲突测试".into(),
                content: format!("![]({r1})\n![]({r2})\n![]({r3})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let b_id = b_store.load_state().await.unwrap().device_id;
    let _ = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;

    // 情况 1：双端均为 ok，B 时间戳更晚 → B 胜出
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(&sha1, "ok", "A版本文本", 1_000, &a_id))
        .unwrap();
    note_store_b
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha1,
            "ok",
            "B版本较新文本",
            2_000,
            &b_id,
        ))
        .unwrap();

    // 情况 2：A 为较早 ok，B 为更晚 empty → ok 胜出
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(&sha2, "ok", "有字识别文本", 1_000, &a_id))
        .unwrap();
    note_store_b
        .save_ocr_sidecar(&make_ocr_sidecar(&sha2, "empty", "", 9_999, &b_id))
        .unwrap();

    // 情况 3：同状态同 schema 同时间戳不同文本 → device_id 字典序大者胜出
    let (lo_dev, hi_dev, expected_tie_text) = if a_id > b_id {
        (&b_id, &a_id, "设备A字典序大")
    } else {
        (&a_id, &b_id, "设备B字典序大")
    };
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha3,
            "ok",
            if a_id == *hi_dev {
                expected_tie_text
            } else {
                "字典序较小文本"
            },
            5_000,
            &a_id,
        ))
        .unwrap();
    note_store_b
        .save_ocr_sidecar(&make_ocr_sidecar(
            &sha3,
            "ok",
            if b_id == *hi_dev {
                expected_tie_text
            } else {
                "字典序较小文本"
            },
            5_000,
            &b_id,
        ))
        .unwrap();
    let _ = lo_dev;

    // 单轮同步即刻收敛
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "{ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "{rb:?}");

    for sha in [&sha1, &sha2, &sha3] {
        assert_eq!(
            note_store_a.load_ocr_sidecar(sha).unwrap(),
            note_store_b.load_ocr_sidecar(sha).unwrap(),
            "双端 Sidecar {sha} 必须单轮收敛一致"
        );
    }
    assert_eq!(
        note_store_a.load_ocr_sidecar(&sha1).unwrap().unwrap().text,
        "B版本较新文本"
    );
    assert_eq!(
        note_store_a.load_ocr_sidecar(&sha2).unwrap().unwrap().text,
        "有字识别文本"
    );
    assert_eq!(
        note_store_a.load_ocr_sidecar(&sha3).unwrap().unwrap().text,
        expected_tie_text
    );

    // 连续再跑 3 轮：零重写、零 UI 通知、零振荡循环
    for round in 1..=3 {
        count_a.store(0, Ordering::SeqCst);
        count_b.store(0, Ordering::SeqCst);
        let (rx, ry) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
        assert!(
            matches!(rx, SyncResult::Completed { .. }),
            "第 {round} 轮: {rx:?}"
        );
        assert!(
            matches!(ry, SyncResult::Completed { .. }),
            "第 {round} 轮: {ry:?}"
        );
        assert_eq!(
            count_a.load(Ordering::SeqCst),
            0,
            "第 {round} 轮 A 不应有抖动写入"
        );
        assert_eq!(
            count_b.load(Ordering::SeqCst),
            0,
            "第 {round} 轮 B 不应有抖动写入"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_v5_orphan_ocr_sidecar_never_reflows() {
    let (dir, a_store, b_store) = fs_pair("d1-orphan-filter");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_a = NoteStore::new(dir.join("a"), dir.join("a"));
    let note_store_b = NoteStore::new(dir.join("b"), dir.join("b"));

    // 1) 活跃笔记图片 + OCR
    let active_bytes = b"active-img-bytes";
    let active_sha = sha256_hex(active_bytes);
    let active_note = note_store_a
        .create_note(SaveNoteRequest {
            title: "活跃附图".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let active_rel = note_store_a
        .save_image(&active_note.id, active_bytes, "png")
        .unwrap();
    note_store_a
        .update_note(
            &active_note.id,
            SaveNoteRequest {
                title: "活跃附图".into(),
                content: format!("![活跃]({active_rel})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &active_sha,
            "ok",
            "活跃图文字",
            1_000,
            "dev-a",
        ))
        .unwrap();

    // 2) 回收站笔记图片 + OCR（仍属有效保护范围，可同步）
    let trash_bytes = b"trash-img-bytes";
    let trash_sha = sha256_hex(trash_bytes);
    let trash_note = note_store_a
        .create_note(SaveNoteRequest {
            title: "回收站附图".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let trash_rel = note_store_a
        .save_image(&trash_note.id, trash_bytes, "png")
        .unwrap();
    note_store_a
        .update_note(
            &trash_note.id,
            SaveNoteRequest {
                title: "回收站附图".into(),
                content: format!("![回收站]({trash_rel})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    note_store_a.soft_delete_note(&trash_note.id).unwrap();
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &trash_sha,
            "ok",
            "回收站图文字",
            1_000,
            "dev-a",
        ))
        .unwrap();

    // 3) 未被任何笔记引用的废图 + 其 OCR Sidecar
    let waste_bytes = b"waste-unreferenced-img";
    let waste_sha = sha256_hex(waste_bytes);
    let _waste_rel = note_store_a
        .save_image(&active_note.id, waste_bytes, "png")
        .unwrap();
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &waste_sha,
            "ok",
            "废图OCR",
            5_000,
            "dev-a",
        ))
        .unwrap();

    // 4) 完全没有对应图片文件的孤儿 OCR JSON
    let ghost_sha = sha256_hex(b"missing-image-bytes");
    note_store_a
        .save_ocr_sidecar(&make_ocr_sidecar(
            &ghost_sha,
            "ok",
            "幽灵孤儿OCR",
            9_000,
            "dev-a",
        ))
        .unwrap();

    let (a, b, a_id) = make_fs_engine_pair(a_store.clone(), b_store.clone(), hub.clone()).await;
    let (ra, rb) = run_round_fs(a.clone(), b.clone(), &a_id, &hub).await;
    assert!(matches!(ra, SyncResult::Completed { .. }), "{ra:?}");
    assert!(matches!(rb, SyncResult::Completed { .. }), "{rb:?}");

    assert!(note_store_b
        .load_ocr_sidecar(&active_sha)
        .unwrap()
        .is_some());
    assert!(note_store_b.load_ocr_sidecar(&trash_sha).unwrap().is_some());
    assert!(
        note_store_b.load_ocr_sidecar(&waste_sha).unwrap().is_none(),
        "未引用废图的 OCR 绝不能同步到对端"
    );
    assert!(
        note_store_b.load_ocr_sidecar(&ghost_sha).unwrap().is_none(),
        "无图片对应的孤儿 OCR 绝不能同步到对端"
    );

    // 模拟 B 端本地曾有该废图及其 OCR 并执行全库清理；即使 A 端未清理，再同步也绝不回流
    let b_waste_path = note_store_b
        .save_image(&active_note.id, waste_bytes, "png")
        .unwrap();
    note_store_b
        .save_ocr_sidecar(&make_ocr_sidecar(
            &waste_sha,
            "ok",
            "旧废图OCR",
            1_000,
            "dev-b",
        ))
        .unwrap();
    assert!(dir.join("b").join(&b_waste_path).exists());
    let cleaned = note_store_b.clean_all_unused_images().unwrap();
    assert_eq!(cleaned.removed_count, 1);
    assert!(note_store_b.load_ocr_sidecar(&waste_sha).unwrap().is_none());

    let _ = run_round_fs(a, b, &a_id, &hub).await;
    assert!(
        note_store_b.load_ocr_sidecar(&waste_sha).unwrap().is_none(),
        "已清理图片的孤儿 OCR 绝不可再次回流"
    );
    assert!(
        note_store_b.load_ocr_sidecar(&ghost_sha).unwrap().is_none(),
        "孤儿 OCR 绝不可再次回流"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_v5_and_v4_mixed_version_sync_zero_abort() {
    // 子场景 1 & 2：v5 (sidecars=true) 与 v4.0.x 模拟引擎 (sidecars=false) 双向互通，零 Abort
    for v5_is_initiator in [true, false] {
        let (dir, a_store, b_store) = fs_pair("d1-mixed-engine");
        let hub = Arc::new(LoopbackHub::new());
        let note_store_a = NoteStore::new(dir.join("a"), dir.join("a"));
        let note_store_b = NoteStore::new(dir.join("b"), dir.join("b"));

        let img_bytes = b"mixed-version-img";
        let img_sha = sha256_hex(img_bytes);
        let note_a = note_store_a
            .create_note(SaveNoteRequest {
                title: "混版笔记".into(),
                content: String::new(),
                category: String::new(),
                kind: "markdown".into(),
            })
            .unwrap();
        let rel = note_store_a
            .save_image(&note_a.id, img_bytes, "png")
            .unwrap();
        note_store_a
            .update_note(
                &note_a.id,
                SaveNoteRequest {
                    title: "混版笔记".into(),
                    content: format!("![图]({rel})"),
                    category: String::new(),
                    kind: "markdown".into(),
                },
            )
            .unwrap();
        note_store_a
            .save_ocr_sidecar(&make_ocr_sidecar(
                &img_sha,
                "ok",
                "v5 识字内容",
                2_000,
                "dev-a",
            ))
            .unwrap();

        let _note_b = note_store_b
            .create_note(SaveNoteRequest {
                title: "来自旧端笔记".into(),
                content: "v4 正文".into(),
                category: String::new(),
                kind: "plain".into(),
            })
            .unwrap();

        let a_id = a_store.load_state().await.unwrap().device_id;
        let b_id = b_store.load_state().await.unwrap().device_id;
        let peer_b = Peer::new(&b_id, "127.0.0.1", 17321);
        let peer_a = Peer::new(&a_id, "127.0.0.1", 17321);
        let settings_a = Arc::new(RwLock::new(SyncSettings::default()));
        let settings_b = Arc::new(RwLock::new(SyncSettings::default()));

        let a_engine = Arc::new(
            SyncEngine::new(
                a_store.clone(),
                Arc::new(MemTransport {
                    device_id: a_id.clone(),
                    peer: peer_b,
                    hub: hub.clone(),
                }),
                None,
                DiagLog::new(None),
                settings_a,
                a_id.clone(),
            )
            .with_sidecars_enabled(v5_is_initiator),
        );
        let b_engine = Arc::new(
            SyncEngine::new(
                b_store.clone(),
                Arc::new(MemTransport {
                    device_id: b_id.clone(),
                    peer: peer_a,
                    hub: hub.clone(),
                }),
                None,
                DiagLog::new(None),
                settings_b,
                b_id.clone(),
            )
            .with_sidecars_enabled(!v5_is_initiator),
        );

        let (ra, rb) = run_round_fs(a_engine, b_engine, &a_id, &hub).await;
        assert!(
            matches!(ra, SyncResult::Completed { .. }),
            "混版主动端不得 Abort: {ra:?}"
        );
        assert!(
            matches!(rb, SyncResult::Completed { .. }),
            "混版被动端不得 Abort: {rb:?}"
        );
        assert_eq!(
            note_store_a.read_note(&note_a.id).unwrap().content,
            note_store_b.read_note(&note_a.id).unwrap().content
        );
        assert!(dir.join("b").join(&rel).exists(), "图片文件必须正常收敛");
        assert!(
            note_store_b.load_ocr_sidecar(&img_sha).unwrap().is_none(),
            "与 v4.0.x 混版同步时绝不能向旧端发送 OCR Sidecar"
        );
        assert_eq!(note_store_a.list_notes().unwrap().len(), 2);
        assert_eq!(note_store_b.list_notes().unwrap().len(), 2);

        let _ = std::fs::remove_dir_all(&dir);
    }

    // 子场景 3：手写 v4.0.x 线协议（Hello JSON 完全不含 "sidecars" 字段），
    // 验证 v5 引擎作为被动端与主动端均严格不发射任何 Sidecar* 帧、零 Abort 并正常同步笔记与媒体。
    let (dir, v5_store, _unused) = fs_pair("d1-wire-v4");
    let hub = Arc::new(LoopbackHub::new());
    let note_store_v5 = NoteStore::new(dir.join("a"), dir.join("a"));
    let img_bytes = b"wire-v4-compat-png";
    let img_sha = sha256_hex(img_bytes);
    let note_v5 = note_store_v5
        .create_note(SaveNoteRequest {
            title: "v5 端笔记".into(),
            content: String::new(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();
    let img_rel = note_store_v5
        .save_image(&note_v5.id, img_bytes, "png")
        .unwrap();
    note_store_v5
        .update_note(
            &note_v5.id,
            SaveNoteRequest {
                title: "v5 端笔记".into(),
                content: format!("![图]({img_rel})"),
                category: String::new(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    note_store_v5
        .save_ocr_sidecar(&make_ocr_sidecar(
            &img_sha,
            "ok",
            "旧端不应收到",
            3_000,
            "dev-v5",
        ))
        .unwrap();

    let v5_id = v5_store.load_state().await.unwrap().device_id;

    // 3a) 真实 v4.0.x 主动端 -> v5 被动端
    let v5_engine = make_fs_engine(&v5_id, "v4-legacy", v5_store.clone(), hub.clone());
    let (mut v4_ch, mut v5_ch) = mem_channel_pair();
    let v5_task = tokio::spawn({
        let e = v5_engine.clone();
        async move { e.serve_incoming(&mut v5_ch, "v4-legacy").await }
    });

    // 发送完全不含 "sidecars" 字段的 v4.0.x Hello 帧
    let v4_hello_raw =
        br#"{"kind":"hello","device_id":"v4-legacy","attachments":true,"device_name":"v4.0.5"}"#;
    let mut v4_hello_frame = Vec::with_capacity(4 + v4_hello_raw.len());
    v4_hello_frame.extend_from_slice(&(v4_hello_raw.len() as u32).to_be_bytes());
    v4_hello_frame.extend_from_slice(v4_hello_raw);
    v4_ch.send(&v4_hello_frame).await.unwrap();

    let reply_hello = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    assert!(matches!(reply_hello, Envelope::Hello { .. }));

    let v4_state = SyncState::new("v4-legacy".into());
    v4_ch
        .send(&envelope::encode(&envelope::state_envelope(&v4_state).unwrap()).unwrap())
        .await
        .unwrap();
    let v5_state_env = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    let v5_state = envelope::state_from_envelope(&v5_state_env).unwrap();

    // 笔记交换
    v4_ch
        .send(&envelope::encode(&Envelope::Notes { notes: Vec::new() }).unwrap())
        .await
        .unwrap();
    v4_ch
        .send(
            &envelope::encode(&Envelope::Want {
                doc_ids: vec![note_v5.id.clone()],
            })
            .unwrap(),
        )
        .await
        .unwrap();
    let v5_notes = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    assert!(matches!(v5_notes, Envelope::Notes { ref notes } if notes.len() == 1));

    // 附件交换（主动端 v4 先发 AttachmentCatalog 与 AttachmentRequest）
    v4_ch
        .send(&envelope::encode(&Envelope::AttachmentCatalog { items: Vec::new() }).unwrap())
        .await
        .unwrap();
    let v5_att_cat = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    let att_path = match v5_att_cat {
        Envelope::AttachmentCatalog { items } => {
            assert_eq!(items.len(), 1);
            items[0].path.clone()
        }
        other => panic!("期望 AttachmentCatalog，收到 {other:?}"),
    };
    v4_ch
        .send(
            &envelope::encode(&Envelope::AttachmentRequest {
                paths: vec![att_path],
            })
            .unwrap(),
        )
        .await
        .unwrap();
    let att_data = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    assert!(
        matches!(att_data, Envelope::AttachmentData { ref items, remaining: 0 } if items.len() == 1)
    );
    let v5_att_req = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    assert!(matches!(v5_att_req, Envelope::AttachmentRequest { ref paths } if paths.is_empty()));
    v4_ch
        .send(
            &envelope::encode(&Envelope::AttachmentData {
                items: Vec::new(),
                remaining: 0,
            })
            .unwrap(),
        )
        .await
        .unwrap();

    // v4 主动端直接发 Verify（不发任何 Sidecar 帧），v5 被动端必须正常回 VerifyAck 而非等待 SidecarCatalog
    let round_id = "v4-round-1".to_string();
    v4_ch
        .send(
            &envelope::encode(&Envelope::Verify {
                round_id: round_id.clone(),
                expected_remote_fingerprint: state_fingerprint(&v5_state),
            })
            .unwrap(),
        )
        .await
        .unwrap();
    let verify_ack = envelope::decode(&v4_ch.recv().await.unwrap()).unwrap();
    assert!(
        matches!(verify_ack, Envelope::VerifyAck { ref round_id, .. } if round_id == "v4-round-1"),
        "v5 被动端必须直接回应 VerifyAck，而非插入 Sidecar 帧: {verify_ack:?}"
    );
    v4_ch
        .send(&envelope::encode(&Envelope::CommitDone).unwrap())
        .await
        .unwrap();

    let v5_res = v5_task.await.unwrap();
    assert!(matches!(v5_res, SyncResult::Completed { .. }), "{v5_res:?}");

    // 3b) v5 主动端 -> 真实 v4.0.x 被动端（验证 v5 主动端在 AttachmentData 后直接发 Verify，绝不发 SidecarCatalog）
    let v5_task_init = tokio::spawn({
        let e = v5_engine.clone();
        async move { e.run_round().await }
    });
    let mut v4_passive_ch = loop {
        if let Some(ch) = hub.incoming.lock().unwrap().pop() {
            break ch;
        }
        if v5_task_init.is_finished() {
            let r = v5_task_init.await.unwrap();
            panic!("v5 主动端未建连即返回: {r:?}");
        }
        tokio::task::yield_now().await;
    };

    let init_hello = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    assert!(matches!(init_hello, Envelope::Hello { sidecars: true, .. }));
    v4_passive_ch.send(&v4_hello_frame).await.unwrap();

    let v5_state_env2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    let v5_state2 = envelope::state_from_envelope(&v5_state_env2).unwrap();
    v4_passive_ch
        .send(&envelope::encode(&envelope::state_envelope(&v4_state).unwrap()).unwrap())
        .await
        .unwrap();

    let _v5_notes2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    let _v5_want2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    v4_passive_ch
        .send(&envelope::encode(&Envelope::Notes { notes: Vec::new() }).unwrap())
        .await
        .unwrap();

    let _v5_att_cat2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    v4_passive_ch
        .send(&envelope::encode(&Envelope::AttachmentCatalog { items: Vec::new() }).unwrap())
        .await
        .unwrap();
    let _v5_att_req2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    v4_passive_ch
        .send(
            &envelope::encode(&Envelope::AttachmentData {
                items: Vec::new(),
                remaining: 0,
            })
            .unwrap(),
        )
        .await
        .unwrap();
    v4_passive_ch
        .send(&envelope::encode(&Envelope::AttachmentRequest { paths: Vec::new() }).unwrap())
        .await
        .unwrap();
    let _v5_att_data2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();

    let after_att = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    let rid2 = match after_att {
        Envelope::Verify {
            round_id,
            expected_remote_fingerprint,
        } => {
            assert_eq!(expected_remote_fingerprint, state_fingerprint(&v4_state));
            assert_ne!(state_fingerprint(&v5_state2), 0);
            round_id
        }
        other => panic!("v5 主动端在附件后必须直接发 Verify，绝不能发 SidecarCatalog: {other:?}"),
    };
    v4_passive_ch
        .send(
            &envelope::encode(&Envelope::VerifyAck {
                round_id: rid2,
                current_fingerprint: state_fingerprint(&v4_state),
                state_json: serde_json::to_string(&v4_state).unwrap(),
            })
            .unwrap(),
        )
        .await
        .unwrap();
    let commit2 = envelope::decode(&v4_passive_ch.recv().await.unwrap()).unwrap();
    assert!(matches!(commit2, Envelope::CommitDone));
    let v5_init_res = v5_task_init.await.unwrap();
    assert!(
        matches!(v5_init_res, SyncResult::Completed { .. }),
        "{v5_init_res:?}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn e2e_split_paragraph_conflict_and_followup_divergence_never_nest_conflict_markers() {
    let hub = Arc::new(LoopbackHub::new());
    let a_store = Arc::new(MemStore::new("dev-a"));
    let b_store = Arc::new(MemStore::new("dev-b"));
    let a = make_engine("dev-a", "dev-b", a_store.clone(), hub.clone());
    let b = make_engine("dev-b", "dev-a", b_store.clone(), hub.clone());

    let base_text = "顶部\n\n- [ ]\n![](a.png)\n说明文字\n\n底部";
    a_store.local_write("bug-note", base_text);
    let _ = run_round(a.clone(), b.clone(), &hub).await;
    assert_eq!(b_store.note("bug-note").as_deref(), Some(base_text));

    // 第 1 轮：同段一边合到同行，一边加空行拆段 -> 单块冲突、无假删除、无块外重复、双端逐字节一致
    a_store.local_write("bug-note", "顶部\n\n- [ ] ![](a.png)\n说明文字\n\n底部");
    b_store.local_write("bug-note", "顶部\n\n- [ ]\n\n![](a.png)\n说明文字\n\n底部");
    let (res1_a, res1_b) = run_round(a.clone(), b.clone(), &hub).await;
    assert!(
        matches!(res1_a, SyncResult::Completed { conflicts: 1, .. }),
        "{res1_a:?}"
    );
    assert!(
        matches!(res1_b, SyncResult::Completed { conflicts: 1, .. }),
        "{res1_b:?}"
    );

    let after_round1 = a_store.note("bug-note").unwrap();
    assert_eq!(
        b_store.note("bug-note").as_deref(),
        Some(after_round1.as_str())
    );
    assert_eq!(after_round1.matches("<<<<<<<").count(), 1, "{after_round1}");
    assert_eq!(after_round1.matches(">>>>>>>").count(), 1, "{after_round1}");
    assert!(!after_round1.contains("已删除"), "{after_round1}");
    assert_eq!(
        after_round1.matches("说明文字").count(),
        2,
        "{after_round1}"
    );

    // 第 1 轮收敛后空跑一轮必须零变更
    let (idle_a, idle_b) = run_round(a.clone(), b.clone(), &hub).await;
    assert!(
        matches!(
            idle_a,
            SyncResult::Completed {
                merged: 0,
                conflicts: 0,
                ..
            }
        ),
        "{idle_a:?}"
    );
    assert!(
        matches!(
            idle_b,
            SyncResult::Completed {
                merged: 0,
                conflicts: 0,
                ..
            }
        ),
        "{idle_b:?}"
    );

    // 第 2 轮：在仍含未解决冲突标记的正文上，两端继续改同一冲突块 -> 触发防嵌套降级 LWW，绝不出现嵌套 `<<<<<<<`
    let conflict_v_a = after_round1.replace("说明文字", "说明文字-A新改");
    let conflict_v_b = after_round1.replace("说明文字", "说明文字-B新改");
    a_store.local_write("bug-note", &conflict_v_a);
    b_store.local_write("bug-note", &conflict_v_b);
    let (res2_a, res2_b) = run_round(a.clone(), b.clone(), &hub).await;
    assert!(
        matches!(res2_a, SyncResult::Completed { conflicts: 1, .. }),
        "{res2_a:?}"
    );
    assert!(
        matches!(res2_b, SyncResult::Completed { conflicts: 1, .. }),
        "{res2_b:?}"
    );

    let after_round2 = a_store.note("bug-note").unwrap();
    assert_eq!(
        b_store.note("bug-note").as_deref(),
        Some(after_round2.as_str())
    );
    assert_eq!(
        after_round2.matches("<<<<<<<").count(),
        1,
        "不得产生嵌套冲突开标记: {after_round2}"
    );
    assert_eq!(
        after_round2.matches(">>>>>>>").count(),
        1,
        "不得产生双层冲突闭标记: {after_round2}"
    );
    assert!(a_store.conflict_count() >= 2);
    assert!(b_store.conflict_count() >= 2);
}
