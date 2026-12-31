package com.suji.notes

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.suji.notes.ui.editor.EditorImageAspectCache
import com.suji.notes.ui.editor.EditorMediaIo
import com.suji.notes.ui.editor.EditorOverlayFlags
import com.suji.notes.ui.editor.InlineFormat
import com.suji.notes.ui.editor.InlineSpan
import com.suji.notes.ui.editor.MarkdownEditHelpers
import com.suji.notes.ui.editor.MarkdownFormatAction
import com.suji.notes.ui.editor.MarkdownTextHistory
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.editor.PlainBlockOps
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.editor.SlashCommandEngine
import com.suji.notes.ui.editor.SlashCommandScope
import com.suji.notes.ui.editor.SujiMarkdownParser
import com.suji.notes.ui.editor.TextBlockKind
import com.suji.notes.ui.editor.computeCursorVisibleScrollTarget
import com.suji.notes.ui.editor.computeEditorialAdaptiveFraction
import com.suji.notes.ui.editor.computePreviewFocusScrollY
import com.suji.notes.ui.editor.computeStickyHandleY
import com.suji.notes.ui.editor.computeStickyToolbarY
import com.suji.notes.ui.editor.locatePreviewBlockForCursor
import com.suji.notes.ui.state.SujiRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage3EditorEngineTests {

    @Test
    fun plainHtmlCodecRoundTripsOrderedListsLinksAndSanitizesUnsafeHref() {
        val pcHtml = """
            <h2>计划清单</h2>
            <ol><li>阅读<strong>需求</strong></li><li>访问<a href="https://suji.app/docs">素记文档</a>与<a href="javascript:alert(1)">危险链接</a></li></ol>
            <ul><li>无序条目</li></ul>
            <p><img src="images/n3/diagram.png" style="width: 64.6%" alt="架构图" /></p>
        """.trimIndent()

        val blocks = PlainHtmlCodec.parseHtmlToBlocks(pcHtml)
        val ordered = blocks.filterIsInstance<PlainBlock.Text>().filter { it.kind == TextBlockKind.ORDERED }
        assertEquals(2, ordered.size)
        assertEquals("阅读需求", ordered[0].text)
        assertTrue(ordered[1].text.contains("素记文档"))

        // 安全 https 链接完整保留，javascript: 协议被剥离但保留纯文本
        val linkSpans = ordered[1].spans.filter { it.format == InlineFormat.LINK }
        assertEquals(1, linkSpans.size)
        assertEquals("https://suji.app/docs", linkSpans[0].linkUrl)
        assertTrue(ordered[1].text.contains("危险链接"))

        val bullet = blocks.filterIsInstance<PlainBlock.Text>().filter { it.kind == TextBlockKind.BULLET }
        assertEquals(1, bullet.size)
        assertEquals("无序条目", bullet[0].text)

        val img = blocks.filterIsInstance<PlainBlock.Image>().single()
        assertEquals(65, img.widthPercent)

        val serialized = PlainHtmlCodec.blocksToStoredHtml(blocks)
        assertTrue(serialized.contains("<ol><li>阅读<strong>需求</strong></li>"))
        assertTrue(serialized.contains("""<a href="https://suji.app/docs">素记文档</a>"""))
        assertFalse(serialized.contains("javascript:"))
        assertTrue(serialized.contains("<ul><li>无序条目</li></ul>"))
        assertTrue(serialized.contains("""width="65%""""))

        // 幂等二次解析完全一致
        val reparsed = PlainHtmlCodec.parseHtmlToBlocks(serialized)
        assertEquals(serialized, PlainHtmlCodec.blocksToStoredHtml(reparsed))
    }

    @Test
    fun plainBlockOpsSplitsMergesNavigatesAndNumbersOrderedLists() {
        val b1 = PlainBlock.Text(
            id = "b1",
            text = "HelloWorld",
            kind = TextBlockKind.ORDERED,
            spans = listOf(InlineSpan(0, 10, InlineFormat.BOLD))
        )
        val split = PlainBlockOps.splitTextBlock(listOf(b1), "b1", 5)
        assertEquals(2, split.blocks.size)
        val left = split.blocks[0] as PlainBlock.Text
        val right = split.blocks[1] as PlainBlock.Text
        assertEquals("Hello", left.text)
        assertEquals("World", right.text)
        assertEquals(TextBlockKind.ORDERED, right.kind)
        assertEquals(listOf(InlineSpan(0, 5, InlineFormat.BOLD)), left.spans)
        assertEquals(listOf(InlineSpan(0, 5, InlineFormat.BOLD)), right.spans)
        assertEquals(1, PlainBlockOps.orderedListNumber(split.blocks, 0))
        assertEquals(2, PlainBlockOps.orderedListNumber(split.blocks, 1))

        // 空列表项按回车应自动退出列表变回正文段落
        val emptyBullet = PlainBlock.Text(id = "eb", text = "", kind = TextBlockKind.BULLET)
        val exitList = PlainBlockOps.splitTextBlock(listOf(emptyBullet), "eb", 0)
        assertEquals(1, exitList.blocks.size)
        assertEquals(TextBlockKind.PARAGRAPH, (exitList.blocks[0] as PlainBlock.Text).kind)

        // 行首退格：ORDERED 先降级为 PARAGRAPH，再按一次与上一文本块合并并精确偏移 spans
        val demote = PlainBlockOps.mergeBlockWithPrevious(split.blocks, right.id)
        assertEquals(2, demote.blocks.size)
        assertEquals(TextBlockKind.PARAGRAPH, (demote.blocks[1] as PlainBlock.Text).kind)

        val merged = PlainBlockOps.mergeBlockWithPrevious(demote.blocks, right.id)
        assertEquals(1, merged.blocks.size)
        val mergedBlock = merged.blocks[0] as PlainBlock.Text
        assertEquals("HelloWorld", mergedBlock.text)
        assertEquals(5, merged.cursorOffset)
        assertEquals(2, mergedBlock.spans.size)

        // 图片块后紧跟正文块行首退格：高亮选中图片防误删，且跨块导航自动跳过图片块
        val img = PlainBlock.Image(id = "img1", src = "images/n1/a.png")
        val tail = PlainBlock.Text(id = "t2", text = "尾段")
        val withMedia = listOf(mergedBlock, img, tail)
        val guardImg = PlainBlockOps.mergeBlockWithPrevious(withMedia, "t2")
        assertEquals("img1", guardImg.selectedMediaBlockId)
        assertEquals(3, guardImg.blocks.size)
        assertEquals("t2", PlainBlockOps.findAdjacentTextBlockId(withMedia, mergedBlock.id, forward = true))
        assertEquals(mergedBlock.id, PlainBlockOps.findAdjacentTextBlockId(withMedia, "t2", forward = false))
    }

    @Test
    fun plainBlockOpsAppliesLinkToSelectionAndCollapsedCaret() {
        val block = PlainBlock.Text(id = "p1", text = "打开官网查看")
        val (linked, caret) = PlainBlockOps.applyLinkSpan(block, 2, 4, "www.example.com")
        assertEquals(4, caret)
        val span = linked.spans.single()
        assertEquals(InlineFormat.LINK, span.format)
        assertEquals("https://www.example.com", span.linkUrl)
        assertEquals(2, span.start)
        assertEquals(4, span.end)

        val (inserted, endPos) = PlainBlockOps.applyLinkSpan(PlainBlock.Text(id = "p2", text = "参考："), 3, 3, "https://suji.app", "素记")
        assertEquals("参考：素记", inserted.text)
        assertEquals(5, endPos)
        assertEquals("https://suji.app", inserted.spans.single().linkUrl)
    }

    @Test
    fun slashCommandEngineGuardsUrlsAndRanksFrequentCommandsFirst() {
        assertNotNull(SlashCommandEngine.detectTrigger("/", 1))
        assertEquals("todo", SlashCommandEngine.detectTrigger("今天 /todo", 8)?.query)
        assertNull(SlashCommandEngine.detectTrigger("https://example.com", 8))
        assertNull(SlashCommandEngine.detectTrigger("images/n1/pic.png", 10))
        assertNull(SlashCommandEngine.detectTrigger("2026/12/04", 7))

        val usage1 = SlashCommandEngine.applyUsage(emptyMap(), "math", nowMillis = 1000L)
        val usage2 = SlashCommandEngine.applyUsage(usage1, "todo", nowMillis = 2000L)
        val usage3 = SlashCommandEngine.applyUsage(usage2, "todo", nowMillis = 3000L)

        val sorted = SlashCommandEngine.filterCommands(SlashCommandScope.MARKDOWN, "", usage3)
        assertEquals("todo", sorted[0].id)
        assertEquals("math", sorted[1].id)

        val plainOl = SlashCommandEngine.filterCommands(SlashCommandScope.PLAIN, "有序", emptyMap())
        assertTrue(plainOl.any { it.id == "ol" })
    }

    @Test
    fun markdownEditHelpersToggleFormatsReplaceSlashAndCoalesceHistory() {
        val bolded = MarkdownEditHelpers.applyFormat(TextFieldValue("素记", TextRange(0, 2)), MarkdownFormatAction.BOLD)
        assertEquals("**素记**", bolded.text)
        assertEquals(TextRange(2, 4), bolded.selection)

        val unbolded = MarkdownEditHelpers.applyFormat(bolded, MarkdownFormatAction.BOLD)
        assertEquals("素记", unbolded.text)
        assertEquals(TextRange(0, 2), unbolded.selection)

        val headed = MarkdownEditHelpers.applyFormat(TextFieldValue("标题行", TextRange(3)), MarkdownFormatAction.HEADING)
        assertEquals("## 标题行", headed.text)
        val unheaded = MarkdownEditHelpers.applyFormat(headed, MarkdownFormatAction.HEADING)
        assertEquals("标题行", unheaded.text)

        val slashVal = TextFieldValue("清单\n/todo", TextRange(8))
        val trig = SlashCommandEngine.detectTrigger(slashVal.text, 8)!!
        val replaced = MarkdownEditHelpers.applyMarkdownSlashSnippet(slashVal, trig, "todo")
        assertEquals("清单\n- [ ] ", replaced.text)

        val imgInserted = MarkdownEditHelpers.insertImageMarkdown(TextFieldValue("正文", TextRange(2)), "images/n1/a b.png")
        assertTrue(imgInserted.text.contains("![](<images/n1/a b.png>)"))

        val history = MarkdownTextHistory()
        val s0 = TextFieldValue("", TextRange(0))
        val s1 = TextFieldValue("a", TextRange(1))
        val s2 = TextFieldValue("ab", TextRange(2))
        val s3 = TextFieldValue("abc", TextRange(3))
        history.recordBeforeChange(s0, s1, nowMillis = 1000L)
        history.recordBeforeChange(s1, s2, nowMillis = 1200L) // 600ms 内单字合批
        history.recordBeforeChange(s2, s3, nowMillis = 2500L) // 超出 600ms 新建一步
        assertEquals("ab", history.undo(s3)?.text)
        assertEquals("", history.undo(s2)?.text)
        assertEquals("ab", history.redo(s0)?.text)
        assertEquals("abc", history.redo(s2)?.text)
    }

    @Test
    fun emptyDraftDetectorAndWordCountMatchV322Rules() {
        assertTrue(MarkdownEditHelpers.isEffectivelyEmpty("", "", emptyList(), false, ""))
        assertTrue(MarkdownEditHelpers.isEffectivelyEmpty("  ", "<p><br></p>&nbsp;", emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isEffectivelyEmpty("标题", "", emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isEffectivelyEmpty("", "<p><img src=\"images/a.png\" /></p>", emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isEffectivelyEmpty("", "", listOf("灵感"), false, ""))
        assertFalse(MarkdownEditHelpers.isEffectivelyEmpty("", "", emptyList(), true, ""))
        assertFalse(MarkdownEditHelpers.isEffectivelyEmpty("", "", emptyList(), false, "masked"))

        assertEquals(6, MarkdownEditHelpers.countWords("素记", "<p>你好<strong>世界</strong></p>", isPlain = true))
        assertEquals(7, MarkdownEditHelpers.countWords("素记", "# 标题 正文", isPlain = false))
    }

    @Test
    fun todoFormatInsertsCleanCheckboxWithoutPlaceholderText() {
        val onBlank = MarkdownEditHelpers.applyFormat(TextFieldValue("", TextRange(0)), MarkdownFormatAction.TODO)
        assertEquals("- [ ] ", onBlank.text)
        assertEquals(TextRange(6), onBlank.selection)
        assertFalse(onBlank.text.contains("待办事项"))

        val afterLine = MarkdownEditHelpers.applyFormat(TextFieldValue("已有文字", TextRange(4)), MarkdownFormatAction.TODO)
        assertEquals("已有文字\n- [ ] ", afterLine.text)
        assertEquals(TextRange(afterLine.text.length), afterLine.selection)

        val toggledOff = MarkdownEditHelpers.applyFormat(TextFieldValue("- [ ] 任务", TextRange(8)), MarkdownFormatAction.TODO)
        assertEquals("任务", toggledOff.text)
    }

    @Test
    fun editorialImageProportionStickyViewportAndClipboardSniffWork() {
        // 横图 86%、方图 74%、竖屏长截图按 340dp 高等比收敛
        assertEquals(0.86f, computeEditorialAdaptiveFraction(16f / 9f, 320f), 0.001f)
        assertEquals(0.74f, computeEditorialAdaptiveFraction(1.0f, 320f), 0.001f)
        val portraitFrac = computeEditorialAdaptiveFraction(9f / 20f, 320f)
        assertTrue("portrait should stay centered in 0.42..0.66, got $portraitFrac", portraitFrac in 0.42f..0.66f)

        // 超长图滚到中间（imgTop=-600, height=2000, viewport 200..900）时顶栏吸顶、底角标吸底
        val stickyTop = computeStickyToolbarY(imageTop = -600f, imageHeight = 2000f, viewportTop = 200f, toolbarHeight = 80f, margin = 20f)
        assertEquals(820, stickyTop) // 200 + 20 - (-600) = 820，正好落在可视视口顶端 20px 处
        val stickyHandle = computeStickyHandleY(imageTop = -600f, imageHeight = 2000f, viewportBottom = 900f, handleSize = 60f, minTopY = 120f, margin = 20f)
        assertEquals(1420, stickyHandle) // 900 - 20 - 60 - (-600) = 1420，正好落在可视视口底端

        // 剪贴板图片文件头魔数识别（无 MIME 时仍精准识别 PNG / JPEG / WEBP）
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val webp = "RIFF1234WEBP".toByteArray()
        assertEquals("png", EditorMediaIo.sniffImageExtension(png, "application/octet-stream"))
        assertEquals("jpg", EditorMediaIo.sniffImageExtension(jpg, ""))
        assertEquals("webp", EditorMediaIo.sniffImageExtension(webp, ""))
        assertNull(EditorMediaIo.sniffImageExtension("hello world".toByteArray(), "text/plain"))

        // 长文中下段点击后键盘升起收缩视口（viewportHeight 900 -> 420），光标位于 760..800 时应自动滚到可见区上方
        val scrollTarget = computeCursorVisibleScrollTarget(
            cursorTop = 760f,
            cursorBottom = 800f,
            currentScroll = 0f,
            viewportHeight = 420f,
            maxScroll = 1800f,
            comfortMargin = 60f
        )
        assertEquals(440, scrollTarget)
        // 光标已在可见区内时返回 null 不抖动
        assertNull(computeCursorVisibleScrollTarget(200f, 240f, 0f, 420f, 1800f, 60f))

        // 本地图片宽高比预热路径提取：兼容普通路径、尖括号含空格路径与 HTML img，过滤网络图与 data URI
        val extracted = EditorImageAspectCache.extractLocalImageRefs(
            "![](images/n1/a.jpg)\n![](<images/n1/b c.png>)\n![](https://example.com/x.png)\n" +
                "<img data-floral-src=\"images/n1/d.webp\" src=\"data:image/png;base64,AA\" />"
        )
        assertEquals(listOf("images/n1/a.jpg", "images/n1/b c.png", "images/n1/d.webp"), extracted)
    }

    @Test
    fun editCursorMapsAccuratelyToPreviewBlockWithDuplicatesImagesAndTrailingBlanks() {
        val md = """
            # 第一章 总览

            - [ ] 重复待办项

            ![](<images/n1/tall screenshot.png>)

            - [ ] 重复待办项

            ```kotlin
            val alpha = 1
            val beta = 2
            ```

            最后一段较长正文第一句，第二句在这里，第三句收尾。

            
        """.trimIndent()
        val blocks = SujiMarkdownParser.parse(md, renderHtml = false)
        assertTrue("expected >= 6 top-level blocks, got ${blocks.size}", blocks.size >= 6)

        // 开头光标定位到第 0 块
        val head = locatePreviewBlockForCursor(md, blocks, 0)
        assertEquals(0, head.blockIndex)
        assertFalse(head.atEnd)

        // 两条完全相同的待办项：光标分别落在第一条与第二条，应映射到不同块索引
        val firstTodoPos = md.indexOf("重复待办项")
        val secondTodoPos = md.indexOf("重复待办项", startIndex = firstTodoPos + 5)
        val firstTodoAnchor = locatePreviewBlockForCursor(md, blocks, firstTodoPos + 2)
        val secondTodoAnchor = locatePreviewBlockForCursor(md, blocks, secondTodoPos + 2)
        assertTrue(secondTodoAnchor.blockIndex > firstTodoAnchor.blockIndex)

        // 光标落在代码块内时，映射到代码块并带块内比例
        val codePos = md.indexOf("val beta")
        val codeAnchor = locatePreviewBlockForCursor(md, blocks, codePos)
        assertTrue(blocks[codeAnchor.blockIndex] is com.suji.notes.ui.editor.MdBlock.CodeBlock)
        assertTrue(codeAnchor.intraFraction > 0.2f)

        // 光标落在文末空白行时，直接标记 atEnd 并滚至 maxScroll
        val endAnchor = locatePreviewBlockForCursor(md, blocks, md.length)
        assertTrue(endAnchor.atEnd)
        assertEquals(2400, computePreviewFocusScrollY(1800, 2100, endAnchor, viewportHeight = 1000, maxScroll = 2400))

        // 中段块落位到视口约 28% 黄金阅读区（1200 - 1000 * 0.28 = 920）
        val midAnchor = com.suji.notes.ui.editor.PreviewCursorAnchor(blockIndex = 3, intraFraction = 0f, atEnd = false)
        assertEquals(920, computePreviewFocusScrollY(1200, 1320, midAnchor, viewportHeight = 1000, maxScroll = 2400))
    }

    @Test
    fun editorRouteNavigationKeyStaysStableWhenUnsavedDraftMaterializes() {
        val draft = SujiRoute.Editor(noteId = "", draftKind = "markdown", sessionKey = 42L)
        val materialized = draft.copy(noteId = "note-uuid-001")
        val nextSession = SujiRoute.Editor(noteId = "note-uuid-002", sessionKey = 43L)

        // 草稿落盘原地回填 noteId 时，navigationKey 必须保持不变，杜绝根导航壳误清焦收起键盘
        assertTrue(draft.isUnsavedDraft)
        assertFalse(materialized.isUnsavedDraft)
        assertEquals(draft.navigationKey, materialized.navigationKey)
        assertNotEquals(draft.navigationKey, nextSession.navigationKey)
        assertNotEquals(draft.navigationKey, SujiRoute.Home.navigationKey)
    }

    @Test
    fun editorOverlayFlagsCloseAllAndBackStepResetTagEditingCleanly() {
        val flags = EditorOverlayFlags()
        flags.tagEditing = true
        assertTrue(flags.consumeBackStep())
        assertFalse(flags.tagEditing)
        assertFalse(flags.consumeBackStep())

        flags.tagEditing = true
        flags.moreMenu = true
        flags.closeAll()
        assertFalse(flags.tagEditing)
        assertFalse(flags.moreMenu)
    }

    @Test
    fun markdownParserTrimsIsolatedBreaksAroundInlineMediaWhileKeepingTextBreaks() {
        fun plainText(inlines: List<com.suji.notes.ui.editor.MdInline>): String =
            inlines.filterIsInstance<com.suji.notes.ui.editor.MdInline.TextRun>().joinToString("") { it.text }

        // 1. 图片后单换行紧接图注：无前导 \n
        val afterImg = SujiMarkdownParser.parse("![](images/n1/a.png)\n图注文字", renderHtml = false)
        assertEquals(2, afterImg.size)
        assertTrue(afterImg[0] is com.suji.notes.ui.editor.MdBlock.ImageBlock)
        assertEquals("图注文字", plainText((afterImg[1] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))

        // 2. 图片前后单换行被裁剪，正文内部单换行完整保留
        val mixed = SujiMarkdownParser.parse("上文\n![](images/n1/a.png)\n第一行\n第二行", renderHtml = false)
        assertEquals(3, mixed.size)
        assertEquals("上文", plainText((mixed[0] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))
        assertTrue(mixed[1] is com.suji.notes.ui.editor.MdBlock.ImageBlock)
        assertEquals("第一行\n第二行", plainText((mixed[2] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))

        // 3. HTML 缩放图片夹在段落中单换行无孤立 \n
        val htmlImg = SujiMarkdownParser.parse(
            "上文\n<img src=\"images/n1/a.png\" width=\"72%\" />\n下文",
            renderHtml = true
        )
        assertEquals(3, htmlImg.size)
        assertEquals("上文", plainText((htmlImg[0] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))
        assertEquals(72, (htmlImg[1] as com.suji.notes.ui.editor.MdBlock.ImageBlock).widthPercent)
        assertEquals("下文", plainText((htmlImg[2] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))

        // 4. HTML <audio> 直接 src 与 <source> 两种写法均无孤立 \n
        for (audioMd in listOf(
            "上文\n<audio src=\"audio/n1/1.webm\" controls></audio>\n下文",
            "上文\n<audio controls><source src=\"audio/n1/1.webm\" type=\"audio/webm\" /></audio>\n下文"
        )) {
            val parsedAudio = SujiMarkdownParser.parse(audioMd, renderHtml = true)
            assertEquals(3, parsedAudio.size)
            assertEquals("上文", plainText((parsedAudio[0] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))
            assertTrue(parsedAudio[1] is com.suji.notes.ui.editor.MdBlock.AudioBlock)
            assertEquals("下文", plainText((parsedAudio[2] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))
        }

        // 5. 连续两图单换行仅产出 2 个 ImageBlock
        val twoImgs = SujiMarkdownParser.parse("![](images/n1/a.png)\n![](images/n1/b.png)", renderHtml = false)
        assertEquals(2, twoImgs.size)
        assertTrue(twoImgs.all { it is com.suji.notes.ui.editor.MdBlock.ImageBlock })

        // 6. 紧随图片后的显式 <br /> 被保留（仅裁剪 1 个结构性 \n）
        val explicitBr = SujiMarkdownParser.parse("![](images/n1/a.png)\n<br />\n留空下文", renderHtml = true)
        assertEquals(2, explicitBr.size)
        assertTrue(explicitBr[0] is com.suji.notes.ui.editor.MdBlock.ImageBlock)
        val brTail = plainText((explicitBr[1] as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines)
        assertTrue("expected leading newline from explicit <br />, got '$brTail'", brTail.startsWith("\n"))
        assertTrue(brTail.endsWith("留空下文"))

        // 7. 待办列表项带图：裁剪前后孤立 \n
        val todoWithImg = SujiMarkdownParser.parse("- [ ] 待办任务\n  ![](images/n1/a.png)\n  补充说明", renderHtml = false)
        val entry = todoWithImg.single() as com.suji.notes.ui.editor.MdBlock.ListEntry
        assertEquals("待办任务", plainText(entry.inlines))
        assertEquals(1, entry.mediaBlocks.size)
        assertTrue(entry.mediaBlocks[0] is com.suji.notes.ui.editor.MdBlock.ImageBlock)
        assertEquals("补充说明", plainText((entry.children.single() as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))

        // 8. [!NOTE] 提示块行为保持不变
        val noteAlert = SujiMarkdownParser.parse("> [!NOTE]\n> 提示1\n> 提示2", renderHtml = false)
        val quote = noteAlert.single() as com.suji.notes.ui.editor.MdBlock.QuoteBlock
        assertEquals("NOTE", quote.alertType)
        assertEquals("提示1\n提示2", plainText((quote.children.single() as com.suji.notes.ui.editor.MdBlock.ParagraphBlock).inlines))
    }

    @Test
    fun centeredCursorGeometryAvoidsCoveringNarrowBangGlyph() {
        // 3.5x 密度下 1.5dp 光标宽 5.25px，居中在 cursorLeft=138f 时右缘 140.625f < 142f（! 竖干左沿）
        val geom = com.suji.notes.ui.editor.computeCenteredCursorGeometry(
            cursorLeft = 138f,
            cursorTop = 100f,
            cursorBottom = 180f,
            fontSizePx = 42f,
            strokeWidthPx = 5.25f,
            containerWidthPx = 900f
        )
        assertEquals(138f, geom.centerX, 0.001f)
        assertTrue(geom.centerX + 5.25f * 0.5f < 142f)
        // 垂直居中且不超过行高
        assertEquals(140f, (geom.top + geom.bottom) * 0.5f, 0.001f)
        assertTrue(geom.top > 100f && geom.bottom < 180f)

        // 左边界 cursorLeft=0f 夹紧至 halfW，防止左侧描边被裁切
        val edge = com.suji.notes.ui.editor.computeCenteredCursorGeometry(
            cursorLeft = 0f,
            cursorTop = 0f,
            cursorBottom = 60f,
            fontSizePx = 40f,
            strokeWidthPx = 5f,
            containerWidthPx = 500f
        )
        assertEquals(2.5f, edge.centerX, 0.001f)
    }

    @Test
    fun mediaInsertAfterBareTaskStaysInlineAndParserKeepsTaskCheckboxes() {
        val afterSpacedTodo = MarkdownEditHelpers.insertImageMarkdown(
            TextFieldValue("- [ ] ", TextRange(6)),
            "images/n1/a.png"
        )
        assertEquals("- [ ] ![](images/n1/a.png)\n", afterSpacedTodo.text)

        val afterCompactTodo = MarkdownEditHelpers.insertImageMarkdown(
            TextFieldValue("- [ ]", TextRange(5)),
            "images/n1/a.png"
        )
        assertEquals("- [ ] ![](images/n1/a.png)\n", afterCompactTodo.text)

        val afterQuotedTodo = MarkdownEditHelpers.insertImageMarkdown(
            TextFieldValue("> - [x] ", TextRange(8)),
            "images/n1/a.png"
        )
        assertEquals("> - [x] ![](images/n1/a.png)\n", afterQuotedTodo.text)

        val audioAfterTodo = MarkdownEditHelpers.insertAudioMarkdown(
            TextFieldValue("- [ ] ", TextRange(6)),
            "audio/n1/v.m4a",
            appendAtEnd = false
        )
        assertEquals("- [ ] <audio src=\"audio/n1/v.m4a\" controls></audio>\n", audioAfterTodo.text)

        val afterText = MarkdownEditHelpers.insertImageMarkdown(
            TextFieldValue("正文说明", TextRange(4)),
            "images/n1/a.png"
        )
        assertEquals("正文说明\n![](images/n1/a.png)\n", afterText.text)

        val cases = listOf(
            "- [ ] ![](images/n1/a.png)",
            "- [ ] \n![](images/n1/a.png)",
            "- [ ]\n![](images/n1/a.png)",
            "- [ ]\n\n![](images/n1/a.png)",
            "- [ ]![](images/n1/a.png)"
        )
        for (md in cases) {
            val blocks = SujiMarkdownParser.parse(md, renderHtml = false)
            val entry = blocks.firstOrNull() as? com.suji.notes.ui.editor.MdBlock.ListEntry
            assertNotNull("expected ListEntry for: $md", entry)
            assertTrue("expected isTask=true for: $md", entry!!.isTask)
            assertFalse(
                "unexpected literal [ ] for: $md",
                entry.inlines.any { it is com.suji.notes.ui.editor.MdInline.TextRun && it.text.contains("[ ]") }
            )
            val hasImage = entry.mediaBlocks.any { it is com.suji.notes.ui.editor.MdBlock.ImageBlock } ||
                blocks.drop(1).any { it is com.suji.notes.ui.editor.MdBlock.ImageBlock }
            assertTrue("expected image block for: $md", hasImage)
        }

        val twoTasks = "- [ ]\n![](images/n1/a.png)\n\n- [ ] 任务2"
        val parsedTwo = SujiMarkdownParser.parse(twoTasks, renderHtml = false)
            .filterIsInstance<com.suji.notes.ui.editor.MdBlock.ListEntry>()
        assertEquals(2, parsedTwo.size)
        assertEquals(0, parsedTwo[0].taskOrdinal)
        assertEquals(1, parsedTwo[1].taskOrdinal)
        val toggledSecond = SujiMarkdownParser.toggleTaskCheckbox(twoTasks, 1)
        assertTrue(toggledSecond.contains("- [ ]\n![](images/n1/a.png)"))
        assertTrue(toggledSecond.contains("- [x] 任务2"))
    }
}
