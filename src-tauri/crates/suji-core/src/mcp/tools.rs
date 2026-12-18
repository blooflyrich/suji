//! MCP 13 个工具的契约定义、参数校验、写入前快照护栏与执行分发。

use std::{
    collections::{BTreeMap, HashMap},
    path::Path,
};

use chrono::{DateTime, NaiveDate, TimeZone, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::{
    data::sidecars::OcrSidecarV1,
    mcp::{
        audit::{McpAuditEntry, McpAuditLog},
        config::{normalize_write_category, McpConfig, McpMode},
        policy::{McpToolError, PolicyGate, MASKED_PLACEHOLDER},
    },
    search::{MatchSource, SearchNotesV2Request, SearchScope},
    services::notes::{
        normalize_kind, normalize_privacy, normalize_tags, Note, NoteMetadata, NoteStore,
        SaveNoteRequest, AUTO_TODO_TAG,
    },
};

#[derive(Debug, Clone)]
pub struct McpExecContext {
    pub actor: String,
}

impl Default for McpExecContext {
    fn default() -> Self {
        Self {
            actor: "mcp".to_string(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct McpMutation {
    pub note_id: Option<String>,
    pub updated_at: Option<DateTime<Utc>>,
}

#[derive(Debug, Clone)]
pub struct McpToolOutcome {
    pub payload: Value,
    pub mutation: Option<McpMutation>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct McpToolDefinition {
    pub name: &'static str,
    pub description: &'static str,
    pub input_schema: Value,
}

const ALL_TOOL_NAMES: &[&str] = &[
    "suji_search_notes",
    "suji_get_note",
    "suji_list_notes",
    "suji_list_tags",
    "suji_list_categories",
    "suji_get_image_ocr",
    "suji_get_recent_notes",
    "suji_list_snapshots",
    "suji_create_note",
    "suji_append_note",
    "suji_add_tags",
    "suji_toggle_todo",
    "suji_restore_snapshot",
];

pub fn all_tool_names() -> &'static [&'static str] {
    ALL_TOOL_NAMES
}

/// 按当前权限模式列出对外暴露的 MCP 工具定义（严禁暴露任何删稿/改隐私/解锁暗匣工具）。
pub fn list_tool_definitions(config: &McpConfig) -> Vec<McpToolDefinition> {
    let mut defs = vec![
        McpToolDefinition {
            name: "suji_search_notes",
            description: "Search visible notes with full-text keywords and structured filters (tags, category, has_image, has_ocr, has_todo, date range). Vault notes are strictly invisible.",
            input_schema: json!({
                "type": "object",
                "properties": {
                    "query": { "type": "string", "description": "Search query text (supports tag:, cat:, has:ocr, has:todo, after:, before:)." },
                    "tags": { "type": "array", "items": { "type": "string" } },
                    "category": { "type": "string" },
                    "kind": { "type": "string", "enum": ["markdown", "plain"] },
                    "has_image": { "type": "boolean" },
                    "has_audio": { "type": "boolean" },
                    "has_ocr": { "type": "boolean" },
                    "has_todo": { "type": "boolean" },
                    "after": { "description": "Start date (YYYY-MM-DD, RFC3339, or Unix ms)" },
                    "before": { "description": "End date (YYYY-MM-DD, RFC3339, or Unix ms)" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100, "default": 20 }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_get_note",
            description: "Read a visible note's metadata, content, and associated image OCR results.",
            input_schema: json!({
                "type": "object",
                "required": ["id"],
                "properties": {
                    "id": { "type": "string" },
                    "include_ocr": { "type": "boolean", "default": true }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_list_notes",
            description: "List visible notes filtered by optional category prefix or tag prefix with pagination and sorting.",
            input_schema: json!({
                "type": "object",
                "properties": {
                    "category": { "type": "string" },
                    "tag": { "type": "string" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100, "default": 20 },
                    "offset": { "type": "integer", "minimum": 0, "default": 0 },
                    "sort": {
                        "type": "string",
                        "enum": ["updated_desc", "updated_asc", "created_desc", "created_asc", "title_asc"],
                        "default": "updated_desc"
                    }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_list_tags",
            description: "List tags and note counts aggregated strictly from visible notes.",
            input_schema: json!({
                "type": "object",
                "properties": {
                    "prefix": { "type": "string" }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_list_categories",
            description: "List visible categories and note counts.",
            input_schema: json!({
                "type": "object",
                "properties": {}
            }),
        },
        McpToolDefinition {
            name: "suji_get_image_ocr",
            description: "Read offline OCR text sidecar(s) for images referenced by a visible note.",
            input_schema: json!({
                "type": "object",
                "required": ["note_id"],
                "properties": {
                    "note_id": { "type": "string" },
                    "media_ref": { "type": "string" }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_get_recent_notes",
            description: "List recently updated visible notes within the last N days.",
            input_schema: json!({
                "type": "object",
                "properties": {
                    "days": { "type": "integer", "minimum": 1, "maximum": 365, "default": 7 },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100, "default": 20 }
                }
            }),
        },
        McpToolDefinition {
            name: "suji_list_snapshots",
            description: "List local pre-modification safety snapshots for a visible note.",
            input_schema: json!({
                "type": "object",
                "required": ["id"],
                "properties": {
                    "id": { "type": "string" }
                }
            }),
        },
    ];

    if config.mode == McpMode::SafeWrite {
        defs.extend([
            McpToolDefinition {
                name: "suji_create_note",
                description: "Create a new public note (privacy is always public and default write tag/category may apply).",
                input_schema: json!({
                    "type": "object",
                    "required": ["title", "content"],
                    "properties": {
                        "title": { "type": "string" },
                        "content": { "type": "string" },
                        "category": { "type": "string" },
                        "tags": { "type": "array", "items": { "type": "string" } },
                        "kind": { "type": "string", "enum": ["markdown", "plain"], "default": "markdown" }
                    }
                }),
            },
            McpToolDefinition {
                name: "suji_append_note",
                description: "Safely append text to a public note (end of note or under a Markdown heading) after creating a local snapshot.",
                input_schema: json!({
                    "type": "object",
                    "required": ["id", "content"],
                    "properties": {
                        "id": { "type": "string" },
                        "content": { "type": "string" },
                        "heading": { "type": "string" }
                    }
                }),
            },
            McpToolDefinition {
                name: "suji_add_tags",
                description: "Append tags to a public note without removing existing tags, after creating a local snapshot.",
                input_schema: json!({
                    "type": "object",
                    "required": ["id", "tags"],
                    "properties": {
                        "id": { "type": "string" },
                        "tags": { "type": "array", "items": { "type": "string" }, "minItems": 1 }
                    }
                }),
            },
            McpToolDefinition {
                name: "suji_toggle_todo",
                description: "Toggle a single GFM checklist item in a public markdown note after creating a local snapshot.",
                input_schema: json!({
                    "type": "object",
                    "required": ["id", "line_text_or_index", "checked"],
                    "properties": {
                        "id": { "type": "string" },
                        "line_text_or_index": {
                            "description": "0-based checklist item index (integer) or item text substring/exact match (string)."
                        },
                        "checked": { "type": "boolean" }
                    }
                }),
            },
            McpToolDefinition {
                name: "suji_restore_snapshot",
                description: "Rollback a public note to a local safety snapshot (saves a pre_restore snapshot first).",
                input_schema: json!({
                    "type": "object",
                    "required": ["id", "snapshot_id"],
                    "properties": {
                        "id": { "type": "string" },
                        "snapshot_id": { "type": "string" }
                    }
                }),
            },
        ]);
    }

    defs
}

fn is_write_tool(name: &str) -> bool {
    matches!(
        name,
        "suji_create_note"
            | "suji_append_note"
            | "suji_add_tags"
            | "suji_toggle_todo"
            | "suji_restore_snapshot"
    )
}

/// 分发执行任意 MCP 工具并自动写入审计日志（写操作与被拒操作必记，检索可选记）。
pub fn call_tool(
    store: &NoteStore,
    config: &McpConfig,
    ctx: &McpExecContext,
    name: &str,
    arguments: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let audit = McpAuditLog::from_data_dir(store.data_dir());
    let arg_note_id = extract_note_id_hint(&arguments);

    let result = match name {
        "suji_search_notes" => exec_search_notes(store, config, arguments),
        "suji_get_note" => exec_get_note(store, config, arguments),
        "suji_list_notes" => exec_list_notes(store, config, arguments),
        "suji_list_tags" => exec_list_tags(store, config, arguments),
        "suji_list_categories" => exec_list_categories(store, config),
        "suji_get_image_ocr" => exec_get_image_ocr(store, config, arguments),
        "suji_get_recent_notes" => exec_get_recent_notes(store, config, arguments),
        "suji_list_snapshots" => exec_list_snapshots(store, config, arguments),
        "suji_create_note" => exec_create_note(store, config, arguments),
        "suji_append_note" => exec_append_note(store, config, ctx, arguments),
        "suji_add_tags" => exec_add_tags(store, config, ctx, arguments),
        "suji_toggle_todo" => exec_toggle_todo(store, config, ctx, arguments),
        "suji_restore_snapshot" => exec_restore_snapshot(store, config, ctx, arguments),
        _ => Err(McpToolError::new(
            "unknown_tool",
            format!("未注册的 MCP 工具: {name}"),
        )),
    };

    match &result {
        Ok(outcome) => {
            if is_write_tool(name) {
                let note_id = outcome
                    .mutation
                    .as_ref()
                    .and_then(|m| m.note_id.clone())
                    .or_else(|| {
                        outcome
                            .payload
                            .get("note")
                            .and_then(|n| n.get("id"))
                            .and_then(|v| v.as_str())
                            .map(str::to_string)
                    })
                    .or(arg_note_id);
                let snapshot_id = outcome
                    .payload
                    .get("snapshotId")
                    .or_else(|| outcome.payload.get("preRestoreSnapshotId"))
                    .and_then(|v| v.as_str())
                    .map(str::to_string);
                let mut entry = McpAuditEntry::new(
                    name,
                    "write",
                    &ctx.actor,
                    true,
                    format!("{name} succeeded"),
                );
                if let Some(nid) = note_id {
                    entry = entry.with_note(nid);
                }
                if let Some(sid) = snapshot_id {
                    entry = entry.with_snapshot(sid);
                }
                let _ = audit.append(&entry);
            } else if name == "suji_search_notes" {
                let count = outcome
                    .payload
                    .get("total")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(0);
                let entry = McpAuditEntry::new(
                    name,
                    "read",
                    &ctx.actor,
                    true,
                    format!("search returned {count} hit(s)"),
                );
                let _ = audit.append(&entry);
            }
        }
        Err(err) => {
            let action = if err.code == "mode_readonly"
                || err.code == "write_not_allowed"
                || is_write_tool(name)
            {
                "denied"
            } else {
                "read"
            };
            // note_not_found 绝不把传入的潜在暗匣 ID 写入可能暴露的审计摘要细节，只保留状态码
            let mut entry = McpAuditEntry::new(
                name,
                action,
                &ctx.actor,
                false,
                format!("{name} failed: {}", err.code),
            )
            .with_error_code(&err.code);
            if err.code != "note_not_found" {
                if let Some(nid) = arg_note_id {
                    entry = entry.with_note(nid);
                }
            }
            let _ = audit.append(&entry);
        }
    }

    result
}

fn extract_note_id_hint(args: &Value) -> Option<String> {
    args.get("id")
        .or_else(|| args.get("note_id"))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn parse_args<T: for<'de> Deserialize<'de>>(args: Value) -> Result<T, McpToolError> {
    let normalized = if args.is_null() { json!({}) } else { args };
    serde_json::from_value(normalized)
        .map_err(|e| McpToolError::invalid_params(format!("参数解析失败: {e}")))
}

fn parse_time_bound_ms(raw: Option<&Value>, end_of_day: bool) -> Result<Option<i64>, McpToolError> {
    let Some(val) = raw else {
        return Ok(None);
    };
    if val.is_null() {
        return Ok(None);
    }
    if let Some(ms) = val.as_i64() {
        return Ok(Some(ms));
    }
    if let Some(s) = val.as_str() {
        let trimmed = s.trim();
        if trimmed.is_empty() {
            return Ok(None);
        }
        if let Ok(ms) = trimmed.parse::<i64>() {
            return Ok(Some(ms));
        }
        if let Ok(dt) = DateTime::parse_from_rfc3339(trimmed) {
            return Ok(Some(dt.timestamp_millis()));
        }
        if let Ok(date) = NaiveDate::parse_from_str(trimmed, "%Y-%m-%d") {
            let time = if end_of_day {
                date.and_hms_milli_opt(23, 59, 59, 999)
            } else {
                date.and_hms_milli_opt(0, 0, 0, 0)
            }
            .ok_or_else(|| McpToolError::invalid_params(format!("非法日期: {trimmed}")))?;
            return Ok(Some(Utc.from_utc_datetime(&time).timestamp_millis()));
        }
        return Err(McpToolError::invalid_params(format!(
            "无法解析时间参数 {trimmed:?}，请使用 YYYY-MM-DD、RFC3339 或 Unix 毫秒时间戳"
        )));
    }
    Err(McpToolError::invalid_params("时间参数类型非法"))
}

fn clamp_limit(raw: Option<usize>, default: usize) -> usize {
    raw.unwrap_or(default).clamp(1, 100)
}

fn match_segment_prefix(actual: &str, prefix: &str) -> bool {
    let a = actual.trim().trim_matches('/').to_lowercase();
    let p = prefix
        .trim()
        .trim_start_matches(['#', '＃'])
        .trim_matches('/')
        .to_lowercase();
    if p.is_empty() {
        return true;
    }
    a == p || a.starts_with(&format!("{p}/"))
}

fn format_note_meta_summary(meta: &NoteMetadata) -> Value {
    let masked = PolicyGate::is_masked(meta);
    json!({
        "id": meta.id,
        "title": meta.title,
        "category": meta.category,
        "kind": normalize_kind(&meta.kind),
        "tags": meta.tags,
        "pinned": meta.pinned,
        "privacy": normalize_privacy(&meta.privacy),
        "masked": masked,
        "preview": PolicyGate::sanitize_preview(meta),
        "wordCount": meta.word_count,
        "hasAudio": if masked { false } else { meta.has_audio },
        "coverImage": if masked { Value::Null } else { meta.cover_image.as_ref().map(|s| json!(s)).unwrap_or(Value::Null) },
        "createdAt": meta.created_at.to_rfc3339(),
        "updatedAt": meta.updated_at.to_rfc3339(),
    })
}

fn match_source_name(src: MatchSource) -> &'static str {
    match src {
        MatchSource::Title => "title",
        MatchSource::Tag => "tag",
        MatchSource::Category => "category",
        MatchSource::Body => "body",
        MatchSource::Ocr => "ocr",
        MatchSource::Transcript => "transcript",
    }
}

#[derive(Debug, Default, Deserialize)]
struct SearchArgs {
    #[serde(default)]
    query: String,
    #[serde(default)]
    tags: Option<Vec<String>>,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    kind: Option<String>,
    #[serde(default)]
    has_image: Option<bool>,
    #[serde(default)]
    has_audio: Option<bool>,
    #[serde(default)]
    has_ocr: Option<bool>,
    #[serde(default)]
    has_todo: Option<bool>,
    #[serde(default)]
    after: Option<Value>,
    #[serde(default)]
    before: Option<Value>,
    #[serde(default)]
    limit: Option<usize>,
}

fn exec_search_notes(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: SearchArgs = parse_args(args)?;
    let limit = clamp_limit(args.limit, 20);
    let after_ms = parse_time_bound_ms(args.after.as_ref(), false)?;
    let before_ms = parse_time_bound_ms(args.before.as_ref(), true)?;

    // 多取候选以防部分命中为未授权 masked 过滤后不足 limit
    let req = SearchNotesV2Request {
        query: args.query,
        scope: Some(SearchScope::Public),
        tags: args.tags,
        category_prefix: args.category,
        kind: args.kind,
        has_image: args.has_image,
        has_audio: args.has_audio,
        has_ocr: args.has_ocr,
        has_todo: args.has_todo,
        after_ms,
        before_ms,
        limit: Some((limit * 4).clamp(50, 500)),
    };
    let parsed_query = req.into_search_query();
    let hits = store
        .search_notes_v2(&parsed_query)
        .map_err(McpToolError::internal)?;

    let all_meta = store
        .list_all_metadata_raw()
        .map_err(McpToolError::internal)?;
    let meta_map: HashMap<&str, &NoteMetadata> =
        all_meta.iter().map(|m| (m.id.as_str(), m)).collect();

    let mut results = Vec::new();
    for hit in hits {
        let Some(meta) = meta_map.get(hit.id.as_str()).copied() else {
            continue;
        };
        if !PolicyGate::is_note_visible(meta, config) {
            continue;
        }
        let is_masked = PolicyGate::is_masked(meta);
        let sources: Vec<&'static str> = hit
            .matched_sources
            .into_iter()
            .filter(|src| {
                !is_masked
                    || matches!(
                        src,
                        MatchSource::Title | MatchSource::Tag | MatchSource::Category
                    )
            })
            .map(match_source_name)
            .collect();
        let snippet = if is_masked {
            MASKED_PLACEHOLDER.to_string()
        } else {
            hit.snippet
        };
        let matched_media_path = if is_masked {
            None
        } else {
            hit.matched_media_path
        };

        results.push(json!({
            "id": meta.id,
            "title": meta.title,
            "category": meta.category,
            "tags": meta.tags,
            "kind": normalize_kind(&meta.kind),
            "privacy": normalize_privacy(&meta.privacy),
            "masked": is_masked,
            "score": hit.score,
            "snippet": snippet,
            "matchedSources": sources,
            "matchedMediaPath": matched_media_path,
            "updatedAt": meta.updated_at.to_rfc3339(),
        }));
        if results.len() >= limit {
            break;
        }
    }

    Ok(McpToolOutcome {
        payload: json!({
            "total": results.len(),
            "hits": results,
        }),
        mutation: None,
    })
}

#[derive(Debug, Deserialize)]
struct GetNoteArgs {
    id: String,
    #[serde(default = "default_true")]
    include_ocr: bool,
}

fn default_true() -> bool {
    true
}

fn collect_note_ocr_entries(store: &NoteStore, note_id: &str) -> Result<Vec<Value>, McpToolError> {
    let refs = store
        .list_note_image_refs(note_id)
        .map_err(McpToolError::internal)?;
    let mut items = Vec::new();
    for (media_ref, _abs, sha256) in refs {
        let sidecar: Option<OcrSidecarV1> = store
            .load_ocr_sidecar(&sha256)
            .map_err(McpToolError::internal)?;
        items.push(json!({
            "mediaRef": media_ref,
            "mediaSha256": sha256,
            "hasOcr": sidecar.as_ref().is_some_and(|s| s.status == "ok"),
            "status": sidecar.as_ref().map(|s| s.status.as_str()).unwrap_or("pending"),
            "text": sidecar.as_ref().map(|s| s.text.as_str()).unwrap_or(""),
            "language": sidecar.as_ref().map(|s| s.language.as_str()).unwrap_or(""),
        }));
    }
    Ok(items)
}

fn exec_get_note(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: GetNoteArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_read(store, config, &args.id)?;
    let is_masked = PolicyGate::is_masked(&meta);

    if is_masked {
        return Ok(McpToolOutcome {
            payload: json!({
                "id": meta.id,
                "title": meta.title,
                "category": meta.category,
                "kind": normalize_kind(&meta.kind),
                "tags": meta.tags,
                "pinned": meta.pinned,
                "privacy": "masked",
                "masked": true,
                "wordCount": meta.word_count,
                "createdAt": meta.created_at.to_rfc3339(),
                "updatedAt": meta.updated_at.to_rfc3339(),
                "content": MASKED_PLACEHOLDER,
                "ocrItems": [],
            }),
            mutation: None,
        });
    }

    let note = store.read_note(&meta.id).map_err(McpToolError::internal)?;
    let ocr_items = if args.include_ocr {
        collect_note_ocr_entries(store, &note.id)?
    } else {
        Vec::new()
    };

    Ok(McpToolOutcome {
        payload: json!({
            "id": note.id,
            "title": note.title,
            "category": note.category,
            "kind": normalize_kind(&note.kind),
            "tags": note.tags,
            "pinned": note.pinned,
            "privacy": normalize_privacy(&note.privacy),
            "masked": false,
            "wordCount": note.word_count,
            "createdAt": note.created_at.to_rfc3339(),
            "updatedAt": note.updated_at.to_rfc3339(),
            "content": note.content,
            "ocrItems": ocr_items,
        }),
        mutation: None,
    })
}

#[derive(Debug, Default, Deserialize)]
struct ListNotesArgs {
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    tag: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
    #[serde(default)]
    offset: Option<usize>,
    #[serde(default)]
    sort: Option<String>,
}

fn exec_list_notes(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: ListNotesArgs = parse_args(args)?;
    let limit = clamp_limit(args.limit, 20);
    let offset = args.offset.unwrap_or(0);
    let sort = args.sort.as_deref().unwrap_or("updated_desc");
    if !matches!(
        sort,
        "updated_desc" | "updated_asc" | "created_desc" | "created_asc" | "title_asc"
    ) {
        return Err(McpToolError::invalid_params(format!(
            "不支持的排序方式: {sort}"
        )));
    }

    let all_meta = store
        .list_all_metadata_raw()
        .map_err(McpToolError::internal)?;
    let mut visible: Vec<NoteMetadata> = all_meta
        .into_iter()
        .filter(|m| PolicyGate::is_note_visible(m, config))
        .filter(|m| {
            args.category
                .as_deref()
                .map_or(true, |c| match_segment_prefix(&m.category, c))
        })
        .filter(|m| {
            args.tag.as_deref().map_or(true, |t| {
                let clean = t.trim().trim_start_matches(['#', '＃']);
                clean.is_empty() || m.tags.iter().any(|nt| match_segment_prefix(nt, clean))
            })
        })
        .collect();

    match sort {
        "updated_asc" => visible.sort_by(|a, b| a.updated_at.cmp(&b.updated_at)),
        "created_desc" => visible.sort_by(|a, b| b.created_at.cmp(&a.created_at)),
        "created_asc" => visible.sort_by(|a, b| a.created_at.cmp(&b.created_at)),
        "title_asc" => visible.sort_by(|a, b| a.title.to_lowercase().cmp(&b.title.to_lowercase())),
        _ => visible.sort_by(|a, b| b.updated_at.cmp(&a.updated_at)),
    }

    let total = visible.len();
    let notes: Vec<Value> = visible
        .into_iter()
        .skip(offset)
        .take(limit)
        .map(|m| format_note_meta_summary(&m))
        .collect();

    Ok(McpToolOutcome {
        payload: json!({
            "total": total,
            "offset": offset,
            "limit": limit,
            "notes": notes,
        }),
        mutation: None,
    })
}

#[derive(Debug, Default, Deserialize)]
struct ListTagsArgs {
    #[serde(default)]
    prefix: Option<String>,
}

fn exec_list_tags(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: ListTagsArgs = parse_args(args)?;
    let all_meta = store
        .list_all_metadata_raw()
        .map_err(McpToolError::internal)?;

    let mut counts: BTreeMap<String, usize> = BTreeMap::new();
    for meta in &all_meta {
        if !PolicyGate::is_note_visible(meta, config) {
            continue;
        }
        for tag in &meta.tags {
            if args
                .prefix
                .as_deref()
                .map_or(true, |p| match_segment_prefix(tag, p))
            {
                *counts.entry(tag.clone()).or_insert(0) += 1;
            }
        }
    }

    let mut items: Vec<(String, usize)> = counts.into_iter().collect();
    items.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

    let tags: Vec<Value> = items
        .into_iter()
        .map(|(tag, count)| json!({ "tag": tag, "count": count }))
        .collect();
    Ok(McpToolOutcome {
        payload: json!({
            "total": tags.len(),
            "tags": tags,
        }),
        mutation: None,
    })
}

fn exec_list_categories(
    store: &NoteStore,
    config: &McpConfig,
) -> Result<McpToolOutcome, McpToolError> {
    let all_meta = store
        .list_all_metadata_raw()
        .map_err(McpToolError::internal)?;
    let disk_categories = store.list_categories().map_err(McpToolError::internal)?;

    let mut visible_counts: BTreeMap<String, usize> = BTreeMap::new();
    let mut hidden_cats: Vec<String> = Vec::new();
    for meta in &all_meta {
        if PolicyGate::is_note_visible(meta, config) {
            *visible_counts.entry(meta.category.clone()).or_insert(0) += 1;
        } else if !meta.category.is_empty() {
            hidden_cats.push(meta.category.clone());
        }
    }

    // 把磁盘空分类也补进来，但必须严格排除包含隐藏（vault / 回收站 / 未授权 masked）笔记的分类，
    // 防止空目录统计暴露暗匣专属分类名。
    for cat in disk_categories {
        if visible_counts.contains_key(&cat) {
            continue;
        }
        let has_hidden_descendant = hidden_cats.iter().any(|hc| match_segment_prefix(hc, &cat));
        if !has_hidden_descendant {
            visible_counts.insert(cat, 0);
        }
    }

    let categories: Vec<Value> = visible_counts
        .into_iter()
        .map(|(category, count)| json!({ "category": category, "count": count }))
        .collect();
    Ok(McpToolOutcome {
        payload: json!({
            "total": categories.len(),
            "categories": categories,
        }),
        mutation: None,
    })
}

#[derive(Debug, Deserialize)]
struct GetImageOcrArgs {
    note_id: String,
    #[serde(default)]
    media_ref: Option<String>,
}

fn exec_get_image_ocr(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: GetImageOcrArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_read(store, config, &args.note_id)?;
    if PolicyGate::is_masked(&meta) {
        return Ok(McpToolOutcome {
            payload: json!({
                "noteId": meta.id,
                "masked": true,
                "items": [],
            }),
            mutation: None,
        });
    }

    let refs = store
        .list_note_image_refs(&meta.id)
        .map_err(McpToolError::internal)?;

    let target_ref = args
        .media_ref
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let selected: Vec<(String, String)> = if let Some(req_ref) = target_ref {
        let req_norm = req_ref.trim_start_matches('/');
        let matches: Vec<(String, String)> = refs
            .into_iter()
            .filter(|(rel, _, sha)| {
                let rel_norm = rel.trim_start_matches('/');
                rel == req_ref || rel_norm == req_norm || sha == req_ref
            })
            .map(|(rel, _, sha)| (rel, sha))
            .collect();
        if matches.is_empty() {
            return Err(McpToolError::new(
                "media_not_found",
                format!("该笔记未引用指定图片资源: {req_ref}"),
            ));
        }
        matches
    } else {
        refs.into_iter().map(|(rel, _, sha)| (rel, sha)).collect()
    };

    let mut items = Vec::with_capacity(selected.len());
    for (media_ref, sha256) in selected {
        let sidecar = store
            .load_ocr_sidecar(&sha256)
            .map_err(McpToolError::internal)?;
        items.push(json!({
            "mediaRef": media_ref,
            "mediaSha256": sha256,
            "hasOcr": sidecar.as_ref().is_some_and(|s| s.status == "ok"),
            "status": sidecar.as_ref().map(|s| s.status.as_str()).unwrap_or("pending"),
            "engine": sidecar.as_ref().map(|s| s.engine.as_str()).unwrap_or(""),
            "language": sidecar.as_ref().map(|s| s.language.as_str()).unwrap_or(""),
            "text": sidecar.as_ref().map(|s| s.text.as_str()).unwrap_or(""),
            "lines": sidecar.as_ref().map(|s| json!(s.lines)).unwrap_or_else(|| json!([])),
        }));
    }

    Ok(McpToolOutcome {
        payload: json!({
            "noteId": meta.id,
            "masked": false,
            "items": items,
        }),
        mutation: None,
    })
}

#[derive(Debug, Default, Deserialize)]
struct RecentNotesArgs {
    #[serde(default)]
    days: Option<i64>,
    #[serde(default)]
    limit: Option<usize>,
}

fn exec_get_recent_notes(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: RecentNotesArgs = parse_args(args)?;
    let days = args.days.unwrap_or(7).clamp(1, 365);
    let limit = clamp_limit(args.limit, 20);
    let cutoff_ms = Utc::now().timestamp_millis() - days * 24 * 60 * 60 * 1000;

    let all_meta = store
        .list_all_metadata_raw()
        .map_err(McpToolError::internal)?;
    let mut recent: Vec<NoteMetadata> = all_meta
        .into_iter()
        .filter(|m| PolicyGate::is_note_visible(m, config))
        .filter(|m| m.updated_at.timestamp_millis() >= cutoff_ms)
        .collect();
    recent.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));

    let notes: Vec<Value> = recent
        .into_iter()
        .take(limit)
        .map(|m| format_note_meta_summary(&m))
        .collect();

    Ok(McpToolOutcome {
        payload: json!({
            "days": days,
            "total": notes.len(),
            "notes": notes,
        }),
        mutation: None,
    })
}

#[derive(Debug, Deserialize)]
struct ListSnapshotsArgs {
    id: String,
}

fn exec_list_snapshots(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: ListSnapshotsArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_read(store, config, &args.id)?;
    let snapshots = store
        .list_note_snapshots(&meta.id)
        .map_err(McpToolError::internal)?;
    Ok(McpToolOutcome {
        payload: json!({
            "noteId": meta.id,
            "total": snapshots.len(),
            "snapshots": snapshots,
        }),
        mutation: None,
    })
}

#[derive(Debug, Deserialize)]
struct CreateNoteArgs {
    title: String,
    content: String,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    tags: Option<Vec<String>>,
    #[serde(default)]
    kind: Option<String>,
}

fn exec_create_note(
    store: &NoteStore,
    config: &McpConfig,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    PolicyGate::check_write_mode(config)?;
    let args: CreateNoteArgs = parse_args(args)?;

    let title = args.title.trim().to_string();
    if title.is_empty() {
        return Err(McpToolError::invalid_params("笔记标题不能为空"));
    }

    let raw_cat = args
        .category
        .as_deref()
        .unwrap_or(&config.default_write_category);
    let category = normalize_write_category(raw_cat).map_err(McpToolError::internal)?;
    let kind = args
        .kind
        .as_deref()
        .map(normalize_kind)
        .unwrap_or_else(|| "markdown".to_string());

    let mut note = store
        .create_note(SaveNoteRequest {
            title,
            content: args.content,
            category,
            kind,
        })
        .map_err(McpToolError::internal)?;

    let mut desired_tags = note.tags.clone();
    if let Some(extra) = args.tags {
        desired_tags.extend(extra);
    }
    if !config.default_write_tag.trim().is_empty() {
        desired_tags.push(config.default_write_tag.clone());
    }
    let normalized_tags = normalize_tags(desired_tags);
    if normalized_tags != note.tags {
        store
            .set_tags(&note.id, normalized_tags)
            .map_err(McpToolError::internal)?;
        note = store.read_note(&note.id).map_err(McpToolError::internal)?;
    }

    Ok(McpToolOutcome {
        mutation: Some(McpMutation {
            note_id: Some(note.id.clone()),
            updated_at: Some(note.updated_at),
        }),
        payload: json!({
            "note": note,
        }),
    })
}

#[derive(Debug, Deserialize)]
struct AppendNoteArgs {
    id: String,
    content: String,
    #[serde(default)]
    heading: Option<String>,
}

fn exec_append_note(
    store: &NoteStore,
    config: &McpConfig,
    ctx: &McpExecContext,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: AppendNoteArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_write(store, config, &args.id)?;
    if args.content.trim().is_empty() {
        return Err(McpToolError::invalid_params("追加内容不能为空"));
    }

    let current = store.read_note(&meta.id).map_err(McpToolError::internal)?;
    // 铁律：修改已有笔记前必须同步生成并落盘快照，失败即中止写入
    let snap = store
        .snapshot_store()
        .create_snapshot(&current, "mcp_append", &ctx.actor)
        .map_err(|e| McpToolError::snapshot_failed(format!("写前快照生成失败，已中止写入: {e}")))?;

    let heading = args
        .heading
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let next_content = append_content_to_note(&current.content, &args.content, heading);

    let updated = store
        .update_note(
            &meta.id,
            SaveNoteRequest {
                title: current.title,
                content: next_content,
                category: current.category,
                kind: current.kind,
            },
        )
        .map_err(McpToolError::internal)?;

    Ok(McpToolOutcome {
        mutation: Some(McpMutation {
            note_id: Some(updated.id.clone()),
            updated_at: Some(updated.updated_at),
        }),
        payload: json!({
            "snapshotId": snap.snapshot_id,
            "note": updated,
        }),
    })
}

#[derive(Debug, Deserialize)]
struct AddTagsArgs {
    id: String,
    tags: Vec<String>,
}

fn exec_add_tags(
    store: &NoteStore,
    config: &McpConfig,
    ctx: &McpExecContext,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: AddTagsArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_write(store, config, &args.id)?;
    let add_cleaned = normalize_tags(args.tags);
    if add_cleaned.is_empty() {
        return Err(McpToolError::invalid_params("至少提供一个有效印签"));
    }

    let current = store.read_note(&meta.id).map_err(McpToolError::internal)?;
    // 铁律：修改已有笔记前必须同步生成并落盘快照，失败即中止写入
    let snap = store
        .snapshot_store()
        .create_snapshot(&current, "mcp_tags", &ctx.actor)
        .map_err(|e| McpToolError::snapshot_failed(format!("写前快照生成失败，已中止写入: {e}")))?;

    let mut merged = current.tags.clone();
    merged.extend(add_cleaned);
    let updated_meta = store
        .set_tags(&meta.id, merged)
        .map_err(McpToolError::internal)?;

    Ok(McpToolOutcome {
        mutation: Some(McpMutation {
            note_id: Some(updated_meta.id.clone()),
            updated_at: Some(updated_meta.updated_at),
        }),
        payload: json!({
            "snapshotId": snap.snapshot_id,
            "id": updated_meta.id,
            "tags": updated_meta.tags,
            "updatedAt": updated_meta.updated_at.to_rfc3339(),
        }),
    })
}

#[derive(Debug, Deserialize)]
struct ToggleTodoArgs {
    id: String,
    line_text_or_index: Value,
    checked: bool,
}

fn exec_toggle_todo(
    store: &NoteStore,
    config: &McpConfig,
    ctx: &McpExecContext,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: ToggleTodoArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_write(store, config, &args.id)?;
    if normalize_kind(&meta.kind) == "plain" {
        return Err(McpToolError::invalid_params(
            "普通富文本笔记暂不支持行级待办切换，请改用 Markdown 笔记",
        ));
    }

    let current = store.read_note(&meta.id).map_err(McpToolError::internal)?;
    let toggle = toggle_todo_in_markdown(&current.content, &args.line_text_or_index, args.checked)?;

    if !toggle.changed {
        return Ok(McpToolOutcome {
            payload: json!({
                "changed": false,
                "snapshotId": Value::Null,
                "id": current.id,
                "matchedLine": toggle.matched_line,
                "todoIndex": toggle.todo_index,
                "checked": args.checked,
                "tags": current.tags,
            }),
            mutation: None,
        });
    }

    // 铁律：修改已有笔记前必须同步生成并落盘快照，失败即中止写入
    let snap = store
        .snapshot_store()
        .create_snapshot(&current, "mcp_todo", &ctx.actor)
        .map_err(|e| McpToolError::snapshot_failed(format!("写前快照生成失败，已中止写入: {e}")))?;

    let updated = store
        .update_note(
            &meta.id,
            SaveNoteRequest {
                title: current.title,
                content: toggle.next_content,
                category: current.category,
                kind: current.kind,
            },
        )
        .map_err(McpToolError::internal)?;

    Ok(McpToolOutcome {
        mutation: Some(McpMutation {
            note_id: Some(updated.id.clone()),
            updated_at: Some(updated.updated_at),
        }),
        payload: json!({
            "changed": true,
            "snapshotId": snap.snapshot_id,
            "id": updated.id,
            "matchedLine": toggle.matched_line,
            "todoIndex": toggle.todo_index,
            "checked": args.checked,
            "hasTodoTag": updated.tags.iter().any(|t| t == AUTO_TODO_TAG),
            "tags": updated.tags,
            "updatedAt": updated.updated_at.to_rfc3339(),
        }),
    })
}

#[derive(Debug, Deserialize)]
struct RestoreSnapshotArgs {
    id: String,
    snapshot_id: String,
}

fn exec_restore_snapshot(
    store: &NoteStore,
    config: &McpConfig,
    ctx: &McpExecContext,
    args: Value,
) -> Result<McpToolOutcome, McpToolError> {
    let args: RestoreSnapshotArgs = parse_args(args)?;
    let meta = PolicyGate::check_note_write(store, config, &args.id)?;
    let snap_id = args.snapshot_id.trim();
    if snap_id.is_empty() {
        return Err(McpToolError::invalid_params("snapshot_id 不能为空"));
    }

    let (restored, pre_restore) = store
        .restore_note_snapshot_with_backup(&meta.id, snap_id, &ctx.actor)
        .map_err(|e| {
            if e.code == "snapshotNotFound" {
                McpToolError::new("snapshot_not_found", e.message)
            } else {
                McpToolError::internal(e)
            }
        })?;

    Ok(McpToolOutcome {
        mutation: Some(McpMutation {
            note_id: Some(restored.id.clone()),
            updated_at: Some(restored.updated_at),
        }),
        payload: json!({
            "restoredSnapshotId": snap_id,
            "preRestoreSnapshotId": pre_restore.snapshot_id,
            "note": restored,
        }),
    })
}

/// 辅助读取单篇公开资源（供 `resources/read` 复用相同隐私脱敏规则）。
pub fn read_note_resource_payload(
    store: &NoteStore,
    config: &McpConfig,
    note_id: &str,
) -> Result<Note, McpToolError> {
    let meta = PolicyGate::check_note_read(store, config, note_id)?;
    let mut note = store.read_note(&meta.id).map_err(McpToolError::internal)?;
    if PolicyGate::is_masked(&meta) {
        note.content = MASKED_PLACEHOLDER.to_string();
    }
    Ok(note)
}

/// 验证并解析物理快照文件存储路径（测试辅助，无业务逻辑变更）。
pub fn history_note_dir_for_check(
    store: &NoteStore,
    note_id: &str,
) -> Result<std::path::PathBuf, McpToolError> {
    store
        .snapshot_store()
        .note_history_dir(note_id)
        .map_err(McpToolError::internal)
}

// ==================== Markdown 标题安全追加与待办精准切换 ====================

fn detect_line_ending(text: &str) -> &'static str {
    if text.contains("\r\n") {
        "\r\n"
    } else {
        "\n"
    }
}

fn parse_atx_heading(line: &str) -> Option<(usize, &str)> {
    let trimmed = line.trim_start_matches(' ');
    let hashes = trimmed.bytes().take_while(|&b| b == b'#').count();
    if !(1..=6).contains(&hashes) {
        return None;
    }
    let after = &trimmed[hashes..];
    if !after.is_empty() && !after.starts_with(' ') && !after.starts_with('\t') {
        return None;
    }
    let text = after.trim().trim_end_matches('#').trim();
    if text.is_empty() {
        return None;
    }
    Some((hashes, text))
}

fn append_content_to_note(existing: &str, append_raw: &str, heading: Option<&str>) -> String {
    let eol = detect_line_ending(existing);
    let append_norm = append_raw.trim_matches(['\r', '\n']);
    let Some(target_heading_raw) = heading else {
        if existing.trim().is_empty() {
            return format!("{append_norm}{eol}");
        }
        let base = existing.trim_end_matches(['\r', '\n']);
        return format!("{base}{eol}{eol}{append_norm}{eol}");
    };

    let parsed_req = parse_atx_heading(target_heading_raw);
    let (req_level, req_title) = match parsed_req {
        Some((lvl, txt)) => (Some(lvl), txt),
        None => (None, target_heading_raw.trim()),
    };

    let lines: Vec<&str> = existing
        .split('\n')
        .map(|l| l.strip_suffix('\r').unwrap_or(l))
        .collect();
    let mut fence: Option<(u8, usize)> = None;
    let mut target_idx: Option<(usize, usize)> = None;
    let mut insert_before_idx: Option<usize> = None;

    for (idx, raw_line) in lines.iter().enumerate() {
        let trimmed = raw_line.trim_start_matches([' ', '\t']);
        if let Some((fc, fl)) = fence {
            let leading = trimmed.bytes().take_while(|&b| b == fc).count();
            if leading >= fl && trimmed[leading..].trim().is_empty() {
                fence = None;
            }
            continue;
        } else if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            let fc = trimmed.as_bytes()[0];
            let fl = trimmed.bytes().take_while(|&b| b == fc).count();
            fence = Some((fc, fl));
            continue;
        }

        if let Some((lvl, txt)) = parse_atx_heading(raw_line) {
            if let Some((_, target_lvl)) = target_idx {
                if lvl <= target_lvl {
                    insert_before_idx = Some(idx);
                    break;
                }
            } else {
                let level_ok = req_level.map_or(true, |rl| rl == lvl);
                if level_ok && txt.eq_ignore_ascii_case(req_title) {
                    target_idx = Some((idx, lvl));
                }
            }
        }
    }

    if target_idx.is_none() {
        let heading_line = if parsed_req.is_some() {
            target_heading_raw.trim().to_string()
        } else {
            format!("## {req_title}")
        };
        if existing.trim().is_empty() {
            return format!("{heading_line}{eol}{eol}{append_norm}{eol}");
        }
        let base = existing.trim_end_matches(['\r', '\n']);
        return format!("{base}{eol}{eol}{heading_line}{eol}{eol}{append_norm}{eol}");
    }

    let boundary = insert_before_idx.unwrap_or(lines.len());
    let mut before_end = boundary;
    while before_end > 0 && lines[before_end - 1].trim().is_empty() {
        before_end -= 1;
    }

    let mut out_lines: Vec<String> = Vec::with_capacity(lines.len() + 4);
    for line in &lines[..before_end] {
        out_lines.push((*line).to_string());
    }
    if !out_lines.is_empty() {
        out_lines.push(String::new());
    }
    for l in append_norm.split('\n') {
        out_lines.push(l.strip_suffix('\r').unwrap_or(l).to_string());
    }
    if boundary < lines.len() {
        out_lines.push(String::new());
        for line in &lines[boundary..] {
            out_lines.push((*line).to_string());
        }
    }
    let joined = out_lines.join(eol);
    if existing.ends_with('\n') && !joined.ends_with('\n') {
        format!("{joined}{eol}")
    } else {
        joined
    }
}

struct TodoCandidate {
    line_index: usize,
    todo_index: usize,
    bracket_byte_offset: usize,
    current_checked: bool,
    item_text: String,
    full_line: String,
}

struct TodoToggleResult {
    changed: bool,
    todo_index: usize,
    matched_line: String,
    next_content: String,
}

fn parse_todo_line(line: &str) -> Option<(usize, bool, String)> {
    let mut byte_pos = 0usize;
    let bytes = line.as_bytes();
    while byte_pos < bytes.len() && matches!(bytes[byte_pos], b' ' | b'\t') {
        byte_pos += 1;
    }
    loop {
        if bytes.get(byte_pos) == Some(&b'>') {
            byte_pos += 1;
            while byte_pos < bytes.len() && matches!(bytes[byte_pos], b' ' | b'\t') {
                byte_pos += 1;
            }
        } else {
            break;
        }
    }
    let rest = &line[byte_pos..];
    let after_marker_offset = match rest.as_bytes().first().copied() {
        Some(b'-' | b'*' | b'+') => {
            let tail = &rest[1..];
            if !(tail.starts_with(' ') || tail.starts_with('\t')) {
                return None;
            }
            let ws = tail
                .bytes()
                .take_while(|b| matches!(b, b' ' | b'\t'))
                .count();
            byte_pos + 1 + ws
        }
        Some(first) if first.is_ascii_digit() => {
            let digits = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
            if !(1..=9).contains(&digits) {
                return None;
            }
            let after_digits = &rest[digits..];
            if !(after_digits.starts_with('.') || after_digits.starts_with(')')) {
                return None;
            }
            let tail = &after_digits[1..];
            if !(tail.starts_with(' ') || tail.starts_with('\t')) {
                return None;
            }
            let ws = tail
                .bytes()
                .take_while(|b| matches!(b, b' ' | b'\t'))
                .count();
            byte_pos + digits + 1 + ws
        }
        _ => return None,
    };

    let after_marker = &line[after_marker_offset..];
    let ab = after_marker.as_bytes();
    if ab.len() < 3 || ab[0] != b'[' || ab[2] != b']' {
        return None;
    }
    if !after_marker[3..]
        .chars()
        .next()
        .map_or(true, char::is_whitespace)
    {
        return None;
    }
    let current_checked = match ab[1] {
        b' ' => false,
        b'x' | b'X' => true,
        _ => return None,
    };
    let item_text = after_marker[3..].trim().to_string();
    Some((after_marker_offset, current_checked, item_text))
}

fn toggle_todo_in_markdown(
    content: &str,
    selector: &Value,
    target_checked: bool,
) -> Result<TodoToggleResult, McpToolError> {
    let lines_with_eol: Vec<&str> = content.split_inclusive('\n').collect();
    let mut fence: Option<(u8, usize)> = None;
    let mut candidates: Vec<TodoCandidate> = Vec::new();

    for (line_idx, raw_with_eol) in lines_with_eol.iter().enumerate() {
        let line = raw_with_eol
            .strip_suffix('\n')
            .unwrap_or(raw_with_eol)
            .strip_suffix('\r')
            .unwrap_or_else(|| raw_with_eol.strip_suffix('\n').unwrap_or(raw_with_eol));
        let trimmed = line.trim_start_matches([' ', '\t']);
        if let Some((fc, fl)) = fence {
            let leading = trimmed.bytes().take_while(|&b| b == fc).count();
            if leading >= fl && trimmed[leading..].trim().is_empty() {
                fence = None;
            }
            continue;
        } else if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            let fc = trimmed.as_bytes()[0];
            let fl = trimmed.bytes().take_while(|&b| b == fc).count();
            fence = Some((fc, fl));
            continue;
        }
        if let Some((bracket_offset, current_checked, item_text)) = parse_todo_line(line) {
            let todo_index = candidates.len();
            candidates.push(TodoCandidate {
                line_index: line_idx,
                todo_index,
                bracket_byte_offset: bracket_offset,
                current_checked,
                item_text,
                full_line: line.to_string(),
            });
        }
    }

    if candidates.is_empty() {
        return Err(McpToolError::new(
            "todo_not_found",
            "该笔记不包含任何可切换的 Markdown 待办项",
        ));
    }

    let chosen: &TodoCandidate = if let Some(idx) = selector.as_u64() {
        let idx = idx as usize;
        candidates.get(idx).ok_or_else(|| {
            McpToolError::new(
                "todo_not_found",
                format!("待办下标 {idx} 超出范围（共 {} 项）", candidates.len()),
            )
        })?
    } else if let Some(raw_str) = selector.as_str() {
        let trimmed = raw_str.trim();
        if trimmed.is_empty() {
            return Err(McpToolError::invalid_params("line_text_or_index 不能为空"));
        }
        if let Ok(idx) = trimmed.parse::<usize>() {
            candidates.get(idx).ok_or_else(|| {
                McpToolError::new(
                    "todo_not_found",
                    format!("待办下标 {idx} 超出范围（共 {} 项）", candidates.len()),
                )
            })?
        } else {
            let needle_lower = trimmed.to_lowercase();
            let exact: Vec<&TodoCandidate> = candidates
                .iter()
                .filter(|c| {
                    c.item_text.eq_ignore_ascii_case(trimmed)
                        || c.full_line.trim().eq_ignore_ascii_case(trimmed)
                })
                .collect();
            if exact.len() == 1 {
                exact[0]
            } else if exact.len() > 1 {
                return Err(McpToolError::new(
                    "todo_ambiguous",
                    format!(
                        "存在 {} 条完全相同的待办项「{trimmed}」，请改用数字下标精确定位",
                        exact.len()
                    ),
                ));
            } else {
                let partial: Vec<&TodoCandidate> = candidates
                    .iter()
                    .filter(|c| {
                        c.item_text.to_lowercase().contains(&needle_lower)
                            || c.full_line.to_lowercase().contains(&needle_lower)
                    })
                    .collect();
                match partial.len() {
                    0 => {
                        return Err(McpToolError::new(
                            "todo_not_found",
                            format!("未找到匹配「{trimmed}」的待办项"),
                        ))
                    }
                    1 => partial[0],
                    n => {
                        return Err(McpToolError::new(
                            "todo_ambiguous",
                            format!("匹配「{trimmed}」的待办项有 {n} 条，请提供更精确文本或下标"),
                        ))
                    }
                }
            }
        }
    } else {
        return Err(McpToolError::invalid_params(
            "line_text_or_index 必须为非负整数下标或文本字符串",
        ));
    };

    if chosen.current_checked == target_checked {
        return Ok(TodoToggleResult {
            changed: false,
            todo_index: chosen.todo_index,
            matched_line: chosen.full_line.clone(),
            next_content: content.to_string(),
        });
    }

    let mut next_content = String::with_capacity(content.len() + 2);
    for (idx, raw_with_eol) in lines_with_eol.iter().enumerate() {
        if idx != chosen.line_index {
            next_content.push_str(raw_with_eol);
            continue;
        }
        let mark = if target_checked { 'x' } else { ' ' };
        let pos = chosen.bracket_byte_offset + 1;
        next_content.push_str(&raw_with_eol[..pos]);
        next_content.push(mark);
        next_content.push_str(&raw_with_eol[pos + 1..]);
    }

    Ok(TodoToggleResult {
        changed: true,
        todo_index: chosen.todo_index,
        matched_line: chosen.full_line.clone(),
        next_content,
    })
}

/// 辅助计算笔记库内给定相对路径是否在受支持的安全数据文件之内（供内部模块查询）。
pub fn audit_log_path(data_dir: &Path) -> std::path::PathBuf {
    McpAuditLog::from_data_dir(data_dir).path().to_path_buf()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn append_under_heading_respects_fences_and_creates_missing_section() {
        let src = "# 主标题\n\n```markdown\n## 总结\n假代码块标题\n```\n\n## 总结\n已有结论。\n\n## 下一步\n待推进。\n";
        let out = append_content_to_note(src, "- 补充一条", Some("总结"));
        assert!(out.contains("已有结论。\n\n- 补充一条\n\n## 下一步"));
        assert!(out.contains("```markdown\n## 总结\n假代码块标题\n```"));

        let created = append_content_to_note("# A\n正文\n", "新章节内容", Some("新小节"));
        assert!(created.ends_with("## 新小节\n\n新章节内容\n"));
    }

    #[test]
    fn toggle_todo_handles_index_text_and_ambiguity() {
        let src = "```md\n- [ ] 代码块伪待办\n```\n- [ ] 买牛奶\n  * [x] 写周报\n- [ ] 买苹果\n";
        let r1 = toggle_todo_in_markdown(src, &json!(0), true).unwrap();
        assert!(r1.changed);
        assert!(r1.next_content.contains("- [x] 买牛奶"));
        assert!(r1.next_content.contains("- [ ] 代码块伪待办"));

        let r2 = toggle_todo_in_markdown(&r1.next_content, &json!("写周报"), false).unwrap();
        assert!(r2.next_content.contains("  * [ ] 写周报"));

        let err = toggle_todo_in_markdown(src, &json!("买"), true)
            .err()
            .unwrap();
        assert_eq!(err.code, "todo_ambiguous");
    }
}
