package com.suji.notes.core

import java.io.File
import java.net.URLDecoder

/**
 * 线程安全的本地媒体路径 LRU 解析器（容量 256）：
 * - 仅缓存磁盘上真实存在的文件，避免把尚未同步到位的附件负缓存；
 * - 清理未使用图片或彻底删除笔记时主动失效对应缓存项。
 */
internal class MediaFileResolver(
    private val dataDirProvider: () -> String,
    private val maxEntries: Int = 256
) {
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, File>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, File>?): Boolean =
            size > maxEntries
    }

    fun resolve(relativePath: String): File {
        val rawKey = relativePath.trim()
        if (rawKey.isNotEmpty()) {
            synchronized(lock) { cache[rawKey] }?.let { cached -> return cached }
        }

        val dataDirPath = dataDirProvider()
        var cleaned = rawKey.replace('\\', '/')
        // 兼容旧版 Tauri asset URL 或 file:// 路径
        cleaned = when {
            cleaned.startsWith("asset://localhost/", ignoreCase = true) ->
                cleaned.substringAfter("asset://localhost/")
            cleaned.startsWith("http://asset.localhost/", ignoreCase = true) ->
                cleaned.substringAfter("http://asset.localhost/")
            cleaned.startsWith("https://asset.localhost/", ignoreCase = true) ->
                cleaned.substringAfter("https://asset.localhost/")
            cleaned.startsWith("file://", ignoreCase = true) ->
                cleaned.removePrefix("file://")
            else -> cleaned
        }
        if (cleaned.contains('%')) {
            cleaned = runCatching { URLDecoder.decode(cleaned, "UTF-8") }.getOrDefault(cleaned)
        }
        cleaned = cleaned.removePrefix("./").removePrefix("/")

        val absCandidate = File("/$cleaned")
        val resolved = when {
            cleaned.startsWith(dataDirPath.removePrefix("/")) && absCandidate.exists() -> absCandidate
            else -> {
                val direct = File(dataDirPath, cleaned)
                if (direct.exists()) {
                    direct
                } else {
                    val altNotes = File(File(dataDirPath, "notes"), cleaned)
                    if (altNotes.exists()) altNotes else null
                }
            }
        }
        if (resolved != null) {
            if (rawKey.isNotEmpty()) {
                synchronized(lock) { cache[rawKey] = resolved }
            }
            return resolved
        }
        return File(dataDirPath, cleaned)
    }

    fun invalidateForNote(noteId: String) {
        if (noteId.isBlank()) return
        val needle = "/$noteId/"
        val prefixA = "images/$noteId/"
        val prefixB = "audio/$noteId/"
        synchronized(lock) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val k = entry.key.replace('\\', '/')
                val p = entry.value.path.replace('\\', '/')
                if (k.startsWith(prefixA) || k.startsWith(prefixB) || k.contains(needle) || p.contains(needle)) {
                    it.remove()
                }
            }
        }
    }

    fun invalidatePaths(paths: Collection<String>) {
        if (paths.isEmpty()) return
        val normalized = paths.map { it.trim().replace('\\', '/').substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
        if (normalized.isEmpty()) return
        synchronized(lock) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.name in normalized) it.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) { cache.clear() }
    }
}
