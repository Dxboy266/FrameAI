package com.framecam.film

import kotlin.math.hypot
import kotlin.math.pow

/** 胶片 / CCD 风格。参数为手工调色，表达“质感方向”，不是对某款胶片的精确模拟。 */
enum class FilmLook(val zh: String) {
    NONE("原图"), FILM("暖调胶片"), CCD("CCD"), VINTAGE("复古"), FRESH("清新"), MONO("黑白")
}

class LookParams(
    val contrast: Float = 0f,                          // S 曲线强度 0..1
    val fade: Float = 0f,                              // 黑位抬升（褪色感）
    val gain: FloatArray = floatArrayOf(1f, 1f, 1f),   // RGB 增益（色温 / 偏色）
    val gamma: Float = 1f,                             // < 1 提亮中间调
    val saturation: Float = 1f,
    val shadowTint: FloatArray = floatArrayOf(0f, 0f, 0f),    // 暗部分离色调
    val highlightTint: FloatArray = floatArrayOf(0f, 0f, 0f), // 亮部分离色调
    val vignette: Float = 0f,                          // 暗角强度
    val grain: Float = 0f,                             // 颗粒强度（0..1 亮度尺度）
    val dateStamp: Boolean = false,                    // CCD 风格的橙色日期水印
)

/** 纯 Kotlin 实现，作用于 ARGB 像素数组，可在 JVM 单元测试中验证。 */
object FilmFilter {

    fun params(look: FilmLook): LookParams = when (look) {
        FilmLook.NONE -> LookParams()
        FilmLook.FILM -> LookParams(contrast = 0.22f, fade = 0.05f, gain = floatArrayOf(1.05f, 1f, 0.92f), saturation = 0.92f,
            shadowTint = floatArrayOf(0f, 0.008f, 0.02f), highlightTint = floatArrayOf(0.03f, 0.015f, 0f), vignette = 0.22f, grain = 0.03f)
        FilmLook.CCD -> LookParams(contrast = 0.30f, fade = 0.02f, gain = floatArrayOf(0.97f, 1f, 1.07f), saturation = 1.22f,
            highlightTint = floatArrayOf(0f, 0.01f, 0.03f), vignette = 0.08f, grain = 0.02f, dateStamp = true)
        FilmLook.VINTAGE -> LookParams(contrast = 0.12f, fade = 0.12f, gain = floatArrayOf(1.06f, 1f, 0.84f), gamma = 0.95f,
            saturation = 0.7f, vignette = 0.35f, grain = 0.05f)
        FilmLook.FRESH -> LookParams(contrast = 0.10f, fade = 0.04f, gain = floatArrayOf(0.98f, 1.02f, 1.02f), gamma = 0.9f,
            saturation = 1.05f, shadowTint = floatArrayOf(-0.01f, 0.02f, 0.015f))
        FilmLook.MONO -> LookParams(contrast = 0.40f, fade = 0.03f, saturation = 0f, vignette = 0.25f, grain = 0.045f)
    }

    /**
     * 原地处理 px（w×h 的一个条带）。y0 / fullH 用于分条处理大图时保持暗角与颗粒的全图一致性。
     * 同一 seed 输出完全确定。
     */
    fun apply(px: IntArray, w: Int, h: Int, look: FilmLook, seed: Int = 1, y0: Int = 0, fullH: Int = h): IntArray {
        if (look == FilmLook.NONE) return px
        val p = params(look)
        val lr = lut(p, 0); val lg = lut(p, 1); val lb = lut(p, 2)
        val cx = (w - 1) / 2f; val cy = (fullH - 1) / 2f
        val maxD = hypot(cx, cy).coerceAtLeast(1f)
        for (j in 0 until h) for (i in 0 until w) {
            val k = j * w + i
            val c = px[k]
            var r = lr[(c shr 16) and 0xFF]; var g = lg[(c shr 8) and 0xFF]; var b = lb[c and 0xFF]
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            r = l + (r - l) * p.saturation; g = l + (g - l) * p.saturation; b = l + (b - l) * p.saturation
            val sh = (1f - l) * (1f - l); val hi = l * l
            r += p.shadowTint[0] * sh + p.highlightTint[0] * hi
            g += p.shadowTint[1] * sh + p.highlightTint[1] * hi
            b += p.shadowTint[2] * sh + p.highlightTint[2] * hi
            if (p.vignette > 0f) {
                val v = 1f - p.vignette * smooth(0.45f, 1f, hypot(i - cx, (j + y0) - cy) / maxD)
                r *= v; g *= v; b *= v
            }
            if (p.grain > 0f) {
                // 颗粒集中在中间调，纯黑 / 纯白处更弱，接近真实胶片
                val n = (noise((j + y0) * w + i, seed) - 0.5f) * 2f * p.grain * (0.4f + 2.4f * l * (1f - l))
                r += n; g += n; b += n
            }
            px[k] = (c and 0xFF000000.toInt()) or (q(r) shl 16) or (q(g) shl 8) or q(b)
        }
        return px
    }

    /**
     * 实时取景预览用的 4×5 颜色矩阵近似（Android ColorMatrix 格式，平移量为 0..255）。
     * 暗角由界面层单独绘制，颗粒不做实时预览；最终照片使用完整的 apply()。
     */
    fun previewMatrix(look: FilmLook): FloatArray {
        val p = params(look)
        var m = diag(p.gain[0], p.gain[1], p.gain[2])
        if (p.gamma != 1f) { val o = (1f - p.gamma) * 0.3f; m = concat(offset3(floatArrayOf(o, o, o)), m) }
        val s = p.saturation; val lw = floatArrayOf(0.299f, 0.587f, 0.114f)
        val sat = FloatArray(20).also { a -> for (r in 0..2) for (c in 0..2) a[r * 5 + c] = (1 - s) * lw[c] + if (r == c) s else 0f; a[18] = 1f }
        m = concat(sat, m)
        val k = 1f + 0.5f * p.contrast
        m = concat(affine(k, 0.5f * (1f - k)), m)
        m = concat(affine(1f - p.fade, p.fade), m)
        m = concat(offset3(FloatArray(3) { (p.shadowTint[it] + p.highlightTint[it]) * 0.25f }), m)
        for (r in 0..3) m[r * 5 + 4] *= 255f
        return m
    }

    private fun diag(r: Float, g: Float, b: Float) = FloatArray(20).also { it[0] = r; it[6] = g; it[12] = b; it[18] = 1f }
    private fun affine(k: Float, o: Float) = FloatArray(20).also { for (i in 0..2) { it[i * 6] = k; it[i * 5 + 4] = o }; it[18] = 1f }
    private fun offset3(o: FloatArray) = FloatArray(20).also { for (i in 0..2) { it[i * 6] = 1f; it[i * 5 + 4] = o[i] }; it[18] = 1f }

    /** 先 b 后 a 的 4×5 仿射颜色矩阵复合。 */
    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        val o = FloatArray(20)
        for (r in 0..3) for (c in 0..4) {
            var s = if (c == 4) a[r * 5 + 4] else 0f
            for (k in 0..3) s += a[r * 5 + k] * b[k * 5 + c]
            o[r * 5 + c] = s
        }
        return o
    }

    private fun lut(p: LookParams, ch: Int) = FloatArray(256) { v ->
        var x = (v / 255f * p.gain[ch]).coerceIn(0f, 1f)
        if (p.gamma != 1f) x = x.pow(p.gamma)
        val s = x * x * (3f - 2f * x)
        x += (s - x) * p.contrast
        p.fade + x * (1f - p.fade)
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 整数哈希噪声，0..1，确定性。 */
    private fun noise(i: Int, seed: Int): Float {
        var x = i * 0x9E3779B1.toInt() xor (seed * 0x85EBCA6B.toInt())
        x = x xor (x ushr 16); x *= 0x7FEB352D
        x = x xor (x ushr 15); x *= 0x846CA68B.toInt()
        x = x xor (x ushr 16)
        return (x ushr 8) / 16777216f
    }

    private fun q(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)
}
