package com.suji.notes

import com.suji.notes.core.CleanAllUnusedImagesResult
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.SyncSettings
import com.suji.notes.ui.settings.SettingsSystemHelper
import com.suji.notes.ui.settings.SliderAxisDecision
import com.suji.notes.ui.settings.UpdateCheckResult
import com.suji.notes.ui.settings.decideSliderDragAxis
import com.suji.notes.ui.settings.isScrollSettleGuarded
import com.suji.notes.ui.trash.TrashPrivacyFilter
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage4ASettingsTrashAboutTests {

    private fun trashNote(
        id: String,
        title: String = "",
        preview: String = "",
        privacy: String = "",
        deletedAt: Long? = 1_764_850_000_000L
    ) = NoteMetadata(
        id = id,
        title = title,
        preview = preview,
        privacy = privacy,
        deletedAt = deletedAt
    )

    @Test
    fun trashPrivacyFilterHidesVaultNotesWhenLockedAndProtectsMaskedPreview() {
        val normal = trashNote(id = "n1", title = "周报", preview = "本周进展顺利")
        val masked = trashNote(id = "m1", title = "", preview = "银行卡密码 884422", privacy = "masked")
        val vault = trashNote(id = "v1", title = "私密密钥", preview = "绝密内容", privacy = "vault")
        val all = listOf(normal, masked, vault)

        // 未解锁暗匣：彻底隐藏暗匣已删笔记，防标题与数量泄露
        val lockedVisible = TrashPrivacyFilter.filterVisibleTrash(all, vaultOpen = false)
        assertEquals(listOf("n1", "m1"), lockedVisible.map { it.id })
        assertTrue(TrashPrivacyFilter.shouldPurgeOnlyVisible(all.size, lockedVisible.size, vaultOpen = false))

        // 无隐藏暗匣笔记时可直接全清空
        assertFalse(TrashPrivacyFilter.shouldPurgeOnlyVisible(2, 2, vaultOpen = false))

        // 已解锁暗匣：完整展示全部回收笔记
        val unlockedVisible = TrashPrivacyFilter.filterVisibleTrash(all, vaultOpen = true)
        assertEquals(listOf("n1", "m1", "v1"), unlockedVisible.map { it.id })
        assertFalse(TrashPrivacyFilter.shouldPurgeOnlyVisible(all.size, unlockedVisible.size, vaultOpen = true))

        // 防窥笔记标题与预览严禁泄露正文
        assertEquals("私密笔记", TrashPrivacyFilter.safeDisplayTitle(masked))
        assertEquals(
            "🔒 防窥内容已隐藏",
            TrashPrivacyFilter.safeDisplayPreview(masked, "🔒 防窥内容已隐藏", "空白笔记")
        )
        assertEquals(
            "本周进展顺利",
            TrashPrivacyFilter.safeDisplayPreview(normal, "🔒 防窥内容已隐藏", "空白笔记")
        )
        assertEquals("--", TrashPrivacyFilter.formatDeletedAt(null))
        assertEquals("--", TrashPrivacyFilter.formatDeletedAt(0L))
    }

    @Test
    fun semVerComparisonHandlesPrefixesAndPrereleasesAccurately() {
        assertTrue(SettingsSystemHelper.compareSemVer("4.0.0", "4.0.1") < 0)
        assertTrue(SettingsSystemHelper.compareSemVer("v3.2.2", "v4.0.0") < 0)
        assertTrue(SettingsSystemHelper.compareSemVer("4.0.0", "4.10.0") < 0)
        assertEquals(0, SettingsSystemHelper.compareSemVer("v4.0.0", "4.0.0"))
        assertTrue(SettingsSystemHelper.compareSemVer("4.1.0", "4.0.9") > 0)
        assertTrue(SettingsSystemHelper.compareSemVer("4.0.0-beta.1", "4.0.0") < 0)
        assertTrue(SettingsSystemHelper.compareSemVer("4.0.0", "4.0.0-rc.1") > 0)
    }

    @Test
    fun githubReleaseParserDetectsUpdateApkAndUpToDateStates() {
        val newerJson = """
            {
              "tag_name": "v4.1.0",
              "html_url": "https://github.com/blooflyrich/suji/releases/tag/v4.1.0",
              "body": "- 新增语音速记\n- 优化长图导出",
              "assets": [
                { "name": "suji-win-x64.exe", "browser_download_url": "https://github.com/blooflyrich/suji/releases/download/v4.1.0/suji.exe" },
                { "name": "suji-mobile-v4.1.0.apk", "browser_download_url": "https://github.com/blooflyrich/suji/releases/download/v4.1.0/suji-mobile-v4.1.0.apk" }
              ]
            }
        """.trimIndent()
        val res = SettingsSystemHelper.parseReleaseJson(newerJson, "4.0.0")
        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val avail = res as UpdateCheckResult.UpdateAvailable
        assertEquals("4.1.0", avail.latestVersion)
        assertEquals(
            "https://github.com/blooflyrich/suji/releases/download/v4.1.0/suji-mobile-v4.1.0.apk",
            avail.apkDownloadUrl
        )
        assertTrue(avail.releaseNotes.contains("语音速记"))

        // 不安全的 http APK 链接应被忽略
        val httpOnlyJson = """
            {
              "tag_name": "v4.2.0",
              "html_url": "https://github.com/blooflyrich/suji/releases/tag/v4.2.0",
              "body": "",
              "assets": [
                { "name": "bad.apk", "browser_download_url": "http://insecure.example.com/bad.apk" }
              ]
            }
        """.trimIndent()
        val insecureRes = SettingsSystemHelper.parseReleaseJson(httpOnlyJson, "4.0.0") as UpdateCheckResult.UpdateAvailable
        assertNull(insecureRes.apkDownloadUrl)

        val sameJson = """{"tag_name": "v4.0.0", "html_url": "https://github.com/blooflyrich/suji/releases/tag/v4.0.0", "body": ""}"""
        assertTrue(SettingsSystemHelper.parseReleaseJson(sameJson, "4.0.0") is UpdateCheckResult.UpToDate)

        val oldJson = """{"tag_name": "v3.2.2", "html_url": "https://github.com/blooflyrich/suji/releases/tag/v3.2.2", "body": ""}"""
        assertTrue(SettingsSystemHelper.parseReleaseJson(oldJson, "4.0.0") is UpdateCheckResult.UpToDate)

        assertTrue(SettingsSystemHelper.parseReleaseJson("{invalid", "4.0.0") is UpdateCheckResult.Error)
    }

    @Test
    fun formatByteSizeAndCommunityConstantsStayExact() {
        assertEquals("512 B", SettingsSystemHelper.formatByteSize(512L))
        assertEquals("2.0 KB", SettingsSystemHelper.formatByteSize(2048L))
        assertEquals("1.50 MB", SettingsSystemHelper.formatByteSize(1_572_864L))
        assertEquals("1093040272", SettingsSystemHelper.QQ_COMMUNITY_GROUP_ID)
        assertEquals("blooflyrich/suji", SettingsSystemHelper.GITHUB_REPO)
    }

    @Test
    fun syncSettingsDecodesEventDrivenDefaultAndFallbackPollSecs() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString(
            SyncSettings.serializer(),
            """{"enabled":true,"debounceMs":1500}"""
        )
        assertTrue(legacy.enabled)
        assertEquals(1500L, legacy.debounceMs)
        assertEquals(0L, legacy.fallbackPollSecs)

        val withFallback = json.decodeFromString(
            SyncSettings.serializer(),
            """{"enabled":true,"debounceMs":2000,"fallbackPollSecs":300}"""
        )
        assertEquals(300L, withFallback.fallbackPollSecs)
    }

    @Test
    fun settingsSliderAxisArbitrationAndScrollSettleGuardPreventAccidentalDrags() {
        val slop = 18f
        // 死区内保持待定，绝不轻触跳值
        assertEquals(SliderAxisDecision.PENDING, decideSliderDragAxis(6f, 4f, slop))
        // 竖向或斜向滚动立即让位给页面 verticalScroll
        assertEquals(SliderAxisDecision.YIELD_VERTICAL, decideSliderDragAxis(4f, 24f, slop))
        assertEquals(SliderAxisDecision.YIELD_VERTICAL, decideSliderDragAxis(16f, 16f, slop))
        assertEquals(SliderAxisDecision.YIELD_VERTICAL, decideSliderDragAxis(-18f, 14f, slop))
        // 仅当横向位移显著超过竖向（>= 1.5x）才锁定滑条
        assertEquals(SliderAxisDecision.HORIZONTAL_LOCK, decideSliderDragAxis(24f, 10f, slop))
        assertEquals(SliderAxisDecision.HORIZONTAL_LOCK, decideSliderDragAxis(-30f, -12f, slop))

        // 滚屏中与刚停滚 150ms 冷却期内拦截误触，静止态零延迟放行
        assertTrue(isScrollSettleGuarded(isScrollInProgress = true, nowUptimeMs = 5000L, lastScrollEndUptimeMs = 0L))
        assertFalse(isScrollSettleGuarded(isScrollInProgress = false, nowUptimeMs = 5000L, lastScrollEndUptimeMs = 0L))
        assertTrue(isScrollSettleGuarded(isScrollInProgress = false, nowUptimeMs = 5100L, lastScrollEndUptimeMs = 5000L))
        assertFalse(isScrollSettleGuarded(isScrollInProgress = false, nowUptimeMs = 5150L, lastScrollEndUptimeMs = 5000L))
    }

    @Test
    fun cleanAllUnusedImagesResultDecodesRustCamelCaseAndDefaults() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString(
            CleanAllUnusedImagesResult.serializer(),
            """{"scannedNotes":18,"removedCount":5,"removedOrphanDirs":2}"""
        )
        assertEquals(18, decoded.scannedNotes)
        assertEquals(5, decoded.removedCount)
        assertEquals(2, decoded.removedOrphanDirs)

        val empty = json.decodeFromString(CleanAllUnusedImagesResult.serializer(), """{}""")
        assertEquals(0, empty.scannedNotes)
        assertEquals(0, empty.removedCount)
        assertEquals(0, empty.removedOrphanDirs)
    }
}
