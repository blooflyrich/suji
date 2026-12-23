package com.suji.notes.ui.editor

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay

/**
 * 长文预览底部悬浮胶囊（`[📁 | 📌 置顶 | 🎤 | ✏️ 编辑]`）智能显隐状态机（纯 Kotlin，可跑 JVM 单测）：
 * - 守卫 Compose 测量前 `maxValue == Int.MAX_VALUE` 哨兵、短文及布局变更导致的 `maxValue` 跳变；
 * - 顶部/底部自动显示；中段下滑累计达阈值收起，**中段上滑累计达阈值正常呼出**；
 * - 滑到底部触发显示后，若从底部开始向上回滑离开底缘则自动收起，并在本次连续滑动停稳前抑制上滑重弹。
 */
internal class PreviewCapsuleScrollTracker(
    private val topShowThresholdPx: Int,
    private val topHideThresholdPx: Int,
    private val bottomShowThresholdPx: Int,
    private val bottomHideThresholdPx: Int,
    private val downHideDeltaPx: Int,
    private val upShowDeltaPx: Int,
    private val minScrollRangePx: Int
) {
    var isHidden: Boolean = false
        private set

    private var initialized: Boolean = false
    private var lastScroll: Int = 0
    private var lastMaxValue: Int = 0
    private var downAccum: Int = 0
    private var upAccum: Int = 0
    private var shownByBottom: Boolean = false
    private var suppressUpRevealUntilIdle: Boolean = false

    fun reset(scrollValue: Int = 0, maxValue: Int = 0) {
        isHidden = false
        initialized = false
        lastScroll = scrollValue
        lastMaxValue = maxValue
        downAccum = 0
        upAccum = 0
        shownByBottom = false
        suppressUpRevealUntilIdle = false
    }

    fun onScrollSample(
        scrollValue: Int,
        maxValue: Int,
        isScrollInProgress: Boolean = true
    ): Boolean {
        if (maxValue == Int.MAX_VALUE || maxValue < minScrollRangePx) {
            isHidden = false
            downAccum = 0
            upAccum = 0
            shownByBottom = false
            suppressUpRevealUntilIdle = false
            lastMaxValue = maxValue
            lastScroll = scrollValue.coerceAtLeast(0)
            initialized = maxValue != Int.MAX_VALUE
            return false
        }
        val clamped = scrollValue.coerceIn(0, maxValue)
        val distToBottom = maxValue - clamped
        if (!isScrollInProgress) {
            suppressUpRevealUntilIdle = false
        }
        if (!initialized) {
            initialized = true
            lastScroll = clamped
            lastMaxValue = maxValue
            if (clamped <= topShowThresholdPx) {
                isHidden = false
                shownByBottom = false
            } else if (distToBottom <= bottomShowThresholdPx) {
                isHidden = false
                shownByBottom = true
            }
            return isHidden
        }
        if (clamped <= topShowThresholdPx) {
            isHidden = false
            shownByBottom = false
            suppressUpRevealUntilIdle = false
            downAccum = 0
            upAccum = 0
            lastScroll = clamped
            lastMaxValue = maxValue
            return false
        }
        if (distToBottom <= bottomShowThresholdPx) {
            isHidden = false
            shownByBottom = true
            suppressUpRevealUntilIdle = false
            downAccum = 0
            upAccum = 0
            lastScroll = clamped
            lastMaxValue = maxValue
            return false
        }
        if (shownByBottom && distToBottom > bottomHideThresholdPx) {
            isHidden = true
            shownByBottom = false
            suppressUpRevealUntilIdle = isScrollInProgress
            downAccum = 0
            upAccum = 0
            lastScroll = clamped
            lastMaxValue = maxValue
            return true
        }
        if (maxValue != lastMaxValue) {
            lastScroll = clamped
            lastMaxValue = maxValue
            downAccum = 0
            upAccum = 0
            return isHidden
        }
        val delta = clamped - lastScroll
        lastScroll = clamped
        if (delta > 0) {
            upAccum = 0
            suppressUpRevealUntilIdle = false
            downAccum += delta
            if (!isHidden && clamped > topHideThresholdPx && downAccum >= downHideDeltaPx) {
                isHidden = true
                shownByBottom = false
                downAccum = 0
            }
        } else if (delta < 0) {
            downAccum = 0
            if (!suppressUpRevealUntilIdle) {
                upAccum += -delta
                if (isHidden && upAccum >= upShowDeltaPx) {
                    isHidden = false
                    shownByBottom = false
                    upAccum = 0
                }
            }
        }
        return isHidden
    }
}

/**
 * 1:1 复刻 v3.2.0 预览右手悬浮胶囊：`[📁 | 📌 置顶 | 🎤 | ✏️ 编辑]`：
 * - 常驻挂载防退选图片时首帧闪现（铁律 #23）；
 * - 顶部/底部显示、中段下滑收起、中段上滑呼出，从底部返回上滑时自动收起；
 * - 显隐位移动画全程走 GPU `graphicsLayer { translationY; alpha }`，完全隐退后（`alpha <= 0.005f`）跳过绘制省雾面模糊。
 */
@Composable
fun PreviewRightHandFloatingCapsule(
    scrollState: ScrollState,
    forceHidden: Boolean,
    pinned: Boolean,
    dockHaze: HazeState?,
    onMoveCategory: () -> Unit,
    onTogglePin: () -> Unit,
    onAppendVoice: () -> Unit,
    onEnterEditAtEnd: () -> Unit,
    onVisibleChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    val density = LocalDensity.current
    val topShowPx = remember(density) { with(density) { 16.dp.roundToPx() } }
    val topHidePx = remember(density) { with(density) { 44.dp.roundToPx() } }
    val bottomShowPx = remember(density) { with(density) { 20.dp.roundToPx() } }
    val bottomHidePx = remember(density) { with(density) { 40.dp.roundToPx() } }
    val downHideDeltaPx = remember(density) { with(density) { 20.dp.roundToPx() } }
    val upShowDeltaPx = remember(density) { with(density) { 16.dp.roundToPx() } }
    val minScrollRangePx = remember(density) { with(density) { 160.dp.roundToPx() } }
    val tracker = remember(
        scrollState, topShowPx, topHidePx, bottomShowPx, bottomHidePx,
        downHideDeltaPx, upShowDeltaPx, minScrollRangePx
    ) {
        PreviewCapsuleScrollTracker(
            topShowThresholdPx = topShowPx,
            topHideThresholdPx = topHidePx,
            bottomShowThresholdPx = bottomShowPx,
            bottomHideThresholdPx = bottomHidePx,
            downHideDeltaPx = downHideDeltaPx,
            upShowDeltaPx = upShowDeltaPx,
            minScrollRangePx = minScrollRangePx
        )
    }

    var mountSettled by remember { mutableStateOf(false) }
    var scrollHidden by remember(scrollState) { mutableStateOf(false) }
    val latestOnVisibleChange by rememberUpdatedState(onVisibleChange)

    // 错峰 150ms 浮现：避开开页进场首段 GPU 高斯模糊争抢，同时跳过编辑切预览的瞬时滚动跳变
    LaunchedEffect(Unit) {
        delay(150L)
        tracker.reset(scrollState.value, scrollState.maxValue)
        scrollHidden = tracker.onScrollSample(
            scrollValue = scrollState.value,
            maxValue = scrollState.maxValue,
            isScrollInProgress = scrollState.isScrollInProgress
        )
        mountSettled = true
    }

    LaunchedEffect(scrollState, tracker) {
        tracker.reset()
        scrollHidden = false
        snapshotFlow {
            Triple(scrollState.value, scrollState.maxValue, scrollState.isScrollInProgress)
        }.collect { (cur, maxVal, inProgress) ->
            if (!mountSettled) return@collect
            val next = tracker.onScrollSample(cur, maxVal, inProgress)
            if (scrollHidden != next) {
                scrollHidden = next
            }
        }
    }

    val hiddenOffsetPx = with(density) { 84.dp.toPx() }
    val hidden = !mountSettled || forceHidden || scrollHidden
    val visible = !hidden
    LaunchedEffect(visible) { latestOnVisibleChange(visible) }
    DisposableEffect(Unit) { onDispose { latestOnVisibleChange(false) } }
    val translateYState = animateFloatAsState(
        targetValue = if (hidden) hiddenOffsetPx else 0f,
        animationSpec = tween(220, easing = SujiTokens.EaseOut),
        label = "previewCapsuleY"
    )
    val alphaState = animateFloatAsState(
        targetValue = if (hidden) 0f else 1f,
        animationSpec = tween(200),
        label = "previewCapsuleAlpha"
    )
    val isDrawn by remember { derivedStateOf { alphaState.value > 0.005f } }
    if (!isDrawn) return

    Box(
        modifier = modifier
            .navigationBarsPadding()
            .padding(bottom = 16.dp)
            .graphicsLayer {
                translationY = translateYState.value
                alpha = alphaState.value
            }
    ) {
        SujiGlassSurface(hazeState = dockHaze, shape = RoundedCornerShape(50), enablePrism = false, elevation = 9.dp) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier.size(36.dp).clip(CircleShape).clickable(enabled = !hidden, onClick = onMoveCategory),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.FolderOpen, "移动到分类", tint = colors.inkSoft, modifier = Modifier.size(16.dp))
                }
                CapsulePinButton(
                    pinned = pinned,
                    enabled = !hidden,
                    onClick = {
                        haptics.confirm()
                        onTogglePin()
                    }
                )
                Box(
                    modifier = Modifier.size(36.dp).clip(CircleShape).clickable(enabled = !hidden, onClick = onAppendVoice),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Mic, "追加语音录音", tint = colors.accent, modifier = Modifier.size(17.dp))
                }
                Row(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.accent)
                        .clickable(enabled = !hidden, onClick = onEnterEditAtEnd)
                        .padding(horizontal = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(Icons.Rounded.Edit, null, tint = colors.onAccent, modifier = Modifier.size(14.dp))
                    Text(
                        text = sujiString(R.string.tr_settings_default_view_edit),
                        style = sujiTightTextStyle(fontFamily, 12.5.sp, 16.sp, colors.onAccent, FontWeight.Medium),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
private fun CapsulePinButton(
    pinned: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val pinBg by animateColorAsState(
        targetValue = if (pinned) colors.accentMist else colors.paper.copy(alpha = 0f),
        animationSpec = tween(150, easing = SujiTokens.EaseOut),
        label = "capsulePinBg"
    )
    val pinRotState = animateFloatAsState(
        targetValue = if (pinned) 25f else 0f,
        animationSpec = SujiTokens.SpringPinRotate,
        label = "capsulePinRot"
    )
    val pinScale = remember { Animatable(1f) }
    var prevPinned by remember { mutableStateOf(pinned) }
    LaunchedEffect(pinned) {
        if (prevPinned != pinned) {
            prevPinned = pinned
            pinScale.animateTo(0.84f, tween(55, easing = SujiTokens.EaseOut))
            pinScale.animateTo(1f, SujiTokens.SpringCheckBounce)
        }
    }
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(50))
            .background(pinBg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.PushPin,
            contentDescription = null,
            tint = if (pinned) colors.accent else colors.inkSoft,
            modifier = Modifier
                .size(13.dp)
                .graphicsLayer {
                    val s = pinScale.value
                    scaleX = s
                    scaleY = s
                    rotationZ = pinRotState.value
                }
        )
        Text(
            text = if (pinned) "已置顶" else "置顶",
            style = sujiTightTextStyle(fontFamily, 12.sp, 15.sp, if (pinned) colors.accent else colors.inkSoft, FontWeight.Medium),
            maxLines = 1,
            softWrap = false
        )
    }
}
