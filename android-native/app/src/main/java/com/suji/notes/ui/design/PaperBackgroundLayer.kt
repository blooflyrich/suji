package com.suji.notes.ui.design

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.suji.notes.ui.theme.LocalSujiColors
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * 全局自定义背景图视觉规格（1:1 对齐 `v3.2.2 BackgroundLayer.tsx` 与 `AppConfig` 字段）。
 */
@Immutable
data class SujiBackgroundSpec(
    val imagePath: String = "",
    val displayName: String = "",
    val fit: String = "cover",
    val dim: Float = 0.25f,
    val blur: Float = 0f,
    val scale: Float = 1f,
    val positionX: Float = 50f,
    val positionY: Float = 50f
) {
    val hasImage: Boolean get() = imagePath.isNotBlank()
}

val LocalSujiBackground = staticCompositionLocalOf { SujiBackgroundSpec() }

/**
 * 1:1 复刻 `v3.2.2` 手工宣纸底纹与自定义背景图层（独立于内容层，作为兄弟 `bgHazeState` 的实时采样源）：
 * - 自定义背景支持填充 / 完整 / 平铺、遮罩透明度、缩放、横纵定位与 Android 12+ GPU 实时模糊；
 * - 液态玻璃卡片与浮窗可自然透出底层宣纸细纹或自定义壁纸。
 */
@Composable
fun PaperBackgroundLayer(
    bgHazeState: HazeState? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val bg = LocalSujiBackground.current
    val bgFileInfo by produceState<Pair<File, Long>?>(initialValue = null, bg.imagePath) {
        val trimmed = bg.imagePath.trim()
        value = if (trimmed.isEmpty()) null else withContext(Dispatchers.IO) {
            val f = File(trimmed)
            if (f.exists() && f.length() > 0L) f to f.lastModified() else null
        }
    }
    val baseMod = modifier
        .fillMaxSize()
        .background(colors.paper)
        .let { if (bgHazeState != null) it.hazeSource(bgHazeState) else it }

    Box(modifier = baseMod.clipToBounds()) {
        if (bgFileInfo != null) {
            val (file, lastMod) = bgFileInfo!!
            CustomBackgroundImageLayer(file = file, lastModified = lastMod, spec = bg)
            val dimAlpha = bg.dim.coerceIn(0f, 1f)
            if (dimAlpha > 0.005f) {
                Box(modifier = Modifier.fillMaxSize().background(colors.paper.copy(alpha = dimAlpha)))
            }
        }
        PaperTextureOverlay(
            texture = colors.paperTexture,
            isDark = colors.isDark,
            alphaScale = if (bgFileInfo != null) 0.45f else 1f
        )
    }
}

@Composable
private fun CustomBackgroundImageLayer(
    file: File,
    lastModified: Long,
    spec: SujiBackgroundSpec
) {
    val context = LocalContext.current
    val hx = (spec.positionX / 100f).coerceIn(0f, 1f)
    val hy = (spec.positionY / 100f).coerceIn(0f, 1f)
    val safeScale = spec.scale.coerceIn(0.5f, 2f)
    val safeBlur = spec.blur.coerceIn(0f, 20f)
    val blurMod = if (safeBlur > 0.25f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(safeBlur.dp)
    } else {
        Modifier
    }
    val transformMod = Modifier
        .fillMaxSize()
        .graphicsLayer {
            scaleX = safeScale
            scaleY = safeScale
            transformOrigin = TransformOrigin(hx, hy)
        }
        .then(blurMod)

    if (spec.fit == "repeat") {
        var tiledBitmap by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(file.absolutePath, lastModified) {
            tiledBitmap = withContext(Dispatchers.IO) {
                runCatching { decodeDownsampledForTile(file) }.getOrNull()
            }
        }
        val bmp = tiledBitmap
        if (bmp != null) {
            Box(
                modifier = transformMod.drawWithCache {
                    val brush = ShaderBrush(ImageShader(bmp, TileMode.Repeated, TileMode.Repeated))
                    onDrawBehind { drawRect(brush = brush) }
                }
            )
        }
        return
    }

    val request = remember(context, file.absolutePath, lastModified) {
        ImageRequest.Builder(context)
            .data(file)
            .crossfade(false)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        contentScale = if (spec.fit == "contain") ContentScale.Fit else ContentScale.Crop,
        alignment = BiasAlignment(hx * 2f - 1f, hy * 2f - 1f),
        modifier = transformMod
    )
}

private fun decodeDownsampledForTile(file: File): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
}

@Composable
fun PaperTextureOverlay(
    texture: String,
    isDark: Boolean,
    modifier: Modifier = Modifier,
    alphaScale: Float = 1f
) {
    if (texture == "off" || alphaScale <= 0.005f) return
    val colors = LocalSujiColors.current
    val isRich = texture == "rich"
    val scale = alphaScale.coerceIn(0f, 1f)

    val laidAlpha = when {
        isRich && isDark -> 0.055f
        isRich -> 0.48f
        isDark -> 0.028f
        else -> 0.28f
    } * scale
    val laidColor = if (isDark) colors.ink.copy(alpha = laidAlpha) else colors.paperDeep.copy(alpha = laidAlpha)
    val chainAlpha = (if (isDark) 0.042f else 0.34f) * scale
    val chainColor = if (isDark) colors.ink.copy(alpha = chainAlpha) else colors.paperDeep.copy(alpha = chainAlpha)
    val sheenColor = if (isDark) {
        Color.White.copy(alpha = (if (isRich) 0.045f else 0.03f) * scale)
    } else {
        Color.White.copy(alpha = (if (isRich) 0.42f else 0.30f) * scale)
    }

    // 用 drawWithCache 预烘焙极小可平铺纹理瓦片（约 1~8 KB），将每帧 ~200 次 drawLine 压缩为 2 次 GPU drawRect
    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val sheenBrush = Brush.radialGradient(
                    colors = listOf(sheenColor, Color.Transparent),
                    center = Offset(w * 0.5f, 0f),
                    radius = (w * 0.72f).coerceAtLeast(1f)
                )
                val laidStepPx = (if (isRich) 5.dp else 6.dp).toPx().roundToInt().coerceAtLeast(5)
                val chainStepPx = if (isRich) 42.dp.toPx().roundToInt().coerceAtLeast(48) else 16
                val tileBmp = buildPaperTileBitmap(
                    widthPx = chainStepPx,
                    heightPx = laidStepPx,
                    laidStrokePx = 0.75.dp.toPx().coerceAtLeast(1f),
                    laidColorArgb = laidColor.toArgb(),
                    drawChain = isRich,
                    chainStrokePx = 0.85.dp.toPx().coerceAtLeast(1f),
                    chainColorArgb = chainColor.toArgb()
                )
                val tileBrush = ShaderBrush(ImageShader(tileBmp, TileMode.Repeated, TileMode.Repeated))
                onDrawBehind {
                    drawRect(brush = sheenBrush)
                    drawRect(brush = tileBrush)
                }
            }
    )
}

private fun buildPaperTileBitmap(
    widthPx: Int,
    heightPx: Int,
    laidStrokePx: Float,
    laidColorArgb: Int,
    drawChain: Boolean,
    chainStrokePx: Float,
    chainColorArgb: Int
): ImageBitmap {
    val bmp = Bitmap.createBitmap(widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        style = AndroidPaint.Style.STROKE
        color = laidColorArgb
        strokeWidth = laidStrokePx
    }
    val lineY = (heightPx - laidStrokePx * 0.5f).coerceAtLeast(0f)
    canvas.drawLine(0f, lineY, widthPx.toFloat(), lineY, paint)
    if (drawChain) {
        paint.color = chainColorArgb
        paint.strokeWidth = chainStrokePx
        val lineX = widthPx * 0.65f
        canvas.drawLine(lineX, 0f, lineX, heightPx.toFloat(), paint)
    }
    return bmp.asImageBitmap()
}
