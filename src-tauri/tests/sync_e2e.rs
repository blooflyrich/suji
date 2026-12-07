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
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock};

use async_trait::async_trait;
use tokio::sync::mpsc;

use suji_lib::data::hash::{content_hash, sha256_hex};
use suji_lib::data::model::{AttachmentMeta, DocState, NoteSyncMeta, SyncState};
use suji_lib::data::state::{apply_local_change, mark_deleted};
use suji_lib::sync::diag::DiagLog;
use suji_lib::sync::engine::SyncEngine;
use suji_lib::sync::error::SyncError;
use suji_lib::sync::fs_store::FsSyncStore;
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
        } => {
            assert_eq!(device_id, "dev-b");
            assert!(!attachments, "旧端 Hello 缺字段时必须降级为不支持附件");
            assert!(device_name.is_empty(), "旧端 Hello 缺字段时设备名应为空串");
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
