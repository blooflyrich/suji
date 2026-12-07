package com.suji.notes.ui.theme

import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DesignerMonetPreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val hex: String
)

data class OrientalMonetPalette(
    val isDark: Boolean,
    val seedHex: String,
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
    val paperHex: String,
    val paperWarmHex: String,
    val paperDeepHex: String,
    val inkHex: String,
    val inkSoftHex: String,
    val accentHex: String,
    val accentMistHex: String
)

/**
 * 东方低饱和矿物莫奈引擎（1:1 复刻 v3.2.2 创意总监画廊级色谱与三星无彩色护栏算法）。
 */
object MonetEngine {
    const val DEFAULT_SEED_HEX = "#56728c"

    val DESIGNER_PRESETS: List<DesignerMonetPreset> = listOf(
        DesignerMonetPreset("mist-pine", "松雾", "清雅苔绿", "#627868"),
        DesignerMonetPreset("slate-blue", "远山", "雾岚黛蓝", "#56728c"),
        DesignerMonetPreset("mocha", "摩卡", "温润暖棕", "#8c6d58"),
        DesignerMonetPreset("terracotta", "陶土", "窑变赤陶", "#a86452"),
        DesignerMonetPreset("smoked-plum", "烟梅", "柔雾蔷薇", "#9e6978"),
        DesignerMonetPreset("wisteria", "暮岚", "静谧紫藤", "#776b94"),
        DesignerMonetPreset("amber", "琥珀", "檀香鎏金", "#a18452"),
        DesignerMonetPreset("graphite", "钛墨", "极简石墨", "#5e6268")
    )

    private val HEX6_RE = Regex("^#?[0-9a-fA-F]{6}$")

    fun normalizeHex(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val t = value.trim().lowercase()
        if (!HEX6_RE.matches(t)) return null
        return if (t.startsWith("#")) t else "#$t"
    }

    fun parseHexRgb(hex: String): Triple<Int, Int, Int> {
        val norm = normalizeHex(hex) ?: DEFAULT_SEED_HEX
        val n = norm.substring(1).toInt(16)
        return Triple((n shr 16) and 0xFF, (n shr 8) and 0xFF, n and 0xFF)
    }

    fun hexToColor(hex: String): Color {
        val (r, g, b) = parseHexRgb(hex)
        return Color(r, g, b, 255)
    }

    fun rgbToHex(r: Int, g: Int, b: Int): String =
        "#%02x%02x%02x".format(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))

    /** 精确 RGB 线性混色（weight = 0 返回原纸色，weight = 1 返回目标莫奈色）。 */
    fun mixHex(baseHex: String, targetHex: String, weight: Float): String {
        val w = weight.coerceIn(0f, 1f)
        val (br, bg, bb) = parseHexRgb(baseHex)
        val (tr, tg, tb) = parseHexRgb(targetHex)
        return rgbToHex(
            (br + (tr - br) * w).roundToInt(),
            (bg + (tg - bg) * w).roundToInt(),
            (bb + (tb - bb) * w).roundToInt()
        )
    }

    fun rgbToHsl(r: Int, g: Int, b: Int): Triple<Float, Float, Float> {
        val rn = r.coerceIn(0, 255) / 255f
        val gn = g.coerceIn(0, 255) / 255f
        val bn = b.coerceIn(0, 255) / 255f
        val mx = max(rn, max(gn, bn))
        val mn = min(rn, min(gn, bn))
        val l = (mx + mn) / 2f
        val d = mx - mn
        if (d == 0f) return Triple(0f, 0f, l * 100f)
        val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
        val hRaw = when (mx) {
            rn -> (gn - bn) / d + (if (gn < bn) 6f else 0f)
            gn -> (bn - rn) / d + 2f
            else -> (rn - gn) / d + 4f
        }
        return Triple(((hRaw * 60f) + 360f) % 360f, s * 100f, l * 100f)
    }

    fun hslToRgb(h: Float, s: Float, l: Float): Triple<Int, Int, Int> {
        val hn = ((h % 360f) + 360f) % 360f
        val sn = s.coerceIn(0f, 100f) / 100f
        val ln = l.coerceIn(0f, 100f) / 100f
        if (sn == 0f) {
            val v = (ln * 255f).roundToInt()
            return Triple(v, v, v)
        }
        val q = if (ln < 0.5f) ln * (1f + sn) else ln + sn - ln * sn
        val p = 2f * ln - q
        fun hue2rgb(tIn: Float): Float {
            var t = tIn
            if (t < 0f) t += 1f
            if (t > 1f) t -= 1f
            return when {
                t < 1f / 6f -> p + (q - p) * 6f * t
                t < 1f / 2f -> q
                t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                else -> p
            }
        }
        val hu = hn / 360f
        return Triple(
            (hue2rgb(hu + 1f / 3f) * 255f).roundToInt(),
            (hue2rgb(hu) * 255f).roundToInt(),
            (hue2rgb(hu - 1f / 3f) * 255f).roundToInt()
        )
    }

    fun hslToHex(h: Float, s: Float, l: Float): String {
        val (r, g, b) = hslToRgb(h, s, l)
        return rgbToHex(r, g, b)
    }

    fun hslToColor(h: Float, s: Float, l: Float): Color {
        val (r, g, b) = hslToRgb(h, s, l)
        return Color(r, g, b, 255)
    }

    fun buildPalette(seedHex: String?, isDark: Boolean): OrientalMonetPalette {
        val norm = normalizeHex(seedHex) ?: DEFAULT_SEED_HEX
        val (r, g, b) = parseHexRgb(norm)
        val (rawH, rawS, _) = rgbToHsl(r, g, b)
        val isAchromatic = rawS < 6f

        if (isAchromatic) {
            val nh = if (rawS >= 1.5f) rawH else 215f
            if (isDark) {
                val paperHex = hslToHex(nh, 4f, 11.5f)
                val paperWarmHex = hslToHex(nh, 4f, 15.5f)
                val paperDeepHex = hslToHex(nh, 5f, 22.0f)
                val inkHex = hslToHex(nh, 4f, 92.0f)
                val inkSoftHex = hslToHex(nh, 4f, 74.0f)
                val accentHex = hslToHex(nh, 8f, 72.0f)
                val accentMistHex = hslToHex(nh, 6f, 20.0f)
                return OrientalMonetPalette(
                    isDark = true,
                    seedHex = norm,
                    paper = hexToColor(paperHex),
                    paperWarm = hexToColor(paperWarmHex),
                    paperDeep = hexToColor(paperDeepHex),
                    ink = hexToColor(inkHex),
                    inkSoft = hexToColor(inkSoftHex),
                    inkFaint = hslToColor(nh, 4f, 56.0f),
                    inkGhost = hslToColor(nh, 4f, 42.0f),
                    accent = hexToColor(accentHex),
                    accentLight = hslToColor(nh, 8f, 80.0f),
                    accentMist = hexToColor(accentMistHex),
                    accentGlow = hslToColor(nh, 7f, 26.0f),
                    stone = hslToColor(nh, 4f, 58.0f),
                    cloud = hslToColor(nh, 4f, 9.2f),
                    prismWarm = hslToColor(36f, 12f, 64f),
                    prismCool = hslToColor(215f, 14f, 62f),
                    paperHex = paperHex,
                    paperWarmHex = paperWarmHex,
                    paperDeepHex = paperDeepHex,
                    inkHex = inkHex,
                    inkSoftHex = inkSoftHex,
                    accentHex = accentHex,
                    accentMistHex = accentMistHex
                )
            }
            val paperHex = hslToHex(nh, 4f, 96.6f)
            val paperWarmHex = hslToHex(nh, 5f, 93.2f)
            val paperDeepHex = hslToHex(nh, 6f, 87.4f)
            val inkHex = hslToHex(nh, 6f, 11.5f)
            val inkSoftHex = hslToHex(nh, 5f, 25.0f)
            val accentHex = hslToHex(nh, 9f, 31.0f)
            val accentMistHex = hslToHex(nh, 6f, 90.5f)
            return OrientalMonetPalette(
                isDark = false,
                seedHex = norm,
                paper = hexToColor(paperHex),
                paperWarm = hexToColor(paperWarmHex),
                paperDeep = hexToColor(paperDeepHex),
                ink = hexToColor(inkHex),
                inkSoft = hexToColor(inkSoftHex),
                inkFaint = hslToColor(nh, 4f, 44.0f),
                inkGhost = hslToColor(nh, 4f, 60.0f),
                accent = hexToColor(accentHex),
                accentLight = hslToColor(nh, 8f, 40.0f),
                accentMist = hexToColor(accentMistHex),
                accentGlow = hslToColor(nh, 8f, 84.0f),
                stone = hslToColor(nh, 4f, 44.0f),
                cloud = hslToColor(nh, 3f, 99.4f),
                prismWarm = hslToColor(34f, 14f, 54f),
                prismCool = hslToColor(215f, 16f, 52f),
                paperHex = paperHex,
                paperWarmHex = paperWarmHex,
                paperDeepHex = paperDeepHex,
                inkHex = inkHex,
                inkSoftHex = inkSoftHex,
                accentHex = accentHex,
                accentMistHex = accentMistHex
            )
        }

        val h = rawH
        val s = rawS
        val isBrightYellow = h in 42f..98f
        val accentLightL = if (isBrightYellow) 31f else 35f
        val prismWarmH = (h + 26f) % 360f
        val prismCoolH = (h + 332f) % 360f

        if (isDark) {
            val paperS = (s * 0.28f).coerceIn(9f, 19f)
            val accentS = (s * 0.82f).coerceIn(28f, 56f)
            val paperHex = hslToHex(h, paperS, 12.2f)
            val paperWarmHex = hslToHex(h, (paperS + 2f).coerceIn(10f, 21f), 16.2f)
            val paperDeepHex = hslToHex(h, (paperS + 3f).coerceIn(11f, 23f), 22.8f)
            val inkHex = hslToHex(h, (paperS * 0.7f).coerceIn(5f, 13f), 91.5f)
            val inkSoftHex = hslToHex(h, (paperS * 0.65f).coerceIn(5f, 12f), 74.0f)
            val accentHex = hslToHex(h, accentS, 65f)
            val accentMistHex = hslToHex(h, (s * 0.4f).coerceIn(14f, 28f), 19.5f)
            return OrientalMonetPalette(
                isDark = true,
                seedHex = norm,
                paper = hexToColor(paperHex),
                paperWarm = hexToColor(paperWarmHex),
                paperDeep = hexToColor(paperDeepHex),
                ink = hexToColor(inkHex),
                inkSoft = hexToColor(inkSoftHex),
                inkFaint = hslToColor(h, (paperS * 0.55f).coerceIn(4f, 10f), 56.0f),
                inkGhost = hslToColor(h, (paperS * 0.45f).coerceIn(4f, 9f), 42.0f),
                accent = hexToColor(accentHex),
                accentLight = hslToColor(h, (accentS + 4f).coerceIn(32f, 60f), 74f),
                accentMist = hexToColor(accentMistHex),
                accentGlow = hslToColor(h, (s * 0.45f).coerceIn(16f, 32f), 25.5f),
                stone = hslToColor(h, (paperS * 0.55f).coerceIn(5f, 12f), 57.0f),
                cloud = hslToColor(h, (paperS * 0.9f).coerceIn(7f, 15f), 9.6f),
                prismWarm = hslToColor(prismWarmH, (accentS + 6f).coerceIn(30f, 56f), 62f),
                prismCool = hslToColor(prismCoolH, (accentS + 6f).coerceIn(30f, 56f), 60f),
                paperHex = paperHex,
                paperWarmHex = paperWarmHex,
                paperDeepHex = paperDeepHex,
                inkHex = inkHex,
                inkSoftHex = inkSoftHex,
                accentHex = accentHex,
                accentMistHex = accentMistHex
            )
        }

        val paperS = (s * 0.34f).coerceIn(10f, 21f)
        val accentS = (s * 0.85f).coerceIn(26f, 52f)
        val paperHex = hslToHex(h, paperS, 96.2f)
        val paperWarmHex = hslToHex(h, (paperS + 3f).coerceIn(13f, 24f), 92.8f)
        val paperDeepHex = hslToHex(h, (paperS + 3f).coerceIn(13f, 24f), 87.2f)
        val inkHex = hslToHex(h, (paperS * 0.7f).coerceIn(7f, 16f), 11.8f)
        val inkSoftHex = hslToHex(h, (paperS * 0.65f).coerceIn(7f, 15f), 24.5f)
        val accentHex = hslToHex(h, accentS, accentLightL)
        val accentMistHex = hslToHex(h, (s * 0.48f).coerceIn(18f, 36f), 90.2f)
        return OrientalMonetPalette(
            isDark = false,
            seedHex = norm,
            paper = hexToColor(paperHex),
            paperWarm = hexToColor(paperWarmHex),
            paperDeep = hexToColor(paperDeepHex),
            ink = hexToColor(inkHex),
            inkSoft = hexToColor(inkSoftHex),
            inkFaint = hslToColor(h, (paperS * 0.55f).coerceIn(5f, 13f), 43.5f),
            inkGhost = hslToColor(h, (paperS * 0.45f).coerceIn(5f, 11f), 60.0f),
            accent = hexToColor(accentHex),
            accentLight = hslToColor(h, (accentS - 2f).coerceIn(24f, 50f), accentLightL + 8f),
            accentMist = hexToColor(accentMistHex),
            accentGlow = hslToColor(h, (s * 0.52f).coerceIn(20f, 40f), 84.5f),
            stone = hslToColor(h, (paperS * 0.5f).coerceIn(6f, 13f), 42.0f),
            cloud = hslToColor(h, (paperS * 0.6f).coerceIn(6f, 14f), 99.2f),
            prismWarm = hslToColor(prismWarmH, (accentS + 8f).coerceIn(30f, 54f), 50f),
            prismCool = hslToColor(prismCoolH, (accentS + 8f).coerceIn(30f, 54f), 48f),
            paperHex = paperHex,
            paperWarmHex = paperWarmHex,
            paperDeepHex = paperDeepHex,
            inkHex = inkHex,
            inkSoftHex = inkSoftHex,
            accentHex = accentHex,
            accentMistHex = accentMistHex
        )
    }

    /** 按稳定哈希对无封面图卡片微偏移棱镜主色相（±18°），使每张液态玻璃卡片温润而独特。 */
    fun deriveCardPrismColor(seedKey: String, baseAccentHex: String, isDark: Boolean): Color {
        var hash = 0
        for (ch in seedKey) {
            hash = (hash * 31 + ch.code)
        }
        val hueOffset = (abs(hash) % 37) - 18
        val (r, g, b) = parseHexRgb(baseAccentHex)
        val (h, s, _) = rgbToHsl(r, g, b)
        val safeH = ((if (s < 8f) 144f else h) + hueOffset + 360f) % 360f
        val safeS = (if (s < 8f) 34f else s * 0.85f).coerceIn(32f, 58f)
        val safeL = if (isDark) 63f else 47f
        return hslToColor(safeH, safeS, safeL)
    }

    /**
     * 原生直取系统壁纸真实主色（1:1 复刻 v3.2.2 三星 One UI 护栏与 Android 12+ 三级系统色兜底）：
     * 1. 优先读取 `WallpaperManager.getWallpaperColors(FLAG_SYSTEM)` 三个候选色，按色度与可用明度评分；
     * 2. 若壁纸近乎纯灰/黑白（饱和度 < 5.5%），尝试从 Android 12+ `system_accent1_500/600`、`system_accent3_500` 中找非灰系统色；
     * 3. 仍无彩色时忠实返回壁纸原灰（触发无彩色极简钛墨模式）。
     */
    fun extractSystemWallpaperSeedHex(context: Context): String? {
        var wallpaperScored: Triple<String, Float, Float>? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching {
                val wm = WallpaperManager.getInstance(context)
                val colors = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
                if (colors != null) {
                    val candidates = listOfNotNull(
                        colors.primaryColor?.toArgb(),
                        colors.secondaryColor?.toArgb(),
                        colors.tertiaryColor?.toArgb()
                    )
                    wallpaperScored = candidates.map { argb ->
                        val r = (argb shr 16) and 0xFF
                        val g = (argb shr 8) and 0xFF
                        val b = argb and 0xFF
                        val (_, s, l) = rgbToHsl(r, g, b)
                        val usableL = if (l in 12f..88f) 1.0f else 0.25f
                        val score = (s + 8f) * usableL
                        Triple(rgbToHex(r, g, b), score, s)
                    }.maxByOrNull { it.second }
                }
            }
        }
        if (wallpaperScored != null && wallpaperScored!!.third >= 5.5f) {
            return wallpaperScored!!.first
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val fallbacks = intArrayOf(
                android.R.color.system_accent1_500,
                android.R.color.system_accent1_600,
                android.R.color.system_accent3_500
            )
            for (resId in fallbacks) {
                val picked = runCatching {
                    val argb = context.getColor(resId)
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val b = argb and 0xFF
                    val (_, s, _) = rgbToHsl(r, g, b)
                    if (s >= 5.5f) rgbToHex(r, g, b) else null
                }.getOrNull()
                if (picked != null) return picked
            }
        }
        if (wallpaperScored != null) {
            return wallpaperScored!!.first
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val argb = context.getColor(android.R.color.system_accent1_500)
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                return rgbToHex(r, g, b)
            }
        }
        return null
    }

    /** 1:1 复刻 `NoteCardWall.tsx` `harmonizeGlassTintRgb`：柔和规整任意 RGB 为温润液态玻璃折射色。 */
    fun harmonizeGlassTint(color: Color, isDark: Boolean): Color {
        val r = (color.red * 255f).roundToInt()
        val g = (color.green * 255f).roundToInt()
        val b = (color.blue * 255f).roundToInt()
        val (h, s, _) = rgbToHsl(r, g, b)
        val safeH = if (s < 8f) 144f else h
        val safeS = (if (s < 8f) 30f else s * 0.85f).coerceIn(30f, 62f)
        val safeL = if (isDark) 62f else 48f
        return hslToColor(safeH, safeS, safeL)
    }
}
