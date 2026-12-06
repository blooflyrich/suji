package com.suji.notes.ui.design

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 零抖动、零全树重组、支持首帧收浮层的 1:1 跟手滑返容器：
 * - 修复旧版 `graphicsLayer { translationX }` 写在 `pointerInput` 之前引发的坐标反馈抖动：
 *   外层 `Box` 坐标绝对静止并承接 `pointerInput`，内层 `Box` 仅应用 GPU `graphicsLayer` 位移；
 * - 锁定横滑第 1 帧立即触发 `onSwipeLock()`（1:1 v3.1.2 瞬时收起印签/隐私/菜单浮层）；
 * - 进度通过回调写入外部 `MutableFloatState`，供底层 `graphicsLayer`/`drawBehind` 读取，侧滑全程 0 次重组；
 * - `clipToBounds()` 消除 v2.4.0 顶部边缘黑影溢出。
 */
@Composable
fun SujiSwipeBackContainer(
    enabled: Boolean,
    onProgressChange: (Float) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeLock: (() -> Unit)? = null,
    onSwipeCancel: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val onCloseState by rememberUpdatedState(onClose)
    val onProgressState by rememberUpdatedState(onProgressChange)
    val onLockState by rememberUpdatedState(onSwipeLock)
    val onCancelState by rememberUpdatedState(onSwipeCancel)

    val offsetX = remember { Animatable(0f) }
    val dragOffsetPx = remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }

    val thresholdPx = with(density) { 56.dp.toPx() }
    val flickMinPx = with(density) { 24.dp.toPx() }
    val flickVelPxPerMs = with(density) { 0.30.dp.toPx() }
    val lockSlopPx = with(density) { 12.dp.toPx() }

    DisposableEffect(Unit) {
        onDispose { onProgressState(0f) }
    }

    // 外层静止坐标系：专门承接触摸事件，绝不发生 translationX 位移反馈
    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .then(
                if (enabled) {
                    Modifier.pointerInput(enabled) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (closing) return@awaitEachGesture
                            val startX = down.position.x
                            val startY = down.position.y
                            var lastX = startX
                            val startTime = System.currentTimeMillis()
                            var locked = 0 // 0=none, 1=horizontal, 2=vertical

                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val active = event.changes.filter { it.pressed }
                                if (active.isEmpty()) {
                                    if (locked == 1) {
                                        val totalDx = lastX - startX
                                        val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
                                        val vel = abs(totalDx) / elapsed.toFloat()
                                        val shouldClose = abs(totalDx) >= thresholdPx ||
                                            (abs(totalDx) >= flickMinPx && vel >= flickVelPxPerMs)
                                        scope.launch {
                                            val w = size.width.toFloat().coerceAtLeast(1f)
                                            offsetX.snapTo(dragOffsetPx.floatValue)
                                            dragging = false
                                            if (shouldClose) {
                                                closing = true
                                                val dir = if (totalDx < 0f) -1f else 1f
                                                offsetX.animateTo(
                                                    targetValue = dir * w,
                                                    animationSpec = tween(SujiTokens.SwipeCloseDurationMs, easing = SujiTokens.EaseOut)
                                                ) {
                                                    onProgressState((abs(value) / w).coerceIn(0f, 1f))
                                                }
                                                onProgressState(1f)
                                                onCloseState()
                                                // 不立刻 snapTo(0f)，等待页面卸载彻底杜绝尾帧闪回
                                            } else {
                                                offsetX.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec = tween(SujiTokens.SwipeSnapBackDurationMs, easing = SujiTokens.EaseOut)
                                                ) {
                                                    onProgressState((abs(value) / w).coerceIn(0f, 1f))
                                                }
                                                onProgressState(0f)
                                                onCancelState?.invoke()
                                            }
                                        }
                                    }
                                    break
                                }

                                if (active.size > 1) {
                                    if (locked == 1) {
                                        scope.launch {
                                            offsetX.snapTo(dragOffsetPx.floatValue)
                                            dragging = false
                                            offsetX.animateTo(0f, tween(160, easing = SujiTokens.EaseOut))
                                            onProgressState(0f)
                                            onCancelState?.invoke()
                                        }
                                    }
                                    break
                                }

                                val change = active.first()
                                if (change.isConsumed && locked == 0) break

                                val dx = change.position.x - startX
                                val dy = change.position.y - startY

                                if (locked == 0) {
                                    if (hypot(dx, dy) < lockSlopPx) continue
                                    if (abs(dx) >= abs(dy) * 1.25f) {
                                        locked = 1
                                        dragging = true
                                        onLockState?.invoke()
                                    } else {
                                        locked = 2
                                        break
                                    }
                                }

                                if (locked == 1) {
                                    lastX = change.position.x
                                    change.consume()
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    dragOffsetPx.floatValue = dx
                                    onProgressState((abs(dx) / w).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        // 内层纯 GPU 图层位移：零重组、零逐帧协程分配、保持 alpha = 1f 避免全屏离屏 saveLayer
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = if (dragging) dragOffsetPx.floatValue else offsetX.value
                },
            content = content
        )
    }
}
