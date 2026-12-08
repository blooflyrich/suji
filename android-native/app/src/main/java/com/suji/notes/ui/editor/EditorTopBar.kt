package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiTopBar
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState

/**
 * 1:1 复刻 v3.2.2 44dp 极简编辑顶栏：
 * 左区（`weight(1f)`）：`< 笔记` 返回 + 保存微状态点与文案；
 * 右区（不可压缩）：撤销 / 重做（编辑态）、可选「悬浮球」、Markdown「预览 / 编辑」胶囊、`···` 更多菜单。
 */
@Composable
fun EditorTopBar(
    isPlain: Boolean,
    markdownMode: MarkdownViewMode,
    saveState: EditorSaveState,
    canUndo: Boolean,
    canRedo: Boolean,
    floatingBubbleEnabled: Boolean,
    moreMenuOpen: Boolean,
    onBack: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onCollapseToBubble: () -> Unit,
    onToggleMarkdownMode: () -> Unit,
    onToggleMoreMenu: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val showUndoRedo = isPlain || markdownMode == MarkdownViewMode.EDIT

    val saveLabel = when (saveState) {
        EditorSaveState.SAVED -> sujiString(R.string.tr_main_status_bar_save_state_saved)
        EditorSaveState.DIRTY -> sujiString(R.string.tr_main_status_bar_save_state_dirty)
        EditorSaveState.SAVING -> sujiString(R.string.tr_main_status_bar_save_state_saving)
        EditorSaveState.ERROR -> sujiString(R.string.tr_main_status_bar_save_state_error)
    }
    val saveDotColor = when (saveState) {
        EditorSaveState.ERROR -> colors.danger
        EditorSaveState.DIRTY -> Color(0xFFD99B26)
        EditorSaveState.SAVING -> colors.accent
        EditorSaveState.SAVED -> colors.accent.copy(alpha = 0.55f)
    }
    val saveTextColor = when (saveState) {
        EditorSaveState.ERROR -> colors.danger
        EditorSaveState.DIRTY -> Color(0xFFD99B26)
        else -> colors.inkGhost
    }

    SujiTopBar(
        modifier = modifier,
        horizontalPadding = 8.dp,
        left = {
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onBack)
                    .padding(start = 2.dp, end = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = sujiString(R.string.tr_common_back),
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "笔记",
                    style = sujiTightTextStyle(fontFamily, 14.sp, 18.sp, colors.accent, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
            }
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(saveDotColor)
                )
                Text(
                    text = saveLabel,
                    style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 13.sp, saveTextColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        right = {
            if (showUndoRedo) {
                SujiIconSlot(
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    contentDescription = sujiString(R.string.tr_main_editor_undo_label),
                    onClick = onUndo,
                    enabled = canUndo,
                    slotWidth = 30.dp,
                    slotHeight = 30.dp,
                    iconSize = 17.dp
                )
                SujiIconSlot(
                    icon = Icons.AutoMirrored.Rounded.Redo,
                    contentDescription = sujiString(R.string.tr_main_editor_redo_label),
                    onClick = onRedo,
                    enabled = canRedo,
                    slotWidth = 30.dp,
                    slotHeight = 30.dp,
                    iconSize = 17.dp
                )
            }
            if (floatingBubbleEnabled) {
                SujiPill(
                    text = "悬浮球",
                    height = 28.dp,
                    tinted = true,
                    onClick = onCollapseToBubble
                )
            }
            if (!isPlain) {
                val isEdit = markdownMode == MarkdownViewMode.EDIT
                SujiPill(
                    text = if (isEdit) {
                        sujiString(R.string.tr_settings_default_view_preview)
                    } else {
                        sujiString(R.string.tr_settings_default_view_edit)
                    },
                    height = 28.dp,
                    filled = isEdit,
                    tinted = !isEdit,
                    onClick = onToggleMarkdownMode
                )
            }
            SujiIconSlot(
                icon = Icons.Rounded.MoreHoriz,
                contentDescription = "更多操作",
                onClick = onToggleMoreMenu,
                active = moreMenuOpen,
                slotWidth = 32.dp,
                slotHeight = 32.dp,
                iconSize = 18.dp
            )
        }
    )
}

/**
 * 编辑页右上角 `···` 纯净雾面玻璃操作菜单（`enablePrism = false`，防超屏裁切，含移入回收站二次确认）。
 */
@Composable
fun EditorMoreMenuOverlay(
    visible: Boolean,
    dockHaze: HazeState,
    hasSavedNoteId: Boolean,
    isPlain: Boolean,
    pinned: Boolean,
    privacy: String,
    saveState: EditorSaveState,
    onDismiss: () -> Unit,
    onSaveNow: () -> Unit,
    onOpenPoster: () -> Unit,
    onExportMarkdown: () -> Unit,
    onTogglePin: () -> Unit,
    onMoveCategory: () -> Unit,
    onToggleMasked: () -> Unit,
    onToggleVault: () -> Unit,
    onPickImage: () -> Unit,
    onPasteImage: () -> Unit,
    onRecordVoice: () -> Unit,
    onCleanUnusedImages: () -> Unit,
    onOpenSettings: () -> Unit,
    onDeleteNote: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    var deleteConfirm by remember(visible) { mutableStateOf(false) }

    if (visible) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = SujiTokens.TopBarHeight + 6.dp, end = 12.dp),
        contentAlignment = Alignment.TopEnd
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(130)) + slideInVertically(tween(160, easing = SujiTokens.EaseOut)) { -it / 6 },
            exit = fadeOut(tween(110)) + slideOutVertically(tween(120)) { -it / 8 }
        ) {
            SujiGlassSurface(
                hazeState = dockHaze,
                shape = RoundedCornerShape(18.dp),
                enablePrism = false,
                elevation = 10.dp,
                modifier = Modifier.width(224.dp)
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp)
                ) {
                    val saveHint = when (saveState) {
                        EditorSaveState.SAVED -> sujiString(R.string.tr_main_status_bar_save_state_saved)
                        EditorSaveState.DIRTY -> sujiString(R.string.tr_main_status_bar_save_state_dirty)
                        EditorSaveState.SAVING -> sujiString(R.string.tr_main_status_bar_save_state_saving)
                        EditorSaveState.ERROR -> sujiString(R.string.tr_main_status_bar_save_state_error)
                    }
                    MoreMenuRow(sujiString(R.string.tr_common_save), saveHint) { onDismiss(); onSaveNow() }
                    MoreMenuDivider()
                    MoreMenuRow("生成素记长图", "分享海报") { onDismiss(); onOpenPoster() }
                    if (!isPlain && hasSavedNoteId) {
                        MoreMenuDivider()
                        MoreMenuRow(sujiString(R.string.tr_note_menu_export)) { onDismiss(); onExportMarkdown() }
                    }
                    MoreMenuDivider()
                    MoreMenuRow(if (pinned) "取消置顶" else "置顶笔记") { haptics.confirm(); onDismiss(); onTogglePin() }
                    MoreMenuDivider()
                    MoreMenuRow(sujiString(R.string.tr_note_menu_move_to_category)) { onDismiss(); onMoveCategory() }
                    MoreMenuDivider()
                    MoreMenuRow(
                        label = if (privacy == "masked") "取消防窥隐藏" else "防窥隐藏内容",
                        trailing = if (privacy == "masked") "已开启" else "列表遮罩"
                    ) { onDismiss(); onToggleMasked() }
                    MoreMenuDivider()
                    MoreMenuRow(
                        label = if (privacy == "vault") "移出私密暗匣" else "移入私密暗匣",
                        trailing = if (privacy == "vault") "恢复显示" else "彻底隐藏",
                        accent = true
                    ) { onDismiss(); onToggleVault() }
                    MoreMenuSectionGap()
                    MoreMenuRow("插入图片") { onDismiss(); onPickImage() }
                    MoreMenuDivider()
                    MoreMenuRow("粘贴剪贴板图片") { onDismiss(); onPasteImage() }
                    MoreMenuDivider()
                    MoreMenuRow("开始录音") { onDismiss(); onRecordVoice() }
                    if (hasSavedNoteId) {
                        MoreMenuDivider()
                        MoreMenuRow(sujiString(R.string.tr_main_images_clean_unused)) { onDismiss(); onCleanUnusedImages() }
                    }
                    MoreMenuSectionGap()
                    MoreMenuRow(sujiString(R.string.tr_main_window_settings)) { onDismiss(); onOpenSettings() }
                    if (hasSavedNoteId) {
                        MoreMenuSectionGap()
                        if (deleteConfirm) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(sujiString(R.string.tr_main_editor_confirm_delete), fontSize = 11.5.sp, color = colors.danger)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SujiPill(
                                        text = "移入回收站",
                                        height = 28.dp,
                                        borderColor = colors.danger.copy(alpha = 0.55f),
                                        onClick = { haptics.destructive(); onDismiss(); onDeleteNote() },
                                        modifier = Modifier.weight(1f)
                                    )
                                    SujiPill(
                                        text = sujiString(R.string.tr_common_cancel),
                                        height = 28.dp,
                                        onClick = { deleteConfirm = false }
                                    )
                                }
                            }
                        } else {
                            MoreMenuRow(sujiString(R.string.tr_note_menu_delete), danger = true) { haptics.tick(); deleteConfirm = true }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MoreMenuRow(
    label: String,
    trailing: String? = null,
    accent: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val fg = when {
        danger -> colors.danger
        accent -> colors.accent
        else -> colors.inkSoft
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = sujiTightTextStyle(fontFamily, 13.sp, 17.sp, fg),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = sujiTightTextStyle(FontFamily.Monospace, 10.5.sp, 14.sp, if (accent) colors.accent.copy(alpha = 0.78f) else colors.inkGhost),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun MoreMenuDivider() {
    val colors = LocalSujiColors.current
    HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.28f), thickness = 0.5.dp)
}

@Composable
private fun MoreMenuSectionGap() {
    val colors = LocalSujiColors.current
    HorizontalDivider(
        color = colors.paperDeep.copy(alpha = 0.45f),
        thickness = 0.8.dp,
        modifier = Modifier.padding(vertical = 3.dp)
    )
}
