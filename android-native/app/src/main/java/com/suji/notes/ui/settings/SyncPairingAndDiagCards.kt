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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSegmentedBar
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.state.SyncStateHolder
import com.suji.notes.ui.state.SyncUiState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 局域网同步配对卡片（生成 6 位配对码 + 180s 倒计时 + 输入 6 位码配对）。
 */
@Composable
internal fun SyncPairingCard(
    syncState: SyncUiState,
    syncHolder: SyncStateHolder,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    var expanded by remember(syncState.trustedDevices.isEmpty()) { mutableStateOf(syncState.trustedDevices.isEmpty()) }
    var inputCode by remember { mutableStateOf("") }
    var countdown by remember { mutableIntStateOf(0) }

    LaunchedEffect(syncState.activePairCode) {
        if (!syncState.activePairCode.isNullOrBlank()) {
            expanded = true
            countdown = 180
            while (countdown > 0) {
                delay(1000L)
                countdown -= 1
            }
            syncHolder.clearActivePairCode()
        } else {
            countdown = 0
        }
    }

    SettingsExpandableBox(
        title = "添加新设备（6 位配对码）",
        badge = if (syncState.activePairCode != null) "${countdown}s" else "",
        badgeActive = syncState.activePairCode != null,
        expanded = expanded,
        onToggle = { expanded = !expanded }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SujiPill(text = "生成 6 位配对码", height = 29.dp, tinted = true, onClick = syncHolder::generatePairCode)
            val code = syncState.activePairCode
            if (!code.isNullOrBlank()) {
                val formatted = if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.accentMist)
                        .border(0.7.dp, colors.accent.copy(alpha = 0.40f), RoundedCornerShape(8.dp))
                        .clickable {
                            if (SettingsSystemHelper.copyToClipboard(context, "Suji Pair Code", code)) {
                                onToast("已复制配对码 $formatted")
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(formatted, fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.accent)
                    Text("${countdown}s", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.inkFaint)
                }
            } else {
                Text("一台生成，另一台输入", fontSize = 10.5.sp, color = colors.inkGhost)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(33.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(colors.cardSurface)
                    .border(0.7.dp, colors.paperDeep.copy(alpha = 0.55f), RoundedCornerShape(9.dp))
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                SujiSingleLineInput(
                    value = inputCode,
                    onValueChange = { raw -> inputCode = raw.filter(Char::isDigit).take(6) },
                    placeholder = "输入另一台设备的 6 位配对码",
                    fontSize = 12.sp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (inputCode.length == 6) {
                            syncHolder.pairWithCode(inputCode)
                            inputCode = ""
                        }
                    })
                )
            }
            SujiPill(
                text = "配对",
                height = 32.dp,
                filled = inputCode.length == 6,
                onClick = if (inputCode.length == 6) {
                    {
                        syncHolder.pairWithCode(inputCode)
                        inputCode = ""
                    }
                } else null
            )
        }
    }
}

/**
 * 同步状态结果卡、立即同步与变更防抖间隔（ms）控制块。
 */
@Composable
internal fun SyncTriggerAndDebounceBlock(
    syncState: SyncUiState,
    syncHolder: SyncStateHolder
) {
    val colors = LocalSujiColors.current
    val clickGuard = LocalSujiClickGuard.current
    val debounceMs = syncState.settings.debounceMs.coerceIn(300L, 15_000L)
    val presetSelected = when (debounceMs) {
        500L -> "500"
        1500L -> "1500"
        3000L -> "3000"
        5000L -> "5000"
        else -> ""
    }

    syncState.lastResult?.let { res ->
        val timeText = remember(syncState.lastAtMillis) {
            if (syncState.lastAtMillis > 0L) SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(syncState.lastAtMillis)) else "—"
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(colors.paper.copy(alpha = 0.65f))
                .border(0.6.dp, if (res.isError) colors.danger.copy(alpha = 0.4f) else colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(sujiString(R.string.tr_sync_last_sync), fontSize = 10.sp, color = colors.inkFaint)
                Text(timeText, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.inkGhost)
            }
            Text(res.describe(), fontSize = 11.sp, lineHeight = 16.sp, color = if (res.isError) colors.danger else colors.inkSoft)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(35.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (syncState.settings.enabled && !syncState.syncing) colors.accentMist else colors.paperWarm)
            .border(0.8.dp, colors.accent.copy(alpha = if (syncState.settings.enabled) 0.45f else 0.18f), RoundedCornerShape(10.dp))
            .clickable(enabled = syncState.settings.enabled && !syncState.syncing) {
                if (!clickGuard()) syncHolder.triggerSyncNow()
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (syncState.syncing) sujiString(R.string.tr_sync_syncing) else sujiString(R.string.tr_sync_sync_now),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (syncState.settings.enabled) colors.accent else colors.inkGhost
        )
    }

    SettingLabelRow(
        label = sujiString(R.string.tr_sync_debounce),
        trailing = "$debounceMs ms"
    )
    SujiSegmentedBar(
        options = listOf("500" to "0.5s", "1500" to "1.5s", "3000" to "3s", "5000" to "5s"),
        selected = presetSelected.ifBlank { "1500" },
        onSelect = { id -> id.toLongOrNull()?.let(syncHolder::setSyncDebounce) }
    )
    var draftDebounceMs by remember(debounceMs) { mutableLongStateOf(debounceMs) }
    SettingsSliderRow(
        label = "精细防抖",
        value = draftDebounceMs.toFloat(),
        valueRange = 300f..15_000f,
        formattedValue = "${(draftDebounceMs / 100L) * 100L}ms",
        step = 100f,
        onValueChange = { raw ->
            val snapped = ((raw / 100f).roundToInt() * 100L).coerceIn(300L, 15_000L)
            if (snapped != draftDebounceMs) draftDebounceMs = snapped
        },
        onValueChangeFinished = {
            if (draftDebounceMs != debounceMs) syncHolder.setSyncDebounce(draftDebounceMs)
        }
    )

    val fallbackSecs = syncState.settings.fallbackPollSecs
    val fallbackOffLabel = sujiString(R.string.tr_sync_fallback_off)
    val fallback5mLabel = sujiString(R.string.tr_sync_fallback_five_min)
    SettingLabelRow(
        label = sujiString(R.string.tr_sync_fallback_poll),
        trailing = if (fallbackSecs > 0L) fallback5mLabel else fallbackOffLabel
    )
    SujiSegmentedBar(
        options = listOf("0" to fallbackOffLabel, "300" to fallback5mLabel),
        selected = if (fallbackSecs > 0L) "300" else "0",
        onSelect = { id -> id.toLongOrNull()?.let(syncHolder::setFallbackPollSecs) }
    )
    Text(
        text = sujiString(R.string.tr_sync_fallback_hint),
        fontSize = 10.5.sp,
        lineHeight = 15.sp,
        color = colors.inkGhost
    )
}

/**
 * 同步诊断日志与一键复制诊断报告区。
 */
@Composable
internal fun SyncDiagnosticsBlock(
    syncHolder: SyncStateHolder,
    repo: SujiRepository,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()
    val recentLogs by syncHolder.recentLogs.collectAsState()
    var showLogs by remember { mutableStateOf(false) }
    var diagReport by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SujiPill(
                text = if (showLogs) sujiString(R.string.tr_sync_hide_logs) else sujiString(R.string.tr_sync_show_logs),
                height = 27.dp,
                onClick = { showLogs = !showLogs }
            )
            SujiPill(
                text = "生成并复制诊断报告",
                height = 27.dp,
                tinted = true,
                onClick = {
                    scope.launch {
                        val report = runCatching { repo.getDiagnosticsReport() }.getOrElse { "读取失败：${it.message}" }
                        diagReport = report
                        if (SettingsSystemHelper.copyToClipboard(context, "Suji Diagnostics", report)) {
                            onToast("诊断报告已复制到剪贴板")
                        }
                    }
                }
            )
        }

        AnimatedVisibility(
            visible = showLogs,
            enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) + fadeIn(tween(170)),
            exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
        ) {
            Column(
                modifier = Modifier
                    .padding(top = 10.dp)
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.paper.copy(alpha = 0.72f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(9.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                if (recentLogs.isEmpty()) {
                    Text(sujiString(R.string.tr_sync_no_logs), fontSize = 10.5.sp, color = colors.inkGhost)
                } else {
                    recentLogs.takeLast(40).forEach { entry ->
                        val lvlColor = when (entry.level) {
                            "error" -> colors.danger
                            "warn" -> Color(0xFFD9942A)
                            else -> colors.inkSoft
                        }
                        Text(
                            text = "${entry.at.takeLast(12)} [${entry.phase}] ${entry.message}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp,
                            color = lvlColor
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = diagReport != null,
            enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky), expandFrom = Alignment.Top) + fadeIn(tween(170)),
            exit = shrinkVertically(tween(200, easing = SujiTokens.EaseSilky), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
        ) {
            Column(
                modifier = Modifier
                    .padding(top = 10.dp)
                    .fillMaxWidth()
                    .heightIn(max = 150.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.paper.copy(alpha = 0.72f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(9.dp)
            ) {
                Text(
                    text = diagReport.orEmpty(),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    lineHeight = 13.5.sp,
                    color = colors.inkSoft
                )
            }
        }
    }
}
