package com.suji.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.unit.TextUnit
import com.suji.notes.ui.editor.MARKDOWN_HIGHLIGHT_MAX_CHARS
import com.suji.notes.ui.editor.MarkdownHighlightPalette
import com.suji.notes.ui.editor.MarkdownSyntaxVisualTransformation
import com.suji.notes.ui.editor.MdBlock
import com.suji.notes.ui.editor.MdHighlightKind
import com.suji.notes.ui.editor.MdInline
import com.suji.notes.ui.editor.computeMarkdownBlockTopSpacingDp
import com.suji.notes.ui.editor.computeMarkdownHighlightSpans
import com.suji.notes.ui.state.EditorAnchorOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickWin2And3Tests {

    private val testPalette = MarkdownHighlightPalette(
        ink = Color(0xFF1A1A18),
        inkFaint = Color(0xFF8A8A80),
        inkGhost = Color(0xFFB8B8AE),
        accent = Color(0xFF2D5A3D),
        paperWarm = Color(0xFFF0EBE0)
    )

    @Test
    fun markdownSyntaxHighlightRecognizesMarkersContentAndProtectedRanges() {
        val src = listOf(
            "# 一级标题",
            "> 引用内容 **加粗**",
            "- [ ] 待办事项 `code **notBold** #noTag` #工作/项目",
            "- [x] 已完成 **不亮**",
            "查看 [链接](https://example.com#frag) 与 ![配图](images/a.png)",
            "~~删除线~~ 与 *斜体*",
            "```kotlin",
            "# 代码块注释不染印签",
            "```"
        ).joinToString("\n")

        val spans = computeMarkdownHighlightSpans(src)
        fun hasSpan(substr: String, kind: MdHighlightKind): Boolean {
            val idx = src.indexOf(substr)
            assertTrue("missing substring: $substr", idx >= 0)
            return spans.any { it.start == idx && it.end == idx + substr.length && it.kind == kind }
        }

        assertTrue(hasSpan("# ", MdHighlightKind.MARKER))
        assertTrue(hasSpan("一级标题", MdHighlightKind.HEADING))
        assertTrue(hasSpan("> ", MdHighlightKind.MARKER))
        assertTrue(hasSpan("加粗", MdHighlightKind.BOLD))
        assertTrue(hasSpan("- [ ] ", MdHighlightKind.MARKER))
        assertTrue(hasSpan("code **notBold** #noTag", MdHighlightKind.INLINE_CODE))
        assertTrue(hasSpan("#工作/项目", MdHighlightKind.TAG))
        assertTrue(hasSpan("- [x] ", MdHighlightKind.MARKER))
        assertTrue(hasSpan("已完成 **不亮**", MdHighlightKind.CHECKED_TASK_TEXT))
        assertTrue(hasSpan("链接", MdHighlightKind.LINK_TEXT))
        assertTrue(hasSpan("](https://example.com#frag)", MdHighlightKind.MARKER))
        assertTrue(hasSpan("配图", MdHighlightKind.MARKER))
        assertTrue(hasSpan("](images/a.png)", MdHighlightKind.MARKER))
        assertTrue(hasSpan("删除线", MdHighlightKind.STRIKE))
        assertTrue(hasSpan("斜体", MdHighlightKind.ITALIC))
        assertTrue(hasSpan("# 代码块注释不染印签", MdHighlightKind.CODE_BLOCK_TEXT))

        assertTrue(spans.none { src.substring(it.start, it.end) == "#noTag" && it.kind == MdHighlightKind.TAG })
        assertTrue(spans.none { src.substring(it.start, it.end) == "#frag" && it.kind == MdHighlightKind.TAG })
        assertTrue(spans.none { src.substring(it.start, it.end) == "notBold" && it.kind == MdHighlightKind.BOLD })
    }

    @Test
    fun markdownVisualTransformationKeepsIdentityOffsetsAndNeverChangesFontMetrics() {
        val rich = "## 标题\n正文 **粗体** `code` #印签 ~~删除~~"
        val vt = MarkdownSyntaxVisualTransformation(testPalette)
        val transformed = vt.filter(AnnotatedString(rich))

        assertEquals(rich, transformed.text.text)
        assertSame(OffsetMapping.Identity, transformed.offsetMapping)
        assertTrue(transformed.text.spanStyles.isNotEmpty())
        transformed.text.spanStyles.forEach { range ->
            assertEquals(TextUnit.Unspecified, range.item.fontSize)
        }
    }

    @Test
    fun markdownSyntaxHighlightSkipsDocumentsOver12kChars() {
        val huge = "# 标题\n" + "a".repeat(MARKDOWN_HIGHLIGHT_MAX_CHARS + 5)
        assertTrue(computeMarkdownHighlightSpans(huge).isEmpty())
        val transformed = MarkdownSyntaxVisualTransformation(testPalette).filter(AnnotatedString(huge))
        assertSame(OffsetMapping.Identity, transformed.offsetMapping)
        assertEquals(huge, transformed.text.text)
        assertTrue(transformed.text.spanStyles.isEmpty())
    }

    @Test
    fun markdownPreviewBlockSpacingFollowsMagazineProximityRhythm() {
        val h1 = MdBlock.HeadingBlock(1, listOf(MdInline.TextRun("H1")))
        val h2 = MdBlock.HeadingBlock(2, listOf(MdInline.TextRun("H2")))
        val h3 = MdBlock.HeadingBlock(3, listOf(MdInline.TextRun("H3")))
        val p = MdBlock.ParagraphBlock(listOf(MdInline.TextRun("Body")))
        val list = MdBlock.ListEntry(ordered = false, index = 1, isTask = false, checked = false, taskOrdinal = -1, inlines = emptyList())
        val quote = MdBlock.QuoteBlock(alertType = null, children = emptyList())
        val code = MdBlock.CodeBlock("kotlin", "val x = 1")
        val img = MdBlock.ImageBlock("a.png", "", null, 0)

        assertEquals(0, computeMarkdownBlockTopSpacingDp(null, h1))
        assertEquals(20, computeMarkdownBlockTopSpacingDp(p, h1))
        assertEquals(16, computeMarkdownBlockTopSpacingDp(p, h2))
        assertEquals(12, computeMarkdownBlockTopSpacingDp(p, h3))
        assertEquals(2, computeMarkdownBlockTopSpacingDp(h1, p))
        assertEquals(2, computeMarkdownBlockTopSpacingDp(h2, list))
        assertEquals(4, computeMarkdownBlockTopSpacingDp(list, list))
        assertEquals(12, computeMarkdownBlockTopSpacingDp(p, list))
        assertEquals(12, computeMarkdownBlockTopSpacingDp(list, p))
        assertEquals(10, computeMarkdownBlockTopSpacingDp(p, quote))
        assertEquals(12, computeMarkdownBlockTopSpacingDp(p, code))
        assertEquals(12, computeMarkdownBlockTopSpacingDp(p, img))
        assertEquals(8, computeMarkdownBlockTopSpacingDp(p, p))
    }

    @Test
    fun editorAnchorOriginClampsToSafeQuadrantAndFallsBackToCenter() {
        assertEquals(
            EditorAnchorOrigin(0.15f, 0.15f),
            EditorAnchorOrigin.fromCardCenter(0f, 10f, 1080f, 2400f)
        )
        assertEquals(
            EditorAnchorOrigin(0.85f, 0.85f),
            EditorAnchorOrigin.fromCardCenter(1080f, 2390f, 1080f, 2400f)
        )
        val mid = EditorAnchorOrigin.fromCardCenter(324f, 1200f, 1080f, 2400f)
        assertEquals(0.30f, mid.pivotFractionX, 0.001f)
        assertEquals(0.50f, mid.pivotFractionY, 0.001f)
        assertEquals(EditorAnchorOrigin.Center, EditorAnchorOrigin.fromCardCenter(100f, 100f, 0f, 2400f))
    }
}
