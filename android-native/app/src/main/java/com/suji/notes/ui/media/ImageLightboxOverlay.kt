package com.suji.notes.ui.media

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.LightboxSession
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

private val InkGlassBg = Color(0xCC161816)
private val InkGlassBorder = Color(0x38FFFFFF)
private val InkGlassInk = Color(0xFFF6F4EE)
private val InkGlassDivider = Color(0x2EFFFFFF)

/**
 * 全屏多图高清缩放灯箱（`HorizontalPager` + Coil 3 + 纯 GPU 零重组多点缩放引擎）：
 * - 支持双指捏合（1×–5×）、双击锚点缩放（1× ↔ 2.5×）、放大后单指平移及点按缩放胶囊一键归 1×；
 * - 未放大（1×）时支持上下/斜向拖拽跟手缩放出屏退场，左右横滑无损翻页；
 * - 根层严格屏蔽触摸穿透，杜绝点击漏到底层编辑器。
 */
@Composable
fun ImageLightboxOverlay(
    session: LightboxSession?,
    resolveMediaFile: (String) -> File,
    onRequestAnnotate: (noteId: String, imageRef: String) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    var cached by remember { mutableStateOf<LightboxSession?>(null) }
    if (session != null) cached = session

    AnimatedVisibility(
        visible = session != null,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150))
    ) {
        val active = cached ?: return@AnimatedVisibility
        if (active.images.isEmpty()) return@AnimatedVisibility
        ImageLightboxContent(
            session = active,
            resolveMediaFile = resolveMediaFile,
            onRequestAnnotate = onRequestAnnotate,
            onDismiss = onDismiss,
            onToast = onToast
        )
    }
}

@Composable
private fun ImageLightboxContent(
    session: LightboxSession,
    resolveMediaFile: (String) -> File,
    onRequestAnnotate: (noteId: String, imageRef: String) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val safeInitial = session.initialIndex.coerceIn(0, (session.images.size - 1).coerceAtLeast(0))
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { session.images.size })
    var showChrome by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    val pageScaleStates = remember(session) { mutableStateMapOf<Int, MutableFloatState>() }
    val pageResetters = remember(session) { HashMap<Int, () -> Unit>() }
    var isDraggingDismiss by remember { mutableStateOf(false) }
    var dismissedByDrag by remember { mutableStateOf(false) }

    val dragX = remember(session) { mutableFloatStateOf(0f) }
    val dragY = remember(session) { mutableFloatStateOf(0f) }
    val fadeDistancePx = with(density) { 320.dp.toPx() }
    val triggerDistancePx = with(density) { 102.dp.toPx() }
    val flickVelocityPxPerMs = with(density) { 0.85.dp.toPx() }

    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val hasMultiplePages = session.images.size > 1
    val currentScale by remember {
        derivedStateOf { pageScaleStates[pagerState.currentPage]?.floatValue ?: 1f }
    }
    val isCurrentZoomed by remember { derivedStateOf { currentScale > 1.02f } }

    LaunchedEffect(pagerState.settledPage) {
        pageResetters.forEach { (page, reset) ->
            if (page != pagerState.settledPage) reset()
        }
    }

    val savedMsg = sujiString(R.string.tr_lightbox_saved_to_gallery)
    val saveFailedMsg = sujiString(R.string.tr_lightbox_save_failed)
    val localOnlyMsg = sujiString(R.string.tr_lightbox_local_only_annotate)
    BackHandler(onBack = onDismiss)

    val currentSrc = session.images.getOrElse(pagerState.currentPage) { session.images.first() }
    val isCurrentLocal = !AnnotatorSpec.isRemoteImageRef(currentSrc)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, null) {}
            .drawBehind {
                val p = computeLightboxDismissProgress(dragX.floatValue, dragY.floatValue, fadeDistancePx)
                val alpha = (0.96f * (1f - 0.82f * p)).coerceIn(0f, 0.96f)
                drawRect(Color.Black.copy(alpha = alpha))
            }
            .pointerInput(session, hasMultiplePages) {
                handleLightboxDismissDrag(
                    scope = scope, dragX = dragX, dragY = dragY, hasMultiplePages = hasMultiplePages,
                    fadeDistancePx = fadeDistancePx, triggerDistancePx = triggerDistancePx, flickVelocityPxPerMs = flickVelocityPxPerMs,
                    isDismissed = { dismissedByDrag },
                    readZoomScale = { pageScaleStates[pagerState.currentPage]?.floatValue ?: 1f },
                    onDraggingChange = { isDraggingDismiss = it },
                    onStartExit = { dismissedByDrag = true },
                    onDismissed = { latestOnDismiss() }
                )
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val ox = dragX.floatValue; val oy = dragY.floatValue
                    val p = computeLightboxDismissProgress(ox, oy, fadeDistancePx)
                    translationX = ox; translationY = oy
                    val s = (1f - 0.30f * p).coerceIn(0.68f, 1f)
                    scaleX = s; scaleY = s
                }
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !isDraggingDismiss && !isCurrentZoomed,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 1
            ) { page ->
                LightboxZoomablePage(
                    model = remember(session.images[page]) {
                        val src = session.images[page]
                        if (AnnotatorSpec.isRemoteImageRef(src)) src else resolveMediaFile(src)
                    },
                    description = "${page + 1} / ${session.images.size}",
                    registerZoom = { scaleState, reset ->
                        pageScaleStates[page] = scaleState
                        pageResetters[page] = reset
                    },
                    onSingleTap = { if (!isDraggingDismiss) showChrome = !showChrome }
                )
            }
        }

        AnimatedVisibility(
            visible = showChrome && !isDraggingDismiss && !dismissedByDrag,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            LightboxTopBar(
                currentIndex = pagerState.currentPage,
                totalCount = session.images.size,
                zoomScale = currentScale,
                onResetZoom = { pageResetters[pagerState.currentPage]?.invoke() },
                showAnnotate = session.canAnnotate && session.noteId.isNotBlank(),
                showSave = isCurrentLocal,
                saving = saving,
                onAnnotate = {
                    if (!isCurrentLocal) onToast(localOnlyMsg)
                    else onRequestAnnotate(session.noteId, currentSrc)
                },
                onSave = {
                    if (saving || !isCurrentLocal) return@LightboxTopBar
                    saving = true
                    scope.launch {
                        val file = resolveMediaFile(currentSrc)
                        val ok = SujiMediaExporter.saveLocalImageFileToGallery(
                            context = context,
                            file = file,
                            baseName = file.nameWithoutExtension.ifBlank { "suji_image" }
                        )
                        saving = false
                        onToast(if (ok) savedMsg else saveFailedMsg)
                    }
                },
                onClose = onDismiss
            )
        }

        if (session.images.size > 1) {
            AnimatedVisibility(
                visible = showChrome && !isDraggingDismiss && !dismissedByDrag,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(120)),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                LightboxPageDots(current = pagerState.currentPage, total = session.images.size)
            }
        }
    }
}

@Composable
private fun LightboxZoomablePage(
    model: Any,
    description: String,
    registerZoom: (MutableFloatState, reset: () -> Unit) -> Unit,
    onSingleTap: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scale = remember(model) { mutableFloatStateOf(1f) }
    val offsetX = remember(model) { mutableFloatStateOf(0f) }
    val offsetY = remember(model) { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var intrinsicAspect by remember(model) { mutableStateOf<Float?>(null) }
    val latestSingleTap by rememberUpdatedState(onSingleTap)

    registerZoom(scale) { scale.floatValue = 1f; offsetX.floatValue = 0f; offsetY.floatValue = 0f }

    val request = remember(context, model) {
        ImageRequest.Builder(context)
            .data(model)
            .size(2560, 4096)
            .scale(Scale.FIT)
            .precision(Precision.INEXACT)
            .build()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { viewportSize = it }
            .pointerInput(model) {
                handleLightboxPageZoomGestures(
                    scope = scope,
                    scaleState = scale,
                    offsetXState = offsetX,
                    offsetYState = offsetY,
                    readViewport = { viewportSize.width.toFloat() to viewportSize.height.toFloat() },
                    readAspect = { intrinsicAspect },
                    onSingleTap = { latestSingleTap() }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = request,
            contentDescription = description,
            contentScale = ContentScale.Fit,
            onSuccess = { state ->
                val sz = state.painter.intrinsicSize
                if (sz.width > 0f && sz.height > 0f) intrinsicAspect = sz.width / sz.height
            },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val s = scale.floatValue
                    scaleX = s; scaleY = s
                    translationX = offsetX.floatValue
                    translationY = offsetY.floatValue
                }
        )
    }
}

/** 东方松烟墨高对比悬浮胶囊顶栏（深墨雾底 + 细亮描边 + 柔光暗幕，纯白底截图上亦清晰易读）。 */
@Composable
private fun LightboxTopBar(
    currentIndex: Int,
    totalCount: Int,
    zoomScale: Float,
    onResetZoom: () -> Unit,
    showAnnotate: Boolean,
    showSave: Boolean,
    saving: Boolean,
    onAnnotate: () -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit
) {
    val fontFamily = LocalSujiFontFamily.current
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.66f), 0.58f to Color.Black.copy(alpha = 0.28f), 1f to Color.Transparent))
            .statusBarsPadding().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier.height(34.dp).clip(pillShape).background(InkGlassBg).border(0.85.dp, InkGlassBorder, pillShape).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("${currentIndex + 1} / $totalCount", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkGlassInk, maxLines = 1, softWrap = false)
        }
        if (zoomScale > 1.05f) {
            Box(
                modifier = Modifier.height(34.dp).clip(pillShape).background(InkGlassBg).border(0.85.dp, InkGlassBorder, pillShape).clickable(onClick = onResetZoom).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("${(zoomScale * 100f).roundToInt()}%", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = InkGlassInk, maxLines = 1, softWrap = false)
            }
        }
        Spacer(Modifier.weight(1f))
        if (showAnnotate || showSave) {
            Row(
                modifier = Modifier.height(36.dp).clip(pillShape).background(InkGlassBg).border(0.85.dp, InkGlassBorder, pillShape).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showAnnotate) {
                    Row(
                        modifier = Modifier.height(30.dp).clip(pillShape).clickable(onClick = onAnnotate).padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(Icons.Rounded.Brush, null, tint = InkGlassInk, modifier = Modifier.size(15.dp))
                        Text(sujiString(R.string.tr_lightbox_annotate), style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, InkGlassInk, FontWeight.Medium), maxLines = 1, softWrap = false)
                    }
                }
                if (showAnnotate && showSave) Box(Modifier.width(0.8.dp).height(14.dp).background(InkGlassDivider))
                if (showSave) {
                    val ink = InkGlassInk.copy(alpha = if (saving) 0.45f else 1f)
                    Row(
                        modifier = Modifier.height(30.dp).clip(pillShape).clickable { if (!saving) onSave() }.padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.Download, null, tint = ink, modifier = Modifier.size(15.dp))
                        Text(sujiString(R.string.tr_lightbox_save_to_gallery), style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, ink, FontWeight.Medium), maxLines = 1, softWrap = false)
                    }
                }
            }
        }
        Box(
            modifier = Modifier.size(36.dp).clip(CircleShape).background(InkGlassBg).border(0.85.dp, InkGlassBorder, CircleShape).clickable(onClick = onClose),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, sujiString(R.string.tr_lightbox_close), tint = InkGlassInk, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun LightboxPageDots(current: Int, total: Int) {
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .navigationBarsPadding()
            .padding(bottom = 22.dp)
            .clip(pillShape)
            .background(InkGlassBg)
            .border(0.8.dp, InkGlassBorder, pillShape)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val maxDots = total.coerceAtMost(12)
        for (i in 0 until maxDots) {
            val active = i == current.coerceAtMost(maxDots - 1)
            Box(Modifier.size(if (active) 7.dp else 5.dp).clip(CircleShape).background(if (active) InkGlassInk else InkGlassInk.copy(alpha = 0.36f)))
        }
    }
}
