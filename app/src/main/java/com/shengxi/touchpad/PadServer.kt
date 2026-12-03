package com.shengxi.touchpad

import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * 平板端接收服务：TCP + UDP 双通道。
 *
 * v1.7：
 * 1. 新增 UDP 通道（默认端口同样 8888）。UDP 没有连接状态，不存在"连上又断"，
 *    对实时输入这类场景本来就更合适；TCP 保留作为兜底。
 * 2. 全链路写日志（LinkLog），异常原文不吞，界面上能直接看到。
 * 3. 内置回环自检 selfTest()：从设备内部连 127.0.0.1:8888，验证接收服务本身是否正常。
 */
class PadServer {
    private var server: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    @Volatile private var client: Socket? = null
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var running = false

    /** 收到的触摸事件条数（不含心跳/握手）。 */
    @Volatile var receivedCount = 0
        private set

    @Volatile var clientIp: String? = null
        private set
    @Volatile var lastError: String? = null
        private set

    /** 最近一条原始报文，用于界面自检。 */
    @Volatile var lastLine: String = ""
        private set
    @Volatile var lastLineAt: Long = 0L
        private set

    // ---- 相对位移的"世代 / 序号 / 已消费累计量"（见 applyDelta2）----
    private var epoch = -1L
    private var lastSeq = -1
    private var consumedAccX = 0f
    private var consumedAccY = 0f

    /**
     * 样本时间轴的"播放游标"（本机 uptimeMillis）。
     *
     * 每个包带着手机端的发送时刻，用它**相邻两包的差值**推进游标：
     * 差值来自手机自己的时钟，天然不受到达抖动影响，所以哪怕 WiFi 把 6 个包
     * 攒成一批交上来，游标也是按 8ms 一格匀速走的。
     *
     * 为什么不用"到达时刻 − 最小延迟"当时间轴：一批包同时到达时，
     * 越晚发出的包算出来的延迟越小，基准会被一个批次内的最后一个包带偏，
     * 时间轴反而被压缩得更乱（仿真里比不改还差）。
     */
    private var playBase = 0L
    private var prevSentAt = 0L

    @Volatile var pingCount = 0
        private set
    @Volatile var acceptCount = 0
        private set
    @Volatile var peerVersion: String = ""
        private set

    /** UDP 通道统计。 */
    @Volatile var udpPacketCount = 0
        private set
    @Volatile var udpPingCount = 0
        private set
    @Volatile var udpPeerIp: String? = null
        private set

    /** 最后一次收到 UDP 包的时间。用来判断 UDP 通道是否"现在仍然活"，避免累计数造成假在线。 */
    @Volatile var udpLastAt: Long = 0L
        private set

    /** 因病了无障碍服务而被丢掉的手势命令数（点击/长按/滑动）。非 0 就说明平板那边没开无障碍。 */
    @Volatile var droppedGestures = 0
        private set
    @Volatile var lastDropped = ""
        private set

    fun start() {
        if (running) return
        running = true
        NetLock.acquire("pad")
        Discovery.startBroadcaster(Build.MODEL)
        // 应答手机主动问询：热点（AP）主机收不到客户端广播时，靠这条路才能被发现
        Discovery.startResponder(Build.MODEL)
        startTcp()
        startUdp()
        // 网页版触控板：让 iPhone / 电脑用浏览器也能控制这块平板。
        // 端口 8890，跟主通道 8888 错开；起不来只记日志，不影响局域网直连。
        PadWeb.start { line -> submitFromWeb(line) }
    }

    /**
     * 网页版触控板发来的指令。
     *
     * 直接复用 [dispatch]：音量和亮度在那边就地执行，其余交给无障碍服务。
     * 网页端因此不需要单独维护一套语义，协议和手机端完全同源。
     */
    fun submitFromWeb(line: String) {
        val tag = line.substringBefore('|')
        // 网页不是 socket 连接，收包循环里那几个「光标专属」的分支它走不到。
        // 必须先在这里分一次流，否则 D2/DR 会被当成普通指令丢给无障碍服务，
        // 而那边只认手势/输入命令，光标就永远不动——表现就是只有 HOME/BACK/VOL 能用。
        if (routeMotion(line, tag)) return
        receivedCount++
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        dispatch(line, tag)
    }

    // ---------------- TCP ----------------

    private fun startTcp() {
        Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                server = ss
                LinkLog.add("tcp", "监听 $PORT 成功")
                RuntimeBus.status("接收服务已就绪（端口 $PORT）")
                while (running) {
                    val socket = ss.accept()
                    val loopback = socket.inetAddress?.isLoopbackAddress == true
                    acceptCount++
                    try {
                        socket.tcpNoDelay = true
                    } catch (_: Exception) {
                    }
                    if (!loopback) {
                        LinkLog.add("tcp", "accept ${socket.inetAddress?.hostAddress}")
                        dropCurrentClient()
                        client = socket
                        clientIp = socket.inetAddress?.hostAddress
                        RuntimeBus.status("手机已连接：$clientIp")
                    } else {
                        LinkLog.add("tcp", "accept 本机回环（自检）")
                    }
                    Thread({ serve(socket, loopback) }, "pad-serve").start()
                }
            } catch (e: Exception) {
                lastError = e.message
                LinkLog.add("tcp", "监听异常：${e.javaClass.simpleName} ${e.message}")
                if (running) RuntimeBus.status("接收服务异常：${e.message}")
            } finally {
                stop()
            }
        }, "pad-accept").start()
    }

    private fun dropCurrentClient() {
        val old = client ?: return
        client = null
        try {
            old.close()
        } catch (_: Exception) {
        }
    }

    private fun serve(socket: Socket, loopback: Boolean) {
        try {
            val out = socket.getOutputStream()
            try {
                writeLine(out, welcomeLine())
            } catch (e: Exception) {
                LinkLog.add("tcp", "写 WELCOME 失败：${e.message}")
            }
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            while (running && !socket.isClosed) {
                val line = reader.readLine()
                if (line == null) {
                    LinkLog.add("tcp", "对端关闭连接（readLine=null）")
                    break
                }
                val tag = line.substringBefore('|')
                when (tag) {
                    "PING" -> {
                        pingCount++
                        writeLine(out, pongLine())
                    }
                    "HELLO" -> {
                        peerVersion = line.split('|').getOrNull(1) ?: ""
                        LinkLog.add("tcp", "HELLO 版本=$peerVersion")
                    }
                    // 光标类指令只改本地状态，不需要无障碍；三个入口共用同一条路
                    "M", "D", "D2", "DR" -> routeMotion(line, tag)
                    else -> {
                        receivedCount++
                        lastLine = line
                        lastLineAt = System.currentTimeMillis()
                        dispatch(line, tag)
                    }
                }
            }
        } catch (e: Exception) {
            LinkLog.add("tcp", "读写出错：${e.javaClass.simpleName} ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (!loopback && client === socket) {
                client = null
                clientIp = null
                LinkLog.add("tcp", "当前连接结束")
                RuntimeBus.status("手机断开，等待重新连接…")
            }
        }
    }

    // ---------------- UDP ----------------

    private fun startUdp() {
        Thread({
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    // 收包缓冲放大：默认只有几十 KB，快速滑动时突发的一批 D2
                    // 一旦把内核缓冲挤满就是"整块位移消失"，表现为光标跳格。
                    try {
                        receiveBufferSize = 256 * 1024
                    } catch (_: Exception) {
                    }
                    bind(InetSocketAddress(PORT))
                }
                udpSocket = socket
                LinkLog.add("udp", "监听 $PORT 成功")
                val buffer = ByteArray(2048)
                while (running) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                    if (msg.isEmpty()) continue
                    val from = packet.address
                    val port = packet.port
                    udpPacketCount++
                    udpPeerIp = from.hostAddress
                    udpLastAt = System.currentTimeMillis()
                    val tag = msg.substringBefore('|')
                    when (tag) {
                        "PING" -> {
                            udpPingCount++
                            replyUdp(socket, from, port, pongLine())
                        }
                        "HELLO" -> {
                            peerVersion = msg.split('|').getOrNull(1) ?: ""
                            replyUdp(socket, from, port, welcomeLine())
                            LinkLog.add("udp", "HELLO 来自 ${from.hostAddress}:$port 版本=$peerVersion")
                        }
                        "M", "D", "D2", "DR" -> routeMotion(msg, tag)
                        else -> {
                            receivedCount++
                            lastLine = msg
                            lastLineAt = System.currentTimeMillis()
                            dispatch(msg, tag)
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    LinkLog.add("udp", "监听异常：${e.javaClass.simpleName} ${e.message}")
                }
            }
        }, "pad-udp").start()
    }

    private fun replyUdp(socket: DatagramSocket, to: InetAddress, port: Int, text: String) {
        try {
            val data = (text + "\n").toByteArray(StandardCharsets.UTF_8)
            socket.send(DatagramPacket(data, data.size, to, port))
        } catch (e: Exception) {
            LinkLog.add("udp", "回复失败：${e.message}")
        }
    }

    /**
     * 只影响虚拟光标的指令：绝对坐标(M)、相对增量(D)、带世代增量(D2)、新世代(DR)。
     *
     * UDP 收包、TCP 收包、网页版 WebSocket 三条入口都走这里。抽出来是因为网页入口
     * 不走 socket 收包循环，当初漏了这层，网页版就变成「只有按键能用、光标不动」。
     *
     * @return true 表示已消费，不要再交给 [dispatch]。
     */
    private fun routeMotion(line: String, tag: String): Boolean = when (tag) {
        "M" -> { applyMove(line); true }
        "D" -> { applyDelta(line); true }
        "D2" -> { applyDelta2(line); true }
        "DR" -> { applyEpoch(line); true }
        else -> false
    }

    private fun applyMove(line: String) {
        receivedCount++
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        val parts = line.split('|')
        val nx = parts.getOrNull(1)?.toFloatOrNull() ?: return
        val ny = parts.getOrNull(2)?.toFloatOrNull() ?: return
        val px = nx.coerceIn(0f, 1f)
        val py = ny.coerceIn(0f, 1f)
        RuntimeBus.cursorX = px
        RuntimeBus.cursorY = py
        // 旧协议没有发送时刻，只能按到达时刻记样本
        CursorTimeline.push(android.os.SystemClock.uptimeMillis(), px, py)
        RuntimeBus.touch()
    }

    /**
     * 相对移动：在光标当前位置上累加增量，而不是把手机坐标投影过来。
     * 直接在接收线程改 RuntimeBus（不 post 到主线程），否则 80Hz 的位移会在
     * 主线程消息队列里排队，表现为光标慢半拍、跟不上手。
     */
    private fun applyDelta(line: String) {
        receivedCount++
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        val parts = line.split('|')
        val dx = parts.getOrNull(1)?.toFloatOrNull() ?: return
        val dy = parts.getOrNull(2)?.toFloatOrNull() ?: return
        val px = (RuntimeBus.cursorX + dx).coerceIn(0f, 1f)
        val py = (RuntimeBus.cursorY + dy).coerceIn(0f, 1f)
        RuntimeBus.cursorX = px
        RuntimeBus.cursorY = py
        CursorTimeline.push(android.os.SystemClock.uptimeMillis(), px, py)
        // 顶到屏幕边缘时位置不再变，但人还在滑，光标不能因此被收起来
        RuntimeBus.touch()
    }

    /**
     * 新的一次按下：换世代。
     *
     * 正常情况下这个包紧跟着是 D2 序列；万一它丢了，
     * 第一个 D2 包自己带的更大世代号也能让接收端切换，所以丢 DR 不影响正确性，
     * 它只是让"手指刚落下、还没动"这一刻也能把休眠的光标叫醒。
     */
    private fun applyEpoch(line: String) {
        receivedCount++
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        val e = line.substringAfter('|', "").toLongOrNull() ?: return
        if (e > epoch) {
            epoch = e
            lastSeq = -1
            consumedAccX = 0f
            consumedAccY = 0f
            // 手指按下：新的一次滑动，时间轴重开
            CursorTimeline.reset()
        }
        RuntimeBus.touch()
    }

    /**
     * 相对位移（带世代 + 序号 + 累计量）。
     *
     * 报文里的两个小数是"从按下到现在总共走了多少"（屏幕比例），不是这一段走了多少。
     * 接收端只把"总累计 − 已消费"这段补上，于是：
     *  - 中间丢包 / 被队列挤掉一帧 → 下一包的差额自动补齐，光标不会落后于手指；
     *  - UDP 乱序，旧包晚到 → 序号比已处理的还小，直接丢弃，光标不会往回跳。
     *
     * 这两条正是"滑动发飘、一顿一顿"的根源，纯增量协议做不到。
     */
    private fun applyDelta2(line: String) {
        receivedCount++
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        val p = line.split('|')
        val e = p.getOrNull(1)?.toLongOrNull() ?: return
        val s = p.getOrNull(2)?.toIntOrNull() ?: return
        val ax = p.getOrNull(3)?.toFloatOrNull() ?: return
        val ay = p.getOrNull(4)?.toFloatOrNull() ?: return
        // 手机端的发送时刻（可选：老版本不带，这时退回"到达时刻"）
        val sentAt = p.getOrNull(5)?.toLongOrNull() ?: 0L
        if (e < epoch) return                      // 上一代的迟到包
        if (e > epoch) {                           // 新世代（DR 丢了也照样能切）
            epoch = e
            lastSeq = -1
            consumedAccX = 0f
            consumedAccY = 0f
            // 每一次按下都重开一条时间轴，别让上一次滑动留下的样本掺进来
            CursorTimeline.reset()
        }
        if (s <= lastSeq) return                   // 乱序 / 重复包
        lastSeq = s
        val dx = ax - consumedAccX
        val dy = ay - consumedAccY
        consumedAccX = ax
        consumedAccY = ay
        if (dx != 0f || dy != 0f) {
            val px = (RuntimeBus.cursorX + dx).coerceIn(0f, 1f)
            val py = (RuntimeBus.cursorY + dy).coerceIn(0f, 1f)
            RuntimeBus.cursorX = px
            RuntimeBus.cursorY = py
            // 逐包记进时间轴（关键：不能交给渲染循环按帧采样，
            // 一帧内到了几个包就会被压成一条）
            CursorTimeline.push(localStamp(sentAt), px, py)
        }
        // 顶到屏幕边缘时位置不再变，但人还在滑，光标不能因此被收起来
        RuntimeBus.touch()
    }

    /**
     * 把"手机上的发送时刻"换算成"本机时间轴上的时刻"，给渲染端做插值用。
     *
     * 做法只有累加：游标 += 相邻两包的发送时刻之差。这个差值来自手机自己的时钟，
     * 与到达时刻无关，所以 WiFi 把几个包攒成一批交上来也不会把时间轴压弯。
     *
     * 不做锁相：仿真实测锁相会把"同一批里连着处理多个包"变成连续修正，
     * 反而把平滑度从 CV 0.03 拉到 0.5。晶振漂移靠上限兜底——
     * 偏差超过 150ms（正常几分钟才几十毫秒，只有重连/对方重启才会这么大）才重新锚定。
     */
    private fun localStamp(sentAt: Long): Long {
        val now = android.os.SystemClock.uptimeMillis()
        if (sentAt <= 0L) return now
        if (playBase == 0L || prevSentAt == 0L || sentAt < prevSentAt) {
            playBase = now - BASE_LATENCY_MS
            prevSentAt = sentAt
            return playBase
        }
        playBase += sentAt - prevSentAt
        prevSentAt = sentAt
        if (kotlin.math.abs(playBase - (now - BASE_LATENCY_MS)) > RESYNC_MS) {
            // 游标已经和现实脱节到无法用插值掩盖，只能重新对齐
            playBase = now - BASE_LATENCY_MS
        }
        return playBase
    }

    private fun writeLine(out: OutputStream, line: String) {        out.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    /** 心跳应答里带上无障碍状态，手机端据此提示"点了没反应是因为平板没开无障碍"。 */
    private fun pongLine(): String = "PONG|" + if (PadAccessibilityService.isAlive()) "1" else "0"

    /** 握手应答：版本｜机型｜无障碍是否就绪。 */
    private fun welcomeLine(): String =
        "WELCOME|$VERSION|${Build.MODEL}|" + if (PadAccessibilityService.isAlive()) "1" else "0"

    /**
     * 这条命令要不要无障碍服务？
     *
     * 手势注入（点击/滑动/长按/缩放/系统导航）和文字输入（KI/KD/KC/KE）都靠它。
     * 无障碍没开时这些命令收不到，必须记账让手机端能提示"不是网络问题"。
     */
    private fun needsAccessibility(tag: String): Boolean = when (tag) {
        "C", "BC", "L", "BL", "S", "S0", "SD", "SE",
        "BH", "BD", "BE", "P0", "PD", "PE",
        "HOME", "BACK", "KI", "KD", "KC", "KE", "KT" -> true
        else -> false
    }

    /** 把命令交给无障碍服务；服务没连着就记账，不要静默丢弃。 */
    private fun dispatch(line: String, tag: String) {
        // 音量 / 亮度不走无障碍：它们跟手势注入无关，无障碍没开也应该能用。
        // 放在这里直接执行，命令不会因为无障碍掉线而失效。
        if (tag == "VOL" || tag == "BRI") {
            val arg = line.substringAfter('|', "").toIntOrNull() ?: 0
            val msg = if (tag == "VOL") PadControls.volume(arg) else PadControls.brightness(arg)
            RuntimeBus.status(msg)
            LinkLog.add("ctrl", "$line → $msg")
            return
        }
        val listener = RuntimeBus.commandListener
        if (listener != null) {
            main.post { listener.invoke(line) }
        } else if (needsAccessibility(tag)) {
            droppedGestures++
            lastDropped = line
        }
    }

    /** 在本机内部跑一遍 TCP 握手 + 心跳，验证接收服务自身是否正常。 */
    fun selfTest(): String {
        return try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", PORT), 1500)
            s.tcpNoDelay = true
            s.soTimeout = 1500
            val out = s.getOutputStream()
            out.write("HELLO|selftest|selftest\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            val welcome = reader.readLine()
            out.write("PING\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val pong = reader.readLine()
            s.close()
            val result = "回环自检：握手=${welcome ?: "无回应"}，心跳=${pong ?: "无回应"}"
            LinkLog.add("self", result)
            result
        } catch (e: Exception) {
            val result = "回环自检失败：${e.javaClass.simpleName} ${e.message}"
            LinkLog.add("self", result)
            result
        }
    }

    fun isRunning(): Boolean = running

    /** UDP 通道最近 8 秒内收到过包，才算"现在活着"。 */
    fun udpActive(): Boolean =
        udpLastAt > 0 && System.currentTimeMillis() - udpLastAt < 8000

    /** 手机端此刻是否真的在线（任一条通道都算）。 */
    fun phoneOnline(): Boolean =
        udpActive() || (clientIp != null && pingCount > 0)

    /**
     * 手机连接状态的一行描述。
     * 之前这里只看 TCP 的 clientIp / pingCount，导致 UDP 已经通了 48 个包，
     * 界面还显示"手机连接：无"——手机明明连上了，平板却说没连。
     */
    fun phoneLinkLine(): String = when {
        udpActive() -> "${udpPeerIp ?: "?"}（UDP 直连，心跳 $udpPingCount 次）"
        clientIp != null && pingCount > 0 -> "$clientIp（TCP 直连，心跳 $pingCount 次）"
        clientIp != null -> "$clientIp（已连上，未收到心跳）"
        else -> "无（等待手机连接）"
    }

    fun stop() {
        running = false
        PadWeb.stop()
        Discovery.stopBroadcaster()
        Discovery.stopResponder()
        try {
            server?.close()
        } catch (_: Exception) {
        }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        server = null
        dropCurrentClient()
        clientIp = null
        // 只有真正停了服务才放开 WiFi 锁
        NetLock.release()
        LinkLog.add("app", "接收服务已停止")
    }

    companion object {
        const val PORT = 8888
        const val VERSION = "4.29"

        /**
         * 时间轴锚点的基准延迟（ms）。
         *
         * 局域网实测通常 3~15ms；取 25 略保守一点，宁可多一点缓冲也不要让
         * 播放游标跑到数据前面（那会导致插值取不到样本、退回"跳格"）。
         */
        private const val BASE_LATENCY_MS = 25L

        /** 游标与"现在 − 基准延迟"偏差超过这个值才重新锚定（正常几分钟也到不了）。 */
        private const val RESYNC_MS = 150L

        @Volatile private var instance: PadServer? = null

        fun get(): PadServer = instance ?: synchronized(this) {
            instance ?: PadServer().also { instance = it }
        }
    }
}
