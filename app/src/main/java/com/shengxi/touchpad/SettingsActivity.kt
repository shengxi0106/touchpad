package com.shengxi.touchpad

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

/**
 * 光标与手感参数调整页。
 *
 * 拖动时立即写入内存里的 Settings（平板上的光标会当场变大变小），
 * 每一项各写各的 key。全部持久化，下次打开还是这个值。
 */
class SettingsActivity : Activity() {

    private lateinit var seekCursor: SeekBar
    private lateinit var seekSpeed: SeekBar
    private lateinit var seekSlop: SeekBar
    private lateinit var seekLong: SeekBar
    private lateinit var seekOffX: SeekBar
    private lateinit var seekOffY: SeekBar
    private lateinit var seekHide: SeekBar

    private lateinit var tvCursor: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvSlop: TextView
    private lateinit var tvLong: TextView
    private lateinit var tvOffX: TextView
    private lateinit var tvOffY: TextView
    private lateinit var tvHide: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        Settings.load(this)

        seekCursor = findViewById(R.id.seek_cursor)
        seekSpeed = findViewById(R.id.seek_speed)
        seekSlop = findViewById(R.id.seek_slop)
        seekLong = findViewById(R.id.seek_long)
        seekOffX = findViewById(R.id.seek_off_x)
        seekOffY = findViewById(R.id.seek_off_y)
        seekHide = findViewById(R.id.seek_hide)
        tvCursor = findViewById(R.id.tv_cursor_val)
        tvSpeed = findViewById(R.id.tv_speed_val)
        tvSlop = findViewById(R.id.tv_slop_val)
        tvLong = findViewById(R.id.tv_long_val)
        tvOffX = findViewById(R.id.tv_off_x_val)
        tvOffY = findViewById(R.id.tv_off_y_val)
        tvHide = findViewById(R.id.tv_hide_val)

        // 滑块只表达"从最小值往上走多少"，换算全在这里，界面里不出现魔法数字
        seekCursor.max = Settings.MAX_CURSOR_DP - Settings.MIN_CURSOR_DP
        seekSpeed.max = Settings.MAX_SPEED_X10 - Settings.MIN_SPEED_X10
        seekSlop.max = Settings.MAX_TAP_SLOP_DP - Settings.MIN_TAP_SLOP_DP
        seekLong.max = (Settings.MAX_LONG_PRESS_MS - Settings.MIN_LONG_PRESS_MS) / Settings.LONG_PRESS_STEP
        seekOffX.max = Settings.MAX_TAP_OFFSET - Settings.MIN_TAP_OFFSET
        seekOffY.max = Settings.MAX_TAP_OFFSET - Settings.MIN_TAP_OFFSET
        seekHide.max = (Settings.MAX_CURSOR_HIDE_MS - Settings.MIN_CURSOR_HIDE_MS) / Settings.CURSOR_HIDE_STEP

        applyValues(
            Settings.cursorDp,
            (Settings.speed * 10f + 0.5f).toInt(),
            Settings.tapSlopDp,
            Settings.longPressMs,
            Settings.tapOffsetX,
            Settings.tapOffsetY,
            Settings.cursorHideMs
        )

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                renderLabels()
                // 拖动过程中就生效：平板上的光标会跟着变大变小，
                // 微调滑块也是边拖边试，松手前就能看出点得准不准
                if (fromUser && bar != null) saveOne(bar)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {
                LinkLog.add(
                    "settings",
                    "光标 ${Settings.cursorDp}dp · 速度 ${Settings.speed}× · 容差 ${Settings.tapSlopDp}dp · " +
                            "长按 ${Settings.longPressMs}ms · 微调 ${Settings.tapOffsetX},${Settings.tapOffsetY} · " +
                            "隐藏 ${Settings.cursorHideMs}ms"
                )
            }
        }
        listOf(seekCursor, seekSpeed, seekSlop, seekLong, seekOffX, seekOffY, seekHide)
            .forEach { it.setOnSeekBarChangeListener(listener) }

        val swMark = findViewById<Switch>(R.id.sw_tap_mark)
        swMark.isChecked = Settings.showTapMark
        swMark.setOnCheckedChangeListener { _, checked ->
            Settings.setShowTapMark(this, checked)
            LinkLog.add("settings", if (checked) "已打开点击落点标记" else "已关闭点击落点标记")
        }

        val swLive = findViewById<Switch>(R.id.sw_live_drag)
        swLive.isChecked = Settings.liveDrag
        swLive.setOnCheckedChangeListener { _, checked ->
            Settings.setLiveDrag(this, checked)
            LinkLog.add("settings", if (checked) "双指滑动改为实时跟随" else "双指滑动改为抬手后滑一次")
        }

        val swNatural = findViewById<Switch>(R.id.sw_natural_scroll)
        swNatural.isChecked = Settings.naturalScroll
        swNatural.setOnCheckedChangeListener { _, checked ->
            Settings.setNaturalScroll(this, checked)
            LinkLog.add(
                "settings",
                if (checked) "双指方向：自然滚动（内容跟着手指走）"
                else "双指方向：传统滚轮（内容反向走）"
            )
        }

        val swRing = findViewById<Switch>(R.id.sw_hold_ring)
        swRing.isChecked = Settings.showHoldRing
        swRing.setOnCheckedChangeListener { _, checked ->
            Settings.setShowHoldRing(this, checked)
            LinkLog.add("settings", if (checked) "已显示长按蓄力环" else "已隐藏长按蓄力环")
        }

        findViewById<Button>(R.id.btn_reset).setOnClickListener {
            Settings.reset(this)
            applyValues(
                Settings.cursorDp,
                (Settings.speed * 10f + 0.5f).toInt(),
                Settings.tapSlopDp,
                Settings.longPressMs,
                Settings.tapOffsetX,
                Settings.tapOffsetY,
                Settings.cursorHideMs
            )
            swMark.isChecked = Settings.showTapMark
            swLive.isChecked = Settings.liveDrag
            swRing.isChecked = Settings.showHoldRing
            swNatural.isChecked = Settings.naturalScroll
            LinkLog.add("settings", "已恢复默认参数")
        }
    }

    private fun applyValues(
        cursorDp: Int,
        speedX10: Int,
        slopDp: Int,
        longMs: Int,
        offX: Int,
        offY: Int,
        hideMs: Int
    ) {
        seekCursor.progress = cursorDp - Settings.MIN_CURSOR_DP
        seekSpeed.progress = speedX10 - Settings.MIN_SPEED_X10
        seekSlop.progress = slopDp - Settings.MIN_TAP_SLOP_DP
        seekLong.progress = (longMs - Settings.MIN_LONG_PRESS_MS) / Settings.LONG_PRESS_STEP
        seekOffX.progress = offX - Settings.MIN_TAP_OFFSET
        seekOffY.progress = offY - Settings.MIN_TAP_OFFSET
        seekHide.progress = (hideMs - Settings.MIN_CURSOR_HIDE_MS) / Settings.CURSOR_HIDE_STEP
        renderLabels()
    }

    private fun cursorDp() = Settings.MIN_CURSOR_DP + seekCursor.progress
    private fun speedX10() = Settings.MIN_SPEED_X10 + seekSpeed.progress
    private fun slopDp() = Settings.MIN_TAP_SLOP_DP + seekSlop.progress
    private fun longMs() = Settings.MIN_LONG_PRESS_MS + seekLong.progress * Settings.LONG_PRESS_STEP
    private fun offX() = Settings.MIN_TAP_OFFSET + seekOffX.progress
    private fun offY() = Settings.MIN_TAP_OFFSET + seekOffY.progress
    private fun hideMs() = Settings.MIN_CURSOR_HIDE_MS + seekHide.progress * Settings.CURSOR_HIDE_STEP

    private fun renderLabels() {
        tvCursor.text = "${cursorDp()} dp"
        tvSpeed.text = String.format(Locale.US, "%.1f×", speedX10() / 10f)
        tvSlop.text = "${slopDp()} dp"
        tvLong.text = "${longMs()} ms"
        tvOffX.text = signed(offX())
        tvOffY.text = signed(offY())
        tvHide.text = if (hideMs() == 0) "不隐藏" else String.format(Locale.US, "%.1f s", hideMs() / 1000f)
    }

    private fun signed(value: Int): String = if (value > 0) "+$value px" else "$value px"

    private fun saveOne(bar: SeekBar) {
        when (bar.id) {
            R.id.seek_cursor -> Settings.setCursorDp(this, cursorDp())
            R.id.seek_speed -> Settings.setSpeedX10(this, speedX10())
            R.id.seek_slop -> Settings.setTapSlopDp(this, slopDp())
            R.id.seek_long -> Settings.setLongPressMs(this, longMs())
            R.id.seek_off_x -> Settings.setTapOffsetX(this, offX())
            R.id.seek_off_y -> Settings.setTapOffsetY(this, offY())
            R.id.seek_hide -> Settings.setCursorHideMs(this, hideMs())
        }
    }
}
