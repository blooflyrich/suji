//! 桌面端 Loopback Streamable HTTP MCP 服务（`127.0.0.1:<port>/mcp`）。
//!
//! 安全边界：
//! - 严格仅监听 `Ipv4Addr::LOCALHOST`（`127.0.0.1`），默认 `17325`（冲突顺延至 `17335`）；
//! - 强校验 `Host`（仅允许本机回环 + 实际绑定端口）与 `Origin`（拒绝非本机浏览器来源，防 DNS Rebinding / CSRF）；
//! - 强校验 `Authorization: Bearer <token>`（常量时间比对，拒绝未授权访问并写入审计日志）；
//! - 所有变更经由 `McpService`（前置快照 + `PolicyGate`）执行后立即回调宿主通知 UI/同步/OCR。

use std::{
    net::{Ipv4Addr, SocketAddr, TcpListener as StdTcpListener},
    path::PathBuf,
    sync::{Arc, Condvar, Mutex},
    time::Duration,
};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use suji_core::{
    app_log,
    mcp::{
        build_client_config_bundle, constant_time_eq, jsonrpc_error, load_mcp_config,
        read_runtime_info, remove_runtime_info, remove_runtime_info_if_pid_matches,
        resolve_companion_mcp_binary, write_runtime_info, McpAuditEntry, McpAuditLog,
        McpClientConfigBundle, McpConfig, McpMode, McpMutation, McpService, SujiDataLockGuard,
        MCP_PORT_FALLBACK_OFFSET, MCP_PROTOCOL_VERSION,
    },
    services::notes::{default_store, AppError, NoteStore},
};
use tauri::AppHandle;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
    sync::watch,
    time::timeout,
};

const MAX_HEADER_BYTES: usize = 16 * 1024;
const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;
const IO_TIMEOUT: Duration = Duration::from_secs(10);
const DATA_LOCK_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpStatus {
    pub enabled: bool,
    pub running: bool,
    pub mode: McpMode,
    pub allow_masked: bool,
    pub configured_port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_port: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub endpoint: Option<String>,
    pub protocol_version: String,
    pub mcp_binary_path: String,
    pub mcp_binary_exists: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
}

#[derive(Clone)]
pub enum StoreProvider {
    Default,
    Fixed(NoteStore),
}

impl StoreProvider {
    pub fn resolve(&self) -> Result<NoteStore, AppError> {
        match self {
            Self::Default => default_store(),
            Self::Fixed(store) => Ok(store.clone()),
        }
    }

    pub fn config_dir(&self) -> Result<PathBuf, AppError> {
        Ok(self.resolve()?.config_dir().to_path_buf())
    }
}

pub type MutationCallback = Arc<dyn Fn(McpMutation) + Send + Sync + 'static>;

#[derive(Clone)]
struct ServerState {
    provider: StoreProvider,
    config: Arc<Mutex<McpConfig>>,
    write_lock: Arc<Mutex<()>>,
    bound_port: u16,
    on_mutation: Option<MutationCallback>,
}

struct ListenerDropSignal(Arc<(Mutex<bool>, Condvar)>);

impl Drop for ListenerDropSignal {
    fn drop(&mut self) {
        let (lock, cvar) = &*self.0;
        if let Ok(mut done) = lock.lock() {
            *done = true;
        }
        cvar.notify_all();
    }
}

pub struct McpHttpServerHandle {
    pub port: u16,
    pub endpoint: String,
    config_dir: PathBuf,
    pid: u32,
    config: Arc<Mutex<McpConfig>>,
    shutdown_tx: watch::Sender<bool>,
    done_signal: Arc<(Mutex<bool>, Condvar)>,
    task: Mutex<Option<tokio::task::JoinHandle<()>>>,
}

impl McpHttpServerHandle {
    pub fn is_running(&self) -> bool {
        let not_done = self
            .done_signal
            .0
            .lock()
            .map(|done| !*done)
            .unwrap_or(false);
        let task_alive = self
            .task
            .lock()
            .map(|guard| guard.as_ref().is_some_and(|h| !h.is_finished()))
            .unwrap_or(false);
        not_done && task_alive
    }

    pub fn update_config(&self, mut next: McpConfig) -> Result<(), AppError> {
        if next.token.trim().is_empty() {
            return Err(AppError::new(
                "missingMcpToken",
                "启动 MCP HTTP 服务前必须具备有效的 Bearer Token",
            ));
        }
        next.port = self.port;
        if let Ok(mut guard) = self.config.lock() {
            *guard = next;
        } else {
            return Err(AppError::new("lock", "MCP 配置锁中毒"));
        }
        if read_runtime_info(&self.config_dir).is_none() {
            let _ = write_runtime_info(&self.config_dir, self.port)?;
        }
        Ok(())
    }

    fn wait_until_listener_dropped(&self, wait_limit: Duration) -> bool {
        let (lock, cvar) = &*self.done_signal;
        let Ok(guard) = lock.lock() else {
            return false;
        };
        if *guard {
            return true;
        }
        let Ok((after, _)) = cvar.wait_timeout_while(guard, wait_limit, |done| !*done) else {
            return false;
        };
        *after
    }

    pub fn stop(&self) {
        let _ = self.shutdown_tx.send(true);
        let finished_gracefully = self.wait_until_listener_dropped(Duration::from_millis(500));
        if !finished_gracefully {
            if let Ok(mut guard) = self.task.lock() {
                if let Some(handle) = guard.take() {
                    handle.abort();
                }
            }
            let _ = self.wait_until_listener_dropped(Duration::from_millis(500));
        } else if let Ok(mut guard) = self.task.lock() {
            let _ = guard.take();
        }
        remove_runtime_info_if_pid_matches(&self.config_dir, self.pid);
    }
}

impl Drop for McpHttpServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub struct McpHttpServer;

impl McpHttpServer {
    pub fn start_default(
        config: McpConfig,
        runtime_handle: tokio::runtime::Handle,
        on_mutation: Option<MutationCallback>,
    ) -> Result<McpHttpServerHandle, AppError> {
        Self::start_with_provider(StoreProvider::Default, config, runtime_handle, on_mutation)
    }

    pub fn start_with_store(
        store: NoteStore,
        config: McpConfig,
        runtime_handle: tokio::runtime::Handle,
        on_mutation: Option<MutationCallback>,
    ) -> Result<McpHttpServerHandle, AppError> {
        Self::start_with_provider(
            StoreProvider::Fixed(store),
            config,
            runtime_handle,
            on_mutation,
        )
    }

    pub fn start_with_provider(
        provider: StoreProvider,
        mut config: McpConfig,
        runtime_handle: tokio::runtime::Handle,
        on_mutation: Option<MutationCallback>,
    ) -> Result<McpHttpServerHandle, AppError> {
        if config.token.trim().is_empty() {
            return Err(AppError::new(
                "missingMcpToken",
                "启动 MCP HTTP 服务前必须具备有效的 Bearer Token",
            ));
        }

        let config_dir = provider.config_dir()?;
        let (std_listener, bound_port) = bind_loopback_port(config.port)?;
        std_listener.set_nonblocking(true)?;
        let _guard = runtime_handle.enter();
        let listener = TcpListener::from_std(std_listener)?;
        config.port = bound_port;

        let info = write_runtime_info(&config_dir, bound_port)?;
        let endpoint = info.endpoint.clone();
        let pid = info.pid;

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let shared_config = Arc::new(Mutex::new(config));
        let done_signal = Arc::new((Mutex::new(false), Condvar::new()));
        let done_signal_task = done_signal.clone();
        let state = ServerState {
            provider,
            config: shared_config.clone(),
            write_lock: Arc::new(Mutex::new(())),
            bound_port,
            on_mutation,
        };

        let task = runtime_handle.spawn(async move {
            // 声明顺序决定析构顺序：先 drop(listener) 释放 OS 端口，再 drop(_drop_signal) 唤醒 Condvar。
            let _drop_signal = ListenerDropSignal(done_signal_task);
            let listener = listener;
            loop {
                tokio::select! {
                    biased;
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    accepted = listener.accept() => {
                        match accepted {
                            Ok((stream, _peer)) => {
                                let conn_state = state.clone();
                                tokio::spawn(async move {
                                    let _ = handle_connection(stream, conn_state).await;
                                });
                            }
                            Err(err) => {
                                app_log::log("warn", format!("MCP HTTP accept 失败: {err}"));
                                tokio::time::sleep(Duration::from_millis(50)).await;
                            }
                        }
                    }
                }
            }
            drop(listener);
        });

        Ok(McpHttpServerHandle {
            port: bound_port,
            endpoint,
            config_dir,
            pid,
            config: shared_config,
            shutdown_tx,
            done_signal,
            task: Mutex::new(Some(task)),
        })
    }
}

fn bind_loopback_port(preferred_port: u16) -> Result<(StdTcpListener, u16), AppError> {
    if preferred_port == 0 {
        let listener = StdTcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))?;
        let port = listener.local_addr()?.port();
        return Ok((listener, port));
    }

    let mut last_err: Option<std::io::Error> = None;
    for offset in 0..=MCP_PORT_FALLBACK_OFFSET {
        let Some(candidate) = preferred_port.checked_add(offset) else {
            break;
        };
        match StdTcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, candidate))) {
            Ok(listener) => return Ok((listener, candidate)),
            Err(err) => last_err = Some(err),
        }
    }

    Err(AppError::new(
        "mcpBindFailed",
        format!(
            "无法在 127.0.0.1:{preferred_port}..={} 绑定本地 MCP 服务: {}",
            preferred_port.saturating_add(MCP_PORT_FALLBACK_OFFSET),
            last_err
                .map(|e| e.to_string())
                .unwrap_or_else(|| "port unavailable".to_string())
        ),
    ))
}

struct ParsedHeaders {
    method: String,
    path: String,
    hosts: Vec<String>,
    origins: Vec<String>,
    authorization: Option<String>,
    client_actor: Option<String>,
    content_length: Option<usize>,
    chunked: bool,
    expect_continue: bool,
    connection_close: bool,
}

async fn handle_connection(stream: TcpStream, state: ServerState) -> Result<(), AppError> {
    let (read_half, mut write_half) = stream.into_split();
    let mut reader = BufReader::new(read_half);

    loop {
        let headers = match timeout(IO_TIMEOUT, read_http_headers(&mut reader)).await {
            Ok(Ok(Some(h))) => h,
            Ok(Ok(None)) => return Ok(()),
            Ok(Err(HeaderReadError::TooLarge)) => {
                write_http_response(
                    &mut write_half,
                    431,
                    "Request Header Fields Too Large",
                    &[("Connection", "close")],
                    b"Request header too large",
                )
                .await;
                return Ok(());
            }
            Ok(Err(HeaderReadError::BadRequest)) => {
                write_http_response(
                    &mut write_half,
                    400,
                    "Bad Request",
                    &[("Connection", "close")],
                    b"Malformed HTTP request",
                )
                .await;
                return Ok(());
            }
            Ok(Err(HeaderReadError::Io)) | Err(_) => return Ok(()),
        };

        let close_after = headers.connection_close;
        let conn_hdr = if close_after { "close" } else { "keep-alive" };

        let normalized_path = headers.path.split('?').next().unwrap_or(&headers.path);
        if normalized_path != "/mcp" && normalized_path != "/mcp/" {
            drain_or_close(&mut reader, &headers, true).await;
            write_http_response(
                &mut write_half,
                404,
                "Not Found",
                &[("Connection", "close"), ("X-Suji-Mcp", "1")],
                b"Not Found",
            )
            .await;
            return Ok(());
        }

        // 1. 强校验 Host（必须唯一且精确等于本机回环地址与实际绑定端口，防 DNS Rebinding）
        if !validate_hosts(&headers.hosts, state.bound_port) {
            record_denied_audit(&state.provider, "http_host", "rejected invalid Host header");
            write_http_response(
                &mut write_half,
                403,
                "Forbidden",
                &[("Connection", "close"), ("X-Suji-Mcp", "1")],
                b"Forbidden: invalid Host header",
            )
            .await;
            return Ok(());
        }

        // 2. 强校验 Origin（若存在则仅允许本机 loopback http(s) 来源，彻底阻断浏览器跨站访问）
        if !validate_origins(&headers.origins) {
            record_denied_audit(
                &state.provider,
                "http_origin",
                "rejected non-loopback Origin header",
            );
            write_http_response(
                &mut write_half,
                403,
                "Forbidden",
                &[("Connection", "close"), ("X-Suji-Mcp", "1")],
                b"Forbidden: invalid Origin header",
            )
            .await;
            return Ok(());
        }

        // 3. 方法检查（OPTIONS 不给浏览器发 CORS 放行头）
        if headers.method.eq_ignore_ascii_case("OPTIONS")
            || headers.method.eq_ignore_ascii_case("GET")
        {
            write_http_response(
                &mut write_half,
                405,
                "Method Not Allowed",
                &[
                    ("Connection", "close"),
                    ("Allow", "POST, DELETE"),
                    ("X-Suji-Mcp", "1"),
                ],
                b"Method Not Allowed",
            )
            .await;
            return Ok(());
        }
        if !headers.method.eq_ignore_ascii_case("POST")
            && !headers.method.eq_ignore_ascii_case("DELETE")
        {
            write_http_response(
                &mut write_half,
                405,
                "Method Not Allowed",
                &[
                    ("Connection", "close"),
                    ("Allow", "POST, DELETE"),
                    ("X-Suji-Mcp", "1"),
                ],
                b"Method Not Allowed",
            )
            .await;
            return Ok(());
        }

        // 4. Bearer Token 常量时间鉴权（仅在 Host/Origin 合法后检查，避免跳过防护）
        let expected_token = state
            .config
            .lock()
            .map(|g| g.token.clone())
            .unwrap_or_default();
        if !verify_bearer_token(headers.authorization.as_deref(), &expected_token) {
            record_denied_audit(
                &state.provider,
                "http_auth",
                "missing or invalid Bearer token",
            );
            write_http_response(
                &mut write_half,
                401,
                "Unauthorized",
                &[
                    ("Connection", "close"),
                    ("WWW-Authenticate", "Bearer realm=\"suji-mcp\""),
                    ("X-Suji-Mcp", "1"),
                ],
                b"Unauthorized",
            )
            .await;
            return Ok(());
        }

        if headers.method.eq_ignore_ascii_case("DELETE") {
            write_http_response(
                &mut write_half,
                204,
                "No Content",
                &[("Connection", conn_hdr), ("X-Suji-Mcp", "1")],
                b"",
            )
            .await;
            if close_after {
                return Ok(());
            }
            continue;
        }

        if headers.expect_continue {
            let _ = write_half.write_all(b"HTTP/1.1 100 Continue\r\n\r\n").await;
            let _ = write_half.flush().await;
        }

        let body = match timeout(IO_TIMEOUT, read_http_body(&mut reader, &headers)).await {
            Ok(Ok(bytes)) => bytes,
            Ok(Err(BodyReadError::TooLarge)) => {
                write_http_response(
                    &mut write_half,
                    413,
                    "Payload Too Large",
                    &[("Connection", "close"), ("X-Suji-Mcp", "1")],
                    b"Payload Too Large",
                )
                .await;
                return Ok(());
            }
            Ok(Err(BodyReadError::BadRequest)) => {
                write_http_response(
                    &mut write_half,
                    400,
                    "Bad Request",
                    &[("Connection", "close"), ("X-Suji-Mcp", "1")],
                    b"Malformed HTTP body",
                )
                .await;
                return Ok(());
            }
            Ok(Err(BodyReadError::Io)) | Err(_) => return Ok(()),
        };

        let parsed_json: Value = match serde_json::from_slice(&body) {
            Ok(v) => v,
            Err(err) => {
                let err_body = serde_json::to_vec(&jsonrpc_error(
                    Value::Null,
                    -32700,
                    format!("Parse error: {err}"),
                    None,
                ))
                .unwrap_or_default();
                write_http_response(
                    &mut write_half,
                    400,
                    "Bad Request",
                    &[
                        ("Connection", conn_hdr),
                        ("Content-Type", "application/json; charset=utf-8"),
                        ("X-Suji-Mcp", "1"),
                        ("Cache-Control", "no-store"),
                    ],
                    &err_body,
                )
                .await;
                if close_after {
                    return Ok(());
                }
                continue;
            }
        };

        let actor = headers
            .client_actor
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("mcp:http")
            .to_string();

        let state_clone = state.clone();
        let dispatch_res = tokio::task::spawn_blocking(move || {
            let _process_guard = state_clone
                .write_lock
                .lock()
                .map_err(|_| AppError::new("lock", "MCP 服务写锁中毒"))?;
            let store = state_clone.provider.resolve()?;
            let _file_lock = SujiDataLockGuard::acquire(store.data_dir(), DATA_LOCK_TIMEOUT)?;
            let mut latest_cfg = load_mcp_config(store.config_dir())?;
            // 以当前内存中宿主已启用的配置为准（若测试直接注入内存 config 且未写 mcp.json）
            if let Ok(mem_cfg) = state_clone.config.lock() {
                if !mcp_config_exists(store.config_dir()) {
                    latest_cfg = mem_cfg.clone();
                } else {
                    latest_cfg.port = mem_cfg.port;
                }
            }
            let out = McpService::handle_jsonrpc_value(&store, &latest_cfg, &actor, parsed_json);
            Ok::<_, AppError>(out)
        })
        .await;

        let dispatch = match dispatch_res {
            Ok(Ok(res)) => res,
            Ok(Err(err)) => {
                let err_body = serde_json::to_vec(&jsonrpc_error(
                    Value::Null,
                    -32603,
                    err.message,
                    Some(serde_json::json!({ "code": err.code })),
                ))
                .unwrap_or_default();
                write_http_response(
                    &mut write_half,
                    500,
                    "Internal Server Error",
                    &[
                        ("Connection", "close"),
                        ("Content-Type", "application/json; charset=utf-8"),
                        ("X-Suji-Mcp", "1"),
                    ],
                    &err_body,
                )
                .await;
                return Ok(());
            }
            Err(join_err) => {
                let err_body = serde_json::to_vec(&jsonrpc_error(
                    Value::Null,
                    -32603,
                    format!("Task join error: {join_err}"),
                    None,
                ))
                .unwrap_or_default();
                write_http_response(
                    &mut write_half,
                    500,
                    "Internal Server Error",
                    &[
                        ("Connection", "close"),
                        ("Content-Type", "application/json; charset=utf-8"),
                        ("X-Suji-Mcp", "1"),
                    ],
                    &err_body,
                )
                .await;
                return Ok(());
            }
        };

        if let Some(mutation) = dispatch.mutation {
            if let Some(cb) = &state.on_mutation {
                cb(mutation);
            }
        }

        match dispatch.response {
            None => {
                write_http_response(
                    &mut write_half,
                    202,
                    "Accepted",
                    &[
                        ("Connection", conn_hdr),
                        ("X-Suji-Mcp", "1"),
                        ("Cache-Control", "no-store"),
                    ],
                    b"",
                )
                .await;
            }
            Some(resp_json) => {
                let resp_bytes = serde_json::to_vec(&resp_json).unwrap_or_default();
                write_http_response(
                    &mut write_half,
                    200,
                    "OK",
                    &[
                        ("Connection", conn_hdr),
                        ("Content-Type", "application/json; charset=utf-8"),
                        ("X-Suji-Mcp", "1"),
                        ("Cache-Control", "no-store"),
                    ],
                    &resp_bytes,
                )
                .await;
            }
        }

        if close_after {
            return Ok(());
        }
    }
}

fn mcp_config_exists(config_dir: &std::path::Path) -> bool {
    suji_core::mcp::mcp_config_path(config_dir).is_file()
}

fn record_denied_audit(provider: &StoreProvider, tool: &str, summary: &str) {
    if let Ok(store) = provider.resolve() {
        let log = McpAuditLog::from_data_dir(store.data_dir());
        let entry =
            McpAuditEntry::new(tool, "denied", "http", false, summary).with_error_code(tool);
        let _ = log.append(&entry);
    }
}

async fn drain_or_close(
    _reader: &mut BufReader<tokio::net::tcp::OwnedReadHalf>,
    _headers: &ParsedHeaders,
    _close: bool,
) {
    // 非 /mcp 路径或违规请求一律立刻写响应并关闭连接，避免读入无用 body。
}

enum HeaderReadError {
    TooLarge,
    BadRequest,
    Io,
}

async fn read_http_headers(
    reader: &mut BufReader<tokio::net::tcp::OwnedReadHalf>,
) -> Result<Option<ParsedHeaders>, HeaderReadError> {
    let mut lines: Vec<String> = Vec::new();
    let mut total_bytes = 0usize;

    loop {
        let mut line = String::new();
        let read = reader
            .read_line(&mut line)
            .await
            .map_err(|_| HeaderReadError::Io)?;
        if read == 0 {
            if lines.is_empty() {
                return Ok(None);
            }
            return Err(HeaderReadError::BadRequest);
        }
        total_bytes += read;
        if total_bytes > MAX_HEADER_BYTES {
            return Err(HeaderReadError::TooLarge);
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            if lines.is_empty() {
                continue;
            }
            break;
        }
        lines.push(trimmed.to_string());
    }

    let request_line = lines.first().ok_or(HeaderReadError::BadRequest)?;
    let mut parts = request_line.split_whitespace();
    let method = parts.next().ok_or(HeaderReadError::BadRequest)?.to_string();
    let path = parts.next().ok_or(HeaderReadError::BadRequest)?.to_string();
    let version = parts.next().ok_or(HeaderReadError::BadRequest)?;
    if !version.starts_with("HTTP/1.") {
        return Err(HeaderReadError::BadRequest);
    }

    let mut hosts = Vec::new();
    let mut origins = Vec::new();
    let mut authorization = None;
    let mut client_actor = None;
    let mut content_length = None;
    let mut chunked = false;
    let mut expect_continue = false;
    let mut connection_close = version == "HTTP/1.0";

    for header_line in lines.iter().skip(1) {
        let Some((name, val)) = header_line.split_once(':') else {
            return Err(HeaderReadError::BadRequest);
        };
        let name_lower = name.trim().to_ascii_lowercase();
        let val_trimmed = val.trim();
        match name_lower.as_str() {
            "host" => hosts.push(val_trimmed.to_string()),
            "origin" => origins.push(val_trimmed.to_string()),
            "authorization" => authorization = Some(val_trimmed.to_string()),
            "x-suji-mcp-client" => client_actor = Some(val_trimmed.to_string()),
            "content-length" => {
                let parsed = val_trimmed
                    .parse::<usize>()
                    .map_err(|_| HeaderReadError::BadRequest)?;
                content_length = Some(parsed);
            }
            "transfer-encoding" => {
                if val_trimmed.to_ascii_lowercase().contains("chunked") {
                    chunked = true;
                }
            }
            "expect" => {
                if val_trimmed.eq_ignore_ascii_case("100-continue") {
                    expect_continue = true;
                }
            }
            "connection" => {
                let lower = val_trimmed.to_ascii_lowercase();
                if lower.contains("close") {
                    connection_close = true;
                } else if lower.contains("keep-alive") {
                    connection_close = false;
                }
            }
            _ => {}
        }
    }

    Ok(Some(ParsedHeaders {
        method,
        path,
        hosts,
        origins,
        authorization,
        client_actor,
        content_length,
        chunked,
        expect_continue,
        connection_close,
    }))
}

enum BodyReadError {
    TooLarge,
    BadRequest,
    Io,
}

async fn read_http_body(
    reader: &mut BufReader<tokio::net::tcp::OwnedReadHalf>,
    headers: &ParsedHeaders,
) -> Result<Vec<u8>, BodyReadError> {
    if headers.chunked {
        let mut out = Vec::new();
        loop {
            let mut size_line = String::new();
            let n = reader
                .read_line(&mut size_line)
                .await
                .map_err(|_| BodyReadError::Io)?;
            if n == 0 {
                return Err(BodyReadError::BadRequest);
            }
            let size_hex = size_line
                .trim_end_matches(['\r', '\n'])
                .split(';')
                .next()
                .unwrap_or("")
                .trim();
            let chunk_len =
                usize::from_str_radix(size_hex, 16).map_err(|_| BodyReadError::BadRequest)?;
            if chunk_len == 0 {
                loop {
                    let mut trailer = String::new();
                    let tn = reader
                        .read_line(&mut trailer)
                        .await
                        .map_err(|_| BodyReadError::Io)?;
                    if tn == 0 || trailer.trim_end_matches(['\r', '\n']).is_empty() {
                        break;
                    }
                }
                return Ok(out);
            }
            if out.len().saturating_add(chunk_len) > MAX_BODY_BYTES {
                return Err(BodyReadError::TooLarge);
            }
            let mut chunk = vec![0u8; chunk_len];
            reader
                .read_exact(&mut chunk)
                .await
                .map_err(|_| BodyReadError::Io)?;
            out.extend_from_slice(&chunk);

            let mut crlf = [0u8; 2];
            reader
                .read_exact(&mut crlf)
                .await
                .map_err(|_| BodyReadError::Io)?;
            if &crlf != b"\r\n" {
                return Err(BodyReadError::BadRequest);
            }
        }
    }

    let len = headers.content_length.unwrap_or(0);
    if len > MAX_BODY_BYTES {
        return Err(BodyReadError::TooLarge);
    }
    if len == 0 {
        return Ok(Vec::new());
    }
    let mut buf = vec![0u8; len];
    reader
        .read_exact(&mut buf)
        .await
        .map_err(|_| BodyReadError::Io)?;
    Ok(buf)
}

async fn write_http_response(
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    status: u16,
    reason: &str,
    headers: &[(&str, &str)],
    body: &[u8],
) {
    let mut head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Length: {}\r\n",
        body.len()
    );
    for (k, v) in headers {
        head.push_str(k);
        head.push_str(": ");
        head.push_str(v);
        head.push_str("\r\n");
    }
    head.push_str("\r\n");
    let _ = writer.write_all(head.as_bytes()).await;
    if !body.is_empty() {
        let _ = writer.write_all(body).await;
    }
    let _ = writer.flush().await;
}

/// 严格校验 HTTP `Host` 头，防止 DNS Rebinding 攻击。
pub fn validate_hosts(hosts: &[String], bound_port: u16) -> bool {
    if hosts.len() != 1 {
        return false;
    }
    validate_loopback_host(&hosts[0], bound_port)
}

pub fn validate_loopback_host(raw: &str, bound_port: u16) -> bool {
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.is_empty()
        || trimmed.contains('@')
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains(char::is_whitespace)
    {
        return false;
    }
    let expected_v4 = format!("127.0.0.1:{bound_port}");
    let expected_lh = format!("localhost:{bound_port}");
    let expected_v6 = format!("[::1]:{bound_port}");
    if trimmed == expected_v4 || trimmed == expected_lh || trimmed == expected_v6 {
        return true;
    }
    if bound_port == 80 && (trimmed == "127.0.0.1" || trimmed == "localhost" || trimmed == "[::1]")
    {
        return true;
    }
    false
}

/// 严格校验 HTTP `Origin` 头：允许省略，若存在则必须为本机 loopback `http(s)` 来源。
pub fn validate_origins(origins: &[String]) -> bool {
    if origins.is_empty() {
        return true;
    }
    if origins.len() > 1 {
        return false;
    }
    validate_loopback_origin(&origins[0])
}

pub fn validate_loopback_origin(raw: &str) -> bool {
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.is_empty() || trimmed == "null" {
        return false;
    }
    let rest = if let Some(r) = trimmed.strip_prefix("http://") {
        r
    } else if let Some(r) = trimmed.strip_prefix("https://") {
        r
    } else {
        return false;
    };
    if rest.is_empty()
        || rest.contains('/')
        || rest.contains('?')
        || rest.contains('#')
        || rest.contains('@')
        || rest.contains(char::is_whitespace)
    {
        return false;
    }

    if let Some(after_v6) = rest.strip_prefix("[::1]") {
        if after_v6.is_empty() {
            return true;
        }
        return after_v6
            .strip_prefix(':')
            .is_some_and(|p| !p.is_empty() && p.parse::<u16>().is_ok());
    }

    let (host, port_opt) = match rest.split_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (rest, None),
    };
    if host != "127.0.0.1" && host != "localhost" {
        return false;
    }
    match port_opt {
        None => true,
        Some(p) => !p.is_empty() && p.parse::<u16>().is_ok(),
    }
}

pub fn verify_bearer_token(auth_header: Option<&str>, expected_token: &str) -> bool {
    let expected = expected_token.trim();
    if expected.is_empty() {
        return false;
    }
    let Some(raw) = auth_header else {
        return false;
    };
    let trimmed = raw.trim();
    if trimmed.len() < 7 {
        return false;
    }
    let (scheme, token) = trimmed.split_at(7);
    if !scheme.eq_ignore_ascii_case("bearer ") {
        return false;
    }
    constant_time_eq(token.trim().as_bytes(), expected.as_bytes())
}

// ==================== Tauri 桌面宿主运行时管理 ====================

#[derive(Default)]
struct McpRuntimeInner {
    config: McpConfig,
    handle: Option<McpHttpServerHandle>,
    last_error: Option<String>,
}

#[derive(Clone, Default)]
pub struct McpHttpRuntime {
    inner: Arc<Mutex<McpRuntimeInner>>,
    lifecycle_lock: Arc<Mutex<()>>,
}

impl McpHttpRuntime {
    pub fn new() -> Self {
        Self::default()
    }

    fn make_mutation_callback(app: AppHandle) -> MutationCallback {
        Arc::new(move |mutation: McpMutation| {
            crate::emit_notes_changed(&app, None, mutation.note_id, mutation.updated_at);
            crate::notify_sync_of_local_change(&app);
            crate::notify_ocr_worker(&app);
        })
    }

    pub fn start(&self, app: AppHandle) {
        let Ok(store) = default_store() else {
            return;
        };
        let config = match load_mcp_config(store.config_dir()) {
            Ok(c) => c,
            Err(err) => {
                if let Ok(mut guard) = self.inner.lock() {
                    guard.last_error = Some(err.to_string());
                }
                return;
            }
        };

        if !config.enabled {
            remove_runtime_info(store.config_dir());
            if let Ok(mut guard) = self.inner.lock() {
                guard.config = config;
                guard.last_error = None;
            }
            return;
        }

        if let Err(err) = self.reload(&app, config) {
            app_log::log("warn", format!("启动本地 MCP HTTP 服务失败: {err}"));
        }
    }

    pub fn reload(&self, app: &AppHandle, config: McpConfig) -> Result<McpStatus, AppError> {
        let _lifecycle_guard = self
            .lifecycle_lock
            .lock()
            .map_err(|_| AppError::new("lock", "MCP 生命周期锁中毒"))?;

        // 端口未变且运行中：原地更新内存配置与运行态，避免释放重绑导致的端口漂移与短暂断连。
        if config.enabled {
            if let Ok(mut guard) = self.inner.lock() {
                let can_update_in_place = guard
                    .handle
                    .as_ref()
                    .is_some_and(|h| h.is_running() && h.port == config.port);
                if can_update_in_place {
                    if let Some(handle) = guard.handle.as_ref() {
                        handle.update_config(config.clone())?;
                    }
                    guard.config = config;
                    guard.last_error = None;
                    drop(guard);
                    return Ok(self.status());
                }
            }
        }

        // 需要停启、更换端口或从顺延端口尝试回归首选端口时：取出旧句柄并释放 inner 锁后再同步等待释放端口。
        let old_handle = if let Ok(mut guard) = self.inner.lock() {
            let old = guard.handle.take();
            guard.config = config.clone();
            guard.last_error = None;
            old
        } else {
            return Err(AppError::new("lock", "MCP 运行时状态锁中毒"));
        };
        if let Some(old) = old_handle {
            old.stop();
        }

        if !config.enabled {
            if let Ok(store) = default_store() {
                remove_runtime_info(store.config_dir());
            }
            return Ok(self.status());
        }

        let rt_handle = tauri::async_runtime::handle().inner().clone();
        let cb = Self::make_mutation_callback(app.clone());
        match McpHttpServer::start_default(config.clone(), rt_handle, Some(cb)) {
            Ok(handle) => {
                if let Ok(mut guard) = self.inner.lock() {
                    guard.config = config;
                    guard.handle = Some(handle);
                    guard.last_error = None;
                }
                Ok(self.status())
            }
            Err(err) => {
                if let Ok(mut guard) = self.inner.lock() {
                    guard.last_error = Some(err.message.clone());
                }
                Err(err)
            }
        }
    }

    pub fn stop(&self) {
        let _lifecycle_guard = self.lifecycle_lock.lock();
        let old_handle = if let Ok(mut guard) = self.inner.lock() {
            guard.handle.take()
        } else {
            None
        };
        if let Some(handle) = old_handle {
            handle.stop();
        }
        if let Ok(store) = default_store() {
            remove_runtime_info(store.config_dir());
        }
    }

    pub fn status(&self) -> McpStatus {
        let bin_path = resolve_companion_mcp_binary();
        let bin_exists = bin_path.is_file();
        let bin_str = bin_path.to_string_lossy().to_string();

        let disk_cfg = default_store()
            .and_then(|s| load_mcp_config(s.config_dir()))
            .ok();

        if let Ok(guard) = self.inner.lock() {
            let cfg = disk_cfg.as_ref().unwrap_or(&guard.config);
            let active_port = guard.handle.as_ref().map(|h| h.port);
            let endpoint = guard.handle.as_ref().map(|h| h.endpoint.clone());
            return McpStatus {
                enabled: cfg.enabled,
                running: guard.handle.is_some(),
                mode: cfg.mode,
                allow_masked: cfg.allow_masked,
                configured_port: cfg.port,
                active_port,
                endpoint,
                protocol_version: MCP_PROTOCOL_VERSION.to_string(),
                mcp_binary_path: bin_str,
                mcp_binary_exists: bin_exists,
                last_error: guard.last_error.clone(),
            };
        }

        let cfg = disk_cfg.unwrap_or_default();
        McpStatus {
            enabled: cfg.enabled,
            running: false,
            mode: cfg.mode,
            allow_masked: cfg.allow_masked,
            configured_port: cfg.port,
            active_port: None,
            endpoint: None,
            protocol_version: MCP_PROTOCOL_VERSION.to_string(),
            mcp_binary_path: bin_str,
            mcp_binary_exists: bin_exists,
            last_error: None,
        }
    }

    pub fn client_config_bundle(&self) -> Result<McpClientConfigBundle, AppError> {
        let store = default_store()?;
        let cfg = load_mcp_config(store.config_dir())?;
        let active_port = self
            .inner
            .lock()
            .ok()
            .and_then(|g| g.handle.as_ref().map(|h| h.port));
        Ok(build_client_config_bundle(&cfg, active_port, None))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_and_origin_validation_blocks_dns_rebinding() {
        assert!(validate_hosts(&["127.0.0.1:17325".into()], 17325));
        assert!(validate_hosts(&["localhost:17325".into()], 17325));
        assert!(validate_hosts(&["[::1]:17325".into()], 17325));

        assert!(!validate_hosts(&[], 17325));
        assert!(!validate_hosts(
            &["127.0.0.1:17325".into(), "localhost:17325".into()],
            17325
        ));
        assert!(!validate_hosts(&["evil.com:17325".into()], 17325));
        assert!(!validate_hosts(&["127.0.0.1:17326".into()], 17325));
        assert!(!validate_hosts(&["127.0.0.1.evil.com:17325".into()], 17325));
        assert!(!validate_hosts(&["0.0.0.0:17325".into()], 17325));

        assert!(validate_origins(&[]));
        assert!(validate_origins(&["http://127.0.0.1:1420".into()]));
        assert!(validate_origins(&["http://localhost:5173".into()]));
        assert!(validate_origins(&["https://[::1]:3000".into()]));

        assert!(!validate_origins(&["null".into()]));
        assert!(!validate_origins(&["https://evil.com".into()]));
        assert!(!validate_origins(&["http://127.0.0.1.evil.com".into()]));
        assert!(!validate_origins(&["http://user@127.0.0.1".into()]));
        assert!(!validate_origins(&["http://127.0.0.1/path".into()]));
        assert!(!validate_origins(&[
            "http://localhost:1420".into(),
            "http://localhost:1420".into()
        ]));
    }
}
