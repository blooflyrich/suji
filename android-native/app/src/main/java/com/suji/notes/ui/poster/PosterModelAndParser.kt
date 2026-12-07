package com.suji.notes.ui.poster

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.toArgb
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.editor.TextBlockKind
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.PAPER_THEME_PRESETS
import java.util.Locale

enum class PosterSealStyle(val wire: String) {
    CINNABAR("cinnabar"),
    THEME("theme");

    companion object {
        fun fromWire(raw: String?): PosterSealStyle =
            if (raw == "theme") THEME else CINNABAR
    }
}

enum class PosterWatermarkDensity(val wire: String) {
    LIGHT("light"),
    MEDIUM("medium"),
    STRONG("strong");

    companion object {
        fun fromWire(raw: String?): PosterWatermarkDensity = when (raw) {
            "medium" -> MEDIUM
            "strong" -> STRONG
            else -> LIGHT
        }
    }
}

@Immutable
data class PosterOptions(
    val footerText: String = "素记 · 纯粹本地",
    val sealText: String = "素记",
    val sealStyle: PosterSealStyle = PosterSealStyle.CINNABAR,
    val watermarkEnabled: Boolean = false,
    val watermarkText: String = "",
    val watermarkDensity: PosterWatermarkDensity = PosterWatermarkDensity.LIGHT,
    val showPaperTexture: Boolean = true,
    val showDate: Boolean = true,
    val showWordCount: Boolean = true,
    val showTags: Boolean = true
) {
    fun normalized(): PosterOptions = copy(
        footerText = footerText.take(48),
        sealText = sealText.take(4),
        watermarkText = watermarkText.take(36)
    )
}

@Immutable
data class PosterLabels(
    val untitled: String = "无标题笔记",
    val emptyBody: String = "（空白笔记）",
    val wordCountSuffix: String = "字",
    val voiceBadge: String = "语音录音"
)

@Immutable
data class PosterPalette(
    val id: String,
    val isDark: Boolean,
    val paperArgb: Int,
    val paperWarmArgb: Int,
    val paperDeepArgb: Int,
    val inkArgb: Int,
    val inkSoftArgb: Int,
    val inkFaintArgb: Int,
    val accentArgb: Int,
    val accentMistArgb: Int,
    /** 仅莫奈彩宣启用：左上暖光与右下冷光双韵水彩晕染色，显著拉开与常规纯色纸张的肉眼层次。 */
    val washWarmArgb: Int? = null,
    val washCoolArgb: Int? = null
)

object PosterPaletteResolver {
    fun resolve(
        paperThemeId: String,
        monetSeedHex: String,
        monetDark: Boolean,
        accentMode: String = "paper",
        monetTintPaper: Boolean = false
    ): PosterPalette {
        val compatMonet = paperThemeId == "monet"
        val resolvedPaperId = if (compatMonet) {
            if (monetDark) "pine-ink" else "xuan"
        } else {
            normalizeThemeId(paperThemeId)
        }
        val preset = PAPER_THEME_PRESETS.firstOrNull { it.id == resolvedPaperId } ?: PAPER_THEME_PRESETS.first()
        val effectiveAccentMode = if (compatMonet) "monet" else accentMode
        val effectiveTintPaper = compatMonet || monetTintPaper

        if (effectiveAccentMode != "monet") {
            return PosterPalette(
                id = preset.id,
                isDark = preset.isDark,
                paperArgb = MonetEngine.hexToColor(preset.paperHex).toArgb(),
                paperWarmArgb = MonetEngine.hexToColor(preset.paperWarmHex).toArgb(),
                paperDeepArgb = MonetEngine.hexToColor(preset.paperDeepHex).toArgb(),
                inkArgb = MonetEngine.hexToColor(preset.inkHex).toArgb(),
                inkSoftArgb = MonetEngine.hexToColor(preset.inkSoftHex).toArgb(),
                inkFaintArgb = MonetEngine.hexToColor(preset.inkFaintHex).toArgb(),
                accentArgb = MonetEngine.hexToColor(preset.accentHex).toArgb(),
                accentMistArgb = MonetEngine.hexToColor(preset.accentMistHex).toArgb()
            )
        }

        val monet = buildPosterMonetPalette(monetSeedHex, preset.isDark)
        if (!effectiveTintPaper) {
            return PosterPalette(
                id = preset.id,
                isDark = preset.isDark,
                paperArgb = MonetEngine.hexToColor(preset.paperHex).toArgb(),
                paperWarmArgb = MonetEngine.hexToColor(preset.paperWarmHex).toArgb(),
                paperDeepArgb = MonetEngine.hexToColor(preset.paperDeepHex).toArgb(),
                inkArgb = MonetEngine.hexToColor(preset.inkHex).toArgb(),
                inkSoftArgb = MonetEngine.hexToColor(preset.inkSoftHex).toArgb(),
                inkFaintArgb = MonetEngine.hexToColor(preset.inkFaintHex).toArgb(),
                accentArgb = monet.accentArgb,
                accentMistArgb = monet.accentMistArgb
            )
        }

        val appMonet = MonetEngine.buildPalette(monetSeedHex, preset.isDark)
        return PosterPalette(
            id = preset.id,
            isDark = preset.isDark,
            paperArgb = MonetEngine.hexToColor(MonetEngine.mixHex(preset.paperHex, appMonet.paperHex, 0.62f)).toArgb(),
            paperWarmArgb = MonetEngine.hexToColor(MonetEngine.mixHex(preset.paperWarmHex, appMonet.paperWarmHex, 0.62f)).toArgb(),
            paperDeepArgb = MonetEngine.hexToColor(MonetEngine.mixHex(preset.paperDeepHex, appMonet.paperDeepHex, 0.62f)).toArgb(),
            inkArgb = MonetEngine.hexToColor(MonetEngine.mixHex(preset.inkHex, appMonet.inkHex, 0.35f)).toArgb(),
            inkSoftArgb = MonetEngine.hexToColor(MonetEngine.mixHex(preset.inkSoftHex, appMonet.inkSoftHex, 0.35f)).toArgb(),
            inkFaintArgb = MonetEngine.hexToColor(preset.inkFaintHex).toArgb(),
            accentArgb = monet.accentArgb,
            accentMistArgb = monet.accentMistArgb,
            washWarmArgb = monet.washWarmArgb,
            washCoolArgb = monet.washCoolArgb
        )
    }

    /**
     * 专供海报长图的「莫奈彩宣 / 暗墨韵」增强色盘：
     * - 解决主界面阅读纸 `L=96.2%, S=10~21%` 在长图缩略预览上与宣纸/霜白 ΔE 过小的问题；
     * - 浅色降至 `L=90.6%` 并提升纸面矿物饱和度至 `24~42%`，深色提至 `L=14.6%, S=20~38%`，
     *   叠加邻近 ±28° 双韵水彩晕染光晕，一眼可辨且依旧保持东方克制雅致。
     */
    private fun buildPosterMonetPalette(seedHex: String, isDark: Boolean): PosterPalette {
        val norm = MonetEngine.normalizeHex(seedHex) ?: MonetEngine.DEFAULT_SEED_HEX
        val (r, g, b) = MonetEngine.parseHexRgb(norm)
        val (rawH, rawS, _) = MonetEngine.rgbToHsl(r, g, b)
        val isAchromatic = rawS < 6f
        val h = if (isAchromatic) (if (rawS >= 1.5f) rawH else 216f) else rawH
        val baseS = if (isAchromatic) 16f else rawS
        val warmH = if (isAchromatic) 36f else (h + 28f) % 360f
        val coolH = if (isAchromatic) 216f else (h + 330f) % 360f

        if (isDark) {
            val paperS = if (isAchromatic) 12f else (baseS * 0.56f).coerceIn(22f, 38f)
            val accentS = if (isAchromatic) 18f else (baseS * 0.90f).coerceIn(38f, 64f)
            return PosterPalette(
                id = "monet",
                isDark = true,
                paperArgb = MonetEngine.hslToColor(h, paperS, 14.6f).toArgb(),
                paperWarmArgb = MonetEngine.hslToColor(h, (paperS + 4f).coerceAtMost(42f), 19.8f).toArgb(),
                paperDeepArgb = MonetEngine.hslToColor(h, (paperS + 6f).coerceAtMost(46f), 29.5f).toArgb(),
                inkArgb = MonetEngine.hslToColor(h, (paperS * 0.55f).coerceIn(6f, 16f), 93.0f).toArgb(),
                inkSoftArgb = MonetEngine.hslToColor(h, (paperS * 0.52f).coerceIn(6f, 16f), 77.5f).toArgb(),
                inkFaintArgb = MonetEngine.hslToColor(h, (paperS * 0.45f).coerceIn(5f, 14f), 59.0f).toArgb(),
                accentArgb = MonetEngine.hslToColor(h, accentS, 69.0f).toArgb(),
                accentMistArgb = MonetEngine.hslToColor(h, (paperS + 8f).coerceAtMost(46f), 23.0f).toArgb(),
                washWarmArgb = MonetEngine.hslToColor(warmH, (accentS * 0.95f).coerceIn(22f, 64f), 46f).toArgb(),
                washCoolArgb = MonetEngine.hslToColor(coolH, (accentS * 0.90f).coerceIn(22f, 62f), 42f).toArgb()
            )
        }

        val paperS = if (isAchromatic) 13f else (baseS * 0.62f).coerceIn(25f, 44f)
        val accentS = if (isAchromatic) 20f else (baseS * 0.92f).coerceIn(36f, 62f)
        val accentL = if (!isAchromatic && h in 42f..98f) 30f else 33f
        return PosterPalette(
            id = "monet",
            isDark = false,
            paperArgb = MonetEngine.hslToColor(h, paperS, 90.6f).toArgb(),
            paperWarmArgb = MonetEngine.hslToColor(h, (paperS + 5f).coerceAtMost(48f), 85.6f).toArgb(),
            paperDeepArgb = MonetEngine.hslToColor(h, (paperS + 6f).coerceAtMost(50f), 75.5f).toArgb(),
            inkArgb = MonetEngine.hslToColor(h, (paperS * 0.5f).coerceIn(8f, 20f), 12.0f).toArgb(),
            inkSoftArgb = MonetEngine.hslToColor(h, (paperS * 0.48f).coerceIn(8f, 18f), 24.5f).toArgb(),
            inkFaintArgb = MonetEngine.hslToColor(h, (paperS * 0.42f).coerceIn(7f, 16f), 41.0f).toArgb(),
            accentArgb = MonetEngine.hslToColor(h, accentS, accentL).toArgb(),
            accentMistArgb = MonetEngine.hslToColor(h, (paperS + 8f).coerceAtMost(52f), 83.2f).toArgb(),
            washWarmArgb = MonetEngine.hslToColor(warmH, (accentS * 0.92f).coerceIn(24f, 64f), 64f).toArgb(),
            washCoolArgb = MonetEngine.hslToColor(coolH, (accentS * 0.90f).coerceIn(24f, 62f), 60f).toArgb()
        )
    }

    fun normalizeThemeId(raw: String?): String =
        if (PAPER_THEME_PRESETS.any { it.id == raw }) raw!! else "xuan"
}

object PosterOptionsStore {
    private const val PREFS_NAME = "suji_poster_options_v1"

    fun load(context: Context, defaultFooter: String, defaultSeal: String): PosterOptions {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains("initialized")) {
            return PosterOptions(footerText = defaultFooter, sealText = defaultSeal)
        }
        return PosterOptions(
            footerText = prefs.getString("footerText", defaultFooter).orEmpty(),
            sealText = prefs.getString("sealText", defaultSeal).orEmpty(),
            sealStyle = PosterSealStyle.fromWire(prefs.getString("sealStyle", null)),
            watermarkEnabled = prefs.getBoolean("watermarkEnabled", false),
            watermarkText = prefs.getString("watermarkText", "").orEmpty(),
            watermarkDensity = PosterWatermarkDensity.fromWire(prefs.getString("watermarkDensity", null)),
            showPaperTexture = prefs.getBoolean("showPaperTexture", true),
            showDate = prefs.getBoolean("showDate", true),
            showWordCount = prefs.getBoolean("showWordCount", true),
            showTags = prefs.getBoolean("showTags", true)
        ).normalized()
    }

    fun save(context: Context, options: PosterOptions) {
        val n = options.normalized()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("initialized", true)
            .putString("footerText", n.footerText)
            .putString("sealText", n.sealText)
            .putString("sealStyle", n.sealStyle.wire)
            .putBoolean("watermarkEnabled", n.watermarkEnabled)
            .putString("watermarkText", n.watermarkText)
            .putString("watermarkDensity", n.watermarkDensity.wire)
            .putBoolean("showPaperTexture", n.showPaperTexture)
            .putBoolean("showDate", n.showDate)
            .putBoolean("showWordCount", n.showWordCount)
            .putBoolean("showTags", n.showTags)
            .apply()
    }
}

sealed interface PosterBlock {
    data class Heading(val level: Int, val text: String) : PosterBlock
    data class Paragraph(val text: String) : PosterBlock
    data class Quote(val text: String) : PosterBlock
    data class ListItem(val prefix: String, val text: String, val checked: Boolean? = null) : PosterBlock
    data class Code(val text: String) : PosterBlock
    data class MathBlock(val latex: String) : PosterBlock
    data object Divider : PosterBlock
    data class Image(val src: String, val alt: String = "") : PosterBlock
    data object AudioBadge : PosterBlock
}

/**
 * 纯 Kotlin 宣纸长图块解析器与日期格式化工具（100% JVM 单测覆盖）。
 */
object PosterContentParser {
    private val HR_RE = Regex("""^(?:---+|\*\*\*+|___+)$""")
    private val MD_IMG_SOLE_RE = Regex("""^!\[([^\]]*)]\((?:<([^>]+)>|([^)\s]+))(?:\s+"[^"]*")?\)$""")
    private val MD_IMG_INLINE_RE = Regex("""!\[([^\]]*)]\((?:<([^>]+)>|([^)\s]+))(?:\s+"[^"]*")?\)""")
    private val HTML_IMG_RE = Regex("""<img\b[^>]*\b(?:data-floral-src|data-floral-image|src)=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_AUDIO_RE = Regex("""^<audio\b""", RegexOption.IGNORE_CASE)
    private val HEADING_RE = Regex("""^(#{1,3})\s+(.+)$""")
    private val TASK_RE = Regex("""^[-*+]\s+\[([ xX])]\s+(.+)$""")
    private val UL_RE = Regex("""^[-*+]\s+(.+)$""")
    private val OL_RE = Regex("""^(\d+\.)\s+(.+)$""")
    private val QUOTE_RE = Regex("""^>\s*(.*)$""")
    private val CALLOUT_PREFIX_RE = Regex("""^\[![A-Z]+]\s*""", RegexOption.IGNORE_CASE)
    private val ISO_DATE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})(?:[T\s](\d{2}):(\d{2}))?""")

    fun formatPosterDate(iso: String?): String {
        val raw = iso?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val m = ISO_DATE_RE.find(raw) ?: return raw.take(16)
        val y = m.groupValues[1]; val mo = m.groupValues[2]; val d = m.groupValues[3]
        val hh = m.groupValues[4]; val mm = m.groupValues[5]
        return if (hh.isNotEmpty() && mm.isNotEmpty()) "$y.$mo.$d $hh:$mm" else "$y.$mo.$d"
    }

    fun stripInlineMarkdown(text: String): String = text
        .replace(MD_IMG_INLINE_RE, "")
        .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
        .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
        .replace(Regex("""__(.+?)__"""), "$1")
        .replace(Regex("""\*(.+?)\*"""), "$1")
        .replace(Regex("""_(.+?)_"""), "$1")
        .replace(Regex("""~~(.+?)~~"""), "$1")
        .replace(Regex("""`([^`]+)`"""), "$1")
        .replace(Regex("""</?(?:mark|u|strong|b|em|i|s|del|code|span|a)\b[^>]*>""", RegexOption.IGNORE_CASE), "")
        .trim()

    fun parse(content: String, isPlain: Boolean): List<PosterBlock> {
        if (content.isBlank()) return emptyList()
        if (isPlain) return parsePlain(content)
        return parseMarkdown(content)
    }

    private fun parsePlain(html: String): List<PosterBlock> {
        val plainBlocks = PlainHtmlCodec.parseHtmlToBlocks(html)
        val out = mutableListOf<PosterBlock>()
        var orderedCounter = 0
        for (b in plainBlocks) {
            when (b) {
                is PlainBlock.Text -> {
                    val t = b.text.trim()
                    if (b.kind != TextBlockKind.ORDERED) orderedCounter = 0
                    if (t.isEmpty()) continue
                    when (b.kind) {
                        TextBlockKind.H1 -> out.add(PosterBlock.Heading(1, t))
                        TextBlockKind.H2 -> out.add(PosterBlock.Heading(2, t))
                        TextBlockKind.H3 -> out.add(PosterBlock.Heading(3, t))
                        TextBlockKind.QUOTE -> out.add(PosterBlock.Quote(t))
                        TextBlockKind.BULLET -> out.add(PosterBlock.ListItem("•", t))
                        TextBlockKind.ORDERED -> {
                            orderedCounter++
                            out.add(PosterBlock.ListItem("$orderedCounter.", t))
                        }
                        TextBlockKind.PARAGRAPH -> out.add(PosterBlock.Paragraph(t))
                    }
                }
                is PlainBlock.Image -> {
                    orderedCounter = 0
                    if (b.src.isNotBlank()) out.add(PosterBlock.Image(b.src.trim(), b.alt))
                }
                is PlainBlock.Audio -> {
                    orderedCounter = 0
                    out.add(PosterBlock.AudioBadge)
                }
                is PlainBlock.Divider -> {
                    orderedCounter = 0
                    out.add(PosterBlock.Divider)
                }
            }
        }
        return out
    }

    private fun parseMarkdown(md: String): List<PosterBlock> {
        val out = mutableListOf<PosterBlock>()
        val lines = md.replace("\r\n", "\n").split("\n")
        var inCode = false
        val codeBuf = mutableListOf<String>()
        var inMath = false
        val mathBuf = mutableListOf<String>()

        for (raw in lines) {
            val trimmed = raw.trim()
            if (!inMath && trimmed.startsWith("```")) {
                if (inCode) {
                    out.add(PosterBlock.Code(codeBuf.joinToString("\n")))
                    codeBuf.clear()
                    inCode = false
                } else {
                    inCode = true
                }
                continue
            }
            if (inCode) { codeBuf.add(raw); continue }

            if (trimmed == "$$") {
                if (inMath) {
                    val expr = mathBuf.joinToString("\n").trim()
                    if (expr.isNotEmpty()) out.add(PosterBlock.MathBlock(expr))
                    mathBuf.clear()
                    inMath = false
                } else {
                    inMath = true
                }
                continue
            }
            if (inMath) { mathBuf.add(raw); continue }

            if (trimmed.startsWith("$$") && trimmed.endsWith("$$") && trimmed.length > 4) {
                val expr = trimmed.substring(2, trimmed.length - 2).trim()
                if (expr.isNotEmpty()) out.add(PosterBlock.MathBlock(expr))
                continue
            }
            if (trimmed.isEmpty()) continue
            if (HR_RE.matches(trimmed)) { out.add(PosterBlock.Divider); continue }

            val mdImg = MD_IMG_SOLE_RE.matchEntire(trimmed)
            if (mdImg != null) {
                val src = mdImg.groupValues[2].ifEmpty { mdImg.groupValues[3] }.trim()
                if (src.isNotEmpty()) out.add(PosterBlock.Image(src, mdImg.groupValues[1]))
                continue
            }
            val htmlImg = HTML_IMG_RE.find(trimmed)
            if (htmlImg != null) {
                val src = htmlImg.groupValues[1].trim()
                if (src.isNotEmpty()) out.add(PosterBlock.Image(src))
                continue
            }
            if (HTML_AUDIO_RE.containsMatchIn(trimmed)) { out.add(PosterBlock.AudioBadge); continue }

            val heading = HEADING_RE.matchEntire(trimmed)
            if (heading != null) {
                out.add(PosterBlock.Heading(heading.groupValues[1].length, stripInlineMarkdown(heading.groupValues[2])))
                continue
            }
            val task = TASK_RE.matchEntire(trimmed)
            if (task != null) {
                val checked = task.groupValues[1].lowercase(Locale.US) == "x"
                out.add(PosterBlock.ListItem(if (checked) "☑" else "☐", stripInlineMarkdown(task.groupValues[2]), checked))
                continue
            }
            val ul = UL_RE.matchEntire(trimmed)
            if (ul != null) {
                out.add(PosterBlock.ListItem("•", stripInlineMarkdown(ul.groupValues[1])))
                continue
            }
            val ol = OL_RE.matchEntire(trimmed)
            if (ol != null) {
                out.add(PosterBlock.ListItem(ol.groupValues[1], stripInlineMarkdown(ol.groupValues[2])))
                continue
            }
            val quote = QUOTE_RE.matchEntire(trimmed)
            if (quote != null) {
                val q = quote.groupValues[1].replace(CALLOUT_PREFIX_RE, "").trim()
                if (q.isNotEmpty()) out.add(PosterBlock.Quote(stripInlineMarkdown(q)))
                continue
            }

            val inlineImgs = MD_IMG_INLINE_RE.findAll(trimmed)
                .map { it.groupValues[2].ifEmpty { it.groupValues[3] }.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            val clean = stripInlineMarkdown(trimmed)
            if (clean.isNotEmpty()) out.add(PosterBlock.Paragraph(clean))
            inlineImgs.forEach { out.add(PosterBlock.Image(it)) }
        }
        if (inCode && codeBuf.isNotEmpty()) out.add(PosterBlock.Code(codeBuf.joinToString("\n")))
        if (inMath && mathBuf.isNotEmpty()) out.add(PosterBlock.MathBlock(mathBuf.joinToString("\n").trim()))
        return out
    }
}
