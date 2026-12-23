package com.suji.notes.ui.editor

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.home.MoveCategoryDialog
import com.suji.notes.ui.home.shareExportedMarkdown
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState

/**
 * 编辑器独立滚动正文区（标题与印签头部固定在顶栏下方不随正文顶出）：
 * - `.imePadding()` 与 IME 工具栏 44dp 避让写在 `verticalScroll` 之外，保证滚动视口下沿严格止于工具栏上沿，
 *   输入法弹出时末尾空行与光标绝不被键盘或格式栏遮挡。
 */
@Composable
internal fun NoteEditorScrollBody(
    controller: EditorSessionController,
    session: AppSessionState,
    vm: AppSessionViewModel,
    bodyScroll: ScrollState,
    mdFocusRequester: FocusRequester,
    dockHaze: HazeState,
    tagBarEditing: Boolean,
    selectedImageKey: String?,
    onSelectImageKey: (String?) -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit,
    onMdSlashTrigger: (SlashTrigger?) -> Unit,
    onPlainSlashTrigger: (String?, SlashTrigger?) -> Unit,
    onBodyFocusChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    val imeBarClearance = if (imeVisible && !tagBarEditing && (controller.isPlain || controller.markdownMode == MarkdownViewMode.EDIT)) {
        44.dp
    } else {
        0.dp
    }
    val viewportBounds = remember { mutableStateOf<Rect?>(null) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
            .padding(bottom = imeBarClearance)
            .onGloballyPositioned { coords ->
                val p = coords.positionInRoot()
                viewportBounds.value = Rect(p.x, p.y, p.x + coords.size.width, p.y + coords.size.height)
            }
            .pointerInput(selectedImageKey) {
                if (selectedImageKey != null) {
                    detectTapGestures { onSelectImageKey(null) }
                }
            }
    ) {
        CompositionLocalProvider(
            LocalEditorViewportBounds provides viewportBounds,
            LocalEditorScrollValue provides { bodyScroll.value }
        ) {
            val isFullWidth = session.readingWidth == "full"
            val hPad = if (isFullWidth) 12.dp else SujiTokens.EditorHorizontalPadding
            val paneMod = if (isFullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(max = 700.dp).fillMaxWidth()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(bodyScroll),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (controller.noteNotFound) {
                    Text("该笔记不存在或已被移除", fontSize = 14.sp, color = colors.inkGhost, modifier = Modifier.padding(20.dp))
                    return@Column
                }
                if (controller.isLoading) return@Column

                if (controller.isPlain) {
                    PlainNoteEditorPane(
                        blocks = controller.plainBlocks,
                        structureRevision = controller.plainStructureRevision,
                        fontSizeSp = session.fontSizeSp,
                        activeBlockId = controller.activePlainBlockId,
                        focusRequest = controller.focusPlainBlockRequest,
                        selectedImageId = selectedImageKey,
                        dockHaze = dockHaze,
                        resolveMediaFile = vm.repo::resolveMediaFile,
                        onBlocksChange = controller::updatePlainBlocks,
                        onTextBlockEdit = controller::updatePlainTextBlock,
                        onCompositionChanged = controller::onPlainCompositionChanged,
                        onActiveBlockFocus = controller::onActivePlainBlockFocus,
                        onFocusRequestConsumed = controller::clearPlainFocusRequest,
                        onRequestFocus = controller::requestPlainFocus,
                        onSelectImageId = onSelectImageKey,
                        onPreviewImageFullscreen = onPreviewImageFullscreen,
                        onAnnotateImage = onAnnotateImage,
                        onSlashTriggerChange = onPlainSlashTrigger,
                        onBodyFocusChanged = onBodyFocusChanged,
                        horizontalPadding = hPad,
                        modifier = paneMod
                    )
                } else if (controller.markdownMode == MarkdownViewMode.EDIT) {
                    MarkdownSourcePane(
                        value = controller.markdownValue,
                        fontSizeSp = session.fontSizeSp,
                        focusRequester = mdFocusRequester,
                        focusAtEndSignal = controller.focusAtEndSignal,
                        scrollState = bodyScroll,
                        onValueChange = { controller.onMarkdownChange(it) },
                        onSlashTriggerChange = onMdSlashTrigger,
                        onFocusChanged = onBodyFocusChanged,
                        horizontalPadding = hPad,
                        modifier = paneMod
                    )
                } else {
                    MarkdownPreviewBody(
                        markdown = controller.markdownValue.text,
                        preparsedBlocks = controller.preparsedPreview,
                        renderHtml = session.config.renderHtmlMarkdown,
                        fontSizeSp = session.fontSizeSp,
                        scrollState = bodyScroll,
                        previewFocusRequest = controller.previewFocusRequest,
                        onConsumePreviewFocus = controller::consumePreviewFocusRequest,
                        selectedImageKey = selectedImageKey,
                        dockHaze = dockHaze,
                        resolveMediaFile = vm.repo::resolveMediaFile,
                        onSelectImageKey = onSelectImageKey,
                        onMutateMarkdown = controller::onPreviewContentMutated,
                        onPreviewImageFullscreen = onPreviewImageFullscreen,
                        onAnnotateImage = onAnnotateImage,
                        horizontalPadding = hPad,
                        modifier = paneMod
                    )
                }
            }
        }
    }
}

/**
 * 编辑器外层浮窗宿主（全部处于 `hazeSource(dockHaze)` 之外，安全采样雾面玻璃）。
 */
@Composable
internal fun BoxScope.NoteEditorOverlaysHost(
    controller: EditorSessionController,
    session: AppSessionState,
    derivedHome: HomeDerivedData,
    vm: AppSessionViewModel,
    bodyScroll: ScrollState,
    dockHaze: HazeState,
    tagBarEditing: Boolean, hasSelectedImage: Boolean, isExiting: Boolean = false, isSwipingBack: Boolean = false,
    slashItems: List<SlashCommandItem>, slashUsage: Map<String, SlashUsageEntry>,
    flags: EditorOverlayFlags,
    onDismissSlash: () -> Unit, onSelectSlash: (SlashCommandItem) -> Unit,
    onOpenMoveCategory: () -> Unit, onOpenInsertLink: () -> Unit, onOpenPoster: () -> Unit,
    onRecordVoice: () -> Unit, onEnterEditAtEnd: () -> Unit, onPickImage: () -> Unit,
    onPasteImage: () -> Unit, onImeDone: () -> Unit, onOpenSettings: () -> Unit, onDeleteNote: () -> Unit
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    val mediaState by vm.media.state.collectAsState()
    var previewCapsuleVisible by remember { mutableStateOf(false) }

    if (!controller.isLoading && !controller.noteNotFound && !controller.isPlain &&
        controller.markdownMode == MarkdownViewMode.PREVIEW
    ) {
        PreviewRightHandFloatingCapsule(
            scrollState = bodyScroll,
            forceHidden = hasSelectedImage || isExiting || isSwipingBack,
            pinned = controller.pinned,
            dockHaze = if (isExiting || isSwipingBack) null else dockHaze,
            onMoveCategory = onOpenMoveCategory,
            onTogglePin = controller::togglePin,
            onAppendVoice = onRecordVoice,
            onEnterEditAtEnd = onEnterEditAtEnd,
            onVisibleChange = { previewCapsuleVisible = it },
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    val hasModalOverlay = flags.moreMenu || flags.privacySheet || flags.moveCategory ||
        flags.insertLink || flags.historySheet
    val hideBackToTop = controller.isLoading || controller.noteNotFound ||
        tagBarEditing || hasSelectedImage || imeVisible ||
        isExiting || isSwipingBack || slashItems.isNotEmpty() ||
        hasModalOverlay || mediaState.hasBlockingOverlay
    EditorBackToTopButton(
        scrollState = bodyScroll,
        forceHidden = hideBackToTop,
        liftAbovePreviewCapsule = previewCapsuleVisible && !controller.isPlain &&
            controller.markdownMode == MarkdownViewMode.PREVIEW,
        dockHaze = if (isExiting || isSwipingBack) null else dockHaze,
        modifier = Modifier.align(Alignment.BottomEnd)
    )

    if (slashItems.isNotEmpty() && !tagBarEditing) {
        SlashCommandPopup(
            items = slashItems,
            usage = slashUsage,
            dockHaze = dockHaze,
            onSelect = onSelectSlash,
            onDismiss = onDismissSlash,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(start = 20.dp, bottom = 52.dp)
        )
    }

    if (!tagBarEditing && (controller.isPlain || controller.markdownMode == MarkdownViewMode.EDIT)) {
        EditorImeFormatToolbar(
            isPlain = controller.isPlain,
            dockHaze = dockHaze,
            onRecordVoice = onRecordVoice,
            onPickImage = onPickImage,
            onPasteImage = onPasteImage,
            onMarkdownFormat = controller::applyMarkdownFormat,
            onPlainInline = controller::togglePlainInlineFormat,
            onPlainBlockKind = controller::applyPlainBlockKind,
            onPlainInsertLink = onOpenInsertLink,
            onPlainInsertDivider = controller::insertPlainDivider,
            onDone = onImeDone,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    EditorModalOverlays(
        controller = controller,
        session = session,
        derivedHome = derivedHome,
        vm = vm,
        dockHaze = dockHaze,
        flags = flags,
        onOpenMoveCategory = onOpenMoveCategory,
        onOpenPoster = onOpenPoster,
        onPickImage = onPickImage,
        onPasteImage = onPasteImage,
        onRecordVoice = onRecordVoice,
        onOpenSettings = onOpenSettings,
        onDeleteNote = onDeleteNote
    )
}

@Composable
private fun EditorModalOverlays(
    controller: EditorSessionController,
    session: AppSessionState,
    derivedHome: HomeDerivedData,
    vm: AppSessionViewModel,
    dockHaze: HazeState,
    flags: EditorOverlayFlags,
    onOpenMoveCategory: () -> Unit,
    onOpenPoster: () -> Unit,
    onPickImage: () -> Unit,
    onPasteImage: () -> Unit,
    onRecordVoice: () -> Unit,
    onOpenSettings: () -> Unit,
    onDeleteNote: () -> Unit
) {
    val context = LocalContext.current

    EditorMoreMenuOverlay(
        visible = flags.moreMenu,
        dockHaze = dockHaze,
        hasSavedNoteId = controller.noteId.isNotBlank(),
        isPlain = controller.isPlain,
        pinned = controller.pinned,
        privacy = controller.privacy,
        saveState = controller.saveState,
        onDismiss = { flags.moreMenu = false },
        onSaveNow = { controller.saveNowAsync(manual = true) },
        onOpenPoster = onOpenPoster,
        onExportMarkdown = {
            if (controller.noteId.isNotBlank()) {
                controller.saveNowAsync(manual = false)
                val meta = NoteMetadata(id = controller.noteId, title = controller.title, category = controller.category)
                shareExportedMarkdown(context, meta, vm.noteActions::exportMarkdown, vm::showToast)
            }
        },
        onTogglePin = controller::togglePin,
        onMoveCategory = onOpenMoveCategory,
        onToggleMasked = { controller.requestPrivacyChange(if (controller.privacy == "masked") "" else "masked") },
        onToggleVault = { controller.requestPrivacyChange(if (controller.privacy == "vault") "" else "vault") },
        onPickImage = onPickImage,
        onPasteImage = onPasteImage,
        onRecordVoice = onRecordVoice,
        onCleanUnusedImages = controller::cleanUnusedImages,
        onOpenHistory = { if (controller.noteId.isNotBlank()) { flags.closeAll(); flags.historySheet = true } },
        onOpenSettings = { controller.saveNowAsync(manual = false); onOpenSettings() },
        onDeleteNote = onDeleteNote
    )

    EditorPrivacyBottomSheet(
        visible = flags.privacySheet,
        currentPrivacy = controller.privacy,
        dockHaze = dockHaze,
        onSelectPrivacy = controller::requestPrivacyChange,
        onDismiss = { flags.privacySheet = false }
    )

    if (flags.moveCategory) {
        MoveCategoryDialog(
            note = NoteMetadata(id = controller.noteId, title = controller.title, category = controller.category),
            categories = session.categories,
            scopedNotes = derivedHome.scopedNotes,
            onDismiss = { flags.moveCategory = false },
            onSelectCategory = { _, nextCat -> controller.moveCategory(nextCat) }
        )
    }

    if (flags.insertLink) {
        val activeId = controller.activePlainBlockId
        val activeSel = controller.activePlainSelection
        val selectedLabel = remember(activeId, activeSel) {
            val blk = controller.plainBlocks.firstOrNull { it.id == activeId } as? PlainBlock.Text
            if (blk != null && !activeSel.collapsed) {
                blk.text.substring(
                    activeSel.min.coerceIn(0, blk.text.length),
                    activeSel.max.coerceIn(0, blk.text.length)
                )
            } else ""
        }
        InsertLinkDialog(true, selectedLabel, { flags.insertLink = false }, controller::applyPlainLink)
    }

    EditorSnapshotHistorySheet(
        visible = flags.historySheet && controller.noteId.isNotBlank(),
        noteId = controller.noteId,
        currentContent = controller.currentContent,
        currentKind = if (controller.isPlain) "plain" else "markdown",
        renderHtmlMarkdown = session.config.renderHtmlMarkdown,
        dockHaze = dockHaze,
        repo = vm.repo,
        controller = controller,
        onDismiss = { flags.historySheet = false },
        onToast = vm::showToast
    )
}
