package com.framecam

import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import com.framecam.guidance.Action
import com.framecam.guidance.AssistState
import com.framecam.guidance.GuidanceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceEngineTest {

    private var now = 0L
    private fun frame(box: NRect) = SceneAnalysis(512, 384,
        listOf(Subject(SubjectKind.PERSON, "person", box, 0.9f, face = NRect(box.cx - 0.03f, box.t + 0.01f, box.cx + 0.03f, box.t + 0.1f))),
        SceneType.PORTRAIT_FULL, 0f, null, box.cx to box.cy, 0.2f, 0.5f, 0)

    @Test fun jitter_doesNotFlipAction() {
        val g = GuidanceEngine(clock = { now })
        val base = NRect(0.78f, 0.06f, 0.95f, 0.80f)
        val actions = ArrayList<Action>()
        repeat(40) { i ->
            now += 80
            val j = if (i % 2 == 0) 0.006f else -0.006f
            actions += g.update(frame(NRect(base.l + j, base.t, base.r + j, base.b))).action
        }
        val switches = actions.drop(2).zipWithNext().count { (a, b) -> a != b }
        assertTrue("手持抖动时动作不应来回切换（切换 $switches 次）", switches <= 1)
    }

    @Test fun followingGuidance_reachesAligned() {
        val g = GuidanceEngine(clock = { now })
        var box = NRect(0.78f, 0.06f, 0.95f, 0.80f)
        var last = g.update(frame(box))
        repeat(120) {
            now += 80
            // 模拟用户按提示转动镜头：画面内容朝相反方向移动
            val dx = when (last.action) { Action.PAN_RIGHT -> -0.01f; Action.PAN_LEFT -> 0.01f; else -> 0f }
            val dy = when (last.action) { Action.TILT_UP -> 0.01f; Action.TILT_DOWN -> -0.01f; else -> 0f }
            box = NRect(box.l + dx, box.t + dy, box.r + dx, box.b + dy)
            last = g.update(frame(box))
            if (last.state == AssistState.ALIGNED) return
        }
        throw AssertionError("按提示移动后应最终对齐，最后状态 ${last.state} / ${last.action}")
    }

    @Test fun shortLoss_keepsLock_longLoss_resets() {
        val g = GuidanceEngine(clock = { now })
        g.update(frame(NRect(0.78f, 0.06f, 0.95f, 0.80f)))
        val empty = SceneAnalysis(512, 384, emptyList(), SceneType.UNKNOWN, null, null, 0.5f to 0.5f, 0.2f, 0.5f, 0)
        now += 500; val lost = g.update(empty)
        assertTrue("短暂丢失应保持锁定", g.state != AssistState.SCENE_CHANGED)
        assertTrue("短暂丢失时推荐框和场景信息应保留，避免界面闪烁", lost.target != null && lost.scene != null)
        now += 1600; g.update(empty)
        assertEquals(AssistState.SCENE_CHANGED, g.state)
    }

    @Test fun noSubjectLandscape_guidesWithoutCrash() {
        // 回归：只有地平线、没有检测主体时，曾因“视觉重心”伪主体不在检测结果里而空指针
        val g = GuidanceEngine(clock = { now })
        val f = SceneAnalysis(512, 384, emptyList(), SceneType.LANDSCAPE, 0f, 0.62f, 0.9f to 0.5f, 0.2f, 0.5f, 0)
        var last = g.update(f)
        repeat(30) { now += 80; last = g.update(f) }
        assertTrue("无主体风景也应给出推荐框，实际 ${last.state}/${last.action}", last.target != null)
        assertTrue("静止画面不应丢失锁定，实际 ${g.state}", g.state != AssistState.SCENE_CHANGED && g.state != AssistState.READY)
    }
}
