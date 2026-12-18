package com.suji.notes.ui.state

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import com.suji.notes.core.AppConfig
import com.suji.notes.resolveSystemDarkMode
import com.suji.notes.core.FontChoice
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.design.SujiBackgroundSpec
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.normalizeAccentMode
import com.suji.notes.ui.theme.resolvePaperThemeForMode
import com.suji.notes.ui.theme.resolveSujiColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 外观、莫奈壁纸取色、三语及悬浮球调色同步控制器（从 AppSessionViewModel 抽离以守住单文件 ≤ 450 行红线）。
 */
class AppearanceController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val repo: SujiRepository,
    private val sessionFlow: MutableStateFlow<AppSessionState>,
    private val persistConfig: ((AppConfig) -> AppConfig) -> Unit
) {

    private var monetPersistJob: Job? = null
    private var bgPersistJob: Job? = null
    private var writingPersistJob: Job? = null

    fun isSystemDarkNow(): Boolean {
        val uiModeMgr = app.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return resolveSystemDarkMode(app.resources.configuration.uiMode, uiModeMgr?.nightMode)
    }

    fun setPaperTheme(paperId: String) {
        val clean = resolvePaperThemeForMode(sessionFlow.value.themeMode, paperId, isSystemDarkNow())
        repo.setPaperThemeId(clean)
        sessionFlow.update { it.copy(paperThemeId = clean) }
        persistConfig { it.copy(paperTheme = clean) }
        syncFloatingThemePalette()
    }

    fun selectPaperTheme(paperId: String, isDark: Boolean) {
        val nextMode = if (isDark) "dark" else "light"
        val cleanPaper = resolvePaperThemeForMode(nextMode, paperId, isDark)
        repo.setThemeMode(nextMode)
        repo.setPaperThemeId(cleanPaper)
        sessionFlow.update { it.copy(themeMode = nextMode, paperThemeId = cleanPaper) }
        persistConfig { it.copy(theme = nextMode, paperTheme = cleanPaper) }
        syncFloatingThemePalette()
    }

    fun setAccentMode(mode: String) {
        val clean = normalizeAccentMode(mode)
        repo.setAccentMode(clean)
        sessionFlow.update { it.copy(accentMode = clean) }
        persistConfig { it.copy(accentMode = clean) }
        syncFloatingThemePalette()
        if (clean == "monet") {
            refreshMonetWallpaperIfAuto()
        }
    }

    fun setMonetTintPaper(enabled: Boolean) {
        repo.setMonetTintPaper(enabled)
        sessionFlow.update { it.copy(monetTintPaper = enabled) }
        persistConfig { it.copy(monetTintPaper = enabled) }
        syncFloatingThemePalette()
    }

    fun setThemeMode(mode: String) {
        val nextPaper = resolvePaperThemeForMode(mode, sessionFlow.value.paperThemeId, isSystemDarkNow())
        repo.setThemeMode(mode)
        repo.setPaperThemeId(nextPaper)
        sessionFlow.update { it.copy(themeMode = mode, paperThemeId = nextPaper) }
        persistConfig { it.copy(theme = mode, paperTheme = nextPaper) }
        syncFloatingThemePalette()
    }

    fun setPaperTexture(texture: String) {
        repo.setPaperTexture(texture)
        sessionFlow.update { it.copy(paperTexture = texture) }
        persistConfig { it.copy(paperTexture = texture) }
    }

    fun setLiquidGlassCards(enabled: Boolean) {
        repo.setLiquidGlassCards(enabled)
        sessionFlow.update { it.copy(liquidGlassCards = enabled) }
        persistConfig { it.copy(liquidGlassCards = enabled) }
    }

    fun setShowVaultTopbarButton(show: Boolean) {
        repo.setShowVaultTopbarButton(show)
        sessionFlow.update { it.copy(showVaultTopbarButton = show) }
        persistConfig { it.copy(showVaultTopbarButton = show) }
    }

    fun setDefaultNoteKind(kind: String) {
        val clean = if (kind == "plain") "plain" else "markdown"
        repo.setDefaultNoteKind(clean)
        sessionFlow.update { it.copy(defaultNoteKind = clean) }
        persistConfig { it.copy(defaultNoteKind = clean) }
    }

    fun setManualMonetSeed(hex: String, immediate: Boolean = true) {
        val cur = sessionFlow.value
        if (cur.isManualMonetSeed && cur.monetSeedHex.equals(hex, ignoreCase = true)) return
        sessionFlow.update { it.copy(monetSeedHex = hex, isManualMonetSeed = true) }
        monetPersistJob?.cancel()
        if (immediate) {
            repo.setManualMonetSeedHex(hex)
            syncFloatingThemePalette()
        } else {
            monetPersistJob = scope.launch {
                delay(250L)
                repo.setManualMonetSeedHex(hex)
                syncFloatingThemePalette()
            }
        }
    }

    fun resetMonetToWallpaper(onDone: ((String) -> Unit)? = null) {
        repo.setManualMonetSeedHex(null)
        scope.launch {
            val extracted = withContext(Dispatchers.IO) {
                MonetEngine.extractSystemWallpaperSeedHex(app)
            } ?: MonetEngine.DEFAULT_SEED_HEX
            repo.setCachedWallpaperSeedHex(extracted)
            sessionFlow.update { it.copy(monetSeedHex = extracted, isManualMonetSeed = false) }
            syncFloatingThemePalette()
            onDone?.invoke(extracted)
        }
    }

    fun refreshMonetWallpaperIfAuto() {
        if (sessionFlow.value.isManualMonetSeed) return
        scope.launch {
            val extracted = withContext(Dispatchers.IO) {
                MonetEngine.extractSystemWallpaperSeedHex(app)
            } ?: return@launch
            repo.setCachedWallpaperSeedHex(extracted)
            sessionFlow.update { it.copy(monetSeedHex = extracted) }
            syncFloatingThemePalette()
        }
    }

    fun setLocale(localeTag: String) {
        val normalized = SujiLocaleManager.normalizeTag(localeTag)
        repo.setLocale(normalized)
        sessionFlow.update { it.copy(locale = normalized) }
        persistConfig { it.copy(locale = normalized) }
    }

    fun setFontChoice(choice: FontChoice) {
        repo.setFontChoice(choice)
        sessionFlow.update { it.copy(fontChoice = choice) }
    }

    fun setFontSizeSp(sp: Int) {
        val clamped = sp.coerceIn(8, 30)
        if (clamped == sessionFlow.value.fontSizeSp) return
        sessionFlow.update { it.copy(fontSizeSp = clamped) }
        writingPersistJob?.cancel()
        writingPersistJob = scope.launch {
            delay(250L)
            repo.setFontSizeSp(clamped)
            persistConfig { it.copy(fontSize = clamped) }
        }
    }

    fun setReadingWidth(width: String) {
        val clean = if (width == "full") "full" else "comfortable"
        repo.setReadingWidth(clean)
        sessionFlow.update { it.copy(readingWidth = clean) }
        persistConfig { it.copy(readingWidth = clean) }
    }

    fun setDefaultViewMode(mode: String) {
        val clean = when (mode) {
            "edit" -> "edit"
            "split" -> "split"
            else -> "preview"
        }
        persistConfig { it.copy(defaultViewMode = clean) }
    }

    fun setTabIndentSize(size: Int) {
        val clamped = size.coerceIn(1, 8)
        if (clamped == sessionFlow.value.config.tabIndentSize) return
        sessionFlow.update { it.copy(config = it.config.copy(tabIndentSize = clamped)) }
        writingPersistJob?.cancel()
        writingPersistJob = scope.launch {
            delay(250L)
            persistConfig { it.copy(tabIndentSize = clamped) }
        }
    }

    fun setNoteAutoSave(enabled: Boolean) {
        persistConfig { it.copy(noteAutoSave = enabled) }
    }

    fun setRenderHtmlMarkdown(enabled: Boolean) {
        persistConfig { it.copy(renderHtmlMarkdown = enabled) }
    }

    fun setAutoOcrEnabled(enabled: Boolean) {
        persistConfig { it.copy(autoOcrEnabled = enabled) }
    }

    fun setBackgroundImage(path: String, displayName: String) {
        val next = sessionFlow.value.background.copy(
            imagePath = path,
            displayName = displayName.ifBlank { File(path).name }
        )
        applyBackgroundSpec(next)
    }

    fun clearBackgroundImage() {
        val cur = sessionFlow.value.background
        val oldPath = cur.imagePath
        if (oldPath.isNotBlank()) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val managedDir = File(repo.dataDirPath, "backgrounds").canonicalFile
                    val target = File(oldPath).canonicalFile
                    if (target.path.startsWith(managedDir.path) && target.isFile) {
                        target.delete()
                    }
                }
            }
        }
        applyBackgroundSpec(cur.copy(imagePath = "", displayName = ""))
    }

    fun updateBackgroundStyle(
        fit: String? = null,
        dim: Float? = null,
        blur: Float? = null,
        scale: Float? = null,
        posX: Float? = null,
        posY: Float? = null,
        immediate: Boolean = false
    ) {
        val cur = sessionFlow.value.background
        val next = cur.copy(
            fit = fit?.takeIf { it == "cover" || it == "contain" || it == "repeat" } ?: cur.fit,
            dim = (dim ?: cur.dim).coerceIn(0f, 1f),
            blur = (blur ?: cur.blur).coerceIn(0f, 20f),
            scale = (scale ?: cur.scale).coerceIn(0.5f, 2f),
            positionX = (posX ?: cur.positionX).coerceIn(0f, 100f),
            positionY = (posY ?: cur.positionY).coerceIn(0f, 100f)
        )
        if (next == cur && !immediate) return
        applyBackgroundSpec(next, immediate = immediate || fit != null)
    }

    private fun applyBackgroundSpec(next: SujiBackgroundSpec, immediate: Boolean = true) {
        sessionFlow.update { it.copy(background = next) }
        bgPersistJob?.cancel()
        if (immediate) {
            persistBackgroundSpecNow(next)
        } else {
            bgPersistJob = scope.launch {
                delay(250L)
                persistBackgroundSpecNow(next)
            }
        }
    }

    private fun persistBackgroundSpecNow(next: SujiBackgroundSpec) {
        repo.saveBackgroundPrefs(
            path = next.imagePath,
            displayName = next.displayName,
            fit = next.fit,
            dim = next.dim,
            blur = next.blur,
            scale = next.scale,
            posX = next.positionX,
            posY = next.positionY
        )
        persistConfig {
            it.copy(
                backgroundImagePath = next.imagePath,
                backgroundFit = next.fit,
                backgroundDim = next.dim.toDouble(),
                backgroundBlur = next.blur.toDouble(),
                backgroundScale = next.scale.toDouble(),
                backgroundPositionX = next.positionX.toDouble(),
                backgroundPositionY = next.positionY.toDouble()
            )
        }
    }

    fun loadCachedBackground(): SujiBackgroundSpec = AppearanceConfigSync.loadCachedBackground(repo)

    fun reconcileFromConfig(config: AppConfig?, s: AppSessionState): AppSessionState =
        AppearanceConfigSync.reconcileFromConfig(config, s, repo, isSystemDarkNow())

    fun syncFloatingThemePalette() {
        val s = sessionFlow.value
        val colors = resolveSujiColors(
            paperThemeId = s.paperThemeId,
            themeMode = s.themeMode,
            systemDark = isSystemDarkNow(),
            monetSeedHex = s.monetSeedHex,
            paperTexture = s.paperTexture,
            liquidGlass = s.liquidGlassCards,
            accentMode = s.accentMode,
            monetTintPaper = s.monetTintPaper
        )
        repo.syncFloatingTheme(
            paper = colors.paperHex,
            paperWarm = colors.paperWarmHex,
            paperDeep = colors.paperDeepHex,
            ink = colors.inkHex,
            inkSoft = colors.inkSoftHex,
            accent = colors.accentHex,
            accentMist = colors.accentMistHex,
            isDark = colors.isDark
        )
    }
}
