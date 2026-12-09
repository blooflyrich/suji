package com.suji.notes.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.home.NoteDisplayUtils
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState

/**
 * 编辑页顶部标题、元信息行（含防窄屏裁切隐私胶囊）与极简东方印签条：
 * 严格遵循 `SujiTokens.EditorHorizontalPadding`（左右对称 20dp）。
 */
@Composable
fun EditorMetaHeader(
    title: String,
    updatedAt: String,
    readWordCount: () -> Int,
    category: String,
    pinned: Boolean,
    privacy: String,
    tags: List<String>,
    allNotebookTags: List<Pair<String, Int>>,
    tagEditing: Boolean,
    dismissSignal: Int,
    onTitleChange: (String) -> Unit,
    onTitleNext: () -> Unit,
    onTitleFocusChanged: (Boolean) -> Unit = {},
    onTogglePin: () -> Unit,
    onOpenPrivacySheet: () -> Unit,
    onChangeTags: (List<String>) -> Unit,
    onClickTag: (String) -> Unit,
    onTagEditingChanged: (Boolean) -> Unit = {},
    onTagBarBoundsChanged: (Rect) -> Unit = {},
    isEditingFocused: Boolean = false,
    pureReadingMode: Boolean = false,
    collapseMetaRows: Boolean = false,
    readingWidth: String = "comfortable",
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val isFullWidth = readingWidth == "full"
    val hPad = if (isFullWidth) 12.dp else SujiTokens.EditorHorizontalPadding
    val showTagBar = !pureReadingMode || tagEditing || tags.isNotEmpty()

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .then(if (isFullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(max = 700.dp).fillMaxWidth())
                .padding(horizontal = hPad)
                .padding(top = 10.dp, bottom = 8.dp)
        ) {
        val titleStyle = TextStyle(
            fontFamily = fontFamily,
            fontSize = 21.sp,
            lineHeight = 29.sp,
            fontWeight = FontWeight.Bold,
            color = colors.ink
        )
        BasicTextField(
            value = title,
            onValueChange = onTitleChange,
            textStyle = titleStyle,
            singleLine = true,
            cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { onTitleNext() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { onTitleFocusChanged(it.isFocused) },
            decorationBox = { inner ->
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (title.isEmpty()) {
                        Text(
                            text = sujiString(R.string.tr_common_untitled_note),
                            style = titleStyle.copy(color = colors.inkGhost.copy(alpha = 0.55f)),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    inner()
                }
            }
        )

        AnimatedVisibility(
            visible = !collapseMetaRows,
            enter = expandVertically(tween(200, easing = SujiTokens.EaseSilky)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(190, easing = SujiTokens.EaseSilky)) + fadeOut(tween(120))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                EditorMetaInfoRow(
                    updatedAt = updatedAt,
                    readWordCount = readWordCount,
                    category = category,
                    pinned = pinned,
                    privacy = privacy,
                    isEditingFocused = isEditingFocused,
                    onTogglePin = onTogglePin,
                    onOpenPrivacySheet = onOpenPrivacySheet
                )
                AnimatedVisibility(
                    visible = showTagBar,
                    enter = expandVertically(tween(180, easing = SujiTokens.EaseSilky)) + fadeIn(tween(150)),
                    exit = shrinkVertically(tween(160, easing = SujiTokens.EaseSilky)) + fadeOut(tween(110))
                ) {
                    Box(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        NoteTagBar(
                            tags = tags,
                            allTagStats = allNotebookTags,
                            editing = tagEditing,
                            dismissSignal = dismissSignal,
                            onChangeTags = onChangeTags,
                            onClickTag = onClickTag,
                            onEditingChange = onTagEditingChanged,
                            onTagBarBoundsChanged = onTagBarBoundsChanged,
                            pureReadingMode = pureReadingMode
                        )
                    }
                }
            }
        }
        }
        HorizontalDivider(
            color = colors.paperDeep.copy(alpha = 0.35f),
            thickness = 0.6.dp,
            modifier = Modifier
                .then(if (isFullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(max = 700.dp).fillMaxWidth())
                .padding(horizontal = hPad)
        )
    }
}

@Composable
private fun EditorMetaInfoRow(
    updatedAt: String,
    readWordCount: () -> Int,
    category: String,
    pinned: Boolean,
    privacy: String,
    isEditingFocused: Boolean,
    onTogglePin: () -> Unit,
    onOpenPrivacySheet: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = formatUpdatedDateTime(updatedAt),
                style = sujiTightTextStyle(fontFamily, 11.sp, 11.sp, colors.inkGhost).copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = "·",
                style = sujiTightTextStyle(fontFamily, 11.sp, 11.sp, colors.inkGhost.copy(alpha = 0.55f)),
                maxLines = 1,
                softWrap = false
            )
            EditorWordCountText(readWordCount = readWordCount, color = colors.inkGhost)
            if (category.isNotBlank()) {
                Text(
                    text = "·",
                    style = sujiTightTextStyle(fontFamily, 11.sp, 11.sp, colors.inkGhost.copy(alpha = 0.55f)),
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = category.substringAfterLast('/'),
                    style = sujiTightTextStyle(fontFamily, 11.sp, 11.sp, colors.inkFaint),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (pinned) {
                Row(
                    modifier = Modifier
                        .height(19.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.accentMist.copy(alpha = 0.85f))
                        .clickable {
                            haptics.confirm()
                            onTogglePin()
                        }
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(Icons.Rounded.PushPin, null, tint = colors.accent, modifier = Modifier.size(10.dp))
                    Text(
                        text = "已置顶",
                        style = sujiTightTextStyle(fontFamily, 10.sp, 10.sp, colors.accent, FontWeight.Medium),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = privacy.isNotEmpty() || isEditingFocused,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(180))
        ) {
            NotePrivacyPill(privacy = privacy, onClick = onOpenPrivacySheet)
        }
    }
}

@Composable
private fun EditorWordCountText(readWordCount: () -> Int, color: Color) {
    val fontFamily = LocalSujiFontFamily.current
    Text(
        text = sujiString(R.string.tr_common_word_count, readWordCount()),
        style = sujiTightTextStyle(fontFamily, 11.sp, 11.sp, color).copy(fontFeatureSettings = "tnum"),
        maxLines = 1,
        softWrap = false
    )
}

@Composable
private fun NotePrivacyPill(privacy: String, onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val isVault = privacy == "vault"
    val isMasked = privacy == "masked"
    val shape = RoundedCornerShape(50)
    val bg = when {
        isVault -> colors.accent
        isMasked -> colors.accentMist.copy(alpha = 0.90f)
        else -> colors.paperWarm.copy(alpha = 0.80f)
    }
    val fg = when {
        isVault -> colors.onAccent
        isMasked -> colors.accent
        else -> colors.inkFaint
    }
    val border = when {
        isVault -> colors.accent
        isMasked -> colors.accent.copy(alpha = 0.32f)
        else -> colors.paperDeep.copy(alpha = 0.60f)
    }
    val icon = when {
        isVault -> Icons.Rounded.Lock
        isMasked -> Icons.Rounded.VisibilityOff
        else -> Icons.Rounded.LockOpen
    }
    val label = when {
        isVault -> "暗匣中"
        isMasked -> "防窥中"
        else -> "隐私保护"
    }

    Row(
        modifier = Modifier
            .height(23.dp)
            .clip(shape)
            .background(bg)
            .border(0.7.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.5.dp)
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(11.dp))
        Text(
            text = label,
            style = sujiTightTextStyle(fontFamily, 10.5.sp, 10.5.sp, fg, FontWeight.Medium),
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * 1:1 复刻 `NotePrivacyPill.tsx` 底部三选一隐私浮层（支持物理返回键与左滑首帧瞬收）。
 */
@Composable
fun EditorPrivacyBottomSheet(
    visible: Boolean,
    currentPrivacy: String,
    dockHaze: HazeState,
    onSelectPrivacy: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalSujiColors.current
    if (visible) BackHandler(onBack = onDismiss)

    AnimatedVisibility(visible = visible, enter = fadeIn(tween(140)), exit = fadeOut(tween(140))) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (colors.isDark) 0.48f else 0.24f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter
        ) {
            SujiGlassSurface(
                hazeState = dockHaze,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                enablePrism = false,
                elevation = 14.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = {})
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(34.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(colors.inkGhost.copy(alpha = 0.4f))
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val fontFamily = LocalSujiFontFamily.current
                        Text("隐私保护方式", style = sujiTightTextStyle(fontFamily, 12.5.sp, 15.sp, colors.inkSoft, FontWeight.SemiBold))
                        Text("跨端同步生效", style = sujiTightTextStyle(fontFamily, 10.5.sp, 12.sp, colors.inkGhost))
                    }
                    PrivacyOptionCard("公开显示", "常规笔记，列表与搜索正常展示", currentPrivacy == "") {
                        onDismiss(); if (currentPrivacy != "") onSelectPrivacy("")
                    }
                    PrivacyOptionCard("防窥隐藏", "留在原列表，自动遮罩摘要与封面图", currentPrivacy == "masked") {
                        onDismiss(); if (currentPrivacy != "masked") onSelectPrivacy("masked")
                    }
                    PrivacyOptionCard("移入暗匣", "主列表、分类与搜索彻底隐身（指纹 / PIN 解锁）", currentPrivacy == "vault") {
                        onDismiss(); if (currentPrivacy != "vault") onSelectPrivacy("vault")
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivacyOptionCard(title: String, desc: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colors.accentMist.copy(alpha = 0.85f) else colors.cardSurface.copy(alpha = 0.88f))
            .border(if (selected) 1.dp else 0.7.dp, if (selected) colors.accent.copy(alpha = 0.45f) else colors.paperDeep.copy(alpha = 0.55f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (selected) colors.accent else colors.ink)
            Text(desc, fontSize = 11.sp, color = colors.inkFaint)
        }
        if (selected) {
            Box(Modifier.size(19.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Check, null, tint = colors.onAccent, modifier = Modifier.size(12.dp))
            }
        }
    }
}

private fun formatUpdatedDateTime(iso: String): String {
    if (iso.isBlank()) return "新草稿"
    val date = NoteDisplayUtils.formatShortDate(iso)
    val time = if (iso.length >= 16 && (iso[10] == 'T' || iso[10] == ' ')) iso.substring(11, 16) else ""
    return if (time.isNotEmpty()) "$date $time" else date
}
