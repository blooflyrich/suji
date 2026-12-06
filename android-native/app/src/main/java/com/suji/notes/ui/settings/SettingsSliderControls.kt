package com.suji.notes.ui.settings

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 滑条方向仲裁结果：
 * - [PENDING]：尚在死区内，未判定意图；
 * - [HORIZONTAL_LOCK]：明确横向拖动（`|dx| >= |dy| * 1.5`），锁定滑条并消费事件（同时阻断 `SujiSwipeBackContainer`）；
 * - [YIELD_VERTICAL]：竖向或斜向滚动，立即放手交还给外层 `verticalScroll` 且绝不改动数值。
 */
internal enum class SliderAxisDecision { PENDING, HORIZONTAL_LOCK, YIELD_VERTICAL }

internal fun decideSliderDragAxis(dx: Float, dy: Float, lockSlopPx: Float): SliderAxisDecision {
    val absX = abs(dx)
    val absY = abs(dy)
    val dist = hypot(absX.toDouble(), absY.toDouble()).toFloat()
    if (dist < lockSlopPx) return SliderAxisDecision.PENDING
    return if (absX >= absY * 1.5f) SliderAxisDecision.HORIZONTAL_LOCK else SliderAxisDecision.YIELD_VERTICAL
}

internal fun isScrollSettleGuarded(
    isScrollInProgress: Boolean,
    nowUptimeMs: Long,
    lastScrollEndUptimeMs: Long,
    cooldownMs: Long = 150L
): Boolean {
    if (isScrollInProgress) return true
    if (lastScrollEndUptimeMs <= 0L) return false
    return (nowUptimeMs - lastScrollEndUptimeMs) in 0L until cooldownMs
}

/**
 * 防上下滚动误拉的上下双排精致滑动条行：
 * - 顶排左标签 + 右数值（提供 `step` 时附带 `−` / `+` 精确步进微调钮）；
 * - 底排满宽滚动安全滑条：按下与轻触不跳值、竖滑立即让位给页面滚动、横向显式拖动才锁定并放大圆珠+触觉反馈。
 */
@Composable
fun SettingsSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    formattedValue: String,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    step: Float? = null,
    onValueChangeFinished: (() -> Unit)? = null
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    val shape = RoundedCornerShape(11.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.paper.copy(alpha = 0.65f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), shape)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = label,
                style = sujiTightTextStyle(fontFamily, 11.5.sp, 15.sp, colors.inkFaint, FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (step != null && step > 0f) {
                val canDec = value > valueRange.start + step * 0.1f
                val canInc = value < valueRange.endInclusive - step * 0.1f
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SliderStepButton("−", enabled = canDec) {
                        if (!clickGuard()) {
                            onValueChange((value - step).coerceIn(valueRange.start, valueRange.endInclusive))
                            onValueChangeFinished?.invoke()
                        }
                    }
                    Text(
                        text = formattedValue,
                        style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 14.sp, colors.inkSoft, FontWeight.SemiBold),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 38.dp)
                    )
                    SliderStepButton("+", enabled = canInc) {
                        if (!clickGuard()) {
                            onValueChange((value + step).coerceIn(valueRange.start, valueRange.endInclusive))
                            onValueChangeFinished?.invoke()
                        }
                    }
                }
            } else {
                Text(
                    text = formattedValue,
                    style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 14.sp, colors.inkSoft, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        SettingsLinearTrackSlider(
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            trackBrush = null,
            thumbColor = colors.accent,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SliderStepButton(symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    Box(
        modifier = Modifier
            .size(24.dp)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(CircleShape)
            .background(colors.paperWarm)
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.65f), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = symbol,
            style = sujiTightTextStyle(FontFamily.Monospace, 13.sp, 13.sp, colors.inkSoft, FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * 滚动安全 + 防侧滑冲突的连续滑动条（供莫奈光谱条与通用参数滑块共用）：
 * 1. `requireUnconsumed = true` 且响应 `LocalSujiClickGuard`：接停惯性滚动或刚滚完绝不误触；
 * 2. 按下与单点不跳值（iOS `UISlider` 防误触范式），仅在确认横向拖动（`|dx| >= |dy| * 1.5`）后锁定并消费事件；
 * 3. 横向锁定阈值（`<= 7.5dp`）早于 `SujiSwipeBackContainer`（`12dp`）且在 `Main` 通道先消费，绝不触发侧滑返回；
 * 4. 从圆珠起拖走相对增量零跳变，激活态圆珠柔润放大并带光晕与触觉反馈。
 */
@Composable
fun SettingsLinearTrackSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    trackBrush: Brush?,
    thumbColor: Color,
    modifier: Modifier = Modifier,
    trackHeightDp: Float = 4.5f,
    onValueChangeFinished: (() -> Unit)? = null
) {
    val colors = LocalSujiColors.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val clickGuard = LocalSujiClickGuard.current
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinish by rememberUpdatedState(onValueChangeFinished)
    val latestRange by rememberUpdatedState(valueRange)
    val latestValue by rememberUpdatedState(value)
    val latestGuard by rememberUpdatedState(clickGuard)
    var widthPx by remember { mutableIntStateOf(1) }
    var dragging by remember { mutableStateOf(false) }

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val baseThumb = if (trackBrush != null) 18.dp else 15.dp
    val animatedThumb by animateDpAsState(
        targetValue = if (dragging) baseThumb + 3.dp else baseThumb,
        animationSpec = tween(120, easing = SujiTokens.EaseOut),
        label = "sliderThumbSize"
    )
    val baseThumbPx = with(density) { baseThumb.toPx() }
    val thumbGrabRadiusPx = with(density) { 26.dp.toPx() }
    val maxLockSlopPx = with(density) { 7.5.dp.toPx() }

    fun dispatchFraction(f: Float) {
        val r = latestRange
        latestOnChange(r.start + f.coerceIn(0f, 1f) * (r.endInclusive - r.start))
    }

    Box(
        modifier = modifier
            .height(30.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) {
                val lockSlopPx = minOf(viewConfiguration.touchSlop * 0.8f, maxLockSlopPx)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (latestGuard()) return@awaitEachGesture

                    val startPos = down.position
                    val usable = (widthPx.toFloat() - baseThumbPx).coerceAtLeast(1f)
                    val curRange = latestRange
                    val curSpan = (curRange.endInclusive - curRange.start).coerceAtLeast(0.0001f)
                    val startFrac = ((latestValue - curRange.start) / curSpan).coerceIn(0f, 1f)
                    val thumbCenterX = baseThumbPx * 0.5f + startFrac * usable
                    val startedOnThumb = abs(startPos.x - thumbCenterX) <= thumbGrabRadiusPx
                    var decision = SliderAxisDecision.PENDING

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val active = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!active.pressed) break
                            if (decision == SliderAxisDecision.PENDING) {
                                if (active.isConsumed) break
                                decision = decideSliderDragAxis(active.position.x - startPos.x, active.position.y - startPos.y, lockSlopPx)
                                if (decision == SliderAxisDecision.YIELD_VERTICAL) break
                                if (decision == SliderAxisDecision.HORIZONTAL_LOCK) {
                                    dragging = true
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                            if (decision == SliderAxisDecision.HORIZONTAL_LOCK) {
                                active.consume()
                                val nextFrac = if (startedOnThumb) {
                                    startFrac + (active.position.x - startPos.x) / usable
                                } else {
                                    (active.position.x - baseThumbPx * 0.5f) / usable
                                }
                                dispatchFraction(nextFrac)
                            }
                        }
                    } finally {
                        val wasLocked = decision == SliderAxisDecision.HORIZONTAL_LOCK
                        dragging = false
                        if (wasLocked) latestOnFinish?.invoke()
                    }
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        val trackShape = RoundedCornerShape(50)
        if (trackBrush != null) {
            Box(Modifier.fillMaxWidth().height(trackHeightDp.dp).clip(trackShape).background(trackBrush))
        } else {
            Box(Modifier.fillMaxWidth().height(trackHeightDp.dp).clip(trackShape).background(colors.paperDeep.copy(alpha = 0.72f))) {
                Box(Modifier.fillMaxWidth(fraction).height(trackHeightDp.dp).clip(trackShape).background(colors.accent))
            }
        }
        val travel = (widthPx.toFloat() - baseThumbPx).coerceAtLeast(0f)
        val thumbOffsetPx = (travel * fraction).roundToInt()
        val haloDeltaPx = with(density) { ((animatedThumb - baseThumb) * 0.5f).toPx().roundToInt() }
        if (dragging) {
            val haloSize = animatedThumb + 10.dp
            val haloShift = with(density) { ((haloSize - baseThumb) * 0.5f).toPx().roundToInt() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbOffsetPx - haloShift, 0) }
                    .size(haloSize)
                    .clip(CircleShape)
                    .background(thumbColor.copy(alpha = 0.22f))
            )
        }
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffsetPx - haloDeltaPx, 0) }
                .size(animatedThumb)
                .shadow(if (dragging) 4.dp else 2.5.dp, CircleShape, spotColor = Color.Black.copy(alpha = 0.26f))
                .clip(CircleShape)
                .background(thumbColor)
                .border(1.8.dp, Color.White, CircleShape)
        )
    }
}
