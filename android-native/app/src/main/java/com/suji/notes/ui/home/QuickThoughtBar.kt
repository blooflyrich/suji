package com.suji.notes.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState

/**
 * 首页长按 `+` 呼出的大拇指闪念速记条（flomo 克制版）：
 * - 完整保留 `TextFieldValue` 防止吞掉中文 IME `composition`（铁律 #9）；
 * - 键盘上方 `navigationBars.union(ime)` 帧同步贴合，支持快捷 `#` 按钮与单行发送直存落盘；
 * - 暗匣态带锁图标提示且走先锁后写流程。
 */
@Composable
internal fun QuickThoughtBar(
    visible: Boolean,
    inVaultView: Boolean,
    dockHaze: HazeState,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var fieldValue by remember { mutableStateOf(TextFieldValue("")) }

    LaunchedEffect(visible) {
        if (visible) {
            fieldValue = TextFieldValue("")
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        } else {
            fieldValue = TextFieldValue("")
        }
    }

    fun dismissBar() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onDismiss()
    }

    fun submitThought() {
        val raw = fieldValue.text
        if (raw.isBlank()) return
        haptics.confirm()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onSubmit(raw)
    }

    fun insertHashTagPrefix() {
        haptics.tick()
        val text = fieldValue.text
        val start = fieldValue.selection.min.coerceIn(0, text.length)
        val end = fieldValue.selection.max.coerceIn(0, text.length)
        val needSpace = start > 0 && !text[start - 1].isWhitespace() && text[start - 1] != '#' && text[start - 1] != '＃'
        val insert = if (needSpace) " #" else "#"
        val nextText = buildString(text.length + insert.length) {
            append(text, 0, start)
            append(insert)
            append(text, end, text.length)
        }
        val nextCursor = start + insert.length
        fieldValue = TextFieldValue(text = nextText, selection = TextRange(nextCursor))
    }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120))
        ) {
            val closeLabel = sujiString(R.string.tr_quick_thought_close)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (colors.isDark) 0.24f else 0.08f))
                    .semantics { contentDescription = closeLabel }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = ::dismissBar
                    )
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(140)) + slideInVertically(tween(170, easing = SujiTokens.EaseOut)) { it / 3 },
            exit = fadeOut(tween(110)) + slideOutVertically(tween(120)) { it / 4 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = SujiTokens.DockHorizontalMargin, vertical = SujiTokens.DockBottomMargin)
        ) {
            val placeholder = sujiString(
                if (inVaultView) R.string.tr_quick_thought_vault_placeholder else R.string.tr_quick_thought_placeholder
            )
            val canSend = fieldValue.text.isNotBlank()
            val inputStyle = TextStyle(
                fontFamily = fontFamily,
                fontSize = 14.sp,
                lineHeight = 19.sp,
                color = colors.ink,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)
            )

            SujiGlassSurface(
                hazeState = dockHaze,
                shape = RoundedCornerShape(24.dp),
                enablePrism = false,
                elevation = 10.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = SujiTokens.DockHeight)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (inVaultView) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    val tagDesc = sujiString(R.string.tr_quick_thought_insert_tag)
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(colors.accentMist.copy(alpha = 0.72f))
                            .border(0.6.dp, colors.accent.copy(alpha = 0.22f), CircleShape)
                            .clickable(role = Role.Button, onClickLabel = tagDesc, onClick = ::insertHashTagPrefix),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "#",
                            style = sujiTightTextStyle(FontFamily.Monospace, 13.5.sp, 13.5.sp, colors.accent, FontWeight.SemiBold)
                        )
                    }
                    BasicTextField(
                        value = fieldValue,
                        onValueChange = { fieldValue = it },
                        maxLines = 3,
                        textStyle = inputStyle,
                        cursorBrush = SolidColor(colors.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submitThought() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester),
                        decorationBox = { inner ->
                            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                                if (fieldValue.text.isEmpty()) {
                                    Text(
                                        text = placeholder,
                                        style = inputStyle.copy(color = colors.inkGhost),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                inner()
                            }
                        }
                    )
                    val sendDesc = sujiString(R.string.tr_quick_thought_send)
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (canSend) colors.accent else colors.paperDeep.copy(alpha = 0.55f))
                            .clickable(enabled = canSend, role = Role.Button, onClickLabel = sendDesc, onClick = ::submitThought),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowUpward,
                            contentDescription = sendDesc,
                            tint = if (canSend) colors.onAccent else colors.inkGhost,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
