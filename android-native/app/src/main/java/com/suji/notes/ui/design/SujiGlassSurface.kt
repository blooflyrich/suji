package com.suji.notes.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlin.math.max
import kotlin.math.min

private class ShadowRingSpec(
    val topLeft: Offset,
    val rectSize: Size,
    val cornerRadius: CornerRadius,
    val brush: Brush,
    val stroke: Stroke
)

/**
 * 透明玻璃卡片专用 120fps 纯卡外柔影（`drawWithCache` 零逐帧分配）：
 * - 绕过 Android Skia `Modifier.shadow` 的不透明实体挖空机制（杜绝透明玻璃卡中间出现「回字形」双框）；
 * - 6 圈向卡片外侧衰减的矢量圆角描边，内边界严格 `>= 0`（卡片内部 0 像素触碰），零 `BlurMaskFilter`、零 `clipOutPath`。
 */
private fun Modifier.prismCardOuterShadow(
    shape: Shape,
    elevation: Dp,
    tintAccent: Color,
    isDark: Boolean
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) {
        return@drawWithCache onDrawBehind {}
    }
    val baseRadius = when (val o = shape.createOutline(size, layoutDirection, this)) {
        is Outline.Rounded -> o.roundRect.topLeftCornerRadius.x
        else -> 0f
    }
    val lift = (elevation.value / 6f).coerceIn(0.60f, 1.30f)
    val shadowInk = if (isDark) Color.Black else Color(0xFF14201C)

    // (起始外扩 dp, 结束外扩 dp, 中性影底缘 α, 折射彩光底缘 α)
    val bands = arrayOf(
        floatArrayOf(0.0f, 1.3f, if (isDark) 0.30f else 0.105f, if (isDark) 0.14f else 0.065f),
        floatArrayOf(1.3f, 2.8f, if (isDark) 0.21f else 0.068f, if (isDark) 0.12f else 0.060f),
        floatArrayOf(2.8f, 4.6f, if (isDark) 0.13f else 0.040f, if (isDark) 0.09f else 0.048f),
        floatArrayOf(4.6f, 6.8f, if (isDark) 0.07f else 0.022f, if (isDark) 0.055f else 0.032f),
        floatArrayOf(6.8f, 9.2f, if (isDark) 0.035f else 0.010f, if (isDark) 0.028f else 0.016f),
        floatArrayOf(9.2f, 11.6f, if (isDark) 0.014f else 0.004f, if (isDark) 0.012f else 0.006f)
    )

    val rings = ArrayList<ShadowRingSpec>(bands.size * 2)
    val overlapPx = 0.45.dp.toPx()
    for (b in bands) {
        val d0 = (b[0] * lift).dp.toPx()
        val d1 = (b[1] * lift).dp.toPx()
        val mid = (d0 + d1) * 0.5f
        val sw = (d1 - d0) + overlapPx
        val tl = Offset(-mid, -mid)
        val sz = Size(w + mid * 2f, h + mid * 2f)
        val cr = CornerRadius(baseRadius + mid, baseRadius + mid)
        val stroke = Stroke(width = sw)

        val darkAlpha = b[2]
        rings.add(
            ShadowRingSpec(
                topLeft = tl,
                rectSize = sz,
                cornerRadius = cr,
                brush = Brush.verticalGradient(
                    0.00f to shadowInk.copy(alpha = darkAlpha * 0.12f),
                    0.50f to shadowInk.copy(alpha = darkAlpha * 0.42f),
                    1.00f to shadowInk.copy(alpha = darkAlpha),
                    startY = -mid,
                    endY = h + mid
                ),
                stroke = stroke
            )
        )
        val tintAlpha = b[3]
        rings.add(
            ShadowRingSpec(
                topLeft = tl,
                rectSize = sz,
                cornerRadius = cr,
                brush = Brush.verticalGradient(
                    0.00f to Color.Transparent,
                    0.48f to tintAccent.copy(alpha = tintAlpha * 0.35f),
                    1.00f to tintAccent.copy(alpha = tintAlpha),
                    startY = -mid,
                    endY = h + mid
                ),
                stroke = stroke
            )
        )
    }

    onDrawBehind {
        for (ring in rings) {
            drawRoundRect(
                brush = ring.brush,
                topLeft = ring.topLeft,
                size = ring.rectSize,
                cornerRadius = ring.cornerRadius,
                style = ring.stroke
            )
        }
    }
}

/**
 * 为 `enablePrism = true` 液态玻璃卡片构造零逐帧分配的 `drawWithCache` 光学渲染器：
 * - `drawContent()` 之前：单层 156° 高通透水晶渐变（中段仅 11% 白度，整张卡片均匀透出宣纸纹路）+ 右下/左下双色琉璃折射池；
 * - `drawContent()` 之后：仅沿轮廓极窄边缘绘制上/左厚玻璃倒角、柔和水光底唇与 360° 亮白菲涅尔玻璃棱边。
 */
private fun Modifier.prismCrystalGlassOverlay(
    shape: Shape,
    colors: SujiColors,
    tintAccent: Color
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) {
        return@drawWithCache onDrawWithContent { drawContent() }
    }
    val diag = max(w, h)
    val shortSide = min(w, h)
    val isDark = colors.isDark

    val crystalBase = Brush.linearGradient(
        0.00f to if (isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.34f),
        0.44f to if (isDark) Color.White.copy(alpha = 0.03f) else Color.White.copy(alpha = 0.10f),
        0.78f to tintAccent.copy(alpha = if (isDark) 0.06f else 0.045f),
        1.00f to tintAccent.copy(alpha = if (isDark) 0.14f else 0.10f),
        start = Offset(0f, 0f),
        end = Offset(w * 0.42f, h)
    )
    val topSheen = Brush.radialGradient(
        0.0f to Color.White.copy(alpha = if (isDark) 0.14f else 0.24f),
        0.45f to Color.White.copy(alpha = if (isDark) 0.04f else 0.06f),
        0.75f to Color.Transparent,
        center = Offset(w * 0.24f, -h * 0.06f),
        radius = shortSide * 0.68f
    )
    val warmBreath = Brush.radialGradient(
        0.0f to colors.prismWarm.copy(alpha = if (isDark) 0.12f else 0.08f),
        0.70f to Color.Transparent,
        center = Offset(w * 0.88f, h * 0.04f),
        radius = shortSide * 0.56f
    )
    val primaryPool = Brush.radialGradient(
        0.0f to tintAccent.copy(alpha = if (isDark) 0.26f else 0.22f),
        0.48f to tintAccent.copy(alpha = if (isDark) 0.09f else 0.08f),
        0.78f to Color.Transparent,
        center = Offset(w * 0.78f, h * 1.04f),
        radius = diag * 0.68f
    )
    val coolPool = Brush.radialGradient(
        0.0f to colors.prismCool.copy(alpha = if (isDark) 0.18f else 0.13f),
        0.48f to colors.prismCool.copy(alpha = if (isDark) 0.05f else 0.04f),
        0.75f to Color.Transparent,
        center = Offset(w * 0.16f, h * 1.03f),
        radius = diag * 0.54f
    )

    val topLipPx = 3.5.dp.toPx().coerceAtMost(h * 0.20f)
    val leftLipPx = 2.5.dp.toPx().coerceAtMost(w * 0.12f)
    val bottomLipPx = 9.dp.toPx().coerceAtMost(h * 0.28f)
    val topLip = Brush.verticalGradient(
        0.0f to Color.White.copy(alpha = if (isDark) 0.24f else 0.78f),
        1.0f to Color.Transparent,
        startY = 0f,
        endY = topLipPx
    )
    val leftLip = Brush.horizontalGradient(
        0.0f to Color.White.copy(alpha = if (isDark) 0.12f else 0.44f),
        1.0f to Color.Transparent,
        startX = 0f,
        endX = leftLipPx
    )
    val bottomLip = Brush.verticalGradient(
        0.0f to Color.Transparent,
        0.60f to tintAccent.copy(alpha = if (isDark) 0.06f else 0.04f),
        1.0f to tintAccent.copy(alpha = if (isDark) 0.16f else 0.11f),
        startY = h - bottomLipPx,
        endY = h
    )
    val rimBrush = Brush.verticalGradient(
        0.00f to Color.White.copy(alpha = if (isDark) 0.28f else 0.96f),
        0.52f to Color.White.copy(alpha = if (isDark) 0.14f else 0.78f),
        1.00f to Color.White.copy(alpha = if (isDark) 0.18f else 0.88f)
    )
    val outline = shape.createOutline(size, layoutDirection, this)
    val rimStroke = Stroke(width = 1.15.dp.toPx())

    onDrawWithContent {
        drawRect(brush = crystalBase)
        drawRect(brush = topSheen)
        drawRect(brush = warmBreath)
        drawRect(brush = primaryPool)
        drawRect(brush = coolPool)
        drawContent()
        drawRect(brush = topLip, topLeft = Offset.Zero, size = Size(w, topLipPx))
        drawRect(brush = leftLip, topLeft = Offset.Zero, size = Size(leftLipPx, h))
        drawRect(brush = bottomLip, topLeft = Offset(0f, h - bottomLipPx), size = Size(w, bottomLipPx))
        drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
    }
}

/**
 * Apple Liquid Glass 连续光学玻璃容器（120fps `drawWithCache` 零逐帧分配，严格贴合任意 `shape`）：
 * - `enablePrism = true, blurRadius = 0.dp`（宣纸背景上的瀑布流/清单玻璃卡片）：纯卡外 6 圈柔影（0 内部像素、杜绝 HWUI「回字形」挖空阴影）+ 高通透晶体层（整卡均匀透出宣纸纹路）+ 双色底部琉璃折射 + 360° 亮白菲涅尔棱边；
 * - `enablePrism = false`（底栏胶囊、圆形麦克风、同步浮窗、2A 菜单、编辑页工具浮层）：匀净通透磨砂石英玻璃（走 `dockHaze` 实时模糊）。
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
fun SujiGlassSurface(
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    shape: Shape = RoundedCornerShape(SujiTokens.CardRadiusGlass),
    prismTint: Color? = null,
    enablePrism: Boolean = true,
    elevation: Dp = 6.dp,
    blurRadius: Dp = if (enablePrism) 0.dp else 20.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val colors = LocalSujiColors.current
    val tintAccent = prismTint ?: colors.accent
    val useCrystalSeeThrough = enablePrism && blurRadius <= 0.dp

    val hazeTintColor = if (enablePrism) {
        if (colors.isDark) {
            colors.paperWarm.copy(alpha = if (hazeState != null) 0.24f else 0.78f)
        } else {
            if (hazeState != null) Color.Transparent else colors.cloud.copy(alpha = 0.78f)
        }
    } else {
        if (colors.isDark) {
            colors.paperWarm.copy(alpha = if (hazeState != null) 0.74f else 0.90f)
        } else {
            colors.cloud.copy(alpha = if (hazeState != null) 0.76f else 0.92f)
        }
    }

    val frostedSheen = remember(colors.isDark) {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = if (colors.isDark) 0.09f else 0.34f),
            0.38f to Color.White.copy(alpha = if (colors.isDark) 0.02f else 0.06f),
            1.0f to Color.Transparent
        )
    }
    val frostedRim = remember(colors) {
        Brush.verticalGradient(
            listOf(
                if (colors.isDark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.88f),
                if (colors.isDark) Color.White.copy(alpha = 0.08f) else colors.paperDeep.copy(alpha = 0.42f)
            )
        )
    }

    val shadowMod = if (enablePrism) {
        Modifier.prismCardOuterShadow(shape = shape, elevation = elevation, tintAccent = tintAccent, isDark = colors.isDark)
    } else {
        Modifier.shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = colors.ink.copy(alpha = if (colors.isDark) 0.36f else 0.10f),
            spotColor = colors.ink.copy(alpha = if (colors.isDark) 0.44f else 0.14f)
        )
    }

    val hazeStyle = remember(colors.paper, hazeTintColor, blurRadius) {
        HazeStyle(
            backgroundColor = colors.paper,
            tint = HazeTint(hazeTintColor),
            blurRadius = blurRadius,
            noiseFactor = 0f
        )
    }

    val hazeMod = when {
        useCrystalSeeThrough -> Modifier
        hazeState != null -> Modifier.hazeEffect(state = hazeState) {
            style = hazeStyle
            inputScale = HazeInputScale.Fixed(0.45f)
        }
        else -> Modifier.background(hazeTintColor)
    }

    val overlayMod = if (enablePrism) {
        Modifier.prismCrystalGlassOverlay(shape = shape, colors = colors, tintAccent = tintAccent)
    } else {
        Modifier
            .background(frostedSheen)
            .drawWithCache {
                val outline = shape.createOutline(size, layoutDirection, this)
                val stroke = Stroke(width = 0.85.dp.toPx())
                onDrawWithContent {
                    drawContent()
                    drawOutline(outline = outline, brush = frostedRim, style = stroke)
                }
            }
    }

    Box(
        modifier = modifier
            .then(shadowMod)
            .clip(shape)
            .then(hazeMod)
            .then(overlayMod),
        content = content
    )
}
