package com.suji.notes.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

/**
 * 普通笔记单个文本块渲染行（保完整 `TextFieldValue.composition` + 行内富文本视觉变换 + 超链接直达条）。
 */
@Composable
internal fun PlainTextBlockRow(
    block: PlainBlock.Text,
    valueState: State<TextFieldValue>,
    fontSizeSp: Int,
    orderedIndex: Int,
    isOnlyEmptyBlock: Boolean,
    isFocused: Boolean,
    focusRequester: FocusRequester,
    onValueChange: (TextFieldValue) -> Unit,
    onFocused: () -> Unit,
    onBackspaceAtStart: () -> Unit,
    onMoveAcrossBlock: (Boolean) -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val density = LocalDensity.current
    val value = valueState.value
    val imeInsets = WindowInsets.ime
    val comfortMarginPx = with(density) { 32.dp.toPx() }
    val bringIntoView = remember { BringIntoViewRequester() }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    // 仅当前获焦块收集单一 snapshotFlow，避免未聚焦块与组合期 120Hz 读取 IME 高度（铁律 #7/#24）
    if (isFocused) {
        LaunchedEffect(imeInsets, density, comfortMarginPx, valueState) {
            snapshotFlow {
                val v = valueState.value
                Triple(imeInsets.getBottom(density), v.selection, textLayout)
            }.collect { (imePx, sel, layout) ->
                if (imePx <= 0) return@collect
                val len = valueState.value.text.length
                val rect = layout?.let { l ->
                    runCatching { l.getCursorRect(sel.end.coerceIn(0, len)) }.getOrNull()
                }
                val padded = rect?.copy(
                    top = (rect.top - comfortMarginPx).coerceAtLeast(0f),
                    bottom = rect.bottom + comfortMarginPx
                )
                runCatching { bringIntoView.bringIntoView(padded) }
            }
        }
    }

    val (textSp, weight, color) = when (block.kind) {
        TextBlockKind.H1 -> Triple((fontSizeSp * 1.45f).sp, FontWeight.Bold, colors.ink)
        TextBlockKind.H2 -> Triple((fontSizeSp * 1.26f).sp, FontWeight.Bold, colors.ink)
        TextBlockKind.H3 -> Triple((fontSizeSp * 1.12f).sp, FontWeight.SemiBold, colors.ink)
        TextBlockKind.QUOTE -> Triple(fontSizeSp.sp, FontWeight.Normal, colors.inkFaint)
        else -> Triple(fontSizeSp.sp, FontWeight.Normal, colors.inkSoft)
    }
    val style = TextStyle(
        fontFamily = fontFamily,
        fontSize = textSp,
        lineHeight = (textSp.value * 1.72f).sp,
        fontWeight = weight,
        color = color
    )
    val visual = remember(block.spans, colors.accent, colors.paperWarm, textSp) {
        PlainSpansVisualTransformation(block.spans, colors.accent, colors.paperWarm, textSp.value)
    }
    val activeLinkUrl = remember(block.spans, value.selection, isFocused) {
        if (!isFocused) null
        else block.spans.firstOrNull {
            it.format == InlineFormat.LINK && !it.linkUrl.isNullOrBlank() && value.selection.start in it.start..it.end
        }?.linkUrl
    }

    val quoteBarMod = if (block.kind == TextBlockKind.QUOTE) {
        val barColor = colors.accent.copy(alpha = 0.58f)
        Modifier
            .drawBehind {
                val barW = 3.dp.toPx()
                val r = 2.dp.toPx()
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset.Zero,
                    size = Size(barW, size.height),
                    cornerRadius = CornerRadius(r, r)
                )
            }
            .padding(start = 13.dp)
    } else Modifier

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = if (block.kind == TextBlockKind.H1 || block.kind == TextBlockKind.H2) 4.dp else 1.5.dp)
                .then(quoteBarMod),
            verticalAlignment = Alignment.Top
        ) {
            PlainBlockLeadingDecoration(kind = block.kind, orderedIndex = orderedIndex, style = style)
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                onTextLayout = { textLayout = it },
                textStyle = style,
                visualTransformation = visual,
                cursorBrush = SolidColor(colors.accent),
                modifier = Modifier
                    .weight(1f)
                    .bringIntoViewRequester(bringIntoView)
                    .focusRequester(focusRequester)
                    .onFocusChanged { if (it.isFocused) onFocused() }
                    .onPreviewKeyEvent { ev ->
                        handlePlainBlockKeyEvent(ev, value, onBackspaceAtStart, onMoveAcrossBlock)
                    },
                decorationBox = { inner ->
                    Box(modifier = Modifier.fillMaxWidth()) {
                        if (value.text.isEmpty() && (isOnlyEmptyBlock || block.kind != TextBlockKind.PARAGRAPH)) {
                            Text(
                                text = plainBlockPlaceholder(block.kind),
                                style = style.copy(color = colors.inkGhost.copy(alpha = 0.50f))
                            )
                        }
                        inner()
                    }
                }
            )
        }
        if (activeLinkUrl != null) {
            ActivePlainLinkChip(url = activeLinkUrl)
        }
    }
}

@Composable
private fun PlainBlockLeadingDecoration(kind: TextBlockKind, orderedIndex: Int, style: TextStyle) {
    val colors = LocalSujiColors.current
    when (kind) {
        TextBlockKind.BULLET -> {
            Text(
                text = "•",
                style = style.copy(color = colors.accent),
                modifier = Modifier.widthIn(min = 16.dp).padding(end = 4.dp)
            )
        }
        TextBlockKind.ORDERED -> {
            Text(
                text = "$orderedIndex.",
                style = style.copy(fontFamily = FontFamily.Monospace, color = colors.accent),
                modifier = Modifier.widthIn(min = 22.dp).padding(end = 4.dp)
            )
        }
        else -> Unit
    }
}

@Composable
private fun ActivePlainLinkChip(url: String) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = Modifier
            .padding(top = 3.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.accentMist.copy(alpha = 0.72f))
            .border(0.6.dp, colors.accent.copy(alpha = 0.25f), RoundedCornerShape(8.dp))
            .clickable { runCatching { uriHandler.openUri(url) } }
            .padding(horizontal = 8.dp, vertical = 3.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = colors.accent, modifier = Modifier.size(12.dp))
        Text(
            text = url,
            style = sujiTightTextStyle(fontFamily, 11.sp, 12.sp, colors.accent),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 220.dp)
        )
    }
}

@Composable
private fun plainBlockPlaceholder(kind: TextBlockKind): String = when (kind) {
    TextBlockKind.H1 -> "一级标题"
    TextBlockKind.H2 -> "小节标题"
    TextBlockKind.H3 -> "三级标题"
    TextBlockKind.QUOTE -> "输入引用内容…"
    TextBlockKind.BULLET, TextBlockKind.ORDERED -> "列表项…"
    TextBlockKind.PARAGRAPH -> "${sujiString(R.string.tr_main_editor_content_placeholder)}（键入 / 可快捷插入）"
}

private fun handlePlainBlockKeyEvent(
    ev: androidx.compose.ui.input.key.KeyEvent,
    value: TextFieldValue,
    onBackspaceAtStart: () -> Unit,
    onMoveAcrossBlock: (Boolean) -> Unit
): Boolean {
    if (ev.type != KeyEventType.KeyDown || value.composition != null) return false
    return when (ev.key) {
        Key.Backspace -> if (value.selection == TextRange.Zero) { onBackspaceAtStart(); true } else false
        Key.DirectionUp -> if (value.selection.collapsed && value.selection.start == 0) { onMoveAcrossBlock(false); true } else false
        Key.DirectionDown -> if (value.selection.collapsed && value.selection.start >= value.text.length) { onMoveAcrossBlock(true); true } else false
        else -> false
    }
}

private class PlainSpansVisualTransformation(
    private val spans: List<InlineSpan>,
    private val accent: Color,
    private val codeBg: Color,
    private val baseFontSp: Float
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (spans.isEmpty() || text.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val styled = buildAnnotatedString {
            append(text.text)
            for (sp in spans) {
                val st = sp.start.coerceIn(0, text.length)
                val en = sp.end.coerceIn(0, text.length)
                if (en <= st) continue
                val spanStyle = when (sp.format) {
                    InlineFormat.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                    InlineFormat.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                    InlineFormat.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
                    InlineFormat.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    InlineFormat.CODE -> SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = (baseFontSp * 0.90f).sp,
                        color = accent,
                        background = codeBg
                    )
                    InlineFormat.LINK -> SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
                }
                addStyle(spanStyle, st, en)
            }
        }
        return TransformedText(styled, OffsetMapping.Identity)
    }
}
