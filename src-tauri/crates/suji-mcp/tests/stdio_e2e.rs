//! `suji-mcp.exe` 独立控制台二进制端到端 stdio 集成测试。

use std::{
    fs,
    io::{BufRead, BufReader, Read, Write},
    net::{Ipv4Addr, SocketAddr, TcpListener},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::{
        atomic::{AtomicU64, AtomicUsize, Ordering},
        Arc,
    },
    thread,
    time::{SystemTime, UNIX_EPOCH},
};

use serde_json::{json, Value};
use suji_core::{
    mcp::{load_mcp_config, save_mcp_config, write_runtime_info, McpAuditLog, McpConfig, McpMode},
    services::notes::{NoteStore, SaveNoteRequest},
};

static TEMP_SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_store(tag: &str) -> (PathBuf, PathBuf, NoteStore) {
    let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let base = std::env::temp_dir().join(format!(
        "suji-mcp-bin-e2e-{tag}-{}-{nanos}-{seq}",
        std::process::id(),
    ));
    let config_dir = base.join("config");
    let data_dir = base.join("data");
    fs::create_dir_all(&config_dir).unwrap();
    fs::create_dir_all(&data_dir).unwrap();
    let store = NoteStore::new(config_dir.clone(), data_dir.clone());
    (base, config_dir, store)
}

fn run_stdio_session(config_dir: &Path, data_dir: &Path, requests: &[Value]) -> Vec<Value> {
    let bin = env!("CARGO_BIN_EXE_suji-mcp");
    let mut child = Command::new(bin)
        .env("SUJI_CONFIG_DIR", config_dir)
        .env("SUJI_DATA_DIR", data_dir)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn suji-mcp");

    {
        let mut stdin = child.stdin.take().unwrap();
        for req in requests {
            writeln!(stdin, "{req}").unwrap();
        }
        stdin.flush().unwrap();
    }

    let output = child.wait_with_output().expect("wait suji-mcp");
    assert!(
        output.status.success(),
        "suji-mcp exited with {:?}, stderr={}",
        output.status,
        String::from_utf8_lossy(&output.stderr)
    );

    let stdout_text = String::from_utf8(output.stdout).expect("utf8 stdout");
    stdout_text
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| serde_json::from_str::<Value>(l).expect("valid jsonrpc line"))
        .collect()
}

#[test]
fn stdio_version_prints_to_console_stdout() {
    let bin = env!("CARGO_BIN_EXE_suji-mcp");
    let output = Command::new(bin).arg("--version").output().unwrap();
    assert!(output.status.success());
    let stdout = String::from_utf8_lossy(&output.stdout);
    assert!(stdout.contains("suji-mcp"), "stdout={stdout}");
}

#[test]
fn stdio_offline_fallback_round_trip_create_search_append_restore_and_vault_block() {
    let (base, config_dir, store) = temp_store("offline");
    save_mcp_config(
        &config_dir,
        McpConfig {
            enabled: true,
            mode: McpMode::SafeWrite,
            allow_masked: false,
            default_write_category: "AI".into(),
            default_write_tag: "AI整理".into(),
            port: 17325,
            token: "a".repeat(64),
        },
    )
    .unwrap();

    // 放入一篇暗匣笔记验证离线路径同样严格隔离
    let vault_note = store
        .create_note(SaveNoteRequest {
            title: "暗匣秘密".into(),
            content: "不可见内容".into(),
            category: "隐私".into(),
            kind: "markdown".into(),
        })
        .unwrap();
    store.set_privacy(&vault_note.id, "vault").unwrap();

    // 写入一个指向死端口的陈旧 runtime 文件，验证能自动降级离线锁执行
    let dead_listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let dead_port = dead_listener.local_addr().unwrap().port();
    drop(dead_listener);
    write_runtime_info(&config_dir, dead_port).unwrap();

    let session_1 = run_stdio_session(
        &config_dir,
        store.data_dir(),
        &[
            json!({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2025-03-26",
                    "capabilities": {},
                    "clientInfo": { "name": "test-client", "version": "1.0" }
                }
            }),
            json!({
                "jsonrpc": "2.0",
                "method": "notifications/initialized"
            }),
            json!({
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/list",
                "params": {}
            }),
            json!({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "suji_create_note",
                    "arguments": {
                        "title": "Stdio 测试笔记",
                        "content": "# 段落\n初始内容"
                    }
                }
            }),
        ],
    );

    // notifications/initialized 绝不应输出响应行，故返回 3 条
    assert_eq!(session_1.len(), 3);
    assert_eq!(session_1[0]["result"]["serverInfo"]["name"], "suji-mcp");
    let tools = session_1[1]["result"]["tools"].as_array().unwrap();
    assert_eq!(tools.len(), 13);

    let created_id = session_1[2]["result"]["structuredContent"]["note"]["id"]
        .as_str()
        .unwrap()
        .to_string();

    // 校验离线写盘已同步刷新 search_index_v1.json 缓存
    assert!(store
        .data_dir()
        .join("cache")
        .join("search_index_v1.json")
        .is_file());

    // 第二轮：搜索、追加、快照回滚、越权读暗匣
    let session_2 = run_stdio_session(
        &config_dir,
        store.data_dir(),
        &[
            json!({
                "jsonrpc": "2.0",
                "id": 10,
                "method": "tools/call",
                "params": {
                    "name": "suji_search_notes",
                    "arguments": { "query": "初始内容" }
                }
            }),
            json!({
                "jsonrpc": "2.0",
                "id": 11,
                "method": "tools/call",
                "params": {
                    "name": "suji_append_note",
                    "arguments": {
                        "id": created_id,
                        "content": "追加段落",
                        "heading": "段落"
                    }
                }
            }),
            json!({
                "jsonrpc": "2.0",
                "id": 12,
                "method": "tools/call",
                "params": {
                    "name": "suji_get_note",
                    "arguments": { "id": vault_note.id }
                }
            }),
        ],
    );

    assert_eq!(session_2[0]["result"]["structuredContent"]["total"], 1);
    let snap_id = session_2[1]["result"]["structuredContent"]["snapshotId"]
        .as_str()
        .unwrap()
        .to_string();
    assert!(
        session_2[1]["result"]["structuredContent"]["note"]["content"]
            .as_str()
            .unwrap()
            .contains("追加段落")
    );
    assert_eq!(session_2[2]["result"]["isError"], true);
    assert_eq!(
        session_2[2]["result"]["structuredContent"]["error"]["code"],
        "note_not_found"
    );

    // 第三轮：回滚快照 + 验证审计日志
    let session_3 = run_stdio_session(
        &config_dir,
        store.data_dir(),
        &[json!({
            "jsonrpc": "2.0",
            "id": 20,
            "method": "tools/call",
            "params": {
                "name": "suji_restore_snapshot",
                "arguments": {
                    "id": created_id,
                    "snapshot_id": snap_id
                }
            }
        })],
    );
    assert_eq!(session_3[0]["result"]["isError"], false);
    let restored_content = session_3[0]["result"]["structuredContent"]["note"]["content"]
        .as_str()
        .unwrap();
    assert!(!restored_content.contains("追加段落"));

    let audit_entries = McpAuditLog::from_data_dir(store.data_dir())
        .list_recent(20)
        .unwrap();
    assert!(audit_entries
        .iter()
        .any(|e| e.tool == "suji_restore_snapshot" && e.ok));

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn stdio_bridges_live_http_host_and_retries_once_on_token_rotation() {
    let (base, config_dir, store) = temp_store("http-bridge");
    let new_token = "b".repeat(64);
    save_mcp_config(
        &config_dir,
        McpConfig {
            enabled: true,
            mode: McpMode::Readonly,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: "AI整理".into(),
            port: 17325,
            token: "old_token_0000000000000000000000000000000000000000000000000000".into(),
        },
    )
    .unwrap();

    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let port = listener.local_addr().unwrap().port();
    write_runtime_info(&config_dir, port).unwrap();

    let cfg_dir_srv = config_dir.clone();
    let new_token_srv = new_token.clone();
    let hits = Arc::new(AtomicUsize::new(0));
    let hits_srv = hits.clone();

    let srv = thread::spawn(move || {
        // 预期收到：1) 首次 401（随后更新磁盘新 token）；2) 重试 200；3) notification 202
        for _ in 0..3 {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut content_len = 0usize;
            let mut auth = String::new();
            let mut host = String::new();
            loop {
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                let t = line.trim_end_matches(['\r', '\n']);
                if t.is_empty() {
                    break;
                }
                if let Some((k, v)) = t.split_once(':') {
                    match k.trim().to_ascii_lowercase().as_str() {
                        "content-length" => content_len = v.trim().parse().unwrap_or(0),
                        "authorization" => auth = v.trim().to_string(),
                        "host" => host = v.trim().to_string(),
                        _ => {}
                    }
                }
            }
            assert_eq!(host, format!("127.0.0.1:{port}"));
            let mut body = vec![0u8; content_len];
            reader.read_exact(&mut body).unwrap();
            let req: Value = serde_json::from_slice(&body).unwrap();
            hits_srv.fetch_add(1, Ordering::SeqCst);

            if auth != format!("Bearer {new_token_srv}") {
                // 模拟宿主端已轮换新 token，回 401
                let mut cfg = load_mcp_config(&cfg_dir_srv).unwrap();
                cfg.token = new_token_srv.clone();
                save_mcp_config(&cfg_dir_srv, cfg).unwrap();
                stream
                    .write_all(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nX-Suji-Mcp: 1\r\nConnection: close\r\n\r\n")
                    .unwrap();
                continue;
            }

            if req.get("id").is_none() {
                stream
                    .write_all(b"HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\nX-Suji-Mcp: 1\r\nConnection: close\r\n\r\n")
                    .unwrap();
            } else {
                let resp = serde_json::to_vec(&json!({
                    "jsonrpc": "2.0",
                    "id": req["id"],
                    "result": { "pongFromHttpHost": true }
                }))
                .unwrap();
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nX-Suji-Mcp: 1\r\nConnection: close\r\n\r\n",
                    resp.len()
                );
                stream.write_all(head.as_bytes()).unwrap();
                stream.write_all(&resp).unwrap();
            }
        }
    });

    let out = run_stdio_session(
        &config_dir,
        store.data_dir(),
        &[
            json!({ "jsonrpc": "2.0", "id": 1, "method": "ping" }),
            json!({ "jsonrpc": "2.0", "method": "notifications/initialized" }),
        ],
    );
    srv.join().unwrap();

    assert_eq!(hits.load(Ordering::SeqCst), 3);
    assert_eq!(out.len(), 1);
    assert_eq!(out[0]["result"]["pongFromHttpHost"], true);
    let _ = fs::remove_dir_all(&base);
}
