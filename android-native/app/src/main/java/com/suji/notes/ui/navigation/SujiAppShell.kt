package com.suji.notes.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import com.suji.notes.R
import com.suji.notes.core.ListLayoutMode
import com.suji.notes.core.LocalSujiResources
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiSwipeBackContainer
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import com.suji.notes.ui.home.HomeActions
import com.suji.notes.ui.home.HomeScreen
import com.suji.notes.ui.home.TagOrganizerEngine
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.state.HomeFilterQuery
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.state.SyncUiState
import com.suji.notes.ui.state.VaultUiState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import com.suji.notes.ui.vault.VaultLockDialog

/**
 * 素记根导航与动效壳：
 * - 底层常驻公开主页永不卸载，开页/返回采用纯 GPU 弹性景深呼吸缩放与柔和暗幕（零重组零硬跳）；
 * - 暗匣独立双层滑返透出普通主页（严格遵守 DEV_NOTES 第 20 条）；
 * - 顶层子页与笔记展开由 `SujiSubpageOverlays` 承接。
 */
@Composable
fun SujiAppShell(
    vm: AppSessionViewModel,
    modifier: Modifier = Modifier
) {
    val session by vm.session.collectAsState()
    val allNotes by vm.allNotes.collectAsState()
    val filterQuery by vm.homeFilter.query.collectAsState()
    val derivedHome by vm.homeFilter.derived.collectAsState()
    val publicDerived by vm.homeFilter.publicDerived.collectAsState()
    val syncState by vm.sync.state.collectAsState()
    val vaultState by vm.vault.state.collectAsState()
    val mediaState by vm.media.state.collectAsState()
    val overlayHaze = remember { HazeState() }
    val colors = LocalSujiColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val swipeProgress = remember { mutableFloatStateOf(0f) }
    val vaultSwipeProgress = remember { mutableFloatStateOf(0f) }
    val hasSubpage = session.route != SujiRoute.Home
    val vaultOpen = vaultState.inVaultView && vaultState.vaultUnlocked

    val subpageDepth = rememberDepthAnimatable(
        active = hasSubpage,
        swipeProgress = swipeProgress,
        openDamping = 0.90f,
        openStiffness = 280f,
        closeDurationMs = 230
    )
    val vaultDepth = rememberDepthAnimatable(
        active = vaultOpen,
        swipeProgress = vaultSwipeProgress,
        openDamping = 0.90f,
        openStiffness = 360f,
        closeDurationMs = 200
    )
    val depthScrimVisible by remember { derivedStateOf { subpageDepth.value > 0.005f } }
    var homeDismissSignal by remember { mutableIntStateOf(0) }
    // 根级 overlayHaze 仅在全局录音灵动条显示及退场窗口期挂载，平时免除整屏额外离屏图层开销
    var overlayHazeActive by remember { mutableStateOf(false) }

    LaunchedEffect(mediaState.voiceRecordingOpen) {
        if (mediaState.voiceRecordingOpen) {
            overlayHazeActive = true
        } else if (overlayHazeActive) {
            delay(280L)
            overlayHazeActive = false
        }
    }
    val routeNavKey = session.route.navigationKey
    LaunchedEffect(routeNavKey) {
        focusManager.clearFocus(force = true)
        if (session.route !is SujiRoute.Editor) {
            keyboardController?.hide()
        }
        if (session.route != SujiRoute.Home) {
            homeDismissSignal++
        }
    }

    // 屏蔽 route / toast / freshDraftNoteId 变化并保持严格 === 引用稳定，避免退回首页或弹 Toast 时 HomeScreen 整树重组
    val stableHomeSessionRef = remember { arrayOfNulls<AppSessionState>(1) }
    val normalizedHomeSession = session.copy(route = SujiRoute.Home, toast = null, freshDraftNoteId = null)
    val stableHomeSession = stableHomeSessionRef[0]?.takeIf { it == normalizedHomeSession }
        ?: normalizedHomeSession.also { stableHomeSessionRef[0] = it }

    Box(modifier = modifier.fillMaxSize().background(colors.paper)) {
        val posterLoadFailedMsg = sujiString(R.string.tr_poster_render_failed)
        val homeActions = rememberHomeActions(vm, filterQuery.listLayout, posterLoadFailedMsg)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (overlayHazeActive) Modifier.hazeSource(overlayHaze) else Modifier)
        ) {
            // 1. 底层常驻普通公开首页（平滑景深呼吸缩放，左/右滑落锁或返回实时 1:1 透出，零硬跳零重组）
            val publicVaultState = remember { VaultUiState() }
            val publicFilter = remember(vaultOpen, filterQuery) {
                if (vaultOpen) HomeFilterQuery(listLayout = filterQuery.listLayout) else filterQuery
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val subDepth = (subpageDepth.value * (1f - swipeProgress.floatValue)).coerceIn(0f, 1f)
                        val vDepth = (vaultDepth.value * (1f - vaultSwipeProgress.floatValue)).coerceIn(0f, 1f)
                        val depth = maxOf(subDepth, vDepth)
                        if (depth > 0.0005f) {
                            val s = 1f - 0.030f * depth
                            scaleX = s
                            scaleY = s
                        }
                    }
            ) {
                HomeScreen(
                    session = stableHomeSession,
                    filterQuery = publicFilter,
                    derivedHome = publicDerived,
                    syncState = syncState,
                    vaultState = publicVaultState,
                    actions = homeActions,
                    dismissSignal = homeDismissSignal,
                    isHomeVisible = !hasSubpage && !vaultOpen
                )
            }

            // 2. 私密暗匣独立滑返层（叠加于普通主页之上，左/右滑落锁直接平滑露出底层普通主页与渐淡暗幕）
            VaultHomeOverlay(
                vaultOpen = vaultOpen,
                subpageDepth = { (subpageDepth.value * (1f - swipeProgress.floatValue)).coerceIn(0f, 1f) },
                hasSubpage = hasSubpage || mediaState.hasBlockingOverlay,
                session = stableHomeSession,
                filterQuery = filterQuery,
                derivedHome = derivedHome,
                syncState = syncState,
                vaultState = vaultState,
                actions = homeActions,
                vaultSwipeProgress = vaultSwipeProgress,
                onLockVault = { vm.lockVaultIfNeeded(notifyToast = true) }
            )

            // 3. 子页景深暗幕（derivedStateOf + drawBehind，转场全程零重组零瞬闪）
            if (hasSubpage || depthScrimVisible) {
                val baseDim = if (colors.isDark) 0.34f else 0.13f
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            val a = (baseDim * subpageDepth.value * (1f - swipeProgress.floatValue)).coerceIn(0f, 0.45f)
                            if (a > 0.001f) drawRect(Color.Black.copy(alpha = a))
                        }
                )
            }

            // 4. 顶层滑入/展开子页
            SujiSubpageOverlays(
                session = session,
                allNotes = allNotes,
                filterQuery = filterQuery,
                derivedHome = derivedHome,
                vaultOpen = vaultOpen,
                swipeBlocked = mediaState.hasBlockingOverlay,
                vm = vm,
                swipeProgress = swipeProgress
            )
        }

        // 5. 暗匣生物识别 / PIN 锁弹窗
        vaultState.dialogMode?.let { mode ->
            VaultLockDialog(
                mode = mode,
                storedPinHash = session.config.vaultPinHash,
                contextHint = vaultState.contextHint,
                onUnlockSuccess = vm::onVaultUnlocked,
                onSavePinHash = vm::onVaultPinSaved,
                onDismiss = vm.vault::dismissDialog
            )
        }

        // 6. 全局语音速记条 / 多图高清灯箱 / 涂鸦标注 / 通栏宣纸长图
        SujiMediaOverlays(vm = vm, session = session, mediaState = mediaState, overlayHaze = overlayHaze)

        // 7. 全局轻提示 Toast（置于所有浮层之上，确保灯箱/标注/长图内反馈清晰可见）
        SujiGlobalToast(toast = session.toast, onDismiss = vm::dismissToast)
    }
}

@Composable
private fun rememberDepthAnimatable(
    active: Boolean,
    swipeProgress: MutableFloatState,
    openDamping: Float,
    openStiffness: Float,
    closeDurationMs: Int
): Animatable<Float, AnimationVector1D> {
    val depth = remember { Animatable(0f) }
    LaunchedEffect(active) {
        if (active) {
            swipeProgress.floatValue = 0f
            depth.animateTo(1f, spring(dampingRatio = openDamping, stiffness = openStiffness))
        } else {
            val visualDepth = (depth.value * (1f - swipeProgress.floatValue)).coerceIn(0f, 1f)
            depth.snapTo(visualDepth)
            swipeProgress.floatValue = 0f
            if (visualDepth > 0.005f) {
                depth.animateTo(0f, tween(closeDurationMs, easing = SujiTokens.EaseSilky))
            } else {
                depth.snapTo(0f)
            }
        }
    }
    return depth
}

@Composable
private fun rememberHomeActions(
    vm: AppSessionViewModel,
    listLayout: ListLayoutMode,
    posterLoadFailedMsg: String
): HomeActions {
    val res = LocalSujiResources.current ?: LocalContext.current.resources
    return remember(vm, listLayout, posterLoadFailedMsg, res) {
        HomeActions(
            resolveCoverFile = vm.repo::resolveMediaFile,
            onSelectNote = { id, anchor -> vm.openNote(id, anchor = anchor) },
            onCreateNote = { kind, cat -> vm.createNewNote(kind, cat) },
            onCreateQuickThought = { rawText ->
                val inVault = vm.vault.state.value.inVaultView && vm.vault.state.value.vaultUnlocked
                vm.noteActions.createQuickThought(
                    rawText = rawText,
                    defaultNoteKind = vm.session.value.defaultNoteKind,
                    category = vm.homeFilter.query.value.selectedCategory,
                    inVault = inVault,
                    savedToast = res.getString(R.string.tr_quick_thought_saved_toast),
                    savedVaultToast = res.getString(R.string.tr_quick_thought_saved_vault_toast),
                    failedToastTemplate = { reason -> res.getString(R.string.tr_quick_thought_save_failed, reason) }
                )
            },
            onTogglePin = vm.noteActions::togglePin,
            onSaveTags = vm.noteActions::setTags,
            onMoveCategory = vm.noteActions::moveNoteCategory,
            onSetPrivacy = vm::requestSetNotePrivacy,
            onDeleteNote = vm.noteActions::softDeleteNote,
            onOpenPoster = { note -> vm.media.openPosterFromNoteId(note.id, posterLoadFailedMsg) },
            onCreateCategory = { vm.noteActions.createCategory(it) },
            onRenameCategory = vm::renameCategory,
            onDeleteCategory = vm::deleteCategory,
            onImportMarkdownFile = { path, cat ->
                vm.noteActions.importMarkdown(path, cat) { note -> vm.openNote(note.id) }
            },
            onExportMarkdownFile = vm.noteActions::exportMarkdown,
            onSearchQueryChange = vm::updateSearchQuery,
            onSelectCategory = vm.homeFilter::selectCategory,
            onToggleTag = { vm.homeFilter.toggleTag(it) },
            onClearTags = vm.homeFilter::clearTags,
            onToggleTagMultiSelect = vm.homeFilter::toggleTagMultiSelect,
            onTogglePinTag = { tag ->
                val inVault = vm.vault.state.value.inVaultView && vm.vault.state.value.vaultUnlocked
                vm.noteActions.togglePinTag(
                    tag = tag,
                    currentPinned = vm.homeFilter.currentPinnedTags(inVault),
                    vaultOnly = inVault,
                    pinnedToast = res.getString(R.string.tr_tags_toast_pinned, tag),
                    unpinnedToast = res.getString(R.string.tr_tags_toast_unpinned, tag),
                    onApplied = { vm.homeFilter.updateScopedPinnedTags(inVault, it) }
                )
            },
            onMovePinnedTag = { tag, delta ->
                val inVault = vm.vault.state.value.inVaultView && vm.vault.state.value.vaultUnlocked
                vm.noteActions.movePinnedTag(
                    tag = tag,
                    delta = delta,
                    currentPinned = vm.homeFilter.currentPinnedTags(inVault),
                    vaultOnly = inVault,
                    onApplied = { vm.homeFilter.updateScopedPinnedTags(inVault, it) }
                )
            },
            onRenameTag = { oldTag, newTag, includeChildren, isMerge ->
                val inVault = vm.vault.state.value.inVaultView && vm.vault.state.value.vaultUnlocked
                vm.noteActions.renameGlobalTag(oldTag, newTag, includeChildren, inVault, isMerge) { pinned, affected, merged ->
                    vm.homeFilter.updateScopedPinnedTags(inVault, pinned)
                    vm.homeFilter.replaceSelectedTags(
                        TagOrganizerEngine.remapSelectedTagsAfterRename(
                            vm.homeFilter.query.value.selectedTags,
                            oldTag,
                            newTag,
                            includeChildren
                        )
                    )
                    val msgId = if (merged) R.string.tr_tags_toast_merged else R.string.tr_tags_toast_renamed
                    vm.showToast(res.getString(msgId, newTag, affected))
                }
            },
            onDeleteTag = { tag, includeChildren ->
                val inVault = vm.vault.state.value.inVaultView && vm.vault.state.value.vaultUnlocked
                vm.noteActions.deleteGlobalTag(tag, includeChildren, inVault) { pinned, affected ->
                    vm.homeFilter.updateScopedPinnedTags(inVault, pinned)
                    vm.homeFilter.replaceSelectedTags(
                        TagOrganizerEngine.remapSelectedTagsAfterDelete(
                            vm.homeFilter.query.value.selectedTags,
                            tag,
                            includeChildren
                        )
                    )
                    vm.showToast(res.getString(R.string.tr_tags_toast_deleted, tag, affected))
                }
            },
            onToggleLayout = {
                val next = if (listLayout == ListLayoutMode.WATERFALL) ListLayoutMode.LIST else ListLayoutMode.WATERFALL
                vm.homeFilter.setListLayout(next)
            },
            onTriggerSync = vm.sync::triggerSyncNow,
            onRequestOpenVault = vm::requestOpenVault,
            onLockVault = { vm.lockVaultIfNeeded(notifyToast = true) },
            onQuickVoice = vm::requestQuickVoice,
            onOpenCategories = { vm.navigateTo(SujiRoute.CategoryBrowser) },
            onOpenTrash = { vm.navigateTo(SujiRoute.Trash) },
            onOpenSettings = { vm.navigateTo(SujiRoute.Settings) },
            onOpenAbout = { vm.navigateTo(SujiRoute.About) },
            onToast = vm::showToast
        )
    }
}

@Composable
private fun VaultHomeOverlay(
    vaultOpen: Boolean,
    subpageDepth: () -> Float,
    hasSubpage: Boolean,
    session: AppSessionState,
    filterQuery: HomeFilterQuery,
    derivedHome: HomeDerivedData,
    syncState: SyncUiState,
    vaultState: VaultUiState,
    actions: HomeActions,
    vaultSwipeProgress: MutableFloatState,
    onLockVault: () -> Unit
) {
    val colors = LocalSujiColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var vaultDismissSignal by remember { mutableIntStateOf(0) }
    var vaultTagDrawerOpen by remember { mutableStateOf(false) }
    val enterAnim = remember {
        slideInHorizontally(tween(SujiTokens.RouteAnimDurationMs, easing = SujiTokens.EaseOut)) { it / 3 } +
            fadeIn(tween(180, easing = SujiTokens.EaseOut))
    }

    if (vaultOpen) {
        val baseDim = if (colors.isDark) 0.36f else 0.14f
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val a = (baseDim * (1f - vaultSwipeProgress.floatValue)).coerceIn(0f, 0.45f)
                    if (a > 0.001f) drawRect(Color.Black.copy(alpha = a))
                }
        )
    }

    AnimatedVisibility(visible = vaultOpen, enter = enterAnim, exit = ExitTransition.None) {
        SujiSwipeBackContainer(
            enabled = !hasSubpage && !vaultTagDrawerOpen,
            onProgressChange = { vaultSwipeProgress.floatValue = it },
            onSwipeLock = {
                vaultDismissSignal++
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            },
            onClose = onLockVault
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val depth = subpageDepth()
                        if (depth > 0.0005f) {
                            val s = 1f - 0.034f * depth
                            scaleX = s
                            scaleY = s
                        }
                    }
            ) {
                HomeScreen(
                    session = session,
                    filterQuery = filterQuery,
                    derivedHome = derivedHome,
                    syncState = syncState,
                    vaultState = vaultState,
                    actions = actions,
                    dismissSignal = vaultDismissSignal,
                    isHomeVisible = !hasSubpage,
                    onTagDrawerOpenChange = { vaultTagDrawerOpen = it }
                )
            }
        }
    }
}
