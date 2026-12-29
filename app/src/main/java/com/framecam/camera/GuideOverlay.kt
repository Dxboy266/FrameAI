package com.framecam.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SweepGradient
import android.view.View
import com.framecam.core.NRect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * 取景引导层（坐标为预览区域内的归一化坐标）：
 * 黄色四角 +「拍照主体」标签、渐变描边的推荐取景框、对准用的彩色圆环 + 屏幕中心白点。
 * 数据以分析频率到达，绘制按屏幕刷新率平滑过渡。
 */
class GuideOverlay(ctx: Context) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val yellow = Color.rgb(255, 201, 60)
    private val rainbow = intArrayOf(Color.rgb(94, 234, 212), Color.rgb(125, 160, 255), Color.rgb(196, 130, 255),
        Color.rgb(255, 140, 170), Color.rgb(255, 196, 110), Color.rgb(94, 234, 212))

    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = yellow }
    private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = yellow }
    private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(45, 32, 0); textSize = 11 * dp; isFakeBoldText = true }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 9 * dp; alpha = 70 }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4.5f * dp }
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 94, 234, 212) }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; setShadowLayer(4 * dp, 0f, 0f, Color.argb(140, 0, 0, 0)) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.argb(190, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(5 * dp, 5 * dp), 0f)
    }

    private var subject: NRect? = null
    private var target: NRect? = null
    private var showRing = false
    private var aligned = false
    private var dSubject: NRect? = null
    private var dTarget: NRect? = null

    fun update(subject: NRect?, target: NRect?, showRing: Boolean, aligned: Boolean) {
        this.subject = subject; this.target = target; this.showRing = showRing; this.aligned = aligned
        if (subject == null) dSubject = null
        if (target == null) dTarget = null
        postInvalidateOnAnimation()
    }

    private fun px(r: NRect) = RectF(r.l * width, r.t * height, r.r * width, r.b * height)
    private fun close(a: NRect, b: NRect) = abs(a.l - b.l) + abs(a.t - b.t) + abs(a.r - b.r) + abs(a.b - b.b) < 0.002f

    override fun onDraw(c: Canvas) {
        var animating = false
        subject?.let { s -> dSubject = dSubject?.lerp(s, 0.35f) ?: s; if (!close(dSubject!!, s)) animating = true }
        target?.let { t -> dTarget = dTarget?.lerp(t, 0.25f) ?: t; if (!close(dTarget!!, t)) animating = true }

        // 主体几乎占满画面时，角标只会压在预览四角，没有意义
        dSubject?.takeIf { it.area < 0.7f }?.let { drawSubject(c, px(it)) }
        dTarget?.let { t ->
            val r = px(t)
            val g = SweepGradient(r.centerX(), r.centerY(), rainbow, null)
            frame.shader = g; glow.shader = g
            val rad = 18 * dp
            c.drawRoundRect(r, rad, rad, glow)
            c.drawRoundRect(r, rad, rad, frame)
            if (showRing) {
                val cx = width / 2f; val cy = height / 2f
                val tx = r.centerX(); val ty = r.centerY()
                if (hypot(tx - cx, ty - cy) > 22 * dp) c.drawLine(cx, cy, tx, ty, line)
                val rr = 20 * dp
                if (aligned) c.drawCircle(tx, ty, rr, ringFill)
                ring.shader = SweepGradient(tx, ty, rainbow, null)
                c.drawCircle(tx, ty, rr, ring)
                c.drawCircle(cx, cy, 6.5f * dp, dot)
            }
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun drawSubject(c: Canvas, r: RectF) {
        val len = min(min(r.width(), r.height()) * 0.22f, 30 * dp)
        val p = Path().apply {
            moveTo(r.left, r.top + len); lineTo(r.left, r.top); lineTo(r.left + len, r.top)
            moveTo(r.right - len, r.top); lineTo(r.right, r.top); lineTo(r.right, r.top + len)
            moveTo(r.right, r.bottom - len); lineTo(r.right, r.bottom); lineTo(r.right - len, r.bottom)
            moveTo(r.left + len, r.bottom); lineTo(r.left, r.bottom); lineTo(r.left, r.bottom - len)
        }
        c.drawPath(p, corner)
        val label = "拍照主体"
        val tw = tagText.measureText(label) + 14 * dp; val th = 20 * dp
        // 顶部居中留给提示语：标签放在框的左上角；框外放不下（会碰到提示语）时放进框内
        val above = r.top - th - 6 * dp > 64 * dp
        val y = if (above) r.top - th - 6 * dp else r.top + 8 * dp
        val x = (if (above) r.left else r.left + 8 * dp).coerceIn(4 * dp, width - tw - 4 * dp)
        c.drawRoundRect(RectF(x, y, x + tw, y + th), th / 2, th / 2, tagBg)
        c.drawText(label, x + 7 * dp, y + th * 0.7f, tagText)
    }
}
