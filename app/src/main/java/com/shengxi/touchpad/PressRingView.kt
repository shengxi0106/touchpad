package com.shengxi.touchpad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.min

/**
 * 长按蓄力环：光标外围的一圈进度，走满表示「按住已经生效，现在可以拖了」。
 *
 * 为什么要画在被控端：按住之后的这段等待不是网络等待，而是**被控系统自己**的
 * 长按判定（按满 500ms 才认长按）。被控端手里就有这个时钟，环走满的那一帧
 * 和"真的能拖"是同一时刻，不会因为 WiFi 抖动而提前或延后。
 * 控制端（手机 App / 网页）可以画一个近似的环，但它只是这条时间的复制品。
 *
 * 三种状态：
 *  蓄力（progress 0→1）：强调色圆弧顺时针走满，轨道淡淡地托着；
 *  锁定（locked 0→1）：走满后环收细、褪成低透明度的绿，表示"一直按着呢"；
 *  余晖（burst 1→0）：走满那一下向外扩散一圈，给一个明确的"咔哒"感。
 */
class PressRingView(context: Context) : View(context) {

    /** 蓄力进度 0..1。 */
    var progress: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** 走满之后的收敛程度 0..1，用来把环收细降温。 */
    var locked: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** 走满瞬间的扩散余晖 1..0。 */
    var burst: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val baseStroke = 2.4f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = baseStroke
        color = Color.WHITE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = baseStroke
        strokeCap = Paint.Cap.ROUND
        color = ACCENT
    }
    private val burstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = OK
    }
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        // 留出线宽的一半，环线才不会被 view 边界切掉
        val baseR = min(width, height) / 2f - baseStroke - density
        if (baseR <= 1f) return

        if (burst > 0f) {
            // 从环上向外扩散，越远越淡
            val r = baseR * (1f + 0.30f * (1f - burst))
            burstPaint.alpha = (140f * burst).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, r, burstPaint)
        }

        // 轨道只在蓄力阶段可见；锁定之后环已经成形，留着轨道反而显脏
        val trackAlpha = (255f * (1f - locked) * 0.22f).toInt()
        if (trackAlpha > 0) {
            trackPaint.alpha = trackAlpha
            canvas.drawCircle(cx, cy, baseR, trackPaint)
        }

        if (progress <= 0f) return
        val k = locked
        fillPaint.strokeWidth = baseStroke * (1f - 0.32f * k)
        fillPaint.alpha = (255f * (1f - 0.52f * k)).toInt().coerceIn(0, 255)
        fillPaint.color = blend(ACCENT, OK, k)
        val r = baseR * (1f - 0.10f * k)
        if (progress >= 1f) {
            // 整圆用 drawCircle 而不是 360° 的 arc：arc 首尾会在连接处留一道细缝
            canvas.drawCircle(cx, cy, r, fillPaint)
        } else {
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcRect, -90f, 360f * progress, false, fillPaint)
        }
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        if (t <= 0f) return from
        if (t >= 1f) return to
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.rgb(r, g, b)
    }

    companion object {
        /** 与网页版、手机端共用的强调色，见 assets/touchpad.html 的 --accent。 */
        private val ACCENT = Color.parseColor("#7B8CFF")
        private val OK = Color.parseColor("#37D399")
    }
}
