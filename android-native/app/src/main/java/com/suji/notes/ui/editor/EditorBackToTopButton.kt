package com.suji.notes.ui.editor

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.design.sujiPressScale
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 长文悬浮「▲ 顶部」回顶按钮滞回状态机（纯 Kotlin，可跑 JVM 单测）：
 * - 显式守卫 Compose 测量前 `ScrollState.maxValue == Int.MAX_VALUE` 初始哨兵，避免首帧误显；
 * - 仅在可滚总长 `>= minScrollRangePx` 时启用，并以 `(hideThresholdPx, showThresholdPx]` 滞回防抖。
 */
internal class EditorBackToTopTracker(
    private val showThresholdPx: Int,
    private val hideThresholdPx: Int,
    private val minScrollRangePx: Int
) {
    var isVisible: Boolean = false
        private set

    fun reset() {
        isVisible = false
    }

    fun onScrollSample(scrollValue: Int, maxValue: Int): Boolean {
        if (maxValue == Int.MAX_VALUE || maxValue < minScrollRangePx) {
            isVisible = false
            return false
        }
        if (!isVisible && scrollValue > showThresholdPx) {
            isVisible = true
        } else if (isVisible && scrollValue <= hideThresholdPx) {
            isVisible = false
        }
        return isVisible
    }
}

/**
 * 宣纸/液态玻璃风格悬浮「▲ 顶部」回顶按钮：
 * - 全程常驻挂载防重建闪现（铁律 #23），动画仅在 `graphicsLayer` / `offset` Placement 阶段读取（零重组，铁律 #7）；
 * - 完全隐退（`alpha <= 0.005f`）时跳过绘制省 GPU 雾面模糊开销；
 * - `.clickable(...)` 置于 `SujiGlassSurface` 内容体内部，确保涟漪严格裁切于圆角轮廓内（铁律 #38）。
 */
@Composable
internal fun EditorBackToTopButton(
    scrollState: ScrollState,
    forceHidden: Boolean,
    liftAbovePreviewCapsule: Boolean,
    dockHaze: HazeState?,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val density = LocalDensity.current
    val haptics = rememberSujiHaptics()
    val uiScope = rememberCoroutineScope()

    val showThresholdPx = remember(density) { with(density) { 420.dp.roundToPx() } }
    val hideThresholdPx = remember(density) { with(density) { 260.dp.roundToPx() } }
    val minScrollRangePx = remember(density) { with(density) { 560.dp.roundToPx() } }
    val tracker = remember(scrollState, showThresholdPx, hideThresholdPx, minScrollRangePx) {
        EditorBackToTopTracker(
            showThresholdPx = showThresholdPx,
            hideThresholdPx = hideThresholdPx,
            minScrollRangePx = minScrollRangePx
        )
    }

    var mountSettled by remember { mutableStateOf(false) }
    var scrollEligible by remember(scrollState) { mutableStateOf(false) }
    var scrollJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(Unit) {
        delay(150L)
        mountSettled = true
    }

    LaunchedEffect(scrollState, tracker) {
        tracker.reset()
        scrollEligible = false
        snapshotFlow { scrollState.value to scrollState.maxValue }.collect { (cur, maxVal) ->
            val next = tracker.onScrollSample(cur, maxVal)
            if (scrollEligible != next) {
                scrollEligible = next
            }
        }
    }

    val hidden = !mountSettled || forceHidden || !scrollEligible
    val alphaState = animateFloatAsState(
        targetValue = if (hidden) 0f else 1f,
        animationSpec = tween(200),
        label = "backToTopAlpha"
    )
    val enterOffsetPx = with(density) { 14.dp.toPx() }
    val enterYState = animateFloatAsState(
        targetValue = if (hidden) enterOffsetPx else 0f,
        animationSpec = tween(220, easing = SujiTokens.EaseOut),
        label = "backToTopEnterY"
    )
    val liftPx = with(density) { (-56).dp.toPx() }
    val liftYState = animateFloatAsState(
        targetValue = if (liftAbovePreviewCapsule) liftPx else 0f,
        animationSpec = tween(220, easing = SujiTokens.EaseOut),
        label = "backToTopLiftY"
    )
    val isDrawn by remember { derivedStateOf { alphaState.value > 0.005f } }
    if (!isDrawn) return

    val interactionSource = remember { MutableInteractionSource() }
    val cardShape = RoundedCornerShape(13.dp)
    val backToTopTitle = sujiString(R.string.tr_main_editor_back_to_top_title)

    Box(
        modifier = modifier
            .navigationBarsPadding()
            .padding(end = 16.dp, bottom = 20.dp)
            .offset { IntOffset(0, liftYState.value.roundToInt()) }
            .graphicsLayer {
                alpha = alphaState.value
                translationY = enterYState.value
            }
    ) {
        SujiGlassSurface(
            modifier = Modifier.sujiPressScale(interactionSource, pressedScale = 0.93f),
            hazeState = dockHaze,
            shape = cardShape,
            enablePrism = false,
            elevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .defaultMinSize(minWidth = 46.dp, minHeight = 46.dp)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = LocalIndication.current,
                        enabled = !hidden,
                        role = Role.Button,
                        onClickLabel = backToTopTitle,
                        onClick = {
                            haptics.tick()
                            scrollJob?.cancel()
                            scrollJob = uiScope.launch {
                                scrollState.animateScrollTo(
                                    value = 0,
                                    animationSpec = tween(durationMillis = 360, easing = SujiTokens.EaseSilky)
                                )
                            }
                        }
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)
            ) {
                BackToTopTriangleIcon(tint = colors.ink.copy(alpha = 0.88f))
                Text(
                    text = sujiString(R.string.tr_main_editor_back_to_top),
                    style = sujiTightTextStyle(
                        fontFamily = fontFamily,
                        fontSize = 10.5.sp,
                        lineHeight = 11.5.sp,
                        color = colors.inkSoft,
                        fontWeight = FontWeight.Medium
                    ),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun BackToTopTriangleIcon(tint: Color) {
    Spacer(
        modifier = Modifier
            .size(width = 13.dp, height = 8.dp)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val path = Path().apply {
                    moveTo(w * (5.75f / 14f), h * (1.15f / 9f))
                    quadraticTo(w * 0.5f, h * (0.05f / 9f), w * (8.25f / 14f), h * (1.15f / 9f))
                    lineTo(w * (12.85f / 14f), h * (6.45f / 9f))
                    quadraticTo(w * (13.8f / 14f), h * (7.55f / 9f), w * (12.35f / 14f), h * (7.95f / 9f))
                    lineTo(w * (1.65f / 14f), h * (7.95f / 9f))
                    quadraticTo(w * (0.2f / 14f), h * (7.55f / 9f), w * (1.15f / 14f), h * (6.45f / 9f))
                    close()
                }
                onDrawBehind {
                    drawPath(path = path, color = tint)
                }
            }
    )
}
