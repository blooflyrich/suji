package com.suji.notes

import com.suji.notes.ui.media.AnnotationDocCodec
import com.suji.notes.ui.media.AnnotatorObject
import com.suji.notes.ui.media.AnnotatorTool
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
}
