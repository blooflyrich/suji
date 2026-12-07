package com.suji.notes.ui.state

import android.app.Application
import android.content.res.Configuration
import android.content.res.Resources
import com.suji.notes.core.AppConfig
import com.suji.notes.core.FontChoice
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.design.SujiBackgroundSpec
import com.suji.notes.ui.theme.MonetEngine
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
        val sysNight = Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val mask = if (sysNight != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            sysNight
        } else {
            app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    fun setPaperTheme(paperId: String) {
        repo.setPaperThemeId(paperId)
        sessionFlow.update { it.copy(paperThemeId = paperId) }
        persistConfig { it.copy(paperTheme = paperId) }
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

    fun loadCachedBackground(): SujiBackgroundSpec = SujiBackgroundSpec(
        imagePath = repo.getBackgroundImagePath(),
        displayName = repo.getBackgroundImageName(),
        fit = repo.getBackgroundFit(),
        dim = repo.getBackgroundDim(),
        blur = repo.getBackgroundBlur(),
        scale = repo.getBackgroundScale(),
        positionX = repo.getBackgroundPositionX(),
        positionY = repo.getBackgroundPositionY()
    )

    fun reconcileFromConfig(config: AppConfig?, s: AppSessionState): AppSessionState {
        val resolvedLocale = config?.locale?.let(SujiLocaleManager::normalizeTag) ?: s.locale
        val resolvedPaper = config?.paperTheme?.takeIf { it.isNotBlank() } ?: s.paperThemeId
        val resolvedTheme = config?.theme?.takeIf { it.isNotBlank() } ?: s.themeMode
        val resolvedTexture = config?.paperTexture?.takeIf { it.isNotBlank() } ?: s.paperTexture
        val resolvedGlass = config?.liquidGlassCards ?: s.liquidGlassCards
        val resolvedFontSize = config?.fontSize ?: s.fontSizeSp
        val resolvedDefaultKind = config?.defaultNoteKind?.takeIf { it.isNotBlank() } ?: s.defaultNoteKind
        val resolvedVaultBtn = config?.showVaultTopbarButton ?: s.showVaultTopbarButton
        val resolvedReadingWidth = config?.readingWidth?.takeIf { it == "full" || it == "comfortable" } ?: s.readingWidth
        val resolvedBg = if (config != null) {
            val bgPath = config.backgroundImagePath.trim()
            val bgName = if (bgPath.isNotEmpty()) {
                repo.getBackgroundImageName().takeIf { repo.getBackgroundImagePath() == bgPath && it.isNotBlank() }
                    ?: File(bgPath).name
            } else ""
            SujiBackgroundSpec(
                imagePath = bgPath,
                displayName = bgName,
                fit = config.backgroundFit.ifBlank { "cover" },
                dim = config.backgroundDim.toFloat().coerceIn(0f, 1f),
                blur = config.backgroundBlur.toFloat().coerceIn(0f, 20f),
                scale = config.backgroundScale.toFloat().coerceIn(0.5f, 2f),
                positionX = config.backgroundPositionX.toFloat().coerceIn(0f, 100f),
                positionY = config.backgroundPositionY.toFloat().coerceIn(0f, 100f)
            )
        } else s.background

        repo.setLocale(resolvedLocale)
        repo.setPaperThemeId(resolvedPaper)
        repo.setThemeMode(resolvedTheme)
        repo.setPaperTexture(resolvedTexture)
        repo.setLiquidGlassCards(resolvedGlass)
        repo.setFontSizeSp(resolvedFontSize)
        repo.setDefaultNoteKind(resolvedDefaultKind)
        repo.setShowVaultTopbarButton(resolvedVaultBtn)
        repo.setReadingWidth(resolvedReadingWidth)
        repo.saveBackgroundPrefs(
            resolvedBg.imagePath, resolvedBg.displayName, resolvedBg.fit, resolvedBg.dim,
            resolvedBg.blur, resolvedBg.scale, resolvedBg.positionX, resolvedBg.positionY
        )

        return s.copy(
            config = config ?: s.config,
            locale = resolvedLocale,
            paperThemeId = resolvedPaper,
            themeMode = resolvedTheme,
            paperTexture = resolvedTexture,
            liquidGlassCards = resolvedGlass,
            fontSizeSp = resolvedFontSize,
            defaultNoteKind = resolvedDefaultKind,
            showVaultTopbarButton = resolvedVaultBtn,
            readingWidth = resolvedReadingWidth,
            background = resolvedBg
        )
    }

    fun syncFloatingThemePalette() {
        val s = sessionFlow.value
        val colors = resolveSujiColors(
            paperThemeId = s.paperThemeId,
            themeMode = s.themeMode,
            systemDark = isSystemDarkNow(),
            monetSeedHex = s.monetSeedHex,
            paperTexture = s.paperTexture,
            liquidGlass = s.liquidGlassCards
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
