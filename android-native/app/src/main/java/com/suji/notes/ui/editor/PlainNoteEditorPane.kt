package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import java.io.File

/**
 * 增强版普通笔记（PlainNote）纯原生块编辑器容器：
 * - 每块隔离独立 `MutableState<TextFieldValue>`（非 `SnapshotStateMap`），完整保留中文 IME `composition`（铁律 #9）；
 * - 回调仅传 `block.id`，不向 `PlainBlockSlot` 透传 `blocks`/`index`，纯打字零跨块重组；
 * - 由 `structureRevision` 门控 `retainAll` 同步副作用，有序列表编号单次累加 O(N)。
 */
@Composable
fun PlainNoteEditorPane(
    blocks: List<PlainBlock>,
    structureRevision: Int,
    fontSizeSp: Int,
    activeBlockId: String?,
    focusRequest: Pair<String, Int>?,
    selectedImageId: String?,
    dockHaze: HazeState,
    resolveMediaFile: (String) -> File,
    onBlocksChange: (List<PlainBlock>, Boolean) -> Unit,
    onTextBlockEdit: (blockId: String, nextText: String, nextSpans: List<InlineSpan>, recordUndo: Boolean, lengthDelta: Int) -> Unit,
    onCompositionChanged: (blockId: String, composing: Boolean) -> Unit,
    onActiveBlockFocus: (String, TextRange) -> Unit,
    onFocusRequestConsumed: () -> Unit,
    onRequestFocus: (String, Int) -> Unit,
    onSelectImageId: (String?) -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit,
    onSlashTriggerChange: (String?, SlashTrigger?) -> Unit,
    onBodyFocusChanged: (Boolean) -> Unit = {},
    horizontalPadding: Dp = SujiTokens.EditorHorizontalPadding,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val fallbackWidthDp = (LocalConfiguration.current.screenWidthDp - horizontalPadding.value * 2f).coerceIn(160f, 700f)
    var contentWidthDp by remember(horizontalPadding) { mutableFloatStateOf(fallbackWidthDp) }
    val fieldStates = remember { HashMap<String, MutableState<TextFieldValue>>() }
    val focusRequesters = remember { HashMap<String, FocusRequester>() }

    val latestBlocks by rememberUpdatedState(blocks)
    val latestSelectedImg by rememberUpdatedState(selectedImageId)
    val latestOnBlocksChange by rememberUpdatedState(onBlocksChange)
    val latestOnTextEdit by rememberUpdatedState(onTextBlockEdit)
    val latestOnCompChanged by rememberUpdatedState(onCompositionChanged)
    val latestOnFocus by rememberUpdatedState(onActiveBlockFocus)
    val latestOnRequestFocus by rememberUpdatedState(onRequestFocus)
    val latestOnSelectImage by rememberUpdatedState(onSelectImageId)
    val latestOnPreview by rememberUpdatedState(onPreviewImageFullscreen)
    val latestOnAnnotate by rememberUpdatedState(onAnnotateImage)
    val latestOnSlash by rememberUpdatedState(onSlashTriggerChange)

    fun setFieldValue(blockId: String, tfv: TextFieldValue) {
        val existing = fieldStates[blockId]
        if (existing != null) existing.value = tfv
        else fieldStates[blockId] = mutableStateOf(tfv)
    }

    // 仅在结构修订号变更（加载/外部热刷/撤销重做/拆合/增删/外链/清斜杠）时同步状态池，纯打字零遍历
    LaunchedEffect(structureRevision) {
        val cur = latestBlocks
        val validIds = cur.mapTo(HashSet(cur.size * 2)) { it.id }
        fieldStates.keys.retainAll(validIds)
        focusRequesters.keys.retainAll(validIds)
        for (b in cur) {
            if (b is PlainBlock.Text) {
                val st = fieldStates[b.id]
                if (st == null) {
                    fieldStates[b.id] = mutableStateOf(TextFieldValue(b.text, TextRange(b.text.length)))
                } else if (st.value.text != b.text) {
                    val prev = st.value
                    val safeSel = TextRange(
                        prev.selection.start.coerceIn(0, b.text.length),
                        prev.selection.end.coerceIn(0, b.text.length)
                    )
                    st.value = TextFieldValue(b.text, safeSel)
                }
            }
        }
    }

    LaunchedEffect(focusRequest, structureRevision) {
        val (targetId, cursor) = focusRequest ?: return@LaunchedEffect
        val targetBlock = latestBlocks.firstOrNull { it.id == targetId } as? PlainBlock.Text ?: return@LaunchedEffect
        setFieldValue(targetId, TextFieldValue(targetBlock.text, TextRange(cursor.coerceIn(0, targetBlock.text.length))))
        runCatching { focusRequesters.getOrPut(targetId) { FocusRequester() }.requestFocus() }
        onFocusRequestConsumed()
    }

    val handleTextChange: (String, TextFieldValue) -> Unit = remember {
        fn@{ blockId, nextTfv ->
            val curBlocks = latestBlocks
            val block = curBlocks.firstOrNull { it.id == blockId } as? PlainBlock.Text ?: return@fn
            handlePlainTextValueChange(
                blocks = curBlocks,
                block = block,
                nextTfv = nextTfv,
                setFieldValue = ::setFieldValue,
                onBlocksChange = latestOnBlocksChange,
                onTextBlockEdit = latestOnTextEdit,
                onCompositionChanged = latestOnCompChanged,
                onActiveBlockFocus = latestOnFocus,
                onRequestFocus = latestOnRequestFocus,
                onSlashTriggerChange = latestOnSlash
            )
        }
    }
    val handleFocused = remember {
        { blockId: String ->
            latestOnSelectImage(null)
            val sel = fieldStates[blockId]?.value?.selection ?: TextRange.Zero
            latestOnFocus(blockId, sel)
        }
    }
    val handleBackspaceAtStart = remember {
        { blockId: String ->
            val curBlocks = latestBlocks
            val res = PlainBlockOps.mergeBlockWithPrevious(curBlocks, blockId)
            if (res.selectedMediaBlockId != null) {
                latestOnSelectImage(res.selectedMediaBlockId)
            } else if (res.blocks !== curBlocks && res.blocks != curBlocks) {
                val txt = (res.blocks.firstOrNull { it.id == res.focusBlockId } as? PlainBlock.Text)?.text.orEmpty()
                setFieldValue(res.focusBlockId, TextFieldValue(txt, TextRange(res.cursorOffset.coerceIn(0, txt.length))))
                latestOnCompChanged(blockId, false)
                latestOnBlocksChange(res.blocks, true)
                latestOnRequestFocus(res.focusBlockId, res.cursorOffset)
            }
        }
    }
    val handleMoveAcross: (String, Boolean) -> Unit = remember {
        fn@{ blockId, forward ->
            val curBlocks = latestBlocks
            val adjId = PlainBlockOps.findAdjacentTextBlockId(curBlocks, blockId, forward) ?: return@fn
            val adjText = (curBlocks.firstOrNull { it.id == adjId } as? PlainBlock.Text)?.text.orEmpty()
            latestOnRequestFocus(adjId, if (forward) 0 else adjText.length)
        }
    }
    val handleToggleImageSelect = remember {
        { blockId: String ->
            latestOnSelectImage(if (latestSelectedImg == blockId) null else blockId)
        }
    }
    val handleCommitImageWidth: (String, Int?) -> Unit = remember {
        fn@{ blockId, nextPct ->
            val curBlocks = latestBlocks
            val idx = curBlocks.indexOfFirst { it.id == blockId }
            val img = curBlocks.getOrNull(idx) as? PlainBlock.Image ?: return@fn
            latestOnBlocksChange(curBlocks.toMutableList().apply { this[idx] = img.copy(widthPercent = nextPct ?: 100) }, true)
        }
    }
    val handleDeleteBlock = remember {
        { blockId: String ->
            val curBlocks = latestBlocks
            val idx = curBlocks.indexOfFirst { it.id == blockId }
            if (idx >= 0) {
                if (latestSelectedImg == blockId) latestOnSelectImage(null)
                latestOnBlocksChange(curBlocks.toMutableList().apply { removeAt(idx) }, true)
            }
        }
    }
    val handlePreviewImage = remember {
        { src: String -> latestOnSelectImage(null); latestOnPreview(src) }
    }
    val handleAnnotateImage = remember {
        { src: String -> latestOnSelectImage(null); latestOnAnnotate(src) }
    }

    val hPadPx = with(density) { (horizontalPadding * 2f).toPx() }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { sz ->
                val innerPx = (sz.width - hPadPx).coerceAtLeast(0f)
                if (innerPx > 0f) contentWidthDp = with(density) { innerPx.toDp().value.coerceAtLeast(160f) }
            }
            .onFocusChanged { onBodyFocusChanged(it.hasFocus) }
            .padding(horizontal = horizontalPadding)
            .padding(top = 10.dp, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        val isSingleBlock = blocks.size == 1
        var orderedCounter = 0
        for (block in blocks) {
            val orderedNum = if (block is PlainBlock.Text && block.kind == TextBlockKind.ORDERED) {
                ++orderedCounter
            } else {
                orderedCounter = 0
                1
            }
            key(block.id) {
                PlainBlockSlot(
                    block = block,
                    orderedNum = orderedNum,
                    isOnlyEmptyBlock = isSingleBlock && block is PlainBlock.Text && block.text.isEmpty(),
                    fontSizeSp = fontSizeSp,
                    containerWidthDp = contentWidthDp,
                    isFocused = activeBlockId == block.id,
                    isImageSelected = selectedImageId == block.id,
                    fieldStates = fieldStates,
                    focusRequesters = focusRequesters,
                    dockHaze = dockHaze,
                    resolveMediaFile = resolveMediaFile,
                    onTextValueChange = handleTextChange,
                    onBlockFocused = handleFocused,
                    onBackspaceAtStart = handleBackspaceAtStart,
                    onMoveAcrossBlock = handleMoveAcross,
                    onToggleImageSelect = handleToggleImageSelect,
                    onCommitImageWidth = handleCommitImageWidth,
                    onPreviewImageFullscreen = handlePreviewImage,
                    onAnnotateImage = handleAnnotateImage,
                    onDeleteBlock = handleDeleteBlock
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp)
                .clickable(remember { MutableInteractionSource() }, indication = null) {
                    latestOnSelectImage(null)
                    val cur = latestBlocks
                    val lastText = cur.lastOrNull() as? PlainBlock.Text
                    if (lastText != null) {
                        latestOnRequestFocus(lastText.id, lastText.text.length)
                    } else {
                        val appended = PlainBlock.Text()
                        latestOnBlocksChange(cur + appended, false)
                        latestOnRequestFocus(appended.id, 0)
                    }
                }
        )
    }
}

@Composable
private fun PlainBlockSlot(
    block: PlainBlock,
    orderedNum: Int,
    isOnlyEmptyBlock: Boolean,
    fontSizeSp: Int,
    containerWidthDp: Float,
    isFocused: Boolean,
    isImageSelected: Boolean,
    fieldStates: HashMap<String, MutableState<TextFieldValue>>,
    focusRequesters: HashMap<String, FocusRequester>,
    dockHaze: HazeState,
    resolveMediaFile: (String) -> File,
    onTextValueChange: (String, TextFieldValue) -> Unit,
    onBlockFocused: (String) -> Unit,
    onBackspaceAtStart: (String) -> Unit,
    onMoveAcrossBlock: (String, Boolean) -> Unit,
    onToggleImageSelect: (String) -> Unit,
    onCommitImageWidth: (String, Int?) -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit,
    onDeleteBlock: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val blockId = block.id
    when (block) {
        is PlainBlock.Text -> {
            val fieldState = remember(blockId) {
                fieldStates.getOrPut(blockId) {
                    mutableStateOf(TextFieldValue(block.text, TextRange(block.text.length)))
                }
            }
            val fr = remember(blockId) { focusRequesters.getOrPut(blockId) { FocusRequester() } }
            PlainTextBlockRow(
                block = block,
                valueState = fieldState,
                fontSizeSp = fontSizeSp,
                orderedIndex = orderedNum,
                isOnlyEmptyBlock = isOnlyEmptyBlock,
                isFocused = isFocused,
                focusRequester = fr,
                onValueChange = remember(blockId, onTextValueChange) { { tfv -> onTextValueChange(blockId, tfv) } },
                onFocused = remember(blockId, onBlockFocused) { { onBlockFocused(blockId) } },
                onBackspaceAtStart = remember(blockId, onBackspaceAtStart) { { onBackspaceAtStart(blockId) } },
                onMoveAcrossBlock = remember(blockId, onMoveAcrossBlock) { { fwd -> onMoveAcrossBlock(blockId, fwd) } }
            )
        }
        is PlainBlock.Image -> {
            ResizableNoteImageBlock(
                src = block.src,
                alt = block.alt,
                widthPercent = block.widthPercent,
                selected = isImageSelected,
                containerWidthDp = containerWidthDp,
                dockHaze = dockHaze,
                resolveMediaFile = resolveMediaFile,
                onSelectToggle = remember(blockId, onToggleImageSelect) { { onToggleImageSelect(blockId) } },
                onCommitWidth = remember(blockId, onCommitImageWidth) { { pct -> onCommitImageWidth(blockId, pct) } },
                onPreviewFullscreen = remember(block.src, onPreviewImageFullscreen) { { onPreviewImageFullscreen(block.src) } },
                onAnnotate = remember(block.src, onAnnotateImage) { { onAnnotateImage(block.src) } },
                onDelete = remember(blockId, onDeleteBlock) { { onDeleteBlock(blockId) } }
            )
        }
        is PlainBlock.Audio -> {
            InlineAudioCard(
                src = block.src,
                resolveMediaFile = resolveMediaFile,
                onDelete = remember(blockId, onDeleteBlock) { { onDeleteBlock(blockId) } }
            )
        }
        is PlainBlock.Divider -> {
            val haptics = rememberSujiHaptics()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = remember(blockId, onToggleImageSelect) { { onToggleImageSelect(blockId) } }
                    )
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HorizontalDivider(
                    color = if (isImageSelected) colors.accent.copy(alpha = 0.72f) else colors.paperDeep.copy(alpha = 0.85f),
                    thickness = if (isImageSelected) 1.5.dp else 1.dp,
                    modifier = Modifier.weight(1f)
                )
                AnimatedVisibility(
                    visible = isImageSelected,
                    enter = fadeIn(tween(140)),
                    exit = fadeOut(tween(140))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "删除分割线",
                        tint = colors.danger.copy(alpha = 0.82f),
                        modifier = Modifier.size(18.dp).clickable(
                            onClick = remember(blockId, onDeleteBlock) {
                                { haptics.destructive(); onDeleteBlock(blockId) }
                            }
                        )
                    )
                }
            }
        }
    }
}

private fun handlePlainTextValueChange(
    blocks: List<PlainBlock>,
    block: PlainBlock.Text,
    nextTfv: TextFieldValue,
    setFieldValue: (String, TextFieldValue) -> Unit,
    onBlocksChange: (List<PlainBlock>, Boolean) -> Unit,
    onTextBlockEdit: (String, String, List<InlineSpan>, Boolean, Int) -> Unit,
    onCompositionChanged: (String, Boolean) -> Unit,
    onActiveBlockFocus: (String, TextRange) -> Unit,
    onRequestFocus: (String, Int) -> Unit,
    onSlashTriggerChange: (String?, SlashTrigger?) -> Unit
) {
    val prevText = block.text
    if (nextTfv.composition == null && nextTfv.selection.collapsed && nextTfv.text.length == prevText.length + 1) {
        val ins = nextTfv.selection.start - 1
        if (ins in nextTfv.text.indices && nextTfv.text[ins] == '\n') {
            val res = PlainBlockOps.splitTextBlock(blocks, block.id, ins)
            for (b in res.blocks) {
                if (b is PlainBlock.Text && (b.id == block.id || b.id == res.focusBlockId)) {
                    val c = if (b.id == res.focusBlockId) res.cursorOffset else b.text.length
                    setFieldValue(b.id, TextFieldValue(b.text, TextRange(c.coerceIn(0, b.text.length))))
                }
            }
            onCompositionChanged(block.id, false)
            onSlashTriggerChange(null, null)
            onBlocksChange(res.blocks, true)
            onRequestFocus(res.focusBlockId, res.cursorOffset)
            return
        }
    }

    setFieldValue(block.id, nextTfv)
    onCompositionChanged(block.id, nextTfv.composition != null)
    onActiveBlockFocus(block.id, nextTfv.selection)
    if (nextTfv.text != prevText) {
        val shiftedSpans = PlainHtmlCodec.adjustSpansForTextChange(prevText, nextTfv.text, block.spans)
        onTextBlockEdit(
            block.id,
            nextTfv.text,
            shiftedSpans,
            nextTfv.composition == null,
            nextTfv.text.length - prevText.length
        )
    }
    val trigger = if (nextTfv.composition == null && nextTfv.selection.collapsed) {
        SlashCommandEngine.detectTrigger(nextTfv.text, nextTfv.selection.start)
    } else null
    onSlashTriggerChange(if (trigger != null) block.id else null, trigger)
}
