package com.suji.notes.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.design.SujiCompactSwitch
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens

/**
 * 设置页可折叠分组卡片（严格遵循 DEV_NOTES 第 28 条零间距 `Column` + 内置顶距，消除收起尾帧边框硬跳）：
 * 收起态一目了然展示分类标题、简述与实时状态胶囊，点选后再展开明细，彻底避免长列表全裸控件滚屏误触。
 */
@Composable
fun SettingsCollapsibleSection(
    title: String,
    subtitle: String,
    summaryBadge: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    badgeActive: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    val shape = RoundedCornerShape(SujiTokens.SectionCardRadius)
    val arrowRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(200, easing = SujiTokens.EaseSilky),
        label = "sectionArrow"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(1.5.dp, shape, spotColor = colors.ink.copy(alpha = if (colors.isDark) 0.25f else 0.06f))
            .clip(shape)
            .background(colors.cardSurface)
            .border(0.65.dp, colors.paperDeep.copy(alpha = 0.60f), shape)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { if (!clickGuard()) onToggle() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(16.dp)
                    .clip(CircleShape)
                    .background(colors.accent)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = sujiTightTextStyle(fontFamily, 13.5.sp, 17.sp, colors.ink, FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, colors.inkGhost),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (summaryBadge.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (badgeActive) colors.accentMist else colors.paperWarm.copy(alpha = 0.90f))
                        .border(0.55.dp, if (badgeActive) colors.accent.copy(alpha = 0.28f) else colors.paperDeep.copy(alpha = 0.50f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = summaryBadge,
                        style = sujiTightTextStyle(
                            fontFamily,
                            10.sp,
                            12.sp,
                            if (badgeActive) colors.accent else colors.inkFaint,
                            if (badgeActive) FontWeight.Medium else FontWeight.Normal
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.inkGhost,
                modifier = Modifier.size(18.dp).rotate(arrowRot)
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(230, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) +
                fadeIn(tween(180, easing = SujiTokens.EaseOut)),
            exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) +
                fadeOut(tween(120, easing = SujiTokens.EaseOut))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
            ) {
                HorizontalDivider(
                    color = colors.paperDeep.copy(alpha = 0.42f),
                    thickness = SujiTokens.TopBarDividerThickness,
                    modifier = Modifier.padding(bottom = 11.dp)
                )
                content()
            }
        }
    }
}

/**
 * 防上下滚动误触的设置开关行（iOS 风格触区隔离）：
 * 左侧标题与说明文字区域保持纯静态安全滚动通道，仅右侧开关控制区（含舒适扩大触区）响应切换。
 */
@Composable
fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    enabled: Boolean = true
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    val haptics = rememberSujiHaptics()
    val shape = RoundedCornerShape(11.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.paper.copy(alpha = 0.65f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), shape)
            .padding(start = 11.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = label,
                style = sujiTightTextStyle(fontFamily, 12.5.sp, 17.sp, colors.inkSoft, FontWeight.Medium),
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .height(32.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = enabled,
                        role = Role.Switch
                    ) {
                        if (!clickGuard()) {
                            haptics.tick()
                            onCheckedChange(!checked)
                        }
                    }
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                SujiCompactSwitch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                    enabled = enabled
                )
            }
        }
        if (hint.isNotBlank()) {
            Text(
                text = hint,
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                color = colors.inkGhost,
                modifier = Modifier.padding(end = 5.dp, bottom = 2.dp)
            )
        }
    }
}

/**
 * 左可收缩说明 + 右不可压缩胶囊的操作行（严格遵循 DEV_NOTES 第 5 条横向防挤压铁律）。
 */
@Composable
fun SettingsActionRow(
    title: String,
    subtitle: String,
    buttonText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonFilled: Boolean = false,
    buttonTinted: Boolean = false,
    buttonBorderColor: Color? = null,
    enabled: Boolean = true
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = sujiTightTextStyle(fontFamily, 12.sp, 16.sp, colors.inkSoft, FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = colors.inkGhost
                )
            }
        }
        SujiPill(
            text = buttonText,
            height = 29.dp,
            filled = buttonFilled,
            tinted = buttonTinted,
            borderColor = buttonBorderColor,
            onClick = if (enabled) onClick else null
        )
    }
}

/**
 * 折叠子卡片容器（自定义背景图、莫奈自由调色台等场景共用）。
 */
@Composable
fun SettingsExpandableBox(
    title: String,
    badge: String,
    badgeActive: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    val shape = RoundedCornerShape(12.dp)
    val arrowRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(180, easing = SujiTokens.EaseOut),
        label = "expandArrow"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.paper.copy(alpha = 0.62f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.50f), shape)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clickable(role = Role.Button) { if (!clickGuard()) onToggle() }
                .padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = sujiTightTextStyle(fontFamily, 12.sp, 16.sp, colors.inkSoft, FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (badge.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (badgeActive) colors.accentMist else colors.paperWarm)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badge,
                        style = sujiTightTextStyle(
                            fontFamily,
                            10.sp,
                            12.sp,
                            if (badgeActive) colors.accent else colors.inkGhost,
                            if (badgeActive) FontWeight.Medium else FontWeight.Normal
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.inkGhost,
                modifier = Modifier.size(16.dp).rotate(arrowRot)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) +
                fadeIn(tween(170, easing = SujiTokens.EaseOut)),
            exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) +
                fadeOut(tween(120, easing = SujiTokens.EaseOut))
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 11.dp, end = 11.dp, bottom = 11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.40f), thickness = 0.6.dp)
                content()
            }
        }
    }
}
