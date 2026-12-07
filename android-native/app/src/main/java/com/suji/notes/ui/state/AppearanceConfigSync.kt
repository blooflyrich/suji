package com.suji.notes.ui.state

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import com.suji.notes.core.AppConfig
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.SujiRepository
import com.suji.notes.resolveSystemDarkMode
import com.suji.notes.ui.design.SujiBackgroundSpec
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.migrateLegacyAppearance
import java.io.File

/**
 * 冷启动 Frame-0 外观偏好读取、旧版 `"monet"` 纸色无损迁移与 Rust `AppConfig` 对账器。
 */
internal object AppearanceConfigSync {

    fun loadCachedBackground(repo: SujiRepository): SujiBackgroundSpec = SujiBackgroundSpec(
        imagePath = repo.getBackgroundImagePath(),
        displayName = repo.getBackgroundImageName(),
        fit = repo.getBackgroundFit(),
        dim = repo.getBackgroundDim(),
        blur = repo.getBackgroundBlur(),
        scale = repo.getBackgroundScale(),
        positionX = repo.getBackgroundPositionX(),
        positionY = repo.getBackgroundPositionY()
    )

    fun buildInitialSessionState(app: Application, repo: SujiRepository): AppSessionState {
        val uiModeMgr = app.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val systemDark = resolveSystemDarkMode(app.resources.configuration.uiMode, uiModeMgr?.nightMode)
        val themeMode = repo.getThemeMode()
        val migrated = migrateLegacyAppearance(
            paperThemeId = repo.getPaperThemeId(),
            themeMode = themeMode,
            accentMode = repo.getAccentMode(),
            monetTintPaper = repo.getMonetTintPaper(),
            systemDark = systemDark
        )
        if (migrated.migrated) {
            repo.setPaperThemeId(migrated.paperThemeId)
            repo.setAccentMode(migrated.accentMode)
        }
        val manualSeed = repo.getManualMonetSeedHex()
        val cachedSeed = repo.getCachedWallpaperSeedHex()
        return AppSessionState(
            locale = repo.getLocale(),
            paperThemeId = migrated.paperThemeId,
            accentMode = migrated.accentMode,
            monetTintPaper = migrated.monetTintPaper,
            themeMode = themeMode,
            paperTexture = repo.getPaperTexture(),
            liquidGlassCards = repo.getLiquidGlassCards(),
            monetSeedHex = manualSeed ?: cachedSeed ?: MonetEngine.DEFAULT_SEED_HEX,
            isManualMonetSeed = !manualSeed.isNullOrBlank(),
            fontChoice = repo.getFontChoice(),
            fontSizeSp = repo.getFontSizeSp(),
            defaultNoteKind = repo.getDefaultNoteKind(),
            readingWidth = repo.getReadingWidth(),
            background = loadCachedBackground(repo),
            floatingBubbleEnabled = repo.getFloatingBubbleEnabled(),
            showVaultTopbarButton = repo.getShowVaultTopbarButton()
        )
    }

    fun reconcileFromConfig(
        config: AppConfig?,
        s: AppSessionState,
        repo: SujiRepository,
        systemDark: Boolean
    ): AppSessionState {
        val resolvedLocale = config?.locale?.let(SujiLocaleManager::normalizeTag) ?: s.locale
        val resolvedTheme = config?.theme?.takeIf { it.isNotBlank() } ?: s.themeMode
        val migrated = migrateLegacyAppearance(
            paperThemeId = config?.paperTheme?.takeIf { it.isNotBlank() } ?: s.paperThemeId,
            themeMode = resolvedTheme,
            accentMode = config?.accentMode?.takeIf { it.isNotBlank() } ?: s.accentMode,
            monetTintPaper = config?.monetTintPaper ?: s.monetTintPaper,
            systemDark = systemDark
        )
        val resolvedPaper = migrated.paperThemeId
        val resolvedAccent = migrated.accentMode
        val resolvedTintPaper = migrated.monetTintPaper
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
        repo.setAccentMode(resolvedAccent)
        repo.setMonetTintPaper(resolvedTintPaper)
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
            config = (config ?: s.config).copy(
                paperTheme = resolvedPaper,
                accentMode = resolvedAccent,
                monetTintPaper = resolvedTintPaper
            ),
            locale = resolvedLocale,
            paperThemeId = resolvedPaper,
            accentMode = resolvedAccent,
            monetTintPaper = resolvedTintPaper,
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
}
