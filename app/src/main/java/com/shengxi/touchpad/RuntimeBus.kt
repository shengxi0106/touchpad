package com.shengxi.touchpad

/** 进程内共享状态：接收端各组件通过它交换光标位置、屏幕尺寸与命令。 */
object RuntimeBus {
    @Volatile var cursorX = 0.5f
    @Volatile var cursorY = 0.5f
    @Volatile var screenW = 0
    @Volatile var screenH = 0

    /**
     * 光标此刻在屏幕上"真正画出来"的箭头尖端坐标（像素）。
     * cursorX/Y 是逻辑位置，屏幕刷新有 1-2 帧延迟；点击必须落在用户看到的位置上，
     * 否则快速甩动后马上点会偏出去几十像素。由 CursorOverlayService 的刷新循环写入。
     */
    @Volatile var shownX = -1
    @Volatile var shownY = -1

    /**
     * 悬浮窗坐标系相对屏幕原点的偏移（像素）。
     *
     * 这是"点击歪掉"的真正来源：WindowManager 给的 x/y 是相对**窗口坐标系**的，
     * 而手势注入用的是**屏幕坐标**。窗口被状态栏/挖孔等装饰顶下去多少，
     * 点击就会整体偏多少。这个值由 getLocationOnScreen 实测得到，
     * 正常加了 FLAG_LAYOUT_IN_SCREEN 后应该是 0。
     */
    @Volatile var windowOffX = 0
    @Volatile var windowOffY = 0

    /** 最近一次点击真正注入的屏幕坐标 + 时间戳，供光标层画落点标记（校准用）。 */
    @Volatile var tapPulseX = 0f
    @Volatile var tapPulseY = 0f
    @Volatile var tapPulseAt = 0L

    /** 悬浮窗光标是否真的显示出来了。 */
    @Volatile var overlayReady = false

    /** 已经成功注入的手势次数，用来判断无障碍是否真的在工作。 */
    @Volatile var gestureCount = 0

    /**
     * 最近一次"有人在用触摸板"的时刻（uptimeMillis）。
     * 光标移动、点击、长按、滑动都会刷新它，光标层据此在闲置几秒后自动收起。
     */
    @Volatile var lastActivityAt = 0L
        private set

    /** 记一次操作。位置更新线程和手势线程都会调，只写一个 long，没有锁。 */
    fun touch() {
        lastActivityAt = android.os.SystemClock.uptimeMillis()
    }

    @Volatile var commandListener: ((String) -> Unit)? = null
    @Volatile var statusListener: ((String) -> Unit)? = null

    fun status(text: String) {
        statusListener?.invoke(text)
    }
}
