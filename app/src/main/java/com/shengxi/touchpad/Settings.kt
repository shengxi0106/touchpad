package com.shengxi.touchpad

import android.content.Context

/**
 * 用户可调参数。
 *
 * 全部落在 SharedPreferences 里，并且缓存成 @Volatile 字段：
 * 发送线程、悬浮窗刷新循环每帧都会读，不能每次都去查 SP。
 * 改完立即生效，不需要重连。
 *
 * 每个 setter 只写自己那一项，改动即时落盘——设置页是逐项调整的，
 * 不需要"把六个数一起存一遍"。
 */
object Settings {
    private const val FILE = "touchpad_settings"
    private const val KEY_CURSOR_DP = "cursor_dp"
    private const val KEY_SPEED_X10 = "speed_x10"
    private const val KEY_TAP_SLOP = "tap_slop_dp"
    private const val KEY_LONG_PRESS = "long_press_ms"
    private const val KEY_OFFSET_X = "tap_offset_x"
    private const val KEY_OFFSET_Y = "tap_offset_y"
    private const val KEY_SHOW_TAP_MARK = "show_tap_mark"
    private const val KEY_LIVE_DRAG = "live_drag"
    private const val KEY_CURSOR_HIDE = "cursor_hide_ms"
    private const val KEY_SHOW_HOLD_RING = "show_hold_ring"
    private const val KEY_NATURAL_SCROLL = "natural_scroll"

    // 默认值
    const val DEF_CURSOR_DP = 27
    const val DEF_SPEED_X10 = 10
    const val DEF_TAP_SLOP_DP = 8
    const val DEF_LONG_PRESS_MS = 430
    const val DEF_CURSOR_HIDE_MS = 3000

    // 取值范围（设置页滑块的量程也由它决定）
    const val MIN_CURSOR_DP = 14
    const val MAX_CURSOR_DP = 48
    const val MIN_SPEED_X10 = 4
    const val MAX_SPEED_X10 = 30
    const val MIN_TAP_SLOP_DP = 4
    const val MAX_TAP_SLOP_DP = 24
    const val MIN_LONG_PRESS_MS = 200
    const val MAX_LONG_PRESS_MS = 800
    const val MIN_TAP_OFFSET = -80
    const val MAX_TAP_OFFSET = 80
    const val MIN_CURSOR_HIDE_MS = 0
    const val MAX_CURSOR_HIDE_MS = 10000

    /** 光标自动隐藏滑块的步进（毫秒）。 */
    const val CURSOR_HIDE_STEP = 500

    /** 长按时间滑块的步进（毫秒）。 */
    const val LONG_PRESS_STEP = 10

    /** 光标箭头高度（dp），宽度按箭头 20:27 的比例推出。 */
    @Volatile var cursorDp = DEF_CURSOR_DP
        private set

    /** 移动速度倍数：1.0 = 手机滑满触摸区一屏宽，平板光标正好走满一屏宽。 */
    @Volatile var speed = 1.0f
        private set

    /** 轻点容差（dp）：按下后位移小于它仍算点击，大于它才算滑动。 */
    @Volatile var tapSlopDp = DEF_TAP_SLOP_DP
        private set

    /** 长按触发时间（ms）。 */
    @Volatile var longPressMs = DEF_LONG_PRESS_MS
        private set

    /** 点击位置微调（屏幕像素）。正常应为 0，只在自动校正后仍有残留偏差时手调。 */
    @Volatile var tapOffsetX = 0
        private set
    @Volatile var tapOffsetY = 0
        private set

    /** 校准用：每次点击在平板上闪一个红圈，圈心就是系统真正点到的位置。 */
    @Volatile var showTapMark = false
        private set

    /**
     * 双指滑动是否"实时跟随"：开着时手指一动平板内容就跟着动（像真的在拖）；
     * 关掉则退回旧行为——抬手后才滑一次。链路抖、包变长时实时跟随会有滞后感，
     * 关掉反而更利落，所以留成开关。
     */
    @Volatile var liveDrag = true
        private set

    /**
     * 闲置多少毫秒后自动隐藏光标；0 = 一直显示。
     * 光标是悬浮在别人应用上的东西，看视频、读文档时一直杵在那儿很碍事，
     * 所以默认 3 秒没动就收起来，下次一碰触摸板立刻回来。
     */
    @Volatile var cursorHideMs = DEF_CURSOR_HIDE_MS
        private set

    /**
     * 长按蓄力环：按住时光标外画一圈进度，走满表示"现在可以拖了"。
     *
     * 它只是提示，关掉之后长按拖拽照常能用（控制端该等的时间照等）。
     * 有人喜欢这个反馈，有人嫌它挡着看内容，所以留成开关，默认开着——
     * 没有它的话，"按住之后到底能不能拖"完全看不出来，只能靠试。
     */
    @Volatile var showHoldRing = true
        private set

    /**
     * 双指滚动的方向（只影响蓝牙模式）。
     *
     * true = 自然滚动：手指往下滑，内容跟着往下走，和局域网模式、iPad 触摸板一致。
     * false = 传统滚轮：手指往下滑，内容往上走（旧版蓝牙的行为）。
     *
     * 默认 true，因为局域网模式一直是对的——蓝牙既然能和它不一样，就是蓝牙这边反了。
     */
    @Volatile var naturalScroll = true
        private set

    fun load(ctx: Context) {
        val sp = prefs(ctx)
        cursorDp = sp.getInt(KEY_CURSOR_DP, DEF_CURSOR_DP)
            .coerceIn(MIN_CURSOR_DP, MAX_CURSOR_DP)
        speed = sp.getInt(KEY_SPEED_X10, DEF_SPEED_X10)
            .coerceIn(MIN_SPEED_X10, MAX_SPEED_X10) / 10f
        tapSlopDp = sp.getInt(KEY_TAP_SLOP, DEF_TAP_SLOP_DP)
            .coerceIn(MIN_TAP_SLOP_DP, MAX_TAP_SLOP_DP)
        longPressMs = sp.getInt(KEY_LONG_PRESS, DEF_LONG_PRESS_MS)
            .coerceIn(MIN_LONG_PRESS_MS, MAX_LONG_PRESS_MS)
        tapOffsetX = sp.getInt(KEY_OFFSET_X, 0).coerceIn(MIN_TAP_OFFSET, MAX_TAP_OFFSET)
        tapOffsetY = sp.getInt(KEY_OFFSET_Y, 0).coerceIn(MIN_TAP_OFFSET, MAX_TAP_OFFSET)
        showTapMark = sp.getBoolean(KEY_SHOW_TAP_MARK, false)
        liveDrag = sp.getBoolean(KEY_LIVE_DRAG, true)
        cursorHideMs = sp.getInt(KEY_CURSOR_HIDE, DEF_CURSOR_HIDE_MS)
            .coerceIn(MIN_CURSOR_HIDE_MS, MAX_CURSOR_HIDE_MS)
        showHoldRing = sp.getBoolean(KEY_SHOW_HOLD_RING, true)
        naturalScroll = sp.getBoolean(KEY_NATURAL_SCROLL, true)
    }

    fun setCursorDp(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_CURSOR_DP, MAX_CURSOR_DP)
        cursorDp = v
        prefs(ctx).edit().putInt(KEY_CURSOR_DP, v).apply()
    }

    fun setSpeedX10(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_SPEED_X10, MAX_SPEED_X10)
        speed = v / 10f
        prefs(ctx).edit().putInt(KEY_SPEED_X10, v).apply()
    }

    fun setTapSlopDp(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_TAP_SLOP_DP, MAX_TAP_SLOP_DP)
        tapSlopDp = v
        prefs(ctx).edit().putInt(KEY_TAP_SLOP, v).apply()
    }

    fun setLongPressMs(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_LONG_PRESS_MS, MAX_LONG_PRESS_MS)
        longPressMs = v
        prefs(ctx).edit().putInt(KEY_LONG_PRESS, v).apply()
    }

    fun setTapOffsetX(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_TAP_OFFSET, MAX_TAP_OFFSET)
        tapOffsetX = v
        prefs(ctx).edit().putInt(KEY_OFFSET_X, v).apply()
    }

    fun setTapOffsetY(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_TAP_OFFSET, MAX_TAP_OFFSET)
        tapOffsetY = v
        prefs(ctx).edit().putInt(KEY_OFFSET_Y, v).apply()
    }

    fun setShowTapMark(ctx: Context, value: Boolean) {
        showTapMark = value
        prefs(ctx).edit().putBoolean(KEY_SHOW_TAP_MARK, value).apply()
    }

    fun setLiveDrag(ctx: Context, value: Boolean) {
        liveDrag = value
        prefs(ctx).edit().putBoolean(KEY_LIVE_DRAG, value).apply()
    }

    fun setCursorHideMs(ctx: Context, value: Int) {
        val v = value.coerceIn(MIN_CURSOR_HIDE_MS, MAX_CURSOR_HIDE_MS)
        cursorHideMs = v
        prefs(ctx).edit().putInt(KEY_CURSOR_HIDE, v).apply()
    }

    fun setShowHoldRing(ctx: Context, value: Boolean) {
        showHoldRing = value
        prefs(ctx).edit().putBoolean(KEY_SHOW_HOLD_RING, value).apply()
    }

    fun setNaturalScroll(ctx: Context, value: Boolean) {
        naturalScroll = value
        prefs(ctx).edit().putBoolean(KEY_NATURAL_SCROLL, value).apply()
    }

    fun reset(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        load(ctx)
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
