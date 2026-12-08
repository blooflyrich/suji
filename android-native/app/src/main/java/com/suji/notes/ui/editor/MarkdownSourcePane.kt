package com.suji.notes.ui.editor

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** 计算光标进入可见区所需的滚动目标：仅当光标越出当前可视视口（含呼吸边距）时返回新滚动像素。 */
internal fun computeCursorVisibleScrollTarget(
    cursorTop: Float,
    cursorBottom: Float,
    currentScroll: Float,
    viewportHeight: Float,
    maxScroll: Float,
    comfortMargin: Float
): Int? {
    if (viewportHeight <= 0f) return null
    val visibleBottom = currentScroll + viewportHeight
    return when {
        cursorBottom + comfortMargin > visibleBottom ->
            (cursorBottom + comfortMargin - viewportHeight).roundToInt().coerceIn(0, maxScroll.roundToInt().coerceAtLeast(0))
        cursorTop - comfortMargin < currentScroll ->
            (cursorTop - comfortMargin).roundToInt().coerceIn(0, maxScroll.roundToInt().coerceAtLeast(0))
        else -> null
    }
}

private data class CursorFollowSnapshot(
    val imeBottomPx: Int,
    val viewportHeight: Float?,
    val maxScroll: Int,
    val selection: TextRange,
    val textLength: Int,
    val layout: TextLayoutResult?,
    val pendingToEnd: Boolean
)

/**
 * Markdown 源码编辑器：
 * - 直接持有完整 `TextFieldValue` 保留中文输入法 `composition`（铁律 #9）；
 * - 通过单一 `snapshotFlow` 监听 IME/视口/选区推滚光标，组合期零 120Hz `WindowInsets.ime` 读取且绝不监听 `scrollState.value`（铁律 #7/#24）；
 * - 仅在 `composition == null` 时检测 `/` 斜杠快捷命令。
 */
@Composable
fun MarkdownSourcePane(
    value: TextFieldValue,
    fontSizeSp: Int,
    focusRequester: FocusRequester,
    focusAtEndSignal: Int,
    scrollState: ScrollState,
    onValueChange: (TextFieldValue) -> Unit,
    onSlashTriggerChange: (SlashTrigger?) -> Unit,
    onFocusChanged: (Boolean) -> Unit = {},
    horizontalPadding: Dp = SujiTokens.EditorHorizontalPadding,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val density = LocalDensity.current
    val viewportBoundsState = LocalEditorViewportBounds.current
    val imeInsets = WindowInsets.ime
    val latestValue = rememberUpdatedState(value)
    val topPadPx = with(density) { 12.dp.toPx() }
    val comfortMarginPx = with(density) { 32.dp.toPx() }
    var isFocused by remember { mutableStateOf(false) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var pendingScrollToEnd by remember { mutableStateOf(false) }

    LaunchedEffect(focusAtEndSignal) {
        if (focusAtEndSignal > 0) {
            pendingScrollToEnd = true
            runCatching { focusRequester.requestFocus() }
            runCatching { scrollState.animateScrollTo(scrollState.maxValue) }
        }
    }

    // 软键盘升起或光标位于长文中下段时，按精确光标坐标将编辑行推至 IME 工具栏上方（严禁在 snapshotFlow 中读取 scrollState.value）
    LaunchedEffect(isFocused, scrollState, imeInsets, density) {
        if (!isFocused) return@LaunchedEffect
        snapshotFlow {
            val v = latestValue.value
            CursorFollowSnapshot(
                imeBottomPx = imeInsets.getBottom(density),
                viewportHeight = viewportBoundsState.value?.height,
                maxScroll = scrollState.maxValue,
                selection = v.selection,
                textLength = v.text.length,
                layout = textLayout,
                pendingToEnd = pendingScrollToEnd
            )
        }.collect { snap ->
            if (snap.imeBottomPx <= 0) return@collect
            if (snap.pendingToEnd) {
                delay(50L)
                runCatching { scrollState.animateScrollTo(scrollState.maxValue) }
                pendingScrollToEnd = false
                return@collect
            }
            val layout = snap.layout ?: return@collect
            val vpH = snap.viewportHeight ?: return@collect
            val caret = snap.selection.end.coerceIn(0, snap.textLength)
            val rect = runCatching { layout.getCursorRect(caret) }.getOrNull() ?: return@collect
            val curScroll = scrollState.value
            val target = computeCursorVisibleScrollTarget(
                cursorTop = topPadPx + rect.top,
                cursorBottom = topPadPx + rect.bottom,
                currentScroll = curScroll.toFloat(),
                viewportHeight = vpH,
                maxScroll = snap.maxScroll.toFloat(),
                comfortMargin = comfortMarginPx
            )
            if (target != null && target != curScroll) {
                scrollState.scrollTo(target)
            }
        }
    }

    val textStyle = TextStyle(
        fontFamily = fontFamily,
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * 1.85f).sp,
        color = colors.inkSoft
    )
    val isLongDoc = value.text.length > MARKDOWN_HIGHLIGHT_MAX_CHARS
    val syntaxVisual = remember(isLongDoc, colors.ink, colors.inkFaint, colors.inkGhost, colors.accent, colors.paperWarm) {
        if (isLongDoc) VisualTransformation.None
        else MarkdownSyntaxVisualTransformation(MarkdownHighlightPalette.from(colors))
    }

    BasicTextField(
        value = value,
        onValueChange = { next ->
            onValueChange(next)
            val trigger = if (next.composition == null && next.selection.collapsed) {
                SlashCommandEngine.detectTrigger(next.text, next.selection.start)
            } else null
            onSlashTriggerChange(trigger)
        },
        onTextLayout = { textLayout = it },
        textStyle = textStyle,
        visualTransformation = syntaxVisual,
        cursorBrush = SolidColor(colors.accent),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 240.dp)
            .padding(horizontal = horizontalPadding)
            .padding(top = 12.dp, bottom = 44.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { isFocused = it.isFocused; onFocusChanged(it.isFocused) },
        decorationBox = { inner ->
            Box(modifier = Modifier.fillMaxWidth()) {
                if (value.text.isEmpty()) {
                    Text(
                        text = "${sujiString(R.string.tr_main_editor_content_placeholder)}（键入 / 可快捷插入）",
                        style = textStyle.copy(color = colors.inkGhost.copy(alpha = 0.55f))
                    )
                }
                inner()
            }
        }
    )
}
