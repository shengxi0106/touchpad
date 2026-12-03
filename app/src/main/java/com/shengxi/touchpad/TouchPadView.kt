package com.shengxi.touchpad

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.LinearGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * 手机端触摸板。
 *
 * 单指：滑动 = 光标在当前位置**相对移动**（滑多远走多远，与手指落在手机哪里无关）；
 *      轻点 = 在光标当前位置点击；
 *      按住不动 = 长按；长按之后手指**不抬继续移动** = 拖拽（拖图标、拖选文字、拖进度条），
 *      抬手才松开。这条路径要求平板端"一直按着不放"，见 PadAccessibilityService 的 hold。
 * 双指：整体平移 = 让平板真正滑一下（滚列表、拖内容、从底部上滑返回桌面）；
 *      两指张开/捏合 = 缩放（看图片、放大网页），按下时就按两个指标谁先过门槛分派，
 *      中途不切换，否则滑列表时手指不自觉张开会把页面放大。
 *
 * 为什么是相对移动：绝对投影（手机坐标 → 平板坐标）会让光标跟着手指"跳"——
 * 手指换个地方按下，光标立刻瞬移过去。触摸板模型里光标是被控端自己的对象，
 * 只接受增量，位置完全由历史滑动累积，这才是手感对的原因。
 */
class TouchPadView(context: Context) : View(context) {
    companion object {
        private const val EDGE_BASE = 0.07f   // 摸着的时候四条边都有的底噪
        private const val EDGE_PEAK = 0.34f   // 最近那条边的上限，再高就刺眼
    }

    var onEvent: ((String) -> Unit)? = null

    /**
     * 强制"实时跟随"式双指（蓝牙模式用）。
     *
     * 「实时跟随」这个设置是给局域网调的：关掉它，双指就变成"抬手后滑一次"，
     * 平板那边反而更像原生的 fling。但蓝牙链路没有 fling，只有滚轮，
     * 关掉它就意味着滑的时候完全没反应、一抬手滚一大段 —— 所以蓝牙模式下无视
     * 这个设置，永远一帧一帧地发。
     */
    var forceLive = false

    // ---------------- 四边灯带 ----------------
    // 上下左右各一条贴在边上、往里很快衰减的光带。手离哪条边近，哪条就亮；
    // 越贴边越亮，待在中间时四条边只剩一点轮廓光。和网页版是同一套亮度曲线。
    //
    // 实现：四条边的渐变都是**静态** shader，每帧只改 paint.alpha（亮度），
    // 手指怎么动都不重建 shader，也不做逐像素运算。
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeShaders = arrayOfNulls<LinearGradient>(4)   // 上 下 左 右
    private var edgeBand = 0f
    private val edgeLevel = floatArrayOf(0f, 0f, 0f, 0f)        // 0..1，各自贴边程度
    private var edgeFade = 0f                                   // 按下淡入 / 抬手淡出
    private var edgeAnim: ValueAnimator? = null
    private val edgeClip = Path()

    private var candidate = false
    private var longFired = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L

    /** 累积但还没发出去的增量（按触摸区宽高归一化前，单位 px）。 */
    private var pendingDx = 0f
    private var pendingDy = 0f
    private var lastEmitAt = 0L

    /**
     * 本次按下（一次手势）的"世代号"和累计位移。
     *
     * 为什么不再只发增量：增量包一丢，那一段位移就永远丢了 —— UDP 掉一个包、
     * 或者中途队列满挤掉一帧，光标就少走几像素，越滑越落后于手指，表现出来
     * 就是"光标移动不通畅、发飘、一顿一顿"。
     *
     * 现在每包带的是"从按下到现在一共走了多少"，平板端记住已经消费了多少，
     * 两者的差才是这一包该走的距离。丢包完全无损：下一包自然把差额补齐。
     * 再加序号，乱序到达的旧包直接丢掉，不会让光标往回跳。
     */
    private var epoch = 0L
    private var seq = 0
    private var accX = 0f
    private var accY = 0f

    /**
     * 轻点容差（像素）。跟着设置里改，所以每次用的时候现算，
     * 不能在构造时缓存——否则改完设置要重启 App 才生效。
     */
    private val touchSlopPx: Float
        get() = Settings.tapSlopDp * resources.displayMetrics.density

    /**
     * 横向位移归一化基准：取触摸区**短边**。
     *
     * 手机转横屏后 width 会翻一倍多，若仍按 width 归一化，同样滑 100dp 光标只走
     * 竖屏时的一半 —— 转过去以后就像"推不动"了。短边在竖屏时正好等于 width
     * （行为和以前完全一样），横屏时等于 height，于是横屏下 X/Y 用的是同一个基准，
     * 横着滑和竖着滑的力度才不会突变。
     */
    private val refW: Float
        get() = min(width, height).coerceAtLeast(1).toFloat()

    /** 双指滑动状态 */
    private var twoFinger = false
    private var twoStartAt = 0L
    private var twoLastX = 0f
    private var twoLastY = 0f
    private var swipeDx = 0f
    private var swipeDy = 0f

    /**
     * 双指这次到底是"滑动"还是"缩放"。
     * 0 = 还没定，1 = 滑动，2 = 缩放。一旦定了整段手势不再改判。
     */
    private var twoMode = 0
    /** 起手时两指的间距（落指判定用）与上一次采样值（算每帧缩放比）。 */
    private var pinchBaseDist = 0f
    private var pinchLastDist = 0f
    /** 攒着的缩放比例，和位移一样攒够了再发包。 */
    private var pinchAccum = 1f
    private var lastPinchEmitAt = 0L

    /**
     * 长按后拖拽。
     *
     * 老做法是长按只发一个"按 600ms"的点击，抬手即结束——所以永远拖不动东西。
     * 现在长按一触发就让平板端**按住不放**（BH），之后手机继续移动就发 BD，
     * 平板上是同一根手指在滑；抬手才发 BE 松开。
     */
    private var holdChunkDx = 0f
    private var holdChunkDy = 0f
    private var holdMovedPx = 0f
    private var lastHoldEmitAt = 0L

    /** 长按拖拽的起手门槛：手在长按判定前后的细微抖动不应该把图标拖歪。 */
    private val dragStartPx: Float
        get() = 6f * resources.displayMetrics.density

    /**
     * 双指张/合到这个像素数才判定为缩放（20dp）。
     * 太小会在滑列表时被手指的自然张开误触发；太大又得捏很久才响应。
     */
    private val pinchStartPx: Float
        get() = 20f * resources.displayMetrics.density

    /**
     * 实时拖动状态。
     *
     * 以前是"抬手才滑一次"：手指在移动时平板纹丝不动，松手瞬间内容才跳一段，
     * 而且是一段匀速直线——手感又空又硬。现在把位移拆成约 40ms 的小块持续发出去，
     * 平板上是一根手指真的被按住在拖，松手时的最后速度还会留给系统算惯性。
     */
    private var liveDrag = false
    private var dragChunks = 0
    private var chunkDx = 0f
    private var chunkDy = 0f
    private var lastDragEmitAt = 0L

    /** 双指结束后剩下的那根手指继续移动时，不要拿去挪光标，避免光标猛跳。 */
    private var ignoreUntilUp = false

    private val handler = Handler(Looper.getMainLooper())
    private val longPress = Runnable {
        if (candidate && !longFired) {
            longFired = true
            // 不是"按一下"：让平板端从此刻开始保持按住，之后移动就是拖拽。
            // 只想要长按的用户抬手时，平板端会自己补足系统要求的最短时长。
            holdChunkDx = 0f
            holdChunkDy = 0f
            holdMovedPx = 0f
            lastHoldEmitAt = SystemClock.uptimeMillis()
            send("BH")
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val short = min(w, h).toFloat()
        if (short <= 0f) return
        // 灯带厚度和网页版一致：短边的 34%，不是整块铺开
        edgeBand = short * 0.34f
        val wf = w.toFloat()
        val hf = h.toFloat()
        // 边上最亮，往里 9% 还很亮、32% 基本没了；alpha 只表示形状，亮度全靠 paint.alpha
        val colors = intArrayOf(
            Color.argb(242, 150, 170, 255),
            Color.argb(97, 150, 170, 255),
            Color.argb(28, 150, 170, 255),
            Color.TRANSPARENT
        )
        val stops = floatArrayOf(0f, 0.09f, 0.32f, 1f)
        edgeShaders[0] = LinearGradient(0f, 0f, 0f, edgeBand, colors, stops, Shader.TileMode.CLAMP)
        edgeShaders[1] = LinearGradient(0f, hf, 0f, hf - edgeBand, colors, stops, Shader.TileMode.CLAMP)
        edgeShaders[2] = LinearGradient(0f, 0f, edgeBand, 0f, colors, stops, Shader.TileMode.CLAMP)
        edgeShaders[3] = LinearGradient(wf, 0f, wf - edgeBand, 0f, colors, stops, Shader.TileMode.CLAMP)
        // 和 bg_touchpad 的 22dp 圆角对齐，否则四角会糊出直角
        val r = resources.displayMetrics.density * 22f
        edgeClip.reset()
        edgeClip.addRoundRect(RectF(0f, 0f, wf, hf), r, r, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (edgeFade <= 0.004f || edgeBand <= 0f) return
        val save = canvas.save()
        canvas.clipPath(edgeClip)
        for (i in 0 until 4) {
            val shader = edgeShaders[i] ?: continue
            val level = EDGE_BASE + (EDGE_PEAK - EDGE_BASE) * edgeLevel[i]
            edgePaint.shader = shader
            edgePaint.alpha = (255f * level * edgeFade).toInt().coerceIn(0, 255)
            when (i) {
                0 -> canvas.drawRect(0f, 0f, width.toFloat(), edgeBand, edgePaint)
                1 -> canvas.drawRect(0f, height - edgeBand, width.toFloat(), height.toFloat(), edgePaint)
                2 -> canvas.drawRect(0f, 0f, edgeBand, height.toFloat(), edgePaint)
                else -> canvas.drawRect(width - edgeBand, 0f, width.toFloat(), height.toFloat(), edgePaint)
            }
        }
        canvas.restoreToCount(save)
    }

    /**
     * 按手指位置算四条边各自的亮度。
     *
     * 到某条边的距离 / (短边 × 0.62) 归一到 0..1，再取 1.8 次方：
     * 中段几乎不动，越靠近那条边涨得越快 —— 手感是"往上一压，上边慢慢亮起来"。
     */
    private fun aimEdges(x: Float, y: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val ref = min(w, h) * 0.62f
        edgeLevel[0] = edgeGain(y, ref)
        edgeLevel[1] = edgeGain(h - y, ref)
        edgeLevel[2] = edgeGain(x, ref)
        edgeLevel[3] = edgeGain(w - x, ref)
        invalidate()
    }

    private fun edgeGain(d: Float, ref: Float): Float {
        val t = (1f - (d / ref).coerceIn(0f, 1f)).coerceAtLeast(0f)
        return Math.pow(t.toDouble(), 1.8).toFloat()
    }

    private fun fadeEdges(target: Float) {
        edgeAnim?.cancel()
        val from = edgeFade
        if (from == target) return
        edgeAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = if (target > from) 170L else 230L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                edgeFade = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                candidate = true
                longFired = false
                ignoreUntilUp = false
                twoFinger = false
                twoMode = 0
                pendingDx = 0f
                pendingDy = 0f
                holdChunkDx = 0f
                holdChunkDy = 0f
                holdMovedPx = 0f
                // 新的一次手势开一个世代：累计位移归零、序号归零。
                // 世代号用墙上时间，单调递增，这样平板重启前后也不会串。
                epoch = System.currentTimeMillis()
                seq = 0
                accX = 0f
                accY = 0f
                // 节流基准也要归零：否则上一段手势末尾的时间戳会把新世代的头一包吃掉
                lastEmitAt = 0L
                send("DR|$epoch")
                liveDrag = false
                dragChunks = 0
                chunkDx = 0f
                chunkDy = 0f
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downTime = SystemClock.uptimeMillis()
                aimEdges(event.x, event.y)
                fadeEdges(1f)
                handler.postDelayed(longPress, Settings.longPressMs.toLong())
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下：放弃点击/长按判定，转成双指手势
                // 如果此刻正按着拖动，先把那根手指松开，否则平板上会一直卡在按住状态
                if (longFired) {
                    emitHoldDrag(true)
                    send("BE")
                    longFired = false
                }
                candidate = false
                handler.removeCallbacks(longPress)
                if (event.pointerCount >= 2) {
                    twoFinger = true
                    twoMode = 0
                    ignoreUntilUp = true
                    // 单指阶段残留的几百微米增量直接丢掉，
                    // 否则会在双指滑动结束后补发一次，表现为"光标莫名抖一下"
                    pendingDx = 0f
                    pendingDy = 0f
                    swipeDx = 0f
                    swipeDy = 0f
                    liveDrag = false
                    dragChunks = 0
                    chunkDx = 0f
                    chunkDy = 0f
                    pinchAccum = 1f
                    pinchBaseDist = fingerSpread(event)
                    pinchLastDist = pinchBaseDist
                    twoStartAt = event.eventTime
                    if (event.pointerCount >= 2) {
                        aimEdges(
                            pointerCenterX(event, 2),
                            pointerCenterY(event, 2)
                        )
                    }
                    twoLastX = pointerCenterX(event, 2)
                    twoLastY = pointerCenterY(event, 2)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2) {
                    val cx = pointerCenterX(event, 2)
                    val cy = pointerCenterY(event, 2)
                    aimEdges(cx, cy)
                    val dx = cx - twoLastX
                    val dy = cy - twoLastY
                    twoLastX = cx
                    twoLastY = cy
                    val dist = fingerSpread(event)
                    if (twoMode == 0) {
                        // 还没定这次是"滑"还是"捏"：两个指标同时看，
                        // 折叠点谁大按谁。先攒着不发，误判时不会在平板上留下痕迹。
                        swipeDx += dx
                        swipeDy += dy
                        chunkDx += dx
                        chunkDy += dy
                        val scale = if (pinchBaseDist > 1f && dist > 1f) dist / pinchBaseDist else 1f
                        // 换算成"两指各张开多少像素"，才能和位移直接比大小
                        val pinched = abs(scale - 1f) * pinchBaseDist
                        val moved = hypot(swipeDx, swipeDy)
                        when {
                            pinched > pinchStartPx && pinched > moved -> {
                                twoMode = 2
                                pinchLastDist = dist
                                pinchAccum = 1f
                                // 之前攒的平移量作废，否则会先滚一下再开始缩放
                                chunkDx = 0f
                                chunkDy = 0f
                                send("P0")
                                lastPinchEmitAt = SystemClock.uptimeMillis()
                            }
                            moved > min(width, height) * 0.03f -> {
                                twoMode = 1
                                emitDrag(false)
                            }
                        }
                        return true
                    }
                    if (twoMode == 2) {
                        if (pinchLastDist > 1f && dist > 1f) {
                            pinchAccum *= dist / pinchLastDist
                            pinchLastDist = dist
                        }
                        emitPinch(false)
                        return true
                    }
                    swipeDx += dx
                    swipeDy += dy
                    chunkDx += dx
                    chunkDy += dy
                    emitDrag(false)
                    return true
                }
                if (ignoreUntilUp) return true
                if (event.pointerCount > 1) return true
                aimEdges(event.x, event.y)
                // 长按已触发：之后的位移属于"按住拖"，不许再拿去挪光标
                if (longFired) {
                    val mx = event.x - lastX
                    val my = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    if (holdMovedPx < dragStartPx) {
                        holdMovedPx += hypot(mx, my)
                        if (holdMovedPx < dragStartPx) return true
                    }
                    holdChunkDx += mx
                    holdChunkDy += my
                    emitHoldDrag(false)
                    return true
                }
                if (abs(event.x - downX) > touchSlopPx || abs(event.y - downY) > touchSlopPx) {
                    candidate = false
                    handler.removeCallbacks(longPress)
                }
                // Android 会把一帧内的多个触摸采样点批量塞进 MotionEvent 的 history。
                // 只取 event.x 等于每帧只发出一个点，快速滑动时的运动曲线被抹平了；
                // 逐点补发、时间戳用事件自己的，平板端插值才能还原真实速度。
                val hn = event.historySize
                if (hn > 0) {
                    for (i in 0 until hn) {
                        val hx = event.getHistoricalX(i)
                        val hy = event.getHistoricalY(i)
                        pendingDx += hx - lastX
                        pendingDy += hy - lastY
                        lastX = hx
                        lastY = hy
                        if (!candidate) emitDelta(false, event.getHistoricalEventTime(i))
                    }
                }
                // 相对移动：只发"这一帧挪了多少"，平板在光标当前位置上累加
                pendingDx += event.x - lastX
                pendingDy += event.y - lastY
                lastX = event.x
                lastY = event.y
                // 还没确定是滑动（可能只是点击时手抖）就先攒着不发，
                // 否则轻点会让光标自己挪几像素，点击落点就跟着偏
                if (!candidate) emitDelta(false, event.eventTime)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                candidate = false
                handler.removeCallbacks(longPress)
                if (twoFinger && event.pointerCount <= 2) {
                    if (twoMode == 2) flushPinch() else flushSwipe()
                    twoMode = 0
                    twoFinger = false
                    // 剩下的手指继续按着也不许挪光标，等全部离手
                    ignoreUntilUp = true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                fadeEdges(0f)
                if (twoFinger) {
                    if (twoMode == 2) flushPinch() else flushSwipe()
                }
                if (longFired) {
                    // 按住的拖动收尾：先把最后一小块位移补上，再松手
                    emitHoldDrag(true)
                    send("BE")
                }
                if (candidate) {
                    // 判定为点击/长按：按下时那点手抖全部作废，光标一动不动
                    pendingDx = 0f
                    pendingDy = 0f
                } else {
                    // 判定为滑动：把最后一帧残余增量补发出去，光标才停得准
                    emitDelta(true)
                }
                val isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                if (!isCancel && !ignoreUntilUp && candidate && !longFired &&
                    SystemClock.uptimeMillis() - downTime < Settings.longPressMs + 100L
                ) {
                    send("BC")
                }
                candidate = false
                twoFinger = false
                ignoreUntilUp = false
            }
        }
        return true
    }

    /**
     * 发送移动。每包带的是"本次按下累计走了多少"（绝对值），不是增量。
     *
     * 节流只用来防止异常高频的事件风暴。@param at 用触摸事件自己的时刻，
     * 而不是"发送这一刻"——两者差的就是事件投递延迟，把它算进时间轴会让
     * 快速滑动被画慢、急停被画多走一段。
     */
    private fun emitDelta(force: Boolean, at: Long = SystemClock.uptimeMillis()) {
        if (pendingDx == 0f && pendingDy == 0f) return
        if (!force && at - lastEmitAt < 8) return
        val w = refW
        val h = height.coerceAtLeast(1)
        // 归一化到触摸区"短边"（竖屏=宽、横屏=高），再乘设置里的速度倍数
        // 1.0× = 手机滑满短边，平板光标在横向上走满屏幕
        val gain = Settings.speed
        accX += pendingDx * gain / w
        accY += pendingDy * gain / h
        pendingDx = 0f
        pendingDy = 0f
        lastEmitAt = at
        seq++
        // 末尾带上发送时刻：平板端靠它重建时间轴，把"到一包走一格"摊成匀速。
        // 只在包上带时刻才可能做对——用到达时刻不行，包被 WiFi 攒一下，
        // 到达间隔就失真了，照着插值反而会把速度画错。
        send("D2|$epoch|$seq|${fmt(accX)}|${fmt(accY)}|$at")
    }

    /**
     * 把双指位移按约 40ms 一小块发出去（S0 = 起手，SD = 续接）。
     *
     * 平板端对应的是"一根手指按住不放持续拖动"，所以内容跟着手指走，
     * 松手时系统还能按最后那一段的速度补一段惯性滚动——这才是顺的手感。
     */
    private fun emitDrag(force: Boolean) {
        if (!Settings.liveDrag && !forceLive) return
        val now = SystemClock.uptimeMillis()
        if (!liveDrag) {
            // 起手门槛：位移太小当作双指误触，不发
            val startPx = min(width, height) * 0.02f
            if (abs(swipeDx) < startPx && abs(swipeDy) < startPx) return
            liveDrag = true
            lastDragEmitAt = now - 40L // 让第一块马上发出去
        }
        val elapsed = now - lastDragEmitAt
        // 每帧都发（约 16.7ms 一包），不再压到 34ms。
        // 平板那边是靠"上一段手势还没走完就续接下一段"来维持一根手指按住不放的，
        // 包里得越密，续接窗口就越大，断裂重按的次数越少 —— 顿挫主要就是从断裂来的。
        if (!force && elapsed < 16) return
        if (abs(chunkDx) < 0.8f && abs(chunkDy) < 0.8f) return
        val w = refW
        val h = height.coerceAtLeast(1)
        // 时长必须贴着真实采样间隔，不能放大。
        // 放大会让平板那边的手势队列越排越长：每包多走一点点，几十包之后
        // 内容就落后手指半秒，越滑越飘。宁可在包晚到时断一次（位置连续、看不出来），
        // 也不能让队列积压。
        val dur = elapsed.coerceIn(14L, 70L)
        val cmd = if (dragChunks == 0) "S0" else "SD"
        send("$cmd|${fmt(chunkDx / w)}|${fmt(chunkDy / h)}|$dur")
        dragChunks++
        chunkDx = 0f
        chunkDy = 0f
        lastDragEmitAt = now
    }

    /** 双指结束：实时跟随中就把最后一块补上再松手；否则退回"抬手滑一次"。 */
    private fun flushSwipe() {
        if (Settings.liveDrag || forceLive) {
            emitDrag(true)
            if (liveDrag) {
                send("SE")
                liveDrag = false
                dragChunks = 0
                swipeDx = 0f
                swipeDy = 0f
                chunkDx = 0f
                chunkDy = 0f
                return
            }
        }
        // 位移太小（双指轻点）或关掉了实时跟随：整段滑一次
        val dx = swipeDx
        val dy = swipeDy
        swipeDx = 0f
        swipeDy = 0f
        chunkDx = 0f
        chunkDy = 0f
        val minPx = min(width, height) * 0.04f
        if (abs(dx) < minPx && abs(dy) < minPx) return
        // 手指位移按触摸区短边归一化，平板上换算成同样的屏幕比例
        val nx = dx / refW
        val ny = dy / height.coerceAtLeast(1)
        val elapsed = SystemClock.uptimeMillis() - twoStartAt
        // 快滑给短时长，系统才识别成 fling；慢滑给长一些，拖动更稳
        val dur = elapsed.coerceIn(90L, 320L)
        send("S|${fmt(nx)}|${fmt(ny)}|$dur")
    }

    /**
     * 长按后的拖拽：按约 30ms 一小块发出去。
     *
     * 这里不乘速度倍数——拖拽是"手跟着内容走"，1:1 才对；
     * 乘上光标那套加速会让拖图标像被甩出去。
     */
    private fun emitHoldDrag(force: Boolean) {
        if (holdChunkDx == 0f && holdChunkDy == 0f) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastHoldEmitAt < 30) return
        val w = refW
        val h = height.coerceAtLeast(1)
        val dur = (now - lastHoldEmitAt).coerceIn(28L, 90L)
        send("BD|${fmt(holdChunkDx / w)}|${fmt(holdChunkDy / h)}|$dur")
        holdChunkDx = 0f
        holdChunkDy = 0f
        lastHoldEmitAt = now
    }

    /**
     * 双指缩放：发的是"上一包之后又放大了多少倍"，平板端累乘到两指距离上。
     *
     * 按 28ms 一包，跟滑动一致。缩放对延迟不敏感、对手抖敏感，
     * 所以门槛比位移略高，累积不到 0.4% 就不发。
     */
    private fun emitPinch(force: Boolean) {
        if (abs(pinchAccum - 1f) < 0.004f) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastPinchEmitAt < 28) return
        val dur = (now - lastPinchEmitAt).coerceIn(24L, 80L)
        send("PD|${String.format(Locale.US, "%.4f", pinchAccum)}|$dur")
        pinchAccum = 1f
        lastPinchEmitAt = now
    }

    private fun flushPinch() {
        emitPinch(true)
        send("PE")
        pinchAccum = 1f
    }

    /** 起手时两指间距。只有一根手指时返回 0（不会进入缩放判定）。 */
    private fun fingerSpread(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        return hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    }

    private fun pointerCenterX(e: MotionEvent, count: Int): Float {
        val n = min(count, e.pointerCount)
        var sum = 0f
        for (i in 0 until n) sum += e.getX(i)
        return if (n == 0) 0f else sum / n
    }

    private fun pointerCenterY(e: MotionEvent, count: Int): Float {
        val n = min(count, e.pointerCount)
        var sum = 0f
        for (i in 0 until n) sum += e.getY(i)
        return if (n == 0) 0f else sum / n
    }

    /**
     * 坐标保留 6 位小数。
     *
     * 4 位时最小刻度是 0.0001 屏 —— 在 2560 宽的平板上就是 0.26px。
     * 慢速移动时每帧真实位移可能只有 0.1~0.2px，四舍五入后会在 0 和 0.26 之间跳变，
     * 于是"慢慢推"反而比"快推"更容易感到一顿一顿。6 位把刻度压到 0.003px。
     */
    private fun fmt(value: Float): String = String.format(Locale.US, "%.6f", value)

    private fun send(line: String) {
        onEvent?.invoke(line)
    }

    /**
     * 丢弃当前这次手势。
     *
     * 转屏时必须调：Activity 不重建，但系统会把正在进行的触摸序列掐掉，
     * 之后既不会再来 MOVE 也不会有 UP。如果这时恰好是"长按已触发"（平板端正被
     * 按住），那就永远等不到 BE，光标那边会一直挂着按住状态，直到 20 秒兜底超时。
     * 所以转屏前主动收尾：把最后一段位移补发出去、立刻松开。
     */
    fun abortGesture() {
        handler.removeCallbacks(longPress)
        if (longFired) {
            emitHoldDrag(true)
            send("BE")
            longFired = false
        }
        if (twoFinger) {
            if (twoMode == 2) flushPinch() else flushSwipe()
        }
        if (!candidate && (pendingDx != 0f || pendingDy != 0f)) emitDelta(true)
        candidate = false
        twoFinger = false
        twoMode = 0
        longFired = false
        ignoreUntilUp = false
        liveDrag = false
        pendingDx = 0f
        pendingDy = 0f
        holdChunkDx = 0f
        holdChunkDy = 0f
        chunkDx = 0f
        chunkDy = 0f
    }
}
