package com.suji.notes

import com.suji.notes.ui.media.AnnotationDocCodec
import com.suji.notes.ui.media.AnnotatorObject
import com.suji.notes.ui.media.AnnotatorTool
import com.suji.notes.ui.media.LightboxZoomMath
import com.suji.notes.ui.media.LightboxZoomState
import com.suji.notes.ui.media.NormalizedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StageC2AnnotationDocTests {

    @Test
    fun encodeAndDecodeRoundTripAllEightTools() {
        val objects = listOf(
            AnnotatorObject("b1", AnnotatorTool.BRUSH, 0xFFD93829.toInt(), 0.0052f, listOf(NormalizedPoint(0.1f, 0.2f), NormalizedPoint(0.3f, 0.4f))),
            AnnotatorObject("h1", AnnotatorTool.HIGHLIGHTER, 0xFFE6A23C.toInt(), 0.0098f, listOf(NormalizedPoint(0.2f, 0.5f), NormalizedPoint(0.8f, 0.5f))),
            AnnotatorObject("a1", AnnotatorTool.ARROW, 0xFF2D7A4D.toInt(), 0.0098f, listOf(NormalizedPoint(0.1f, 0.1f), NormalizedPoint(0.6f, 0.7f))),
            AnnotatorObject("r1", AnnotatorTool.RECT, 0xFF2563EB.toInt(), 0.0175f, listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.5f, 0.5f))),
            AnnotatorObject("e1", AnnotatorTool.ELLIPSE, 0xFF1F2421.toInt(), 0.0098f, listOf(NormalizedPoint(0.3f, 0.3f), NormalizedPoint(0.7f, 0.6f))),
            AnnotatorObject("t1", AnnotatorTool.TEXT, 0xFFFFFFFF.toInt(), 0.0098f, listOf(NormalizedPoint(0.45f, 0.65f)), text = "重点标记", textBg = false, scale = 1.4f),
            AnnotatorObject("s1", AnnotatorTool.STEP, 0xFFD93829.toInt(), 0.0098f, listOf(NormalizedPoint(0.8f, 0.2f)), stepNumber = 4, scale = 1.25f),
            AnnotatorObject("m1", AnnotatorTool.MOSAIC, 0xFF1F2421.toInt(), 0.0098f, listOf(NormalizedPoint(0.05f, 0.8f), NormalizedPoint(0.3f, 0.95f)))
        )

        val json = AnnotationDocCodec.encodeDoc(objects, rotationSteps = 5, baseKey = "base_demo.png")
        val decoded = AnnotationDocCodec.decodeDoc(json)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.rotationSteps)
        assertEquals("base_demo.png", decoded.baseKey)
        assertEquals(8, decoded.objects.size)

        val textObj = decoded.objects.first { it.id == "t1" }
        assertEquals("重点标记", textObj.text)
        assertEquals(false, textObj.textBg)
        assertEquals(1.4f, textObj.scale, 0.001f)
        assertEquals(0xFFFFFFFF.toInt(), textObj.colorArgb)

        val stepObj = decoded.objects.first { it.id == "s1" }
        assertEquals(4, stepObj.stepNumber)
        assertEquals(1.25f, stepObj.scale, 0.001f)
    }

    @Test
    fun decodesDesktopSchemaAndIgnoresMalformedJson() {
        val pcJson = """
            {
              "version": 1,
              "rotationSteps": 2,
              "objects": [
                {
                  "id": "pc-text",
                  "kind": "text",
                  "color": "#2563eb",
                  "widthFraction": 0.008,
                  "points": [{"x": 0.2, "y": 0.3}],
                  "text": "桌面批注",
                  "textBg": true,
                  "scaleX": 1.6,
                  "anchor": "topLeft"
                }
              ]
            }
        """.trimIndent()

        val decoded = AnnotationDocCodec.decodeDoc(pcJson)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.rotationSteps)
        assertEquals(1, decoded.objects.size)
        assertEquals("桌面批注", decoded.objects[0].text)
        assertEquals(0xFF2563EB.toInt(), decoded.objects[0].colorArgb)
        assertEquals(1.6f, decoded.objects[0].scale, 0.001f)
        assertTrue(decoded.objects[0].points.first().x > 0.2f)

        assertNull(AnnotationDocCodec.decodeDoc(null))
        assertNull(AnnotationDocCodec.decodeDoc("{broken"))
        assertNull(AnnotationDocCodec.decodeDoc("""{"version":2,"objects":[]}"""))
        assertEquals("#d93829", AnnotationDocCodec.argbToHex(0xFFD93829.toInt()))
        assertEquals("base_attachments_abc.png", AnnotationDocCodec.baseBackupKeyForImageRef("/attachments/abc.png"))
    }

    @Test
    fun lightboxZoomMathPinchDoubleTapAndPanClamp() {
        // 1× 下不可平移
        assertEquals(0f to 0f, LightboxZoomMath.clampPan(1f, 120f, -80f, 1080f, 2400f, 0.5f))

        // 9:20 长竖图：在 1080x2400 下拟合宽 1080、高 2400；放大 2× 后上下左右各可移 540 / 1200
        val (clampedX, clampedY) = LightboxZoomMath.clampPan(2f, 900f, -2000f, 1080f, 2400f, 1080f / 2400f)
        assertEquals(540f, clampedX, 0.5f)
        assertEquals(-1200f, clampedY, 0.5f)

        // 宽横图（2000x1000）：拟合宽 1080、高 540；放大 2× 后高度 1080 <= 2400，垂直偏移必须锁死为 0
        val (wideX, wideY) = LightboxZoomMath.clampPan(2f, 800f, 300f, 1080f, 2400f, 2f)
        assertEquals(540f, wideX, 0.5f)
        assertEquals(0f, wideY, 0.01f)

        // 围绕右上方双指中心放大，offset 必须向左下方补偿且不超过 MAX_SCALE=5
        val pinched = LightboxZoomMath.applyPinchStep(
            cur = LightboxZoomState(1f, 0f, 0f),
            zoomFactor = 2f,
            panX = 0f,
            panY = 0f,
            centroidX = 840f,
            centroidY = 600f,
            boxW = 1080f,
            boxH = 2400f,
            intrinsicAspect = 1080f / 2400f
        )
        assertEquals(2f, pinched.scale, 0.001f)
        assertTrue(pinched.offsetX < 0f)
        assertTrue(pinched.offsetY > 0f)

        // 双击 1× -> 2.5×，再双击回 1×
        val zoomed = LightboxZoomMath.computeDoubleTapTarget(1f, 900f, 1200f, 1080f, 2400f, 1080f / 2400f)
        assertEquals(LightboxZoomMath.DOUBLE_TAP_SCALE, zoomed.scale, 0.001f)
        assertTrue(zoomed.offsetX < 0f)
        val reset = LightboxZoomMath.computeDoubleTapTarget(zoomed.scale, 540f, 1200f, 1080f, 2400f, 1080f / 2400f)
        assertEquals(LightboxZoomState(1f, 0f, 0f), reset)
    }
}
