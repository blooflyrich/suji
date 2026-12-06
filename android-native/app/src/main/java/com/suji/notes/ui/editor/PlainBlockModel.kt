package com.suji.notes.ui.editor

import java.util.UUID

enum class TextBlockKind {
    PARAGRAPH,
    H1,
    H2,
    H3,
    QUOTE,
    BULLET,
    ORDERED
}

enum class InlineFormat {
    BOLD,
    ITALIC,
    UNDERLINE,
    STRIKE,
    CODE,
    LINK
}

data class InlineSpan(
    val start: Int,
    val end: Int,
    val format: InlineFormat,
    val linkUrl: String? = null
)

sealed interface PlainBlock {
    val id: String

    data class Text(
        override val id: String = newBlockId(),
        val text: String = "",
        val kind: TextBlockKind = TextBlockKind.PARAGRAPH,
        val spans: List<InlineSpan> = emptyList()
    ) : PlainBlock

    data class Image(
        override val id: String = newBlockId(),
        val src: String,
        val alt: String = "",
        val widthPercent: Int = 100
    ) : PlainBlock

    data class Audio(
        override val id: String = newBlockId(),
        val src: String
    ) : PlainBlock

    data class Divider(
        override val id: String = newBlockId()
    ) : PlainBlock
}

fun newBlockId(): String = UUID.randomUUID().toString().substring(0, 8)

data class BlockSplitResult(
    val blocks: List<PlainBlock>,
    val focusBlockId: String,
    val cursorOffset: Int
)

data class BlockMergeResult(
    val blocks: List<PlainBlock>,
    val focusBlockId: String,
    val cursorOffset: Int,
    val selectedMediaBlockId: String? = null
)

/**
 * 块级富文本 50 步撤销 / 重做历史栈（支持同块连续打字 600ms 合批，对齐 MarkdownTextHistory）。
 */
class PlainBlockHistory(private val maxSteps: Int = 50) {
    private val undoStack = ArrayDeque<List<PlainBlock>>()
    private val redoStack = ArrayDeque<List<PlainBlock>>()
    private var lastPushMillis: Long = 0L
    private var lastEditedBlockId: String? = null

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun pushSnapshot(
        blocks: List<PlainBlock>,
        editedBlockId: String? = null,
        forceSnapshot: Boolean = false,
        lengthDelta: Int = 0,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val shouldCoalesce = !forceSnapshot &&
            editedBlockId != null &&
            editedBlockId == lastEditedBlockId &&
            kotlin.math.abs(lengthDelta) <= 3 &&
            undoStack.isNotEmpty() &&
            (nowMillis - lastPushMillis) < 600L
        if (shouldCoalesce) {
            redoStack.clear()
            return
        }
        val top = undoStack.lastOrNull()
        if (top === blocks || top == blocks) return
        if (undoStack.size >= maxSteps) undoStack.removeFirst()
        undoStack.addLast(blocks)
        lastPushMillis = nowMillis
        lastEditedBlockId = editedBlockId
        redoStack.clear()
    }

    fun undo(current: List<PlainBlock>): List<PlainBlock>? {
        if (undoStack.isEmpty()) return null
        val prev = undoStack.removeLast()
        redoStack.addLast(current)
        lastPushMillis = 0L
        lastEditedBlockId = null
        return prev
    }

    fun redo(current: List<PlainBlock>): List<PlainBlock>? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        undoStack.addLast(current)
        lastPushMillis = 0L
        lastEditedBlockId = null
        return next
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastPushMillis = 0L
        lastEditedBlockId = null
    }
}

/**
 * 普通笔记纯 Kotlin 块级编辑引擎（回车拆块、行首退格合并、有序编号、超链接与媒体插块），
 * 零 Android UI 依赖，确保完整 JVM 单测覆盖。
 */
object PlainBlockOps {

    /** 在文本块指定光标处回车拆块：空列表项自动退出列表回正文，标题/引用回车后新块回正文，行内样式无损切分。 */
    fun splitTextBlock(
        blocks: List<PlainBlock>,
        blockId: String,
        cursorOffset: Int
    ): BlockSplitResult {
        val idx = blocks.indexOfFirst { it.id == blockId }
        val target = blocks.getOrNull(idx) as? PlainBlock.Text
            ?: return BlockSplitResult(blocks, blockId, cursorOffset.coerceAtLeast(0))

        // 空列表项 / 空引用按回车 -> 自动退回普通正文段落（1:1 Apple Notes / Notion 手感）
        if (target.text.isEmpty() && target.kind != TextBlockKind.PARAGRAPH) {
            val updated = blocks.toMutableList()
            updated[idx] = target.copy(kind = TextBlockKind.PARAGRAPH)
            return BlockSplitResult(updated, target.id, 0)
        }

        val cut = cursorOffset.coerceIn(0, target.text.length)
        val leftText = target.text.substring(0, cut)
        val rightText = target.text.substring(cut)

        val leftSpans = target.spans.mapNotNull { s ->
            val st = s.start.coerceIn(0, cut)
            val en = s.end.coerceIn(0, cut)
            if (en > st) s.copy(start = st, end = en) else null
        }
        val rightSpans = target.spans.mapNotNull { s ->
            val st = (s.start - cut).coerceIn(0, rightText.length)
            val en = (s.end - cut).coerceIn(0, rightText.length)
            if (en > st) s.copy(start = st, end = en) else null
        }

        val nextKind = when (target.kind) {
            TextBlockKind.BULLET -> TextBlockKind.BULLET
            TextBlockKind.ORDERED -> TextBlockKind.ORDERED
            else -> TextBlockKind.PARAGRAPH
        }
        val leftBlock = target.copy(text = leftText, spans = leftSpans)
        val rightBlock = PlainBlock.Text(text = rightText, kind = nextKind, spans = rightSpans)

        val updated = blocks.toMutableList()
        updated[idx] = leftBlock
        updated.add(idx + 1, rightBlock)
        return BlockSplitResult(updated, rightBlock.id, 0)
    }

    /** 行首退格合并：标题/引用/列表先降级为正文；正文块与上一文本块无缝拼接并保持 spans 精确偏移。 */
    fun mergeBlockWithPrevious(
        blocks: List<PlainBlock>,
        blockId: String
    ): BlockMergeResult {
        val idx = blocks.indexOfFirst { it.id == blockId }
        val target = blocks.getOrNull(idx) as? PlainBlock.Text
            ?: return BlockMergeResult(blocks, blockId, 0)

        if (target.kind != TextBlockKind.PARAGRAPH) {
            val updated = blocks.toMutableList()
            updated[idx] = target.copy(kind = TextBlockKind.PARAGRAPH)
            return BlockMergeResult(updated, target.id, 0)
        }
        if (idx == 0) return BlockMergeResult(blocks, target.id, 0)

        val prev = blocks[idx - 1]
        return when (prev) {
            is PlainBlock.Text -> {
                val joinOffset = prev.text.length
                val mergedText = prev.text + target.text
                val shifted = target.spans.map { s ->
                    s.copy(start = s.start + joinOffset, end = s.end + joinOffset)
                }
                val merged = prev.copy(text = mergedText, spans = prev.spans + shifted)
                val updated = blocks.toMutableList()
                updated[idx - 1] = merged
                updated.removeAt(idx)
                BlockMergeResult(updated, merged.id, joinOffset)
            }
            is PlainBlock.Divider -> {
                val updated = blocks.toMutableList()
                updated.removeAt(idx - 1)
                BlockMergeResult(updated, target.id, 0)
            }
            is PlainBlock.Image, is PlainBlock.Audio -> {
                // 避免误触退格直接静默删掉照片/录音：先高亮选中媒体块
                BlockMergeResult(blocks, target.id, 0, selectedMediaBlockId = prev.id)
            }
        }
    }

    /** 插入图片/录音/分割线块，若其后无文本块则自动追加空白正文块以便续写。 */
    fun insertBlockAfter(
        blocks: List<PlainBlock>,
        afterBlockId: String?,
        newBlock: PlainBlock
    ): Pair<List<PlainBlock>, String> {
        val updated = blocks.toMutableList()
        val insertIdx = if (afterBlockId == null) {
            updated.size
        } else {
            val found = updated.indexOfFirst { it.id == afterBlockId }
            if (found >= 0) found + 1 else updated.size
        }
        updated.add(insertIdx, newBlock)
        val after = updated.getOrNull(insertIdx + 1)
        val focusId = if (after is PlainBlock.Text) {
            after.id
        } else {
            val trailing = PlainBlock.Text()
            updated.add(insertIdx + 1, trailing)
            trailing.id
        }
        return updated to focusId
    }

    /** 为文本块选区应用超链接，或无选区时在光标处插入带链接文字。 */
    fun applyLinkSpan(
        block: PlainBlock.Text,
        start: Int,
        end: Int,
        rawUrl: String,
        labelIfCollapsed: String = ""
    ): Pair<PlainBlock.Text, Int> {
        val safeUrl = PlainHtmlCodec.normalizeSafeLinkUrl(rawUrl) ?: return block to end.coerceIn(0, block.text.length)
        val s = minOf(start, end).coerceIn(0, block.text.length)
        val e = maxOf(start, end).coerceIn(0, block.text.length)
        return if (e > s) {
            val filtered = block.spans.filterNot { it.format == InlineFormat.LINK && it.start < e && it.end > s }
            val next = block.copy(spans = filtered + InlineSpan(s, e, InlineFormat.LINK, safeUrl))
            next to e
        } else {
            val label = labelIfCollapsed.trim().ifEmpty { safeUrl }
            val nextText = block.text.substring(0, s) + label + block.text.substring(s)
            val shifted = PlainHtmlCodec.adjustSpansForTextChange(block.text, nextText, block.spans)
            val next = block.copy(
                text = nextText,
                spans = shifted + InlineSpan(s, s + label.length, InlineFormat.LINK, safeUrl)
            )
            next to (s + label.length)
        }
    }

    /** 计算连续有序列表块（ORDERED）的 1-based 序号。 */
    fun orderedListNumber(blocks: List<PlainBlock>, index: Int): Int {
        if (index !in blocks.indices) return 1
        var count = 0
        var i = index
        while (i >= 0) {
            val b = blocks[i] as? PlainBlock.Text ?: break
            if (b.kind != TextBlockKind.ORDERED) break
            count++
            i--
        }
        return count.coerceAtLeast(1)
    }

    /** 查找上一个或下一个可聚焦的文本块 ID（供光标跨块上下移动使用）。 */
    fun findAdjacentTextBlockId(blocks: List<PlainBlock>, currentBlockId: String, forward: Boolean): String? {
        val idx = blocks.indexOfFirst { it.id == currentBlockId }
        if (idx < 0) return null
        val step = if (forward) 1 else -1
        var i = idx + step
        while (i in blocks.indices) {
            if (blocks[i] is PlainBlock.Text) return blocks[i].id
            i += step
        }
        return null
    }
}
