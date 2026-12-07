package com.suji.notes.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.design.SujiBackgroundSpec
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSegmentedBar
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.PAPER_THEME_PRESETS
import com.suji.notes.ui.theme.SujiTokens
import kotlin.math.roundToInt

/**
 * 设置页分组一：外观与宣纸质感（明暗模式 / 5 套东方静态纸色 / 独立莫奈彩韵模块 / 宣纸肌理 / 液态玻璃 / 黄金版心 / 自定义背景图 / 三语）。
 */
@Composable
fun AppearanceSettingsSection(
    session: AppSessionState,
    vm: AppSessionViewModel,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPickBackgroundImage: () -> Unit
) {
    val colors = LocalSujiColors.current
    var wallpaperExpanded by remember { mutableStateOf(false) }
    val activePresetName = remember(session.paperThemeId) {
        PAPER_THEME_PRESETS.firstOrNull { it.id == session.paperThemeId }?.name ?: session.paperThemeId
    }
    val modeLabel = when (session.themeMode) {
        "dark" -> sujiString(R.string.tr_settings_theme_dark)
        "light" -> sujiString(R.string.tr_settings_theme_light)
        else -> sujiString(R.string.tr_settings_theme_system)
    }
    val monetBadge = sujiString(R.string.tr_settings_monet_badge)
    val summaryBadge = if (session.accentMode == "monet") {
        "$activePresetName · $monetBadge · $modeLabel"
    } else {
        "$activePresetName · $modeLabel"
    }

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_settings_appearance_title),
        subtitle = sujiString(R.string.tr_settings_appearance_subtitle),
        summaryBadge = summaryBadge,
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingLabelRow(sujiString(R.string.tr_settings_theme_label))
            SujiSegmentedBar(
                options = listOf(
                    "light" to sujiString(R.string.tr_settings_theme_light),
                    "dark" to sujiString(R.string.tr_settings_theme_dark),
                    "system" to sujiString(R.string.tr_settings_theme_system)
                ),
                selected = session.themeMode,
                onSelect = vm.appearance::setThemeMode
            )

            SettingLabelRow(
                label = sujiString(R.string.tr_settings_paper_theme_label),
                trailing = sujiString(R.string.tr_settings_paper_theme_sync_hint)
            )
            PaperThemeMatrix(session = session, vm = vm)

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            MonetAccentSection(session = session, vm = vm)

            SettingLabelRow(
                label = sujiString(R.string.tr_settings_paper_texture_label),
                trailing = sujiString(R.string.tr_settings_paper_texture_hint)
            )
            SujiSegmentedBar(
                options = listOf(
                    "off" to sujiString(R.string.tr_settings_paper_texture_off),
                    "subtle" to sujiString(R.string.tr_settings_paper_texture_subtle),
                    "rich" to sujiString(R.string.tr_settings_paper_texture_rich)
                ),
                selected = session.paperTexture,
                onSelect = vm.appearance::setPaperTexture
            )

            SettingsToggleRow(
                label = sujiString(R.string.tr_settings_liquid_glass_cards_label),
                hint = sujiString(R.string.tr_settings_liquid_glass_cards_hint),
                checked = session.liquidGlassCards,
                onCheckedChange = vm.appearance::setLiquidGlassCards
            )

            SettingLabelRow(
                label = sujiString(R.string.tr_settings_reading_width_label),
                trailing = sujiString(R.string.tr_settings_reading_width_hint)
            )
            SujiSegmentedBar(
                options = listOf(
                    "comfortable" to sujiString(R.string.tr_settings_reading_width_comfortable),
                    "full" to sujiString(R.string.tr_settings_reading_width_full)
                ),
                selected = session.readingWidth,
                onSelect = vm.appearance::setReadingWidth
            )

            CustomWallpaperFoldout(
                bg = session.background,
                expanded = wallpaperExpanded,
                onToggle = { wallpaperExpanded = !wallpaperExpanded },
                onPickImage = onPickBackgroundImage,
                onClearImage = {
                    vm.appearance.clearBackgroundImage()
                    vm.showToast("已恢复默认宣纸背景")
                },
                onUpdateStyle = { fit, dim, blur, scale, px, py ->
                    vm.appearance.updateBackgroundStyle(fit, dim, blur, scale, px, py)
                }
            )

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            SettingLabelRow(sujiString(R.string.tr_settings_locale_label))
            SujiSegmentedBar(
                options = listOf(
                    SujiLocaleManager.ZH_CN to sujiString(R.string.tr_settings_locale_zh_cn),
                    SujiLocaleManager.ZH_HK to sujiString(R.string.tr_settings_locale_zh_hk),
                    SujiLocaleManager.EN_US to sujiString(R.string.tr_settings_locale_en_us)
                ),
                selected = session.locale,
                onSelect = vm.appearance::setLocale
            )
        }
    }
}

@Composable
private fun MonetAccentSection(session: AppSessionState, vm: AppSessionViewModel) {
    // 零 spacedBy 容器承载触发行与折叠莫奈台，顶距写入内部，防止收起尾帧底边硬跳（Rule 28）
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingLabelRow(
                label = sujiString(R.string.tr_settings_monet_label),
                trailing = sujiString(R.string.tr_settings_monet_hint)
            )
            SujiSegmentedBar(
                options = listOf(
                    "paper" to sujiString(R.string.tr_settings_monet_mode_paper),
                    "monet" to sujiString(R.string.tr_settings_monet_mode_monet)
                ),
                selected = session.accentMode,
                onSelect = vm.appearance::setAccentMode
            )
        }
        AnimatedVisibility(
            visible = session.accentMode == "monet",
            enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) +
                fadeIn(tween(180, easing = SujiTokens.EaseOut)),
            exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) +
                fadeOut(tween(120, easing = SujiTokens.EaseOut))
        ) {
            Box(modifier = Modifier.padding(top = 10.dp)) {
                MonetGalleryStudio(session = session, vm = vm)
            }
        }
    }
}

@Composable
private fun PaperThemeMatrix(session: AppSessionState, vm: AppSessionViewModel) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PAPER_THEME_PRESETS.chunked(3).forEach { rowItems ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                rowItems.forEach { preset ->
                    val selected = session.paperThemeId == preset.id
                    val paperDot = MonetEngine.hexToColor(preset.paperHex)
                    val borderDot = MonetEngine.hexToColor(preset.paperDeepHex)
                    val accentDot = MonetEngine.hexToColor(preset.accentHex)
                    val shape = RoundedCornerShape(11.dp)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .background(if (selected) colors.accentMist else colors.paper.copy(alpha = 0.72f))
                            .border(if (selected) 1.dp else 0.6.dp, if (selected) colors.accent else colors.paperDeep.copy(alpha = 0.55f), shape)
                            .clickable {
                                if (clickGuard()) return@clickable
                                vm.appearance.selectPaperTheme(preset.id, preset.isDark)
                            }
                            .padding(horizontal = 7.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(19.dp)
                                .clip(CircleShape)
                                .background(paperDot)
                                .border(0.8.dp, borderDot, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(accentDot))
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = preset.name,
                                style = sujiTightTextStyle(fontFamily, 11.sp, 13.sp, if (selected) colors.accent else colors.inkSoft, if (selected) FontWeight.SemiBold else FontWeight.Medium),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = preset.subtitle,
                                style = sujiTightTextStyle(fontFamily, 9.sp, 11.sp, colors.inkGhost),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                repeat(3 - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CustomWallpaperFoldout(
    bg: SujiBackgroundSpec,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPickImage: () -> Unit,
    onClearImage: () -> Unit,
    onUpdateStyle: (fit: String?, dim: Float?, blur: Float?, scale: Float?, px: Float?, py: Float?) -> Unit
) {
    val colors = LocalSujiColors.current
    SettingsExpandableBox(
        title = sujiString(R.string.tr_settings_background_label),
        badge = if (bg.hasImage) sujiString(R.string.tr_settings_background_set) else sujiString(R.string.tr_settings_background_default),
        badgeActive = bg.hasImage,
        expanded = expanded,
        onToggle = onToggle
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(31.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.paperWarm.copy(alpha = 0.85f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = if (bg.hasImage) bg.displayName.ifBlank { bg.imagePath.substringAfterLast('/') } else sujiString(R.string.tr_settings_background_default),
                    style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 13.sp, colors.inkFaint),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            SujiPill(text = sujiString(R.string.tr_settings_background_choose), height = 30.dp, tinted = true, onClick = onPickImage)
            if (bg.hasImage) {
                SujiPill(
                    text = sujiString(R.string.tr_settings_background_clear),
                    height = 30.dp,
                    borderColor = colors.danger.copy(alpha = 0.45f),
                    onClick = onClearImage
                )
            }
        }
        SujiSegmentedBar(
            options = listOf(
                "cover" to sujiString(R.string.tr_settings_background_fit_cover),
                "contain" to sujiString(R.string.tr_settings_background_fit_contain),
                "repeat" to sujiString(R.string.tr_settings_background_fit_repeat)
            ),
            selected = bg.fit,
            onSelect = { onUpdateStyle(it, null, null, null, null, null) }
        )
        SettingsSliderRow(
            label = sujiString(R.string.tr_settings_background_dim),
            value = bg.dim,
            valueRange = 0f..1f,
            formattedValue = "${(bg.dim * 100f).roundToInt()}%",
            onValueChange = {
                val q = (it * 100f).roundToInt() / 100f
                if (q != bg.dim) onUpdateStyle(null, q, null, null, null, null)
            }
        )
        SettingsSliderRow(
            label = sujiString(R.string.tr_settings_background_scale),
            value = bg.scale,
            valueRange = 0.5f..2.0f,
            formattedValue = "${(bg.scale * 100f).roundToInt()}%",
            onValueChange = {
                val q = (it * 100f).roundToInt() / 100f
                if (q != bg.scale) onUpdateStyle(null, null, null, q, null, null)
            }
        )
        SettingsSliderRow(
            label = sujiString(R.string.tr_settings_background_position_x),
            value = bg.positionX,
            valueRange = 0f..100f,
            formattedValue = "${bg.positionX.roundToInt()}%",
            onValueChange = {
                val q = it.roundToInt().toFloat()
                if (q != bg.positionX) onUpdateStyle(null, null, null, null, q, null)
            }
        )
        SettingsSliderRow(
            label = sujiString(R.string.tr_settings_background_position_y),
            value = bg.positionY,
            valueRange = 0f..100f,
            formattedValue = "${bg.positionY.roundToInt()}%",
            onValueChange = {
                val q = it.roundToInt().toFloat()
                if (q != bg.positionY) onUpdateStyle(null, null, null, null, null, q)
            }
        )
        SettingsSliderRow(
            label = sujiString(R.string.tr_settings_background_blur),
            value = bg.blur,
            valueRange = 0f..20f,
            formattedValue = "${bg.blur.roundToInt()}dp",
            onValueChange = {
                val q = it.roundToInt().toFloat()
                if (q != bg.blur) onUpdateStyle(null, null, q, null, null, null)
            }
        )
        Spacer(Modifier.height(1.dp))
    }
}

@Composable
internal fun SettingLabelRow(label: String, trailing: String = "") {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = colors.inkFaint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (trailing.isNotBlank()) {
            Text(
                text = trailing,
                fontSize = 10.sp,
                color = colors.inkGhost,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
