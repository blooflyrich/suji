package com.suji.notes.ui.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.noties.jlatexmath.JLatexMathDrawable
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 纯离线原生 LaTeX 数学公式渲染缓存引擎（基于 JLaTeXMath，零 WebView）：
 * - 按字节预算（~10MB）管理内存 `LruCache`，并限制单张公式最大宽高 `<= 4096` 防 OOM / 纹理超限；
 * - 提供 O(1) 纯内存查表 `getCached`，命中时首帧直出零 1 帧闪烁。
 */
object LatexBitmapCache {
    private const val MAX_CACHE_BYTES = 10 * 1024 * 1024
    internal const val MAX_BITMAP_DIM = 4096

    private data class CachedLatex(val bitmap: Bitmap, val imageBitmap: ImageBitmap)

    private val cache = object : LruCache<String, CachedLatex>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: CachedLatex): Int =
            value.bitmap.allocationByteCount.coerceAtLeast(1)
    }

    private fun buildKey(latex: String, textSizePx: Float, colorArgb: Int, centered: Boolean): String =
        "${latex.trim()}|${textSizePx.roundToInt()}|$colorArgb|$centered"

    /** 等比收敛超宽/超高公式位图尺寸至 `<= maxDim`（纯函数，支持 JVM 单测）。 */
    internal fun clampBitmapDimensions(rawW: Int, rawH: Int, maxDim: Int = MAX_BITMAP_DIM): Triple<Int, Int, Float> {
        val w = max(1, rawW)
        val h = max(1, rawH)
        if (w <= maxDim && h <= maxDim) return Triple(w, h, 1f)
        val scale = maxDim.toFloat() / max(w, h).toFloat()
        return Triple(
            max(1, (w * scale).roundToInt().coerceAtMost(maxDim)),
            max(1, (h * scale).roundToInt().coerceAtMost(maxDim)),
            scale
        )
    }

    fun getCached(latex: String, textSizePx: Float, colorArgb: Int, centered: Boolean = true): ImageBitmap? {
        if (latex.isBlank()) return null
        val key = buildKey(latex, textSizePx, colorArgb, centered)
        return cache.get(key)?.takeIf { !it.bitmap.isRecycled }?.imageBitmap
    }

    fun getCachedAndroidBitmap(latex: String, textSizePx: Float, colorArgb: Int, centered: Boolean = true): Bitmap? {
        if (latex.isBlank()) return null
        val key = buildKey(latex, textSizePx, colorArgb, centered)
        return cache.get(key)?.takeIf { !it.bitmap.isRecycled }?.bitmap
    }

    private fun renderEntrySync(
        latex: String,
        textSizePx: Float,
        colorArgb: Int,
        centered: Boolean
    ): CachedLatex? {
        val trimmed = latex.trim()
        if (trimmed.isEmpty()) return null
        val key = "$trimmed|${textSizePx.roundToInt()}|$colorArgb|$centered"
        cache.get(key)?.let { if (!it.bitmap.isRecycled) return it }

        return runCatching {
            val drawable = JLatexMathDrawable.builder(trimmed)
                .textSize(textSizePx)
                .color(colorArgb)
                .padding(4)
                .align(if (centered) JLatexMathDrawable.ALIGN_CENTER else JLatexMathDrawable.ALIGN_LEFT)
                .build()
            val rawW = max(1, drawable.intrinsicWidth)
            val rawH = max(1, drawable.intrinsicHeight)
            val (w, h, scale) = clampBitmapDimensions(rawW, rawH)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (scale < 1f) canvas.scale(scale, scale)
            drawable.setBounds(0, 0, rawW, rawH)
            drawable.draw(canvas)
            val entry = CachedLatex(bmp, bmp.asImageBitmap())
            if (bmp.allocationByteCount <= MAX_CACHE_BYTES / 2) {
                cache.put(key, entry)
            }
            entry
        }.getOrNull()
    }

    fun renderAndroidBitmapSync(
        latex: String,
        textSizePx: Float,
        colorArgb: Int,
        centered: Boolean = true
    ): Bitmap? = renderEntrySync(latex, textSizePx, colorArgb, centered)?.bitmap

    fun renderSync(latex: String, textSizePx: Float, colorArgb: Int, centered: Boolean = true): ImageBitmap? =
        renderEntrySync(latex, textSizePx, colorArgb, centered)?.imageBitmap
}

@Composable
fun LatexFormulaView(
    latex: String,
    color: Color,
    fontSize: TextUnit = 16.sp,
    isDisplayBlock: Boolean = true,
    preloadedBitmap: ImageBitmap? = null,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val textSizePx = with(density) { fontSize.toPx() * (if (isDisplayBlock) 1.24f else 1.06f) }
    val colorArgb = color.toArgb()
    val initial = preloadedBitmap ?: remember(latex, textSizePx, colorArgb, isDisplayBlock) {
        LatexBitmapCache.getCached(latex, textSizePx, colorArgb, centered = isDisplayBlock)
    }

    val bitmap by produceState(initialValue = initial, latex, textSizePx, colorArgb, isDisplayBlock, initial) {
        if (initial != null) {
            value = initial
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            LatexBitmapCache.renderSync(latex, textSizePx, colorArgb, centered = isDisplayBlock)
        }
    }

    val bmp = bitmap
    if (bmp != null) {
        val dpW = with(density) { bmp.width.toDp() }
        val dpH = with(density) { bmp.height.toDp() }
        if (isDisplayBlock) {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = bmp,
                    contentDescription = latex,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(dpW, dpH)
                )
            }
        } else {
            Image(
                bitmap = bmp,
                contentDescription = latex,
                contentScale = ContentScale.Fit,
                modifier = modifier
                    .padding(horizontal = 2.dp)
                    .size(dpW, dpH)
            )
        }
    } else {
        Text(
            text = if (isDisplayBlock) "$$\n$latex\n$$" else "$$latex$",
            color = color.copy(alpha = 0.72f),
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            modifier = modifier.padding(vertical = 2.dp)
        )
    }
}
