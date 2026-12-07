package com.suji.notes.ui.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.graphics.Color
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.TagPigments
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 复刻 v3.2.2 封面元信息缓存 + 12×12 棱镜主色采样 + 按正文顺序判定是否预览封面：
 * - 首帧锁定已缓存封面宽高比（1.25..1.90），彻底消灭切回瀑布流顶端跳动换位；
 * - 离屏缩放至 12×12 按色度加权提取封面真实主色；
 * - 仅当第一张图片确实位于正文前部（首图前实际文字 ≤ 30 字，自动跳过与标题重复的首行 `# 标题`）
 *   才显示为瀑布流顶部封面，避免把文末/中后段配图强行提到顶部破坏阅读顺序。
 */
object CoverMetaCache {

    private const val MAX_ENTRIES = 240
    const val DEFAULT_ASPECT = 4f / 3f
    const val TALL_PORTRAIT_ASPECT_THRESHOLD = 0.72f
    private const val LEADING_TEXT_CHAR_LIMIT = 30
    private const val HEAD_SCAN_BYTES = 3072

    private data class LeadingCoverEntry(val updatedAt: String, val isLeading: Boolean)

    private val firstImageRe = Regex(
        """!\[[^\]]*]\([^)]+\)|<img\b[^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val blockBreakRe = Regex("""</?(?:div|p|br|li|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val htmlTagRe = Regex("""<[^>]+>""")
    private val mdDecorRe = Regex("""^[#>*\-+\s`]+""")

    private val lock = Any()

    private val aspectMap = object : LinkedHashMap<String, Float>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > MAX_ENTRIES
    }

    private val rawAspectMap = object : LinkedHashMap<String, Float>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > MAX_ENTRIES
    }

    private val rawRgbMap = object : LinkedHashMap<String, IntArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntArray>?): Boolean =
            size > MAX_ENTRIES
    }

    private val leadingCoverMap = object : LinkedHashMap<String, LeadingCoverEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LeadingCoverEntry>?): Boolean =
            size > MAX_ENTRIES * 2
    }

    fun getAspect(key: String): Float? = synchronized(lock) { aspectMap[key] }

    fun putAspect(key: String, width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return DEFAULT_ASPECT
        val raw = width.toFloat() / height.toFloat()
        val clamped = raw.coerceIn(1.25f, 1.90f)
        synchronized(lock) {
            aspectMap[key] = clamped
            rawAspectMap[key] = raw
        }
        return clamped
    }

    fun isTallPortraitRatio(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && (width.toFloat() / height.toFloat()) < TALL_PORTRAIT_ASPECT_THRESHOLD

    fun isTallPortrait(key: String): Boolean = synchronized(lock) {
        rawAspectMap[key]?.let { it < TALL_PORTRAIT_ASPECT_THRESHOLD } ?: false
    }

    fun coverCropAlignment(isTallPortrait: Boolean): Alignment =
        if (isTallPortrait) BiasAlignment(0f, -0.70f) else Alignment.Center

    fun getRawRgb(key: String): IntArray? = synchronized(lock) { rawRgbMap[key] }

    fun putRawRgb(key: String, rgb: IntArray) {
        if (rgb.size < 3) return
        synchronized(lock) { rawRgbMap[key] = rgb }
    }

    /**
     * 判断笔记首图是否位于正文前部（纯函数，可直接跑 JVM 单元测试）：
     * - 仅扫描正文前部，找到首张 Markdown/HTML 图片位置；
     * - 忽略前导空行、HTML 布局标签与和笔记标题重复的首行 `# 标题`；
     * - 仅当图片前实际非空白文字 ≤ 30 字时返回 true。
     */
    fun isLeadingCoverInContent(rawContent: String, noteTitle: String = ""): Boolean {
        if (rawContent.isBlank()) return false
        val match = firstImageRe.find(rawContent) ?: return false
        val prefix = rawContent.substring(0, match.range.first)
        val cleanTitle = noteTitle.trim()
        val lines = prefix
            .replace(blockBreakRe, "\n")
            .replace(htmlTagRe, " ")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .lines()
            .map { it.trim().replace(mdDecorRe, "").trim() }
            .filter { it.isNotEmpty() }

        val effectiveLines = if (cleanTitle.isNotEmpty() && lines.firstOrNull()?.equals(cleanTitle, ignoreCase = true) == true) {
            lines.drop(1)
        } else {
            lines
        }
        val leadingNonWsChars = effectiveLines.sumOf { line -> line.count { !it.isWhitespace() } }
        return leadingNonWsChars <= LEADING_TEXT_CHAR_LIMIT
    }

    /**
     * 在 IO 线程加载笔记列表后立即预热全部含图笔记的「首部封面」判定，保证瀑布流第 0 帧零跳变。
     */
    fun warmLeadingCoverFlags(notes: List<NoteMetadata>, dataDirPath: String) {
        val notesRoot = File(dataDirPath, "notes")
        for (note in notes) {
            if (note.isMasked || note.coverImage.isNullOrBlank() || note.coverIsLeading != null) continue
            val hit = synchronized(lock) { leadingCoverMap[note.id]?.updatedAt == note.updatedAt }
            if (hit) continue
            val file = resolveNoteBodyFile(notesRoot, note)
            val isLeading = if (file != null && file.exists()) {
                val head = runCatching {
                    file.inputStream().use { ins ->
                        val buf = ByteArray(HEAD_SCAN_BYTES)
                        val n = ins.read(buf)
                        if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                    }
                }.getOrDefault("")
                isLeadingCoverInContent(head, note.title)
            } else {
                fallbackLeadingHeuristic(note)
            }
            synchronized(lock) { leadingCoverMap[note.id] = LeadingCoverEntry(note.updatedAt, isLeading) }
        }
    }

    fun putLeadingCoverFlag(noteId: String, updatedAt: String, isLeading: Boolean) {
        if (noteId.isBlank()) return
        synchronized(lock) { leadingCoverMap[noteId] = LeadingCoverEntry(updatedAt, isLeading) }
    }

    fun isCoverAtLeadingPosition(note: NoteMetadata): Boolean {
        if (note.isMasked || note.coverImage.isNullOrBlank()) return false
        note.coverIsLeading?.let { return it }
        val entry = synchronized(lock) { leadingCoverMap[note.id] }
        if (entry != null && entry.updatedAt == note.updatedAt) return entry.isLeading
        return fallbackLeadingHeuristic(note)
    }

    private fun fallbackLeadingHeuristic(note: NoteMetadata): Boolean {
        val cleanPreview = NoteDisplayUtils.displayPreview(note.preview)
        if (cleanPreview.isEmpty()) return true
        val idx = cleanPreview.indexOf("[图片]")
        return idx in 0..LEADING_TEXT_CHAR_LIMIT
    }

    private fun resolveNoteBodyFile(notesRoot: File, note: NoteMetadata): File? {
        if (note.fileName.isBlank()) return null
        if (note.category.isNotBlank()) {
            val nested = File(File(notesRoot, note.category), note.fileName)
            if (nested.exists()) return nested
        }
        val direct = File(notesRoot, note.fileName)
        return if (direct.exists()) direct else null
    }

    /** 对本地文件用高 `inSampleSize` 解码为极小位图采样主色，避免拷贝整张 `HARDWARE` 位图。 */
    fun sampleFileDominantRgb(file: File, cacheKey: String): IntArray? {
        getRawRgb(cacheKey)?.let { return it }
        if (!file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return null
            var sample = 1
            while (maxDim / (sample * 2) >= 32) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val tiny = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            try {
                sampleBitmapDominantRgb(tiny, cacheKey)
            } finally {
                tiny.recycle()
            }
        }.getOrNull()
    }

    /** 12×12 色度加权采样（后台线程调用），1:1 对齐 `sampleImageRawRgb`。 */
    fun sampleBitmapDominantRgb(bitmap: Bitmap, cacheKey: String): IntArray? {
        getRawRgb(cacheKey)?.let { return it }
        return runCatching {
            val safeBmp = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                bitmap
            }
            val scaled = Bitmap.createScaledBitmap(safeBmp, 12, 12, true)
            try {
                val pixels = IntArray(144)
                scaled.getPixels(pixels, 0, 12, 0, 0, 12, 12)
                var rSum = 0.0
                var gSum = 0.0
                var bSum = 0.0
                var weightSum = 0.0
                for (argb in pixels) {
                    val a = (argb ushr 24) and 0xFF
                    if (a < 128) continue
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    val mx = max(r, max(g, b))
                    val mn = min(r, min(g, b))
                    if (mx < 24 || mn > 236) continue
                    val chroma = mx - mn
                    val w = 1.0 + (chroma / 255.0) * 4.0
                    rSum += r * w
                    gSum += g * w
                    bSum += b * w
                    weightSum += w
                }
                if (weightSum <= 0.0) return null
                val rgb = intArrayOf(
                    (rSum / weightSum).roundToInt().coerceIn(0, 255),
                    (gSum / weightSum).roundToInt().coerceIn(0, 255),
                    (bSum / weightSum).roundToInt().coerceIn(0, 255)
                )
                putRawRgb(cacheKey, rgb)
                rgb
            } finally {
                if (scaled !== safeBmp) scaled.recycle()
                if (safeBmp !== bitmap) safeBmp.recycle()
            }
        }.getOrNull()
    }

    /**
     * 棱镜折射色优先级：未防窥且有首部封面主色 → 首枚东方矿物印签色 → 按 noteId 偏移当前主题主色。
     */
    fun resolveCardPrismTint(
        note: NoteMetadata,
        coverRgb: IntArray?,
        accentHex: String,
        isDark: Boolean
    ): Color {
        if (!note.isMasked && coverRgb != null && coverRgb.size >= 3) {
            return MonetEngine.harmonizeGlassTint(
                Color(coverRgb[0], coverRgb[1], coverRgb[2]),
                isDark
            )
        }
        val firstTag = note.tags.firstOrNull { it.isNotBlank() }
        if (firstTag != null) {
            val pigmentColor = TagPigments.forTag(firstTag).color(isDark)
            return MonetEngine.harmonizeGlassTint(pigmentColor, isDark)
        }
        return MonetEngine.deriveCardPrismColor(note.id, accentHex, isDark)
    }

    fun clearForTest() {
        synchronized(lock) {
            aspectMap.clear()
            rawAspectMap.clear()
            rawRgbMap.clear()
            leadingCoverMap.clear()
        }
    }
}
