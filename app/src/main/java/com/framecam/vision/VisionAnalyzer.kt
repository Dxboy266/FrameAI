package com.framecam.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.framecam.core.NRect
import com.framecam.core.SceneAnalysis
import com.framecam.core.SceneType
import com.framecam.core.Subject
import com.framecam.core.SubjectKind
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker

/**
 * 端侧视觉分析：MediaPipe 物体检测（EfficientDet-Lite0, COCO 80 类）+ 人脸检测（BlazeFace）
 * + 人体姿态（Pose Landmarker Lite）+ 经典 CV（地平线 / 显著性 / 复杂度 / 亮度）。
 * 与图像来源无关：输入任意 ARGB_8888 Bitmap（屏幕采集帧、相册图片、视频帧）。
 */
class VisionAnalyzer(private val ctx: Context) : AutoCloseable {

    var delegateInfo = ""; private set
    var stageTiming = ""; private set
    var loadError: String? = null; private set
    private var detector: ObjectDetector? = null
    private var face: FaceDetector? = null
    private var pose: PoseLandmarker? = null
    private var lastTs = 0L

    /** VIDEO 模式要求同一实例的时间戳严格递增。 */
    private fun nextTimestamp(): Long {
        val t = SystemClock.uptimeMillis()
        lastTs = if (t > lastTs) t else lastTs + 1
        return lastTs
    }

    fun load(): Boolean {
        loadError = null
        val parts = ArrayList<String>()
        // int8 量化模型只用 CPU：真机上 GPU 委托能创建成功，但每次推理都报
        // "ToTensorConverter: input data size does not match expected size"（模拟器上 GPU 创建即失败，所以之前没暴露）
        detector = tryBoth("efficientdet_lite0.tflite", parts, listOf(Delegate.CPU)) { base ->
            ObjectDetector.createFromOptions(ctx, ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(base).setRunningMode(RunningMode.VIDEO).setMaxResults(10).setScoreThreshold(0.35f).build())
        }
        face = tryBoth("blaze_face_short_range.tflite", parts) { base ->
            FaceDetector.createFromOptions(ctx, FaceDetector.FaceDetectorOptions.builder()
                .setBaseOptions(base).setRunningMode(RunningMode.VIDEO).setMinDetectionConfidence(0.5f).build())
        }
        // GPU 模型逐个空跑一次，等 MediaPipe 内部 GL 线程把委托/着色器编译完再建下一个，避免并发编译触发驱动 SIGBUS
        warmupFace()
        pose = tryBoth("pose_landmarker_lite.task", parts) { base ->
            PoseLandmarker.createFromOptions(ctx, PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(base).setRunningMode(RunningMode.VIDEO).setNumPoses(1).build())
        }
        warmupPose()
        delegateInfo = parts.joinToString("  ")
        if (detector == null) loadError = "主体检测模型加载失败"
        return detector != null
    }

    private fun <T> tryBoth(asset: String, info: MutableList<String>, delegates: List<Delegate> = listOf(Delegate.GPU, Delegate.CPU), make: (BaseOptions) -> T): T? {
        for (d in delegates) {
            try {
                val t = make(BaseOptions.builder().setModelAssetPath(asset).setDelegate(d).build())
                info += "${asset.substringBefore('.')}:${d.name}"
                return t
            } catch (e: Throwable) {
                Log.w(TAG, "load $asset on $d failed: ${e.message}")
            }
        }
        info += "${asset.substringBefore('.')}:失败"
        return null
    }

    private fun warmupFace() {
        val f = face ?: return
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val img = BitmapImageBuilder(bmp).build()
        runCatching { f.detectForVideo(img, nextTimestamp()) }
            .onFailure { Log.w(TAG, "face warmup failed: ${it.message}") }
        bmp.recycle()
    }

    private fun warmupPose() {
        val p = pose ?: return
        val bmp = Bitmap.createBitmap(192, 256, Bitmap.Config.ARGB_8888)
        val img = BitmapImageBuilder(bmp).build()
        runCatching { p.detectForVideo(img, nextTimestamp()) }
            .onFailure { Log.w(TAG, "pose warmup failed: ${it.message}") }
        bmp.recycle()
    }

    /** 在后台线程调用。bitmap 建议长边 ≤ 640。 */
    fun analyze(bmp: Bitmap, smallW: Int = 96): SceneAnalysis {
        val t0 = SystemClock.elapsedRealtime()
        val W = bmp.width.toFloat(); val H = bmp.height.toFloat()
        val img = BitmapImageBuilder(bmp).build()

        val subjects = ArrayList<Subject>()
        val ts = nextTimestamp()
        val t1 = SystemClock.elapsedRealtime()
        detector?.detectForVideo(img, ts)?.detections()?.forEach { d ->
            val c = d.categories().firstOrNull() ?: return@forEach
            val bb = d.boundingBox()
            val box = NRect(bb.left / W, bb.top / H, bb.right / W, bb.bottom / H).clamp()
            if (box.area < 0.004f) return@forEach
            subjects += Subject(kindOf(c.categoryName()), c.categoryName(), box, c.score())
        }
        val t2 = SystemClock.elapsedRealtime()
        // 人脸：归属到包含它的人物框
        val faces = face?.detectForVideo(img, ts)?.detections()?.map {
            val bb = it.boundingBox(); NRect(bb.left / W, bb.top / H, bb.right / W, bb.bottom / H).clamp()
        } ?: emptyList()
        val t3 = SystemClock.elapsedRealtime()
        val persons = subjects.filter { it.kind == SubjectKind.PERSON }
        // 姿态：只有单人时运行，节省算力
        var kps: List<Pair<Float, Float>>? = null
        var vis: List<Float>? = null
        if (persons.size == 1 && pose != null) {
            pose!!.detectForVideo(img, ts).landmarks().firstOrNull()?.let { lm ->
                kps = lm.map { it.x() to it.y() }
                vis = lm.map { it.visibility().orElse(0f) }
            }
        }
        val t4 = SystemClock.elapsedRealtime()
        val merged = subjects.map { s ->
            if (s.kind != SubjectKind.PERSON) s else {
                val f = faces.filter { s.box.contains(it, 0.03f) }.maxByOrNull { it.area }
                s.copy(face = f, keypoints = if (persons.size == 1) kps else null)
            }
        }.toMutableList()
        // 人物框没被检测到、但人脸存在（例如近距离特写）
        if (persons.isEmpty()) faces.filter { it.area > 0.01f }.forEach { f ->
            val box = NRect(f.l - f.w * 0.8f, f.t - f.h * 0.4f, f.r + f.w * 0.8f, f.b + f.h * 2.2f).clamp()
            merged += Subject(SubjectKind.PERSON, "person", box, 0.6f, face = f)
        }

        // 经典 CV（降采样）
        val sh = (smallW * H / W).toInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(bmp, smallW, sh, true)
        val px = IntArray(smallW * sh); small.getPixels(px, 0, smallW, 0, 0, smallW, sh)
        if (small !== bmp) small.recycle()
        val st = ClassicCv.analyze(px, smallW, sh, merged.map { it.box })

        val scene = classify(merged, st, vis)
        val t5 = SystemClock.elapsedRealtime()
        stageTiming = "setup=${t1 - t0} det=${t2 - t1} face=${t3 - t2} pose=${t4 - t3} cv=${t5 - t4}"
        return SceneAnalysis(
            frameW = bmp.width, frameH = bmp.height, subjects = merged, scene = scene,
            horizonDeg = st.horizon?.deg, horizonY = st.horizon?.y,
            saliencyCenter = st.saliency, clutter = st.clutter, brightness = st.brightness,
            inferenceMs = SystemClock.elapsedRealtime() - t0,
        )
    }

    override fun close() {
        detector?.close(); face?.close(); pose?.close()
        detector = null; face = null; pose = null
    }

    companion object {
        private const val TAG = "FrameCam.Vision"
        private val PETS = setOf("dog", "cat", "bird", "horse", "sheep", "cow")
        private val CARS = setOf("car", "truck", "bus", "motorcycle", "bicycle", "train", "boat", "airplane")
        private val FOOD = setOf("banana", "apple", "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "bowl", "cup", "wine glass")

        fun kindOf(label: String) = when (label) {
            "person" -> SubjectKind.PERSON
            in PETS -> SubjectKind.PET
            in CARS -> SubjectKind.CAR
            in FOOD -> SubjectKind.FOOD
            else -> SubjectKind.OBJECT
        }

        /** 场景判定：基于真实检测结果的规则组合。 */
        fun classify(subjects: List<Subject>, st: ClassicCv.Stats, poseVis: List<Float>?): SceneType {
            val persons = subjects.filter { it.kind == SubjectKind.PERSON && it.box.area > 0.015f }
            if (persons.size >= 2) return SceneType.GROUP
            if (persons.size == 1) {
                val p = persons[0]
                // 脚踝（27/28）可见且在画面内 → 全身；否则半身
                val ankles = poseVis?.let { (it.getOrElse(27) { 0f } + it.getOrElse(28) { 0f }) / 2f } ?: 0f
                val full = if (poseVis != null) ankles > 0.5f else (p.box.h > 0.6f && p.box.b < 0.97f)
                return if (full) SceneType.PORTRAIT_FULL else SceneType.PORTRAIT_HALF
            }
            val main = subjects.maxByOrNull { it.box.area * it.score }
            if (main != null && main.box.area > 0.01f) return when (main.kind) {
                SubjectKind.PET -> SceneType.PET
                SubjectKind.CAR -> SceneType.CAR
                SubjectKind.FOOD -> SceneType.FOOD
                else -> SceneType.OBJECT
            }
            if (st.horizon != null) return SceneType.LANDSCAPE
            if (st.verticalLines > 0.45f) return SceneType.ARCHITECTURE
            return SceneType.UNKNOWN
        }
    }
}
