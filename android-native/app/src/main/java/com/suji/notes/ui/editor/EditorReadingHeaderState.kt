package com.suji.notes.ui.editor

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

/**
 * Markdown 纯预览长文滚动时折叠元信息行与印签条的状态机（纯 Kotlin，可跑 JVM 单测）：
 * - 仅在 `eligible == true`（Markdown 预览且标题未聚焦、印签未编辑）且总可滚范围充足（`>= minScrollRangePx`）时启用；
 * - **防触底/布局变更回弹震荡**：头部分栏展开/收起会改变正文视口高度并同步改写 `scrollState.maxValue`，
 *   当检测到 `maxValue != lastMaxValue` 时立即同步基准并清零方向累计、绝不把布局夹紧位移误判为反向滑屏。
 */
internal class PreviewHeaderCollapseTracker(
    private val collapseThresholdPx: Int = 72,
    private val expandTopPx: Int = 24,
    private val downDeltaThresholdPx: Int = 16,
    private val upDeltaThresholdPx: Int = 32,
    private val minScrollRangePx: Int = 600
) {
    var isCollapsed: Boolean = false
        private set

    private var lastScroll: Int = 0
    private var lastMaxValue: Int = 0
    private var initialized: Boolean = false
    private var downAccum: Int = 0
    private var upAccum: Int = 0

    fun reset(scrollValue: Int = 0, maxValue: Int = 0) {
        isCollapsed = false
        lastScroll = scrollValue
        lastMaxValue = maxValue
        initialized = true
        downAccum = 0
        upAccum = 0
    }

    fun onScrollSample(
        eligible: Boolean,
        scrollValue: Int,
        maxValue: Int,
        isUserScrolling: Boolean = true
    ): Boolean {
        if (!eligible) {
            reset(scrollValue, maxValue)
            return false
        }
        if (!initialized) {
            lastScroll = scrollValue
            lastMaxValue = maxValue
            initialized = true
            return isCollapsed
        }
        if (maxValue != lastMaxValue) {
            lastScroll = scrollValue
            lastMaxValue = maxValue
            downAccum = 0
            upAccum = 0
            if (scrollValue <= expandTopPx) {
                isCollapsed = false
            }
            return isCollapsed
        }
        if (scrollValue <= expandTopPx) {
            isCollapsed = false
            downAccum = 0
            upAccum = 0
            lastScroll = scrollValue
            return false
        }
        val delta = scrollValue - lastScroll
        lastScroll = scrollValue
        if (!isUserScrolling) {
            downAccum = 0
            upAccum = 0
            return isCollapsed
        }
        if (delta > 0) {
            upAccum = 0
            downAccum += delta
            if (!isCollapsed &&
                maxValue >= minScrollRangePx &&
                scrollValue > collapseThresholdPx &&
                downAccum >= downDeltaThresholdPx
            ) {
                isCollapsed = true
                downAccum = 0
            }
        } else if (delta < 0) {
            downAccum = 0
            upAccum += -delta
            if (isCollapsed && upAccum >= upDeltaThresholdPx) {
                isCollapsed = false
                upAccum = 0
            }
        }
        return isCollapsed
    }
}

@Composable
internal fun rememberPreviewHeaderCollapsed(
    eligible: Boolean,
    scrollState: ScrollState
): Boolean {
    val density = LocalDensity.current
    val collapseThresholdPx = remember(density) { maxOf(72, with(density) { 26.dp.roundToPx() }) }
    val expandTopPx = remember(density) { maxOf(24, with(density) { 10.dp.roundToPx() }) }
    val downDeltaPx = remember(density) { with(density) { 6.dp.roundToPx() } }
    val upDeltaPx = remember(density) { with(density) { 14.dp.roundToPx() } }
    val minScrollRangePx = remember(density) { with(density) { 260.dp.roundToPx() } }

    val tracker = remember(scrollState, collapseThresholdPx, expandTopPx, downDeltaPx, upDeltaPx, minScrollRangePx) {
        PreviewHeaderCollapseTracker(
            collapseThresholdPx = collapseThresholdPx,
            expandTopPx = expandTopPx,
            downDeltaThresholdPx = downDeltaPx,
            upDeltaThresholdPx = upDeltaPx,
            minScrollRangePx = minScrollRangePx
        )
    }
    var collapsed by remember(scrollState) { mutableStateOf(false) }

    LaunchedEffect(eligible) {
        if (!eligible) {
            tracker.reset(scrollState.value, scrollState.maxValue)
            collapsed = false
        }
    }

    LaunchedEffect(scrollState, eligible) {
        if (!eligible) return@LaunchedEffect
        tracker.reset(scrollState.value, scrollState.maxValue)
        collapsed = false
        snapshotFlow {
            Triple(scrollState.value, scrollState.maxValue, scrollState.isScrollInProgress)
        }.collect { (value, maxVal, inProgress) ->
            val next = tracker.onScrollSample(
                eligible = true,
                scrollValue = value,
                maxValue = maxVal,
                isUserScrolling = inProgress
            )
            if (collapsed != next) {
                collapsed = next
            }
        }
    }

    return eligible && collapsed
}
