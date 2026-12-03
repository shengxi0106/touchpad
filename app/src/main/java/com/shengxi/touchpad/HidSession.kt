package com.shengxi.touchpad

import android.content.Context

/**
 * 蓝牙键鼠会话的"全局唯一持有者"。
 *
 * 为什么不能像以前那样让 PhoneActivity 自己 new 一个 HidLink：
 * Activity 一销毁就得注销注册，而"注销"在系统眼里和"被别的 App 抢走了"是同一件事，
 * 会回调 onAppStatusChanged(false)。结果就是用户一退出界面，手机就掉线、还弹一句
 * "注册被系统收回"——而用户想要的是：退出界面后鼠标继续能用，回来接着用。
 *
 * 所以把会话抬到进程级：Activity 只当"显示器"，进来看状态、走了不清场。
 * 进程靠 BtMouseService 那个前台服务保着，只有用户明确点"退出蓝牙模式"才真的断。
 */
object HidSession {

    /** 0 关 1 等待/连接中 2 已连接 3 出错 —— 和 PhoneActivity 里的 btState 同一套编号 */
    @Volatile
    var state = 0
        private set

    /** 已连上的设备名。断开时清空。 */
    @Volatile
    var name = ""
        private set

    var link: HidLink? = null
        private set

    var tr: HidTranslator? = null
        private set

    /** Activity 进来时挂上、销毁时清掉，避免持有已死的界面。 */
    var onChanged: ((Int, String) -> Unit)? = null

    fun ensure(ctx: Context): HidLink {
        link?.let { return it }
        val app = ctx.applicationContext
        val l = HidLink(app)
        val t = HidTranslator(l)
        l.onState = { st, text ->
            state = st.ordinal
            when (st) {
                HidLink.State.CONNECTED -> if (text.isNotEmpty()) name = text
                HidLink.State.OFF -> name = ""
                else -> Unit
            }
            // 通知栏文案跟着状态走，用户从桌面看得到"还连着"
            BtMouseService.refresh()
            onChanged?.invoke(state, text)
        }
        link = l
        tr = t
        return l
    }

    /** 真正断开：注销 HID 注册、清状态。只有用户明确退出蓝牙模式时才调。 */
    fun shutdown() {
        link?.stop()
        state = 0
        name = ""
        onChanged?.invoke(0, "")
    }
}
