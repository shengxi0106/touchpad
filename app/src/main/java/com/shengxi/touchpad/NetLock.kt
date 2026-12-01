package com.shengxi.touchpad

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log

/**
 * 申请 WiFi 低延迟模式，别让无线网卡在"没流量"的间隙进省电。
 *
 * 这是触控板光标"一卡一卡"的一个隐形来源：
 * Android 默认允许 WiFi 芯片在空闲时进入 PS（省电）模式，芯片会把收到的包先攒着，
 * 等下一个 DTIM 周期（常见 100ms 上下）再一次性交给系统。
 * 手机端明明每 8ms 就发一个包，平板端却是一批一批收到 —— 画出来就是
 * "停一下、冲一段"。两端都持有这个锁，收发两侧的攒包都会被压下去。
 *
 * 注意：它只是"申请别省电"，不改变任何其它行为，但会明显增加耗电，
 * 所以不用时必须 release —— 这里由链路的建立/断开负责配对。
 */
object NetLock {
    private var lock: WifiManager.WifiLock? = null
    private var holder = ""
    private var appCtx: Context? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    @Synchronized
    fun acquire(who: String) {
        if (lock != null) return
        val ctx = appCtx ?: return
        try {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            @Suppress("DEPRECATION")
            val highPerf = WifiManager.WIFI_MODE_FULL_HIGH_PERF
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                highPerf
            }
            val l = wm.createWifiLock(mode, "touchpad:$who") ?: return
            l.setReferenceCounted(false)
            l.acquire()
            lock = l
            holder = who
            LinkLog.add("net", "WiFi 低延迟模式已开启（$who）")
        } catch (e: Throwable) {
            Log.w("NetLock", "申请 WifiLock 失败：${e.message}")
        }
    }

    @Synchronized
    fun release() {
        val l = lock ?: return
        lock = null
        try {
            if (l.isHeld) l.release()
        } catch (_: Throwable) {
        }
        LinkLog.add("net", "WiFi 低延迟模式已关闭（$holder）")
        holder = ""
    }

    /** 当前是否持有，供状态面板显示。 */
    @Synchronized
    fun isHeld(): Boolean = lock != null
}
