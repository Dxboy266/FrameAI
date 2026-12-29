package com.framecam.film

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 把 FilmFilter 作用到 Bitmap 上（分条处理，避免大图一次性分配整幅像素数组），并按需绘制日期水印。 */
object FilmRenderer {

    fun render(src: Bitmap, look: FilmLook, seed: Int = 1, stamp: String? = null): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        if (look == FilmLook.NONE) return out
        val w = out.width; val h = out.height
        val rows = (2_000_000 / w).coerceIn(1, h)
        val buf = IntArray(w * rows)
        var y = 0
        while (y < h) {
            val n = minOf(rows, h - y)
            out.getPixels(buf, 0, w, 0, y, w, n)
            FilmFilter.apply(buf, w, n, look, seed, y0 = y, fullH = h)
            out.setPixels(buf, 0, w, 0, y, w, n)
            y += n
        }
        if (FilmFilter.params(look).dateStamp) drawStamp(out, stamp ?: SimpleDateFormat("''yy MM dd", Locale.US).format(Date()))
        return out
    }

    /** 复刻老式 CCD 相机右下角的橙色点阵日期。 */
    private fun drawStamp(bmp: Bitmap, text: String) {
        val c = Canvas(bmp)
        val size = minOf(bmp.width, bmp.height) * 0.045f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = size; color = Color.rgb(255, 146, 48); textAlign = Paint.Align.RIGHT
            setShadowLayer(size * 0.35f, 0f, 0f, Color.argb(200, 255, 90, 20))
        }
        c.drawText(text, bmp.width - size * 1.2f, bmp.height - size * 1.1f, p)
    }
}
