package com.suji.notes

import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.NoteSearchHitV2
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.ui.state.HomeFilterEngine
import com.suji.notes.ui.state.HomeFilterQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage0FilterAndLocaleTests {

    private fun note(
        id: String,
        title: String,
        preview: String = "",
        category: String = "",
        tags: List<String> = emptyList(),
        pinned: Boolean = false,
        privacy: String = "normal",
        updatedAt: String = "2026-12-03T10:00:00Z"
    ) = NoteMetadata(
        id = id,
        title = title,
        preview = preview,
        category = category,
        tags = tags,
        pinned = pinned,
        privacy = privacy,
        updatedAt = updatedAt
    )

    @Test
    fun maskedNotesNeverLeakPreviewOrFullTextSearchHits() {
        val masked = note(
            id = "m1",
            title = "银行卡信息",
            preview = "秘密口令 998877",
            privacy = "masked"
        )
        val normal = note(
            id = "n1",
            title = "日常",
            preview = "秘密口令 998877"
        )
        val hits = mapOf(
            "m1" to NoteSearchHitV2(id = "m1", snippet = "秘密口令 998877"),
            "n1" to NoteSearchHitV2(id = "n1", snippet = "秘密口令 998877")
        )

        val derived = HomeFilterEngine.compute(
            allNotes = listOf(masked, normal),
            inVaultView = false,
            vaultUnlocked = false,
            filter = HomeFilterQuery(searchQuery = "998877", searchHits = hits)
        )
        assertEquals(listOf("n1"), derived.visibleNotes.map { it.id })

        // 防窥笔记仍可通过标题被查找
        val byTitle = HomeFilterEngine.compute(
            allNotes = listOf(masked, normal),
            inVaultView = false,
            vaultUnlocked = false,
            filter = HomeFilterQuery(searchQuery = "银行卡")
        )
        assertEquals(listOf("m1"), byTitle.visibleNotes.map { it.id })
    }

    @Test
    fun vaultNotesStayInvisibleOutsideUnlockedVault() {
        val secret = note(id = "v1", title = "绝密日记", privacy = "vault", tags = listOf("机密"))
        val pub = note(id = "p1", title = "公开日记", privacy = "normal", tags = listOf("日常"))

        val locked = HomeFilterEngine.compute(
            allNotes = listOf(secret, pub),
            inVaultView = false,
            vaultUnlocked = false,
            filter = HomeFilterQuery()
        )
        assertEquals(listOf("p1"), locked.visibleNotes.map { it.id })
        assertFalse(locked.allNotebookTags.any { it.first == "机密" })

        val unlockedVault = HomeFilterEngine.compute(
            allNotes = listOf(secret, pub),
            inVaultView = true,
            vaultUnlocked = true,
            filter = HomeFilterQuery()
        )
        assertEquals(listOf("v1"), unlockedVault.visibleNotes.map { it.id })
        assertTrue(unlockedVault.allNotebookTags.any { it.first == "机密" })
    }

    @Test
    fun localeManagerNormalizesVariantsReliably() {
        assertEquals("zh-CN", SujiLocaleManager.normalizeTag(null))
        assertEquals("zh-CN", SujiLocaleManager.normalizeTag("zh-CN"))
        assertEquals("zh-HK", SujiLocaleManager.normalizeTag("zh-HK"))
        assertEquals("zh-HK", SujiLocaleManager.normalizeTag("zh_HK"))
        assertEquals("en-US", SujiLocaleManager.normalizeTag("en"))
        assertEquals("en-US", SujiLocaleManager.normalizeTag("en-US"))
    }
}
