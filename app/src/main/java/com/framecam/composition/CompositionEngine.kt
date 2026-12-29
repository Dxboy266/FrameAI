package com.framecam.composition

import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * 构图候选。target 以“当前画面”的归一化坐标表示目标取景框：
 * - 与当前画面等比例（同画幅）；
 * - 可以部分超出当前画面（意味着需要转动镜头方向，画外内容未知，会被惩罚）；
 * - 宽度 < 1 表示需要放大（数字变焦或切换长焦）。
 */
data class Candidate(
    val target: NRect,
    val score: Float,
    val rule: String,
    val reasons: List<String>,
    val parts: Map<String, Float> = emptyMap(),
) {
    val zoom get() = 1f / target.w
}

data class Recommendation(
    val best: Candidate,
    val current: Candidate,
    val alternatives: List<Candidate>,
    /** 当前构图已经足够好，不需要调整。 */
    val alreadyGood: Boolean,
    val scene: SceneType,
    val primary: Subject?,
    /** 得分最高的候选（即使判为“已经不错”也保留，用于诊断）。 */
    val top: Candidate = best,
)

/** 按场景选择的构图策略（不是机械套用三分法）。 */
private data class Strategy(
    val anchors: List<Pair<Pair<Float, Float>, String>>, // 推荐的主体锚点位置 + 规则名
    val sizeTarget: Float,      // 主体高度（人像）或面积平方根（其他）在画面中的理想占比
    val sizeTol: Float,
    val requireFull: Boolean,   // 主体必须完整
)

class CompositionEngine(
    /** 设备可用的变焦倍率（用于生成候选并给出焦段建议）。 */
    private val zoomLevels: List<Float> = listOf(1f, 1.3f, 1.6f, 2f, 3f),
    /** 推荐需要比当前构图至少高出的分数。 */
    private val improveThreshold: Float = 0.08f,
    /** 候选框最多允许落在当前画面外的比例；二次构图（裁切已有照片）时为 0。 */
    private val maxOffFrame: Float = 0.22f,
) {

    fun recommend(a: SceneAnalysis): Recommendation? {
        val primary = pickPrimary(a) ?: return recommendNoSubject(a)
        val group = when {
            a.scene == SceneType.GROUP -> a.subjects.filter { it.kind == SubjectKind.PERSON }
            // 多只大小相近的宠物按“合影”处理：都要完整保留，不能裁掉一半
            primary.kind == SubjectKind.PET -> a.subjects.filter { it.kind == SubjectKind.PET && it.box.area >= primary.box.area * 0.25f }
            else -> listOf(primary)
        }
        val strat = strategy(a.scene, primary)

        val current = score(NRect.FULL, a, primary, group, strat, "当前画面")
        val cands = ArrayList<Candidate>()
        val maxOff = maxOffFrame
        for (z in zoomLevels) {
            val w = 1f / z
            // 锚点驱动：让主体锚点落在策略指定的位置，反解目标框
            val (ax, ay) = anchorOf(primary, group)
            for ((pt, rule) in strat.anchors) {
                // 理想位置超出允许的画外范围时，朝理想位置尽量靠近（而不是直接放弃该方向）
                val il = ax - pt.first * w; val it0 = ay - pt.second * w
                val fl = il.coerceIn(0f, 1f - w); val ft = it0.coerceIn(0f, 1f - w)
                for (k in floatArrayOf(1f, 0.75f, 0.5f, 0.25f, 0f)) {
                    val l = fl + (il - fl) * k; val t = ft + (it0 - ft) * k
                    val r = NRect(l, t, l + w, t + w)
                    if (offFrame(r) <= maxOff + EPS) { cands += score(r, a, primary, group, strat, rule); break }
                }
            }
            // 网格补充（覆盖不同留白方向）
            val steps = 5
            for (i in 0..steps) for (j in 0..steps) {
                val l = -maxOff + (1f - w + 2 * maxOff) * i / steps
                val t = -maxOff + (1f - w + 2 * maxOff) * j / steps
                val r = NRect(l, t, l + w, t + w)
                if (offFrame(r) > maxOff + EPS) continue
                cands += score(r, a, primary, group, strat, GRID)
            }
        }
        val sorted = cands.filter { it.score > 0f }.sortedByDescending { it.score }
        val best = sorted.firstOrNull() ?: return null
        val good = best.score - current.score < improveThreshold || near(best.target, NRect.FULL)
        val alts = sorted.drop(1).fold(ArrayList<Candidate>()) { acc, c ->
            if (acc.size < 3 && acc.none { it.target.iou(c.target) > 0.6f } && c.target.iou(best.target) < 0.6f) acc += c
            acc
        }
        return Recommendation(if (good) current else best, current, alts, good, a.scene, primary, best)
    }

    // ---------------- 主体选择 ----------------

    fun pickPrimary(a: SceneAnalysis): Subject? {
        if (a.subjects.isEmpty()) return null
        // 面积 × 置信度 × 中心偏好，人物优先
        return a.subjects.maxByOrNull { s ->
            val center = 1f - 0.6f * hypot(s.box.cx - 0.5f, s.box.cy - 0.5f)
            val kindW = when (s.kind) { SubjectKind.PERSON -> 1.5f; SubjectKind.PET -> 1.3f; SubjectKind.SALIENT -> 0.6f; else -> 1f }
            kotlin.math.sqrt(s.box.area) * s.score * center * kindW
        }
    }

    private fun anchorOf(p: Subject, group: List<Subject>): Pair<Float, Float> {
        if (group.size > 1) {
            val u = group.map { it.box }.reduce { x, y -> x.union(y) }
            return u.cx to u.cy
        }
        // 人像以眼睛 / 面部为锚点，其他以框中心为锚点
        p.face?.let { return it.cx to it.cy }
        return p.box.cx to p.box.cy
    }

    private fun strategy(scene: SceneType, p: Subject): Strategy {
        val thirds = listOf(
            (1f / 3 to 0.5f) to "三分法（左）", (2f / 3 to 0.5f) to "三分法（右）",
        )
        // sizeTol 为对数尺度容差：ln(实际/理想) 的标准差
        return when (scene) {
            // 全身像锚点是面部：面部纵向 0.14 ≈ 头顶留白 8% + 头部高度，与留白规则一致
            SceneType.PORTRAIT_FULL -> Strategy(
                listOf((0.5f to 0.14f) to "居中全身", (1f / 3 to 0.14f) to "三分法全身（左）", (2f / 3 to 0.14f) to "三分法全身（右）"),
                sizeTarget = 0.72f, sizeTol = 0.2f, requireFull = true)
            SceneType.PORTRAIT_HALF -> Strategy(
                listOf((0.5f to 1f / 3) to "居中半身", (1f / 3 to 1f / 3) to "三分法人像（左）", (2f / 3 to 1f / 3) to "三分法人像（右）"),
                sizeTarget = 0.75f, sizeTol = 0.3f, requireFull = false)
            SceneType.GROUP -> Strategy(listOf((0.5f to 0.5f) to "居中合影", (0.5f to 0.45f) to "合影略高"),
                sizeTarget = 0.6f, sizeTol = 0.3f, requireFull = true)
            SceneType.FOOD -> Strategy(listOf((0.5f to 0.5f) to "居中美食") + thirds,
                sizeTarget = 0.6f, sizeTol = 0.5f, requireFull = false)
            SceneType.CAR, SceneType.PET -> Strategy(thirds + listOf((0.5f to 0.55f) to "居中"),
                sizeTarget = 0.5f, sizeTol = 0.4f, requireFull = true)
            else -> Strategy(thirds + listOf((0.5f to 0.5f) to "居中", (1f / 3 to 2f / 3) to "三分法（左下）", (2f / 3 to 2f / 3) to "三分法（右下）"),
                sizeTarget = 0.4f, sizeTol = 0.45f, requireFull = true)
        }
    }

    // ---------------- 打分 ----------------

    private fun score(r: NRect, a: SceneAnalysis, p: Subject, group: List<Subject>, s: Strategy, rule: String): Candidate {
        val parts = LinkedHashMap<String, Float>()
        val reasons = ArrayList<String>()
        val (ax, ay) = anchorOf(p, group)
        val rx = (ax - r.l) / r.w
        val ry = (ay - r.t) / r.h

        // 1. 主体锚点与策略锚点的距离（取最近锚点）
        val nearest = s.anchors.minBy { hypot(rx - it.first.first, ry - it.first.second) }
        val d = hypot(rx - nearest.first.first, ry - nearest.first.second)
        parts["placement"] = gauss(d, 0.12f)
        // 网格候选没有预设规则名：按主体实际落在的锚点命名；离所有锚点都远时称为“均衡留白”
        val ruleName = if (rule != GRID) rule else if (parts["placement"]!! > 0.5f) nearest.second else "均衡留白"

        // 2. 主体大小
        val box = if (group.size > 1) group.map { it.box }.reduce { x, y -> x.union(y) } else p.box
        val size = if (p.kind == SubjectKind.PERSON) box.h / r.h else kotlin.math.sqrt(box.area / r.area)
        // 对数尺度：小一半和大一倍同样糟糕；“视觉重心”伪主体没有真实大小
        val sizeScore = if (p.kind == SubjectKind.SALIENT) 1f else gauss(ln(size.coerceAtLeast(1e-3f) / s.sizeTarget), s.sizeTol)
        parts["size"] = sizeScore

        // 2b. 贴边：主体与取景边缘至少留出 5% 的空隙（人像顶部由头顶留白单独负责）
        if (p.kind != SubjectKind.SALIENT && box.w / r.w < 0.85f) {
            val gaps = arrayListOf((box.l - r.l) / r.w, (r.r - box.r) / r.w)
            if (s.requireFull) gaps += (r.b - box.b) / r.h
            if (p.kind != SubjectKind.PERSON) gaps += (box.t - r.t) / r.h
            parts["margin"] = (gaps.min() / 0.05f).coerceIn(0f, 1f)
        }

        // 3. 主体完整性 / 边缘裁切
        var integrity = 1f
        for (g in group) {
            val inside = intersectFrac(g.box, r)
            if (s.requireFull) integrity *= if (inside > 0.97f) 1f else (inside * inside * 0.5f)
            else if (g.face != null && !r.contains(g.face, 0.005f)) integrity *= 0.05f
        }
        parts["integrity"] = integrity

        // 4. 人像：头顶空间 + 关节处截断
        if (p.kind == SubjectKind.PERSON) {
            val head = (box.t - r.t) / r.h
            parts["headroom"] = if (head < 0f) 0.2f else gauss(head - 0.08f, 0.07f)
            parts["joints"] = jointPenalty(p, r)
        }

        // 5. 地平线位置（风景）
        a.horizonY?.let { hy ->
            val y = (hy - r.t) / r.h
            if (y in 0.05f..0.95f && (a.scene == SceneType.LANDSCAPE || a.scene == SceneType.ARCHITECTURE)) {
                val dh = min(abs(y - 1f / 3), abs(y - 2f / 3))
                parts["horizon"] = gauss(dh, 0.08f).coerceAtLeast(gauss(abs(y - 0.5f), 0.03f) * 0.7f)
            }
        }

        // 6. 视觉平衡：显著性重心不应挤在边缘
        val (sx, sy) = a.saliencyCenter
        val srx = (sx - r.l) / r.w; val sry = (sy - r.t) / r.h
        parts["balance"] = 1f - (max(abs(srx - 0.5f), abs(sry - 0.5f)) - 0.3f).coerceAtLeast(0f) * 2.5f

        // 代价：画外未知内容、变焦画质损失
        val off = offFrame(r)
        val zoom = 1f / r.w
        val cost = off * 0.6f + (zoom - 1f).coerceAtLeast(0f) * 0.02f

        // 大小是主缺陷，作为乘法因子；其余规则加权平均
        val w = mapOf("placement" to 0.30f, "integrity" to 0.20f, "headroom" to 0.10f, "joints" to 0.08f,
            "horizon" to 0.10f, "balance" to 0.07f, "margin" to 0.12f)
        var sum = 0f; var wsum = 0f
        for ((k, v) in parts) { val wk = w[k] ?: 0f; sum += wk * v.coerceIn(0f, 1f); wsum += wk }
        val sizeF = if (p.kind == SubjectKind.SALIENT) 1f else 0.55f + 0.45f * sizeScore
        val total = (sum / wsum) * (0.3f + 0.7f * integrity) * sizeF - cost

        if ((parts["placement"] ?: 0f) > 0.7f) reasons += ruleName
        if ((parts["size"] ?: 0f) > 0.7f) reasons += "主体大小合适"
        if ((parts["headroom"] ?: 1f) > 0.7f && p.kind == SubjectKind.PERSON) reasons += "头顶留白适中"
        if ((parts["horizon"] ?: 0f) > 0.7f) reasons += "地平线位于三分线"
        return Candidate(r, total, ruleName, reasons, parts)
    }

    /** 人像关节截断惩罚：画面边缘不应正好穿过手腕、膝盖、脚踝。 */
    private fun jointPenalty(p: Subject, r: NRect): Float {
        val kp = p.keypoints ?: return 1f
        val joints = listOf(15, 16, 25, 26, 27, 28).mapNotNull { kp.getOrNull(it) } // 手腕、膝盖、脚踝
        var pen = 1f
        for ((x, y) in joints) {
            val ny = (y - r.t) / r.h; val nx = (x - r.l) / r.w
            if (abs(ny - 1f) < 0.035f || abs(ny) < 0.035f || abs(nx) < 0.025f || abs(nx - 1f) < 0.025f) pen *= 0.6f
        }
        return pen
    }

    /** 无明显主体：只基于地平线与显著性重心给出建议，置信度低时返回 null（保持安静）。 */
    private fun recommendNoSubject(a: SceneAnalysis): Recommendation? {
        val fake = salientSubject(a) ?: return null
        return recommend(a.copy(subjects = listOf(fake), scene = SceneType.LANDSCAPE))
    }

    companion object {
        /** 出框判断的浮点容差：贴边候选（r = 1.0000001）不应被当成出框丢弃。 */
        private const val EPS = 1e-4f
        /** 网格补充候选的内部标记，打分时会换成用户能看懂的规则名。 */
        private const val GRID = "网格候选"
        const val SALIENT_LABEL = "视觉重心"

        /** 无明显主体时的伪主体：以视觉重心为中心；没有可靠地平线时返回 null（保持安静）。 */
        fun salientSubject(a: SceneAnalysis): Subject? {
            if (a.horizonY == null) return null
            val (x, y) = a.saliencyCenter
            return Subject(SubjectKind.SALIENT, SALIENT_LABEL, NRect(x - 0.1f, y - 0.1f, x + 0.1f, y + 0.1f), 0.5f)
        }

        /**
         * 二次构图（裁切已拍好的照片）：候选不能超出原图；倍率更细，最高 2.5×（12MP 原图裁切后仍约 2MP）；
         * 由用户主动发起，适度的改进也值得给出，所以改进阈值低于实时引导（实时引导要避免频繁打扰）。
         */
        fun forReframe() = CompositionEngine(
            zoomLevels = listOf(1f, 1.15f, 1.3f, 1.5f, 1.75f, 2f, 2.5f), improveThreshold = 0.04f, maxOffFrame = 0f)

        fun gauss(d: Float, sigma: Float) = exp(-(d * d) / (2 * sigma * sigma)).toFloat()
        fun offFrame(r: NRect): Float = 1f - intersectFrac(r, NRect.FULL)
        /** a 落在 b 内的面积比例。 */
        fun intersectFrac(a: NRect, b: NRect): Float {
            val iw = (min(a.r, b.r) - max(a.l, b.l)).coerceAtLeast(0f)
            val ih = (min(a.b, b.b) - max(a.t, b.t)).coerceAtLeast(0f)
            return if (a.area <= 0f) 0f else iw * ih / a.area
        }
        fun near(x: NRect, y: NRect, tol: Float = 0.03f) =
            abs(x.l - y.l) < tol && abs(x.t - y.t) < tol && abs(x.r - y.r) < tol && abs(x.b - y.b) < tol
    }
}
