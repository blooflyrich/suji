package com.suji.notes

import com.suji.notes.core.AndroidOcrWorker
import com.suji.notes.core.AppConfig
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.NoteSearchHitV2
import com.suji.notes.core.OcrLineBox
import com.suji.notes.core.OcrLibrarySummary
import com.suji.notes.core.OcrModelManager
import com.suji.notes.core.OcrModelStatus
import com.suji.notes.core.OcrRecognizerEngine
import com.suji.notes.core.OcrSidecarV1
import com.suji.notes.core.OcrTextNormalizer
import com.suji.notes.core.OcrWorkerBackend
import com.suji.notes.core.OcrWorkerSnapshot
import com.suji.notes.core.PendingOcrImage
import com.suji.notes.core.RapidOcrCtcDecoder
import com.suji.notes.core.SearchNotesV2Request
import com.suji.notes.core.SujiAndroidOcrRecognizer
import com.suji.notes.ui.settings.OcrSettingsHintState
import com.suji.notes.ui.settings.resolveOcrSettingsHintState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.suji.notes.ui.state.HomeFilterEngine
import com.suji.notes.ui.state.HomeFilterQuery
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StageD2OcrAndSearchV2Tests {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun appConfigDefaultsAutoOcrEnabledTrueForLegacyJson() {
        val legacy = json.decodeFromString(
            AppConfig.serializer(),
            """{"locale":"zh-CN","globalShortcut":"Ctrl+Space"}"""
        )
        assertTrue(legacy.autoOcrEnabled)
    }

    @Test
    fun sidecarAndSearchV2ModelsMatchRustWireContract() {
        val rawSidecar = """
            {
              "schemaVersion": 1,
              "kind": "ocr",
              "mediaSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "status": "ok",
              "engine": "winrt-ocr",
              "language": "zh-Hans",
              "updatedAtMs": 1765540000000,
              "deviceId": "dev-pc",
              "text": "发票报销 328 元",
              "lines": [{"text":"发票报销 328 元","bbox":[0.1,0.2,0.5,0.05]}]
            }
        """.trimIndent()
        val sidecar = json.decodeFromString(OcrSidecarV1.serializer(), rawSidecar)
        assertTrue(sidecar.hasText)
        assertEquals(1, sidecar.lines.size)

        val hit = json.decodeFromString(
            NoteSearchHitV2.serializer(),
            """{"id":"n1","snippet":"[图中文字] 发票报销 328 元","score":42,"matchedSources":["ocr"],"matchedMediaPath":"/attachments/abc.png"}"""
        )
        assertTrue(hit.isOcrMatched)
        assertEquals("/attachments/abc.png", hit.matchedMediaPath)

        val reqJson = json.encodeToString(
            SearchNotesV2Request.serializer(),
            SearchNotesV2Request(query = "发票 has:ocr", scope = "public")
        )
        assertTrue(reqJson.contains("\"query\":\"发票 has:ocr\""))
        assertTrue(reqJson.contains("\"scope\":\"public\""))

        val pending = json.decodeFromString(
            PendingOcrImage.serializer(),
            """{"mediaRef":"/attachments/x.png","absPath":"/data/x.png","mediaSha256":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","noteIds":["n1","n2"]}"""
        )
        assertEquals(listOf("n1", "n2"), pending.noteIds)
    }

    @Test
    fun normalizerStripsCjkSpacesAndMarksEmptySentinel() {
        assertEquals(
            "发票报销金额 328 元",
            OcrTextNormalizer.normalizeLine("发 票 报 销 金 额 328 元")
        )
        assertEquals(
            "React 19 性能优化",
            OcrTextNormalizer.normalizeLine("React 19 性 能 优 化")
        )

        val empty = OcrTextNormalizer.buildSidecar(
            mediaSha256 = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
            deviceId = "dev-and",
            lines = listOf(OcrLineBox("   "))
        )
        assertEquals("empty", empty.status)
        assertFalse(empty.hasText)

        val ok = OcrTextNormalizer.buildSidecar(
            mediaSha256 = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
            deviceId = "dev-and",
            lines = listOf(OcrLineBox("收 据 凭 证"))
        )
        assertEquals("ok", ok.status)
        assertTrue(ok.hasText)
        assertEquals("收据凭证", ok.text)
    }

    @Test
    fun searchV2OcrMatchesPublicNotesAndBlocksMaskedOcrLeak() {
        val publicOcr = NoteMetadata(
            id = "p1",
            title = "报销单据",
            preview = "截图留档",
            privacy = ""
        )
        val maskedSecret = NoteMetadata(
            id = "m1",
            title = "密码备忘",
            preview = "私密内容",
            privacy = "masked"
        )
        val hits = mapOf(
            "p1" to NoteSearchHitV2(
                id = "p1",
                snippet = "[图中文字] 顺丰快递单号 SF123456",
                score = 55,
                matchedSources = listOf("ocr"),
                matchedMediaPath = "/attachments/sf.png"
            ),
            "m1" to NoteSearchHitV2(
                id = "m1",
                snippet = "SECRET_OCR_LEAK",
                score = 99,
                matchedSources = listOf("ocr")
            )
        )

        val derived = HomeFilterEngine.compute(
            allNotes = listOf(publicOcr, maskedSecret),
            inVaultView = false,
            vaultUnlocked = false,
            filter = HomeFilterQuery(searchQuery = "SF123456 has:ocr", searchHits = hits)
        )
        assertEquals(listOf("p1"), derived.visibleNotes.map { it.id })

        val (pubSnippet, pubOcrBadge) = HomeFilterEngine.resolveCardSearchPresentation(publicOcr, hits["p1"])
        assertEquals("[图中文字] 顺丰快递单号 SF123456", pubSnippet)
        assertTrue(pubOcrBadge)

        val (maskedSnippet, maskedOcrBadge) = HomeFilterEngine.resolveCardSearchPresentation(maskedSecret, hits["m1"])
        assertNull(maskedSnippet)
        assertFalse(maskedOcrBadge)
    }

    @Test
    fun rapidOcrCtcDecoderMatchesRustBlankAndSpaceInsertionAndGreedyCollapse() {
        val charset = RapidOcrCtcDecoder.buildCharset("素\n记\n!\n")
        assertEquals(listOf("blank", "素", "记", "!", " "), charset)

        val numClasses = charset.size
        // Time steps: [素, 素, blank, 记, ' ', !] -> "素记 !"
        val logits = FloatArray(6 * numClasses) { -10f }
        val targets = intArrayOf(1, 1, 0, 2, 4, 3)
        for (t in targets.indices) {
            logits[t * numClasses + targets[t]] = 0.9f
        }
        val buf = ByteBuffer.allocateDirect(logits.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buf.put(logits)
        buf.rewind()

        val decoded = RapidOcrCtcDecoder.greedyDecodeBatch(buf, batchN = 1, seqLen = 6, numClasses = numClasses, charset = charset)
        assertEquals(1, decoded.size)
        assertEquals("素记 !", decoded[0].first)
        assertTrue(decoded[0].second > 0.85f)
    }

    @Test
    fun ocrModelManagerDetectsInstalledModelsVerifiesSha256AndDeletesCleanly() {
        val tempDir = Files.createTempDirectory("suji-ocr-model-test").toFile()
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val manager = OcrModelManager(tempDir, scope) { OcrModelManager.DEFAULT_MANIFEST }
            assertEquals(OcrModelStatus.NOT_INSTALLED, manager.state.value.status)
            assertNull(manager.resolveInstalledModels())

            val detFile = File(tempDir, "ch_PP-OCRv5_det_mobile.onnx").apply { writeText("det-bytes") }
            val recFile = File(tempDir, "ch_PP-OCRv5_rec_mobile.onnx").apply { writeText("rec-bytes") }
            val installed = manager.refreshState()
            assertEquals(OcrModelStatus.READY, installed.status)
            val expectedBytes = detFile.length() + recFile.length()
            assertEquals(expectedBytes, installed.installedBytes)
            assertFalse(OcrModelManager.verifyFileSha256(detFile, OcrModelManager.DEFAULT_MANIFEST.models[0].sha256))

            val freed = runBlocking { manager.deleteModels() }
            assertEquals(expectedBytes, freed)
            assertEquals(OcrModelStatus.NOT_INSTALLED, manager.state.value.status)
            assertNull(manager.resolveInstalledModels())

            val summary = json.decodeFromString(
                OcrLibrarySummary.serializer(),
                """{"totalImages":10,"completedImages":8,"pendingImages":2,"legacyEngineImages":3}"""
            )
            assertEquals(3, summary.legacyEngineImages)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ocrWorkerPendingCountDecrementsOnSuccessAndFailureAndClosesSessionsWhenIdle() = runBlocking {
        withWorkerHarness(itemDelayMs = 10L) { h ->
            val okFile = h.createImageFile("ok.png", "ok-bytes")
            val failFile = h.createImageFile("fail.png", "fail-bytes")
            val missingFile = File(h.tempDir, "missing.png")

            val shaOk = OcrTextNormalizer.computeFileSha256(okFile)
            val shaFail = OcrTextNormalizer.computeFileSha256(failFile)
            val shaMissing = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"

            h.backend.pendingQueue.addAll(
                listOf(
                    PendingOcrImage("/attachments/ok.png", okFile.absolutePath, shaOk),
                    PendingOcrImage("/attachments/fail.png", failFile.absolutePath, shaFail),
                    PendingOcrImage("/attachments/missing.png", missingFile.absolutePath, shaMissing)
                )
            )
            h.recognizerHandler = { _, sha, _ ->
                if (sha == shaFail) {
                    Result.failure(IllegalStateException("mock inference failure"))
                } else {
                    Result.success(OcrTextNormalizer.buildSidecar(sha, "dev-test", listOf(OcrLineBox("测试识别"))))
                }
            }

            val observedPending = CopyOnWriteArrayList<Int>()
            val collectJob = launch(Dispatchers.Unconfined) {
                h.worker.status.collect { observedPending.add(it.pendingCount) }
            }
            try {
                h.worker.scheduleScan(initialDelayMs = 0L)
                withTimeout(5_000L) {
                    h.worker.status.first { !it.running && h.closeSessionsCount.get() == 1 }
                }

                assertTrue("应包含 3->2->1->0 递减序列: $observedPending", observedPending.containsAll(listOf(3, 2, 1, 0)))
                val finalSnap = h.worker.status.value
                assertFalse(finalSnap.running)
                assertEquals(0, finalSnap.pendingCount)
                assertEquals(1, finalSnap.sessionProcessed)
                assertEquals(1, h.closeSessionsCount.get())
            } finally {
                collectJob.cancel()
            }
        }
    }

    @Test
    fun ocrWorkerLegacyReprocessDecrementsLegacyCountPerItemAndCalibratesOnFinish() = runBlocking {
        withWorkerHarness(itemDelayMs = 10L) { h ->
            val f1 = h.createImageFile("l1.png", "legacy-1")
            val f2 = h.createImageFile("l2.png", "legacy-2")
            val f3 = h.createImageFile("l3.png", "legacy-3")
            val sha1 = OcrTextNormalizer.computeFileSha256(f1)
            val sha2 = OcrTextNormalizer.computeFileSha256(f2)
            val sha3 = OcrTextNormalizer.computeFileSha256(f3)

            h.backend.summaryLegacyCount.set(3)
            h.backend.legacyQueue.addAll(
                listOf(
                    PendingOcrImage("/attachments/l1.png", f1.absolutePath, sha1),
                    PendingOcrImage("/attachments/l2.png", f2.absolutePath, sha2),
                    PendingOcrImage("/attachments/l3.png", f3.absolutePath, sha3)
                )
            )
            h.recognizerHandler = { _, sha, _ ->
                if (sha == sha2) {
                    Result.failure(IllegalStateException("legacy fail"))
                } else {
                    Result.success(OcrTextNormalizer.buildSidecar(sha, "dev-test", listOf(OcrLineBox("重识文本"))))
                }
            }

            h.worker.refreshLegacyCount()
            withTimeout(5_000L) {
                h.worker.status.first { it.legacyCount == 3 }
            }

            val observedLegacy = CopyOnWriteArrayList<Int>()
            val observedPending = CopyOnWriteArrayList<Int>()
            val collectJob = launch(Dispatchers.Unconfined) {
                h.worker.status.collect {
                    observedLegacy.add(it.legacyCount)
                    observedPending.add(it.pendingCount)
                }
            }
            try {
                h.backend.summaryLegacyCount.set(1)
                h.worker.reprocessLegacyImages()
                withTimeout(5_000L) {
                    h.worker.status.first { !it.reprocessingLegacy && !it.running && h.closeSessionsCount.get() == 1 }
                }
                withTimeout(5_000L) {
                    h.worker.status.first { it.legacyCount == 1 }
                }

                assertTrue("重识模式 pendingCount 应保持为 0: $observedPending", observedPending.all { it == 0 })
                assertTrue("legacyCount 应实时递减 3->2->1->0: $observedLegacy", observedLegacy.containsAll(listOf(3, 2, 1, 0)))
                val finalSnap = h.worker.status.value
                assertFalse(finalSnap.running)
                assertFalse(finalSnap.reprocessingLegacy)
                assertEquals(0, finalSnap.pendingCount)
                assertEquals(1, finalSnap.legacyCount)
                assertEquals(2, finalSnap.sessionProcessed)
                assertEquals(1, h.closeSessionsCount.get())
            } finally {
                collectJob.cancel()
            }
        }
    }

    @Test
    fun ocrWorkerCancelAndRestartTokenPreventsOldFinallyFromClearingNewJobState() = runBlocking {
        withWorkerHarness(itemDelayMs = 0L) { h ->
            val pendingFile1 = h.createImageFile("p1.png", "p1")
            val pendingFile2 = h.createImageFile("p2.png", "p2")
            val legacyFile = h.createImageFile("leg.png", "leg")
            val shaP1 = OcrTextNormalizer.computeFileSha256(pendingFile1)
            val shaP2 = OcrTextNormalizer.computeFileSha256(pendingFile2)
            val shaLeg = OcrTextNormalizer.computeFileSha256(legacyFile)

            h.backend.pendingQueue.addAll(
                listOf(
                    PendingOcrImage("/attachments/p1.png", pendingFile1.absolutePath, shaP1),
                    PendingOcrImage("/attachments/p2.png", pendingFile2.absolutePath, shaP2)
                )
            )
            h.backend.legacyQueue.add(PendingOcrImage("/attachments/leg.png", legacyFile.absolutePath, shaLeg))
            h.backend.summaryLegacyCount.set(1)

            val job1Entered = CountDownLatch(1)
            val job1Release = CountDownLatch(1)
            val job2Entered = CountDownLatch(1)
            val job2Release = CountDownLatch(1)

            h.recognizerHandler = { _, sha, _ ->
                if (sha == shaP1) {
                    job1Entered.countDown()
                    job1Release.await(5, TimeUnit.SECONDS)
                } else if (sha == shaLeg) {
                    job2Entered.countDown()
                    job2Release.await(5, TimeUnit.SECONDS)
                }
                Result.success(OcrTextNormalizer.buildSidecar(sha, "dev-test", listOf(OcrLineBox("token-ok"))))
            }

            h.worker.scheduleScan(initialDelayMs = 0L)
            assertTrue(job1Entered.await(5, TimeUnit.SECONDS))
            assertTrue(h.worker.status.value.running)
            assertEquals(2, h.worker.status.value.pendingCount)

            h.worker.reprocessLegacyImages()
            assertTrue(h.worker.status.value.reprocessingLegacy)

            job1Release.countDown()
            assertTrue("旧任务 finally 完成后新任务应启动", job2Entered.await(5, TimeUnit.SECONDS))

            val midSnap = h.worker.status.value
            assertTrue("旧任务 finally 不得误清新任务的 running", midSnap.running)
            assertTrue("旧任务 finally 不得误清新任务的 reprocessingLegacy", midSnap.reprocessingLegacy)
            assertEquals(0, midSnap.pendingCount)
            assertEquals("旧任务被新任务接管时不应释放会话", 0, h.closeSessionsCount.get())

            h.backend.summaryLegacyCount.set(0)
            job2Release.countDown()
            withTimeout(5_000L) {
                h.worker.status.first { !it.running && !it.reprocessingLegacy && h.closeSessionsCount.get() == 1 }
            }
        }
    }

    @Test
    fun ocrWorkerSkipsCloseSessionsWhenLightboxOnDemandIsActive() = runBlocking {
        withWorkerHarness(itemDelayMs = 0L) { h ->
            val bgFile = h.createImageFile("bg.png", "bg-bytes")
            val lightboxFile = h.createImageFile("lightbox.png", "lb-bytes")
            val shaBg = OcrTextNormalizer.computeFileSha256(bgFile)
            val shaLb = OcrTextNormalizer.computeFileSha256(lightboxFile)

            h.backend.pendingQueue.add(PendingOcrImage("/attachments/bg.png", bgFile.absolutePath, shaBg))
            h.backend.mediaFiles[lightboxFile.absolutePath] = lightboxFile

            val bgEntered = CountDownLatch(1)
            val bgRelease = CountDownLatch(1)
            val closeCountSeenByLightbox = AtomicInteger(-1)

            h.recognizerHandler = { _, sha, _ ->
                if (sha == shaBg) {
                    bgEntered.countDown()
                    bgRelease.await(5, TimeUnit.SECONDS)
                } else if (sha == shaLb) {
                    closeCountSeenByLightbox.set(h.closeSessionsCount.get())
                }
                Result.success(OcrTextNormalizer.buildSidecar(sha, "dev-test", listOf(OcrLineBox("灯箱并发"))))
            }

            h.worker.scheduleScan(initialDelayMs = 0L)
            assertTrue(bgEntered.await(5, TimeUnit.SECONDS))

            val lightboxDeferred = async(Dispatchers.IO) {
                h.worker.recognizeImage(lightboxFile.absolutePath, force = true)
            }
            withTimeout(5_000L) {
                while (h.worker.activeOnDemandInFlight != 1) {
                    delay(5L)
                }
            }
            delay(20L)

            bgRelease.countDown()
            val lbRes = lightboxDeferred.await()
            assertTrue(lbRes.isSuccess)
            assertEquals("灯箱在途阻塞期间后台结束不得 closeSessions", 0, closeCountSeenByLightbox.get())
            assertEquals(0, h.closeSessionsCount.get())
            assertEquals(0, h.worker.activeOnDemandInFlight)
        }
    }

    @Test
    fun ocrSettingsHintStateAndMobileMemoryConstants() {
        assertEquals(
            OcrSettingsHintState.ReprocessingLegacy(7),
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = true, pendingCount = 0, reprocessingLegacy = true, legacyCount = 7)
            )
        )
        assertEquals(
            OcrSettingsHintState.ReprocessingLegacy(7),
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = false, pendingCount = 0, reprocessingLegacy = true, legacyCount = 7)
            )
        )
        assertEquals(
            OcrSettingsHintState.ReprocessingQueueing,
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = true, pendingCount = 0, reprocessingLegacy = true, legacyCount = 0)
            )
        )
        assertEquals(
            OcrSettingsHintState.AutoHint,
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = true, pendingCount = 0, reprocessingLegacy = false, legacyCount = 0)
            )
        )
        assertEquals(
            OcrSettingsHintState.RunningPending(4),
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = true, pendingCount = 4, reprocessingLegacy = false, legacyCount = 0)
            )
        )
        assertEquals(
            OcrSettingsHintState.AutoHint,
            resolveOcrSettingsHintState(
                OcrWorkerSnapshot(running = false, pendingCount = 0, reprocessingLegacy = false, legacyCount = 5)
            )
        )

        assertEquals(960, SujiAndroidOcrRecognizer.DET_LIMIT_SIDE_LEN)
        assertEquals(2, SujiAndroidOcrRecognizer.REC_BATCH_SIZE)
        assertEquals(1280, SujiAndroidOcrRecognizer.MAX_WIDTH_PX)
        assertEquals(8_000_000L, SujiAndroidOcrRecognizer.MAX_PIXELS)
    }

    private class FakeOcrWorkerBackend : OcrWorkerBackend {
        val pendingQueue = mutableListOf<PendingOcrImage>()
        val legacyQueue = mutableListOf<PendingOcrImage>()
        val savedSidecars = linkedMapOf<String, OcrSidecarV1>()
        val mediaFiles = linkedMapOf<String, File>()
        val summaryLegacyCount = AtomicInteger(0)

        override suspend fun listPendingOcrImages(limit: Int): Result<List<PendingOcrImage>> =
            synchronized(this) {
                val pending = pendingQueue.filterNot { savedSidecars.containsKey(it.mediaSha256) }.take(limit)
                Result.success(pending)
            }

        override suspend fun listLegacyOcrImages(targetEngine: String, limit: Int): Result<List<PendingOcrImage>> =
            synchronized(this) {
                val legacy = legacyQueue.filterNot { savedSidecars.containsKey(it.mediaSha256) }.take(limit)
                Result.success(legacy)
            }

        override suspend fun saveOcrSidecar(sidecar: OcrSidecarV1): Result<Boolean> =
            synchronized(this) {
                savedSidecars[sidecar.mediaSha256] = sidecar
                Result.success(true)
            }

        override suspend fun loadOcrSidecar(mediaRefOrSha: String): Result<OcrSidecarV1?> =
            synchronized(this) {
                Result.success(savedSidecars[mediaRefOrSha])
            }

        override suspend fun ocrLibrarySummary(): Result<OcrLibrarySummary> =
            Result.success(OcrLibrarySummary(legacyEngineImages = summaryLegacyCount.get()))

        override fun resolveMediaFile(mediaRef: String): File =
            mediaFiles[mediaRef] ?: File(mediaRef)

        override fun syncDeviceId(): String = "dev-test"
    }

    private class WorkerTestHarness(
        val tempDir: File,
        val workerScope: CoroutineScope,
        val backend: FakeOcrWorkerBackend,
        val worker: AndroidOcrWorker,
        val closeSessionsCount: AtomicInteger,
        var recognizerHandler: (File, String, String) -> Result<OcrSidecarV1> = { _, sha, dev ->
            Result.success(OcrTextNormalizer.buildSidecar(sha, dev, emptyList()))
        }
    ) {
        fun createImageFile(name: String, content: String): File =
            File(tempDir, name).apply { writeText(content) }
    }

    private suspend fun withWorkerHarness(
        itemDelayMs: Long,
        block: suspend (WorkerTestHarness) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("suji-ocr-worker-test").toFile()
        val modelDir = File(tempDir, "models").apply { mkdirs() }
        File(modelDir, "ch_PP-OCRv5_det_mobile.onnx").writeText("det")
        File(modelDir, "ch_PP-OCRv5_rec_mobile.onnx").writeText("rec")

        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "suji-ocr-test-worker").apply { isDaemon = true }
        }
        val ocrDispatcher = executor.asCoroutineDispatcher()
        val backend = FakeOcrWorkerBackend()
        val closeCount = AtomicInteger(0)
        lateinit var harness: WorkerTestHarness
        val recognizer = object : OcrRecognizerEngine {
            override suspend fun recognizeFile(
                file: File,
                mediaSha256: String,
                deviceId: String
            ): Result<OcrSidecarV1> = harness.recognizerHandler(file, mediaSha256, deviceId)

            override fun closeSessions() {
                closeCount.incrementAndGet()
            }
        }
        val modelManager = OcrModelManager(modelDir, workerScope) { OcrModelManager.DEFAULT_MANIFEST }
        val worker = AndroidOcrWorker(
            scope = workerScope,
            modelManager = modelManager,
            backend = backend,
            recognizer = recognizer,
            ocrDispatcher = ocrDispatcher,
            ioDispatcher = Dispatchers.IO,
            itemDelayMs = itemDelayMs,
            reprocessInitialDelayMs = 0L
        )
        harness = WorkerTestHarness(
            tempDir = tempDir,
            workerScope = workerScope,
            backend = backend,
            worker = worker,
            closeSessionsCount = closeCount
        )
        try {
            block(harness)
        } finally {
            workerScope.cancel()
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
