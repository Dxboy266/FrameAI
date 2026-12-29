package com.frameai.ui

import android.graphics.Bitmap
import android.graphics.Canvas as ACanvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clipToBounds
import com.frameai.core.Labels
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.frameai.composition.Candidate
import com.frameai.composition.CompositionEngine
import com.frameai.composition.Recommendation
import com.frameai.core.NRect
import com.frameai.core.SceneAnalysis
import com.frameai.guidance.Steps
import com.frameai.vision.VisionAnalyzer
import com.frameai.core.MediaSaver
import com.frameai.film.FilmLook
import com.frameai.film.FilmRenderer
import androidx.compose.material3.HorizontalDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

class AnalyzeImageActivity : ComponentActivity() {

    private var vision: VisionAnalyzer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { FrameTheme { Screen() } }
    }

    override fun onDestroy() { vision?.close(); vision = null; super.onDestroy() }

    private data class Result(val uri: Uri, val bmp: Bitmap, val a: SceneAnalysis, val rec: Recommendation?, val re: Recommendation?, val ms: Long)

    private fun decode(uri: Uri): Bitmap {
        val src = ImageDecoder.createSource(contentResolver, uri)
        return ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val s = info.size; val long = max(s.width, s.height)
            if (long > 1600) d.setTargetSize(s.width * 1600 / long, s.height * 1600 / long)
        }.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun run(uri: Uri): Result {
        val bmp = decode(uri)
        val v = vision ?: VisionAnalyzer(applicationContext).also { it.load(); vision = it }
        val long = max(bmp.width, bmp.height)
        val small = if (long > 640) Bitmap.createScaledBitmap(bmp, bmp.width * 640 / long, bmp.height * 640 / long, true) else bmp
        val t0 = System.currentTimeMillis()
        val a = v.analyze(small)
        val rec = CompositionEngine().recommend(a)
        // 二次构图：只在原图范围内裁切（不需要转动镜头），倍率更细
        val re = CompositionEngine.forReframe().recommend(a)
        return Result(uri, bmp, a, rec, re, System.currentTimeMillis() - t0)
    }

    /** 渲染推荐取景的真实内容；超出原图的部分（需要转动镜头才能看到）用灰色表示，不生成虚假画面。 */
    private fun renderCrop(src: Bitmap, t: NRect): Bitmap {
        val w = (t.w * src.width).roundToInt().coerceAtLeast(1); val h = (t.h * src.height).roundToInt().coerceAtLeast(1)
        val scale = minOf(1f, 900f / max(w, h))
        val out = Bitmap.createBitmap((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = ACanvas(out); c.drawColor(android.graphics.Color.rgb(60, 60, 60))
        val vis = NRect(maxOf(t.l, 0f), maxOf(t.t, 0f), minOf(t.r, 1f), minOf(t.b, 1f))
        if (vis.w > 0 && vis.h > 0) {
            val sr = Rect((vis.l * src.width).toInt(), (vis.t * src.height).toInt(), (vis.r * src.width).toInt(), (vis.b * src.height).toInt())
            val dr = RectF((vis.l - t.l) / t.w * out.width, (vis.t - t.t) / t.h * out.height, (vis.r - t.l) / t.w * out.width, (vis.b - t.t) / t.h * out.height)
            c.drawBitmap(src, sr, dr, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    /** 二次构图导出：按原图分辨率（长边 ≤ 4096）裁切并套用滤镜，写入相册 Pictures/FrameAI。 */
    private fun saveReframe(uri: Uri, t: NRect, look: FilmLook): String {
        val src = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val s = info.size; val long = max(s.width, s.height)
            if (long > 4096) d.setTargetSize(s.width * 4096 / long, s.height * 4096 / long)
        }
        val c = t.clamp()
        val x = (c.l * src.width).roundToInt().coerceIn(0, src.width - 1)
        val y = (c.t * src.height).roundToInt().coerceIn(0, src.height - 1)
        val w = (c.w * src.width).roundToInt().coerceIn(1, src.width - x)
        val h = (c.h * src.height).roundToInt().coerceIn(1, src.height - y)
        val out = FilmRenderer.render(Bitmap.createBitmap(src, x, y, w, h), look)
        MediaSaver.saveJpeg(this, out) ?: error("无法写入相册")
        return "已保存到相册 Pictures/FrameAI（${out.width}×${out.height}）"
    }

    @Composable
    private fun Screen() {
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var res by remember { mutableStateOf<Result?>(null) }
        var err by remember { mutableStateOf<String?>(null) }
        var sel by remember { mutableIntStateOf(0) }
        var look by remember { mutableStateOf(FilmLook.NONE) }
        var saving by remember { mutableStateOf(false) }
        var savedMsg by remember { mutableStateOf<String?>(null) }
        val go: (Uri) -> Unit = { uri ->
            scope.launch {
                busy = true; err = null; sel = 0; savedMsg = null
                try { res = withContext(Dispatchers.Default) { run(uri) } } catch (e: Throwable) { err = "分析失败：${e.message}" }
                busy = false
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) go(uri) }
        // 从 AI 相机的缩略图进入时，直接分析刚拍的照片
        LaunchedEffect(Unit) {
            val u = intent?.data
            if (u != null) go(u) else picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("照片构图分析", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("选择照片") }
                }
                if (busy) CircularProgressIndicator()
                err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val r = res ?: return@Column
                val rec = r.rec
                val cands: List<Candidate> = if (rec == null) emptyList() else listOf(rec.best) + rec.alternatives
                val cur = cands.getOrNull(sel)

                // 原图 + 识别结果 + 推荐框
                // 只在原图范围内绘制：推荐框超出原图的部分由下方对比图的灰色区域表示
                Box(Modifier.fillMaxWidth().aspectRatio(r.bmp.width.toFloat() / r.bmp.height).clipToBounds()) {
                    Image(r.bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    Canvas(Modifier.fillMaxSize()) {
                        val W = size.width; val H = size.height
                        fun rect(n: NRect, color: Color, w: Float, dashed: Boolean = false) = drawRect(color, Offset(n.l * W, n.t * H), Size(n.w * W, n.h * H),
                            style = Stroke(w, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 10f)) else null))
                        r.a.subjects.forEach { s -> rect(s.box, Color.White.copy(alpha = 0.7f), 3f, true); s.face?.let { f -> rect(f, Color(0xFF7FDBFF), 3f) } }
                        r.a.subjects.forEach { s -> s.keypoints?.forEach { (x, y) -> drawCircle(Color(0xFF7FDBFF), 4f, Offset(x * W, y * H)) } }
                        val (sx, sy) = r.a.saliencyCenter
                        drawCircle(Color(0xFFFF6B6B), 9f, Offset(sx * W, sy * H))
                        r.a.horizonY?.let { hy -> drawLine(Color(0xFF6BCBFF), Offset(0f, hy * H), Offset(W, hy * H), 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))) }
                        cands.forEachIndexed { i, c -> if (i != sel) rect(c.target, Color.White.copy(alpha = 0.35f), 3f, true) }
                        cur?.let { rect(it.target, if (rec?.alreadyGood == true) Color(0xFF34C759) else Color(0xFFFFC24A), 7f) }
                    }
                }
                Text("白色虚线：检测到的主体 · 蓝色：人脸/姿态 · 红点：视觉重心 · 蓝虚线：地平线 · 黄框：推荐构图",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("场景：${r.a.scene.zh}　主体：${r.a.subjects.joinToString("、") { Labels.zh(it.label) }.ifEmpty { "无" }}　耗时 ${r.ms} ms", fontSize = 13.sp)
                if (rec == null) { Text("没有找到可靠的主体或水平线，这张照片暂不给出建议。"); return@Column }
                if (rec.alreadyGood) Text("当前构图已经不错，不需要调整。", color = Color(0xFF2E9E50), fontWeight = FontWeight.Medium)

                if (cands.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    cands.forEachIndexed { i, c -> FilterChip(selected = sel == i, onClick = { sel = i }, label = { Text(if (i == 0) "推荐" else "候选 ${i + 1}") }) }
                }
                cur?.let { c ->
                    Text("构图：${c.rule}　评分 ${"%.2f".format(c.score)}（原图 ${"%.2f".format(rec.current.score)}）", fontSize = 13.sp)
                    if (c.reasons.isNotEmpty()) Text("理由：${c.reasons.distinct().joinToString("、")}", fontSize = 13.sp)
                    Text("拍摄时：${Steps.forTarget(c.target).joinToString(" → ")}", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("原图 / 推荐构图对比", fontWeight = FontWeight.Medium)
                    val crop = remember(r, sel) { renderCrop(r.bmp, c.target) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Image(r.bmp.asImageBitmap(), "原图", Modifier.weight(1f).aspectRatio(r.bmp.width.toFloat() / r.bmp.height))
                        Image(crop.asImageBitmap(), "推荐构图", Modifier.weight(1f).aspectRatio(crop.width.toFloat() / crop.height))
                    }
                    if (CompositionEngine.offFrame(c.target) > 0.01f) Text("灰色区域在原图之外：需要转动镜头才能拍到，内容未知。", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                // 二次构图（Doka 式）：在已有照片内裁切 + 胶片滤镜 + 导出
                r.re?.let { re ->
                    HorizontalDivider()
                    Text("二次构图：直接裁切这张照片", fontWeight = FontWeight.Medium)
                    val t = if (re.alreadyGood) NRect.FULL else re.best.target
                    Text(if (re.alreadyGood) "裁切不会让构图更好，可以只加滤镜。"
                        else "${re.best.rule} · 保留 ${(t.area * 100).roundToInt()}% 画面 · 评分 ${"%.2f".format(re.best.score)}（原图 ${"%.2f".format(re.current.score)}）",
                        fontSize = 13.sp)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilmLook.entries.forEach { l -> FilterChip(selected = look == l, onClick = { look = l; savedMsg = null }, label = { Text(l.zh) }) }
                    }
                    // 滤镜在后台线程渲染：切换风格时界面不卡顿，新图出来前保留上一张
                    var shown by remember { mutableStateOf<Bitmap?>(null) }
                    LaunchedEffect(r, look) {
                        shown = withContext(Dispatchers.Default) { FilmRenderer.render(renderCrop(r.bmp, t), look) }
                    }
                    shown?.let { b -> Image(b.asImageBitmap(), "二次构图预览", Modifier.fillMaxWidth().aspectRatio(b.width.toFloat() / b.height)) }
                    Button(enabled = !saving, onClick = {
                        scope.launch {
                            saving = true
                            savedMsg = try { withContext(Dispatchers.IO) { saveReframe(r.uri, t, look) } } catch (e: Throwable) { "保存失败：${e.message}" }
                            saving = false
                        }
                    }) { Text(if (saving) "正在保存…" else "保存到相册（原图分辨率）") }
                    savedMsg?.let { Text(it, fontSize = 13.sp) }
                }
            }
        }
    }
}
