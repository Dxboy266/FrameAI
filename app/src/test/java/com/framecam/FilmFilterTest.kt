package com.framecam

import com.framecam.film.FilmFilter
import com.framecam.film.FilmLook
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmFilterTest {
    private val w = 64; private val h = 48
    private fun gray(v: Int = 128) = IntArray(w * h) { 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v }
    private fun ch(c: Int, s: Int) = (c shr s) and 0xFF
    private fun mean(px: IntArray, s: Int) = px.map { ch(it, s) }.average()

    @Test fun none_isIdentity() {
        val src = IntArray(w * h) { it * 2654435761L.toInt() or 0xFF000000.toInt() }
        assertArrayEquals(src.copyOf(), FilmFilter.apply(src.copyOf(), w, h, FilmLook.NONE))
    }

    @Test fun mono_hasNoColor() {
        val src = IntArray(w * h) { p -> 0xFF000000.toInt() or ((p * 7 % 256) shl 16) or ((p * 13 % 256) shl 8) or (p * 29 % 256) }
        FilmFilter.apply(src, w, h, FilmLook.MONO).forEach { c -> assertTrue(ch(c, 16) == ch(c, 8) && ch(c, 8) == ch(c, 0)) }
    }

    @Test fun warmFilm_warmsAndCcd_cools() {
        val film = FilmFilter.apply(gray(), w, h, FilmLook.FILM)
        val ccd = FilmFilter.apply(gray(), w, h, FilmLook.CCD)
        assertTrue("暖调胶片应偏暖", mean(film, 16) - mean(film, 0) > 8)
        assertTrue("CCD 应偏冷", mean(ccd, 0) - mean(ccd, 16) > 4)
    }

    @Test fun vintage_fadesBlacks() {
        val out = FilmFilter.apply(gray(0), w, h, FilmLook.VINTAGE)
        // 画面中心（无暗角）黑位被抬升
        val c = out[(h / 2) * w + w / 2]
        assertTrue("复古风格应抬升黑位，实际 ${ch(c, 8)}", ch(c, 8) > 15)
    }

    @Test fun vignette_darkensCorners() {
        val out = FilmFilter.apply(gray(), w, h, FilmLook.VINTAGE)
        val center = (-1..1).sumOf { dy -> (-1..1).sumOf { dx -> ch(out[(h / 2 + dy) * w + w / 2 + dx], 8) } }
        val corner = (0..2).sumOf { dy -> (0..2).sumOf { dx -> ch(out[dy * w + dx], 8) } }
        assertTrue("四角应比中心暗：$corner vs $center", corner < center * 0.85)
    }

    @Test fun deterministic_andStripsMatchWholeImage() {
        val whole = FilmFilter.apply(gray(), w, h, FilmLook.FILM, seed = 9)
        assertArrayEquals(whole, FilmFilter.apply(gray(), w, h, FilmLook.FILM, seed = 9))
        // 分两条处理，结果必须与整图一致（大图分条渲染的前提）
        val top = FilmFilter.apply(gray().copyOfRange(0, w * 20), w, 20, FilmLook.FILM, seed = 9, y0 = 0, fullH = h)
        val bottom = FilmFilter.apply(gray().copyOfRange(w * 20, w * h), w, h - 20, FilmLook.FILM, seed = 9, y0 = 20, fullH = h)
        assertArrayEquals(whole, top + bottom)
        assertEquals(255, (whole[0] ushr 24))
    }
}
