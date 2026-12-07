package com.suji.notes

import android.text.Editable
import android.text.Selection
import android.widget.EditText

enum class FloatingFormatAction {
  TODO,
  BOLD,
  ITALIC,
  HEADING,
  UL,
  OL,
  QUOTE,
  CODE,
  HR,
}

data class FloatingFormatEditOp(
  val replaceStart: Int,
  val replaceEnd: Int,
  val replacement: String,
  val newSelStart: Int,
  val newSelEnd: Int,
)

/**
 * 纯 Kotlin 悬浮速记快捷格式化运算：
 * - 计算最小增量编辑区间，仅通过 `Editable.insert` / `Editable.replace` 修改 `EditText`，不破坏中文 IME `composition`。
 */
object FloatingNoteFormatOps {

  fun computeEditOp(
    text: CharSequence,
    rawSelStart: Int,
    rawSelEnd: Int,
    action: FloatingFormatAction,
  ): FloatingFormatEditOp {
    val len = text.length
    val start = minOf(rawSelStart, rawSelEnd).coerceIn(0, len)
    val end = maxOf(rawSelStart, rawSelEnd).coerceIn(0, len)
    val selected = text.subSequence(start, end).toString()

    return when (action) {
      FloatingFormatAction.TODO -> computeTodoOp(text, start, end, selected)
      FloatingFormatAction.BOLD -> computeWrapOp(text, start, end, selected, "**", "**")
      FloatingFormatAction.ITALIC -> computeWrapOp(text, start, end, selected, "*", "*")
      FloatingFormatAction.HEADING -> computeLinePrefixOp(text, start, "## ")
      FloatingFormatAction.UL -> computeLinePrefixOp(text, start, "- ")
      FloatingFormatAction.OL -> computeLinePrefixOp(text, start, "1. ")
      FloatingFormatAction.QUOTE -> computeLinePrefixOp(text, start, "> ")
      FloatingFormatAction.CODE -> computeCodeOp(text, start, end, selected)
      FloatingFormatAction.HR -> computeHrOp(text, start, end)
    }
  }

  fun applyToEditText(editText: EditText, action: FloatingFormatAction) {
    val editable = editText.text ?: return
    val rawStart = Selection.getSelectionStart(editable).takeIf { it >= 0 } ?: editable.length
    val rawEnd = Selection.getSelectionEnd(editable).takeIf { it >= 0 } ?: editable.length
    val op = computeEditOp(editable, rawStart, rawEnd, action)
    applyEditOp(editable, op)
  }

  internal fun applyEditOp(editable: Editable, op: FloatingFormatEditOp) {
    val start = op.replaceStart.coerceIn(0, editable.length)
    val end = op.replaceEnd.coerceIn(start, editable.length)
    if (start == end) {
      if (op.replacement.isNotEmpty()) {
        editable.insert(start, op.replacement)
      }
    } else {
      editable.replace(start, end, op.replacement)
    }
    val nextLen = editable.length
    val selStart = op.newSelStart.coerceIn(0, nextLen)
    val selEnd = op.newSelEnd.coerceIn(selStart, nextLen)
    Selection.setSelection(editable, selStart, selEnd)
  }

  private fun computeWrapOp(
    text: CharSequence,
    start: Int,
    end: Int,
    selected: String,
    prefix: String,
    suffix: String,
  ): FloatingFormatEditOp {
    if (selected.isNotEmpty() &&
      start >= prefix.length &&
      end + suffix.length <= text.length &&
      text.subSequence(start - prefix.length, start).toString() == prefix &&
      text.subSequence(end, end + suffix.length).toString() == suffix
    ) {
      return FloatingFormatEditOp(
        replaceStart = start - prefix.length,
        replaceEnd = end + suffix.length,
        replacement = selected,
        newSelStart = start - prefix.length,
        newSelEnd = end - prefix.length,
      )
    }
    if (selected.isEmpty()) {
      val snippet = prefix + suffix
      val caret = start + prefix.length
      return FloatingFormatEditOp(start, end, snippet, caret, caret)
    }
    val snippet = prefix + selected + suffix
    return FloatingFormatEditOp(
      replaceStart = start,
      replaceEnd = end,
      replacement = snippet,
      newSelStart = start + prefix.length,
      newSelEnd = start + prefix.length + selected.length,
    )
  }

  private fun computeCodeOp(
    text: CharSequence,
    start: Int,
    end: Int,
    selected: String,
  ): FloatingFormatEditOp {
    if (selected.contains('\n')) {
      val snippet = "```\n$selected\n```"
      val before = if (start > 0 && text[start - 1] != '\n') "\n" else ""
      val after = if (end < text.length && text[end] != '\n') "\n" else ""
      val full = before + snippet + after
      val selStart = start + before.length + 4
      val selEnd = selStart + selected.length
      return FloatingFormatEditOp(start, end, full, selStart, selEnd)
    }
    return computeWrapOp(text, start, end, selected, "`", "`")
  }

  private fun computeTodoOp(
    text: CharSequence,
    start: Int,
    end: Int,
    selected: String,
  ): FloatingFormatEditOp {
    if (selected.contains('\n')) {
      val lines = selected.split('\n').joinToString("\n") { "- [ ] $it" }
      return FloatingFormatEditOp(start, end, lines, start, start + lines.length)
    }
    if (selected.isNotEmpty()) {
      val item = "- [ ] $selected"
      return FloatingFormatEditOp(start, end, item, start + 6, start + item.length)
    }
    val lineStart = findLineStart(text, start)
    val lineEnd = findLineEnd(text, lineStart)
    val line = text.subSequence(lineStart, lineEnd).toString()
    if (line.startsWith("- [ ] ") || line.startsWith("- [x] ") || line.startsWith("- [X] ")) {
      val nextCaret = (start - 6).coerceAtLeast(lineStart)
      return FloatingFormatEditOp(lineStart, lineStart + 6, "", nextCaret, nextCaret)
    }
    val hasBeforeOnLine = (lineStart until start).any { !text[it].isWhitespace() }
    val snippet = if (hasBeforeOnLine) "\n- [ ] " else "- [ ] "
    val caret = start + snippet.length
    return FloatingFormatEditOp(start, start, snippet, caret, caret)
  }

  private fun computeLinePrefixOp(
    text: CharSequence,
    caret: Int,
    prefix: String,
  ): FloatingFormatEditOp {
    val lineStart = findLineStart(text, caret)
    val lineEnd = findLineEnd(text, lineStart)
    val line = text.subSequence(lineStart, lineEnd).toString()
    if (line.startsWith(prefix)) {
      val nextCaret = (caret - prefix.length).coerceAtLeast(lineStart)
      return FloatingFormatEditOp(lineStart, lineStart + prefix.length, "", nextCaret, nextCaret)
    }
    val nextCaret = if (line.isBlank()) lineStart + prefix.length else caret + prefix.length
    return FloatingFormatEditOp(lineStart, lineStart, prefix, nextCaret, nextCaret)
  }

  private fun computeHrOp(text: CharSequence, start: Int, end: Int): FloatingFormatEditOp {
    val before = if (start > 0 && text[start - 1] != '\n') "\n" else ""
    val after = if (end < text.length && text[end] != '\n') "\n" else ""
    val snippet = "$before---\n$after"
    val caret = start + before.length + 4
    return FloatingFormatEditOp(start, end, snippet, caret, caret)
  }

  private fun findLineStart(text: CharSequence, index: Int): Int {
    if (index <= 0) return 0
    var pos = index - 1
    while (pos >= 0) {
      if (text[pos] == '\n') return pos + 1
      pos--
    }
    return 0
  }

  private fun findLineEnd(text: CharSequence, fromIndex: Int): Int {
    var pos = fromIndex.coerceAtLeast(0)
    while (pos < text.length) {
      if (text[pos] == '\n') return pos
      pos++
    }
    return text.length
  }
}
