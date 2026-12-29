package com.framecam.core

/** 归一化矩形，坐标范围 [0,1]，与具体图像源尺寸解耦。 */
data class NRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) / 2f
    val cy get() = (t + b) / 2f
    val area get() = (w * h).coerceAtLeast(0f)

    fun iou(o: NRect): Float {
        val il = maxOf(l, o.l); val it = maxOf(t, o.t)
        val ir = minOf(r, o.r); val ib = minOf(b, o.b)
        val inter = (ir - il).coerceAtLeast(0f) * (ib - it).coerceAtLeast(0f)
        val u = area + o.area - inter
        return if (u <= 0f) 0f else inter / u
    }

    fun contains(o: NRect, tol: Float = 0f) =
        o.l >= l - tol && o.t >= t - tol && o.r <= r + tol && o.b <= b + tol

    fun union(o: NRect) = NRect(minOf(l, o.l), minOf(t, o.t), maxOf(r, o.r), maxOf(b, o.b))

    fun clamp() = NRect(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))

    fun lerp(o: NRect, a: Float) =
        NRect(l + (o.l - l) * a, t + (o.t - t) * a, r + (o.r - r) * a, b + (o.b - b) * a)

    companion object { val FULL = NRect(0f, 0f, 1f, 1f) }
}

enum class SubjectKind { PERSON, PET, CAR, FOOD, OBJECT, SALIENT }

data class Subject(
    val kind: SubjectKind,
    val label: String,
    val box: NRect,
    val score: Float,
    /** 人体关键点（归一化），可为空。顺序遵循 MediaPipe Pose 33 点。 */
    val keypoints: List<Pair<Float, Float>>? = null,
    val face: NRect? = null,
)

enum class SceneType(val zh: String) {
    PORTRAIT_FULL("全身人像"), PORTRAIT_HALF("半身人像"), GROUP("合影"),
    PET("宠物"), CAR("汽车"), FOOD("美食"), OBJECT("静物"),
    LANDSCAPE("风景"), ARCHITECTURE("建筑/街景"), UNKNOWN("未识别")
}

/** 一帧画面的完整视觉分析结果。 */
data class SceneAnalysis(
    val frameW: Int,
    val frameH: Int,
    val subjects: List<Subject>,
    val scene: SceneType,
    /** 地平线倾角（度，顺时针为正），null 表示未检测到可靠水平线。 */
    val horizonDeg: Float?,
    /** 地平线在画面中的纵向位置（归一化）。 */
    val horizonY: Float?,
    /** 视觉重心（显著性加权）。 */
    val saliencyCenter: Pair<Float, Float>,
    /** 背景复杂度 0..1（边缘密度）。 */
    val clutter: Float,
    /** 平均亮度 0..1。 */
    val brightness: Float,
    val inferenceMs: Long,
)
