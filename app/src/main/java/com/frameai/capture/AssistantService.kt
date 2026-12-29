package com.frameai.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService
import android.util.Log
import android.view.WindowManager
import com.frameai.R
import com.frameai.core.NRect
import com.frameai.core.Prefs
import com.frameai.core.PreviewRegionDetector
import com.frameai.core.SceneAnalysis
import com.frameai.core.SceneType
import com.frameai.guidance.AssistState
import com.frameai.guidance.GuidanceEngine
import com.frameai.overlay.OverlayController
import com.frameai.ui.AssistantTileService
import com.frameai.ui.MainActivity
import com.frameai.vision.ClassicCv
import com.frameai.vision.VisionAnalyzer
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 原生相机辅助的核心前台服务：
 * MediaProjection → VirtualDisplay → ImageReader（最新帧优先）→ 预览区域裁剪 →
 * 视觉分析（后台单线程）→ 构图引导状态机 → 透明悬浮层。
 * 不保存、不上传任何画面；会话结束立即释放全部资源。
 */
class AssistantService : Service(), SensorEventListener {

    data class Diag(
        val state: String = "IDLE", val source: String = "", val inputW: Int = 0, val inputH: Int = 0,
        val captureW: Int = 0, val captureH: Int = 0, val preview: String = "", val inferMs: Long = 0,
        val recoMs: Long = 0, val fps: Float = 0f, val delegate: String = "", val error: String? = null,
        val subject: String = "", val target: String = "", val reason: String = "", val degrade: String = "",
        val scene: String = "", val frames: Long = 0,
    )

    companion object {
        const val ACTION_START = "com.frameai.START"
        const val ACTION_STOP = "com.frameai.STOP"
        const val ACTION_PAUSE = "com.frameai.PAUSE"
        const val ACTION_REFRESH = "com.frameai.REFRESH"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val NOTIF_ID = 42
        private const val CHANNEL = "assistant"
        private const val TAG = "FrameAI.Service"
        private const val CAPTURE_W = 720

        val running = MutableStateFlow(false)
        val diag = MutableStateFlow(Diag())
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var captureThread: HandlerThread
    private lateinit var captureHandler: Handler
    private val analysisExec = Executors.newSingleThreadExecutor { Thread(it, "FrameAI-Analysis") }
    private val busy = AtomicBoolean(true) // 模型加载完成前保持 busy

    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = CAPTURE_W
    private var capH = 0

    private lateinit var vision: VisionAnalyzer
    private val guidance = GuidanceEngine()
    private val region = PreviewRegionDetector()
    private lateinit var overlay: OverlayController
    private lateinit var prefs: Prefs

    @Volatile private var paused = false
    @Volatile private var contentVisible = true
    @Volatile private var minIntervalMs = 90L
    private var lastSubmit = 0L
    private var lastRegion = 0L
    @Volatile private var lastFrameAt = 0L
    private var frameBmp: Bitmap? = null
    private var smallBmp: Bitmap? = null
    private var anaBmp: Bitmap? = null
    private var anaCanvas: Canvas? = null
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var blackFrames = 0
    private var frames = 0L
    private var fpsWindowStart = 0L
    private var fpsCount = 0
    private var fps = 0f

    // IMU 水平仪（重力低通）
    private var sm: SensorManager? = null
    private val grav = FloatArray(3)
    @Volatile private var hasGrav = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        vision = VisionAnalyzer(applicationContext)
        overlay = OverlayController(this, prefs,
            onRefresh = { guidance.refresh() },
            onTogglePause = { togglePause() })
        captureThread = HandlerThread("FrameAI-Capture").also { it.start() }
        captureHandler = Handler(captureThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_STOP -> stopSelf()
            ACTION_PAUSE -> togglePause()
            ACTION_REFRESH -> guidance.refresh()
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        if (mp != null) return
        createChannel()
        // Android 14+：必须先拿到用户授权，再以 mediaProjection 类型进入前台，之后才能获取 MediaProjection
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java) else intent.getParcelableExtra(EXTRA_DATA)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = try { data?.let { mpm.getMediaProjection(code, it) } } catch (e: Exception) { Log.e(TAG, "getMediaProjection", e); null }
        if (projection == null) { fail("无法建立屏幕共享会话"); stopSelf(); return }
        mp = projection
        projection.registerCallback(projectionCallback, captureHandler)

        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        capW = CAPTURE_W
        capH = (CAPTURE_W.toLong() * bounds.height() / bounds.width()).toInt() and 1.inv()
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onImage(it) }, captureHandler)
        reader = r
        vd = projection.createVirtualDisplay("FrameAI", capW, capH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, captureHandler)

        overlay.show()
        running.value = true
        diag.value = Diag(state = "LOADING", source = "原生相机屏幕画面", captureW = capW, captureH = capH)
        sm = getSystemService(SensorManager::class.java)?.also { s ->
            s.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { s.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        }
        analysisExec.execute {
            val ok = vision.load()
            diag.value = diag.value.copy(delegate = vision.delegateInfo, error = vision.loadError, state = if (ok) "READY" else "ERROR")
            if (ok) busy.set(false)
        }
        main.postDelayed(watchdog, 500)
        requestTileUpdate()
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { main.post { stopSelf() } }
        override fun onCapturedContentResize(width: Int, height: Int) {
            // 单应用共享：内容尺寸 = 被共享应用窗口尺寸，按比例调整采集分辨率，避免黑边
            if (width <= 0 || height <= 0) return
            val newH = (CAPTURE_W.toLong() * height / width).toInt() and 1.inv()
            if (newH == capH) return
            captureHandler.post {
                val old = reader
                val nr = ImageReader.newInstance(CAPTURE_W, newH, PixelFormat.RGBA_8888, 2)
                nr.setOnImageAvailableListener({ onImage(it) }, captureHandler)
                vd?.resize(CAPTURE_W, newH, resources.displayMetrics.densityDpi)
                vd?.surface = nr.surface
                reader = nr; capH = newH
                region.reset()
                old?.close()
                diag.value = diag.value.copy(captureW = CAPTURE_W, captureH = newH)
            }
        }
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            // 被共享的应用（相机）不可见时停止分析，保护隐私
            contentVisible = isVisible
            main.post { if (!isVisible) overlay.hideGuides("相机不在前台，已暂停分析") }
        }
    }

    // ---------------- 采集线程 ----------------

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            lastFrameAt = SystemClock.elapsedRealtime()
            if (paused || !contentVisible || busy.get()) return
            val now = lastFrameAt
            if (now - lastSubmit < minIntervalMs) return
            val plane = img.planes[0]
            val padW = plane.rowStride / plane.pixelStride
            val fb = frameBmp.let { if (it == null || it.width != padW || it.height != img.height) { it?.recycle(); Bitmap.createBitmap(padW, img.height, Bitmap.Config.ARGB_8888).also { b -> frameBmp = b } } else it }
            plane.buffer.rewind()
            fb.copyPixelsFromBuffer(plane.buffer)
            val w = img.width; val h = img.height
            if (now - lastRegion > 800) { updateRegion(fb, w, h); lastRegion = now }
            val reg = region.current
            val src = Rect((reg.rect.l * w).toInt(), (reg.rect.t * h).toInt(), (reg.rect.r * w).toInt(), (reg.rect.b * h).toInt())
            if (src.width() < 16 || src.height() < 16) return
            val long = 512
            val aw = if (src.width() >= src.height()) long else long * src.width() / src.height()
            val ah = if (src.width() >= src.height()) long * src.height() / src.width() else long
            val ab = anaBmp.let { if (it == null || it.width != aw || it.height != ah) Bitmap.createBitmap(aw, ah, Bitmap.Config.ARGB_8888).also { b -> anaBmp = b; anaCanvas = Canvas(b) } else it }
            anaCanvas!!.drawBitmap(fb, src, Rect(0, 0, aw, ah), filterPaint)
            busy.set(true)
            lastSubmit = now
            analysisExec.execute { analyze(ab, reg, now) }
        } catch (e: Throwable) {
            Log.e(TAG, "onImage", e)
        } finally {
            img.close()
        }
    }

    private fun updateRegion(fb: Bitmap, w: Int, h: Int) {
        val sw = 54; val sh = (54L * h / w).toInt().coerceAtLeast(32)
        val sb = smallBmp.let { if (it == null || it.width != sw || it.height != sh) Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888).also { b -> smallBmp = b } else it }
        Canvas(sb).drawBitmap(fb, Rect(0, 0, w, h), Rect(0, 0, sw, sh), filterPaint)
        val px = IntArray(sw * sh); sb.getPixels(px, 0, sw, 0, 0, sw, sh)
        region.update(ClassicCv.luma(px), sw, sh, w.toFloat() / h)
    }

    // ---------------- 分析线程 ----------------

    private fun analyze(bmp: Bitmap, reg: PreviewRegionDetector.Region, t: Long) {
        try {
            val thermal = getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
            val hot = thermal >= PowerManager.THERMAL_STATUS_MODERATE
            var a = vision.analyze(bmp)
            // 全屏画幅下排除叠加在预览上的相机控件区域（快门、模式条、顶部图标）
            if (reg.rect == NRect.FULL) a = a.copy(subjects = a.subjects.filter {
                it.box.area > 0.12f || it.box.cy in reg.uiMaskTop..reg.uiMaskBottom
            })
            blackFrames = if (a.brightness < 0.012f) blackFrames + 1 else 0
            a = a.copy(horizonDeg = imuTilt(a))
            val r0 = SystemClock.elapsedRealtime()
            val g = guidance.update(a)
            val recoMs = SystemClock.elapsedRealtime() - r0
            minIntervalMs = when (g.state) {
                AssistState.ALIGNED -> 220L
                AssistState.GUIDING, AssistState.TARGET_LOCKED -> 60L
                else -> 100L
            } * (if (hot) 2 else 1)
            frames++; fpsCount++
            val now = SystemClock.elapsedRealtime()
            if (now - fpsWindowStart > 1000) { fps = fpsCount * 1000f / (now - fpsWindowStart); fpsCount = 0; fpsWindowStart = now }
            val err = if (blackFrames > 15) "取景画面为黑屏：相机可能不在前台，或画面受系统保护" else vision.loadError
            val d = diag.value.copy(
                state = g.state.name, inputW = bmp.width, inputH = bmp.height, preview = reg.aspectName,
                inferMs = a.inferenceMs, recoMs = recoMs, fps = fps, error = err, frames = frames,
                subject = a.subjects.joinToString { "${it.label}(${"%.2f".format(it.score)})" },
                target = g.target?.let { "%.2f,%.2f %.2f×%.2f".format(it.cx, it.cy, it.w, it.h) } ?: "-",
                reason = listOfNotNull(g.scene, g.rule, g.text.takeIf { it.isNotEmpty() }).joinToString(" · "),
                degrade = if (hot) "温度偏高：分析频率减半" else "", scene = a.scene.zh,
            )
            diag.value = d
            main.post {
                if (!paused && contentVisible) overlay.render(g, reg, if (prefs.mode == com.frameai.core.OverlayMode.DEBUG) d else null, err)
                if (g.haptic && prefs.haptics) tick()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "analyze", e)
            diag.value = diag.value.copy(state = "ERROR", error = e.javaClass.simpleName + ": " + e.message)
        } finally {
            busy.set(false)
        }
    }

    /** 手机横滚角（IMU），换算成“画面地平线倾角”：手机顺时针歪 θ，画面地平线就逆时针歪 θ。 */
    private fun imuTilt(a: SceneAnalysis): Float? {
        if (!hasGrav) return a.horizonDeg
        val (ax, ay, az) = Triple(grav[0], grav[1], grav[2])
        val g = sqrt(ax * ax + ay * ay + az * az)
        if (g < 1f || abs(az) / g > 0.7f) return null // 俯拍 / 仰拍时水平仪无意义
        if (a.scene == SceneType.FOOD || a.scene == SceneType.OBJECT) return null
        val rollCw = Math.toDegrees(atan2(-ax.toDouble(), ay.toDouble())).toFloat()
        if (abs(rollCw) > 30f) return null // 横拍或刻意倾斜
        return -rollCw
    }

    override fun onSensorChanged(e: SensorEvent) {
        val k = 0.15f
        for (i in 0..2) grav[i] = grav[i] + k * (e.values[i] - grav[i])
        hasGrav = true
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** 原生相机预览持续刷新；超过 0.8 秒没有新帧，说明画面静止（例如回到了桌面），隐藏引导。 */
    private val watchdog = object : Runnable {
        override fun run() {
            if (mp == null) return
            val idle = SystemClock.elapsedRealtime() - lastFrameAt
            if (idle > 800 && !paused) overlay.hideGuides("")
            main.postDelayed(this, 400)
        }
    }

    private fun togglePause() {
        paused = !paused
        if (paused) { guidance.pause(); overlay.hideGuides("已暂停") } else guidance.resume()
        overlay.setPaused(paused)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun tick() {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        v?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
    }

    private fun fail(msg: String) { diag.value = diag.value.copy(state = "ERROR", error = msg) }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(): Notification {
        fun svc(action: String, req: Int) = PendingIntent.getService(this, req,
            Intent(this, AssistantService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(if (paused) "已暂停" else getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(if (paused) R.string.action_resume else R.string.action_pause), svc(ACTION_PAUSE, 1)).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop), svc(ACTION_STOP, 2)).build())
            .build()
    }

    private fun requestTileUpdate() {
        runCatching { TileService.requestListeningState(this, ComponentName(this, AssistantTileService::class.java)) }
    }

    // ---------------- 释放 ----------------

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        runCatching { overlay.remove() }
        sm?.unregisterListener(this)
        runCatching { vd?.release() }; vd = null
        runCatching { mp?.unregisterCallback(projectionCallback); mp?.stop() }; mp = null
        captureHandler.post {
            runCatching { reader?.setOnImageAvailableListener(null, null); reader?.close() }; reader = null
            frameBmp?.recycle(); frameBmp = null; smallBmp?.recycle(); smallBmp = null
        }
        captureThread.quitSafely()
        analysisExec.execute { runCatching { vision.close() }; anaBmp = null }
        analysisExec.shutdown()
        running.value = false
        diag.value = Diag(state = "IDLE")
        requestTileUpdate()
        super.onDestroy()
    }
}
