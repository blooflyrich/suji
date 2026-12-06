package com.suji.notes.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 底部真磨砂液态玻璃印签抽屉（120Hz 零重模糊 + 零重组 + 零闪回架构）：
 * 1. `hazeEffect(dockHaze)` 放在**绝对静止**的背景层（`0.35x` 降采样、0 噪点着色器），从不平移也不改尺寸，
 *    仅在 Draw 阶段用预分配 `Path` 裁切圆角顶缘，彻底消灭 Haze 1.5.2 移动重模糊掉帧与底缘闪白；
 * 2. 抽屉内容作为独立兄弟层仅做纯 GPU `graphicsLayer { translationY = renderY.floatValue }`；
 * 3. 全程仅用单一 `MutableFloatState(renderY)` 驱动渲染，取消 `dragging` 组合期布尔切换，起拖/松手 0 次重组。
 */
@Composable
fun TagDrawerSheet(
    visible: Boolean,
    stats: List<Pair<String, Int>>,
    pinnedTags: List<String>,
    selectedTags: Set<String>,
    multiSelect: Boolean,
    matchedNoteCount: Int,
    dockHaze: HazeState,
    onDismiss: () -> Unit,
    onToggleTag: (String) -> Unit,
    onClearTags: () -> Unit,
    onToggleMultiSelect: () -> Unit,
    onTogglePinTag: (String) -> Unit,
    onMovePinnedTag: (String, Int) -> Unit,
    onOpenTagActions: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val onDismissState by rememberUpdatedState(onDismiss)

    var mounted by remember { mutableStateOf(false) }
    var manageMode by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(TagSortMode.FREQUENCY) }
    val scrollState = rememberScrollState()

    val offsetAnim = remember { Animatable(2400f) }
    val renderY = remember { mutableFloatStateOf(2400f) }
    val animJobRef = remember { arrayOfNulls<Job>(1) }
    val imeOpenRef = remember { booleanArrayOf(false) }

    fun clearImeIfOpen() {
        if (imeOpenRef[0]) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    fun requestClose() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onDismissState()
    }

    if (visible) BackHandler(onBack = ::requestClose)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val sheetHeight = (maxHeight * 0.84f).coerceIn(420.dp, 760.dp)
        val sheetHeightPx = with(density) { sheetHeight.toPx() }.coerceAtLeast(1f)
        val halfY = (sheetHeightPx * 0.36f).coerceAtLeast(1f)
        val halfPeekDp = with(density) { halfY.toDp() }
        val handleZonePx = with(density) { 118.dp.toPx() }
        val touchSlopPx = with(density) { 8.dp.toPx() }
        val dismissDropPx = with(density) { 78.dp.toPx() }
        val flingDownVel = with(density) { 0.42.dp.toPx() }
        val flingUpVel = with(density) { 0.35.dp.toPx() }

        LaunchedEffect(visible, sheetHeightPx) {
            animJobRef[0]?.cancel()
            animJobRef[0] = null
            if (visible) {
                if (!mounted) {
                    manageMode = false; searchQuery = ""
                    renderY.floatValue = sheetHeightPx
                    offsetAnim.snapTo(sheetHeightPx)
                    mounted = true
                }
                offsetAnim.snapTo(renderY.floatValue.coerceIn(0f, sheetHeightPx))
                offsetAnim.animateTo(halfY, spring(dampingRatio = 0.90f, stiffness = 460f)) {
                    renderY.floatValue = value
                }
            } else if (mounted) {
                clearImeIfOpen()
                val cur = renderY.floatValue.coerceIn(0f, sheetHeightPx)
                if (cur < sheetHeightPx - 1f) {
                    offsetAnim.snapTo(cur)
                    offsetAnim.animateTo(sheetHeightPx, tween(185, easing = SujiTokens.EaseSilky)) {
                        renderY.floatValue = value
                    }
                }
                renderY.floatValue = sheetHeightPx
                mounted = false
            }
        }

        if (!mounted && !visible) return@BoxWithConstraints

        val imeInsets = WindowInsets.ime
        val imeVisible by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
        imeOpenRef[0] = imeVisible
        LaunchedEffect(scrollState) {
            snapshotFlow { scrollState.isScrollInProgress }
                .distinctUntilChanged()
                .collect { if (it) clearImeIfOpen() }
        }

        val maxDim = if (colors.isDark) 0.40f else 0.20f
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val progress = (1f - renderY.floatValue / sheetHeightPx).coerceIn(0f, 1f)
                    if (progress > 0.002f) drawRect(Color.Black.copy(alpha = maxDim * progress))
                }
                .tagDrawerRootGesture(
                    screenHeightPx = screenHeightPx,
                    sheetHeightPx = sheetHeightPx,
                    halfY = halfY,
                    handleZonePx = handleZonePx,
                    touchSlopPx = touchSlopPx,
                    dismissDropPx = dismissDropPx,
                    flingDownVel = flingDownVel,
                    flingUpVel = flingUpVel,
                    scrollState = scrollState,
                    renderY = renderY,
                    onBackdropTap = ::requestClose,
                    onDragStart = {
                        animJobRef[0]?.cancel()
                        animJobRef[0] = null
                        clearImeIfOpen()
                    },
                    onDragEnd = { releaseY, shouldDismiss, shouldExpand ->
                        animJobRef[0]?.cancel()
                        animJobRef[0] = scope.launch {
                            offsetAnim.snapTo(releaseY)
                            when {
                                shouldDismiss -> {
                                    clearImeIfOpen()
                                    offsetAnim.animateTo(sheetHeightPx, tween(175, easing = SujiTokens.EaseSilky)) {
                                        renderY.floatValue = value
                                    }
                                    renderY.floatValue = sheetHeightPx
                                    onDismissState()
                                }
                                shouldExpand -> offsetAnim.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 460f)) {
                                    renderY.floatValue = value
                                }
                                else -> offsetAnim.animateTo(halfY, spring(dampingRatio = 0.90f, stiffness = 460f)) {
                                    renderY.floatValue = value
                                }
                            }
                        }
                    }
                )
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .imePadding()
                    .height(sheetHeight)
                    .clipToBounds()
            ) {
                // 层 1：绝对静止的 0.35x 降采样真磨砂玻璃层（拖动全程 0 重模糊 0 闪白）
                TagDrawerGlassBackdrop(dockHaze = dockHaze, renderY = renderY, modifier = Modifier.fillMaxSize())

                // 层 2：纯 GPU 单轴平移内容层（无 hazeEffect，120Hz 零卡顿零重组）
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { translationY = renderY.floatValue.coerceIn(0f, sheetHeightPx) }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Box(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
                            Box(modifier = Modifier.width(38.dp).height(4.dp).clip(CircleShape).background(colors.inkGhost.copy(alpha = 0.48f)))
                        }
                        TagDrawerHeader(stats.size, multiSelect, manageMode, onToggleMultiSelect, { manageMode = !manageMode }, ::requestClose)
                        TagDrawerSearchAndSort(searchQuery, sortMode, { searchQuery = it }, { sortMode = it })
                        if (selectedTags.isNotEmpty() || multiSelect) {
                            TagDrawerSelectedBar(selectedTags.size, matchedNoteCount, onClearTags, ::requestClose)
                        }
                        TagDrawerBodyContent(
                            stats = stats,
                            pinnedTags = pinnedTags,
                            selectedTags = selectedTags,
                            searchQuery = searchQuery,
                            sortMode = sortMode,
                            manageMode = manageMode,
                            multiSelect = multiSelect,
                            scrollState = scrollState,
                            bottomExtraSpace = halfPeekDp + 24.dp,
                            onToggleTag = onToggleTag,
                            onDismissAfterSelect = ::requestClose,
                            onMovePinned = onMovePinnedTag,
                            onUnpin = onTogglePinTag,
                            onOpenTagActions = onOpenTagActions,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalHazeApi::class)
@Composable
private fun TagDrawerGlassBackdrop(dockHaze: HazeState, renderY: MutableFloatState, modifier: Modifier = Modifier) {
    val colors = LocalSujiColors.current
    val glassTint = if (colors.isDark) colors.paperWarm.copy(alpha = 0.46f) else colors.cloud.copy(alpha = 0.44f)
    val rimTop = if (colors.isDark) Color.White.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.92f)
    val rimBottom = if (colors.isDark) Color.White.copy(alpha = 0.06f) else colors.paperDeep.copy(alpha = 0.34f)
    val sheenTop = Color.White.copy(alpha = if (colors.isDark) 0.08f else 0.20f)
    val clipPath = remember { Path() }
    val hazeStyle = remember(colors.paper, glassTint) {
        HazeStyle(
            backgroundColor = colors.paper,
            tint = HazeTint(glassTint),
            blurRadius = 20.dp,
            noiseFactor = 0f
        )
    }

    Box(
        modifier = modifier.drawWithCache {
            val r = 24.dp.toPx()
            val cr = CornerRadius(r, r)
            val maxSheenH = 110.dp.toPx()
            val sheenBrush = Brush.verticalGradient(0f to sheenTop, 1f to Color.Transparent, startY = 0f, endY = maxSheenH)
            val rimBrush = Brush.verticalGradient(0f to rimTop, 1f to rimBottom, startY = 0f, endY = size.height.coerceAtLeast(1f))
            val rimStroke = Stroke(width = 0.9.dp.toPx())
            onDrawWithContent {
                val top = renderY.floatValue.coerceIn(0f, size.height)
                if (top >= size.height - 1f) return@onDrawWithContent
                clipPath.rewind()
                clipPath.addRoundRect(
                    RoundRect(left = 0f, top = top, right = size.width, bottom = size.height + r, topLeftCornerRadius = cr, topRightCornerRadius = cr)
                )
                clipPath(clipPath) {
                    this@onDrawWithContent.drawContent()
                    val sheenH = ((size.height - top) * 0.22f).coerceAtMost(maxSheenH)
                    if (sheenH > 1f) {
                        translate(top = top) {
                            drawRect(brush = sheenBrush, topLeft = Offset.Zero, size = Size(size.width, sheenH))
                        }
                    }
                }
                drawPath(path = clipPath, brush = rimBrush, style = rimStroke)
            }
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .hazeEffect(state = dockHaze) {
                    style = hazeStyle
                    inputScale = HazeInputScale.Fixed(0.35f)
                }
        )
    }
}

private fun Modifier.tagDrawerRootGesture(
    screenHeightPx: Float,
    sheetHeightPx: Float,
    halfY: Float,
    handleZonePx: Float,
    touchSlopPx: Float,
    dismissDropPx: Float,
    flingDownVel: Float,
    flingUpVel: Float,
    scrollState: ScrollState,
    renderY: MutableFloatState,
    onBackdropTap: () -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: (releaseY: Float, shouldDismiss: Boolean, shouldExpand: Boolean) -> Unit
): Modifier = pointerInput(screenHeightPx, sheetHeightPx, halfY) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startOffsetY = renderY.floatValue.coerceIn(0f, sheetHeightPx)
        val sheetTopInScreen = (screenHeightPx - sheetHeightPx) + startOffsetY
        val startX = down.position.x
        val startY = down.position.y

        if (startY < sheetTopInScreen) {
            down.consume()
            var moved = false
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Main)
                val active = ev.changes.firstOrNull { it.pressed }
                ev.changes.forEach { it.consume() }
                if (active == null) {
                    if (!moved) onBackdropTap()
                    break
                }
                if (abs(active.position.x - startX) > touchSlopPx * 2f || abs(active.position.y - startY) > touchSlopPx * 2f) {
                    moved = true
                }
            }
            return@awaitEachGesture
        }

        val inTopDragZone = startY <= sheetTopInScreen + handleZonePx
        var lastY = startY
        var locked = 0
        val startTime = System.currentTimeMillis()

        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Main)
            val active = ev.changes.firstOrNull { it.pressed }
            if (active == null) {
                if (locked == 1) {
                    val releaseY = renderY.floatValue.coerceIn(0f, sheetHeightPx)
                    val totalDy = lastY - startY
                    val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
                    val velY = totalDy / elapsed.toFloat()
                    val shouldDismiss = releaseY > halfY + dismissDropPx ||
                        (velY > flingDownVel && releaseY > halfY - touchSlopPx)
                    val shouldExpand = !shouldDismiss && (velY < -flingUpVel || releaseY < halfY * 0.52f)
                    onDragEnd(releaseY, shouldDismiss, shouldExpand)
                }
                break
            }
            val dx = active.position.x - startX
            val dy = active.position.y - startY
            if (locked == 0) {
                val distY = abs(dy)
                val distX = abs(dx)
                if (distY >= touchSlopPx && distY >= distX * 1.15f) {
                    if (inTopDragZone || (dy > 0f && scrollState.value == 0)) {
                        locked = 1
                        onDragStart()
                    } else {
                        locked = 2
                    }
                } else if (distX >= touchSlopPx && distX > distY * 1.2f) {
                    locked = 2
                }
            }
            if (locked == 1) {
                active.consume()
                lastY = active.position.y
                renderY.floatValue = (startOffsetY + (lastY - startY)).coerceIn(0f, sheetHeightPx)
            }
        }
    }
}
