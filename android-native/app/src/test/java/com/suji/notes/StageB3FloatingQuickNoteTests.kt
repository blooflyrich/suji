package com.suji.notes

import android.app.UiModeManager
import android.content.res.Configuration
import com.suji.notes.core.Note
import com.suji.notes.core.PendingQuickNoteItem
import com.suji.notes.core.QuickNoteContentComposer
import com.suji.notes.core.QuickNoteIngestor
import com.suji.notes.core.QuickNoteQueueStore
import com.suji.notes.core.QuickNoteRepositoryAdapter
import com.suji.notes.core.SaveNoteRequest
import com.suji.notes.ui.editor.ImageToolbarLayoutSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StageB3FloatingQuickNoteTests {

    private class FakeQueueStore(initialItems: List<PendingQuickNoteItem>) : QuickNoteQueueStore {
        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val items = initialItems.toMutableList()
        var removeCalls = 0

        override fun peekPendingJson(): String =
            json.encodeToString(ListSerializer(PendingQuickNoteItem.serializer()), items)

        override fun removeProcessed(processedIds: Set<String>) {
            removeCalls++
            items.removeAll { it.id.isNotBlank() && it.id in processedIds }
        }
    }

    private class FakeRepoAdapter : QuickNoteRepositoryAdapter {
        var initResult: Result<Boolean> = Result.success(true)
        var defaultNoteKind: String = "markdown"
        val notes = LinkedHashMap<String, Note>()
        val getFailures = HashMap<String, Throwable>()
        val updateFailures = HashMap<String, Throwable>()
        var createFailure: Throwable? = null
        var syncTriggered = 0
        var nextIdSeq = 1

        override suspend fun ensureInitialized(): Result<Boolean> = initResult

        override suspend fun getDefaultNoteKind(): String = defaultNoteKind

        override suspend fun getNote(id: String): Result<Note> {
            getFailures[id]?.let { return Result.failure(it) }
            val found = notes[id] ?: return Result.failure(IllegalStateException("noteNotFound: Note $id was not found"))
            return Result.success(found)
        }

        override suspend fun createNote(request: SaveNoteRequest): Result<Note> {
            createFailure?.let { return Result.failure(it) }
            val id = "created-${nextIdSeq++}"
            val note = Note(
                id = id,
                title = request.title,
                fileName = "$id.md",
                category = request.category,
                createdAt = "2026-12-07T12:00:00Z",
                updatedAt = "2026-12-07T12:00:00Z",
                wordCount = request.content.length,
                content = request.content,
                kind = request.kind,
            )
            notes[id] = note
            return Result.success(note)
        }

        override suspend fun updateNote(id: String, request: SaveNoteRequest): Result<Note> {
            updateFailures[id]?.let { return Result.failure(it) }
            val existing = notes[id] ?: return Result.failure(IllegalStateException("noteNotFound: Note $id was not found"))
            val updated = existing.copy(
                title = request.title,
                content = request.content,
                category = request.category,
                kind = request.kind,
                updatedAt = "2026-12-07T12:05:00Z",
            )
            notes[id] = updated
            return Result.success(updated)
        }

        override suspend fun saveImageFromPath(noteId: String, filePath: String): Result<String> =
            Result.success("images/$noteId/${File(filePath).name}")

        override suspend fun saveAudioFromPath(noteId: String, filePath: String): Result<String> =
            Result.success("audio/$noteId/${File(filePath).name}")

        override suspend fun saveOriginalImage(name: String, bytes: ByteArray): Result<String> =
            Result.success("attachments/originals/$name")

        override suspend fun triggerSyncIfNeeded() {
            syncTriggered++
        }
    }

    private fun sampleNote(
        id: String = "n-1",
        title: String = "原标题",
        content: String = "原正文",
        kind: String = "markdown",
    ) = Note(
        id = id,
        title = title,
        fileName = "$id.md",
        category = "",
        createdAt = "2026-12-07T10:00:00Z",
        updatedAt = "2026-12-07T10:00:00Z",
        wordCount = content.length,
        content = content,
        kind = kind,
    )

    @Test
    fun quickNoteIngestorRetainsItemAndTempMediaOnUpdateFailureThenSucceedsOnRetry() = runTest {
        val tempDir = createTempDirCompat("suji_b3_ingestor")
        try {
            val imgFile = File(tempDir, "shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val store = FakeQueueStore(
                listOf(
                    PendingQuickNoteItem(
                        id = "q-1",
                        targetNoteId = "n-1",
                        updateMode = "replace",
                        title = "新标题",
                        text = "修改后正文",
                        imagePaths = listOf(imgFile.absolutePath),
                    )
                )
            )
            val repo = FakeRepoAdapter().apply {
                notes["n-1"] = sampleNote()
                updateFailures["n-1"] = IllegalStateException("disk full")
            }

            val first = QuickNoteIngestor.drainWithDependencies(store, repo)
            assertEquals(1, first.failedCount)
            assertEquals(0, first.processedCount)
            assertFalse(first.didIngest)
            assertEquals("disk full", first.lastError)
            assertEquals(1, store.items.size)
            assertTrue("failed update must preserve temp image", imgFile.exists())
            assertEquals(0, repo.syncTriggered)

            repo.updateFailures.clear()
            val retry = QuickNoteIngestor.drainWithDependencies(store, repo)
            assertEquals(0, retry.failedCount)
            assertEquals(1, retry.processedCount)
            assertTrue(retry.didIngest)
            assertTrue("retry success must drain queue", store.items.isEmpty())
            assertFalse("retry success must delete temp image", imgFile.exists())
            assertEquals(1, repo.syncTriggered)
            assertTrue(repo.notes["n-1"]!!.content.contains("修改后正文"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quickNoteIngestorHandlesPartialBatchFailureAndMissingTargetAndTransientGetError() = runTest {
        val store = FakeQueueStore(
            listOf(
                PendingQuickNoteItem(id = "q-fail-create", title = "新建失败项", text = "内容"),
                PendingQuickNoteItem(id = "q-missing", targetNoteId = "deleted-id", updateMode = "replace", text = "补字"),
                PendingQuickNoteItem(id = "q-transient", targetNoteId = "busy-id", updateMode = "replace", text = "待重试"),
                PendingQuickNoteItem(id = "q-ok", targetNoteId = "ok-id", updateMode = "append", text = "追加一行"),
                PendingQuickNoteItem(id = "q-open", targetNoteId = "ok-id", updateMode = "open", openEditor = true),
            )
        )
        val repo = FakeRepoAdapter().apply {
            createFailure = IllegalStateException("create io error")
            notes["ok-id"] = sampleNote(id = "ok-id", content = "初始")
            getFailures["busy-id"] = IllegalStateException("database locked")
        }

        val res = QuickNoteIngestor.drainWithDependencies(store, repo)
        assertEquals(2, res.failedCount)
        assertEquals(1, res.missingTargetCount)
        assertEquals(1, res.processedCount)
        assertTrue(res.didIngest)
        assertEquals("ok-id", res.openNoteId)
        assertEquals(listOf("q-fail-create", "q-transient"), store.items.map { it.id })
        assertTrue(repo.notes["ok-id"]!!.content.contains("初始\n\n追加一行"))

        val emptyStore = FakeQueueStore(listOf(PendingQuickNoteItem(id = "q-empty", openEditor = true)))
        val emptyRes = QuickNoteIngestor.drainWithDependencies(emptyStore, repo)
        assertTrue(emptyRes.openNewDraft)
        assertTrue(emptyRes.isFreshDraft)
        assertTrue(emptyStore.items.isEmpty())

        val initFailStore = FakeQueueStore(listOf(PendingQuickNoteItem(id = "q-hold", text = "不丢稿")))
        repo.initResult = Result.failure(IllegalStateException("init blocked"))
        val initFailRes = QuickNoteIngestor.drainWithDependencies(initFailStore, repo)
        assertEquals(1, initFailRes.failedCount)
        assertEquals(1, initFailStore.items.size)
    }

    @Test
    fun floatingLocalNoteReaderFindsIdDotMdInRootAndCategoriesAndParsesMedia() {
        val root = createTempDirCompat("suji_b3_reader")
        try {
            val rootExact = File(root, "id-root.md").apply { writeText("root body") }
            val catDir = File(root, "工作${File.separator}周报").apply { mkdirs() }
            val catExact = File(catDir, "id-cat.md").apply { writeText("cat body") }
            val slugFile = File(catDir, "id-slug_hello.md").apply { writeText("slug body") }

            val hitRoot = FloatingLocalNoteReader.findNoteFile(
                root,
                FloatingLocalNote("id-root", "", "", "", "", "markdown", ""),
            )
            assertEquals(rootExact.canonicalPath, hitRoot?.canonicalPath)

            val hitCatSlash = FloatingLocalNoteReader.findNoteFile(
                root,
                FloatingLocalNote("id-cat", "", "", "工作/周报", "", "markdown", ""),
            )
            assertEquals(catExact.canonicalPath, hitCatSlash?.canonicalPath)

            val hitSlug = FloatingLocalNoteReader.findNoteFile(
                root,
                FloatingLocalNote("id-slug", "", "", "工作\\周报", "", "markdown", ""),
            )
            assertEquals(slugFile.canonicalPath, hitSlug?.canonicalPath)

            val missing = FloatingLocalNoteReader.findNoteFile(
                root,
                FloatingLocalNote("missing", "", "", "", "", "markdown", ""),
            )
            assertNull(missing)

            val plainWithMedia = FloatingLocalNoteReader.parseRawNoteBody(
                rawInput = "\uFEFF<div>第一行 &amp; 第二</div><div><img src=\"images/a.png\" width=\"72%\" /></div><audio src=\"audio/a.m4a\" controls></audio>",
                kind = "plain",
                resolvedTitle = "权威标题",
            )
            assertTrue(plainWithMedia.hasEmbeddedMedia)
            assertEquals(2, plainWithMedia.mediaCount)
            assertEquals("权威标题", plainWithMedia.resolvedTitle)
            assertTrue(plainWithMedia.plainText.contains("第一行 & 第二"))
            assertTrue(plainWithMedia.plainText.contains("【图片1】"))
            assertTrue(plainWithMedia.plainText.contains("【录音1】"))
            assertEquals("<img src=\"images/a.png\" width=\"72%\" />", plainWithMedia.preservedMediaTags["【图片1】"])
            assertEquals("<audio src=\"audio/a.m4a\" controls></audio>", plainWithMedia.preservedMediaTags["【录音1】"])

            val restoredHtml = QuickNoteContentComposer.quickTextToPlainHtml(
                plainWithMedia.plainText.replace("第一行 & 第二", "已修改 <第一行>"),
                plainWithMedia.preservedMediaTags,
            )
            assertTrue(restoredHtml.contains("<div>已修改 &lt;第一行&gt;</div>"))
            assertTrue(restoredHtml.contains("<div><img src=\"images/a.png\" width=\"72%\" /></div>"))
            assertTrue(restoredHtml.contains("<div><audio src=\"audio/a.m4a\" controls></audio></div>"))

            val mdPureText = FloatingLocalNoteReader.parseRawNoteBody(
                rawInput = "\uFEFF# 纯文\n\n![](images/b.png)\n\n第二段",
                kind = "markdown",
            )
            assertTrue(mdPureText.hasEmbeddedMedia)
            assertEquals(1, mdPureText.mediaCount)
            assertEquals("# 纯文\n\n![](images/b.png)\n\n第二段", mdPureText.plainText)
            assertTrue(mdPureText.preservedMediaTags.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun floatingNoteFormatOpsPreservesCompositionViaMinimalIncrementalEdits() {
        fun applyToString(text: String, start: Int, end: Int, action: FloatingFormatAction): Pair<String, FloatingFormatEditOp> {
            val op = FloatingNoteFormatOps.computeEditOp(text, start, end, action)
            val next = StringBuilder(text).replace(op.replaceStart, op.replaceEnd, op.replacement).toString()
            return next to op
        }

        // 1. 待办：空行插入 / 行中换行 / 已有待办取消 / 多行选区
        val (todoEmpty, todoEmptyOp) = applyToString("", 0, 0, FloatingFormatAction.TODO)
        assertEquals("- [ ] ", todoEmpty)
        assertEquals(6, todoEmptyOp.newSelStart)

        val (todoMid, _) = applyToString("今天记录", 4, 4, FloatingFormatAction.TODO)
        assertEquals("今天记录\n- [ ] ", todoMid)

        val (todoToggleOff, _) = applyToString("- [ ] 买牛奶", 8, 8, FloatingFormatAction.TODO)
        assertEquals("买牛奶", todoToggleOff)

        val (todoMulti, _) = applyToString("甲\n乙", 0, 3, FloatingFormatAction.TODO)
        assertEquals("- [ ] 甲\n- [ ] 乙", todoMulti)

        // 2. 加粗 / 斜体：无选区光标居中，有选区包裹与二次点击反包裹
        val (boldCaret, boldCaretOp) = applyToString("abc", 1, 1, FloatingFormatAction.BOLD)
        assertEquals("a****bc", boldCaret)
        assertEquals(3, boldCaretOp.newSelStart)
        assertEquals(3, boldCaretOp.newSelEnd)

        val (boldWrap, boldWrapOp) = applyToString("hello world", 6, 11, FloatingFormatAction.BOLD)
        assertEquals("hello **world**", boldWrap)
        assertEquals(8, boldWrapOp.newSelStart)
        assertEquals(13, boldWrapOp.newSelEnd)

        val (boldUnwrap, _) = applyToString(boldWrap, boldWrapOp.newSelStart, boldWrapOp.newSelEnd, FloatingFormatAction.BOLD)
        assertEquals("hello world", boldUnwrap)

        val (italicWrap, _) = applyToString("斜体", 0, 2, FloatingFormatAction.ITALIC)
        assertEquals("*斜体*", italicWrap)

        // 3. 行首前缀（H / • / 1. / ❝）：仅在 lineStart 做增量插入，不改同行后段字符
        val (headingText, headingOp) = applyToString("第一行\n拼音组字中", 7, 7, FloatingFormatAction.HEADING)
        assertEquals("第一行\n## 拼音组字中", headingText)
        assertEquals(4, headingOp.replaceStart)
        assertEquals(4, headingOp.replaceEnd)

        val (ulText, _) = applyToString("条目", 2, 2, FloatingFormatAction.UL)
        assertEquals("- 条目", ulText)
        val (olText, _) = applyToString("条目", 2, 2, FloatingFormatAction.OL)
        assertEquals("1. 条目", olText)
        val (quoteText, _) = applyToString("引文", 2, 2, FloatingFormatAction.QUOTE)
        assertEquals("> 引文", quoteText)

        // 4. 代码与分割线
        val (inlineCode, inlineCodeOp) = applyToString("fn", 0, 2, FloatingFormatAction.CODE)
        assertEquals("`fn`", inlineCode)
        assertEquals(1, inlineCodeOp.newSelStart)
        assertEquals(3, inlineCodeOp.newSelEnd)

        val (blockCode, _) = applyToString("a\nb", 0, 3, FloatingFormatAction.CODE)
        assertEquals("```\na\nb\n```", blockCode)

        val (hrText, _) = applyToString("上文", 2, 2, FloatingFormatAction.HR)
        assertEquals("上文\n---\n", hrText)
    }

    @Test
    fun floatingQuickLauncherComputesCenteredValidFreeformBounds() {
        val portrait = FloatingQuickLauncher.computeCenteredFreeformBounds(screenW = 1080, screenH = 2400, density = 3f)
        assertTrue(portrait.left in 0 until portrait.right)
        assertTrue(portrait.right <= 1080)
        assertTrue(portrait.top in 0 until portrait.bottom)
        assertTrue(portrait.bottom <= 2400)
        assertEquals(1080 - portrait.right, portrait.left)
        assertNotNull(portrait)

        val landscape = FloatingQuickLauncher.computeCenteredFreeformBounds(screenW = 2400, screenH = 1080, density = 3f)
        assertTrue(landscape.right - landscape.left <= (520f * 3f).toInt())
        assertTrue(landscape.top in 0 until landscape.bottom)
        assertTrue(landscape.bottom <= 1080)

        val tiny = FloatingQuickLauncher.computeCenteredFreeformBounds(screenW = 320, screenH = 480, density = 1f)
        assertTrue(tiny.left >= 0 && tiny.right <= 320)
        assertTrue(tiny.top >= 0 && tiny.bottom <= 480)
    }

    @Test
    fun quickNoteIngestorPreservesOriginalMediaAndAppendsNewShotInReplaceMode() = runTest {
        val tempDir = createTempDirCompat("suji_b3_replace_media")
        try {
            val newShot = File(tempDir, "added.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val store = FakeQueueStore(
                listOf(
                    PendingQuickNoteItem(
                        id = "q-rep-1",
                        targetNoteId = "plain-1",
                        updateMode = "replace",
                        title = "改后标题",
                        text = "改后首段\n【图片1】\n末尾文字",
                        imagePaths = listOf(newShot.absolutePath),
                        preservedMediaTags = mapOf("【图片1】" to """<img src="images/plain-1/old.png" width="60%" />"""),
                    )
                )
            )
            val repo = FakeRepoAdapter().apply {
                notes["plain-1"] = sampleNote(
                    id = "plain-1",
                    content = """<div>原首段</div><div><img src="images/plain-1/old.png" width="60%" /></div>""",
                    kind = "plain",
                )
            }

            val res = QuickNoteIngestor.drainWithDependencies(store, repo)
            assertEquals(0, res.failedCount)
            assertTrue(res.didIngest)
            val savedContent = repo.notes["plain-1"]!!.content
            assertTrue(savedContent.contains("""<div>改后首段</div><div><img src="images/plain-1/old.png" width="60%" /></div><div>末尾文字</div>"""))
            assertTrue(savedContent.contains("""<img src="images/plain-1/added.png" alt="" />"""))
            assertTrue(savedContent.indexOf("末尾文字") < savedContent.indexOf("added.png"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolveSystemDarkModeHandlesConfigAndUiModeManagerWithoutGetSystemBug() {
        assertTrue(resolveSystemDarkMode(Configuration.UI_MODE_NIGHT_YES, UiModeManager.MODE_NIGHT_NO))
        assertTrue(resolveSystemDarkMode(Configuration.UI_MODE_NIGHT_NO, UiModeManager.MODE_NIGHT_YES))
        assertFalse(resolveSystemDarkMode(Configuration.UI_MODE_NIGHT_NO, UiModeManager.MODE_NIGHT_NO))
        assertFalse(resolveSystemDarkMode(Configuration.UI_MODE_NIGHT_UNDEFINED, null))
        assertTrue(resolveSystemDarkMode(Configuration.UI_MODE_NIGHT_YES, null))
    }

    @Test
    fun quickNoteIngestorFollowsDefaultNoteKindMarkdownForScreenshotAndTextAndAudio() = runTest {
        val tempDir = createTempDirCompat("suji_f1_md_quick")
        try {
            val shot1 = File(tempDir, "shot.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val shot2 = File(tempDir, "shot2.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val shotSpace = File(tempDir, "my shot (1).png").apply { writeBytes(byteArrayOf(10, 11)) }
            val rec = File(tempDir, "rec.m4a").apply { writeBytes(byteArrayOf(7, 8, 9)) }
            val store = FakeQueueStore(
                listOf(
                    PendingQuickNoteItem(id = "q-shot", imagePaths = listOf(shot1.absolutePath)),
                    PendingQuickNoteItem(
                        id = "q-text-shot",
                        text = "第一行\r\n第二行 #灵感",
                        imagePaths = listOf(shot2.absolutePath),
                    ),
                    PendingQuickNoteItem(id = "q-audio", audioPaths = listOf(rec.absolutePath)),
                    PendingQuickNoteItem(id = "q-space", imagePaths = listOf(shotSpace.absolutePath)),
                )
            )
            val repo = FakeRepoAdapter().apply { defaultNoteKind = "markdown" }

            val res = QuickNoteIngestor.drainWithDependencies(store, repo)
            assertEquals(0, res.failedCount)
            assertEquals(4, res.processedCount)
            assertTrue(store.items.isEmpty())

            val n1 = repo.notes["created-1"]!!
            assertEquals("markdown", n1.kind)
            assertTrue(n1.title.startsWith("灵感截屏 "))
            assertEquals("![](images/created-1/shot.jpg)", n1.content)
            assertFalse(n1.content.contains("<div>"))
            assertFalse(n1.content.contains("<img"))

            val n2 = repo.notes["created-2"]!!
            assertEquals("markdown", n2.kind)
            assertEquals("![](images/created-2/shot2.png)\n\n第一行\n第二行 #灵感", n2.content)

            val n3 = repo.notes["created-3"]!!
            assertEquals("markdown", n3.kind)
            assertTrue(n3.title.startsWith("语音速记 "))
            assertEquals("""<audio src="audio/created-3/rec.m4a" controls></audio>""", n3.content)

            val n4 = repo.notes["created-4"]!!
            assertEquals("markdown", n4.kind)
            assertEquals("![](<images/created-4/my shot (1).png>)", n4.content)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quickNoteIngestorRespectsDefaultNoteKindPlainWhenConfigured() = runTest {
        val tempDir = createTempDirCompat("suji_f1_plain_quick")
        try {
            val shot = File(tempDir, "shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val store = FakeQueueStore(
                listOf(
                    PendingQuickNoteItem(
                        id = "q-plain-shot",
                        text = "说明文字",
                        imagePaths = listOf(shot.absolutePath),
                    )
                )
            )
            val repo = FakeRepoAdapter().apply { defaultNoteKind = "plain" }

            val res = QuickNoteIngestor.drainWithDependencies(store, repo)
            assertEquals(0, res.failedCount)
            assertEquals(1, res.processedCount)
            val created = repo.notes["created-1"]!!
            assertEquals("plain", created.kind)
            assertTrue(created.content.contains("""<div><img src="images/created-1/shot.png" alt="" /></div>"""))
            assertTrue(created.content.contains("<div>说明文字</div>"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun imageToolbarLayoutSpecEnforcesZoomBoundsAndBalancedDeleteSection() {
        assertFalse(ImageToolbarLayoutSpec.canZoomOut(20))
        assertTrue(ImageToolbarLayoutSpec.canZoomOut(50))
        assertTrue(ImageToolbarLayoutSpec.canZoomOut(100))

        assertTrue(ImageToolbarLayoutSpec.canZoomIn(20))
        assertTrue(ImageToolbarLayoutSpec.canZoomIn(50))
        assertFalse(ImageToolbarLayoutSpec.canZoomIn(100))

        assertEquals("20%", ImageToolbarLayoutSpec.formatPercent(10))
        assertEquals("50%", ImageToolbarLayoutSpec.formatPercent(50))
        assertEquals("100%", ImageToolbarLayoutSpec.formatPercent(140))

        assertTrue(ImageToolbarLayoutSpec.showDeleteDivider(hasDelete = true))
        assertFalse(ImageToolbarLayoutSpec.showDeleteDivider(hasDelete = false))
        assertTrue(ImageToolbarLayoutSpec.endPaddingDp(hasDelete = true) >= ImageToolbarLayoutSpec.startPaddingDp())
    }

    @Test
    fun resolveLightStatusBarsFollowsAppThemeInFullscreenAndSystemInMultiWindow() {
        assertTrue(resolveLightStatusBars(isMultiWindow = false, systemDark = true, appIsDark = false))
        assertFalse(resolveLightStatusBars(isMultiWindow = false, systemDark = true, appIsDark = true))
        assertFalse(resolveLightStatusBars(isMultiWindow = false, systemDark = false, appIsDark = true))
        assertFalse(resolveLightStatusBars(isMultiWindow = true, systemDark = true, appIsDark = false))
        assertTrue(resolveLightStatusBars(isMultiWindow = true, systemDark = false, appIsDark = true))
    }

    private fun createTempDirCompat(prefix: String): File {
        val base = File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.nanoTime()}")
        base.mkdirs()
        return base
    }
}
