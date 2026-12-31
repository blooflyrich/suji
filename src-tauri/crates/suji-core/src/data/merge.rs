//! 块级三方合并（diff3 区间对齐 + 冲突区间内行级无冲突细粒度合并）。
//!
//! base = 上次一致版本，a/b = 经字典序对称规范化的两版正文。
//! 用成熟 crate `similar` 做 Myers 序列对齐，按真正回归共同 Equal 锚点的区间对齐：
//!   - 仅一端改动（含 1 块拆成 N 块、N 块合并为 1 块）→ 直接采纳改方；
//!   - 双方在同一插入点新增不同块 → 按内容字典序确定性保留去重；
//!   - 双方同时改动同一区间（如一端加空行拆段、另一端修改段尾）→ 若双方均不含冲突标记，
//!     先尝试行级 diff3 自动合并；仍有行级重叠才生成单个干净冲突块（绝不出现假删除或块外重复）；
//!   - 一端真正整块删除、另一端修改同区间 → 冲突并标记已删除；
//!   - 一端删除、另一端未改 → 采纳删除（墓碑语义，删除不复活）。
//!
//! 本模块只做纯字符串计算，无文件 IO、无网络、无 tauri 依赖。

use similar::{capture_diff_slices, Algorithm, DiffTag};

use crate::data::blocks::{contains_conflict_markers, join_blocks, split_blocks};
use crate::data::model::{ConflictBlock, MergeOutcome};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct EditSpan {
    base_start: usize,
    base_end: usize,
    target_start: usize,
    target_end: usize,
}

/// 收集 target 相对 base 的全部非 Equal 编辑区间。
fn collect_edit_spans(base: &[String], target: &[String]) -> Vec<EditSpan> {
    let ops = capture_diff_slices(Algorithm::Myers, base, target);
    let mut spans = Vec::new();
    for op in ops {
        let (tag, old_range, new_range) = op.as_tag_tuple();
        if tag == DiffTag::Equal {
            continue;
        }
        spans.push(EditSpan {
            base_start: old_range.start,
            base_end: old_range.end,
            target_start: new_range.start,
            target_end: new_range.end,
        });
    }
    spans
}

/// 把冲突块写入结果正文（对称中性标签，与字典序规范化完全一致）并记录到 conflicts。
fn push_conflict(
    out: &mut Vec<String>,
    conflicts: &mut Vec<ConflictBlock>,
    index: usize,
    base: Option<String>,
    local: Option<String>,
    remote: Option<String>,
) {
    let local_text = local
        .clone()
        .unwrap_or_else(|| "（该块在版本 A 中已删除）".to_string());
    let remote_text = remote
        .clone()
        .unwrap_or_else(|| "（该块在版本 B 中已删除）".to_string());
    out.push(format!(
        "<<<<<<< 版本 A\n{local_text}\n=======\n{remote_text}\n>>>>>>> 版本 B"
    ));
    conflicts.push(ConflictBlock {
        index,
        base,
        local,
        remote,
    });
}

/// 合并双方在同一插入点新增的块。
/// 新增内容没有 base 基准，不构成「覆盖」：内容相同则去重，不同则按内容字典序确定性排列去重。
fn merge_insertions(a_ins: &[String], b_ins: &[String], out: &mut Vec<String>) {
    if a_ins.is_empty() && b_ins.is_empty() {
        return;
    }
    if a_ins.is_empty() {
        out.extend(b_ins.iter().cloned());
        return;
    }
    if b_ins.is_empty() {
        out.extend(a_ins.iter().cloned());
        return;
    }
    if a_ins == b_ins {
        out.extend(a_ins.iter().cloned());
        return;
    }
    let mut all: Vec<String> = a_ins.iter().chain(b_ins.iter()).cloned().collect();
    all.sort();
    all.dedup();
    out.extend(all);
}

/// 将目标索引推进到与 `base_pos` 对应的位置（利用 `Equal` 区间偏移）。
fn map_target_pos(target_pos: usize, prev_base_pos: usize, next_base_pos: usize) -> usize {
    target_pos + next_base_pos.saturating_sub(prev_base_pos)
}

/// 对冲突块区间尝试行级 diff3 无冲突合并。
/// 仅在任意行区间均无冲突时返回 `Some(merged_text)`；若存在任何行级冲突则返回 `None` 由调用方回退单个块级冲突。
fn try_merge_lines(base_text: &str, a_text: &str, b_text: &str) -> Option<String> {
    let base: Vec<String> = base_text.split('\n').map(str::to_string).collect();
    let a: Vec<String> = a_text.split('\n').map(str::to_string).collect();
    let b: Vec<String> = b_text.split('\n').map(str::to_string).collect();

    let spans_a = collect_edit_spans(&base, &a);
    let spans_b = collect_edit_spans(&base, &b);

    let mut out: Vec<String> = Vec::new();
    let mut ia = 0usize;
    let mut ib = 0usize;
    let mut base_pos = 0usize;
    let mut a_pos = 0usize;
    let mut b_pos = 0usize;

    loop {
        let next_a = spans_a.get(ia).map(|s| s.base_start);
        let next_b = spans_b.get(ib).map(|s| s.base_start);
        let next_start = match (next_a, next_b) {
            (Some(sa), Some(sb)) => sa.min(sb),
            (Some(sa), None) => sa,
            (None, Some(sb)) => sb,
            (None, None) => break,
        };

        if next_start > base_pos {
            out.extend(base[base_pos..next_start].iter().cloned());
            a_pos = map_target_pos(a_pos, base_pos, next_start);
            b_pos = map_target_pos(b_pos, base_pos, next_start);
            base_pos = next_start;
        }

        let a_pure_ins = spans_a
            .get(ia)
            .filter(|s| s.base_start == base_pos && s.base_end == base_pos)
            .copied();
        let b_pure_ins = spans_b
            .get(ib)
            .filter(|s| s.base_start == base_pos && s.base_end == base_pos)
            .copied();
        if a_pure_ins.is_some() || b_pure_ins.is_some() {
            let a_slice = match a_pure_ins {
                Some(s) => {
                    ia += 1;
                    a_pos = s.target_end;
                    &a[s.target_start..s.target_end]
                }
                None => &[],
            };
            let b_slice = match b_pure_ins {
                Some(s) => {
                    ib += 1;
                    b_pos = s.target_end;
                    &b[s.target_start..s.target_end]
                }
                None => &[],
            };
            if a_slice.is_empty() {
                out.extend(b_slice.iter().cloned());
            } else if b_slice.is_empty() || a_slice == b_slice {
                out.extend(a_slice.iter().cloned());
            } else {
                // 同一行插入点两边插入了不同内容，交回块级冲突展示
                return None;
            }
            continue;
        }

        let region_lo = base_pos;
        let mut region_hi = base_pos;
        if let Some(s) = spans_a.get(ia).filter(|s| s.base_start == region_lo) {
            region_hi = region_hi.max(s.base_end);
        }
        if let Some(s) = spans_b.get(ib).filter(|s| s.base_start == region_lo) {
            region_hi = region_hi.max(s.base_end);
        }

        let mut a_end = a_pos;
        let mut b_end = b_pos;
        let mut last_a_base = region_lo;
        let mut last_b_base = region_lo;
        loop {
            let mut extended = false;
            while let Some(s) = spans_a.get(ia).filter(|s| s.base_start < region_hi) {
                a_end = s.target_end;
                last_a_base = s.base_end;
                if s.base_end > region_hi {
                    region_hi = s.base_end;
                    extended = true;
                }
                ia += 1;
            }
            while let Some(s) = spans_b.get(ib).filter(|s| s.base_start < region_hi) {
                b_end = s.target_end;
                last_b_base = s.base_end;
                if s.base_end > region_hi {
                    region_hi = s.base_end;
                    extended = true;
                }
                ib += 1;
            }
            if !extended {
                break;
            }
        }
        a_end = map_target_pos(a_end, last_a_base, region_hi);
        b_end = map_target_pos(b_end, last_b_base, region_hi);

        let base_slice = &base[region_lo..region_hi];
        let a_slice = &a[a_pos..a_end];
        let b_slice = &b[b_pos..b_end];

        if a_slice == b_slice || b_slice == base_slice {
            out.extend(a_slice.iter().cloned());
        } else if a_slice == base_slice {
            out.extend(b_slice.iter().cloned());
        } else {
            return None;
        }

        base_pos = region_hi;
        a_pos = a_end;
        b_pos = b_end;
    }

    if base_pos < base.len() {
        out.extend(base[base_pos..].iter().cloned());
    }
    Some(out.join("\n"))
}

/// 执行确定性对称三方合并。返回自动合并结果或带干净冲突标记的结果。
///
/// 入口按正文内容字典序固定 `(a_text, b_text)` 参数顺序，保证
/// `merge(base, A, B) == merge(base, B, A)` 恒成立，双端各自算出逐字节一致的结果。
pub fn merge_blocks(base_text: &str, local_text: &str, remote_text: &str) -> MergeOutcome {
    let (a_text, b_text) = if local_text <= remote_text {
        (local_text, remote_text)
    } else {
        (remote_text, local_text)
    };

    if a_text == b_text {
        return MergeOutcome::Clean {
            content: a_text.to_string(),
        };
    }
    if a_text == base_text {
        return MergeOutcome::Clean {
            content: b_text.to_string(),
        };
    }
    if b_text == base_text {
        return MergeOutcome::Clean {
            content: a_text.to_string(),
        };
    }

    let base = split_blocks(base_text);
    let a = split_blocks(a_text);
    let b = split_blocks(b_text);

    let spans_a = collect_edit_spans(&base, &a);
    let spans_b = collect_edit_spans(&base, &b);

    let mut out: Vec<String> = Vec::new();
    let mut conflicts: Vec<ConflictBlock> = Vec::new();
    let mut ia = 0usize;
    let mut ib = 0usize;
    let mut base_pos = 0usize;
    let mut a_pos = 0usize;
    let mut b_pos = 0usize;

    loop {
        let next_a = spans_a.get(ia).map(|s| s.base_start);
        let next_b = spans_b.get(ib).map(|s| s.base_start);
        let next_start = match (next_a, next_b) {
            (Some(sa), Some(sb)) => sa.min(sb),
            (Some(sa), None) => sa,
            (None, Some(sb)) => sb,
            (None, None) => break,
        };

        // 1) 输出未变更的共同 Equal 块
        if next_start > base_pos {
            out.extend(base[base_pos..next_start].iter().cloned());
            a_pos = map_target_pos(a_pos, base_pos, next_start);
            b_pos = map_target_pos(b_pos, base_pos, next_start);
            base_pos = next_start;
        }

        // 2) 若在 base_pos 处存在纯插入 span（base_start == base_end == base_pos），成对确定性保留去重
        let a_pure_ins = spans_a
            .get(ia)
            .filter(|s| s.base_start == base_pos && s.base_end == base_pos)
            .copied();
        let b_pure_ins = spans_b
            .get(ib)
            .filter(|s| s.base_start == base_pos && s.base_end == base_pos)
            .copied();
        if a_pure_ins.is_some() || b_pure_ins.is_some() {
            let a_slice = match a_pure_ins {
                Some(s) => {
                    ia += 1;
                    a_pos = s.target_end;
                    &a[s.target_start..s.target_end]
                }
                None => &[],
            };
            let b_slice = match b_pure_ins {
                Some(s) => {
                    ib += 1;
                    b_pos = s.target_end;
                    &b[s.target_start..s.target_end]
                }
                None => &[],
            };
            merge_insertions(a_slice, b_slice, &mut out);
            continue;
        }

        // 3) 非空修改区间 [region_lo..region_hi]：吸收两侧全部重叠编辑，直至重新回到共同 Equal 锚点
        let region_lo = base_pos;
        let mut region_hi = base_pos;
        if let Some(s) = spans_a.get(ia).filter(|s| s.base_start == region_lo) {
            region_hi = region_hi.max(s.base_end);
        }
        if let Some(s) = spans_b.get(ib).filter(|s| s.base_start == region_lo) {
            region_hi = region_hi.max(s.base_end);
        }

        let mut a_end = a_pos;
        let mut b_end = b_pos;
        let mut last_a_base = region_lo;
        let mut last_b_base = region_lo;
        loop {
            let mut extended = false;
            while let Some(s) = spans_a.get(ia).filter(|s| s.base_start < region_hi) {
                a_end = s.target_end;
                last_a_base = s.base_end;
                if s.base_end > region_hi {
                    region_hi = s.base_end;
                    extended = true;
                }
                ia += 1;
            }
            while let Some(s) = spans_b.get(ib).filter(|s| s.base_start < region_hi) {
                b_end = s.target_end;
                last_b_base = s.base_end;
                if s.base_end > region_hi {
                    region_hi = s.base_end;
                    extended = true;
                }
                ib += 1;
            }
            if !extended {
                break;
            }
        }
        a_end = map_target_pos(a_end, last_a_base, region_hi);
        b_end = map_target_pos(b_end, last_b_base, region_hi);

        let base_slice = &base[region_lo..region_hi];
        let a_slice = &a[a_pos..a_end];
        let b_slice = &b[b_pos..b_end];

        if a_slice == b_slice || b_slice == base_slice {
            out.extend(a_slice.iter().cloned());
        } else if a_slice == base_slice {
            out.extend(b_slice.iter().cloned());
        } else {
            let base_joined = join_blocks(base_slice);
            let a_joined = join_blocks(a_slice);
            let b_joined = join_blocks(b_slice);
            let can_try_lines = !base_slice.is_empty()
                && !a_slice.is_empty()
                && !b_slice.is_empty()
                && !contains_conflict_markers(&base_joined)
                && !contains_conflict_markers(&a_joined)
                && !contains_conflict_markers(&b_joined);

            if can_try_lines {
                if let Some(line_merged) = try_merge_lines(&base_joined, &a_joined, &b_joined) {
                    out.extend(split_blocks(&line_merged));
                    base_pos = region_hi;
                    a_pos = a_end;
                    b_pos = b_end;
                    continue;
                }
            }

            let a_opt = (!a_slice.is_empty()).then_some(a_joined);
            let b_opt = (!b_slice.is_empty()).then_some(b_joined);
            push_conflict(
                &mut out,
                &mut conflicts,
                region_lo,
                Some(base_joined),
                a_opt,
                b_opt,
            );
        }

        base_pos = region_hi;
        a_pos = a_end;
        b_pos = b_end;
    }

    if base_pos < base.len() {
        out.extend(base[base_pos..].iter().cloned());
    }

    let content = join_blocks(&out);
    if conflicts.is_empty() {
        MergeOutcome::Clean { content }
    } else {
        MergeOutcome::Conflict { content, conflicts }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::data::blocks::split_blocks;

    fn blocks(text: &str) -> Vec<String> {
        split_blocks(text)
    }

    // ---------- 验收点：不同块改动自动合并 ----------
    #[test]
    fn merges_non_overlapping_block_edits_automatically() {
        let base = "标题\n\n原段落A\n\n原段落B";
        let local = "标题\n\n本地改了A\n\n原段落B";
        let remote = "标题\n\n原段落A\n\n远端改了B";

        let result = merge_blocks(base, local, remote);
        assert!(!result.is_conflict(), "不同块改动应自动合并");
        let final_blocks = blocks(result.content());
        assert!(final_blocks.iter().any(|b| b == "本地改了A"));
        assert!(final_blocks.iter().any(|b| b == "远端改了B"));
        assert_eq!(final_blocks.len(), 3);
    }

    // ---------- 验收点：同一块改动产生冲突，双方原改动都在 ----------
    #[test]
    fn conflicts_when_both_sides_edit_same_block() {
        let base = "原始内容";
        let local = "本地修改后的内容";
        let remote = "远端修改后的内容";

        let result = merge_blocks(base, local, remote);
        assert!(result.is_conflict(), "同一块都被改应判冲突");
        match &result {
            MergeOutcome::Conflict { conflicts, .. } => {
                assert_eq!(conflicts.len(), 1);
                assert_eq!(conflicts[0].local.as_deref(), Some("本地修改后的内容"));
                assert_eq!(conflicts[0].remote.as_deref(), Some("远端修改后的内容"));
                assert_eq!(conflicts[0].base.as_deref(), Some("原始内容"));
            }
            _ => unreachable!(),
        }
        // 双方原改动都必须出现在正文里，绝不静默覆盖
        assert!(result.content().contains("本地修改后的内容"));
        assert!(result.content().contains("远端修改后的内容"));
    }

    // ---------- 验收点：删除不复活 ----------
    #[test]
    fn deletion_wins_when_other_side_unchanged() {
        let base = "块A\n\n块B\n\n块C";
        let local = "块A\n\n块C"; // 删除块B
        let remote = "块A\n\n块B\n\n块C"; // 未改

        let result = merge_blocks(base, local, remote);
        assert!(!result.is_conflict());
        assert_eq!(blocks(result.content()), vec!["块A", "块C"]);
        assert!(!result.content().contains("块B"), "已删除的块不能被复活");
    }

    #[test]
    fn remote_deletion_also_wins_when_local_unchanged() {
        let base = "块A\n\n块B";
        let local = "块A\n\n块B";
        let remote = "块A";

        let result = merge_blocks(base, local, remote);
        assert!(!result.is_conflict());
        assert_eq!(blocks(result.content()), vec!["块A"]);
    }

    #[test]
    fn delete_vs_modify_same_block_is_conflict() {
        let base = "块A\n\n块B";
        let local = "块B"; // 本地删除块A
        let remote = "块A被改\n\n块B"; // 对端修改块A

        let result = merge_blocks(base, local, remote);
        assert!(result.is_conflict(), "删除 vs 修改同块应判冲突");
        assert!(result.content().contains("块A被改"));
        assert!(result.content().contains("删除"));
    }

    // ---------- 验收点：重复同步幂等 ----------
    #[test]
    fn repeated_sync_is_idempotent() {
        let base = "A\n\nB\n\nC";
        let version = "A改\n\nB\n\nC改";

        // 两端内容相同：结果等于该内容，且无冲突
        let first = merge_blocks(base, version, version);
        assert!(!first.is_conflict());
        assert_eq!(blocks(first.content()), blocks(version));

        // 以合并结果为新 base 再同步一次，结果不变
        let second = merge_blocks(first.content(), version, version);
        assert!(!second.is_conflict());
        assert_eq!(second.content(), first.content());

        // base 与两端完全一致时也不产生任何变化
        let third = merge_blocks(version, version, version);
        assert!(!third.is_conflict());
        assert_eq!(third.content(), first.content());
    }

    // ---------- 新增块的处理 ----------
    #[test]
    fn one_side_insertion_is_preserved() {
        let base = "唯一段落";
        let local = "唯一段落\n\n本地新增段落";
        let remote = "唯一段落";

        let result = merge_blocks(base, local, remote);
        assert!(!result.is_conflict());
        assert_eq!(blocks(result.content()), vec!["唯一段落", "本地新增段落"]);
    }

    #[test]
    fn identical_insertions_from_both_sides_are_deduplicated() {
        let base = "开头";
        let both = "开头\n\n共同新增";

        let result = merge_blocks(base, both, both);
        assert!(!result.is_conflict());
        assert_eq!(blocks(result.content()), vec!["开头", "共同新增"]);
    }

    #[test]
    fn both_sides_insert_different_blocks_keep_both() {
        let base = "锚点";
        let local = "锚点\n\n本地新增";
        let remote = "锚点\n\n远端新增";

        let result = merge_blocks(base, local, remote);
        assert!(!result.is_conflict(), "新增内容不构成覆盖，不应判冲突");
        assert!(blocks(result.content()).iter().any(|b| b == "本地新增"));
        assert!(blocks(result.content()).iter().any(|b| b == "远端新增"));
    }

    #[test]
    fn empty_base_with_two_new_notes_keeps_both() {
        let local = "本地的新笔记内容";
        let remote = "远端的新笔记内容";

        let result = merge_blocks("", local, remote);
        assert!(blocks(result.content())
            .iter()
            .any(|b| b == "本地的新笔记内容"));
        assert!(blocks(result.content())
            .iter()
            .any(|b| b == "远端的新笔记内容"));
    }

    // ---------- v1.2.9：确定性收敛（双端振荡回归） ----------
    #[test]
    fn merge_is_symmetric_when_arguments_are_swapped() {
        let base = "第一段\n\n第二段\n\n第三段";
        let a = "第一段（A改）\n\n第二段\n\n第三段";
        let b = "第一段\n\n第二段\n\n第三段（B改）";
        let ab = merge_blocks(base, a, b);
        let ba = merge_blocks(base, b, a);
        assert_eq!(
            ab.content(),
            ba.content(),
            "交换两端参数必须得到逐字节相同的结果"
        );
        assert_eq!(ab.is_conflict(), ba.is_conflict());
    }

    #[test]
    fn concurrent_insertions_are_symmetric_and_not_duplicated() {
        let base = "锚点";
        let a = "锚点\n\n来自 A 的段落";
        let b = "锚点\n\n来自 B 的段落";
        let ab = merge_blocks(base, a, b);
        let ba = merge_blocks(base, b, a);
        assert_eq!(ab.content(), ba.content());
        let bs = blocks(ab.content());
        assert_eq!(
            bs.iter().filter(|x| x.as_str() == "来自 A 的段落").count(),
            1
        );
        assert_eq!(
            bs.iter().filter(|x| x.as_str() == "来自 B 的段落").count(),
            1
        );
    }

    #[test]
    fn merging_with_one_side_unchanged_adopts_the_other_side() {
        let base = "原始内容";
        let changed = "改过的内容";
        assert_eq!(merge_blocks(base, base, changed).content(), changed);
        assert_eq!(merge_blocks(base, changed, base).content(), changed);
    }

    #[test]
    fn merging_an_already_converged_result_is_idempotent() {
        let base = "锚点";
        let a = "锚点\n\nA 新增";
        let b = "锚点\n\nB 新增";
        let converged = merge_blocks(base, a, b).content().to_string();
        let again = merge_blocks(&converged, &converged, &converged);
        assert!(!again.is_conflict());
        assert_eq!(again.content(), converged, "重复同步不得再增长正文");
    }

    // ---------- bug-12.25 回归：段落拆/合不产生假删除与块外重复 ----------
    #[test]
    fn split_paragraph_vs_inline_edit_has_no_duplication_or_fake_deletion() {
        let base = "- [ ]\n![](a.png)\n说明文字";
        let inline = "- [ ] ![](a.png)\n说明文字";
        let split = "- [ ]\n\n![](a.png)\n说明文字";

        let ab = merge_blocks(base, inline, split);
        let ba = merge_blocks(base, split, inline);
        assert!(ab.is_conflict());
        assert_eq!(ab.content(), ba.content(), "交换参数必须逐字节对称");
        assert!(
            !ab.content().contains("已删除"),
            "拆段冲突不得出现假删除标记: {}",
            ab.content()
        );
        assert_eq!(
            ab.content().matches("<<<<<<<").count(),
            1,
            "只应生成 1 个冲突块: {}",
            ab.content()
        );
        assert_eq!(
            ab.content().matches("说明文字").count(),
            2,
            "说明文字只能出现在冲突双方内，绝不能在块外重复: {}",
            ab.content()
        );
    }

    #[test]
    fn split_paragraph_vs_non_overlapping_tail_edit_auto_merges_cleanly() {
        let base = "- [ ]\n![](a.png)\n说明文字";
        let split = "- [ ]\n\n![](a.png)\n说明文字";
        let tail_edit = "- [ ]\n![](a.png)\n说明文字【已解决】";

        let ab = merge_blocks(base, split, tail_edit);
        let ba = merge_blocks(base, tail_edit, split);
        assert!(
            !ab.is_conflict(),
            "一端加空行拆段、另一端改段尾应行级无冲突合并: {}",
            ab.content()
        );
        assert_eq!(ab.content(), ba.content());
        assert_eq!(ab.content(), "- [ ]\n\n![](a.png)\n说明文字【已解决】");
    }

    #[test]
    fn join_paragraphs_vs_edit_has_no_duplication_or_fake_deletion() {
        let base = "- [ ]\n\n![](a.png)\n说明文字";
        let joined = "- [ ]\n![](a.png)\n说明文字";
        let edited = "- [ ]\n\n![](a.png)\n说明文字【已改】";

        let ab = merge_blocks(base, joined, edited);
        let ba = merge_blocks(base, edited, joined);
        assert!(
            !ab.is_conflict(),
            "并段与非重叠段尾修改应行级无冲突合并: {}",
            ab.content()
        );
        assert_eq!(ab.content(), ba.content());
        assert_eq!(ab.content(), "- [ ]\n![](a.png)\n说明文字【已改】");
        assert!(!ab.content().contains("已删除"));
    }

    #[test]
    fn atomic_conflict_block_with_blank_lines_is_not_shattered_on_remerge() {
        let conflict_block = "<<<<<<< 版本 A\n- [ ] ![](a.png)\n说明\n=======\n- [ ]\n\n![](a.png)\n说明\n>>>>>>> 版本 B";
        let base = format!("开头\n\n{conflict_block}\n\n结尾");
        let a = format!("开头已改\n\n{conflict_block}\n\n结尾");
        let b = format!("开头\n\n{conflict_block}\n\n结尾已改");

        let merged = merge_blocks(&base, &a, &b);
        assert!(!merged.is_conflict(), "修改无关段不应破坏含空行冲突块");
        assert_eq!(merged.content().matches(conflict_block).count(), 1);
        assert!(merged.content().contains("开头已改"));
        assert!(merged.content().contains("结尾已改"));
    }
}
