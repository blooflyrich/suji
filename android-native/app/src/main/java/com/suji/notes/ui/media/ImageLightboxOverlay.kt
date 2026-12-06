package com.suji.notes.ui.media

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.LightboxSession
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.launch
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** 判断灯箱 1× 未缩放状态下当前位移是否应锁定为「上下 / 斜向拖拽退出」手势（纯函数，支持 JVM 单测）。 */
internal fun shouldLockLightboxDismissDrag(
    dx: Float,
    dy: Float,
    touchSlop: Float,
    hasMultiplePages: Boolean
): Boolean {
    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (dist <= touchSlop) return false
    val ratio = if (hasMultiplePages) 0.56f else 0.40f
    return abs(dy) >= abs(dx) * ratio
}

/** 根据拖拽偏移量计算退出进度 `[0f, 1f]`。 */
internal fun computeLightboxDismissProgress(offsetX: Float, offsetY: Float, thresholdPx: Float): Float {
    val safe = thresholdPx.coerceAtLeast(1f)
    return (hypot(offsetX.toDouble(), offsetY.toDouble()).toFloat() / safe).coerceIn(0f, 1f)
}

private val InkGlassBg = Color(0xCC161816)
private val InkGlassBorder = Color(0x38FFFFFF)
private val InkGlassInk = Color(0xFFF6F4EE)
private val InkGlassDivider = Color(0x2EFFFFFF)

/**
 * 全屏多图高清缩放灯箱（`HorizontalPager` + `telephoto` 5× 缩放）：
 * - 东方松烟墨高对比玻璃胶囊顶栏与页码点，纯白底截图/文档上依然清晰锐利；
 * - 未放大（1×）时支持向上、向下及任意斜上/斜下拖拽跟手缩放退场；左右横滑无损翻页；
 * - 根层严格屏蔽触摸穿透，杜绝禁用按钮或空白区误点到底层编辑器。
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
    val zoomReaders = remember(session) { HashMap<Int, () -> Float>() }
    var isDraggingDismiss by remember { mutableStateOf(false) }
    var dismissedByDrag by remember { mutableStateOf(false) }

    val dragX = remember(session) { mutableFloatStateOf(0f) }
    val dragY = remember(session) { mutableFloatStateOf(0f) }
    val fadeDistancePx = with(density) { 320.dp.toPx() }
    val triggerDistancePx = with(density) { 102.dp.toPx() }
    val flickVelocityPxPerMs = with(density) { 0.85.dp.toPx() }

    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val hasMultiplePages = session.images.size > 1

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
                    isDismissed = { dismissedByDrag }, readZoomFraction = { zoomReaders[pagerState.currentPage]?.invoke() ?: 0f },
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
                    translationX = ox
                    translationY = oy
                    val s = (1f - 0.30f * p).coerceIn(0.68f, 1f)
                    scaleX = s
                    scaleY = s
                }
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !isDraggingDismiss,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 1
            ) { page ->
                val src = session.images[page]
                val model: Any = remember(src) {
                    if (AnnotatorSpec.isRemoteImageRef(src)) src else resolveMediaFile(src)
                }
                val zoomableState = rememberZoomableState(zoomSpec = ZoomSpec(maxZoomFactor = 5f))
                val imageState = rememberZoomableImageState(zoomableState)
                zoomReaders[page] = { zoomableState.zoomFraction ?: 0f }
                ZoomableAsyncImage(
                    model = model,
                    contentDescription = "${page + 1} / ${session.images.size}",
                    state = imageState,
                    contentScale = ContentScale.Fit,
                    onClick = { if (!isDraggingDismiss) showChrome = !showChrome },
                    modifier = Modifier.fillMaxSize()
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

/** 东方松烟墨高对比悬浮胶囊顶栏（深墨雾底 + 细亮描边 + 柔光暗幕，纯白底截图上亦清晰易读）。 */
@Composable
private fun LightboxTopBar(
    currentIndex: Int,
    totalCount: Int,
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

private suspend fun PointerInputScope.handleLightboxDismissDrag(
    scope: CoroutineScope,
    dragX: MutableFloatState,
    dragY: MutableFloatState,
    hasMultiplePages: Boolean,
    fadeDistancePx: Float,
    triggerDistancePx: Float,
    flickVelocityPxPerMs: Float,
    isDismissed: () -> Boolean,
    readZoomFraction: () -> Float,
    onDraggingChange: (Boolean) -> Unit,
    onStartExit: () -> Unit,
    onDismissed: () -> Unit
) {
    val slop = viewConfiguration.touchSlop
    fun animateDragTo(targetX: Float, targetY: Float, exitAfter: Boolean) {
        val sx = dragX.floatValue; val sy = dragY.floatValue
        scope.launch {
            animate(0f, 1f, animationSpec = if (exitAfter) tween(155, easing = SujiTokens.EaseOut) else spring(0.82f, 460f)) { p, _ ->
                dragX.floatValue = sx + (targetX - sx) * p
                dragY.floatValue = sy + (targetY - sy) * p
            }
            if (exitAfter) onDismissed()
        }
    }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (isDismissed()) return@awaitEachGesture
        val startPos = down.position; var lastPos = startPos; var lastTime = down.uptimeMillis
        var vx = 0f; var vy = 0f; var locked = false; var rejected = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.count { it.pressed } >= 2) {
                if (locked) { onDraggingChange(false); animateDragTo(0f, 0f, exitAfter = false) }
                break
            }
            val ch = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
            if (ch == null || !ch.pressed) {
                if (locked) {
                    ch?.consume(); onDraggingChange(false)
                    val cx = dragX.floatValue; val cy = dragY.floatValue
                    val dist = hypot(cx.toDouble(), cy.toDouble()).toFloat()
                    val speed = hypot(vx.toDouble(), vy.toDouble()).toFloat()
                    val exit = dist >= triggerDistancePx || (dist > slop * 2.2f && speed >= flickVelocityPxPerMs && abs(vy) >= abs(vx) * 0.45f)
                    if (exit) {
                        onStartExit()
                        val len = dist.coerceAtLeast(1f)
                        animateDragTo(cx + (cx / len) * fadeDistancePx * 1.15f, cy + (cy / len) * fadeDistancePx * 1.15f, exitAfter = true)
                    } else animateDragTo(0f, 0f, exitAfter = false)
                }
                break
            }
            if (rejected) continue
            val delta = ch.position - startPos
            if (!locked) {
                if (readZoomFraction() > 0.02f) { rejected = true; continue }
                if (hypot(delta.x.toDouble(), delta.y.toDouble()) > slop) {
                    if (shouldLockLightboxDismissDrag(delta.x, delta.y, slop, hasMultiplePages)) { locked = true; onDraggingChange(true) }
                    else { rejected = true; continue }
                }
            }
            if (locked) {
                ch.consume()
                val dt = (ch.uptimeMillis - lastTime).coerceAtLeast(1L)
                vx = (ch.position.x - lastPos.x) / dt; vy = (ch.position.y - lastPos.y) / dt
                lastPos = ch.position; lastTime = ch.uptimeMillis
                dragX.floatValue = delta.x
                dragY.floatValue = delta.y
            }
        }
    }
}
