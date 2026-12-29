package com.frameai.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.frameai.core.Labels
import com.frameai.core.MediaSaver
import com.frameai.core.NRect
import com.frameai.core.Prefs
import com.frameai.film.FilmFilter
import com.frameai.film.FilmLook
import com.frameai.film.FilmRenderer
import com.frameai.guidance.GuidanceEngine
import com.frameai.guidance.GuidanceFrame
import com.frameai.guidance.Steps
import com.frameai.overlay.GuideView
import com.frameai.ui.AnalyzeImageActivity
import com.frameai.ui.FrameTheme
import com.frameai.vision.VisionAnalyzer
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * App 内 AI 相机（Doka 式）：CameraX 取景 + 实时构图引导 + 实时滤镜预览 + 一键变焦 + 拍照套用胶片滤镜存相册。
 * 视觉分析与引导复用原生相机辅助模式的 VisionAnalyzer / GuidanceEngine / GuideView。
 */
class CameraActivity : ComponentActivity() {

    private val analysisExec = Executors.newSingleThreadExecutor { Thread(it, "FrameAI-CamAnalysis") }
    private val ioExec = Executors.newSingleThreadExecutor { Thread(it, "FrameAI-CamSave") }
    private var vision: VisionAnalyzer? = null           // 只在分析线程访问
    private val guidance = GuidanceEngine()              // 只在分析线程访问
    private lateinit var prefs: Prefs
    private lateinit var previewView: PreviewView
    private lateinit var guideView: GuideView
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    @Volatile private var mirror = false
    @Volatile private var curZoom = 1f                    // CameraX 当前倍率（分析线程读取）
    private var sceneLabel by mutableStateOf<String?>("模型加载中…")
    private var debuggable = false
    private var lastLog = 0L                              // 只在分析线程访问

    private var look by mutableStateOf(FilmLook.NONE)
    private var lensFront by mutableStateOf(false)
    private var zoomSuggest by mutableStateOf<Float?>(null)
    private var zoomRatio by mutableFloatStateOf(1f)
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf<String?>(null)
    private var lastUri by mutableStateOf<Uri?>(null)
    private var thumb by mutableStateOf<Bitmap?>(null)

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) bind() else status = "需要相机权限才能拍摄"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER          // 与 4:3 拍照画幅一致，所见即所得
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE // TextureView，便于叠加实时滤镜
        }
        guideView = GuideView(this, prefs).apply { isClickable = false; isFocusable = false }
        setupGestures()
        analysisExec.execute {
            val v = VisionAnalyzer(applicationContext)
            if (!v.load()) runOnUiThread { status = v.loadError }
            vision = v
        }
        setContent { FrameTheme { CameraScreen() } }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bind()
        else camPerm.launch(Manifest.permission.CAMERA)
    }

    override fun onDestroy() {
        runCatching { provider?.unbindAll() }
        analysisExec.execute { vision?.close(); vision = null }
        analysisExec.shutdown(); ioExec.shutdown()
        super.onDestroy()
    }

    // ---------------- CameraX ----------------

    private fun bind() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); rebind() }, ContextCompat.getMainExecutor(this))
    }

    private fun rebind() {
        if (isDestroyed) return   // CameraX 异步初始化完成时，Activity 可能已经被关闭
        val p = provider ?: return
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        p.unbindAll()
        val r43 = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43).build()).build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build().also { it.setAnalyzer(analysisExec) { img -> analyze(img) } }
        // 约 1200 万像素：滤镜在 CPU 上逐像素处理，避免 5000 万像素整图占用数百 MB 内存
        val cap = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43)
                .setResolutionStrategy(ResolutionStrategy(Size(4000, 3000), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
            .build()
        val sel = if (lensFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            camera = p.bindToLifecycle(this, sel, preview, analysis, cap)
            capture = cap
            camera?.cameraInfo?.zoomState?.observe(this) { zoomRatio = it.zoomRatio; curZoom = it.zoomRatio }
            status = null
        } catch (e: Exception) {
            Log.e(TAG, "bind", e); status = "相机启动失败：${e.message}"
        }
        onAnalysis { guidance.reset() }
    }

    /** 提交到分析线程；Activity 销毁后忽略（避免 RejectedExecutionException）。 */
    private fun onAnalysis(block: () -> Unit) { if (!analysisExec.isShutdown) analysisExec.execute(block) }

    private fun applyZoom(z: Float) {
        val c = camera ?: return
        val st = c.cameraInfo.zoomState.value
        c.cameraControl.setZoomRatio(z.coerceIn(st?.minZoomRatio ?: 1f, st?.maxZoomRatio ?: z))
    }

    private fun switchLens() { lensFront = !lensFront; mirror = lensFront; rebind() }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val sg = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return false
                applyZoom(z.zoomRatio * d.scaleFactor); return true
            }
        })
        previewView.setOnTouchListener { v, e ->
            sg.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP && !sg.isInProgress && e.eventTime - e.downTime < 250) {
                val pt = previewView.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                v.performClick()
            }
            true
        }
    }

    // ---------------- 分析线程 ----------------

    private fun analyze(img: ImageProxy) {
        img.use {
            val v = vision ?: return
            try {
                val src = it.toBitmap()
                val s = 512f / max(src.width, src.height)
                // 转正 + 降采样；前摄预览是镜像的，分析帧也镜像，引导坐标才与画面一致
                val m = Matrix().apply { postRotate(it.imageInfo.rotationDegrees.toFloat()); postScale(if (mirror) -s else s, s) }
                val bmp = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                if (bmp !== src) src.recycle()
                guidance.zoomBase = curZoom
                val a = v.analyze(bmp)
                val g = guidance.update(a)
                val aspect = bmp.width.toFloat() / bmp.height
                // 顶部状态：有推荐时显示场景 + 构图规则；没有推荐时说明原因（AI 一直在分析，只是保持安静）
                val info = when {
                    g.scene != null -> listOfNotNull(g.scene, g.rule).joinToString(" · ")
                    a.subjects.isEmpty() -> "未发现明确主体"
                    else -> a.scene.zh + " · " + a.subjects.joinToString("、") { s -> Labels.zh(s.label) }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (debuggable && now - lastLog > 2000) {
                    // 仅 debug 版：只记录识别结果，不记录画面内容
                    lastLog = now
                    Log.d(TAG, String.format(Locale.US, "frame %dx%d infer=%dms scene=%s subjects=[%s] horizon=%s state=%s action=%s target=%s",
                        bmp.width, bmp.height, a.inferenceMs, a.scene,
                        a.subjects.joinToString { s -> s.label + ":" + String.format(Locale.US, "%.2f", s.score) },
                        a.horizonDeg, g.state, g.action, g.target))
                }
                runOnUiThread { render(g, aspect, info) }
            } catch (e: Throwable) {
                Log.e(TAG, "analyze", e)
            }
        }
    }

    /** 把分析帧（FIT_CENTER 显示）映射到屏幕归一化坐标，交给 GuideView 绘制。 */
    private fun render(g: GuidanceFrame, aspect: Float, info: String) {
        val vw = previewView.width.toFloat(); val vh = previewView.height.toFloat()
        if (vw <= 0f || vh <= 0f || isFinishing) return
        val dw: Float; val dh: Float
        if (vw / vh > aspect) { dh = vh; dw = vh * aspect } else { dw = vw; dh = vw / aspect }
        val loc = IntArray(2).also { previewView.getLocationOnScreen(it) }
        val sb = windowManager.maximumWindowMetrics.bounds
        val l = (loc[0] + (vw - dw) / 2f) / sb.width(); val t = (loc[1] + (vh - dh) / 2f) / sb.height()
        val rect = NRect(l, t, l + dw / sb.width(), t + dh / sb.height())
        guideView.setFrame(g, rect, rect.t, null, null)
        zoomSuggest = g.zoomSuggest?.takeIf { it > curZoom * 1.05f }
        sceneLabel = info
        if (g.haptic && prefs.haptics) guideView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }

    // ---------------- 拍照 ----------------

    private fun shoot() {
        val c = capture ?: return
        busy = true
        val lk = look
        val front = lensFront
        guideView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        c.takePicture(ioExec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(img: ImageProxy) {
                val msg = try {
                    val rot = img.imageInfo.rotationDegrees
                    val raw = img.use { it.toBitmap() }
                    // 转正；前摄照片与取景预览一致（镜像），所见即所得
                    val up = if (rot == 0 && !front) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
                        Matrix().apply { postRotate(rot.toFloat()); if (front) postScale(-1f, 1f) }, true).also { raw.recycle() }
                    val out = FilmRenderer.render(up, lk).also { up.recycle() }
                    val uri = MediaSaver.saveJpeg(this@CameraActivity, out) ?: error("无法写入相册")
                    val t = Bitmap.createScaledBitmap(out, 160, (160L * out.height / out.width).toInt().coerceAtLeast(1), true)
                    out.recycle()
                    runOnUiThread { lastUri = uri; thumb = t }
                    "已保存到相册" + if (lk == FilmLook.NONE) "" else " · ${lk.zh}"
                } catch (e: Throwable) {
                    Log.e(TAG, "capture", e); "保存失败：${e.message}"
                }
                runOnUiThread { busy = false; Toast.makeText(this@CameraActivity, msg, Toast.LENGTH_SHORT).show() }
            }

            override fun onError(e: ImageCaptureException) {
                runOnUiThread { busy = false; status = "拍摄失败：${e.message}" }
            }
        })
    }

    private fun applyLivePreview(l: FilmLook) {
        if (l == FilmLook.NONE) previewView.setLayerType(View.LAYER_TYPE_NONE, null)
        else previewView.setLayerType(View.LAYER_TYPE_HARDWARE,
            Paint().apply { colorFilter = ColorMatrixColorFilter(FilmFilter.previewMatrix(l)) })
    }

    // ---------------- 界面 ----------------

    @Composable
    private fun CameraScreen() {
        LaunchedEffect(look) { applyLivePreview(look) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory = { ctx ->
                FrameLayout(ctx).apply {
                    val mp = ViewGroup.LayoutParams.MATCH_PARENT
                    addView(previewView, FrameLayout.LayoutParams(mp, mp))
                    addView(guideView, FrameLayout.LayoutParams(mp, mp))
                }
            }, modifier = Modifier.fillMaxSize())

            val vig = FilmFilter.params(look).vignette
            if (vig > 0f) Canvas(Modifier.fillMaxSize()) {
                drawRect(Brush.radialGradient(0f to Color.Transparent, 0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = vig),
                    center = center, radius = size.width * 0.85f))
            }

            Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("✕") { finish() }
                    Spacer(Modifier.weight(1f))
                    // 一键变焦：建议倍率已是绝对倍率（GuidanceEngine.zoomBase = 当前倍率）
                    zoomSuggest?.let { z -> Pill("一键 ${Steps.fmtZoom(z)}×", accent = true) { applyZoom(z) } }
                    Pill("重新构图") { onAnalysis { guidance.refresh() } }
                }
                // AI 场景识别结果 + 当前采用的构图规则
                sceneLabel?.let {
                    Text("AI · $it", color = Color.White, fontSize = 12.sp,
                        modifier = Modifier.background(Color(0x66000000), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
            status?.let {
                Text(it, color = Color.White, fontSize = 13.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 96.dp)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(12.dp))
            }

            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x66000000)).safeDrawingPadding()
                .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(String.format(Locale.US, "%.1f×", zoomRatio), color = Color.White, fontSize = 13.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilmLook.entries.forEach { l -> Pill(l.zh, accent = l == look) { look = l } }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x33FFFFFF))
                        .clickable(enabled = lastUri != null) { lastUri?.let { openReframe(it) } }) {
                        thumb?.let { Image(it.asImageBitmap(), "最近一张：点按做二次构图", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    }
                    Box(Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                        .background(if (busy) Color.Gray else Color.White).clickable(enabled = !busy) { shoot() })
                    Box(Modifier.size(52.dp).clip(CircleShape).background(Color(0x33FFFFFF)).clickable { switchLens() },
                        contentAlignment = Alignment.Center) { Text("⇄", color = Color.White, fontSize = 22.sp) }
                }
            }
        }
    }

    private fun openReframe(uri: Uri) = startActivity(Intent(this, AnalyzeImageActivity::class.java).setData(uri))

    @Composable
    private fun Pill(text: String, accent: Boolean = false, onClick: () -> Unit) {
        Text(text, color = if (accent) Color.Black else Color.White, fontSize = 13.sp,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (accent) Color(0xFFFFC24A) else Color(0x66000000))
                .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp))
    }

    companion object { private const val TAG = "FrameAI.Camera" }
}
