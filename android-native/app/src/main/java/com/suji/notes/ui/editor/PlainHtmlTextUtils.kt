package com.suji.notes.ui.editor

/**
 * `PlainHtmlCodec` 辅助工具：单遍零冗余分配 HTML 转义与无变化保留原引用的行内样式偏移调整。
 */
internal object PlainHtmlTextUtils {

    fun appendEscaped(
        sb: StringBuilder,
        s: String,
        start: Int,
        end: Int,
        escapeQuotes: Boolean,
        breakNewlines: Boolean
    ) {
        var runStart = start
        for (i in start until end) {
            val repl = when (s[i]) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> if (escapeQuotes) "&quot;" else null
                '\n' -> if (breakNewlines) "<br>" else null
                else -> null
            }
            if (repl != null) {
                if (i > runStart) sb.append(s, runStart, i)
                sb.append(repl)
                runStart = i + 1
            }
        }
        if (runStart < end) sb.append(s, runStart, end)
    }

    fun escapeHtml(s: String): String {
        for (i in s.indices) {
            val c = s[i]
            if (c == '&' || c == '<' || c == '>') {
                return StringBuilder(s.length + 12).also { appendEscaped(it, s, 0, s.length, false, false) }.toString()
            }
        }
        return s
    }

    fun escapeAttr(s: String): String {
        for (i in s.indices) {
            val c = s[i]
            if (c == '&' || c == '<' || c == '>' || c == '"') {
                return StringBuilder(s.length + 12).also { appendEscaped(it, s, 0, s.length, true, false) }.toString()
            }
        }
        return s
    }

    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        return s.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    }

    fun adjustSpansForTextChange(
        oldText: String,
        newText: String,
        spans: List<InlineSpan>
    ): List<InlineSpan> {
        if (spans.isEmpty() || oldText == newText) return spans
        var prefix = 0
        val minLen = minOf(oldText.length, newText.length)
        while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
        var oldSuffix = oldText.length
        var newSuffix = newText.length
        while (oldSuffix > prefix && newSuffix > prefix && oldText[oldSuffix - 1] == newText[newSuffix - 1]) {
            oldSuffix--
            newSuffix--
        }
        val delta = newText.length - oldText.length
        var out: MutableList<InlineSpan>? = null
        for (i in spans.indices) {
            val span = spans[i]
            val s = when {
                span.start <= prefix -> span.start
                span.start >= oldSuffix -> (span.start + delta).coerceIn(0, newText.length)
                else -> prefix
            }
            val e = when {
                span.end <= prefix -> span.end
                span.end >= oldSuffix -> (span.end + delta).coerceIn(0, newText.length)
                else -> newSuffix
            }
            if (e <= s) {
                if (out == null) out = ArrayList<InlineSpan>(spans.size - 1).apply { addAll(spans.subList(0, i)) }
            } else if (s != span.start || e != span.end) {
                if (out == null) out = ArrayList<InlineSpan>(spans.size).apply { addAll(spans.subList(0, i)) }
                out.add(span.copy(start = s, end = e))
            } else {
                out?.add(span)
            }
        }
        return out ?: spans
    }
}
