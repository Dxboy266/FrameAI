package com.framecam.core

import kotlin.math.abs

/**
 * 从屏幕采集帧中定位原生相机的“预览区域”，排除顶部 / 底部的相机控制栏。
 * 原理：相机 UI 的控制栏在 4:3、1:1 等画幅下通常是近黑色的纯色条；预览区域是连续的自然图像。
 * 全屏画幅（16:9 / 20:9）下，控制按钮直接叠在预览上，此时返回全屏区域，并给出底部 UI 遮罩。
 */
class PreviewRegionDetector {

    data class Region(val rect: NRect, val uiMaskTop: Float, val uiMaskBottom: Float, val aspectName: String)

    private var stable: Region? = null
    private var pending: Region? = null
    private var pendingCount = 0

    val current: Region get() = stable ?: DEFAULT

    /** luma: 低分辨率亮度图（行优先，w×h，值域 0..1），screenAspect = 屏幕宽 / 高。 */
    fun update(luma: FloatArray, w: Int, h: Int, screenAspect: Float): Region {
        val est = estimate(luma, w, h, screenAspect) ?: return current
        val cur = stable
        if (cur == null) { stable = est; return est }
        if (cur.rect.iou(est.rect) > 0.92f) { pending = null; pendingCount = 0; return cur }
        // 连续 3 次一致才切换，避免暗场景误判
        if (pending != null && pending!!.rect.iou(est.rect) > 0.92f) pendingCount++ else { pending = est; pendingCount = 1 }
        if (pendingCount >= 3) { stable = est; pending = null; pendingCount = 0 }
        return current
    }

    fun reset() { stable = null; pending = null; pendingCount = 0 }

    companion object {
        val DEFAULT = Region(NRect.FULL, 0.08f, 0.80f, "全屏(默认)")

        fun estimate(luma: FloatArray, w: Int, h: Int, screenAspect: Float): Region? {
            val bar = BooleanArray(h)
            var darkRows = 0
            for (j in 0 until h) {
                var dark = 0
                for (i in 0 until w) if (luma[j * w + i] < 0.07f) dark++
                bar[j] = dark > w * 0.82f
                if (bar[j]) darkRows++
            }
            // 整体过暗（夜景 / 镜头被遮挡）时无法可靠判断
            if (darkRows > h * 0.9f) return null
            // 最长的非控制栏连续区间 = 预览
            var bestS = 0; var bestLen = 0; var s = -1
            for (j in 0..h) {
                val isBar = j == h || bar[j]
                if (!isBar && s < 0) s = j
                if (isBar && s >= 0) { if (j - s > bestLen) { bestLen = j - s; bestS = s }; s = -1 }
            }
            val top = bestS.toFloat() / h
            val bottom = (bestS + bestLen).toFloat() / h
            val bandH = bottom - top
            if (bandH < 0.4f) return null
            // 预览宽 / 高（以屏幕像素计），吸附到常见画幅
            val aspect = screenAspect / bandH
            val known = listOf(3f / 4 to "4:3", 1f to "1:1", 9f / 16 to "16:9")
            val snap = known.minByOrNull { abs(it.first - aspect) }!!
            return if (bandH > 0.93f || abs(snap.first - aspect) / snap.first > 0.08f) {
                // 全屏预览：控制按钮叠加在画面上
                Region(NRect.FULL, 0.08f, 0.80f, "全屏")
            } else {
                Region(NRect(0f, top, 1f, bottom), top, bottom, snap.second)
            }
        }
    }
}

/** 预览区域（归一化屏幕坐标）↔ 屏幕像素坐标的映射。 */
class CoordinateMapper(var screenW: Int, var screenH: Int, var preview: NRect = NRect.FULL) {
    fun toScreenX(nx: Float) = (preview.l + nx * preview.w) * screenW
    fun toScreenY(ny: Float) = (preview.t + ny * preview.h) * screenH
    fun toScreen(r: NRect) = floatArrayOf(toScreenX(r.l), toScreenY(r.t), toScreenX(r.r), toScreenY(r.b))
    /** 屏幕像素 → 预览内归一化坐标。 */
    fun fromScreen(x: Float, y: Float) = ((x / screenW - preview.l) / preview.w) to ((y / screenH - preview.t) / preview.h)
}
