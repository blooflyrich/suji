package com.suji.notes.core

import android.content.Context
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal interface OcrWorkerBackend {
    suspend fun listPendingOcrImages(limit: Int): Result<List<PendingOcrImage>>
    suspend fun listLegacyOcrImages(targetEngine: String, limit: Int): Result<List<PendingOcrImage>>
    suspend fun saveOcrSidecar(sidecar: OcrSidecarV1): Result<Boolean>
    suspend fun loadOcrSidecar(mediaRefOrSha: String): Result<OcrSidecarV1?>
    suspend fun ocrLibrarySummary(): Result<OcrLibrarySummary>
    fun resolveMediaFile(mediaRef: String): File
    fun syncDeviceId(): String
}

private class SujiRepositoryOcrBackend(
    private val repo: SujiRepository
) : OcrWorkerBackend {
    override suspend fun listPendingOcrImages(limit: Int): Result<List<PendingOcrImage>> =
        repo.listPendingOcrImages(limit)

    override suspend fun listLegacyOcrImages(targetEngine: String, limit: Int): Result<List<PendingOcrImage>> =
        repo.listLegacyOcrImages(targetEngine, limit)

    override suspend fun saveOcrSidecar(sidecar: OcrSidecarV1): Result<Boolean> =
        repo.saveOcrSidecar(sidecar)

    override suspend fun loadOcrSidecar(mediaRefOrSha: String): Result<OcrSidecarV1?> =
        repo.loadOcrSidecar(mediaRefOrSha)

    override suspend fun ocrLibrarySummary(): Result<OcrLibrarySummary> =
        repo.ocrLibrarySummary()

    override fun resolveMediaFile(mediaRef: String): File =
        repo.resolveMediaFile(mediaRef)

    override fun syncDeviceId(): String =
        runCatching { SujiBridge.nativeSyncDeviceId() }.getOrDefault("")
}

/**
 * Android 低优先级单线程离线 OCR 后台扫描队列与灯箱按需识别调度器：
 * - 运行于 `THREAD_PRIORITY_BACKGROUND` 单线程执行器，严禁干扰 120Hz 瀑布流滑动与中文 IME `composition`；
 * - 未下载 PP-OCRv5 模型前完全休眠，绝不后台偷跑或报错，且仍优先读取 PC 局域网同步来的 OCR Sidecar；
 * - 通过 `activeJobToken` 与 `try/finally` 隔离取消与重启竞态，批次完全闲置且无灯箱阻塞时释放 ONNX Runtime 原生会话。
 */
class AndroidOcrWorker internal constructor(
    private val scope: CoroutineScope,
    val modelManager: OcrModelManager,
    private val backend: OcrWorkerBackend,
    private val recognizer: OcrRecognizerEngine,
    private val ocrDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val itemDelayMs: Long = 300L,
    private val reprocessInitialDelayMs: Long = 200L
) {
    private constructor(
        scope: CoroutineScope,
        modelManager: OcrModelManager,
        appContext: Context,
        repo: SujiRepository
    ) : this(
        scope = scope,
        modelManager = modelManager,
        backend = SujiRepositoryOcrBackend(repo),
        recognizer = SujiAndroidOcrRecognizer(appContext, modelManager),
        ocrDispatcher = createDefaultOcrDispatcher()
    )

    constructor(
        context: Context,
        scope: CoroutineScope,
        repo: SujiRepository
    ) : this(
        scope = scope,
        modelManager = OcrModelManager(context.applicationContext, scope),
        appContext = context.applicationContext,
        repo = repo
    )

    private val failedShas = Collections.synchronizedSet(HashSet<String>())
    private val queueLock = Any()
    private val activeJobToken = AtomicLong(0L)
    private val activeOnDemandCount = AtomicInteger(0)

    internal val activeOnDemandInFlight: Int
        get() = activeOnDemandCount.get()

    private val _status = MutableStateFlow(OcrWorkerSnapshot(modelState = modelManager.state.value))
    val status: StateFlow<OcrWorkerSnapshot> = _status.asStateFlow()

    @Volatile
    private var started = false
    private var scanJob: Job? = null

    init {
        scope.launch {
            modelManager.state.collect { ms ->
                _status.update { it.copy(modelState = ms) }
            }
        }
    }

    fun startIfEnabled(enabled: Boolean) {
        _status.update { it.copy(autoEnabled = enabled, modelState = modelManager.refreshState()) }
        refreshLegacyCount()
        if (!enabled || !modelManager.isReady()) return
        if (!started) {
            started = true
            scheduleScan(initialDelayMs = 3_000L)
        } else {
            scheduleScan(initialDelayMs = 600L)
        }
    }

    fun setAutoEnabled(enabled: Boolean) {
        _status.update { it.copy(autoEnabled = enabled) }
        if (enabled) {
            failedShas.clear()
            started = true
            if (modelManager.isReady()) {
                scheduleScan(initialDelayMs = 350L)
            }
        } else {
            val cancelToken = synchronized(queueLock) {
                val next = activeJobToken.incrementAndGet()
                scanJob?.cancel()
                scanJob = null
                next
            }
            _status.update { it.copy(running = false, reprocessingLegacy = false, pendingCount = 0) }
            scope.launch(ocrDispatcher) {
                if (activeJobToken.get() == cancelToken && activeOnDemandCount.get() == 0) {
                    runCatching { recognizer.closeSessions() }
                }
            }
        }
    }

    fun downloadModels(onReady: (() -> Unit)? = null) {
        modelManager.downloadModels {
            refreshLegacyCount()
            if (_status.value.autoEnabled) {
                scheduleScan(initialDelayMs = 300L)
            }
            onReady?.invoke()
        }
    }

    fun cancelModelDownload() {
        modelManager.cancelDownload()
    }

    suspend fun deleteModels(): Long {
        synchronized(queueLock) {
            activeJobToken.incrementAndGet()
            scanJob?.cancel()
            scanJob = null
        }
        _status.update { it.copy(running = false, reprocessingLegacy = false, pendingCount = 0) }
        withContext(ocrDispatcher) {
            runCatching { recognizer.closeSessions() }
        }
        return modelManager.deleteModels {
            runCatching { recognizer.closeSessions() }
        }
    }

    fun refreshLegacyCount() {
        scope.launch(ioDispatcher) {
            backend.ocrLibrarySummary().onSuccess { summary ->
                _status.update { it.copy(legacyCount = summary.legacyEngineImages) }
            }
        }
    }

    fun reprocessLegacyImages() {
        if (!modelManager.isReady()) return
        synchronized(queueLock) {
            val token = activeJobToken.incrementAndGet()
            scanJob?.cancel()
            failedShas.clear()
            _status.update { it.copy(reprocessingLegacy = true, pendingCount = 0) }
            scanJob = launchQueueLoopLocked(
                token = token,
                initialDelayMs = reprocessInitialDelayMs,
                legacyOnly = true
            )
        }
    }

    fun scheduleScan(initialDelayMs: Long = 800L) {
        if (!_status.value.autoEnabled || !modelManager.isReady()) return
        synchronized(queueLock) {
            if (scanJob?.isActive == true) return
            val token = activeJobToken.incrementAndGet()
            scanJob = launchQueueLoopLocked(
                token = token,
                initialDelayMs = initialDelayMs,
                legacyOnly = false
            )
        }
    }

    private fun launchQueueLoopLocked(
        token: Long,
        initialDelayMs: Long,
        legacyOnly: Boolean
    ): Job = scope.launch(ocrDispatcher) {
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            if (initialDelayMs > 0L) delay(initialDelayMs)
            if (activeJobToken.get() != token) return@launch

            val deviceId = runCatching { backend.syncDeviceId() }.getOrDefault("")
            while (activeJobToken.get() == token && (legacyOnly || _status.value.autoEnabled)) {
                currentCoroutineContext().ensureActive()
                if (!modelManager.isReady()) break
                val batch = if (legacyOnly) {
                    backend.listLegacyOcrImages("rapidocr-ppocrv5", 32)
                } else {
                    backend.listPendingOcrImages(32)
                }.getOrDefault(emptyList()).filterNot { failedShas.contains(it.mediaSha256) }

                if (activeJobToken.get() != token) break
                if (batch.isEmpty()) break

                _status.update { s ->
                    if (legacyOnly) {
                        s.copy(
                            running = true,
                            reprocessingLegacy = true,
                            pendingCount = 0,
                            legacyCount = maxOf(s.legacyCount, batch.size)
                        )
                    } else {
                        s.copy(
                            running = true,
                            pendingCount = batch.size
                        )
                    }
                }

                var batchDone = 0
                for (item in batch) {
                    currentCoroutineContext().ensureActive()
                    if (activeJobToken.get() != token || (!legacyOnly && !_status.value.autoEnabled) || !modelManager.isReady()) {
                        break
                    }
                    val file = File(item.absPath)
                    val fileMissing = !file.isFile
                    val succeeded = if (fileMissing) {
                        failedShas.add(item.mediaSha256)
                        false
                    } else {
                        try {
                            val sidecar = recognizer.recognizeFile(file, item.mediaSha256, deviceId).getOrNull()
                            if (activeJobToken.get() != token) break
                            if (sidecar != null && backend.saveOcrSidecar(sidecar).getOrDefault(false)) {
                                batchDone++
                                true
                            } else {
                                failedShas.add(item.mediaSha256)
                                false
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            failedShas.add(item.mediaSha256)
                            false
                        }
                    }

                    if (activeJobToken.get() == token) {
                        _status.update { s ->
                            s.copy(
                                sessionProcessed = if (succeeded) s.sessionProcessed + 1 else s.sessionProcessed,
                                pendingCount = if (legacyOnly) 0 else (s.pendingCount - 1).coerceAtLeast(0),
                                legacyCount = if (legacyOnly) (s.legacyCount - 1).coerceAtLeast(0) else s.legacyCount
                            )
                        }
                    }
                    if (!fileMissing && itemDelayMs > 0L) {
                        delay(itemDelayMs)
                    }
                }
                if (batchDone == 0) break
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // 保护后台队列线程不在未知异常后失效；状态复位交由 finally 统一处理
        } finally {
            val isCurrent = synchronized(queueLock) {
                if (activeJobToken.get() == token) {
                    scanJob = null
                    true
                } else {
                    false
                }
            }
            if (isCurrent) {
                if (activeOnDemandCount.get() == 0) {
                    runCatching { recognizer.closeSessions() }
                }
                _status.update {
                    it.copy(
                        running = false,
                        reprocessingLegacy = false,
                        pendingCount = 0
                    )
                }
                refreshLegacyCount()
            }
        }
    }

    suspend fun loadCachedOcr(mediaRef: String): OcrSidecarV1? {
        return backend.loadOcrSidecar(mediaRef).getOrNull()
    }

    suspend fun recognizeImage(mediaRef: String, force: Boolean = false): Result<OcrSidecarV1> {
        val file = backend.resolveMediaFile(mediaRef)
        if (!file.isFile) {
            return Result.failure(IllegalStateException("找不到目标图片文件"))
        }
        val sha = withContext(ioDispatcher) {
            OcrTextNormalizer.computeFileSha256(file)
        }
        if (!force) {
            backend.loadOcrSidecar(sha).getOrNull()?.let { existing ->
                return Result.success(existing)
            }
        }
        if (!modelManager.isReady()) {
            return Result.failure(OcrModelNotInstalledException())
        }
        val deviceId = withContext(ioDispatcher) {
            runCatching { backend.syncDeviceId() }.getOrDefault("")
        }
        activeOnDemandCount.incrementAndGet()
        return try {
            withContext(ocrDispatcher) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                recognizer.recognizeFile(file, sha, deviceId).onSuccess { sidecar ->
                    backend.saveOcrSidecar(sidecar)
                    failedShas.remove(sha)
                    _status.update { it.copy(sessionProcessed = it.sessionProcessed + 1) }
                    refreshLegacyCount()
                }
            }
        } finally {
            activeOnDemandCount.decrementAndGet()
        }
    }

    companion object {
        private fun createDefaultOcrDispatcher(): CoroutineDispatcher =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "suji-android-ocr").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }.asCoroutineDispatcher()
    }
}
