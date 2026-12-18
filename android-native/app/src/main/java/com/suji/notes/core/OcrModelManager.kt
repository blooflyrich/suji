package com.suji.notes.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Android 端 PP-OCRv5 ONNX 模型按需下载、SHA-256 校验、本地状态感知与清理管理器。
 *
 * - 存储目录：`<filesDir>/ocr-models/ppocrv5/`；
 * - 未下载前零磁盘/内存占用，且不影响 PC 端局域网同步来的 OCR Sidecar 阅读与全文检索；
 * - 下载期间先写 `.part` 临时文件并做流式 SHA-256 摘要校验，通过后再原子重命名。
 */
class OcrModelManager(
    private val modelsRootDir: File,
    private val scope: CoroutineScope,
    manifestProvider: () -> OcrModelManifest = { loadManifestFromNativeOrDefault() }
) {
    val manifest: OcrModelManifest = manifestProvider()

    private val downloadLock = Any()
    private var downloadJob: Job? = null

    @Volatile
    private var cancelRequested = false

    private val _state = MutableStateFlow(computeInstalledState())
    val state: StateFlow<OcrModelState> = _state.asStateFlow()

    constructor(context: android.content.Context, scope: CoroutineScope) : this(
        modelsRootDir = File(context.applicationContext.filesDir, MODEL_RELATIVE_DIR),
        scope = scope
    )

    fun refreshState(): OcrModelState {
        val cur = _state.value
        if (cur.status == OcrModelStatus.DOWNLOADING) return cur
        val next = computeInstalledState()
        _state.value = next
        return next
    }

    fun isReady(): Boolean = resolveInstalledModels() != null

    fun resolveInstalledModels(): Pair<File, File>? =
        resolveInstalledModels(modelsRootDir, manifest.models)

    fun downloadModels(onReady: (() -> Unit)? = null) {
        synchronized(downloadLock) {
            if (downloadJob?.isActive == true) return
            if (resolveInstalledModels() != null) {
                _state.value = computeInstalledState()
                onReady?.invoke()
                return
            }
            cancelRequested = false
            val specs = manifest.models
            val estimatedTotal = specs.sumOf { KNOWN_SIZES[it.filename] ?: 0L }.coerceAtLeast(DEFAULT_TOTAL_BYTES)
            _state.value = OcrModelState(
                status = OcrModelStatus.DOWNLOADING,
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = estimatedTotal
            )
            downloadJob = scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    modelsRootDir.mkdirs()
                    var completedOffset = 0L
                    for (spec in specs) {
                        ensureActive()
                        if (cancelRequested) throw CancellationException("cancelled")
                        val target = File(modelsRootDir, spec.filename)
                        if (target.isFile && verifyFileSha256(target, spec.sha256)) {
                            completedOffset += target.length()
                            continue
                        }
                        val sizeHint = KNOWN_SIZES[spec.filename] ?: 0L
                        downloadAndVerifySingle(
                            spec = spec,
                            targetFile = target,
                            baseOffset = completedOffset,
                            totalHint = estimatedTotal.coerceAtLeast(completedOffset + sizeHint)
                        )
                        completedOffset += target.length()
                    }
                }
                res.onSuccess {
                    _state.value = computeInstalledState()
                    onReady?.invoke()
                }.onFailure { err ->
                    cleanupTempFiles(modelsRootDir)
                    if (err is CancellationException || cancelRequested) {
                        _state.value = computeInstalledState()
                    } else {
                        _state.value = OcrModelState(
                            status = OcrModelStatus.ERROR,
                            errorMessage = err.message ?: "模型下载失败"
                        )
                    }
                }
            }
        }
    }

    fun cancelDownload() {
        synchronized(downloadLock) {
            cancelRequested = true
            downloadJob?.cancel()
            downloadJob = null
        }
        cleanupTempFiles(modelsRootDir)
        _state.value = computeInstalledState()
    }

    suspend fun deleteModels(onBeforeDelete: () -> Unit = {}): Long = withContext(Dispatchers.IO) {
        cancelDownload()
        onBeforeDelete()
        var freed = 0L
        if (modelsRootDir.isDirectory) {
            modelsRootDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val len = file.length()
                    if (file.delete()) freed += len
                }
            }
        }
        _state.value = computeInstalledState()
        freed
    }

    private fun computeInstalledState(): OcrModelState {
        val pair = resolveInstalledModels()
        return if (pair != null) {
            OcrModelState(
                status = OcrModelStatus.READY,
                progress = 1f,
                installedBytes = pair.first.length() + pair.second.length()
            )
        } else {
            OcrModelState(status = OcrModelStatus.NOT_INSTALLED)
        }
    }

    private fun downloadAndVerifySingle(
        spec: OcrModelAssetSpec,
        targetFile: File,
        baseOffset: Long,
        totalHint: Long
    ) {
        val partFile = File(modelsRootDir, "${spec.filename}.part")
        if (partFile.exists()) partFile.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        var currentBytes = 0L
        var lastEmitBytes = 0L
        var currentTotal = totalHint

        openFollowingRedirects(spec.url).useConnection { conn ->
            val contentLen = conn.contentLengthLong.takeIf { it > 0L }
            if (contentLen != null) {
                currentTotal = (baseOffset + contentLen).coerceAtLeast(totalHint)
            }
            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (cancelRequested) throw CancellationException("cancelled")
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        currentBytes += read
                        if (currentBytes - lastEmitBytes >= 131_072L) {
                            lastEmitBytes = currentBytes
                            val acc = baseOffset + currentBytes
                            val denom = currentTotal.coerceAtLeast(acc).coerceAtLeast(1L)
                            _state.value = OcrModelState(
                                status = OcrModelStatus.DOWNLOADING,
                                progress = (acc.toFloat() / denom.toFloat()).coerceIn(0f, 0.99f),
                                downloadedBytes = acc,
                                totalBytes = currentTotal
                            )
                        }
                    }
                    output.fd.sync()
                }
            }
        }

        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
            partFile.delete()
            error("${spec.filename} SHA-256 校验失败")
        }
        if (targetFile.exists()) targetFile.delete()
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var url = initialUrl
        repeat(6) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                if (next.isNullOrBlank()) error("重定向缺少 Location")
                url = URL(URL(url), next).toExternalForm()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                error("HTTP $code 下载模型失败")
            }
        }
        error("模型下载重定向次数过多")
    }

    private inline fun <T> HttpURLConnection.useConnection(block: (HttpURLConnection) -> T): T {
        return try {
            block(this)
        } finally {
            disconnect()
        }
    }

    companion object {
        const val MODEL_RELATIVE_DIR = "ocr-models/ppocrv5"
        const val DEFAULT_TOTAL_BYTES = 21_450_882L
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) Suji/5.0.0"

        private val KNOWN_SIZES = mapOf(
            "ch_PP-OCRv5_det_mobile.onnx" to 4_819_576L,
            "ch_PP-OCRv5_rec_mobile.onnx" to 16_631_306L
        )

        val DEFAULT_MANIFEST = OcrModelManifest(
            engineId = "rapidocr-ppocrv5",
            modelVersion = "ppocrv5-mobile-v3.10.0",
            models = listOf(
                OcrModelAssetSpec(
                    id = "det",
                    filename = "ch_PP-OCRv5_det_mobile.onnx",
                    sha256 = "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae",
                    url = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/det/ch_PP-OCRv5_det_mobile.onnx"
                ),
                OcrModelAssetSpec(
                    id = "rec",
                    filename = "ch_PP-OCRv5_rec_mobile.onnx",
                    sha256 = "5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5",
                    url = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/rec/ch_PP-OCRv5_rec_mobile.onnx"
                )
            )
        )

        private val manifestJson = Json { ignoreUnknownKeys = true }

        fun loadManifestFromNativeOrDefault(): OcrModelManifest = runCatching {
            val raw = SujiBridge.nativeOcrModelSpecsJson()
            manifestJson.decodeFromString(OcrModelManifest.serializer(), raw)
        }.getOrDefault(DEFAULT_MANIFEST)

        fun resolveInstalledModels(dir: File, specs: List<OcrModelAssetSpec>): Pair<File, File>? {
            val detSpec = specs.firstOrNull { it.id == "det" } ?: return null
            val recSpec = specs.firstOrNull { it.id == "rec" } ?: return null
            val detFile = File(dir, detSpec.filename)
            val recFile = File(dir, recSpec.filename)
            return if (detFile.isFile && detFile.length() > 0L && recFile.isFile && recFile.length() > 0L) {
                detFile to recFile
            } else {
                null
            }
        }

        fun verifyFileSha256(file: File, expectedHex: String): Boolean {
            if (!file.isFile) return false
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            return actual.equals(expectedHex, ignoreCase = true)
        }

        private fun cleanupTempFiles(dir: File) {
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".part")) {
                    file.delete()
                }
            }
        }
    }
}
