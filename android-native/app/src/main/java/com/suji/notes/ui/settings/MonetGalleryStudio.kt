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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.os.SystemClock
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.SujiTokens
import kotlin.math.roundToInt

/**
 * 1:1 复刻 v3.2.2 画廊级「东方雅色 · 莫奈沉浸调色台」：
 * 顶栏状态珠 + 浅/深直切 + 壁纸刷新 + 4×2 瓷润矿物圆珠阵 + 可展开连续色相/浓淡光谱条与 Hex 微调。
 */
@Composable
internal fun MonetGalleryStudio(session: AppSessionState, vm: AppSessionViewModel) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    var studioOpen by remember { mutableStateOf(false) }

    val matchedPreset = if (session.isManualMonetSeed) {
        MonetEngine.DESIGNER_PRESETS.firstOrNull { it.hex.equals(session.monetSeedHex, ignoreCase = true) }
    } else null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.paper.copy(alpha = 0.65f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(MonetEngine.hexToColor(session.monetSeedHex))
                    .border(1.2.dp, Color.White.copy(alpha = 0.7f), CircleShape)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = matchedPreset?.name ?: if (session.isManualMonetSeed) "自由调色" else "壁纸取色",
                        style = sujiTightTextStyle(fontFamily, 12.sp, 15.sp, colors.ink, FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = session.monetSeedHex.uppercase(),
                        style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 13.sp, colors.inkGhost),
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Text(
                    text = if (colors.isDark) "墨韵暗调 · 随日夜自适应" else "彩宣浅调 · 随日夜自适应",
                    style = sujiTightTextStyle(fontFamily, 10.sp, 13.sp, colors.inkFaint),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                modifier = Modifier.clip(CircleShape).background(colors.paperWarm).padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                MonetModeChip("浅", !colors.isDark) { vm.appearance.setThemeMode("light") }
                MonetModeChip("深", colors.isDark) { vm.appearance.setThemeMode("dark") }
            }
            SujiPill(
                text = "壁纸",
                icon = Icons.Rounded.Refresh,
                height = 25.dp,
                tinted = true,
                onClick = { vm.appearance.resetMonetToWallpaper { hex -> vm.showToast("已同步壁纸色 ${hex.uppercase()}") } }
            )
        }

        MonetMineralBeadGrid(
            seedHex = session.monetSeedHex,
            isManual = session.isManualMonetSeed,
            onSelectSeed = vm.appearance::setManualMonetSeed
        )

        HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
        // 与 AnimatedVisibility 共处零间距 Column，将顶距放入展开内容内部，彻底消除收起尾帧 10dp 底边突变
        Column(modifier = Modifier.fillMaxWidth()) {
            val arrowRotation by animateFloatAsState(
                targetValue = if (studioOpen) 180f else 0f,
                animationSpec = tween(200, easing = SujiTokens.EaseSilky),
                label = "monetStudioArrow"
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { if (!clickGuard()) studioOpen = !studioOpen }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("自由调色 · 细调色相与浓淡", fontSize = 11.sp, color = colors.inkFaint)
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = colors.inkGhost,
                    modifier = Modifier.size(16.dp).rotate(arrowRotation)
                )
            }

            AnimatedVisibility(
                visible = studioOpen,
                enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) +
                    fadeIn(tween(180, easing = SujiTokens.EaseOut)),
                exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) +
                    fadeOut(tween(120, easing = SujiTokens.EaseOut))
            ) {
                MonetFreeColorSliders(
                    seedHex = session.monetSeedHex,
                    onPreviewSeed = { vm.appearance.setManualMonetSeed(it, immediate = false) },
                    onCommitSeed = { vm.appearance.setManualMonetSeed(it, immediate = true) },
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun MonetMineralBeadGrid(
    seedHex: String,
    isManual: Boolean,
    onSelectSeed: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MonetEngine.DESIGNER_PRESETS.chunked(4).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { bead ->
                    val active = isManual && seedHex.equals(bead.hex, ignoreCase = true)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .clickable { if (!clickGuard()) onSelectSeed(bead.hex) }
                            .padding(vertical = 3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(29.dp)
                                .clip(CircleShape)
                                .background(MonetEngine.hexToColor(bead.hex))
                                .border(if (active) 2.dp else 0.9.dp, if (active) colors.ink else Color.White.copy(alpha = 0.65f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            if (active) Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(13.dp))
                        }
                        Text(
                            text = bead.name,
                            style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, if (active) colors.accent else colors.inkFaint, if (active) FontWeight.Medium else FontWeight.Normal),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MonetFreeColorSliders(
    seedHex: String,
    onPreviewSeed: (String) -> Unit,
    onCommitSeed: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    var hexDraft by remember(seedHex) { mutableStateOf(seedHex.uppercase()) }
    val (r, g, b) = remember(seedHex) { MonetEngine.parseHexRgb(seedHex) }
    val (rawH, rawS, _) = remember(r, g, b) { MonetEngine.rgbToHsl(r, g, b) }
    var draftHue by remember(seedHex) { mutableFloatStateOf(if (rawS < 3f) 210f else rawH) }
    var draftChroma by remember(seedHex) { mutableFloatStateOf(rawS.coerceIn(0f, 68f)) }
    var lastDispatchMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(seedHex) { hexDraft = seedHex.uppercase() }

    fun dispatchThrottled(hex: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastDispatchMs >= 48L) {
            lastDispatchMs = now
            onPreviewSeed(hex)
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val hueBrush = remember {
            Brush.horizontalGradient(
                listOf(
                    Color(0xFFA8645C), Color(0xFFA88356), Color(0xFF6D8C68),
                    Color(0xFF588A8C), Color(0xFF5C739E), Color(0xFF836A99), Color(0xFFA8645C)
                )
            )
        }
        SettingLabelRow("色相", "${draftHue.roundToInt()}°")
        SettingsLinearTrackSlider(
            value = draftHue,
            valueRange = 0f..359f,
            onValueChange = { h ->
                val snapped = h.roundToInt().toFloat()
                if (snapped == draftHue) return@SettingsLinearTrackSlider
                draftHue = snapped
                dispatchThrottled(MonetEngine.hslToHex(snapped, draftChroma.coerceAtLeast(24f), 48f))
            },
            onValueChangeFinished = {
                onCommitSeed(MonetEngine.hslToHex(draftHue, draftChroma.coerceAtLeast(24f), 48f))
            },
            trackBrush = hueBrush,
            thumbColor = MonetEngine.hslToColor(draftHue, draftChroma.coerceAtLeast(28f), 48f),
            trackHeightDp = 10f
        )

        val chromaBrush = remember(draftHue.roundToInt()) {
            Brush.horizontalGradient(listOf(Color(0xFF6B6F75), MonetEngine.hslToColor(draftHue, 62f, 48f)))
        }
        SettingLabelRow("浓淡（钛灰 ↔ 矿彩）", "${draftChroma.roundToInt()}%")
        SettingsLinearTrackSlider(
            value = draftChroma,
            valueRange = 0f..68f,
            onValueChange = { s ->
                val snapped = s.roundToInt().toFloat()
                if (snapped == draftChroma) return@SettingsLinearTrackSlider
                draftChroma = snapped
                dispatchThrottled(MonetEngine.hslToHex(draftHue, snapped, if (snapped < 6f) 39f else 48f))
            },
            onValueChangeFinished = {
                onCommitSeed(MonetEngine.hslToHex(draftHue, draftChroma, if (draftChroma < 6f) 39f else 48f))
            },
            trackBrush = chromaBrush,
            thumbColor = MonetEngine.hslToColor(draftHue, draftChroma, if (draftChroma < 6f) 39f else 48f),
            trackHeightDp = 10f
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("精确 Hex 色值", fontSize = 10.5.sp, color = colors.inkGhost)
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .height(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.paperWarm.copy(alpha = 0.85f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                SujiSingleLineInput(
                    value = hexDraft,
                    onValueChange = { raw ->
                        if (raw.length <= 7) {
                            hexDraft = raw.uppercase()
                            MonetEngine.normalizeHex(raw)?.let(onCommitSeed)
                        }
                    },
                    placeholder = "#56728C",
                    fontSize = 11.5.sp
                )
            }
        }
    }
}

@Composable
private fun MonetModeChip(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val clickGuard = LocalSujiClickGuard.current
    Box(
        modifier = Modifier
            .height(21.dp)
            .clip(CircleShape)
            .background(if (active) colors.cardSurface else Color.Transparent)
            .clickable { if (!clickGuard()) onClick() }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = sujiTightTextStyle(fontFamily, 10.sp, 12.sp, if (active) colors.ink else colors.inkFaint, if (active) FontWeight.SemiBold else FontWeight.Normal),
            maxLines = 1,
            softWrap = false
        )
    }
}
