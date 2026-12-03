package com.shengxi.touchpad

import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * 把触控板吐出来的协议行，翻译成蓝牙鼠标/键盘报文。
 *
 * 为什么不直接在 TouchPadView 里加分支：那一套手势识别（点击判定、长按、
 * 双指分流、历史点补发）是花了很久调出来的，两套链路各写一份必然走样。
 * 所以这里只做"翻译"，输入永远是 TouchPadView 已经产出的那些字符串。
 *
 * 单位换算的关键：协议里的位移是**归一化**的（1.0 = 滑满手机触摸区短边），
 * 而 HID 要的是"鼠标单位"（mickey）。中间乘一个经验系数，让"手机滑满一次，
 * iPad 光标大致走满一屏"。iPad 自己还会再加一层指针加速，所以这个值只能
 * 靠实测定，先给 1000。
 */
class HidTranslator(private val link: HidLink) {

    /** 归一化位移 → 鼠标单位。手机滑满短边 ≈ 这个数值的鼠标位移。 */
    private var unitPerScreen = 1000f

    /**
     * 滚轮灵敏度：归一化位移 → 滚轮格数（滑满短边 ≈ 这么多格）。
     *
     * 跟随设置里的「光标速度」一起变（40 × 速度倍数）。为什么复用那一个滑杆：
     * 蓝牙这边的滚轮量太依赖具体 iPad/App，硬编码一个值必然有人嫌多有人嫌少；
     * 而"触控板调快一点/慢一点"是用户已经会做的动作，多开一个滑杆只是多一个坑。
     *
     * 注意：这里只管"总量"，顺不顺手靠 [wheelPump] 把总量摊成小步发出去。
     */
    private val wheelPerScreen: Float
        get() = (40f * Settings.speed).coerceIn(12f, 100f)

    /**
     * 滚轮方向。+1 = 传统鼠标（手指下滑，内容往上走）；-1 = 自然滚动（内容跟着
     * 手指走，和局域网模式、和 iPad 触摸板一致）。
     *
     * 为什么会有这个开关：局域网是把手指动作原样重放，方向天然正确；蓝牙只能发
     * 标准滚轮报文，谁"正"谁"反"由对面系统解释，跟安卓端必然有一个相反。硬编码
     * 只能让一半人对，所以交给用户一句话切换。
     */
    private val wheelSign: Float
        get() = if (Settings.naturalScroll) -1f else 1f

    /** 捏合攒到多少倍才发一次 Cmd+/Cmd-，避免一次捏合刷出一串缩放。 */
    private val pinchStep = 1.15f

    private val handler = Handler(Looper.getMainLooper())

    private var epoch = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var leftDown = false

    private var pendingX = 0f
    private var pendingY = 0f
    private var pumping = false

    private var wheelAccum = 0f
    private var pinchAccum = 1f

    /** 还没发出去的滚轮格数（正=向上滚）。见 [wheelPump]。 */
    private var wheelPending = 0f
    private var wheelPumping = false
    private var pinchHinted = false

    /** 键盘输入队列：一次只发一个字符，太快 iPad 会丢。 */
    private val keyQueue = ArrayDeque<Pair<Int, Int>>()
    private var typing = false

    /** 不支持的操作（比如 iPad 没有硬件亮度键）回调出来让界面提示。 */
    var onUnsupported: ((String) -> Unit)? = null

    fun reset() {
        handler.removeCallbacks(pump)
        handler.removeCallbacks(typeNext)
        handler.removeCallbacks(wheelPump)
        link.clearKeys()
        if (leftDown) {
            leftDown = false
            link.mouse(0, 0, 0, 0, 0)
        }
        epoch = 0L
        lastX = 0f
        lastY = 0f
        leftDown = false
        pendingX = 0f
        pendingY = 0f
        pumping = false
        wheelAccum = 0f
        wheelPending = 0f
        wheelPumping = false
        pinchAccum = 1f
        pinchHinted = false
        keyQueue.clear()
        typing = false
    }

    /** @return true 表示这一行被蓝牙链路消费了 */
    fun handle(line: String): Boolean {
        val p = line.split('|')
        return when (p[0]) {
            "DR" -> {
                // 上一次手势如果异常结束（转屏、被系统掐断），左键可能还按着。
                // 新手势一开始就补一次释放，否则对面会一直处于"拖着某样东西"的状态
                if (leftDown) {
                    leftDown = false
                    link.mouse(0, 0, 0, 0, 0)
                }
                // 新手势：累计位移从 0 重新开始，本地基线也要跟着归零
                epoch = p.getOrNull(1)?.toLongOrNull() ?: 0L
                lastX = 0f
                lastY = 0f
                pendingX = 0f
                pendingY = 0f
                true
            }

            "D2" -> {
                // D2|epoch|seq|accX|accY|at
                val e = p.getOrNull(1)?.toLongOrNull() ?: epoch
                val ax = p.getOrNull(3)?.toFloatOrNull() ?: return true
                val ay = p.getOrNull(4)?.toFloatOrNull() ?: return true
                if (e != epoch) {
                    epoch = e
                    lastX = 0f
                    lastY = 0f
                }
                // 协议发的是累计值，HID 要的是增量，所以这里差分
                val dx = (ax - lastX) * unitPerScreen
                val dy = (ay - lastY) * unitPerScreen
                lastX = ax
                lastY = ay
                push(dx, dy)
                true
            }

            "BC" -> {
                click()
                true
            }

            "BL" -> {
                // 在光标位置长按：按住 600ms 再松，让对面自己判成长按
                leftDown = true
                link.mouse(HidLink.BTN_LEFT, 0, 0, 0, 0)
                handler.postDelayed({
                    leftDown = false
                    link.mouse(0, 0, 0, 0, 0)
                }, 600L)
                true
            }

            "BH" -> {
                leftDown = true
                link.mouse(HidLink.BTN_LEFT, 0, 0, 0, 0)
                true
            }

            "BD" -> {
                // BD|dx|dy|dur —— 拖拽位移，1:1，不乘速度
                val dx = (p.getOrNull(1)?.toFloatOrNull() ?: 0f) * unitPerScreen
                val dy = (p.getOrNull(2)?.toFloatOrNull() ?: 0f) * unitPerScreen
                leftDown = true
                push(dx, dy)
                true
            }

            "BE" -> {
                leftDown = false
                link.mouse(0, 0, 0, 0, 0)
                true
            }

            "S0", "SD" -> {
                // S0/SD|dx|dy|dur —— 双指滑动 = 滚轮
                val dx = p.getOrNull(1)?.toFloatOrNull() ?: 0f
                val dy = p.getOrNull(2)?.toFloatOrNull() ?: 0f
                scroll(dx, dy)
                true
            }

            "S" -> {
                // S|nx|ny|dur —— 整段滑一次（关掉「实时跟随」时的双指滚动）
                //
                // 以前这里是"一包把整段全发出去"，40 格挤在一个报文里：手在滑的时候
                // 光标一动不动，一松手内容直接跳一大段。现在交给 wheelPump 摊开。
                val dy = p.getOrNull(2)?.toFloatOrNull() ?: 0f
                queueWheel((dy * wheelPerScreen * wheelSign).toInt().coerceIn(-60, 60))
                true
            }

            "SE" -> {
                flushWheel()
                true
            }

            "P0" -> {
                // 捏合起手（TouchPadView 在判定为"捏"的那一刻发这一行）
                pinchAccum = 1f
                true
            }

            "PD" -> {
                if (!pinchHinted) {
                    pinchHinted = true
                    onUnsupported?.invoke(
                        "蓝牙鼠标只能发按键：捏合我做成了 Cmd +/- 快捷键，" +
                            "iPad 上只有认这个快捷键的 App 会缩放，多数 App 没反应"
                    )
                }
                val scale = p.getOrNull(1)?.toFloatOrNull() ?: 1f
                pinchAccum *= scale
                if (pinchAccum >= pinchStep) {
                    pinchAccum = 1f
                    // Cmd + Shift + = 是"放大"
                    link.tapKey(HidLink.MOD_LGUI or HidLink.MOD_LSHIFT, 0x2E)
                } else if (pinchAccum <= 1f / pinchStep) {
                    pinchAccum = 1f
                    link.tapKey(HidLink.MOD_LGUI, 0x2D)
                }
                true
            }

            "PE" -> {
                pinchAccum = 1f
                true
            }

            "VOL" -> {
                val v = p.getOrNull(1)?.toIntOrNull() ?: 0
                when {
                    v > 0 -> link.tapConsumer(HidLink.USAGE_VOL_UP)
                    v < 0 -> link.tapConsumer(HidLink.USAGE_VOL_DOWN)
                    else -> link.tapConsumer(0x00E2)   // 静音
                }
                true
            }

            "BRI" -> {
                onUnsupported?.invoke("iPad 没有标准的蓝牙亮度键，亮度请在 iPad 上直接调")
                true
            }

            "HOME" -> {
                // 回主屏走两条路：Cmd+H（iPadOS 的系统快捷键）+ 消费者页的
                // AC Home。发两条不会重复回主屏（已经在主屏时第二条无效），
                // 但能覆盖"某个系统不认其中一个"的情况。
                link.tapKey(HidLink.MOD_LGUI, 0x0B)
                handler.postDelayed({
                    link.tapConsumer(HidLink.USAGE_AC_HOME)
                }, 160L)
                true
            }

            "K" -> {
                // K|修饰键|用法码（都十六进制）—— 快捷面板里的单键/组合键。
                // 修饰键是 HID 的 bitmask：1=Ctrl 2=Shift 4=Alt 8=Cmd。
                // 走 tapKey，所以自动享受"按下保持 60ms"和排队。
                val mod = p.getOrNull(1)?.toIntOrNull(16) ?: 0
                val usage = p.getOrNull(2)?.toIntOrNull(16) ?: return true
                link.tapKey(mod, usage)
                true
            }

            "M" -> {
                // M|用法码 —— 消费者页的媒体键（播放/上一首/静音…）。
                val usage = p.getOrNull(1)?.toIntOrNull(16) ?: return true
                link.tapConsumer(usage)
                true
            }

            "BACK" -> {
                onUnsupported?.invoke("iPad 没有系统级的「返回」，这个键只在局域网模式有效")
                true
            }

            else -> false
        }
    }

    // ---------------- 位移 ----------------

    /**
     * 按 8 位上限拆包。
     *
     * 一包最多走 127，快速划一下可能要 300~500 单位，必须拆成 3~5 包。
     * 不拆的后果不是"慢一点"，而是位移被截断——手划过去了光标只挪了一小截。
     */
    private fun push(dx: Float, dy: Float) {
        pendingX += dx
        pendingY += dy
        if (pumping) return
        pumping = true
        handler.post(pump)
    }

    private val pump = object : Runnable {
        override fun run() {
            pumping = false
            // 攒够 1 个单位才发。小数部分留着，慢速微调也不会被四舍五入吃掉
            val sx = pendingX.toInt().coerceIn(-120, 120)
            val sy = pendingY.toInt().coerceIn(-120, 120)
            if (sx == 0 && sy == 0) return
            // 只扣掉这次真的发出去的那部分，剩下的下一包继续 ——
            // 扣多了位移就被吞掉，手划过去光标只挪了一小截
            pendingX -= sx
            pendingY -= sy
            val buttons = if (leftDown) HidLink.BTN_LEFT else 0
            link.mouse(buttons, sx, sy, 0, 0)
            if (abs(pendingX) >= 1f || abs(pendingY) >= 1f) {
                pumping = true
                handler.postDelayed(this, 5L)
            }
        }
    }

    // ---------------- 滚轮 ----------------

    private fun scroll(dx: Float, dy: Float) {
        // 纵向为主：归一化位移乘以"一屏大概几格"
        wheelAccum += dy * wheelPerScreen * wheelSign
        val w = wheelAccum.toInt()
        if (w != 0) {
            wheelAccum -= w
            queueWheel(w)
        }
    }

    /**
     * 滚轮排队：攒下的格数不一次性发，按每 14ms 几格摊开发。
     *
     * 为什么不直接一包发完：HID 的滚轮是"一格一格"的离散量，一包里塞 40 格，
     * iPad 收到的是"瞬移 40 格"，看起来就是内容猛地跳一大段；而 40 个 1 格的报文
     * 摊在 150ms 里，就是一段顺滑的滚动。同时这也解决了"滑的时候没反应"——
     * 每个小块一进来就立刻开始走，不用等整段手势结束。
     */
    private fun queueWheel(w: Int) {
        if (w == 0) return
        wheelPending += w
        if (wheelPumping) return
        wheelPumping = true
        handler.post(wheelPump)
    }

    private val wheelPump = object : Runnable {
        override fun run() {
            wheelPumping = false
            // 每步最多 3 格：给 iPad 留出"滚一下"的帧，太快会被合成一坨
            val step = if (wheelPending > 0f) {
                minOf(wheelPending.toInt(), 3)
            } else {
                maxOf(wheelPending.toInt(), -3)
            }
            if (step == 0) return
            wheelPending -= step
            link.mouse(if (leftDown) HidLink.BTN_LEFT else 0, 0, 0, step, 0)
            if (abs(wheelPending) >= 1f) {
                wheelPumping = true
                handler.postDelayed(this, 14L)
            }
        }
    }

    private fun flushWheel() {
        wheelAccum = 0f
    }

    // ---------------- 点击 ----------------

    /**
     * 单击 = 按下 + 抬起。
     *
     * 中间这 45ms 不能省：两包贴太近，系统可能只当一次"按下"，不产生点击；
     * 太长又会和后续拖动粘在一起。45ms 是实测比较稳的一档。
     */
    private fun click() {
        // leftDown 也要置上：这 45ms 里如果恰好来了位移包，pump 会带着按键状态发，
        // 否则那包是"按键 0 + 位移"，等于把刚按下的左键提前抬起来了
        leftDown = true
        link.mouse(HidLink.BTN_LEFT, 0, 0, 0, 0)
        handler.postDelayed({
            leftDown = false
            link.mouse(0, 0, 0, 0, 0)
        }, 45L)
    }

    // ---------------- 键盘 ----------------

    /** 退格。输入框已经空了还要删的时候用这个删对面。 */
    fun tapBackspace() {
        link.tapKey(0, 0x2A)
    }

    /** 把一段文本逐字打出去。中文打不了，会被跳过。 */
    fun typeText(text: String) {
        for (ch in text) {
            val pair = asciiToHid(ch) ?: continue
            keyQueue.addLast(pair)
        }
        if (!typing) {
            typing = true
            handler.post(typeNext)
        }
    }

    private val typeNext = object : Runnable {
        override fun run() {
            val next = keyQueue.removeFirstOrNull()
            if (next == null) {
                typing = false
                return
            }
            // 交给 HidLink 统一节流（按下保持 60ms + 空隙 35ms）。
            // 原来这里是"按下 10ms 就抬起、22ms 打下一个"，比对面读取周期还短，
            // 一多半的字符根本没被读到——打字也会丢字。
            link.tapKey(next.first, next.second)
            handler.postDelayed(this, 105L)
        }
    }

    /**
     * 字符 → (修饰键, 用法码)，US 布局。
     *
     * iPad 认的是"你按了哪个物理键"，不是字符本身。所以中文在这里没有位置，
     * 只能靠 iPad 的输入法——这也正是为什么在 iPad 上切中文时，手机发出去的是
     * 一串拼音字母，然后由 iPad 自己弹候选词。
     */
    private fun asciiToHid(ch: Char): Pair<Int, Int>? {
        val shift = HidLink.MOD_LSHIFT
        return when (ch) {
            in 'a'..'z' -> Pair(0, 0x04 + (ch - 'a'))
            in 'A'..'Z' -> Pair(shift, 0x04 + (ch - 'A'))
            in '1'..'9' -> Pair(0, 0x1E + (ch - '1'))
            '0' -> Pair(0, 0x27)
            ' ' -> Pair(0, 0x2C)
            '\n' -> Pair(0, 0x28)
            '-' -> Pair(0, 0x2D)
            '_' -> Pair(shift, 0x2D)
            '=' -> Pair(0, 0x2E)
            '+' -> Pair(shift, 0x2E)
            '[' -> Pair(0, 0x2F)
            '{' -> Pair(shift, 0x2F)
            ']' -> Pair(0, 0x30)
            '}' -> Pair(shift, 0x30)
            '\\' -> Pair(0, 0x31)
            '|' -> Pair(shift, 0x31)
            ';' -> Pair(0, 0x33)
            ':' -> Pair(shift, 0x33)
            '\'' -> Pair(0, 0x34)
            '"' -> Pair(shift, 0x34)
            '`' -> Pair(0, 0x35)
            '~' -> Pair(shift, 0x35)
            ',' -> Pair(0, 0x36)
            '<' -> Pair(shift, 0x36)
            '.' -> Pair(0, 0x37)
            '>' -> Pair(shift, 0x37)
            '/' -> Pair(0, 0x38)
            '?' -> Pair(shift, 0x38)
            '!' -> Pair(shift, 0x1E)
            '@' -> Pair(shift, 0x1F)
            '#' -> Pair(shift, 0x20)
            '$' -> Pair(shift, 0x21)
            '%' -> Pair(shift, 0x22)
            '^' -> Pair(shift, 0x23)
            '&' -> Pair(shift, 0x24)
            '*' -> Pair(shift, 0x25)
            '(' -> Pair(shift, 0x26)
            ')' -> Pair(shift, 0x27)
            else -> null
        }
    }
}
