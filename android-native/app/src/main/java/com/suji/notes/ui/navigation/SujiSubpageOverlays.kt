package com.suji.notes.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.about.AboutScreen
import com.suji.notes.ui.design.SujiSwipeBackContainer
import com.suji.notes.ui.editor.NoteEditorScreen
import com.suji.notes.ui.home.CategoryBrowserScreen
import com.suji.notes.ui.settings.SettingsScreen
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.state.HomeFilterQuery
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.theme.LocalSujiColors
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

    // 纯 GPU 缩放 + 轻盈微浮升 + 速敛淡入（145ms 结束半透明合成，移除逐帧全屏圆角蒙版重建以稳守 120Hz）
    val editorEnter = remember {
        scaleIn(initialScale = 0.955f, animationSpec = spring(dampingRatio = 0.90f, stiffness = 400f)) +
            slideIn(
                initialOffset = { IntOffset((it.width * 0.03f).roundToInt(), (it.height * 0.02f).roundToInt()) },
                animationSpec = spring(dampingRatio = 0.94f, stiffness = 420f)
            ) +
            fadeIn(tween(145, easing = SujiTokens.EaseSilky))
    }
    val editorExit = remember {
        scaleOut(targetScale = 0.965f, animationSpec = tween(195, easing = SujiTokens.EaseSilky)) +
            slideOut(
                targetOffset = { IntOffset((it.width * 0.03f).roundToInt(), (it.height * 0.018f).roundToInt()) },
                animationSpec = tween(195, easing = SujiTokens.EaseSilky)
            ) +
            fadeOut(tween(150, easing = SujiTokens.EaseOut))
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
internal fun BoxScope.SujiGlobalToast(message: String?) {
    val colors = LocalSujiColors.current
    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(180)),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = 82.dp, start = 20.dp, end = 20.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(colors.ink.copy(alpha = 0.88f))
                .padding(horizontal = 16.dp, vertical = 9.dp)
        ) {
            Text(text = message.orEmpty(), color = colors.paper, fontSize = 12.5.sp, maxLines = 2)
        }
    }
}
