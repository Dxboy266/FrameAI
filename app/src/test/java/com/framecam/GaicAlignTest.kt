package com.framecam

import com.framecam.aesthetic.GaicAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 与 tools/models/gaic_convert.py 导出的测试数据（numpy 参考实现，已与原版 C++ 算子比对）逐值对照。 */
class GaicAlignTest {

    private val json = javaClass.classLoader!!.getResource("gaic_testvec.json")!!.readText()

    /** 测试数据是固定格式的扁平数字数组，直接按键截取，不依赖 JSON 库。 */
    private fun array(key: String): FloatArray {
        val start = json.indexOf("\"$key\":[")
        require(start >= 0) { "缺少 $key" }
        val from = start + key.length + 4
        return json.substring(from, json.indexOf(']', from)).split(',').map { it.trim().toFloat() }.toFloatArray()
    }

    @Test
    fun alignMatchesReference() {
        val shape = array("feat_shape").map { it.toInt() }
        assertEquals(GaicAlign.CHANNELS, shape[0])
        val g = GaicAlign.Grid(array("feat"), shape[1], shape[2])
        val boxes = array("boxes")
        val ref = array("aligned")
        val n = boxes.size / 4
        assertEquals(n * GaicAlign.FEAT_LEN, ref.size)
        val out = FloatArray(ref.size)
        for (k in 0 until n) GaicAlign.align(g, boxes.copyOfRange(k * 4, k * 4 + 4), out, k * GaicAlign.FEAT_LEN)
        var maxErr = 0f; var maxVal = 0f
        for (i in ref.indices) { maxErr = maxOf(maxErr, abs(out[i] - ref[i])); maxVal = maxOf(maxVal, abs(ref[i])) }
        assertTrue("最大误差 $maxErr（数值范围 $maxVal）", maxErr < 1e-4f * maxOf(1f, maxVal))
    }

    @Test
    fun boxCoveringWholeMapZeroesRod() {
        val g = GaicAlign.Grid(FloatArray(GaicAlign.CHANNELS * 22 * 16) { 1f }, 22, 16)
        val out = FloatArray(GaicAlign.FEAT_LEN)
        GaicAlign.align(g, floatArrayOf(0f, 0f, 256f, 352f), out, 0)
        val half = GaicAlign.FEAT_LEN / 2
        assertTrue("RoI 部分应为非零", (0 until half).any { out[it] != 0f })
        assertTrue("整图框的 RoD 部分应全为 0", (half until GaicAlign.FEAT_LEN).all { out[it] == 0f })
    }
}
