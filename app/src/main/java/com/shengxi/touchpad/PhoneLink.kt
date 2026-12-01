package com.shengxi.touchpad

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue

/**
 * 手机端链路：优先 UDP，失败自动退 TCP。
 *
 * 为什么优先 UDP：UDP 没有连接状态，不存在"握手成功但收不到数据"、
 * 也不存在"连上又被对端断开导致反复重连"。输入远控本来就该用 UDP。
 */
class PhoneLink(private val context: Context) {

    enum class Mode { NONE, UDP, TCP }

    @Volatile var mode = Mode.NONE
        private set

    private var udp: DatagramSocket? = null
    private var udpTarget: InetAddress? = null
    private var udpPort = 0
    private var generation = 0

    private val tcp = PhoneClient(context)

    @Volatile var sentCount = 0
        private set
    @Volatile var failedCount = 0
        private set
    @Volatile var pingMs = -1L
        private set
    @Volatile private var lastPongAt = 0L
    @Volatile private var lastPingAt = 0L

    @Volatile var handshakeOk = false
        private set
    @Volatile var tabletVersion = ""
        private set
    @Volatile var tabletName = ""
        private set

    /**
     * 平板的无障碍服务是否真的连着。
     * null = 还没收到心跳（未知）；false = 平板没开无障碍，点击/长按/滑动都不会生效。
     * 这个状态由平板的 PONG / WELCOME 捎带回来，每次心跳刷新。
     */
    @Volatile var tabletAccReady: Boolean? = null
        private set

    @Volatile var vpnActive = false
        private set
    @Volatile var boundToWifi = false
        private set

    @Volatile var udpHandshakeFailed = false
        private set

    /**
     * 发送队列 + 单线程发送器。
     *
     * 为什么必须这样：触摸事件在 UI 线程产生，如果在主线程直接 socket.send()，
     * Android 会抛 NetworkOnMainThreadException（被旧代码的 catch 吞掉），
     * 表现就是「握手成功、心跳 59ms、但已发送 0 条、失败几百条」——手机一帧没发出去。
     * 现在主线程只做入队（微秒级），真正写 socket 全在 phone-tx 线程。
     */
    private val outbox = ArrayBlockingQueue<String>(TX_QUEUE_CAP)

    @Volatile private var txRunning = false

    private fun ensureTxThread() {
        if (txRunning) return
        synchronized(this) {
            if (txRunning) return
            txRunning = true
            Thread({ txLoop() }, "phone-tx").apply {
                isDaemon = true
                start()
            }
        }
    }

    @Volatile private var lastTxErrAt = 0L

    /** 最近一次发送错误原文，界面可以直接显示，不用去翻日志。 */
    @Volatile var lastTxError = ""
        private set

    @Volatile private var txStartedAt = 0L
    @Volatile private var txCount = 0L

    private fun currentGen(): Int = generation

    private fun nextGen(): Int = synchronized(this) {
        generation++
        generation
    }

    fun start(ip: String, callback: (Boolean, String) -> Unit) {
        val g = nextGen()
        // 发送侧同样开低延迟：否则包会被 WiFi 芯片攒着，
        // 平板端一批批收到，画出来就是"停一下冲一段"
        NetLock.acquire("phone")
        synchronized(this) {
            closeUdp()
            mode = Mode.NONE
            handshakeOk = false
            tabletVersion = ""
            tabletName = ""
            udpHandshakeFailed = false
            resetCounters()
        }
        tcp.disconnect()
        Thread({
            vpnActive = detectVpn()
            LinkLog.add("link", "开始连接 $ip（先试 UDP）")
            val udpOk = tryUdp(ip, g)
            if (g != currentGen()) return@Thread
            if (udpOk) {
                mode = Mode.UDP
                callback(true, "UDP 直连 $ip")
            } else {
                udpHandshakeFailed = true
                LinkLog.add("link", "UDP 未握手成功，转 TCP")
                tcp.connect(ip) { ok, msg ->
                    if (ok) {
                        mode = Mode.TCP
                        boundToWifi = tcp.boundToWifi
                        vpnActive = tcp.vpnActive
                        callback(true, "TCP 直连 $ip")
                    } else {
                        callback(false, "$msg（UDP 也无回应）")
                    }
                }
            }
        }, "phone-link").start()
    }

    private fun tryUdp(ip: String, g: Int): Boolean {
        val socket = try {
            DatagramSocket()
        } catch (e: Exception) {
            LinkLog.add("udp", "创建 socket 失败：${e.message}")
            return false
        }
        val wifi = findWifiNetwork()
        if (wifi != null) {
            try {
                wifi.bindSocket(socket)
                boundToWifi = true
            } catch (_: Exception) {
            }
        }
        socket.soTimeout = 400
        val target = try {
            InetAddress.getByName(ip)
        } catch (e: Exception) {
            LinkLog.add("udp", "解析地址失败：${e.message}")
            socket.close()
            return false
        }
        val port = PadServer.PORT
        val hello = "HELLO|${PadServer.VERSION}|${Build.MODEL}"
        var welcome: String? = null
        for (i in 0 until 3) {
            sendUdpRaw(socket, target, port, hello)
            val buf = ByteArray(512)
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
                val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                if (text.startsWith("WELCOME")) {
                    welcome = text
                    break
                }
            } catch (_: Exception) {
            }
        }
        if (welcome == null) {
            socket.close()
            LinkLog.add("udp", "3 次 HELLO 都无回应")
            return false
        }
        applyWelcome(welcome)
        handshakeOk = true
        lastPongAt = SystemClock.uptimeMillis()
        udp = socket
        udpTarget = target
        udpPort = port
        socket.soTimeout = 0
        LinkLog.add("udp", "握手成功：$welcome")
        startUdpThreads(socket, target, port, g)
        return true
    }

    private fun startUdpThreads(socket: DatagramSocket, target: InetAddress, port: Int, g: Int) {
        Thread({
            val buf = ByteArray(1024)
            try {
                while (g == currentGen() && !socket.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                    if (text.startsWith("PONG")) {
                        val now = SystemClock.uptimeMillis()
                        lastPongAt = now
                        if (lastPingAt > 0 && now >= lastPingAt) pingMs = now - lastPingAt
                        notePong(text)
                    }
                }
            } catch (_: Exception) {
            }
            LinkLog.add("udp", "接收线程结束")
        }, "phone-udp-rx").start()

        Thread({
            while (g == currentGen()) {
                try {
                    Thread.sleep(1200)
                } catch (_: InterruptedException) {
                    break
                }
                if (g != currentGen()) break
                lastPingAt = SystemClock.uptimeMillis()
                sendUdpRaw(socket, target, port, "PING")
            }
        }, "phone-udp-ping").start()
    }

    private fun sendUdpRaw(socket: DatagramSocket, target: InetAddress, port: Int, text: String) {
        try {
            val data = (text + "\n").toByteArray(StandardCharsets.UTF_8)
            socket.send(DatagramPacket(data, data.size, target, port))
        } catch (_: Exception) {
        }
    }

    /**
     * 主线程安全：只入队立刻返回。真实写入由 phone-tx 线程完成，
     * 所以 sentCount 是"真的写进 socket"的条数，能如实反映链路。
     */
    fun send(line: String): Boolean {
        if (!canSend()) {
            if (mode != Mode.NONE) {
                synchronized(this) { failedCount++ }
                noteTxError("通道 ${modeText()} 未就绪，写入被跳过", null)
            }
            return false
        }
        // 队列满：丢掉最旧的一帧，保住最新位置（滑动只关心最新坐标）
        while (!outbox.offer(line)) {
            outbox.poll()
        }
        ensureTxThread()
        return true
    }

    private fun canSend(): Boolean = when (mode) {
        Mode.UDP -> udp != null && udpTarget != null
        Mode.TCP -> tcp.isConnected()
        Mode.NONE -> false
    }

    private fun txLoop() {
        txStartedAt = SystemClock.uptimeMillis()
        while (true) {
            val line = try {
                outbox.take()
            } catch (_: InterruptedException) {
                continue
            }
            val ok = writeNow(line)
            txCount++
            synchronized(this) {
                if (ok) sentCount++ else failedCount++
            }
            if (txCount == 1L && ok) {
                LinkLog.add("tx", "首条数据已发出：$line")
            }
        }
    }

    private fun writeNow(line: String): Boolean = when (mode) {
        Mode.UDP -> {
            val socket = udp
            val target = udpTarget
            if (socket == null || target == null) {
                noteTxError("UDP socket 已关闭", null)
                false
            } else {
                try {
                    val data = (line + "\n").toByteArray(StandardCharsets.UTF_8)
                    socket.send(DatagramPacket(data, data.size, target, udpPort))
                    true
                } catch (e: Exception) {
                    noteTxError("UDP 发送异常", e)
                    false
                }
            }
        }
        Mode.TCP -> tcp.send(line)
        Mode.NONE -> {
            noteTxError("链路已断开，丢弃", null)
            false
        }
    }

    /** 日志限流：同一类错误 3 秒最多记一条，避免每帧刷爆日志。 */
    private fun noteTxError(what: String, e: Exception?) {
        val now = SystemClock.uptimeMillis()
        val text = if (e == null) what else "$what：${e.javaClass.simpleName} ${e.message}"
        lastTxError = text
        if (now - lastTxErrAt < 3000) return
        lastTxErrAt = now
        LinkLog.add("tx", text)
    }

    fun isConnected(): Boolean = when (mode) {
        Mode.UDP -> udp != null
        Mode.TCP -> tcp.isConnected()
        Mode.NONE -> false
    }

    /** 链路真的断了（只对 TCP 有意义；UDP 无连接状态，永远返回 false）。 */
    fun isLinkDead(): Boolean = mode == Mode.TCP && tcp.linkDead

    fun isHealthy(): Boolean = when (mode) {
        Mode.UDP -> handshakeOk
        Mode.TCP -> tcp.isHealthy()
        Mode.NONE -> false
    }

    fun pongAgeMs(): Long {
        return when (mode) {
            Mode.UDP -> {
                val t = lastPongAt
                if (t == 0L) Long.MAX_VALUE else SystemClock.uptimeMillis() - t
            }
            Mode.TCP -> tcp.responseAgeMs()
            Mode.NONE -> Long.MAX_VALUE
        }
    }

    fun disconnect() {
        nextGen()
        synchronized(this) {
            closeUdp()
            mode = Mode.NONE
            handshakeOk = false
        }
        tcp.disconnect()
        NetLock.release()
    }

    private fun resetCounters() {
        sentCount = 0
        failedCount = 0
        pingMs = -1L
        lastPongAt = 0L
        lastPingAt = 0L
        txCount = 0L
        lastTxError = ""
        tabletAccReady = null
        outbox.clear()
    }

    /** PONG|1 / PONG|0 —— 心跳捎带平板的无障碍状态。 */
    private fun notePong(text: String) {
        val parts = text.split('|')
        applyAccFlag(parts.getOrNull(1))
    }

    /** WELCOME|版本|机型|无障碍是否就绪 */
    private fun applyWelcome(text: String) {
        val parts = text.split('|')
        tabletVersion = parts.getOrNull(1) ?: ""
        tabletName = parts.getOrNull(2) ?: ""
        applyAccFlag(parts.getOrNull(3))
    }

    private fun applyAccFlag(flag: String?) {
        when (flag) {
            "1" -> tabletAccReady = true
            "0" -> tabletAccReady = false
        }
    }

    /** 待发队列积压数。持续很大说明链路写不出去，UI 可以直接提示。 */
    fun backlog(): Int = outbox.size

    private fun closeUdp() {
        try {
            udp?.close()
        } catch (_: Exception) {
        }
        udp = null
        udpTarget = null
    }

    private fun findWifiNetwork(): Network? {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun detectVpn(): Boolean {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    fun modeText(): String = when (mode) {
        Mode.UDP -> "UDP"
        Mode.TCP -> "TCP"
        Mode.NONE -> "未连接"
    }

    companion object {
        /** 队列容量：约 0.5 秒的滑动帧，超了就丢最旧的，保证不滞后。 */
        private const val TX_QUEUE_CAP = 32
    }
}
