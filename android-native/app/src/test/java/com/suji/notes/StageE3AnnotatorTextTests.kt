package com.suji.notes

import com.suji.notes.ui.media.AnnotationDocCodec
import com.suji.notes.ui.media.AnnotatorObject
import com.suji.notes.ui.media.AnnotatorSpec
import com.suji.notes.ui.media.AnnotatorTool
import com.suji.notes.ui.media.NormalizedPoint
import com.suji.notes.ui.media.TextLineMeasurement
import com.suji.notes.ui.media.computeTextLayoutMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StageE3AnnotatorTextTests {

    /**
     * 模拟 Android `Paint.getTextBounds` 的非对称墨迹边界：
     * - 中文/大写/下伸/悬浮符号拥有不同的 `inkTop` / `inkBottom`；
     * - 带尾随全角标点 `"重要！"` 拥有明显右侧留白，用于验证水平光学居中补偿。
     */
    private fun asymmetricMeasure(line: String, textSize: Float): TextLineMeasurement {
        if (line.isBlank()) {
            return TextLineMeasurement(
                advanceWidth = 0f,
                inkTop = -textSize * 0.78f,
                inkBottom = textSize * 0.14f,
                inkWidth = 0f,
                inkLeft = 0f,
                inkRight = 0f,
                hasInkBounds = false
            )
        }
        val adv = line.fold(0f) { acc, ch -> acc + if (ch.code > 127) textSize else textSize * 0.58f }
        return when (line) {
            "---" -> TextLineMeasurement(adv, -textSize * 0.42f, -textSize * 0.30f, adv * 0.9f, adv * 0.05f, adv * 0.95f, true)
            "ABC 123" -> TextLineMeasurement(adv, -textSize * 0.72f, 0f, adv * 0.96f, adv * 0.02f, adv * 0.98f, true)
            "bug-gy" -> TextLineMeasurement(adv, -textSize * 0.72f, textSize * 0.22f, adv * 0.96f, adv * 0.02f, adv * 0.98f, true)
            "重要！" -> TextLineMeasurement(
                advanceWidth = adv,
                inkTop = -textSize * 0.82f,
                inkBottom = textSize * 0.08f,
                inkWidth = adv - textSize * 0.56f,
                inkLeft = textSize * 0.04f,
                inkRight = adv - textSize * 0.52f,
                hasInkBounds = true
            )
            else -> TextLineMeasurement(adv, -textSize * 0.80f, textSize * 0.10f, adv * 0.94f, adv * 0.03f, adv * 0.97f, true)
        }
    }

    @Test
    fun textWithBgAndWithoutBgShareIdenticalOuterBoxPaddingAndBaselines() {
        val samples = listOf("重点标注", "ABC 123", "bug-gy", "---", "重要！", "标题\n第二行 bug\n第三行重点")
        val scales = listOf(0.7f, 1.0f, 2.0f)

        for (wf in AnnotatorSpec.WIDTH_PRESETS) {
            for (scale in scales) {
                for (text in samples) {
                    val withBg = AnnotatorObject(
                        id = "bg",
                        tool = AnnotatorTool.TEXT,
                        colorArgb = 0xFFD93829.toInt(),
                        widthFraction = wf,
                        points = listOf(NormalizedPoint(0.5f, 0.5f)),
                        text = text,
                        textBg = true,
                        scale = scale
                    )
                    val noBg = withBg.copy(id = "nobg", textBg = false)

                    val mBg = computeTextLayoutMetrics(withBg, 1080f, ::asymmetricMeasure)!!
                    val mNoBg = computeTextLayoutMetrics(noBg, 1080f, ::asymmetricMeasure)!!

                    assertEquals(mBg.textSize, mNoBg.textSize, 0.0001f)
                    assertEquals(mBg.padX, mNoBg.padX, 0.0001f)
                    assertEquals(mBg.padY, mNoBg.padY, 0.0001f)
                    assertEquals(mBg.outerHalfW, mNoBg.outerHalfW, 0.0001f)
                    assertEquals(mBg.outerHalfH, mNoBg.outerHalfH, 0.0001f)
                    assertEquals(mBg.firstBaselineOffsetY, mNoBg.firstBaselineOffsetY, 0.0001f)
                    assertEquals(mBg.singleLineOffsetX, mNoBg.singleLineOffsetX, 0.0001f)

                    // 带底色边框内缩半宽后外沿严格等于 outerHalfW / outerHalfH；无底色零描边
                    assertTrue(mBg.borderStrokeWidth > 0f)
                    assertEquals(mBg.outerHalfW, mBg.cardHalfW + mBg.borderStrokeWidth * 0.5f, 0.001f)
                    assertEquals(mBg.outerHalfH, mBg.cardHalfH + mBg.borderStrokeWidth * 0.5f, 0.001f)
                    assertEquals(0f, mNoBg.borderStrokeWidth, 0.0001f)

                    // 回退估算包围盒同样保证带底色与无底色完全一致
                    val bBg = AnnotatorSpec.computeObjectBounds(withBg, 1080f, 2400f)
                    val bNoBg = AnnotatorSpec.computeObjectBounds(noBg, 1080f, 2400f)
                    assertEquals(bBg.left, bNoBg.left, 0.00001f)
                    assertEquals(bBg.top, bNoBg.top, 0.00001f)
                    assertEquals(bBg.right, bNoBg.right, 0.00001f)
                    assertEquals(bBg.bottom, bNoBg.bottom, 0.00001f)
                }
            }
        }
    }

    @Test
    fun opticalVerticalAndHorizontalCenteringStayWithinTolerance() {
        val centerX = 540f
        val centerY = 960f
        val samples = listOf("重点标注", "ABC 123", "bug-gy", "---", "重要！", "标题\n第二行 bug\n第三行重点")

        for (text in samples) {
            val obj = AnnotatorObject(
                id = "opt",
                tool = AnnotatorTool.TEXT,
                colorArgb = 0xFF1F2421.toInt(),
                widthFraction = AnnotatorSpec.WIDTH_PRESETS[1],
                points = listOf(NormalizedPoint(0.5f, 0.5f)),
                text = text,
                textBg = true
            )
            val m = computeTextLayoutMetrics(obj, 1080f, ::asymmetricMeasure)!!
            val boxTop = centerY - m.outerHalfH
            val boxBottom = centerY + m.outerHalfH
            val topMargin = m.inkBlockTopY(centerY) - boxTop
            val bottomMargin = boxBottom - m.inkBlockBottomY(centerY)

            assertTrue("Top margin should be > 0 for '$text'", topMargin > 0f)
            assertTrue("Bottom margin should be > 0 for '$text'", bottomMargin > 0f)
            assertEquals("Vertical optical centering drift for '$text'", topMargin, bottomMargin, 0.01f)
        }

        // 单行全角右留白标点 `"重要！"` 必须实现水平光学居中
        val punctObj = AnnotatorObject(
            id = "punct",
            tool = AnnotatorTool.TEXT,
            colorArgb = 0xFFD93829.toInt(),
            widthFraction = AnnotatorSpec.WIDTH_PRESETS[1],
            points = listOf(NormalizedPoint(0.5f, 0.5f)),
            text = "重要！",
            textBg = true
        )
        val pm = computeTextLayoutMetrics(punctObj, 1080f, ::asymmetricMeasure)!!
        val lineM = asymmetricMeasure("重要！", pm.textSize)
        val drawCenterX = pm.lineDrawX(centerX)
        val drawOriginX = drawCenterX - lineM.advanceWidth * 0.5f
        val inkLeft = drawOriginX + lineM.inkLeft
        val inkRight = drawOriginX + lineM.inkRight
        val leftMargin = inkLeft - (centerX - pm.outerHalfW)
        val rightMargin = (centerX + pm.outerHalfW) - inkRight

        assertEquals(leftMargin, rightMargin, 0.01f)
        assertTrue(leftMargin >= pm.padX - 0.01f)
        assertTrue(rightMargin >= pm.padX - 0.01f)
    }

    @Test
    fun blankSafetyAndSidecarRoundTripPreserveBoxParity() {
        val blankObj = AnnotatorObject(
            id = "empty",
            tool = AnnotatorTool.TEXT,
            colorArgb = 0xFFD93829.toInt(),
            widthFraction = AnnotatorSpec.WIDTH_PRESETS[1],
            points = listOf(NormalizedPoint(0.5f, 0.5f)),
            text = "   \n  ",
            textBg = true
        )
        assertNull(computeTextLayoutMetrics(blankObj, 1080f, ::asymmetricMeasure))

        val withBlankEdgeLines = blankObj.copy(id = "blank-edge", text = "\n居中文字\n\n结尾")
        val bm = computeTextLayoutMetrics(withBlankEdgeLines, 1080f, ::asymmetricMeasure)
        assertNotNull(bm)
        assertEquals(4, bm!!.lines.size)
        assertTrue(bm.outerHalfH.isFinite() && bm.outerHalfH > bm.textSize)

        val objBg = AnnotatorObject(
            id = "rt-bg",
            tool = AnnotatorTool.TEXT,
            colorArgb = 0xFF2563EB.toInt(),
            widthFraction = AnnotatorSpec.WIDTH_PRESETS[1],
            points = listOf(NormalizedPoint(0.4f, 0.6f)),
            text = "双端一致",
            textBg = true,
            scale = 1.3f
        )
        val objNoBg = objBg.copy(id = "rt-nobg", textBg = false)
        val json = AnnotationDocCodec.encodeDoc(listOf(objBg, objNoBg), rotationSteps = 0)
        val decoded = AnnotationDocCodec.decodeDoc(json)!!
        assertEquals(2, decoded.objects.size)

        val dBg = computeTextLayoutMetrics(decoded.objects[0], 1080f, ::asymmetricMeasure)!!
        val dNoBg = computeTextLayoutMetrics(decoded.objects[1], 1080f, ::asymmetricMeasure)!!
        assertEquals(dBg.outerHalfW, dNoBg.outerHalfW, 0.0001f)
        assertEquals(dBg.outerHalfH, dNoBg.outerHalfH, 0.0001f)
        assertEquals(dBg.firstBaselineOffsetY, dNoBg.firstBaselineOffsetY, 0.0001f)
    }
}
