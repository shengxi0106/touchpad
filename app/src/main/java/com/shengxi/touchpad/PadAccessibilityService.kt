package com.shengxi.touchpad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

/**
 * 平板端：用无障碍手势注入点击、长按、滑动、拖拽、缩放，以及系统级返回/主页。
 *
 * 命令格式：
 *   M|x|y       移动光标（不注入手势）
 *   BC / BL     在光标当前位置点击 / 长按
 *   BH / BD / BE 长按后按住拖：起手按住 / 拖动一小块 / 松手
 *   S|dx|dy|ms  在光标位置滑一下（dx/dy 是屏幕宽高的比例，用于滚列表、拖内容、上滑返回桌面）
 *   S0/SD/SE    双指实时拖动（续接手势，内容跟手）
 *   P0/PD/PE    双指缩放：起手 / 放大一小步（倍数） / 收尾
 *   HOME/BACK   系统主页 / 返回
 *
 * 这里最不直观的两件事：**"一直按住"和"一直在缩放"都只能用短手势链续接出来**。
 * AccessibilityService 只有在上一段手势结束时才能接下一段（continueStroke），
 * 没法修改正在进行中的那段路径。所以按住 = 每 80ms 续一小段原地不动的路径，
 * 拖动 = 把其中某一段换成真的位移。链一断（续接晚了、被系统取消）手指就抬起来了，
 * 表现为"拖着拖着东西掉了"，所以续接要提前一点、失败要计数重按。
 */
class PadAccessibilityService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var lastSwipeAt = 0L

    // ── 实时拖动（双指跟随）的状态 ──
    // 系统注入手势的方式只有两种：一次画完，或者用 continueStroke 一段段接上去。
    // 想做到"手指还在动，内容就在动"必须用续接：相当于在平板上按住一根手指持续拖。
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragStrokeEndAt = 0L
    private var dragX = 0f
    private var dragY = 0f
    private var dragAlive = false
    private var dragChunks = 0
    private var dragFails = 0
    private var dragLastDx = 0f
    private var dragLastDy = 0f
    private var dragLastMs = 40L

    // ── 长按后按住拖 ──
    // 系统要"手指一直按着"才认长按/拖拽，所以只能靠一串首尾相接的短手势维持。
    private var holdStroke: GestureDescription.StrokeDescription? = null
    private var holdAlive = false
    private var holdStartAt = 0L
    private var holdEndAt = 0L
    private var holdX = 0f
    private var holdY = 0f
    private var holdFails = 0
    /** 每次按住递增，用来作废上一代遗留的"延迟松手"任务。 */
    private var holdGen = 0
    /** 原地待命时用正负交替的微小位移，避免零长度路径，也不会让手指慢慢漂走。 */
    private var holdNudge = HOLD_NUDGE
    private val holdTicker = object : Runnable {
        override fun run() {
            if (!holdAlive) return
            extendHold()
            main.postDelayed(this, HOLD_TICK_MS)
        }
    }

    // ── 双指缩放 ──
    private var pinchA: GestureDescription.StrokeDescription? = null
    private var pinchB: GestureDescription.StrokeDescription? = null
    private var pinchAlive = false
    private var pinchEndAt = 0L
    private var pinchCx = 0f
    private var pinchCy = 0f
    /** 两指到中心的距离：half 是"已经在屏幕上的"，target 是"要去到的"。 */
    private var pinchHalf = 0f
    private var pinchTarget = 0f
    private var pinchFails = 0
    private var pinchStartAt = 0L
    private var pinchNudge = HOLD_NUDGE
    private val pinchTicker = object : Runnable {
        override fun run() {
            if (!pinchAlive) return
            pinchSegment()
            main.postDelayed(this, PINCH_TICK_MS)
        }
    }

    override fun onServiceConnected() {
        alive = true
        inst = this
        ensureScreenSize()
        // 枚举多个窗口（getWindows）光有 canRetrieveWindowContent 不够，
        // 还要 FLAG_RETRIEVE_INTERACTIVE_WINDOWS 这个运行时 flag。
        // XML 里虽然也写了 flagRetrieveInteractiveWindows，但配置只在服务绑定时读一次；
        // 这里再设一遍，用户就不必为了生效去手动关开无障碍开关。
        try {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            LinkLog.add("acc", "已申请多窗口枚举 flags=0x${Integer.toHexString(serviceInfo.flags)}")
        } catch (e: Exception) {
            LinkLog.add("acc", "申请多窗口枚举失败：${e.message}")
        }
        RuntimeBus.commandListener = { line -> main.post { handle(line) } }
        RuntimeBus.status("无障碍服务已就绪")
        LinkLog.add("acc", "无障碍服务已连接，屏幕 ${RuntimeBus.screenW}x${RuntimeBus.screenH}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        alive = false
        inst = null
        endDrag(false)
        endHold(false)
        endPinch(false)
        RuntimeBus.commandListener = null
        LinkLog.add("acc", "无障碍服务被解绑（系统关掉了开关）")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        alive = false
        inst = null
        endDrag(false)
        endHold(false)
        endPinch(false)
        RuntimeBus.commandListener = null
        LinkLog.add("acc", "无障碍服务销毁")
        super.onDestroy()
    }

    private fun ensureScreenSize() {
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val size = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(size)
            if (size.x > 0 && size.y > 0 &&
                (size.x != RuntimeBus.screenW || size.y != RuntimeBus.screenH)
            ) {
                RuntimeBus.screenW = size.x
                RuntimeBus.screenH = size.y
            }
        } catch (_: Exception) {
        }
    }

    private fun handle(line: String) {
        ensureScreenSize()
        val parts = line.split("|")
        val tag = parts[0]
        // 任何一条手势命令都算"有人在用"，顺手把光标唤醒（闲置自动隐藏后靠这个回来）。
        // 键盘输入例外：它跟屏幕上的指针没关系，打字时不该让光标冒出来。
        if (!PadKeyboard.isKeyCommand(tag)) RuntimeBus.touch()
        // 三种"持续型"手势（拖动 / 按住拖 / 缩放）互斥：来一个新的就先把手上的收干净，
        // 否则会同时往外派发两套手势，系统会直接丢掉后到的那套。
        if (tag != "S0" && tag != "SD" && tag != "SE") endDrag(false)
        if (tag != "BD" && tag != "BH" && tag != "BE") endHold(false)
        if (tag != "PD" && tag != "P0" && tag != "PE") endPinch(false)
        when (tag) {
            "C", "BC" -> {
                val pt = if (parts.size >= 3) pointFrom(parts) else currentPoint()
                tap(pt.first, pt.second, 80)
            }
            "L", "BL" -> {
                val pt = if (parts.size >= 3) pointFrom(parts) else currentPoint()
                tap(pt.first, pt.second, 600)
            }
            "S" -> {
                val dx = parts.getOrNull(1)?.toFloatOrNull() ?: return
                val dy = parts.getOrNull(2)?.toFloatOrNull() ?: return
                val ms = parts.getOrNull(3)?.toLongOrNull() ?: 180L
                swipe(dx, dy, ms)
            }
            // 实时拖动：S0 起手（以光标为起点），SD 续接，SE 收尾
            "S0", "SD" -> {
                val dx = parts.getOrNull(1)?.toFloatOrNull() ?: return
                val dy = parts.getOrNull(2)?.toFloatOrNull() ?: return
                val ms = parts.getOrNull(3)?.toLongOrNull() ?: 40L
                if (tag == "S0") anchorDrag()
                stepDrag(dx, dy, ms)
            }
            "SE" -> endDrag(true)
            // 长按后按住拖：BH 按住不放，BD 拖动，BE 松手
            "BH" -> holdStart()
            "BD" -> {
                val dx = parts.getOrNull(1)?.toFloatOrNull() ?: return
                val dy = parts.getOrNull(2)?.toFloatOrNull() ?: return
                val ms = parts.getOrNull(3)?.toLongOrNull() ?: 40L
                stepHold(dx, dy, ms)
            }
            "BE" -> endHold(true)
            // 双指缩放
            "P0" -> pinchStart()
            "PD" -> {
                val scale = parts.getOrNull(1)?.toFloatOrNull() ?: return
                pinchStep(scale)
            }
            "PE" -> endPinch(true)
            "HOME" -> {
                val ok = performGlobalAction(GLOBAL_ACTION_HOME)
                RuntimeBus.status(if (ok) "已回主页" else "主页动作失败（无障碍未连上）")
            }
            "BACK" -> {
                val ok = performGlobalAction(GLOBAL_ACTION_BACK)
                RuntimeBus.status(if (ok) "已返回" else "返回动作失败（无障碍未连上）")
            }
            // 手机小键盘：文字直接写进平板当前焦点输入框，不涉及手势
            "KI", "KD", "KC", "KE", "KT" -> PadKeyboard.handle(this, line)
        }
    }

    private fun pointFrom(parts: List<String>): Pair<Float, Float> {
        val nx = parts[1].toFloatOrNull() ?: RuntimeBus.cursorX
        val ny = parts[2].toFloatOrNull() ?: RuntimeBus.cursorY
        return Pair(nx * RuntimeBus.screenW, ny * RuntimeBus.screenH)
    }

    /**
     * 光标位置 → 屏幕像素坐标。
     * 优先用"光标此刻已画在屏幕上的中心"（shownX/Y）——逻辑坐标比屏幕刷新快一两帧，
     * 直接用逻辑坐标会在快速甩动后马上点击时偏出几十像素。
     */
    private fun currentPoint(): Pair<Float, Float> {
        val sx = RuntimeBus.shownX
        val sy = RuntimeBus.shownY
        val baseX: Float
        val baseY: Float
        if (sx >= 0 && sy >= 0) {
            baseX = sx.toFloat()
            baseY = sy.toFloat()
        } else {
            baseX = RuntimeBus.cursorX * RuntimeBus.screenW +
                    RuntimeBus.windowOffX
            baseY = RuntimeBus.cursorY * RuntimeBus.screenH +
                    RuntimeBus.windowOffY
        }
        // 最后加上用户手调的残留偏差（设置页里的"点击位置微调"，正常为 0）
        return Pair(baseX + Settings.tapOffsetX, baseY + Settings.tapOffsetY)
    }

    private fun tap(x: Float, y: Float, duration: Long) {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) {
            RuntimeBus.status("屏幕尺寸未知，手势未执行")
            return
        }
        // 落在屏幕内，否则 dispatchGesture 会直接失败
        val px = x.coerceIn(2f, w - 2f)
        val py = y.coerceIn(2f, h - 2f)
        // 把真正注入的坐标交给光标层，开了"显示点击落点"时会画一个红圈核对
        RuntimeBus.tapPulseX = px
        RuntimeBus.tapPulseY = py
        RuntimeBus.tapPulseAt = SystemClock.uptimeMillis()
        LinkLog.add("tap", "点击 ${px.toInt()},${py.toInt()}（屏幕 ${w}x$h，保持 ${duration}ms）")
        val path = Path().apply {
            moveTo(px, py)
            lineTo(px + 0.5f, py + 0.5f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                RuntimeBus.gestureCount++
                RuntimeBus.status("手势已执行")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                RuntimeBus.status("手势被系统取消（可能触发了边缘手势）")
            }
        }, null)
        if (!ok) RuntimeBus.status("手势未能派发（无障碍连接异常）")
    }

    /**
     * 实时拖动：起手。
     *
     * 以光标当前位置作为"虚拟手指按下点"。之后每一块位移都从这个点继续累加，
     * 与手机手指落在哪里无关——和光标移动是同一套相对增量模型。
     */
    private fun anchorDrag() {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) {
            dragAlive = false
            return
        }
        endDrag(false)
        val (cx, cy) = currentPoint()
        dragX = cx.coerceIn(2f, w - 2f)
        dragY = cy.coerceIn(2f, h - 2f)
        dragAlive = true
        dragChunks = 0
        dragFails = 0
    }

    /**
     * 实时拖动：走一小块。
     *
     * 能续接就续接（同一根手指一直按着，系统才会算出惯性）；
     * 续接不上就地重新按下——位置完全一样，所以内容不会跳，最多这一帧略顿。
     */
    private fun stepDrag(dxRatio: Float, dyRatio: Float, ms: Long) {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) return
        if (!dragAlive) anchorDrag()
        if (!dragAlive) return
        // 续接连续失败就不硬试了，改成一帧帧重新按下：仍然跟手，只是少了那股连续劲
        val canContinue = dragFails < 4

        // 时长必须贴着手机的采样间隔，不能为了"多留余量"放大。
        // 放大 30% 看着能盖住网络抖动，实际是让手势在系统里排队：
        // 每段多走 30%，几十段之后内容就落后手指好几秒，越滑越飘。
        // 宁可晚到那一次断开重按（位置连续，肉眼几乎看不出），也不能积压。
        val dur = ms.coerceIn(14L, 70L)
        val ex = (dragX + dxRatio * w).coerceIn(2f, w - 2f)
        val ey = (dragY + dyRatio * h).coerceIn(2f, h - 2f)
        // 已经顶到屏幕边缘：这一块没有有效位移，直接丢掉但保持"手指还按着"
        if (abs(ex - dragX) < 0.8f && abs(ey - dragY) < 0.8f) return

        val path = Path().apply {
            moveTo(dragX, dragY)
            lineTo(ex, ey)
        }
        val now = SystemClock.uptimeMillis()
        val prev = dragStroke
        if (prev != null && canContinue && now <= dragStrokeEndAt) {
            val next = continueOf(prev, path, dur, true)
            if (next != null && dispatchStroke(next, false)) {
                dragStroke = next
                dragX = ex
                dragY = ey
                dragStrokeEndAt = now + dur
                dragLastDx = dxRatio
                dragLastDy = dyRatio
                dragLastMs = dur
                dragChunks++
                return
            }
            dragFails++
        }

        val fresh = GestureDescription.StrokeDescription(path, 0, dur, true)
        if (dispatchStroke(fresh, dragChunks == 0)) {
            dragStroke = fresh
            dragX = ex
            dragY = ey
            dragStrokeEndAt = now + dur
            dragLastDx = dxRatio
            dragLastDy = dyRatio
            dragLastMs = dur
            dragChunks++
        } else {
            dragFails++
        }
    }

    /**
     * 实时拖动：收尾。
     *
     * keepMomentum 为真时，按最后一块的速度再走一小步才抬手——
     * 原地松手会被系统判成"速度为零"，滚动立刻刹死，这正是"生硬"的另一半原因。
     */
    private fun endDrag(keepMomentum: Boolean) {
        val prev = dragStroke
        val wasAlive = dragAlive
        dragAlive = false
        dragStroke = null
        dragStrokeEndAt = 0L
        if (prev == null || !wasAlive) return
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) return

        var tx = (dragX + dragLastDx * w * 0.8f).coerceIn(2f, w - 2f)
        var ty = (dragY + dragLastDy * h * 0.8f).coerceIn(2f, h - 2f)
        val barelyMoved = abs(tx - dragX) < 1f && abs(ty - dragY) < 1f
        if (!keepMomentum || barelyMoved) {
            // 收尾路径不能是空路径，给 1px 的微移
            tx = (dragX + 1f).coerceIn(2f, w - 2f)
            ty = (dragY + 1f).coerceIn(2f, h - 2f)
        }
        val dur = dragLastMs.coerceIn(16L, 80L)
        val path = Path().apply {
            moveTo(dragX, dragY)
            lineTo(tx, ty)
        }
        val last = continueOf(prev, path, dur, false) ?: return
        dispatchStroke(last, true)
    }

    // ─────────────────────── 长按后按住拖 ───────────────────────

    /**
     * 起手：从光标位置把"手指"按下去，并保持按住。
     *
     * 只发一段 600ms 的点击是不够的——那种手势到点就抬手，拖拽状态立刻结束，
     * 所以按住必须由一串 willContinue 的短手势接力维持（见 extendHold）。
     */
    private fun holdStart() {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) return
        endHold(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // 无 continueStroke（Android 7.x）：退回老行为，只有长按、不能拖
            val pt = currentPoint()
            tap(pt.first, pt.second, 600)
            RuntimeBus.status("系统版本过低，长按不支持拖动")
            return
        }
        val (cx, cy) = currentPoint()
        holdX = cx.coerceIn(2f, w - 2f)
        holdY = cy.coerceIn(2f, h - 2f)
        val path = Path().apply {
            moveTo(holdX, holdY)
            lineTo(holdX + 0.4f, holdY + 0.4f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, HOLD_SEG_MS, true)
        if (!dispatchStroke(stroke, false)) {
            RuntimeBus.status("按住未能注入（无障碍连接异常）")
            return
        }
        holdStroke = stroke
        holdAlive = true
        holdGen++
        holdStartAt = SystemClock.uptimeMillis()
        holdEndAt = holdStartAt + HOLD_SEG_MS
        holdFails = 0
        // 通知光标层开始画蓄力环。时间戳一写，环的进度就由本地时钟推着走，
        // 不需要每帧再发一次进度（那样会被网络抖动带跑）。
        RuntimeBus.holdStartedAt = holdStartAt
        RuntimeBus.holdReadyAt = holdStartAt + HOLD_SETTLE_MS
        main.removeCallbacks(holdTicker)
        main.postDelayed(holdTicker, HOLD_TICK_MS)
    }

    /**
     * 续命：这一段快走完了就再接一小段原地不动的路径。
     *
     * 必须提前一点接（HOLD_SEG_MS - 40ms 时就开始），接晚了上一段已经结束，
     * 手指会真的抬起来——长按被取消、拖到一半的图标掉在原地。
     */
    private fun extendHold() {
        if (!holdAlive) return
        val prev = holdStroke ?: return
        val now = SystemClock.uptimeMillis()
        // 兜底：手机端要是断线了，"松手"这条命令永远来不了，
        // 手指会一直按在屏幕上。按 20 秒还不断就强制松开。
        if (now - holdStartAt > HOLD_MAX_MS) {
            LinkLog.add("hold", "按住超过 ${HOLD_MAX_MS / 1000}s，强制松开")
            releaseHoldNow()
            return
        }
        if (now < holdEndAt - 40L) return
        holdNudge = -holdNudge
        val path = Path().apply {
            moveTo(holdX, holdY)
            lineTo(holdX + holdNudge, holdY + holdNudge)
        }
        val next = continueOf(prev, path, HOLD_SEG_MS, true)
        if (next == null || !dispatchStroke(next, false)) {
            holdFails++
            if (holdFails >= 4) {
                LinkLog.add("hold", "续接失败 ${holdFails} 次，放弃按住")
                releaseHoldNow()
            }
            return
        }
        holdFails = 0
        holdStroke = next
        holdEndAt = if (holdEndAt > now) holdEndAt + HOLD_SEG_MS else now + HOLD_SEG_MS
    }

    /** 按住状态下拖一小块：就是把"原地不动"换成一段真实位移。 */
    private fun stepHold(dxRatio: Float, dyRatio: Float, ms: Long) {
        if (!holdAlive) return
        val prev = holdStroke ?: return
        // 静默窗口：系统要按满 500ms 才认长按，这之前一动就会把长按判成滑动，
        // 拖拽状态根本不会建立。所以这段位移先丢掉，等它进了长按再开始跟手。
        if (SystemClock.uptimeMillis() - holdStartAt < HOLD_SETTLE_MS) return
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) return
        val dur = (ms * 13L / 10L).coerceIn(30L, 96L)
        val ex = (holdX + dxRatio * w).coerceIn(2f, w - 2f)
        val ey = (holdY + dyRatio * h).coerceIn(2f, h - 2f)
        if (abs(ex - holdX) < 0.8f && abs(ey - holdY) < 0.8f) return
        val path = Path().apply {
            moveTo(holdX, holdY)
            lineTo(ex, ey)
        }
        val next = continueOf(prev, path, dur, true)
        if (next == null || !dispatchStroke(next, false)) {
            holdFails++
            return
        }
        holdFails = 0
        holdStroke = next
        val now = SystemClock.uptimeMillis()
        holdEndAt = if (holdEndAt > now) holdEndAt + dur else now + dur
        holdX = ex
        holdY = ey
        // 光标要跟着一起走：拖拽时屏幕上的内容在挪，箭头却钉在原地，
        // 看起来就像"其实没拖动"。而且拖完松手再点击会落在老位置——
        // 用户看到箭头在 A，实际点在 B，又变成"点击歪了"。
        val cx = (holdX / w).coerceIn(0f, 1f)
        val cy = (holdY / h).coerceIn(0f, 1f)
        RuntimeBus.cursorX = cx
        RuntimeBus.cursorY = cy
        // 拖拽是本地注入的位移，没有网络时间戳，按本机时刻记样本
        CursorTimeline.push(SystemClock.uptimeMillis(), cx, cy)
        // 顶到屏幕边缘时位置不再变，但人还在拖，光标不能因此被自动收起
        RuntimeBus.touch()
    }

    /**
     * 松手。
     *
     * "只长按、不拖"的用户往往会按一下就抬——系统要按满 500ms 才认长按，
     * 而手机端的判定阈值比它早，直接松手会变成"什么都没发生"。
     * 所以这里补足最短时长再真的抬手。
     */
    private fun endHold(keepMinDuration: Boolean) {
        if (!holdAlive) {
            holdStroke = null
            return
        }
        val held = SystemClock.uptimeMillis() - holdStartAt
        if (keepMinDuration && held < HOLD_MIN_MS) {
            // 记下这一代，延迟到点时如果已经开了新的按住，就别再去松它
            val token = holdGen
            main.postDelayed({
                if (holdAlive && holdGen == token) releaseHoldNow()
            }, HOLD_MIN_MS - held)
            return
        }
        releaseHoldNow()
    }

    private fun releaseHoldNow() {
        val prev = holdStroke
        holdAlive = false
        holdStroke = null
        // 环必须跟着手指一起消失，否则松手之后还会留一圈在那儿转
        RuntimeBus.holdStartedAt = 0L
        RuntimeBus.holdReadyAt = 0L
        main.removeCallbacks(holdTicker)
        if (prev == null) return
        val path = Path().apply {
            moveTo(holdX, holdY)
            lineTo(holdX + 0.6f, holdY + 0.6f)
        }
        val last = continueOf(prev, path, 40L, false) ?: return
        dispatchStroke(last, true)
    }

    // ─────────────────────── 双指缩放 ───────────────────────

    /**
     * 起手：以光标为中心在左右各按下一根手指。
     *
     * 用水平方向而不是任意方向，是因为水平捏最不容易撞上系统的手势导航
     * （底部上滑、左右边缘返回），也不容易被应用当成横向滑动翻页。
     */
    private fun pinchStart() {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            RuntimeBus.status("系统版本过低，双指缩放不可用")
            return
        }
        endPinch(false)
        val (cx, cy) = currentPoint()
        pinchCx = cx.coerceIn(2f, w - 2f)
        pinchCy = cy.coerceIn(2f, h - 2f)
        val base = (minOf(w, h) * 0.14f).coerceIn(28f, maxHalf())
        pinchHalf = base
        pinchTarget = base
        pinchFails = 0
        val aPath = Path().apply {
            moveTo(pinchCx - base, pinchCy)
            lineTo(pinchCx - base + 0.4f, pinchCy)
        }
        val bPath = Path().apply {
            moveTo(pinchCx + base, pinchCy)
            lineTo(pinchCx + base - 0.4f, pinchCy)
        }
        val a = GestureDescription.StrokeDescription(aPath, 0, PINCH_SEG_MS, true)
        val b = GestureDescription.StrokeDescription(bPath, 0, PINCH_SEG_MS, true)
        if (!dispatchTwo(a, b, false)) {
            RuntimeBus.status("缩放未能注入（无障碍连接异常）")
            return
        }
        pinchA = a
        pinchB = b
        pinchAlive = true
        pinchStartAt = SystemClock.uptimeMillis()
        pinchEndAt = pinchStartAt + PINCH_SEG_MS
        main.removeCallbacks(pinchTicker)
        main.postDelayed(pinchTicker, PINCH_TICK_MS)
    }

    /** 手机报来一个倍数：累乘到目标距离上，实际展开交给 pinchSegment 平滑推进。 */
    private fun pinchStep(scale: Float) {
        if (!pinchAlive || scale <= 0f) return
        pinchTarget = (pinchTarget * scale).coerceIn(24f, maxHalf())
    }

    /**
     * 推进一段：把两指距离往目标推一部分再续一段手势。
     *
     * 不一步到位是有意的——手机每 28ms 报一个很小的倍数，攒几包一起跳会让缩放一卡一卡的；
     * 每段最多走 12%，看起来是连续在放大。
     */
    private fun pinchSegment() {
        if (!pinchAlive) return
        val prevA = pinchA ?: return
        val prevB = pinchB ?: return
        val now = SystemClock.uptimeMillis()
        if (now - pinchStartAt > PINCH_MAX_MS) {
            releasePinchNow()
            return
        }
        if (now < pinchEndAt - 40L) return
        val diff = pinchTarget - pinchHalf
        val maxStep = (pinchHalf * 0.12f).coerceAtLeast(1.5f)
        val step = diff.coerceIn(-maxStep, maxStep)
        val nextHalf = (pinchHalf + step).coerceIn(20f, maxHalf())
        val nudged = abs(step) < 0.05f
        if (nudged) pinchNudge = -pinchNudge
        val nudge = if (nudged) pinchNudge else 0f
        val aPath = Path().apply {
            moveTo(pinchCx - pinchHalf, pinchCy)
            lineTo(pinchCx - nextHalf + nudge, pinchCy)
        }
        val bPath = Path().apply {
            moveTo(pinchCx + pinchHalf, pinchCy)
            lineTo(pinchCx + nextHalf - nudge, pinchCy)
        }
        val a = continueOf(prevA, aPath, PINCH_SEG_MS, true)
        val b = continueOf(prevB, bPath, PINCH_SEG_MS, true)
        if (a == null || b == null || !dispatchTwo(a, b, false)) {
            pinchFails++
            if (pinchFails >= 4) {
                LinkLog.add("pinch", "续接失败 ${pinchFails} 次，结束缩放")
                releasePinchNow()
            }
            return
        }
        pinchFails = 0
        pinchA = a
        pinchB = b
        pinchHalf = nextHalf
        pinchEndAt = if (pinchEndAt > now) pinchEndAt + PINCH_SEG_MS else now + PINCH_SEG_MS
    }

    private fun endPinch(keepMomentum: Boolean) {
        if (!pinchAlive) {
            pinchA = null
            pinchB = null
            return
        }
        releasePinchNow()
    }

    private fun releasePinchNow() {
        val a = pinchA
        val b = pinchB
        pinchAlive = false
        pinchA = null
        pinchB = null
        pinchEndAt = 0L
        main.removeCallbacks(pinchTicker)
        if (a == null || b == null) return
        val aPath = Path().apply {
            moveTo(pinchCx - pinchHalf, pinchCy)
            lineTo(pinchCx - pinchHalf - 0.5f, pinchCy)
        }
        val bPath = Path().apply {
            moveTo(pinchCx + pinchHalf, pinchCy)
            lineTo(pinchCx + pinchHalf + 0.5f, pinchCy)
        }
        val na = continueOf(a, aPath, 40L, false) ?: return
        val nb = continueOf(b, bPath, 40L, false) ?: return
        dispatchTwo(na, nb, true)
    }

    /** 两指中心能张多开：不能顶出屏幕，也不能太大（太大像系统截图手势）。 */
    private fun maxHalf(): Float {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        val byCenter = minOf(pinchCx - 6f, w - pinchCx - 6f)
        val byScreen = minOf(w, h) * 0.32f
        return minOf(byCenter, byScreen).coerceAtLeast(24f)
    }

    /** 派发"两指同时"的手势。 */
    private fun dispatchTwo(
        a: GestureDescription.StrokeDescription,
        b: GestureDescription.StrokeDescription,
        countAsGesture: Boolean
    ): Boolean {
        return try {
            val gesture = GestureDescription.Builder()
                .addStroke(a)
                .addStroke(b)
                .build()
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (countAsGesture) RuntimeBus.gestureCount++
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    pinchFails++
                }
            }, null)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 续接一段手势（API 26 起才有）。
     * 低版本或续接失败时返回 null，调用方退回"重新按下"，位置不变所以内容不会跳。
     */
    private fun continueOf(
        prev: GestureDescription.StrokeDescription,
        path: Path,
        duration: Long,
        willContinue: Boolean
    ): GestureDescription.StrokeDescription? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            prev.continueStroke(path, 0, duration, willContinue)
        } catch (_: Exception) {
            null
        }
    }

    /** 派发一个"只含一根手指"的手势，返回是否派发成功。 */
    private fun dispatchStroke(
        stroke: GestureDescription.StrokeDescription,
        countAsGesture: Boolean
    ): Boolean {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (countAsGesture) RuntimeBus.gestureCount++
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    // 拖动段被系统打断：记一笔，连续失败就退回整段滑动
                    dragFails++
                }
            }, null)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 注入一次真实滑动。
     *
     * 大幅度滑动会主动从屏幕边缘起手——系统手势导航（底部上滑回桌面、左右边缘滑返回）
     * 只认从边缘开始的手势，光标停在屏幕中间时上滑只会滚动内容。
     */
    private fun swipe(dxRatio: Float, dyRatio: Float, durationMs: Long) {
        val w = RuntimeBus.screenW
        val h = RuntimeBus.screenH
        if (w <= 0 || h <= 0) {
            RuntimeBus.status("屏幕尺寸未知，滑动未执行")
            return
        }
        // 上一条滑动还没走完就派发新的，会被系统丢弃；这里做 70ms 去抖
        val now = System.currentTimeMillis()
        if (now - lastSwipeAt < 70) return
        lastSwipeAt = now

        var sx = RuntimeBus.cursorX * w
        var sy = RuntimeBus.cursorY * h

        if (abs(dxRatio) >= abs(dyRatio)) {
            if (dxRatio >= 0.45f) sx = w * 0.015f
            if (dxRatio <= -0.45f) sx = w * 0.985f
        } else {
            if (dyRatio >= 0.45f) sy = h * 0.02f
            if (dyRatio <= -0.45f) sy = h * 0.965f
        }

        sx = sx.coerceIn(2f, w - 2f)
        sy = sy.coerceIn(2f, h - 2f)
        val ex = (sx + dxRatio * w).coerceIn(2f, w - 2f)
        val ey = (sy + dyRatio * h).coerceIn(2f, h - 2f)
        if (abs(ex - sx) < 6f && abs(ey - sy) < 6f) return

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val dur = durationMs.coerceIn(70L, 600L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, dur))
            .build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                RuntimeBus.gestureCount++
                RuntimeBus.status("滑动已执行")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                RuntimeBus.status("滑动被系统取消（可能被手势导航接管）")
            }
        }, null)
        if (!ok) RuntimeBus.status("滑动未能派发（无障碍连接异常）")
    }

    companion object {
        /** 按住手势的段长：太短会疯狂派发手势，太长拖动要排队等它走完（发闷）。 */
        private const val HOLD_SEG_MS = 80L
        /** 续命检查周期。20ms 一次，保证在段结束前 40ms 就能接上。 */
        private const val HOLD_TICK_MS = 20L
        /**
         * 长按最短保持时长。
         * 系统 ViewConfiguration.getLongPressTimeout() 是 500ms，再留一点余量给注入延迟——
         * 只按 300ms 就抬手的话，应用根本还没进长按状态。
         */
        private const val HOLD_MIN_MS = 620L
        /**
         * 静默窗口现在放在 [RuntimeBus.HOLD_SETTLE_MS]：控制端要按同一个时长画蓄力环，
         * 两边各写一份迟早会走偏（环走满了却还拖不动），所以只留一个定义。
         */
        private val HOLD_SETTLE_MS = RuntimeBus.HOLD_SETTLE_MS
        /** 原地待命时的微动幅度（px），正负交替抵掉累计漂移。 */
        private const val HOLD_NUDGE = 0.4f
        /** 缩放每段手势的时长。比按住略长，缩放对连续性更敏感、对延迟不敏感。 */
        private const val PINCH_SEG_MS = 90L
        private const val PINCH_TICK_MS = 20L
        /** 兜底上限：手机断线时不会有结尾命令，到点强制松手，别把屏幕按死。 */
        private const val HOLD_MAX_MS = 20_000L
        private const val PINCH_MAX_MS = 15_000L

        /**
         * 服务实例是否真的连着。
         * 注意：系统设置里的"已开启"不等于服务活着——APK 覆盖安装后系统会把这个开关关掉，
         * 而设置页可能仍显示勾选。所有"能不能点击/滑动"的判断都必须看这个值。
         */
        @Volatile private var alive = false

        /**
         * 服务实例。
         *
         * 光标窗口要挂到 TYPE_ACCESSIBILITY_OVERLAY 层（高于输入法和通知栏），
         * 而那一层必须由无障碍服务自己的 context 添加，所以得把这个实例借出去。
         * 服务销毁时窗口已经跟着没了，这里必须同步清空。
         */
        @Volatile private var inst: PadAccessibilityService? = null

        fun isAlive(): Boolean = alive

        fun instance(): PadAccessibilityService? = inst
    }
}
