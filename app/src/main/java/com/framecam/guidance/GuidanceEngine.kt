package com.framecam.guidance

import com.framecam.composition.CompositionEngine
import com.framecam.composition.Recommendation
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.Subject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

enum class AssistState { IDLE, READY, ANALYZING, RECOMMENDED, TARGET_LOCKED, GUIDING, ALIGNED, SCENE_CHANGED, PAUSED, ERROR }

enum class Action { NONE, ROTATE_CW, ROTATE_CCW, PAN_LEFT, PAN_RIGHT, TILT_UP, TILT_DOWN, ZOOM_IN, STEP_BACK, GOOD, SHOOT }

/** 每帧输出给悬浮层的引导信息（全部为当前画面的归一化坐标）。 */
data class GuidanceFrame(
    val state: AssistState,
    val action: Action,
    val text: String,
    val target: NRect?,          // 推荐取景框（在当前画面中的位置）
    val subject: NRect?,         // 正在跟踪的主体
    val progress: Float,         // 0..1 接近目标的程度
    val zoomSuggest: Float?,     // 建议倍率
    val rule: String?,
    val scene: String?,
    val haptic: Boolean = false, // 本帧是否触发一次轻震动
)

/**
 * 推荐锁定 + 主体相对坐标跟踪：
 * 目标框表示为「主体锚点 + 主体尺度 × 相对框」，因此用户平移镜头或使用原生变焦时，
 * 目标框会跟随画面内容一起移动 / 缩放，不需要重新构图。
 */
class GuidanceEngine(
    private val engine: CompositionEngine = CompositionEngine(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    var state = AssistState.READY; private set
    /** 当前镜头倍率（App 内相机已知；原生相机未知时为 1）。用于把“还需放大多少”换算成绝对倍率。 */
    @Volatile var zoomBase = 1f
    private var lockedRec: Recommendation? = null
    private var rel: NRect? = null              // 目标框相对主体的表示
    private var track: NRect? = null            // 平滑后的主体框
    private var trackKind: String? = null
    private var lostSince = 0L
    private var alignedSince = 0L
    private var hapticDone = false
    private var lastAction = Action.NONE
    private var lastActionAt = 0L
    private var goodSince = 0L
    private var lastRecheck = 0L

    fun reset() { state = AssistState.READY; lockedRec = null; rel = null; track = null; trackKind = null; hapticDone = false; lastAction = Action.NONE }
    fun pause() { state = AssistState.PAUSED }
    fun resume() { if (state == AssistState.PAUSED) reset() }
    fun refresh() = reset()

    fun update(a: SceneAnalysis): GuidanceFrame {
        if (state == AssistState.PAUSED) return frame(Action.NONE, "已暂停")
        val now = clock()
        var subj = associate(a)

        // 目标丢失：短暂丢失保持锁定，超过 1.5 秒重新分析
        if (lockedRec != null && subj == null) {
            if (lostSince == 0L) lostSince = now
            if (now - lostSince > 1500) { state = AssistState.SCENE_CHANGED; lockedRec = null; rel = null; track = null; trackKind = null }
            // 短暂丢失：推荐框和场景信息一起保留，界面不闪烁
            val r = lockedRec
            return frame(Action.NONE, if (r == null) "画面变化，重新分析…" else "", target = currentTarget(),
                rule = r?.best?.rule, scene = r?.scene?.zh)
        }
        lostSince = 0L

        if (lockedRec == null) {
            state = AssistState.ANALYZING
            val rec = engine.recommend(a)
            if (rec == null) { state = AssistState.READY; return frame(Action.NONE, "") }
            val p = rec.primary ?: return frame(Action.NONE, "")
            // 当前帧的主体就是刚锁定的主体（无主体场景时是“视觉重心”伪主体，它不在检测结果里）
            track = p.box; trackKind = p.label; subj = p
            if (rec.alreadyGood) {
                if (goodSince == 0L) goodSince = now
                state = AssistState.ALIGNED
                return frame(Action.GOOD, "构图不错，可以拍摄", subject = p.box, scene = rec.scene.zh, progress = 1f)
            }
            goodSince = 0L
            lockedRec = rec; rel = toRel(rec.best.target, p.box)
            state = AssistState.TARGET_LOCKED; alignedSince = 0L; hapticDone = false; lastRecheck = now
        }

        // 平滑跟踪主体（自适应 EMA：移动快时跟得快，静止时抑制抖动）
        val s = subj ?: return frame(Action.NONE, "", target = currentTarget())
        val prev = track!!
        val move = abs(s.box.cx - prev.cx) + abs(s.box.cy - prev.cy)
        val alpha = (0.25f + move * 6f).coerceIn(0.25f, 0.85f)
        track = prev.lerp(s.box, alpha)

        val target = currentTarget()!!
        val rec = lockedRec!!

        // 低频复核：锁定目标明显不再合理时才切换（滞回 0.15）
        if (now - lastRecheck > 2500 && state != AssistState.ALIGNED) {
            lastRecheck = now
            engine.recommend(a)?.let { fresh ->
                val curScore = fresh.alternatives.plus(fresh.best).maxOfOrNull { if (it.target.iou(target) > 0.7f) it.score else -1f } ?: -1f
                if (fresh.alreadyGood) { lockedRec = null; return update(a) }
                if (fresh.best.score - curScore > 0.15f && fresh.best.target.iou(target) < 0.5f) {
                    // 新方案可能换了主体：跟踪对象一起切换，目标框才能按新主体表示
                    fresh.primary?.let { track = it.box; trackKind = it.label }
                    lockedRec = fresh; rel = toRel(fresh.best.target, track!!)
                }
            }
        }
        return guide(target, rec, a, now)
    }

    private fun guide(t: NRect, rec: Recommendation, a: SceneAnalysis, now: Long): GuidanceFrame {
        val dx = t.cx - 0.5f
        val dy = t.cy - 0.5f
        val zoomNeed = 1f / t.w
        val err = max(abs(dx), abs(dy)) + abs(zoomNeed - 1f) * 0.5f
        val progress = (1f - err / 0.35f).coerceIn(0f, 1f)
        val tilt = a.horizonDeg

        // 滞回：当前正在执行的动作用更小的阈值释放，避免来回切换
        fun th(act: Action, enter: Float) = if (lastAction == act) enter * 0.55f else enter

        val action = when {
            tilt != null && abs(tilt) > th(if (tilt > 0) Action.ROTATE_CW else Action.ROTATE_CCW, 2.5f) ->
                if (tilt > 0) Action.ROTATE_CW else Action.ROTATE_CCW
            abs(dx) >= abs(dy) && abs(dx) > th(if (dx > 0) Action.PAN_RIGHT else Action.PAN_LEFT, 0.045f) ->
                if (dx > 0) Action.PAN_RIGHT else Action.PAN_LEFT
            abs(dy) > th(if (dy < 0) Action.TILT_UP else Action.TILT_DOWN, 0.045f) ->
                if (dy < 0) Action.TILT_UP else Action.TILT_DOWN
            zoomNeed > 1f + th(Action.ZOOM_IN, 0.12f) -> Action.ZOOM_IN
            else -> Action.SHOOT
        }
        // 动作最短保持 400ms，防止抖动造成提示闪烁
        val stable = if (action != lastAction && now - lastActionAt < 400 && lastAction != Action.NONE) lastAction else action
        if (stable != lastAction) { lastAction = stable; lastActionAt = now }

        var haptic = false
        if (stable == Action.SHOOT) {
            if (alignedSince == 0L) alignedSince = now
            if (now - alignedSince > 500) {
                state = AssistState.ALIGNED
                if (!hapticDone) { hapticDone = true; haptic = true }
            }
        } else { alignedSince = 0L; state = AssistState.GUIDING; if (progress < 0.6f) hapticDone = false }

        val z = nearestZoom(zoomNeed * zoomBase)
        val text = when (stable) {
            Action.ROTATE_CW -> "向右旋转手机，摆正水平线"
            Action.ROTATE_CCW -> "向左旋转手机，摆正水平线"
            Action.PAN_RIGHT -> if (abs(dx) > 0.15f) "镜头向右" else "镜头向右一点"
            Action.PAN_LEFT -> if (abs(dx) > 0.15f) "镜头向左" else "镜头向左一点"
            Action.TILT_UP -> "镜头稍微抬高"
            Action.TILT_DOWN -> "镜头稍微降低"
            Action.ZOOM_IN -> "放大到 ${fmt(z)}× 或靠近一点"
            Action.SHOOT -> if (state == AssistState.ALIGNED) "可以拍摄了" else "保持住"
            else -> ""
        }
        return frame(stable, text, target = t, subject = track, progress = progress,
            zoom = if (zoomNeed > 1.12f) z else null, rule = rec.best.rule, scene = rec.scene.zh, haptic = haptic)
    }

    // ---------------- 跟踪辅助 ----------------

    /** 在新检测结果中找到与锁定主体对应的目标（IoU + 类别 + 距离）。 */
    private fun associate(a: SceneAnalysis): Subject? {
        val t = track ?: return engine.pickPrimary(a)
        // 无主体场景（地平线 + 视觉重心）：每帧按视觉重心重新构造伪主体
        if (trackKind == CompositionEngine.SALIENT_LABEL) return CompositionEngine.salientSubject(a)
        return a.subjects.filter { trackKind == null || it.label == trackKind }
            .maxByOrNull { it.box.iou(t) * 2f - (abs(it.box.cx - t.cx) + abs(it.box.cy - t.cy)) }
            ?.takeIf { it.box.iou(t) > 0.15f || (abs(it.box.cx - t.cx) + abs(it.box.cy - t.cy)) < 0.2f }
    }

    private fun scaleOf(b: NRect) = sqrt(b.area).coerceAtLeast(1e-3f)
    private fun toRel(target: NRect, s: NRect): NRect {
        val k = scaleOf(s)
        return NRect((target.l - s.cx) / k, (target.t - s.cy) / k, (target.r - s.cx) / k, (target.b - s.cy) / k)
    }
    private fun currentTarget(): NRect? {
        val r = rel ?: return null; val s = track ?: return null; val k = scaleOf(s)
        return NRect(s.cx + r.l * k, s.cy + r.t * k, s.cx + r.r * k, s.cy + r.b * k)
    }

    private fun nearestZoom(z: Float): Float = listOf(1f, 1.5f, 2f, 3f, 4f, 6f).minByOrNull { abs(it - z) }!!
    private fun fmt(z: Float) = Steps.fmtZoom(z)

    private fun frame(action: Action, text: String, target: NRect? = null, subject: NRect? = null, progress: Float = 0f,
                      zoom: Float? = null, rule: String? = null, scene: String? = null, haptic: Boolean = false) =
        GuidanceFrame(state, action, text, target, subject, progress, zoom, rule, scene, haptic)

    @Suppress("unused") private val keepImport = CompositionEngine::class
}
