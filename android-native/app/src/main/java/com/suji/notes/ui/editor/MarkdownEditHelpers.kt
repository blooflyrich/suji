package com.suji.notes.ui.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

enum class MarkdownFormatAction {
    TODO,
    BOLD,
    ITALIC,
    HEADING,
    HR,
    UL,
    OL,
    CODE,
    QUOTE,
    INLINE_MATH,
    BLOCK_MATH,
    TIP,
    WARNING,
    TABLE
}

/**
 * Markdown 源码编辑器 50 步合批撤销 / 重做历史栈（保留精确选区，连续打字 600ms 合批，插图/格式化独立成步）。
 */
class MarkdownTextHistory(private val maxSteps: Int = 50) {
    private val undoStack = ArrayDeque<TextFieldValue>()
    private val redoStack = ArrayDeque<TextFieldValue>()
    private var lastPushMillis: Long = 0L

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun reset() {
        undoStack.clear()
        redoStack.clear()
        lastPushMillis = 0L
    }

    fun recordBeforeChange(
        previous: TextFieldValue,
        next: TextFieldValue,
        forceSnapshot: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        if (previous.text == next.text) return
        val lengthJump = kotlin.math.abs(next.text.length - previous.text.length) > 3
        val shouldCoalesce = !forceSnapshot && !lengthJump &&
            undoStack.isNotEmpty() &&
            (nowMillis - lastPushMillis) < 600L
        if (!shouldCoalesce) {
            if (undoStack.size >= maxSteps) undoStack.removeFirst()
            undoStack.addLast(previous.copy(composition = null))
            lastPushMillis = nowMillis
        }
        redoStack.clear()
    }

    fun undo(current: TextFieldValue): TextFieldValue? {
        if (undoStack.isEmpty()) return null
        val prev = undoStack.removeLast()
        redoStack.addLast(current.copy(composition = null))
        lastPushMillis = 0L
        return prev
    }

    fun redo(current: TextFieldValue): TextFieldValue? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        undoStack.addLast(current.copy(composition = null))
        lastPushMillis = 0L
        return next
    }
}

/**
 * 纯 Kotlin Markdown 源码格式化、斜杠替换、字数统计与空白草稿判定工具（100% JVM 单测覆盖）。
 */
object MarkdownEditHelpers {

    private val HTML_TAG_RE = Regex("<[^>]+>")
    private val MEDIA_MD_RE = Regex("""!\[[^\]]*]\([^)]+\)""")
    private val MEDIA_HTML_RE = Regex("""<(?:img|audio)\b""", RegexOption.IGNORE_CASE)
    private val BARE_TASK_PREFIX_RE = Regex("""^\s*(?:>\s*)*(?:[-*+]|\d+[.)])\s+\[[ xX]\]\s*$""")

    private fun resolveMediaInsertPrefix(text: String, pos: Int): String {
        val lineStart = text.lastIndexOf('\n', (pos - 1).coerceAtLeast(0))
            .let { if (it < 0 || pos == 0) 0 else it + 1 }
        val lineBefore = text.substring(lineStart, pos)
        if (BARE_TASK_PREFIX_RE.matches(lineBefore)) {
            return if (lineBefore.endsWith(' ') || lineBefore.endsWith('\t')) "" else " "
        }
        return if (pos > 0 && text[pos - 1] != '\n') "\n" else ""
    }

    fun applyFormat(value: TextFieldValue, action: MarkdownFormatAction): TextFieldValue {
        val text = value.text
        val start = value.selection.min.coerceIn(0, text.length)
        val end = value.selection.max.coerceIn(0, text.length)
        val selected = text.substring(start, end)

        return when (action) {
            MarkdownFormatAction.BOLD -> wrapSelection(text, start, end, "**", "**", "粗体文本")
            MarkdownFormatAction.ITALIC -> wrapSelection(text, start, end, "*", "*", "斜体文本")
            MarkdownFormatAction.INLINE_MATH -> wrapSelection(text, start, end, "$", "$", "x^2")
            MarkdownFormatAction.CODE -> {
                if (selected.contains('\n')) {
                    insertBlockSnippet(text, start, end, "```\n$selected\n```", 4 + selected.length)
                } else if (selected.isEmpty()) {
                    wrapSelection(text, start, end, "`", "`", "代码")
                } else {
                    wrapSelection(text, start, end, "`", "`", "")
                }
            }
            MarkdownFormatAction.HEADING -> prefixCurrentLine(text, start, "## ")
            MarkdownFormatAction.TODO -> applyTodoFormat(text, start, end)
            MarkdownFormatAction.UL -> prefixCurrentLine(text, start, "- ")
            MarkdownFormatAction.OL -> prefixCurrentLine(text, start, "1. ")
            MarkdownFormatAction.QUOTE -> prefixCurrentLine(text, start, "> ")
            MarkdownFormatAction.HR -> insertBlockSnippet(text, start, end, "---\n", 4)
            MarkdownFormatAction.BLOCK_MATH -> {
                val body = selected.ifBlank { "E = mc^2" }
                val snippet = "$$\n$body\n$$"
                insertBlockSnippet(text, start, end, snippet, 3 + body.length)
            }
            MarkdownFormatAction.TIP -> {
                val snippet = "> [!TIP]\n> 提示内容"
                insertBlockSnippet(text, start, end, snippet, snippet.length)
            }
            MarkdownFormatAction.WARNING -> {
                val snippet = "> [!WARNING]\n> 注意事项"
                insertBlockSnippet(text, start, end, snippet, snippet.length)
            }
            MarkdownFormatAction.TABLE -> {
                val snippet = "| 列 1 | 列 2 |\n| :--- | :--- |\n| 内容 | 内容 |"
                insertBlockSnippet(text, start, end, snippet, snippet.length)
            }
        }
    }

    fun replaceSlashRange(
        value: TextFieldValue,
        trigger: SlashTrigger,
        replacement: String,
        caretOffsetInReplacement: Int = replacement.length
    ): TextFieldValue {
        val text = value.text
        val safeStart = trigger.start.coerceIn(0, text.length)
        val safeEnd = trigger.end.coerceIn(safeStart, text.length)
        val nextText = text.substring(0, safeStart) + replacement + text.substring(safeEnd)
        val caret = (safeStart + caretOffsetInReplacement).coerceIn(0, nextText.length)
        return TextFieldValue(text = nextText, selection = TextRange(caret))
    }

    fun applyMarkdownSlashSnippet(value: TextFieldValue, trigger: SlashTrigger, commandId: String): TextFieldValue {
        val (snippet, caret) = when (commandId) {
            "todo" -> "- [ ] " to 6
            "tip" -> "> [!TIP]\n> " to 11
            "warning" -> "> [!WARNING]\n> " to 15
            "table" -> "| 列 1 | 列 2 |\n| :--- | :--- |\n|  |  |" to 36
            "code" -> "```\n\n```" to 4
            "math" -> "$$\n\n$$" to 3
            "hr" -> "---\n" to 4
            else -> return replaceSlashRange(value, trigger, "")
        }
        return replaceSlashRange(value, trigger, snippet, caret)
    }

    fun insertImageMarkdown(value: TextFieldValue, relativePath: String, alt: String = ""): TextFieldValue {
        val safePath = if (relativePath.any { it.isWhitespace() || it == '(' || it == ')' }) "<$relativePath>" else relativePath
        val snippet = "![$alt]($safePath)"
        val text = value.text
        val pos = value.selection.max.coerceIn(0, text.length)
        val prefix = resolveMediaInsertPrefix(text, pos)
        val inserted = "$prefix$snippet\n"
        val nextText = text.substring(0, pos) + inserted + text.substring(pos)
        return TextFieldValue(text = nextText, selection = TextRange(pos + inserted.length))
    }

    fun insertAudioMarkdown(
        value: TextFieldValue,
        relativePath: String,
        appendAtEnd: Boolean = false
    ): TextFieldValue {
        val safe = relativePath.trim().replace("\"", "&quot;")
        val snippet = """<audio src="$safe" controls></audio>"""
        val text = value.text
        val pos = if (appendAtEnd) text.length else value.selection.max.coerceIn(0, text.length)
        val prefix = if (appendAtEnd) {
            if (pos > 0 && text[pos - 1] != '\n') "\n" else ""
        } else {
            resolveMediaInsertPrefix(text, pos)
        }
        val inserted = "$prefix$snippet\n"
        val nextText = text.substring(0, pos) + inserted + text.substring(pos)
        return TextFieldValue(text = nextText, selection = TextRange(pos + inserted.length))
    }

    /** 与 Rust / v3.2.2 保持一致的有效字数统计：过滤 HTML 标签，统计非空白字符数。 */
    fun countWords(title: String, content: String, isPlain: Boolean): Int {
        val body = if (isPlain) {
            content.replace(HTML_TAG_RE, " ").replace("&nbsp;", " ")
        } else {
            content
        }
        var count = 0
        for (ch in title) if (!ch.isWhitespace()) count++
        for (ch in body) if (!ch.isWhitespace()) count++
        return count
    }

    /** PlainNote 零序列化、零正则有效字数统计：直接遍历标题与各文本块字符。 */
    fun countPlainBlockWords(title: String, blocks: List<PlainBlock>): Int {
        var count = 0
        for (ch in title) if (!ch.isWhitespace()) count++
        for (block in blocks) {
            if (block is PlainBlock.Text) {
                for (ch in block.text) if (!ch.isWhitespace()) count++
            }
        }
        return count
    }

    /** PlainNote 零序列化空白草稿判定。 */
    fun isPlainBlocksEffectivelyEmpty(
        title: String,
        blocks: List<PlainBlock>,
        tags: List<String>,
        pinned: Boolean,
        privacy: String
    ): Boolean {
        if (title.isNotBlank() || tags.isNotEmpty() || pinned || privacy.isNotBlank()) return false
        for (block in blocks) {
            when (block) {
                is PlainBlock.Image, is PlainBlock.Audio -> return false
                is PlainBlock.Text -> if (block.text.isNotBlank()) return false
                is PlainBlock.Divider -> Unit
            }
        }
        return true
    }

    /** 1:1 v3.2.2 空白草稿判定：无标题、无正文文字、无图片/录音、无印签、未置顶、无隐私标记。 */
    fun isEffectivelyEmpty(
        title: String,
        content: String,
        tags: List<String>,
        pinned: Boolean,
        privacy: String
    ): Boolean {
        if (title.isNotBlank() || tags.isNotEmpty() || pinned || privacy.isNotBlank()) return false
        if (MEDIA_HTML_RE.containsMatchIn(content) || MEDIA_MD_RE.containsMatchIn(content)) return false
        val stripped = content
            .replace(HTML_TAG_RE, "")
            .replace("&nbsp;", "")
            .trim()
        return stripped.isEmpty()
    }

    private fun wrapSelection(
        text: String,
        start: Int,
        end: Int,
        prefix: String,
        suffix: String,
        placeholder: String
    ): TextFieldValue {
        val selected = text.substring(start, end)
        // 若选区外层已包裹相同标记，再次点击即取消包裹（toggle 语义）
        if (selected.isNotEmpty() &&
            start >= prefix.length &&
            end + suffix.length <= text.length &&
            text.substring(start - prefix.length, start) == prefix &&
            text.substring(end, end + suffix.length) == suffix
        ) {
            val nextText = text.substring(0, start - prefix.length) + selected + text.substring(end + suffix.length)
            return TextFieldValue(
                text = nextText,
                selection = TextRange(start - prefix.length, end - prefix.length)
            )
        }
        val body = selected.ifEmpty { placeholder }
        val nextText = text.substring(0, start) + prefix + body + suffix + text.substring(end)
        val selStart = start + prefix.length
        val selEnd = selStart + body.length
        return TextFieldValue(text = nextText, selection = TextRange(selStart, selEnd))
    }

    private fun applyTodoFormat(text: String, start: Int, end: Int): TextFieldValue {
        val selected = text.substring(start, end)
        if (selected.contains('\n')) {
            val lines = selected.split('\n').joinToString("\n") { "- [ ] $it" }
            val nextText = text.substring(0, start) + lines + text.substring(end)
            return TextFieldValue(text = nextText, selection = TextRange(start, start + lines.length))
        }
        if (selected.isNotEmpty()) {
            val item = "- [ ] $selected"
            val nextText = text.substring(0, start) + item + text.substring(end)
            return TextFieldValue(text = nextText, selection = TextRange(start + 6, start + item.length))
        }
        val lineStart = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0))
            .let { if (it < 0 || start == 0) 0 else it + 1 }
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        val line = text.substring(lineStart, lineEnd)
        if (line.startsWith("- [ ] ") || line.startsWith("- [x] ") || line.startsWith("- [X] ")) {
            val nextText = text.removeRange(lineStart, lineStart + 6)
            return TextFieldValue(text = nextText, selection = TextRange((start - 6).coerceAtLeast(lineStart)))
        }
        val beforeOnLine = text.substring(lineStart, start)
        val prefix = if (beforeOnLine.isNotBlank()) "\n- [ ] " else "- [ ] "
        val nextText = text.substring(0, start) + prefix + text.substring(end)
        return TextFieldValue(text = nextText, selection = TextRange(start + prefix.length))
    }

    private fun prefixCurrentLine(
        text: String,
        caret: Int,
        prefix: String
    ): TextFieldValue {
        val lineStart = text.lastIndexOf('\n', (caret - 1).coerceAtLeast(0))
            .let { if (it < 0 || caret == 0) 0 else it + 1 }
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        val line = text.substring(lineStart, lineEnd)
        if (line.startsWith(prefix)) {
            val nextText = text.removeRange(lineStart, lineStart + prefix.length)
            val nextCaret = (caret - prefix.length).coerceAtLeast(lineStart)
            return TextFieldValue(text = nextText, selection = TextRange(nextCaret))
        }
        val nextText = text.substring(0, lineStart) + prefix + text.substring(lineStart)
        val nextCaret = if (line.isBlank()) lineStart + prefix.length else (caret + prefix.length).coerceAtMost(nextText.length)
        return TextFieldValue(text = nextText, selection = TextRange(nextCaret))
    }

    private fun insertBlockSnippet(
        text: String,
        start: Int,
        end: Int,
        snippet: String,
        caretInSnippet: Int
    ): TextFieldValue {
        val before = text.substring(0, start)
        val after = text.substring(end)
        val leadingNewline = if (before.isNotEmpty() && !before.endsWith("\n")) "\n" else ""
        val trailingNewline = if (after.isNotEmpty() && !after.startsWith("\n")) "\n" else ""
        val nextText = before + leadingNewline + snippet + trailingNewline + after
        val caret = (before.length + leadingNewline.length + caretInSnippet).coerceIn(0, nextText.length)
        return TextFieldValue(text = nextText, selection = TextRange(caret))
    }
}
