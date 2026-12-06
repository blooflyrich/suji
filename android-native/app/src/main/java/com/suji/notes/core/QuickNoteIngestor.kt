package com.suji.notes.core

import android.content.Context
import com.suji.notes.FloatingBubbleStore
import com.suji.notes.SujiApplication
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.media.AnnotatorSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class QuickNoteDrainResult(
    val openNoteId: String? = null,
    val isFreshDraft: Boolean = false,
    val openNewDraft: Boolean = false,
    val didIngest: Boolean = false
)

/**
 * 悬浮速记球直通 Rust 核心入库引擎（1:1 对齐 v3.2.2 `MainWindow.tsx:2558-2745` + `quickTextToPlainHtml`）：
 * - 互斥串行队列防并发乱序；
 * - 完整处理 `updateMode == "open"`（不写库不扰同步）、目标已被删（不建垃圾笔记）、普通笔记 HTML 严格转义；
 * - 仅在图片/音频落盘成功时清理临时文件（失败零数据丢失）；
 * - 暂存冷启动待打开笔记 ID，彻底杜绝悬浮球点“全屏编辑”冷启动丢导航竞态。
 */
object QuickNoteIngestor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()

    @Volatile
    private var pendingOpenResult: QuickNoteDrainResult? = null

    fun consumePendingOpen(): QuickNoteDrainResult? {
        val current = pendingOpenResult
        pendingOpenResult = null
        return current
    }

    fun stashPendingOpen(result: QuickNoteDrainResult) {
        if (!result.openNoteId.isNullOrBlank()) {
            pendingOpenResult = result
        }
    }

    fun drainAsync(
        context: Context,
        onDrained: ((QuickNoteDrainResult) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            val result = drainBlocking(appCtx)
            if (result.didIngest || result.openNewDraft || !result.openNoteId.isNullOrBlank()) {
                if (onDrained != null) {
                    onDrained(result)
                } else if (result.openNewDraft || !result.openNoteId.isNullOrBlank()) {
                    pendingOpenResult = result
                }
            }
        }
    }

    suspend fun drainBlocking(context: Context): QuickNoteDrainResult = withContext(Dispatchers.IO) {
        drainMutex.withLock {
        val raw = FloatingBubbleStore.takePendingJson(context)
        if (raw.isBlank() || raw == "[]") return@withLock QuickNoteDrainResult()

        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return@withLock QuickNoteDrainResult()
        if (arr.length() == 0) return@withLock QuickNoteDrainResult()

        val repo = SujiApplication.instance.repository
        repo.ensureInitialized()

        var openResult = QuickNoteDrainResult()
        var ingestedAny = false
        val stampFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val targetId = obj.optString("targetNoteId", "").trim()
            val updateMode = obj.optString("updateMode", "").trim()
            val titleRaw = obj.optString("title", "").trim()
            val textRaw = obj.optString("text", "")
            val openEditor = obj.optBoolean("openEditor", false)

            val imagePaths = mutableListOf<String>()
            obj.optJSONArray("imagePaths")?.let { ja ->
                for (k in 0 until ja.length()) {
                    val p = ja.optString(k, "").trim()
                    if (p.isNotEmpty() && File(p).exists()) imagePaths.add(p)
                }
            }
            val imageOriginals = mutableMapOf<String, String>()
            obj.optJSONObject("imageOriginals")?.let { jo ->
                val keys = jo.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val orig = jo.optString(key, "").trim()
                    if (orig.isNotEmpty() && File(orig).isFile) imageOriginals[key] = orig
                }
            }
            val audioPaths = mutableListOf<String>()
            obj.optJSONArray("audioPaths")?.let { ja ->
                for (k in 0 until ja.length()) {
                    val p = ja.optString(k, "").trim()
                    if (p.isNotEmpty() && File(p).exists()) audioPaths.add(p)
                }
            }

            if (targetId.isNotEmpty()) {
                val existing = repo.getNote(targetId).getOrNull()
                if (existing == null) {
                    // 目标笔记已被删除：直接跳过，绝不回落新建垃圾笔记
                    continue
                }
                // `updateMode == "open"`：仅打开目标笔记，不触碰内容与 updatedAt
                if (updateMode == "open" && imagePaths.isEmpty() && audioPaths.isEmpty()) {
                    if (openEditor) {
                        openResult = QuickNoteDrainResult(openNoteId = existing.id, isFreshDraft = false)
                    }
                    continue
                }

                val savedImgs = imagePaths.mapNotNull { path ->
                    val saved = repo.saveImageFromPath(existing.id, path).getOrNull()
                    if (saved != null) {
                        backupAndCleanupOriginal(repo, saved, path, imageOriginals[path])
                        runCatching { File(path).delete() }
                    }
                    saved
                }
                val savedAudios = audioPaths.mapNotNull { path ->
                    val saved = repo.saveAudioFromPath(existing.id, path).getOrNull()
                    if (saved != null) runCatching { File(path).delete() }
                    saved
                }

                val nextContent = composeUpdatedContent(
                    existing = existing,
                    updateMode = updateMode,
                    textRaw = textRaw,
                    savedImgs = savedImgs,
                    savedAudios = savedAudios
                )
                val nextTitle = titleRaw.ifBlank { existing.title }
                repo.updateNote(
                    existing.id,
                    SaveNoteRequest(
                        title = nextTitle,
                        content = nextContent,
                        category = existing.category,
                        kind = existing.kind
                    )
                )
                ingestedAny = true
                if (openEditor) {
                    openResult = QuickNoteDrainResult(
                        openNoteId = existing.id,
                        isFreshDraft = false,
                        didIngest = true
                    )
                }
                continue
            }

            // 空白全屏编辑时绝不提前写盘（彻底杜绝触发局域网同步自动补「未命名笔记」或退出闪现「无标题笔记」）
            val isCompletelyEmpty = titleRaw.isBlank() && textRaw.isBlank() && imagePaths.isEmpty() && audioPaths.isEmpty()
            if (isCompletelyEmpty) {
                if (openEditor) {
                    openResult = QuickNoteDrainResult(
                        openNoteId = null,
                        isFreshDraft = true,
                        openNewDraft = true,
                        didIngest = ingestedAny
                    )
                }
                continue
            }
            val kind = "plain"
            val title = when {
                titleRaw.isNotBlank() -> titleRaw
                audioPaths.isNotEmpty() && textRaw.isBlank() -> "语音速记 ${stampFmt.format(Date())}"
                imagePaths.isNotEmpty() && textRaw.isBlank() -> "灵感截屏 ${stampFmt.format(Date())}"
                else -> textRaw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(24)
                    ?: "速记 ${stampFmt.format(Date())}"
            }

            val initialTextContent = if (kind == "plain") quickTextToPlainHtml(textRaw) else textRaw
            val created = repo.createNote(
                SaveNoteRequest(title = title, content = initialTextContent, category = "", kind = kind)
            ).getOrNull() ?: continue
            ingestedAny = true

            if (imagePaths.isNotEmpty() || audioPaths.isNotEmpty()) {
                val savedImgs = imagePaths.mapNotNull { path ->
                    val saved = repo.saveImageFromPath(created.id, path).getOrNull()
                    if (saved != null) {
                        backupAndCleanupOriginal(repo, saved, path, imageOriginals[path])
                        runCatching { File(path).delete() }
                    }
                    saved
                }
                val savedAudios = audioPaths.mapNotNull { path ->
                    val saved = repo.saveAudioFromPath(created.id, path).getOrNull()
                    if (saved != null) runCatching { File(path).delete() }
                    saved
                }
                val fullBody = composeNewContentWithMedia(
                    isPlain = created.isPlain,
                    textRaw = textRaw,
                    savedImgs = savedImgs,
                    savedAudios = savedAudios
                )
                repo.updateNote(
                    created.id,
                    SaveNoteRequest(title = title, content = fullBody, category = "", kind = created.kind)
                )
            }
            if (openEditor) {
                openResult = QuickNoteDrainResult(
                    openNoteId = created.id,
                    isFreshDraft = isCompletelyEmpty,
                    didIngest = true
                )
            }
        }

        if (ingestedAny && !openResult.didIngest) {
            openResult.copy(didIngest = true)
        } else {
            openResult
        }
    }
    }

    private suspend fun backupAndCleanupOriginal(
        repo: SujiRepository,
        savedRef: String,
        editedPath: String,
        originalPath: String?
    ) {
        if (originalPath.isNullOrBlank() || originalPath == editedPath) return
        val origFile = File(originalPath)
        if (!origFile.isFile) return
        val bytes = runCatching { origFile.readBytes() }.getOrNull() ?: return
        if (bytes.isNotEmpty()) {
            runCatching { repo.saveOriginalImage(AnnotatorSpec.backupKeyForImageRef(savedRef), bytes) }
        }
        runCatching { origFile.delete() }
    }

    /** 1:1 复刻 `floatingBubble.ts:406-417` `quickTextToPlainHtml`：严格 HTML 转义 + `<div>` 块级包裹。 */
    fun quickTextToPlainHtml(text: String): String {
        if (text.isBlank()) return ""
        return text
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .split("\n")
            .joinToString("") { line ->
                if (line.isEmpty()) "<div><br></div>"
                else "<div>${PlainHtmlCodec.escapeHtml(line)}</div>"
            }
    }

    private fun buildMediaSnippet(isPlain: Boolean, images: List<String>, audios: List<String>): String {
        val parts = mutableListOf<String>()
        for (img in images) {
            val safe = PlainHtmlCodec.escapeAttr(img)
            parts.add(if (isPlain) """<div><img src="$safe" alt="" /></div>""" else "![]($img)")
        }
        for (aud in audios) {
            val safe = PlainHtmlCodec.escapeAttr(aud)
            parts.add(if (isPlain) """<div><audio src="$safe" controls></audio></div>""" else """<audio src="$safe" controls></audio>""")
        }
        return parts.joinToString(if (isPlain) "" else "\n\n")
    }

    private fun composeNewContentWithMedia(
        isPlain: Boolean,
        textRaw: String,
        savedImgs: List<String>,
        savedAudios: List<String>
    ): String {
        val mediaSnippet = buildMediaSnippet(isPlain, savedImgs, savedAudios)
        if (isPlain) {
            val textHtml = quickTextToPlainHtml(textRaw)
            return buildString {
                // 1:1 v3.2.2：媒体在前、配文在后，末尾附空行方便继续编辑
                if (mediaSnippet.isNotBlank()) append(mediaSnippet)
                if (textHtml.isNotBlank()) {
                    if (isNotEmpty()) append("<div><br></div>")
                    append(textHtml)
                }
                if (isNotEmpty()) append("<div><br></div>")
            }
        }
        return buildString {
            if (mediaSnippet.isNotBlank()) append(mediaSnippet)
            if (textRaw.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(textRaw)
            }
        }
    }

    private fun composeUpdatedContent(
        existing: Note,
        updateMode: String,
        textRaw: String,
        savedImgs: List<String>,
        savedAudios: List<String>
    ): String {
        val mediaSuffix = buildMediaSnippet(existing.isPlain, savedImgs, savedAudios)
        if (existing.isPlain) {
            val textHtml = quickTextToPlainHtml(textRaw)
            return if (updateMode == "replace") {
                buildString {
                    if (mediaSuffix.isNotBlank()) append(mediaSuffix)
                    if (textHtml.isNotBlank()) {
                        if (isNotEmpty()) append("<div><br></div>")
                        append(textHtml)
                    }
                }
            } else {
                buildString {
                    append(existing.content)
                    if (mediaSuffix.isNotBlank()) {
                        if (isNotEmpty()) append("<div><br></div>")
                        append(mediaSuffix)
                    }
                    if (textHtml.isNotBlank()) {
                        if (isNotEmpty()) append("<div><br></div>")
                        append(textHtml)
                    }
                }
            }
        }
        return if (updateMode == "replace") {
            buildString {
                if (mediaSuffix.isNotBlank()) append(mediaSuffix)
                if (textRaw.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(textRaw)
                }
            }
        } else {
            buildString {
                append(existing.content)
                if (mediaSuffix.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(mediaSuffix)
                }
                if (textRaw.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(textRaw)
                }
            }
        }
    }
}
