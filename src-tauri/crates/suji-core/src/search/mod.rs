//! 本地高速全文索引与结构化检索模块（v5.0+）。

pub mod index;
pub mod tokenizer;

use chrono::{NaiveDate, TimeZone, Utc};
use serde::{Deserialize, Serialize};

pub use index::{execute_search, flush_index, mark_dirty_all, mark_dirty_doc};
pub use tokenizer::{extract_search_snippet, normalize_search_text};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SearchScope {
    #[default]
    Public,
    VaultOnly,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SearchFilter {
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub category_prefix: Option<String>,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub has_image: Option<bool>,
    #[serde(default)]
    pub has_audio: Option<bool>,
    #[serde(default)]
    pub has_ocr: Option<bool>,
    #[serde(default)]
    pub has_todo: Option<bool>,
    #[serde(default)]
    pub after_ms: Option<i64>,
    #[serde(default)]
    pub before_ms: Option<i64>,
    #[serde(default)]
    pub scope: SearchScope,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SearchQuery {
    #[serde(default)]
    pub raw: String,
    #[serde(default)]
    pub text_terms: Vec<String>,
    #[serde(default)]
    pub filter: SearchFilter,
    #[serde(default)]
    pub limit: usize,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SearchNotesV2Request {
    #[serde(default)]
    pub query: String,
    #[serde(default)]
    pub scope: Option<SearchScope>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(default)]
    pub category_prefix: Option<String>,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub has_image: Option<bool>,
    #[serde(default)]
    pub has_audio: Option<bool>,
    #[serde(default)]
    pub has_ocr: Option<bool>,
    #[serde(default)]
    pub has_todo: Option<bool>,
    #[serde(default)]
    pub after_ms: Option<i64>,
    #[serde(default)]
    pub before_ms: Option<i64>,
    #[serde(default)]
    pub limit: Option<usize>,
}

impl SearchNotesV2Request {
    pub fn into_search_query(self) -> SearchQuery {
        let mut parsed = parse_search_query(&self.query, self.scope.unwrap_or(SearchScope::Public));
        if let Some(tags) = self.tags {
            for raw_tag in tags {
                let norm = normalize_search_text(&raw_tag);
                let cleaned = norm.trim_start_matches('#').trim().to_string();
                if !cleaned.is_empty() && !parsed.filter.tags.contains(&cleaned) {
                    parsed.filter.tags.push(cleaned);
                }
            }
        }
        if let Some(cat) = self.category_prefix {
            let norm = normalize_search_text(&cat);
            let cleaned = norm.trim_matches('/').to_string();
            if !cleaned.is_empty() {
                parsed.filter.category_prefix = Some(cleaned);
            }
        }
        if let Some(kind) = self.kind {
            let norm = normalize_search_text(&kind);
            if norm == "markdown" || norm == "plain" {
                parsed.filter.kind = Some(norm);
            }
        }
        if self.has_image.is_some() {
            parsed.filter.has_image = self.has_image;
        }
        if self.has_audio.is_some() {
            parsed.filter.has_audio = self.has_audio;
        }
        if self.has_ocr.is_some() {
            parsed.filter.has_ocr = self.has_ocr;
        }
        if self.has_todo.is_some() {
            parsed.filter.has_todo = self.has_todo;
        }
        if self.after_ms.is_some() {
            parsed.filter.after_ms = self.after_ms;
        }
        if self.before_ms.is_some() {
            parsed.filter.before_ms = self.before_ms;
        }
        parsed.limit = self.limit.unwrap_or(0);
        parsed
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MatchSource {
    Title,
    Tag,
    Category,
    Body,
    Ocr,
    Transcript,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NoteSearchHitV2 {
    pub id: String,
    pub snippet: String,
    pub score: u32,
    pub matched_sources: Vec<MatchSource>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub matched_media_path: Option<String>,
}

fn parse_date_ms(raw: &str, end_of_day: bool) -> Option<i64> {
    let date = NaiveDate::parse_from_str(raw.trim(), "%Y-%m-%d").ok()?;
    let time = if end_of_day {
        date.and_hms_milli_opt(23, 59, 59, 999)?
    } else {
        date.and_hms_milli_opt(0, 0, 0, 0)?
    };
    Some(Utc.from_utc_datetime(&time).timestamp_millis())
}

/// 解析混写检索表达式（兼容纯关键词检索及 `tag:` / `#` / `cat:` / `has:` / `kind:` / `after:` / `before:`）。
pub fn parse_search_query(raw: &str, scope: SearchScope) -> SearchQuery {
    let norm = normalize_search_text(raw);
    let mut filter = SearchFilter {
        scope,
        ..Default::default()
    };
    let mut text_terms = Vec::new();

    for token in norm.split_whitespace() {
        if let Some(val) = token.strip_prefix("tag:") {
            let cleaned = val.trim_start_matches('#').trim();
            if !cleaned.is_empty() {
                filter.tags.push(cleaned.to_string());
                continue;
            }
        }
        if let Some(val) = token
            .strip_prefix("cat:")
            .or_else(|| token.strip_prefix("category:"))
        {
            let cleaned = val.trim_matches('/');
            if !cleaned.is_empty() {
                filter.category_prefix = Some(cleaned.to_string());
                continue;
            }
        }
        if let Some(val) = token.strip_prefix("kind:") {
            if val == "markdown" || val == "plain" {
                filter.kind = Some(val.to_string());
                continue;
            }
        }
        if let Some(val) = token.strip_prefix("has:") {
            match val {
                "image" | "img" => {
                    filter.has_image = Some(true);
                    continue;
                }
                "audio" | "voice" => {
                    filter.has_audio = Some(true);
                    continue;
                }
                "ocr" => {
                    filter.has_ocr = Some(true);
                    continue;
                }
                "todo" => {
                    filter.has_todo = Some(true);
                    continue;
                }
                _ => {}
            }
        }
        if let Some(val) = token.strip_prefix("after:") {
            if let Some(ms) = parse_date_ms(val, false) {
                filter.after_ms = Some(ms);
                continue;
            }
        }
        if let Some(val) = token.strip_prefix("before:") {
            if let Some(ms) = parse_date_ms(val, true) {
                filter.before_ms = Some(ms);
                continue;
            }
        }
        if let Some(tag) = token.strip_prefix('#') {
            if !tag.is_empty() && !tag.chars().all(|c| c.is_ascii_digit()) {
                filter.tags.push(tag.to_string());
                continue;
            }
        }
        text_terms.push(token.to_string());
    }

    SearchQuery {
        raw: raw.to_string(),
        text_terms,
        filter,
        limit: 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_structured_tokens_and_preserves_plain_terms() {
        let q = parse_search_query(
            "报错日志 #工作/早盘 cat:项目 has:ocr has:todo kind:markdown after:2026-12-01 before:2026-12-31",
            SearchScope::Public,
        );
        assert_eq!(q.text_terms, vec!["报错日志"]);
        assert_eq!(q.filter.tags, vec!["工作/早盘"]);
        assert_eq!(q.filter.category_prefix.as_deref(), Some("项目"));
        assert_eq!(q.filter.has_ocr, Some(true));
        assert_eq!(q.filter.has_todo, Some(true));
        assert_eq!(q.filter.kind.as_deref(), Some("markdown"));
        assert!(q.filter.after_ms.is_some());
        assert!(q.filter.before_ms.is_some());
    }

    #[test]
    fn search_v2_request_merges_explicit_filters_and_scope() {
        let req = SearchNotesV2Request {
            query: "报销 #财务".into(),
            scope: Some(SearchScope::VaultOnly),
            tags: Some(vec!["#报销单".into(), "财务".into()]),
            category_prefix: Some("/工作/项目/".into()),
            kind: Some("markdown".into()),
            has_ocr: Some(true),
            limit: Some(25),
            ..Default::default()
        };
        let q = req.into_search_query();
        assert_eq!(q.filter.scope, SearchScope::VaultOnly);
        assert_eq!(q.text_terms, vec!["报销"]);
        assert_eq!(q.filter.tags, vec!["财务", "报销单"]);
        assert_eq!(q.filter.category_prefix.as_deref(), Some("工作/项目"));
        assert_eq!(q.filter.kind.as_deref(), Some("markdown"));
        assert_eq!(q.filter.has_ocr, Some(true));
        assert_eq!(q.limit, 25);
    }
}
