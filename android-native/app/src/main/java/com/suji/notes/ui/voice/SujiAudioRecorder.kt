package com.suji.notes.ui.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.util.Calendar
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * 语音速记纯 Kotlin 格式化与保护判定工具（100% JVM 单测覆盖）。
 */
object VoiceNoteFormatter {
    const val WAVEFORM_BAR_COUNT: Int = 12
    const val DOUBLE_TAP_CANCEL_THRESHOLD_MS: Long = 3_000L
    const val MIN_VALID_DURATION_MS: Long = 400L

    fun formatDuration(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    /** 录音超过 3 秒必须二次点击确认取消，防误触丢录音。 */
    fun shouldRequireDoubleTapCancel(elapsedMs: Long): Boolean =
        elapsedMs > DOUBLE_TAP_CANCEL_THRESHOLD_MS

    fun isTooShort(elapsedMs: Long): Boolean = elapsedMs < MIN_VALID_DURATION_MS

    /** 将 `MediaRecorder.maxAmplitude` (0..32767) 对数压缩至 `[0.12f, 1.0f]` 视觉柱高。 */
    fun normalizeAmplitude(rawAmplitude: Int): Float {
        if (rawAmplitude <= 120) return 0.14f
        val clamped = rawAmplitude.coerceIn(120, 32767).toDouble()
        val norm = (ln(clamped) - ln(120.0)) / (ln(32767.0) - ln(120.0))
        return (0.14f + norm.toFloat() * 0.86f).coerceIn(0.14f, 1.0f)
    }

    /** 滚动推入最新音量采样，保持固定 12 柱波形长度。 */
    fun pushWaveformSample(current: List<Float>, next: Float, barCount: Int = WAVEFORM_BAR_COUNT): List<Float> {
        val safeNext = next.coerceIn(0.12f, 1.0f)
        if (barCount <= 0) return emptyList()
        val padded = if (current.size >= barCount) {
            current.takeLast(barCount)
        } else {
            List(barCount - current.size) { 0.16f } + current
        }
        return padded.drop(1) + safeNext
    }

    fun buildVoiceNoteTitle(
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        prefix: String = "语音随记"
    ): String {
        val cleanPrefix = prefix.trim().ifEmpty { "语音随记" }
        return String.format(
            Locale.US,
            "%s %02d-%02d %02d:%02d",
            cleanPrefix,
            month.coerceIn(1, 12),
            day.coerceIn(1, 31),
            hour.coerceIn(0, 23),
            minute.coerceIn(0, 59)
        )
    }

    fun buildVoiceNoteTitleNow(prefix: String = "语音随记"): String {
        val cal = Calendar.getInstance()
        return buildVoiceNoteTitle(
            month = cal.get(Calendar.MONTH) + 1,
            day = cal.get(Calendar.DAY_OF_MONTH),
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
            prefix = prefix
        )
    }

    /** 生成与 Windows 桌面端 & 悬浮球入库 100% 一致的 `<audio>` 标签。 */
    fun buildAudioHtmlTag(relativePath: String, isPlain: Boolean): String {
        val safe = relativePath.trim().replace("\"", "&quot;")
        return if (isPlain) {
            """<p><audio src="$safe" controls></audio></p>"""
        } else {
            """<audio src="$safe" controls></audio>"""
        }
    }
}

/**
 * 原生 AAC `.m4a` 录音器封装（兼容 API 24~35，线程安全释放，失败自动清理临时文件）。
 */
class SujiAudioRecorder(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    @Volatile private var recorder: MediaRecorder? = null
    @Volatile private var outputFile: File? = null
    @Volatile private var startedAtMs: Long = 0L

    val isRecording: Boolean get() = recorder != null

    val elapsedMs: Long
        get() = startedAtMs.let { if (it > 0L) max(0L, System.currentTimeMillis() - it) else 0L }

    fun start(): Result<File> = synchronized(lock) {
        runCatching {
            cancelAndCleanup()
            val dir = File(appContext.cacheDir, "voice_recordings").apply { mkdirs() }
            val target = File(dir, "suji_voice_${System.currentTimeMillis()}.m4a")
            val mr = createMediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(96_000)
                setAudioSamplingRate(44_100)
                setAudioChannels(1)
                setOutputFile(target.absolutePath)
                prepare()
                start()
            }
            recorder = mr
            outputFile = target
            startedAtMs = System.currentTimeMillis()
            target
        }.onFailure {
            cancelAndCleanup()
        }
    }

    fun pollNormalizedAmplitude(): Float {
        val mr = recorder ?: return 0.14f
        val raw = runCatching { mr.maxAmplitude }.getOrDefault(0)
        return VoiceNoteFormatter.normalizeAmplitude(raw)
    }

    /** 结束录音并返回 `(file, durationMs)`；若录音异常或文件为空则自动清理并返回 `null`。 */
    fun stopAndGetFile(): Pair<File, Long>? = synchronized(lock) {
        val mr = recorder ?: return null
        val file = outputFile
        val duration = elapsedMs
        recorder = null
        outputFile = null
        startedAtMs = 0L

        val stoppedOk = runCatching {
            mr.stop()
            true
        }.getOrDefault(false)
        runCatching { mr.reset() }
        runCatching { mr.release() }

        if (!stoppedOk || file == null || !file.isFile || file.length() <= 0L) {
            runCatching { file?.delete() }
            return null
        }
        return file to min(duration, 6L * 3600_000L)
    }

    fun cancelAndCleanup() = synchronized(lock) {
        val mr = recorder
        val file = outputFile
        recorder = null
        outputFile = null
        startedAtMs = 0L
        if (mr != null) {
            runCatching { mr.stop() }
            runCatching { mr.reset() }
            runCatching { mr.release() }
        }
        if (file != null && file.exists()) {
            runCatching { file.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(appContext)
        } else {
            MediaRecorder()
        }
}
