package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** 正文滚动容器在 Root 坐标系下的实时可视边界与滚动像素读取器（仅在 Placement 阶段订阅，0 重组 120fps 吸顶/吸底）。 */
val LocalEditorViewportBounds = compositionLocalOf<MutableState<Rect?>> { mutableStateOf(null) }
val LocalEditorScrollValue = compositionLocalOf<() -> Int> { { 0 } }

/**
 * 画廊级默认图片自适应比例算法（纯函数，支持 JVM 单测）：
 * - 横图（aspect >= 1.15）：占正文列宽 86% 居中（左右各留约 7% 呼吸边距，不侵占左侧待办/列表缩进轨）；
 * - 方图（0.80 <= aspect < 1.15）：占 74% 居中；
 * - 竖屏长截图（aspect < 0.80）：按最大视觉高度 340dp 等比收敛宽度（42%..66%）。
 */
internal fun computeEditorialAdaptiveFraction(aspectRatio: Float?, containerWidthDp: Float): Float {
    val safeW = containerWidthDp.coerceAtLeast(160f)
    if (aspectRatio == null || !aspectRatio.isFinite() || aspectRatio <= 0f) return 0.82f
    return when {
        aspectRatio >= 1.15f -> 0.86f
        aspectRatio >= 0.80f -> 0.74f
        else -> minOf(0.66f, (340f * aspectRatio) / safeW).coerceIn(0.42f, 0.66f)
    }
}

/** 计算图片顶部操作条在图片容器内的吸顶 Y 偏移：短图紧贴图顶，超长图自动吸附在可视视口顶端。 */
internal fun computeStickyToolbarY(
    imageTop: Float,
    imageHeight: Float,
    viewportTop: Float?,
    toolbarHeight: Float,
    margin: Float
): Int {
    val maxY = (imageHeight - toolbarHeight - margin).coerceAtLeast(margin)
    if (viewportTop == null) return margin.roundToInt()
    val desired = (viewportTop + margin - imageTop).coerceIn(margin, maxY)
    return desired.roundToInt()
}

/** 计算图片右下角缩放手柄在图片容器内的吸底 Y 偏移：短图落于图底右角，超长图自动吸附在可视视口底端。 */
internal fun computeStickyHandleY(
    imageTop: Float,
    imageHeight: Float,
    viewportBottom: Float?,
    handleSize: Float,
    minTopY: Float,
    margin: Float
): Int {
    val bottomDefault = (imageHeight - handleSize - margin).coerceAtLeast(minTopY)
    if (viewportBottom == null) return bottomDefault.roundToInt()
    val visibleBottomInImg = viewportBottom - margin - handleSize - imageTop
    return visibleBottomInImg.coerceIn(minTopY, bottomDefault).roundToInt()
}

private const val MAX_DECODE_WIDTH_PX = 1600
private const val MAX_DECODE_HEIGHT_PX = 4096

/** 缩放松手/点步进后的短暂乐观锁值，避免上游异步解析完成前 1~2 帧回弹旧宽度导致闪烁。 */
private data class PendingWidthCommit(val targetPct: Int?)

/**
 * 笔记内可缩放图片块（画廊默认比例 + 反色高对比度悬浮操作条 + 超长图可视视口吸顶/吸底跟随）。
 */
@Composable
fun ResizableNoteImageBlock(
    src: String,
    alt: String,
    widthPercent: Int?,
    selected: Boolean,
    dimmed: Boolean = false,
    containerWidthDp: Float? = null,
    @Suppress("UNUSED_PARAMETER") dockHaze: HazeState,
    resolveMediaFile: (String) -> File,
    onSelectToggle: () -> Unit,
    onCommitWidth: (Int?) -> Unit,
    onPreviewFullscreen: () -> Unit,
    onAnnotate: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val viewportBoundsState = LocalEditorViewportBounds.current
    val readScrollValue = LocalEditorScrollValue.current
    val imeInsets = WindowInsets.ime
    val navInsets = WindowInsets.navigationBars
    val model: Any = remember(src) {
        if (src.startsWith("http://", true) || src.startsWith("https://", true)) src else resolveMediaFile(src)
    }
    // 脱离 draggingPct 缓存解码请求，并锁定最大解码尺寸 1600x4096 (Precision.INEXACT)
    val imageRequest = remember(context, model) {
        ImageRequest.Builder(context)
            .data(model)
            .size(MAX_DECODE_WIDTH_PX, MAX_DECODE_HEIGHT_PX)
            .scale(Scale.FIT)
            .precision(Precision.INEXACT)
            .build()
    }
    val cacheKey = remember(model, src) { (model as? File)?.absolutePath ?: src }
    var intrinsicAspect by remember(cacheKey) { mutableStateOf(EditorImageAspectCache.get(cacheKey)) }
    var loadFailed by remember(cacheKey) { mutableStateOf(false) }
    var draggingPct by remember(src) { mutableStateOf<Int?>(null) }
    var pendingCommit by remember(src, widthPercent) { mutableStateOf<PendingWidthCommit?>(null) }
    val imageCoordsRef = remember(src) { mutableStateOf<LayoutCoordinates?>(null) }
    val latestCommit by rememberUpdatedState(onCommitWidth)

    LaunchedEffect(pendingCommit) {
        if (pendingCommit != null) {
            delay(300L)
            pendingCommit = null
        }
    }

    val containerDp = (containerWidthDp ?: (LocalConfiguration.current.screenWidthDp - 40f)).coerceAtLeast(160f)
    val containerPx = with(density) { containerDp.dp.toPx().coerceAtLeast(120f) }
    val adaptivePct = (computeEditorialAdaptiveFraction(intrinsicAspect, containerDp) * 100f).roundToInt().coerceIn(20, 100)
    val pc = pendingCommit
    val committedOrUpstreamPct = if (pc != null) pc.targetPct else widthPercent
    val effectivePct = draggingPct ?: committedOrUpstreamPct?.coerceIn(20, 100) ?: adaptivePct
    val latestUpstreamWidth by rememberUpdatedState(widthPercent)
    val commitWithGuard: (Int?) -> Unit = { nextPct ->
        val normalized = nextPct?.coerceIn(20, 100)
        if (normalized != latestUpstreamWidth) {
            pendingCommit = PendingWidthCommit(normalized)
            latestCommit(normalized)
        }
    }
    val fraction = (effectivePct / 100f).coerceIn(0.20f, 1f)
    val frameShape = RoundedCornerShape(14.dp)
    val toolbarHeightPx = with(density) { 40.dp.toPx() }
    val handleSizePx = with(density) { 30.dp.toPx() }
    val marginPx = with(density) { 10.dp.toPx() }
    val handleEdgeGapPx = with(density) { 8.dp.toPx() }
    val knownAspect = intrinsicAspect?.takeIf { it.isFinite() && it in 0.01f..100f }
    // 若未命中预热缓存且无固定百分比，首帧先隐形待拿到真实宽高比后以最终宽比直出，杜绝 82%->42% 的 1 帧闪烁残影
    val awaitingAdaptiveAspect = widthPercent == null && knownAspect == null && !loadFailed

    // 全宽外层容器确保图片缩到 20% 时顶部反色操作条依然完整无裁切，且支持超长图视口吸顶/吸底
    Box(
        modifier = modifier.fillMaxWidth().padding(vertical = 8.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(fraction)
                    .then(if (knownAspect != null) Modifier.aspectRatio(knownAspect) else Modifier)
                    .then(if (selected) Modifier.onGloballyPositioned { imageCoordsRef.value = it } else Modifier)
                    .alpha(if (awaitingAdaptiveAspect) 0f else if (dimmed && !selected) 0.45f else 1f)
                    .clip(frameShape)
                    .background(colors.paperWarm.copy(alpha = 0.45f))
                    .border(
                        width = if (selected) 1.8.dp else 0.75.dp,
                        color = if (selected) colors.accent else colors.paperDeep.copy(alpha = 0.65f),
                        shape = frameShape
                    )
                    .clickable(onClick = onSelectToggle)
            ) {
                AsyncImage(
                    model = imageRequest,
                    contentDescription = alt.ifBlank { "笔记图片" },
                    contentScale = if (knownAspect != null) ContentScale.Crop else ContentScale.FillWidth,
                    onSuccess = { state ->
                        val s = state.painter.intrinsicSize
                        if (s.width > 0f && s.height > 0f) {
                            val nextAspect = s.width / s.height
                            EditorImageAspectCache.put(cacheKey, nextAspect)
                            if (intrinsicAspect == null || abs(nextAspect - intrinsicAspect!!) > 0.02f) {
                                intrinsicAspect = nextAspect
                            }
                        }
                    },
                    onError = { loadFailed = true },
                    modifier = if (knownAspect != null) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
                )
            }

            AnimatedVisibility(
                visible = selected,
                enter = fadeIn(tween(130)) + scaleIn(tween(150, easing = SujiTokens.EaseOut), initialScale = 0.92f),
                exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.94f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset {
                        readScrollValue()
                        val coords = imageCoordsRef.value?.takeIf { it.isAttached }
                        val vp = viewportBoundsState.value
                        val y = if (coords != null) {
                            // 必须使用未裁剪的 positionInRoot().y 与 size.height（boundsInRoot 会被滚动视口裁切导致吸顶失灵）
                            val imgTop = coords.positionInRoot().y
                            val imgHeight = coords.size.height.toFloat()
                            computeStickyToolbarY(imgTop, imgHeight, vp?.top, toolbarHeightPx, marginPx)
                        } else marginPx.roundToInt()
                        IntOffset(0, y)
                    }
            ) {
                ImageResizeToolbar(
                    activePct = effectivePct,
                    isAdaptive = committedOrUpstreamPct == null && draggingPct == null,
                    onStep = { delta ->
                        commitWithGuard((((effectivePct + delta) / 5f).roundToInt() * 5).coerceIn(20, 100))
                    },
                    onReset = { pendingCommit = null; latestCommit(null) },
                    onPreview = onPreviewFullscreen,
                    onAnnotate = onAnnotate,
                    onDelete = onDelete
                )
            }

            AnimatedVisibility(
                visible = selected,
                enter = fadeIn(tween(130)) + scaleIn(tween(150, easing = SujiTokens.EaseOut), initialScale = 0.86f),
                exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.86f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        readScrollValue()
                        val coords = imageCoordsRef.value?.takeIf { it.isAttached }
                        val vp = viewportBoundsState.value
                        val navBottomPx = if (imeInsets.getBottom(density) > 0) 0f else navInsets.getBottom(density).toFloat()
                        val parentW = coords?.parentLayoutCoordinates?.size?.width?.toFloat()?.takeIf { it > 0f } ?: containerPx
                        val insetPx = ((parentW * (1f - fraction)) * 0.5f + handleEdgeGapPx).roundToInt()
                        val y = if (coords != null) {
                            val imgTop = coords.positionInRoot().y
                            val imgHeight = coords.size.height.toFloat()
                            val minTop = (toolbarHeightPx + marginPx * 1.5f).coerceAtMost((imgHeight - handleSizePx).coerceAtLeast(0f))
                            computeStickyHandleY(imgTop, imgHeight, vp?.bottom?.minus(navBottomPx), handleSizePx, minTop, marginPx)
                        } else marginPx.roundToInt()
                        IntOffset(-insetPx, y)
                    }
            ) {
                val liveContainerPx = imageCoordsRef.value?.takeIf { it.isAttached }
                    ?.parentLayoutCoordinates?.size?.width?.toFloat()?.takeIf { it > 0f } ?: containerPx
                ImageResizeDragHandle(
                    containerPx = liveContainerPx,
                    effectivePct = effectivePct,
                    draggingPct = draggingPct,
                    onDraggingPctChange = { draggingPct = it },
                    onCommit = commitWithGuard
                )
            }
        }
    }
}

@Composable
private fun ImageResizeDragHandle(
    containerPx: Float,
    effectivePct: Int,
    draggingPct: Int?,
    onDraggingPctChange: (Int?) -> Unit,
    onCommit: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val startPctState by rememberUpdatedState(effectivePct)
    val latestPctState by rememberUpdatedState(draggingPct)
    val onDragChange by rememberUpdatedState(onDraggingPctChange)
    val onCommitState by rememberUpdatedState(onCommit)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (draggingPct != null) {
            Box(
                modifier = Modifier
                    .shadow(6.dp, RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .background(colors.accent)
                    .padding(horizontal = 9.dp, vertical = 3.5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "$draggingPct%",
                    style = sujiTightTextStyle(FontFamily.Monospace, 11.5.sp, 12.sp, colors.onAccent, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Box(
            modifier = Modifier
                .size(30.dp)
                .shadow(6.dp, CircleShape)
                .clip(CircleShape)
                .background(colors.accent)
                .border(1.8.dp, Color.White, CircleShape)
                .pointerInput(containerPx) {
                    var startPx = 0f
                    var totalDx = 0f
                    detectDragGestures(
                        onDragStart = {
                            startPx = containerPx * (startPctState / 100f)
                            totalDx = 0f
                            onDragChange(startPctState)
                        },
                        onDragEnd = {
                            val finalPct = latestPctState
                            if (finalPct != null) onCommitState(finalPct)
                            onDragChange(null)
                        },
                        onDragCancel = { onDragChange(null) }
                    ) { change, dragAmount ->
                        change.consume()
                        totalDx += dragAmount.x * 2f
                        val nextPx = (startPx + totalDx).coerceIn(containerPx * 0.2f, containerPx)
                        onDragChange(((nextPx / containerPx) * 100f).roundToInt().coerceIn(20, 100))
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.OpenInFull, "拖拽等比例缩放图片", tint = colors.onAccent, modifier = Modifier.size(15.dp))
        }
    }
}
