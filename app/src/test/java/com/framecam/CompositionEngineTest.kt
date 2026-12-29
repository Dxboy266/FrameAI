package com.framecam

import com.framecam.composition.CompositionEngine
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositionEngineTest {

    private fun scene(subjects: List<Subject>, type: SceneType, horizonY: Float? = null) = SceneAnalysis(
        frameW = 512, frameH = 384, subjects = subjects, scene = type, horizonDeg = 0f, horizonY = horizonY,
        saliencyCenter = subjects.firstOrNull()?.let { it.box.cx to it.box.cy } ?: (0.5f to 0.5f),
        clutter = 0.2f, brightness = 0.5f, inferenceMs = 0,
    )

    private fun person(box: NRect) = Subject(SubjectKind.PERSON, "person", box, 0.9f,
        face = NRect(box.cx - box.w * 0.2f, box.t + 0.01f, box.cx + box.w * 0.2f, box.t + box.h * 0.15f))

    @Test fun fullBodyAtEdge_recommendsMovingTowardSubject() {
        // 人物贴在右边缘，且头顶几乎没有空间
        val p = person(NRect(0.80f, 0.05f, 0.97f, 0.80f))
        val rec = CompositionEngine().recommend(scene(listOf(p), SceneType.PORTRAIT_FULL))
        assertNotNull(rec); rec!!
        assertFalse("贴边人物不应被判为构图良好", rec.alreadyGood)
        assertTrue("推荐框中心应向右移动", rec.best.target.cx > 0.5f)
        assertTrue("推荐框必须完整包含人物", CompositionEngine.intersectFrac(p.box, rec.best.target) > 0.97f)
    }

    @Test fun wellComposedPortrait_isLeftAlone() {
        // 人物位于三分线、大小合适、头顶留白合适
        val p = person(NRect(0.25f, 0.10f, 0.42f, 0.84f))
        val rec = CompositionEngine().recommend(scene(listOf(p), SceneType.PORTRAIT_FULL))
        assertNotNull(rec)
        assertTrue("已经良好的构图不应给出调整", rec!!.alreadyGood)
    }

    @Test fun differentScenes_produceDifferentRules() {
        val box = NRect(0.40f, 0.40f, 0.60f, 0.60f)
        val food = CompositionEngine().recommend(scene(listOf(Subject(SubjectKind.FOOD, "pizza", box, 0.9f)), SceneType.FOOD))!!
        val car = CompositionEngine().recommend(scene(listOf(Subject(SubjectKind.CAR, "car", box, 0.9f)), SceneType.CAR))!!
        assertTrue("不同场景应选用不同的构图规则：${food.best.rule} / ${car.best.rule}",
            food.best.rule != car.best.rule || food.best.target != car.best.target)
    }

    @Test fun smallFood_suggestsZoom() {
        val f = Subject(SubjectKind.FOOD, "cake", NRect(0.45f, 0.45f, 0.55f, 0.55f), 0.9f)
        val rec = CompositionEngine().recommend(scene(listOf(f), SceneType.FOOD))!!
        assertTrue("主体过小时应建议放大，实际 ${rec.best.zoom}", rec.best.zoom > 1.2f)
    }

    @Test fun groupPhoto_keepsEveryone() {
        val a = person(NRect(0.05f, 0.30f, 0.20f, 0.90f))
        val b = person(NRect(0.25f, 0.30f, 0.40f, 0.90f))
        val c = person(NRect(0.45f, 0.30f, 0.60f, 0.90f))
        val rec = CompositionEngine().recommend(scene(listOf(a, b, c), SceneType.GROUP))!!
        for (p in listOf(a, b, c)) assertTrue("合影不能丢失人物", CompositionEngine.intersectFrac(p.box, rec.best.target) > 0.9f)
    }

    @Test fun noSubjectNoHorizon_staysQuiet() {
        assertNull(CompositionEngine().recommend(scene(emptyList(), SceneType.UNKNOWN, horizonY = null)))
    }

    @Test fun landscape_horizonMovedOffCenter() {
        val rec = CompositionEngine().recommend(scene(emptyList(), SceneType.LANDSCAPE, horizonY = 0.5f))
        assertNotNull(rec)
        val t = rec!!.best.target
        val y = (0.5f - t.t) / t.h
        assertTrue("地平线应靠近三分线或保持居中对称，实际 $y", y < 0.42f || y > 0.58f || rec.alreadyGood)
    }

    @Test fun multiplePets_keepEveryone() {
        val pets = listOf(NRect(0.05f, 0.55f, 0.32f, 0.98f), NRect(0.30f, 0.30f, 0.52f, 0.98f),
            NRect(0.50f, 0.22f, 0.75f, 0.98f), NRect(0.72f, 0.55f, 0.95f, 0.98f))
            .mapIndexed { i, b -> Subject(SubjectKind.PET, if (i % 2 == 0) "cat" else "dog", b, 0.8f) }
        for (e in listOf(CompositionEngine(), CompositionEngine.forReframe())) {
            val rec = e.recommend(scene(pets, SceneType.PET))!!
            for (p in pets) assertTrue("多只宠物不能被裁掉一半：${p.box}", CompositionEngine.intersectFrac(p.box, rec.best.target) > 0.9f)
        }
    }

    @Test fun ruleNames_areHumanReadable() {
        val scenes = listOf(
            scene(listOf(person(NRect(0.80f, 0.05f, 0.97f, 0.80f))), SceneType.PORTRAIT_FULL),
            scene(listOf(Subject(SubjectKind.CAR, "car", NRect(0.02f, 0.45f, 0.40f, 0.75f), 0.9f)), SceneType.CAR),
            scene(listOf(Subject(SubjectKind.FOOD, "cake", NRect(0.45f, 0.45f, 0.55f, 0.55f), 0.9f)), SceneType.FOOD),
            scene(emptyList(), SceneType.LANDSCAPE, horizonY = 0.5f),
        )
        for (s in scenes) for (e in listOf(CompositionEngine(), CompositionEngine.forReframe())) {
            val rec = e.recommend(s) ?: continue
            (listOf(rec.best, rec.top) + rec.alternatives).forEach {
                assertFalse("规则名不应是内部标记：${it.rule}", it.rule.contains("网格"))
            }
        }
    }
}
