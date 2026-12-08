package com.suji.notes.ui.design

import android.annotation.SuppressLint
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import com.suji.notes.ui.theme.SujiTokens

/**
 * 线性马达三级触觉语义：
 * - [TICK]：开关拨动、分段条切换、印签/筛选轻点、二次确认展开；
 * - [CONFIRM]：待办勾选完成、置顶操作、录音开始/落盘、恢复笔记；
 * - [DESTRUCTIVE]：移入回收站、彻底删除、清空回收站。
 */
enum class SujiHapticKind {
    TICK,
    CONFIRM,
    DESTRUCTIVE
}

@SuppressLint("InlinedApi")
internal fun resolveHapticConstant(kind: SujiHapticKind, sdkInt: Int = Build.VERSION.SDK_INT): Int =
    when (kind) {
        SujiHapticKind.TICK -> if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        SujiHapticKind.CONFIRM -> if (sdkInt >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        SujiHapticKind.DESTRUCTIVE -> if (sdkInt >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
    }

/**
 * 基于 `View.performHapticFeedback` 的零权限线性马达触觉封装（尊重系统触感开关）。
 */
@Stable
class SujiHaptics(private val view: View) {
    fun perform(kind: SujiHapticKind) {
        view.performHapticFeedback(resolveHapticConstant(kind))
    }

    fun tick() = perform(SujiHapticKind.TICK)

    fun confirm() = perform(SujiHapticKind.CONFIRM)

    fun destructive() = perform(SujiHapticKind.DESTRUCTIVE)
}

@Composable
fun rememberSujiHaptics(): SujiHaptics {
    val view = LocalView.current
    return remember(view) { SujiHaptics(view) }
}

/**
 * 卡片/主按钮按压快收 + 弹簧回弹修饰符：仅在 `graphicsLayer` 阶段读取动画值（0 重组、0 布局变更）。
 */
@Composable
fun Modifier.sujiPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.955f
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = if (pressed) tween(90, easing = SujiTokens.EaseOut) else SujiTokens.SpringCardRelease,
        label = "sujiPressScale"
    )
    return graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}
