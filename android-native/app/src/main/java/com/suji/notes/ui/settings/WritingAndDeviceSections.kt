package com.suji.notes.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.FloralAccessibilityService
import com.suji.notes.R
import com.suji.notes.core.FontChoice
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSegmentedBar
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlin.math.roundToInt

/**
 * 设置页分组二：写作与阅读（默认新建类型 / Markdown 默认视图 / 字体 / 字号 / Tab 缩进 / 自动保存 / HTML 渲染）。
 */
@Composable
fun WritingSettingsSection(
    session: AppSessionState,
    vm: AppSessionViewModel,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val defaultView = if (session.config.defaultViewMode == "edit") "edit" else "preview"
    val viewSummary = if (defaultView == "edit") {
        sujiString(R.string.tr_settings_default_view_edit)
    } else {
        sujiString(R.string.tr_settings_default_view_preview)
    }

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_settings_writing_title),
        subtitle = sujiString(R.string.tr_settings_writing_subtitle),
        summaryBadge = "${session.fontSizeSp}sp · $viewSummary",
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingLabelRow(
                label = sujiString(R.string.tr_settings_default_note_kind_label),
                trailing = sujiString(R.string.tr_settings_default_note_kind_hint)
            )
            SujiSegmentedBar(
                options = listOf(
                    "markdown" to sujiString(R.string.tr_settings_default_note_kind_markdown),
                    "plain" to sujiString(R.string.tr_settings_default_note_kind_plain)
                ),
                selected = session.defaultNoteKind,
                onSelect = vm.appearance::setDefaultNoteKind
            )

            SettingLabelRow(sujiString(R.string.tr_settings_default_view_label))
            SujiSegmentedBar(
                options = listOf(
                    "edit" to sujiString(R.string.tr_settings_default_view_edit),
                    "preview" to sujiString(R.string.tr_settings_default_view_preview)
                ),
                selected = defaultView,
                onSelect = vm.appearance::setDefaultViewMode
            )

            SettingLabelRow(sujiString(R.string.tr_settings_font_choice_label))
            SujiSegmentedBar(
                options = listOf(
                    FontChoice.HARMONY.id to sujiString(R.string.tr_settings_font_choice_harmony),
                    FontChoice.SYSTEM.id to sujiString(R.string.tr_settings_font_choice_system),
                    FontChoice.SERIF.id to sujiString(R.string.tr_settings_font_choice_serif)
                ),
                selected = session.fontChoice.id,
                onSelect = { id -> vm.appearance.setFontChoice(FontChoice.fromId(id)) }
            )

            SettingsSliderRow(
                label = sujiString(R.string.tr_settings_font_size_editor),
                value = session.fontSizeSp.toFloat(),
                valueRange = 8f..30f,
                formattedValue = "${session.fontSizeSp}sp",
                step = 1f,
                onValueChange = {
                    val next = it.roundToInt()
                    if (next != session.fontSizeSp) vm.appearance.setFontSizeSp(next)
                }
            )

            SettingsSliderRow(
                label = sujiString(R.string.tr_settings_tab_indent_size),
                value = session.config.tabIndentSize.coerceIn(1, 8).toFloat(),
                valueRange = 1f..8f,
                formattedValue = "${session.config.tabIndentSize.coerceIn(1, 8)} 格",
                step = 1f,
                onValueChange = {
                    val next = it.roundToInt()
                    if (next != session.config.tabIndentSize) vm.appearance.setTabIndentSize(next)
                }
            )

            SettingsToggleRow(
                label = sujiString(R.string.tr_settings_auto_save_note),
                checked = session.config.noteAutoSave,
                onCheckedChange = vm.appearance::setNoteAutoSave
            )

            SettingsToggleRow(
                label = sujiString(R.string.tr_settings_render_html_markdown),
                checked = session.config.renderHtmlMarkdown,
                onCheckedChange = vm.appearance::setRenderHtmlMarkdown
            )
        }
    }
}

/**
 * 设置页分组三：悬浮速记、无弹窗快捷截屏与电池不受限制防杀后台（1:1 复刻 v3.2.2 Android 原生能力）。
 */
@Composable
fun FloatingAndKeepAliveSection(
    session: AppSessionState,
    vm: AppSessionViewModel,
    floatingPermGranted: Boolean,
    quickShotState: String,
    batteryUnrestricted: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current

    val bubbleHint = when {
        session.floatingBubbleEnabled -> "已开启：切出素记后自动浮现，支持截屏插图、录音与快速记录。"
        floatingPermGranted -> "开启后可在任意应用上层常驻悬浮球，随时呼出可调大小的悬浮速记窗。"
        else -> "首次开启将跳转系统授予「显示在其他应用上层」权限，授权返回后自动启用。"
    }
    val quickShotDesc = when (quickShotState) {
        "ready" -> "已授权无障碍截屏服务：点「截屏插图」直接出图、零弹窗、不黑屏。"
        "stalled" -> "系统开关已开但被系统休眠暂停：点右侧关闭再重开一次即可恢复（建议同步把电池设为不受限制）。"
        else -> "开启「素记快捷截屏」一次授权永久免弹窗不黑屏（三星若置灰：应用信息右上角 ⋮ → 允许受限设置）。"
    }
    val quickShotBtnText = when (quickShotState) {
        "ready" -> sujiString(R.string.tr_settings_floating_ready)
        "stalled" -> sujiString(R.string.tr_settings_floating_stalled)
        else -> sujiString(R.string.tr_settings_floating_go_open)
    }
    val batteryDesc = if (batteryUnrestricted) {
        "已关闭电池优化：悬浮球与无弹窗快捷截屏后台更稳定，不易掉线。"
    } else {
        "国产 / 三星 ROM 会定时休眠后台导致无障碍截屏掉落，建议设为「不限制」并锁定最近任务。"
    }

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_settings_floating_title),
        subtitle = sujiString(R.string.tr_settings_floating_subtitle),
        summaryBadge = if (session.floatingBubbleEnabled) "已开启" else "未开启",
        badgeActive = session.floatingBubbleEnabled,
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsToggleRow(
                label = sujiString(R.string.tr_settings_floating_bubble_label),
                hint = bubbleHint,
                checked = session.floatingBubbleEnabled,
                onCheckedChange = { next ->
                    val ok = vm.toggleFloatingBubble(next)
                    if (!ok && next) {
                        vm.showToast("请先授予「显示在其他应用上层」权限")
                        SettingsSystemHelper.openOverlayPermissionSettings(context)
                    }
                }
            )

            if (FloralAccessibilityService.isSupported()) {
                HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
                SettingsActionRow(
                    title = sujiString(R.string.tr_settings_floating_quick_shot_title),
                    subtitle = quickShotDesc,
                    buttonText = quickShotBtnText,
                    buttonFilled = quickShotState == "off",
                    buttonTinted = quickShotState == "ready",
                    buttonBorderColor = if (quickShotState == "stalled") Color(0xFFD9942A) else null,
                    onClick = { FloralAccessibilityService.openAccessibilitySettings(context) }
                )
            }

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            SettingsActionRow(
                title = sujiString(R.string.tr_settings_floating_battery_title),
                subtitle = batteryDesc,
                buttonText = if (batteryUnrestricted) {
                    sujiString(R.string.tr_settings_floating_allowed)
                } else {
                    sujiString(R.string.tr_settings_floating_go_set)
                },
                buttonTinted = batteryUnrestricted,
                buttonBorderColor = if (batteryUnrestricted) null else colors.accent.copy(alpha = 0.45f),
                onClick = { SettingsSystemHelper.openBatteryOptimizationSettings(context) }
            )
        }
    }
}

/**
 * 设置页分组四：私密防窥与暗匣（顶栏快捷微锁 / 已收纳计数 / PIN 码设置与修改 / 一键开启暗匣）。
 */
@Composable
fun VaultSettingsSection(
    session: AppSessionState,
    vaultCount: Int,
    vm: AppSessionViewModel,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCloseAndOpenVault: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val hasPin = session.config.vaultPinHash.isNotBlank()

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_settings_vault_title),
        subtitle = sujiString(R.string.tr_settings_vault_subtitle),
        summaryBadge = if (hasPin) "$vaultCount 篇" else "未设 PIN",
        badgeActive = hasPin && vaultCount > 0,
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsToggleRow(
                label = sujiString(R.string.tr_settings_vault_show_topbar_label),
                hint = "默认隐藏保持极简无痕：可在瀑布流顶部深拉越界，或长按左上角「素记」图标呼出指纹 / PIN 暗匣。",
                checked = session.showVaultTopbarButton,
                onCheckedChange = vm.appearance::setShowVaultTopbarButton
            )

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = sujiString(R.string.tr_settings_vault_lock_title, vaultCount),
                        style = sujiTightTextStyle(fontFamily, 12.sp, 16.sp, colors.inkSoft, FontWeight.Medium)
                    )
                    Text(
                        text = if (hasPin) {
                            "已设独立 PIN 码，支持指纹 / 面容一键解锁，切后台自动落锁并防截屏。"
                        } else {
                            "尚未设置 PIN 码；首次开启暗匣或移入私密笔记时会引导设置 4–6 位数字 PIN。"
                        },
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        color = colors.inkGhost
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    SujiPill(
                        text = if (hasPin) sujiString(R.string.tr_settings_vault_change_pin) else sujiString(R.string.tr_settings_vault_set_pin),
                        height = 28.dp,
                        onClick = vm::requestChangeVaultPin
                    )
                    SujiPill(
                        text = sujiString(R.string.tr_settings_vault_open_vault),
                        height = 28.dp,
                        filled = true,
                        onClick = onCloseAndOpenVault
                    )
                }
            }
        }
    }
}
