package com.suji.notes.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.ReportProblem
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 将 `List<MdInline>` 渲染为原生 `AnnotatedString` + 行内 JLaTeXMath 公式（零 WebView、原生可点超链接）。
 */
@Composable
fun MarkdownRichInlineText(
    inlines: List<MdInline>,
    fontSize: TextUnit,
    lineHeight: TextUnit = (fontSize.value * 1.72f).sp,
    fontWeight: FontWeight = FontWeight.Normal,
    color: Color = LocalSujiColors.current.inkSoft,
    forceStrike: Boolean = false,
    textAlign: TextAlign = TextAlign.Start,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val density = LocalDensity.current

    val hasInlineMath = remember(inlines) { inlines.any { it is MdInline.InlineMath } }
    val mathTextSizePx = with(density) { fontSize.toPx() * 1.06f }
    val inkArgb = colors.ink.toArgb()
    val cachedInlineMath = remember(inlines, mathTextSizePx, inkArgb, hasInlineMath) {
        if (!hasInlineMath) emptyMap()
        else buildMap<String, ImageBitmap> {
            for (item in inlines) {
                if (item is MdInline.InlineMath && item.latex !in this) {
                    LatexBitmapCache.getCached(item.latex, mathTextSizePx, inkArgb, centered = false)
                        ?.let { put(item.latex, it) }
                }
            }
        }
    }
    val inlineMathBitmaps by produceState(
        initialValue = cachedInlineMath,
        inlines, mathTextSizePx, inkArgb, hasInlineMath, cachedInlineMath
    ) {
        value = cachedInlineMath
        if (!hasInlineMath) return@produceState
        val missing = inlines.asSequence()
            .filterIsInstance<MdInline.InlineMath>()
            .map { it.latex }
            .distinct()
            .filter { it !in cachedInlineMath }
            .toList()
        if (missing.isEmpty()) return@produceState
        val rendered = withContext(Dispatchers.Default) {
            buildMap<String, ImageBitmap> {
                for (tex in missing) {
                    LatexBitmapCache.renderSync(tex, mathTextSizePx, inkArgb, centered = false)
                        ?.let { put(tex, it) }
                }
            }
        }
        if (rendered.isNotEmpty()) value = cachedInlineMath + rendered
    }

    val (annotated, inlineMap) = remember(inlines, colors, fontSize, color, forceStrike, inlineMathBitmaps) {
        val map = LinkedHashMap<String, InlineTextContent>()
        var mathIdx = 0
        val text = buildAnnotatedString {
            for (item in inlines) {
                when (item) {
                    is MdInline.InlineMath -> {
                        val id = "im_${mathIdx++}"
                        val bmp = inlineMathBitmaps[item.latex]
                        val wSp = if (bmp != null) with(density) { (bmp.width.toDp().value + 4f).sp } else (item.latex.length * fontSize.value * 0.65f).sp
                        val hSp = if (bmp != null) with(density) { (bmp.height.toDp().value + 2f).sp } else (fontSize.value * 1.35f).sp
                        map[id] = InlineTextContent(
                            placeholder = Placeholder(
                                width = wSp,
                                height = hSp,
                                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                            )
                        ) {
                            LatexFormulaView(
                                latex = item.latex,
                                color = colors.ink,
                                fontSize = fontSize,
                                isDisplayBlock = false,
                                preloadedBitmap = bmp
                            )
                        }
                        appendInlineContent(id, "$${item.latex}$")
                    }
                    is MdInline.TextRun -> {
                        val struck = forceStrike || item.strike
                        val underlined = item.underline || item.linkUrl != null
                        val decor = when {
                            struck && underlined ->
                                TextDecoration.combine(listOf(TextDecoration.LineThrough, TextDecoration.Underline))
                            struck -> TextDecoration.LineThrough
                            underlined -> TextDecoration.Underline
                            else -> TextDecoration.None
                        }
                        val style = SpanStyle(
                            color = when {
                                forceStrike -> color
                                item.linkUrl != null -> colors.accent
                                item.code -> colors.accent
                                else -> color
                            },
                            fontWeight = if (item.bold) FontWeight.Bold else null,
                            fontStyle = if (item.italic) FontStyle.Italic else null,
                            textDecoration = decor,
                            fontFamily = if (item.code) FontFamily.Monospace else null,
                            fontSize = if (item.code) (fontSize.value * 0.90f).sp else TextUnit.Unspecified,
                            background = when {
                                item.highlight -> colors.accent.copy(alpha = if (colors.isDark) 0.28f else 0.18f)
                                item.code -> colors.paperWarm
                                else -> Color.Unspecified
                            }
                        )
                        if (!item.linkUrl.isNullOrBlank()) {
                            withLink(LinkAnnotation.Url(item.linkUrl, TextLinkStyles(style = style))) {
                                append(item.text)
                            }
                        } else {
                            withStyle(style) { append(item.text) }
                        }
                    }
                }
            }
        }
        text to map
    }

    Text(
        text = annotated,
        inlineContent = inlineMap,
        style = TextStyle(
            fontFamily = fontFamily,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = fontWeight,
            color = color,
            textAlign = textAlign,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
        ),
        modifier = modifier
    )
}

/**
 * 引用块与 GitHub Callout 提示卡（`[!NOTE]` / `[!TIP]` / `[!IMPORTANT]` / `[!WARNING]` / `[!CAUTION]`）。
 */
@Composable
fun MarkdownQuoteBlockView(
    block: MdBlock.QuoteBlock,
    bodySp: Int,
    renderChildBlock: @Composable (MdBlock) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val alertType = block.alertType?.uppercase()
    if (alertType != null) {
        val (accent, icon, title) = resolveAlertStyle(alertType)
        val shape = RoundedCornerShape(12.dp)
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
                .clip(shape)
                .background(accent.copy(alpha = if (colors.isDark) 0.14f else 0.08f))
                .border(0.75.dp, accent.copy(alpha = 0.28f), shape)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(icon, null, tint = accent, modifier = Modifier.size(14.dp))
                Text(title, style = sujiTightTextStyle(LocalSujiFontFamily.current, 12.sp, 13.sp, accent, FontWeight.SemiBold))
            }
            block.children.forEach { renderChildBlock(it) }
        }
        return
    }

    val barColor = colors.accent.copy(alpha = 0.58f)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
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
            .padding(start = 13.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        block.children.forEach { renderChildBlock(it) }
    }
}

@Composable
private fun resolveAlertStyle(type: String): Triple<Color, ImageVector, String> {
    val colors = LocalSujiColors.current
    return when (type) {
        "TIP" -> Triple(colors.accent, Icons.Rounded.Lightbulb, sujiString(R.string.tr_markdown_alert_tip))
        "IMPORTANT" -> Triple(Color(0xFF7A5AF8), Icons.Rounded.PriorityHigh, sujiString(R.string.tr_markdown_alert_important))
        "WARNING" -> Triple(Color(0xFFD9822B), Icons.Rounded.WarningAmber, sujiString(R.string.tr_markdown_alert_warning))
        "CAUTION" -> Triple(colors.danger, Icons.Rounded.ReportProblem, sujiString(R.string.tr_markdown_alert_caution))
        else -> Triple(Color(0xFF356B9A), Icons.Rounded.Info, sujiString(R.string.tr_markdown_alert_note))
    }
}

/**
 * 富文本 GFM 表格（保留列对齐与单元格行内格式，支持横向平滑滚动）。
 */
@Composable
fun MarkdownTableBlockView(
    table: MdBlock.TableData,
    bodySp: Int,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(10.dp)
    val cellFont = (bodySp - 1).coerceAtLeast(11).sp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(shape)
            .border(0.7.dp, colors.paperDeep.copy(alpha = 0.75f), shape)
            .horizontalScroll(rememberScrollState())
    ) {
        Column {
            if (table.headers.isNotEmpty()) {
                Row(modifier = Modifier.background(colors.paperWarm.copy(alpha = 0.85f))) {
                    table.headers.forEach { cell ->
                        TableCellBox(cell, cellFont, bold = true)
                    }
                }
                HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.7f), thickness = 0.7.dp)
            }
            table.rows.forEachIndexed { rowIdx, row ->
                Row(
                    modifier = Modifier.background(
                        if (rowIdx % 2 == 1) colors.paperWarm.copy(alpha = 0.32f) else Color.Transparent
                    )
                ) {
                    row.forEach { cell ->
                        TableCellBox(cell, cellFont, bold = false)
                    }
                }
                if (rowIdx < table.rows.lastIndex) {
                    HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.5.dp)
                }
            }
        }
    }
}

@Composable
private fun TableCellBox(cell: TableCellData, fontSize: TextUnit, bold: Boolean) {
    val colors = LocalSujiColors.current
    val align = when (cell.alignment) {
        TableAlign.CENTER -> TextAlign.Center
        TableAlign.RIGHT -> TextAlign.End
        TableAlign.LEFT -> TextAlign.Start
    }
    Box(
        modifier = Modifier
            .widthIn(min = 84.dp, max = 220.dp)
            .padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        MarkdownRichInlineText(
            inlines = cell.inlines,
            fontSize = fontSize,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
            color = if (bold) colors.ink else colors.inkSoft,
            textAlign = align
        )
    }
}

/**
 * 递归嵌套列表与可点击待办清单（点击复选框即时写回 Markdown 源码不丢失滚动位置）。
 */
@Composable
fun MarkdownListEntryView(
    entry: MdBlock.ListEntry,
    bodySp: Int,
    onToggleTask: (Int) -> Unit,
    renderChildBlock: @Composable (MdBlock, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val density = LocalDensity.current
    val firstLineHeightDp = with(density) { (bodySp * 1.72f).sp.toDp() }
    val doneTask = entry.isTask && entry.checked

    Column(modifier = modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (entry.isTask) {
                val boxShape = RoundedCornerShape(5.dp)
                val checkedBg = colors.accent.copy(alpha = 0.72f)
                // 按首行真实行高垂直居中，无论字号与字体如何切换，复选框始终与第一行文字中心齐平
                Box(
                    modifier = Modifier.height(firstLineHeightDp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(boxShape)
                            .background(if (doneTask) checkedBg else Color.Transparent)
                            .border(1.3.dp, if (doneTask) checkedBg else colors.inkGhost, boxShape)
                            .clickable { if (entry.taskOrdinal >= 0) onToggleTask(entry.taskOrdinal) },
                        contentAlignment = Alignment.Center
                    ) {
                        if (doneTask) {
                            Icon(Icons.Rounded.Check, null, tint = colors.onAccent, modifier = Modifier.size(11.dp))
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier.height(firstLineHeightDp).widthIn(min = 14.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = if (entry.ordered) "${entry.index}." else "•",
                        style = TextStyle(
                            fontFamily = if (entry.ordered) FontFamily.Monospace else LocalSujiFontFamily.current,
                            fontSize = bodySp.sp,
                            lineHeight = (bodySp * 1.72f).sp,
                            color = colors.accent.copy(alpha = 0.85f),
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)
                        )
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (entry.inlines.isNotEmpty()) {
                    MarkdownRichInlineText(
                        inlines = entry.inlines,
                        fontSize = bodySp.sp,
                        color = if (doneTask) colors.inkFaint.copy(alpha = 0.56f) else colors.inkSoft,
                        forceStrike = doneTask
                    )
                }
                if (entry.mediaBlocks.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        entry.mediaBlocks.forEach { renderChildBlock(it, doneTask) }
                    }
                }
                if (entry.children.isNotEmpty()) {
                    Column(
                        modifier = Modifier.padding(start = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        entry.children.forEach { renderChildBlock(it, doneTask) }
                    }
                }
            }
        }
    }
}
