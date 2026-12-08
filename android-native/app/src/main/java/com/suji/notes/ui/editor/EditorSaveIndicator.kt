package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.delay

/**
 * 编辑页顶栏静默保存状态指示器：
 * - `SAVED` 仅在刚完成保存后温和显现 `✓ 已保存` 1.2s 即 `fadeOut(320ms)` 退隐；
 * - 仅在 `DIRTY`（琥珀微点）、`SAVING`（竹青轻呼吸点）、`ERROR`（朱砂红可点击重试）时静默浮现。
 */
@Composable
internal fun EditorSaveIndicator(
    saveState: EditorSaveState,
    onRetrySave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    var prevState by remember { mutableStateOf(saveState) }
    var showSavedAck by remember { mutableStateOf(false) }
    var lastShownState by remember { mutableStateOf(saveState) }

    LaunchedEffect(saveState) {
        if (saveState == EditorSaveState.SAVED && prevState != EditorSaveState.SAVED) {
            prevState = saveState
            lastShownState = EditorSaveState.SAVED
            showSavedAck = true
            delay(1200L)
            showSavedAck = false
        } else {
            prevState = saveState
            if (saveState != EditorSaveState.SAVED) {
                lastShownState = saveState
                showSavedAck = false
            }
        }
    }

    val visible = saveState != EditorSaveState.SAVED || showSavedAck
    val displayState = if (saveState != EditorSaveState.SAVED) saveState else lastShownState
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(320, easing = SujiTokens.EaseOut)),
        modifier = modifier
    ) {
        val label = when (displayState) {
            EditorSaveState.SAVED -> sujiString(R.string.tr_main_status_bar_save_state_saved)
            EditorSaveState.DIRTY -> sujiString(R.string.tr_main_status_bar_save_state_dirty)
            EditorSaveState.SAVING -> sujiString(R.string.tr_main_status_bar_save_state_saving)
            EditorSaveState.ERROR -> sujiString(R.string.tr_main_status_bar_save_state_error)
        }
        val textColor = when (displayState) {
            EditorSaveState.ERROR -> colors.danger
            EditorSaveState.DIRTY -> Color(0xFFD99B26)
            else -> colors.inkGhost
        }
        val clickMod = if (displayState == EditorSaveState.ERROR) {
            Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onRetrySave).padding(horizontal = 4.dp, vertical = 2.dp)
        } else Modifier
        Row(
            modifier = clickMod,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            when (displayState) {
                EditorSaveState.SAVED -> Icon(Icons.Rounded.Check, null, tint = colors.accent.copy(alpha = 0.78f), modifier = Modifier.size(11.dp))
                EditorSaveState.SAVING -> BreathingSaveDot(colors.accent)
                EditorSaveState.DIRTY -> Box(Modifier.size(5.5.dp).clip(CircleShape).background(Color(0xFFD99B26)))
                EditorSaveState.ERROR -> Box(Modifier.size(5.5.dp).clip(CircleShape).background(colors.danger))
            }
            Text(
                text = label,
                style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 13.sp, textColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun BreathingSaveDot(color: Color) {
    val pulse by rememberInfiniteTransition(label = "savingDot").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "savingDotAlpha"
    )
    Box(Modifier.size(5.5.dp).alpha(pulse).clip(CircleShape).background(color))
}
