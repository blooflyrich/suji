package com.suji.notes.ui.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 涂鸦画布轻量绘制复用器（零逐帧对象分配）：
 * - 复用 `Paint`/`Path`/`RectF`/`Rect`/`Typeface`；
 * - 缓存真实马赛克 `tiny` 采样位图（消除 `onDraw` 逐帧 `createBitmap/recycle`）；
 * - 离屏 `Bitmap` 缓存已提交 `objects`，绘制中仅单次 `drawBitmap` 叠加实时笔迹。
 */
class AnnotatorDrawScratch {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val boldTypeface: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    val path = Path()
    val rectF = RectF()
    val shadowRectF = RectF()
    val srcRect = Rect()
    val dstRect = Rect()
    val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    val blockyPaint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    val mosaicFallbackPaint = Paint().apply { style = Paint.Style.FILL; color = 0xD8CFCAC0.toInt() }
    val cropDimPaint = Paint().apply { color = 0x99000000.toInt() }
    val cropGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; style = Paint.Style.STROKE }
    val cropCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeCap = Paint.Cap.ROUND }
    val selShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xAA000000.toInt() }
    val selStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFFFFFFF.toInt() }
    val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55000000 }
    val knobFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFFFFFFFF.toInt() }
    val knobRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF2D5A3D.toInt() }

    private var lastDashRadius = -1f
    private val mosaicCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            if (size > 16) {
                eldest?.value?.let { if (!it.isRecycled) it.recycle() }
                return true
            }
            return false
        }
    }
    private var mosaicOwnerHash = 0

    private var committedBitmap: Bitmap? = null
    private var committedCanvas: Canvas? = null
    private var cachedBaseHash = 0
    private var cachedObjectsRef: List<AnnotatorObject>? = null
    private var cachedExcludedId: String? = null
    private var cachedW = 0
    private var cachedH = 0

    fun ensureSelectionDash(handleRadiusPx: Float) {
        if (lastDashRadius != handleRadiusPx) {
            lastDashRadius = handleRadiusPx
            selStrokePaint.pathEffect = DashPathEffect(floatArrayOf(handleRadiusPx * 0.9f, handleRadiusPx * 0.6f), 0f)
        }
    }

    fun getOrBuildMosaicTiny(baseBitmap: Bitmap, sx0: Int, sy0: Int, sx1: Int, sy1: Int): Bitmap? {
        val ownerHash = System.identityHashCode(baseBitmap)
        if (mosaicOwnerHash != ownerHash) {
            clearMosaicCache()
            mosaicOwnerHash = ownerHash
        }
        val sw = sx1 - sx0; val sh = sy1 - sy0
        val blockPx = (min(baseBitmap.width, baseBitmap.height) * 0.022f).roundToInt().coerceIn(8, 28)
        val tinyW = max(2, ceil(sw.toDouble() / blockPx).toInt()).coerceAtMost(80)
        val tinyH = max(2, ceil(sh.toDouble() / blockPx).toInt()).coerceAtMost(80)
        val key = "${sx0}_${sy0}_${sx1}_${sy1}_${tinyW}_${tinyH}"
        mosaicCache[key]?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            val tiny = Bitmap.createBitmap(tinyW, tinyH, Bitmap.Config.ARGB_8888)
            srcRect.set(sx0, sy0, sx1, sy1)
            dstRect.set(0, 0, tinyW, tinyH)
            Canvas(tiny).drawBitmap(baseBitmap, srcRect, dstRect, filterPaint)
            mosaicCache[key] = tiny
            tiny
        }.getOrNull()
    }

    /** 获取或重绘已提交对象的离屏图层（排除正在拖动的 `excludedId`）。 */
    fun getOrRenderCommittedLayer(
        baseBitmap: Bitmap,
        objects: List<AnnotatorObject>,
        excludedId: String?,
        fitW: Float,
        fitH: Float
    ): Bitmap? {
        val (targetW, targetH) = computeCommittedLayerSize(fitW, fitH)
        val baseHash = System.identityHashCode(baseBitmap)
        val existing = committedBitmap
        if (existing != null && !existing.isRecycled &&
            cachedBaseHash == baseHash && cachedObjectsRef === objects &&
            cachedExcludedId == excludedId && cachedW == targetW && cachedH == targetH
        ) {
            return existing
        }
        val bmp = if (existing != null && !existing.isRecycled && existing.width == targetW && existing.height == targetH) {
            existing
        } else {
            existing?.let { if (!it.isRecycled) it.recycle() }
            runCatching { Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
        }
        val c = if (bmp === existing && committedCanvas != null) committedCanvas!! else Canvas(bmp).also { committedCanvas = it }
        c.drawColor(0, PorterDuff.Mode.CLEAR)
        val wf = targetW.toFloat(); val hf = targetH.toFloat()
        for (obj in objects) {
            if (excludedId != null && obj.id == excludedId) continue
            AnnotatorBitmapIo.drawObjectOnCanvas(c, baseBitmap, obj, 0f, 0f, wf, hf, this)
        }
        committedBitmap = bmp
        cachedBaseHash = baseHash
        cachedObjectsRef = objects
        cachedExcludedId = excludedId
        cachedW = targetW
        cachedH = targetH
        return bmp
    }

    fun clearMosaicCache() {
        mosaicCache.values.forEach { if (!it.isRecycled) it.recycle() }
        mosaicCache.clear()
    }

    fun dispose() {
        clearMosaicCache()
        committedBitmap?.let { if (!it.isRecycled) it.recycle() }
        committedBitmap = null
        committedCanvas = null
        cachedObjectsRef = null
    }
}

internal class LiveStrokeState {
    var active: Boolean = false
    var tool: AnnotatorTool = AnnotatorTool.BRUSH
    var colorArgb: Int = 0
    var widthFrac: Float = 0.008f
    val path = Path()
    val points = ArrayList<NormalizedPoint>(64)

    fun reset() { active = false; points.clear(); path.reset() }
}

internal fun drawLiveFreehandStroke(
    canvas: Canvas,
    stroke: LiveStrokeState,
    fit: FitImageRect,
    scratch: AnnotatorDrawScratch
) {
    val minSide = min(fit.width, fit.height).coerceAtLeast(1f)
    val baseW = (stroke.widthFrac * minSide).coerceAtLeast(2f)
    val isHi = stroke.tool == AnnotatorTool.HIGHLIGHTER
    val p = scratch.paint
    p.reset(); p.isAntiAlias = true; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
    p.color = stroke.colorArgb; p.alpha = if (isHi) 96 else 255
    p.strokeWidth = if (isHi) baseW * 3.4f else baseW
    if (stroke.points.size == 1) {
        p.style = Paint.Style.FILL
        val pt = stroke.points[0]
        canvas.drawCircle(fit.toCanvasX(pt.x), fit.toCanvasY(pt.y), p.strokeWidth * 0.5f, p)
    } else {
        p.style = Paint.Style.STROKE
        canvas.drawPath(stroke.path, p)
    }
}

internal fun drawCropMask(canvas: Canvas, fit: FitImageRect, c: NormalizedRect, arm: Float, scratch: AnnotatorDrawScratch) {
    val cr = scratch.rectF.apply { set(fit.toCanvasX(c.left), fit.toCanvasY(c.top), fit.toCanvasX(c.right), fit.toCanvasY(c.bottom)) }
    val dim = scratch.cropDimPaint
    canvas.drawRect(fit.left, fit.top, fit.right, cr.top, dim)
    canvas.drawRect(fit.left, cr.bottom, fit.right, fit.bottom, dim)
    canvas.drawRect(fit.left, cr.top, cr.left, cr.bottom, dim)
    canvas.drawRect(cr.right, cr.top, fit.right, cr.bottom, dim)
    val grid = scratch.cropGridPaint.apply { strokeWidth = max(1f, arm * 0.06f) }
    canvas.drawRect(cr, grid)
    canvas.drawLine(cr.left + cr.width() / 3f, cr.top, cr.left + cr.width() / 3f, cr.bottom, grid)
    canvas.drawLine(cr.left + cr.width() * 2f / 3f, cr.top, cr.left + cr.width() * 2f / 3f, cr.bottom, grid)
    canvas.drawLine(cr.left, cr.top + cr.height() / 3f, cr.right, cr.top + cr.height() / 3f, grid)
    canvas.drawLine(cr.left, cr.top + cr.height() * 2f / 3f, cr.right, cr.top + cr.height() * 2f / 3f, grid)
    val corner = scratch.cropCornerPaint.apply { strokeWidth = max(3f, arm * 0.22f) }
    fun lMark(x: Float, y: Float, dx: Float, dy: Float) {
        canvas.drawLine(x, y, x + dx * arm, y, corner); canvas.drawLine(x, y, x, y + dy * arm, corner)
    }
    lMark(cr.left, cr.top, 1f, 1f); lMark(cr.right, cr.top, -1f, 1f)
    lMark(cr.left, cr.bottom, 1f, -1f); lMark(cr.right, cr.bottom, -1f, -1f)
}

internal fun computeCommittedLayerSize(fitW: Float, fitH: Float, maxEdge: Int = 2048): Pair<Int, Int> {
    val safeW = fitW.coerceAtLeast(1f)
    val safeH = fitH.coerceAtLeast(1f)
    val longest = max(safeW, safeH)
    val ratio = if (longest > maxEdge.toFloat()) maxEdge.toFloat() / longest else 1f
    return (safeW * ratio).roundToInt().coerceAtLeast(1) to (safeH * ratio).roundToInt().coerceAtLeast(1)
}

internal data class TextLayoutMetrics(
    val lines: List<String>,
    val textSize: Float,
    val lineHeight: Float,
    val maxLineWidth: Float,
    val totalHeight: Float,
    val padX: Float,
    val padY: Float,
    val strokeWidth: Float
) {
    val cardHalfW: Float get() = maxLineWidth * 0.5f + padX
    val cardHalfH: Float get() = totalHeight * 0.5f + padY
    val outerHalfW: Float get() = cardHalfW + strokeWidth * 0.5f
    val outerHalfH: Float get() = cardHalfH + strokeWidth * 0.5f
}

internal fun measureTextLayout(
    obj: AnnotatorObject,
    minSide: Float,
    paint: Paint,
    scratch: AnnotatorDrawScratch? = null
): TextLayoutMetrics? {
    val lines = obj.text.trimEnd().split('\n').ifEmpty { return null }
    if (lines.all { it.isBlank() }) return null
    val textSize = AnnotatorSpec.computeTextSizePx(obj.widthFraction, obj.scale, minSide)
    paint.typeface = scratch?.boldTypeface ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    paint.textSize = textSize
    paint.textAlign = Paint.Align.CENTER
    val lineH = textSize * 1.24f
    val maxLineW = lines.maxOf { paint.measureText(it) }.coerceAtLeast(textSize)
    val totalH = lines.size * lineH
    val padX = if (obj.textBg) textSize * 0.56f else textSize * 0.24f
    val padY = if (obj.textBg) textSize * 0.34f else textSize * 0.18f
    val strokeW = if (obj.textBg) max(1.2f, textSize * 0.07f) else 0f
    return TextLayoutMetrics(lines, textSize, lineH, maxLineW, totalH, padX, padY, strokeW)
}

internal fun measureAnnotatorObjectBounds(
    obj: AnnotatorObject,
    imageW: Float,
    imageH: Float,
    scratch: AnnotatorDrawScratch? = null
): NormalizedRect {
    if (obj.tool != AnnotatorTool.TEXT || obj.points.isEmpty()) {
        return AnnotatorSpec.computeObjectBounds(obj, imageW, imageH)
    }
    val safeW = imageW.coerceAtLeast(1f)
    val safeH = imageH.coerceAtLeast(1f)
    val paint = scratch?.measurePaint ?: Paint(Paint.ANTI_ALIAS_FLAG)
    val m = measureTextLayout(obj, min(safeW, safeH), paint, scratch)
        ?: return AnnotatorSpec.computeObjectBounds(obj, safeW, safeH)
    val c = obj.points.first()
    return NormalizedRect(
        c.x - m.outerHalfW / safeW,
        c.y - m.outerHalfH / safeH,
        c.x + m.outerHalfW / safeW,
        c.y + m.outerHalfH / safeH
    )
}
