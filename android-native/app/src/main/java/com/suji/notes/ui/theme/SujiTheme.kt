package com.suji.notes.ui.theme

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.suji.notes.core.FontChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Immutable
data class PaperThemePreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val isDark: Boolean,
    val paperHex: String,
    val paperWarmHex: String,
    val paperDeepHex: String,
    val inkHex: String,
    val inkSoftHex: String,
    val inkFaintHex: String,
    val inkGhostHex: String,
    val accentHex: String,
    val accentLightHex: String,
    val accentMistHex: String,
    val accentGlowHex: String,
    val stoneHex: String,
    val cloudHex: String
)

@Immutable
data class MigratedAppearance(
    val paperThemeId: String,
    val accentMode: String,
    val monetTintPaper: Boolean,
    val migrated: Boolean
)

/**
 * 1:1 复刻 PC 端 5 套静态东方宣纸（与莫奈彩韵彻底解耦）。
 */
val PAPER_THEME_PRESETS: List<PaperThemePreset> = listOf(
    PaperThemePreset(
        id = "xuan", name = "宣纸", subtitle = "暖白竹青", isDark = false,
        paperHex = "#f6f3ec", paperWarmHex = "#f0ebe0", paperDeepHex = "#e8e1d3",
        inkHex = "#1a1a18", inkSoftHex = "#3d3d38", inkFaintHex = "#8a8a80", inkGhostHex = "#b8b8ae",
        accentHex = "#2d5a3d", accentLightHex = "#3a7a52", accentMistHex = "#e8f0eb", accentGlowHex = "#d4e8da",
        stoneHex = "#6b6b62", cloudHex = "#ffffff"
    ),
    PaperThemePreset(
        id = "frost", name = "霜白", subtitle = "天青月白", isDark = false,
        paperHex = "#f6f8fb", paperWarmHex = "#edf1f7", paperDeepHex = "#dde4ee",
        inkHex = "#18202b", inkSoftHex = "#394452", inkFaintHex = "#7d8999", inkGhostHex = "#adb6c4",
        accentHex = "#2b5b7a", accentLightHex = "#3b7499", accentMistHex = "#e4eef5", accentGlowHex = "#d2e4f0",
        stoneHex = "#647182", cloudHex = "#ffffff"
    ),
    PaperThemePreset(
        id = "bamboo-mist", name = "竹露", subtitle = "浅青护眼", isDark = false,
        paperHex = "#eef4ef", paperWarmHex = "#e3ede5", paperDeepHex = "#cfe0d3",
        inkHex = "#1a241d", inkSoftHex = "#384a3d", inkFaintHex = "#748879", inkGhostHex = "#a4b6a8",
        accentHex = "#24593c", accentLightHex = "#31734f", accentMistHex = "#dcebe0", accentGlowHex = "#c8e0cf",
        stoneHex = "#5c7061", cloudHex = "#f8fcf9"
    ),
    PaperThemePreset(
        id = "parchment-dark", name = "暖羊皮", subtitle = "夜读暖暗", isDark = true,
        paperHex = "#25211c", paperWarmHex = "#302b24", paperDeepHex = "#423b32",
        inkHex = "#ece5d8", inkSoftHex = "#c2b9aa", inkFaintHex = "#9a9184", inkGhostHex = "#756d62",
        accentHex = "#68b584", accentLightHex = "#7cc998", accentMistHex = "#223328", accentGlowHex = "#2b4233",
        stoneHex = "#8f8679", cloudHex = "#1e1b17"
    ),
    PaperThemePreset(
        id = "pine-ink", name = "松烟墨", subtitle = "深邃暗黑", isDark = true,
        paperHex = "#191b1d", paperWarmHex = "#222528", paperDeepHex = "#32363b",
        inkHex = "#e5e7eb", inkSoftHex = "#b4b9c0", inkFaintHex = "#888f99", inkGhostHex = "#646b75",
        accentHex = "#4faa70", accentLightHex = "#62c285", accentMistHex = "#192c21", accentGlowHex = "#213a2b",
        stoneHex = "#838a94", cloudHex = "#131517"
    )
)

fun normalizeAccentMode(raw: String?): String = if (raw == "monet") "monet" else "paper"

fun migrateLegacyAppearance(
    paperThemeId: String?,
    themeMode: String?,
    accentMode: String?,
    monetTintPaper: Boolean,
    systemDark: Boolean
): MigratedAppearance {
    val wantDark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val fallback = if (wantDark) "pine-ink" else "xuan"
    if (paperThemeId == "monet") {
        return MigratedAppearance(fallback, "monet", monetTintPaper, migrated = true)
    }
    val valid = PAPER_THEME_PRESETS.any { it.id == paperThemeId }
    return MigratedAppearance(
        paperThemeId = if (valid) paperThemeId!! else fallback,
        accentMode = normalizeAccentMode(accentMode),
        monetTintPaper = monetTintPaper,
        migrated = !valid && !paperThemeId.isNullOrBlank()
    )
}

fun resolvePaperThemeForMode(themeMode: String, currentPaperId: String, systemDark: Boolean): String {
    val wantDark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val migrated = migrateLegacyAppearance(currentPaperId, themeMode, null, false, systemDark)
    val preset = PAPER_THEME_PRESETS.firstOrNull { it.id == migrated.paperThemeId }
        ?: PAPER_THEME_PRESETS.first()
    return when {
        preset.isDark == wantDark -> preset.id
        wantDark -> "pine-ink"
        else -> "xuan"
    }
}

@Immutable
data class SujiColors(
    val paperThemeId: String,
    val accentMode: String = "paper",
    val monetTintPaper: Boolean = false,
    val isDark: Boolean,
    val paperTexture: String,
    val liquidGlass: Boolean,
    val paper: Color,
    val paperWarm: Color,
    val paperDeep: Color,
    val ink: Color,
    val inkSoft: Color,
    val inkFaint: Color,
    val inkGhost: Color,
    val accent: Color,
    val accentLight: Color,
    val accentMist: Color,
    val accentGlow: Color,
    val stone: Color,
    val cloud: Color,
    val prismWarm: Color,
    val prismCool: Color,
    val danger: Color,
    val paperHex: String,
    val paperWarmHex: String,
    val paperDeepHex: String,
    val inkHex: String,
    val inkSoftHex: String,
    val accentHex: String,
    val accentMistHex: String
) {
    val cardSurface: Color
        get() = if (isDark) lerp(paperWarm, Color.White, 0.08f) else cloud

    val onAccent: Color
        get() = if (isDark) cloud else Color.White
}

fun resolveSujiColors(
    paperThemeId: String,
    themeMode: String,
    systemDark: Boolean,
    monetSeedHex: String,
    paperTexture: String,
    liquidGlass: Boolean,
    accentMode: String = "paper",
    monetTintPaper: Boolean = false
): SujiColors {
    val migrated = migrateLegacyAppearance(paperThemeId, themeMode, accentMode, monetTintPaper, systemDark)
    val effectiveId = resolvePaperThemeForMode(themeMode, migrated.paperThemeId, systemDark)
    val effective = PAPER_THEME_PRESETS.firstOrNull { it.id == effectiveId }
        ?: PAPER_THEME_PRESETS.first()
    val isDark = effective.isDark
    val useMonet = migrated.accentMode == "monet"
    val monet = if (useMonet) MonetEngine.buildPalette(monetSeedHex, isDark) else null

    val paperHex = if (monet != null && migrated.monetTintPaper) MonetEngine.mixHex(effective.paperHex, monet.paperHex, 0.62f) else effective.paperHex
    val paperWarmHex = if (monet != null && migrated.monetTintPaper) MonetEngine.mixHex(effective.paperWarmHex, monet.paperWarmHex, 0.62f) else effective.paperWarmHex
    val paperDeepHex = if (monet != null && migrated.monetTintPaper) MonetEngine.mixHex(effective.paperDeepHex, monet.paperDeepHex, 0.62f) else effective.paperDeepHex
    val inkHex = if (monet != null && migrated.monetTintPaper) MonetEngine.mixHex(effective.inkHex, monet.inkHex, 0.35f) else effective.inkHex
    val inkSoftHex = if (monet != null && migrated.monetTintPaper) MonetEngine.mixHex(effective.inkSoftHex, monet.inkSoftHex, 0.35f) else effective.inkSoftHex
    val inkFaint = if (monet != null && migrated.monetTintPaper) lerp(MonetEngine.hexToColor(effective.inkFaintHex), monet.inkFaint, 0.35f) else MonetEngine.hexToColor(effective.inkFaintHex)
    val inkGhost = if (monet != null && migrated.monetTintPaper) lerp(MonetEngine.hexToColor(effective.inkGhostHex), monet.inkGhost, 0.35f) else MonetEngine.hexToColor(effective.inkGhostHex)
    val stone = if (monet != null && migrated.monetTintPaper) lerp(MonetEngine.hexToColor(effective.stoneHex), monet.stone, 0.35f) else MonetEngine.hexToColor(effective.stoneHex)
    val cloud = if (monet != null && migrated.monetTintPaper) lerp(MonetEngine.hexToColor(effective.cloudHex), monet.cloud, 0.45f) else MonetEngine.hexToColor(effective.cloudHex)

    val (ar, ag, ab) = MonetEngine.parseHexRgb(effective.accentHex)
    val (ah, aSat, aLight) = MonetEngine.rgbToHsl(ar, ag, ab)
    val prismWarm = monet?.prismWarm ?: MonetEngine.hslToColor((ah + 28f) % 360f, (aSat + 8f).coerceAtMost(56f), if (isDark) 62f else 50f)
    val prismCool = monet?.prismCool ?: MonetEngine.hslToColor((ah + 332f) % 360f, (aSat + 8f).coerceAtMost(56f), if (isDark) 60f else (aLight + 6f).coerceAtLeast(44f))

    return SujiColors(
        paperThemeId = effective.id,
        accentMode = migrated.accentMode,
        monetTintPaper = migrated.monetTintPaper,
        isDark = isDark,
        paperTexture = paperTexture,
        liquidGlass = liquidGlass,
        paper = MonetEngine.hexToColor(paperHex),
        paperWarm = MonetEngine.hexToColor(paperWarmHex),
        paperDeep = MonetEngine.hexToColor(paperDeepHex),
        ink = MonetEngine.hexToColor(inkHex),
        inkSoft = MonetEngine.hexToColor(inkSoftHex),
        inkFaint = inkFaint,
        inkGhost = inkGhost,
        accent = monet?.accent ?: MonetEngine.hexToColor(effective.accentHex),
        accentLight = monet?.accentLight ?: MonetEngine.hexToColor(effective.accentLightHex),
        accentMist = monet?.accentMist ?: MonetEngine.hexToColor(effective.accentMistHex),
        accentGlow = monet?.accentGlow ?: MonetEngine.hexToColor(effective.accentGlowHex),
        stone = stone,
        cloud = cloud,
        prismWarm = prismWarm,
        prismCool = prismCool,
        danger = if (isDark) Color(0xFFE57373) else Color(0xFFC0392B),
        paperHex = paperHex,
        paperWarmHex = paperWarmHex,
        paperDeepHex = paperDeepHex,
        inkHex = inkHex,
        inkSoftHex = inkSoftHex,
        accentHex = monet?.accentHex ?: effective.accentHex,
        accentMistHex = monet?.accentMistHex ?: effective.accentMistHex
    )
}

object SujiFontManager {
    private const val HARMONY_ASSET_PATH = "fonts/HarmonyOS_Sans_SC.ttf"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _harmonyFont = MutableStateFlow<FontFamily?>(null)
    val harmonyFont: StateFlow<FontFamily?> = _harmonyFont.asStateFlow()

    @Volatile
    private var cachedHarmonyTypeface: Typeface? = null

    /**
     * 解锁 HarmonyOS_Sans_SC.ttf 可变字体（fvar `wght` 轴）完整 4 档字重（400/500/600/700），
     * 彻底修复单 Typeface 包装导致标题 SemiBold/Bold 塌成 400 细体的问题。
     */
    @OptIn(ExperimentalTextApi::class)
    private fun buildHarmonyFontFamily(context: Context, fallbackTf: Typeface): FontFamily {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val assets = context.applicationContext.assets
            return runCatching {
                FontFamily(
                    Font(
                        path = HARMONY_ASSET_PATH,
                        assetManager = assets,
                        weight = FontWeight.Normal,
                        variationSettings = FontVariation.Settings(FontVariation.weight(400))
                    ),
                    Font(
                        path = HARMONY_ASSET_PATH,
                        assetManager = assets,
                        weight = FontWeight.Medium,
                        variationSettings = FontVariation.Settings(FontVariation.weight(500))
                    ),
                    Font(
                        path = HARMONY_ASSET_PATH,
                        assetManager = assets,
                        weight = FontWeight.SemiBold,
                        variationSettings = FontVariation.Settings(FontVariation.weight(600))
                    ),
                    Font(
                        path = HARMONY_ASSET_PATH,
                        assetManager = assets,
                        weight = FontWeight.Bold,
                        variationSettings = FontVariation.Settings(FontVariation.weight(700))
                    )
                )
            }.getOrElse { FontFamily(fallbackTf) }
        }
        return FontFamily(fallbackTf)
    }

    fun prewarmAsync(context: Context) {
        if (cachedHarmonyTypeface != null) return
        val appCtx = context.applicationContext
        scope.launch {
            runCatching {
                val tf = Typeface.createFromAsset(appCtx.assets, HARMONY_ASSET_PATH)
                cachedHarmonyTypeface = tf
                _harmonyFont.value = buildHarmonyFontFamily(appCtx, tf)
            }
        }
    }

    fun getOrLoadHarmonyTypeface(context: Context): Typeface {
        cachedHarmonyTypeface?.let { return it }
        return runCatching {
            val appCtx = context.applicationContext
            val tf = Typeface.createFromAsset(appCtx.assets, HARMONY_ASSET_PATH)
            cachedHarmonyTypeface = tf
            _harmonyFont.value = buildHarmonyFontFamily(appCtx, tf)
            tf
        }.getOrElse { Typeface.SANS_SERIF }
    }

    fun resolve(choice: FontChoice, loadedHarmony: FontFamily?): FontFamily = when (choice) {
        FontChoice.HARMONY -> loadedHarmony ?: FontFamily.SansSerif
        FontChoice.SYSTEM -> FontFamily.Default
        FontChoice.SERIF -> FontFamily.Serif
    }
}

val LocalSujiColors = staticCompositionLocalOf {
    resolveSujiColors("xuan", "light", false, MonetEngine.DEFAULT_SEED_HEX, "subtle", false)
}

val LocalSujiFontFamily = staticCompositionLocalOf<FontFamily> { FontFamily.SansSerif }

@Composable
fun SujiTheme(
    paperThemeId: String,
    themeMode: String,
    monetSeedHex: String,
    paperTexture: String,
    liquidGlass: Boolean,
    fontChoice: FontChoice,
    accentMode: String = "paper",
    monetTintPaper: Boolean = false,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val colors = remember(paperThemeId, themeMode, systemDark, monetSeedHex, paperTexture, liquidGlass, accentMode, monetTintPaper) {
        resolveSujiColors(paperThemeId, themeMode, systemDark, monetSeedHex, paperTexture, liquidGlass, accentMode, monetTintPaper)
    }

    val loadedHarmony by SujiFontManager.harmonyFont.collectAsState()
    val fontFamily = remember(fontChoice, loadedHarmony) {
        SujiFontManager.resolve(fontChoice, loadedHarmony)
    }

    val typography = remember(fontFamily) {
        Typography(
            headlineLarge = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 32.sp),
            headlineMedium = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 28.sp),
            titleLarge = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 25.sp),
            titleMedium = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp),
            titleSmall = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
            bodyLarge = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 26.sp),
            bodyMedium = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 22.sp),
            bodySmall = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 18.sp),
            labelLarge = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
            labelMedium = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
            labelSmall = TextStyle(fontFamily = fontFamily, fontWeight = FontWeight.Normal, fontSize = 11.sp, lineHeight = 14.sp)
        )
    }

    val colorScheme = remember(colors) {
        if (colors.isDark) {
            darkColorScheme(
                primary = colors.accent,
                onPrimary = colors.onAccent,
                primaryContainer = colors.accentMist,
                onPrimaryContainer = colors.ink,
                secondary = colors.accentLight,
                background = colors.paper,
                onBackground = colors.ink,
                surface = colors.cardSurface,
                onSurface = colors.ink,
                surfaceVariant = colors.paperWarm,
                onSurfaceVariant = colors.inkSoft,
                outline = colors.paperDeep,
                error = colors.danger
            )
        } else {
            lightColorScheme(
                primary = colors.accent,
                onPrimary = colors.onAccent,
                primaryContainer = colors.accentMist,
                onPrimaryContainer = colors.ink,
                secondary = colors.accentLight,
                background = colors.paper,
                onBackground = colors.ink,
                surface = colors.cardSurface,
                onSurface = colors.ink,
                surfaceVariant = colors.paperWarm,
                onSurfaceVariant = colors.inkSoft,
                outline = colors.paperDeep,
                error = colors.danger
            )
        }
    }

    CompositionLocalProvider(
        LocalSujiColors provides colors,
        LocalSujiFontFamily provides fontFamily
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            content = content
        )
    }
}
