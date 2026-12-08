package com.suji.notes.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOut
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.about.AboutScreen
import com.suji.notes.ui.design.SujiSwipeBackContainer
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.editor.NoteEditorScreen
import com.suji.notes.ui.home.CategoryBrowserScreen
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.settings.SettingsScreen
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.EditorAnchorOrigin
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.state.HomeFilterQuery
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.state.SujiToastState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import com.suji.notes.ui.trash.TrashScreen
import kotlin.math.roundToInt

/**
 * 顶层全屏子页路由叠层（分类浏览 / 双引擎编辑器 / 正式设置页 / 回收站 / 关于页）：
 * - 笔记打开采用专属柔润共享展开曲线（微幅弹性放大 + 宣纸轻盈浮升 + 卡片 22dp 圆角向全屏舒展）；
 * - 所有全屏子页侧滑关闭一律切 `ExitTransition.None`（严守 DEV_NOTES 第 25 条），杜绝离屏退场倒拉残影。
 */
@Composable
internal fun SujiSubpageOverlays(
    session: AppSessionState,
    allNotes: List<NoteMetadata>,
    filterQuery: HomeFilterQuery,
    derivedHome: HomeDerivedData,
    vaultOpen: Boolean,
    swipeBlocked: Boolean = false,
    vm: AppSessionViewModel,
    swipeProgress: MutableFloatState
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var editorDismissSignal by remember { mutableIntStateOf(0) }
    var cachedEditorRoute by remember { mutableStateOf<SujiRoute.Editor?>(null) }
    var editorClosedBySwipe by remember { mutableStateOf(false) }
    var editorSwipingBack by remember { mutableStateOf(false) }
    val pendingEditorFlush = remember { arrayOfNulls<() -> Unit>(1) }
    val currentEditor = session.route as? SujiRoute.Editor
    if (currentEditor != null) {
        cachedEditorRoute = currentEditor
        editorClosedBySwipe = false
    }
    LaunchedEffect(currentEditor?.navigationKey) {
        editorSwipingBack = false
    }

    val editorAnchor = (currentEditor ?: cachedEditorRoute)?.anchor ?: EditorAnchorOrigin.Center
    val editorOrigin = remember(editorAnchor) { editorAnchor.toTransformOrigin() }

    // 纯 GPU 象限锚点缩放 + 双向象限位移 + 速敛淡入（290ms EaseSilky 舒缓减速，0 额外图层、0 逐帧圆角蒙版重建以稳守 120Hz）
    val editorEnter = remember(editorOrigin) {
        scaleIn(
            initialScale = 0.78f,
            transformOrigin = editorOrigin,
            animationSpec = tween(290, easing = SujiTokens.EaseSilky)
        ) +
            slideIn(
                initialOffset = {
                    IntOffset(
                        ((editorOrigin.pivotFractionX - 0.5f) * it.width * 0.16f).roundToInt(),
                        ((editorOrigin.pivotFractionY - 0.5f) * it.height * 0.14f).roundToInt()
                    )
                },
                animationSpec = tween(290, easing = SujiTokens.EaseSilky)
            ) +
            fadeIn(tween(110, easing = SujiTokens.EaseOut))
    }
    val editorExit = remember(editorOrigin) {
        scaleOut(
            targetScale = 0.80f,
            transformOrigin = editorOrigin,
            animationSpec = tween(240, easing = SujiTokens.EaseSilky)
        ) +
            slideOut(
                targetOffset = {
                    IntOffset(
                        ((editorOrigin.pivotFractionX - 0.5f) * it.width * 0.14f).roundToInt(),
                        ((editorOrigin.pivotFractionY - 0.5f) * it.height * 0.12f).roundToInt()
                    )
                },
                animationSpec = tween(240, easing = SujiTokens.EaseSilky)
            ) +
            fadeOut(tween(170, easing = SujiTokens.EaseOut))
    }

    SwipeableSubpageOverlay(
        visible = session.route == SujiRoute.CategoryBrowser,
        swipeEnabled = !swipeBlocked,
        swipeProgress = swipeProgress,
        onClose = vm::navigateHome
    ) {
        CategoryBrowserScreen(
            scopedNotes = derivedHome.scopedNotes,
            categories = session.categories,
            activeCategory = filterQuery.selectedCategory,
            onSelectCategory = vm.homeFilter::selectCategory,
            onCreateNoteInCategory = { cat -> vm.createNewNote(categoryOverride = cat) },
            onCreateCategory = { vm.noteActions.createCategory(it) },
            onRenameCategory = vm::renameCategory,
            onDeleteCategory = vm::deleteCategory,
            onClose = vm::navigateHome
        )
    }

    AnimatedVisibility(
        visible = session.route is SujiRoute.Editor,
        enter = editorEnter,
        exit = if (editorClosedBySwipe) ExitTransition.None else editorExit
    ) {
        val editorRoute = cachedEditorRoute ?: return@AnimatedVisibility
        SujiSwipeBackContainer(
            enabled = !swipeBlocked,
            onProgressChange = { swipeProgress.floatValue = it },
            onSwipeLock = {
                editorSwipingBack = true
                editorDismissSignal++
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            },
            onSwipeCancel = { editorSwipingBack = false },
            onClose = {
                editorClosedBySwipe = true
                pendingEditorFlush[0]?.invoke()
                vm.navigateHome(skipEmptyDraftDiscard = true)
            }
        ) {
            NoteEditorScreen(
                route = editorRoute,
                session = session,
                allNotes = allNotes,
                derivedHome = derivedHome,
                vm = vm,
                dismissOverlaysSignal = editorDismissSignal,
                isExiting = session.route !is SujiRoute.Editor,
                isSwipingBack = editorSwipingBack,
                onRegisterFlush = { pendingEditorFlush[0] = it },
                onCloseToHome = { vm.navigateHome(skipEmptyDraftDiscard = true) },
                onOpenSettings = { vm.navigateTo(SujiRoute.Settings) }
            )
        }
    }

    SwipeableSubpageOverlay(
        visible = session.route == SujiRoute.Settings,
        swipeEnabled = !swipeBlocked,
        swipeProgress = swipeProgress,
        onClose = vm::navigateHome
    ) {
        SettingsScreen(
            session = session,
            allNotes = allNotes,
            vm = vm,
            onBack = vm::navigateHome
        )
    }

    SwipeableSubpageOverlay(
        visible = session.route == SujiRoute.Trash,
        swipeEnabled = !swipeBlocked,
        swipeProgress = swipeProgress,
        onClose = vm::navigateHome
    ) {
        TrashScreen(
            vaultOpen = vaultOpen,
            repo = vm.repo,
            onNotesChanged = vm::scheduleReloadNotes,
            onToast = vm::showToast,
            onBack = vm::navigateHome
        )
    }

    SwipeableSubpageOverlay(
        visible = session.route == SujiRoute.About,
        swipeEnabled = !swipeBlocked,
        swipeProgress = swipeProgress,
        onClose = vm::navigateHome
    ) {
        AboutScreen(
            onToast = vm::showToast,
            onBack = vm::navigateHome
        )
    }
}

@Composable
private fun SwipeableSubpageOverlay(
    visible: Boolean,
    swipeProgress: MutableFloatState,
    onClose: () -> Unit,
    swipeEnabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var closedBySwipe by remember { mutableStateOf(false) }
    if (visible) closedBySwipe = false

    val slideEnter = remember {
        slideInHorizontally(tween(SujiTokens.RouteAnimDurationMs, easing = SujiTokens.EaseOut)) { it / 3 } +
            fadeIn(tween(180, easing = SujiTokens.EaseOut))
    }
    val slideExit = remember {
        slideOutHorizontally(tween(200, easing = SujiTokens.EaseOut)) { it / 3 } +
            fadeOut(tween(160, easing = SujiTokens.EaseOut))
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideEnter,
        exit = if (closedBySwipe) ExitTransition.None else slideExit
    ) {
        BackHandler(onBack = onClose)
        SujiSwipeBackContainer(
            enabled = swipeEnabled,
            onProgressChange = { swipeProgress.floatValue = it },
            onSwipeLock = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            },
            onClose = {
                closedBySwipe = true
                onClose()
            },
            content = content
        )
    }
}

@Composable
internal fun BoxScope.SujiGlobalToast(
    toast: SujiToastState?,
    onDismiss: () -> Unit = {}
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    var cachedToast by remember { mutableStateOf<SujiToastState?>(null) }
    if (toast != null && toast.message.isNotBlank()) cachedToast = toast

    AnimatedVisibility(
        visible = toast != null && toast.message.isNotBlank(),
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(180)),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = 82.dp, start = 20.dp, end = 20.dp)
    ) {
        val shown = cachedToast ?: return@AnimatedVisibility
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(colors.ink.copy(alpha = 0.90f))
                .padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = shown.message,
                color = colors.paper,
                fontSize = 12.5.sp,
                maxLines = 2,
                modifier = Modifier.weight(1f, fill = false)
            )
            val actionLabel = shown.actionLabel
            val onAction = shown.onAction
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(colors.paper.copy(alpha = 0.16f))
                        .clickable {
                            haptics.confirm()
                            onDismiss()
                            onAction()
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = actionLabel,
                        style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, colors.paper, FontWeight.SemiBold),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}
