package com.suji.notes.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.OrientalTagPill
import com.suji.notes.ui.theme.SujiTokens

/**
 * 1B 像素级对齐分类行（首页目录树与全屏分类浏览页共用）：
 * 数量角标紧跟目录名右侧，最右侧严格对齐 3 枚 `26×26dp` 槽位（新建笔记 / 新建子分类 / 只看此分类）。
 */
@Composable
fun CategoryFolderRow1B(
    node: CategoryNode,
    expanded: Boolean,
    activeFilter: Boolean,
    onClickRow: () -> Unit,
    onLongPress: () -> Unit,
    onCreateNoteHere: () -> Unit,
    onCreateSubcategory: () -> Unit,
    onToggleFilter: () -> Unit,
    showChevronDotIfLeaf: Boolean = false
) {
    val colors = LocalSujiColors.current
    val haptic = LocalHapticFeedback.current
    val indent = (node.depth * 14).dp
    val guideColor = colors.accent.copy(alpha = 0.16f)
    val rowShape = RoundedCornerShape(10.dp)
    val bg = when {
        activeFilter -> colors.accentMist.copy(alpha = 0.85f)
        expanded && node.depth == 0 -> colors.paperWarm.copy(alpha = 0.55f)
        else -> colors.paper.copy(alpha = 0f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                if (node.depth > 0) {
                    val x = ((node.depth - 1) * 14 + 13).dp.toPx()
                    drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            .padding(start = indent)
            .height(38.dp)
            .clip(rowShape)
            .background(bg)
            .then(
                if (activeFilter) Modifier.border(0.75.dp, colors.accent.copy(alpha = 0.28f), rowShape) else Modifier
            )
            .combinedClickable(
                onClick = onClickRow,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPress()
                }
            )
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (showChevronDotIfLeaf && node.children.isEmpty()) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(colors.accent.copy(alpha = 0.30f)))
            }
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = if (activeFilter) colors.accent else colors.inkGhost,
                modifier = Modifier.size(15.dp).rotate(if (expanded) 90f else 0f)
            )
        }
        Icon(
            imageVector = if (expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
            contentDescription = null,
            tint = if (activeFilter || expanded) colors.accent else colors.accent.copy(alpha = 0.68f),
            modifier = Modifier.size(15.dp)
        )
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = node.name,
                fontSize = if (node.depth == 0) 13.sp else 12.5.sp,
                fontWeight = if (node.depth == 0 || activeFilter) FontWeight.Medium else FontWeight.Normal,
                color = if (activeFilter) colors.accent else colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                text = "${node.totalCount}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = if (activeFilter) colors.accent else colors.inkFaint,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (activeFilter) colors.accent.copy(alpha = 0.16f) else colors.paperDeep.copy(alpha = 0.45f))
                    .padding(horizontal = 6.dp, vertical = 1.dp)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            SujiIconSlot(
                icon = Icons.AutoMirrored.Rounded.NoteAdd,
                contentDescription = "在此分类新建笔记",
                onClick = onCreateNoteHere,
                slotWidth = SujiTokens.CategoryActionSlotSize,
                slotHeight = SujiTokens.CategoryActionSlotSize,
                iconSize = 14.dp,
                tint = colors.inkFaint
            )
            SujiIconSlot(
                icon = Icons.Rounded.CreateNewFolder,
                contentDescription = "新建子分类",
                onClick = onCreateSubcategory,
                slotWidth = SujiTokens.CategoryActionSlotSize,
                slotHeight = SujiTokens.CategoryActionSlotSize,
                iconSize = 14.dp,
                tint = colors.inkFaint
            )
            SujiIconSlot(
                icon = Icons.Rounded.FilterAlt,
                contentDescription = "只看此分类",
                onClick = onToggleFilter,
                slotWidth = SujiTokens.CategoryActionSlotSize,
                slotHeight = SujiTokens.CategoryActionSlotSize,
                iconSize = 14.dp,
                tint = colors.inkFaint,
                active = activeFilter
            )
        }
    }
}

@Composable
fun InlineSubcategoryInputRow(
    parentName: String,
    depth: Int,
    value: String,
    onValueChange: (String) -> Unit,
    onCommit: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (depth * 14 + 8).dp, end = 4.dp, top = 2.dp, bottom = 2.dp)
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(colors.cardSurface)
            .border(0.75.dp, colors.accent.copy(alpha = 0.40f), RoundedCornerShape(9.dp))
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        SujiSingleLineInput(
            value = value,
            onValueChange = onValueChange,
            placeholder = "在「$parentName」下新建子分类…",
            fontSize = 12.sp,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onCommit() }),
            modifier = Modifier.weight(1f)
        )
        SujiIconSlot(Icons.Rounded.Check, "确认", onCommit, slotWidth = 24.dp, slotHeight = 24.dp, iconSize = 14.dp, tint = colors.accent, enabled = value.isNotBlank())
        SujiIconSlot(Icons.Rounded.Close, "取消", onCancel, slotWidth = 24.dp, slotHeight = 24.dp, iconSize = 13.dp, tint = colors.inkGhost)
    }
}

@Composable
fun TreeSectionHeaderRow(label: String, count: Int, pinned: Boolean) {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (pinned) {
                Icon(Icons.Rounded.PushPin, null, tint = colors.accent, modifier = Modifier.size(11.dp).rotate(25f))
            }
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = if (pinned) colors.accent else colors.inkGhost
            )
        }
        Text(
            text = "$count",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = colors.inkGhost
        )
    }
}

/**
 * 紧凑双行清单笔记文字区（~56dp 黄金横向比例）：首行粗体标题+徽标+贴右日期，次行摘要+右侧印签/分类。
 */
@Composable
internal fun NoteListRowTextColumn(
    note: NoteMetadata,
    titleText: String,
    previewText: String,
    searchQuery: String,
    ocrMatched: Boolean = false,
    showCategoryChip: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val highlightBg = colors.accent.copy(alpha = 0.18f)
    val firstTag = note.tags.firstOrNull()

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().height(17.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = NoteDisplayUtils.buildHighlightedText(titleText, searchQuery, highlightBg, colors.accent),
                style = sujiTightTextStyle(fontFamily, 13.5.sp, 17.sp, colors.ink, FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (note.isMasked || note.isVault) {
                NoteMiniBadge(if (note.isVault) "暗匣" else "防窥", Icons.Rounded.Lock)
            }
            if (note.hasAudio && !note.isMasked) {
                NoteMiniBadge("语音", Icons.Rounded.Mic)
            }
            if (ocrMatched && !note.isMasked) {
                OcrMatchedBadge()
            }
            Text(
                text = NoteDisplayUtils.formatShortDate(note.updatedAt),
                style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 12.sp, colors.inkGhost),
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth().height(16.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (note.isMasked) {
                Text(
                    text = "私密内容已隐藏 · 点开查看",
                    style = sujiTightTextStyle(fontFamily, 11.sp, 15.sp, colors.accent.copy(alpha = 0.82f), FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Text(
                    text = NoteDisplayUtils.buildHighlightedText(previewText, searchQuery, highlightBg, colors.accent),
                    style = sujiTightTextStyle(fontFamily, 11.5.sp, 15.sp, colors.inkFaint),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            if (firstTag != null) {
                OrientalTagPill(tag = firstTag, compact = true, modifier = Modifier.widthIn(max = 76.dp))
                if (note.tags.size > 1) {
                    Text(
                        text = "+${note.tags.size - 1}",
                        style = sujiTightTextStyle(FontFamily.Monospace, 8.5.sp, 10.sp, colors.inkGhost),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            } else if (showCategoryChip && note.category.isNotBlank()) {
                Text(
                    text = note.category.substringAfterLast('/'),
                    style = sujiTightTextStyle(fontFamily, 9.5.sp, 12.sp, colors.accent.copy(alpha = 0.85f), FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 76.dp)
                )
            }
        }
    }
}
