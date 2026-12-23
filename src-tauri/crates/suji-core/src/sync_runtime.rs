//! 跨端同步运行时：把同步三层架构（data / sync / transport）以零 UI 框架依赖的方式
//! 统一提供给 Windows Tauri 桌面端与 Android 纯原生客户端。
//!
//! 调度模型（纯事件驱动 + 轻量兜底）：
//! - 对端编辑：TCP 17321 被动入站秒收；
//! - 本机编辑：`notify_local_change()` 防抖推送；
//! - 冷启动：2.5s 仅执行一次静默同步（彻底消除重复撞车）；
//! - 前台恢复 / WiFi 重连：`notify_foreground_or_network_resume()` 经冷却节流 + UDP 探针补同步；
//! - 退避重试：仅在 `Skipped` / `Aborted` / 瞬时 `Failed` 时按 `3s → 10s` 有限退避，
//!   正常一致或 `NoPeer` 时彻底静默、零刷日志、不闪同步灯；
//! - 单向防火墙兜底：可选 `fallback_poll_secs`（默认 `0` 关闭，支持 300s = 5 分钟低频兜底）。

use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use tokio::runtime::Handle as TokioHandle;
use tokio::task::JoinHandle;

use crate::sync::{
    diag::DiagLog,
    engine::SyncEngine,
    fs_store::FsSyncStore,
    model::{SyncPhase, SyncResult, SyncSettings},
};
use crate::transport::{
    discovery::{Connector, Discovery},
    lan::LanTransport,
    pairing::{
        derive_pair_psk, generate_pair_code, is_valid_pair_code, InboundKeyKind,
        MultiKeySecureChannel, PairingStore, SecureChannel, TrustedDeviceInfo,
    },
    peer::Peer,
    tcp::{TcpAcceptor, TcpConnector},
};

type Engine = SyncEngine<FsSyncStore, LanTransport>;

/// 冷启动后延迟一轮静默同步（给 UDP 发现留出 2.5s 预热时间，仅执行一次）。
const STARTUP_SYNC_DELAY_MS: u64 = 2500;
/// 切回前台（onResume）冷却节流间隔：防止反复切屏连发同步。
const FOREGROUND_RESUME_COOLDOWN: Duration = Duration::from_secs(10);
/// WiFi 重连恢复最小冷却间隔（配合发现探针预热）。
const NETWORK_RESUME_COOLDOWN: Duration = Duration::from_secs(3);
/// 前台/网络唤醒前先主动发一轮 UDP 探针，等待对端单播回包刷新在线表的预热时长。
const FOREGROUND_PROBE_WARMUP_MS: u64 = 800;
const NETWORK_PROBE_WARMUP_MS: u64 = 1500;
/// 仅在 Skipped / Aborted / 瞬时 Failed 时的退避重试阶梯（秒）：3s → 10s，之后彻底静默。
const RETRY_BACKOFF_SECS: [u64; 2] = [3, 10];
/// 可选低频兜底轮询下/上限（秒）：0 表示关闭（纯事件驱动），非 0 时夹紧至 1 分钟 ~ 1 小时。
const FALLBACK_POLL_MIN_SECS: u64 = 60;
const FALLBACK_POLL_MAX_SECS: u64 = 3600;
/// UDP 17320 / TCP 17321 端口绑定失败时的重绑退避阶梯（毫秒），之后每 15 秒持续尝试直到绑定成功或同步关闭。
const BIND_RETRY_BACKOFF_MS: [u64; 8] = [200, 500, 1000, 1000, 2000, 2000, 3000, 5000];
const BIND_RETRY_STEADY_MS: u64 = 15_000;

fn bind_retry_delay(attempt: usize) -> Duration {
    Duration::from_millis(
        BIND_RETRY_BACKOFF_MS
            .get(attempt)
            .copied()
            .unwrap_or(BIND_RETRY_STEADY_MS),
    )
}

/// 跨端事件回调接口：Tauri 端转成 `app.emit(...)`，Android JNI 端直接回调 Kotlin `SharedFlow`。
pub trait SyncEventSink: Send + Sync + 'static {
    fn emit(&self, event: &str, payload: &str);
}

/// 空白事件回调（供测试或无需 UI 通知的场景使用）。
pub struct NoopEventSink;
impl SyncEventSink for NoopEventSink {
    fn emit(&self, _event: &str, _payload: &str) {}
}

/// 同步设置持久化结构（写入 sync/sync-settings.json）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PersistedSyncSettings {
    pub enabled: bool,
    pub debounce_ms: u64,
    /// 低频兜底轮询间隔（秒）：0 = 关闭（纯事件驱动），300 = 每 5 分钟兜底一次。
    #[serde(default)]
    pub fallback_poll_secs: u64,
    #[serde(default)]
    pub trusted_pair_code_set: bool,
    /// 用户自定义的本机设备显示名（为空时自动读取系统主机名或 Android 机型名）。
    #[serde(default)]
    pub device_name: Option<String>,
}

/// 静默模式最近一次上报给 UI 的宏观状态分类（用于状态去重，彻底消除重复 `no_peer`/零变更刷事件）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SilentStatusKind {
    OnlineSynced,
    NoPeer,
    NotTrusted,
    Disabled,
    Error,
}

fn normalize_fallback_poll_secs(secs: u64) -> u64 {
    if secs == 0 {
        0
    } else {
        secs.clamp(FALLBACK_POLL_MIN_SECS, FALLBACK_POLL_MAX_SECS)
    }
}

fn abort_slot(slot: &Arc<Mutex<Option<JoinHandle<()>>>>) {
    if let Ok(mut guard) = slot.lock() {
        if let Some(handle) = guard.take() {
            handle.abort();
        }
    }
}

async fn abort_and_await_slot(slot: &Arc<Mutex<Option<JoinHandle<()>>>>) {
    let handle = slot.lock().ok().and_then(|mut guard| guard.take());
    if let Some(handle) = handle {
        handle.abort();
        let _ = handle.await;
    }
}

fn status_kind_of(result: &SyncResult) -> Option<SilentStatusKind> {
    match result {
        SyncResult::Completed { .. } | SyncResult::UpToDate => Some(SilentStatusKind::OnlineSynced),
        SyncResult::NoPeer => Some(SilentStatusKind::NoPeer),
        SyncResult::NotTrusted { .. } => Some(SilentStatusKind::NotTrusted),
        SyncResult::Disabled => Some(SilentStatusKind::Disabled),
        SyncResult::Failed { .. } => Some(SilentStatusKind::Error),
        SyncResult::Skipped { .. } | SyncResult::Aborted { .. } => None,
    }
}

/// 判断静默轮次（含被动入站）是否需要向 UI 推送 `sync-progress`：
/// - 发生实际数据同步或首次配对：必推；
/// - 最终失败：必推（清红点或展示错误）；
/// - 零变更一致 / `NoPeer` / `NotTrusted`：仅在宏观状态切换时静默推一次，重复相同状态彻底静默；
/// - `Skipped` / `Aborted` / `Disabled`：静默忽略，不刷状态也不闪灯。
fn should_emit_silent_progress(
    result: &SyncResult,
    force_notify: bool,
    last_kind: &mut Option<SilentStatusKind>,
) -> bool {
    if force_notify || result.has_effective_changes() {
        if let Some(k) = status_kind_of(result) {
            *last_kind = Some(k);
        }
        return true;
    }
    match result {
        SyncResult::Failed { .. } => {
            *last_kind = Some(SilentStatusKind::Error);
            true
        }
        SyncResult::Completed { .. }
        | SyncResult::UpToDate
        | SyncResult::NoPeer
        | SyncResult::NotTrusted { .. } => {
            let next = status_kind_of(result);
            if *last_kind != next {
                *last_kind = next;
                true
            } else {
                false
            }
        }
        SyncResult::Disabled | SyncResult::Skipped { .. } | SyncResult::Aborted { .. } => false,
    }
}

fn detect_default_device_name(sync_dir: &std::path::Path) -> String {
    if let Ok(raw) = std::fs::read_to_string(sync_dir.join("local-device-model.txt")) {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            return trimmed.chars().take(48).collect();
        }
    }
    for key in ["COMPUTERNAME", "HOSTNAME"] {
        if let Ok(val) = std::env::var(key) {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                return trimmed.chars().take(48).collect();
            }
        }
    }
    #[cfg(target_os = "android")]
    {
        "Android 手机".to_string()
    }
    #[cfg(target_os = "windows")]
    {
        "Windows 电脑".to_string()
    }
    #[cfg(target_os = "macos")]
    {
        "Mac 电脑".to_string()
    }
    #[cfg(not(any(target_os = "android", target_os = "windows", target_os = "macos")))]
    {
        "素记设备".to_string()
    }
}

/// 跨端同步运行时：持有引擎、设置、诊断日志与 acceptor，管理事件驱动后台任务。
pub struct SyncRuntime {
    engine: Arc<Engine>,
    settings: Arc<RwLock<SyncSettings>>,
    pairings: PairingStore,
    transport: Arc<LanTransport>,
    diag: DiagLog,
    settings_path: std::path::PathBuf,
    sync_dir: std::path::PathBuf,
    custom_device_name: Arc<RwLock<Option<String>>>,
    accept_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    discovery_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    startup_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    last_change: Arc<Mutex<Option<Instant>>>,
    debounce_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    retry_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    fallback_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    last_auto_sync_at: Arc<Mutex<Option<Instant>>>,
    last_reported_kind: Arc<Mutex<Option<SilentStatusKind>>>,
    pending_pair: Arc<Mutex<Option<(String, Instant)>>>,
    sink: Arc<dyn SyncEventSink>,
    rt: TokioHandle,
}

impl SyncRuntime {
    pub fn new(sink: Arc<dyn SyncEventSink>, rt: TokioHandle) -> Result<Self, String> {
        let store = crate::services::notes::default_store()
            .map_err(|e| format!("无法获取笔记存储: {e}"))?;
        let data_dir = store.data_dir().to_path_buf();
        let sync_dir = data_dir.join("sync");
        std::fs::create_dir_all(&sync_dir).map_err(|e| e.to_string())?;

        let state_store = crate::data::state::SyncStateStore::new(sync_dir.join("state.json"));
        let device_id = state_store.device_id().map_err(|e| e.to_string())?;

        let pairings = PairingStore::new(sync_dir.join("pairing.json"));
        let settings_path = sync_dir.join("sync-settings.json");
        let (settings, custom_name) = load_settings(&settings_path);
        let effective_device_name = custom_name
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .map(|s| s.trim().to_string())
            .unwrap_or_else(|| detect_default_device_name(&sync_dir));
        let custom_device_name = Arc::new(RwLock::new(custom_name));

        const TCP_PORT: u16 = 17321;
        let transport = Arc::new(
            LanTransport::new(device_id.clone(), TCP_PORT, Some(pairings.clone()))
                .with_peer_hints(sync_dir.join("peer_hints.json")),
        );

        let diag = DiagLog::new(Some(sync_dir.join("diagnostics.log")));

        if pairings.psk().is_some()
            && (pairings.has_legacy_invalid_trust() || !pairings.is_auto_paired())
        {
            match pairings.reset() {
                Ok(()) => diag.log(
                    SyncPhase::Connect,
                    "info",
                    "检测到旧版配对码凭据，已自动切换到局域网自动连接（无需配对码）",
                ),
                Err(e) => diag.log(
                    SyncPhase::Connect,
                    "warn",
                    format!("清除旧配对记录失败: {e}"),
                ),
            }
        }

        let sink_for_store = sink.clone();
        let data_store = Arc::new(
            FsSyncStore::new(data_dir.clone(), store.config_dir().to_path_buf()).with_on_change(
                Arc::new(move || {
                    sink_for_store.emit("notes-changed", "");
                }),
            ),
        );
        let engine = Arc::new(
            SyncEngine::new(
                data_store,
                transport.clone(),
                Some(pairings.clone()),
                diag.clone(),
                settings.clone(),
                device_id.clone(),
            )
            .with_device_name(effective_device_name),
        );

        Ok(Self {
            engine,
            settings,
            pairings,
            transport,
            diag,
            settings_path,
            sync_dir,
            custom_device_name,
            accept_task: Arc::new(Mutex::new(None)),
            discovery_task: Arc::new(Mutex::new(None)),
            startup_task: Arc::new(Mutex::new(None)),
            last_change: Arc::new(Mutex::new(None)),
            debounce_task: Arc::new(Mutex::new(None)),
            retry_task: Arc::new(Mutex::new(None)),
            fallback_task: Arc::new(Mutex::new(None)),
            last_auto_sync_at: Arc::new(Mutex::new(None)),
            last_reported_kind: Arc::new(Mutex::new(None)),
            pending_pair: Arc::new(Mutex::new(None)),
            sink,
            rt,
        })
    }

    pub fn start(&self) {
        let enabled = self.settings.read().map(|s| s.enabled).unwrap_or(true);
        if enabled {
            self.start_runtime();
        }
    }

    fn start_runtime(&self) {
        abort_slot(&self.startup_task);
        abort_slot(&self.discovery_task);
        abort_slot(&self.debounce_task);
        abort_slot(&self.retry_task);
        abort_slot(&self.fallback_task);
        abort_slot(&self.accept_task);

        // 冷启动即刻记录时间戳，防止 Android 首个 onResume 在 2.5s 冷启动同步前撞车
        if let Ok(mut guard) = self.last_auto_sync_at.lock() {
            *guard = Some(Instant::now());
        }

        let transport = self.transport.clone();
        let diag = self.diag.clone();
        let discovery_ctx = self.silent_ctx();
        let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
        let discovery_handle = self.rt.spawn(async move {
            let first_err = transport.start().err();
            let _ = ready_tx.send(());
            if let Some(e) = first_err {
                diag.log(
                    SyncPhase::Connect,
                    "error",
                    format!("启动发现失败: {e}（将在后台自动重试绑定端口）"),
                );
                let mut attempt = 0usize;
                loop {
                    tokio::time::sleep(bind_retry_delay(attempt)).await;
                    attempt = attempt.saturating_add(1);
                    let enabled = discovery_ctx
                        .settings
                        .read()
                        .map(|s| s.enabled)
                        .unwrap_or(false);
                    if !enabled || transport.is_running() {
                        break;
                    }
                    if transport.start().is_ok() {
                        diag.log(SyncPhase::Connect, "info", "UDP 发现端口重绑恢复成功");
                        transport.probe_once().await;
                        tokio::time::sleep(Duration::from_millis(NETWORK_PROBE_WARMUP_MS)).await;
                        if discovery_ctx.is_active_and_paired() {
                            discovery_ctx.touch_auto_sync();
                            run_silent_round_with_backoff(&discovery_ctx).await;
                        }
                        break;
                    }
                }
            }
        });
        if let Ok(mut slot) = self.discovery_task.lock() {
            *slot = Some(discovery_handle);
        }

        let engine = self.engine.clone();
        let accept_transport = self.transport.clone();
        let pairings = self.pairings.clone();
        let diag = self.diag.clone();
        let accept_settings = self.settings.clone();
        let accept_task = self.accept_task.clone();
        let pending_pair = self.pending_pair.clone();
        let accept_sink = self.sink.clone();
        let accept_last_sync = self.last_auto_sync_at.clone();
        let accept_last_kind = self.last_reported_kind.clone();

        let fb_ctx = self.silent_ctx();
        let fallback_task = self.fallback_task.clone();
        let startup_ctx = self.silent_ctx();
        let rt_clone = self.rt.clone();

        let handle = self.rt.spawn(async move {
            let _ = ready_rx.await;
            spawn_accept_loop(
                engine,
                accept_transport,
                pairings,
                accept_settings,
                pending_pair,
                diag,
                accept_sink,
                accept_last_sync,
                accept_last_kind,
                accept_task,
                &rt_clone,
            );
            spawn_fallback_sync(fb_ctx, fallback_task, &rt_clone);

            // 冷启动仅保留一次 2.5s 静默同步，彻底告别旧版 14.5s 死循环与启动撞车
            tokio::time::sleep(Duration::from_millis(STARTUP_SYNC_DELAY_MS)).await;
            if startup_ctx.is_active_and_paired() {
                startup_ctx.touch_auto_sync();
                run_silent_round_with_backoff(&startup_ctx).await;
            }
        });
        if let Ok(mut slot) = self.startup_task.lock() {
            *slot = Some(handle);
        }
    }

    fn silent_ctx(&self) -> SilentSyncContext {
        SilentSyncContext {
            engine: self.engine.clone(),
            settings: self.settings.clone(),
            pairings: self.pairings.clone(),
            last_auto_sync_at: self.last_auto_sync_at.clone(),
            last_reported_kind: self.last_reported_kind.clone(),
            sink: self.sink.clone(),
        }
    }

    /// 手动触发一轮同步（点击「立即同步」）：始终输出详细诊断日志、闪动同步灯并回报结果。
    pub async fn trigger(&self) -> SyncResult {
        abort_slot(&self.retry_task);
        if let Ok(mut guard) = self.last_auto_sync_at.lock() {
            *guard = Some(Instant::now());
        }
        let enabled = self.settings.read().map(|s| s.enabled).unwrap_or(false);
        if enabled && !self.transport.is_running() {
            match self.transport.start() {
                Ok(()) => {
                    self.diag.log(
                        SyncPhase::Connect,
                        "info",
                        "手动同步前自动重绑 UDP 发现成功",
                    );
                    self.transport.probe_once().await;
                    tokio::time::sleep(Duration::from_millis(FOREGROUND_PROBE_WARMUP_MS)).await;
                }
                Err(e) => {
                    self.diag.log(
                        SyncPhase::Connect,
                        "warn",
                        format!("手动同步前重绑 UDP 发现失败: {e}"),
                    );
                }
            }
        }
        self.sink.emit("sync-started", "");
        let result = self.engine.run_round().await;
        if let Ok(mut guard) = self.last_reported_kind.lock() {
            if let Some(kind) = status_kind_of(&result) {
                *guard = Some(kind);
            }
        }
        if self.engine.take_peer_names_dirty() {
            self.sink.emit("sync-peers-changed", "");
        }
        self.sink.emit(
            "sync-progress",
            &serde_json::to_string(&result).unwrap_or_default(),
        );
        result
    }

    /// 本机笔记/分类/附件变更后触发防抖静默推送（未开启同步或未配对时直接零开销返回）。
    pub fn notify_local_change(&self) {
        let enabled = self.settings.read().map(|s| s.enabled).unwrap_or(false);
        if !enabled || !self.is_paired() {
            return;
        }
        let debounce_ms = self.settings.read().map(|s| s.debounce_ms).unwrap_or(1500);
        abort_slot(&self.debounce_task);
        abort_slot(&self.retry_task);
        if let Ok(mut guard) = self.last_change.lock() {
            *guard = Some(Instant::now());
        }
        let ctx = self.silent_ctx();
        let handle = self.rt.spawn(async move {
            tokio::time::sleep(Duration::from_millis(debounce_ms)).await;
            if ctx.is_active_and_paired() {
                ctx.touch_auto_sync();
                run_silent_round_with_backoff(&ctx).await;
            }
        });
        if let Ok(mut guard) = self.debounce_task.lock() {
            *guard = Some(handle);
        }
    }

    /// 切回前台（Android `onResume`）或 WiFi 恢复重连时触发带冷却的静默补同步，
    /// 先发一轮 UDP 发现探针唤醒对端缓存，解决息屏/断网期间漏推。
    /// 返回 `true` 表示本次已安排补同步，`false` 表示处于冷却/未启用/未配对而静默跳过。
    pub fn notify_foreground_or_network_resume(&self, reason: &str) -> bool {
        let enabled = self.settings.read().map(|s| s.enabled).unwrap_or(false);
        if !enabled || !self.is_paired() {
            return false;
        }
        let is_network = matches!(reason, "wifi_recovered" | "network");
        let cooldown = if is_network {
            NETWORK_RESUME_COOLDOWN
        } else {
            FOREGROUND_RESUME_COOLDOWN
        };
        let now = Instant::now();
        if let Ok(mut guard) = self.last_auto_sync_at.lock() {
            if let Some(prev) = *guard {
                if now.saturating_duration_since(prev) < cooldown {
                    return false;
                }
            }
            *guard = Some(now);
        }

        abort_slot(&self.retry_task);
        let transport = self.transport.clone();
        let diag = self.diag.clone();
        let ctx = self.silent_ctx();
        let warmup_ms = if is_network {
            NETWORK_PROBE_WARMUP_MS
        } else {
            FOREGROUND_PROBE_WARMUP_MS
        };
        let handle = self.rt.spawn(async move {
            if !transport.is_running() && transport.start().is_ok() {
                diag.log(
                    SyncPhase::Connect,
                    "info",
                    "前台/网络恢复时自动重绑 UDP 发现成功",
                );
            }
            transport.probe_once().await;
            tokio::time::sleep(Duration::from_millis(warmup_ms)).await;
            if ctx.is_active_and_paired() {
                ctx.touch_auto_sync();
                run_silent_round_with_backoff(&ctx).await;
            }
        });
        if let Ok(mut guard) = self.retry_task.lock() {
            *guard = Some(handle);
        }
        true
    }

    /// 停止所有后台同步任务并关闭 UDP 发现（非阻塞触发）。
    pub fn stop(&self) {
        self.stop_loops();
    }

    /// 确定性关闭同步运行时：中止并等待所有后台任务退出、释放 UDP 17320 与 TCP 17321 端口。
    pub async fn shutdown(&self) {
        abort_and_await_slot(&self.startup_task).await;
        abort_and_await_slot(&self.discovery_task).await;
        abort_and_await_slot(&self.debounce_task).await;
        abort_and_await_slot(&self.retry_task).await;
        abort_and_await_slot(&self.fallback_task).await;
        abort_and_await_slot(&self.accept_task).await;
        self.transport.stop().await;
    }

    fn stop_loops(&self) {
        abort_slot(&self.startup_task);
        abort_slot(&self.discovery_task);
        abort_slot(&self.debounce_task);
        abort_slot(&self.retry_task);
        abort_slot(&self.fallback_task);
        abort_slot(&self.accept_task);
        let transport = self.transport.clone();
        self.rt.spawn(async move {
            transport.stop().await;
        });
    }

    pub fn set_enabled(&self, enabled: bool) -> Result<(), String> {
        let was_enabled = {
            let mut s = self.settings.write().map_err(|e| e.to_string())?;
            let prev = s.enabled;
            s.enabled = enabled;
            prev
        };
        save_settings(
            &self.settings_path,
            &self.settings,
            &self.custom_device_name,
        )?;
        if enabled && !was_enabled {
            self.start_runtime();
        } else if !enabled && was_enabled {
            self.stop_loops();
            if let Ok(mut guard) = self.last_reported_kind.lock() {
                *guard = Some(SilentStatusKind::Disabled);
            }
            self.diag.log(
                SyncPhase::Idle,
                "info",
                "同步总开关已关闭，停止所有局域网收发",
            );
        }
        Ok(())
    }

    pub fn get_settings(&self) -> SyncSettings {
        self.settings.read().map(|s| s.clone()).unwrap_or_default()
    }

    pub fn update_debounce(&self, ms: u64) -> Result<(), String> {
        {
            let mut s = self.settings.write().map_err(|e| e.to_string())?;
            s.debounce_ms = ms;
        }
        save_settings(
            &self.settings_path,
            &self.settings,
            &self.custom_device_name,
        )
    }

    /// 设置低频兜底轮询间隔（秒）：`0` 关闭（默认纯事件驱动），非 `0` 夹紧到 `60..=3600` 秒（推荐 `300` = 5 分钟）。
    pub fn update_fallback_poll_secs(&self, secs: u64) -> Result<u64, String> {
        let normalized = normalize_fallback_poll_secs(secs);
        let enabled = {
            let mut s = self.settings.write().map_err(|e| e.to_string())?;
            s.fallback_poll_secs = normalized;
            s.enabled
        };
        save_settings(
            &self.settings_path,
            &self.settings,
            &self.custom_device_name,
        )?;
        if enabled {
            spawn_fallback_sync(self.silent_ctx(), self.fallback_task.clone(), &self.rt);
        } else {
            abort_slot(&self.fallback_task);
        }
        if normalized == 0 {
            self.diag.log(
                SyncPhase::Idle,
                "info",
                "已切换为纯事件驱动同步（关闭定时低频兜底）",
            );
        } else {
            self.diag.log(
                SyncPhase::Idle,
                "info",
                format!("已开启低频兜底同步（每 {normalized} 秒静默检查一次）"),
            );
        }
        Ok(normalized)
    }

    pub fn generate_code(&self) -> String {
        let code = generate_pair_code();
        if let Ok(mut slot) = self.pending_pair.lock() {
            *slot = Some((code.clone(), Instant::now() + Duration::from_secs(180)));
        }
        self.diag.log(
            SyncPhase::Connect,
            "info",
            "已生成 6 位配对码（3 分钟内有效），等待另一台设备输入配对",
        );
        code
    }

    pub async fn pair(&self, code: &str, _peer_id: Option<&str>) -> Result<String, String> {
        let trimmed = code.trim();
        if !is_valid_pair_code(trimmed) {
            return Err("请输入另一台设备生成的 6 位数字配对码".into());
        }
        let local_id = self
            .engine
            .settings_local_id_blocking()
            .map_err(|e| e.to_string())?;

        let mut last_err = String::from(
            "未发现对端设备：请确认两台设备都在同一 WiFi、已开启同步，且另一台设备已点击「生成配对码」",
        );
        for attempt in 0..3 {
            let peers = self.transport.discover().await.map_err(|e| e.to_string())?;
            let candidates: Vec<Peer> = peers
                .into_iter()
                .filter(|p| p.device_id != local_id && !p.device_id.is_empty())
                .collect();

            if !candidates.is_empty() {
                for peer in candidates {
                    let tcp = TcpConnector {
                        local_device_id: local_id.clone(),
                    };
                    let raw = match tokio::time::timeout(
                        Duration::from_secs(5),
                        Connector::connect(&tcp, &peer),
                    )
                    .await
                    {
                        Ok(Ok(ch)) => ch,
                        _ => continue,
                    };
                    let pair_psk = derive_pair_psk(trimmed, &local_id, &peer.device_id);
                    let mut secure = SecureChannel::wrap(raw, pair_psk, peer.device_id.clone());
                    let res = self.engine.run_round_on_channel(&mut secure, &peer).await;
                    match res {
                        SyncResult::Completed { .. } | SyncResult::UpToDate => {
                            self.pairings
                                .auto_pair(&local_id, &peer.device_id)
                                .map_err(|e| e.to_string())?;
                            if let Some((pid, pname)) = self.engine.take_last_hello_peer_name() {
                                if pid == peer.device_id {
                                    let _ = self.pairings.record_peer_name(&pid, &pname);
                                }
                            }
                            if let Ok(mut g) = self.last_auto_sync_at.lock() {
                                *g = Some(Instant::now());
                            }
                            if let Ok(mut g) = self.last_reported_kind.lock() {
                                *g = Some(SilentStatusKind::OnlineSynced);
                            }
                            self.diag.log(
                                SyncPhase::Connect,
                                "info",
                                format!(
                                    "配对成功：已永久信任设备 {}，并完成首轮同步",
                                    peer.device_id
                                ),
                            );
                            self.sink.emit("sync-peers-changed", "");
                            self.sink.emit(
                                "sync-progress",
                                &serde_json::to_string(&res).unwrap_or_default(),
                            );
                            return Ok(peer.device_id);
                        }
                        _ => {
                            last_err =
                                "配对码不匹配或对方未开启配对：请核对另一台设备上的 6 位配对码（3 分钟有效）"
                                    .into();
                        }
                    }
                }
            }
            if attempt < 2 {
                tokio::time::sleep(Duration::from_millis(1200)).await;
            }
        }
        Err(last_err)
    }

    pub fn untrust_device(&self, peer_id: &str) -> Result<(), String> {
        self.pairings
            .untrust_device(peer_id)
            .map_err(|e| e.to_string())?;
        self.diag.log(
            SyncPhase::Connect,
            "info",
            format!("已移出信任设备 {peer_id}"),
        );
        self.sink.emit("sync-peers-changed", "");
        Ok(())
    }

    pub fn is_paired(&self) -> bool {
        !self.pairings.trusted_devices().is_empty()
    }

    pub fn trusted_devices(&self) -> Vec<String> {
        self.pairings.trusted_devices()
    }

    pub fn trusted_device_infos(&self) -> Vec<TrustedDeviceInfo> {
        self.pairings.trusted_device_infos()
    }

    pub fn rename_peer(&self, peer_id: &str, alias: &str) -> Result<(), String> {
        self.pairings
            .set_peer_alias(peer_id, alias)
            .map_err(|e| e.to_string())?;
        self.sink.emit("sync-peers-changed", "");
        Ok(())
    }

    pub fn recent_logs(&self, n: usize) -> Vec<crate::sync::diag::DiagEntry> {
        self.diag.recent(n)
    }

    pub fn device_id(&self) -> String {
        self.engine.settings_local_id_blocking().unwrap_or_default()
    }

    pub fn device_name(&self) -> String {
        self.engine.local_device_name()
    }

    pub fn set_device_name(&self, name: &str) -> Result<String, String> {
        let trimmed: String = name.trim().chars().take(48).collect();
        let next_custom = if trimmed.is_empty() {
            None
        } else {
            Some(trimmed)
        };
        let resolved = next_custom
            .clone()
            .unwrap_or_else(|| detect_default_device_name(&self.sync_dir));
        if let Ok(mut guard) = self.custom_device_name.write() {
            *guard = next_custom;
        }
        self.engine.set_local_device_name(resolved.clone());
        save_settings(
            &self.settings_path,
            &self.settings,
            &self.custom_device_name,
        )?;
        self.sink.emit("sync-peers-changed", "");
        Ok(resolved)
    }
}

#[derive(Clone)]
struct SilentSyncContext {
    engine: Arc<Engine>,
    settings: Arc<RwLock<SyncSettings>>,
    pairings: PairingStore,
    last_auto_sync_at: Arc<Mutex<Option<Instant>>>,
    last_reported_kind: Arc<Mutex<Option<SilentStatusKind>>>,
    sink: Arc<dyn SyncEventSink>,
}

impl SilentSyncContext {
    fn is_active_and_paired(&self) -> bool {
        let enabled = self.settings.read().map(|s| s.enabled).unwrap_or(false);
        enabled && !self.pairings.trusted_devices().is_empty()
    }

    fn touch_auto_sync(&self) {
        if let Ok(mut guard) = self.last_auto_sync_at.lock() {
            *guard = Some(Instant::now());
        }
    }

    fn emit_if_needed(&self, result: &SyncResult, force_notify: bool) {
        let should_emit = self
            .last_reported_kind
            .lock()
            .map(|mut last| should_emit_silent_progress(result, force_notify, &mut last))
            .unwrap_or(force_notify);
        if should_emit {
            self.sink.emit(
                "sync-progress",
                &serde_json::to_string(result).unwrap_or_default(),
            );
        }
    }
}

/// 静默执行一轮自动同步：
/// - 绝不发送 `sync-started`（顶栏同步指示灯全程不闪烁）；
/// - 仅在 `Skipped` / `Aborted` / 瞬时 `Failed` 时按 `3s → 10s` 有限退避重试；
/// - 正常一致或 `NoPeer` 立即停止并彻底静默。
async fn run_silent_round_with_backoff(ctx: &SilentSyncContext) {
    let mut result = ctx.engine.run_round_quiet().await;
    if result.should_backoff_retry() {
        for delay_secs in RETRY_BACKOFF_SECS {
            tokio::time::sleep(Duration::from_secs(delay_secs)).await;
            if !ctx.is_active_and_paired() {
                return;
            }
            ctx.touch_auto_sync();
            result = ctx.engine.run_round_quiet().await;
            if !result.should_backoff_retry() {
                break;
            }
        }
    }
    if ctx.engine.take_peer_names_dirty() {
        ctx.sink.emit("sync-peers-changed", "");
    }
    ctx.emit_if_needed(&result, false);
}

/// 可选低频兜底任务（默认 `fallback_poll_secs == 0` 不启动任何定时器，彻底省电安静）。
fn spawn_fallback_sync(
    ctx: SilentSyncContext,
    task_slot: Arc<Mutex<Option<JoinHandle<()>>>>,
    rt: &TokioHandle,
) {
    abort_slot(&task_slot);
    let interval_secs = ctx
        .settings
        .read()
        .map(|s| normalize_fallback_poll_secs(s.fallback_poll_secs))
        .unwrap_or(0);
    if interval_secs == 0 {
        return;
    }
    let handle = rt.spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(interval_secs)).await;
            let (enabled, cur_secs) = ctx
                .settings
                .read()
                .map(|s| {
                    (
                        s.enabled,
                        normalize_fallback_poll_secs(s.fallback_poll_secs),
                    )
                })
                .unwrap_or((false, 0));
            if !enabled || cur_secs != interval_secs {
                break;
            }
            if ctx.is_active_and_paired() {
                ctx.touch_auto_sync();
                run_silent_round_with_backoff(&ctx).await;
            }
        }
    });
    if let Ok(mut slot) = task_slot.lock() {
        *slot = Some(handle);
    }
}

#[allow(clippy::too_many_arguments)]
fn spawn_accept_loop(
    engine: Arc<Engine>,
    transport: Arc<LanTransport>,
    pairings: PairingStore,
    settings: Arc<RwLock<SyncSettings>>,
    pending_pair: Arc<Mutex<Option<(String, Instant)>>>,
    diag: DiagLog,
    sink: Arc<dyn SyncEventSink>,
    last_auto_sync_at: Arc<Mutex<Option<Instant>>>,
    last_reported_kind: Arc<Mutex<Option<SilentStatusKind>>>,
    accept_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    rt: &TokioHandle,
) {
    abort_slot(&accept_task);
    let handle = rt.spawn(async move {
        let local_id = engine.settings_local_id_blocking().unwrap_or_default();
        let mut attempt = 0usize;
        let acceptor = loop {
            let enabled = settings.read().map(|s| s.enabled).unwrap_or(false);
            if !enabled {
                return;
            }
            match TcpAcceptor::bind(17321).await {
                Ok(a) => {
                    if attempt > 0 {
                        diag.log(SyncPhase::Connect, "info", "TCP 17321 监听重绑恢复成功");
                    }
                    break a;
                }
                Err(e) => {
                    if attempt == 0 {
                        diag.log(
                            SyncPhase::Connect,
                            "error",
                            format!("TCP 监听失败: {e}（将在后台自动重试绑定端口）"),
                        );
                    }
                    tokio::time::sleep(bind_retry_delay(attempt)).await;
                    attempt = attempt.saturating_add(1);
                }
            }
        };
        loop {
            let (channel, addr) = match acceptor.accept().await {
                Ok(v) => v,
                Err(_) => break,
            };
            let expected_peer = String::new();
            let hinted_peer = transport.peer_id_by_ip(addr.ip());

            let mut tagged_keys: Vec<(InboundKeyKind, [u8; 32])> = pairings
                .trusted_candidate_psks(&local_id, hinted_peer.as_deref())
                .into_iter()
                .map(|k| (InboundKeyKind::Trusted, k))
                .collect();

            let active_code: Option<String> = pending_pair.lock().ok().and_then(|mut guard| {
                if let Some((code, exp)) = guard.as_ref() {
                    if Instant::now() <= *exp {
                        return Some(code.clone());
                    }
                    *guard = None;
                }
                None
            });
            if let Some(code) = active_code {
                let mut pair_peer_ids = Vec::new();
                if let Some(id) = hinted_peer.as_ref() {
                    if id != &local_id {
                        pair_peer_ids.push(id.clone());
                    }
                }
                if let Ok(peers) = transport.discover().await {
                    for p in peers {
                        if p.device_id != local_id
                            && !p.device_id.is_empty()
                            && !pair_peer_ids.contains(&p.device_id)
                        {
                            pair_peer_ids.push(p.device_id);
                        }
                    }
                }
                for cand_id in pair_peer_ids {
                    let pair_psk = derive_pair_psk(&code, &local_id, &cand_id);
                    tagged_keys.push((InboundKeyKind::PairCode(cand_id), pair_psk));
                }
            }

            if tagged_keys.is_empty() {
                diag.log(
                    SyncPhase::Connect,
                    "warn",
                    format!("拒绝来自 {addr} 的未配对入站连接（本机无已配对设备且未开启配对码）"),
                );
                continue;
            }

            let paired_slot = Arc::new(Mutex::new(None));
            let mut secure =
                MultiKeySecureChannel::wrap_tagged(channel, tagged_keys, Some(paired_slot.clone()));
            let result = engine
                .serve_incoming_checked(&mut secure, &expected_peer, Some(paired_slot.clone()))
                .await;

            if let Ok(mut guard) = last_auto_sync_at.lock() {
                *guard = Some(Instant::now());
            }

            let paired_new = paired_slot.lock().ok().and_then(|g| g.clone()).is_some();
            if paired_new {
                if let Ok(mut guard) = pending_pair.lock() {
                    *guard = None;
                }
            }
            if paired_new || engine.take_peer_names_dirty() {
                sink.emit("sync-peers-changed", "");
            }

            let should_emit = last_reported_kind
                .lock()
                .map(|mut last| should_emit_silent_progress(&result, paired_new, &mut last))
                .unwrap_or(paired_new);
            if should_emit {
                sink.emit(
                    "sync-progress",
                    &serde_json::to_string(&result).unwrap_or_default(),
                );
            }

            // 仅在实际变更、首次配对或非正常一致结束时落盘入站摘要，零变更探测彻底静默
            if paired_new
                || result.has_effective_changes()
                || !matches!(result, SyncResult::Completed { .. } | SyncResult::UpToDate)
            {
                diag.log(
                    SyncPhase::Cleanup,
                    "info",
                    format!("入站会话({addr})结束: {result:?}"),
                );
            }
        }
    });
    if let Ok(mut slot) = accept_task.lock() {
        *slot = Some(handle);
    }
}

fn load_settings(path: &std::path::Path) -> (Arc<RwLock<SyncSettings>>, Option<String>) {
    let loaded = std::fs::read(path)
        .ok()
        .and_then(|b| serde_json::from_slice::<PersistedSyncSettings>(&b).ok());
    let (settings, custom_name) = match loaded {
        Some(p) => (
            SyncSettings {
                enabled: p.enabled,
                debounce_ms: p.debounce_ms,
                fallback_poll_secs: normalize_fallback_poll_secs(p.fallback_poll_secs),
                pair_code: None,
            },
            p.device_name
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty()),
        ),
        None => (SyncSettings::default(), None),
    };
    (Arc::new(RwLock::new(settings)), custom_name)
}

fn save_settings(
    path: &std::path::Path,
    settings: &Arc<RwLock<SyncSettings>>,
    custom_device_name: &Arc<RwLock<Option<String>>>,
) -> Result<(), String> {
    let s = settings.read().map_err(|e| e.to_string())?;
    let device_name = custom_device_name.read().ok().and_then(|g| g.clone());
    let persisted = PersistedSyncSettings {
        enabled: s.enabled,
        debounce_ms: s.debounce_ms,
        fallback_poll_secs: normalize_fallback_poll_secs(s.fallback_poll_secs),
        trusted_pair_code_set: s.pair_code.is_some(),
        device_name,
    };
    let bytes = serde_json::to_vec_pretty(&persisted).map_err(|e| e.to_string())?;
    std::fs::write(path, bytes).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fallback_poll_secs_normalizes_off_and_clamps_bounds() {
        assert_eq!(normalize_fallback_poll_secs(0), 0);
        assert_eq!(normalize_fallback_poll_secs(15), 60);
        assert_eq!(normalize_fallback_poll_secs(300), 300);
        assert_eq!(normalize_fallback_poll_secs(7200), 3600);
    }

    #[test]
    fn persisted_settings_stays_backward_compatible_without_fallback_field() {
        let legacy: PersistedSyncSettings = serde_json::from_str(
            r#"{"enabled":true,"debounceMs":1500,"trustedPairCodeSet":false}"#,
        )
        .unwrap();
        assert!(legacy.enabled);
        assert_eq!(legacy.debounce_ms, 1500);
        assert_eq!(legacy.fallback_poll_secs, 0);
    }

    #[test]
    fn silent_progress_deduplicates_idle_results_and_always_emits_real_changes() {
        let mut last = None;
        let noop = SyncResult::Completed {
            pushed: 0,
            pulled: 0,
            merged: 0,
            conflicts: 0,
            attachments_pulled: 0,
            attachments_pushed: 0,
        };
        let pushed = SyncResult::Completed {
            pushed: 2,
            pulled: 0,
            merged: 0,
            conflicts: 0,
            attachments_pulled: 0,
            attachments_pushed: 0,
        };
        let failed = SyncResult::Failed {
            phase: SyncPhase::Connect,
            reason: "timeout".into(),
        };

        // 首次 NoPeer 上报一次，后续连续 NoPeer 彻底静默
        assert!(should_emit_silent_progress(
            &SyncResult::NoPeer,
            false,
            &mut last
        ));
        assert!(!should_emit_silent_progress(
            &SyncResult::NoPeer,
            false,
            &mut last
        ));

        // 恢复在线并一致时上报一次，后续连续零变更一致彻底静默
        assert!(should_emit_silent_progress(&noop, false, &mut last));
        assert!(!should_emit_silent_progress(&noop, false, &mut last));
        assert!(!should_emit_silent_progress(
            &SyncResult::UpToDate,
            false,
            &mut last
        ));

        // 只要发生实际数据同步，必推 UI 更新最近同步摘要
        assert!(should_emit_silent_progress(&pushed, false, &mut last));
        assert!(should_emit_silent_progress(&pushed, false, &mut last));

        // Skipped / Aborted 退避中间态绝不骚扰 UI
        assert!(!should_emit_silent_progress(
            &SyncResult::Skipped {
                reason: "busy".into()
            },
            false,
            &mut last
        ));
        assert!(!should_emit_silent_progress(
            &SyncResult::Aborted {
                reason: "guard".into()
            },
            false,
            &mut last
        ));

        // 最终失败会上报错误，且下一次静默恢复在线一致时自动清错
        assert!(should_emit_silent_progress(&failed, false, &mut last));
        assert!(should_emit_silent_progress(&noop, false, &mut last));
        assert!(!should_emit_silent_progress(&noop, false, &mut last));
    }

    #[test]
    fn bind_retry_delay_follows_backoff_and_caps_at_steady_interval() {
        assert_eq!(bind_retry_delay(0), Duration::from_millis(200));
        assert_eq!(bind_retry_delay(1), Duration::from_millis(500));
        assert_eq!(bind_retry_delay(7), Duration::from_millis(5000));
        assert_eq!(
            bind_retry_delay(8),
            Duration::from_millis(BIND_RETRY_STEADY_MS)
        );
        assert_eq!(
            bind_retry_delay(99),
            Duration::from_millis(BIND_RETRY_STEADY_MS)
        );
    }
}
