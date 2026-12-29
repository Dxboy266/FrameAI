package com.frameai.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.WindowManager
import com.frameai.core.NRect
import com.frameai.core.OverlayMode
import com.frameai.core.Prefs
import com.frameai.guidance.Action
import com.frameai.guidance.AssistState
import com.frameai.guidance.GuidanceFrame
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 引导图层：推荐构图（四角框）、当前中心（圆环 + 进度弧）、目标中心（强调色圆点）、方向线、一句话提示。
 * 数据以分析频率（约 10~15 Hz）到达，绘制按屏幕刷新率平滑插值。
 */
class GuideView(ctx: Context, private val prefs: Prefs) : View(ctx) {

    private val dp = resources.displayMetrics.density
    private val white = Color.WHITE
    private val accent = Color.rgb(255, 194, 74)
    private val green = Color.rgb(52, 199, 89)

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.argb(90, 0, 0, 0) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = white; textSize = 15 * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = white; textSize = 11 * dp; typeface = android.graphics.Typeface.MONOSPACE }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val dash = DashPathEffect(floatArrayOf(4 * dp, 5 * dp), 0f)

    private var frame: GuidanceFrame? = null
    private var preview = NRect.FULL
    private var uiTop = 0.08f
    private var dTarget: NRect? = null
    private var dSubject: NRect? = null
    private var dProgress = 0f
    private var message: String? = null
    private var diag: String? = null
    private val loc = IntArray(2)

    fun setFrame(f: GuidanceFrame, previewRect: NRect, maskTop: Float, diagText: String?, error: String?) {
        frame = f; preview = previewRect; uiTop = maskTop; diag = diagText; message = error
        if (f.target == null) dTarget = null else if (dTarget == null) dTarget = f.target
        if (f.subject == null) dSubject = null else if (dSubject == null) dSubject = f.subject
        postInvalidateOnAnimation()
    }

    fun clear(msg: String) {
        frame = null; dTarget = null; dSubject = null; dProgress = 0f
        message = msg.ifEmpty { null }; diag = null
        invalidate()
    }

    // 屏幕像素尺寸（采集帧与屏幕一一对应）
    private fun screen(): Pair<Int, Int> {
        val b = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    override fun onDraw(c: Canvas) {
        getLocationOnScreen(loc)
        val (sw, sh) = screen()
        fun x(nx: Float) = (preview.l + nx * preview.w) * sw - loc[0]
        fun y(ny: Float) = (preview.t + ny * preview.h) * sh - loc[1]
        val mode = prefs.mode
        val f = frame
        var animating = false

        // 平滑插值
        f?.target?.let { t -> dTarget = dTarget?.lerp(t, 0.22f) ?: t; if (!close(dTarget!!, t)) animating = true }
        f?.subject?.let { s -> dSubject = dSubject?.lerp(s, 0.3f) ?: s; if (!close(dSubject!!, s)) animating = true }
        val p = f?.progress ?: 0f
        dProgress += (p - dProgress) * 0.2f
        if (abs(dProgress - p) > 0.005f) animating = true

        val aligned = f?.state == AssistState.ALIGNED || f?.action == Action.GOOD
        val main = if (aligned) green else white

        if (f != null) {
            // 主体（标准模式：淡色四角；调试模式：完整框）
            dSubject?.let { s ->
                if (mode != OverlayMode.MINIMAL) {
                    stroke.color = Color.argb(if (mode == OverlayMode.DEBUG) 200 else 110, 255, 255, 255)
                    stroke.strokeWidth = 1.2f * dp; stroke.pathEffect = if (mode == OverlayMode.DEBUG) null else dash
                    corners(c, RectF(x(s.l), y(s.t), x(s.r), y(s.b)), 0.18f, stroke, null)
                    stroke.pathEffect = null
                }
            }
            // 推荐构图框
            dTarget?.let { t ->
                val r = RectF(x(t.l), y(t.t), x(t.r), y(t.b))
                stroke.color = main; stroke.strokeWidth = 2.4f * dp; shadow.strokeWidth = 4.5f * dp
                corners(c, r, 0.14f, stroke, shadow)
                // 建议倍率
                f.zoomSuggest?.let { z ->
                    val label = (if (z % 1f == 0f) "${z.toInt()}" else "%.1f".format(z)) + "×"
                    chip(c, label, r.left + 8 * dp, r.top + 8 * dp)
                }
                // 当前中心 → 目标中心
                val cx = x(0.5f); val cy = y(0.5f)
                val tx = r.centerX(); val ty = r.centerY()
                val dist = hypot(tx - cx, ty - cy)
                if (!aligned && dist > 18 * dp) {
                    stroke.color = Color.argb(200, 255, 255, 255); stroke.strokeWidth = 1.6f * dp; stroke.pathEffect = dash
                    c.drawLine(cx, cy, tx, ty, stroke); stroke.pathEffect = null
                    arrowHead(c, cx, cy, tx, ty)
                }
                fill.color = if (aligned) green else accent
                c.drawCircle(tx, ty, 5 * dp, fill)
                // 当前中心圆环 + 进度弧
                stroke.color = main; stroke.strokeWidth = 2f * dp
                c.drawCircle(cx, cy, 14 * dp, shadow.apply { strokeWidth = 3.5f * dp })
                c.drawCircle(cx, cy, 14 * dp, stroke)
                if (dProgress > 0.02f) {
                    stroke.color = if (aligned) green else accent; stroke.strokeWidth = 3f * dp
                    c.drawArc(RectF(cx - 19 * dp, cy - 19 * dp, cx + 19 * dp, cy + 19 * dp), -90f, 360f * dProgress, false, stroke)
                }
            }
        }

        // 一句话提示（极简模式只在对齐时出现）
        val hint = message ?: f?.text?.takeIf { it.isNotEmpty() && (mode != OverlayMode.MINIMAL || aligned) }
        if (hint != null) {
            val icon = when (f?.action) { Action.ROTATE_CW -> "↻ "; Action.ROTATE_CCW -> "↺ "; Action.PAN_LEFT -> "← "; Action.PAN_RIGHT -> "→ "; Action.TILT_UP -> "↑ "; Action.TILT_DOWN -> "↓ "; Action.ZOOM_IN -> "⊕ "; else -> "" }
            val s = icon + hint
            val top = maxOf(preview.t, uiTop) * sh - loc[1] + 20 * dp
            val w = text.measureText(s) + 28 * dp
            val cx = sw / 2f - loc[0]
            pill.color = if (aligned) Color.argb(170, 20, 120, 50) else Color.argb(150, 0, 0, 0)
            c.drawRoundRect(RectF(cx - w / 2, top, cx + w / 2, top + 34 * dp), 17 * dp, 17 * dp, pill)
            c.drawText(s, cx, top + 23 * dp, text)
        }

        // 调试信息
        if (mode == OverlayMode.DEBUG && diag != null) {
            val lines = diag!!.split('\n')
            val top = maxOf(preview.t, uiTop) * sh - loc[1] + 64 * dp
            pill.color = Color.argb(140, 0, 0, 0)
            c.drawRoundRect(RectF(8 * dp, top, sw * 0.72f, top + (lines.size * 14 + 10) * dp), 8 * dp, 8 * dp, pill)
            lines.forEachIndexed { i, l -> c.drawText(l, 14 * dp, top + (16 + i * 14) * dp, small) }
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun close(a: NRect, b: NRect) = abs(a.l - b.l) + abs(a.t - b.t) + abs(a.r - b.r) + abs(a.b - b.b) < 0.002f

    /** 只绘制四个角，避免在画面上留下长直线（全屏共享时会被重新采集）。 */
    private fun corners(c: Canvas, r: RectF, frac: Float, p: Paint, sh: Paint?) {
        val len = min(r.width(), r.height()) * frac
        val path = Path().apply {
            moveTo(r.left, r.top + len); lineTo(r.left, r.top); lineTo(r.left + len, r.top)
            moveTo(r.right - len, r.top); lineTo(r.right, r.top); lineTo(r.right, r.top + len)
            moveTo(r.right, r.bottom - len); lineTo(r.right, r.bottom); lineTo(r.right - len, r.bottom)
            moveTo(r.left + len, r.bottom); lineTo(r.left, r.bottom); lineTo(r.left, r.bottom - len)
        }
        sh?.let { c.drawPath(path, it) }
        c.drawPath(path, p)
    }

    private fun arrowHead(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        val a = atan2(y1 - y0, x1 - x0)
        val mx = x0 + (x1 - x0) * 0.55f; val my = y0 + (y1 - y0) * 0.55f
        val l = 9 * dp
        val path = Path().apply {
            moveTo(mx - l * cos(a - 0.5f), my - l * sin(a - 0.5f)); lineTo(mx, my); lineTo(mx - l * cos(a + 0.5f), my - l * sin(a + 0.5f))
        }
        stroke.color = white; stroke.strokeWidth = 2f * dp
        c.drawPath(path, stroke)
    }

    private fun chip(c: Canvas, label: String, x: Float, y: Float) {
        val w = text.measureText(label) + 16 * dp
        pill.color = Color.argb(160, 0, 0, 0)
        c.drawRoundRect(RectF(x, y, x + w, y + 26 * dp), 13 * dp, 13 * dp, pill)
        val old = text.color; text.color = accent
        c.drawText(label, x + w / 2, y + 18 * dp, text); text.color = old
    }
}
