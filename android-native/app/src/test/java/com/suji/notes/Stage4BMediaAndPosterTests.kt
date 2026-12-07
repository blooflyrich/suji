package com.suji.notes

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.suji.notes.ui.editor.MarkdownEditHelpers
import com.suji.notes.ui.media.AnnotatorHandle
import com.suji.notes.ui.media.AnnotatorHistory
import com.suji.notes.ui.media.AnnotatorObject
import com.suji.notes.ui.media.AnnotatorSpec
import com.suji.notes.ui.media.AnnotatorTool
import com.suji.notes.ui.media.AnnotatorToolOrder
import com.suji.notes.ui.media.NormalizedPoint
import com.suji.notes.ui.media.SujiMediaExporter
import com.suji.notes.ui.media.computeCommittedLayerSize
import com.suji.notes.ui.media.computeLightboxDismissProgress
import com.suji.notes.ui.media.shouldLockLightboxDismissDrag
import com.suji.notes.ui.poster.PosterBlock
import com.suji.notes.ui.poster.PosterContentParser
import com.suji.notes.ui.poster.PosterOptions
import com.suji.notes.ui.poster.PosterPaletteResolver
import com.suji.notes.ui.state.MediaOverlayStateHolder
import com.suji.notes.ui.theme.extractAllImageSrcs
import com.suji.notes.ui.voice.VoiceNoteFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Stage4BMediaAndPosterTests {

    @Test
    fun voiceFormatterDurationCancelGuardAndWaveform() {
        assertEquals("00:00", VoiceNoteFormatter.formatDuration(0L))
        assertEquals("00:00", VoiceNoteFormatter.formatDuration(-500L))
        assertEquals("00:59", VoiceNoteFormatter.formatDuration(59_400L))
        assertEquals("01:05", VoiceNoteFormatter.formatDuration(65_000L))
        assertEquals("1:02:03", VoiceNoteFormatter.formatDuration(3_723_000L))

        assertFalse(VoiceNoteFormatter.shouldRequireDoubleTapCancel(0L))
        assertFalse(VoiceNoteFormatter.shouldRequireDoubleTapCancel(3_000L))
        assertTrue(VoiceNoteFormatter.shouldRequireDoubleTapCancel(3_001L))
        assertTrue(VoiceNoteFormatter.isTooShort(399L))
        assertFalse(VoiceNoteFormatter.isTooShort(400L))

        val quiet = VoiceNoteFormatter.normalizeAmplitude(0)
        val mid = VoiceNoteFormatter.normalizeAmplitude(2000)
        val loud = VoiceNoteFormatter.normalizeAmplitude(32767)
        assertTrue(quiet in 0.12f..0.20f)
        assertTrue(mid > quiet && mid < loud)
        assertEquals(1.0f, loud, 0.001f)

        val pushed = VoiceNoteFormatter.pushWaveformSample(listOf(0.2f, 0.4f), 0.9f)
        assertEquals(VoiceNoteFormatter.WAVEFORM_BAR_COUNT, pushed.size)
        assertEquals(0.9f, pushed.last(), 0.0001f)

        assertEquals("语音随记 04-09 08:05", VoiceNoteFormatter.buildVoiceNoteTitle(4, 9, 8, 5, "语音随记"))
        assertEquals("Voice Note 12-31 23:59", VoiceNoteFormatter.buildVoiceNoteTitle(12, 31, 23, 59, "Voice Note"))
        assertEquals(
            """<audio src="audio/n1/a.m4a" controls></audio>""",
            VoiceNoteFormatter.buildAudioHtmlTag("audio/n1/a.m4a", isPlain = false)
        )
        assertEquals(
            """<p><audio src="audio/n1/a.m4a" controls></audio></p>""",
            VoiceNoteFormatter.buildAudioHtmlTag("audio/n1/a.m4a", isPlain = true)
        )
    }

    @Test
    fun markdownInsertAudioSupportsCursorAndAppendAtEnd() {
        val base = TextFieldValue("第一行\n第二行", TextRange(3))
        val atCursor = MarkdownEditHelpers.insertAudioMarkdown(base, "audio/id/1.m4a", appendAtEnd = false)
        assertTrue(atCursor.text.startsWith("第一行\n<audio src=\"audio/id/1.m4a\" controls></audio>\n"))
        assertTrue(atCursor.text.endsWith("第二行"))

        val atEnd = MarkdownEditHelpers.insertAudioMarkdown(base, "audio/id/2.m4a", appendAtEnd = true)
        assertTrue(atEnd.text.startsWith("第一行\n第二行\n<audio src=\"audio/id/2.m4a\" controls></audio>\n"))
    }

    @Test
    fun annotatorSelectDefaultHistoryHitTestResizeAndRotate() {
        assertEquals(AnnotatorTool.SELECT, AnnotatorSpec.DEFAULT_TOOL)
        assertEquals(AnnotatorTool.SELECT, AnnotatorSpec.toolAfterDraw(AnnotatorTool.ARROW, keepLocked = false))
        assertEquals(AnnotatorTool.ARROW, AnnotatorSpec.toolAfterDraw(AnnotatorTool.ARROW, keepLocked = true))

        val s1 = AnnotatorObject(id = "a", tool = AnnotatorTool.ARROW, colorArgb = 0xFFD93829.toInt(), widthFraction = 0.01f, points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.8f, 0.2f)))
        val s2 = AnnotatorObject(id = "t", tool = AnnotatorTool.TEXT, colorArgb = 0xFF1F2421.toInt(), widthFraction = 0.01f, points = listOf(NormalizedPoint(0.5f, 0.6f)), text = "重点")
        val s3 = AnnotatorObject(id = "m", tool = AnnotatorTool.MOSAIC, colorArgb = 0xFF000000.toInt(), widthFraction = 0.01f, points = listOf(NormalizedPoint(0.1f, 0.7f), NormalizedPoint(0.35f, 0.9f)))
        assertTrue(s2.textBg)

        // 连续多次撤销（含空栈连点）保持完全安全幂等
        var h = AnnotatorHistory()
        assertFalse(h.canUndo)
        h = h.push(s1).push(s2)
        assertEquals(2, h.present.size)
        h = h.undo().undo().undo().undo()
        assertTrue(h.present.isEmpty())
        assertFalse(h.canUndo)
        assertTrue(h.canRedo)
        h = h.redo()
        assertEquals(listOf(s1), h.present)
        h = h.push(s3)
        assertFalse(h.canRedo)
        assertEquals(listOf(s1, s3), h.present)

        // 命中检测：箭头线段、文字卡片、马赛克
        val list = listOf(s1, s2, s3)
        assertEquals("a", AnnotatorSpec.hitTestObject(list, NormalizedPoint(0.5f, 0.21f), 1000f, 1000f)?.id)
        assertEquals("t", AnnotatorSpec.hitTestObject(list, NormalizedPoint(0.5f, 0.6f), 1000f, 1000f)?.id)
        assertEquals("m", AnnotatorSpec.hitTestObject(list, NormalizedPoint(0.2f, 0.8f), 1000f, 1000f)?.id)
        assertNull(AnnotatorSpec.hitTestObject(list, NormalizedPoint(0.95f, 0.95f), 1000f, 1000f))

        // 移动与端点/角点缩放
        val moved = AnnotatorSpec.translateObject(s2, 0.1f, -0.05f)
        assertEquals(0.6f, moved.points.first().x, 0.001f)
        assertEquals(0.55f, moved.points.first().y, 0.001f)
        assertEquals(AnnotatorHandle.ARROW_END, AnnotatorSpec.hitTestHandle(s1, NormalizedPoint(0.8f, 0.2f), 1000f, 1000f, 0.03f, 0.03f))
        val stretchedArrow = AnnotatorSpec.resizeObject(s1, AnnotatorHandle.ARROW_END, NormalizedPoint(0.9f, 0.4f), AnnotatorSpec.computeObjectBounds(s1, 1000f, 1000f))
        assertEquals(0.9f, stretchedArrow.points.last().x, 0.001f)
        assertEquals(0.4f, stretchedArrow.points.last().y, 0.001f)

        // 递增序号 ①②③
        val st1 = AnnotatorObject(tool = AnnotatorTool.STEP, colorArgb = 0xFFD93829.toInt(), widthFraction = 0.01f, points = listOf(NormalizedPoint(0.2f, 0.2f)), stepNumber = 1)
        val st3 = st1.copy(id = "st3", stepNumber = 3)
        assertEquals(4, AnnotatorSpec.nextStepNumber(listOf(st1, st3)))

        // 旋转 90° CW 同步映射历史栈坐标
        val rotHistory = AnnotatorHistory().push(s2).mapAll(AnnotatorSpec::rotateObjects90Cw)
        val rp = rotHistory.present.first().points.first()
        assertEquals(0.4f, rp.x, 0.001f)
        assertEquals(0.5f, rp.y, 0.001f)

        // 适配矩形、箭头两翼对称与原图备份键隔离
        val rect = AnnotatorSpec.computeFitImageRect(1000f, 2000f, 2000f, 1000f)
        assertEquals(750f, rect.top, 0.01f)
        val (left, right) = AnnotatorSpec.computeArrowWings(0f, 100f, 200f, 100f, 30f)
        assertEquals(abs(left.second - 100f), abs(right.second - 100f), 0.05f)
        assertNotEquals(
            AnnotatorSpec.backupKeyForImageRef("images/noteA/photo.png"),
            AnnotatorSpec.backupKeyForImageRef("images/noteB/photo.png")
        )
        assertEquals("photo.png", AnnotatorSpec.basenameForImageRef("images/noteA/photo.png"))
        assertTrue(AnnotatorSpec.isLightColor(0xFFFFFFFF.toInt()))
        assertFalse(AnnotatorSpec.isLightColor(0xFF1F2421.toInt()))
    }

    @Test
    fun annotatorToolOrderKeepsSelectFirstSortsByUsageAndPreservesTieOrder() {
        assertEquals(AnnotatorTool.entries, AnnotatorToolOrder.orderedTools(emptyMap()))

        // 「选择」即使传入极大计数也始终固定第 1 位，且 incrementUsage 对其为无操作
        val afterSelect = AnnotatorToolOrder.incrementUsage(emptyMap(), AnnotatorTool.SELECT)
        assertTrue(afterSelect.isEmpty())
        val forcedSelectOrder = AnnotatorToolOrder.orderedTools(
            mapOf(AnnotatorTool.SELECT to 999, AnnotatorTool.MOSAIC to 1)
        )
        assertEquals(
            listOf(
                AnnotatorTool.SELECT,
                AnnotatorTool.MOSAIC,
                AnnotatorTool.BRUSH,
                AnnotatorTool.HIGHLIGHTER,
                AnnotatorTool.ARROW,
                AnnotatorTool.RECT,
                AnnotatorTool.ELLIPSE,
                AnnotatorTool.TEXT,
                AnnotatorTool.STEP
            ),
            forcedSelectOrder
        )

        // 累加多次 + 同频严格保留默认顺序（ARROW 在 TEXT 之前）
        var usage = emptyMap<AnnotatorTool, Int>()
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.TEXT)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.TEXT)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.ARROW)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.ARROW)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.STEP)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.STEP)
        usage = AnnotatorToolOrder.incrementUsage(usage, AnnotatorTool.STEP)
        assertEquals(
            listOf(
                AnnotatorTool.SELECT,
                AnnotatorTool.STEP,
                AnnotatorTool.ARROW,
                AnnotatorTool.TEXT,
                AnnotatorTool.BRUSH,
                AnnotatorTool.HIGHLIGHTER,
                AnnotatorTool.RECT,
                AnnotatorTool.ELLIPSE,
                AnnotatorTool.MOSAIC
            ),
            AnnotatorToolOrder.orderedTools(usage)
        )

        // 负数归一化与 Int.MAX_VALUE 防溢出
        val edge = AnnotatorToolOrder.orderedTools(
            mapOf(AnnotatorTool.RECT to -3, AnnotatorTool.MOSAIC to Int.MAX_VALUE)
        )
        assertEquals(AnnotatorTool.MOSAIC, edge[1])
        assertEquals(AnnotatorTool.entries.drop(1).filter { it != AnnotatorTool.MOSAIC }, edge.drop(2))
        assertEquals(
            Int.MAX_VALUE,
            AnnotatorToolOrder.incrementUsage(mapOf(AnnotatorTool.MOSAIC to Int.MAX_VALUE), AnnotatorTool.MOSAIC)[AnnotatorTool.MOSAIC]
        )

        // SharedPreferences 原始键值对过滤（忽略 select、0/负数、非法值与未知键）
        val parsed = AnnotatorToolOrder.parseRawCounts(
            mapOf(
                "tool_usage_select" to 50,
                "tool_usage_brush" to 4L,
                "tool_usage_step" to 2,
                "tool_usage_rect" to 0,
                "tool_usage_ellipse" to -5,
                "tool_usage_text" to "bad",
                "tool_usage_unknown" to 10
            )
        )
        assertEquals(mapOf(AnnotatorTool.BRUSH to 4, AnnotatorTool.STEP to 2), parsed)
    }

    @Test
    fun annotatorTextScalingPreservesRatioAndCommittedLayerScalesProportionally() {
        // 1) 超高竖屏视口下离屏图层须等比缩放至 maxEdge=2048，绝不单边钳死拉变形
        val (lw, lh) = computeCommittedLayerSize(1080f, 2400f)
        assertEquals(922, lw)
        assertEquals(2048, lh)
        assertEquals(1080f / 2400f, lw.toFloat() / lh.toFloat(), 0.002f)
        assertEquals(800 to 1200, computeCommittedLayerSize(800f, 1200f))

        // 2) 细/中/粗三档预设在 scale=1.0 下均有清晰字号梯度（无 clamp 死区）
        val thinPx = AnnotatorSpec.computeTextSizePx(AnnotatorSpec.WIDTH_PRESETS[0], 1f, 1000f)
        val midPx = AnnotatorSpec.computeTextSizePx(AnnotatorSpec.WIDTH_PRESETS[1], 1f, 1000f)
        val thickPx = AnnotatorSpec.computeTextSizePx(AnnotatorSpec.WIDTH_PRESETS[2], 1f, 1000f)
        assertTrue(thinPx < midPx && midPx < thickPx)

        // 3) 竖图 (1080x2400) 上从当前触点出发缩放文字：起点零跳变、双轴等距放大、外框宽高比不失真
        val txt = AnnotatorObject(
            id = "tx",
            tool = AnnotatorTool.TEXT,
            colorArgb = 0xFFD93829.toInt(),
            widthFraction = AnnotatorSpec.WIDTH_PRESETS[1],
            points = listOf(NormalizedPoint(0.5f, 0.5f)),
            text = "素记测试卡片",
            textBg = true
        )
        val imgW = 1080f; val imgH = 2400f
        val baseBounds = AnnotatorSpec.computeObjectBounds(txt, imgW, imgH)
        val startPt = NormalizedPoint(baseBounds.right + 0.01f, baseBounds.bottom + 0.01f)
        val noJump = AnnotatorSpec.resizeObject(txt, AnnotatorHandle.BOTTOM_RIGHT, startPt, baseBounds, imgW, imgH, startPt)
        assertEquals(1f, noJump.scale, 0.001f)

        val doubledPt = NormalizedPoint(
            baseBounds.centerX + (startPt.x - baseBounds.centerX) * 2f,
            baseBounds.centerY + (startPt.y - baseBounds.centerY) * 2f
        )
        val grown = AnnotatorSpec.resizeObject(txt, AnnotatorHandle.BOTTOM_RIGHT, doubledPt, baseBounds, imgW, imgH, startPt)
        assertEquals(2f, grown.scale, 0.01f)
        val grownBounds = AnnotatorSpec.computeObjectBounds(grown, imgW, imgH)
        val baseRatio = (baseBounds.width * imgW) / (baseBounds.height * imgH)
        val grownRatio = (grownBounds.width * imgW) / (grownBounds.height * imgH)
        assertEquals(baseRatio, grownRatio, 0.01f)

        // 4) 带外框 padding 的角点命中检测精确匹配外虚线框角点
        val padX = 0.02f; val padY = 0.01f
        assertEquals(
            AnnotatorHandle.BOTTOM_RIGHT,
            AnnotatorSpec.hitTestHandle(
                txt,
                NormalizedPoint(baseBounds.right + padX, baseBounds.bottom + padY),
                imgW, imgH, 0.03f, 0.03f, padX, padY, baseBounds
            )
        )
    }

    @Test
    fun lightboxMultiImageAndDiagonalDismissGesture() {
        val md = """
            ![first](images/n1/1.png)
            正文
            ![space](<images/n1/my photo.jpg>)
            <img data-floral-src="images/n1/3.webp" style="width: 60%">
            ![dup](images/n1/1.png)
        """.trimIndent()
        val srcs = extractAllImageSrcs(md)
        assertEquals(listOf("images/n1/1.png", "images/n1/my photo.jpg", "images/n1/3.webp"), srcs)
        assertEquals(1, MediaOverlayStateHolder.resolveInitialImageIndex(srcs, "images/n1/my photo.jpg"))
        assertEquals(2, MediaOverlayStateHolder.resolveInitialImageIndex(srcs, " images/n1/3.webp "))
        assertEquals(0, MediaOverlayStateHolder.resolveInitialImageIndex(srcs, "missing.png"))

        // 上滑、下滑、斜上/斜下均触发退出；纯横向留给多图 HorizontalPager 翻页
        assertTrue(shouldLockLightboxDismissDrag(0f, 40f, 12f, hasMultiplePages = true))
        assertTrue(shouldLockLightboxDismissDrag(0f, -45f, 12f, hasMultiplePages = true))
        assertTrue(shouldLockLightboxDismissDrag(30f, 32f, 12f, hasMultiplePages = true))
        assertTrue(shouldLockLightboxDismissDrag(-28f, -35f, 12f, hasMultiplePages = true))
        assertFalse(shouldLockLightboxDismissDrag(60f, 10f, 12f, hasMultiplePages = true))
        assertFalse(shouldLockLightboxDismissDrag(3f, 4f, 12f, hasMultiplePages = false))
        assertEquals(0.5f, computeLightboxDismissProgress(60f, 80f, 200f), 0.001f)
    }

    @Test
    fun posterParserAndDistinctMonetPalettes() {
        val md = """
            # 春山行记
            > [!TIP] 轻舟已过万重山
            - [x] 带宣纸
            - [ ] 煮清茶
            1. 启程
            ```kotlin
            println("hi")
            ```
            ${"$$"}
            E = mc^2
            ${"$$"}
            <audio src="audio/n1/v.m4a" controls></audio>
            ---
            行内图 ![a](images/n1/a.png) 伴随**加粗**文字
        """.trimIndent()
        val blocks = PosterContentParser.parse(md, isPlain = false)
        assertEquals(PosterBlock.Heading(1, "春山行记"), blocks[0])
        assertEquals(PosterBlock.Quote("轻舟已过万重山"), blocks[1])
        assertEquals(PosterBlock.ListItem("☑", "带宣纸", true), blocks[2])
        assertEquals(PosterBlock.ListItem("☐", "煮清茶", false), blocks[3])
        assertEquals(PosterBlock.ListItem("1.", "启程", null), blocks[4])
        assertEquals(PosterBlock.Code("""println("hi")"""), blocks[5])
        assertEquals(PosterBlock.MathBlock("E = mc^2"), blocks[6])
        assertEquals(PosterBlock.AudioBadge, blocks[7])
        assertEquals(PosterBlock.Divider, blocks[8])
        assertEquals(PosterBlock.Paragraph("行内图  伴随加粗文字"), blocks[9])
        assertEquals(PosterBlock.Image("images/n1/a.png"), blocks[10])

        val plainHtml = """<h2>随笔</h2><ol><li>一</li><li>二</li></ol><p><audio src="audio/n1/x.m4a" controls></audio></p><hr><img src="images/n1/p.png">"""
        val plainBlocks = PosterContentParser.parse(plainHtml, isPlain = true)
        assertTrue(plainBlocks.contains(PosterBlock.Heading(2, "随笔")))
        assertTrue(plainBlocks.contains(PosterBlock.ListItem("1.", "一")))
        assertTrue(plainBlocks.contains(PosterBlock.ListItem("2.", "二")))
        assertTrue(plainBlocks.contains(PosterBlock.AudioBadge))
        assertTrue(plainBlocks.contains(PosterBlock.Divider))
        assertTrue(plainBlocks.contains(PosterBlock.Image("images/n1/p.png")))

        assertEquals("2026.05.18 09:42", PosterContentParser.formatPosterDate("2026-05-18T09:42:10.123Z"))
        assertEquals("2026.05.18", PosterContentParser.formatPosterDate("2026-05-18"))
        assertEquals("素记_2026", SujiMediaExporter.sanitizeExportName("素记/2026:*?"))

        val opts = PosterOptions(footerText = "a".repeat(80), sealText = "江南春色好", watermarkText = "w".repeat(60)).normalized()
        assertEquals(48, opts.footerText.length)
        assertEquals(4, opts.sealText.length)
        assertEquals(36, opts.watermarkText.length)

        // 莫奈彩韵下关闭纸染保留原纸底；开启纸染时在原纸基调上叠染并附带双韵水彩光晕
        val xuan = PosterPaletteResolver.resolve("xuan", "#56728c", monetDark = false)
        val frost = PosterPaletteResolver.resolve("frost", "#56728c", monetDark = false)
        val pine = PosterPaletteResolver.resolve("pine-ink", "#56728c", monetDark = true)
        val frostAccentOnly = PosterPaletteResolver.resolve("frost", "#a86452", monetDark = false, accentMode = "monet", monetTintPaper = false)
        val monetTintedLight = PosterPaletteResolver.resolve("xuan", "#a86452", monetDark = false, accentMode = "monet", monetTintPaper = true)
        val monetTintedDark = PosterPaletteResolver.resolve("pine-ink", "#a86452", monetDark = true, accentMode = "monet", monetTintPaper = true)
        assertEquals(frost.paperArgb, frostAccentOnly.paperArgb)
        assertNotEquals(frost.accentArgb, frostAccentOnly.accentArgb)
        assertNull(frostAccentOnly.washWarmArgb)
        assertNotNull(monetTintedLight.washWarmArgb)
        assertNotNull(monetTintedLight.washCoolArgb)
        assertNotNull(monetTintedDark.washWarmArgb)
        assertNull(xuan.washWarmArgb)
        assertNotEquals(xuan.paperArgb, monetTintedLight.paperArgb)
        assertNotEquals(pine.paperArgb, monetTintedDark.paperArgb)
        assertEquals("xuan", PosterPaletteResolver.normalizeThemeId("unknown"))
    }

    private fun rgbManhattan(a: Int, b: Int): Int =
        abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)) +
            abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)) +
            abs((a and 0xFF) - (b and 0xFF))
}
