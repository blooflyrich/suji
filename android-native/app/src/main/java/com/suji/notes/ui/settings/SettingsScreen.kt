package com.suji.notes.ui.settings

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.suji.notes.FloatingBubbleService
import com.suji.notes.FloralAccessibilityService
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.LocalSujiClickGuard
import com.suji.notes.ui.design.PaperBackgroundLayer
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiTopBar
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 素记 v4 正式模块化设置页（完整 6 大分组）：
 * 外观纸色/莫奈/背景图/黄金版心/三语 · 写作与阅读 · 悬浮球/快捷截屏/电池不受限制 · 私密暗匣 · 局域网同步与防抖 · 备份/清图/更新检测。
 */
@Composable
fun SettingsScreen(
    session: AppSessionState,
    allNotes: List<NoteMetadata>,
    vm: AppSessionViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()
    val syncState by vm.sync.state.collectAsState()

    var floatingPermGranted by remember { mutableStateOf(FloatingBubbleService.canDrawOverlays(context)) }
    var quickShotState by remember { mutableStateOf(FloralAccessibilityService.getState(context)) }
    var batteryUnrestricted by remember { mutableStateOf(SettingsSystemHelper.isIgnoringBatteryOptimizations(context)) }
    var expandedSections by remember { mutableStateOf(emptySet<String>()) }
    val scrollState = rememberScrollState()
    var lastScrollEndMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(scrollState) {
        var wasScrolling = false
        snapshotFlow { scrollState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                lastScrollEndMs = SystemClock.uptimeMillis()
            }
            wasScrolling = scrolling
        }
    }

    fun toggleSection(key: String) {
        expandedSections = if (key in expandedSections) expandedSections - key else expandedSections + key
    }

    val vaultCount = remember(allNotes) { allNotes.count { it.isVault } }

    fun refreshSystemStates() {
        floatingPermGranted = FloatingBubbleService.canDrawOverlays(context)
        quickShotState = FloralAccessibilityService.getState(context)
        batteryUnrestricted = SettingsSystemHelper.isIgnoringBatteryOptimizations(context)
    }

    // 返回前台时自动刷新悬浮窗、无障碍截屏与电池优化状态（1:1 对齐 v3.2.2）
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshSystemStates()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 错开 230ms 滑入动画后再刷新同步与设备列表，确保打开设置页首帧 120fps 零卡顿
    LaunchedEffect(Unit) {
        delay(230L)
        refreshSystemStates()
        vm.sync.refreshAll()
    }

    val bgImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            SettingsSystemHelper.copyBackgroundImageFromUri(
                context = context,
                dataDirPath = vm.repo.dataDirPath,
                oldBgPath = session.background.imagePath,
                uri = uri
            ).onSuccess { (savedPath, displayName) ->
                vm.appearance.setBackgroundImage(savedPath, displayName)
                vm.showToast("已设置自定义背景图片")
            }.onFailure { err ->
                vm.showToast(err.message ?: "设置背景图片失败")
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        PaperBackgroundLayer()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            SettingsTopBar(onBack = onBack)

            CompositionLocalProvider(
                LocalSujiClickGuard provides {
                    isScrollSettleGuarded(scrollState.isScrollInProgress, SystemClock.uptimeMillis(), lastScrollEndMs)
                }
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = SujiTokens.PageHorizontalPadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AppearanceSettingsSection(
                        session = session,
                        vm = vm,
                        expanded = "appearance" in expandedSections,
                        onToggleExpand = { toggleSection("appearance") },
                        onPickBackgroundImage = {
                            bgImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }
                    )
                    WritingSettingsSection(
                        session = session,
                        vm = vm,
                        expanded = "writing" in expandedSections,
                        onToggleExpand = { toggleSection("writing") }
                    )
                    FloatingAndKeepAliveSection(
                        session = session,
                        vm = vm,
                        floatingPermGranted = floatingPermGranted,
                        quickShotState = quickShotState,
                        batteryUnrestricted = batteryUnrestricted,
                        expanded = "floating" in expandedSections,
                        onToggleExpand = { toggleSection("floating") }
                    )
                    VaultSettingsSection(
                        session = session,
                        vaultCount = vaultCount,
                        vm = vm,
                        expanded = "vault" in expandedSections,
                        onToggleExpand = { toggleSection("vault") },
                        onCloseAndOpenVault = { onBack(); vm.requestOpenVault() }
                    )
                    SyncSettingsSection(
                        syncState = syncState,
                        syncHolder = vm.sync,
                        repo = vm.repo,
                        expanded = "sync" in expandedSections,
                        onToggleExpand = { toggleSection("sync") },
                        onToast = vm::showToast
                    )
                    StorageAndUpdateSection(
                        session = session,
                        ocrWorker = vm.ocr,
                        onToggleAutoOcr = vm::setAutoOcrEnabled,
                        repo = vm.repo,
                        expanded = "storage" in expandedSections,
                        onToggleExpand = { toggleSection("storage") },
                        onNotesChanged = vm::scheduleReloadNotes,
                        onToast = vm::showToast
                    )
                    Text(
                        text = "Uses HarmonyOS Sans SC font. Copyright 2021 Huawei Device Co., Ltd. Licensed under HarmonyOS Sans Fonts License Agreement.",
                        fontSize = 10.sp,
                        lineHeight = 14.5.sp,
                        color = colors.inkGhost.copy(alpha = 0.80f),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun SettingsTopBar(onBack: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    SujiTopBar(
        left = {
            SujiIconSlot(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = sujiString(R.string.tr_common_back),
                onClick = onBack
            )
            Text(
                text = sujiString(R.string.tr_settings_title),
                style = sujiTightTextStyle(fontFamily, 15.sp, 20.sp, colors.ink, FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.paperWarm.copy(alpha = 0.85f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.50f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = sujiString(R.string.tr_settings_mobile_badge),
                    style = sujiTightTextStyle(fontFamily, 9.5.sp, 11.sp, colors.inkGhost),
                    maxLines = 1,
                    softWrap = false
                )
            }
        },
        right = {
            SujiIconSlot(
                icon = Icons.Rounded.Close,
                contentDescription = sujiString(R.string.tr_settings_close_title),
                onClick = onBack
            )
        }
    )
}
