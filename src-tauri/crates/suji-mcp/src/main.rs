//! Suji 独立纯控制台 MCP stdio 桥接器（`suji-mcp.exe`）。
//!
//! 设计要点：
//! - 绝不声明 `#![windows_subsystem = "windows"]`，确保 Windows stdio 管道与 CLI 输出稳定可靠；
//! - 绝不依赖 `tauri` 或 `tauri_plugin_single_instance`，允许任意 AI 客户端拉起并发连接；
//! - 优先读取 `config_dir/mcp-runtime.json` 桥接至运行中的桌面宿主 `127.0.0.1:<port>/mcp`；
//! - 若宿主未启动（或运行态文件陈旧），持有 `data_dir/sync/.suji.lock` 排他锁后直连 `suji-core::mcp` 执行并刷新索引。

use std::{
    env,
    io::{self, BufRead, BufReader, Read, Write},
    net::{Ipv4Addr, SocketAddr, TcpStream},
    time::Duration,
};

use serde_json::Value;
use suji_core::{
    mcp::{jsonrpc_error, load_mcp_config, read_runtime_info, McpService, SujiDataLockGuard},
    search::flush_index,
    services::notes::default_store,
};

const HTTP_CONNECT_TIMEOUT: Duration = Duration::from_millis(400);
const HTTP_IO_TIMEOUT: Duration = Duration::from_secs(30);
const LOCK_ACQUIRE_TIMEOUT: Duration = Duration::from_secs(5);

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.iter().any(|a| a == "--version" || a == "-V") {
        println!("suji-mcp {}", env!("CARGO_PKG_VERSION"));
        return;
    }
    if args.iter().any(|a| a == "--help" || a == "-h") {
        println!(
            "suji-mcp {}\nStandalone stdio MCP server & loopback bridge for Suji\n\nUSAGE:\n    suji-mcp [OPTIONS]\n\nOPTIONS:\n    -V, --version    Print version\n    -h, --help       Print help",
            env!("CARGO_PKG_VERSION")
        );
        return;
    }
    if let Some(unknown) = args.first() {
        eprintln!("Unknown argument: {unknown}. Run `suji-mcp --help` for usage.");
        std::process::exit(2);
    }

    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut reader = BufReader::new(stdin.lock());
    let mut out = stdout.lock();
    let mut actor = "mcp:stdio".to_string();

    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) => break,
            Ok(_) => {}
            Err(err) => {
                eprintln!("[suji-mcp] stdin read error: {err}");
                std::process::exit(1);
            }
        }

        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }

        let request: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(err) => {
                let err_resp =
                    jsonrpc_error(Value::Null, -32700, format!("Parse error: {err}"), None);
                write_json_line(&mut out, &err_resp);
                continue;
            }
        };

        if let Some(client_name) = extract_initialize_client_name(&request) {
            actor = format!("mcp:stdio:{client_name}");
        }

        if let Some(response) = dispatch_line(&actor, trimmed, request) {
            write_json_line(&mut out, &response);
        }
    }
}

fn extract_initialize_client_name(request: &Value) -> Option<String> {
    let method = request.get("method")?.as_str()?;
    if method != "initialize" {
        return None;
    }
    request
        .get("params")?
        .get("clientInfo")?
        .get("name")?
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn write_json_line<W: Write>(out: &mut W, value: &Value) {
    if let Ok(line) = serde_json::to_string(value) {
        let _ = writeln!(out, "{line}");
        let _ = out.flush();
    }
}

fn extract_request_id(request: &Value) -> Value {
    request.get("id").cloned().unwrap_or(Value::Null)
}

fn dispatch_line(actor: &str, raw_json: &str, request: Value) -> Option<Value> {
    let store = match default_store() {
        Ok(s) => s,
        Err(err) => {
            if request.get("id").is_none() {
                return None;
            }
            return Some(jsonrpc_error(
                extract_request_id(&request),
                -32603,
                format!("Failed to resolve Suji store: {err}"),
                None,
            ));
        }
    };

    // 1. 优先探测运行中的桌面宿主并走 Loopback HTTP 桥接
    if let Some(runtime_info) = read_runtime_info(store.config_dir()) {
        if let Ok(cfg) = load_mcp_config(store.config_dir()) {
            if cfg.enabled && !cfg.token.trim().is_empty() {
                match forward_via_http(runtime_info.port, &cfg.token, actor, raw_json) {
                    BridgeOutcome::Response(resp) => return Some(resp),
                    BridgeOutcome::AcceptedNoBody => return None,
                    BridgeOutcome::Unauthorized => {
                        // 配置可能刚发生 Token 轮换：重读一次配置重试一次，仍 401 则严格报错不降级
                        if let Ok(refreshed_cfg) = load_mcp_config(store.config_dir()) {
                            if !refreshed_cfg.token.is_empty() && refreshed_cfg.token != cfg.token {
                                match forward_via_http(
                                    runtime_info.port,
                                    &refreshed_cfg.token,
                                    actor,
                                    raw_json,
                                ) {
                                    BridgeOutcome::Response(resp) => return Some(resp),
                                    BridgeOutcome::AcceptedNoBody => return None,
                                    BridgeOutcome::Unauthorized => {}
                                    BridgeOutcome::Unavailable(reason) => {
                                        eprintln!("[suji-mcp] host bridge fallback after token refresh: {reason}");
                                        return execute_offline(&store, actor, request);
                                    }
                                }
                            }
                        }
                        if request.get("id").is_none() {
                            return None;
                        }
                        return Some(jsonrpc_error(
                            extract_request_id(&request),
                            -32001,
                            "MCP host rejected Bearer token (401 Unauthorized)",
                            Some(serde_json::json!({ "code": "unauthorized" })),
                        ));
                    }
                    BridgeOutcome::Unavailable(reason) => {
                        eprintln!("[suji-mcp] host unavailable ({reason}), falling back to locked offline store");
                    }
                }
            }
        }
    }

    // 2. 宿主未运行或运行态无效：持文件锁回退直连 suji-core::mcp
    execute_offline(&store, actor, request)
}

fn execute_offline(
    store: &suji_core::services::notes::NoteStore,
    actor: &str,
    request: Value,
) -> Option<Value> {
    let _lock = match SujiDataLockGuard::acquire(store.data_dir(), LOCK_ACQUIRE_TIMEOUT) {
        Ok(guard) => guard,
        Err(err) => {
            if request.get("id").is_none() {
                return None;
            }
            return Some(jsonrpc_error(
                extract_request_id(&request),
                -32000,
                err.message,
                Some(serde_json::json!({ "code": err.code })),
            ));
        }
    };

    let config = match load_mcp_config(store.config_dir()) {
        Ok(cfg) => cfg,
        Err(err) => {
            if request.get("id").is_none() {
                return None;
            }
            return Some(jsonrpc_error(
                extract_request_id(&request),
                -32603,
                err.message,
                Some(serde_json::json!({ "code": err.code })),
            ));
        }
    };

    let dispatch = McpService::handle_jsonrpc_value(store, &config, actor, request);
    if dispatch.mutation.is_some() {
        let _ = flush_index(store);
    }
    dispatch.response
}

enum BridgeOutcome {
    Response(Value),
    AcceptedNoBody,
    Unauthorized,
    Unavailable(String),
}

fn forward_via_http(port: u16, token: &str, actor: &str, raw_body: &str) -> BridgeOutcome {
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    let mut stream = match TcpStream::connect_timeout(&addr, HTTP_CONNECT_TIMEOUT) {
        Ok(s) => s,
        Err(err) => return BridgeOutcome::Unavailable(err.to_string()),
    };
    let _ = stream.set_read_timeout(Some(HTTP_IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(HTTP_IO_TIMEOUT));

    let body_bytes = raw_body.as_bytes();
    let req = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nAuthorization: Bearer {token}\r\nX-Suji-Mcp-Client: {actor}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body_bytes.len()
    );
    if let Err(err) = stream
        .write_all(req.as_bytes())
        .and_then(|_| stream.write_all(body_bytes))
        .and_then(|_| stream.flush())
    {
        return BridgeOutcome::Unavailable(format!("write failed: {err}"));
    }

    let mut raw_resp = Vec::new();
    if let Err(err) = stream.read_to_end(&mut raw_resp) {
        return BridgeOutcome::Unavailable(format!("read failed: {err}"));
    }

    let Some(split_idx) = find_header_end(&raw_resp) else {
        return BridgeOutcome::Unavailable("malformed HTTP response".to_string());
    };
    let header_bytes = &raw_resp[..split_idx];
    let body_part = &raw_resp[split_idx + 4..];

    let header_text = String::from_utf8_lossy(header_bytes);
    let mut lines = header_text.lines();
    let status_line = lines.next().unwrap_or("");
    let status_code = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(0);

    let mut is_suji_mcp = false;
    let mut is_chunked = false;
    let mut content_length: Option<usize> = None;

    for line in lines {
        if let Some((name, val)) = line.split_once(':') {
            let n = name.trim().to_ascii_lowercase();
            let v = val.trim();
            match n.as_str() {
                "x-suji-mcp" if v == "1" => is_suji_mcp = true,
                "transfer-encoding" if v.to_ascii_lowercase().contains("chunked") => {
                    is_chunked = true;
                }
                "content-length" => {
                    content_length = v.parse::<usize>().ok();
                }
                _ => {}
            }
        }
    }

    if !is_suji_mcp {
        return BridgeOutcome::Unavailable(format!(
            "endpoint on port {port} is not Suji MCP (status {status_code})"
        ));
    }

    if status_code == 401 {
        return BridgeOutcome::Unauthorized;
    }
    if status_code == 202 || status_code == 204 {
        return BridgeOutcome::AcceptedNoBody;
    }

    let decoded_body = if is_chunked {
        match decode_chunked_body(body_part) {
            Ok(b) => b,
            Err(err) => return BridgeOutcome::Unavailable(format!("chunked decode error: {err}")),
        }
    } else if let Some(len) = content_length {
        body_part.get(..len).unwrap_or(body_part).to_vec()
    } else {
        body_part.to_vec()
    };

    if decoded_body.is_empty() {
        return BridgeOutcome::Unavailable(format!("empty response body (status {status_code})"));
    }

    match serde_json::from_slice::<Value>(&decoded_body) {
        Ok(val) => BridgeOutcome::Response(val),
        Err(err) => BridgeOutcome::Unavailable(format!("invalid JSON body: {err}")),
    }
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn decode_chunked_body(mut raw: &[u8]) -> Result<Vec<u8>, &'static str> {
    let mut out = Vec::new();
    loop {
        let Some(pos) = raw.windows(2).position(|w| w == b"\r\n") else {
            return Err("missing chunk size CRLF");
        };
        let size_str = std::str::from_utf8(&raw[..pos]).map_err(|_| "invalid utf8")?;
        let size_hex = size_str.split(';').next().unwrap_or("").trim();
        let len = usize::from_str_radix(size_hex, 16).map_err(|_| "invalid hex size")?;
        raw = &raw[pos + 2..];
        if len == 0 {
            return Ok(out);
        }
        if raw.len() < len + 2 {
            return Err("truncated chunk");
        }
        out.extend_from_slice(&raw[..len]);
        raw = &raw[len + 2..];
    }
}
