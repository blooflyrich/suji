package com.suji.notes.core

import com.suji.notes.R
import kotlinx.serialization.Serializable

@Serializable
data class NoteSnapshotMeta(
    val snapshotId: String,
    val noteId: String,
    val createdAtMs: Long = 0L,
    val source: String = "",
    val actor: String = "",
    val title: String = "",
    val category: String = "",
    val kind: String = "markdown",
    val tags: List<String> = emptyList(),
    val contentHash: String = "",
    val byteSize: Long = 0L
)

@Serializable
data class NoteSnapshot(
    val snapshotId: String,
    val noteId: String,
    val createdAtMs: Long = 0L,
    val source: String = "",
    val actor: String = "",
    val title: String = "",
    val category: String = "",
    val kind: String = "markdown",
    val tags: List<String> = emptyList(),
    val privacy: String = "",
    val contentHash: String = "",
    val content: String = ""
)

data class SnapshotDiffSummary(
    val addedLines: Int,
    val removedLines: Int,
    val identical: Boolean
)

object SnapshotDiffHelper {
    private val HTML_IMG_RE = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val HTML_AUDIO_RE = Regex("<audio\\b[^>]*>[\\s\\S]*?</audio>", RegexOption.IGNORE_CASE)
    private val HTML_HR_RE = Regex("<hr\\b[^>]*\\/?>", RegexOption.IGNORE_CASE)
    private val HTML_BR_RE = Regex("<br\\s*\\/?>", RegexOption.IGNORE_CASE)
    private val HTML_BLOCK_CLOSE_RE = Regex("</(?:p|div|li|h[1-6]|blockquote|tr)>", RegexOption.IGNORE_CASE)
    private val HTML_LI_OPEN_RE = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val HTML_TAG_RE = Regex("<[^>]+>")

    fun normalizeForDisplay(content: String, kind: String): String {
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
        if (kind != "plain") return normalized
        return normalized
            .replace(HTML_IMG_RE, "\n[图片]\n")
            .replace(HTML_AUDIO_RE, "\n[录音]\n")
            .replace(HTML_HR_RE, "\n---\n")
            .replace(HTML_BR_RE, "\n")
            .replace(HTML_BLOCK_CLOSE_RE, "\n")
            .replace(HTML_LI_OPEN_RE, "• ")
            .replace(HTML_TAG_RE, "")
            .replace("&nbsp;", " ")
            .replace("&#160;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    fun summarizeDiff(snapshotContent: String, currentContent: String, kind: String): SnapshotDiffSummary {
        val snapText = normalizeForDisplay(snapshotContent, kind)
        val curText = normalizeForDisplay(currentContent, kind)
        val snapLines = if (snapText.isEmpty()) emptyList() else snapText.split('\n')
        val curLines = if (curText.isEmpty()) emptyList() else curText.split('\n')
        if (snapLines == curLines) return SnapshotDiffSummary(0, 0, true)

        var prefix = 0
        while (prefix < snapLines.size && prefix < curLines.size && snapLines[prefix] == curLines[prefix]) {
            prefix++
        }
        var suffix = 0
        while (suffix < snapLines.size - prefix &&
            suffix < curLines.size - prefix &&
            snapLines[snapLines.size - 1 - suffix] == curLines[curLines.size - 1 - suffix]
        ) {
            suffix++
        }
        val added = (snapLines.size - prefix - suffix).coerceAtLeast(0)
        val removed = (curLines.size - prefix - suffix).coerceAtLeast(0)
        return SnapshotDiffSummary(added, removed, added == 0 && removed == 0)
    }

    fun sourceLabelRes(source: String): Int = when (source) {
        "mcp_append" -> R.string.tr_snapshots_source_mcp_append
        "mcp_tags" -> R.string.tr_snapshots_source_mcp_tags
        "mcp_todo" -> R.string.tr_snapshots_source_mcp_todo
        "pre_restore" -> R.string.tr_snapshots_source_pre_restore
        "manual" -> R.string.tr_snapshots_source_manual
        else -> R.string.tr_snapshots_source_unknown
    }
}
