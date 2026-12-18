package com.suji.notes.core

import kotlinx.serialization.Serializable

@Serializable
data class CoreError(
    val code: String = "unknown",
    val message: String = ""
)

@Serializable
data class CoreEnvelope<T>(
    val ok: T? = null,
    val err: CoreError? = null
)

@Serializable
data class NoteMetadata(
    val id: String,
    val title: String = "",
    val fileName: String = "",
    val category: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
    val wordCount: Int = 0,
    val preview: String = "",
    val kind: String = "markdown",
    val deletedAt: Long? = null,
    val pinned: Boolean = false,
    val coverImage: String? = null,
    val coverIsLeading: Boolean? = null,
    val tags: List<String> = emptyList(),
    val tagsInitialized: Boolean = false,
    val todoTagInitialized: Boolean = false,
    val hasAudio: Boolean = false,
    val privacy: String = ""
) {
    val isPlain: Boolean get() = kind == "plain"
    val isMasked: Boolean get() = privacy == "masked"
    val isVault: Boolean get() = privacy == "vault"
}

@Serializable
data class Note(
    val id: String,
    val title: String = "",
    val fileName: String = "",
    val category: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
    val wordCount: Int = 0,
    val content: String = "",
    val kind: String = "markdown",
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val privacy: String = ""
) {
    val isPlain: Boolean get() = kind == "plain"
    val isMasked: Boolean get() = privacy == "masked"
    val isVault: Boolean get() = privacy == "vault"
}

@Serializable
data class SaveNoteRequest(
    val title: String,
    val content: String,
    val category: String = "",
    val kind: String = "markdown"
)

@Serializable
data class NoteSearchHit(
    val id: String,
    val snippet: String = "",
    val score: Int = 0
)

@Serializable
data class TagMutationResult(
    val affectedNotes: Int = 0,
    val pinnedTags: List<String> = emptyList()
)

@Serializable
data class CleanAllUnusedImagesResult(
    val scannedNotes: Int = 0,
    val removedCount: Int = 0,
    val removedOrphanDirs: Int = 0
)

@Serializable
data class AppConfig(
    val locale: String = "zh-CN",
    val dataDir: String? = null,
    val globalShortcut: String = "Ctrl+Space",
    val closeToTray: Boolean = true,
    val autostart: Boolean = false,
    val defaultViewMode: String = "split",
    val noteAutoSave: Boolean = true,
    val noteSurfaceAutoSave: Boolean = true,
    val tileColor: String = "#f0ebe0",
    val tileColorMode: String = "theme",
    val theme: String = "system",
    val paperTheme: String = "xuan",
    val accentMode: String = "paper",
    val monetTintPaper: Boolean = false,
    val paperTexture: String = "subtle",
    val liquidGlassCards: Boolean = false,
    val showVaultTopbarButton: Boolean = false,
    val vaultPinHash: String = "",
    val defaultNoteKind: String = "markdown",
    val readingWidth: String = "comfortable",
    val fontSize: Int = 14,
    val surfaceFontSize: Int = 15,
    val tabIndentSize: Int = 2,
    val externalFileAutoSave: Boolean = true,
    val backgroundImagePath: String = "",
    val backgroundFit: String = "cover",
    val backgroundDim: Double = 0.25,
    val backgroundBlur: Double = 0.0,
    val backgroundScale: Double = 1.0,
    val backgroundPositionX: Double = 50.0,
    val backgroundPositionY: Double = 50.0,
    val rememberSurfaceSize: Boolean = true,
    val tileCtrlClose: Boolean = true,
    val tileDoubleClickToEdit: Boolean = false,
    val tileSaveReturnsToPin: Boolean = false,
    val tileRenderMarkdown: Boolean = false,
    val renderHtmlMarkdown: Boolean = true,
    val splitScrollSync: Boolean = true,
    val surfaceWidth: Int? = null,
    val surfaceHeight: Int? = null,
    val toggleVisibilityShortcut: String = "",
    val openAtCursor: Boolean = true,
    val autoOcrEnabled: Boolean = true
)

@Serializable
data class SyncSettings(
    val enabled: Boolean = true,
    val debounceMs: Long = 1500,
    val fallbackPollSecs: Long = 0,
    val pairCode: String? = null
)

@Serializable
data class TrustedDeviceInfo(
    val id: String,
    val name: String = "",
    val alias: String = ""
) {
    val displayName: String
        get() = alias.ifBlank { name.ifBlank { id.take(12) } }
}

/**
 * 与 Rust `suji-core/src/sync/diag.rs` 完全对齐：`at` 为格式化时间字符串（如 `"2026-12-03 01:48:35.123"`）。
 */
@Serializable
data class DiagEntry(
    val at: String = "",
    val level: String = "info",
    val phase: String = "",
    val message: String = ""
)

@Serializable
data class BackupExportResult(
    val path: String,
    val fileCount: Int = 0,
    val archiveBytes: Long = 0
)

/**
 * 与 Rust `sync::model::SyncResult`（`#[serde(tag = "status", rename_all = "snake_case")]`）1:1 对齐。
 */
data class ParsedSyncResult(
    val status: String, // "completed" | "up_to_date" | "no_peer" | "disabled" | "skipped" | "not_trusted" | "aborted" | "failed"
    val pushed: Int = 0,
    val pulled: Int = 0,
    val merged: Int = 0,
    val conflicts: Int = 0,
    val attachmentsPulled: Int = 0,
    val attachmentsPushed: Int = 0,
    val phase: String = "",
    val message: String = ""
) {
    val isError: Boolean
        get() = status == "failed" || status == "aborted" || status == "not_trusted"

    /** 1:1 复刻 `src/features/sync/api.ts` `describeSyncResult`。 */
    fun describe(): String = when (status) {
        "completed" -> {
            val base = "同步完成：推送 $pushed、拉取 $pulled、合并 $merged、冲突 $conflicts"
            if (attachmentsPulled > 0 || attachmentsPushed > 0) {
                "$base、图片/录音补齐 $attachmentsPulled / 发出 $attachmentsPushed"
            } else {
                base
            }
        }
        "up_to_date" -> "两端已一致，无需传输"
        "no_peer" -> "暂未发现另一台设备（两台设备需在同一 WiFi 并打开应用）"
        "disabled" -> "同步总开关已关闭"
        "skipped" -> if (message.isNotBlank()) "上一轮同步尚未结束，本轮跳过（$message）" else "上一轮同步尚未结束，本轮跳过"
        "not_trusted" -> "连接未建立：${message.ifBlank { "设备未配对或校验未通过" }}"
        "aborted" -> "本轮已安全放弃写入：${message.ifBlank { "写保护触发" }}"
        "failed" -> {
            val ph = phase.ifBlank { "Sync" }
            "同步失败（$ph）：${message.ifBlank { "未知错误" }}"
        }
        else -> message.ifBlank { "同步结果未知" }
    }
}

sealed interface CoreEvent {
    data object NotesChanged : CoreEvent
    data object SyncStarted : CoreEvent
    data class SyncProgress(val rawPayload: String) : CoreEvent
    data object SyncPeersChanged : CoreEvent
}

enum class FontChoice(val id: String, val label: String, val subtitle: String) {
    HARMONY("harmony", "鸿蒙黑体", "默认 · 现代温润无衬线"),
    SYSTEM("system", "系统字体", "跟随系统当前字体"),
    SERIF("serif", "书卷宋体", "典雅衬线 · 沉浸阅读");

    companion object {
        fun fromId(id: String?): FontChoice = entries.firstOrNull { it.id == id } ?: HARMONY
    }
}

enum class ListLayoutMode(val id: String) {
    WATERFALL("waterfall"),
    LIST("list");

    companion object {
        fun fromId(id: String?): ListLayoutMode = if (id == "list") LIST else WATERFALL
    }
}
