package com.suji.notes.ui.media

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import com.suji.notes.R
import com.suji.notes.core.OcrModelNotInstalledException
import com.suji.notes.core.OcrModelState
import com.suji.notes.core.OcrModelStatus
import com.suji.notes.core.OcrSidecarV1
import com.suji.notes.core.sujiString
import com.suji.notes.ui.state.LightboxSession
import kotlinx.coroutines.launch
import java.io.File

/**
 * 全屏多图高清缩放灯箱（`HorizontalPager` + Coil 3 + 纯 GPU 零重组多点缩放引擎 + 底部「识字」浮层）。
 */
@Composable
fun ImageLightboxOverlay(
    session: LightboxSession?,
    resolveMediaFile: (String) -> File,
    onLoadOcr: suspend (String) -> OcrSidecarV1?,
    onRunOcr: suspend (String, Boolean) -> Result<OcrSidecarV1>,
    ocrModelState: OcrModelState = OcrModelState(status = OcrModelStatus.READY),
    onDownloadOcrModels: (onReady: () -> Unit) -> Unit = {},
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
            onLoadOcr = onLoadOcr,
            onRunOcr = onRunOcr,
            ocrModelState = ocrModelState,
            onDownloadOcrModels = onDownloadOcrModels,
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
    onLoadOcr: suspend (String) -> OcrSidecarV1?,
    onRunOcr: suspend (String, Boolean) -> Result<OcrSidecarV1>,
    ocrModelState: OcrModelState,
    onDownloadOcrModels: (onReady: () -> Unit) -> Unit,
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
    var ocrSheetOpen by remember { mutableStateOf(false) }
    var ocrLoading by remember { mutableStateOf(false) }
    var ocrSidecar by remember { mutableStateOf<OcrSidecarV1?>(null) }
    var ocrError by remember { mutableStateOf<String?>(null) }
    var ocrModelMissing by remember { mutableStateOf(false) }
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
    val currentScale by remember { derivedStateOf { pageScaleStates[pagerState.currentPage]?.floatValue ?: 1f } }
    val isCurrentZoomed by remember { derivedStateOf { currentScale > 1.02f } }
    val currentSrc = session.images.getOrElse(pagerState.currentPage) { session.images.first() }
    val isCurrentLocal = !AnnotatorSpec.isRemoteImageRef(currentSrc)

    LaunchedEffect(pagerState.settledPage) {
        pageResetters.forEach { (page, reset) -> if (page != pagerState.settledPage) reset() }
    }
    LaunchedEffect(currentSrc) {
        ocrSheetOpen = false; ocrLoading = false; ocrSidecar = null; ocrError = null; ocrModelMissing = false
        if (isCurrentLocal) ocrSidecar = onLoadOcr(currentSrc)
    }

    fun triggerOcr(force: Boolean) {
        if (!isCurrentLocal || ocrLoading) return
        ocrLoading = true; ocrError = null; ocrModelMissing = false
        val target = currentSrc
        scope.launch {
            val res = onRunOcr(target, force)
            if (target == currentSrc) {
                res.onSuccess {
                    ocrSidecar = it
                    ocrModelMissing = false
                }.onFailure { err ->
                    if (err is OcrModelNotInstalledException) {
                        ocrModelMissing = true
                        ocrError = null
                    } else {
                        ocrError = err.message ?: "识字失败"
                    }
                }
                ocrLoading = false
            }
        }
    }

    val savedMsg = sujiString(R.string.tr_lightbox_saved_to_gallery)
    val saveFailedMsg = sujiString(R.string.tr_lightbox_save_failed)
    val localOnlyMsg = sujiString(R.string.tr_lightbox_local_only_annotate)
    BackHandler(onBack = { if (ocrSheetOpen) ocrSheetOpen = false else onDismiss() })

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, null) {}
            .drawBehind {
                val p = computeLightboxDismissProgress(dragX.floatValue, dragY.floatValue, fadeDistancePx)
                drawRect(Color.Black.copy(alpha = (0.96f * (1f - 0.82f * p)).coerceIn(0f, 0.96f)))
            }
            .pointerInput(session, hasMultiplePages) {
                handleLightboxDismissDrag(
                    scope = scope, dragX = dragX, dragY = dragY, hasMultiplePages = hasMultiplePages,
                    fadeDistancePx = fadeDistancePx, triggerDistancePx = triggerDistancePx, flickVelocityPxPerMs = flickVelocityPxPerMs,
                    isDismissed = { dismissedByDrag },
                    readZoomScale = { if (ocrSheetOpen) 2f else (pageScaleStates[pagerState.currentPage]?.floatValue ?: 1f) },
                    onDraggingChange = { isDraggingDismiss = it },
                    onStartExit = { dismissedByDrag = true },
                    onDismissed = { latestOnDismiss() }
                )
            }
    ) {
        LightboxZoomPager(
            session = session,
            pagerState = pagerState,
            dragX = dragX,
            dragY = dragY,
            fadeDistancePx = fadeDistancePx,
            scrollEnabled = !isDraggingDismiss && !isCurrentZoomed && !ocrSheetOpen,
            resolveMediaFile = resolveMediaFile,
            registerZoom = { page, s, reset -> pageScaleStates[page] = s; pageResetters[page] = reset },
            onSingleTap = { if (!isDraggingDismiss) showChrome = !showChrome }
        )

        AnimatedVisibility(
            visible = showChrome && !isDraggingDismiss && !dismissedByDrag,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            LightboxTopBar(
                currentIndex = pagerState.currentPage, totalCount = session.images.size, zoomScale = currentScale,
                onResetZoom = { pageResetters[pagerState.currentPage]?.invoke() },
                showAnnotate = session.canAnnotate && session.noteId.isNotBlank(),
                showSave = isCurrentLocal, showOcr = isCurrentLocal, ocrReady = ocrSidecar?.hasText == true, saving = saving,
                onOcr = { val next = !ocrSheetOpen; ocrSheetOpen = next; if (next && ocrSidecar == null) triggerOcr(false) },
                onAnnotate = { if (!isCurrentLocal) onToast(localOnlyMsg) else onRequestAnnotate(session.noteId, currentSrc) },
                onSave = {
                    if (saving || !isCurrentLocal) return@LightboxTopBar
                    saving = true
                    scope.launch {
                        val file = resolveMediaFile(currentSrc)
                        val ok = SujiMediaExporter.saveLocalImageFileToGallery(context, file, file.nameWithoutExtension.ifBlank { "suji_image" })
                        saving = false; onToast(if (ok) savedMsg else saveFailedMsg)
                    }
                },
                onClose = onDismiss
            )
        }

        if (session.images.size > 1 && !ocrSheetOpen) {
            AnimatedVisibility(
                visible = showChrome && !isDraggingDismiss && !dismissedByDrag,
                enter = fadeIn(tween(140)), exit = fadeOut(tween(120)),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) { LightboxPageDots(current = pagerState.currentPage, total = session.images.size) }
        }

        ImageLightboxOcrSheet(
            visible = ocrSheetOpen && !isDraggingDismiss && !dismissedByDrag,
            loading = ocrLoading,
            sidecar = ocrSidecar,
            errorMessage = ocrError,
            modelMissing = ocrModelMissing,
            modelState = ocrModelState,
            onDownloadModels = { onDownloadOcrModels { scope.launch { triggerOcr(true) } } },
            onRescan = { triggerOcr(true) },
            onDismiss = { ocrSheetOpen = false },
            onToast = onToast,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun LightboxZoomPager(
    session: LightboxSession,
    pagerState: PagerState,
    dragX: MutableFloatState,
    dragY: MutableFloatState,
    fadeDistancePx: Float,
    scrollEnabled: Boolean,
    resolveMediaFile: (String) -> File,
    registerZoom: (Int, MutableFloatState, () -> Unit) -> Unit,
    onSingleTap: () -> Unit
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
            userScrollEnabled = scrollEnabled,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1
        ) { page ->
            LightboxZoomablePage(
                model = remember(session.images[page]) {
                    val src = session.images[page]
                    if (AnnotatorSpec.isRemoteImageRef(src)) src else resolveMediaFile(src)
                },
                description = "${page + 1} / ${session.images.size}",
                registerZoom = { scaleState, reset -> registerZoom(page, scaleState, reset) },
                onSingleTap = onSingleTap
            )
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
        ImageRequest.Builder(context).data(model).size(2560, 4096).scale(Scale.FIT).precision(Precision.INEXACT).build()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { viewportSize = it }
            .pointerInput(model) {
                handleLightboxPageZoomGestures(
                    scope = scope, scaleState = scale, offsetXState = offsetX, offsetYState = offsetY,
                    readViewport = { viewportSize.width.toFloat() to viewportSize.height.toFloat() },
                    readAspect = { intrinsicAspect },
                    onSingleTap = { latestSingleTap() }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = request, contentDescription = description, contentScale = ContentScale.Fit,
            onSuccess = { state ->
                val sz = state.painter.intrinsicSize
                if (sz.width > 0f && sz.height > 0f) intrinsicAspect = sz.width / sz.height
            },
            modifier = Modifier.fillMaxSize().graphicsLayer {
                val s = scale.floatValue
                scaleX = s; scaleY = s; translationX = offsetX.floatValue; translationY = offsetY.floatValue
            }
        )
    }
}
