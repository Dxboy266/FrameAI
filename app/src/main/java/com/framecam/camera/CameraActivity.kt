package com.framecam.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.GestureDetector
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.framecam.aesthetic.GaicScorer
import com.framecam.composition.CompositionEngine
import com.framecam.core.MediaSaver
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import com.framecam.film.FilmFilter
import com.framecam.film.FilmLook
import com.framecam.film.FilmRenderer
import com.framecam.framing.FramingPlanner
import com.framecam.framing.Plan
import com.framecam.vision.VisionAnalyzer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 打开即相机：AI 扫描 → 推荐取景框（GAIC 美学 + 摄影规则）→ 对准彩色圆环 → 自动调整焦段（逻辑多摄，系统自动切换镜头）
 * → 构图就绪（可选自动快门）。气泡给出距离 / 镜头高度 / 构图规则；长按选择拍照主体。
 */
class CameraActivity : ComponentActivity(), SensorEventListener {

    private enum class Phase { IDLE, SCANNING, GUIDING, ZOOMING, DONE }
    data class Tip(val text: String, val color: Long)

    private val analysisExec = Executors.newSingleThreadExecutor { Thread(it, "FrameCam-Analysis") }
    private val ioExec = Executors.newSingleThreadExecutor { Thread(it, "FrameCam-Save") }
    private lateinit var previewView: PreviewView
    private lateinit var guide: GuideOverlay
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var sensors: SensorManager? = null
    private var zoomJob: Job? = null

    // ---- 只在分析线程访问 ----
    private var vision: VisionAnalyzer? = null
    private var gaic: GaicScorer? = null
    private var planner = FramingPlanner()
    private val picker = CompositionEngine()
    private var phase = Phase.IDLE
    private var track: Subject? = null
    private var lostSince = 0L
    private var rel: NRect? = null
    private var plan: Plan? = null
    private var alignedSince = 0L
    private var passes = 0
    private var scanAfter = 0L
    private var doneText = ""
    private var pickPoint: Pair<Float, Float>? = null
    @Volatile private var mirror = false
    @Volatile private var pitch = 0f
    @Volatile private var curZoom = 1f

    // ---- 界面状态 ----
    private var lensFront by mutableStateOf(false)
    private var zoomRatio by mutableFloatStateOf(1f)
    private var zoomRange by mutableStateOf(1f to 1f)
    private var uiPhase by mutableStateOf(Phase.IDLE)
    private var hint by mutableStateOf<String?>("模型加载中…")
    private var tips by mutableStateOf(emptyList<Tip>())
    private var look by mutableStateOf(FilmLook.NONE)
    private var suggested by mutableStateOf<FilmLook?>(null)
    private var showFilters by mutableStateOf(false)
    private var autoShutter by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var lastUri by mutableStateOf<Uri?>(null)
    private var thumb by mutableStateOf<Bitmap?>(null)
    private var aiInfo by mutableStateOf("")

    // ---- 仅 debug 包的回放测试（adb 广播注入 3:4 测试图，可模拟对准过程）----
    @Volatile private var replayCmd: String? = null
    @Volatile private var replayAutoAlign = true
    private var replaySrc: Bitmap? = null          // 只在分析线程访问
    private var replayU = 0.5f                     // 当前模拟取景中心在测试原图中的位置
    private var replayV = 0.5f
    private var replayBaseZoom = 1f
    private var lastNudgeMs = 0L
    private var lastLoggedPhase = Phase.IDLE
    private var perfCount = 0
    private var perfInferSum = 0L
    private var perfWindowStart = 0L
    private var vTiming = ""
    @Volatile private var tuneCmd: String? = null
    private val replayReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            if (i.hasExtra("minGain") || i.hasExtra("maxOff")) {
                tuneCmd = "${i.getFloatExtra("minGain", 0.3f)},${i.getFloatExtra("maxOff", 0.16f)},${i.getIntExtra("grid", 7)}"
            }
            if (i.getBooleanExtra("stop", false)) replayCmd = "STOP"
            else i.getStringExtra("file")?.let { f ->
                replayAutoAlign = i.getBooleanExtra("autoAlign", true)
                replayCmd = f
            }
        }
    }

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) bind() else hint = "需要相机权限才能拍摄"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER                    // 3:4 预览区与 4:3 画面一一对应
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE // TextureView，便于叠加实时滤镜
        }
        guide = GuideOverlay(this)
        setupGestures()
        sensors = getSystemService(SensorManager::class.java)
        analysisExec.execute {
            val v = VisionAnalyzer(applicationContext); val vOk = v.load()
            val g = GaicScorer(applicationContext); val gOk = g.load(); gaic = if (gOk) g else null
            vision = v   // 视觉与构图模型全部加载预热完成后再开放给分析帧
            val info = "检测 ${v.delegateInfo} · 构图 ${if (gOk) g.delegate else "失败"}"
            Log.i(TAG, "models: $info")
            runOnUiThread {
                aiInfo = info
                hint = when { !vOk -> v.loadError; !gOk -> "构图模型加载失败"; else -> IDLE_HINT }
            }
        }
        setContent { Screen() }
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            ContextCompat.registerReceiver(this, replayReceiver, IntentFilter(ACTION_REPLAY), ContextCompat.RECEIVER_EXPORTED)
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bind()
        else camPerm.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sensors?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onPause() {
        sensors?.unregisterListener(this)
        cancelAi()
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(replayReceiver) }
        runCatching { provider?.unbindAll() }
        analysisExec.execute { vision?.close(); vision = null; gaic?.close(); gaic = null }
        analysisExec.shutdown(); ioExec.shutdown()
        super.onDestroy()
    }

    /** 俯仰角：手机竖直为 0°，镜头朝下为正（俯拍）。 */
    override fun onSensorChanged(e: SensorEvent) {
        pitch = Math.toDegrees(atan2(e.values[2].toDouble(), e.values[1].toDouble())).toFloat()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit

    // ---------------- CameraX ----------------

    private fun bind() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); rebind() }, ContextCompat.getMainExecutor(this))
    }

    private fun rebind() {
        if (isDestroyed) return
        val p = provider ?: return
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        p.unbindAll()
        val r43 = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val preview = Preview.Builder().setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43).build()).build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build().also { it.setAnalyzer(analysisExec) { img -> analyze(img) } }
        val cap = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(r43)
                .setResolutionStrategy(ResolutionStrategy(Size(4000, 3000), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
            .build()
        val sel = if (lensFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            camera = p.bindToLifecycle(this, sel, preview, analysis, cap)
            capture = cap
            camera?.cameraInfo?.zoomState?.observe(this) {
                zoomRatio = it.zoomRatio; curZoom = it.zoomRatio; zoomRange = it.minZoomRatio to it.maxZoomRatio
            }
        } catch (e: Exception) {
            Log.e(TAG, "bind", e); hint = "相机启动失败：${e.message}"
        }
        onAnalysis { reset() }
    }

    private fun effSceneFor(scene: SceneType) = FramingPlanner.sceneFor(track, scene)

    private fun onAnalysis(block: () -> Unit) { if (!analysisExec.isShutdown) analysisExec.execute(block) }

    private fun applyZoom(z: Float) {
        val c = camera ?: return
        val st = c.cameraInfo.zoomState.value
        c.cameraControl.setZoomRatio(z.coerceIn(st?.minZoomRatio ?: 1f, st?.maxZoomRatio ?: z))
    }

    private fun switchLens() { cancelAi(); lensFront = !lensFront; mirror = lensFront; rebind() }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { cancelAi(); return true }
            override fun onScale(d: ScaleGestureDetector): Boolean { applyZoom(zoomRatio * d.scaleFactor); return true }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val pt = previewView.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                val x = e.x / previewView.width; val y = e.y / previewView.height
                previewView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onAnalysis { pickPoint = x to y }
            }
        })
        previewView.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) taps.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    // ---------------- AI 流程（分析线程） ----------------

    private fun reset() { phase = Phase.IDLE; rel = null; plan = null; passes = 0; alignedSince = 0L }

    private fun startAi() = onAnalysis {
        if (gaic == null) { runOnUiThread { hint = "构图模型加载失败" }; return@onAnalysis }
        reset(); phase = Phase.SCANNING; scanAfter = 0L
    }

    private fun cancelAi() {
        zoomJob?.cancel(); zoomJob = null
        onAnalysis { reset() }
    }

    private fun analyze(img: ImageProxy) {
        img.use {
            val v = vision ?: return
            try {
                handleReplayCmd()
                replaySrc?.let { src ->
                    stepReplay(v, src)
                    return
                }
                val src = it.toBitmap()
                val s = 512f / max(src.width, src.height)
                // 转正 + 降采样；前摄预览是镜像的，分析帧也镜像，坐标才与画面一致
                val m = Matrix().apply { postRotate(it.imageInfo.rotationDegrees.toFloat()); postScale(if (mirror) -s else s, s) }
                val bmp = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                if (bmp !== src) src.recycle()
                val a = v.analyze(bmp); vTiming = v.stageTiming
                step(a, bmp)
                bmp.recycle()
            } catch (e: Throwable) {
                Log.e(TAG, "analyze", e)
            }
        }
    }

    /** 分析线程：处理回放测试的装载 / 停止命令。 */
    private fun handleReplayCmd() {
        tuneCmd?.let { t ->
            tuneCmd = null
            val p = t.split(",").map { it.toFloat() }
            planner = FramingPlanner(p[0], p[1], p[2].toInt())
            Log.i(TAG, "planner tuned minGain=${p[0]} maxOff=${p[1]} grid=${p[2].toInt()}")
        }
        val cmd = replayCmd ?: return
        replayCmd = null
        if (cmd == "STOP") {
            replaySrc?.recycle(); replaySrc = null
            zoomJob?.cancel(); zoomJob = null
            reset()
            Log.i(TAG, "replay STOP")
            return
        }
        val f = java.io.File(filesDir, cmd)
        val bmp = BitmapFactory.decodeFile(f.absolutePath)
        if (bmp == null) { Log.e(TAG, "replay 读取失败：${f.absolutePath}"); return }
        replaySrc?.recycle()
        replaySrc = bmp
        replayU = 0.5f; replayV = 0.5f; replayBaseZoom = curZoom
        zoomJob?.cancel(); zoomJob = null
        reset()
        Log.i(TAG, "replay LOAD $cmd ${bmp.width}x${bmp.height} autoAlign=$replayAutoAlign baseZoom=$replayBaseZoom")
    }

    /** 分析线程：按当前真实变焦倍率从测试原图（外圈做了 2 倍镜像扩展，中心 1/3 为原图）裁切模拟画面。 */
    private fun stepReplay(v: VisionAnalyzer, src: Bitmap) {
        val z = (curZoom / replayBaseZoom).coerceIn(0.2f, 20f)
        val fw = (1f / (3f * z)).coerceAtMost(1f); val fh = (1f / (3f * z)).coerceAtMost(1f)
        val l = (replayU - fw / 2f).coerceIn(0f, 1f - fw)
        val t = (replayV - fh / 2f).coerceIn(0f, 1f - fh)
        val sl = (l * src.width).roundToInt().coerceIn(0, src.width - 1)
        val st = (t * src.height).roundToInt().coerceIn(0, src.height - 1)
        val sw = (fw * src.width).roundToInt().coerceIn(1, src.width - sl)
        val sh = (fh * src.height).roundToInt().coerceIn(1, src.height - st)
        val crop = Bitmap.createBitmap(src, sl, st, sw, sh)
        val bmp = Bitmap.createScaledBitmap(crop, 384, 512, true)
        if (crop !== src && crop !== bmp) crop.recycle()
        val a = v.analyze(bmp); vTiming = v.stageTiming
        step(a, bmp)
        bmp.recycle()
    }

    private fun step(a: SceneAnalysis, bmp: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        val subj = locate(a)
        if (subj != null) { track = subj; lostSince = 0L }
        else if (track != null) { if (lostSince == 0L) lostSince = now; if (now - lostSince > 1500) track = null }

        var target: NRect? = null
        var message: String? = null
        var aligned = false
        var finished = false
        when (phase) {
            Phase.IDLE -> message = if (track == null && a.subjects.isEmpty()) "未发现明确主体，AI 构图会只调整焦段" else IDLE_HINT
            Phase.SCANNING -> {
                message = if (passes == 0) "AI 正在分析场景…" else "再微调一次…"
                val g = gaic
                if (g != null && now >= scanAfter) {
                    val (w, h) = g.inputSize(bmp.height > bmp.width)
                    val small = Bitmap.createScaledBitmap(bmp, w, h, true)
                    val tPlan = SystemClock.elapsedRealtime()
                    val res = try { planner.evaluate(a, track) { boxes -> g.score(small, boxes) } } finally { small.recycle() }
                    val planMs = SystemClock.elapsedRealtime() - tPlan
                    val p = res.plan
                    val t = track
                    when {
                        p == null -> { phase = Phase.DONE; finished = true; doneText = if (passes == 0) res.reason else "构图就绪" }
                        t == null -> { plan = p; rel = null; startZoom(p) }
                        else -> { plan = p; rel = toRel(p.target, t.box); phase = Phase.GUIDING; alignedSince = 0L }
                    }
                    Log.d(TAG, "plan pass=$passes scene=${effSceneFor(a.scene)} subject=${t?.label} box=${t?.box} valid=${res.valid}/${res.total} bestGain=${res.bestGain} top=${res.topScore} refFull=${res.refScore} planMs=$planMs -> ${p?.target} rule=${p?.rule}")
                }
            }
            Phase.GUIDING -> {
                val t = track; val r = rel
                if (t == null || r == null) { reset(); message = "主体丢失，请重新点「AI 构图」" }
                else {
                    val tg = fromRel(r, t.box)
                    target = tg
                    if (replaySrc != null && replayAutoAlign && now - lastNudgeMs > 100) {
                        lastNudgeMs = now
                        val crop = (replayBaseZoom / (3f * curZoom)).coerceAtMost(1f)
                        replayU = (replayU + (tg.cx - 0.5f) * crop * 0.5f).coerceIn(0.05f, 0.95f)
                        replayV = (replayV + (tg.cy - 0.5f) * crop * 0.5f).coerceIn(0.05f, 0.95f)
                    }
                    aligned = abs(tg.cx - 0.5f) < 0.055f && abs(tg.cy - 0.5f) < 0.055f
                    if (aligned) { if (alignedSince == 0L) alignedSince = now; if (now - alignedSince > 350) plan?.let { startZoom(it.copy(target = target!!)) } }
                    else alignedSince = 0L
                    message = "请对准彩色圆环"
                }
            }
            Phase.ZOOMING -> {
                message = "自动调整焦段…"; aligned = true
                target = rel?.let { r -> track?.let { fromRel(r, it.box) } } ?: plan?.target
            }
            Phase.DONE -> message = doneText
        }
        if (phase != lastLoggedPhase) {
            Log.d(TAG, "phase $lastLoggedPhase -> $phase")
            lastLoggedPhase = phase
        }
        perfCount++; perfInferSum += a.inferenceMs
        if (perfWindowStart == 0L) perfWindowStart = now
        if (now - perfWindowStart >= 2000) {
            Log.d(TAG, String.format(Locale.US, "perf fps=%.1f inferAvg=%.0fms %s phase=%s zoom=%.2f", perfCount * 1000f / (now - perfWindowStart), perfInferSum.toFloat() / perfCount, vTiming, phase, curZoom))
            perfCount = 0; perfInferSum = 0L; perfWindowStart = now
        }
        val effScene = FramingPlanner.sceneFor(track, a.scene)
        val rawTips = tips(a.copy(scene = effScene), track, plan?.rule?.takeIf { phase != Phase.IDLE && phase != Phase.SCANNING }, showDistance = phase == Phase.IDLE)
        val look = recommend(a.scene)
        val ph = phase
        // AI 已判定「构图不错」时，不再同时弹出「后退一点」这类相反建议
        val tipList = if (ph == Phase.DONE && doneText == FramingPlanner.GOOD) rawTips.filter { !it.text.contains("后退") } else rawTips
        val subjBox = track?.box
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            guide.update(subjBox, target, ph == Phase.GUIDING, aligned)
            hint = message; tips = tipList; uiPhase = ph; suggested = look
            if (finished) {
                guide.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                if (autoShutter) guide.postDelayed({ if (uiPhase == Phase.DONE && !busy) shoot() }, 500)
            }
        }
    }

    /** 进入自动变焦：目标框边长为 w，则放大 1/w 倍（CameraX 以画面中心缩放，所以先对准再变焦）。 */
    private fun startZoom(p: Plan) {
        phase = Phase.ZOOMING
        val z1 = curZoom * p.zoom
        runOnUiThread { animateZoom(z1) }
    }

    private fun animateZoom(goal: Float) {
        zoomJob?.cancel()
        zoomJob = lifecycleScope.launch {
            val z0 = zoomRatio
            val z1 = goal.coerceIn(zoomRange.first, zoomRange.second)
            val k = ln(z1 / z0)
            val dur = (350 + 650 * abs(k)).toLong()
            val t0 = SystemClock.uptimeMillis()
            while (true) {
                val t = ((SystemClock.uptimeMillis() - t0).toFloat() / dur).coerceIn(0f, 1f)
                val e = t * t * t * (10f - 15f * t + 6f * t * t)   // 五次平滑：起止速度都为 0
                applyZoom(z0 * exp(k * e))
                if (t >= 1f) break
                delay(16)
            }
            onAnalysis { finishZoom() }
        }
    }

    private fun finishZoom() {
        if (phase != Phase.ZOOMING) return
        passes++; rel = null
        if (passes < MAX_PASSES && track != null) { phase = Phase.SCANNING; scanAfter = SystemClock.elapsedRealtime() + 400 }
        else {
            phase = Phase.DONE; doneText = "构图就绪"
            runOnUiThread {
                guide.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                if (autoShutter) guide.postDelayed({ if (uiPhase == Phase.DONE && !busy) shoot() }, 500)
            }
        }
    }

    /** 跟踪拍照主体：长按指定 > 已跟踪同类目标（IoU + 距离）> 自动挑选。 */
    private fun locate(a: SceneAnalysis): Subject? {
        pickPoint?.let { (x, y) ->
            pickPoint = null
            a.subjects.filter { it.box.contains(NRect(x, y, x, y), 0.02f) }.minByOrNull { it.box.area }?.let {
                track = it
                if (phase != Phase.IDLE) { zoomJob?.cancel(); reset(); phase = Phase.SCANNING }
                return it
            }
        }
        if (phase == Phase.IDLE) {
            // 未开始构图时跟随当前最优主体，避免被第一帧的误检锁死（例如路人比狗先检出一帧）
            picker.pickPrimary(a)?.let { track = it }
            return track
        }
        val t = track ?: return picker.pickPrimary(a)
        val m = a.subjects.filter { it.label == t.label }
            .maxByOrNull { it.box.iou(t.box) * 2f - (abs(it.box.cx - t.box.cx) + abs(it.box.cy - t.box.cy)) }
            ?.takeIf { it.box.iou(t.box) > 0.1f || abs(it.box.cx - t.box.cx) + abs(it.box.cy - t.box.cy) < 0.2f }
            ?: return null
        return m.copy(box = t.box.lerp(m.box, 0.55f))
    }

    private fun scaleOf(b: NRect) = sqrt(b.area).coerceAtLeast(1e-3f)
    private fun toRel(t: NRect, s: NRect): NRect { val k = scaleOf(s); return NRect((t.l - s.cx) / k, (t.t - s.cy) / k, (t.r - s.cx) / k, (t.b - s.cy) / k) }
    private fun fromRel(r: NRect, s: NRect): NRect { val k = scaleOf(s); return NRect(s.cx + r.l * k, s.cy + r.t * k, s.cx + r.r * k, s.cy + r.b * k) }

    /** 气泡：距离、镜头高度、水平、构图规则（最多 3 条）。 */
    private fun tips(a: SceneAnalysis, s: Subject?, rule: String?, showDistance: Boolean = true): List<Tip> {
        val out = ArrayList<Tip>()
        val pt = pitch
        if (s != null && s.kind == SubjectKind.PERSON) {
            if (showDistance) {
                when {
                    a.scene == SceneType.PORTRAIT_FULL && (s.box.h > 0.93f || s.box.b > 0.985f) -> out += Tip("距离太近，后退一些", ORANGE)
                    s.box.h < 0.35f -> out += Tip("再靠近一些", ORANGE)
                }
            }
            if (a.scene == SceneType.PORTRAIT_FULL && pt > 18f) out += Tip("镜头放低，与腰部齐平", PINK)
            else if (pt > 28f) out += Tip("手机端平一点，别俯拍", PINK)
        }
        a.horizonDeg?.let { if ((a.scene == SceneType.LANDSCAPE || a.scene == SceneType.ARCHITECTURE) && abs(it) > 2.5f) out += Tip("放平手机，水平线歪了", PINK) }
        rule?.let { out += Tip(it, GREEN) }
        return out.take(3)
    }

    private fun recommend(scene: SceneType) = when (scene) {
        SceneType.PORTRAIT_FULL, SceneType.PORTRAIT_HALF, SceneType.GROUP -> FilmLook.CCD
        SceneType.FOOD -> FilmLook.FILM
        SceneType.LANDSCAPE, SceneType.ARCHITECTURE -> FilmLook.VINTAGE
        SceneType.PET -> FilmLook.FRESH
        else -> null
    }

    // ---------------- 拍照 ----------------

    private fun shoot() {
        val c = capture ?: return
        busy = true
        val lk = look; val front = lensFront
        guide.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        c.takePicture(ioExec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(img: ImageProxy) {
                val msg = try {
                    val rot = img.imageInfo.rotationDegrees
                    val raw = img.use { it.toBitmap() }
                    val up = if (rot == 0 && !front) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
                        Matrix().apply { postRotate(rot.toFloat()); if (front) postScale(-1f, 1f) }, true).also { raw.recycle() }
                    val out = FilmRenderer.render(up, lk).also { if (it !== up) up.recycle() }
                    val uri = MediaSaver.saveJpeg(this@CameraActivity, out) ?: error("无法写入相册")
                    val t = Bitmap.createScaledBitmap(out, 160, (160L * out.height / out.width).toInt().coerceAtLeast(1), true)
                    out.recycle()
                    runOnUiThread { lastUri = uri; thumb = t }
                    "已保存" + if (lk == FilmLook.NONE) "" else " · ${lk.zh}"
                } catch (e: Throwable) {
                    Log.e(TAG, "capture", e); "保存失败：${e.message}"
                }
                runOnUiThread { busy = false; Toast.makeText(this@CameraActivity, msg, Toast.LENGTH_SHORT).show() }
                onAnalysis { if (phase == Phase.DONE) reset() }
            }

            override fun onError(e: ImageCaptureException) { runOnUiThread { busy = false; hint = "拍摄失败：${e.message}" } }
        })
    }

    private fun applyLivePreview(l: FilmLook) {
        if (l == FilmLook.NONE) previewView.setLayerType(View.LAYER_TYPE_NONE, null)
        else previewView.setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = ColorMatrixColorFilter(FilmFilter.previewMatrix(l)) })
    }

    private fun openLast() {
        val u = lastUri ?: return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    }

    // ---------------- 界面 ----------------

    @Composable
    private fun Screen() {
        LaunchedEffect(look) { applyLivePreview(look) }
        Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(if (thumb == null) Color.Transparent else Color(0xFF1C1C1E)).clickable(enabled = lastUri != null) { openLast() }) {
                    thumb?.let { Image(it.asImageBitmap(), "最近一张", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
                Spacer(Modifier.weight(1f))
                Chip(if (autoShutter) "自动拍 · 开" else "自动拍 · 关", accent = autoShutter) { autoShutter = !autoShutter }
                Spacer(Modifier.size(8.dp))
                Chip("⟲ 翻转") { switchLens() }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(22.dp)).background(Color(0xFF111111))) {
                AndroidView(factory = { ctx ->
                    FrameLayout(ctx).apply {
                        val mp = ViewGroup.LayoutParams.MATCH_PARENT
                        addView(previewView, FrameLayout.LayoutParams(mp, mp))
                        addView(guide, FrameLayout.LayoutParams(mp, mp))
                    }
                }, modifier = Modifier.fillMaxSize())
                val vig = FilmFilter.params(look).vignette
                if (vig > 0f) Canvas(Modifier.fillMaxSize()) {
                    drawRect(Brush.radialGradient(0f to Color.Transparent, 0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = vig), center = center, radius = size.width * 0.85f))
                }
                hint?.let {
                    Text("◎  $it", color = Color.White, fontSize = 13.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 14.dp)
                        .background(Color(0x99000000), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 7.dp))
                }
                Column(Modifier.align(Alignment.BottomStart).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    tips.forEach { t ->
                        Row(Modifier.background(Color(t.color), RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
                            Spacer(Modifier.size(6.dp))
                            Text(t.text, color = Color(0xFF1A1A1A), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Text(String.format(Locale.US, "%.1fx", zoomRatio), color = Color.White, fontSize = 12.sp,
                        modifier = Modifier.size(40.dp).clip(CircleShape).background(Color(0x88000000)).padding(top = 11.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                listOf(0.6f, 1f, 2f, 3f, 5f).filter { it >= zoomRange.first - 0.01f && it <= zoomRange.second + 0.01f }.forEach { z ->
                    val on = abs(zoomRatio - z) < 0.05f
                    Text(if (z % 1f == 0f) "${z.toInt()}" else "$z", color = if (on) Color(0xFFFFC93C) else Color.White, fontSize = 13.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 6.dp).size(36.dp).clip(CircleShape).background(Color(if (on) 0xFF2C2C2E else 0x00000000L))
                            .clickable { cancelAi(); applyZoom(z) }.padding(top = 9.dp))
                }
            }
            if (showFilters) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilmLook.entries.forEach { l -> Chip(l.zh + if (l == suggested) " · AI 推荐" else "", accent = l == look) { look = l } }
            }
            Row(Modifier.fillMaxWidth().height(120.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                Round(if (look == FilmLook.NONE) "滤镜" else look.zh.take(4), accent = showFilters) { showFilters = !showFilters }
                Box(Modifier.size(78.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                    .background(if (busy) Color.Gray else Color.White).clickable(enabled = !busy) { shoot() })
                val active = uiPhase != Phase.IDLE && uiPhase != Phase.DONE
                Round(if (active) "取消" else "AI 构图", accent = !active) { if (active) cancelAi() else startAi() }
            }
        }
    }

    @Composable
    private fun Chip(text: String, accent: Boolean = false, onClick: () -> Unit) {
        Text(text, color = if (accent) Color.Black else Color.White, fontSize = 13.sp,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (accent) Color(0xFFFFC93C) else Color(0xFF1C1C1E))
                .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp))
    }

    @Composable
    private fun Round(text: String, accent: Boolean, onClick: () -> Unit) {
        Box(Modifier.size(60.dp).clip(CircleShape).background(if (accent) Color(0xFF2C2C2E) else Color(0xFF1C1C1E)).clickable(onClick = onClick),
            contentAlignment = Alignment.Center) {
            Text(text, color = if (accent) Color(0xFFFFC93C) else Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }

    companion object {
        private const val TAG = "FrameCam.Camera"
        private const val ACTION_REPLAY = "com.framecam.DEBUG_REPLAY"
        private const val IDLE_HINT = "点「AI 构图」，自动找到最佳取景"
        private const val MAX_PASSES = 2
        private const val ORANGE = 0xFFFFC27AL
        private const val PINK = 0xFFFFA3C4L
        private const val GREEN = 0xFF8EEBC8L
        @Suppress("unused") private fun dist(a: NRect, b: NRect) = hypot(a.cx - b.cx, a.cy - b.cy)
    }
}
