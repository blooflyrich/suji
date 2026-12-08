package com.suji.notes.ui.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private const val INITIAL_PREVIEW_BLOCKS = 24
private const val FRAME_EXPAND_STEP = 16

/**
 * Markdown 实时预览正文（支持 JLaTeXMath 块/行内公式、代码块常驻复制、图片拖拽百分比缩放、嵌套待办勾选与语音条）：
 * - 切预览/勾待办/调图宽走 `Dispatchers.Default` 异步解析并保留旧块防闪烁；
 * - 超 24 块首开后按 `withFrameNanos` 分帧追加（+16 块/帧），已展开的长文更新时保持展开不丢滚动位；
 * - `RenderMdBlock` 不再直传整篇 `markdown` 字符串，单块改动不击穿其他块跳过优化。
 */
@Composable
internal fun MarkdownPreviewBody(
    markdown: String,
    preparsedBlocks: PreparsedMarkdownBlocks?,
    renderHtml: Boolean,
    fontSizeSp: Int,
    scrollState: ScrollState,
    previewFocusRequest: PreviewFocusRequest?,
    onConsumePreviewFocus: (Int) -> Unit,
    selectedImageKey: String?,
    dockHaze: HazeState,
    resolveMediaFile: (String) -> File,
    onSelectImageKey: (String?) -> Unit,
    onMutateMarkdown: (String) -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit,
    horizontalPadding: Dp = SujiTokens.EditorHorizontalPadding,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val density = LocalDensity.current
    val viewportBoundsState = LocalEditorViewportBounds.current
    val topPadPx = with(density) { 12.dp.toPx().roundToInt() }
    val hPadPx = with(density) { (horizontalPadding * 2f).toPx() }
    val fallbackWidthDp = (LocalConfiguration.current.screenWidthDp - horizontalPadding.value * 2f).coerceIn(160f, 700f)
    var contentWidthDp by remember(horizontalPadding) { mutableFloatStateOf(fallbackWidthDp) }

    val effectiveHtml = remember(markdown, renderHtml) { shouldRenderHtmlMarkdown(markdown, renderHtml) }
    val matchedPreparsed = if (
        preparsedBlocks != null &&
        preparsedBlocks.markdown == markdown &&
        preparsedBlocks.effectiveHtml == effectiveHtml
    ) preparsedBlocks else null

    var parsedState by remember {
        mutableStateOf(
            when {
                matchedPreparsed != null -> matchedPreparsed
                markdown.isBlank() -> PreparsedMarkdownBlocks(markdown, effectiveHtml, emptyList())
                preparsedBlocks != null -> preparsedBlocks
                else -> null
            }
        )
    }
    if (matchedPreparsed != null && parsedState !== matchedPreparsed) {
        parsedState = matchedPreparsed
    }

    LaunchedEffect(markdown, effectiveHtml, matchedPreparsed) {
        if (matchedPreparsed != null) {
            parsedState = matchedPreparsed
            return@LaunchedEffect
        }
        if (markdown.isBlank()) {
            parsedState = PreparsedMarkdownBlocks(markdown, effectiveHtml, emptyList())
            return@LaunchedEffect
        }
        val cur = parsedState
        if (cur != null && cur.markdown == markdown && cur.effectiveHtml == effectiveHtml) return@LaunchedEffect
        val parsed = withContext(Dispatchers.Default) {
            SujiMarkdownParser.parse(markdown, renderHtml = effectiveHtml)
        }
        parsedState = PreparsedMarkdownBlocks(markdown, effectiveHtml, parsed)
    }

    val isCurrentParseReady = markdown.isBlank() ||
        (parsedState?.markdown == markdown && parsedState?.effectiveHtml == effectiveHtml)
    val blocks = parsedState?.blocks ?: emptyList()

    var hasEverExpandedAll by remember {
        mutableStateOf(blocks.size <= INITIAL_PREVIEW_BLOCKS && isCurrentParseReady)
    }
    var visibleCount by remember {
        mutableIntStateOf(
            if (previewFocusRequest != null || scrollState.value > 0) blocks.size
            else minOf(blocks.size, INITIAL_PREVIEW_BLOCKS)
        )
    }

    LaunchedEffect(blocks.size, previewFocusRequest != null) {
        val total = blocks.size
        if (total == 0) {
            visibleCount = 0
            return@LaunchedEffect
        }
        if (previewFocusRequest != null || hasEverExpandedAll || total <= INITIAL_PREVIEW_BLOCKS) {
            visibleCount = total
            if (isCurrentParseReady) hasEverExpandedAll = true
            return@LaunchedEffect
        }
        var current = visibleCount.coerceIn(INITIAL_PREVIEW_BLOCKS, total)
        visibleCount = current
        if (scrollState.value == 0 && !scrollState.isScrollInProgress) {
            withTimeoutOrNull(165L) {
                snapshotFlow { scrollState.isScrollInProgress || scrollState.value > 0 }.first { it }
            }
        }
        while (current < total) {
            withFrameNanos { }
            current = minOf(total, current + FRAME_EXPAND_STEP)
            visibleCount = current
        }
        hasEverExpandedAll = true
    }

    val displayCount = if (previewFocusRequest != null || hasEverExpandedAll) {
        blocks.size
    } else {
        visibleCount.coerceIn(0, blocks.size)
    }
    val blockRects = remember(blocks) { arrayOfNulls<IntRange>(blocks.size) }
    var highlightBlockIdx by remember { mutableIntStateOf(-1) }
    val highlightAlpha = remember { Animatable(0f) }

    val latestMarkdown by rememberUpdatedState(markdown)
    val latestRenderHtml by rememberUpdatedState(renderHtml)
    val latestMutate by rememberUpdatedState(onMutateMarkdown)
    val onToggleTask = remember {
        { ordinal: Int ->
            val curMd = latestMarkdown
            val nextMd = SujiMarkdownParser.toggleTaskCheckbox(curMd, ordinal)
            if (nextMd != curMd) {
                val curParsed = parsedState
                if (curParsed != null && curParsed.markdown == curMd) {
                    val patched = MarkdownMathAndMutations.patchTaskBlockChecked(curParsed.blocks, ordinal)
                    if (patched !== curParsed.blocks) {
                        parsedState = curParsed.copy(markdown = nextMd, blocks = patched)
                    }
                }
                latestMutate(nextMd)
            }
        }
    }
    val onCommitImageWidth = remember {
        { src: String, occ: Int, nextPct: Int? ->
            val curMd = latestMarkdown
            val nextMd = SujiMarkdownParser.updateImageWidth(curMd, src, occ, nextPct)
            if (nextMd != curMd) {
                val curParsed = parsedState
                if (curParsed != null) {
                    val patched = MarkdownMathAndMutations.patchImageBlockWidth(curParsed.blocks, src, occ, nextPct)
                    if (patched !== curParsed.blocks) {
                        val nextEffHtml = shouldRenderHtmlMarkdown(nextMd, latestRenderHtml)
                        // effectiveHtml 与 markdown 基线一致时直接命中当前 parsedState 免整篇重解析；否则先乐观更新宽度防松手闪烁，再由 LaunchedEffect 补全解析
                        parsedState = if (curParsed.markdown == curMd && nextEffHtml == curParsed.effectiveHtml) {
                            PreparsedMarkdownBlocks(nextMd, nextEffHtml, patched)
                        } else {
                            curParsed.copy(blocks = patched)
                        }
                    }
                }
                latestMutate(nextMd)
            }
        }
    }

    LaunchedEffect(previewFocusRequest?.signal, isCurrentParseReady) {
        val req = previewFocusRequest ?: return@LaunchedEffect
        if (!isCurrentParseReady) return@LaunchedEffect
        hasEverExpandedAll = true
        visibleCount = blocks.size
        if (blocks.isEmpty()) {
            onConsumePreviewFocus(req.signal)
            return@LaunchedEffect
        }
        val anchor = withContext(Dispatchers.Default) {
            locatePreviewBlockForCursor(markdown, blocks, req.cursorOffset)
        }
        withFrameNanos { }
        fun computeTarget(): Int {
            val range = blockRects.getOrNull(anchor.blockIndex)
            val vpH = viewportBoundsState.value?.height?.roundToInt() ?: 0
            return when {
                range != null -> computePreviewFocusScrollY(range.first, range.last, anchor, vpH, scrollState.maxValue)
                anchor.atEnd -> scrollState.maxValue
                else -> ((anchor.blockIndex.toFloat() / blocks.size.coerceAtLeast(1)) * scrollState.maxValue).roundToInt()
            }
        }
        scrollState.scrollTo(computeTarget())
        val initialVpH = viewportBoundsState.value?.height?.roundToInt() ?: 0
        highlightBlockIdx = anchor.blockIndex
        highlightAlpha.snapTo(0.15f)
        val adjustJob = launch {
            delay(260L)
            val settledVpH = viewportBoundsState.value?.height?.roundToInt() ?: 0
            if (!scrollState.isScrollInProgress && abs(settledVpH - initialVpH) > 24) {
                runCatching { scrollState.animateScrollTo(computeTarget(), tween(160, easing = SujiTokens.EaseSilky)) }
            }
        }
        try {
            highlightAlpha.animateTo(0f, tween(680, easing = SujiTokens.EaseSilky))
        } finally {
            adjustJob.cancel()
            highlightBlockIdx = -1
            onConsumePreviewFocus(req.signal)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { sz ->
                val innerPx = (sz.width - hPadPx).coerceAtLeast(0f)
                if (innerPx > 0f) contentWidthDp = with(density) { innerPx.toDp().value.coerceAtLeast(160f) }
            }
            .padding(horizontal = horizontalPadding)
            .padding(top = 12.dp, bottom = 104.dp)
    ) {
        if (blocks.isEmpty()) {
            if (isCurrentParseReady) {
                Text(
                    text = sujiString(R.string.tr_markdown_empty_hint),
                    fontSize = fontSizeSp.sp,
                    color = colors.inkGhost.copy(alpha = 0.7f),
                    modifier = Modifier.padding(top = 16.dp)
                )
            }
            return@Column
        }

        var afterCheckedTask = false
        for (index in 0 until displayCount) {
            val block = blocks[index]
            val dimCompletedMedia = afterCheckedTask && (block is MdBlock.ImageBlock || block is MdBlock.AudioBlock)
            when (block) {
                is MdBlock.ListEntry -> afterCheckedTask = block.isTask && block.checked
                is MdBlock.ImageBlock, is MdBlock.AudioBlock -> Unit
                else -> afterCheckedTask = false
            }
            val glowMod = if (highlightBlockIdx == index) {
                val glowColor = colors.accent
                Modifier.drawBehind {
                    val a = highlightAlpha.value
                    if (a > 0.002f) {
                        val px = 6.dp.toPx()
                        val py = 3.dp.toPx()
                        drawRoundRect(
                            color = glowColor.copy(alpha = a),
                            topLeft = Offset(-px, -py),
                            size = Size(size.width + px * 2f, size.height + py * 2f),
                            cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
                        )
                    }
                }
            } else Modifier
            val topGapDp = computeMarkdownBlockTopSpacingDp(if (index > 0) blocks[index - 1] else null, block)
            if (topGapDp > 0) Spacer(Modifier.height(topGapDp.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .onPlaced { coords ->
                        val top = topPadPx + coords.positionInParent().y.roundToInt()
                        blockRects[index] = top..(top + coords.size.height)
                    }
                    .then(glowMod)
            ) {
                RenderMdBlock(
                    block = block,
                    fontSizeSp = fontSizeSp,
                    containerWidthDp = contentWidthDp,
                    dimMedia = dimCompletedMedia,
                    selectedImageKey = selectedImageKey,
                    dockHaze = dockHaze,
                    resolveMediaFile = resolveMediaFile,
                    onSelectImageKey = onSelectImageKey,
                    onToggleTask = onToggleTask,
                    onCommitImageWidth = onCommitImageWidth,
                    onPreviewImageFullscreen = onPreviewImageFullscreen,
                    onAnnotateImage = onAnnotateImage
                )
            }
        }
    }
}

@Composable
private fun RenderMdBlock(
    block: MdBlock,
    fontSizeSp: Int,
    containerWidthDp: Float,
    dimMedia: Boolean = false,
    selectedImageKey: String?,
    dockHaze: HazeState,
    resolveMediaFile: (String) -> File,
    onSelectImageKey: (String?) -> Unit,
    onToggleTask: (Int) -> Unit,
    onCommitImageWidth: (String, Int, Int?) -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    when (block) {
        is MdBlock.HeadingBlock -> {
            val scale = when (block.level) {
                1 -> 1.48f; 2 -> 1.28f; 3 -> 1.14f; else -> 1.04f
            }
            MarkdownRichInlineText(
                inlines = block.inlines,
                fontSize = (fontSizeSp * scale).sp,
                lineHeight = (fontSizeSp * scale * 1.42f).sp,
                fontWeight = FontWeight.Bold,
                color = colors.ink
            )
        }
        is MdBlock.ParagraphBlock -> {
            MarkdownRichInlineText(
                inlines = block.inlines,
                fontSize = fontSizeSp.sp,
                color = if (dimMedia) colors.inkFaint.copy(alpha = 0.56f) else colors.inkSoft,
                forceStrike = dimMedia
            )
        }
        is MdBlock.MathBlock -> {
            LatexFormulaView(latex = block.latex, color = colors.ink, fontSize = fontSizeSp.sp, isDisplayBlock = true)
        }
        is MdBlock.CodeBlock -> {
            CodeBlockCard(language = block.language, code = block.code)
        }
        is MdBlock.QuoteBlock -> {
            MarkdownQuoteBlockView(block = block, bodySp = fontSizeSp, renderChildBlock = { child ->
                RenderMdBlock(
                    child, fontSizeSp, (containerWidthDp - 13f).coerceAtLeast(160f), false,
                    selectedImageKey, dockHaze, resolveMediaFile, onSelectImageKey,
                    onToggleTask, onCommitImageWidth, onPreviewImageFullscreen, onAnnotateImage
                )
            })
        }
        is MdBlock.ListEntry -> {
            MarkdownListEntryView(
                entry = block,
                bodySp = fontSizeSp,
                onToggleTask = onToggleTask,
                renderChildBlock = { child, childDim ->
                    RenderMdBlock(
                        child, fontSizeSp, (containerWidthDp - 24f).coerceAtLeast(160f), dimMedia || childDim,
                        selectedImageKey, dockHaze, resolveMediaFile, onSelectImageKey,
                        onToggleTask, onCommitImageWidth, onPreviewImageFullscreen, onAnnotateImage
                    )
                }
            )
        }
        is MdBlock.ImageBlock -> {
            val key = "${block.src}#${block.occurrenceIndex}"
            ResizableNoteImageBlock(
                src = block.src,
                alt = block.alt,
                widthPercent = block.widthPercent,
                selected = selectedImageKey == key,
                dimmed = dimMedia,
                containerWidthDp = containerWidthDp,
                dockHaze = dockHaze,
                resolveMediaFile = resolveMediaFile,
                onSelectToggle = { onSelectImageKey(if (selectedImageKey == key) null else key) },
                onCommitWidth = { nextPct -> onCommitImageWidth(block.src, block.occurrenceIndex, nextPct) },
                onPreviewFullscreen = { onSelectImageKey(null); onPreviewImageFullscreen(block.src) },
                onAnnotate = { onSelectImageKey(null); onAnnotateImage(block.src) }
            )
        }
        is MdBlock.AudioBlock -> {
            InlineAudioCard(
                src = block.src,
                resolveMediaFile = resolveMediaFile,
                modifier = if (dimMedia) Modifier.alpha(0.55f) else Modifier
            )
        }
        is MdBlock.TableData -> MarkdownTableBlockView(table = block, bodySp = fontSizeSp)
        MdBlock.HorizontalRule -> HorizontalDivider(
            color = colors.paperDeep.copy(alpha = 0.75f),
            thickness = 0.9.dp,
            modifier = Modifier.padding(vertical = 4.dp)
        )
    }
}
