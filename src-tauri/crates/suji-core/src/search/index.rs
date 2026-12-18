//! 纯 Rust 倒排索引 + BM25 + 严格隐私隔离检索引擎。
//!
//! 关键工程约束（DEV_NOTES 铁律）：
//! 1. `data_dir/cache/search_index_v1.json` 仅作为可随时从明文重建的加速派生缓存，绝不入同步/备份；
//! 2. `privacy == "masked"` 笔记的 `body_plain` / `body_norm` / `file_name_norm` / `ocr_entries`
//!    **严禁**写入内存索引或落盘 JSON 缓存，杜绝绕过隐私遮罩泄露正文；
//! 3. `SearchScope::Public` 永远跳过 `privacy == "vault"`；
//! 4. 任何写入/改元数据/同步落盘/OCR 保存后均通过进程级 `dirty_all`/`dirty_docs` 标脏，
//!    彻底规避同毫秒文件系统 mtime 粒度下的缓存陈旧。

use std::{
    collections::{BTreeSet, HashMap, HashSet},
    fs,
    path::{Path, PathBuf},
    sync::{Arc, OnceLock, RwLock},
};

use serde::{Deserialize, Serialize};

use crate::{
    data::hash::sha256_file_cached,
    data::sidecars::SidecarStore,
    json_io::write_json_atomic,
    search::{
        tokenizer::{
            extract_search_snippet, normalize_search_text, query_lookup_keys,
            tokenize_document_field,
        },
        MatchSource, NoteSearchHitV2, SearchQuery, SearchScope,
    },
    services::notes::{
        collect_referenced_media_into, extract_checklist_stats, normalize_privacy, sync_plain_text,
        AppError, NoteMetadata, NoteStore, AUTO_TODO_TAG,
    },
};

pub const SEARCH_INDEX_VERSION: u32 = 1;
const CACHE_DIR_NAME: &str = "cache";
const INDEX_FILE_NAME: &str = "search_index_v1.json";
const MAX_CACHED_STORES: usize = 32;

const WEIGHT_TITLE: f64 = 3.5;
const WEIGHT_TAG: f64 = 2.8;
const WEIGHT_CATEGORY: f64 = 1.8;
const WEIGHT_BODY: f64 = 1.2;
const WEIGHT_OCR: f64 = 1.0;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IndexedOcrEntry {
    pub media_ref: String,
    pub sha256: String,
    pub text_plain: String,
    pub text_norm: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IndexedDoc {
    pub doc_id: String,
    pub deleted: bool,
    pub privacy: String,
    pub kind: String,
    pub title: String,
    pub title_norm: String,
    pub category: String,
    pub category_norm: String,
    pub tags: Vec<String>,
    pub tags_norm: String,
    pub file_name_norm: String,
    pub preview: String,
    pub body_plain: String,
    pub body_norm: String,
    pub updated_at_ms: i64,
    pub has_image: bool,
    pub has_audio: bool,
    pub has_todo: bool,
    pub ocr_entries: Vec<IndexedOcrEntry>,
    pub field_len_sum: u32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SerializedSearchIndex {
    pub version: u32,
    pub docs: Vec<IndexedDoc>,
}

#[derive(Default)]
struct InMemoryIndex {
    version: u32,
    docs: HashMap<String, IndexedDoc>,
    /// token -> (doc_id -> weighted_tf)
    postings: HashMap<String, HashMap<String, f64>>,
    avg_doc_len: f64,
    dirty_all: bool,
    dirty_docs: HashSet<String>,
    loaded_from_disk: bool,
}

fn index_registry() -> &'static RwLock<HashMap<PathBuf, Arc<RwLock<InMemoryIndex>>>> {
    static REG: OnceLock<RwLock<HashMap<PathBuf, Arc<RwLock<InMemoryIndex>>>>> = OnceLock::new();
    REG.get_or_init(|| RwLock::new(HashMap::new()))
}

fn cache_key(data_dir: &Path) -> PathBuf {
    fs::canonicalize(data_dir).unwrap_or_else(|_| data_dir.to_path_buf())
}

fn index_file_path(data_dir: &Path) -> PathBuf {
    data_dir.join(CACHE_DIR_NAME).join(INDEX_FILE_NAME)
}

fn get_or_create_store_index(data_dir: &Path) -> Arc<RwLock<InMemoryIndex>> {
    let key = cache_key(data_dir);
    if let Ok(reg) = index_registry().read() {
        if let Some(entry) = reg.get(&key) {
            return entry.clone();
        }
    }
    let mut reg = index_registry().write().unwrap_or_else(|e| e.into_inner());
    if reg.len() >= MAX_CACHED_STORES && !reg.contains_key(&key) {
        reg.clear();
    }
    reg.entry(key)
        .or_insert_with(|| {
            Arc::new(RwLock::new(InMemoryIndex {
                dirty_all: true,
                ..Default::default()
            }))
        })
        .clone()
}

/// 标记指定数据目录的全量索引待对账刷新（同毫秒更新安全）。
pub fn mark_dirty_all(data_dir: &Path) {
    let key = cache_key(data_dir);
    let Ok(reg) = index_registry().read() else {
        return;
    };
    if let Some(arc) = reg.get(&key) {
        if let Ok(mut idx) = arc.write() {
            idx.dirty_all = true;
        }
    }
}

/// 标记指定数据目录的单篇笔记待增量刷新。
pub fn mark_dirty_doc(data_dir: &Path, doc_id: &str) {
    let key = cache_key(data_dir);
    let Ok(reg) = index_registry().read() else {
        return;
    };
    if let Some(arc) = reg.get(&key) {
        if let Ok(mut idx) = arc.write() {
            idx.dirty_docs.insert(doc_id.to_string());
        }
    }
}

impl InMemoryIndex {
    fn rebuild_postings(&mut self) {
        self.postings.clear();
        let mut total_len = 0u64;
        let mut active_count = 0usize;

        for (doc_id, doc) in &self.docs {
            if doc.deleted {
                continue;
            }
            active_count += 1;
            total_len += doc.field_len_sum as u64;

            Self::accumulate_field(&mut self.postings, doc_id, &doc.title_norm, WEIGHT_TITLE);
            Self::accumulate_field(&mut self.postings, doc_id, &doc.tags_norm, WEIGHT_TAG);
            Self::accumulate_field(
                &mut self.postings,
                doc_id,
                &doc.category_norm,
                WEIGHT_CATEGORY,
            );
            if doc.privacy != "masked" {
                Self::accumulate_field(
                    &mut self.postings,
                    doc_id,
                    &doc.file_name_norm,
                    WEIGHT_BODY,
                );
                Self::accumulate_field(&mut self.postings, doc_id, &doc.body_norm, WEIGHT_BODY);
                for ocr in &doc.ocr_entries {
                    Self::accumulate_field(&mut self.postings, doc_id, &ocr.text_norm, WEIGHT_OCR);
                }
            }
        }

        self.avg_doc_len = if active_count == 0 {
            1.0
        } else {
            (total_len as f64 / active_count as f64).max(1.0)
        };
    }

    fn accumulate_field(
        postings: &mut HashMap<String, HashMap<String, f64>>,
        doc_id: &str,
        norm_text: &str,
        weight: f64,
    ) {
        if norm_text.is_empty() {
            return;
        }
        let (tf_map, _) = tokenize_document_field(norm_text);
        for (tok, tf) in tf_map {
            let entry = postings.entry(tok).or_default();
            *entry.entry(doc_id.to_string()).or_insert(0.0) += (tf as f64) * weight;
        }
    }
}

fn build_indexed_doc(
    store: &NoteStore,
    note: &NoteMetadata,
    sidecars: &SidecarStore,
) -> Option<IndexedDoc> {
    let privacy = normalize_privacy(&note.privacy);
    let is_masked = privacy == "masked";
    let deleted = note.deleted_at.is_some();
    let path = store.note_path_in_category(&note.file_name, &note.category);

    let tags_joined = note
        .tags
        .iter()
        .map(|tag| format!("#{tag} {tag}"))
        .collect::<Vec<_>>()
        .join(" ");
    let title_norm = normalize_search_text(&note.title);
    let category_norm = normalize_search_text(&note.category);
    let tags_norm = normalize_search_text(&tags_joined);

    if deleted || is_masked || !path.exists() {
        let (_, l1) = tokenize_document_field(&title_norm);
        let (_, l2) = tokenize_document_field(&tags_norm);
        let (_, l3) = tokenize_document_field(&category_norm);
        return Some(IndexedDoc {
            doc_id: note.id.clone(),
            deleted,
            privacy,
            kind: note.kind.clone(),
            title: note.title.clone(),
            title_norm,
            category: note.category.clone(),
            category_norm,
            tags: note.tags.clone(),
            tags_norm,
            // 铁律：masked 绝不落盘任何文件名、正文或 OCR 明文
            file_name_norm: String::new(),
            preview: if is_masked {
                "私密内容已隐藏".to_string()
            } else {
                note.preview.clone()
            },
            body_plain: String::new(),
            body_norm: String::new(),
            updated_at_ms: note.updated_at.timestamp_millis(),
            has_image: false,
            has_audio: false,
            has_todo: note.tags.iter().any(|t| t == AUTO_TODO_TAG),
            ocr_entries: Vec::new(),
            field_len_sum: (l1 + l2 + l3).max(1),
        });
    }

    let raw_body = fs::read_to_string(&path).unwrap_or_default();
    let body_plain = sync_plain_text(&raw_body);
    let body_norm = normalize_search_text(&body_plain);
    let file_name_norm = normalize_search_text(&note.file_name);

    let mut media_refs = BTreeSet::new();
    collect_referenced_media_into(&raw_body, &mut media_refs);
    let mut has_image = note.cover_image.is_some();
    let mut has_audio = note.has_audio;
    let mut ocr_entries = Vec::new();
    let mut seen_sha = HashSet::new();

    for rel in media_refs {
        if rel.starts_with("audio/") {
            has_audio = true;
            continue;
        }
        if rel.starts_with("images/") || rel.starts_with("attachments/") {
            has_image = true;
            let Some(abs) = store.resolve_existing_media_path(&rel) else {
                continue;
            };
            let Ok((sha, _)) = sha256_file_cached(&abs) else {
                continue;
            };
            if !seen_sha.insert(sha.clone()) {
                continue;
            }
            if let Ok(Some(ocr)) = sidecars.load_ocr(&sha) {
                if ocr.status == "ok" && !ocr.text.trim().is_empty() {
                    let text_norm = normalize_search_text(&ocr.text);
                    ocr_entries.push(IndexedOcrEntry {
                        media_ref: rel,
                        sha256: sha,
                        text_plain: ocr.text,
                        text_norm,
                    });
                }
            }
        }
    }

    let has_todo = note.tags.iter().any(|t| t == AUTO_TODO_TAG)
        || extract_checklist_stats(&raw_body, &note.kind).has_unchecked();

    let (_, l1) = tokenize_document_field(&title_norm);
    let (_, l2) = tokenize_document_field(&tags_norm);
    let (_, l3) = tokenize_document_field(&category_norm);
    let (_, l4) = tokenize_document_field(&body_norm);
    let l5: u32 = ocr_entries
        .iter()
        .map(|o| tokenize_document_field(&o.text_norm).1)
        .sum();

    Some(IndexedDoc {
        doc_id: note.id.clone(),
        deleted: false,
        privacy,
        kind: note.kind.clone(),
        title: note.title.clone(),
        title_norm,
        category: note.category.clone(),
        category_norm,
        tags: note.tags.clone(),
        tags_norm,
        file_name_norm,
        preview: note.preview.clone(),
        body_plain,
        body_norm,
        updated_at_ms: note.updated_at.timestamp_millis(),
        has_image,
        has_audio,
        has_todo,
        ocr_entries,
        field_len_sum: (l1 + l2 + l3 + l4 + l5).max(1),
    })
}

fn ensure_index_ready(store: &NoteStore) -> Result<Arc<RwLock<InMemoryIndex>>, AppError> {
    let arc = get_or_create_store_index(store.data_dir());
    let needs_refresh = {
        let guard = arc.read().unwrap_or_else(|e| e.into_inner());
        !guard.loaded_from_disk || guard.dirty_all || !guard.dirty_docs.is_empty()
    };
    if !needs_refresh {
        return Ok(arc);
    }

    let metadata = store.ensure_storage_and_load_metadata()?;
    let sidecars = SidecarStore::new(store.data_dir().to_path_buf());
    let cache_path = index_file_path(store.data_dir());

    let mut guard = arc.write().unwrap_or_else(|e| e.into_inner());
    let mut disk_dirty = false;

    if !guard.loaded_from_disk {
        if let Ok(raw) = fs::read_to_string(&cache_path) {
            if let Ok(parsed) = serde_json::from_str::<SerializedSearchIndex>(&raw) {
                if parsed.version == SEARCH_INDEX_VERSION {
                    guard.version = parsed.version;
                    guard.docs.clear();
                    for mut doc in parsed.docs {
                        // 纵深防御：即使磁盘被人注入了 masked 明文也强制剥离
                        if doc.privacy == "masked" {
                            doc.file_name_norm.clear();
                            doc.body_plain.clear();
                            doc.body_norm.clear();
                            doc.ocr_entries.clear();
                        }
                        guard.docs.insert(doc.doc_id.clone(), doc);
                    }
                    guard.rebuild_postings();
                    guard.loaded_from_disk = true;
                }
            }
        }
        if !guard.loaded_from_disk {
            guard.dirty_all = true;
            guard.loaded_from_disk = true;
        }
    }

    if guard.dirty_all {
        let mut next_docs = HashMap::with_capacity(metadata.notes.len());
        for note in &metadata.notes {
            if let Some(doc) = build_indexed_doc(store, note, &sidecars) {
                next_docs.insert(doc.doc_id.clone(), doc);
            }
        }
        guard.version = SEARCH_INDEX_VERSION;
        guard.docs = next_docs;
        guard.dirty_all = false;
        guard.dirty_docs.clear();
        guard.rebuild_postings();
        disk_dirty = true;
    } else if !guard.dirty_docs.is_empty() {
        let dirty_ids = std::mem::take(&mut guard.dirty_docs);
        let meta_map: HashMap<&str, &NoteMetadata> =
            metadata.notes.iter().map(|n| (n.id.as_str(), n)).collect();
        for id in dirty_ids {
            if let Some(note) = meta_map.get(id.as_str()) {
                if let Some(doc) = build_indexed_doc(store, note, &sidecars) {
                    guard.docs.insert(id, doc);
                }
            } else {
                guard.docs.remove(&id);
            }
        }
        guard.rebuild_postings();
        disk_dirty = true;
    }

    if disk_dirty {
        let snapshot = SerializedSearchIndex {
            version: SEARCH_INDEX_VERSION,
            docs: guard.docs.values().cloned().collect(),
        };
        let _ = write_json_atomic(&cache_path, &snapshot);
    }

    drop(guard);
    Ok(arc)
}

fn tag_matches_prefix(note_tag: &str, filter_tag: &str) -> bool {
    let nt = normalize_search_text(note_tag);
    let ft = normalize_search_text(filter_tag);
    let ft = ft.trim_start_matches('#').trim();
    if ft.is_empty() {
        return true;
    }
    nt == ft || nt.starts_with(&format!("{ft}/"))
}

fn category_matches_prefix(note_cat: &str, filter_cat: &str) -> bool {
    let nc = normalize_search_text(note_cat);
    let fc = normalize_search_text(filter_cat);
    let fc = fc.trim_matches('/');
    if fc.is_empty() {
        return true;
    }
    nc == fc || nc.starts_with(&format!("{fc}/"))
}

fn matches_filter(doc: &IndexedDoc, filter: &crate::search::SearchFilter) -> bool {
    if doc.deleted {
        return false;
    }
    match filter.scope {
        SearchScope::Public => {
            if doc.privacy == "vault" {
                return false;
            }
        }
        SearchScope::VaultOnly => {
            if doc.privacy != "vault" {
                return false;
            }
        }
    }

    let is_masked = doc.privacy == "masked";

    if !filter.tags.is_empty() {
        let all_tags_ok = filter
            .tags
            .iter()
            .all(|ft| doc.tags.iter().any(|nt| tag_matches_prefix(nt, ft)));
        if !all_tags_ok {
            return false;
        }
    }

    if let Some(cat) = &filter.category_prefix {
        if !category_matches_prefix(&doc.category, cat) {
            return false;
        }
    }

    if let Some(kind) = &filter.kind {
        let doc_kind = if doc.kind == "plain" {
            "plain"
        } else {
            "markdown"
        };
        if doc_kind != kind.as_str() {
            return false;
        }
    }

    if let Some(want_img) = filter.has_image {
        let has_img = if is_masked { false } else { doc.has_image };
        if has_img != want_img {
            return false;
        }
    }

    if let Some(want_audio) = filter.has_audio {
        let has_audio = if is_masked { false } else { doc.has_audio };
        if has_audio != want_audio {
            return false;
        }
    }

    if let Some(want_ocr) = filter.has_ocr {
        let has_ocr = if is_masked {
            false
        } else {
            !doc.ocr_entries.is_empty()
        };
        if has_ocr != want_ocr {
            return false;
        }
    }

    if let Some(want_todo) = filter.has_todo {
        if doc.has_todo != want_todo {
            return false;
        }
    }

    if let Some(after) = filter.after_ms {
        if doc.updated_at_ms < after {
            return false;
        }
    }
    if let Some(before) = filter.before_ms {
        if doc.updated_at_ms > before {
            return false;
        }
    }

    true
}

/// 执行高速倒排检索 + BM25 排序，严格隔离 `vault` / `masked`。
pub fn execute_search(
    store: &NoteStore,
    query: &SearchQuery,
) -> Result<Vec<NoteSearchHitV2>, AppError> {
    let has_text = !query.text_terms.is_empty();
    let has_structured = !query.filter.tags.is_empty()
        || query.filter.category_prefix.is_some()
        || query.filter.kind.is_some()
        || query.filter.has_image.is_some()
        || query.filter.has_audio.is_some()
        || query.filter.has_ocr.is_some()
        || query.filter.has_todo.is_some()
        || query.filter.after_ms.is_some()
        || query.filter.before_ms.is_some();

    if !has_text && !has_structured {
        return Ok(Vec::new());
    }

    let arc = ensure_index_ready(store)?;
    let idx = arc.read().unwrap_or_else(|e| e.into_inner());

    // 先通过倒排表缩小候选集；仅在包含无倒排键的 ASCII 单字符 term 时退回全量扫描
    let mut candidate_ids: Option<HashSet<String>> = None;
    let mut term_idf: Vec<(String, f64)> = Vec::new();
    let total_docs = idx.docs.values().filter(|d| !d.deleted).count().max(1) as f64;

    for term in &query.text_terms {
        let keys = query_lookup_keys(term);
        let mut df = 0usize;
        if keys.is_empty() {
            // 单字符 ASCII term 无法用 bigram 倒排过滤，交由精确子串校验阶段扫描
            term_idf.push((term.clone(), 1.0));
            candidate_ids = None;
            continue;
        }

        let mut term_docs: Option<HashSet<String>> = None;
        for key in &keys {
            let Some(posting) = idx.postings.get(key) else {
                // 任意 bigram 在整库中不存在，则整个查询必定无结果
                return Ok(Vec::new());
            };
            let set: HashSet<String> = posting.keys().cloned().collect();
            term_docs = Some(match term_docs {
                None => set,
                Some(prev) => prev.intersection(&set).cloned().collect(),
            });
            if term_docs.as_ref().is_some_and(|s| s.is_empty()) {
                return Ok(Vec::new());
            }
        }
        if let Some(td) = term_docs {
            df = td.len();
            if query
                .text_terms
                .iter()
                .all(|t| !query_lookup_keys(t).is_empty())
            {
                candidate_ids = Some(match candidate_ids {
                    None => td,
                    Some(prev) => prev.intersection(&td).cloned().collect(),
                });
                if candidate_ids.as_ref().is_some_and(|s| s.is_empty()) {
                    return Ok(Vec::new());
                }
            }
        }
        let idf = ((total_docs - (df as f64) + 0.5) / ((df as f64) + 0.5) + 1.0)
            .ln()
            .max(0.5);
        term_idf.push((term.clone(), idf));
    }

    let docs_iter: Box<dyn Iterator<Item = &IndexedDoc>> = match &candidate_ids {
        Some(ids) => Box::new(ids.iter().filter_map(|id| idx.docs.get(id))),
        None => Box::new(idx.docs.values()),
    };

    let joined_terms = query.text_terms.join(" ");
    let mut scored: Vec<(u32, i64, NoteSearchHitV2)> = Vec::new();

    for doc in docs_iter {
        if !matches_filter(doc, &query.filter) {
            continue;
        }
        let is_masked = doc.privacy == "masked";

        if !has_text {
            let mut matched_sources = Vec::new();
            if !query.filter.tags.is_empty() {
                matched_sources.push(MatchSource::Tag);
            }
            if query.filter.category_prefix.is_some() {
                matched_sources.push(MatchSource::Category);
            }
            let matched_media_path = if !is_masked && query.filter.has_ocr == Some(true) {
                matched_sources.push(MatchSource::Ocr);
                doc.ocr_entries.first().map(|o| o.media_ref.clone())
            } else {
                None
            };
            let snippet = if is_masked {
                "私密内容已隐藏".to_string()
            } else if query.filter.has_ocr == Some(true) {
                doc.ocr_entries
                    .first()
                    .map(|o| o.text_plain.chars().take(74).collect())
                    .unwrap_or_else(|| doc.preview.clone())
            } else {
                doc.preview.clone()
            };
            scored.push((
                100,
                doc.updated_at_ms,
                NoteSearchHitV2 {
                    id: doc.doc_id.clone(),
                    snippet,
                    score: 100,
                    matched_sources,
                    matched_media_path,
                },
            ));
            continue;
        }

        // 对候选笔记做精确 AND 子串验证，并收集各字段命中来源
        let mut matched_title = false;
        let mut matched_tag = false;
        let mut matched_cat = false;
        let mut matched_body = false;
        let mut matched_ocr: Option<&IndexedOcrEntry> = None;
        let mut all_terms_hit = true;
        let mut bm25_sum = 0.0f64;

        for (term, idf) in &term_idf {
            let in_title = doc.title_norm.contains(term.as_str());
            let in_tag = doc.tags_norm.contains(term.as_str());
            let in_cat = doc.category_norm.contains(term.as_str());
            let in_body = !is_masked
                && (doc.file_name_norm.contains(term.as_str())
                    || doc.body_norm.contains(term.as_str()));
            let ocr_hit = if is_masked {
                None
            } else {
                doc.ocr_entries
                    .iter()
                    .find(|o| o.text_norm.contains(term.as_str()))
            };

            if !(in_title || in_tag || in_cat || in_body || ocr_hit.is_some()) {
                all_terms_hit = false;
                break;
            }

            if in_title {
                matched_title = true;
                bm25_sum += 80.0 * idf;
            }
            if in_tag {
                matched_tag = true;
                bm25_sum += 65.0 * idf;
            }
            if in_cat {
                matched_cat = true;
                bm25_sum += 32.0 * idf;
            }
            if in_body {
                matched_body = true;
                bm25_sum += 22.0 * idf;
            }
            if let Some(entry) = ocr_hit {
                if matched_ocr.is_none() {
                    matched_ocr = Some(entry);
                }
                bm25_sum += 18.0 * idf;
            }

            // 附加倒排表 BM25 词频饱和项
            let k1 = 1.2f64;
            let b = 0.75f64;
            let dl = doc.field_len_sum as f64;
            for key in query_lookup_keys(term) {
                if let Some(tf_w) = idx.postings.get(&key).and_then(|m| m.get(&doc.doc_id)) {
                    let norm_tf =
                        (tf_w * (k1 + 1.0)) / (tf_w + k1 * (1.0 - b + b * dl / idx.avg_doc_len));
                    bm25_sum += norm_tf * idf * 4.0;
                }
            }
        }

        if !all_terms_hit {
            continue;
        }

        if !joined_terms.is_empty() {
            if doc.title_norm.contains(&joined_terms) {
                bm25_sum += 140.0;
            }
            if doc.tags_norm.contains(&joined_terms) {
                bm25_sum += 95.0;
            }
            if doc.category_norm.contains(&joined_terms) {
                bm25_sum += 50.0;
            }
            if !is_masked && doc.body_norm.contains(&joined_terms) {
                bm25_sum += 35.0;
            }
            if !is_masked
                && doc
                    .ocr_entries
                    .iter()
                    .any(|o| o.text_norm.contains(&joined_terms))
            {
                bm25_sum += 25.0;
            }
        }

        let mut matched_sources = Vec::new();
        if matched_title {
            matched_sources.push(MatchSource::Title);
        }
        if matched_tag {
            matched_sources.push(MatchSource::Tag);
        }
        if matched_cat {
            matched_sources.push(MatchSource::Category);
        }
        if matched_body {
            matched_sources.push(MatchSource::Body);
        }
        if matched_ocr.is_some() {
            matched_sources.push(MatchSource::Ocr);
        }

        let snippet = if is_masked {
            "私密内容已隐藏".to_string()
        } else if matched_body {
            extract_search_snippet(&doc.body_plain, &query.text_terms)
                .unwrap_or_else(|| doc.preview.clone())
        } else if let Some(ocr) = matched_ocr {
            extract_search_snippet(&ocr.text_plain, &query.text_terms)
                .unwrap_or_else(|| doc.preview.clone())
        } else {
            doc.preview.clone()
        };

        let score_u32 = bm25_sum.round().clamp(1.0, u32::MAX as f64) as u32;
        scored.push((
            score_u32,
            doc.updated_at_ms,
            NoteSearchHitV2 {
                id: doc.doc_id.clone(),
                snippet,
                score: score_u32,
                matched_sources,
                matched_media_path: if is_masked {
                    None
                } else {
                    matched_ocr.map(|o| o.media_ref.clone())
                },
            },
        ));
    }

    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
    let limit = if query.limit == 0 {
        usize::MAX
    } else {
        query.limit
    };
    Ok(scored
        .into_iter()
        .take(limit)
        .map(|(_, _, hit)| hit)
        .collect())
}

/// 刷新并持久化指定数据目录的检索索引缓存（供 `suji-mcp.exe` 离线直连写入后落盘）。
pub fn flush_index(store: &NoteStore) -> Result<(), AppError> {
    ensure_index_ready(store)?;
    Ok(())
}
