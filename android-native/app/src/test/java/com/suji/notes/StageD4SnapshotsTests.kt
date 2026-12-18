package com.suji.notes

import com.suji.notes.core.NoteSnapshot
import com.suji.notes.core.NoteSnapshotMeta
import com.suji.notes.core.SnapshotDiffHelper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageD4SnapshotsTests {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun snapshotModelsMatchRustCamelCaseContract() {
        val metaRaw = """
            {
              "snapshotId": "1765540000000_abcd1234_mcp_append",
              "noteId": "note-1",
              "createdAtMs": 1765540000000,
              "source": "mcp_append",
              "actor": "mcp:antigravity",
              "title": "项目周报",
              "category": "工作",
              "kind": "markdown",
              "tags": ["周报", "AI整理"],
              "contentHash": "deadbeef",
              "byteSize": 512
            }
        """.trimIndent()
        val meta = json.decodeFromString(NoteSnapshotMeta.serializer(), metaRaw)
        assertEquals("1765540000000_abcd1234_mcp_append", meta.snapshotId)
        assertEquals("mcp_append", meta.source)
        assertEquals(listOf("周报", "AI整理"), meta.tags)
        assertEquals(512L, meta.byteSize)

        val detailRaw = """
            {
              "snapshotId": "1765540000000_abcd1234_pre_restore",
              "noteId": "note-1",
              "createdAtMs": 1765540000001,
              "source": "pre_restore",
              "actor": "user",
              "title": "项目周报",
              "category": "工作",
              "kind": "plain",
              "tags": [],
              "privacy": "masked",
              "contentHash": "cafe",
              "content": "<p>第一段</p><p>第二段</p>"
            }
        """.trimIndent()
        val detail = json.decodeFromString(NoteSnapshot.serializer(), detailRaw)
        assertEquals("masked", detail.privacy)
        assertEquals("plain", detail.kind)
        assertEquals("第一段\n第二段", SnapshotDiffHelper.normalizeForDisplay(detail.content, detail.kind))
    }

    @Test
    fun snapshotDiffHelperSummarizesChangesAndMapsSources() {
        val same = SnapshotDiffHelper.summarizeDiff("line1\nline2", "line1\nline2", "markdown")
        assertTrue(same.identical)
        assertEquals(0, same.addedLines)
        assertEquals(0, same.removedLines)

        val changed = SnapshotDiffHelper.summarizeDiff("line1\nold\nline3", "line1\nnew1\nnew2\nline3", "markdown")
        assertFalse(changed.identical)
        assertEquals(1, changed.addedLines)
        assertEquals(2, changed.removedLines)

        assertEquals(R.string.tr_snapshots_source_mcp_append, SnapshotDiffHelper.sourceLabelRes("mcp_append"))
        assertEquals(R.string.tr_snapshots_source_pre_restore, SnapshotDiffHelper.sourceLabelRes("pre_restore"))
        assertEquals(R.string.tr_snapshots_source_unknown, SnapshotDiffHelper.sourceLabelRes("other"))
    }
}
