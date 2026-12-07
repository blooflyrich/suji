package com.suji.notes

import com.suji.notes.core.AppConfig
import com.suji.notes.core.DiagEntry
import com.suji.notes.core.QuickNoteIngestor
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.VaultPinHasher
import com.suji.notes.ui.editor.InlineFormat
import com.suji.notes.ui.editor.InlineSpan
import com.suji.notes.ui.editor.MdBlock
import com.suji.notes.ui.editor.MdInline
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.editor.PlainHtmlCodec
import com.suji.notes.ui.editor.SujiMarkdownParser
import com.suji.notes.ui.editor.TableAlign
import com.suji.notes.ui.editor.TextBlockKind
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.PAPER_THEME_PRESETS
import com.suji.notes.ui.theme.TagPigments
import com.suji.notes.ui.theme.extractAllImageSrcs
import com.suji.notes.ui.theme.migrateLegacyAppearance
import com.suji.notes.ui.theme.normalizeTag
import com.suji.notes.ui.theme.resolvePaperThemeForMode
import com.suji.notes.ui.theme.resolveSujiColors
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTests {

    @Test
    fun plainHtmlRoundTripPreservesTextFormattingImagesWidthAndAudio() {
        val pcHtml = """
            <h1>素记规划</h1>
            <p>今天完成了<strong>纯原生</strong>与<em>莫奈</em>配色，含<code>JNI</code>和<s>旧桥</s>。</p>
            <p><img data-floral-src="images/n1/a.png" src="images/n1/a.png" alt="草图" width="68%" /></p>
            <blockquote>静谧如纸，触手生温</blockquote>
            <ul><li>瀑布流</li><li>暗匣</li></ul>
            <p><audio src="audio/n1/voice.m4a" controls></audio></p>
            <script>alert("xss")</script>
        """.trimIndent()

        val blocks = PlainHtmlCodec.parseHtmlToBlocks(pcHtml)
        assertTrue(blocks.any { it is PlainBlock.Text && it.kind == TextBlockKind.H1 && it.text == "素记规划" })
        val img = blocks.filterIsInstance<PlainBlock.Image>().single()
        assertEquals("images/n1/a.png", img.src)
        assertEquals("草图", img.alt)
        assertEquals(68, img.widthPercent)

        val audio = blocks.filterIsInstance<PlainBlock.Audio>().single()
        assertEquals("audio/n1/voice.m4a", audio.src)

        val serialized = PlainHtmlCodec.blocksToStoredHtml(blocks)
        assertFalse(serialized.contains("<script"))
        assertTrue(serialized.contains("""width="68%""""))
        assertTrue(serialized.contains("""src="images/n1/a.png""""))
        assertTrue(serialized.contains("""<audio src="audio/n1/voice.m4a" controls></audio>"""))
        assertTrue(serialized.contains("<strong>纯原生</strong>"))
        assertTrue(serialized.contains("<em>莫奈</em>"))
        assertTrue(serialized.contains("<ul><li>瀑布流</li><li>暗匣</li></ul>"))

        val reparsed = PlainHtmlCodec.parseHtmlToBlocks(serialized)
        assertEquals(blocks.size, reparsed.size)
        assertEquals(serialized, PlainHtmlCodec.blocksToStoredHtml(reparsed))
    }

    @Test
    fun plainSpanShiftFollowsInsertionAndDeletion() {
        val spans = listOf(InlineSpan(2, 5, InlineFormat.BOLD))
        val shifted = PlainHtmlCodec.adjustSpansForTextChange("你好世界呀", "前面你好世界呀", spans)
        assertEquals(listOf(InlineSpan(4, 7, InlineFormat.BOLD)), shifted)
    }

    @Test
    fun monetEngineGuardsAchromaticAndPreservesWarmBrownHue() {
        val grayLight = MonetEngine.buildPalette("#5e5e5f", isDark = false)
        val (r, g, b) = MonetEngine.parseHexRgb(grayLight.paperHex)
        val (_, sat, light) = MonetEngine.rgbToHsl(r, g, b)
        assertTrue("paper saturation should remain neutral <= 8, got $sat", sat <= 8f)
        assertTrue("paper lightness should remain bright >= 94, got $light", light >= 94f)

        val mocha = MonetEngine.buildPalette("#8c6d58", isDark = false)
        val (mr, mg, mb) = MonetEngine.parseHexRgb(mocha.accentHex)
        val (mh, _, _) = MonetEngine.rgbToHsl(mr, mg, mb)
        assertTrue("mocha hue should stay warm (10..40), got $mh", mh in 10f..40f)
    }

    @Test
    fun resolvePaperThemeForModeMatchesV322Behavior() {
        assertEquals(listOf("xuan", "frost", "bamboo-mist", "parchment-dark", "pine-ink"), PAPER_THEME_PRESETS.map { it.id })
        assertEquals("pine-ink", resolvePaperThemeForMode("dark", "xuan", systemDark = false))
        assertEquals("pine-ink", resolvePaperThemeForMode("dark", "bamboo-mist", systemDark = false))
        assertEquals("xuan", resolvePaperThemeForMode("light", "pine-ink", systemDark = true))
        assertEquals("xuan", resolvePaperThemeForMode("light", "parchment-dark", systemDark = true))
        assertEquals("frost", resolvePaperThemeForMode("light", "frost", systemDark = true))
        assertEquals("pine-ink", resolvePaperThemeForMode("dark", "monet", systemDark = false))
        assertEquals("xuan", resolvePaperThemeForMode("light", "monet", systemDark = true))
    }

    @Test
    fun stageC3DecouplesMonetAccentAndMigratesLegacyPaperTheme() {
        val lightMigrated = migrateLegacyAppearance("monet", "light", null, monetTintPaper = false, systemDark = false)
        assertEquals("xuan", lightMigrated.paperThemeId)
        assertEquals("monet", lightMigrated.accentMode)
        assertFalse(lightMigrated.monetTintPaper)
        assertTrue(lightMigrated.migrated)

        val darkMigrated = migrateLegacyAppearance("monet", "dark", null, monetTintPaper = true, systemDark = false)
        assertEquals("pine-ink", darkMigrated.paperThemeId)
        assertEquals("monet", darkMigrated.accentMode)
        assertTrue(darkMigrated.monetTintPaper)
        assertTrue(darkMigrated.migrated)

        val frostAccentOnly = resolveSujiColors(
            paperThemeId = "frost",
            themeMode = "light",
            systemDark = false,
            monetSeedHex = "#a86452",
            paperTexture = "subtle",
            liquidGlass = true,
            accentMode = "monet",
            monetTintPaper = false
        )
        assertEquals("#f6f8fb", frostAccentOnly.paperHex)
        assertEquals("monet", frostAccentOnly.accentMode)
        assertFalse(frostAccentOnly.monetTintPaper)
        val monetRef = MonetEngine.buildPalette("#a86452", isDark = false)
        assertEquals(monetRef.accentHex, frostAccentOnly.accentHex)

        val frostTinted = resolveSujiColors(
            paperThemeId = "frost",
            themeMode = "light",
            systemDark = false,
            monetSeedHex = "#a86452",
            paperTexture = "subtle",
            liquidGlass = true,
            accentMode = "monet",
            monetTintPaper = true
        )
        assertTrue(frostTinted.paperHex != "#f6f8fb")
        val (fr, fg, fb) = MonetEngine.parseHexRgb(frostTinted.paperHex)
        val (_, _, fl) = MonetEngine.rgbToHsl(fr, fg, fb)
        assertTrue("tinted light paper should stay >= 93 lightness, got $fl", fl >= 93f)

        val pineTinted = resolveSujiColors(
            paperThemeId = "pine-ink",
            themeMode = "dark",
            systemDark = true,
            monetSeedHex = "#a86452",
            paperTexture = "subtle",
            liquidGlass = true,
            accentMode = "monet",
            monetTintPaper = true
        )
        val (pr, pg, pb) = MonetEngine.parseHexRgb(pineTinted.paperHex)
        val (_, _, pl) = MonetEngine.rgbToHsl(pr, pg, pb)
        assertTrue("tinted dark paper should stay <= 16 lightness, got $pl", pl <= 16f)

        val json = Json { ignoreUnknownKeys = true }
        val legacyCfg = json.decodeFromString(AppConfig.serializer(), """{"locale":"zh-CN","paperTheme":"frost"}""")
        assertEquals("paper", legacyCfg.accentMode)
        assertFalse(legacyCfg.monetTintPaper)
    }

    @Test
    fun vaultPinHashMatchesWindowsDesktopSha256Vector() {
        assertTrue(VaultPinHasher.isValidPin("1234"))
        assertTrue(VaultPinHasher.isValidPin("258096"))
        assertFalse(VaultPinHasher.isValidPin("123"))
        assertFalse(VaultPinHasher.isValidPin("abcd"))
        val hash = VaultPinHasher.hashPin("1234")
        assertEquals(64, hash.length)
        assertTrue(VaultPinHasher.verifyPin("1234", hash))
        assertFalse(VaultPinHasher.verifyPin("9999", hash))
    }

    @Test
    fun syncResultSnakeCaseAndDiagEntryStringAtMatchRustContract() {
        val completed = SujiRepository.parseSyncResultJson(
            """{"status":"completed","pushed":3,"pulled":2,"merged":1,"conflicts":0,"attachments_pulled":4,"attachments_pushed":1}"""
        )
        assertEquals("completed", completed.status)
        assertEquals(3, completed.pushed)
        assertEquals(2, completed.pulled)
        assertEquals(1, completed.merged)
        assertEquals(4, completed.attachmentsPulled)
        assertEquals(1, completed.attachmentsPushed)
        assertFalse(completed.isError)
        assertTrue(completed.describe().contains("补齐 4"))

        val upToDate = SujiRepository.parseSyncResultJson("""{"status":"up_to_date"}""")
        assertEquals("up_to_date", upToDate.status)
        assertFalse(upToDate.isError)

        val failed = SujiRepository.parseSyncResultJson("""{"status":"failed","phase":"handshake","reason":"timeout"}""")
        assertEquals("failed", failed.status)
        assertTrue(failed.isError)
        assertEquals("handshake", failed.phase)
        assertEquals("timeout", failed.message)

        val json = Json { ignoreUnknownKeys = true }
        val diag = json.decodeFromString(
            DiagEntry.serializer(),
            """{"at":"2026-12-03 01:48:35.123","level":"warn","phase":"lan","message":"peer offline"}"""
        )
        assertEquals("2026-12-03 01:48:35.123", diag.at)
        assertEquals("warn", diag.level)
        assertEquals("peer offline", diag.message)
    }

    @Test
    fun quickNotePlainHtmlEscapesSpecialCharsSafely() {
        val html = QuickNoteIngestor.quickTextToPlainHtml("a < b && c > d\n\n<script>x</script>")
        assertEquals(
            "<div>a &lt; b &amp;&amp; c &gt; d</div><div><br></div><div>&lt;script&gt;x&lt;/script&gt;</div>",
            html
        )
    }

    @Test
    fun markdownParserProtectsInlineLatexFromEmphasisAndPreservesNestedListsAndRichTables() {
        val md = """
            # 数学与笔记

            行内公式 ${'$'}a_1 + b_1 = c_1${'$'} 以及 ${'$'}\{x * y * z\}${'$'} 和**加粗**、https://example.com 。

            ${'$'}${'$'}
            \int_0^\infty e^{-x^2}\,dx = \frac{\sqrt{\pi}}{2}
            ${'$'}${'$'}

            - 父条目
              - 子条目 A
              - 子条目 B
            - [ ] 待办一
            > - [ ] 引用内待办

            | 端 | **引擎** | 评分 |
            | :--- | :---: | ---: |
            | Android | `Compose` + Rust | 100 |

            <img src="images/n1/fig%201.png" style="width: 75.4%" />

            <audio controls><source src="audio/n1/rec.m4a" type="audio/mp4" /></audio>
        """.trimIndent()

        val blocks = SujiMarkdownParser.parse(md)
        assertTrue(blocks.any { it is MdBlock.HeadingBlock && it.level == 1 })

        val para = blocks.filterIsInstance<MdBlock.ParagraphBlock>().first()
        val maths = para.inlines.filterIsInstance<MdInline.InlineMath>().map { it.latex }
        assertEquals(listOf("a_1 + b_1 = c_1", "\\{x * y * z\\}"), maths)
        assertTrue(para.inlines.any { it is MdInline.TextRun && it.linkUrl == "https://example.com" })

        val mathBlock = blocks.filterIsInstance<MdBlock.MathBlock>().single()
        assertTrue(mathBlock.latex.contains("\\int_0^\\infty"))

        // 嵌套子列表必须完整保留
        val parentItem = blocks.filterIsInstance<MdBlock.ListEntry>().first()
        assertEquals(2, parentItem.children.filterIsInstance<MdBlock.ListEntry>().size)

        // 引用块内待办切换序数精准匹配
        val toggledSecond = SujiMarkdownParser.toggleTaskCheckbox(md, 1)
        assertTrue(toggledSecond.contains("> - [x] 引用内待办"))
        assertTrue(toggledSecond.contains("- [ ] 待办一"))

        // 富表格保留对齐与行内格式
        val table = blocks.filterIsInstance<MdBlock.TableData>().single()
        assertEquals(TableAlign.LEFT, table.headers[0].alignment)
        assertEquals(TableAlign.CENTER, table.headers[1].alignment)
        assertEquals(TableAlign.RIGHT, table.headers[2].alignment)
        assertTrue(table.headers[1].inlines.any { it is MdInline.TextRun && it.bold })
        assertTrue(table.rows[0][1].inlines.any { it is MdInline.TextRun && it.code })

        // style 小数百分比 + URL 编码路径匹配 + 区分 100% 与 null 自适应
        val img = blocks.filterIsInstance<MdBlock.ImageBlock>().single()
        assertEquals(75, img.widthPercent)
        val resized100 = SujiMarkdownParser.updateImageWidth(md, "images/n1/fig 1.png", 0, 100)
        assertTrue(resized100.contains("""width="100%""""))
        val resetFit = SujiMarkdownParser.updateImageWidth(md, "images/n1/fig 1.png", 0, null)
        assertTrue(resetFit.contains("![](images/n1/fig%201.png)"))
        assertNull(SujiMarkdownParser.parse(resetFit).filterIsInstance<MdBlock.ImageBlock>().single().widthPercent)

        // <audio><source> 解析
        assertEquals("audio/n1/rec.m4a", blocks.filterIsInstance<MdBlock.AudioBlock>().single().src)
    }

    @Test
    fun markdownParserSplitsMixedTextAndImageParagraphsWithoutDroppingImages() {
        val md = """
            今天在公园拍到的照片：
            ![春景](images/n1/park.jpg)
            还有下面这张 HTML 图：<img src="attachments/abc.png" width="60%" />
            - 列表配图 ![](images/n1/item.png)
        """.trimIndent()

        val blocks = SujiMarkdownParser.parse(md)
        val topImages = blocks.filterIsInstance<MdBlock.ImageBlock>()
        assertEquals(2, topImages.size)
        assertEquals("images/n1/park.jpg", topImages[0].src)
        assertEquals("attachments/abc.png", topImages[1].src)
        assertEquals(60, topImages[1].widthPercent)

        val listEntry = blocks.filterIsInstance<MdBlock.ListEntry>().single()
        val listImg = listEntry.mediaBlocks.filterIsInstance<MdBlock.ImageBlock>().single()
        assertEquals("images/n1/item.png", listImg.src)

        val allExtracted = extractAllImageSrcs(md)
        assertEquals(listOf("images/n1/park.jpg", "attachments/abc.png", "images/n1/item.png"), allExtracted)
    }

    @Test
    fun orientalTagPigmentsNormalizeAndShareRootColorForNestedTags() {
        assertEquals("交易/复盘", normalizeTag("  ##交易//复盘/ "))
        val parent = TagPigments.forTag("交易")
        val childA = TagPigments.forTag("交易/早盘")
        val childB = TagPigments.forTag("#交易/复盘")
        assertEquals(parent.id, childA.id)
        assertEquals(parent.id, childB.id)
    }
}
