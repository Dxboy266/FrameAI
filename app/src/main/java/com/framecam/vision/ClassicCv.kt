package com.framecam.vision

import com.framecam.core.NRect
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/** 纯 Kotlin 的经典视觉算法，输入为降采样后的 ARGB 像素，便于在 JVM 单元测试中验证。 */
object ClassicCv {

    data class Horizon(val deg: Float, val y: Float, val coverage: Float)
    data class Stats(val brightness: Float, val clutter: Float, val saliency: Pair<Float, Float>, val horizon: Horizon?, val verticalLines: Float)

    fun luma(argb: IntArray): FloatArray = FloatArray(argb.size) { i ->
        val c = argb[i]
        (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
    }

    fun analyze(argb: IntArray, w: Int, h: Int, exclude: List<NRect> = emptyList()): Stats {
        val y = luma(argb)
        val n = w * h
        val gx = FloatArray(n); val gy = FloatArray(n)
        for (j in 1 until h - 1) for (i in 1 until w - 1) {
            val p = j * w + i
            gx[p] = (y[p - w + 1] + 2 * y[p + 1] + y[p + w + 1]) - (y[p - w - 1] + 2 * y[p - 1] + y[p + w - 1])
            gy[p] = (y[p + w - 1] + 2 * y[p + w] + y[p + w + 1]) - (y[p - w - 1] + 2 * y[p - w] + y[p - w + 1])
        }
        // 亮度
        var sum = 0f; for (v in y) sum += v
        val bright = sum / n

        // 背景复杂度：主体框以外的强边缘密度
        var strong = 0; var cnt = 0; var vert = 0
        for (j in 1 until h - 1) for (i in 1 until w - 1) {
            val nx = i.toFloat() / w; val ny = j.toFloat() / h
            if (exclude.any { nx in it.l..it.r && ny in it.t..it.b }) continue
            val p = j * w + i
            val m = sqrt(gx[p] * gx[p] + gy[p] * gy[p])
            cnt++
            if (m > 0.35f) { strong++; if (abs(gx[p]) > 3 * abs(gy[p])) vert++ }
        }
        val clutter = if (cnt == 0) 0f else (strong.toFloat() / cnt / 0.25f).coerceIn(0f, 1f)
        val verticalLines = if (strong == 0) 0f else vert.toFloat() / strong

        return Stats(bright, clutter, saliencyCenter(argb, w, h), horizon(gx, gy, w, h), verticalLines)
    }

    /**
     * 地平线：在 ±12° 范围内做受限 Hough 投票，只统计梯度方向接近竖直（即近水平的边缘）的像素。
     * coverage = 峰值票数 / 画面宽度，表示这条线贯穿画面的程度；低于阈值视为没有可靠的水平线。
     */
    fun horizon(gx: FloatArray, gy: FloatArray, w: Int, h: Int, minCoverage: Float = 0.5f): Horizon? {
        val angles = (-24..24).map { it * 0.5f }
        val rhoN = h * 2
        var best = 0f; var bestA = 0f; var bestRho = 0
        val acc = FloatArray(rhoN)
        // 候选边缘像素的梯度角度只算一次；原先在 49 个角度循环里重复算 atan，占单帧 CV 约 95 ms 的绝大部分
        val n = w * h
        val ex = IntArray(n); val ey = IntArray(n); val ea = FloatArray(n)
        var m = 0
        for (j in 2 until h - 2) for (i in 2 until w - 2) {
            val p = j * w + i
            val ay = abs(gy[p]); val ax = abs(gx[p])
            if (ay < 0.3f || ay < 2.5f * ax) continue
            ex[m] = i; ey[m] = j
            ea[m] = Math.toDegrees(atan((-gx[p] / gy[p]).toDouble())).toFloat()
            m++
        }
        for (a in angles) {
            java.util.Arrays.fill(acc, 0f)
            val t = tan(Math.toRadians(a.toDouble())).toFloat()
            for (k in 0 until m) {
                // 阶梯状锯齿边缘的局部角度误差很大，只做粗过滤，精确角度交给 Hough 峰值
                if (abs(ea[k] - a) > 8f) continue
                val rho = (ey[k] - (ex[k] - w / 2f) * t).roundToInt() + h / 2
                if (rho in 0 until rhoN) acc[rho] += 1f
            }
            for (r in 1 until rhoN - 1) {
                // 邻域权重 < 0.5：票数更集中（角度更准）的峰值在平局时胜出
                val v = acc[r - 1] * 0.45f + acc[r] + acc[r + 1] * 0.45f
                if (v > best) { best = v; bestA = a; bestRho = r }
            }
        }
        val coverage = best / (w * 1.6f)
        if (coverage < minCoverage) return null
        return Horizon(bestA, ((bestRho - h / 2).toFloat() / h).coerceIn(0f, 1f), coverage.coerceAtMost(1f))
    }

    /** 显著性重心：颜色与全局均值的偏差 × 与局部均值的对比，再做加权质心（简化的中心-周边对比）。 */
    fun saliencyCenter(argb: IntArray, w: Int, h: Int): Pair<Float, Float> {
        val n = w * h
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
        var mr = 0f; var mg = 0f; var mb = 0f
        for (i in 0 until n) {
            val c = argb[i]
            r[i] = ((c shr 16) and 0xFF) / 255f; g[i] = ((c shr 8) and 0xFF) / 255f; b[i] = (c and 0xFF) / 255f
            mr += r[i]; mg += g[i]; mb += b[i]
        }
        mr /= n; mg /= n; mb /= n
        var sx = 0.0; var sy = 0.0; var sw = 0.0
        for (j in 0 until h) for (i in 0 until w) {
            val p = j * w + i
            val d = (r[p] - mr) * (r[p] - mr) + (g[p] - mg) * (g[p] - mg) + (b[p] - mb) * (b[p] - mb)
            val wgt = (d * d).toDouble()
            sx += wgt * i; sy += wgt * j; sw += wgt
        }
        if (sw < 1e-9) return 0.5f to 0.5f
        return (sx / sw / w).toFloat() to (sy / sw / h).toFloat()
    }

    /** 两帧低分辨率亮度图的平均绝对差，用于场景变化检测与动态分析频率。 */
    fun frameDiff(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 1f
        var s = 0f; for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }
}
