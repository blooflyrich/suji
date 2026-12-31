package com.suji.notes.ui.editor

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import kotlin.math.roundToInt

enum class TableAlign { LEFT, CENTER, RIGHT }

data class TableCellData(
    val inlines: List<MdInline>,
    val alignment: TableAlign = TableAlign.LEFT
)

sealed interface MdInline {
    data class TextRun(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strike: Boolean = false,
        val underline: Boolean = false,
        val highlight: Boolean = false,
        val code: Boolean = false,
        val linkUrl: String? = null
    ) : MdInline

    data class InlineMath(val latex: String) : MdInline
}

sealed interface MdBlock {
    data class HeadingBlock(val level: Int, val inlines: List<MdInline>, val slug: String = "") : MdBlock
    data class ParagraphBlock(val inlines: List<MdInline>) : MdBlock
    data class MathBlock(val latex: String) : MdBlock
    data class CodeBlock(val language: String, val code: String) : MdBlock
    data class QuoteBlock(val alertType: String?, val children: List<MdBlock>) : MdBlock
    data class ListEntry(
        val ordered: Boolean,
        val index: Int,
        val isTask: Boolean,
        val checked: Boolean,
        val taskOrdinal: Int,
        val inlines: List<MdInline>,
        val mediaBlocks: List<MdBlock> = emptyList(),
        val children: List<MdBlock> = emptyList()
    ) : MdBlock

    data class ImageBlock(
        val src: String,
        val alt: String,
        val widthPercent: Int?,
        val occurrenceIndex: Int
    ) : MdBlock

    data class AudioBlock(val src: String) : MdBlock
    data class TableData(
        val headers: List<TableCellData>,
        val rows: List<List<TableCellData>>
    ) : MdBlock

    data object HorizontalRule : MdBlock
}

/**
 * 1:1 复刻 v3.2.2 Markdown + GFM + LaTeX（`$...$` & `$$...$$`）+ 嵌套列表 + 富文本表格 + 安全 HTML 渲染解析器：
 * - 在 CommonMark 之前同时提取块级 `$$...$$` 与行内 `$...$`（跳过代码块与行内代码），彻底避免 `_`/`*`/`\{` 被斜体或转义破坏；
 * - 递归解析嵌套列表与多块列表项（子列表、引用、代码块、表格不再被丢弃）；
 * - 完整支持 `<mark>`、`<u>`、`<audio><source>`、裸 `https://` 自动链接、`style="width: ...%"`、小数百分比与 URL 解码路径匹配。
 */
object SujiMarkdownParser {
    private val parser: Parser = Parser.builder()
        .extensions(
            listOf(
                TablesExtension.create(),
                StrikethroughExtension.create(),
                TaskListItemsExtension.create()
            )
        )
        .build()

    private val HTML_IMG_RE = Regex("<img\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
    private val HTML_AUDIO_RE = Regex("<audio\\b([^>]*)>([\\s\\S]*?)</audio>|<audio\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
    private val HTML_SOURCE_RE = Regex("<source\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
    private val HTML_MEDIA_ANY_RE = Regex(
        "<img\\b([^>]*)/?>|<audio\\b[^>]*>(?:[\\s\\S]*?</audio>)?",
        RegexOption.IGNORE_CASE
    )
    private val STYLE_WIDTH_RE = Regex("""width\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*%""", RegexOption.IGNORE_CASE)
    private val INLINE_MATH_TOKEN_RE = Regex("""SUJIINLINEMATHTOKEN(\d+)END""")
    private val BARE_URL_RE = Regex("""https?://[^\s<>()\[\]"']+""")
    private val ALERT_PREFIX_RE = Regex("""^\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]\s*""", RegexOption.IGNORE_CASE)
    private val HTML_BR_RE = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
    private val HTML_TAG_STRIP_RE = Regex("<[^>]+>")
    private val SLUG_STRIP_RE = Regex("""[^\p{L}\p{N}\s-]""")
    private val SLUG_WS_RE = Regex("""\s+""")
    private val BARE_TASK_TEXT_RE = Regex("""^\[([ xX])\]$""")
    private const val URL_TRAILING_PUNCT = ".,;:!?)]。，；！？"

    fun parse(markdown: String, renderHtml: Boolean = true): List<MdBlock> {
        if (markdown.isBlank()) return emptyList()

        // 1. 先提取块级 $$...$$ 与行内 $...$（避开围栏代码与反引号行内代码），彻底保护 LaTeX 不受 CommonMark 转义/斜体破坏
        val mathBlocks = mutableMapOf<String, String>()
        val inlineMaths = mutableMapOf<Int, String>()
        val afterBlocks = MarkdownMathAndMutations.extractDisplayMathBlocks(markdown, mathBlocks)
        val preprocessed = MarkdownMathAndMutations.extractInlineMathTokens(afterBlocks, inlineMaths)

        val doc = parser.parse(preprocessed)
        val out = mutableListOf<MdBlock>()
        val imgCounts = mutableMapOf<String, Int>()
        var taskCounter = 0

        fun nextImgOcc(src: String): Int {
            val key = MarkdownMathAndMutations.normalizeMediaSrcKey(src)
            val c = imgCounts[key] ?: 0
            imgCounts[key] = c + 1
            return c
        }

        fun emitTextWithMathAndLinks(
            text: String,
            bold: Boolean,
            italic: Boolean,
            strike: Boolean,
            underline: Boolean,
            highlight: Boolean,
            link: String?,
            target: MutableList<MdInline>
        ) {
            if (text.isEmpty()) return
            if (inlineMaths.isEmpty()) {
                emitAutoLinkedText(text, bold, italic, strike, underline, highlight, link, target)
                return
            }
            var cursor = 0
            for (m in INLINE_MATH_TOKEN_RE.findAll(text)) {
                if (m.range.first > cursor) {
                    emitAutoLinkedText(
                        text.substring(cursor, m.range.first),
                        bold, italic, strike, underline, highlight, link, target
                    )
                }
                val id = m.groupValues[1].toIntOrNull()
                val tex = id?.let { inlineMaths[it] }
                if (tex != null) {
                    target.add(MdInline.InlineMath(tex))
                } else {
                    emitAutoLinkedText(m.value, bold, italic, strike, underline, highlight, link, target)
                }
                cursor = m.range.last + 1
            }
            if (cursor < text.length) {
                emitAutoLinkedText(
                    text.substring(cursor),
                    bold, italic, strike, underline, highlight, link, target
                )
            }
        }

        fun collectRichInlines(parent: Node): List<MdInline> {
            val res = mutableListOf<MdInline>()
            var htmlUnderline = false
            var htmlHighlight = false
            var htmlBold = false
            var htmlItalic = false
            var htmlStrike = false

            fun walk(n: Node, bold: Boolean, italic: Boolean, strike: Boolean, link: String?) {
                var c = n.firstChild
                while (c != null) {
                    when (c) {
                        is TaskListItemMarker -> Unit
                        is HtmlInline -> {
                            val lit = c.literal.trim()
                            if (lit.equals("<br>", true) || lit.equals("<br/>", true) || lit.equals("<br />", true)) {
                                res.add(MdInline.TextRun("\n", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                            } else if (renderHtml) {
                                when (lit.lowercase()) {
                                    "<u>" -> htmlUnderline = true
                                    "</u>" -> htmlUnderline = false
                                    "<mark>" -> htmlHighlight = true
                                    "</mark>" -> htmlHighlight = false
                                    "<b>", "<strong>" -> htmlBold = true
                                    "</b>", "</strong>" -> htmlBold = false
                                    "<i>", "<em>" -> htmlItalic = true
                                    "</i>", "</em>" -> htmlItalic = false
                                    "<s>", "<del>" -> htmlStrike = true
                                    "</s>", "</del>" -> htmlStrike = false
                                }
                            }
                        }
                        is Text -> emitTextWithMathAndLinks(
                            c.literal,
                            bold || htmlBold,
                            italic || htmlItalic,
                            strike || htmlStrike,
                            htmlUnderline,
                            htmlHighlight,
                            link,
                            res
                        )
                        is Code -> res.add(
                            MdInline.TextRun(
                                c.literal,
                                bold = bold || htmlBold,
                                italic = italic || htmlItalic,
                                strike = strike || htmlStrike,
                                underline = htmlUnderline,
                                highlight = htmlHighlight,
                                code = true,
                                linkUrl = link
                            )
                        )
                        is StrongEmphasis -> walk(c, true, italic, strike, link)
                        is Emphasis -> walk(c, bold, true, strike, link)
                        is Strikethrough -> walk(c, bold, italic, true, link)
                        is Link -> walk(c, bold, italic, strike, c.destination)
                        is SoftLineBreak -> res.add(MdInline.TextRun(" ", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                        is HardLineBreak -> res.add(MdInline.TextRun("\n", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                        else -> walk(c, bold, italic, strike, link)
                    }
                    c = c.next
                }
            }
            walk(parent, bold = false, italic = false, strike = false, link = null)
            return res
        }

        fun emitParagraphWithMedia(para: Paragraph, target: MutableList<MdBlock>) {
            val raw = extractPlainRaw(para).trim()
            if (mathBlocks.containsKey(raw)) {
                target.add(MdBlock.MathBlock(mathBlocks[raw]!!))
                return
            }

            val pendingInlines = mutableListOf<MdInline>()
            var htmlUnderline = false
            var htmlHighlight = false
            var htmlBold = false
            var htmlItalic = false
            var htmlStrike = false
            var insideHtmlAudio = false
            var audioEmittedInTag = false
            var afterMedia = false

            fun flushInlines(beforeMedia: Boolean) {
                if (afterMedia) trimLeadingBoundaryBreak(pendingInlines)
                if (beforeMedia) trimTrailingBoundaryBreak(pendingInlines)
                val hasContent = pendingInlines.any { item ->
                    when (item) {
                        is MdInline.InlineMath -> true
                        is MdInline.TextRun -> item.text.isNotBlank()
                    }
                }
                if (hasContent) {
                    target.add(MdBlock.ParagraphBlock(pendingInlines.toList()))
                }
                pendingInlines.clear()
                afterMedia = beforeMedia
            }

            fun walkPara(n: Node, bold: Boolean, italic: Boolean, strike: Boolean, link: String?) {
                var c = n.firstChild
                while (c != null) {
                    when (c) {
                        is TaskListItemMarker -> Unit
                        is Image -> {
                            val src = c.destination?.trim().orEmpty()
                            if (src.isNotBlank()) {
                                flushInlines(beforeMedia = true)
                                target.add(MdBlock.ImageBlock(src, extractPlainRaw(c), null, nextImgOcc(src)))
                            }
                        }
                        is HtmlInline -> {
                            val lit = c.literal.trim()
                            val extracted = mutableListOf<MdBlock>()
                            extractHtmlMedia(lit, ::nextImgOcc, extracted)
                            if (extracted.isNotEmpty()) {
                                flushInlines(beforeMedia = true)
                                target.addAll(extracted)
                                if (lit.startsWith("<audio", ignoreCase = true) && !lit.contains("</audio>", ignoreCase = true)) {
                                    insideHtmlAudio = true
                                    audioEmittedInTag = true
                                }
                            } else if (lit.startsWith("<audio", ignoreCase = true)) {
                                insideHtmlAudio = true
                                audioEmittedInTag = false
                            } else if (lit.equals("</audio>", ignoreCase = true)) {
                                insideHtmlAudio = false
                                audioEmittedInTag = false
                            } else if (insideHtmlAudio && !audioEmittedInTag && lit.startsWith("<source", ignoreCase = true)) {
                                val sm = HTML_SOURCE_RE.find(lit)
                                if (sm != null) {
                                    val sAttrs = parseAttrs(sm.groupValues[1])
                                    val src = (sAttrs["data-floral-src"] ?: sAttrs["src"])?.trim().orEmpty()
                                    if (src.isNotBlank()) {
                                        flushInlines(beforeMedia = true)
                                        target.add(MdBlock.AudioBlock(src))
                                        audioEmittedInTag = true
                                    }
                                }
                            } else if (lit.equals("<br>", true) || lit.equals("<br/>", true) || lit.equals("<br />", true)) {
                                pendingInlines.add(MdInline.TextRun("\n", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                            } else if (renderHtml) {
                                when (lit.lowercase()) {
                                    "<u>" -> htmlUnderline = true
                                    "</u>" -> htmlUnderline = false
                                    "<mark>" -> htmlHighlight = true
                                    "</mark>" -> htmlHighlight = false
                                    "<b>", "<strong>" -> htmlBold = true
                                    "</b>", "</strong>" -> htmlBold = false
                                    "<i>", "<em>" -> htmlItalic = true
                                    "</i>", "</em>" -> htmlItalic = false
                                    "<s>", "<del>" -> htmlStrike = true
                                    "</s>", "</del>" -> htmlStrike = false
                                }
                            }
                        }
                        is Text -> emitTextWithMathAndLinks(
                            c.literal,
                            bold || htmlBold,
                            italic || htmlItalic,
                            strike || htmlStrike,
                            htmlUnderline,
                            htmlHighlight,
                            link,
                            pendingInlines
                        )
                        is Code -> pendingInlines.add(
                            MdInline.TextRun(
                                c.literal,
                                bold = bold || htmlBold,
                                italic = italic || htmlItalic,
                                strike = strike || htmlStrike,
                                underline = htmlUnderline,
                                highlight = htmlHighlight,
                                code = true,
                                linkUrl = link
                            )
                        )
                        is StrongEmphasis -> walkPara(c, true, italic, strike, link)
                        is Emphasis -> walkPara(c, bold, true, strike, link)
                        is Strikethrough -> walkPara(c, bold, italic, true, link)
                        is Link -> walkPara(c, bold, italic, strike, c.destination)
                        is SoftLineBreak -> if (!insideHtmlAudio) pendingInlines.add(MdInline.TextRun("\n", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                        is HardLineBreak -> if (!insideHtmlAudio) pendingInlines.add(MdInline.TextRun("\n", bold || htmlBold, italic || htmlItalic, strike || htmlStrike, htmlUnderline, htmlHighlight, false, link))
                        else -> walkPara(c, bold, italic, strike, link)
                    }
                    c = c.next
                }
            }

            walkPara(para, bold = false, italic = false, strike = false, link = null)
            flushInlines(beforeMedia = false)
        }

        fun extractTable(table: TableBlock): MdBlock.TableData {
            val headers = mutableListOf<TableCellData>()
            val rows = mutableListOf<List<TableCellData>>()
            var section = table.firstChild
            while (section != null) {
                var row = section.firstChild
                while (row != null) {
                    if (row is TableRow) {
                        val cells = mutableListOf<TableCellData>()
                        var cell = row.firstChild
                        while (cell != null) {
                            if (cell is TableCell) {
                                val align = when (cell.alignment) {
                                    TableCell.Alignment.CENTER -> TableAlign.CENTER
                                    TableCell.Alignment.RIGHT -> TableAlign.RIGHT
                                    else -> TableAlign.LEFT
                                }
                                cells.add(TableCellData(collectRichInlines(cell), align))
                            }
                            cell = cell.next
                        }
                        if (section is TableHead && headers.isEmpty()) {
                            headers.addAll(cells)
                        } else if (section is TableBody) {
                            rows.add(cells)
                        }
                    }
                    row = row.next
                }
                section = section.next
            }
            return MdBlock.TableData(headers, rows)
        }

        lateinit var visitBlock: (Node, MutableList<MdBlock>) -> Unit

        fun collectListItemAll(item: ListItem): Triple<List<MdInline>, List<MdBlock>, List<MdBlock>> {
            val inlines = mutableListOf<MdInline>()
            val media = mutableListOf<MdBlock>()
            val childBlocks = mutableListOf<MdBlock>()
            var firstParaSeen = false

            var c = item.firstChild
            while (c != null) {
                when (c) {
                    is Paragraph -> {
                        val tempBlocks = mutableListOf<MdBlock>()
                        emitParagraphWithMedia(c, tempBlocks)
                        for (b in tempBlocks) {
                            when {
                                !firstParaSeen && b is MdBlock.ParagraphBlock -> {
                                    inlines.addAll(b.inlines)
                                    firstParaSeen = true
                                }
                                b is MdBlock.ImageBlock || b is MdBlock.AudioBlock -> media.add(b)
                                else -> childBlocks.add(b)
                            }
                        }
                    }
                    is HtmlBlock -> {
                        val extracted = mutableListOf<MdBlock>()
                        emitHtmlBlockWithMediaAndText(c.literal.trim(), ::nextImgOcc, extracted)
                        extracted.forEach { b ->
                            if (b is MdBlock.ImageBlock || b is MdBlock.AudioBlock) media.add(b)
                            else childBlocks.add(b)
                        }
                    }
                    else -> {
                        // 递归解析嵌套列表、代码块、引用块、表格、分割线！
                        visitBlock(c, childBlocks)
                    }
                }
                c = c.next
            }
            return Triple(inlines, media, childBlocks)
        }

        visitBlock = { node, target ->
            when (node) {
                is Heading -> {
                    val inlines = collectRichInlines(node)
                    val slug = slugifyHeading(extractPlainRaw(node))
                    target.add(MdBlock.HeadingBlock(node.level.coerceIn(1, 6), inlines, slug))
                }
                is Paragraph -> {
                    emitParagraphWithMedia(node, target)
                }
                is FencedCodeBlock -> {
                    val lang = node.info?.trim().orEmpty()
                    if (lang.equals("math", true) || lang.equals("latex", true) || lang.equals("katex", true)) {
                        target.add(MdBlock.MathBlock(node.literal.trim()))
                    } else {
                        target.add(MdBlock.CodeBlock(lang, node.literal.trimEnd('\n')))
                    }
                }
                is IndentedCodeBlock -> {
                    target.add(MdBlock.CodeBlock("", node.literal.trimEnd('\n')))
                }
                is BlockQuote -> {
                    val children = mutableListOf<MdBlock>()
                    var child = node.firstChild
                    while (child != null) {
                        visitBlock(child, children)
                        child = child.next
                    }
                    var alertType: String? = null
                    val firstPara = children.firstOrNull() as? MdBlock.ParagraphBlock
                    val firstRun = firstPara?.inlines?.firstOrNull() as? MdInline.TextRun
                    if (firstRun != null) {
                        val m = ALERT_PREFIX_RE.find(firstRun.text)
                        if (m != null) {
                            alertType = m.groupValues[1].uppercase()
                            val stripped = firstRun.text.removeRange(m.range).trimStart()
                            val updatedInlines = firstPara.inlines.toMutableList()
                            if (stripped.isEmpty()) {
                                updatedInlines.removeAt(0)
                                // 同步剥离 `[!TYPE]` 后的首行软换行，彻底消除 Callout 顶部多余空行
                                while (updatedInlines.isNotEmpty()) {
                                    val head = updatedInlines.first() as? MdInline.TextRun ?: break
                                    if (head.text.isBlank()) {
                                        updatedInlines.removeAt(0)
                                    } else {
                                        val cleaned = head.text.trimStart('\n', '\r')
                                        if (cleaned != head.text) updatedInlines[0] = head.copy(text = cleaned)
                                        break
                                    }
                                }
                            } else {
                                updatedInlines[0] = firstRun.copy(text = stripped)
                            }
                            if (updatedInlines.isEmpty()) children.removeAt(0)
                            else children[0] = MdBlock.ParagraphBlock(updatedInlines)
                        }
                    }
                    target.add(MdBlock.QuoteBlock(alertType, children))
                }
                is BulletList -> {
                    var item = node.firstChild
                    while (item != null) {
                        if (item is ListItem) {
                            val taskChecked = resolveTaskItemChecked(item)
                            val ordinal = if (taskChecked != null) taskCounter++ else -1
                            val (inlines, media, children) = collectListItemAll(item)
                            target.add(
                                MdBlock.ListEntry(
                                    ordered = false,
                                    index = 0,
                                    isTask = taskChecked != null,
                                    checked = taskChecked == true,
                                    taskOrdinal = ordinal,
                                    inlines = inlines,
                                    mediaBlocks = media,
                                    children = children
                                )
                            )
                        }
                        item = item.next
                    }
                }
                is OrderedList -> {
                    var idx = node.markerStartNumber ?: 1
                    var item = node.firstChild
                    while (item != null) {
                        if (item is ListItem) {
                            val taskChecked = resolveTaskItemChecked(item)
                            val ordinal = if (taskChecked != null) taskCounter++ else -1
                            val (inlines, media, children) = collectListItemAll(item)
                            target.add(
                                MdBlock.ListEntry(
                                    ordered = true,
                                    index = idx++,
                                    isTask = taskChecked != null,
                                    checked = taskChecked == true,
                                    taskOrdinal = ordinal,
                                    inlines = inlines,
                                    mediaBlocks = media,
                                    children = children
                                )
                            )
                        }
                        item = item.next
                    }
                }
                is TableBlock -> {
                    target.add(extractTable(node))
                }
                is ThematicBreak -> {
                    target.add(MdBlock.HorizontalRule)
                }
                is HtmlBlock -> {
                    val lit = node.literal.trim()
                    if (mathBlocks.containsKey(lit)) {
                        target.add(MdBlock.MathBlock(mathBlocks[lit]!!))
                    } else {
                        emitHtmlBlockWithMediaAndText(lit, ::nextImgOcc, target)
                    }
                }
            }
        }

        var child = doc.firstChild
        while (child != null) {
            visitBlock(child, out)
            child = child.next
        }
        return out
    }

    private fun emitAutoLinkedText(
        text: String,
        bold: Boolean,
        italic: Boolean,
        strike: Boolean,
        underline: Boolean,
        highlight: Boolean,
        existingLink: String?,
        target: MutableList<MdInline>
    ) {
        if (text.isEmpty()) return
        if (existingLink != null || !text.contains("http")) {
            target.add(MdInline.TextRun(text, bold, italic, strike, underline, highlight, false, existingLink))
            return
        }
        var cursor = 0
        for (m in BARE_URL_RE.findAll(text)) {
            if (m.range.first > cursor) {
                target.add(MdInline.TextRun(text.substring(cursor, m.range.first), bold, italic, strike, underline, highlight, false, null))
            }
            var url = m.value
            val trimmedSuffix = StringBuilder()
            while (url.isNotEmpty() && URL_TRAILING_PUNCT.indexOf(url.last()) >= 0) {
                trimmedSuffix.insert(0, url.last())
                url = url.dropLast(1)
            }
            if (url.isNotEmpty()) {
                target.add(MdInline.TextRun(url, bold, italic, strike, underline, highlight, false, url))
            }
            if (trimmedSuffix.isNotEmpty()) {
                target.add(MdInline.TextRun(trimmedSuffix.toString(), bold, italic, strike, underline, highlight, false, null))
            }
            cursor = m.range.last + 1
        }
        if (cursor < text.length) {
            target.add(MdInline.TextRun(text.substring(cursor), bold, italic, strike, underline, highlight, false, null))
        }
    }

    private fun emitHtmlBlockWithMediaAndText(
        html: String,
        nextImgOcc: (String) -> Int,
        target: MutableList<MdBlock>
    ) {
        var cursor = 0
        var matchedAny = false
        for (m in HTML_MEDIA_ANY_RE.findAll(html)) {
            matchedAny = true
            if (m.range.first > cursor) {
                val before = stripHtmlTags(html.substring(cursor, m.range.first))
                if (before.isNotBlank()) {
                    target.add(MdBlock.ParagraphBlock(listOf(MdInline.TextRun(before))))
                }
            }
            extractHtmlMedia(m.value, nextImgOcc, target)
            cursor = m.range.last + 1
        }
        if (cursor < html.length) {
            val tail = stripHtmlTags(html.substring(cursor))
            if (tail.isNotBlank()) {
                target.add(MdBlock.ParagraphBlock(listOf(MdInline.TextRun(tail))))
            }
        } else if (!matchedAny) {
            val plain = stripHtmlTags(html)
            if (plain.isNotBlank()) {
                target.add(MdBlock.ParagraphBlock(listOf(MdInline.TextRun(plain))))
            }
        }
    }

    private fun stripHtmlTags(raw: String): String =
        raw.replace(HTML_BR_RE, "\n")
            .replace(HTML_TAG_STRIP_RE, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()

    private fun extractPlainRaw(node: Node): String {
        val sb = StringBuilder()
        var c = node.firstChild
        while (c != null) {
            when (c) {
                is Text -> sb.append(c.literal)
                is Code -> sb.append(c.literal)
                is SoftLineBreak, is HardLineBreak -> sb.append('\n')
                else -> sb.append(extractPlainRaw(c))
            }
            c = c.next
        }
        return sb.toString()
    }

    private fun extractHtmlMedia(html: String, nextImgOcc: (String) -> Int, target: MutableList<MdBlock>) {
        for (m in HTML_IMG_RE.findAll(html)) {
            val attrs = parseAttrs(m.groupValues[1])
            val src = (attrs["data-floral-image"] ?: attrs["data-floral-src"] ?: attrs["src"])?.trim().orEmpty()
            if (src.isNotBlank()) {
                val alt = attrs["alt"].orEmpty()
                val rawWidth = attrs["width"]?.trim()?.removeSuffix("%")?.toDoubleOrNull()
                    ?: attrs["style"]?.let { st -> STYLE_WIDTH_RE.find(st)?.groupValues?.get(1)?.toDoubleOrNull() }
                val w = rawWidth?.roundToInt()?.coerceIn(20, 100)
                target.add(MdBlock.ImageBlock(src, alt, w, nextImgOcc(src)))
            }
        }
        for (m in HTML_AUDIO_RE.findAll(html)) {
            val attrStr = m.groupValues[1].ifBlank { m.groupValues[3] }
            val innerHtml = m.groupValues[2]
            val attrs = parseAttrs(attrStr)
            var src = (attrs["data-floral-src"] ?: attrs["src"])?.trim().orEmpty()
            if (src.isBlank() && innerHtml.isNotBlank()) {
                val sm = HTML_SOURCE_RE.find(innerHtml)
                if (sm != null) {
                    val sAttrs = parseAttrs(sm.groupValues[1])
                    src = (sAttrs["data-floral-src"] ?: sAttrs["src"])?.trim().orEmpty()
                }
            }
            if (src.isNotBlank()) {
                target.add(MdBlock.AudioBlock(src))
            }
        }
    }

    private val LEADING_BOUNDARY_BREAK_RE = Regex("""^[ \t]*(?:\r\n|\r|\n)""")
    private val TRAILING_BOUNDARY_BREAK_RE = Regex("""(?:\r\n|\r|\n)[ \t]*$""")

    private fun isHorizontalWhitespaceOnly(text: String): Boolean =
        text.all { it == ' ' || it == '\t' }

    private fun trimLeadingBoundaryBreak(inlines: MutableList<MdInline>) {
        var idx = 0
        while (idx < inlines.size) {
            val run = inlines[idx] as? MdInline.TextRun ?: return
            if (isHorizontalWhitespaceOnly(run.text)) {
                idx++
                continue
            }
            val match = LEADING_BOUNDARY_BREAK_RE.find(run.text) ?: return
            val remaining = run.text.removeRange(match.range)
            repeat(idx) { inlines.removeAt(0) }
            if (remaining.isEmpty()) inlines.removeAt(0)
            else inlines[0] = run.copy(text = remaining)
            return
        }
    }

    private fun trimTrailingBoundaryBreak(inlines: MutableList<MdInline>) {
        var idx = inlines.lastIndex
        while (idx >= 0) {
            val run = inlines[idx] as? MdInline.TextRun ?: return
            if (isHorizontalWhitespaceOnly(run.text)) {
                idx--
                continue
            }
            val match = TRAILING_BOUNDARY_BREAK_RE.find(run.text) ?: return
            val remaining = run.text.removeRange(match.range)
            while (inlines.lastIndex > idx) inlines.removeAt(inlines.lastIndex)
            if (remaining.isEmpty()) inlines.removeAt(idx)
            else inlines[idx] = run.copy(text = remaining)
            return
        }
    }

    private fun parseAttrs(raw: String): Map<String, String> = MarkdownMathAndMutations.parseAttrs(raw)

    private fun resolveTaskItemChecked(item: ListItem): Boolean? {
        findTaskMarker(item)?.let { return it.isChecked }
        val para = item.firstChild as? Paragraph ?: return null
        val first = para.firstChild as? Text ?: return null
        val m = BARE_TASK_TEXT_RE.matchEntire(first.literal) ?: return null
        val next = first.next
        val validFollowing = next == null ||
            next is SoftLineBreak ||
            next is HardLineBreak ||
            next is Image ||
            next is HtmlInline
        if (!validFollowing) return null
        first.unlink()
        if (next is SoftLineBreak || next is HardLineBreak) {
            next.unlink()
        }
        return m.groupValues[1].equals("x", ignoreCase = true)
    }

    private fun findTaskMarker(item: ListItem): TaskListItemMarker? {
        var c = item.firstChild
        while (c != null) {
            if (c is TaskListItemMarker) return c
            if (c is Paragraph && c.firstChild is TaskListItemMarker) {
                return c.firstChild as TaskListItemMarker
            }
            c = c.next
        }
        return null
    }

    private fun slugifyHeading(raw: String): String =
        raw.trim().lowercase()
            .replace(SLUG_STRIP_RE, "")
            .replace(SLUG_WS_RE, "-")

    /** 1:1 复刻任务勾选切换：同时覆盖引用块 `> - [ ]` 与 `1) [ ]` 列表，消除序数错位。 */
    fun toggleTaskCheckbox(markdown: String, taskOrdinal: Int): String =
        MarkdownMathAndMutations.toggleTaskCheckbox(markdown, taskOrdinal)

    /** 1:1 复刻 `imageResize.ts`：区分显式 `width="100%"` 与自适应 `null`（`![alt](src)`），并支持 URL 解码匹配。 */
    fun updateImageWidth(markdown: String, targetSrc: String, occurrence: Int, widthPercent: Int?): String =
        MarkdownMathAndMutations.updateImageWidth(markdown, targetSrc, occurrence, widthPercent)
}
