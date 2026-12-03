package com.shengxi.touchpad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.SystemClock
import android.provider.Settings as SysSettings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView

/** 平板端：悬浮窗虚拟光标，跟随手机手指位置。 */
class CursorOverlayService : Service() {
    private lateinit var windowManager: WindowManager

    /**
     * 全屏透明容器。光标和落点标记都是它的子 View，位置靠 translationX/Y 改。
     *
     * v4.14 之前是直接移动**窗口**（每帧 updateViewLayout）。那意味着每帧一次
     * Binder 同步调用进 WindowManagerService、重新布局、再把 Surface 事务提交给合成器。
     * 120Hz 屏上就是每秒 120 次跨进程事务，中端平板基本吃不下，表现就是光标一顿一顿。
     *
     * 改成"窗口一次定死在全屏 0,0，只改子 View 的位移"之后，移动光束完全在渲染线程里，
     * 不碰 WMS，也不触发 relayout —— 这是光标能跑满刷新率的前提。
     */
    private lateinit var hostView: FrameLayout
    private lateinit var cursorView: ImageView
    private lateinit var layoutParams: WindowManager.LayoutParams
    private val choreographer = Choreographer.getInstance()

    /** 长按蓄力环：只在按住期间出现，围在箭头外面。 */
    private lateinit var ringView: PressRingView
    private var ringSize = 0
    private var ringVisible = false

    private var lastX = Int.MIN_VALUE
    private var lastY = Int.MIN_VALUE
    private var frame = 0
    private var running = false

    /**
     * 光标窗口现在是挂在无障碍层上的吗？
     *
     * 普通悬浮窗（TYPE_APPLICATION_OVERLAY）的层级低于**系统输入法**和**通知栏**，
     * 平板上弹出软键盘或者下来了通知，光标就被压在下面看不见了 —— 而光标恰恰是
     * 唯一告诉你"现在点哪儿"的东西，一挡就完全没法用。
     *
     * 无障碍层（TYPE_ACCESSIBILITY_OVERLAY）在所有应用窗口、输入法、系统栏之上
     * （TalkBack 的绿框就是这一层，它必须永远可见）。代价是必须由无障碍服务自己的
     * context 添加窗口，所以要跟着无障碍的启停重建。
     */
    private var hostIsAcc = false
    private var lastHostCheck = 0L
    /** 无障碍层加窗失败的时刻。刚断开的瞬间 token 可能已失效，60 秒内不再试。 */
    private var accFailAt = 0L
    /** 临时放弃无障碍层，退回普通悬浮窗（至少光标得看得见）。 */
    private var forcePlain = false

    /**
     * 绘制用的落点（长度 2）。
     *
     * 位置本身来自 [CursorTimeline]：收包线程逐包把 (发送时刻, 位置) 记进时间轴，
     * 这里只负责"播放"其中"现在 − 38ms"那一刻的位置。
     * 为什么不让本循环自己采样：本循环每帧才看一眼，一帧内被 WiFi 攒着一起交上来的
     * 好几个包会被压成一条样本，时间轴又弯了。
     */
    private val sample = FloatArray(2)

    /** 光标是否因闲置被收起（收起时仍然记得最后位置，唤醒即归位）。 */
    private var hidden = false

    private lateinit var markView: View
    private var markSize = 0
    private var lastMarkX = Int.MIN_VALUE
    private var lastMarkY = Int.MIN_VALUE

    /**
     * 刷新循环挂在 Choreographer 上，跟屏幕刷新节拍走。
     *
     * 以前是 Handler.postDelayed(16)：周期是"16 + 这一帧干了多久"，实际在 17-20ms 之间飘，
     * 又和 vsync 不同步，于是同一段匀速滑动会被画成疏密不均的帧 —— 手感就是"不通畅"。
     * 挂在 vsync 回调上，节奏天然稳定，120Hz 屏也能跑满。
     */
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            try {
                onFrame(frameTimeNanos)
            } catch (_: Exception) {
            }
            if (running) choreographer.postFrameCallback(this)
        }
    }

    private fun onFrame(frameTimeNanos: Long) {
        val now = SystemClock.uptimeMillis()
        // 每约 0.5 秒校对一次屏幕尺寸：横竖屏切换后不更新会导致
        // 光标和点击按旧比例映射，越靠边偏得越多
        if (frame % 30 == 0) ensureScreenSize()
        // 无障碍开关状态变了就重建窗口层级：开了要提到输入法之上，
        // 关了得退回普通悬浮窗（否则无障碍 context 一销毁，光标跟着消失）
        if (now - lastHostCheck > 500) {
            lastHostCheck = now
            // 刚失败过就先别急着再试，否则每 0.5 秒拆一次窗口，光标会一直闪
            val wantAcc = PadAccessibilityService.instance() != null &&
                    (accFailAt == 0L || now - accFailAt > 60_000)
            if (wantAcc != hostIsAcc) {
                rebuildWindows()
                if (!running) return
            }
        }
        frame++
        applyVisibility(now)
        val sw = RuntimeBus.screenW
        val sh = RuntimeBus.screenH
        if (sw > 0 && sh > 0) {
            // 设置里改了光标大小就当场换尺寸，不用重连
            val (tw, th) = targetSize()
            val lp = cursorView.layoutParams
            if (lp.width != tw || lp.height != th) {
                cursorView.layoutParams =
                    FrameLayout.LayoutParams(tw, th, Gravity.TOP or Gravity.START)
                // 尺寸变了，缓存作废，这一帧重新落一次位
                lastX = Int.MIN_VALUE
                lastY = Int.MIN_VALUE
            }
            val cw = tw
            val ch = th
            // 箭头尖端才是"热点"：把尖端对齐到光标坐标，箭身自然向右下延伸。
            val hx = (cw * HOTSPOT_FX).toInt()
            val hy = (ch * HOTSPOT_FY).toInt()

            // 播放"现在 − 38ms"这一刻的位置：区间内插值，包还没到则做钟形外推。
            val sx: Float
            val sy: Float
            if (CursorTimeline.valueAt(now - PLAY_BUFFER_MS, sample)) {
                sx = sample[0].coerceIn(0f, 1f)
                sy = sample[1].coerceIn(0f, 1f)
            } else {
                // 时间轴还空着（服务刚起来、还没收到包），直接用逻辑位置
                sx = RuntimeBus.cursorX.coerceIn(0f, 1f)
                sy = RuntimeBus.cursorY.coerceIn(0f, 1f)
            }

            val tipX = (sx * sw).toInt().coerceIn(0, sw - 1)
            val tipY = (sy * sh).toInt().coerceIn(0, sh - 1)
            // 容器坐标 = 屏幕坐标 − 容器原点。贴左/上边时夹回 0：
            // 负位移会被窗口边界裁掉箭身，不如整体推回来一点，和桌面上指针贴边的观感一致。
            val tx = (tipX - hx - RuntimeBus.windowOffX).coerceAtLeast(0)
            val ty = (tipY - hy - RuntimeBus.windowOffY).coerceAtLeast(0)
            // 只改子 View 的位移：渲染线程内部完成，不进 WMS、不触发 relayout
            if (tx != lastX || ty != lastY) {
                lastX = tx
                lastY = ty
                cursorView.translationX = tx.toFloat()
                cursorView.translationY = ty.toFloat()
            }
            // 记录屏幕上这一刻的箭头尖端像素，点击就用它，保证所见即所点
            RuntimeBus.shownX = tx + hx + RuntimeBus.windowOffX
            RuntimeBus.shownY = ty + hy + RuntimeBus.windowOffY
            updateRing(now, tx, ty, cw, ch)
        }
        // 容器不再移动，偏移可以随时测，不必再等"静止那一帧"
        if (frame % 30 == 15) readWindowOffset()
        updateTapMark()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 重复启动不再叠加光标
        if (::cursorView.isInitialized) return START_STICKY
        ensureScreenSize()
        if (!startForegroundCompat()) {
            // 降级：不提升为前台服务，继续以普通服务运行
            RuntimeBus.status("前台服务受限，请在前台使用")
        }
        if (!SysSettings.canDrawOverlays(this) && PadAccessibilityService.instance() == null) {
            RuntimeBus.status("缺少悬浮窗权限，虚拟光标未显示")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!attachWindows()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 刚启动先显示出来；之后按"闲置多久"自动收起
        RuntimeBus.touch()
        running = true
        choreographer.postFrameCallback(frameCallback)
        RuntimeBus.status(
            if (hostIsAcc) "虚拟光标已显示（无障碍层，不会被键盘/通知遮挡）"
            else "虚拟光标已显示"
        )
        return START_STICKY
    }

    /**
     * 添加光标与落点标记。
     *
     * 只挂**一个**全屏透明窗口，两个控件都是它的子 View。窗口本身永不移动，
     * 位置靠子 View 的 translationX/Y 表达 —— 移动不进 WindowManager，
     * 也就不会每帧触发一次跨进程重排。
     *
     * 优先用无障碍服务自己的 context + TYPE_ACCESSIBILITY_OVERLAY：
     * 这一层的优先级高于系统输入法、通知栏、状态栏，平板弹出软键盘时光标不会消失。
     * 无障碍没开时退回普通悬浮窗（要 SYSTEM_ALERT_WINDOW 权限），层级较低但能用。
     */
    private fun attachWindows(): Boolean {
        val acc = if (forcePlain) null else PadAccessibilityService.instance()
        val useAcc = acc != null
        // View 必须用和 WindowManager 同一个 context 创建，跨 context 添加窗口会被系统拒绝
        val ctx: Context = acc ?: this
        windowManager = ctx.getSystemService(WINDOW_SERVICE) as WindowManager
        val type = when {
            useAcc -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }
        val (wPx, hPx) = targetSize()
        cursorView = ImageView(ctx).apply {
            setImageResource(R.drawable.cursor_arrow)
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = FrameLayout.LayoutParams(wPx, hPx, Gravity.TOP or Gravity.START)
            // 先藏到窗口外，等第一帧算好位置再出现，避免在左上角闪一下
            translationX = -10000f
            translationY = -10000f
        }
        hostView = FrameLayout(ctx).apply {
            // 子 View 贴边时允许超出布局边界；最终可见范围仍受窗口裁剪
            clipChildren = false
            clipToPadding = false
            isFocusable = false
            // 环在下、箭头上：环看起来是"围着光标"，而不是盖在光标上面
            ringView = PressRingView(ctx).apply {
                alpha = 0f
                visibility = View.INVISIBLE
                layoutParams = FrameLayout.LayoutParams(
                    dp(RING_MIN_DP), dp(RING_MIN_DP),
                    Gravity.TOP or Gravity.START
                )
                translationX = -10000f
                translationY = -10000f
            }
            addView(ringView)
            addView(cursorView)
        }
        layoutParams = WindowManager.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            type,
            // FLAG_LAYOUT_IN_SCREEN 是关键：没有它，窗口坐标系从状态栏下方算起，
            // 而手势注入用屏幕坐标，两边差一个状态栏高度 —— 这就是点击整体偏上的来源。
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        return try {
            windowManager.addView(hostView, layoutParams)
            RuntimeBus.overlayReady = true
            createTapMark(ctx)
            hostIsAcc = useAcc
            true
        } catch (e: Exception) {
            RuntimeBus.overlayReady = false
            RuntimeBus.status("光标显示失败：${e.message}")
            false
        }
    }

    /** 移除窗口。必须用当初添加它们的那个 WindowManager，所以要在 attachWindows 之前调。 */
    private fun detachWindows() {
        if (::hostView.isInitialized) {
            try {
                windowManager.removeView(hostView)
            } catch (_: Exception) {
            }
        }
        RuntimeBus.overlayReady = false
    }

    /** 层级切换：把窗口拆了按当前条件重建。 */
    private fun rebuildWindows() {
        detachWindows()
        // 拆掉后 layoutParams 还是旧的，位置缓存要作废，否则会把旧尺寸带进新窗口
        lastX = Int.MIN_VALUE
        lastY = Int.MIN_VALUE
        lastMarkX = Int.MIN_VALUE
        lastMarkY = Int.MIN_VALUE
        // 新环是 INVISIBLE 起的，这两个缓存必须归零，否则会一直不显示
        ringSize = 0
        ringVisible = false
        forcePlain = false
        if (!attachWindows()) {
            // 无障碍层的 token 可能刚失效。别让光标就这么没了——
            // 退回普通悬浮窗先保证看得见，60 秒后再试一次高层级。
            accFailAt = SystemClock.uptimeMillis()
            forcePlain = true
            if (!attachWindows()) {
                running = false
                return
            }
            RuntimeBus.status("光标层级切换失败，已退回普通悬浮窗")
            RuntimeBus.touch()
            return
        }
        RuntimeBus.touch()
        RuntimeBus.status(
            if (hostIsAcc) "光标已提到无障碍层，输入法和通知栏不会再挡住它"
            else "光标已退回普通悬浮层（无障碍关掉了）"
        )
    }

    /**
     * 闲置自动隐藏。
     *
     * 光标是盖在别人应用之上的悬浮窗，看视频、读文档时一直停在屏幕中间很碍事。
     * 一段时间没有任何操作就收起来（GONE，不挡视线也不占触摸），
     * 下次滑动/点击/长按一发生立刻回来——唤醒靠的是 RuntimeBus.lastActivityAt，
     * 所以"判断有没有人在用"和"画光标"是解耦的。
     */
    private fun applyVisibility(now: Long) {
        val hideMs = Settings.cursorHideMs
        val last = RuntimeBus.lastActivityAt
        val idle = if (last <= 0L) 0L else now - last
        val shouldHide = hideMs > 0 && idle >= hideMs
        if (shouldHide == hidden) return
        hidden = shouldHide
        try {
            cursorView.visibility = if (shouldHide) View.GONE else View.VISIBLE
        } catch (_: Exception) {
        }
        if (shouldHide) {
            LinkLog.add("cursor", "闲置 ${hideMs}ms，光标自动隐藏")
        } else {
            // 重新出现时按当前坐标强制重排一次，别用隐藏期间留下的缓存
            lastX = Int.MIN_VALUE
            lastY = Int.MIN_VALUE
            LinkLog.add("cursor", "有操作，光标已唤醒")
        }
    }

    /**
     * 落点标记：校准用，点一下就在真实注入位置闪一个红圈。
     * 平时 alpha=0 不可见，不占用视线也不拦截触摸。同样挂在全屏容器里，靠位移定位。
     */
    private fun createTapMark(ctx: Context) {
        markSize = dp(MARK_DP)
        markView = View(ctx).apply {
            setBackgroundResource(R.drawable.tap_mark)
            alpha = 0f
            layoutParams =
                FrameLayout.LayoutParams(markSize, markSize, Gravity.TOP or Gravity.START)
            translationX = -10000f
            translationY = -10000f
        }
        try {
            hostView.addView(markView)
        } catch (_: Exception) {
        }
    }

    /** 按最近一次点击的注入坐标摆红圈；圈心就是系统真正点到的位置。 */
    private fun updateTapMark() {
        if (!::markView.isInitialized) return
        val at = RuntimeBus.tapPulseAt
        val on = Settings.showTapMark && at > 0 &&
                SystemClock.uptimeMillis() - at < MARK_MS
        val targetAlpha = if (on) 1f else 0f
        if (markView.alpha != targetAlpha) markView.alpha = targetAlpha
        if (!on) return
        val r = markSize / 2
        val mx = (RuntimeBus.tapPulseX - r - RuntimeBus.windowOffX).toInt()
        val my = (RuntimeBus.tapPulseY - r - RuntimeBus.windowOffY).toInt()
        if (mx != lastMarkX || my != lastMarkY) {
            lastMarkX = mx
            lastMarkY = my
            markView.translationX = mx.toFloat()
            markView.translationY = my.toFloat()
        }
    }

    /**
     * 蓄力环：跟着光标走，进度完全由 [RuntimeBus.holdStartedAt] 推出来。
     *
     * 不接收"进度"而只接收"开始时刻"，是为了让环和手指共用同一个时钟：
     * 一旦让收包线程每包更新一次进度，WiFi 攒包时环会跟着一卡一卡，
     * 而它本来要表达的是"系统还差多久才认长按"这种纯本地的事。
     */
    private fun updateRing(now: Long, curTx: Int, curTy: Int, cw: Int, ch: Int) {
        if (!::ringView.isInitialized) return
        val started = RuntimeBus.holdStartedAt
        // 关掉开关只是把环藏起来，按住这件事本身照旧：holdStartedAt 仍由无障碍服务维护，
        // 丢弃位移、620ms 补足这些逻辑都不看这个开关。所以"隐藏"可以随时切回来，
        // 不会影响已经按下的那一次拖拽。
        val active = started > 0L && Settings.showHoldRing

        // 出现/消失都走几帧渐变，硬切会在屏幕上"啪"一下
        val target = if (active) 1f else 0f
        val next = ringView.alpha + (target - ringView.alpha) * 0.3f
        ringView.alpha = if (kotlin.math.abs(target - next) < 0.02f) target else next
        if (ringView.alpha <= 0.01f) {
            if (ringVisible) {
                ringVisible = false
                ringView.visibility = View.INVISIBLE
            }
            return
        }
        if (!ringVisible) {
            ringVisible = true
            ringView.visibility = View.VISIBLE
        }

        // 直径跟着光标大小走，但不小于 46dp —— 再小就看不出走了多少
        val want = (maxOf(cw, ch) + dp(RING_GAP_DP)).coerceAtLeast(dp(RING_MIN_DP))
        if (want != ringSize) {
            ringSize = want
            ringView.layoutParams =
                FrameLayout.LayoutParams(want, want, Gravity.TOP or Gravity.START)
        }
        // 环心对准箭头的视觉中心；对准尖端的话环会有一大半压在箭身外面
        ringView.translationX = curTx + cw / 2f - ringSize / 2f
        ringView.translationY = curTy + ch / 2f - ringSize / 2f
        if (!active) return

        val ready = RuntimeBus.holdReadyAt
        val total = (ready - started).coerceAtLeast(1L)
        ringView.progress = (now - started).toFloat() / total
        if (now >= ready) {
            ringView.locked = ((now - ready).toFloat() / LOCK_MS).coerceIn(0f, 1f)
            ringView.burst = (1f - (now - ready).toFloat() / BURST_MS).coerceIn(0f, 1f)
        } else {
            ringView.locked = 0f
            ringView.burst = 0f
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    /** 按设置里的箭头高度（dp）算出控件像素尺寸，宽高比固定为箭头的 20:27。 */
    private fun targetSize(): Pair<Int, Int> {
        val h = dp(Settings.cursorDp).coerceAtLeast(1)
        val w = (h * ARROW_W / ARROW_H + 0.5f).toInt().coerceAtLeast(1)
        return Pair(w, h)
    }

    private val loc = IntArray(2)
    private var pendingOffX = Int.MIN_VALUE
    private var pendingOffY = Int.MIN_VALUE

    /**
     * 实测容器窗口相对屏幕原点的偏移。
     *
     * 正常加了 FLAG_LAYOUT_IN_SCREEN + FLAG_LAYOUT_NO_LIMITS 后应该是 (0,0)；
     * 少数 ROM 仍会从状态栏下方算起，那就得靠这个值把屏幕坐标换算回容器坐标，
     * 否则点击会整体偏一个状态栏的高度。
     *
     * 容器本身不移动（移动的是子 View），所以随时读都是当次布局的真实值，
     * 不用再等"静止那一帧"。连续两次一致才采纳，避免布局过程中读到半成品。
     */
    private fun readWindowOffset() {
        if (!::hostView.isInitialized) return
        try {
            hostView.getLocationOnScreen(loc)
        } catch (_: Exception) {
            return
        }
        val dx = loc[0]
        val dy = loc[1]
        if (kotlin.math.abs(dx) > 220 || kotlin.math.abs(dy) > 220) return
        if (dx != pendingOffX || dy != pendingOffY) {
            pendingOffX = dx
            pendingOffY = dy
            return
        }
        if (RuntimeBus.windowOffX != dx || RuntimeBus.windowOffY != dy) {
            RuntimeBus.windowOffX = dx
            RuntimeBus.windowOffY = dy
            LinkLog.add("cursor", "窗口原点偏移校正为 ($dx,$dy)")
        }
    }

    /** 读出真实屏幕像素尺寸；尺寸变了就更新（横竖屏切换、分屏退出等）。 */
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
                LinkLog.add("screen", "屏幕尺寸更新为 ${size.x}x${size.y}")
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1001, notification)
            }
            true
        } catch (first: Throwable) {
            Log.e("TouchpadFgs", "startForeground failed", first)
            try {
                startForeground(1001, simpleNotification())
                true
            } catch (second: Throwable) {
                Log.e("TouchpadFgs", "fallback startForeground failed", second)
                false
            }
        }
    }

    private fun simpleNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("触摸板")
            .setOngoing(true)
            .build()
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, TabletActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("虚拟光标运行中")
            .setContentText("手机触摸板正在控制本设备")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        RuntimeBus.overlayReady = false
        running = false
        choreographer.removeFrameCallback(frameCallback)
        if (::hostView.isInitialized) {
            try {
                windowManager.removeView(hostView)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        private const val CHANNEL_ID = "touchpad_cursor"

        /** 箭头的宽高比，与 drawable/cursor_arrow.xml 的视口 20x27 一致。 */
        private const val ARROW_W = 20f
        private const val ARROW_H = 27f

        /**
         * 绘制用的延迟缓冲（ms）。
         *
         * 光标"播放"的是现在 − 38ms 时刻的位置。这个数必须同时盖住
         * 「基准延迟 25ms」和「到达抖动」，否则每隔几帧就取不到样本、
         * 退化成外推，反而更抖。
         *
         * 数值是仿真实测出来的：38ms 时，均匀 / ±8ms 抖动 / WiFi 攒包 40ms /
         * 攒包 100ms 四种情况的每帧位移变异系数都是 0.03，几乎匀速；
         * 降到 22ms 时前两种会退化到 0.4~0.5 并出现 25% 的"顿帧"。
         * 代价是多 16ms 延迟，远低于人的感知阈值，换来的是一条不抖的轨迹。
         */
        private const val PLAY_BUFFER_MS = 38L

        /** 点击落点标记的直径（dp）与显示时长（ms）。 */
        private const val MARK_DP = 22
        private const val MARK_MS = 700L

        /** 蓄力环直径 = 光标长边 + 这个间距（dp），并保证不小于 RING_MIN_DP。 */
        private const val RING_GAP_DP = 18
        private const val RING_MIN_DP = 46

        /** 走满后环收细的时长；余晖扩散的时长。两者都短于一次呼吸，只是"咔哒"一下。 */
        private const val LOCK_MS = 260f
        private const val BURST_MS = 320f

        /**
         * 箭头尖端（热点）在控件内的位置比例。
         * 顶点在 drawable 里的 (2.5, 2)，圆角描边会向上多出 1.2 个单位，
         * 所以可见的尖端在 (2.5, 0.8)，热点按可见尖端算，保证所见即所点。
         */
        private const val HOTSPOT_FX = 2.5f / 20f
        private const val HOTSPOT_FY = 0.8f / 27f
    }
}
