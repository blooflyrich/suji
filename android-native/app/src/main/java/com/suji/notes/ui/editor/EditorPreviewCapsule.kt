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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
 * 1:1 复刻 v3.2.0 预览右手悬浮胶囊：`[📁 | 📌 置顶 | 🎤 | ✏️ 编辑]`：
 * - 常驻挂载防退选图片时首帧闪现（铁律 #23）；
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
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    var mountSettled by remember { mutableStateOf(false) }
    var scrollHidden by remember(scrollState) { mutableStateOf(false) }
    var lastScroll by remember(scrollState) { mutableIntStateOf(scrollState.value) }
    val latestForceHidden by rememberUpdatedState(forceHidden)

    // 错峰 150ms 浮现：避开开页进场首段 GPU 高斯模糊争抢，同时跳过编辑切预览的瞬时滚动跳变
    LaunchedEffect(Unit) {
        delay(150L)
        lastScroll = scrollState.value
        mountSettled = true
    }

    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.value to scrollState.maxValue }.collect { (cur, maxVal) ->
            if (!mountSettled) {
                lastScroll = cur
                return@collect
            }
            val delta = cur - lastScroll
            val nearBottom = maxVal > 0 && cur >= (maxVal - 24).coerceAtLeast(0)
            if (!latestForceHidden) {
                if (cur <= 12 || nearBottom) scrollHidden = false
                else if (delta > 18) scrollHidden = true
                else if (delta < -4) scrollHidden = false
            } else if (delta > 18) {
                scrollHidden = true
            }
            lastScroll = cur
        }
    }

    val density = LocalDensity.current
    val hiddenOffsetPx = with(density) { 84.dp.toPx() }
    val hidden = !mountSettled || forceHidden || scrollHidden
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
                        .clickable(enabled = !hidden) {
                            haptics.confirm()
                            onTogglePin()
                        }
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
