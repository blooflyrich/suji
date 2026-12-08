package com.suji.notes.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 素记 v3.2.2 精确视觉几何 Token（全应用统一基准，彻底消灭跨页对齐错位）：
 * - 顶栏一律 44dp（对应 Tailwind h-11）；
 * - 编辑页/标题/元数据左右对称 20dp（对应 px-5）；
 * - 分类树 1B 右侧三键槽严格 26×26dp；
 * - 紧凑开关 38×22dp，替代笨重 M3 Switch。
 */
object SujiTokens {
    val TopBarHeight = 44.dp
    val TopBarHorizontalPadding = 14.dp
    val TopBarIconSlotWidth = 34.dp
    val TopBarDividerThickness = 0.6.dp

    val EditorHorizontalPadding = 20.dp
    val PageHorizontalPadding = 14.dp

    val CardRadiusNormal = 18.dp
    val CardRadiusGlass = 22.dp
    val SectionCardRadius = 16.dp
    val PillRadius = 50 // percent

    val DockHeight = 48.dp
    val DockHorizontalMargin = 14.dp
    val DockBottomMargin = 14.dp

    val CategoryActionSlotSize = 26.dp
    val ContextMenuWidth = 262.dp

    val SwitchTrackWidth = 38.dp
    val SwitchTrackHeight = 22.dp
    val SwitchThumbSize = 18.dp

    val EaseOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
    /** 宣纸柔和阻尼缓出曲线（起势轻快、尾段绵长丝滑，用于笔记展开与呼吸 reveal） */
    val EaseSilky = CubicBezierEasing(0.16f, 1f, 0.30f, 1f)
    val SpringSwitch = spring<Dp>(dampingRatio = 0.78f, stiffness = 520f)
    val SpringCardRelease = spring<Float>(dampingRatio = 0.60f, stiffness = 420f)
    val SpringCheckBounce = spring<Float>(dampingRatio = 0.58f, stiffness = 540f)
    val SpringPinRotate = spring<Float>(dampingRatio = 0.62f, stiffness = 460f)
    const val RouteAnimDurationMs = 230
    const val EditorCloseDurationMs = 230
    const val SwipeCloseDurationMs = 185
    const val SwipeSnapBackDurationMs = 200
}
