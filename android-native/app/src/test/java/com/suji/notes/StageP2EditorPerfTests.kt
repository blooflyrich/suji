package com.suji.notes

import com.suji.notes.core.MediaFileResolver
import com.suji.notes.core.Note
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.editor.EditorDraftPersistence
import com.suji.notes.ui.editor.EditorMediaIo
import com.suji.notes.ui.editor.InlineFormat
import com.suji.notes.ui.editor.InlineSpan
import com.suji.notes.ui.editor.LatexBitmapCache
import com.suji.notes.ui.editor.MarkdownEditHelpers
import com.suji.notes.ui.editor.MarkdownMathAndMutations
import com.suji.notes.ui.editor.MdBlock
import com.suji.notes.ui.editor.MdInline
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.editor.PlainBlockHistory
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.editor.SujiMarkdownParser
import com.suji.notes.ui.home.CoverMetaCache
import com.suji.notes.ui.state.LocalSaveStamp
import com.suji.notes.ui.state.patchMetadataFromSavedNote
import com.suji.notes.ui.state.shouldTriggerExternalReload
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files

class StageP2EditorPerfTests {

    @Test
    fun autoSaveDebounceIs450msAndPlainWordCountSkipsHtmlSerialization() {
        assertEquals(450L, EditorDraftPersistence.AUTO_SAVE_DEBOUNCE_MS)

        val blocks = listOf(
            PlainBlock.Text(id = "1", text = "你好 世界"),
            PlainBlock.Text(id = "2", text = "a<b&c"),
            PlainBlock.Image(id = "3", src = "images/n1/a.png"),
            PlainBlock.Divider(id = "4")
        )
        // 标题 2 字 + "你好世界" 4 字 + "a<b&c" 5 字（不被 HTML 实体 &lt;/&amp; 放大）
        assertEquals(11, MarkdownEditHelpers.countPlainBlockWords("素记", blocks))

        assertTrue(MarkdownEditHelpers.isPlainBlocksEffectivelyEmpty(" ", listOf(PlainBlock.Text(text = "  \n")), emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isPlainBlocksEffectivelyEmpty("", listOf(PlainBlock.Image(src = "images/a.png")), emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isPlainBlocksEffectivelyEmpty("", listOf(PlainBlock.Audio(src = "audio/a.m4a")), emptyList(), false, ""))
        assertFalse(MarkdownEditHelpers.isPlainBlocksEffectivelyEmpty("", listOf(PlainBlock.Text(text = "x")), emptyList(), false, ""))
    }

    @Test
    fun localSaveStampSuppressesSelfReloadWhilePreservingRemoteHotSync() {
        val prev = NoteMetadata(id = "n1", title = "标题", updatedAt = "2026-12-06T10:00:00Z", wordCount = 10, preview = "旧内容")
        val selfEcho = prev.copy(updatedAt = "2026-12-06T10:00:01Z", wordCount = 12, preview = "新内容")
        val stamp = LocalSaveStamp(updatedAt = "2026-12-06T10:00:01Z", wordCount = 12)

        // 自身保存回流（preview 与 wordCount 相对 prevMeta 变化，但命中 stamp）必须跳过热重载
        assertFalse(shouldTriggerExternalReload(selfEcho, prev, "2026-12-06T10:00:01Z", "标题", stamp))

        // 远端推送更新时间戳 -> 必须触发热同步
        val remoteNewer = selfEcho.copy(updatedAt = "2026-12-06T10:00:02Z", wordCount = 15, preview = "远端内容")
        assertTrue(shouldTriggerExternalReload(remoteNewer, selfEcho, "2026-12-06T10:00:01Z", "标题", stamp))

        // 同时间戳但字数或标题变化 -> 仍触发热同步
        assertTrue(shouldTriggerExternalReload(selfEcho.copy(wordCount = 13), selfEcho, "2026-12-06T10:00:01Z", "标题", stamp))
        assertTrue(shouldTriggerExternalReload(selfEcho.copy(title = "远端改标题"), selfEcho, "2026-12-06T10:00:01Z", "标题", stamp))
    }

    @Test
    fun patchMetadataFromSavedNoteUpdatesFieldsAndRejectsHugeDataUriCover() {
        val existing = NoteMetadata(id = "n1", title = "旧", fileName = "old.md", updatedAt = "2026-12-06T10:00:00Z")
        val hugeData = "data:image/png;base64," + "A".repeat(9000)
        val updated = Note(
            id = "n1",
            title = "新标题",
            fileName = "new.md",
            updatedAt = "2026-12-06T10:00:05Z",
            wordCount = 42,
            content = "![]($hugeData)\n\n![](images/n1/real.png)\n<audio src=\"audio/n1/a.m4a\"></audio>\n正文摘要",
            tags = listOf("待办")
        )
        val (patched, isLeading) = patchMetadataFromSavedNote(existing, updated)
        assertEquals("新标题", patched.title)
        assertEquals("new.md", patched.fileName)
        assertEquals(42, patched.wordCount)
        assertEquals("images/n1/real.png", patched.coverImage)
        assertTrue(patched.hasAudio)
        assertEquals(listOf("待办"), patched.tags)
        assertTrue(patched.preview.contains("正文摘要"))
        assertEquals(true, isLeading)

        val maskedNote = updated.copy(privacy = "masked")
        val (maskedPatched, maskedLeading) = patchMetadataFromSavedNote(existing, maskedNote)
        assertEquals("", maskedPatched.preview)
        assertNull(maskedLeading)
    }

    @Test
    fun plainBlockHistoryCoalescesWithin600msOnSameBlockOnly() {
        val history = PlainBlockHistory()
        val s0 = listOf(PlainBlock.Text(id = "a", text = ""), PlainBlock.Text(id = "b", text = ""))
        val s1 = listOf(PlainBlock.Text(id = "a", text = "h"), PlainBlock.Text(id = "b", text = ""))
        val s2 = listOf(PlainBlock.Text(id = "a", text = "hi"), PlainBlock.Text(id = "b", text = ""))
        val s3 = listOf(PlainBlock.Text(id = "a", text = "hi"), PlainBlock.Text(id = "b", text = "x"))
        val s4 = listOf(PlainBlock.Text(id = "a", text = "hi!"), PlainBlock.Text(id = "b", text = "x"))

        history.pushSnapshot(s0, editedBlockId = "a", lengthDelta = 1, nowMillis = 1000L)
        history.pushSnapshot(s1, editedBlockId = "a", lengthDelta = 1, nowMillis = 1300L) // 同块 300ms 内合批
        history.pushSnapshot(s2, editedBlockId = "b", lengthDelta = 1, nowMillis = 1400L) // 换块不合批
        history.pushSnapshot(s3, editedBlockId = "a", lengthDelta = 1, nowMillis = 2500L) // 超 600ms 不合批

        assertEquals(s3, history.undo(s4))
        assertEquals(s2, history.undo(s3))
        assertEquals(s0, history.undo(s2))
        assertNull(history.undo(s0))
    }

    @Test
    fun plainHtmlCodecUsesFastPathsAndPreservesUnchangedSpanReference() {
        val clean = "普通中文文本 123"
        assertSame(clean, PlainHtmlCodec.sanitizeHtml(clean))
        assertSame(clean, PlainHtmlCodec.escapeHtml(clean))
        assertSame(clean, PlainHtmlCodec.escapeAttr(clean))
        assertSame(clean, PlainHtmlCodec.decodeEntities(clean))

        assertEquals("a&amp;b&lt;c&gt;d", PlainHtmlCodec.escapeHtml("a&b<c>d"))
        assertEquals("a&quot;b&amp;c", PlainHtmlCodec.escapeAttr("a\"b&c"))
        assertEquals("ok", PlainHtmlCodec.sanitizeHtml("<script>alert(1)</script><svg><path/></svg>ok<iframe src=x></iframe>"))

        val spans = listOf(InlineSpan(0, 2, InlineFormat.BOLD))
        val unchanged = PlainHtmlCodec.adjustSpansForTextChange("你好世界", "你好世界！", spans)
        assertSame(spans, unchanged)

        val shiftedAtStart = PlainHtmlCodec.adjustSpansForTextChange("你好世界", "啊你好世界", spans)
        assertEquals(listOf(InlineSpan(0, 3, InlineFormat.BOLD)), shiftedAtStart)

        val tailSpans = listOf(InlineSpan(2, 4, InlineFormat.ITALIC))
        val shiftedTail = PlainHtmlCodec.adjustSpansForTextChange("你好世界", "啊你好世界", tailSpans)
        assertEquals(listOf(InlineSpan(3, 5, InlineFormat.ITALIC)), shiftedTail)
    }

    @Test
    fun markdownFastPathsAndStaticRegexesPreserveMathCalloutsAndMutations() {
        val noMath = SujiMarkdownParser.parse("# 标题\n\n> [!TIP]\n> 提示正文\n\n- [ ] 任务一")
        assertTrue(noMath.any { it is MdBlock.QuoteBlock && it.alertType == "TIP" })

        val withMath = SujiMarkdownParser.parse("行内 \$a_1 + b_2\$ 与 \$100 and \$200\n\n\$\$\nE=mc^2\n\$\$")
        val para = withMath.first { it is MdBlock.ParagraphBlock } as MdBlock.ParagraphBlock
        assertEquals(1, para.inlines.count { it is MdInline.InlineMath && it.latex == "a_1 + b_2" })
        assertTrue(withMath.any { it is MdBlock.MathBlock && it.latex == "E=mc^2" })

        val toggled = SujiMarkdownParser.toggleTaskCheckbox("- [ ] a\n> - [ ] b", 1)
        assertEquals("- [ ] a\n> - [x] b", toggled)

        val resized = SujiMarkdownParser.updateImageWidth("![alt](images/n1/a%20b.png)", "images/n1/a b.png", 0, 60)
        assertTrue(resized.contains("width=\"60%\""))
    }

    @Test
    fun optimisticPreviewBlockPatchUpdatesImageWidthAndTaskWithoutTouchingSiblings() {
        val md = """
            # 标题

            ![](images/n1/a%20b.png)

            - [ ] 待办项
              ![](images/n1/nested.png)

            > ![](images/n1/quoted.png)
        """.trimIndent()
        val blocks = SujiMarkdownParser.parse(md)
        val patchedTop = MarkdownMathAndMutations.patchImageBlockWidth(blocks, "images/n1/a b.png", 0, 52)
        assertEquals(52, (patchedTop[1] as MdBlock.ImageBlock).widthPercent)
        assertSame(blocks[0], patchedTop[0])
        assertSame(blocks[2], patchedTop[2])
        assertSame(blocks[3], patchedTop[3])

        val patchedNested = MarkdownMathAndMutations.patchImageBlockWidth(patchedTop, "images/n1/nested.png", 0, 40)
        val listEntry = patchedNested[2] as MdBlock.ListEntry
        assertEquals(40, (listEntry.mediaBlocks.single() as MdBlock.ImageBlock).widthPercent)
        assertSame(patchedTop[1], patchedNested[1])

        val patchedReset = MarkdownMathAndMutations.patchImageBlockWidth(patchedTop, "images/n1/a%20b.png", 0, null)
        assertNull((patchedReset[1] as MdBlock.ImageBlock).widthPercent)

        val patchedTask = MarkdownMathAndMutations.patchTaskBlockChecked(blocks, 0)
        assertTrue((patchedTask[2] as MdBlock.ListEntry).checked)
        assertSame(blocks[0], patchedTask[0])
    }

    @Test
    fun latexDimensionClampAndBoundedStreamReadGuardMemory() {
        assertEquals(Triple(300, 120, 1f), LatexBitmapCache.clampBitmapDimensions(300, 120))
        val (cw, ch, scale) = LatexBitmapCache.clampBitmapDimensions(8192, 2048)
        assertEquals(4096, cw)
        assertEquals(1024, ch)
        assertEquals(0.5f, scale, 0.001f)

        val exact = EditorMediaIo.readStreamBounded(ByteArrayInputStream(ByteArray(1024)), 1024)
        assertNotNull(exact)
        assertEquals(1024, exact!!.size)

        var bytesRead = 0
        val hugeStream = object : InputStream() {
            override fun read(): Int { bytesRead++; return 1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { bytesRead += len; return len }
        }
        assertNull(EditorMediaIo.readStreamBounded(hugeStream, 2048))
        assertTrue("bounded read should stop immediately after maxBytes+1, read=$bytesRead", bytesRead <= 2049)
    }

    @Test
    fun coverMetaCacheOverwritesByNoteIdAndMediaResolverSkipsMissingFiles() {
        CoverMetaCache.clearForTest()
        val noteV1 = NoteMetadata(id = "n1", updatedAt = "t1", coverImage = "images/n1/a.png", preview = "长文".repeat(30) + "[图片]")
        CoverMetaCache.putLeadingCoverFlag("n1", "t1", true)
        assertTrue(CoverMetaCache.isCoverAtLeadingPosition(noteV1))
        val noteV2 = noteV1.copy(updatedAt = "t2")
        assertFalse(CoverMetaCache.isCoverAtLeadingPosition(noteV2))
        CoverMetaCache.putLeadingCoverFlag("n1", "t2", false)
        assertFalse(CoverMetaCache.isCoverAtLeadingPosition(noteV2))

        val tmpDir = Files.createTempDirectory("suji-media-cache-test").toFile()
        try {
            val resolver = MediaFileResolver(dataDirProvider = { tmpDir.absolutePath }, maxEntries = 4)
            val rel = "images/noteA/pic.png"
            // 文件尚未同步到位时不得负缓存
            val missing = resolver.resolve(rel)
            assertFalse(missing.exists())

            val notesSubFile = File(tmpDir, "notes/$rel").apply { parentFile?.mkdirs(); writeText("png") }
            assertEquals(notesSubFile.absolutePath, resolver.resolve(rel).absolutePath)

            // 删除后失效缓存，重新解析回退至 direct 路径
            notesSubFile.delete()
            resolver.invalidateForNote("noteA")
            assertEquals(File(tmpDir, rel).absolutePath, resolver.resolve(rel).absolutePath)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun coverIsLeadingAuthoritativeSkipsDiskWarmAndDetectsTallPortrait() {
        CoverMetaCache.clearForTest()
        val json = Json { ignoreUnknownKeys = true }

        val parsedFalse = json.decodeFromString(
            NoteMetadata.serializer(),
            """{"id":"n1","coverImage":"images/n1/a.jpg","coverIsLeading":false,"preview":"[图片]"}"""
        )
        assertEquals(false, parsedFalse.coverIsLeading)
        assertFalse(CoverMetaCache.isCoverAtLeadingPosition(parsedFalse))

        val parsedTrue = json.decodeFromString(
            NoteMetadata.serializer(),
            """{"id":"n2","coverImage":"images/n2/a.jpg","coverIsLeading":true,"preview":"${"长文".repeat(30)}[图片]"}"""
        )
        assertEquals(true, parsedTrue.coverIsLeading)
        assertTrue(CoverMetaCache.isCoverAtLeadingPosition(parsedTrue))

        val parsedLegacy = json.decodeFromString(
            NoteMetadata.serializer(),
            """{"id":"n3","coverImage":"images/n3/a.jpg"}"""
        )
        assertNull(parsedLegacy.coverIsLeading)

        // warmLeadingCoverFlags 对 coverIsLeading != null 的条目不触发任何读盘且不影响结果
        CoverMetaCache.warmLeadingCoverFlags(listOf(parsedFalse, parsedTrue), "Z:/nonexistent-suji-dir")
        assertFalse(CoverMetaCache.isCoverAtLeadingPosition(parsedFalse))
        assertTrue(CoverMetaCache.isCoverAtLeadingPosition(parsedTrue))

        // 原始比例判定：9:20 竖屏截图识别为 tall portrait，4:3 与 1:1 不误判
        assertTrue(CoverMetaCache.isTallPortraitRatio(1080, 2400))
        assertFalse(CoverMetaCache.isTallPortraitRatio(1200, 900))
        assertFalse(CoverMetaCache.isTallPortraitRatio(1000, 1000))
        CoverMetaCache.putAspect("tall_key", 1080, 2400)
        CoverMetaCache.putAspect("wide_key", 1200, 900)
        assertTrue(CoverMetaCache.isTallPortrait("tall_key"))
        assertFalse(CoverMetaCache.isTallPortrait("wide_key"))

        // patchMetadataFromSavedNote 同步维护 coverIsLeading
        val (patchedLeading, flagLeading) = patchMetadataFromSavedNote(
            existing = NoteMetadata(id = "n4", title = "bug-12.7.1"),
            updated = Note(id = "n4", title = "bug-12.7.1", content = "- [ ] 空白预览图\n![](images/n4/shot.png)")
        )
        assertEquals(true, flagLeading)
        assertEquals(true, patchedLeading.coverIsLeading)

        val (patchedTrailing, flagTrailing) = patchMetadataFromSavedNote(
            existing = NoteMetadata(id = "n5", title = "bug-12.6.1"),
            updated = Note(
                id = "n5",
                title = "bug-12.6.1",
                content = "- [x] 这里有很多绝对超过三十个非空白字符的待办内容用来保证末尾附图不会被判定为首部封面图片\n![](images/n5/shot.png)"
            )
        )
        assertEquals(false, flagTrailing)
        assertEquals(false, patchedTrailing.coverIsLeading)
    }
}
