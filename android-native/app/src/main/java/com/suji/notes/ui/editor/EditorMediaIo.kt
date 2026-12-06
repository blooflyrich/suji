package com.suji.notes.ui.editor

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.webkit.MimeTypeMap
import com.suji.notes.FloatingBubbleService
import com.suji.notes.FloatingBubbleStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 编辑器图片相册读取、系统剪贴板图片识别（含文件头魔数嗅探）与悬浮球收起工具。
 */
object EditorMediaIo {

    private const val MAX_IMAGE_BYTES = 20 * 1024 * 1024

    fun hasClipboardImage(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@runCatching false
        val clip = cm.primaryClip ?: return@runCatching false
        if (clip.itemCount <= 0) return@runCatching false
        if (clip.description?.hasMimeType("image/*") == true) return@runCatching true
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val uri = item.uri ?: continue
            val mime = context.contentResolver.getType(uri).orEmpty()
            if (mime.startsWith("image/", ignoreCase = true)) return@runCatching true
            val streamTypes = runCatching { context.contentResolver.getStreamTypes(uri, "image/*") }.getOrNull()
            if (!streamTypes.isNullOrEmpty()) return@runCatching true
            if (item.text.isNullOrEmpty() && item.htmlText.isNullOrEmpty() &&
                (uri.scheme == "content" || uri.scheme == "file")
            ) return@runCatching true
        }
        false
    }.getOrDefault(false)

    suspend fun readImageUriBytes(context: Context, uri: Uri): Pair<String, ByteArray>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val cr = context.contentResolver
                val mime = cr.getType(uri).orEmpty()
                val stream: InputStream = runCatching {
                    cr.openTypedAssetFileDescriptor(uri, "image/*", null)?.createInputStream()
                }.getOrNull() ?: cr.openInputStream(uri) ?: return@runCatching null
                readImageStreamBytes(stream, mime)
            }.getOrNull()
        }

    suspend fun readImageStreamBytes(stream: InputStream, fallbackMime: String = ""): Pair<String, ByteArray>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = stream.use { readStreamBounded(it, MAX_IMAGE_BYTES) } ?: return@runCatching null
                if (bytes.isEmpty()) return@runCatching null
                val ext = sniffImageExtension(bytes, fallbackMime) ?: return@runCatching null
                ext to bytes
            }.getOrNull()
        }

    /** 上限截断读取（超过 `maxBytes` 立即终止，避免超大文件整包读入触发 OOM）。 */
    internal fun readStreamBounded(stream: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024).coerceAtLeast(256))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val limit = minOf(buf.size, maxBytes + 1 - total)
            if (limit <= 0) return null
            val read = stream.read(buf, 0, limit)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    suspend fun readClipboardImageBytes(context: Context): Pair<String, ByteArray>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@runCatching null
                val clip = cm.primaryClip ?: return@runCatching null
                if (clip.itemCount <= 0) return@runCatching null
                for (i in 0 until clip.itemCount) {
                    val uri = clip.getItemAt(i)?.uri ?: continue
                    val loaded = readImageUriBytes(context, uri)
                    if (loaded != null) return@runCatching loaded
                }
                null
            }.getOrNull()
        }

    fun sniffImageExtension(bytes: ByteArray, fallbackMime: String = ""): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "png"
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return "jpg"
        if (bytes.size >= 6 &&
            bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()
        ) return "gif"
        if (bytes.size >= 12 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        ) return "webp"
        if (bytes.size >= 2 && bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()) return "bmp"
        if (bytes.size >= 12 &&
            bytes[4] == 0x66.toByte() && bytes[5] == 0x74.toByte() &&
            bytes[6] == 0x79.toByte() && bytes[7] == 0x70.toByte()
        ) return "jpg"
        if (fallbackMime.startsWith("image/", ignoreCase = true)) {
            return extensionFromMime(fallbackMime)
        }
        return null
    }

    fun collapseToFloatingBubble(context: Context, onToast: (String) -> Unit) {
        if (!FloatingBubbleService.canDrawOverlays(context)) {
            onToast("请先授予悬浮窗显示权限")
            return
        }
        FloatingBubbleStore.setTemporarilyDismissed(context, false)
        FloatingBubbleService.start(context, showBubble = true)
        context.findActivity()?.moveTaskToBack(true)
    }

    private fun extensionFromMime(mime: String): String {
        val mapped = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.lowercase())
        return when (mapped?.lowercase()) {
            "jpeg", "jpg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            "gif" -> "gif"
            else -> "png"
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}

/**
 * 编辑器图片真实宽高比内存缓存（零全图解码）：
 * - 在 `EditorSessionController.loadInitial()` IO 阶段用 `inJustDecodeBounds` + `ExifInterface` 预读正文内本地图片真实宽高比；
 * - 保证 `ResizableNoteImageBlock` 第 0 帧即以最终画廊比例与真实高度排版，彻底消灭首图从 82% 缩到 42%~66% 的 1 帧闪烁残影。
 */
object EditorImageAspectCache {

    private const val MAX_ENTRIES = 256
    private const val MAX_PREWARM_PER_NOTE = 32
    internal const val PRIORITY_PREWARM_COUNT = 6
    private val MD_IMG_RE = Regex("""!\[[^\]]*]\(\s*(?:<([^>]+)>|([^)\s]+))""")
    private val HTML_IMG_TAG_RE = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_IMG_SRC_RE = Regex("""(?:data-floral-src|src)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    private val lock = Any()
    private val map = object : LinkedHashMap<String, Float>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean = size > MAX_ENTRIES
    }

    fun get(key: String): Float? = synchronized(lock) { map[key] }

    fun put(key: String, aspect: Float) {
        if (!aspect.isFinite() || aspect !in 0.01f..100f) return
        synchronized(lock) { map[key] = aspect }
    }

    internal fun extractLocalImageRefs(content: String): List<String> {
        if (content.isBlank()) return emptyList()
        val hasMdImg = content.contains("![")
        val hasHtmlImg = content.contains("<img", ignoreCase = true)
        if (!hasMdImg && !hasHtmlImg) return emptyList()
        val seen = LinkedHashSet<String>()
        fun accept(raw: String) {
            val s = raw.trim()
            if (s.isEmpty() || s.startsWith("http://", true) || s.startsWith("https://", true) || s.startsWith("data:", true)) return
            if (seen.size < MAX_PREWARM_PER_NOTE) seen.add(s)
        }
        if (hasMdImg) {
            MD_IMG_RE.findAll(content).forEach { m ->
                accept(m.groupValues[1].ifEmpty { m.groupValues[2] })
            }
        }
        if (hasHtmlImg) {
            HTML_IMG_TAG_RE.findAll(content).forEach { tag ->
                HTML_IMG_SRC_RE.find(tag.value)?.let { m -> accept(m.groupValues[1]) }
            }
        }
        return seen.toList()
    }

    suspend fun prewarmFromContent(content: String, resolveMediaFile: (String) -> File) {
        withContext(Dispatchers.IO) {
            val refs = extractLocalImageRefs(content)
            for (ref in refs) {
                warmFileSync(resolveMediaFile(ref))
            }
        }
    }

    /** 在 IO 线程提取本地图片引用并优先预热前 `priorityCount` 张首屏图，返回余下待后台预热的引用。 */
    suspend fun prewarmPriorityAndReturnRemaining(
        content: String,
        resolveMediaFile: (String) -> File,
        priorityCount: Int = PRIORITY_PREWARM_COUNT
    ): List<String> = withContext(Dispatchers.IO) {
        val refs = extractLocalImageRefs(content)
        if (refs.isEmpty()) return@withContext emptyList()
        val headCount = minOf(priorityCount.coerceAtLeast(0), refs.size)
        for (i in 0 until headCount) {
            warmFileSync(resolveMediaFile(refs[i]))
        }
        if (headCount < refs.size) refs.subList(headCount, refs.size) else emptyList()
    }

    suspend fun prewarmRefs(refs: List<String>, resolveMediaFile: (String) -> File) {
        if (refs.isEmpty()) return
        withContext(Dispatchers.IO) {
            for (ref in refs) {
                warmFileSync(resolveMediaFile(ref))
            }
        }
    }

    suspend fun warmFile(file: File) {
        withContext(Dispatchers.IO) { warmFileSync(file) }
    }

    private fun warmFileSync(file: File) {
        val key = file.absolutePath
        if (get(key) != null || !file.isFile) return
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(key, opts)
            var w = opts.outWidth
            var h = opts.outHeight
            if (w <= 0 || h <= 0) return@runCatching
            val ext = file.extension.lowercase()
            if (ext == "jpg" || ext == "jpeg" || ext == "webp" || ext == "heic" || ext == "heif") {
                val orient = runCatching {
                    ExifInterface(key).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                if (orient == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orient == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orient == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orient == ExifInterface.ORIENTATION_TRANSVERSE
                ) {
                    val tmp = w; w = h; h = tmp
                }
            }
            put(key, w.toFloat() / h.toFloat())
        }
    }
}
