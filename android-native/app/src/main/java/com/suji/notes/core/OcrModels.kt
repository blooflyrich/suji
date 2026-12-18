package com.suji.notes.core

import kotlinx.serialization.Serializable

@Serializable
data class OcrLineBox(
    val text: String,
    val bbox: List<Float>? = null
)

@Serializable
data class OcrSidecarV1(
    val schemaVersion: Int = 1,
    val kind: String = "ocr",
    val mediaSha256: String,
    val status: String, // "ok" | "empty"
    val engine: String,
    val language: String = "",
    val updatedAtMs: Long,
    val deviceId: String = "",
    val text: String = "",
    val lines: List<OcrLineBox> = emptyList()
) {
    val hasText: Boolean get() = status == "ok" && text.isNotBlank()
}

@Serializable
data class PendingOcrImage(
    val mediaRef: String,
    val absPath: String,
    val mediaSha256: String,
    val noteIds: List<String> = emptyList()
)

@Serializable
data class OcrLibrarySummary(
    val totalImages: Int = 0,
    val completedImages: Int = 0,
    val pendingImages: Int = 0,
    val legacyEngineImages: Int = 0
)

@Serializable
data class OcrModelAssetSpec(
    val id: String,
    val filename: String,
    val sha256: String,
    val url: String
)

@Serializable
data class OcrModelManifest(
    val engineId: String,
    val modelVersion: String,
    val models: List<OcrModelAssetSpec>
)

enum class OcrModelStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    READY,
    ERROR
}

data class OcrModelState(
    val status: OcrModelStatus = OcrModelStatus.NOT_INSTALLED,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val installedBytes: Long = 0L,
    val errorMessage: String? = null
)

class OcrModelNotInstalledException : IllegalStateException("OCR 模型尚未下载")

@Serializable
data class SearchNotesV2Request(
    val query: String,
    val scope: String = "public",
    val tags: List<String>? = null,
    val categoryPrefix: String? = null,
    val kind: String? = null,
    val hasImage: Boolean? = null,
    val hasAudio: Boolean? = null,
    val hasOcr: Boolean? = null,
    val hasTodo: Boolean? = null,
    val afterMs: Long? = null,
    val beforeMs: Long? = null,
    val limit: Int? = null
)

@Serializable
data class NoteSearchHitV2(
    val id: String,
    val snippet: String = "",
    val score: Int = 0,
    val matchedSources: List<String> = emptyList(),
    val matchedMediaPath: String? = null
) {
    val isOcrMatched: Boolean get() = matchedSources.contains("ocr")
}

data class OcrWorkerSnapshot(
    val autoEnabled: Boolean = true,
    val running: Boolean = false,
    val pendingCount: Int = 0,
    val sessionProcessed: Int = 0,
    val modelState: OcrModelState = OcrModelState(),
    val reprocessingLegacy: Boolean = false,
    val legacyCount: Int = 0
)
