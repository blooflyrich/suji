package com.suji.notes.ui.editor

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens

/**
 * Markdown 预览待办复选框：
 * - `1.0 -> 0.84 -> 1.0` 微弹 + 勾号弹簧缩放 + 柔润色彩过渡；
 * - 全部动画仅作用于 `graphicsLayer`，严格守住铁律 #8（0 布局跳动）。
 */
@Composable
fun MarkdownTaskCheckbox(
    taskOrdinal: Int,
    checked: Boolean,
    rowHeight: Dp,
    onToggle: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val boxShape = RoundedCornerShape(5.dp)
    val checkedBg = colors.accent.copy(alpha = 0.72f)
    val boxBg by animateColorAsState(
        targetValue = if (checked) checkedBg else Color.Transparent,
        animationSpec = tween(150, easing = SujiTokens.EaseOut),
        label = "taskBg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) checkedBg else colors.inkGhost,
        animationSpec = tween(150, easing = SujiTokens.EaseOut),
        label = "taskBorder"
    )
    val checkProgress = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = SujiTokens.SpringCheckBounce,
        label = "taskCheck"
    )
    val bounceScale = remember(taskOrdinal) { Animatable(1f) }
    var prevChecked by remember(taskOrdinal) { mutableStateOf(checked) }

    LaunchedEffect(checked) {
        if (prevChecked != checked) {
            prevChecked = checked
            bounceScale.animateTo(0.84f, tween(55, easing = SujiTokens.EaseOut))
            bounceScale.animateTo(1f, SujiTokens.SpringCheckBounce)
        }
    }

    Box(
        modifier = Modifier
            .height(rowHeight)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = taskOrdinal >= 0
            ) {
                if (checked) haptics.tick() else haptics.confirm()
                onToggle()
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .graphicsLayer {
                    val s = bounceScale.value
                    scaleX = s
                    scaleY = s
                }
                .clip(boxShape)
                .background(boxBg)
                .border(1.3.dp, borderColor, boxShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = colors.onAccent,
                modifier = Modifier
                    .size(11.dp)
                    .graphicsLayer {
                        val p = checkProgress.value
                        alpha = p
                        val s = 0.55f + 0.45f * p
                        scaleX = s
                        scaleY = s
                    }
            )
        }
    }
}
