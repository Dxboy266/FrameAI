package com.frameai.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import com.frameai.capture.AssistantService
import com.frameai.core.PreviewRegionDetector
import com.frameai.core.Prefs
import com.frameai.guidance.GuidanceFrame

/**
 * 管理两个悬浮窗口：
 * 1. 全屏引导层：FLAG_NOT_TOUCHABLE + 窗口 alpha ≤ 系统允许的最大遮挡不透明度（默认 0.8），
 *    满足 Android 12+ 不可信触摸规则，触摸 / 双指缩放 / 滑动切换模式全部传给原生相机。
 * 2. 小型控制按钮（约 40dp，放在屏幕左侧中部，避开快门与模式条）：点按刷新构图，长按暂停 / 继续。
 */
class OverlayController(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onRefresh: () -> Unit,
    private val onTogglePause: () -> Unit,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var guide: GuideView? = null
    private var bubble: BubbleView? = null

    fun show() {
        if (guide != null) return
        val maxAlpha = if (Build.VERSION.SDK_INT >= 31)
            ctx.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch else 0.8f
        val gv = GuideView(ctx, prefs)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            alpha = minOf(0.8f, maxAlpha)
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            title = "FrameAI-Guide"
        }
        wm.addView(gv, lp)
        guide = gv

        val size = (40 * ctx.resources.displayMetrics.density).toInt()
        val bv = BubbleView(ctx)
        val blp = WindowManager.LayoutParams(size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            x = (6 * ctx.resources.displayMetrics.density).toInt()
            y = -(ctx.resources.displayMetrics.heightPixels * 0.08f).toInt()
            title = "FrameAI-Control"
        }
        bv.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CONFIRM); onRefresh() }
        bv.setOnLongClickListener { it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onTogglePause(); true }
        bv.contentDescription = "取景：点按刷新构图，长按暂停"
        wm.addView(bv, blp)
        bubble = bv
    }

    fun render(g: GuidanceFrame, reg: PreviewRegionDetector.Region, d: AssistantService.Diag?, err: String?) {
        guide?.setFrame(g, reg.rect, reg.uiMaskTop, d?.let { format(it) }, err)
    }

    fun hideGuides(msg: String) { guide?.clear(msg) }

    fun setPaused(p: Boolean) { bubble?.paused = p; bubble?.invalidate() }

    fun remove() {
        guide?.let { runCatching { wm.removeViewImmediate(it) } }; guide = null
        bubble?.let { runCatching { wm.removeViewImmediate(it) } }; bubble = null
    }

    private fun format(d: AssistantService.Diag) = buildString {
        appendLine("来源 ${d.source}  画幅 ${d.preview}")
        appendLine("采集 ${d.captureW}×${d.captureH}  分析 ${d.inputW}×${d.inputH}")
        appendLine("模型 ${d.delegate}")
        appendLine("推理 ${d.inferMs}ms  推荐 ${d.recoMs}ms  ${"%.1f".format(d.fps)} fps")
        appendLine("状态 ${d.state}  场景 ${d.scene}")
        appendLine("主体 ${d.subject.take(48)}")
        appendLine("目标 ${d.target}")
        appendLine("原因 ${d.reason.take(40)}")
        if (d.degrade.isNotEmpty()) append("降级 ${d.degrade}")
    }.trimEnd()

    @SuppressLint("ViewConstructor")
    private class BubbleView(ctx: Context) : View(ctx) {
        var paused = false
        private val dp = ctx.resources.displayMetrics.density
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0) }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * dp }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 194, 74) }
        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = width / 2f
            c.drawCircle(cx, cy, r, bg)
            if (paused) {
                fg.style = Paint.Style.FILL
                c.drawRect(cx - 6 * dp, cy - 7 * dp, cx - 2 * dp, cy + 7 * dp, fg)
                c.drawRect(cx + 2 * dp, cy - 7 * dp, cx + 6 * dp, cy + 7 * dp, fg)
                fg.style = Paint.Style.STROKE
            } else {
                c.drawCircle(cx, cy, r * 0.5f, fg)
                c.drawCircle(cx, cy, r * 0.18f, dot)
            }
        }
    }
}
