package com.suji.notes.ui.home

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

private class PullGestureTracker {
    var rawPull = 0f
    var armedInternal = false
    var interrupted = false
}

/**
 * 1:1 复刻 v3.1.1 / v3.2.2 移动端瀑布流与目录树纯 GPU 苹果阻尼回弹 + 320dp 二段深拉暗匣暗门：
 * - `< 115dp` 轻拉保持纯粹苹果对数弹性回弹，绝不闪出暗匣提示；
 * - `>= 320dp` 轻震武装切换竹青「松手开启私密暗匣」，松手唤起暗匣；
 * - 来电中断 / 切后台 / `touchcancel` 严格取消武装，杜绝误触发；拖拽全程列表零重组。
 */
@Composable
fun VaultDeepPullContainer(
    deepPullEnabled: Boolean,
    onDeepPullTrigger: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val enabledState by rememberUpdatedState(deepPullEnabled)
    val triggerState by rememberUpdatedState(onDeepPullTrigger)

    val hintRawPx = with(density) { 115.dp.toPx() }
    val triggerRawPx = with(density) { 320.dp.toPx() }
    val maxPullTopPx = with(density) { (if (deepPullEnabled) 104.dp else 58.dp).toPx() }
    val maxPullBottomPx = with(density) { 58.dp.toPx() }

    val pullOffsetY = remember { mutableFloatStateOf(0f) }
    val pullAnimJob = remember { arrayOfNulls<Job>(1) }
    val rawTopPull = remember { mutableFloatStateOf(0f) }
    var armed by remember { mutableStateOf(false) }
    val tracker = remember { PullGestureTracker() }

    fun releasePull(cancelled: Boolean) {
        val shouldFire = !cancelled && !tracker.interrupted && enabledState && tracker.armedInternal && tracker.rawPull >= triggerRawPx
        tracker.rawPull = 0f
        tracker.armedInternal = false
        tracker.interrupted = false
        rawTopPull.floatValue = 0f
        armed = false
        val startY = pullOffsetY.floatValue
        if (abs(startY) > 0.25f) {
            pullAnimJob[0]?.cancel()
            pullAnimJob[0] = scope.launch {
                animate(startY, 0f, animationSpec = tween(340, easing = SujiTokens.EaseOut)) { v, _ ->
                    pullOffsetY.floatValue = v
                }
            }
        }
        if (shouldFire) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            triggerState()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                tracker.interrupted = true
                releasePull(cancelled = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val nestedConnection = remember(maxPullTopPx, maxPullBottomPx, hintRawPx, triggerRawPx) {
        buildVaultPullConnection(
            tracker = tracker,
            maxPullTopPx = maxPullTopPx,
            maxPullBottomPx = maxPullBottomPx,
            hintRawPx = hintRawPx,
            triggerRawPx = triggerRawPx,
            isEnabled = { enabledState },
            onSnapY = { y ->
                pullAnimJob[0]?.cancel()
                pullOffsetY.floatValue = y
            },
            onUpdateTopIndicator = { raw, nextArmed, justArmed ->
                if (justArmed) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (rawTopPull.floatValue != raw) rawTopPull.floatValue = raw
                if (armed != nextArmed) armed = nextArmed
            },
            onRelease = { releasePull(cancelled = tracker.interrupted) },
            hasVisualOffset = { abs(pullOffsetY.floatValue) > 0.25f }
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .nestedScroll(nestedConnection)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val anyPressed = event.changes.any { it.pressed }
                        if (!anyPressed && tracker.rawPull != 0f) {
                            val normalUp = event.changes.any { it.changedToUpIgnoreConsumed() }
                            releasePull(cancelled = !normalUp || tracker.interrupted)
                        }
                    }
                }
            }
    ) {
        if (deepPullEnabled) {
            VaultDeepPullPill(
                armed = armed,
                rawTopPull = rawTopPull,
                pullOffsetY = pullOffsetY,
                hintRawPx = hintRawPx,
                triggerRawPx = triggerRawPx,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
            )
        }
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer { translationY = pullOffsetY.floatValue },
            content = content
        )
    }
}

private fun buildVaultPullConnection(
    tracker: PullGestureTracker,
    maxPullTopPx: Float,
    maxPullBottomPx: Float,
    hintRawPx: Float,
    triggerRawPx: Float,
    isEnabled: () -> Boolean,
    onSnapY: (Float) -> Unit,
    onUpdateTopIndicator: (raw: Float, armed: Boolean, justArmed: Boolean) -> Unit,
    onRelease: () -> Unit,
    hasVisualOffset: () -> Boolean
): NestedScrollConnection {
    fun damped(raw: Float): Float {
        if (raw == 0f) return 0f
        val maxP = if (raw > 0f) maxPullTopPx else maxPullBottomPx
        val a = abs(raw)
        val d = (a * 0.48f * maxP) / (maxP + a * 0.48f)
        return if (raw > 0f) d else -d
    }

    fun applyRaw(nextRaw: Float) {
        tracker.rawPull = nextRaw
        onSnapY(damped(nextRaw))
        if (isEnabled() && nextRaw >= hintRawPx) {
            val nextArmed = nextRaw >= triggerRawPx
            val justArmed = nextArmed && !tracker.armedInternal
            tracker.armedInternal = nextArmed
            onUpdateTopIndicator(nextRaw, nextArmed, justArmed)
        } else {
            tracker.armedInternal = false
            onUpdateTopIndicator(0f, false, false)
        }
    }

    return object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.UserInput) return Offset.Zero
            val cur = tracker.rawPull
            if (cur > 0f && available.y < 0f) {
                val next = (cur + available.y).coerceAtLeast(0f)
                applyRaw(next)
                return Offset(0f, next - cur)
            }
            if (cur < 0f && available.y > 0f) {
                val next = (cur + available.y).coerceAtMost(0f)
                applyRaw(next)
                return Offset(0f, next - cur)
            }
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.UserInput || available.y == 0f) return Offset.Zero
            applyRaw((tracker.rawPull + available.y).coerceIn(-2200f, 2200f))
            return Offset(0f, available.y)
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (tracker.rawPull != 0f || hasVisualOffset()) {
                onRelease()
                return available
            }
            return Velocity.Zero
        }
    }
}

@Composable
private fun VaultDeepPullPill(
    armed: Boolean,
    rawTopPull: FloatState,
    pullOffsetY: FloatState,
    hintRawPx: Float,
    triggerRawPx: Float,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    Row(
        modifier = modifier
            .graphicsLayer {
                val raw = rawTopPull.floatValue
                if (raw < hintRawPx) {
                    alpha = 0f
                    scaleX = 0.85f
                    scaleY = 0.85f
                } else {
                    val ratio = ((raw - hintRawPx) / (triggerRawPx - hintRawPx)).coerceIn(0.18f, 1f)
                    alpha = ratio
                    val s = 0.88f + 0.12f * ratio
                    scaleX = s
                    scaleY = s
                    translationY = (pullOffsetY.floatValue * 0.32f).coerceAtLeast(0f)
                }
            }
            .clip(CircleShape)
            .background(if (armed) colors.accent else colors.cloud.copy(alpha = 0.92f))
            .border(0.8.dp, if (armed) colors.accent else colors.accent.copy(alpha = 0.34f), CircleShape)
            .padding(horizontal = 13.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = if (armed) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
            contentDescription = null,
            tint = if (armed) colors.onAccent else colors.accent,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = if (armed) "松手开启私密暗匣" else "继续深拉开启暗匣",
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (armed) colors.onAccent else colors.accent,
            maxLines = 1,
            softWrap = false
        )
    }
}
