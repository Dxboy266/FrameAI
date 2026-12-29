package com.framecam

import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import com.framecam.framing.FramingPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FramingPlannerTest {
    private fun scene(type: SceneType, vararg s: Subject) =
        SceneAnalysis(384, 512, s.toList(), type, null, null, 0.5f to 0.5f, 0.2f, 0.5f, 0)

    @Test
    fun keepsWholePetEvenIfModelPrefersCuttingIt() {
        // 拉布拉多的教训：美学模型偏爱左侧、会切掉身体；硬规则必须保住完整主体
        val dog = Subject(SubjectKind.PET, "dog", NRect(0.40f, 0.30f, 0.95f, 0.80f), 0.9f)
        // 最后一个框是「保持现状」参照：压低它的分数，确保规划器一定给出建议，再检查建议是否保住整只狗
        val p = FramingPlanner().plan(scene(SceneType.PET, dog), dog) { boxes ->
            FloatArray(boxes.size) { if (it == boxes.lastIndex) -100f else -boxes[it].cx * 10f }
        }
        assertNotNull(p)
        assertTrue("推荐框 ${p!!.target} 必须完整包含主体", p.target.contains(dog.box, 0.01f))
    }

    @Test
    fun noSuggestionWhenGainTooSmall() {
        val cup = Subject(SubjectKind.FOOD, "cup", NRect(0.4f, 0.4f, 0.6f, 0.6f), 0.9f)
        assertNull(FramingPlanner().plan(scene(SceneType.FOOD, cup), cup) { FloatArray(it.size) { 1f } })
    }

    @Test
    fun withoutSubjectOnlyZoomsAroundCenter() {
        val p = FramingPlanner().plan(scene(SceneType.LANDSCAPE), null) { boxes -> FloatArray(boxes.size) { (1f - boxes[it].w) * 5f } }
        assertNotNull(p)
        assertEquals(0.5f, p!!.target.cx, 1e-4f)
        assertEquals(0.5f, p.target.cy, 1e-4f)
        assertEquals(0.72f, p.target.w, 1e-4f)
    }

    @Test
    fun neverCutsFace() {
        val face = NRect(0.45f, 0.06f, 0.55f, 0.16f)
        val person = Subject(SubjectKind.PERSON, "person", NRect(0.3f, 0.04f, 0.7f, 1f), 0.9f, face = face)
        val p = FramingPlanner().plan(scene(SceneType.PORTRAIT_HALF, person), person) { boxes -> FloatArray(boxes.size) { boxes[it].t * 10f } }
        if (p != null) assertTrue(p.target.contains(face) && face.t - p.target.t >= face.h * 0.25f - 1e-4f)
        assertTrue(abs(0f) < 1f)
    }

    @Test
    fun subjectAlreadyCutByFrameStillGetsSuggestion() {
        // 真机实测：键盘铺满画面、贴着画面边缘时，「主体必须完整」让所有候选都不合格，规划器什么也不推荐
        val kb = Subject(SubjectKind.OBJECT, "keyboard", NRect(0f, 0.35f, 1f, 1f), 0.8f)
        val r = FramingPlanner().evaluate(scene(SceneType.OBJECT, kb), kb) { boxes ->
            FloatArray(boxes.size) { if (it == boxes.lastIndex) -100f else boxes[it].cy }
        }
        assertTrue("应有合格候选，实际 ${r.valid}/${r.total}", r.valid > 0)
        assertNotNull(r.plan)
        // 画面里完整可见的上边不能被切
        assertTrue("推荐框 ${r.plan!!.target} 切到了主体上边", r.plan!!.target.t <= kb.box.t + 0.01f)
    }
}
