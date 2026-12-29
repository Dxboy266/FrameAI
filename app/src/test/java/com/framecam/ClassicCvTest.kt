package com.framecam

import com.framecam.core.NRect
import com.framecam.core.PreviewRegionDetector
import com.framecam.vision.ClassicCv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.tan

class ClassicCvTest {

    /** 合成图：上半天空（亮），下半地面（暗），分界线倾斜 deg 度。 */
    private fun horizonImage(w: Int, h: Int, y0: Float, deg: Float): IntArray {
        val t = tan(Math.toRadians(deg.toDouble())).toFloat()
        return IntArray(w * h) { p ->
            val i = p % w; val j = p / w
            val line = y0 * h + (i - w / 2f) * t
            if (j < line) 0xFFB0C8E8.toInt() else 0xFF3A4A2A.toInt()
        }
    }

    @Test fun detectsLevelHorizon() {
        val s = ClassicCv.analyze(horizonImage(96, 72, 0.5f, 0f), 96, 72)
        assertNotNull(s.horizon)
        assertEquals(0f, s.horizon!!.deg, 1.0f)
        assertEquals(0.5f, s.horizon!!.y, 0.05f)
    }

    @Test fun detectsTiltedHorizon() {
        val s = ClassicCv.analyze(horizonImage(96, 72, 0.4f, 5f), 96, 72)
        assertNotNull(s.horizon)
        assertEquals(5f, s.horizon!!.deg, 1.5f)
    }

    @Test fun noHorizonInNoise() {
        val rnd = java.util.Random(1)
        val px = IntArray(96 * 72) { 0xFF000000.toInt() or rnd.nextInt(0xFFFFFF) }
        assertNull(ClassicCv.analyze(px, 96, 72).horizon)
    }

    @Test fun saliencyFindsBrightBlob() {
        val w = 60; val h = 40
        val px = IntArray(w * h) { p -> val i = p % w; val j = p / w
            if (i in 40..48 && j in 8..16) 0xFFFF3030.toInt() else 0xFF404040.toInt() }
        val (x, y) = ClassicCv.saliencyCenter(px, w, h)
        assertEquals(44f / w, x, 0.05f); assertEquals(12f / h, y, 0.05f)
    }

    @Test fun previewRegion_43WithBlackBars() {
        // 竖屏 20:9 屏幕，4:3 预览居中，上下是黑色控制栏
        val w = 54; val h = 120
        val top = 22; val bottom = 94 // 72 行 = 54 × 4/3
        val luma = FloatArray(w * h) { p -> val j = p / w; if (j in top until bottom) 0.4f + (p % 7) * 0.02f else 0.01f }
        val r = PreviewRegionDetector.estimate(luma, w, h, 9f / 20f)
        assertNotNull(r); r!!
        assertEquals("4:3", r.aspectName)
        assertEquals(top.toFloat() / h, r.rect.t, 0.02f)
        assertEquals(bottom.toFloat() / h, r.rect.b, 0.02f)
    }

    @Test fun previewRegion_fullScreen() {
        val luma = FloatArray(54 * 120) { 0.5f }
        val r = PreviewRegionDetector.estimate(luma, 54, 120, 9f / 20f)!!
        assertTrue(r.rect == NRect.FULL)
    }
}
