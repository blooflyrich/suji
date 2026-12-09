package com.suji.notes

import com.suji.notes.core.QuickNoteContentComposer
import com.suji.notes.ui.editor.PreviewHeaderCollapseTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingAndQuickThoughtTests {

    @Test
    fun previewHeaderCollapseTracksLongMarkdownScrollAndGuardsAntiBounce() {
        val tracker = PreviewHeaderCollapseTracker(
            collapseThresholdPx = 72,
            expandTopPx = 24,
            downDeltaThresholdPx = 16,
            upDeltaThresholdPx = 32,
            minScrollRangePx = 600
        )

        // 1. 短文（可滚总量不足 600px）永不触发收起
        assertFalse(tracker.onScrollSample(eligible = true, scrollValue = 0, maxValue = 320, isUserScrolling = true))
        assertFalse(tracker.onScrollSample(eligible = true, scrollValue = 160, maxValue = 320, isUserScrolling = true))
        assertFalse(tracker.isCollapsed)

        // 2. 长文下滑越过 72px 阈值 -> 平滑收起
        tracker.reset(scrollValue = 0, maxValue = 1400)
        assertFalse(tracker.onScrollSample(eligible = true, scrollValue = 60, maxValue = 1400, isUserScrolling = true))
        assertTrue(tracker.onScrollSample(eligible = true, scrollValue = 110, maxValue = 1400, isUserScrolling = true))
        assertTrue(tracker.isCollapsed)

        // 3. 收起后头部分栏高度缩减导致 maxValue 同步变小且 scrollValue 被夹紧回落：绝不误判为上滑弹开
        assertTrue(tracker.onScrollSample(eligible = true, scrollValue = 1280, maxValue = 1280, isUserScrolling = true))
        assertTrue(tracker.onScrollSample(eligible = true, scrollValue = 1120, maxValue = 1120, isUserScrolling = true))
        assertTrue(tracker.isCollapsed)

        // 4. 用户主动明显上滑超过 upDeltaThresholdPx -> 立即复现
        assertTrue(tracker.onScrollSample(eligible = true, scrollValue = 1105, maxValue = 1120, isUserScrolling = true))
        assertFalse(tracker.onScrollSample(eligible = true, scrollValue = 1070, maxValue = 1120, isUserScrolling = true))
        assertFalse(tracker.isCollapsed)

        // 5. 切回编辑态/普通笔记（eligible = false）立即归位，严禁影响固定头铁律 #24
        assertTrue(tracker.onScrollSample(eligible = true, scrollValue = 1140, maxValue = 1120, isUserScrolling = true))
        assertFalse(tracker.onScrollSample(eligible = false, scrollValue = 1140, maxValue = 1120, isUserScrolling = false))
        assertFalse(tracker.isCollapsed)
    }

    @Test
    fun quickThoughtComposerExtractsInlineTagsAndBuildsCleanTitle() {
        val md = QuickNoteContentComposer.composeQuickThought("明天九点开会 #待办", "markdown")
        assertNotNull(md)
        assertEquals("明天九点开会", md!!.title)
        assertEquals("明天九点开会 #待办", md.content)
        assertEquals(listOf("待办"), md.extractedTags)
        assertEquals("markdown", md.kind)

        val plain = QuickNoteContentComposer.composeQuickThought("周报同步 #工作/周会 #待办 #工作/周会", "plain")
        assertNotNull(plain)
        assertEquals("周报同步", plain!!.title)
        assertEquals("<div>周报同步 #工作/周会 #待办 #工作/周会</div>", plain.content)
        assertEquals(listOf("工作/周会", "待办"), plain.extractedTags)
        assertEquals("plain", plain.kind)
    }

    @Test
    fun quickThoughtIgnoresHexDigitsUrlsCodeAndHandlesTagOnlyOrBlank() {
        val tags = QuickNoteContentComposer.extractInlineTags(
            "背景色 #f6f3ec 与 #fff 序号 #12 链接 https://example.com#anchor 代码 `#noTag` 正文 #灵感/随手记"
        )
        assertEquals(listOf("灵感/随手记"), tags)

        val tagOnly = QuickNoteContentComposer.composeQuickThought("#待办", "markdown")
        assertNotNull(tagOnly)
        assertEquals("#待办", tagOnly!!.title)
        assertEquals(listOf("待办"), tagOnly.extractedTags)

        assertEquals(listOf("灵感/随笔"), QuickNoteContentComposer.extractInlineTags("今天想到一个点子#灵感/随笔"))
        assertEquals(listOf("灵感/随笔"), QuickNoteContentComposer.extractInlineTags("测试！#灵感/随笔"))
        assertEquals(listOf("灵感/随笔"), QuickNoteContentComposer.extractInlineTags("测试 ＃灵感/随笔"))
        assertEquals(listOf("灵感/随笔"), QuickNoteContentComposer.extractInlineTags("测试 #灵感／随笔"))
        assertEquals(
            listOf("灵感/随笔"),
            QuickNoteContentComposer.extractInlineTags("参考 https://zh.wikipedia.org/wiki/苹果#历史，顺便记 #灵感/随笔")
        )
        assertTrue(QuickNoteContentComposer.extractInlineTags("C#9 foo#bar #12 #fff").isEmpty())

        assertNull(QuickNoteContentComposer.composeQuickThought("   \n\t ", "markdown"))
    }
}
