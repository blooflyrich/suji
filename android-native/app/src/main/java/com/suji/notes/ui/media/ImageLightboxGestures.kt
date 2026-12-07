package com.suji.notes.ui.media

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.MutableFloatState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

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

internal data class LightboxZoomState(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f
)

/**
 * 纯 Kotlin 灯箱缩放与平移边界数学引擎（无 Android View 依赖，100% JVM 单测）：
 * - 计算 `ContentScale.Fit` 下图片实际展示宽高与放大后的边界平移钳位；
 * - 围绕双指中心或双击落点执行锚点缩放，避免缩放瞬间画面跳偏。
 */
internal object LightboxZoomMath {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.5f

    fun computeFittedSize(boxW: Float, boxH: Float, intrinsicAspect: Float?): Pair<Float, Float> {
        if (boxW <= 0f || boxH <= 0f) return 0f to 0f
        val aspect = intrinsicAspect?.takeIf { it.isFinite() && it > 0.01f } ?: return boxW to boxH
        val boxAspect = boxW / boxH
        return if (aspect >= boxAspect) boxW to (boxW / aspect) else (boxH * aspect) to boxH
    }

    fun clampPan(
        scale: Float,
        offsetX: Float,
        offsetY: Float,
        boxW: Float,
        boxH: Float,
        intrinsicAspect: Float?
    ): Pair<Float, Float> {
        val safeScale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (safeScale <= 1.01f) return 0f to 0f
        val (fitW, fitH) = computeFittedSize(boxW, boxH, intrinsicAspect)
        val maxX = max(0f, (fitW * safeScale - boxW) * 0.5f)
        val maxY = max(0f, (fitH * safeScale - boxH) * 0.5f)
        return offsetX.coerceIn(-maxX, maxX) to offsetY.coerceIn(-maxY, maxY)
    }

    fun applyPinchStep(
        cur: LightboxZoomState,
        zoomFactor: Float,
        panX: Float,
        panY: Float,
        centroidX: Float,
        centroidY: Float,
        boxW: Float,
        boxH: Float,
        intrinsicAspect: Float?
    ): LightboxZoomState {
        val nextScale = (cur.scale * zoomFactor.coerceIn(0.5f, 2f)).coerceIn(MIN_SCALE, MAX_SCALE)
        if (nextScale <= 1.01f) return LightboxZoomState(1f, 0f, 0f)
        val ratio = nextScale / cur.scale.coerceAtLeast(1f)
        val cx = boxW * 0.5f; val cy = boxH * 0.5f
        val relX = centroidX - cx; val relY = centroidY - cy
        val rawX = relX - (relX - cur.offsetX) * ratio + panX
        val rawY = relY - (relY - cur.offsetY) * ratio + panY
        val (clampedX, clampedY) = clampPan(nextScale, rawX, rawY, boxW, boxH, intrinsicAspect)
        return LightboxZoomState(nextScale, clampedX, clampedY)
    }

    fun computeDoubleTapTarget(
        curScale: Float,
        tapX: Float,
        tapY: Float,
        boxW: Float,
        boxH: Float,
        intrinsicAspect: Float?
    ): LightboxZoomState {
        if (curScale > 1.05f) return LightboxZoomState(1f, 0f, 0f)
        val target = DOUBLE_TAP_SCALE
        val relX = tapX - boxW * 0.5f; val relY = tapY - boxH * 0.5f
        val (clampedX, clampedY) = clampPan(target, -relX * (target - 1f), -relY * (target - 1f), boxW, boxH, intrinsicAspect)
        return LightboxZoomState(target, clampedX, clampedY)
    }
}

private enum class PageTouchMode { NONE, PINCH, PAN }

/**
 * 单页图片零重组手势处理器（`PointerEventPass.Main`）：
 * - 1× 未放大时不消费单指拖动，把左右滑动完全让给 `HorizontalPager` 翻页、上下拖让给退场；
 * - 任意时刻双指落地即接管并消费事件实现围绕中心丝滑捏合缩放（1×~5×）；
 * - 放大后单指平移按真实拟合边界钳位；双击围绕点击处切换 1× ↔ 2.5×，单击切换 Chrome 显隐。
 */
internal suspend fun PointerInputScope.handleLightboxPageZoomGestures(
    scope: CoroutineScope,
    scaleState: MutableFloatState,
    offsetXState: MutableFloatState,
    offsetYState: MutableFloatState,
    readViewport: () -> Pair<Float, Float>,
    readAspect: () -> Float?,
    onSingleTap: () -> Unit
) {
    val slop = viewConfiguration.touchSlop
    var animJob: Job? = null
    var pendingSingleTapJob: Job? = null
    var lastTapTimeMs = 0L
    var lastTapPos = Offset.Zero

    fun animateZoomTo(target: LightboxZoomState) {
        animJob?.cancel()
        val s0 = scaleState.floatValue; val x0 = offsetXState.floatValue; val y0 = offsetYState.floatValue
        animJob = scope.launch {
            animate(0f, 1f, animationSpec = spring(0.84f, 440f)) { p, _ ->
                scaleState.floatValue = s0 + (target.scale - s0) * p
                offsetXState.floatValue = x0 + (target.offsetX - x0) * p
                offsetYState.floatValue = y0 + (target.offsetY - y0) * p
            }
        }
    }

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
        animJob?.cancel()
        val startPos = down.position
        var mode = PageTouchMode.NONE
        var moved = false
        var prevPinchDist = 0f
        var prevPinchCenter = Offset.Zero
        var prevPanPos = startPos

        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Main)
            val pressed = ev.changes.filter { it.pressed }
            if (pressed.isEmpty()) break

            if (pressed.size >= 2) {
                pendingSingleTapJob?.cancel()
                val p0 = pressed[0].position; val p1 = pressed[1].position
                val dist = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat().coerceAtLeast(10f)
                val center = (p0 + p1) * 0.5f
                if (mode != PageTouchMode.PINCH) {
                    mode = PageTouchMode.PINCH; moved = true
                    prevPinchDist = dist; prevPinchCenter = center
                } else {
                    val (vw, vh) = readViewport()
                    val next = LightboxZoomMath.applyPinchStep(
                        cur = LightboxZoomState(scaleState.floatValue, offsetXState.floatValue, offsetYState.floatValue),
                        zoomFactor = dist / prevPinchDist.coerceAtLeast(10f),
                        panX = center.x - prevPinchCenter.x,
                        panY = center.y - prevPinchCenter.y,
                        centroidX = center.x, centroidY = center.y,
                        boxW = vw, boxH = vh, intrinsicAspect = readAspect()
                    )
                    scaleState.floatValue = next.scale; offsetXState.floatValue = next.offsetX; offsetYState.floatValue = next.offsetY
                    prevPinchDist = dist; prevPinchCenter = center
                }
                ev.changes.forEach { it.consume() }
                continue
            }

            val ch = pressed.first()
            if (mode == PageTouchMode.PINCH) {
                mode = if (scaleState.floatValue > 1.02f) PageTouchMode.PAN else PageTouchMode.NONE
                prevPanPos = ch.position
                if (mode == PageTouchMode.PAN) ch.consume()
                continue
            }

            val distFromStart = hypot((ch.position.x - startPos.x).toDouble(), (ch.position.y - startPos.y).toDouble()).toFloat()
            if (!moved && distFromStart > slop) moved = true
            if (scaleState.floatValue > 1.02f) {
                if (mode == PageTouchMode.NONE && moved) mode = PageTouchMode.PAN
                if (mode == PageTouchMode.PAN) {
                    val (vw, vh) = readViewport()
                    val (cx, cy) = LightboxZoomMath.clampPan(
                        scaleState.floatValue,
                        offsetXState.floatValue + (ch.position.x - prevPanPos.x),
                        offsetYState.floatValue + (ch.position.y - prevPanPos.y),
                        vw, vh, readAspect()
                    )
                    offsetXState.floatValue = cx; offsetYState.floatValue = cy
                    ch.consume()
                }
                prevPanPos = ch.position
            } else if (ch.isConsumed) {
                moved = true
            }
        }

        if (mode == PageTouchMode.PINCH && scaleState.floatValue < 1.06f) {
            animateZoomTo(LightboxZoomState(1f, 0f, 0f))
            return@awaitEachGesture
        }
        if (!moved && mode == PageTouchMode.NONE) {
            val now = down.uptimeMillis
            val isDouble = (now - lastTapTimeMs) <= 280L &&
                hypot((startPos.x - lastTapPos.x).toDouble(), (startPos.y - lastTapPos.y).toDouble()) < min(120f, slop * 6f)
            if (isDouble) {
                pendingSingleTapJob?.cancel()
                lastTapTimeMs = 0L
                val (vw, vh) = readViewport()
                animateZoomTo(LightboxZoomMath.computeDoubleTapTarget(scaleState.floatValue, startPos.x, startPos.y, vw, vh, readAspect()))
            } else {
                lastTapTimeMs = now; lastTapPos = startPos
                pendingSingleTapJob?.cancel()
                pendingSingleTapJob = scope.launch { delay(250L); onSingleTap() }
            }
        }
    }
}

internal suspend fun PointerInputScope.handleLightboxDismissDrag(
    scope: CoroutineScope,
    dragX: MutableFloatState,
    dragY: MutableFloatState,
    hasMultiplePages: Boolean,
    fadeDistancePx: Float,
    triggerDistancePx: Float,
    flickVelocityPxPerMs: Float,
    isDismissed: () -> Boolean,
    readZoomScale: () -> Float,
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
                rejected = true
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
                if (readZoomScale() > 1.02f) { rejected = true; continue }
                if (hypot(delta.x.toDouble(), delta.y.toDouble()) > slop * 1.15f) {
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
