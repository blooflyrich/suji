package com.suji.notes.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * 1:1 复刻 v3.0.0~v3.2.2 键盘伴随格式工具栏：
 * - 仅在弹出软键盘编辑时浮现于键盘正上方（日常阅读零杂栏）；
 * - 录音与插图前置至高频黄金位，右侧固定「完成」竹青胶囊一键收键保存。
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
fun EditorImeFormatToolbar(
    isPlain: Boolean,
    dockHaze: HazeState,
    onRecordVoice: () -> Unit,
    onPickImage: () -> Unit,
    onPasteImage: () -> Unit,
    onMarkdownFormat: (MarkdownFormatAction) -> Unit,
    onPlainInline: (InlineFormat) -> Unit,
    onPlainBlockKind: (TextBlockKind) -> Unit,
    onPlainInsertLink: () -> Unit,
    onPlainInsertDivider: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    if (!imeVisible) return

    val colors = LocalSujiColors.current
    val barBg = if (colors.isDark) colors.paperWarm.copy(alpha = 0.86f) else colors.cloud.copy(alpha = 0.88f)
    val hazeStyle = remember(colors.paper, barBg) {
        HazeStyle(
            backgroundColor = colors.paper,
            tint = HazeTint(barBg),
            blurRadius = 18.dp,
            noiseFactor = 0f
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.ime)
            .hazeEffect(state = dockHaze) {
                style = hazeStyle
                inputScale = HazeInputScale.Fixed(0.45f)
            }
    ) {
        HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.45f), thickness = 0.6.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (!isPlain) {
                    ImeTodoHighlightChip { onMarkdownFormat(MarkdownFormatAction.TODO) }
                }
                ImeIconKey(Icons.Rounded.Mic, "录音", tinted = true, onClick = onRecordVoice)
                ImeIconKey(Icons.Rounded.Image, "插入图片", onClick = onPickImage)

                if (isPlain) {
                    ImeTextKey("B", bold = true) { onPlainInline(InlineFormat.BOLD) }
                    ImeTextKey("I", italic = true) { onPlainInline(InlineFormat.ITALIC) }
                    ImeTextKey("U", underline = true) { onPlainInline(InlineFormat.UNDERLINE) }
                    ImeTextKey("S", strike = true) { onPlainInline(InlineFormat.STRIKE) }
                    ImeTextKey("<>") { onPlainInline(InlineFormat.CODE) }
                    ImeIconKey(Icons.Rounded.Link, "插入超链接", onClick = onPlainInsertLink)
                    ImeTextKey("H1", bold = true) { onPlainBlockKind(TextBlockKind.H1) }
                    ImeTextKey("H2", bold = true) { onPlainBlockKind(TextBlockKind.H2) }
                    ImeTextKey("P") { onPlainBlockKind(TextBlockKind.PARAGRAPH) }
                    ImeTextKey("❝") { onPlainBlockKind(TextBlockKind.QUOTE) }
                    ImeTextKey("•") { onPlainBlockKind(TextBlockKind.BULLET) }
                    ImeTextKey("1.") { onPlainBlockKind(TextBlockKind.ORDERED) }
                    ImeTextKey("—") { onPlainInsertDivider() }
                } else {
                    ImeTextKey("B", bold = true) { onMarkdownFormat(MarkdownFormatAction.BOLD) }
                    ImeTextKey("I", italic = true) { onMarkdownFormat(MarkdownFormatAction.ITALIC) }
                    ImeTextKey("H", bold = true) { onMarkdownFormat(MarkdownFormatAction.HEADING) }
                    ImeTextKey("—") { onMarkdownFormat(MarkdownFormatAction.HR) }
                    ImeTextKey("•") { onMarkdownFormat(MarkdownFormatAction.UL) }
                    ImeTextKey("1.") { onMarkdownFormat(MarkdownFormatAction.OL) }
                    ImeTextKey("<>") { onMarkdownFormat(MarkdownFormatAction.CODE) }
                    ImeTextKey("❝") { onMarkdownFormat(MarkdownFormatAction.QUOTE) }
                    ImeTextKey("$") { onMarkdownFormat(MarkdownFormatAction.INLINE_MATH) }
                    ImeTextKey("$$") { onMarkdownFormat(MarkdownFormatAction.BLOCK_MATH) }
                }
                ImeIconKey(Icons.Rounded.ContentPaste, "粘贴剪贴板图片", onClick = onPasteImage)
            }

            SujiPill(text = "完成", height = 30.dp, filled = true, onClick = onDone)
        }
    }
}

@Composable
private fun ImeTodoHighlightChip(onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier
            .height(31.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(colors.accentMist.copy(alpha = 0.85f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(Icons.Rounded.CheckBox, null, tint = colors.accent, modifier = Modifier.size(14.dp))
        Text("待办", style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, colors.accent, FontWeight.Medium))
    }
}

@Composable
private fun ImeIconKey(
    icon: ImageVector,
    desc: String,
    tinted: Boolean = false,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    Box(
        modifier = Modifier
            .size(width = 34.dp, height = 31.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (tinted) colors.accentMist.copy(alpha = 0.78f) else colors.paperWarm.copy(alpha = 0.80f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (tinted) colors.accent else colors.inkSoft, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun ImeTextKey(
    label: String,
    bold: Boolean = false,
    italic: Boolean = false,
    underline: Boolean = false,
    strike: Boolean = false,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    val decor = when {
        underline -> TextDecoration.Underline
        strike -> TextDecoration.LineThrough
        else -> TextDecoration.None
    }
    Box(
        modifier = Modifier
            .widthIn(min = 34.dp)
            .height(31.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(colors.paperWarm.copy(alpha = 0.80f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        val fontFamily = LocalSujiFontFamily.current
        Text(
            text = label,
            style = sujiTightTextStyle(
                fontFamily = fontFamily,
                fontSize = 12.5.sp,
                lineHeight = 14.sp,
                color = colors.inkSoft,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium
            ).copy(
                fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                textDecoration = decor
            ),
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * 普通笔记超链接插入弹窗（支持网址安全校验与自定义显示文字）。
 */
@Composable
fun InsertLinkDialog(
    visible: Boolean,
    initialLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (url: String, label: String) -> Unit
) {
    if (!visible) return
    val colors = LocalSujiColors.current
    var url by remember(visible) { mutableStateOf("") }
    var label by remember(visible, initialLabel) { mutableStateOf(initialLabel) }
    val valid = PlainHtmlCodec.normalizeSafeLinkUrl(url) != null

    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(20.dp)
        Column(
            modifier = Modifier
                .widthIn(max = 330.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(colors.paper)
                .border(0.8.dp, colors.paperDeep.copy(alpha = 0.75f), shape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("插入超链接", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                SujiIconSlot(Icons.Rounded.Close, "关闭", onDismiss, slotWidth = 28.dp, slotHeight = 28.dp, iconSize = 16.dp)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.paperWarm)
                    .border(0.7.dp, colors.paperDeep, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                SujiSingleLineInput(
                    value = url,
                    onValueChange = { url = it },
                    placeholder = "https://example.com",
                    fontSize = 12.5.sp,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.paperWarm)
                    .border(0.7.dp, colors.paperDeep, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                SujiSingleLineInput(
                    value = label,
                    onValueChange = { label = it },
                    placeholder = "显示文字（可选）",
                    fontSize = 12.5.sp,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (valid) { onConfirm(url, label); onDismiss() }
                    })
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SujiPill(
                    text = "插入",
                    filled = valid,
                    onClick = { if (valid) { onConfirm(url, label); onDismiss() } }
                )
            }
        }
    }
}
