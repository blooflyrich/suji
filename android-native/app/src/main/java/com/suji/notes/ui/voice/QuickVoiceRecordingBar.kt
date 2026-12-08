package com.suji.notes.ui.voice

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.editor.EditorAudioCoordinator
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.VoiceRecordMode
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 全局液态玻璃语音速记灵动条（服务 4 大入口中的桌面快捷方式 / 底栏麦克风 / 编辑器 3 触发点）：
 * - 呼吸朱砂红点 + 12 柱实时音量波形 + 等宽计时器 + 模式微标；
 * - 录音 >3s 时点击「取消」或物理返回键触发 2.5s 二次确认防误删；
 * - 必须挂载于 `hazeSource(dockHaze)` 外部（严守双层 Haze 同级规范，`enablePrism = false`）。
 */
@Composable
fun QuickVoiceRecordingBar(
    visible: Boolean,
    mode: VoiceRecordMode,
    dockHaze: HazeState,
    onCommitAudioFile: suspend (File) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var cachedMode by remember { mutableStateOf(mode) }
    if (visible) cachedMode = mode

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 360f),
            initialOffsetY = { it + 48 }
        ) + fadeIn(tween(180, easing = SujiTokens.EaseOut)),
        exit = slideOutVertically(
            animationSpec = tween(190, easing = SujiTokens.EaseSilky),
            targetOffsetY = { it + 48 }
        ) + fadeOut(tween(150)),
        modifier = modifier
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            .padding(horizontal = 14.dp, vertical = 14.dp)
    ) {
        if (visible) {
            ActiveVoiceRecordingPill(
                mode = cachedMode,
                dockHaze = dockHaze,
                onCommitAudioFile = onCommitAudioFile,
                onDismiss = onDismiss,
                onToast = onToast
            )
        } else {
            val idleWave = remember { FloatArray(VoiceNoteFormatter.WAVEFORM_BAR_COUNT) { 0.16f } }
            val idleTick = remember { mutableIntStateOf(0) }
            // 退场动画期间保留静默占位快照，避免提前卸载造成闪断（Rule 18）
            VoiceRecordingBarVisual(
                mode = cachedMode,
                elapsedSec = 0L,
                waveform = idleWave,
                waveformTick = idleTick,
                confirmCancelArmed = false,
                isSaving = false,
                dockHaze = dockHaze,
                onCancelClick = {},
                onFinishClick = {}
            )
        }
    }
}

@Composable
private fun ActiveVoiceRecordingPill(
    mode: VoiceRecordMode,
    dockHaze: HazeState,
    onCommitAudioFile: suspend (File) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val haptics = rememberSujiHaptics()
    val scope = rememberCoroutineScope()
    val recorder = remember { SujiAudioRecorder(context) }

    var started by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    val waveform = remember { FloatArray(VoiceNoteFormatter.WAVEFORM_BAR_COUNT) { 0.16f } }
    val waveformTick = remember { mutableIntStateOf(0) }
    var confirmCancelArmed by remember { mutableStateOf(false) }

    val permissionDeniedMsg = sujiString(R.string.tr_voice_permission_denied)
    val startFailedMsg = sujiString(R.string.tr_voice_start_failed)
    val tooShortMsg = sujiString(R.string.tr_voice_too_short)
    val cancelledMsg = sujiString(R.string.tr_voice_cancelled)
    val confirmBackMsg = sujiString(R.string.tr_voice_confirm_back_toast)

    fun beginRecording() {
        EditorAudioCoordinator.stopAny()
        scope.launch {
            withContext(Dispatchers.IO) { recorder.start() }
                .onSuccess { started = true; haptics.confirm() }
                .onFailure { onToast("$startFailedMsg：${it.message.orEmpty()}"); onDismiss() }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginRecording() else { onToast(permissionDeniedMsg); onDismiss() }
    }

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) beginRecording() else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    LaunchedEffect(started, isSaving) {
        while (started && !isSaving) {
            val sec = (recorder.elapsedMs / 1000L).coerceAtLeast(0L)
            if (sec != elapsedSec) elapsedSec = sec
            val amp = recorder.pollNormalizedAmplitude().coerceIn(0.12f, 1f)
            for (i in 0 until waveform.size - 1) waveform[i] = waveform[i + 1]
            waveform[waveform.lastIndex] = amp
            waveformTick.intValue++
            delay(65L)
        }
    }

    LaunchedEffect(confirmCancelArmed) {
        if (confirmCancelArmed) {
            delay(2_500L)
            confirmCancelArmed = false
        }
    }

    DisposableEffect(Unit) {
        onDispose { CoroutineScope(Dispatchers.IO).launch { recorder.cancelAndCleanup() } }
    }

    fun handleCancel(fromBackKey: Boolean) {
        if (isSaving) return
        if (VoiceNoteFormatter.shouldRequireDoubleTapCancel(recorder.elapsedMs) && !confirmCancelArmed) {
            confirmCancelArmed = true; haptics.tick()
            if (fromBackKey) onToast(confirmBackMsg)
            return
        }
        CoroutineScope(Dispatchers.IO).launch { recorder.cancelAndCleanup() }
        onToast(cancelledMsg); onDismiss()
    }

    fun handleFinish() {
        if (isSaving || !started) return
        isSaving = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { recorder.stopAndGetFile() }
            if (result == null || VoiceNoteFormatter.isTooShort(result.second)) {
                runCatching { result?.first?.delete() }
                onToast(tooShortMsg); onDismiss(); return@launch
            }
            try {
                onCommitAudioFile(result.first); haptics.confirm()
            } finally {
                runCatching { result.first.delete() }; isSaving = false; onDismiss()
            }
        }
    }

    BackHandler { handleCancel(fromBackKey = true) }

    VoiceRecordingBarVisual(
        mode = mode,
        elapsedSec = elapsedSec,
        waveform = waveform,
        waveformTick = waveformTick,
        confirmCancelArmed = confirmCancelArmed,
        isSaving = isSaving,
        dockHaze = dockHaze,
        onCancelClick = { handleCancel(fromBackKey = false) },
        onFinishClick = ::handleFinish
    )
}

@Composable
private fun VoiceRecordingBarVisual(
    mode: VoiceRecordMode,
    elapsedSec: Long,
    waveform: FloatArray,
    waveformTick: IntState,
    confirmCancelArmed: Boolean,
    isSaving: Boolean,
    dockHaze: HazeState,
    onCancelClick: () -> Unit,
    onFinishClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val cinnabar = if (colors.isDark) Color(0xFFE56B62) else Color(0xFFC84237)

    val modeLabel = when (mode) {
        VoiceRecordMode.APPEND_TO_EDITOR -> sujiString(R.string.tr_voice_append_mode)
        VoiceRecordMode.STANDALONE_VAULT -> sujiString(R.string.tr_voice_vault_mode)
        VoiceRecordMode.STANDALONE_PUBLIC -> sujiString(R.string.tr_voice_quick_mode)
    }

    SujiGlassSurface(
        hazeState = dockHaze,
        shape = RoundedCornerShape(28.dp),
        enablePrism = false,
        elevation = 12.dp,
        modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            VoicePulseDot(color = cinnabar, isSaving = isSaving)

            // 模式微标 + 等宽计时器
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = if (isSaving) sujiString(R.string.tr_voice_saving) else modeLabel,
                    style = sujiTightTextStyle(fontFamily, 10.sp, 12.sp, colors.inkFaint, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = VoiceNoteFormatter.formatDuration(elapsedSec * 1000L),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.ink,
                    maxLines = 1,
                    softWrap = false
                )
            }

            VoiceWaveformCanvas(
                waveform = waveform,
                tick = waveformTick,
                accentColor = colors.accent,
                tailColor = cinnabar,
                modifier = Modifier.weight(1f).height(26.dp).padding(horizontal = 2.dp)
            )

            // 取消 / 再点取消（>3s 二次保护）
            val cancelShape = RoundedCornerShape(50)
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .clip(cancelShape)
                    .background(if (confirmCancelArmed) cinnabar.copy(alpha = 0.14f) else colors.paperWarm.copy(alpha = 0.72f))
                    .border(
                        0.75.dp,
                        if (confirmCancelArmed) cinnabar.copy(alpha = 0.6f) else colors.paperDeep.copy(alpha = 0.7f),
                        cancelShape
                    )
                    .clickable(enabled = !isSaving, onClick = onCancelClick)
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (confirmCancelArmed) sujiString(R.string.tr_voice_confirm_cancel) else sujiString(R.string.tr_voice_cancel),
                    style = sujiTightTextStyle(
                        fontFamily,
                        11.5.sp,
                        14.sp,
                        if (confirmCancelArmed) cinnabar else colors.inkSoft,
                        if (confirmCancelArmed) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    maxLines = 1,
                    softWrap = false
                )
            }

            // 完成保存主按钮
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.accent)
                    .clickable(enabled = !isSaving, onClick = onFinishClick)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        color = colors.onAccent,
                        strokeWidth = 1.8.dp,
                        modifier = Modifier.size(13.dp)
                    )
                } else {
                    Icon(Icons.Rounded.Stop, null, tint = colors.onAccent, modifier = Modifier.size(15.dp))
                }
                Text(
                    text = sujiString(R.string.tr_voice_finish),
                    style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, colors.onAccent, FontWeight.SemiBold),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun VoicePulseDot(color: Color, isSaving: Boolean) {
    val pulseState = rememberInfiniteTransition(label = "voiceDotPulse").animateFloat(
        initialValue = 0.42f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(680, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "voiceDotAlpha"
    )
    Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .graphicsLayer {
                    val pulse = pulseState.value
                    alpha = (1f - pulse) * 0.45f
                    val s = 0.85f + pulse * 0.4f
                    scaleX = s; scaleY = s
                }
                .clip(CircleShape)
                .background(color)
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .graphicsLayer { alpha = if (isSaving) 0.5f else 0.72f + pulseState.value * 0.28f }
                .clip(CircleShape)
                .background(color)
        )
    }
}

@Composable
private fun VoiceWaveformCanvas(
    waveform: FloatArray,
    tick: IntState,
    accentColor: Color,
    tailColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (tick.intValue < 0) return@Canvas
        val count = waveform.size.coerceAtLeast(1)
        val barW = (size.width / (count * 1.9f)).coerceIn(2.2.dp.toPx(), 4.dp.toPx())
        val totalGap = (size.width - barW * count).coerceAtLeast(0f)
        val gap = if (count > 1) totalGap / (count - 1) else 0f
        val radius = CornerRadius(barW / 2f, barW / 2f)
        for (i in 0 until count) {
            val frac = waveform[i].coerceIn(0.14f, 1f)
            val barH = (size.height * frac).coerceAtLeast(4.dp.toPx())
            val x = i * (barW + gap)
            val y = (size.height - barH) / 2f
            drawRoundRect(
                color = if (i >= count - 3) tailColor.copy(alpha = 0.85f) else accentColor.copy(alpha = 0.58f + frac * 0.35f),
                topLeft = Offset(x, y),
                size = Size(barW, barH),
                cornerRadius = radius
            )
        }
    }
}
