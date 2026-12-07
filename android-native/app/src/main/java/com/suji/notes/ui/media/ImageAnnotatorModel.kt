package com.suji.notes.ui.media

import androidx.compose.runtime.Immutable
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 1:1 对齐 v3.2.2 `src/features/imageEditor/tools.ts` 工具顺序，「选择」永远排第一且为默认工具。 */
enum class AnnotatorTool {
    SELECT,
    BRUSH,
    HIGHLIGHTER,
    ARROW,
    RECT,
    ELLIPSE,
    TEXT,
    STEP,
    MOSAIC;

    val isDrawingTool: Boolean get() = this != SELECT
}

enum class AnnotatorHandle {
    NONE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    ARROW_START,
    ARROW_END
}

@Immutable
data class NormalizedPoint(val x: Float, val y: Float)

@Immutable
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun contains(px: Float, py: Float, pad: Float = 0f): Boolean =
        px in (left - pad)..(right + pad) && py in (top - pad)..(bottom + pad)
}

@Immutable
data class AnnotatorObject(
    val id: String = newAnnotatorObjectId(),
    val tool: AnnotatorTool,
    val colorArgb: Int,
    /** 相对 `min(imageW, imageH)` 的归一化线宽比例，保障预览与导出视觉一致。 */
    val widthFraction: Float,
    val points: List<NormalizedPoint>,
    val text: String = "",
    /** 文字高对比底色卡片（1:1 v3.2.2 默认开启）。 */
    val textBg: Boolean = true,
    /** 自动递增序号标数字 ①②③。 */
    val stepNumber: Int = 1,
    /** 文字与序号标的角点缩放倍率。 */
    val scale: Float = 1f
)

fun newAnnotatorObjectId(): String = UUID.randomUUID().toString().substring(0, 10)

@Immutable
data class FitImageRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height

    fun contains(px: Float, py: Float): Boolean =
        width > 0f && height > 0f && px in left..right && py in top..bottom

    fun toNormalized(px: Float, py: Float): NormalizedPoint {
        if (width <= 0f || height <= 0f) return NormalizedPoint(0.5f, 0.5f)
        return NormalizedPoint(
            x = ((px - left) / width).coerceIn(0f, 1f),
            y = ((py - top) / height).coerceIn(0f, 1f)
        )
    }

    fun toCanvasX(nx: Float): Float = left + nx * width
    fun toCanvasY(ny: Float): Float = top + ny * height
}

@Immutable
data class ViewportTransform(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f
) {
    fun screenToContent(sx: Float, sy: Float, canvasW: Float, canvasH: Float): Pair<Float, Float> {
        val cx = canvasW * 0.5f
        val cy = canvasH * 0.5f
        val safeScale = scale.coerceAtLeast(0.5f)
        return ((sx - cx - offsetX) / safeScale + cx) to ((sy - cy - offsetY) / safeScale + cy)
    }

    fun screenToNormalized(
        sx: Float,
        sy: Float,
        canvasW: Float,
        canvasH: Float,
        fit: FitImageRect,
        clamp: Boolean = true
    ): NormalizedPoint {
        val (bx, by) = screenToContent(sx, sy, canvasW, canvasH)
        if (fit.width <= 0f || fit.height <= 0f) return NormalizedPoint(0.5f, 0.5f)
        val nx = (bx - fit.left) / fit.width
        val ny = (by - fit.top) / fit.height
        return if (clamp) NormalizedPoint(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f)) else NormalizedPoint(nx, ny)
    }
}

/**
 * 1:1 对齐 v3.2.2 `tools.ts` 的 50 步对象快照撤销/重做栈（新建/移动/缩放/改色/改字/删除全可撤销）。
 */
@Immutable
data class AnnotatorHistory(
    val past: List<List<AnnotatorObject>> = emptyList(),
    val present: List<AnnotatorObject> = emptyList(),
    val future: List<List<AnnotatorObject>> = emptyList()
) {
    val canUndo: Boolean get() = past.isNotEmpty()
    val canRedo: Boolean get() = future.isNotEmpty()
    val hasChanges: Boolean get() = present.isNotEmpty()

    fun commit(next: List<AnnotatorObject>): AnnotatorHistory {
        if (next == present) return this
        val nextPast = if (past.size >= MAX_STEPS) past.drop(1) + listOf(present) else past + listOf(present)
        return AnnotatorHistory(past = nextPast, present = next, future = emptyList())
    }

    fun push(obj: AnnotatorObject): AnnotatorHistory = commit(present + obj)

    fun undo(): AnnotatorHistory {
        if (past.isEmpty()) return this
        val prev = past.last()
        return AnnotatorHistory(past = past.dropLast(1), present = prev, future = listOf(present) + future)
    }

    fun redo(): AnnotatorHistory {
        if (future.isEmpty()) return this
        val next = future.first()
        return AnnotatorHistory(past = past + listOf(present), present = next, future = future.drop(1))
    }

    fun clear(): AnnotatorHistory = AnnotatorHistory()

    /** 旋转底图时同步变换全部历史快照坐标，确保旋转后再点撤销/重做绝不错位。 */
    fun mapAll(transform: (List<AnnotatorObject>) -> List<AnnotatorObject>): AnnotatorHistory =
        AnnotatorHistory(past = past.map(transform), present = transform(present), future = future.map(transform))

    companion object {
        const val MAX_STEPS: Int = 50
    }
}

object AnnotatorSpec {
    val DEFAULT_TOOL: AnnotatorTool = AnnotatorTool.SELECT

    /** 1:1 v3.2.2 快捷 6 色珠：朱砂红、琥珀黄、竹青绿、晴空蓝、墨黑、纯白。 */
    val PALETTE_ARGB: List<Int> = listOf(
        0xFFD93829.toInt(),
        0xFFE6A23C.toInt(),
        0xFF2D7A4D.toInt(),
        0xFF2563EB.toInt(),
        0xFF1F2421.toInt(),
        0xFFFFFFFF.toInt()
    )

    /** 细 / 中 / 粗 归一化线宽比例（相对图片短边）。 */
    val WIDTH_PRESETS: List<Float> = listOf(0.0052f, 0.0098f, 0.0175f)

    fun toolAfterDraw(tool: AnnotatorTool, keepLocked: Boolean): AnnotatorTool =
        if (keepLocked) tool else DEFAULT_TOOL

    fun nextStepNumber(objects: List<AnnotatorObject>): Int =
        (objects.filter { it.tool == AnnotatorTool.STEP }.maxOfOrNull { it.stepNumber } ?: 0) + 1

    fun isRemoteImageRef(src: String): Boolean {
        val s = src.trim()
        return s.startsWith("http://", true) || s.startsWith("https://", true) || s.startsWith("data:", true)
    }

    fun isLightColor(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f > 0.65f
    }

    /** 扁平化原图备份键（避免 Rust `sanitize_file_name` 截取 basename 导致跨笔记同名冲突）。 */
    fun backupKeyForImageRef(imageRef: String): String =
        imageRef.trim().trimStart('/', '\\')
            .replace('/', '_')
            .replace('\\', '_')
            .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
            .ifBlank { "unnamed.png" }

    /** 兼容 Windows 桌面端仅按 basename 落盘的 `attachments/originals/<basename>`。 */
    fun basenameForImageRef(imageRef: String): String =
        imageRef.trim().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
            .ifBlank { "unnamed.png" }

    fun computeFitImageRect(canvasW: Float, canvasH: Float, imageW: Float, imageH: Float): FitImageRect {
        if (canvasW <= 0f || canvasH <= 0f || imageW <= 0f || imageH <= 0f) {
            return FitImageRect(0f, 0f, 0f, 0f)
        }
        val scale = min(canvasW / imageW, canvasH / imageH)
        val drawW = imageW * scale
        val drawH = imageH * scale
        return FitImageRect((canvasW - drawW) / 2f, (canvasH - drawH) / 2f, drawW, drawH)
    }

    fun clampViewport(
        scale: Float,
        offsetX: Float,
        offsetY: Float,
        fit: FitImageRect,
        canvasW: Float,
        canvasH: Float
    ): ViewportTransform {
        val s = scale.coerceIn(1f, 4.5f)
        val scaledW = fit.width * s
        val scaledH = fit.height * s
        // 即使 1× 也允许轻微单指挪动方便标注贴边区域；放大后允许完整拖到四角边缘
        val marginX = canvasW * 0.24f
        val marginY = canvasH * 0.24f
        val maxX = max(marginX, (scaledW - canvasW) * 0.5f + marginX)
        val maxY = max(marginY, (scaledH - canvasH) * 0.5f + marginY)
        return ViewportTransform(s, offsetX.coerceIn(-maxX, maxX), offsetY.coerceIn(-maxY, maxY))
    }

    fun computeArrowWings(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        headLen: Float
    ): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val angle = atan2((endY - startY).toDouble(), (endX - startX).toDouble())
        val spread = Math.toRadians(28.0)
        val lx = (endX - headLen * cos(angle - spread)).toFloat()
        val ly = (endY - headLen * sin(angle - spread)).toFloat()
        val rx = (endX - headLen * cos(angle + spread)).toFloat()
        val ry = (endY - headLen * sin(angle + spread)).toFloat()
        return (lx to ly) to (rx to ry)
    }

    fun normalizeBoxPoints(a: NormalizedPoint, b: NormalizedPoint): List<NormalizedPoint> = listOf(
        NormalizedPoint(min(a.x, b.x), min(a.y, b.y)),
        NormalizedPoint(max(a.x, b.x), max(a.y, b.y))
    )

    fun computeTextSizePx(widthFraction: Float, scale: Float, minSide: Float): Float =
        (max(widthFraction * minSide, 2f) * 3.8f * scale).coerceIn(minSide * 0.014f, minSide * 0.24f)

    /** 估算对象在归一化图片坐标系 `[0..1]` 下的外接包围盒，用于命中检测与选中调节框绘制。 */
    fun computeObjectBounds(obj: AnnotatorObject, imageW: Float, imageH: Float): NormalizedRect {
        val safeW = imageW.coerceAtLeast(1f)
        val safeH = imageH.coerceAtLeast(1f)
        val minSide = min(safeW, safeH)
        if (obj.points.isEmpty()) return NormalizedRect(0f, 0f, 0f, 0f)
        return when (obj.tool) {
            AnnotatorTool.STEP -> {
                val c = obj.points.first()
                val rPx = (minSide * 0.036f * obj.scale).coerceIn(minSide * 0.02f, minSide * 0.14f)
                val rx = rPx / safeW; val ry = rPx / safeH
                NormalizedRect(c.x - rx, c.y - ry, c.x + rx, c.y + ry)
            }
            AnnotatorTool.TEXT -> {
                val c = obj.points.first()
                val lines = obj.text.trimEnd().ifEmpty { " " }.split('\n')
                val fontSizePx = computeTextSizePx(obj.widthFraction, obj.scale, minSide)
                val maxUnits = lines.maxOf { line ->
                    line.fold(0f) { acc, ch -> acc + if (ch.code > 127) 1f else 0.6f }
                }.coerceAtLeast(1f)
                val strokeHalf = if (obj.textBg) max(1.2f, fontSizePx * 0.07f) * 0.5f else 0f
                val padX = if (obj.textBg) fontSizePx * 0.56f + strokeHalf else fontSizePx * 0.24f
                val padY = if (obj.textBg) fontSizePx * 0.34f + strokeHalf else fontSizePx * 0.18f
                val halfW = (maxUnits * fontSizePx * 0.5f + padX) / safeW
                val halfH = (lines.size * fontSizePx * 1.24f * 0.5f + padY) / safeH
                NormalizedRect(c.x - halfW, c.y - halfH, c.x + halfW, c.y + halfH)
            }
            else -> {
                var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
                var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                for (p in obj.points) {
                    if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
                    if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
                }
                NormalizedRect(minX, minY, maxX, maxY)
            }
        }
    }

    fun hitTestHandle(
        obj: AnnotatorObject, pt: NormalizedPoint, imageW: Float, imageH: Float,
        radiusX: Float, radiusY: Float, padX: Float = 0f, padY: Float = 0f,
        bounds: NormalizedRect = computeObjectBounds(obj, imageW, imageH)
    ): AnnotatorHandle {
        if (obj.tool == AnnotatorTool.ARROW && obj.points.size >= 2) {
            val s = obj.points.first(); val e = obj.points.last()
            return when {
                isNear(pt, s, radiusX, radiusY) -> AnnotatorHandle.ARROW_START
                isNear(pt, e, radiusX, radiusY) -> AnnotatorHandle.ARROW_END
                else -> AnnotatorHandle.NONE
            }
        }
        if (obj.tool == AnnotatorTool.BRUSH || obj.tool == AnnotatorTool.HIGHLIGHTER) return AnnotatorHandle.NONE
        val l = bounds.left - padX; val r = bounds.right + padX
        val t = bounds.top - padY; val b = bounds.bottom + padY
        return when {
            isNear(pt, NormalizedPoint(l, t), radiusX, radiusY) -> AnnotatorHandle.TOP_LEFT
            isNear(pt, NormalizedPoint(r, t), radiusX, radiusY) -> AnnotatorHandle.TOP_RIGHT
            isNear(pt, NormalizedPoint(l, b), radiusX, radiusY) -> AnnotatorHandle.BOTTOM_LEFT
            isNear(pt, NormalizedPoint(r, b), radiusX, radiusY) -> AnnotatorHandle.BOTTOM_RIGHT
            else -> AnnotatorHandle.NONE
        }
    }

    /** 从最顶层对象往下做宽松触控命中检测，保证文字/序号/箭头/框选/马赛克/画笔都极易点中拖动。 */
    fun hitTestObject(
        objects: List<AnnotatorObject>, pt: NormalizedPoint, imageW: Float, imageH: Float,
        padNorm: Float = 0.032f,
        boundsOf: (AnnotatorObject) -> NormalizedRect = { computeObjectBounds(it, imageW, imageH) }
    ): AnnotatorObject? {
        for (obj in objects.asReversed()) {
            val hit = when (obj.tool) {
                AnnotatorTool.ARROW -> obj.points.size >= 2 &&
                    pointToSegmentDist(pt, obj.points.first(), obj.points.last()) <= padNorm * 1.15f
                AnnotatorTool.BRUSH, AnnotatorTool.HIGHLIGHTER ->
                    if (obj.points.size == 1) hypot((pt.x - obj.points[0].x).toDouble(), (pt.y - obj.points[0].y).toDouble()) <= padNorm
                    else (1 until obj.points.size).any { i -> pointToSegmentDist(pt, obj.points[i - 1], obj.points[i]) <= padNorm * 1.1f }
                AnnotatorTool.RECT, AnnotatorTool.ELLIPSE, AnnotatorTool.MOSAIC,
                AnnotatorTool.TEXT, AnnotatorTool.STEP -> boundsOf(obj).contains(pt.x, pt.y, pad = padNorm * 0.55f)
                AnnotatorTool.SELECT -> false
            }
            if (hit) return obj
        }
        return null
    }

    fun translateObject(obj: AnnotatorObject, dx: Float, dy: Float): AnnotatorObject =
        obj.copy(points = obj.points.map { p ->
            NormalizedPoint((p.x + dx).coerceIn(-0.15f, 1.15f), (p.y + dy).coerceIn(-0.15f, 1.15f))
        })

    fun resizeObject(
        original: AnnotatorObject, handle: AnnotatorHandle, target: NormalizedPoint, anchorBounds: NormalizedRect,
        imageW: Float = 1f, imageH: Float = 1f, startPoint: NormalizedPoint? = null
    ): AnnotatorObject {
        val tx = target.x.coerceIn(0f, 1f); val ty = target.y.coerceIn(0f, 1f)
        return when (original.tool) {
            AnnotatorTool.ARROW -> when {
                original.points.size < 2 -> original
                handle == AnnotatorHandle.ARROW_START -> original.copy(points = listOf(NormalizedPoint(tx, ty), original.points.last()))
                handle == AnnotatorHandle.ARROW_END -> original.copy(points = listOf(original.points.first(), NormalizedPoint(tx, ty)))
                else -> original
            }
            AnnotatorTool.RECT, AnnotatorTool.ELLIPSE, AnnotatorTool.MOSAIC -> {
                val (fx, fy) = when (handle) {
                    AnnotatorHandle.TOP_LEFT -> anchorBounds.right to anchorBounds.bottom
                    AnnotatorHandle.TOP_RIGHT -> anchorBounds.left to anchorBounds.bottom
                    AnnotatorHandle.BOTTOM_LEFT -> anchorBounds.right to anchorBounds.top
                    AnnotatorHandle.BOTTOM_RIGHT -> anchorBounds.left to anchorBounds.top
                    else -> return original
                }
                val l = min(fx, tx); var r = max(fx, tx); val t = min(fy, ty); var b = max(fy, ty)
                if (r - l < 0.025f) r = (l + 0.025f).coerceAtMost(1f)
                if (b - t < 0.025f) b = (t + 0.025f).coerceAtMost(1f)
                original.copy(points = listOf(NormalizedPoint(l, t), NormalizedPoint(r, b)))
            }
            AnnotatorTool.TEXT, AnnotatorTool.STEP -> {
                val sw = imageW.coerceAtLeast(1f); val sh = imageH.coerceAtLeast(1f)
                val baseDx = ((startPoint?.x ?: (anchorBounds.centerX + anchorBounds.width * 0.5f)) - anchorBounds.centerX) * sw
                val baseDy = ((startPoint?.y ?: (anchorBounds.centerY + anchorBounds.height * 0.5f)) - anchorBounds.centerY) * sh
                val curDx = (target.x - anchorBounds.centerX) * sw; val curDy = (target.y - anchorBounds.centerY) * sh
                val baseDist = hypot(baseDx.toDouble(), baseDy.toDouble()).toFloat().coerceAtLeast(if (sw > 1f || sh > 1f) 8f else 0.02f)
                val curDist = hypot(curDx.toDouble(), curDy.toDouble()).toFloat().coerceAtLeast(if (sw > 1f || sh > 1f) 4f else 0.01f)
                original.copy(scale = (original.scale * (curDist / baseDist)).coerceIn(0.45f, 3.5f))
            }
            else -> original
        }
    }

    /** 顺时针旋转 90° 时同步映射所有标注坐标 `(x, y) -> (1 - y, x)`，已有标注随图无损旋转。 */
    fun rotateObjects90Cw(objects: List<AnnotatorObject>): List<AnnotatorObject> = objects.map { obj ->
        val rotated = obj.points.map { p -> NormalizedPoint(1f - p.y, p.x) }
        val normalized = if (obj.tool in setOf(AnnotatorTool.RECT, AnnotatorTool.ELLIPSE, AnnotatorTool.MOSAIC) && rotated.size >= 2) {
            normalizeBoxPoints(rotated.first(), rotated.last())
        } else rotated
        obj.copy(points = normalized)
    }

    fun isValidNewObject(obj: AnnotatorObject): Boolean = when (obj.tool) {
        AnnotatorTool.BRUSH, AnnotatorTool.HIGHLIGHTER -> obj.points.isNotEmpty()
        AnnotatorTool.ARROW -> obj.points.size >= 2 &&
            hypot((obj.points.last().x - obj.points.first().x).toDouble(), (obj.points.last().y - obj.points.first().y).toDouble()) > 0.015
        AnnotatorTool.RECT, AnnotatorTool.ELLIPSE, AnnotatorTool.MOSAIC -> obj.points.size >= 2 &&
            abs(obj.points.last().x - obj.points.first().x) > 0.014f &&
            abs(obj.points.last().y - obj.points.first().y) > 0.014f
        AnnotatorTool.TEXT -> obj.text.isNotBlank()
        AnnotatorTool.STEP -> obj.points.isNotEmpty()
        AnnotatorTool.SELECT -> false
    }

    private fun isNear(a: NormalizedPoint, b: NormalizedPoint, rx: Float, ry: Float): Boolean {
        val dx = (a.x - b.x) / rx.coerceAtLeast(0.001f)
        val dy = (a.y - b.y) / ry.coerceAtLeast(0.001f)
        return dx * dx + dy * dy <= 1f
    }

    private fun pointToSegmentDist(p: NormalizedPoint, a: NormalizedPoint, b: NormalizedPoint): Float {
        val vx = b.x - a.x; val vy = b.y - a.y
        val lenSq = vx * vx + vy * vy
        val t = if (lenSq < 1e-8f) 0f else (((p.x - a.x) * vx + (p.y - a.y) * vy) / lenSq).coerceIn(0f, 1f)
        val projX = a.x + t * vx; val projY = a.y + t * vy
        return hypot((p.x - projX).toDouble(), (p.y - projY).toDouble()).toFloat()
    }
}
