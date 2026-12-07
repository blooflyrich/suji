package com.suji.notes.ui.state

import com.suji.notes.core.Note
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.home.CoverMetaCache
import com.suji.notes.ui.home.NoteDisplayUtils

/** 本地最近一次落盘回执，用于过滤自身自动保存回流，同时保留远端热同步（铁律 #37）。 */
internal data class LocalSaveStamp(
    val updatedAt: String,
    val wordCount: Int
)

internal fun shouldTriggerExternalReload(
    meta: NoteMetadata,
    prevMeta: NoteMetadata?,
    currentUpdatedAt: String,
    currentTitle: String,
    lastLocalSaveStamp: LocalSaveStamp?
): Boolean {
    if (lastLocalSaveStamp != null &&
        meta.updatedAt == lastLocalSaveStamp.updatedAt &&
        meta.wordCount == lastLocalSaveStamp.wordCount &&
        meta.title == currentTitle
    ) {
        return false
    }
    return meta.updatedAt != currentUpdatedAt ||
        meta.title != currentTitle ||
        (prevMeta != null && (meta.preview != prevMeta.preview || meta.wordCount != prevMeta.wordCount))
}

private const val MAX_INLINE_COVER_DATA_URI_BYTES = 8192
private const val PREVIEW_MAX_CHARS = 160
private const val HEAD_COVER_SCAN_CHARS = 3072

private val ANY_IMG_TOKEN_RE = Regex(
    """!\[[^\]]*]\(\s*(?:<([^>]+)>|([^)\s]+))(?:\s+"[^"]*")?\s*\)|<img\b([^>]*)/?>""",
    RegexOption.IGNORE_CASE
)
private val IMG_SRC_ATTR_RE = Regex(
    """\b(?:data-floral-image|data-floral-src|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
    RegexOption.IGNORE_CASE
)

private fun normalizeValidCoverSrc(raw: String?): String? {
    val trimmed = raw?.trim()?.trim('"', '\'', '<', '>') ?: return null
    if (trimmed.isEmpty()) return null
    val url = if (trimmed.startsWith("data:", ignoreCase = true)) {
        trimmed
    } else {
        trimmed.takeWhile { !it.isWhitespace() }
    }
    if (url.isEmpty()) return null
    val lower = url.lowercase()
    if (lower.startsWith("data:image/")) {
        return if (url.length <= MAX_INLINE_COVER_DATA_URI_BYTES) url else null
    }
    return if (
        lower.startsWith("images/") ||
        lower.startsWith("/images/") ||
        lower.startsWith("attachments/") ||
        lower.startsWith("/attachments/") ||
        lower.startsWith("http://") ||
        lower.startsWith("https://")
    ) url else null
}

private fun extractFirstCoverImage(content: String, plainBlocks: List<PlainBlock>?): String? {
    if (plainBlocks != null) {
        for (b in plainBlocks) {
            if (b is PlainBlock.Image) {
                normalizeValidCoverSrc(b.src)?.let { return it }
            }
        }
        return null
    }
    if (!content.contains("![") && !content.contains("<img", ignoreCase = true)) return null
    for (m in ANY_IMG_TOKEN_RE.findAll(content)) {
        val candidate = if (m.value.startsWith("![")) {
            m.groupValues[1].ifEmpty { m.groupValues[2] }
        } else {
            val attrs = m.groupValues[3]
            IMG_SRC_ATTR_RE.find(attrs)?.let { am ->
                am.groupValues[1].ifEmpty { am.groupValues[2].ifEmpty { am.groupValues[3] } }
            }
        }
        normalizeValidCoverSrc(candidate)?.let { return it }
    }
    return null
}

private val INLINE_DATA_IMAGE_RE = Regex(
    """!\[[^\]]*]\(\s*data:image/[^)]*\)|<img\b[^>]*data:image/[^>]*>""",
    RegexOption.IGNORE_CASE
)

private fun buildCompactPreview(updated: Note, plainBlocks: List<PlainBlock>?): String {
    if (updated.isMasked) return ""
    if (plainBlocks != null) {
        val sb = StringBuilder(PREVIEW_MAX_CHARS + 16)
        for (b in plainBlocks) {
            if (sb.length >= PREVIEW_MAX_CHARS) break
            val piece = when (b) {
                is PlainBlock.Text -> b.text.trim()
                is PlainBlock.Image -> "[图片]"
                is PlainBlock.Audio -> "[语音]"
                is PlainBlock.Divider -> ""
            }
            if (piece.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(piece.take(PREVIEW_MAX_CHARS - sb.length))
        }
        return sb.toString().trim()
    }
    val raw = updated.content
    val source = if (raw.contains("data:image/", ignoreCase = true)) {
        INLINE_DATA_IMAGE_RE.replace(raw, " [图片] ")
    } else raw
    val head = if (source.length > 1200) source.substring(0, 1200) else source
    val clean = NoteDisplayUtils.displayPreview(head)
    return if (clean.length > PREVIEW_MAX_CHARS) clean.substring(0, PREVIEW_MAX_CHARS) else clean
}

/** 常规本地正文保存后原地构造更新后的 `NoteMetadata` 及首部封面判定，跳过 4 次 JNI 全库重拉。 */
internal fun patchMetadataFromSavedNote(
    existing: NoteMetadata,
    updated: Note,
    plainBlocks: List<PlainBlock>? = null
): Pair<NoteMetadata, Boolean?> {
    val cover = extractFirstCoverImage(updated.content, plainBlocks)
    val hasAudio = plainBlocks?.any { it is PlainBlock.Audio }
        ?: updated.content.contains("<audio", ignoreCase = true)
    val preview = buildCompactPreview(updated, plainBlocks)
    val isLeading = if (!existing.isMasked && updated.privacy != "masked" && !cover.isNullOrBlank()) {
        val raw = updated.content
        val cleanedForHead = if (raw.contains("data:image/", ignoreCase = true)) {
            INLINE_DATA_IMAGE_RE.replace(raw, "")
        } else raw
        val head = if (cleanedForHead.length > HEAD_COVER_SCAN_CHARS) {
            cleanedForHead.substring(0, HEAD_COVER_SCAN_CHARS)
        } else cleanedForHead
        CoverMetaCache.isLeadingCoverInContent(head, updated.title)
    } else null
    val patched = existing.copy(
        title = updated.title,
        fileName = updated.fileName.ifBlank { existing.fileName },
        category = updated.category,
        updatedAt = updated.updatedAt,
        wordCount = updated.wordCount,
        preview = preview,
        kind = updated.kind,
        pinned = updated.pinned,
        coverImage = cover,
        coverIsLeading = isLeading,
        tags = updated.tags,
        hasAudio = hasAudio,
        privacy = updated.privacy
    )
    return patched to isLeading
}
