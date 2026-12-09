package com.suji.notes.ui.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import com.suji.notes.ui.theme.SujiColors

internal const val MARKDOWN_HIGHLIGHT_MAX_CHARS = 12_000

internal enum class MdHighlightKind {
    MARKER,
    HEADING,
    BOLD,
    ITALIC,
    STRIKE,
    INLINE_CODE,
    CODE_BLOCK_TEXT,
    LINK_TEXT,
    TAG,
    QUOTE_TEXT,
    CHECKED_TASK_TEXT
}

internal data class MdHighlightSpan(
    val start: Int,
    val end: Int,
    val kind: MdHighlightKind
)

internal data class MarkdownHighlightPalette(
    val ink: Color,
    val inkFaint: Color,
    val inkGhost: Color,
    val accent: Color,
    val paperWarm: Color
) {
    companion object {
        fun from(colors: SujiColors) = MarkdownHighlightPalette(
            ink = colors.ink,
            inkFaint = colors.inkFaint,
            inkGhost = colors.inkGhost,
            accent = colors.accent,
            paperWarm = colors.paperWarm
        )
    }
}

private val FENCE_RE = Regex("^\\s*(```+|~~~+).*$")
private val HR_RE = Regex("^\\s*([-*_])(?:\\s*\\1){2,}\\s*$")
private val HEADING_RE = Regex("^(\\s{0,3}#{1,6}\\s+)(.*)$")
private val QUOTE_RE = Regex("^(\\s{0,3}(?:>\\s?)+)(.*)$")
private val TASK_RE = Regex("^(\\s*[-*+]\\s+\\[([ xX])\\]\\s+)(.*)$")
private val LIST_RE = Regex("^(\\s*(?:[-*+]|\\d+[.)])\\s+)(.*)$")

private val INLINE_CODE_RE = Regex("`([^`\\n]+)`")
private val LINK_OR_IMAGE_RE = Regex("(!?\\[)([^\\]\\n]*)(\\]\\()([^)\\n]+)(\\))")
private val BOLD_RE = Regex("(\\*\\*)(?=\\S)([^\\*\\n]+?)(?<=\\S)(\\*\\*)")
private val STRIKE_RE = Regex("(~~)(?=\\S)([^~\\n]+?)(?<=\\S)(~~)")
private val ITALIC_RE = Regex("(?<!\\*)\\*(?!\\*)([^\\s*\\n](?:[^*\\n]*[^\\s*\\n])?)\\*(?!\\*)")
private val BARE_URL_RE = Regex("https?://[^\\s)\\]>\"'）】》，。、；！？]+", RegexOption.IGNORE_CASE)
private val INLINE_TAG_RE = Regex("(?:^|(?<=[\\s\\x80-\\uffff,;:!?\"'()\\[\\]{}]))[#＃]([^\\s#＃`*~()（）\\[\\]【】<>\\{\\}\"'.,，。；;：:!?！？]+)")

/**
 * 纯函数扫描 Markdown 源码，生成 1:1 字符索引高亮区间（绝不改写字符数，100% 保护 IME composition）。
 */
internal fun computeMarkdownHighlightSpans(text: String): List<MdHighlightSpan> {
    if (text.isEmpty() || text.length > MARKDOWN_HIGHLIGHT_MAX_CHARS) return emptyList()
    val spans = ArrayList<MdHighlightSpan>(32)
    val len = text.length
    var lineStart = 0
    var activeFenceChar = '\u0000'
    var activeFenceLen = 0

    while (lineStart < len) {
        val nl = text.indexOf('\n', lineStart)
        val lineEnd = if (nl < 0) len else nl
        if (lineEnd > lineStart) {
            val line = text.substring(lineStart, lineEnd)
            val fenceMatch = FENCE_RE.matchEntire(line)
            if (fenceMatch != null) {
                val fenceToken = fenceMatch.groupValues[1]
                val fc = fenceToken[0]
                if (activeFenceChar == '\u0000') {
                    activeFenceChar = fc
                    activeFenceLen = fenceToken.length
                } else if (fc == activeFenceChar && fenceToken.length >= activeFenceLen) {
                    activeFenceChar = '\u0000'
                    activeFenceLen = 0
                }
                spans += MdHighlightSpan(lineStart, lineEnd, MdHighlightKind.MARKER)
            } else if (activeFenceChar != '\u0000') {
                spans += MdHighlightSpan(lineStart, lineEnd, MdHighlightKind.CODE_BLOCK_TEXT)
            } else {
                scanNormalLine(text, line, lineStart, lineEnd, spans)
            }
        }
        lineStart = if (nl < 0) len else nl + 1
    }
    return spans
}

private fun scanNormalLine(
    fullText: String,
    line: String,
    lineStart: Int,
    lineEnd: Int,
    out: MutableList<MdHighlightSpan>
) {
    if (HR_RE.matches(line)) {
        out += MdHighlightSpan(lineStart, lineEnd, MdHighlightKind.MARKER)
        return
    }
    HEADING_RE.matchEntire(line)?.let { m ->
        val prefixLen = m.groupValues[1].length
        val contentStart = lineStart + prefixLen
        out += MdHighlightSpan(lineStart, contentStart, MdHighlightKind.MARKER)
        if (contentStart < lineEnd) {
            out += MdHighlightSpan(contentStart, lineEnd, MdHighlightKind.HEADING)
            scanInlineSpans(fullText, contentStart, lineEnd, out)
        }
        return
    }
    QUOTE_RE.matchEntire(line)?.let { m ->
        val prefixLen = m.groupValues[1].length
        val contentStart = lineStart + prefixLen
        out += MdHighlightSpan(lineStart, contentStart, MdHighlightKind.MARKER)
        if (contentStart < lineEnd) {
            out += MdHighlightSpan(contentStart, lineEnd, MdHighlightKind.QUOTE_TEXT)
            val rest = line.substring(prefixLen)
            scanLineBodyAfterQuote(fullText, rest, contentStart, lineEnd, out)
        }
        return
    }
    scanLineBodyAfterQuote(fullText, line, lineStart, lineEnd, out)
}

private fun scanLineBodyAfterQuote(
    fullText: String,
    segment: String,
    segStart: Int,
    segEnd: Int,
    out: MutableList<MdHighlightSpan>
) {
    TASK_RE.matchEntire(segment)?.let { m ->
        val prefixLen = m.groupValues[1].length
        val checkChar = m.groupValues[2]
        val contentStart = segStart + prefixLen
        out += MdHighlightSpan(segStart, contentStart, MdHighlightKind.MARKER)
        if (contentStart < segEnd) {
            if (checkChar == "x" || checkChar == "X") {
                out += MdHighlightSpan(contentStart, segEnd, MdHighlightKind.CHECKED_TASK_TEXT)
            } else {
                scanInlineSpans(fullText, contentStart, segEnd, out)
            }
        }
        return
    }
    LIST_RE.matchEntire(segment)?.let { m ->
        val prefixLen = m.groupValues[1].length
        val contentStart = segStart + prefixLen
        out += MdHighlightSpan(segStart, contentStart, MdHighlightKind.MARKER)
        if (contentStart < segEnd) {
            scanInlineSpans(fullText, contentStart, segEnd, out)
        }
        return
    }
    scanInlineSpans(fullText, segStart, segEnd, out)
}

private fun scanInlineSpans(
    fullText: String,
    start: Int,
    end: Int,
    out: MutableList<MdHighlightSpan>
) {
    if (end <= start) return
    val slice = fullText.substring(start, end)
    val protectedRanges = ArrayList<IntRange>(4)

    fun overlapsProtected(rStart: Int, rEnd: Int): Boolean =
        protectedRanges.any { rStart <= it.last && rEnd > it.first }

    for (m in INLINE_CODE_RE.findAll(slice)) {
        val g = m.range
        val absStart = start + g.first
        val absEnd = start + g.last + 1
        out += MdHighlightSpan(absStart, absStart + 1, MdHighlightKind.MARKER)
        if (absEnd - 1 > absStart + 1) {
            out += MdHighlightSpan(absStart + 1, absEnd - 1, MdHighlightKind.INLINE_CODE)
        }
        out += MdHighlightSpan(absEnd - 1, absEnd, MdHighlightKind.MARKER)
        protectedRanges += absStart..absEnd
    }

    for (m in LINK_OR_IMAGE_RE.findAll(slice)) {
        val absStart = start + m.range.first
        val absEnd = start + m.range.last + 1
        if (overlapsProtected(absStart, absEnd)) continue
        val openGroup = m.groups[1] ?: continue
        val labelGroup = m.groups[2]
        val midGroup = m.groups[3] ?: continue
        val closeGroup = m.groups[5] ?: continue
        val isImage = openGroup.value.startsWith("!")
        out += MdHighlightSpan(start + openGroup.range.first, start + openGroup.range.last + 1, MdHighlightKind.MARKER)
        if (labelGroup != null && !labelGroup.range.isEmpty()) {
            val lStart = start + labelGroup.range.first
            val lEnd = start + labelGroup.range.last + 1
            out += MdHighlightSpan(lStart, lEnd, if (isImage) MdHighlightKind.MARKER else MdHighlightKind.LINK_TEXT)
        }
        val urlBlockStart = start + midGroup.range.first
        val urlBlockEnd = start + closeGroup.range.last + 1
        out += MdHighlightSpan(urlBlockStart, urlBlockEnd, MdHighlightKind.MARKER)
        protectedRanges += if (isImage) absStart..absEnd else urlBlockStart..urlBlockEnd
    }

    for (m in BOLD_RE.findAll(slice)) {
        val g1 = m.groups[1] ?: continue
        val g2 = m.groups[2] ?: continue
        val g3 = m.groups[3] ?: continue
        val absStart = start + g1.range.first
        val absEnd = start + g3.range.last + 1
        if (overlapsProtected(absStart, absEnd)) continue
        out += MdHighlightSpan(absStart, absStart + 2, MdHighlightKind.MARKER)
        out += MdHighlightSpan(start + g2.range.first, start + g2.range.last + 1, MdHighlightKind.BOLD)
        out += MdHighlightSpan(absEnd - 2, absEnd, MdHighlightKind.MARKER)
    }

    for (m in STRIKE_RE.findAll(slice)) {
        val g1 = m.groups[1] ?: continue
        val g2 = m.groups[2] ?: continue
        val g3 = m.groups[3] ?: continue
        val absStart = start + g1.range.first
        val absEnd = start + g3.range.last + 1
        if (overlapsProtected(absStart, absEnd)) continue
        out += MdHighlightSpan(absStart, absStart + 2, MdHighlightKind.MARKER)
        out += MdHighlightSpan(start + g2.range.first, start + g2.range.last + 1, MdHighlightKind.STRIKE)
        out += MdHighlightSpan(absEnd - 2, absEnd, MdHighlightKind.MARKER)
    }

    for (m in ITALIC_RE.findAll(slice)) {
        val absStart = start + m.range.first
        val absEnd = start + m.range.last + 1
        if (overlapsProtected(absStart, absEnd)) continue
        out += MdHighlightSpan(absStart, absStart + 1, MdHighlightKind.MARKER)
        if (absEnd - 1 > absStart + 1) {
            out += MdHighlightSpan(absStart + 1, absEnd - 1, MdHighlightKind.ITALIC)
        }
        out += MdHighlightSpan(absEnd - 1, absEnd, MdHighlightKind.MARKER)
    }

    for (m in BARE_URL_RE.findAll(slice)) {
        protectedRanges += (start + m.range.first)..(start + m.range.last + 1)
    }

    for (m in INLINE_TAG_RE.findAll(slice)) {
        val body = m.groupValues[1]
        if (body.startsWith('/') || body.endsWith('/') || body.startsWith('／') || body.endsWith('／')) continue
        val absStart = start + m.range.first
        val absEnd = start + m.range.last + 1
        if (overlapsProtected(absStart, absEnd)) continue
        out += MdHighlightSpan(absStart, absEnd, MdHighlightKind.TAG)
    }
}

/**
 * Markdown 源码等长语法弱化变换：
 * 严格使用 `OffsetMapping.Identity` 且不改写任何字号/行高，完整保留中文 IME `composition` 与光标计算。
 */
internal class MarkdownSyntaxVisualTransformation(
    private val palette: MarkdownHighlightPalette
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (text.isEmpty() || text.length > MARKDOWN_HIGHLIGHT_MAX_CHARS) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val spans = computeMarkdownHighlightSpans(text.text)
        if (spans.isEmpty()) return TransformedText(text, OffsetMapping.Identity)

        val markerStyle = SpanStyle(color = palette.inkGhost.copy(alpha = 0.52f))
        val headingStyle = SpanStyle(color = palette.ink, fontWeight = FontWeight.Bold)
        val boldStyle = SpanStyle(color = palette.ink, fontWeight = FontWeight.Bold)
        val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
        val strikeStyle = SpanStyle(color = palette.inkFaint.copy(alpha = 0.72f), textDecoration = TextDecoration.LineThrough)
        val inlineCodeStyle = SpanStyle(color = palette.accent, background = palette.paperWarm)
        val codeBlockStyle = SpanStyle(color = palette.inkFaint)
        val linkTextStyle = SpanStyle(color = palette.accent)
        val tagStyle = SpanStyle(color = palette.accent)
        val quoteStyle = SpanStyle(color = palette.inkFaint)
        val checkedTaskStyle = SpanStyle(color = palette.inkFaint.copy(alpha = 0.65f), textDecoration = TextDecoration.LineThrough)

        val styled = buildAnnotatedString {
            append(text.text)
            for (sp in spans) {
                val s = sp.start.coerceIn(0, text.length)
                val e = sp.end.coerceIn(0, text.length)
                if (e <= s) continue
                val style = when (sp.kind) {
                    MdHighlightKind.MARKER -> markerStyle
                    MdHighlightKind.HEADING -> headingStyle
                    MdHighlightKind.BOLD -> boldStyle
                    MdHighlightKind.ITALIC -> italicStyle
                    MdHighlightKind.STRIKE -> strikeStyle
                    MdHighlightKind.INLINE_CODE -> inlineCodeStyle
                    MdHighlightKind.CODE_BLOCK_TEXT -> codeBlockStyle
                    MdHighlightKind.LINK_TEXT -> linkTextStyle
                    MdHighlightKind.TAG -> tagStyle
                    MdHighlightKind.QUOTE_TEXT -> quoteStyle
                    MdHighlightKind.CHECKED_TASK_TEXT -> checkedTaskStyle
                }
                addStyle(style, s, e)
            }
        }
        return TransformedText(styled, OffsetMapping.Identity)
    }
}

/**
 * 预览态杂志排布节拍（上疏下密亲密性原则）：
 * H1/H2 顶部留白拉开、标题下方收紧、连续列表紧邻、引用/代码/图片留出呼吸缓冲。
 */
internal fun computeMarkdownBlockTopSpacingDp(prev: MdBlock?, curr: MdBlock): Int {
    if (prev == null) return 0
    if (prev is MdBlock.HeadingBlock) {
        return if (curr is MdBlock.HeadingBlock) {
            if (curr.level <= 2) 12 else 8
        } else {
            2
        }
    }
    if (curr is MdBlock.HeadingBlock) {
        return when (curr.level) {
            1 -> 20
            2 -> 16
            else -> 12
        }
    }
    if (prev is MdBlock.ListEntry && curr is MdBlock.ListEntry) return 4
    if (prev is MdBlock.ListEntry || curr is MdBlock.ListEntry) return 12
    val prevBreath = blockBreathGapDp(prev)
    val currBreath = blockBreathGapDp(curr)
    return if (prevBreath > 0 || currBreath > 0) maxOf(prevBreath, currBreath) else 8
}

private fun blockBreathGapDp(block: MdBlock): Int = when (block) {
    is MdBlock.CodeBlock, is MdBlock.ImageBlock, is MdBlock.TableData, is MdBlock.MathBlock -> 12
    is MdBlock.QuoteBlock, is MdBlock.AudioBlock -> 10
    else -> 0
}
