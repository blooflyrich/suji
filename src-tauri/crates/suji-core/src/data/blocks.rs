//! Markdown 块切分：把正文按语义块（段落 / 标题 / 列表项等）拆开，作为三方合并的最小单元。
//!
//! 采用「空行分段 + 连续列表行归为一块」的策略：
//! - 空行是 Markdown 中最稳定的块边界；
//! - 相邻的非空行若同属一个列表/引用块，合并为一块，避免把列表项拆散导致误判冲突。

/// 判断行是否属于冲突标记开/中/闭边界（兼容新旧文案：`<<<<<<< 本地`/`<<<<<<< 版本 A` 等）。
fn is_conflict_open(line: &str) -> bool {
    line.starts_with("<<<<<<<")
}

fn is_conflict_mid(line: &str) -> bool {
    line == "======="
}

fn is_conflict_close(line: &str) -> bool {
    line.starts_with(">>>>>>>")
}

/// 查找所有**成对闭合**的顶层冲突区间 `(open_idx, close_idx)`。
/// 孤立未闭合的 `<<<<<<<` 会被忽略，避免用户正文偶然提及标记词导致后续全文粘连成一块。
fn find_closed_conflict_ranges(lines: &[&str]) -> Vec<(usize, usize)> {
    let mut stack: Vec<(usize, bool)> = Vec::new();
    let mut ranges: Vec<(usize, usize)> = Vec::new();

    for (idx, &line) in lines.iter().enumerate() {
        if is_conflict_open(line) {
            stack.push((idx, false));
        } else if is_conflict_mid(line) {
            if let Some(top) = stack.last_mut() {
                top.1 = true;
            }
        } else if is_conflict_close(line) {
            if let Some(pos) = stack.iter().rposition(|(_, saw_mid)| *saw_mid) {
                let (open_idx, _) = stack.remove(pos);
                // 丢弃该冲突块内部残留的未闭合开标记
                stack.retain(|(o, _)| *o < open_idx);
                if stack.is_empty() {
                    ranges.push((open_idx, idx));
                }
            }
        }
    }
    ranges
}

/// 判断文本是否包含至少一个成对闭合的冲突标记块。
pub fn contains_conflict_markers(text: &str) -> bool {
    if !text.contains("<<<<<<<") || !text.contains("=======") || !text.contains(">>>>>>>") {
        return false;
    }
    let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<&str> = normalized.split('\n').collect();
    !find_closed_conflict_ranges(&lines).is_empty()
}

/// 规范化换行并把文本切成块。连续空行折叠为一个边界，但已闭合冲突块内部的空行保持原子不拆开。
pub fn split_blocks(text: &str) -> Vec<String> {
    let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<&str> = normalized.split('\n').collect();
    let conflict_ranges = if normalized.contains("<<<<<<<")
        && normalized.contains("=======")
        && normalized.contains(">>>>>>>")
    {
        find_closed_conflict_ranges(&lines)
    } else {
        Vec::new()
    };

    let mut blocks: Vec<String> = Vec::new();
    let mut current: Vec<&str> = Vec::new();
    let mut range_idx = 0usize;

    for (line_idx, &line) in lines.iter().enumerate() {
        while range_idx < conflict_ranges.len() && line_idx > conflict_ranges[range_idx].1 {
            range_idx += 1;
        }
        let in_conflict = range_idx < conflict_ranges.len()
            && line_idx >= conflict_ranges[range_idx].0
            && line_idx <= conflict_ranges[range_idx].1;

        if in_conflict {
            current.push(line);
            if line_idx == conflict_ranges[range_idx].1 {
                blocks.push(current.join("\n"));
                current.clear();
            }
            continue;
        }

        if line.trim().is_empty() {
            if !current.is_empty() {
                blocks.push(current.join("\n"));
                current.clear();
            }
        } else {
            current.push(line);
        }
    }
    if !current.is_empty() {
        blocks.push(current.join("\n"));
    }
    blocks
}

/// 把块重新拼成正文（用单个空行连接）。
pub fn join_blocks(blocks: &[String]) -> String {
    blocks.join("\n\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_on_blank_lines() {
        let blocks = split_blocks("# 标题\n\n第一段\n\n第二段");
        assert_eq!(blocks, vec!["# 标题", "第一段", "第二段"]);
    }

    #[test]
    fn normalizes_crlf_and_collapses_blank_runs() {
        let blocks = split_blocks("A\r\n\r\n\r\nB\r\nC");
        assert_eq!(blocks, vec!["A", "B\nC"]);
    }

    #[test]
    fn empty_text_has_no_blocks() {
        assert!(split_blocks("").is_empty());
        assert!(split_blocks("  \n\n ").is_empty());
    }

    #[test]
    fn round_trip_preserves_block_content() {
        let original = "标题\n\n段落一\n段落一续行\n\n- 列表1\n- 列表2";
        let joined = join_blocks(&split_blocks(original));
        assert_eq!(split_blocks(&joined), split_blocks(original));
    }

    #[test]
    fn keeps_closed_conflict_block_with_blank_lines_atomic() {
        let text = "开头\n\n<<<<<<< 版本 A\n- [ ] ![](a.png)\n说明\n=======\n- [ ]\n\n![](a.png)\n说明\n>>>>>>> 版本 B\n\n结尾";
        let blocks = split_blocks(text);
        assert_eq!(blocks.len(), 3);
        assert_eq!(blocks[0], "开头");
        assert!(blocks[1].starts_with("<<<<<<< 版本 A"));
        assert!(blocks[1].ends_with(">>>>>>> 版本 B"));
        assert!(blocks[1].contains("- [ ]\n\n![](a.png)"));
        assert_eq!(blocks[2], "结尾");
        assert!(contains_conflict_markers(text));
    }

    #[test]
    fn ignores_unclosed_conflict_marker_and_normal_text() {
        let unclosed = "第一段\n<<<<<<< 举例\n\n第二段";
        assert!(!contains_conflict_markers(unclosed));
        assert_eq!(
            split_blocks(unclosed),
            vec!["第一段\n<<<<<<< 举例", "第二段"]
        );

        let normal = "普通笔记\n\n=======\n\n正文";
        assert!(!contains_conflict_markers(normal));
        assert_eq!(split_blocks(normal).len(), 3);
    }

    #[test]
    fn detects_legacy_local_remote_conflict_markers() {
        let legacy = "<<<<<<< 本地\n（该块已被本地删除）\n=======\n- [ ]\n\n正文\n>>>>>>> 对端";
        assert!(contains_conflict_markers(legacy));
        assert_eq!(split_blocks(legacy).len(), 1);
    }
}
