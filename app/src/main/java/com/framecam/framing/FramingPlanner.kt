package com.framecam.framing

import com.framecam.composition.CompositionEngine
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import kotlin.math.abs

/** 推荐取景：target 为当前画面内的归一化框（与画面同宽高比），gain 为比「保持现状」高出的美学分。 */
data class Plan(val target: NRect, val gain: Float, val rule: String) {
    val zoom get() = 1f / target.w
}

/** 一次规划的结果：plan 为空时 reason 是给用户看的原因；valid / total / bestGain 用于调参。 */
data class PlanResult(val plan: Plan?, val reason: String, val valid: Int, val total: Int, val bestGain: Float?)

/**
 * 「AI 自动调整焦段」：同画幅候选取景框 → 摄影硬规则过滤（主体完整、不切脸、不切关节）→ GAIC 美学打分。
 * GAIC 只学过保留一半以上画面的裁切，所以单次最多收紧到边长 72%（约 1.4×），更大的倍率靠多轮逐步收紧。
 * 边长 96% 以上超出训练分布（实测分数系统性偏低），因此候选与参照都止于 92%。
 */
class FramingPlanner(private val minGain: Float = 0.3f) {

    /** 「保持现状」的参照框：边长 92% 居中。 */
    val reference = NRect(0.04f, 0.04f, 0.96f, 0.96f)

    fun candidates(centeredOnly: Boolean): List<NRect> {
        val out = ArrayList<NRect>()
        for (s in SIZES) {
            if (centeredOnly) { val m = (1f - s) / 2f; out += NRect(m, m, m + s, m + s); continue }
            for (j in 0 until GRID) for (i in 0 until GRID) {
                val l = (1f - s) * i / (GRID - 1); val t = (1f - s) * j / (GRID - 1)
                out += NRect(l, t, l + s, t + s)
            }
        }
        return out
    }

    /** score：给一组框打分（最后一个是参照框）；primary 为空时只调焦段，不改变取景中心。 */
    fun plan(a: SceneAnalysis, primary: Subject?, score: (List<NRect>) -> FloatArray): Plan? = evaluate(a, primary, score).plan

    fun evaluate(a: SceneAnalysis, primary: Subject?, score: (List<NRect>) -> FloatArray): PlanResult {
        val group = groupOf(a, primary)
        val all = candidates(primary == null)
        val cands = all.filter { primary == null || valid(it, primary, group, a.scene) }
        if (cands.isEmpty()) return PlanResult(null, NO_ROOM, 0, all.size, null)
        val s = score(cands + reference)
        require(s.size == cands.size + 1) { "打分数量不符：${s.size} / ${cands.size + 1}" }
        var bi = 0
        for (i in cands.indices) if (s[i] > s[bi]) bi = i
        val gain = s[bi] - s.last()
        if (gain < minGain) return PlanResult(null, GOOD, cands.size, all.size, gain)
        return PlanResult(Plan(cands[bi], gain, ruleName(cands[bi], primary, a.scene)), "", cands.size, all.size, gain)
    }

    private fun groupOf(a: SceneAnalysis, p: Subject?): List<Subject> = when {
        p == null -> emptyList()
        a.scene == SceneType.GROUP -> a.subjects.filter { it.kind == SubjectKind.PERSON }.ifEmpty { listOf(p) }
        p.kind == SubjectKind.PET -> a.subjects.filter { it.kind == SubjectKind.PET && it.box.area >= p.box.area * 0.25f }.ifEmpty { listOf(p) }
        else -> listOf(p)
    }

    private fun valid(c: NRect, p: Subject, group: List<Subject>, scene: SceneType): Boolean {
        val needFull = scene in FULL_SCENES || p.kind == SubjectKind.PET || p.kind == SubjectKind.CAR
        for (g in group) {
            val b = g.box.clamp()
            if (needFull) {
                // 只保护当前画面里完整可见的边；已被画面切掉的边允许继续收紧（例如铺满画面的键盘、书）
                if (b.l > EDGE && c.l > b.l + TOL) return false
                if (b.t > EDGE && c.t > b.t + TOL) return false
                if (b.r < 1f - EDGE && c.r < b.r - TOL) return false
                if (b.b < 1f - EDGE && c.b < b.b - TOL) return false
            }
            // 主体可见部分至少保留 60%
            if (CompositionEngine.intersectFrac(b, c) < 0.6f) return false
            // 不切脸，头顶至少留出 1/4 脸高
            g.face?.let { f -> if (!c.contains(f, 0.005f) || f.t - c.t < f.h * 0.25f) return false }
            // 取景下边不压在手腕、膝盖、脚踝上
            g.keypoints?.let { kp ->
                for (k in JOINTS) kp.getOrNull(k)?.let { (x, y) -> if (x in c.l..c.r && abs(y - c.b) < 0.03f) return false }
            }
        }
        return true
    }

    private fun ruleName(c: NRect, p: Subject?, scene: SceneType): String {
        if (p == null) return "收紧取景 · ${scene.zh}"
        val ax = ((p.face?.cx ?: p.box.cx) - c.l) / c.w
        val pos = when { ax < 0.42f -> "左三分法"; ax > 0.58f -> "右三分法"; else -> "居中构图" }
        val kind = when (scene) {
            SceneType.PORTRAIT_FULL -> "全身构图"; SceneType.PORTRAIT_HALF -> "半身人像"; SceneType.GROUP -> "合影"
            else -> scene.zh
        }
        return "$pos · $kind"
    }

    companion object {
        const val GOOD = "当前构图已经不错，可以直接拍"
        const val NO_ROOM = "主体已经占满画面，后退一点再试"
        /** 主体边离画面边缘小于 EDGE 视为「已被画面切掉」；TOL 为允许的轻微切边。 */
        private const val EDGE = 0.02f
        private const val TOL = 0.01f
        val SIZES = floatArrayOf(0.72f, 0.76f, 0.80f, 0.84f, 0.88f, 0.92f)
        const val GRID = 5
        private val FULL_SCENES = setOf(SceneType.PORTRAIT_FULL, SceneType.GROUP, SceneType.PET, SceneType.CAR, SceneType.OBJECT)
        private val JOINTS = intArrayOf(15, 16, 25, 26, 27, 28)
    }
}
