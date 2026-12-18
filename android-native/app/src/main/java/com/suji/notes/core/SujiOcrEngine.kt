package com.suji.notes.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 纯 JVM 可测的 OCR 文本归一化与 Sidecar 构造器。
 */
object OcrTextNormalizer {
    private fun isCjkOrCjkPunct(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3000..0x303F ||
            code in 0x3400..0x4DBF ||
            code in 0x4E00..0x9FFF ||
            code in 0xF900..0xFAFF ||
            code in 0xFF00..0xFFEF
    }

    fun normalizeLine(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        var prevNonSpace: Char? = null
        while (i < raw.length) {
            val ch = raw[i]
            if (ch.isWhitespace()) {
                var j = i + 1
                while (j < raw.length && raw[j].isWhitespace()) j++
                val nextNonSpace = raw.getOrNull(j)
                if (prevNonSpace != null && nextNonSpace != null) {
                    if (!(isCjkOrCjkPunct(prevNonSpace) && isCjkOrCjkPunct(nextNonSpace))) {
                        out.append(' ')
                    }
                }
                i = j
                continue
            }
            out.append(ch)
            prevNonSpace = ch
            i++
        }
        return out.toString().trim()
    }

    fun buildSidecar(
        mediaSha256: String,
        deviceId: String,
        lines: List<OcrLineBox>,
        updatedAtMs: Long = System.currentTimeMillis(),
        engine: String = "rapidocr-ppocrv5",
        language: String = "zh-Hans"
    ): OcrSidecarV1 {
        val cleanLines = lines.mapNotNull { box ->
            val clean = normalizeLine(box.text)
            if (clean.isEmpty()) null else box.copy(text = clean)
        }
        val text = cleanLines.joinToString("\n") { it.text }
        return OcrSidecarV1(
            schemaVersion = 1,
            kind = "ocr",
            mediaSha256 = mediaSha256,
            status = if (text.isBlank()) "empty" else "ok",
            engine = engine,
            language = language,
            updatedAtMs = updatedAtMs,
            deviceId = deviceId,
            text = text,
            lines = cleanLines
        )
    }

    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * 纯 JVM 可测的 RapidOCR PP-OCRv5 CTC 词表构建与贪心解码器。
 */
object RapidOcrCtcDecoder {
    fun buildCharset(rawMetadataCharacter: String): List<String> {
        val normalized = rawMetadataCharacter.removeSuffix("\n").removeSuffix("\r")
        val chars = if (normalized.isEmpty()) {
            mutableListOf()
        } else {
            normalized.lines().toMutableList()
        }
        chars.add(" ")
        chars.add(0, "blank")
        return chars
    }

    fun greedyDecodeBatch(
        floatBuffer: FloatBuffer,
        batchN: Int,
        seqLen: Int,
        numClasses: Int,
        charset: List<String>
    ): List<Pair<String, Float>> {
        if (batchN <= 0 || seqLen <= 0 || numClasses <= 0) return emptyList()
        val results = ArrayList<Pair<String, Float>>(batchN)
        val row = FloatArray(numClasses)
        val sb = StringBuilder()

        for (b in 0 until batchN) {
            sb.setLength(0)
            var prevIdx = -1
            var scoreSum = 0f
            var scoreCount = 0
            for (t in 0 until seqLen) {
                val pos = (b * seqLen + t) * numClasses
                if (pos + numClasses > floatBuffer.limit()) break
                floatBuffer.position(pos)
                floatBuffer.get(row)

                var bestIdx = 0
                var bestVal = Float.NEGATIVE_INFINITY
                for (c in 0 until numClasses) {
                    val v = row[c]
                    if (v > bestVal) {
                        bestVal = v
                        bestIdx = c
                    }
                }
                if (bestIdx != 0 && bestIdx != prevIdx) {
                    val ch = charset.getOrNull(bestIdx)
                    if (ch != null) {
                        sb.append(ch)
                        scoreSum += bestVal
                        scoreCount++
                    }
                }
                prevIdx = bestIdx
            }
            val meanScore = if (scoreCount > 0) scoreSum / scoreCount.toFloat() else 0f
            results.add(sb.toString().trim() to meanScore)
        }
        return results
    }
}

@Serializable
private data class SliceRangeDto(val yStart: Int, val yEnd: Int)

@Serializable
private data class QuadBoxDto(val points: List<List<Float>>, val score: Float)

@Serializable
private data class RawOcrLineDto(
    val text: String,
    val confidence: Float,
    val absBbox: List<Float>,
    val edgeMargin: Float
)

/**
 * Android OCR 识别引擎抽象接口，便于后台队列与单测注入隔离。
 */
internal interface OcrRecognizerEngine {
    suspend fun recognizeFile(
        file: File,
        mediaSha256: String,
        deviceId: String
    ): Result<OcrSidecarV1>

    fun closeSessions()
}

/**
 * Android 纯离线 RapidOCR (PP-OCRv5 mobile + onnxruntime-android) 推理引擎。
 */
class SujiAndroidOcrRecognizer(
    private val context: Context,
    private val modelManager: OcrModelManager
) : OcrRecognizerEngine {
    private data class SessionHolder(
        val env: OrtEnvironment,
        val det: OrtSession,
        val rec: OrtSession,
        val charset: List<String>
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val sessionLock = Any()
    @Volatile
    private var sessions: SessionHolder? = null

    override fun closeSessions() {
        synchronized(sessionLock) {
            sessions?.let { holder ->
                runCatching { holder.det.close() }
                runCatching { holder.rec.close() }
            }
            sessions = null
        }
    }

    private fun getOrInitSessions(): SessionHolder {
        sessions?.let { return it }
        return synchronized(sessionLock) {
            sessions?.let { return it }
            val (detFile, recFile) = modelManager.resolveInstalledModels()
                ?: throw OcrModelNotInstalledException()
            val env = OrtEnvironment.getEnvironment()
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
            var det: OrtSession? = null
            var rec: OrtSession? = null
            try {
                OrtSession.SessionOptions().use { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opts.setIntraOpNumThreads(threads)
                    det = env.createSession(detFile.absolutePath, opts)
                    rec = env.createSession(recFile.absolutePath, opts)
                }
                val activeDet = det ?: error("PP-OCRv5 det 会话初始化失败")
                val activeRec = rec ?: error("PP-OCRv5 rec 会话初始化失败")
                val rawChars = activeRec.metadata.customMetadata["character"]
                    ?: error("PP-OCRv5 rec 模型缺少内嵌 character 词典")
                val charset = RapidOcrCtcDecoder.buildCharset(rawChars)
                SessionHolder(env = env, det = activeDet, rec = activeRec, charset = charset).also {
                    sessions = it
                }
            } catch (t: Throwable) {
                runCatching { rec?.close() }
                runCatching { det?.close() }
                throw t
            }
        }
    }

    override suspend fun recognizeFile(
        file: File,
        mediaSha256: String,
        deviceId: String
    ): Result<OcrSidecarV1> = runCatching {
        require(file.isFile) { "图片文件不存在" }
        val holder = getOrInitSessions()
        var activeBitmap: Bitmap? = decodeBoundedBitmap(file)
        try {
            val bitmap = activeBitmap ?: error("图片解码失败")
            val imgW = bitmap.width.coerceAtLeast(1)
            val imgH = bitmap.height.coerceAtLeast(1)
            val slices = json.decodeFromString(
                ListSerializer(SliceRangeDto.serializer()),
                SujiBridge.nativeOcrPlanSlices(imgW, imgH)
            )
            val validSlices = slices.filter { it.yEnd > it.yStart }
            if (validSlices.isEmpty()) {
                if (!bitmap.isRecycled) bitmap.recycle()
                activeBitmap = null
            }

            val rawLines = ArrayList<RawOcrLineDto>()
            val detInputName = holder.det.inputNames.first()
            val recInputName = holder.rec.inputNames.first()

            for ((sliceIdx, slice) in validSlices.withIndex()) {
                currentCoroutineContext().ensureActive()
                val sliceH = slice.yEnd - slice.yStart
                val currentBitmap = activeBitmap ?: break
                var sliceRgb: ByteArray? = extractRgbBytes(currentBitmap, imgW, slice.yStart, sliceH)
                if (sliceIdx == validSlices.lastIndex) {
                    if (!currentBitmap.isRecycled) currentBitmap.recycle()
                    activeBitmap = null
                }
                try {
                    val rgb = sliceRgb ?: continue
                    val boxes = detectSliceBoxes(holder, detInputName, rgb, imgW, sliceH)
                    if (boxes.isEmpty()) continue

                    for (chunkStart in boxes.indices step REC_BATCH_SIZE) {
                        currentCoroutineContext().ensureActive()
                        val chunkEnd = min(chunkStart + REC_BATCH_SIZE, boxes.size)
                        val chunk = boxes.subList(chunkStart, chunkEnd)
                        val decoded = recognizeChunk(holder, recInputName, rgb, imgW, sliceH, chunk)
                        for (localI in decoded.indices) {
                            val (text, conf) = decoded[localI]
                            if (text.isEmpty() || conf < TEXT_SCORE_THRESHOLD) continue
                            val bbox = quadAxisBbox(chunk[localI], slice.yStart.toFloat())
                            val relCy = (bbox[1] - slice.yStart.toFloat()) + bbox[3] * 0.5f
                            val topMargin = if (slice.yStart == 0) Float.MAX_VALUE else relCy
                            val botMargin = if (slice.yEnd >= imgH) Float.MAX_VALUE else (sliceH.toFloat() - relCy)
                            rawLines.add(
                                RawOcrLineDto(
                                    text = text,
                                    confidence = conf,
                                    absBbox = bbox,
                                    edgeMargin = min(topMargin, botMargin)
                                )
                            )
                        }
                    }
                } finally {
                    sliceRgb = null
                }
            }

            val rawJson = json.encodeToString(ListSerializer(RawOcrLineDto.serializer()), rawLines)
            val mergedJson = SujiBridge.nativeOcrMergeLines(rawJson, imgW, imgH)
            val mergedLines = json.decodeFromString(ListSerializer(OcrLineBox.serializer()), mergedJson)
            OcrTextNormalizer.buildSidecar(
                mediaSha256 = mediaSha256,
                deviceId = deviceId,
                lines = mergedLines,
                engine = "rapidocr-ppocrv5",
                language = "zh-Hans"
            )
        } finally {
            activeBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            activeBitmap = null
        }
    }.onFailure { err ->
        if (err is CancellationException) throw err
    }

    private fun detectSliceBoxes(
        holder: SessionHolder,
        detInputName: String,
        sliceRgb: ByteArray,
        imgW: Int,
        sliceH: Int
    ): List<QuadBoxDto> {
        val detDims = SujiBridge.nativeOcrDetDims(imgW, sliceH, DET_LIMIT_SIDE_LEN)
        val detW = detDims.getOrElse(0) { 32 }
        val detH = detDims.getOrElse(1) { 32 }
        if (detW <= 0 || detH <= 0) return emptyList()
        val detResult = runDetInference(holder, detInputName, sliceRgb, imgW, sliceH, detW, detH)
            ?: return emptyList()
        val (probMap, mapH, mapW) = detResult
        val boxesJson = SujiBridge.nativeOcrExtractBoxes(probMap, mapW, mapH, imgW, sliceH)
        return json.decodeFromString(ListSerializer(QuadBoxDto.serializer()), boxesJson)
    }

    private fun runDetInference(
        holder: SessionHolder,
        detInputName: String,
        sliceRgb: ByteArray,
        imgW: Int,
        sliceH: Int,
        detW: Int,
        detH: Int
    ): Triple<FloatArray, Int, Int>? {
        val detData = SujiBridge.nativeOcrDetPreprocess(sliceRgb, imgW, sliceH, detW, detH)
        if (detData.size < 3 * detH * detW) return null
        return OnnxTensor.createTensor(
            holder.env,
            FloatBuffer.wrap(detData),
            longArrayOf(1L, 3L, detH.toLong(), detW.toLong())
        ).use { detTensor ->
            holder.det.run(mapOf(detInputName to detTensor)).use { out ->
                val tensor = out[0] as OnnxTensor
                val shape = tensor.info.shape
                val mh = shape.getOrElse(2) { 0L }.toInt()
                val mw = shape.getOrElse(3) { 0L }.toInt()
                if (mh <= 0 || mw <= 0) return null
                val fb = tensor.floatBuffer
                val arr = FloatArray(mh * mw)
                fb.rewind()
                fb.get(arr)
                Triple(arr, mh, mw)
            }
        }
    }

    private fun recognizeChunk(
        holder: SessionHolder,
        recInputName: String,
        sliceRgb: ByteArray,
        imgW: Int,
        sliceH: Int,
        chunk: List<QuadBoxDto>
    ): List<Pair<String, Float>> {
        val chunkJson = json.encodeToString(ListSerializer(QuadBoxDto.serializer()), chunk)
        val recBatchData = SujiBridge.nativeOcrPrepareRecBatch(
            sliceRgb, imgW, sliceH, chunkJson, REC_IMG_HEIGHT
        )
        if (recBatchData.isEmpty()) return emptyList()
        val batchN = chunk.size
        val batchW = recBatchData.size / (batchN * 3 * REC_IMG_HEIGHT)
        if (batchW <= 0) return emptyList()

        return OnnxTensor.createTensor(
            holder.env,
            FloatBuffer.wrap(recBatchData),
            longArrayOf(batchN.toLong(), 3L, REC_IMG_HEIGHT.toLong(), batchW.toLong())
        ).use { recTensor ->
            holder.rec.run(mapOf(recInputName to recTensor)).use { out ->
                val tensor = out[0] as OnnxTensor
                val shape = tensor.info.shape
                val seqLen = shape.getOrElse(1) { 0L }.toInt()
                val numClasses = shape.getOrElse(2) { 0L }.toInt()
                if (seqLen <= 0 || numClasses <= 0) return emptyList()
                val fb = tensor.floatBuffer
                fb.rewind()
                RapidOcrCtcDecoder.greedyDecodeBatch(fb, batchN, seqLen, numClasses, holder.charset)
            }
        }
    }

    private fun extractRgbBytes(bitmap: Bitmap, w: Int, yStart: Int, sliceH: Int): ByteArray {
        val out = ByteArray(w * sliceH * 3)
        val stripHeight = min(RGB_EXTRACT_STRIP_ROWS, sliceH)
        val stripPixels = IntArray(w * stripHeight)
        var outIdx = 0
        var localY = 0
        while (localY < sliceH) {
            val rows = min(stripHeight, sliceH - localY)
            val count = w * rows
            bitmap.getPixels(stripPixels, 0, w, 0, yStart + localY, w, rows)
            for (i in 0 until count) {
                val px = stripPixels[i]
                val a = (px ushr 24) and 0xFF
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (a == 255) {
                    out[outIdx] = r.toByte()
                    out[outIdx + 1] = g.toByte()
                    out[outIdx + 2] = b.toByte()
                } else if (a == 0) {
                    out[outIdx] = 255.toByte()
                    out[outIdx + 1] = 255.toByte()
                    out[outIdx + 2] = 255.toByte()
                } else {
                    val inv = 255 - a
                    out[outIdx] = ((r * a + 255 * inv) / 255).toByte()
                    out[outIdx + 1] = ((g * a + 255 * inv) / 255).toByte()
                    out[outIdx + 2] = ((b * a + 255 * inv) / 255).toByte()
                }
                outIdx += 3
            }
            localY += rows
        }
        return out
    }

    private fun quadAxisBbox(quad: QuadBoxDto, yOffset: Float): List<Float> {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (pt in quad.points) {
            val px = pt.getOrElse(0) { 0f }
            val py = pt.getOrElse(1) { 0f }
            if (px < minX) minX = px
            if (py < minY) minY = py
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
        }
        return listOf(minX, minY + yOffset, max(1f, maxX - minX), max(1f, maxY - minY))
    }

    private fun decodeBoundedBitmap(file: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        require(rawW > 0 && rawH > 0) { "无法解码图片尺寸" }

        var sample = 1
        while (
            (rawW / (sample * 2) >= 1 && rawH / (sample * 2) >= 1) &&
            (rawW / sample > MAX_WIDTH_PX || (rawW.toLong() / sample) * (rawH.toLong() / sample) > MAX_PIXELS)
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: error("图片解码失败")
        var rotated: Bitmap? = null
        try {
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            rotated = applyExifOrientation(decoded, orientation)
            if (rotated !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }

            val totalPx = rotated.width.toLong() * rotated.height.toLong()
            val widthScale = if (rotated.width > MAX_WIDTH_PX) MAX_WIDTH_PX.toFloat() / rotated.width.toFloat() else 1f
            val areaScale = if (totalPx > MAX_PIXELS) sqrt(MAX_PIXELS.toFloat() / totalPx.toFloat()) else 1f
            val scale = min(widthScale, areaScale)
            if (scale >= 0.999f) return rotated

            val dstW = (rotated.width * scale).roundToInt().coerceAtLeast(1)
            val dstH = (rotated.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(rotated, dstW, dstH, true)
            if (scaled !== rotated && !rotated.isRecycled) {
                rotated.recycle()
            }
            return scaled
        } catch (t: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            rotated?.let { if (!it.isRecycled) it.recycle() }
            throw t
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    companion object {
        internal const val DET_LIMIT_SIDE_LEN = 960
        private const val REC_IMG_HEIGHT = 48
        internal const val REC_BATCH_SIZE = 2
        private const val TEXT_SCORE_THRESHOLD = 0.5f
        internal const val MAX_WIDTH_PX = 1280
        internal const val MAX_PIXELS = 8_000_000L
        private const val RGB_EXTRACT_STRIP_ROWS = 64
    }
}
