package com.suji.notes.ui.vault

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.suji.notes.R
import com.suji.notes.core.VaultPinHasher
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.VaultDialogMode
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

private enum class PinSetupStage { VERIFY_OLD, ENTER_NEW, CONFIRM_NEW }

/**
 * 1:1 复刻 v3.2.2 `VaultLockModal.tsx`：
 * 支持生物识别（指纹/面容）自动唤起 + 本地 4–6 位加盐 SHA-256 PIN 码兜底。
 */
@Composable
fun VaultLockDialog(
    mode: VaultDialogMode,
    storedPinHash: String,
    contextHint: String?,
    onUnlockSuccess: () -> Unit,
    onSavePinHash: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val activity = remember(context) { VaultBiometricAuth.findFragmentActivity(context) }
    val biometricReady = remember(context, activity) { activity != null && VaultBiometricAuth.isAvailable(context) }

    var stage by remember(mode, storedPinHash) {
        mutableStateOf(
            if (mode == VaultDialogMode.CHANGE_PIN && storedPinHash.isNotBlank()) PinSetupStage.VERIFY_OLD
            else PinSetupStage.ENTER_NEW
        )
    }
    var digits by remember(mode) { mutableStateOf("") }
    var firstPin by remember(mode) { mutableStateOf("") }
    var errorMsg by remember(mode) { mutableStateOf<String?>(null) }

    fun launchBiometric() {
        val act = activity ?: return
        errorMsg = null
        VaultBiometricAuth.authenticate(
            activity = act,
            onSuccess = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onUnlockSuccess()
            },
            onFallbackPin = {},
            onError = { msg -> errorMsg = msg }
        )
    }

    LaunchedEffect(mode, biometricReady) {
        if (mode == VaultDialogMode.UNLOCK && biometricReady) launchBiometric()
    }

    fun submitPin() {
        if (!VaultPinHasher.isValidPin(digits)) {
            errorMsg = "请输入 4–6 位数字 PIN 码"
            return
        }
        errorMsg = null
        when (mode) {
            VaultDialogMode.UNLOCK -> {
                if (VaultPinHasher.verifyPin(digits, storedPinHash)) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onUnlockSuccess()
                } else {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    digits = ""
                    errorMsg = "PIN 码不正确，请重试"
                }
            }
            VaultDialogMode.SET_PIN, VaultDialogMode.CHANGE_PIN -> when (stage) {
                PinSetupStage.VERIFY_OLD -> if (VaultPinHasher.verifyPin(digits, storedPinHash)) {
                    digits = ""; stage = PinSetupStage.ENTER_NEW
                } else {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    digits = ""; errorMsg = "原 PIN 码不正确"
                }
                PinSetupStage.ENTER_NEW -> { firstPin = digits; digits = ""; stage = PinSetupStage.CONFIRM_NEW }
                PinSetupStage.CONFIRM_NEW -> if (digits != firstPin) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    digits = ""; firstPin = ""; stage = PinSetupStage.ENTER_NEW
                    errorMsg = "两次输入的 PIN 码不一致，请重新设置"
                } else {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSavePinHash(VaultPinHasher.hashPin(digits))
                }
            }
        }
    }

    val (titleText, subtitleText) = resolveVaultPromptCopy(mode, stage, contextHint, biometricReady)

    Dialog(onDismissRequest = onDismiss) {
        VaultLockCardBody(
            title = titleText,
            subtitle = subtitleText,
            digitCount = digits.length,
            errorMsg = errorMsg,
            showBiometricKey = biometricReady && mode == VaultDialogMode.UNLOCK,
            onDigit = { d -> if (digits.length < 6) { errorMsg = null; digits += d } },
            onBackspace = { if (digits.isNotEmpty()) { errorMsg = null; digits = digits.dropLast(1) } },
            onBiometric = ::launchBiometric,
            onCancel = onDismiss,
            onSubmit = ::submitPin
        )
    }
}

private fun resolveVaultPromptCopy(
    mode: VaultDialogMode,
    stage: PinSetupStage,
    contextHint: String?,
    biometricReady: Boolean
): Pair<String, String> {
    val title = when {
        mode == VaultDialogMode.UNLOCK -> "开启素记暗匣"
        stage == PinSetupStage.VERIFY_OLD -> "验证原 PIN 码"
        stage == PinSetupStage.CONFIRM_NEW -> "再次确认新 PIN 码"
        mode == VaultDialogMode.CHANGE_PIN -> "设置新暗匣 PIN 码"
        else -> "首次设置暗匣 PIN 码"
    }
    val subtitle = when {
        !contextHint.isNullOrBlank() && mode == VaultDialogMode.SET_PIN && stage == PinSetupStage.ENTER_NEW -> contextHint
        mode == VaultDialogMode.UNLOCK -> if (biometricReady) "输入 4–6 位 PIN 码，或点击左下指纹图标" else "请输入 4–6 位暗匣独立 PIN 码"
        stage == PinSetupStage.VERIFY_OLD -> "请先输入当前使用的暗匣 PIN 码"
        stage == PinSetupStage.CONFIRM_NEW -> "请再次输入刚才设置的 PIN 码以确认"
        biometricReady -> "设置 4–6 位兜底 PIN 码后，日常支持指纹 / 面容一键开启"
        else -> "设置 4–6 位数字 PIN 码（仅保存在本机，用于解锁私密暗匣）"
    }
    return title to subtitle
}

@Composable
private fun VaultLockCardBody(
    title: String,
    subtitle: String,
    digitCount: Int,
    errorMsg: String?,
    showBiometricKey: Boolean,
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    onBiometric: () -> Unit,
    onCancel: () -> Unit,
    onSubmit: () -> Unit
) {
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier = Modifier
            .widthIn(max = 326.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(colors.paper)
            .border(0.85.dp, colors.paperDeep.copy(alpha = 0.80f), shape)
            .padding(horizontal = 20.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(colors.accentMist)
                .border(0.8.dp, colors.accent.copy(alpha = 0.30f), RoundedCornerShape(15.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Lock, null, tint = colors.accent, modifier = Modifier.size(21.dp))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
            Text(subtitle, fontSize = 11.5.sp, color = colors.inkFaint, textAlign = TextAlign.Center, lineHeight = 17.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
            repeat(6) { idx ->
                val filled = idx < digitCount
                val optional = idx >= 4
                Box(
                    modifier = Modifier
                        .size(if (filled) 12.dp else if (optional) 9.dp else 11.dp)
                        .clip(CircleShape)
                        .background(if (filled) colors.accent else colors.paperWarm)
                        .border(1.dp, when { filled -> colors.accent; optional -> colors.paperDeep; else -> colors.accent.copy(alpha = 0.45f) }, CircleShape)
                )
            }
        }
        Text(
            text = errorMsg ?: if (digitCount >= 4) "已输入 $digitCount 位，点击确认即可" else "支持 4 至 6 位数字",
            style = sujiTightTextStyle(LocalSujiFontFamily.current, 11.sp, 14.sp, if (errorMsg != null) colors.danger else colors.inkGhost),
            textAlign = TextAlign.Center
        )
        PinKeypadGrid(showBiometricKey, onDigit, onBackspace, onBiometric)
        Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f).height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.paperWarm)
                    .border(0.7.dp, colors.paperDeep, RoundedCornerShape(12.dp))
                    .clickable(onClick = onCancel),
                contentAlignment = Alignment.Center
            ) {
                Text(sujiString(R.string.tr_common_cancel), fontSize = 13.sp, color = colors.inkSoft)
            }
            val canSubmit = digitCount >= 4
            Box(
                modifier = Modifier
                    .weight(1f).height(38.dp)
                    .alpha(if (canSubmit) 1f else 0.42f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.accent)
                    .clickable(enabled = canSubmit, onClick = onSubmit),
                contentAlignment = Alignment.Center
            ) {
                Text("确认", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onAccent)
            }
        }
    }
}

@Composable
private fun PinKeypadGrid(
    showBiometricKey: Boolean,
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    onBiometric: () -> Unit
) {
    val colors = LocalSujiColors.current
    val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("bio", "0", "del"))
    Column(modifier = Modifier.widthIn(max = 240.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        rows.forEach { row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { key ->
                    when (key) {
                        "bio" -> if (showBiometricKey) {
                            Box(
                                modifier = Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(13.dp)).background(colors.accentMist.copy(alpha = 0.85f)).clickable(role = Role.Button, onClick = onBiometric),
                                contentAlignment = Alignment.Center
                            ) { Icon(Icons.Rounded.Fingerprint, "生物识别", tint = colors.accent, modifier = Modifier.size(22.dp)) }
                        } else Spacer(Modifier.weight(1f).height(44.dp))
                        "del" -> Box(
                            modifier = Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(13.dp)).background(colors.paperWarm.copy(alpha = 0.72f)).clickable(role = Role.Button, onClick = onBackspace),
                            contentAlignment = Alignment.Center
                        ) { Icon(Icons.AutoMirrored.Rounded.Backspace, "删除", tint = colors.inkSoft, modifier = Modifier.size(18.dp)) }
                        else -> Box(
                            modifier = Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(13.dp)).background(colors.cardSurface).border(0.65.dp, colors.paperDeep.copy(alpha = 0.65f), RoundedCornerShape(13.dp)).clickable(role = Role.Button) { onDigit(key) },
                            contentAlignment = Alignment.Center
                        ) { Text(key, fontSize = 18.sp, fontWeight = FontWeight.Medium, color = colors.ink) }
                    }
                }
            }
        }
    }
}
