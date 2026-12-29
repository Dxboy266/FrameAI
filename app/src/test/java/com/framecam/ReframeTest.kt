package com.framecam

import com.framecam.composition.CompositionEngine
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import com.framecam.film.FilmFilter
import com.framecam.film.FilmLook
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 二次构图（只裁切原图）与实时滤镜预览矩阵。 */
class ReframeTest {
    private val engine = CompositionEngine.forReframe()

    private fun scene(subjects: List<Subject>, type: SceneType) = SceneAnalysis(512, 384, subjects, type, 0f, null,
        subjects.firstOrNull()?.let { it.box.cx to it.box.cy } ?: (0.5f to 0.5f), 0.2f, 0.5f, 0)

    @Test fun edgeCar_cropStaysInsidePhoto() {
        val car = Subject(SubjectKind.CAR, "car", NRect(0.02f, 0.45f, 0.40f, 0.75f), 0.9f)
        val rec = engine.recommend(scene(listOf(car), SceneType.CAR))!!
        assertFalse("贴边的小汽车应给出裁切建议", rec.alreadyGood)
        assertEquals("二次构图不能超出原图", 0f, CompositionEngine.offFrame(rec.best.target), 1e-4f)
        assertTrue("裁切必须完整保留汽车", CompositionEngine.intersectFrac(car.box, rec.best.target) > 0.97f)
    }

    @Test fun smallFood_cropZoomsIn() {
        val f = Subject(SubjectKind.FOOD, "cake", NRect(0.45f, 0.45f, 0.55f, 0.55f), 0.9f)
        val rec = engine.recommend(scene(listOf(f), SceneType.FOOD))!!
        assertTrue("小份美食应裁切放大，实际 ${rec.best.zoom}", rec.best.zoom > 1.4f)
        assertEquals(0f, CompositionEngine.offFrame(rec.best.target), 1e-4f)
    }

    @Test fun wellComposed_notCropped() {
        val p = Subject(SubjectKind.PERSON, "person", NRect(0.25f, 0.10f, 0.42f, 0.84f), 0.9f,
            face = NRect(0.3f, 0.11f, 0.37f, 0.21f))
        assertTrue(engine.recommend(scene(listOf(p), SceneType.PORTRAIT_FULL))!!.alreadyGood)
    }

    private fun applyM(m: FloatArray, v: Float) = FloatArray(3) { r -> (m[r * 5] + m[r * 5 + 1] + m[r * 5 + 2]) * v + m[r * 5 + 4] }

    @Test fun previewMatrix_noneIsIdentity() {
        val id = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
        assertArrayEquals(id, FilmFilter.previewMatrix(FilmLook.NONE), 1e-5f)
    }

    @Test fun previewMatrix_monoHasNoColor() {
        val m = FilmFilter.previewMatrix(FilmLook.MONO)
        for (c in 0..4) { assertEquals(m[c], m[5 + c], 1e-4f); assertEquals(m[c], m[10 + c], 1e-4f) }
    }

    @Test fun previewMatrix_followsLookDirection() {
        val film = applyM(FilmFilter.previewMatrix(FilmLook.FILM), 128f)
        val ccd = applyM(FilmFilter.previewMatrix(FilmLook.CCD), 128f)
        assertTrue("暖调胶片预览应偏暖", film[0] > film[2] + 5f)
        assertTrue("CCD 预览应偏冷", ccd[2] > ccd[0] + 5f)
    }
}
