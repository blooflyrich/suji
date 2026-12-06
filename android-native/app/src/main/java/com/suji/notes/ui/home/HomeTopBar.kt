package com.suji.notes.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiTopBar
import com.suji.notes.ui.state.SyncUiState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiLogo
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 正式首页 44dp 顶栏（严格遵守 SujiTopBar + SujiIconSlot 规范，Logo 涟漪用 drawBehind 零横跳）。
 */
@Composable
fun HomeTopBar(
    inVaultView: Boolean,
    showVaultButton: Boolean,
    syncState: SyncUiState,
    isVisible: Boolean = true,
    onLogoLongPress: () -> Unit,
    onLockVault: () -> Unit,
    onToggleSyncPopover: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptic = LocalHapticFeedback.current
    var rippleTrigger by remember { mutableIntStateOf(0) }
    val ripple = remember { Animatable(1f) }

    LaunchedEffect(rippleTrigger) {
        if (rippleTrigger > 0) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, tween(420, easing = SujiTokens.EaseOut))
        }
    }

    val syncDotColor = when {
        syncState.syncing -> colors.accent
        !syncState.settings.enabled -> Color(0xFFD9942A)
        syncState.lastResult?.isError == true -> colors.danger
        syncState.trustedDevices.isNotEmpty() -> colors.accent.copy(alpha = 0.72f)
        else -> colors.inkGhost.copy(alpha = 0.65f)
    }

    val syncAlphaState = if (syncState.syncing && isVisible) {
        val transition = rememberInfiniteTransition(label = "syncBreathe")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "syncAlpha"
        )
    } else null

    SujiTopBar(
        left = {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .combinedClickable(
                        onClick = {},
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            rippleTrigger++
                            onLogoLongPress()
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .drawBehind {
                            val r = ripple.value
                            if (r < 0.99f) {
                                drawCircle(
                                    color = colors.accent.copy(alpha = (1f - r) * 0.55f),
                                    radius = size.minDimension * (0.5f + 0.55f * r),
                                    style = Stroke(width = 2.dp.toPx() * (1f - r * 0.5f))
                                )
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    SujiLogo(size = 24.dp)
                }
                Text(
                    text = sujiString(R.string.tr_about_product_name),
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = colors.ink,
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (inVaultView) {
                SujiPill(
                    text = "暗匣 · 落锁",
                    icon = Icons.Rounded.Lock,
                    height = 24.dp,
                    tinted = true,
                    onClick = onLockVault
                )
            }
        },
        right = {
            if (showVaultButton && !inVaultView) {
                SujiIconSlot(
                    icon = Icons.Rounded.Lock,
                    contentDescription = "开启私密暗匣",
                    onClick = onLogoLongPress,
                    iconSize = 16.dp
                )
            }
            Box(
                modifier = Modifier
                    .size(width = 30.dp, height = SujiTokens.TopBarIconSlotWidth)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onToggleSyncPopover),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .drawBehind {
                            val a = syncAlphaState?.value ?: 1f
                            drawCircle(color = syncDotColor.copy(alpha = syncDotColor.alpha * a))
                        }
                )
            }
            SujiIconSlot(Icons.Rounded.DeleteOutline, sujiString(R.string.tr_common_delete), onClick = onOpenTrash)
            SujiIconSlot(Icons.Rounded.Settings, sujiString(R.string.tr_main_window_settings), onClick = onOpenSettings)
            SujiIconSlot(Icons.Rounded.Info, sujiString(R.string.tr_main_window_about), onClick = onOpenAbout)
        }
    )
}

/**
 * 1:1 复刻 v3.2.0 移动端精简同步浮窗：点击外部即收起，保留对称 `[立即同步] + [设置]` 双键。
 */
@Composable
fun SyncStatusPopover(
    visible: Boolean,
    syncState: SyncUiState,
    dockHaze: HazeState,
    onDismiss: () -> Unit,
    onTriggerSync: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = LocalSujiColors.current
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)) + slideInVertically(tween(180, easing = SujiTokens.EaseOut)) { -it / 5 },
        exit = fadeOut(tween(130)) + slideOutVertically(tween(150)) { -it / 6 }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        ) {
            SujiGlassSurface(
                hazeState = dockHaze,
                shape = RoundedCornerShape(18.dp),
                enablePrism = false,
                elevation = 10.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = SujiTokens.TopBarHeight + 8.dp, start = 14.dp, end = 14.dp)
                    .widthIn(max = 340.dp)
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                SyncPopoverContent(
                    syncState = syncState,
                    onDismiss = onDismiss,
                    onTriggerSync = onTriggerSync,
                    onOpenSettings = onOpenSettings
                )
            }
        }
    }
}

@Composable
private fun SyncPopoverContent(
    syncState: SyncUiState,
    onDismiss: () -> Unit,
    onTriggerSync: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = LocalSujiColors.current
    val dotColor = when {
        syncState.syncing -> colors.accent
        !syncState.settings.enabled -> Color(0xFFD9942A)
        syncState.lastResult?.isError == true -> colors.danger
        syncState.trustedDevices.isNotEmpty() -> colors.accent
        else -> colors.inkGhost
    }
    val titleText = when {
        syncState.syncing -> sujiString(R.string.tr_sync_syncing)
        !syncState.settings.enabled -> sujiString(R.string.tr_sync_disabled)
        syncState.trustedDevices.isNotEmpty() -> "已配对 ${syncState.trustedDevices.size} 台设备"
        else -> "局域网同步待配对"
    }
    val detailText = syncState.lastResult?.describe() ?: if (syncState.settings.enabled) {
        "同一 WiFi 下后台自动静默同步，无需云端与账号。"
    } else {
        "可在设置中重新开启局域网同步。"
    }
    val timeText = remember(syncState.lastAtMillis) {
        if (syncState.lastAtMillis > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(syncState.lastAtMillis))
        } else ""
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                Text(
                    text = titleText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (timeText.isNotEmpty()) {
                Text(
                    text = timeText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = colors.inkGhost,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Text(text = detailText, fontSize = 11.5.sp, color = colors.inkFaint, lineHeight = 17.sp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val canSync = !syncState.syncing && syncState.settings.enabled
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .alpha(if (canSync) 1f else 0.45f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(colors.accent)
                    .clickable(enabled = canSync, onClick = onTriggerSync),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (syncState.syncing) sujiString(R.string.tr_sync_syncing) else sujiString(R.string.tr_sync_sync_now),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.onAccent,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .border(0.75.dp, colors.paperDeep, RoundedCornerShape(11.dp))
                    .clickable {
                        onDismiss()
                        onOpenSettings()
                    }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = sujiString(R.string.tr_main_window_settings),
                    fontSize = 12.sp,
                    color = colors.inkSoft,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}
