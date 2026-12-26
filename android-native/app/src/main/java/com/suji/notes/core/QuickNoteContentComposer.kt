package com.suji.notes.core

import android.content.Context
import com.suji.notes.FloatingBubbleStore
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.theme.normalizeTag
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

data class QuickThoughtPayload(
    val title: String,
    val content: String,
    val kind: String,
    val extractedTags: List<String>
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
    suspend fun getDefaultNoteKind(): String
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
    override suspend fun getDefaultNoteKind(): String {
        val fromConfig = runCatching { repo.loadConfig().getOrNull()?.defaultNoteKind }
            .getOrNull()
            ?.takeIf { it == "plain" || it == "markdown" }
        return QuickNoteContentComposer.normalizeQuickKind(fromConfig ?: repo.getDefaultNoteKind())
    }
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

    fun normalizeQuickKind(rawKind: String?): String =
        if (rawKind?.trim() == "plain") "plain" else "markdown"

    fun composeInitialNewContent(isPlain: Boolean, textRaw: String): String =
        if (isPlain) quickTextToPlainHtml(textRaw)
        else textRaw.replace("\r\n", "\n").replace("\r", "\n")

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
            val mdDest = if (img.any { it.isWhitespace() || it == '(' || it == ')' }) "<$img>" else img
            parts.add(if (isPlain) """<div><img src="$safe" alt="" /></div>""" else "![]($mdDest)")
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
        val normalizedText = textRaw.replace("\r\n", "\n").replace("\r", "\n")
        return buildString {
            if (mediaSnippet.isNotBlank()) append(mediaSnippet)
            if (normalizedText.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(normalizedText)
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

    private val WHITESPACE_RE = Regex("""\s+""")

    fun extractInlineTags(rawText: String): List<String> {
        val plain = stripUrlsForTags(stripCodeAndHtmlForTags(rawText))
        val found = LinkedHashMap<String, String>()
        var i = 0
        while (i < plain.length) {
            if (plain[i] != '#' && plain[i] != '＃') {
                i++
                continue
            }
            val prevOk = i == 0 || isTagLeadBoundary(plain[i - 1])
            if (!prevOk || i + 1 >= plain.length || !plain[i + 1].isLetterOrDigit()) {
                i++
                continue
            }
            var j = i + 1
            while (j < plain.length && isTagBodyChar(plain[j])) j++
            val candidate = plain.substring(i + 1, j).trim('/', '／')
            val allAsciiDigits = candidate.isNotEmpty() && candidate.all { it in '0'..'9' }
            if (candidate.isNotEmpty() && !allAsciiDigits && !isHexColorLike(candidate)) {
                val norm = normalizeTag(candidate)
                if (norm.isNotEmpty()) found.putIfAbsent(norm.lowercase(), norm)
            }
            i = j
        }
        return found.values.toList()
    }

    fun composeQuickThought(rawText: String, defaultNoteKind: String): QuickThoughtPayload? {
        val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isEmpty()) return null
        val kind = if (defaultNoteKind == "plain") "plain" else "markdown"
        val tags = extractInlineTags(normalized)
        val firstLine = normalized.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val cleanLine = stripUrlsForTags(firstLine)
        val cleanFirstLine = stripStandaloneInlineTags(cleanLine).replace(WHITESPACE_RE, " ").trim()
        val title = (cleanFirstLine.ifEmpty { firstLine }).take(24)
        val content = if (kind == "plain") quickTextToPlainHtml(normalized) else normalized
        return QuickThoughtPayload(title = title, content = content, kind = kind, extractedTags = tags)
    }

    private fun stripCodeAndHtmlForTags(content: String): String {
        val cleaned = StringBuilder(content.length)
        var inFence = false
        for (line in content.lineSequence()) {
            val trimmedStart = line.trimStart()
            if (trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~")) {
                inFence = !inFence
                cleaned.append('\n')
                continue
            }
            if (inFence) {
                cleaned.append('\n')
                continue
            }
            var rest = trimmedStart
            var hashes = 0
            while (hashes < rest.length && rest[hashes] == '#') hashes++
            if (hashes in 1..6) {
                val after = rest.substring(hashes)
                if (after.isEmpty() || after[0] == ' ' || after[0] == '\t') {
                    rest = after.trimStart()
                }
            }
            cleaned.append(rest).append('\n')
        }
        val plain = StringBuilder(cleaned.length)
        var inHtml = false
        var inCode = false
        for (ch in cleaned) {
            if (inHtml) {
                if (ch == '>') {
                    inHtml = false
                    plain.append(' ')
                }
                continue
            }
            if (ch == '<' && !inCode) {
                inHtml = true
                plain.append(' ')
                continue
            }
            if (ch == '`') {
                inCode = !inCode
                plain.append(' ')
                continue
            }
            if (!inCode) plain.append(ch)
        }
        return plain.toString()
    }

    private fun stripUrlsForTags(plain: String): String {
        if (!plain.contains("http", ignoreCase = true)) return plain
        val out = StringBuilder(plain.length)
        var i = 0
        while (i < plain.length) {
            val matchLen = when {
                plain.regionMatches(i, "https://", 0, 8, ignoreCase = true) -> 8
                plain.regionMatches(i, "http://", 0, 7, ignoreCase = true) -> 7
                else -> 0
            }
            if (matchLen > 0) {
                out.append(' ')
                i += matchLen
                while (i < plain.length && !isUrlTerminatorForTags(plain[i])) i++
                continue
            }
            out.append(plain[i])
            i++
        }
        return out.toString()
    }

    private fun isUrlTerminatorForTags(ch: Char): Boolean =
        ch.isWhitespace() || ch in charArrayOf(')', ']', '>', '"', '\'', '）', '】', '》', '，', '。', '、', '；', '！', '？')

    private fun stripStandaloneInlineTags(line: String): String {
        val sb = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            if ((line[i] == '#' || line[i] == '＃') && (i == 0 || isTagLeadBoundary(line[i - 1])) &&
                i + 1 < line.length && line[i + 1].isLetterOrDigit()
            ) {
                var j = i + 1
                while (j < line.length && isTagBodyChar(line[j])) j++
                val candidate = line.substring(i + 1, j).trim('/', '／')
                val allAsciiDigits = candidate.isNotEmpty() && candidate.all { it in '0'..'9' }
                if (candidate.isNotEmpty() && !allAsciiDigits && !isHexColorLike(candidate)) {
                    i = j
                    continue
                }
            }
            sb.append(line[i])
            i++
        }
        return sb.toString()
    }

    private fun isTagLeadBoundary(ch: Char): Boolean =
        ch.isWhitespace() || ch.code > 0x7F || ch in charArrayOf('(', '[', '{', ',', ';', ':', '!', '?', '"', '\'', ')', ']', '}')

    private fun isTagBodyChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '/' || ch == '／'

    private fun isHexColorLike(token: String): Boolean {
        if (token.length !in intArrayOf(3, 4, 6, 8)) return false
        return token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
