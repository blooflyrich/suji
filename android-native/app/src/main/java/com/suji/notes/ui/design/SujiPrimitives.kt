package com.suji.notes.ui.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens

/** 滚动惯性/刚停滚窗口点击保护（由 `SettingsScreen` 注入，防止上下滑停顿瞬间误触胶囊/开关/分段条）。 */
val LocalSujiClickGuard = staticCompositionLocalOf<() -> Boolean> { { false } }

/**
 * 全应用统一顶栏原语（严格 44dp 高度、左收缩/右固定不挤压、统一 0.6dp 底线）：
 */
@Composable
fun SujiTopBar(
    left: @Composable RowScope.() -> Unit,
    right: @Composable RowScope.() -> Unit = {},
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    horizontalPadding: Dp = SujiTokens.TopBarHorizontalPadding,
    showDivider: Boolean = true,
    dividerColor: Color? = null
) {
    val colors = LocalSujiColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(containerColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(SujiTokens.TopBarHeight)
                .padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 左侧可收缩区（weight 1f）：长标题/保存状态优雅截断，绝不把右侧操作挤出屏幕
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                content = left
            )
            // 右侧不可压缩操作区：所有图标槽与胶囊保持精确宽度与单行不折行
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                content = right
            )
        }
        if (showDivider) {
            HorizontalDivider(
                color = dividerColor ?: colors.paperDeep.copy(alpha = 0.45f),
                thickness = SujiTokens.TopBarDividerThickness
            )
        }
    }
}

/**
 * 精确槽位图标按钮（绕过 M3 `IconButton` 隐形 48dp 撑大，确保顶栏与分类树 1B 三键像素级笔直对齐）。
 */
@Composable
fun SujiIconSlot(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    slotWidth: Dp = SujiTokens.TopBarIconSlotWidth,
    slotHeight: Dp = SujiTokens.TopBarIconSlotWidth,
    iconSize: Dp = 18.dp,
    tint: Color = LocalSujiColors.current.inkSoft,
    active: Boolean = false,
    enabled: Boolean = true,
    shape: RoundedCornerShape = CircleShape
) {
    val colors = LocalSujiColors.current
    Box(
        modifier = modifier
            .size(width = slotWidth, height = slotHeight)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(shape)
            .background(if (active) colors.accentMist else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (active) colors.accent else tint,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * 单行防折行胶囊按钮（内置 `maxLines = 1, softWrap = false`，窄屏永不出现竖排文字）。
 */
@Composable
fun SujiPill(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    height: Dp = 30.dp,
    filled: Boolean = false,
    tinted: Boolean = false,
    borderColor: Color? = null,
    onClick: (() -> Unit)? = null
) {
    val colors = LocalSujiColors.current
    val pillShape = RoundedCornerShape(SujiTokens.PillRadius)
    val bg = when {
        filled -> colors.accent
        tinted -> colors.accentMist.copy(alpha = 0.90f)
        else -> colors.paperWarm.copy(alpha = 0.85f)
    }
    val fg = when {
        filled -> colors.onAccent
        tinted -> colors.accent
        else -> colors.inkSoft
    }
    val stroke = borderColor ?: when {
        filled -> Color.Transparent
        tinted -> colors.accent.copy(alpha = 0.28f)
        else -> colors.paperDeep.copy(alpha = 0.65f)
    }

    val compact = height <= 22.dp
    val labelStyle = TextStyle(
        fontFamily = LocalSujiFontFamily.current,
        fontSize = if (compact) 10.sp else 11.5.sp,
        lineHeight = if (compact) 12.sp else 14.sp,
        fontWeight = FontWeight.Medium,
        color = fg,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)
    )

    val clickGuard = LocalSujiClickGuard.current
    Row(
        modifier = modifier
            .height(height)
            .clip(pillShape)
            .background(bg)
            .then(if (stroke != Color.Transparent) Modifier.border(0.7.dp, stroke, pillShape) else Modifier)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button) { if (!clickGuard()) onClick() } else Modifier)
            .padding(horizontal = if (compact) 7.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp, Alignment.CenterHorizontally)
    ) {
        if (icon != null) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 11.dp else 13.dp))
        }
        Text(text = text, style = labelStyle, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Apple 东方极简紧凑开关（38×22dp 轨道 + 18dp 瓷白圆珠，1:1 对齐 v3.2.2 设置行高，替代厚重 M3 Switch）。
 */
@Composable
fun SujiCompactSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalSujiColors.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.paperDeep,
        animationSpec = tween(160, easing = SujiTokens.EaseOut),
        label = "sujiSwitchTrack"
    )
    val thumbOffsetState = animateDpAsState(
        targetValue = if (checked) SujiTokens.SwitchTrackWidth - SujiTokens.SwitchThumbSize - 2.dp else 2.dp,
        animationSpec = SujiTokens.SpringSwitch,
        label = "sujiSwitchThumb"
    )
    val haptics = rememberSujiHaptics()
    val interaction = remember { MutableInteractionSource() }
    val clickGuard = LocalSujiClickGuard.current
    Box(
        modifier = modifier
            .size(width = SujiTokens.SwitchTrackWidth, height = SujiTokens.SwitchTrackHeight)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Switch) {
                if (!clickGuard()) {
                    haptics.tick()
                    onCheckedChange(!checked)
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffsetState.value.roundToPx(), 0) }
                .size(SujiTokens.SwitchThumbSize)
                .shadow(2.dp, CircleShape, spotColor = Color.Black.copy(alpha = 0.22f))
                .clip(CircleShape)
                .background(if (checked && colors.isDark) colors.cloud else Color.White)
        )
    }
}

/**
 * 1:1 复刻 `SlidingButtonGroup.tsx` 滑动胶囊分段选择器（所有选项单行居中、平滑滑块、绝不折行）。
 */
@Composable
fun SujiSegmentedBar(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 32.dp
) {
    if (options.isEmpty()) return
    val colors = LocalSujiColors.current
    val selectedIndex = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val barShape = RoundedCornerShape(10.dp)
    val pillShape = RoundedCornerShape(8.dp)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(barShape)
            .background(colors.paperWarm.copy(alpha = 0.92f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.55f), barShape)
            .padding(2.dp)
    ) {
        val segWidth = maxWidth / options.size
        val indicatorXState = animateDpAsState(
            targetValue = segWidth * selectedIndex,
            animationSpec = SujiTokens.SpringSwitch,
            label = "sujiSegX"
        )
        val haptics = rememberSujiHaptics()

        Box(
            modifier = Modifier
                .offset { IntOffset(indicatorXState.value.roundToPx(), 0) }
                .width(segWidth)
                .fillMaxHeight()
                .shadow(1.5.dp, pillShape, spotColor = colors.ink.copy(alpha = 0.10f))
                .clip(pillShape)
                .background(colors.cardSurface)
        )

        val clickGuard = LocalSujiClickGuard.current
        Row(modifier = Modifier.fillMaxSize()) {
            options.forEach { (id, label) ->
                val isSelected = id == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pillShape)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) {
                            if (!clickGuard()) {
                                if (!isSelected) haptics.tick()
                                onSelect(id)
                            }
                        }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                        color = if (isSelected) colors.accent else colors.inkSoft,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 基线与垂直居中严格对齐的单行输入框（消除 placeholder 与输入文本上下错位）。
 */
@Composable
fun SujiSingleLineInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 13.sp,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val tightStyle = TextStyle(
        fontFamily = fontFamily,
        fontSize = fontSize,
        color = colors.ink,
        lineHeight = (fontSize.value * 1.32f).sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)
    )

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        textStyle = tightStyle,
        cursorBrush = SolidColor(colors.accent),
        modifier = modifier,
        decorationBox = { inner ->
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = tightStyle.copy(color = colors.inkGhost),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                inner()
            }
        }
    )
}

/**
 * 统一设置/详情分组卡片（竹青竖标 + 标题/副标题基线对齐 + 0.6dp 极细分割线）。
 */
@Composable
fun SujiSectionCard(
    title: String,
    subtitle: String = "",
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(SujiTokens.SectionCardRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(1.5.dp, shape, spotColor = colors.ink.copy(alpha = if (colors.isDark) 0.25f else 0.06f))
            .clip(shape)
            .background(colors.cardSurface)
            .border(0.65.dp, colors.paperDeep.copy(alpha = 0.60f), shape)
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(13.dp)
                        .clip(CircleShape)
                        .background(colors.accent)
                )
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    fontSize = 10.5.sp,
                    color = colors.inkGhost,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        HorizontalDivider(
            color = colors.paperDeep.copy(alpha = 0.45f),
            thickness = SujiTokens.TopBarDividerThickness,
            modifier = Modifier.padding(top = 9.dp, bottom = 11.dp)
        )
        content()
    }
}
