//! Stage D3 全链路集成测试：
//! - 全部 13 个 MCP 工具覆盖；
//! - `vault` 物理不可见与防存在性探测；
//! - `masked` 双态边界（仅搜标题/分类/印签、摘要脱敏、写操作拒绝）；
//! - 写前强制快照与落盘失败中止写入；
//! - Loopback Streamable HTTP 安全防护（仅 127.0.0.1、防 DNS Rebinding Host/Origin、Bearer Token、chunked、审计日志）；
//! - 真 `suji-mcp.exe` ↔ 真 `McpHttpServer` 双通道端到端往返与宿主变更回调；
//! - 打包配置与纯控制台子系统静态断言。

use std::{
    fs,
    io::{BufRead, BufReader, Read, Write},
    net::{Ipv4Addr, SocketAddr, TcpStream},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

use serde_json::{json, Value};
use suji_core::{
    data::hash::sha256_hex,
    data::sidecars::{OcrLineBox, OcrSidecarV1, OCR_SIDECARS_SUBDIR, OCR_SIDECAR_SCHEMA_VERSION},
    mcp::{
        all_tool_names, build_client_config_bundle, read_runtime_info, save_mcp_config,
        McpAuditLog, McpConfig, McpMode, McpService,
    },
    services::notes::{NoteStore, SaveNoteRequest, AUTO_TODO_TAG},
};
use suji_lib::mcp_http::McpHttpServer;
use uuid::Uuid;

fn temp_store(tag: &str) -> (PathBuf, NoteStore) {
    let base = std::env::temp_dir().join(format!(
        "suji-mcp-e2e-{tag}-{}-{}",
        std::process::id(),
        Uuid::new_v4().simple()
    ));
    let config_dir = base.join("config");
    let data_dir = base.join("data");
    fs::create_dir_all(&config_dir).unwrap();
    fs::create_dir_all(&data_dir).unwrap();
    let store = NoteStore::new(config_dir, data_dir);
    (base, store)
}

fn call_tool_raw(store: &NoteStore, config: &McpConfig, tool: &str, args: Value) -> (bool, Value) {
    let res = McpService::handle_jsonrpc_value(
        store,
        config,
        "mcp:e2e",
        json!({
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {
                "name": tool,
                "arguments": args
            }
        }),
    );
    let resp = res.response.unwrap();
    let is_error = resp["result"]["isError"].as_bool().unwrap();
    let structured = resp["result"]["structuredContent"].clone();
    (is_error, structured)
}

fn send_http_raw(port: u16, raw_request: &[u8]) -> (u16, String, Vec<u8>) {
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    stream.write_all(raw_request).unwrap();
    stream.flush().unwrap();

    let mut buf = Vec::new();
    let mut reader = BufReader::new(stream);
    let mut header_str = String::new();
    loop {
        let mut line = String::new();
        let n = reader.read_line(&mut line).unwrap();
        if n == 0 || line == "\r\n" {
            break;
        }
        header_str.push_str(&line);
    }

    let status = header_str
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(0);
    let content_len = header_str
        .lines()
        .find_map(|l| {
            let (k, v) = l.split_once(':')?;
            if k.trim().eq_ignore_ascii_case("content-length") {
                v.trim().parse::<usize>().ok()
            } else {
                None
            }
        })
        .unwrap_or(0);
    if content_len > 0 {
        buf.resize(content_len, 0);
        reader.read_exact(&mut buf).unwrap();
    }
    (status, header_str, buf)
}

fn resolve_suji_mcp_binary() -> PathBuf {
    let bin_name = if cfg!(windows) {
        "suji-mcp.exe"
    } else {
        "suji-mcp"
    };
    if let Ok(exe) = std::env::current_exe() {
        for ancestor in exe.ancestors().skip(1) {
            for sub in ["", "debug", "release"] {
                let candidate = if sub.is_empty() {
                    ancestor.join(bin_name)
                } else {
                    ancestor.join(sub).join(bin_name)
                };
                if candidate.is_file() {
                    return candidate;
                }
            }
        }
    }
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    manifest_dir.join("target").join("debug").join(bin_name)
}

#[test]
fn all_13_tools_and_readonly_gate_and_todo_tag_sync() {
    let (base, store) = temp_store("all13");
    let mut cfg = McpConfig {
        enabled: true,
        mode: McpMode::Readonly,
        allow_masked: false,
        default_write_category: "项目".into(),
        default_write_tag: "AI整理".into(),
        port: 17325,
        token: "c".repeat(64),
    };
    cfg = save_mcp_config(store.config_dir(), cfg).unwrap();

    // 1. 只读模式下：仅暴露 8 个只读工具，调用写工具必拒 mode_readonly
    let list_ro = McpService::handle_jsonrpc_value(
        &store,
        &cfg,
        "mcp:test",
        json!({ "jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {} }),
    )
    .response
    .unwrap();
    let ro_names: Vec<&str> = list_ro["result"]["tools"]
        .as_array()
        .unwrap()
        .iter()
        .map(|t| t["name"].as_str().unwrap())
        .collect();
    assert_eq!(ro_names.len(), 8);
    let (is_err, err_body) = call_tool_raw(
        &store,
        &cfg,
        "suji_create_note",
        json!({ "title": "不应成功", "content": "x" }),
    );
    assert!(is_err);
    assert_eq!(err_body["error"]["code"], "mode_readonly");

    // 切换 safe_write：暴露完整 13 个工具
    cfg.mode = McpMode::SafeWrite;
    cfg = save_mcp_config(store.config_dir(), cfg).unwrap();
    let list_rw = McpService::handle_jsonrpc_value(
        &store,
        &cfg,
        "mcp:test",
        json!({ "jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {} }),
    )
    .response
    .unwrap();
    let rw_names: Vec<&str> = list_rw["result"]["tools"]
        .as_array()
        .unwrap()
        .iter()
        .map(|t| t["name"].as_str().unwrap())
        .collect();
    assert_eq!(rw_names.len(), 13);
    assert_eq!(rw_names.as_slice(), all_tool_names());

    // 2. suji_create_note（含默认分类、默认印签合并、内联标签提取、强制公开隐私）
    let (err, created) = call_tool_raw(
        &store,
        &cfg,
        "suji_create_note",
        json!({
            "title": "开发周报",
            "content": "## 今日进展\n\n完成网关改造 #网关\n\n## 待办清单\n- [ ] 补写集成测试",
            "tags": ["后端"]
        }),
    );
    assert!(!err);
    let note_id = created["note"]["id"].as_str().unwrap().to_string();
    assert_eq!(created["note"]["category"], "项目");
    assert_eq!(created["note"]["privacy"], "");
    let tags: Vec<&str> = created["note"]["tags"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap())
        .collect();
    assert!(tags.contains(&"AI整理"));
    assert!(tags.contains(&"后端"));
    assert!(tags.contains(&"网关"));
    assert!(tags.contains(&AUTO_TODO_TAG));

    // 为该笔记绑定一张带 OCR Sidecar 的图片，测试 OCR 工具与 search has:ocr
    let img_bytes = b"fake-png-bytes-for-mcp-ocr-test";
    let img_sha = sha256_hex(img_bytes);
    let img_ref = store.save_image(&note_id, img_bytes, "png").unwrap();
    store
        .save_ocr_sidecar(&OcrSidecarV1 {
            schema_version: OCR_SIDECAR_SCHEMA_VERSION,
            kind: OCR_SIDECARS_SUBDIR.into(),
            media_sha256: img_sha.clone(),
            status: "ok".into(),
            engine: "winrt-ocr".into(),
            language: "zh-Hans".into(),
            updated_at_ms: 1_765_540_000_000,
            device_id: "pc-1".into(),
            text: "报销发票金额 8848 元".into(),
            lines: vec![OcrLineBox {
                text: "报销发票金额 8848 元".into(),
                bbox: Some([0.1, 0.2, 0.7, 0.06]),
            }],
        })
        .unwrap();
    let cur = store.read_note(&note_id).unwrap();
    store
        .update_note(
            &note_id,
            SaveNoteRequest {
                title: cur.title,
                content: format!("{}\n\n![img]({img_ref})", cur.content),
                category: cur.category,
                kind: cur.kind,
            },
        )
        .unwrap();

    // 3. suji_search_notes（命中 OCR 关键词）
    let (err, search_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_search_notes",
        json!({ "query": "8848", "has_ocr": true }),
    );
    assert!(!err);
    assert_eq!(search_res["total"], 1);
    assert_eq!(search_res["hits"][0]["id"], note_id);

    // 4. suji_get_note & suji_get_image_ocr
    let (err, get_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_get_note",
        json!({ "id": note_id, "include_ocr": true }),
    );
    assert!(!err);
    assert_eq!(get_res["ocrItems"][0]["text"], "报销发票金额 8848 元");

    let (err, ocr_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_get_image_ocr",
        json!({ "note_id": note_id, "media_ref": img_ref }),
    );
    assert!(!err);
    assert_eq!(ocr_res["items"][0]["mediaSha256"], img_sha);
    assert_eq!(ocr_res["items"][0]["text"], "报销发票金额 8848 元");

    // 5. suji_list_notes, suji_list_tags, suji_list_categories, suji_get_recent_notes
    let (err, list_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_list_notes",
        json!({ "category": "项目", "tag": "后端", "sort": "updated_desc" }),
    );
    assert!(!err);
    assert_eq!(list_res["total"], 1);

    let (err, tags_res) = call_tool_raw(&store, &cfg, "suji_list_tags", json!({}));
    assert!(!err);
    assert!(tags_res["total"].as_u64().unwrap() >= 3);

    let (err, cats_res) = call_tool_raw(&store, &cfg, "suji_list_categories", json!({}));
    assert!(!err);
    assert_eq!(cats_res["categories"][0]["category"], "项目");
    assert_eq!(cats_res["categories"][0]["count"], 1);

    let (err, recent_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_get_recent_notes",
        json!({ "days": 7, "limit": 10 }),
    );
    assert!(!err);
    assert_eq!(recent_res["total"], 1);

    // 6. suji_append_note（指定小节插入 + 生成前置快照）
    let (err, append_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_append_note",
        json!({
            "id": note_id,
            "content": "完成核心网关压测。",
            "heading": "今日进展"
        }),
    );
    assert!(!err);
    let append_snap_id = append_res["snapshotId"].as_str().unwrap().to_string();
    let updated_content = append_res["note"]["content"].as_str().unwrap();
    assert!(updated_content.contains("完成网关改造 #网关\n\n完成核心网关压测。\n\n## 待办清单"));

    // 7. suji_add_tags（仅追加不覆盖已有印签 + 前置快照）
    let (err, add_tags_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_add_tags",
        json!({ "id": note_id, "tags": ["发布", "#复盘"] }),
    );
    assert!(!err);
    assert!(add_tags_res["snapshotId"].as_str().is_some());
    let next_tags: Vec<&str> = add_tags_res["tags"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap())
        .collect();
    assert!(next_tags.contains(&"后端"));
    assert!(next_tags.contains(&"发布"));
    assert!(next_tags.contains(&"复盘"));

    // 8. suji_toggle_todo（勾选唯一待办 → 自动清除 #待办 标签 + 前置快照）
    let (err, todo_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_toggle_todo",
        json!({
            "id": note_id,
            "line_text_or_index": "补写集成测试",
            "checked": true
        }),
    );
    assert!(!err);
    assert_eq!(todo_res["changed"], true);
    assert_eq!(todo_res["hasTodoTag"], false);
    assert!(todo_res["snapshotId"].as_str().is_some());
    assert!(store
        .read_note(&note_id)
        .unwrap()
        .content
        .contains("- [x] 补写集成测试"));

    // 9. suji_list_snapshots & suji_restore_snapshot（前先存 pre_restore，恢复回 append 前态）
    let (err, snaps_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_list_snapshots",
        json!({ "id": note_id }),
    );
    assert!(!err);
    assert_eq!(snaps_res["total"], 3);

    let (err, restore_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_restore_snapshot",
        json!({ "id": note_id, "snapshot_id": append_snap_id }),
    );
    assert!(!err);
    assert!(restore_res["preRestoreSnapshotId"].as_str().is_some());
    let restored_note = &restore_res["note"];
    assert!(!restored_note["content"]
        .as_str()
        .unwrap()
        .contains("完成核心网关压测。"));
    assert!(restored_note["content"]
        .as_str()
        .unwrap()
        .contains("- [ ] 补写集成测试"));

    // resources/list & resources/read
    let res_list = McpService::handle_jsonrpc_value(
        &store,
        &cfg,
        "mcp:test",
        json!({ "jsonrpc": "2.0", "id": 3, "method": "resources/list", "params": {} }),
    )
    .response
    .unwrap();
    assert_eq!(res_list["result"]["resources"].as_array().unwrap().len(), 1);

    let res_read = McpService::handle_jsonrpc_value(
        &store,
        &cfg,
        "mcp:test",
        json!({
            "jsonrpc": "2.0",
            "id": 4,
            "method": "resources/read",
            "params": { "uri": format!("suji://notes/{note_id}") }
        }),
    )
    .response
    .unwrap();
    assert!(res_read["result"]["contents"][0]["text"]
        .as_str()
        .unwrap()
        .contains("完成网关改造"));

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn vault_is_physically_invisible_and_indistinguishable_from_missing_ids() {
    let (base, store) = temp_store("vault");
    let cfg = McpConfig {
        enabled: true,
        mode: McpMode::SafeWrite,
        allow_masked: true, // 即使开启 allowMasked，vault 依然 100% 物理不可见
        ..Default::default()
    };

    let pub_note = store
        .create_note(SaveNoteRequest {
            title: "公开笔记".into(),
            content: "公开内容".into(),
            category: "公开分类".into(),
            kind: "markdown".into(),
        })
        .unwrap();

    let vault_note = store
        .create_note(SaveNoteRequest {
            title: "暗匣口令VaultSecretToken".into(),
            content: "绝密银行密码 999888 #暗匣专属印签\n- [ ] 绝密待办".into(),
            category: "暗匣绝密分类".into(),
            kind: "markdown".into(),
        })
        .unwrap();
    let v_img = store
        .save_image(&vault_note.id, b"vault-secret-image-bytes", "png")
        .unwrap();
    let v_sha = sha256_hex(b"vault-secret-image-bytes");
    store
        .save_ocr_sidecar(&OcrSidecarV1 {
            schema_version: OCR_SIDECAR_SCHEMA_VERSION,
            kind: OCR_SIDECARS_SUBDIR.into(),
            media_sha256: v_sha.clone(),
            status: "ok".into(),
            engine: "winrt-ocr".into(),
            language: "zh-Hans".into(),
            updated_at_ms: 1_765_540_000_000,
            device_id: "pc-1".into(),
            text: "暗匣图片独有词 VaultPicCode".into(),
            lines: Vec::new(),
        })
        .unwrap();
    store
        .update_note(
            &vault_note.id,
            SaveNoteRequest {
                title: vault_note.title.clone(),
                content: format!("{}\n![v]({v_img})", vault_note.content),
                category: vault_note.category.clone(),
                kind: "markdown".into(),
            },
        )
        .unwrap();
    store.set_privacy(&vault_note.id, "vault").unwrap();

    let trashed_note = store
        .create_note(SaveNoteRequest {
            title: "回收站文章".into(),
            content: "回收站内容".into(),
            category: "回收站独占分类".into(),
            kind: "markdown".into(),
        })
        .unwrap();
    store.soft_delete_note(&trashed_note.id).unwrap();

    let missing_id = Uuid::new_v4().to_string();

    // 1. 搜索、列表、标签、分类、最近笔记均零泄露
    let (_, s_res) = call_tool_raw(
        &store,
        &cfg,
        "suji_search_notes",
        json!({ "query": "VaultSecretToken" }),
    );
    assert_eq!(s_res["total"], 0);
    let (_, s_ocr) = call_tool_raw(
        &store,
        &cfg,
        "suji_search_notes",
        json!({ "query": "VaultPicCode" }),
    );
    assert_eq!(s_ocr["total"], 0);

    let (_, tags_res) = call_tool_raw(&store, &cfg, "suji_list_tags", json!({}));
    assert!(!tags_res.to_string().contains("暗匣专属印签"));

    let (_, cats_res) = call_tool_raw(&store, &cfg, "suji_list_categories", json!({}));
    let cats_str = cats_res.to_string();
    assert!(cats_str.contains("公开分类"));
    assert!(!cats_str.contains("暗匣绝密分类"));
    assert!(!cats_str.contains("回收站独占分类"));

    // 2. 逐个工具以真实 vault ID vs 随机不存在 ID 探测，报错 JSON 必须字节级完全相同
    for (tool, vault_args, missing_args) in [
        (
            "suji_get_note",
            json!({ "id": vault_note.id }),
            json!({ "id": missing_id }),
        ),
        (
            "suji_list_snapshots",
            json!({ "id": vault_note.id }),
            json!({ "id": missing_id }),
        ),
        (
            "suji_get_image_ocr",
            json!({ "note_id": vault_note.id }),
            json!({ "note_id": missing_id }),
        ),
        (
            "suji_append_note",
            json!({ "id": vault_note.id, "content": "x" }),
            json!({ "id": missing_id, "content": "x" }),
        ),
        (
            "suji_add_tags",
            json!({ "id": vault_note.id, "tags": ["x"] }),
            json!({ "id": missing_id, "tags": ["x"] }),
        ),
        (
            "suji_toggle_todo",
            json!({ "id": vault_note.id, "line_text_or_index": 0, "checked": true }),
            json!({ "id": missing_id, "line_text_or_index": 0, "checked": true }),
        ),
        (
            "suji_restore_snapshot",
            json!({ "id": vault_note.id, "snapshot_id": "any" }),
            json!({ "id": missing_id, "snapshot_id": "any" }),
        ),
    ] {
        let (e1, b1) = call_tool_raw(&store, &cfg, tool, vault_args);
        let (e2, b2) = call_tool_raw(&store, &cfg, tool, missing_args);
        assert!(e1 && e2, "tool {tool} 必须报错");
        assert_eq!(b1, b2, "tool {tool} 泄露了存在性差异");
        assert_eq!(b1["error"]["code"], "note_not_found");
    }

    // 3. 试图借公开笔记 ID 传入暗匣图片路径/SHA256 跨篇读 OCR → 必须被 media_not_found 拦下
    let (e_cross, b_cross) = call_tool_raw(
        &store,
        &cfg,
        "suji_get_image_ocr",
        json!({ "note_id": pub_note.id, "media_ref": v_img }),
    );
    assert!(e_cross);
    assert_eq!(b_cross["error"]["code"], "media_not_found");

    // 4. resources/read 读 vault 同样返回 note_not_found
    let rr_vault = McpService::handle_jsonrpc_value(
        &store,
        &cfg,
        "mcp:test",
        json!({
            "jsonrpc": "2.0",
            "id": 9,
            "method": "resources/read",
            "params": { "uri": format!("suji://notes/{}", vault_note.id) }
        }),
    )
    .response
    .unwrap();
    assert_eq!(rr_vault["error"]["data"]["code"], "note_not_found");

    // 5. 软删除回收站笔记亦不可见
    let (e_trash, b_trash) = call_tool_raw(
        &store,
        &cfg,
        "suji_get_note",
        json!({ "id": trashed_note.id }),
    );
    assert!(e_trash);
    assert_eq!(b_trash["error"]["code"], "note_not_found");

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn masked_notes_respect_allow_masked_and_never_leak_body_or_allow_writes() {
    let (base, store) = temp_store("masked");
    let masked = store
        .create_note(SaveNoteRequest {
            title: "防窥标题MaskTitle".into(),
            content: "防窥绝密正文MaskBodySecret #防窥印签".into(),
            category: "防窥分类".into(),
            kind: "markdown".into(),
        })
        .unwrap();
    store.set_privacy(&masked.id, "masked").unwrap();

    // 1. allow_masked = false（默认）：彻底隐身
    let cfg_off = McpConfig {
        enabled: true,
        mode: McpMode::SafeWrite,
        allow_masked: false,
        ..Default::default()
    };
    let (_, s_off) = call_tool_raw(
        &store,
        &cfg_off,
        "suji_search_notes",
        json!({ "query": "MaskTitle" }),
    );
    assert_eq!(s_off["total"], 0);
    let (e_get_off, b_get_off) = call_tool_raw(
        &store,
        &cfg_off,
        "suji_get_note",
        json!({ "id": masked.id }),
    );
    assert!(e_get_off);
    assert_eq!(b_get_off["error"]["code"], "note_not_found");

    // 2. allow_masked = true：仅可搜标题/分类/印签，正文、OCR、摘要全部脱敏且拒绝写入
    let cfg_on = McpConfig {
        enabled: true,
        mode: McpMode::SafeWrite,
        allow_masked: true,
        ..Default::default()
    };
    let (_, s_body) = call_tool_raw(
        &store,
        &cfg_on,
        "suji_search_notes",
        json!({ "query": "MaskBodySecret" }),
    );
    assert_eq!(s_body["total"], 0, "搜防窥正文关键词绝不可命中");

    let (_, s_title) = call_tool_raw(
        &store,
        &cfg_on,
        "suji_search_notes",
        json!({ "query": "MaskTitle" }),
    );
    assert_eq!(s_title["total"], 1);
    assert_eq!(s_title["hits"][0]["snippet"], "私密内容已隐藏");

    let (_, list_on) = call_tool_raw(&store, &cfg_on, "suji_list_notes", json!({}));
    assert_eq!(list_on["notes"][0]["preview"], "私密内容已隐藏");

    let (e_get_on, b_get_on) =
        call_tool_raw(&store, &cfg_on, "suji_get_note", json!({ "id": masked.id }));
    assert!(!e_get_on);
    assert_eq!(b_get_on["masked"], true);
    assert_eq!(b_get_on["content"], "私密内容已隐藏");
    assert!(!b_get_on.to_string().contains("MaskBodySecret"));

    for (tool, args) in [
        (
            "suji_append_note",
            json!({ "id": masked.id, "content": "尝试写入" }),
        ),
        (
            "suji_add_tags",
            json!({ "id": masked.id, "tags": ["越权"] }),
        ),
    ] {
        let (e_w, b_w) = call_tool_raw(&store, &cfg_on, tool, args);
        assert!(e_w);
        assert_eq!(b_w["error"]["code"], "write_not_allowed");
    }

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn write_aborts_when_pre_snapshot_creation_fails() {
    let (base, store) = temp_store("snap-abort");
    let cfg = McpConfig {
        enabled: true,
        mode: McpMode::SafeWrite,
        ..Default::default()
    };

    let note = store
        .create_note(SaveNoteRequest {
            title: "不可损坏笔记".into(),
            content: "原始正文内容\n- [ ] 原待办".into(),
            category: String::new(),
            kind: "markdown".into(),
        })
        .unwrap();

    // 在 data_dir/history/<note_id> 放置一个普通文件阻断 create_dir_all，模拟快照落盘失败
    let history_root = store.data_dir().join("history");
    fs::create_dir_all(&history_root).unwrap();
    fs::write(history_root.join(&note.id), b"blocker-file").unwrap();

    let (e1, b1) = call_tool_raw(
        &store,
        &cfg,
        "suji_append_note",
        json!({ "id": note.id, "content": "危险追加" }),
    );
    assert!(e1);
    assert_eq!(b1["error"]["code"], "snapshot_failed");

    let (e2, b2) = call_tool_raw(
        &store,
        &cfg,
        "suji_add_tags",
        json!({ "id": note.id, "tags": ["危险标签"] }),
    );
    assert!(e2);
    assert_eq!(b2["error"]["code"], "snapshot_failed");

    let (e3, b3) = call_tool_raw(
        &store,
        &cfg,
        "suji_toggle_todo",
        json!({ "id": note.id, "line_text_or_index": 0, "checked": true }),
    );
    assert!(e3);
    assert_eq!(b3["error"]["code"], "snapshot_failed");

    // 原笔记内容与标签必须 100% 保持原样
    let after = store.read_note(&note.id).unwrap();
    assert_eq!(after.content, "原始正文内容\n- [ ] 原待办");
    assert_eq!(after.tags, note.tags);

    let _ = fs::remove_dir_all(&base);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn http_server_blocks_dns_rebinding_checks_bearer_and_supports_chunked() {
    let (base, store) = temp_store("http-sec");
    let token = "d".repeat(64);
    let cfg = save_mcp_config(
        store.config_dir(),
        McpConfig {
            enabled: true,
            mode: McpMode::SafeWrite,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: "AI整理".into(),
            port: 0, // 临时随机端口，避免干扰本地 17325
            token: token.clone(),
        },
    )
    .unwrap();

    let mutation_hits = Arc::new(AtomicUsize::new(0));
    let last_mutated_id = Arc::new(Mutex::new(None::<String>));
    let mh = mutation_hits.clone();
    let lm = last_mutated_id.clone();

    let handle = McpHttpServer::start_with_store(
        store.clone(),
        cfg,
        tokio::runtime::Handle::current(),
        Some(Arc::new(move |m| {
            mh.fetch_add(1, Ordering::SeqCst);
            *lm.lock().unwrap() = m.note_id;
        })),
    )
    .unwrap();
    let port = handle.port;
    assert!(read_runtime_info(store.config_dir()).is_some());

    // 1. 恶意 Host（DNS Rebinding）→ 403
    let req_bad_host = format!(
        "POST /mcp HTTP/1.1\r\nHost: evil.attacker.com:{port}\r\nAuthorization: Bearer {token}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_host, _, _) = send_http_raw(port, req_bad_host.as_bytes());
    assert_eq!(s_host, 403);

    // 2. 恶意 Origin / "null" Origin → 403
    let req_bad_origin = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nOrigin: https://evil.com\r\nAuthorization: Bearer {token}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_origin, _, _) = send_http_raw(port, req_bad_origin.as_bytes());
    assert_eq!(s_origin, 403);

    let req_null_origin = format!(
        "POST /mcp HTTP/1.1\r\nHost: localhost:{port}\r\nOrigin: null\r\nAuthorization: Bearer {token}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_null, _, _) = send_http_raw(port, req_null_origin.as_bytes());
    assert_eq!(s_null, 403);

    // 3. 错误或缺失 Bearer Token → 401
    let req_no_auth = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_noauth, _, _) = send_http_raw(port, req_no_auth.as_bytes());
    assert_eq!(s_noauth, 401);

    let req_bad_auth = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nAuthorization: Bearer wrong\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_badauth, _, _) = send_http_raw(port, req_bad_auth.as_bytes());
    assert_eq!(s_badauth, 401);

    // 4. GET / OPTIONS → 405
    let req_get =
        format!("GET /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n");
    let (s_get, _, _) = send_http_raw(port, req_get.as_bytes());
    assert_eq!(s_get, 405);

    // 5. 合法 notification → 202 Accepted
    let notif = br#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#;
    let req_notif = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nAuthorization: Bearer {token}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        notif.len()
    );
    let mut notif_bytes = req_notif.into_bytes();
    notif_bytes.extend_from_slice(notif);
    let (s_notif, h_notif, _) = send_http_raw(port, &notif_bytes);
    assert_eq!(s_notif, 202);
    assert!(h_notif.contains("X-Suji-Mcp: 1"));

    // 6. 合法 chunked POST 创建笔记 → 200 OK + 触发 mutation 回调
    let create_payload = br#"{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"suji_create_note","arguments":{"title":"HTTP Chunked","content":"Body"}}}"#;
    let chunk_hex = format!("{:x}", create_payload.len());
    let mut chunk_req = format!(
        "POST /mcp HTTP/1.1\r\nHost: localhost:{port}\r\nOrigin: http://127.0.0.1:1420\r\nAuthorization: Bearer {token}\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n{chunk_hex}\r\n"
    )
    .into_bytes();
    chunk_req.extend_from_slice(create_payload);
    chunk_req.extend_from_slice(b"\r\n0\r\n\r\n");

    let (s_ok, _, body_ok) = send_http_raw(port, &chunk_req);
    assert_eq!(s_ok, 200);
    let resp_json: Value = serde_json::from_slice(&body_ok).unwrap();
    let created_id = resp_json["result"]["structuredContent"]["note"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    assert_eq!(mutation_hits.load(Ordering::SeqCst), 1);
    assert_eq!(
        last_mutated_id.lock().unwrap().as_deref(),
        Some(created_id.as_str())
    );

    // 验证审计日志记录了拒绝与写入，且不包含 Bearer token 明文
    let log_raw = fs::read_to_string(store.data_dir().join("sync").join("mcp-audit.log")).unwrap();
    assert!(!log_raw.contains(&token));
    let entries = McpAuditLog::from_data_dir(store.data_dir())
        .list_recent(20)
        .unwrap();
    assert!(entries.iter().any(|e| e.tool == "http_host" && !e.ok));
    assert!(entries.iter().any(|e| e.tool == "http_origin" && !e.ok));
    assert!(entries.iter().any(|e| e.tool == "http_auth" && !e.ok));
    assert!(entries.iter().any(|e| e.tool == "suji_create_note" && e.ok));

    // 生成客户端配置片段校验
    let bundle = build_client_config_bundle(
        &save_mcp_config(
            store.config_dir(),
            McpConfig {
                enabled: true,
                token: token.clone(),
                ..Default::default()
            },
        )
        .unwrap(),
        Some(port),
        None,
    );
    assert_eq!(bundle.endpoint, format!("http://127.0.0.1:{port}/mcp"));
    assert_eq!(
        bundle.clients.antigravity["mcpServers"]["suji"]["serverUrl"],
        format!("http://127.0.0.1:{port}/mcp")
    );

    // 停止服务后应自动移除 mcp-runtime.json
    handle.stop();
    assert!(read_runtime_info(store.config_dir()).is_none());

    let _ = fs::remove_dir_all(&base);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn real_suji_mcp_binary_bridges_real_http_server_round_trip() {
    let mcp_bin = resolve_suji_mcp_binary();
    if !mcp_bin.is_file() {
        panic!(
            "suji-mcp binary not found at {}; run `cargo build --manifest-path src-tauri/Cargo.toml -p suji-mcp` first",
            mcp_bin.display()
        );
    }

    let (base, store) = temp_store("dual-channel");
    let token = "e".repeat(64);
    let cfg = save_mcp_config(
        store.config_dir(),
        McpConfig {
            enabled: true,
            mode: McpMode::SafeWrite,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: "AI整理".into(),
            port: 0,
            token,
        },
    )
    .unwrap();

    let mutations = Arc::new(AtomicUsize::new(0));
    let mut_clone = mutations.clone();
    let handle = McpHttpServer::start_with_store(
        store.clone(),
        cfg,
        tokio::runtime::Handle::current(),
        Some(Arc::new(move |_| {
            mut_clone.fetch_add(1, Ordering::SeqCst);
        })),
    )
    .unwrap();

    let mut child = Command::new(&mcp_bin)
        .env("SUJI_CONFIG_DIR", store.config_dir())
        .env("SUJI_DATA_DIR", store.data_dir())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();

    {
        let mut stdin = child.stdin.take().unwrap();
        writeln!(
            stdin,
            "{}",
            json!({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": { "protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": { "name": "antigravity", "version": "1.0" } }
            })
        )
        .unwrap();
        writeln!(
            stdin,
            "{}",
            json!({ "jsonrpc": "2.0", "method": "notifications/initialized" })
        )
        .unwrap();
        writeln!(
            stdin,
            "{}",
            json!({
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": "suji_create_note",
                    "arguments": { "title": "双通道联调", "content": "通过 suji-mcp.exe 经由 HTTP 宿主写入" }
                }
            })
        )
        .unwrap();
        stdin.flush().unwrap();
    }

    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&output.stderr)
    );
    let lines: Vec<Value> = String::from_utf8(output.stdout)
        .unwrap()
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| serde_json::from_str::<Value>(l).unwrap())
        .collect();
    assert_eq!(lines.len(), 2);
    assert_eq!(lines[1]["result"]["isError"], false);
    assert_eq!(
        mutations.load(Ordering::SeqCst),
        1,
        "必须通过桌面 HTTP 宿主执行并触发宿主变更回调"
    );

    // 验证审计记录保留了 clientInfo 中的 actor
    let audits = McpAuditLog::from_data_dir(store.data_dir())
        .list_recent(10)
        .unwrap();
    assert!(audits
        .iter()
        .any(|a| a.tool == "suji_create_note" && a.actor == "mcp:stdio:antigravity"));

    handle.stop();
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn packaging_and_console_subsystem_invariants_hold() {
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let repo_root = manifest_dir.parent().unwrap();

    let mcp_main = fs::read_to_string(manifest_dir.join("crates/suji-mcp/src/main.rs")).unwrap();
    let has_windows_subsystem_attr = mcp_main
        .lines()
        .map(str::trim_start)
        .filter(|l| !l.starts_with("//"))
        .any(|l| l.contains("windows_subsystem"));
    assert!(
        !has_windows_subsystem_attr,
        "suji-mcp.exe 绝不能套用 windows_subsystem = \"windows\""
    );
    let has_single_instance = mcp_main
        .lines()
        .map(str::trim_start)
        .filter(|l| !l.starts_with("//"))
        .any(|l| l.contains("single_instance"));
    assert!(!has_single_instance);

    let mcp_cargo = fs::read_to_string(manifest_dir.join("crates/suji-mcp/Cargo.toml")).unwrap();
    assert!(!mcp_cargo.contains("tauri"));

    let nsis_hooks = fs::read_to_string(manifest_dir.join("nsis-hooks.nsh")).unwrap();
    assert!(nsis_hooks.contains("suji-mcp.exe"));
    assert!(nsis_hooks.contains("NSIS_HOOK_PREUNINSTALL"));

    let build_yml =
        fs::read_to_string(repo_root.join(".github/workflows/build-artifacts.yml")).unwrap();
    assert!(build_yml.contains("-p suji-mcp"));
    assert!(build_yml.contains("suji-mcp.exe"));

    let local_ps1 = fs::read_to_string(repo_root.join("scripts/build-windows-local.ps1")).unwrap();
    assert!(local_ps1.contains("-p suji-mcp"));
    assert!(local_ps1.contains("suji-mcp.exe"));

    let set_ver = fs::read_to_string(repo_root.join("scripts/set-version.mjs")).unwrap();
    assert!(set_ver.contains("crates/suji-mcp/Cargo.toml"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn stop_synchronously_releases_port_for_immediate_rebind() {
    let (base, store) = temp_store("stop-rebind");
    let token = "f".repeat(64);
    let rt_handle = tokio::runtime::Handle::current();

    // 先申请一个当前可用的临时端口，再立即停止释放
    let init_cfg = save_mcp_config(
        store.config_dir(),
        McpConfig {
            enabled: true,
            mode: McpMode::Readonly,
            port: 0,
            token: token.clone(),
            ..Default::default()
        },
    )
    .unwrap();
    let initial =
        McpHttpServer::start_with_store(store.clone(), init_cfg, rt_handle.clone(), None).unwrap();
    let target_port = initial.port;
    tokio::task::spawn_blocking(move || initial.stop())
        .await
        .unwrap();

    // 连续 10 次“停止后零延迟立即重绑”，必须每次精准回到同一个 target_port
    for round in 0..10 {
        let cfg = save_mcp_config(
            store.config_dir(),
            McpConfig {
                enabled: true,
                mode: if round % 2 == 0 {
                    McpMode::Readonly
                } else {
                    McpMode::SafeWrite
                },
                port: target_port,
                token: token.clone(),
                ..Default::default()
            },
        )
        .unwrap();
        let handle =
            McpHttpServer::start_with_store(store.clone(), cfg, rt_handle.clone(), None).unwrap();
        assert_eq!(
            handle.port, target_port,
            "round {round} 发生了端口漂移: expected={target_port}, actual={}",
            handle.port
        );
        tokio::task::spawn_blocking(move || handle.stop())
            .await
            .unwrap();
    }

    let _ = fs::remove_dir_all(&base);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn in_place_config_update_applies_mode_and_token_without_rebinding() {
    let (base, store) = temp_store("inplace-reload");
    let token1 = "1".repeat(64);
    let token2 = "2".repeat(64);

    let cfg1 = save_mcp_config(
        store.config_dir(),
        McpConfig {
            enabled: true,
            mode: McpMode::Readonly,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: "AI整理".into(),
            port: 0,
            token: token1.clone(),
        },
    )
    .unwrap();

    let handle = McpHttpServer::start_with_store(
        store.clone(),
        cfg1,
        tokio::runtime::Handle::current(),
        None,
    )
    .unwrap();
    let bound_port = handle.port;
    assert!(handle.is_running());
    let runtime_before = read_runtime_info(store.config_dir()).unwrap();

    // 1. 只读模式下 token1 调用 suji_create_note 必须被拒绝
    let create_payload = r#"{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"suji_create_note","arguments":{"title":"原地热更新测试","content":"正文"}}}"#.as_bytes();
    let req_ro = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{bound_port}\r\nAuthorization: Bearer {token1}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        create_payload.len()
    );
    let mut ro_bytes = req_ro.into_bytes();
    ro_bytes.extend_from_slice(create_payload);
    let (s_ro, _, b_ro) = tokio::task::spawn_blocking(move || send_http_raw(bound_port, &ro_bytes))
        .await
        .unwrap();
    assert_eq!(s_ro, 200);
    let ro_json: Value = serde_json::from_slice(&b_ro).unwrap();
    assert_eq!(ro_json["result"]["isError"], true);
    assert_eq!(
        ro_json["result"]["structuredContent"]["error"]["code"],
        "mode_readonly"
    );

    // 2. 不停服务、不重绑端口，原地更新为 SafeWrite + token2
    let cfg2 = save_mcp_config(
        store.config_dir(),
        McpConfig {
            enabled: true,
            mode: McpMode::SafeWrite,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: "AI整理".into(),
            port: bound_port,
            token: token2.clone(),
        },
    )
    .unwrap();
    handle.update_config(cfg2).unwrap();
    assert_eq!(handle.port, bound_port);
    let runtime_after = read_runtime_info(store.config_dir()).unwrap();
    assert_eq!(runtime_after.started_at_ms, runtime_before.started_at_ms);

    // 3. 旧 token1 应立即失效返回 401
    let req_old = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{bound_port}\r\nAuthorization: Bearer {token1}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
    );
    let (s_old, _, _) =
        tokio::task::spawn_blocking(move || send_http_raw(bound_port, req_old.as_bytes()))
            .await
            .unwrap();
    assert_eq!(s_old, 401);

    // 4. 新 token2 在同一端口立即可执行安全写入
    let req_rw = format!(
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{bound_port}\r\nAuthorization: Bearer {token2}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        create_payload.len()
    );
    let mut rw_bytes = req_rw.into_bytes();
    rw_bytes.extend_from_slice(create_payload);
    let (s_rw, _, b_rw) = tokio::task::spawn_blocking(move || send_http_raw(bound_port, &rw_bytes))
        .await
        .unwrap();
    assert_eq!(s_rw, 200);
    let rw_json: Value = serde_json::from_slice(&b_rw).unwrap();
    assert_eq!(rw_json["result"]["isError"], false);
    assert_eq!(
        rw_json["result"]["structuredContent"]["note"]["title"],
        "原地热更新测试"
    );

    tokio::task::spawn_blocking(move || handle.stop())
        .await
        .unwrap();
    let _ = fs::remove_dir_all(&base);
}
