package com.shengxi.touchpad

import kotlin.math.exp

/**
 * 光标位置的时间轴，跨线程共享。
 *
 * 为什么要单独放在这里，而不是在光标刷新循环里采样：
 * 刷新循环每帧（8~16ms）才看一眼光标位置，而 WiFi 会把这期间的几个包**在同一帧里**
 * 一起交上来。如果在渲染端按帧采样，一帧内到的三个包会被压成一条样本，
 * 时间轴又被压弯了 —— 前面所有努力都白做。所以必须由**收包线程逐包**记录。
 *
 * 写入方：PadServer 的收包线程（D2）、无障碍服务的拖动回调（BH/BD）。
 * 读取方：CursorOverlayService 的 vsync 回调。临界区只有几个数的拷贝，锁的开销可忽略。
 */
object CursorTimeline {
    /** 8ms 一包时约覆盖 190ms 历史；缓冲只要 38ms，留足余量应付攒包。 */
    private val trail = Trail(24)

    @Synchronized
    fun push(at: Long, x: Float, y: Float) {
        trail.push(at, x, y)
    }

    /**
     * 取 [rt] 时刻的位置写进 [out]（长度 2）。
     * 返回 false 表示还没有任何样本，调用方应退回逻辑光标位置。
     */
    @Synchronized
    fun valueAt(rt: Long, out: FloatArray): Boolean {
        if (trail.isEmpty) return false
        trail.valueAt(rt, out)
        return true
    }

    @Synchronized
    fun reset() {
        trail.clear()
    }
}

/**
 * 目标位置的滑动时间轴。
 *
 * 手指是在连续移动的，但网络送来的"目标位置"是一包一跳的，到达间隔随
 * WiFi 省电、AP 缓冲、系统调度而变。渲染如果直接追目标，就只能是
 * "追得急 → 等下一包 → 再追急"，画出来一卡一卡。
 *
 * 这里把它们记成 (时刻, 位置) 的样本序列，渲染时去查"现在 − 38ms"这一刻的位置：
 * 落在两个样本之间就线性插值（连续），落在末尾之后（包还没到）就做钟形外推
 * （短间隙顺延一点，长间隙自动收回真实位置）。
 */
private class Trail(private val cap: Int = 16) {
    private val t = LongArray(cap)
    private val x = FloatArray(cap)
    private val y = FloatArray(cap)
    private var n = 0

    val isEmpty: Boolean get() = n == 0

    fun clear() {
        n = 0
    }

    fun push(at: Long, nx: Float, ny: Float) {
        if (n > 0 && at == t[n - 1]) {
            // 同一毫秒里来了好几包：只留最后的落点，否则会造出跨度为 0 的区间
            x[n - 1] = nx
            y[n - 1] = ny
            return
        }
        // 时钟回拨或乱序时也要保持单调，否则插值区间会跑到负长度
        val stamp = if (n > 0 && at < t[n - 1]) t[n - 1] + 1 else at
        if (n == cap) {
            // 容量很小，直接左移丢最旧的一条，比环形下标好读也够快
            System.arraycopy(t, 1, t, 0, cap - 1)
            System.arraycopy(x, 1, x, 0, cap - 1)
            System.arraycopy(y, 1, y, 0, cap - 1)
            n = cap - 1
        }
        t[n] = stamp
        x[n] = nx
        y[n] = ny
        n++
    }

    /** 取 rt 时刻的位置写进 out（长度 2）。rt 用调用方的单调时钟，单位 ms。 */
    fun valueAt(rt: Long, out: FloatArray) {
        if (n == 0) {
            out[0] = 0.5f
            out[1] = 0.5f
            return
        }
        if (n == 1 || rt <= t[0]) {
            out[0] = x[0]
            out[1] = y[0]
            return
        }
        val last = n - 1
        if (rt >= t[last]) {
            // 外推：f = GAIN · k · e^(1−k)，k = 滞后/峰值。
            // k=0 时 f=0（刚过末样本，不外推）；k=1 时 f=GAIN（峰值）；
            // k 再大迅速衰减到 0 —— 手停下时宁可少补，绝不能一直往前冲。
            val over = (rt - t[last]).toFloat()
            val k = over / EXTRAP_PEAK_MS
            val f = EXTRAP_GAIN * k * exp(1f - k)
            out[0] = x[last] + (x[last] - x[last - 1]) * f
            out[1] = y[last] + (y[last] - y[last - 1]) * f
            return
        }
        var i = 1
        while (i < last && t[i] < rt) i++
        val span = (t[i] - t[i - 1]).coerceAtLeast(1L).toFloat()
        val a = ((rt - t[i - 1]) / span).coerceIn(0f, 1f)
        out[0] = x[i - 1] + (x[i] - x[i - 1]) * a
        out[1] = y[i - 1] + (y[i] - y[i - 1]) * a
    }

    companion object {
        /** 外推强度的峰值：最多补出最后一段位移的一半。 */
        private const val EXTRAP_GAIN = 0.5f

        /** 外推达到峰值所需的滞后（ms），同时也是回收的尺度。 */
        private const val EXTRAP_PEAK_MS = 24f
    }
}
