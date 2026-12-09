package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import com.suji.notes.ui.theme.TagPigments
import com.suji.notes.ui.theme.normalizeTag
import kotlin.math.hypot

/**
 * 在编辑画布根容器监听 `PointerEventPass.Initial` 非消费触摸：
 * - 点击或拖动发生在 `tagBarBounds` 之外时同步收起标签编辑态；
 * - 轻点外部时于抬手瞬间在 `Main` 通道之前触发，既不因按下塌缩布局错位光标，又保证正文在同帧正常获焦并激活格式栏与剪贴板贴图；
 * - 拖动超过 `touchSlop` 时立即触发收回。
 */
internal fun Modifier.dismissTagEditingOnOutsideTouchOrDrag(
    enabled: Boolean,
    readCanvasRootOffset: () -> Offset,
    readTagBarBoundsInRoot: () -> Rect?,
    onDismiss: () -> Unit
): Modifier = pointerInput(enabled) {
    if (!enabled) return@pointerInput
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val rootDown = readCanvasRootOffset() + down.position
        val bounds = readTagBarBoundsInRoot()
        if (bounds != null && bounds.contains(rootDown)) return@awaitEachGesture
        var dismissed = false
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            val active = ev.changes.firstOrNull { it.id == down.id } ?: break
            if (!active.pressed) {
                if (!dismissed) onDismiss()
                break
            }
            val dist = hypot((active.position.x - down.position.x).toDouble(), (active.position.y - down.position.y).toDouble())
            if (!dismissed && dist >= slop) {
                dismissed = true
                onDismiss()
            }
        }
    }
}

/**
 * 1:1 复刻 `NoteTagBar.tsx` 极简东方印签条：
 * - 点击印签跳转筛选、点 × 立即移除；
 * - 点 `+ 添加印签` 展开内联 `#` 输入 + 历史/新手联想面板；
 * - 选完印签或左滑锁定首帧（`dismissSignal`）自动收起浮层并失焦。
 */
@Composable
fun NoteTagBar(
    tags: List<String>,
    allTagStats: List<Pair<String, Int>>,
    editing: Boolean,
    dismissSignal: Int,
    onChangeTags: (List<String>) -> Unit,
    onClickTag: (String) -> Unit,
    onEditingChange: (Boolean) -> Unit,
    onTagBarBoundsChanged: (Rect) -> Unit = {},
    pureReadingMode: Boolean = false
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }

    var draft by remember { mutableStateOf("") }
    var hasFocusedInput by remember { mutableStateOf(false) }

    LaunchedEffect(dismissSignal) {
        if (dismissSignal > 0 && editing) {
            draft = ""
            hasFocusedInput = false
            onEditingChange(false)
        }
    }

    LaunchedEffect(editing) {
        if (editing) {
            hasFocusedInput = false
            runCatching { inputFocus.requestFocus() }
        } else {
            draft = ""
            hasFocusedInput = false
        }
    }

    val currentLower = remember(tags) { tags.map { normalizeTag(it).lowercase() }.toSet() }
    val cleanDraft = remember(draft) { normalizeTag(draft) }
    val suggestions = remember(allTagStats, currentLower, cleanDraft) {
        buildTagSuggestions(allTagStats, currentLower, cleanDraft)
    }

    fun commitTag(raw: String) {
        val clean = normalizeTag(raw)
        if (clean.isNotEmpty() && !currentLower.contains(clean.lowercase())) {
            onChangeTags(tags + clean)
        }
        draft = ""
        hasFocusedInput = false
        onEditingChange(false)
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.onGloballyPositioned { coords ->
            val p = coords.positionInRoot()
            onTagBarBoundsChanged(Rect(p.x, p.y, p.x + coords.size.width, p.y + coords.size.height))
        }
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            tags.forEach { tag ->
                RemovableEditorTagPill(
                    tag = tag,
                    removable = !pureReadingMode,
                    onClickTag = { onClickTag(tag) },
                    onRemove = { onChangeTags(tags.filterNot { it.equals(tag, ignoreCase = true) }) }
                )
            }
            if (editing) {
                Row(
                    modifier = Modifier
                        .height(25.dp)
                        .widthIn(min = 128.dp, max = 186.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.paperWarm)
                        .border(0.8.dp, colors.accent.copy(alpha = 0.50f), RoundedCornerShape(50))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("#", style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 11.sp, colors.accent))
                    SujiSingleLineInput(
                        value = draft,
                        onValueChange = { value ->
                            if (value.endsWith(",") || value.endsWith("，")) commitTag(value.dropLast(1))
                            else draft = value
                        },
                        placeholder = "标签（A/B 建层级）",
                        fontSize = 11.sp,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (cleanDraft.isNotEmpty()) commitTag(cleanDraft)
                            else {
                                draft = ""
                                hasFocusedInput = false
                                onEditingChange(false)
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                            }
                        }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(inputFocus)
                            .onFocusChanged { st ->
                                if (st.isFocused) hasFocusedInput = true
                                else if (hasFocusedInput && editing) onEditingChange(false)
                            }
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭标签输入",
                        tint = colors.inkGhost,
                        modifier = Modifier.size(13.dp).clickable {
                            draft = ""
                            hasFocusedInput = false
                            onEditingChange(false)
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                        }
                    )
                }
            } else if (!pureReadingMode) {
                Row(
                    modifier = Modifier
                        .height(24.dp)
                        .clip(RoundedCornerShape(50))
                        .border(0.75.dp, colors.paperDeep.copy(alpha = 0.85f), RoundedCornerShape(50))
                        .clickable { onEditingChange(true) }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text("+", style = sujiTightTextStyle(FontFamily.Monospace, 11.5.sp, 11.5.sp, colors.inkGhost))
                    Text(
                        text = if (tags.isEmpty()) "添加印签" else "标签",
                        style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, colors.inkGhost),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = editing && suggestions.isNotEmpty(),
            enter = fadeIn(tween(120)) + slideInVertically(tween(150, easing = SujiTokens.EaseOut)) { -it / 5 },
            exit = fadeOut(tween(100)) + slideOutVertically(tween(110)) { -it / 6 }
        ) {
            SujiGlassSurface(
                hazeState = null,
                shape = RoundedCornerShape(14.dp),
                enablePrism = false,
                elevation = 8.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 188.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    suggestions.forEach { sug -> TagSuggestionRow(item = sug, onPick = { commitTag(sug.tag) }) }
                }
            }
        }
    }
}

@Composable
private fun RemovableEditorTagPill(
    tag: String,
    removable: Boolean = true,
    onClickTag: () -> Unit,
    onRemove: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val pigment = TagPigments.forTag(tag).color(colors.isDark)
    val shape = RoundedCornerShape(50)

    Row(
        modifier = Modifier
            .height(24.dp)
            .clip(shape)
            .background(pigment.copy(alpha = if (colors.isDark) 0.17f else 0.11f))
            .border(0.7.dp, pigment.copy(alpha = if (colors.isDark) 0.34f else 0.25f), shape)
            .padding(start = 8.dp, end = if (removable) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.clickable(onClick = onClickTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(Modifier.size(4.5.dp).clip(CircleShape).background(pigment))
            Text(
                text = tag,
                style = sujiTightTextStyle(fontFamily, 11.sp, 13.sp, pigment, FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 136.dp)
            )
        }
        if (removable) {
            Box(
                modifier = Modifier.size(16.dp).clip(CircleShape).clickable(onClick = onRemove),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Close, "移除标签 $tag", tint = pigment.copy(alpha = 0.78f), modifier = Modifier.size(10.dp))
            }
        }
    }
}

private data class TagSuggestion(
    val tag: String,
    val count: Int? = null,
    val isNew: Boolean = false,
    val isStarter: Boolean = false
)

private fun buildTagSuggestions(
    allStats: List<Pair<String, Int>>,
    currentLower: Set<String>,
    cleanDraft: String
): List<TagSuggestion> {
    val q = cleanDraft.lowercase()
    val fromNotebook = allStats
        .filter { !currentLower.contains(it.first.lowercase()) }
        .filter { q.isEmpty() || it.first.lowercase().contains(q) }
        .take(8)
        .map { TagSuggestion(tag = it.first, count = it.second) }

    val exactExists = cleanDraft.isNotEmpty() &&
        (currentLower.contains(q) || fromNotebook.any { it.tag.equals(cleanDraft, ignoreCase = true) })

    val result = mutableListOf<TagSuggestion>()
    if (cleanDraft.isNotEmpty() && !exactExists) result.add(TagSuggestion(tag = cleanDraft, isNew = true))
    result.addAll(fromNotebook)

    if (q.isEmpty() && result.size < 4) {
        val used = currentLower + result.map { it.tag.lowercase() }
        for (starter in TagPigments.STARTER_SUGGESTIONS) {
            if (used.contains(starter.lowercase())) continue
            result.add(TagSuggestion(tag = starter, isStarter = true))
            if (result.size >= 6) break
        }
    }
    return result
}

@Composable
private fun TagSuggestionRow(item: TagSuggestion, onPick: () -> Unit) {
    val colors = LocalSujiColors.current
    val pigment = TagPigments.forTag(item.tag).color(colors.isDark)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onPick)
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(pigment))
        Text(
            text = if (item.isNew) "创建 #${item.tag}" else "#${item.tag}",
            fontSize = 12.sp,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        val badge = when {
            item.isNew -> "新建"
            item.isStarter -> "推荐"
            item.count != null -> "${item.count}"
            else -> ""
        }
        if (badge.isNotEmpty()) {
            Text(
                text = badge,
                style = sujiTightTextStyle(
                    FontFamily.Monospace, 10.sp, 11.sp,
                    if (item.isNew) colors.accent else colors.inkGhost
                ),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
