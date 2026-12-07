package com.suji.notes.core

import android.content.Context
import com.suji.notes.FloatingBubbleStore
import com.suji.notes.ui.editor.PlainHtmlCodec
import kotlinx.serialization.Serializable

data class QuickNoteDrainResult(
    val openNoteId: String? = null,
    val isFreshDraft: Boolean = false,
    val openNewDraft: Boolean = false,
    val didIngest: Boolean = false,
    val processedCount: Int = 0,
    val failedCount: Int = 0,
    val missingTargetCount: Int = 0,
    val lastError: String? = null
)

@Serializable
internal data class PendingQuickNoteItem(
    val id: String = "",
    val targetNoteId: String? = null,
    val updateMode: String? = null,
    val title: String = "",
    val text: String = "",
    val imagePaths: List<String> = emptyList(),
    val imageOriginals: Map<String, String> = emptyMap(),
    val preservedMediaTags: Map<String, String> = emptyMap(),
    val audioPaths: List<String> = emptyList(),
    val openEditor: Boolean = false,
    val createdAt: Long = 0L
)

internal interface QuickNoteQueueStore {
    fun peekPendingJson(): String
    fun removeProcessed(processedIds: Set<String>)
}

internal interface QuickNoteRepositoryAdapter {
    suspend fun ensureInitialized(): Result<Boolean>
    suspend fun getNote(id: String): Result<Note>
    suspend fun createNote(request: SaveNoteRequest): Result<Note>
    suspend fun updateNote(id: String, request: SaveNoteRequest): Result<Note>
    suspend fun saveImageFromPath(noteId: String, filePath: String): Result<String>
    suspend fun saveAudioFromPath(noteId: String, filePath: String): Result<String>
    suspend fun saveOriginalImage(name: String, bytes: ByteArray): Result<String>
    suspend fun triggerSyncIfNeeded()
}

internal class AndroidQuickNoteQueueStore(
    private val context: Context
) : QuickNoteQueueStore {
    override fun peekPendingJson(): String = FloatingBubbleStore.peekPendingJson(context)

    override fun removeProcessed(processedIds: Set<String>) {
        if (processedIds.isNotEmpty()) {
            FloatingBubbleStore.removePendingItems(context, processedIds)
        }
    }
}

internal class SujiQuickNoteRepositoryAdapter(
    private val repo: SujiRepository
) : QuickNoteRepositoryAdapter {
    override suspend fun ensureInitialized(): Result<Boolean> = repo.ensureInitialized()
    override suspend fun getNote(id: String): Result<Note> = repo.getNote(id)
    override suspend fun createNote(request: SaveNoteRequest): Result<Note> = repo.createNote(request)
    override suspend fun updateNote(id: String, request: SaveNoteRequest): Result<Note> =
        repo.updateNote(id, request, suppressBroadcast = false)

    override suspend fun saveImageFromPath(noteId: String, filePath: String): Result<String> =
        repo.saveImageFromPath(noteId, filePath)

    override suspend fun saveAudioFromPath(noteId: String, filePath: String): Result<String> =
        repo.saveAudioFromPath(noteId, filePath)

    override suspend fun saveOriginalImage(name: String, bytes: ByteArray): Result<String> =
        repo.saveOriginalImage(name, bytes)

    override suspend fun triggerSyncIfNeeded() {
        runCatching { repo.triggerSync() }
    }
}

internal object QuickNoteContentComposer {

    /** 1:1 复刻 `floatingBubble.ts:406-417` `quickTextToPlainHtml`：严格 HTML 转义 + `<div>` 块级包裹，并无损还原占位媒体标签。 */
    fun quickTextToPlainHtml(
        text: String,
        preservedMediaTags: Map<String, String> = emptyMap()
    ): String {
        if (text.isBlank()) return ""
        val normalized = text
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        if (preservedMediaTags.isEmpty()) {
            return normalized
                .split("\n")
                .joinToString("") { line ->
                    if (line.isEmpty()) "<div><br></div>"
                    else "<div>${PlainHtmlCodec.escapeHtml(line)}</div>"
                }
        }
        val placeholderRegex = Regex(
            preservedMediaTags.keys
                .sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) }
        )
        return normalized
            .split("\n")
            .joinToString("") { line ->
                val exact = preservedMediaTags[line.trim()]
                if (exact != null) {
                    "<div>$exact</div>"
                } else if (line.isEmpty()) {
                    "<div><br></div>"
                } else {
                    val inner = renderLineWithPreservedMedia(line, placeholderRegex, preservedMediaTags)
                    "<div>$inner</div>"
                }
            }
    }

    private fun renderLineWithPreservedMedia(
        line: String,
        placeholderRegex: Regex,
        preservedMediaTags: Map<String, String>
    ): String {
        val sb = StringBuilder()
        var cursor = 0
        for (match in placeholderRegex.findAll(line)) {
            if (match.range.first > cursor) {
                sb.append(PlainHtmlCodec.escapeHtml(line.substring(cursor, match.range.first)))
            }
            val rawTag = preservedMediaTags[match.value]
            sb.append(rawTag ?: PlainHtmlCodec.escapeHtml(match.value))
            cursor = match.range.last + 1
        }
        if (cursor < line.length) {
            sb.append(PlainHtmlCodec.escapeHtml(line.substring(cursor)))
        }
        return sb.toString()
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

    fun composeNewContentWithMedia(
        isPlain: Boolean,
        textRaw: String,
        savedImgs: List<String>,
        savedAudios: List<String>
    ): String {
        val mediaSnippet = buildMediaSnippet(isPlain, savedImgs, savedAudios)
        if (isPlain) {
            val textHtml = quickTextToPlainHtml(textRaw)
            return buildString {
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

    fun composeUpdatedContent(
        existing: Note,
        updateMode: String,
        textRaw: String,
        savedImgs: List<String>,
        savedAudios: List<String>,
        preservedMediaTags: Map<String, String> = emptyMap()
    ): String {
        val mediaSuffix = buildMediaSnippet(existing.isPlain, savedImgs, savedAudios)
        if (existing.isPlain) {
            val textHtml = quickTextToPlainHtml(textRaw, preservedMediaTags)
            return if (updateMode == "replace") {
                buildString {
                    if (textHtml.isNotBlank()) append(textHtml)
                    if (mediaSuffix.isNotBlank()) {
                        if (isNotEmpty()) append("<div><br></div>")
                        append(mediaSuffix)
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
                if (textRaw.isNotBlank()) append(textRaw)
                if (mediaSuffix.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(mediaSuffix)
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
