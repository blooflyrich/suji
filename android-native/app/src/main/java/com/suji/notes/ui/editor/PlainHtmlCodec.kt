package com.suji.notes.ui.editor

import kotlin.math.roundToInt

/**
 * 普通笔记「块级模型 <-> PC 端存储态 HTML」无损双向转换器：
 * - 100% 兼容 Windows 桌面端 `plainNote/html.ts`（相对路径 `images/...` / `audio/...`、width 百分比、
 *   行内样式、`<ul>` 无序列表、`<ol>` 有序列表、`<a href>` 安全链接、段落/标题/引用/分割线）；
 * - 纯 Kotlin 实现，不依赖 Android DOM，可直接跑 JVM 自动化单测锁死跨端兼容契约。
 */
object PlainHtmlCodec {

    private val BLOCKED_PAIRED = listOf(
        "script", "style", "iframe", "object", "embed", "form", "button", "template", "svg", "math", "video"
    )
    private val BLOCKED_TAG_REGEXES: List<Pair<Regex, Regex>> = BLOCKED_PAIRED.map { tag ->
        Regex("<$tag\\b[^>]*>[\\s\\S]*?</$tag\\s*>", RegexOption.IGNORE_CASE) to
            Regex("</?$tag\\b[^>]*>", RegexOption.IGNORE_CASE)
    }
    private val LOOSE_CONTAINER_TAG_RE = Regex(
        "</?(?:ul|ol|tbody|thead|table|tr|td|th)\\b[^>]*>",
        RegexOption.IGNORE_CASE
    )
    private val SOURCE_TAG_RE = Regex("<source\\b([^>]*)>", RegexOption.IGNORE_CASE)
    private val IMG_TAG_RE = Regex("<img\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
    private val AUDIO_TAG_RE = Regex("<audio\\b([^>]*)>(?:[\\s\\S]*?</audio>)?", RegexOption.IGNORE_CASE)
    private val ATTR_RE = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*(?:=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""")
    private val STYLE_WIDTH_RE = Regex("""width\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*%""", RegexOption.IGNORE_CASE)
    private val SAFE_LINK_RE = Regex("""^(?:https?://|mailto:|/attachments/)""", RegexOption.IGNORE_CASE)

    // 先匹配完整 <ol>/<ul > 列表容器以保留有序/无序语义，再匹配常规块与独立媒体标签
    private val BLOCK_SPLIT_RE = Regex(
        """(<ol\b[^>]*>[\s\S]*?</ol>|<ul\b[^>]*>[\s\S]*?</ul>|<(?:h[1-6]|p|div|blockquote|li|audio)\b[^>]*>[\s\S]*?</(?:h[1-6]|p|div|blockquote|li|audio)>|<img\b[^>]*/?>|<hr\b[^>]*/?>)""",
        RegexOption.IGNORE_CASE
    )
    private val LIST_ITEM_RE = Regex("""<li\b[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
    private val MEDIA_RE = Regex("""(<img\b[^>]*/?>|<audio\b[^>]*>(?:[\s\S]*?</audio>)?)""", RegexOption.IGNORE_CASE)
    private val INLINE_TAG_RE = Regex("""<(/?)([a-zA-Z][a-zA-Z0-9]*)\b([^>]*)>""")

    fun normalizeSafeLinkUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (SAFE_LINK_RE.containsMatchIn(trimmed)) return trimmed
        if (trimmed.startsWith("www.", ignoreCase = true)) return "https://$trimmed"
        return null
    }

    fun sanitizeHtml(raw: String): String {
        if (!raw.contains('<')) return raw
        var out = raw
        for ((pairedRe, singleRe) in BLOCKED_TAG_REGEXES) {
            out = out.replace(pairedRe, "").replace(singleRe, "")
        }
        return out
    }

    fun parseHtmlToBlocks(storedHtml: String): List<PlainBlock> {
        val cleaned = sanitizeHtml(storedHtml).trim()
        if (cleaned.isEmpty()) return listOf(PlainBlock.Text())

        val blocks = mutableListOf<PlainBlock>()
        var cursor = 0

        for (match in BLOCK_SPLIT_RE.findAll(cleaned)) {
            if (match.range.first > cursor) {
                appendLooseHtml(cleaned.substring(cursor, match.range.first), blocks)
            }
            val token = match.value
            val lower = token.lowercase()
            when {
                lower.startsWith("<ol") -> parseListBlock(token, TextBlockKind.ORDERED, blocks)
                lower.startsWith("<ul") -> parseListBlock(token, TextBlockKind.BULLET, blocks)
                lower.startsWith("<img") -> parseImageTag(token)?.let { blocks.add(it) }
                lower.startsWith("<audio") -> parseAudioTag(token)?.let { blocks.add(it) }
                lower.startsWith("<hr") -> blocks.add(PlainBlock.Divider())
                else -> parseContainerBlock(token, blocks)
            }
            cursor = match.range.last + 1
        }

        if (cursor < cleaned.length) {
            appendLooseHtml(cleaned.substring(cursor), blocks)
        }
        if (blocks.isEmpty()) {
            blocks.add(PlainBlock.Text())
        }
        return blocks
    }

    private fun parseListBlock(token: String, listKind: TextBlockKind, out: MutableList<PlainBlock>) {
        val openEnd = token.indexOf('>')
        val closeStart = token.lastIndexOf("</")
        if (openEnd < 0 || closeStart <= openEnd) return
        val inner = token.substring(openEnd + 1, closeStart)
        val items = LIST_ITEM_RE.findAll(inner).toList()
        if (items.isEmpty()) {
            appendLooseHtml(inner, out)
            return
        }
        for (item in items) {
            emitInnerWithMedia(item.groupValues[1], listKind, out)
        }
    }

    private fun parseContainerBlock(token: String, out: MutableList<PlainBlock>) {
        val openEnd = token.indexOf('>')
        val closeStart = token.lastIndexOf("</")
        if (openEnd < 0 || closeStart <= openEnd) {
            appendLooseHtml(token, out)
            return
        }
        val tagName = token.substring(1, openEnd).trim().substringBefore(' ').lowercase()
        val inner = token.substring(openEnd + 1, closeStart)
        val kind = when (tagName) {
            "h1" -> TextBlockKind.H1
            "h2" -> TextBlockKind.H2
            "h3", "h4", "h5", "h6" -> TextBlockKind.H3
            "blockquote" -> TextBlockKind.QUOTE
            "li" -> TextBlockKind.BULLET
            else -> TextBlockKind.PARAGRAPH
        }
        emitInnerWithMedia(inner, kind, out)
    }

    private fun emitInnerWithMedia(inner: String, kind: TextBlockKind, out: MutableList<PlainBlock>) {
        val matches = MEDIA_RE.findAll(inner).toList()
        if (matches.isEmpty()) {
            val (text, spans) = parseInlineHtml(inner)
            if (text.isNotEmpty() || kind == TextBlockKind.PARAGRAPH || kind == TextBlockKind.BULLET || kind == TextBlockKind.ORDERED) {
                out.add(PlainBlock.Text(text = text, kind = kind, spans = spans))
            }
            return
        }
        var pos = 0
        for (m in matches) {
            val before = inner.substring(pos, m.range.first)
            val (tBefore, sBefore) = parseInlineHtml(before)
            if (tBefore.isNotBlank()) {
                out.add(PlainBlock.Text(text = tBefore, kind = kind, spans = sBefore))
            }
            val rawMedia = m.value
            if (rawMedia.lowercase().startsWith("<img")) {
                parseImageTag(rawMedia)?.let { out.add(it) }
            } else {
                parseAudioTag(rawMedia)?.let { out.add(it) }
            }
            pos = m.range.last + 1
        }
        if (pos < inner.length) {
            val after = inner.substring(pos)
            val (tAfter, sAfter) = parseInlineHtml(after)
            if (tAfter.isNotBlank()) {
                out.add(PlainBlock.Text(text = tAfter, kind = kind, spans = sAfter))
            }
        }
    }

    private fun appendLooseHtml(fragment: String, out: MutableList<PlainBlock>) {
        val stripped = fragment.replace(LOOSE_CONTAINER_TAG_RE, "").trim()
        if (stripped.isEmpty()) return
        val (text, spans) = parseInlineHtml(stripped)
        if (text.isNotBlank()) {
            out.add(PlainBlock.Text(text = text, kind = TextBlockKind.PARAGRAPH, spans = spans))
        }
    }

    private fun parseImageTag(tag: String): PlainBlock.Image? {
        val m = IMG_TAG_RE.find(tag) ?: return null
        val attrs = parseAttrs(m.groupValues[1])
        val src = (attrs["data-floral-src"] ?: attrs["data-floral-image"] ?: attrs["src"])?.trim().orEmpty()
        if (src.isEmpty()) return null
        val alt = decodeEntities(attrs["alt"].orEmpty())
        val rawWidth = attrs["width"]?.trim()?.removeSuffix("%")?.toDoubleOrNull()
            ?: attrs["style"]?.let { STYLE_WIDTH_RE.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
        val widthPercent = rawWidth?.roundToInt()?.coerceIn(20, 100) ?: 100
        return PlainBlock.Image(src = src, alt = alt, widthPercent = widthPercent)
    }

    private fun parseAudioTag(tag: String): PlainBlock.Audio? {
        val m = AUDIO_TAG_RE.find(tag) ?: return null
        val attrs = parseAttrs(m.groupValues[1])
        var src = (attrs["data-floral-src"] ?: attrs["src"])?.trim().orEmpty()
        if (src.isEmpty()) {
            val sourceMatch = SOURCE_TAG_RE.find(tag)
            if (sourceMatch != null) {
                val sa = parseAttrs(sourceMatch.groupValues[1])
                src = (sa["data-floral-src"] ?: sa["src"])?.trim().orEmpty()
            }
        }
        if (src.isEmpty()) return null
        return PlainBlock.Audio(src = src)
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        for (m in ATTR_RE.findAll(raw)) {
            val k = m.groupValues[1].lowercase()
            val v = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
            map[k] = v
        }
        return map
    }

    private data class OpenTagFrame(
        val format: InlineFormat,
        val start: Int,
        val linkUrl: String? = null
    )

    private fun parseInlineHtml(html: String): Pair<String, List<InlineSpan>> {
        val sb = StringBuilder()
        val spans = mutableListOf<InlineSpan>()
        val openStack = ArrayDeque<OpenTagFrame>()

        var pos = 0
        for (m in INLINE_TAG_RE.findAll(html)) {
            if (m.range.first > pos) {
                sb.append(decodeEntities(html.substring(pos, m.range.first)))
            }
            val isClose = m.groupValues[1] == "/"
            val tag = m.groupValues[2].lowercase()
            val rawAttrs = m.groupValues[3]
            if (tag == "br" && !isClose) {
                sb.append('\n')
            } else if (tag == "a") {
                if (!isClose) {
                    val href = parseAttrs(rawAttrs)["href"]?.let(::decodeEntities)?.let(::normalizeSafeLinkUrl)
                    if (href != null) {
                        openStack.addLast(OpenTagFrame(InlineFormat.LINK, sb.length, href))
                    }
                } else {
                    val idx = openStack.indexOfLast { it.format == InlineFormat.LINK }
                    if (idx >= 0) {
                        val frame = openStack.removeAt(idx)
                        if (sb.length > frame.start) {
                            spans.add(InlineSpan(frame.start, sb.length, InlineFormat.LINK, frame.linkUrl))
                        }
                    }
                }
            } else {
                val fmt = when (tag) {
                    "b", "strong" -> InlineFormat.BOLD
                    "i", "em" -> InlineFormat.ITALIC
                    "u" -> InlineFormat.UNDERLINE
                    "s", "strike", "del" -> InlineFormat.STRIKE
                    "code" -> InlineFormat.CODE
                    else -> null
                }
                if (fmt != null) {
                    if (!isClose) {
                        openStack.addLast(OpenTagFrame(fmt, sb.length))
                    } else {
                        val idx = openStack.indexOfLast { it.format == fmt }
                        if (idx >= 0) {
                            val frame = openStack.removeAt(idx)
                            if (sb.length > frame.start) {
                                spans.add(InlineSpan(frame.start, sb.length, fmt))
                            }
                        }
                    }
                }
            }
            pos = m.range.last + 1
        }
        if (pos < html.length) {
            sb.append(decodeEntities(html.substring(pos)))
        }
        while (openStack.isNotEmpty()) {
            val frame = openStack.removeLast()
            if (sb.length > frame.start) {
                spans.add(InlineSpan(frame.start, sb.length, frame.format, frame.linkUrl))
            }
        }
        return sb.toString() to spans
    }

    /** 块级模型 -> 标准存储态 HTML（与 PC 端双向 100% 兼容，支持 `<ul>` / `<ol>` / `<a href>`）。 */
    fun blocksToStoredHtml(blocks: List<PlainBlock>): String {
        val out = StringBuilder()
        var i = 0
        while (i < blocks.size) {
            when (val b = blocks[i]) {
                is PlainBlock.Text -> {
                    if (b.kind == TextBlockKind.BULLET || b.kind == TextBlockKind.ORDERED) {
                        val listKind = b.kind
                        val listTag = if (listKind == TextBlockKind.ORDERED) "ol" else "ul"
                        out.append("<$listTag>")
                        while (i < blocks.size) {
                            val cur = blocks[i] as? PlainBlock.Text ?: break
                            if (cur.kind != listKind) break
                            val liInner = serializeInline(cur.text, cur.spans)
                            out.append("<li>").append(liInner.ifEmpty { "<br>" }).append("</li>")
                            i++
                        }
                        out.append("</$listTag>")
                        continue
                    } else {
                        val tag = when (b.kind) {
                            TextBlockKind.H1 -> "h1"
                            TextBlockKind.H2 -> "h2"
                            TextBlockKind.H3 -> "h3"
                            TextBlockKind.QUOTE -> "blockquote"
                            TextBlockKind.PARAGRAPH, TextBlockKind.BULLET, TextBlockKind.ORDERED -> "p"
                        }
                        val inner = serializeInline(b.text, b.spans)
                        if (inner.isNotEmpty() || blocks.size > 1) {
                            out.append("<$tag>").append(inner.ifEmpty { "<br>" }).append("</$tag>")
                        }
                    }
                }
                is PlainBlock.Image -> {
                    val wAttr = if (b.widthPercent in 20..99) """ width="${b.widthPercent}%"""" else ""
                    out.append("""<p><img src="${escapeAttr(b.src)}" alt="${escapeAttr(b.alt)}"$wAttr /></p>""")
                }
                is PlainBlock.Audio -> {
                    out.append("""<p><audio src="${escapeAttr(b.src)}" controls></audio></p>""")
                }
                is PlainBlock.Divider -> {
                    out.append("<hr />")
                }
            }
            i++
        }
        return out.toString()
    }

    private fun serializeInline(text: String, spans: List<InlineSpan>): String {
        if (text.isEmpty()) return ""
        val validSpans = spans.mapNotNull { s ->
            val st = s.start.coerceIn(0, text.length)
            val en = s.end.coerceIn(0, text.length)
            if (en > st) {
                if (s.format == InlineFormat.LINK && s.linkUrl.isNullOrBlank()) null
                else s.copy(start = st, end = en)
            } else null
        }
        if (validSpans.isEmpty()) {
            val sb = StringBuilder(text.length)
            PlainHtmlTextUtils.appendEscaped(sb, text, 0, text.length, escapeQuotes = false, breakNewlines = true)
            return sb.toString()
        }

        val cuts = sortedSetOf(0, text.length)
        for (s in validSpans) {
            cuts.add(s.start)
            cuts.add(s.end)
        }
        val pts = cuts.toList()
        val sb = StringBuilder()
        for (idx in 0 until pts.size - 1) {
            val a = pts[idx]
            val b = pts[idx + 1]
            if (b <= a) continue
            val active = validSpans
                .filter { it.start <= a && it.end >= b }
                .distinctBy { it.format }
                .sortedBy { it.format.ordinal }
            for (sp in active) {
                if (sp.format == InlineFormat.LINK && !sp.linkUrl.isNullOrBlank()) {
                    sb.append("""<a href="${escapeAttr(sp.linkUrl)}">""")
                } else {
                    sb.append("<${tagFor(sp.format)}>")
                }
            }
            PlainHtmlTextUtils.appendEscaped(sb, text, a, b, escapeQuotes = false, breakNewlines = true)
            for (sp in active.asReversed()) {
                sb.append("</${tagFor(sp.format)}>")
            }
        }
        return sb.toString()
    }

    private fun tagFor(fmt: InlineFormat): String = when (fmt) {
        InlineFormat.BOLD -> "strong"
        InlineFormat.ITALIC -> "em"
        InlineFormat.UNDERLINE -> "u"
        InlineFormat.STRIKE -> "s"
        InlineFormat.CODE -> "code"
        InlineFormat.LINK -> "a"
    }

    fun escapeHtml(s: String): String = PlainHtmlTextUtils.escapeHtml(s)

    fun escapeAttr(s: String): String = PlainHtmlTextUtils.escapeAttr(s)

    fun decodeEntities(s: String): String = PlainHtmlTextUtils.decodeEntities(s)

    /** 文本编辑后自动维护行内样式区间偏移，防止光标编辑造成样式错位（同步保留 `linkUrl`，无变化返回原列表）。 */
    fun adjustSpansForTextChange(
        oldText: String,
        newText: String,
        spans: List<InlineSpan>
    ): List<InlineSpan> = PlainHtmlTextUtils.adjustSpansForTextChange(oldText, newText, spans)

    fun toggleSpanFormat(
        spans: List<InlineSpan>,
        start: Int,
        end: Int,
        format: InlineFormat
    ): List<InlineSpan> {
        if (end <= start) return spans
        val existing = spans.any { it.format == format && it.start <= start && it.end >= end }
        return if (existing) {
            spans.filterNot { it.format == format && it.start < end && it.end > start }
        } else {
            spans + InlineSpan(start, end, format)
        }
    }
}
