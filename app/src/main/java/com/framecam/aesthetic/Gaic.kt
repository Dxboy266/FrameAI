package com.framecam.aesthetic

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.framecam.core.NRect
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.floor

/**
 * GAIC 的 RoIAlignAvg / RoDAlignAvg（tools/models/gaic_convert.py 中 numpy 参考实现的移植）。
 * 原版 C++ / CUDA 实现的怪癖全部保留，否则预训练权重的打分会失真：
 * - RoI：框宽高按 终点-起点+1 计算；落在特征图外的采样点为 0；
 * - RoD：整张特征图上采样，步长 (H-1.001)/9；落在框内（含边界）的采样点为 0；
 * - 起始格最多取到 H-2 / W-2，底边附近是外推（插值比例可超过 1）；
 * - 先采 10×10，再 2×2 平均池化得到 9×9。
 * 特征为 CHW；输出每个框 1296 个值，按 通道（0-7 RoI，8-15 RoD）→ 行 → 列 排列。
 */
object GaicAlign {
    const val ALIGN = 9
    const val SAMPLES = ALIGN + 1
    const val CHANNELS = 8
    const val STRIDE = 16
    const val FEAT_LEN = 2 * CHANNELS * ALIGN * ALIGN
    private const val SCALE = 1f / STRIDE

    private fun bilinear(f: FloatArray, base: Int, h: Int, w: Int, y: Float, x: Float): Float {
        val hs = minOf(floor(y).toInt(), h - 2)
        val ws = minOf(floor(x).toInt(), w - 2)
        val hr = y - hs; val wr = x - ws
        val ul = base + hs * w + ws
        return f[ul] * (1 - hr) * (1 - wr) + f[ul + 1] * (1 - hr) * wr +
            f[ul + w] * hr * (1 - wr) + f[ul + w + 1] * hr * wr
    }

    private fun pool(tmp: FloatArray, out: FloatArray, off: Int, chOffset: Int) {
        for (c in 0 until CHANNELS) for (i in 0 until ALIGN) for (j in 0 until ALIGN) {
            val k = (c * SAMPLES + i) * SAMPLES + j
            out[off + ((chOffset + c) * ALIGN + i) * ALIGN + j] =
                (tmp[k] + tmp[k + SAMPLES] + tmp[k + 1] + tmp[k + SAMPLES + 1]) * 0.25f
        }
    }

    /** RoD 的整图采样网格（与框无关，每帧算一次）。 */
    class Grid(val feat: FloatArray, val h: Int, val w: Int) {
        val ys = FloatArray(SAMPLES) { (it * ((h - 1.001) / (SAMPLES - 1.0)).toFloat()) }
        val xs = FloatArray(SAMPLES) { (it * ((w - 1.001) / (SAMPLES - 1.0)).toFloat()) }
        val values = FloatArray(CHANNELS * SAMPLES * SAMPLES).also { v ->
            for (c in 0 until CHANNELS) for (p in 0 until SAMPLES) for (q in 0 until SAMPLES)
                v[(c * SAMPLES + p) * SAMPLES + q] = bilinear(feat, c * h * w, h, w, ys[p], xs[q])
        }
    }

    /** box = x1,y1,x2,y2，模型输入图像的像素坐标；结果写入 out[off until off + FEAT_LEN]。 */
    fun align(g: Grid, box: FloatArray, out: FloatArray, off: Int, tmp: FloatArray = FloatArray(CHANNELS * SAMPLES * SAMPLES)) {
        val sw = box[0] * SCALE; val sh = box[1] * SCALE; val ew = box[2] * SCALE; val eh = box[3] * SCALE
        // RoI
        val bh = (eh - sh + 1f).coerceAtLeast(0f) / (SAMPLES - 1f)
        val bw = (ew - sw + 1f).coerceAtLeast(0f) / (SAMPLES - 1f)
        tmp.fill(0f)
        for (p in 0 until SAMPLES) {
            val y = p * bh + sh
            for (q in 0 until SAMPLES) {
                val x = q * bw + sw
                if (y < 0f || y >= g.h || x < 0f || x >= g.w) continue
                for (c in 0 until CHANNELS) tmp[(c * SAMPLES + p) * SAMPLES + q] = bilinear(g.feat, c * g.h * g.w, g.h, g.w, y, x)
            }
        }
        pool(tmp, out, off, 0)
        // RoD
        System.arraycopy(g.values, 0, tmp, 0, tmp.size)
        for (p in 0 until SAMPLES) for (q in 0 until SAMPLES) {
            if (g.ys[p] in sh..eh && g.xs[q] in sw..ew) for (c in 0 until CHANNELS) tmp[(c * SAMPLES + p) * SAMPLES + q] = 0f
        }
        pool(tmp, out, off, CHANNELS)
    }
}

/**
 * GAIC 构图美学打分（Zeng et al., MIT）。主干与打分头是两个 TFLite 模型，对齐采样在 Kotlin 中完成。
 * 只在单个分析线程中调用。
 */
class GaicScorer(private val ctx: Context) : AutoCloseable {
    var delegate = ""; private set
    private val backbones = HashMap<Boolean, Interpreter>()  // key：是否竖拍
    private var head: Interpreter? = null
    private val gpus = ArrayList<GpuDelegate>()
    private var inBuf: ByteBuffer? = null
    private var outBuf: ByteBuffer? = null
    private var hIn: ByteBuffer? = null
    private var hOut: ByteBuffer? = null

    fun load(): Boolean = try {
        val parts = ArrayList<String>()
        backbones[true] = open("gaic_backbone_352x256.tflite", parts)
        backbones[false] = open("gaic_backbone_256x352.tflite", parts)
        head = open("gaic_head_n$HEAD_N.tflite", parts)
        delegate = parts.distinct().joinToString("/")
        true
    } catch (e: Throwable) {
        Log.e(TAG, "load", e); close(); false
    }

    /** 先 GPU，并空跑一次确认能推理（有的模型 GPU 能创建、推理却失败）；不行再用 CPU 4 线程。 */
    private fun open(asset: String, parts: MutableList<String>): Interpreter {
        val model = map(asset)
        try {
            val gpu = GpuDelegate()
            val it = Interpreter(model, Interpreter.Options().addDelegate(gpu))
            try {
                dryRun(it); gpus += gpu; parts += "GPU"; return it
            } catch (e: Throwable) {
                it.close(); gpu.close(); throw e
            }
        } catch (e: Throwable) {
            Log.w(TAG, "$asset GPU 不可用，改用 CPU：${e.message}")
        }
        return Interpreter(model, Interpreter.Options().setNumThreads(4)).also { dryRun(it); parts += "CPU" }
    }

    private fun dryRun(it: Interpreter) {
        val i = it.getInputTensor(0); val o = it.getOutputTensor(0)
        it.run(buffer(i.numBytes()), buffer(o.numBytes()))
    }

    private fun map(asset: String): MappedByteBuffer = ctx.assets.openFd(asset).use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { it.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) }
    }

    /** 输入尺寸（宽 × 高）：竖拍 256×352，横拍 352×256。调用方把画面缩放到这个尺寸再传入。 */
    fun inputSize(portrait: Boolean) = if (portrait) 256 to 352 else 352 to 256

    /**
     * 给候选框打构图分（越高越好）。bmp 必须是 [inputSize] 的尺寸；boxes 为 bmp 内的归一化坐标。
     */
    fun score(bmp: Bitmap, boxes: List<NRect>): FloatArray {
        val portrait = bmp.height > bmp.width
        val bb = backbones[portrait] ?: error("模型未加载")
        val hd = head ?: error("模型未加载")
        val w = bmp.width; val h = bmp.height
        require(inputSize(portrait) == (w to h)) { "输入尺寸应为 ${inputSize(portrait)}，实际 ${w}x$h" }

        // 主干：RGB 0..255（NHWC float）→ 特征（NHWC）→ 转为 CHW
        val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        val inBuf = (inBuf?.takeIf { it.capacity() == w * h * 3 * 4 } ?: buffer(w * h * 3 * 4)).also { this.inBuf = it }
        for (c in px) { inBuf.putFloat(((c shr 16) and 0xFF).toFloat()); inBuf.putFloat(((c shr 8) and 0xFF).toFloat()); inBuf.putFloat((c and 0xFF).toFloat()) }
        val fh = h / GaicAlign.STRIDE; val fw = w / GaicAlign.STRIDE; val ch = GaicAlign.CHANNELS
        val outBuf = (outBuf?.takeIf { it.capacity() == fh * fw * ch * 4 } ?: buffer(fh * fw * ch * 4)).also { this.outBuf = it }
        inBuf.rewind(); bb.run(inBuf, outBuf)
        outBuf.rewind()
        val nhwc = FloatArray(fh * fw * ch).also { outBuf.asFloatBuffer().get(it) }
        val feat = FloatArray(nhwc.size)
        for (y in 0 until fh) for (x in 0 until fw) for (c in 0 until ch) feat[(c * fh + y) * fw + x] = nhwc[(y * fw + x) * ch + c]
        val grid = GaicAlign.Grid(feat, fh, fw)

        // 打分头：每批 HEAD_N 个框，不足补 0
        val scores = FloatArray(boxes.size)
        val aligned = FloatArray(HEAD_N * GaicAlign.FEAT_LEN)
        val tmp = FloatArray(ch * GaicAlign.SAMPLES * GaicAlign.SAMPLES)
        val box = FloatArray(4)
        val hIn = (this.hIn ?: buffer(aligned.size * 4)).also { this.hIn = it }
        val hOut = (this.hOut ?: buffer(HEAD_N * 4)).also { this.hOut = it }
        var start = 0
        while (start < boxes.size) {
            val n = minOf(HEAD_N, boxes.size - start)
            aligned.fill(0f)
            for (k in 0 until n) {
                val r = boxes[start + k]
                box[0] = r.l * w; box[1] = r.t * h; box[2] = r.r * w; box[3] = r.b * h
                GaicAlign.align(grid, box, aligned, k * GaicAlign.FEAT_LEN, tmp)
            }
            hIn.rewind(); hIn.asFloatBuffer().put(aligned); hOut.rewind()
            hd.run(hIn, hOut)
            hOut.rewind()
            val fb = hOut.asFloatBuffer()
            for (k in 0 until n) scores[start + k] = fb.get(k)
            start += n
        }
        return scores
    }

    override fun close() {
        backbones.values.forEach { it.close() }; backbones.clear()
        head?.close(); head = null
        gpus.forEach { it.close() }; gpus.clear()
        inBuf = null; outBuf = null; hIn = null; hOut = null
    }

    private fun buffer(bytes: Int): ByteBuffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    companion object {
        private const val TAG = "FrameCam.Gaic"
        const val HEAD_N = 192
    }
}
