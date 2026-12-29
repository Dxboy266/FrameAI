package com.framecam.guidance

import com.framecam.core.NRect
import kotlin.math.abs

/** 把目标取景框换算成普通人可以执行的动作（按执行顺序：转向 → 变焦）。 */
object Steps {
    fun forTarget(t: NRect): List<String> {
        val out = ArrayList<String>()
        val dx = t.cx - 0.5f; val dy = t.cy - 0.5f; val z = 1f / t.w
        if (abs(dx) > 0.04f) out += (if (dx > 0) "镜头向右" else "镜头向左") + if (abs(dx) > 0.15f) "" else "一点"
        if (abs(dy) > 0.04f) out += if (dy < 0) "镜头稍微抬高" else "镜头稍微降低"
        if (z > 1.12f) out += "放大到 ${fmtZoom(nearestZoom(z))}× 或靠近一点"
        if (out.isEmpty()) out += "当前构图不错"
        return out
    }

    fun nearestZoom(z: Float) = listOf(1f, 1.5f, 2f, 3f, 4f, 6f).minByOrNull { abs(it - z) }!!
    fun fmtZoom(z: Float) = if (z % 1f == 0f) z.toInt().toString() else String.format(java.util.Locale.US, "%.1f", z)
}
