package com.suji.notes.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.design.sujiPressScale
import com.suji.notes.ui.state.HomeFilterEngine
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState

/**
 * 1:1 复刻 v3.0.0~v3.2.2 移动端底部三件套液态玻璃交互舱：
 * 1. 搜索+分类液态玻璃胶囊；2. 真圆形液态玻璃麦克风键；3. 竹青分离式 `+ | ⌃` 新建胶囊。
 */
@Composable
fun HomeBottomDock(
    searchQuery: String,
    activeCategory: String,
    inVaultView: Boolean,
    defaultNoteKind: String,
    createMenuOpen: Boolean,
    dockHaze: HazeState,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChange: (Boolean) -> Unit = {},
    onOpenCategories: () -> Unit,
    onQuickVoice: () -> Unit,
    onCreateDefault: () -> Unit,
    onOpenQuickThought: () -> Unit = {},
    onToggleCreateMenu: (Boolean) -> Unit,
    onCreateMarkdown: () -> Unit,
    onCreatePlain: () -> Unit,
    onImportMarkdown: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    fun clearSearchFocus(hideKeyboard: Boolean = true) {
        focusManager.clearFocus(force = true)
        if (hideKeyboard) keyboardController?.hide()
    }
    val categoryLabel = when {
        activeCategory.isBlank() -> "分类"
        activeCategory == HomeFilterEngine.UNCATEGORIZED_KEY -> sujiString(R.string.tr_main_category_uncategorized)
        else -> activeCategory.substringAfterLast('/')
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (createMenuOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onToggleCreateMenu(false) }
                    )
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                // 随 Android 11+ IME 键盘帧同步平滑上浮，彻底避免软键盘遮挡底部搜索与交互舱
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = SujiTokens.DockHorizontalMargin, vertical = SujiTokens.DockBottomMargin),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AnimatedVisibility(
                visible = createMenuOpen,
                enter = fadeIn(tween(140)) + slideInVertically(tween(170, easing = SujiTokens.EaseOut)) { it / 4 },
                exit = fadeOut(tween(120)) + slideOutVertically(tween(130)) { it / 5 }
            ) {
                CreateNotePopupMenu(
                    defaultNoteKind = defaultNoteKind,
                    dockHaze = dockHaze,
                    onCreateMarkdown = { onToggleCreateMenu(false); onCreateMarkdown() },
                    onCreatePlain = { onToggleCreateMenu(false); onCreatePlain() },
                    onImportMarkdown = { onToggleCreateMenu(false); onImportMarkdown() }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                BottomDockSearchCapsule(
                    searchQuery = searchQuery,
                    categoryLabel = categoryLabel,
                    hasActiveCategory = activeCategory.isNotBlank(),
                    inVaultView = inVaultView,
                    dockHaze = dockHaze,
                    onSearchQueryChange = onSearchQueryChange,
                    onSearchInteract = { if (createMenuOpen) onToggleCreateMenu(false) },
                    onSearchFocusChange = { focused ->
                        if (focused && createMenuOpen) onToggleCreateMenu(false)
                        onSearchFocusChange(focused)
                    },
                    onOpenCategories = { clearSearchFocus(); onOpenCategories() },
                    modifier = Modifier.weight(1f)
                )

                val micInteraction = remember { MutableInteractionSource() }
                SujiGlassSurface(
                    hazeState = dockHaze,
                    shape = CircleShape,
                    enablePrism = false,
                    elevation = 7.dp,
                    modifier = Modifier.size(SujiTokens.DockHeight).sujiPressScale(micInteraction, 0.93f)
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().clickable(micInteraction, LocalIndication.current, role = Role.Button) {
                            clearSearchFocus(); onQuickVoice()
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Mic, "快速语音速记", tint = colors.accent, modifier = Modifier.size(20.dp))
                    }
                }

                BottomDockCreateSplitButton(
                    createMenuOpen = createMenuOpen,
                    // 新建笔记即将切入编辑态，仅清搜索焦点、不发送异步 hideSoftInput 避免与编辑器输入法竞态
                    onCreateDefault = { clearSearchFocus(hideKeyboard = false); onCreateDefault() },
                    onOpenQuickThought = { clearSearchFocus(hideKeyboard = false); onOpenQuickThought() },
                    onToggleMenu = { clearSearchFocus(); onToggleCreateMenu(!createMenuOpen) }
                )
            }
        }
    }
}

@Composable
private fun BottomDockSearchCapsule(
    searchQuery: String,
    categoryLabel: String,
    hasActiveCategory: Boolean,
    inVaultView: Boolean,
    dockHaze: HazeState,
    onSearchQueryChange: (String) -> Unit,
    onSearchInteract: () -> Unit,
    onSearchFocusChange: (Boolean) -> Unit,
    onOpenCategories: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    var searchFocused by remember { mutableStateOf(false) }
    var imeShownDuringFocus by remember { mutableStateOf(false) }
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }

    // 软键盘被返回键或收起键关闭后立刻清除焦点，杜绝搜索光标常驻及回到主页自动弹出输入法
    LaunchedEffect(searchFocused, imeVisible) {
        if (!searchFocused) {
            imeShownDuringFocus = false
        } else if (imeVisible) {
            imeShownDuringFocus = true
        } else if (imeShownDuringFocus) {
            imeShownDuringFocus = false
            focusManager.clearFocus(force = true)
        }
    }

    SujiGlassSurface(
        hazeState = dockHaze,
        shape = RoundedCornerShape(24.dp),
        enablePrism = false,
        elevation = 7.dp,
        modifier = modifier.height(SujiTokens.DockHeight)
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(start = 13.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        onSearchInteract()
                        searchFocusRequester.requestFocus()
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Search, null, tint = colors.inkFaint, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(7.dp))
                SujiSingleLineInput(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    placeholder = "搜索笔记或 #标签…",
                    fontSize = 13.5.sp,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(searchFocusRequester)
                        .onFocusChanged { state ->
                            if (searchFocused != state.isFocused) {
                                searchFocused = state.isFocused
                                onSearchFocusChange(state.isFocused)
                            }
                        }
                )
            }
            if (searchQuery.isNotEmpty()) {
                SujiIconSlot(
                    icon = Icons.Rounded.Close,
                    contentDescription = sujiString(R.string.tr_main_sidebar_clear_search),
                    onClick = { onSearchInteract(); onSearchQueryChange("") },
                    slotWidth = 26.dp,
                    slotHeight = 26.dp,
                    iconSize = 14.dp,
                    tint = colors.inkFaint
                )
            }
            if (!inVaultView) {
                Box(Modifier.padding(horizontal = 5.dp).width(0.75.dp).height(18.dp).background(colors.paperDeep.copy(alpha = 0.65f)))
                Row(
                    modifier = Modifier
                        .height(34.dp)
                        .widthIn(max = 96.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(if (hasActiveCategory) colors.accentMist.copy(alpha = 0.90f) else Color.Transparent)
                        .clickable(role = Role.Button, onClick = onOpenCategories)
                        .padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = if (hasActiveCategory) colors.accent else colors.inkSoft,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = categoryLabel,
                        style = sujiTightTextStyle(
                            fontFamily = fontFamily,
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            color = if (hasActiveCategory) colors.accent else colors.inkSoft,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomDockCreateSplitButton(
    createMenuOpen: Boolean,
    onCreateDefault: () -> Unit,
    onOpenQuickThought: () -> Unit,
    onToggleMenu: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val fabShape = RoundedCornerShape(24.dp)
    val splitInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .height(SujiTokens.DockHeight)
            .sujiPressScale(splitInteraction, 0.95f)
            .clip(fabShape)
            .background(Brush.linearGradient(listOf(colors.accentLight, colors.accent)))
            .border(0.75.dp, Color.White.copy(alpha = 0.26f), fabShape),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .combinedClickable(
                    interactionSource = splitInteraction,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = { haptics.tick(); onCreateDefault() },
                    onLongClick = { haptics.confirm(); onOpenQuickThought() }
                )
                .padding(start = 13.dp, end = 9.dp),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Rounded.Add, sujiString(R.string.tr_main_sidebar_new_note), tint = colors.onAccent, modifier = Modifier.size(21.dp)) }
        Box(Modifier.width(0.8.dp).height(20.dp).background(colors.onAccent.copy(alpha = 0.28f)))
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clickable(splitInteraction, LocalIndication.current, role = Role.Button) { haptics.tick(); onToggleMenu() }
                .padding(start = 6.dp, end = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowUp,
                contentDescription = if (createMenuOpen) "收起菜单" else "选择笔记类型或导入",
                tint = colors.onAccent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CreateNotePopupMenu(
    defaultNoteKind: String,
    dockHaze: HazeState,
    onCreateMarkdown: () -> Unit,
    onCreatePlain: () -> Unit,
    onImportMarkdown: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    SujiGlassSurface(modifier = Modifier.width(232.dp), hazeState = dockHaze, shape = RoundedCornerShape(18.dp), enablePrism = false, elevation = 10.dp) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            CreateNoteMenuItem("Markdown 笔记", "源码与实时预览，支持公式/代码", defaultNoteKind != "plain", onCreateMarkdown)
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            CreateNoteMenuItem("普通笔记", "所见即所得记事本，图片直接显示", defaultNoteKind == "plain", onCreatePlain)
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onImportMarkdown).padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.FileDownload, null, tint = colors.inkFaint, modifier = Modifier.size(15.dp))
                Text(sujiString(R.string.tr_main_sidebar_import_markdown), style = sujiTightTextStyle(fontFamily, 12.5.sp, 16.sp, colors.inkSoft), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun CreateNoteMenuItem(title: String, subtitle: String, isDefault: Boolean, onClick: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = sujiTightTextStyle(fontFamily, 13.sp, 17.sp, colors.ink, FontWeight.SemiBold), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (isDefault) SujiPill(text = sujiString(R.string.tr_common_default), height = 18.dp, tinted = true)
        }
        Text(subtitle, style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, colors.inkGhost), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
