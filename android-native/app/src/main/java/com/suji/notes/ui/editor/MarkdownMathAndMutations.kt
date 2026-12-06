package com.suji.notes.ui.editor

import java.net.URLDecoder

/**
 * Markdown 数学公式预处理（块级 `$$...$$` / 行内 `$...$`）与源码原地变更（任务勾选、图片百分比宽）：
 * 全部热循环正则提升为静态常量，并内置无 `$$`/`$` 零分配快路径。
 */
internal object MarkdownMathAndMutations {

    private val FENCE_LINE_RE = Regex("^\\s*(```+|~~~+)")
    private val TASK_LINE_RE = Regex("""^(\s*(?:>\s*)*(?:[-*+]|\d+[.)])\s+\[)([ xX])(\]\s*)""")
    private val IMG_TOKEN_RE = Regex(
        """!\[([^\]]*)\]\((?:<([^>]+)>|([^)\s]+))(?:\s+"[^"]*")?\)|<img\b[^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val ATTR_RE = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*(?:=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""")

    fun normalizeMediaSrcKey(src: String): String {
        val t = src.trim()
        return if (t.contains('%')) runCatching { URLDecoder.decode(t, "UTF-8") }.getOrDefault(t) else t
    }

    fun parseAttrs(raw: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        for (m in ATTR_RE.findAll(raw)) {
            val k = m.groupValues[1].lowercase()
            val v = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
            map[k] = v
        }
        return map
    }

    fun extractDisplayMathBlocks(markdown: String, outMap: MutableMap<String, String>): String {
        if (!markdown.contains("$$")) return markdown
        val lines = markdown.split("\n")
        val sb = StringBuilder(markdown.length)
        var inFence: Char? = null
        var inMath = false
        val mathBuf = StringBuilder()
        var idx = 0

        for (i in lines.indices) {
            val line = lines[i]
            val trimmed = line.trim()
            if (!inMath) {
                val fence = FENCE_LINE_RE.find(line)
                if (fence != null) {
                    val ch = fence.groupValues[1][0]
                    inFence = if (inFence == null) ch else if (inFence == ch) null else inFence
                    sb.append(line).append('\n')
                    continue
                }
            }
            if (inFence != null) {
                sb.append(line).append('\n')
                continue
            }
            if (!inMath && trimmed.startsWith("$$") && trimmed.endsWith("$$") && trimmed.length > 4) {
                val inner = trimmed.substring(2, trimmed.length - 2).trim()
                val token = "SUJIMATHBLOCKTOKEN${idx++}END"
                outMap[token] = inner
                sb.append('\n').append(token).append("\n\n")
                continue
            }
            if (trimmed == "$$") {
                if (!inMath) {
                    inMath = true
                    mathBuf.clear()
                } else {
                    inMath = false
                    val token = "SUJIMATHBLOCKTOKEN${idx++}END"
                    outMap[token] = mathBuf.toString().trim()
                    sb.append('\n').append(token).append("\n\n")
                }
                continue
            }
            if (inMath) {
                if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                mathBuf.append(line)
            } else {
                sb.append(line).append('\n')
            }
        }
        if (inMath && mathBuf.isNotEmpty()) {
            sb.append("$$\n").append(mathBuf)
        }
        return sb.toString()
    }

    /** 保护行内 `$...$` 数学公式，避免 `_` / `*` / `\{` 被拆成斜体或去转义；跳过围栏代码块与反引号行内代码。 */
    fun extractInlineMathTokens(markdown: String, outMap: MutableMap<Int, String>): String {
        if (!markdown.contains('$')) return markdown
        val lines = markdown.split("\n")
        val sb = StringBuilder(markdown.length)
        var inFence: Char? = null
        var nextId = 0

        for (li in lines.indices) {
            val line = lines[li]
            val fence = FENCE_LINE_RE.find(line)
            if (fence != null) {
                val ch = fence.groupValues[1][0]
                inFence = if (inFence == null) ch else if (inFence == ch) null else inFence
                sb.append(line)
                if (li < lines.lastIndex) sb.append('\n')
                continue
            }
            if (inFence != null || !line.contains('$')) {
                sb.append(line)
                if (li < lines.lastIndex) sb.append('\n')
                continue
            }

            var i = 0
            val len = line.length
            while (i < len) {
                val ch = line[i]
                if (ch == '`') {
                    var tickCount = 0
                    while (i + tickCount < len && line[i + tickCount] == '`') tickCount++
                    val closeIdx = line.indexOf("`".repeat(tickCount), i + tickCount)
                    val nextI = if (closeIdx >= 0) closeIdx + tickCount else i + tickCount
                    sb.append(line, i, nextI)
                    i = nextI
                    continue
                }
                if (ch == '\\' && i + 1 < len && line[i + 1] == '$') {
                    sb.append(line, i, i + 2)
                    i += 2
                    continue
                }
                if (ch == '$' && (i + 1 >= len || line[i + 1] != '$')) {
                    var j = i + 1
                    var found = -1
                    while (j < len) {
                        if (line[j] == '\\') { j += 2; continue }
                        if (line[j] == '$' && (j + 1 >= len || line[j + 1] != '$')) { found = j; break }
                        j++
                    }
                    if (found > i + 1) {
                        val expr = line.substring(i + 1, found)
                        val trimmedExpr = expr.trim()
                        val looksLikePricePair = expr.first() == ' ' || expr.last() == ' '
                        if (trimmedExpr.isNotEmpty() && !looksLikePricePair) {
                            val id = nextId++
                            outMap[id] = trimmedExpr
                            sb.append("SUJIINLINEMATHTOKEN").append(id).append("END")
                            i = found + 1
                            continue
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            if (li < lines.lastIndex) sb.append('\n')
        }
        return sb.toString()
    }

    /** 1:1 复刻任务勾选切换：同时覆盖引用块 `> - [ ]` 与 `1) [ ]` 列表，消除序数错位。 */
    fun toggleTaskCheckbox(markdown: String, taskOrdinal: Int): String {
        val lines = markdown.split("\n").toMutableList()
        var inFence: Char? = null
        var seen = 0
        for (i in lines.indices) {
            val line = lines[i]
            val fence = FENCE_LINE_RE.find(line)
            if (fence != null) {
                val ch = fence.groupValues[1][0]
                inFence = if (inFence == null) ch else if (inFence == ch) null else inFence
                continue
            }
            if (inFence != null) continue
            val m = TASK_LINE_RE.find(line) ?: continue
            if (seen == taskOrdinal) {
                val nextMark = if (m.groupValues[2].equals("x", ignoreCase = true)) " " else "x"
                lines[i] = line.replaceRange(m.range, "${m.groupValues[1]}$nextMark${m.groupValues[3]}")
                return lines.joinToString("\n")
            }
            seen++
        }
        return markdown
    }

    /** 1:1 复刻 `imageResize.ts`：区分显式 `width="100%"` 与自适应 `null`（`![alt](src)`），并支持 URL 解码匹配。 */
    fun updateImageWidth(markdown: String, targetSrc: String, occurrence: Int, widthPercent: Int?): String {
        val lines = markdown.split("\n").toMutableList()
        var inFence: Char? = null
        var seen = 0
        val normTarget = normalizeMediaSrcKey(targetSrc)
        for (i in lines.indices) {
            val line = lines[i]
            val fence = FENCE_LINE_RE.find(line)
            if (fence != null) {
                val ch = fence.groupValues[1][0]
                inFence = if (inFence == null) ch else if (inFence == ch) null else inFence
                continue
            }
            if (inFence != null) continue
            if (!line.contains("![") && !line.contains("<img", ignoreCase = true)) continue
            for (m in IMG_TOKEN_RE.findAll(line)) {
                val raw = m.value
                val isMd = raw.startsWith("![")
                val src = if (isMd) {
                    m.groupValues[2].ifEmpty { m.groupValues[3] }
                } else {
                    val attrs = parseAttrs(raw.removePrefix("<img").removeSuffix("/>").removeSuffix(">"))
                    attrs["data-floral-image"] ?: attrs["data-floral-src"] ?: attrs["src"] ?: ""
                }
                if (normalizeMediaSrcKey(src) == normTarget) {
                    if (seen == occurrence) {
                        val alt = if (isMd) m.groupValues[1] else parseAttrs(raw)["alt"].orEmpty()
                        val replacement = if (widthPercent == null) {
                            val effectiveSrc = src.ifBlank { targetSrc }
                            val dest = if (effectiveSrc.any { it.isWhitespace() || it == '(' || it == ')' }) {
                                "<$effectiveSrc>"
                            } else effectiveSrc
                            "![$alt]($dest)"
                        } else {
                            val pct = widthPercent.coerceIn(20, 100)
                            val altAttr = if (alt.isNotBlank()) """ alt="${PlainHtmlCodec.escapeAttr(alt)}"""" else ""
                            val safe = PlainHtmlCodec.escapeAttr(src.ifBlank { targetSrc })
                            """<img src="$safe" data-floral-image="$safe"$altAttr width="$pct%" />"""
                        }
                        lines[i] = line.replaceRange(m.range, replacement)
                        return lines.joinToString("\n")
                    }
                    seen++
                }
            }
        }
        return markdown
    }

    /** 同步原地更新预览块树中指定图片块的 `widthPercent`（未命中分支严格保留原引用），消除异步重解析导致的松手回弹闪烁。 */
    fun patchImageBlockWidth(
        blocks: List<MdBlock>,
        targetSrc: String,
        occurrence: Int,
        widthPercent: Int?
    ): List<MdBlock> {
        val normTarget = normalizeMediaSrcKey(targetSrc)
        val clamped = widthPercent?.coerceIn(20, 100)
        var changed = false
        fun mapList(list: List<MdBlock>): List<MdBlock> {
            var out: MutableList<MdBlock>? = null
            for (i in list.indices) {
                val b = list[i]
                val next: MdBlock = when (b) {
                    is MdBlock.ImageBlock -> {
                        if (b.occurrenceIndex == occurrence && normalizeMediaSrcKey(b.src) == normTarget) {
                            if (b.widthPercent == clamped) b else { changed = true; b.copy(widthPercent = clamped) }
                        } else b
                    }
                    is MdBlock.QuoteBlock -> {
                        val kids = mapList(b.children)
                        if (kids === b.children) b else b.copy(children = kids)
                    }
                    is MdBlock.ListEntry -> {
                        val media = mapList(b.mediaBlocks)
                        val kids = mapList(b.children)
                        if (media === b.mediaBlocks && kids === b.children) b
                        else b.copy(mediaBlocks = media, children = kids)
                    }
                    else -> b
                }
                if (next !== b && out == null) {
                    out = ArrayList<MdBlock>(list.size).apply { addAll(list.subList(0, i)) }
                }
                out?.add(next)
            }
            return out ?: list
        }
        val mapped = mapList(blocks)
        return if (changed) mapped else blocks
    }

    /** 同步原地翻转预览块树中指定 `taskOrdinal` 的勾选态（未命中分支保留原引用），实现 0 帧即时反馈。 */
    fun patchTaskBlockChecked(blocks: List<MdBlock>, taskOrdinal: Int): List<MdBlock> {
        var changed = false
        fun mapList(list: List<MdBlock>): List<MdBlock> {
            var out: MutableList<MdBlock>? = null
            for (i in list.indices) {
                val b = list[i]
                val next: MdBlock = when (b) {
                    is MdBlock.QuoteBlock -> {
                        val kids = mapList(b.children)
                        if (kids === b.children) b else b.copy(children = kids)
                    }
                    is MdBlock.ListEntry -> {
                        val kids = mapList(b.children)
                        if (b.isTask && b.taskOrdinal == taskOrdinal) {
                            changed = true
                            b.copy(checked = !b.checked, children = kids)
                        } else if (kids === b.children) b else b.copy(children = kids)
                    }
                    else -> b
                }
                if (next !== b && out == null) {
                    out = ArrayList<MdBlock>(list.size).apply { addAll(list.subList(0, i)) }
                }
                out?.add(next)
            }
            return out ?: list
        }
        val mapped = mapList(blocks)
        return if (changed) mapped else blocks
    }
}
