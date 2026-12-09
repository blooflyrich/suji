package com.suji.notes.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.design.PaperBackgroundLayer
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 素记 v4 正式双引擎笔记编辑页（Markdown 源码/实时预览 + 增强版 PlainNote 块编辑器）：
 * 双层兄弟 Haze、450ms 防抖与退页同步冲刷、空白草稿静默清理、左滑锁定首帧瞬收浮层。
 */
@Composable
fun NoteEditorScreen(
    route: SujiRoute.Editor,
    session: AppSessionState,
    allNotes: List<NoteMetadata>,
    derivedHome: HomeDerivedData,
    vm: AppSessionViewModel,
    dismissOverlaysSignal: Int,
    isExiting: Boolean = false,
    isSwipingBack: Boolean = false,
    onRegisterFlush: (() -> Unit) -> Unit,
    onCloseToHome: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val uiScope = rememberCoroutineScope()
    val dockHaze = remember { HazeState() }
    val bodyScroll = rememberScrollState()
    val mdFocusRequester = remember { FocusRequester() }
    val flags = remember(route.sessionKey) { EditorOverlayFlags() }

    val controller = remember(route.sessionKey) {
        val initialMeta = if (route.noteId.isNotBlank()) allNotes.firstOrNull { it.id == route.noteId } else null
        EditorSessionController(
            route, initialMeta, session.config.defaultViewMode, session.freshDraftNoteId, vm.repo, vm.viewModelScope,
            vm::bindMaterializedDraftId, vm::scheduleReloadNotes, vm::patchSavedNote, vm::requestSetNotePrivacy, vm::showToast
        )
    }
    var slashUsage by remember(route.sessionKey, controller.isPlain) { mutableStateOf<Map<String, SlashUsageEntry>>(emptyMap()) }
    LaunchedEffect(route.sessionKey, controller.isPlain) {
        val scope = if (controller.isPlain) SlashCommandScope.PLAIN else SlashCommandScope.MARKDOWN
        slashUsage = withContext(Dispatchers.IO) { SlashUsageStore.load(context, scope) }
    }

    fun clearAndDismiss(clearInput: Boolean = false) {
        flags.closeAll()
        if (clearInput) { focusManager.clearFocus(force = true); keyboardController?.hide() }
    }

    fun leaveEditor() {
        clearAndDismiss(clearInput = true)
        controller.flushBeforeExit()
        onCloseToHome()
    }

    LaunchedEffect(route.sessionKey) { controller.loadInitial(session.config.renderHtmlMarkdown) }
    LaunchedEffect(controller.noteId, allNotes, session.config.renderHtmlMarkdown) {
        if (controller.noteId.isNotBlank()) controller.syncExternalMetadata(allNotes.firstOrNull { it.id == controller.noteId }, session.config.renderHtmlMarkdown)
    }
    LaunchedEffect(dismissOverlaysSignal) { if (dismissOverlaysSignal > 0) clearAndDismiss(clearInput = false) }
    LaunchedEffect(isSwipingBack) { controller.setSwipeTransitionActive(isSwipingBack) }
    DisposableEffect(controller) {
        onRegisterFlush { controller.flushBeforeExit() }
        onDispose { controller.flushBeforeExit() }
    }
    EditorPauseFlushEffect(controller)

    val media = rememberEditorMediaActions(controller, vm, uiScope, ::clearAndDismiss)
    val activeSlash = if (controller.isPlain) flags.plainSlash?.second else flags.mdSlash
    val slashItems = remember(activeSlash, controller.isPlain, slashUsage) {
        if (activeSlash == null) emptyList()
        else SlashCommandEngine.filterCommands(
            if (controller.isPlain) SlashCommandScope.PLAIN else SlashCommandScope.MARKDOWN,
            activeSlash.query,
            slashUsage
        )
    }

    BackHandler { if (!flags.consumeBackStep()) leaveEditor() }

    Box(modifier = modifier.fillMaxSize()) {
        NoteEditorMainCanvas(
            controller = controller,
            session = session,
            derivedHome = derivedHome,
            vm = vm,
            flags = flags,
            bodyScroll = bodyScroll,
            mdFocusRequester = mdFocusRequester,
            dockHaze = dockHaze,
            dismissSignal = dismissOverlaysSignal,
            onPasteClipboardImage = media.pasteImage,
            onPreviewImageFullscreen = media.openLightbox,
            onAnnotateImage = media.openAnnotator,
            onClearDismiss = ::clearAndDismiss,
            onLeave = ::leaveEditor,
            onCloseToHome = onCloseToHome
        )
        NoteEditorOverlaysHost(
            controller = controller,
            session = session,
            derivedHome = derivedHome,
            vm = vm,
            bodyScroll = bodyScroll,
            dockHaze = dockHaze,
            tagBarEditing = flags.tagEditing,
            hasSelectedImage = flags.selectedImageKey != null,
            isExiting = isExiting,
            isSwipingBack = isSwipingBack,
            slashItems = slashItems,
            slashUsage = slashUsage,
            moreMenuOpen = flags.moreMenu,
            privacySheetOpen = flags.privacySheet,
            moveCategoryOpen = flags.moveCategory,
            insertLinkOpen = flags.insertLink,
            onDismissMore = { flags.moreMenu = false },
            onDismissPrivacy = { flags.privacySheet = false },
            onDismissMoveCategory = { flags.moveCategory = false },
            onDismissInsertLink = { flags.insertLink = false },
            onDismissSlash = { flags.mdSlash = null; flags.plainSlash = null },
            onSelectSlash = { item ->
                val sc = if (controller.isPlain) SlashCommandScope.PLAIN else SlashCommandScope.MARKDOWN
                slashUsage = SlashUsageStore.record(context, sc, item.id, slashUsage)
                executeSlashItem(item, controller, flags, media.pickImage, media.pasteImage, media.recordVoice)
            },
            onOpenMoveCategory = { clearAndDismiss(); flags.moveCategory = true },
            onOpenInsertLink = { flags.insertLink = true },
            onOpenPoster = media.openPoster,
            onRecordVoice = media.recordVoice,
            onEnterEditAtEnd = { clearAndDismiss(); controller.switchMarkdownMode(MarkdownViewMode.EDIT, focusAtEnd = true) },
            onPickImage = media.pickImage,
            onPasteImage = media.pasteImage,
            onImeDone = {
                clearAndDismiss(clearInput = true)
                controller.saveNowAsync(manual = false)
                if (!controller.isPlain) controller.switchMarkdownMode(MarkdownViewMode.PREVIEW)
            },
            onOpenSettings = onOpenSettings,
            onDeleteNote = {
                val id = controller.noteId
                if (id.isNotBlank()) { controller.markDeletedSkipFlush(); vm.noteActions.softDeleteNote(id); onCloseToHome() }
            }
        )
    }
}

@Composable
private fun EditorPauseFlushEffect(controller: EditorSessionController) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                controller.flushOnPause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

@Composable
private fun NoteEditorMainCanvas(
    controller: EditorSessionController,
    session: AppSessionState,
    derivedHome: HomeDerivedData,
    vm: AppSessionViewModel,
    flags: EditorOverlayFlags,
    bodyScroll: ScrollState,
    mdFocusRequester: FocusRequester,
    dockHaze: HazeState,
    dismissSignal: Int,
    onPasteClipboardImage: () -> Unit,
    onPreviewImageFullscreen: (String) -> Unit,
    onAnnotateImage: (String) -> Unit,
    onClearDismiss: (Boolean) -> Unit,
    onLeave: () -> Unit,
    onCloseToHome: () -> Unit
) {
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val bodyLiftPx = with(density) { 7.dp.toPx() }
    val bodyRevealState = animateFloatAsState(
        targetValue = if (controller.isLoading) 0f else 1f,
        animationSpec = tween(190, easing = SujiTokens.EaseSilky),
        label = "editorBodyReveal"
    )
    var canvasRootOffset by remember { mutableStateOf(Offset.Zero) }
    var tagBarBoundsInRoot by remember { mutableStateOf<Rect?>(null) }
    var titleFocused by remember { mutableStateOf(false) }
    var bodyFocused by remember { mutableStateOf(false) }
    var prevTagEditing by remember { mutableStateOf(false) }

    // 仅在标签编辑由 true -> false 收起时，等待焦点交接完成，若未落入标题/正文则自动清焦收键（绝不干扰新草稿首帧自动聚焦）
    LaunchedEffect(flags.tagEditing) {
        val wasEditing = prevTagEditing
        prevTagEditing = flags.tagEditing
        if (wasEditing && !flags.tagEditing) {
            withFrameNanos { }
            withFrameNanos { }
            if (!flags.tagEditing && !titleFocused && !bodyFocused) {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
        }
    }

    LaunchedEffect(bodyScroll) {
        snapshotFlow { bodyScroll.isScrollInProgress }.collect { scrolling ->
            if (scrolling && flags.tagEditing) flags.tagEditing = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .hazeSource(dockHaze)
            .onGloballyPositioned { canvasRootOffset = it.positionInRoot() }
            .dismissTagEditingOnOutsideTouchOrDrag(
                enabled = flags.tagEditing,
                readCanvasRootOffset = { canvasRootOffset },
                readTagBarBoundsInRoot = { tagBarBoundsInRoot },
                onDismiss = { flags.tagEditing = false }
            )
    ) {
        // 编辑页内无任何卡片玻璃读取 bgHaze，传 null 省去整屏冗余离屏图层
        PaperBackgroundLayer(bgHazeState = null)
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            EditorChromeHeader(
                controller = controller,
                session = session,
                derivedHome = derivedHome,
                vm = vm,
                flags = flags,
                bodyScroll = bodyScroll,
                dismissSignal = dismissSignal,
                titleFocused = titleFocused,
                isEditorFocused = titleFocused || bodyFocused,
                onClearDismiss = onClearDismiss,
                onLeave = onLeave,
                onCloseToHome = onCloseToHome,
                onTitleFocusChanged = { focused ->
                    titleFocused = focused
                    if (focused && flags.tagEditing) flags.tagEditing = false
                },
                onTagBarBoundsChanged = { tagBarBoundsInRoot = it }
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val r = bodyRevealState.value
                        alpha = r
                        translationY = (1f - r) * bodyLiftPx
                    }
            ) {
                val bodyEditable = controller.isPlain || controller.markdownMode == MarkdownViewMode.EDIT
                EditorImagePasteScope(
                    enabled = bodyEditable,
                    allowHostReceive = bodyEditable && !flags.tagEditing,
                    onImageBytesPasted = controller::insertImageBytes,
                    onPasteFromSystemClipboard = onPasteClipboardImage
                ) {
                    NoteEditorScrollBody(
                        controller = controller,
                        session = session,
                        vm = vm,
                        bodyScroll = bodyScroll,
                        mdFocusRequester = mdFocusRequester,
                        dockHaze = dockHaze,
                        tagBarEditing = flags.tagEditing,
                        selectedImageKey = flags.selectedImageKey,
                        onSelectImageKey = { flags.selectedImageKey = it },
                        onPreviewImageFullscreen = onPreviewImageFullscreen,
                        onAnnotateImage = onAnnotateImage,
                        onMdSlashTrigger = { flags.mdSlash = it },
                        onPlainSlashTrigger = { bId, t -> flags.plainSlash = if (bId != null && t != null) bId to t else null },
                        onBodyFocusChanged = { focused ->
                            bodyFocused = focused
                            if (focused && flags.tagEditing) flags.tagEditing = false
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorChromeHeader(
    controller: EditorSessionController,
    session: AppSessionState,
    derivedHome: HomeDerivedData,
    vm: AppSessionViewModel,
    flags: EditorOverlayFlags,
    bodyScroll: ScrollState,
    dismissSignal: Int,
    titleFocused: Boolean,
    isEditorFocused: Boolean,
    onClearDismiss: (Boolean) -> Unit,
    onLeave: () -> Unit,
    onCloseToHome: () -> Unit,
    onTitleFocusChanged: (Boolean) -> Unit,
    onTagBarBoundsChanged: (Rect) -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    EditorTopBar(
        isPlain = controller.isPlain,
        markdownMode = controller.markdownMode,
        saveState = controller.saveState,
        canUndo = controller.canUndo,
        canRedo = controller.canRedo,
        isEditorFocused = isEditorFocused,
        floatingBubbleEnabled = session.floatingBubbleEnabled,
        moreMenuOpen = flags.moreMenu,
        onBack = onLeave,
        onRetrySave = { controller.saveNowAsync(manual = false) },
        onUndo = { onClearDismiss(false); controller.undo() },
        onRedo = { onClearDismiss(false); controller.redo() },
        onCollapseToBubble = {
            onClearDismiss(true)
            controller.saveNowAsync(manual = false)
            EditorMediaIo.collapseToFloatingBubble(context, vm::showToast)
        },
        onToggleMarkdownMode = {
            onClearDismiss(false)
            if (controller.markdownMode == MarkdownViewMode.EDIT) {
                focusManager.clearFocus(force = true); keyboardController?.hide()
                controller.switchMarkdownMode(MarkdownViewMode.PREVIEW)
            } else {
                controller.switchMarkdownMode(MarkdownViewMode.EDIT, focusAtEnd = true)
            }
        },
        onToggleMoreMenu = {
            val next = !flags.moreMenu
            onClearDismiss(next)
            flags.moreMenu = next
        }
    )
    // 1:1 v3.2.2：标题、元信息、隐私胶囊与印签条首帧即随页展开且固定在顶栏下方；仅 Markdown 纯预览阅读态滚动正文时平滑收起元信息行与印签条
    if (!controller.noteNotFound) {
        val isMarkdownPreview = !controller.isPlain && controller.markdownMode == MarkdownViewMode.PREVIEW
        val isPureReading = isMarkdownPreview && !titleFocused && !flags.tagEditing
        val collapseEligible = isPureReading && !controller.isLoading && controller.previewFocusRequest == null
        val collapseMetaRows = rememberPreviewHeaderCollapsed(eligible = collapseEligible, scrollState = bodyScroll)
        EditorMetaHeader(
            title = controller.title,
            updatedAt = controller.updatedAt,
            readWordCount = { controller.wordCount },
            category = controller.category,
            pinned = controller.pinned,
            privacy = controller.privacy,
            tags = controller.tags,
            allNotebookTags = derivedHome.allNotebookTags,
            tagEditing = flags.tagEditing,
            dismissSignal = dismissSignal,
            onTitleChange = controller::onTitleChange,
            onTitleNext = {
                if (!controller.isPlain) {
                    controller.switchMarkdownMode(MarkdownViewMode.EDIT, focusAtEnd = true)
                } else {
                    val first = controller.plainBlocks.firstOrNull { it is PlainBlock.Text } as? PlainBlock.Text
                    if (first != null) controller.requestPlainFocus(first.id, first.text.length)
                }
            },
            onTitleFocusChanged = onTitleFocusChanged,
            onTogglePin = controller::togglePin,
            onOpenPrivacySheet = { onClearDismiss(true); flags.privacySheet = true },
            onChangeTags = controller::updateTags,
            onClickTag = { tag ->
                controller.flushBeforeExit(); vm.homeFilter.clearTags(); vm.homeFilter.toggleTag(tag); onCloseToHome()
            },
            onTagEditingChanged = { editing ->
                flags.tagEditing = editing
                if (editing) { flags.moreMenu = false; flags.privacySheet = false }
            },
            onTagBarBoundsChanged = onTagBarBoundsChanged,
            isEditingFocused = isEditorFocused,
            pureReadingMode = isPureReading,
            collapseMetaRows = collapseMetaRows,
            readingWidth = session.readingWidth,
            modifier = Modifier.pointerInput(flags.selectedImageKey) {
                if (flags.selectedImageKey != null) {
                    detectTapGestures { flags.selectedImageKey = null }
                }
            }
        )
    }
}
