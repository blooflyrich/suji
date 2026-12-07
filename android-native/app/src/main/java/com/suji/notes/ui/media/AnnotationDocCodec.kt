package com.suji.notes.ui.media

import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.editor.EditorImageAspectCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class AnnotationDocPointV1(val x: Float, val y: Float)

@Serializable
data class AnnotationDocObjectV1(
    val id: String,
    val kind: String,
    val color: String,
    val widthFraction: Float,
    val points: List<AnnotationDocPointV1>,
    val text: String? = null,
    val textBg: Boolean? = null,
    val stepNumber: Int? = null,
    val scale: Float? = null,
    val scaleX: Float? = null,
    val scaleY: Float? = null,
    val rotation: Float? = null,
    val anchor: String? = null
)

@Serializable
data class AnnotationDocV1(
    val version: Int = 1,
    val rotationSteps: Int = 0,
    val baseKey: String? = null,
    val objects: List<AnnotationDocObjectV1> = emptyList()
)

internal data class DecodedAnnotationDoc(
    val rotationSteps: Int,
    val baseKey: String?,
    val objects: List<AnnotatorObject>
)

internal data class AnnotatorSavePayload(
    val sourceFile: File,
    val cachedOriginalBytes: ByteArray?,
    val pngBytes: ByteArray,
    val objects: List<AnnotatorObject>,
    val rotationSteps: Int,
    val cropped: Boolean,
    val loadedFromOriginal: Boolean,
    val canvasBaseKey: String?
)

/**
 * 双端统一矢量标注 Sidecar（AnnotationDocV1）编解码与持久化编排（方案 3-A，不同步）。
 *
 * - 全部纯 Kotlin 计算不依赖 `android.graphics.Color` 或 `org.json`，便于 JVM 单测；
 * - 兼容桌面端 `anchor="topLeft"` 与 Android 端 `anchor="center"`，并支持 `baseKey` 局部底图回溯。
 */
internal object AnnotationDocCodec {
    private val jsonFormat = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun argbToHex(argb: Int): String {
        val rgb = argb and 0x00FFFFFF
        return "#" + rgb.toString(16).padStart(6, '0')
    }

    fun hexToArgb(hex: String, fallback: Int = 0xFFD93829.toInt()): Int {
        val raw = hex.trim().removePrefix("#")
        val parsed = raw.toLongOrNull(16) ?: return fallback
        return when (raw.length) {
            6 -> (0xFF000000L or parsed).toInt()
            8 -> parsed.toInt()
            3 -> {
                val r = raw[0]; val g = raw[1]; val b = raw[2]
                val expanded = "$r$r$g$g$b$b".toLongOrNull(16) ?: return fallback
                (0xFF000000L or expanded).toInt()
            }
            else -> fallback
        }
    }

    fun baseBackupKeyForImageRef(imageRef: String): String =
        "base_${AnnotatorSpec.backupKeyForImageRef(imageRef)}"

    private fun toolToKind(tool: AnnotatorTool): String? = when (tool) {
        AnnotatorTool.BRUSH -> "brush"
        AnnotatorTool.HIGHLIGHTER -> "highlighter"
        AnnotatorTool.ARROW -> "arrow"
        AnnotatorTool.RECT -> "rect"
        AnnotatorTool.ELLIPSE -> "ellipse"
        AnnotatorTool.TEXT -> "text"
        AnnotatorTool.STEP -> "step"
        AnnotatorTool.MOSAIC -> "mosaic"
        AnnotatorTool.SELECT -> null
    }

    private fun kindToTool(kind: String): AnnotatorTool? = when (kind.lowercase()) {
        "brush" -> AnnotatorTool.BRUSH
        "highlighter" -> AnnotatorTool.HIGHLIGHTER
        "arrow" -> AnnotatorTool.ARROW
        "rect" -> AnnotatorTool.RECT
        "ellipse" -> AnnotatorTool.ELLIPSE
        "text" -> AnnotatorTool.TEXT
        "step" -> AnnotatorTool.STEP
        "mosaic" -> AnnotatorTool.MOSAIC
        else -> null
    }

    fun encodeDoc(
        objects: List<AnnotatorObject>,
        rotationSteps: Int,
        baseKey: String? = null
    ): String {
        val normRot = ((rotationSteps % 4) + 4) % 4
        val mapped = objects.mapNotNull { obj ->
            val kind = toolToKind(obj.tool) ?: return@mapNotNull null
            if (obj.points.isEmpty()) return@mapNotNull null
            AnnotationDocObjectV1(
                id = obj.id,
                kind = kind,
                color = argbToHex(obj.colorArgb),
                widthFraction = obj.widthFraction.coerceIn(0.001f, 0.25f),
                points = obj.points.map { AnnotationDocPointV1(it.x, it.y) },
                text = if (obj.tool == AnnotatorTool.TEXT) obj.text else null,
                textBg = if (obj.tool == AnnotatorTool.TEXT) obj.textBg else null,
                stepNumber = if (obj.tool == AnnotatorTool.STEP) obj.stepNumber else null,
                scale = if ((obj.tool == AnnotatorTool.TEXT || obj.tool == AnnotatorTool.STEP) && obj.scale != 1f) obj.scale else null,
                anchor = if (obj.tool == AnnotatorTool.TEXT) "center" else null
            )
        }
        return jsonFormat.encodeToString(
            AnnotationDocV1(
                version = 1,
                rotationSteps = normRot,
                baseKey = baseKey?.takeIf { it.isNotBlank() },
                objects = mapped
            )
        )
    }

    fun decodeDoc(rawJson: String?): DecodedAnnotationDoc? {
        if (rawJson.isNullOrBlank()) return null
        val doc = runCatching { jsonFormat.decodeFromString(AnnotationDocV1.serializer(), rawJson) }.getOrNull()
            ?: return null
        if (doc.version != 1) return null
        val objs = doc.objects.mapNotNull { item ->
            val tool = kindToTool(item.kind) ?: return@mapNotNull null
            val pts = item.points.mapNotNull { p ->
                if (p.x.isFinite() && p.y.isFinite()) NormalizedPoint(p.x, p.y) else null
            }
            if (pts.isEmpty()) return@mapNotNull null
            if (tool == AnnotatorTool.TEXT && item.text.isNullOrEmpty()) return@mapNotNull null
            val safeScale = (item.scale ?: item.scaleX ?: 1f).let { if (it.isFinite()) it.coerceIn(0.45f, 3.5f) else 1f }
            val safeWf = if (item.widthFraction.isFinite()) item.widthFraction.coerceIn(0.001f, 0.25f) else 0.0098f
            val finalPts = if (tool == AnnotatorTool.TEXT && item.anchor == "topLeft") {
                val p = pts.first()
                listOf(NormalizedPoint((p.x + 0.04f).coerceIn(0.02f, 0.96f), (p.y + 0.025f).coerceIn(0.02f, 0.96f)))
            } else pts
            AnnotatorObject(
                id = item.id.ifBlank { newAnnotatorObjectId() },
                tool = tool,
                colorArgb = hexToArgb(item.color),
                widthFraction = safeWf,
                points = finalPts,
                text = item.text.orEmpty(),
                textBg = item.textBg ?: true,
                stepNumber = (item.stepNumber ?: 1).coerceAtLeast(1),
                scale = safeScale
            )
        }
        return DecodedAnnotationDoc(
            rotationSteps = ((doc.rotationSteps % 4) + 4) % 4,
            baseKey = doc.baseKey?.takeIf { it.isNotBlank() },
            objects = objs
        )
    }

    suspend fun loadAnnotationDoc(repo: SujiRepository, imageRef: String): DecodedAnnotationDoc? {
        val primary = AnnotatorSpec.backupKeyForImageRef(imageRef)
        val rawPrimary = repo.loadImageAnnotations(primary)
        decodeDoc(rawPrimary)?.let { return it }
        val fallback = AnnotatorSpec.basenameForImageRef(imageRef)
        if (fallback != primary) {
            return decodeDoc(repo.loadImageAnnotations(fallback))
        }
        return null
    }

    suspend fun loadBaseBytes(repo: SujiRepository, baseKey: String): ByteArray? =
        repo.restoreOriginalImage(baseKey)?.takeIf { it.isNotEmpty() }

    suspend fun saveAnnotatedWithSidecar(
        repo: SujiRepository,
        noteId: String,
        oldRef: String,
        payload: AnnotatorSavePayload
    ): Result<String> = withContext(Dispatchers.IO) {
        val diskOriginal = AnnotatorBitmapIo.restoreOriginalBytes(repo, oldRef)
        val hadOriginalBackup = payload.cachedOriginalBytes?.isNotEmpty() == true || diskOriginal != null
        val currentFileBytes = runCatching { payload.sourceFile.readBytes() }.getOrNull()
        val trueOriginal = payload.cachedOriginalBytes?.takeIf { it.isNotEmpty() }
            ?: diskOriginal
            ?: currentFileBytes

        val saved = repo.saveImageBytes(noteId, "png", payload.pngBytes)
        saved.onSuccess { newRef ->
            val newBackupKey = AnnotatorSpec.backupKeyForImageRef(newRef)
            if (trueOriginal != null && trueOriginal.isNotEmpty()) {
                runCatching { repo.saveOriginalImage(newBackupKey, trueOriginal) }
            }
            val normRot = ((payload.rotationSteps % 4) + 4) % 4
            if (payload.cropped || (payload.objects.isEmpty() && normRot == 0)) {
                runCatching { repo.deleteImageAnnotations(newBackupKey) }
            } else {
                var effectiveBaseKey: String? = null
                if (payload.loadedFromOriginal) {
                    effectiveBaseKey = payload.canvasBaseKey
                } else if (hadOriginalBackup && currentFileBytes != null && currentFileBytes.isNotEmpty()) {
                    val baseKey = baseBackupKeyForImageRef(newRef)
                    if (repo.saveOriginalImage(baseKey, currentFileBytes).isSuccess) {
                        effectiveBaseKey = baseKey
                    }
                }
                val shouldWrite = payload.loadedFromOriginal || !hadOriginalBackup || effectiveBaseKey != null
                if (shouldWrite) {
                    val encoded = encodeDoc(payload.objects, normRot, effectiveBaseKey)
                    runCatching { repo.saveImageAnnotations(newBackupKey, encoded) }
                } else {
                    runCatching { repo.deleteImageAnnotations(newBackupKey) }
                }
            }
            EditorImageAspectCache.warmFile(repo.resolveMediaFile(newRef))
        }
        saved
    }
}
