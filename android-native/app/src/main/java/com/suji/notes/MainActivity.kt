package com.suji.notes

import android.animation.ObjectAnimator
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.animation.doOnEnd
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import com.suji.notes.core.ProvideSujiLocale
import com.suji.notes.core.QuickNoteIngestor
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.WifiRecoveryMonitor
import com.suji.notes.ui.design.LocalSujiBackground
import com.suji.notes.ui.navigation.SujiAppShell
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTheme
import java.lang.ref.WeakReference

/**
 * 精简版纯原生入口 Activity（≤ 230 行）：
 * - 首行同步标记前台并隐藏悬浮球（1:1 v3.2.2 根治冷启动悬浮球闪现）；
 * - 完整承接 `FloatingBubbleService` 入库回调、冷/热启动「全屏编辑」跳转与桌面快捷方式；
 * - 暗匣视图与防窥笔记详情自动开启 `FLAG_SECURE` 防截屏与多任务缩略图泄露；
 * - 延迟至 `onStop()` 才落锁暗匣并同步系统级夜色模式（1:1 v3.2.1 杜绝三星 One UI 前台切色撕裂）。
 */
class MainActivity : AppCompatActivity() {

    private val vm: AppSessionViewModel by viewModels()
    private val wifiRecoveryMonitor by lazy { WifiRecoveryMonitor(applicationContext) { vm.onWifiRecovered() } }
    private var isMultiWindowState by mutableStateOf(false)
    private var systemDarkState by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingBubbleService.setAppInForeground(true)
        FloatingBubbleService.setBubbleVisible(false)

        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { !vm.session.value.isReady }
        splashScreen.setOnExitAnimationListener { provider ->
            val splashView = provider.view
            ObjectAnimator.ofFloat(splashView, View.ALPHA, 1f, 0f).apply {
                duration = 130L
                interpolator = DecelerateInterpolator(1.6f)
                doOnEnd { runCatching { provider.remove() } }
                start()
            }
        }

        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        activeInstance = WeakReference(this)
        refreshWindowModeStates()
        handleIncomingIntent(intent)

        setContent {
            val session by vm.session.collectAsState()
            val vaultState by vm.vault.state.collectAsState()
            val allNotes by vm.allNotes.collectAsState()

            ProvideSujiLocale(localeTag = session.locale) {
                SujiTheme(
                    paperThemeId = session.paperThemeId,
                    themeMode = session.themeMode,
                    monetSeedHex = session.monetSeedHex,
                    paperTexture = session.paperTexture,
                    liquidGlass = session.liquidGlassCards,
                    fontChoice = session.fontChoice
                ) {
                    val colors = LocalSujiColors.current

                    LaunchedEffect(colors.isDark, colors.paper, isMultiWindowState, systemDarkState) {
                        window.decorView.setBackgroundColor(colors.paper.toArgb())
                        val controller = WindowCompat.getInsetsController(window, window.decorView)
                        val lightCaptionOrStatus = if (isMultiWindowState) !systemDarkState else !colors.isDark
                        controller.isAppearanceLightStatusBars = lightCaptionOrStatus
                        controller.isAppearanceLightNavigationBars = !colors.isDark
                        applySystemCaptionAppearance(colors.paper.toArgb())
                    }

                    val activeEditorNoteId = (session.route as? SujiRoute.Editor)?.noteId
                    val isViewingPrivateNote = activeEditorNoteId != null &&
                        allNotes.firstOrNull { it.id == activeEditorNoteId }?.let { it.isMasked || it.isVault } == true
                    val needSecureFlag = vaultState.inVaultView || isViewingPrivateNote

                    LaunchedEffect(needSecureFlag) {
                        if (needSecureFlag) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    }

                    CompositionLocalProvider(LocalSujiBackground provides session.background) {
                        SujiAppShell(vm = vm)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        FloatingBubbleService.setAppInForeground(true)
        FloatingBubbleService.setBubbleVisible(false)
        wifiRecoveryMonitor.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshWindowModeStates()
        FloatingBubbleService.setAppInForeground(true)
        FloatingBubbleService.setBubbleVisible(false)
        // 1:1 v3.2.2：再次打开/回到素记时复位「拖删临时隐藏」标记，并在前台静默拉活服务（showBubble=false 绝不前台闪球），
        // 下次切出素记自动恢复悬浮球，同时避免 Android 12+ 后台启动前台服务受限
        FloatingBubbleStore.setTemporarilyDismissed(this, false)
        if (FloatingBubbleStore.isEnabled(this) && FloatingBubbleService.canDrawOverlays(this)) {
            FloatingBubbleService.start(this, showBubble = false)
        }
        vm.onOverlayPermissionMaybeGranted()
        vm.appearance.refreshMonetWallpaperIfAuto()
        vm.onAppResumed()
        drainPendingQuickNotes()
    }

    override fun onPause() {
        super.onPause()
        FloatingBubbleService.setAppInForeground(false)
        if (FloatingBubbleStore.isEnabled(this) &&
            FloatingBubbleService.canDrawOverlays(this) &&
            !FloatingBubbleStore.isTemporarilyDismissed(this)
        ) {
            FloatingBubbleService.start(this, showBubble = true)
        }
    }

    override fun onStop() {
        super.onStop()
        wifiRecoveryMonitor.stop()
        vm.lockVaultIfNeeded()
        syncSystemApplicationNightMode()
        runCatching { SujiLocaleManager.applyAppLocales(vm.session.value.locale) }
    }

    override fun onDestroy() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            AppSessionViewModel.ACTION_QUICK_NEW_NOTE,
            AppSessionViewModel.ACTION_QUICK_VOICE -> {
                vm.handleShortcutAction(action)
            }
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("text/") == true) {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                    val sharedTitle = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
                    if (sharedText.isNotEmpty()) {
                        FloatingBubbleStore.enqueueQuickNote(
                            context = this,
                            title = sharedTitle,
                            text = sharedText,
                            openEditor = true
                        )
                        drainPendingQuickNotes()
                    }
                }
            }
        }
    }

    private fun drainPendingQuickNotes() {
        QuickNoteIngestor.drainAsync(applicationContext) { result ->
            if (result.didIngest || result.openNewDraft || !result.openNoteId.isNullOrBlank()) {
                runOnUiThread {
                    vm.onQuickNoteDrained(result)
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshWindowModeStates(newConfig)
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        isMultiWindowState = isInMultiWindowMode
        systemDarkState = readSystemNightMode(newConfig)
    }

    private fun refreshWindowModeStates(config: Configuration = resources.configuration) {
        isMultiWindowState = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode
        systemDarkState = readSystemNightMode(config)
    }

    private fun readSystemNightMode(fallbackConfig: Configuration = resources.configuration): Boolean {
        val sysNight = Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val mask = if (sysNight != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            sysNight
        } else {
            fallbackConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun applySystemCaptionAppearance(paperArgb: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val appearance = if (systemDarkState) 0 else WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
            runCatching {
                window.insetsController?.setSystemBarsAppearance(
                    appearance,
                    WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS,
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val primaryColor = if (systemDarkState) 0xFF1E2022.toInt() else paperArgb
            runCatching {
                setTaskDescription(
                    ActivityManager.TaskDescription.Builder()
                        .setPrimaryColor(primaryColor)
                        .build()
                )
            }
        }
    }

    private fun syncSystemApplicationNightMode() {
        // 保持系统级夜间模式始终跟随系统，避免应用内浅色纸张覆盖小窗系统标题栏颜色
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val uiModeMgr = getSystemService(UI_MODE_SERVICE) as? UiModeManager ?: return
            runCatching { uiModeMgr.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO) }
        } else {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
        FloatingBubbleStore.saveAppliedNightMode(this, "system")
    }

    companion object {
        @Volatile
        private var activeInstance: WeakReference<MainActivity>? = null

        @JvmStatic
        fun notifyFloatingStateIfAlive() {
            val act = activeInstance?.get() ?: return
            act.runOnUiThread {
                act.vm.setFloatingBubbleEnabledState(FloatingBubbleStore.isEnabled(act))
            }
        }

        @JvmStatic
        fun tryDispatchPendingQuickNotes(): Boolean {
            val act = activeInstance?.get() ?: return false
            act.drainPendingQuickNotes()
            return true
        }

        @JvmStatic
        fun onExternalQuickNoteDrained(result: com.suji.notes.core.QuickNoteDrainResult) {
            if (!result.didIngest && !result.openNewDraft && result.openNoteId.isNullOrBlank()) return
            val act = activeInstance?.get()
            if (act != null) {
                act.runOnUiThread {
                    act.vm.onQuickNoteDrained(result)
                }
            } else {
                QuickNoteIngestor.stashPendingOpen(result)
            }
        }
    }
}
