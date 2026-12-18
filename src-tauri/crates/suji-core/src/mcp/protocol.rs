//! MCP JSON-RPC 2.0 协议分发（`initialize`、`tools/*`、`resources/*`、`ping`）。

use serde_json::{json, Value};

use crate::{
    mcp::{
        config::{McpConfig, MCP_PROTOCOL_VERSION},
        policy::{McpToolError, PolicyGate},
        tools::{
            call_tool, list_tool_definitions, read_note_resource_payload, McpExecContext,
            McpMutation,
        },
    },
    services::notes::NoteStore,
};

#[derive(Debug, Clone)]
pub struct McpDispatchResult {
    /// `None` 表示 JSON-RPC notification（HTTP 返回 202，stdio 不写响应行）。
    pub response: Option<Value>,
    /// 本次调用触发的写变更（用于驱动桌面前台事件与局域网同步/OCR 刷新）。
    pub mutation: Option<McpMutation>,
    /// 若本次为 `initialize`，透出客户端自我声明的名称。
    pub detected_client_name: Option<String>,
}

pub struct McpService;

impl McpService {
    pub fn handle_jsonrpc_value(
        store: &NoteStore,
        config: &McpConfig,
        actor: &str,
        request: Value,
    ) -> McpDispatchResult {
        if let Some(batch) = request.as_array() {
            if batch.is_empty() {
                return McpDispatchResult {
                    response: Some(jsonrpc_error(Value::Null, -32600, "Invalid Request", None)),
                    mutation: None,
                    detected_client_name: None,
                };
            }
            let mut responses = Vec::new();
            let mut last_mutation = None;
            let mut detected_client = None;
            for item in batch {
                let single = Self::handle_single(store, config, actor, item.clone());
                if single.mutation.is_some() {
                    last_mutation = single.mutation;
                }
                if single.detected_client_name.is_some() {
                    detected_client = single.detected_client_name;
                }
                if let Some(resp) = single.response {
                    responses.push(resp);
                }
            }
            return McpDispatchResult {
                response: if responses.is_empty() {
                    None
                } else {
                    Some(Value::Array(responses))
                },
                mutation: last_mutation,
                detected_client_name: detected_client,
            };
        }

        Self::handle_single(store, config, actor, request)
    }

    fn handle_single(
        store: &NoteStore,
        config: &McpConfig,
        actor: &str,
        request: Value,
    ) -> McpDispatchResult {
        let Some(obj) = request.as_object() else {
            return McpDispatchResult {
                response: Some(jsonrpc_error(Value::Null, -32600, "Invalid Request", None)),
                mutation: None,
                detected_client_name: None,
            };
        };

        let id = obj.get("id").cloned();
        let is_notification = id.is_none();
        let jsonrpc = obj.get("jsonrpc").and_then(|v| v.as_str());
        if jsonrpc != Some("2.0") {
            return McpDispatchResult {
                response: id.map(|req_id| {
                    jsonrpc_error(
                        req_id,
                        -32600,
                        "Invalid Request: jsonrpc must be \"2.0\"",
                        None,
                    )
                }),
                mutation: None,
                detected_client_name: None,
            };
        }

        let Some(method) = obj.get("method").and_then(|v| v.as_str()) else {
            return McpDispatchResult {
                response: id.map(|req_id| {
                    jsonrpc_error(req_id, -32600, "Invalid Request: missing method", None)
                }),
                mutation: None,
                detected_client_name: None,
            };
        };

        let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));

        // JSON-RPC notifications（无 id）：按 MCP 规范静默接收，不回传结果对象
        if is_notification || method.starts_with("notifications/") {
            return McpDispatchResult {
                response: None,
                mutation: None,
                detected_client_name: None,
            };
        }

        let req_id = id.unwrap_or(Value::Null);

        if method == "initialize" {
            let client_name = params
                .get("clientInfo")
                .and_then(|c| c.get("name"))
                .and_then(|n| n.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string);
            let result = json!({
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {
                    "tools": {
                        "listChanged": false
                    },
                    "resources": {
                        "subscribe": false,
                        "listChanged": false
                    }
                },
                "serverInfo": {
                    "name": "suji-mcp",
                    "version": env!("CARGO_PKG_VERSION")
                },
                "instructions": "Suji local-first notes MCP server. Vault notes are strictly excluded; write tools require safe_write mode and create local safety snapshots before modifying existing notes."
            });
            return McpDispatchResult {
                response: Some(jsonrpc_ok(req_id, result)),
                mutation: None,
                detected_client_name: client_name,
            };
        }

        if method == "ping" {
            return McpDispatchResult {
                response: Some(jsonrpc_ok(req_id, json!({}))),
                mutation: None,
                detected_client_name: None,
            };
        }

        if !config.enabled {
            return McpDispatchResult {
                response: Some(jsonrpc_error(
                    req_id,
                    -32001,
                    "Suji MCP server is disabled",
                    Some(json!({ "code": "mcp_disabled" })),
                )),
                mutation: None,
                detected_client_name: None,
            };
        }

        match method {
            "tools/list" => {
                let tools = list_tool_definitions(config);
                McpDispatchResult {
                    response: Some(jsonrpc_ok(req_id, json!({ "tools": tools }))),
                    mutation: None,
                    detected_client_name: None,
                }
            }
            "tools/call" => {
                let Some(tool_name) = params.get("name").and_then(|v| v.as_str()) else {
                    return McpDispatchResult {
                        response: Some(jsonrpc_error(
                            req_id,
                            -32602,
                            "Invalid params: missing tool name",
                            None,
                        )),
                        mutation: None,
                        detected_client_name: None,
                    };
                };
                let args = params
                    .get("arguments")
                    .cloned()
                    .unwrap_or_else(|| json!({}));
                let ctx = McpExecContext {
                    actor: actor.to_string(),
                };
                match call_tool(store, config, &ctx, tool_name, args) {
                    Ok(outcome) => {
                        let text = serde_json::to_string_pretty(&outcome.payload)
                            .unwrap_or_else(|_| outcome.payload.to_string());
                        McpDispatchResult {
                            response: Some(jsonrpc_ok(
                                req_id,
                                json!({
                                    "content": [
                                        {
                                            "type": "text",
                                            "text": text
                                        }
                                    ],
                                    "structuredContent": outcome.payload,
                                    "isError": false
                                }),
                            )),
                            mutation: outcome.mutation,
                            detected_client_name: None,
                        }
                    }
                    Err(err) => {
                        let err_payload = json!({
                            "error": {
                                "code": err.code,
                                "message": err.message,
                            }
                        });
                        let text = serde_json::to_string(&err_payload)
                            .unwrap_or_else(|_| err.message.clone());
                        McpDispatchResult {
                            response: Some(jsonrpc_ok(
                                req_id,
                                json!({
                                    "content": [
                                        {
                                            "type": "text",
                                            "text": text
                                        }
                                    ],
                                    "structuredContent": err_payload,
                                    "isError": true
                                }),
                            )),
                            mutation: None,
                            detected_client_name: None,
                        }
                    }
                }
            }
            "resources/list" => {
                let all_meta = match store.list_all_metadata_raw() {
                    Ok(list) => list,
                    Err(e) => {
                        return McpDispatchResult {
                            response: Some(jsonrpc_error(
                                req_id,
                                -32603,
                                e.message,
                                Some(json!({ "code": e.code })),
                            )),
                            mutation: None,
                            detected_client_name: None,
                        }
                    }
                };
                let mut visible: Vec<_> = all_meta
                    .into_iter()
                    .filter(|m| PolicyGate::is_note_visible(m, config))
                    .collect();
                visible.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));
                let resources: Vec<Value> = visible
                    .into_iter()
                    .take(200)
                    .map(|m| {
                        let title = if m.title.trim().is_empty() {
                            "未命名笔记"
                        } else {
                            m.title.as_str()
                        };
                        json!({
                            "uri": format!("suji://notes/{}", m.id),
                            "name": title,
                            "description": PolicyGate::sanitize_preview(&m),
                            "mimeType": "text/markdown"
                        })
                    })
                    .collect();
                McpDispatchResult {
                    response: Some(jsonrpc_ok(req_id, json!({ "resources": resources }))),
                    mutation: None,
                    detected_client_name: None,
                }
            }
            "resources/read" => {
                let Some(uri) = params.get("uri").and_then(|v| v.as_str()) else {
                    return McpDispatchResult {
                        response: Some(jsonrpc_error(
                            req_id,
                            -32602,
                            "Invalid params: missing resource uri",
                            None,
                        )),
                        mutation: None,
                        detected_client_name: None,
                    };
                };
                let Some(note_id) = uri.strip_prefix("suji://notes/") else {
                    return McpDispatchResult {
                        response: Some(jsonrpc_error(
                            req_id,
                            -32002,
                            "Resource not found",
                            Some(json!({ "code": "note_not_found" })),
                        )),
                        mutation: None,
                        detected_client_name: None,
                    };
                };
                match read_note_resource_payload(store, config, note_id) {
                    Ok(note) => McpDispatchResult {
                        response: Some(jsonrpc_ok(
                            req_id,
                            json!({
                                "contents": [
                                    {
                                        "uri": uri,
                                        "mimeType": if note.kind == "plain" { "text/plain" } else { "text/markdown" },
                                        "text": note.content
                                    }
                                ]
                            }),
                        )),
                        mutation: None,
                        detected_client_name: None,
                    },
                    Err(McpToolError { code, message }) => McpDispatchResult {
                        response: Some(jsonrpc_error(
                            req_id,
                            -32002,
                            message,
                            Some(json!({ "code": code })),
                        )),
                        mutation: None,
                        detected_client_name: None,
                    },
                }
            }
            _ => McpDispatchResult {
                response: Some(jsonrpc_error(
                    req_id,
                    -32601,
                    format!("Method not found: {method}"),
                    None,
                )),
                mutation: None,
                detected_client_name: None,
            },
        }
    }
}

pub fn jsonrpc_ok(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result,
    })
}

pub fn jsonrpc_error(
    id: Value,
    code: i32,
    message: impl Into<String>,
    data: Option<Value>,
) -> Value {
    let mut err = json!({
        "code": code,
        "message": message.into(),
    });
    if let Some(d) = data {
        err["data"] = d;
    }
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": err,
    })
}
