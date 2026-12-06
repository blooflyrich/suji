package com.suji.notes.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.OrientalTagPill
import com.suji.notes.ui.theme.normalizeTag

/**
 * 免手打 `/` 归入分组弹窗：
 * 支持点选已有大类或输入新分组名，自动将 `周报` 归组为 `工作/周报`（若已在分组内支持一键移出分组）。
 */
@Composable
internal fun TagGroupDialog(
    tag: String,
    allTagStats: List<Pair<String, Int>>,
    scopedNotes: List<NoteMetadata>,
    onDismiss: () -> Unit,
    onConfirm: (newTag: String, isMerge: Boolean) -> Unit
) {
    val colors = LocalSujiColors.current
    val (currentGroup, currentLeaf) = remember(tag) { TagOrganizerEngine.splitTagGroupAndLeaf(tag) }
    var draft by remember(tag) { mutableStateOf(currentGroup) }
    val existingGroups = remember(allTagStats) { TagOrganizerEngine.collectExistingTagGroups(allTagStats) }
    val cleanGroup = remember(draft) { normalizeTag(draft) }
    val previewTarget = remember(tag, cleanGroup) {
        if (cleanGroup.isEmpty()) "" else TagOrganizerEngine.buildGroupedTagName(tag, cleanGroup)
    }
    val willMerge = remember(previewTarget, tag, allTagStats) {
        previewTarget.isNotEmpty() &&
            !previewTarget.equals(tag, ignoreCase = true) &&
            allTagStats.any { it.first.equals(previewTarget, ignoreCase = true) }
    }
    val affected = remember(scopedNotes, tag) {
        TagOrganizerEngine.countAffectedNotesForTag(scopedNotes, tag, includeChildren = true)
    }
    val canCommit = cleanGroup.isNotEmpty() && previewTarget.isNotEmpty() && previewTarget != tag

    Dialog(onDismissRequest = onDismiss) {
        TagDialogCard {
            DialogTitleRow(sujiString(R.string.tr_tags_group_title), onDismiss)
            Text(sujiString(R.string.tr_tags_group_desc, tag, currentLeaf), fontSize = 11.5.sp, color = colors.inkSoft)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.paperWarm)
                    .border(0.7.dp, colors.paperDeep, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text("#", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.accent)
                SujiSingleLineInput(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = sujiString(R.string.tr_tags_group_placeholder),
                    fontSize = 12.5.sp,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canCommit) onConfirm(previewTarget, willMerge) }),
                    modifier = Modifier.weight(1f)
                )
            }
            if (existingGroups.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(sujiString(R.string.tr_tags_group_existing), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = colors.inkGhost)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        existingGroups.forEach { group ->
                            OrientalTagPill(
                                tag = group,
                                active = cleanGroup.equals(group, ignoreCase = true),
                                onClick = { draft = group }
                            )
                        }
                    }
                }
            }
            if (canCommit) {
                Text(
                    text = "#$tag → #$previewTarget",
                    style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 14.sp, colors.inkSoft),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(colors.paperWarm)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            if (willMerge) {
                Text(
                    text = sujiString(R.string.tr_tags_rename_will_merge, previewTarget),
                    style = sujiTightTextStyle(LocalSujiFontFamily.current, 11.sp, 14.sp, colors.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.accentMist.copy(alpha = 0.72f))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            if (currentGroup.isNotEmpty() && currentLeaf.isNotEmpty()) {
                val ungroupMerge = allTagStats.any { it.first.equals(currentLeaf, ignoreCase = true) }
                Text(
                    text = sujiString(R.string.tr_tags_group_remove, currentLeaf),
                    fontSize = 11.5.sp,
                    color = colors.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConfirm(currentLeaf, ungroupMerge) }
                        .padding(vertical = 4.dp, horizontal = 2.dp)
                )
            }
            Text(sujiString(R.string.tr_tags_rename_affected_hint, affected), fontSize = 11.sp, color = colors.inkGhost)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SujiPill(
                    text = sujiString(R.string.tr_tags_group_confirm),
                    filled = canCommit,
                    onClick = { if (canCommit) onConfirm(previewTarget, willMerge) }
                )
            }
        }
    }
}
