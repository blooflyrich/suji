//! 检索文本规范化、CJK/ASCII 高召回分词与 UTF-8 安全摘要截取。

use std::collections::HashMap;

/// 统一规范化检索文本：
/// - 去除零宽隐形字符（`\u{200B}`/`\u{200C}`/`\u{200D}`/`\u{FEFF}`）
/// - 全角空格转半角空格、全角 `#`/`/`/`:` 转半角
/// - 统一小写
pub fn normalize_search_text(input: &str) -> String {
    input
        .chars()
        .filter(|&c| !matches!(c, '\u{200B}' | '\u{200C}' | '\u{200D}' | '\u{FEFF}'))
        .map(|c| match c {
            '\u{3000}' => ' ',
            '\u{FF03}' => '#',
            '\u{FF0F}' => '/',
            '\u{FF1A}' => ':',
            other => other,
        })
        .collect::<String>()
        .to_lowercase()
}

fn is_cjk_char(c: char) -> bool {
    matches!(
        c as u32,
        0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0x20000..=0x2A6DF
            | 0x2A700..=0x2B73F
            | 0x2B740..=0x2B81F
            | 0x2B820..=0x2CEAF
            | 0x3040..=0x309F
            | 0x30A0..=0x30FF
            | 0xAC00..=0xD7AF
    )
}

/// 为文档字段生成高召回索引键集合与词频（兼顾 CJK 单/双字与 ASCII 子串/整词匹配）：
/// - 对全部连续非空白串生成 `b:<c1><c2>` 相邻 2-gram（确保任意 ≥2 字子串必命中候选）；
/// - 对 CJK 字符与单字符非空白串额外生成 `u:<c>`（确保单字查询必命中）；
/// - 对整词及按非字母数字拆分的子词生成 `w:<word>`（用于 BM25 整词权重加成）。
///
/// 返回 `(token_tf_map, logical_length)`。
pub fn tokenize_document_field(normalized_text: &str) -> (HashMap<String, u32>, u32) {
    let mut counts: HashMap<String, u32> = HashMap::new();
    let mut logical_len = 0u32;

    for raw_piece in normalized_text.split_whitespace() {
        let chars: Vec<char> = raw_piece.chars().collect();
        if chars.is_empty() {
            continue;
        }
        logical_len += chars.len() as u32;

        if chars.len() == 1 {
            let c = chars[0];
            *counts.entry(format!("u:{c}")).or_insert(0) += 1;
        } else {
            for &c in &chars {
                if is_cjk_char(c) {
                    *counts.entry(format!("u:{c}")).or_insert(0) += 1;
                }
            }
            for win in chars.windows(2) {
                let mut key = String::with_capacity(10);
                key.push_str("b:");
                key.push(win[0]);
                key.push(win[1]);
                *counts.entry(key).or_insert(0) += 1;
            }
        }

        if raw_piece.len() <= 64 {
            *counts.entry(format!("w:{raw_piece}")).or_insert(0) += 1;
        }
        for sub in raw_piece.split(|c: char| !c.is_alphanumeric() && !is_cjk_char(c)) {
            if !sub.is_empty() && sub.len() <= 64 && sub != raw_piece {
                *counts.entry(format!("w:{sub}")).or_insert(0) += 1;
            }
        }
    }

    (counts, logical_len)
}

/// 为单个规范化后的查询 term 生成倒排候选 key 列表（交集过滤，零漏召回）。
pub fn query_lookup_keys(normalized_term: &str) -> Vec<String> {
    let chars: Vec<char> = normalized_term.chars().collect();
    if chars.is_empty() {
        return Vec::new();
    }
    if chars.len() == 1 {
        let c = chars[0];
        if is_cjk_char(c) {
            return vec![format!("u:{c}")];
        }
        // 单 ASCII 字符（如搜 "a" 或 "9"）可能藏在多字符整词里，交由候选集合线性兜底或前缀匹配
        return Vec::new();
    }
    let mut keys = Vec::with_capacity(chars.len());
    for win in chars.windows(2) {
        let mut key = String::with_capacity(10);
        key.push_str("b:");
        key.push(win[0]);
        key.push(win[1]);
        keys.push(key);
    }
    keys.sort();
    keys.dedup();
    keys
}

/// 从纯文本正文中截取围绕首个命中关键词的上下文片段（约 74 字符，UTF-8 安全）。
pub fn extract_search_snippet(plain_body: &str, terms: &[String]) -> Option<String> {
    if plain_body.is_empty() || terms.is_empty() {
        return None;
    }
    let body_chars: Vec<char> = plain_body.chars().collect();
    let lower_chars: Vec<char> = body_chars
        .iter()
        .map(|c| c.to_lowercase().next().unwrap_or(*c))
        .collect();

    let mut best_pos: Option<usize> = None;
    for term in terms {
        let term_chars: Vec<char> = term.chars().collect();
        if term_chars.is_empty() || term_chars.len() > lower_chars.len() {
            continue;
        }
        if let Some(pos) = lower_chars
            .windows(term_chars.len())
            .position(|window| window == term_chars.as_slice())
        {
            best_pos = Some(match best_pos {
                Some(prev) => prev.min(pos),
                None => pos,
            });
        }
    }

    let hit_pos = best_pos?;
    let start = hit_pos.saturating_sub(22);
    let end = (start + 74).min(body_chars.len());
    let mut snippet = String::new();
    if start > 0 {
        snippet.push('…');
    }
    snippet.extend(body_chars[start..end].iter());
    if end < body_chars.len() {
        snippet.push('…');
    }
    Some(snippet)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_strips_zero_width_and_normalizes_fullwidth() {
        let raw = "　\u{200B}＃工作／早盘：Bug-12.7\u{FEFF}";
        assert_eq!(normalize_search_text(raw), " #工作/早盘:bug-12.7");
    }

    #[test]
    fn cjk_and_ascii_tokens_cover_substrings() {
        let norm = normalize_search_text("测试 bug-12.7.1 报销单");
        let (tf, _) = tokenize_document_field(&norm);
        assert!(tf.contains_key("u:测"));
        assert!(tf.contains_key("b:报销"));
        assert!(tf.contains_key("b:销单"));
        assert!(tf.contains_key("w:bug-12.7.1"));
        assert!(tf.contains_key("b:12"));
        assert!(tf.contains_key("b:.7"));

        let qkeys = query_lookup_keys("报销单");
        assert!(qkeys.iter().all(|k| tf.contains_key(k)));
    }
}
