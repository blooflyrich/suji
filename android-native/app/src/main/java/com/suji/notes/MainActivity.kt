package com.suji.notes

import android.animation.ObjectAnimator
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import com.suji.notes.ui.theme.resolveSujiColors
import java.lang.ref.WeakReference

internal fun resolveSystemDarkMode(configUiMode: Int, uiModeManagerNightMode: Int?): Boolean {
    val nightMask = configUiMode and Configuration.UI_MODE_NIGHT_MASK
    if (nightMask == Configuration.UI_MODE_NIGHT_YES) return true
    return uiModeManagerNightMode == UiModeManager.MODE_NIGHT_YES
}

internal fun resolveLightStatusBars(isMultiWindow: Boolean, systemDark: Boolean, appIsDark: Boolean): Boolean =
    if (isMultiWindow) !systemDark else !appIsDark

/**
 * 精简版纯原生入口 Activity：
 * - 首行同步标记前台并隐藏悬浮球（1:1 v3.2.2 根治冷启动悬浮球闪现）；
 * - 完整承接 `FloatingBubbleService` 入库回调、冷/热启动「全屏编辑」跳转与桌面快捷方式；
 * - 暗匣视图与防窥笔记详情自动开启 `FLAG_SECURE` 防截屏与多任务缩略图泄露；
 * - 延迟至 `onStop()` 才落锁暗匣并维持系统级夜色随系统，小窗顶部系统框严格跟随系统深浅色。
 */
class MainActivity : AppCompatActivity() {

    private val vm: AppSessionViewModel by viewModels()
    private val wifiRecoveryMonitor by lazy { WifiRecoveryMonitor(applicationContext) { vm.onWifiRecovered() } }
    private var isMultiWindowState by mutableStateOf(false)
    private var systemDarkState by mutableStateOf(false)
    private var latestAppIsDark: Boolean? = null
    private var latestPaperArgb: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingBubbleService.setAppInForeground(true)
        FloatingBubbleService.setBubbleVisible(false)

        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { !vm.session.value.isReady }
        splashScreen.setOnExitAnimationListener { provider ->
            reapplyWindowBarAppearances()
            val splashView = provider.view
            ObjectAnimator.ofFloat(splashView, View.ALPHA, 1f, 0f).apply {
                duration = 130L
                interpolator = DecelerateInterpolator(1.6f)
                doOnEnd {
                    runCatching { provider.remove() }
                    window.decorView.post { reapplyWindowBarAppearances() }
                }
                start()
            }
        }

        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        activeInstance = WeakReference(this)
        refreshWindowModeStates()
        val initialSession = vm.session.value
        val initialColors = resolveSujiColors(
            paperThemeId = initialSession.paperThemeId,
            themeMode = initialSession.themeMode,
            systemDark = systemDarkState,
            monetSeedHex = initialSession.monetSeedHex,
            paperTexture = initialSession.paperTexture,
            liquidGlass = initialSession.liquidGlassCards,
            accentMode = initialSession.accentMode,
            monetTintPaper = initialSession.monetTintPaper
        )
        applyWindowBarAppearances(
            appIsDark = initialColors.isDark,
            paperArgb = initialColors.paper.toArgb()
        )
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
                    fontChoice = session.fontChoice,
                    accentMode = session.accentMode,
                    monetTintPaper = session.monetTintPaper
                ) {
                    val colors = LocalSujiColors.current

                    LaunchedEffect(colors.isDark, colors.paper, isMultiWindowState, systemDarkState, session.isReady) {
                        applyWindowBarAppearances(appIsDark = colors.isDark, paperArgb = colors.paper.toArgb())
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
                        Column(modifier = Modifier.fillMaxSize()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .windowInsetsTopHeight(WindowInsets.captionBar)
                                    .background(if (systemDarkState) Color(DARK_CAPTION_COLOR) else colors.paper)
                            )
                            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                SujiAppShell(vm = vm)
                            }
                        }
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
        reapplyWindowBarAppearances()
        window.decorView.post { reapplyWindowBarAppearances() }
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reapplyWindowBarAppearances()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            reapplyWindowBarAppearances()
            window.decorView.post { reapplyWindowBarAppearances() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshWindowModeStates(newConfig)
        reapplyWindowBarAppearances()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        isMultiWindowState = isInMultiWindowMode
        systemDarkState = readSystemNightMode(newConfig)
        reapplyWindowBarAppearances()
    }

    private fun refreshWindowModeStates(config: Configuration = resources.configuration) {
        isMultiWindowState = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode
        systemDarkState = readSystemNightMode(config)
    }

    private fun readSystemNightMode(fallbackConfig: Configuration = resources.configuration): Boolean {
        val uiModeMgr = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return resolveSystemDarkMode(fallbackConfig.uiMode, uiModeMgr?.nightMode)
    }

    private fun reapplyWindowBarAppearances() {
        val appIsDark = latestAppIsDark ?: return
        val paperArgb = latestPaperArgb ?: return
        applyWindowBarAppearances(appIsDark = appIsDark, paperArgb = paperArgb)
    }

    private fun applyWindowBarAppearances(appIsDark: Boolean, paperArgb: Int) {
        latestAppIsDark = appIsDark
        latestPaperArgb = paperArgb
        val decorBg = if (isMultiWindowState && systemDarkState) DARK_CAPTION_COLOR else paperArgb
        window.decorView.setBackgroundColor(decorBg)
        val lightStatusBars = resolveLightStatusBars(isMultiWindowState, systemDarkState, appIsDark)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightStatusBars
        controller.isAppearanceLightNavigationBars = !appIsDark

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val statusMask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val statusFlags = (if (lightStatusBars) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0) or
                (if (!appIsDark) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0)
            runCatching {
                window.insetsController?.setSystemBarsAppearance(statusFlags, statusMask)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val lightFlag = if (systemDarkState) 0 else WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
            val transFlag = if (isMultiWindowState) WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND else 0
            val mask = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS or
                WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
            runCatching {
                window.insetsController?.setSystemBarsAppearance(lightFlag or transFlag, mask)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val captionColor = if (systemDarkState) DARK_CAPTION_COLOR else paperArgb
            runCatching {
                setTaskDescription(
                    ActivityManager.TaskDescription.Builder()
                        .setPrimaryColor(captionColor)
                        .setBackgroundColor(captionColor)
                        .setStatusBarColor(captionColor)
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
        private const val DARK_CAPTION_COLOR = 0xFF1E2022.toInt()
        private const val LIGHT_PAPER_COLOR = 0xFFF6F3EC.toInt()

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
