package com.shengxi.touchpad

import android.content.Context
import android.util.Base64
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 网页版触控板：iPhone / 电脑用浏览器就能控制这块平板。
 *
 * 为什么要单独开这条通道：iOS 装不了 Android 包，重写原生 App 又要 Xcode 和签名
 * （免费签名 7 天失效，要么每年 99 美元）。浏览器是唯一"零安装"的入口 ——
 * Safari 打开一个地址就能用，不越狱、不装描述文件、不要开发者账号。
 *
 * 指令格式和手机端**完全一致**（D2 / BC / S0 / PD …），收到什么就原样交给
 * [PadServer.submitFromWeb]，平板这边的光标、手势注入、音量亮度全都不用改。
 *
 * HTTP 和 WebSocket 都手写：离线构建装不了依赖，而且用到的只是很小一块
 * （返回一个页面 + 收发文本帧），引一个库反而更重、更容易出 ABI 问题。
 */
object PadWeb {

    /** 和主通道 8888 错开，避免抢端口。 */
    const val PORT = 8890

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    @Volatile private var page: ByteArray = ByteArray(0)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false

    /** 当前连着几个浏览器。平板界面上显示这个数字，就知道手机有没有真的连上。 */
    @Volatile var clients = 0
        private set

    private val sockets = CopyOnWriteArrayList<Socket>()

    /**
     * 指令的去处。由 [PadServer.start] 注入，不直接依赖 PadServer ——
     * PadServer 是普通实例（平板界面上只持有一个），而这里是个 object，
     * 用回调接一下比持有实例引用干净，也方便以后换别的接收端。
     */
    @Volatile private var sink: ((String) -> Unit)? = null

    /** 从 assets 读页面。只读一次，之后常驻内存，每个请求直接吐字节。 */
    fun loadPage(ctx: Context) {
        if (page.isNotEmpty()) return
        page = try {
            ctx.assets.open("touchpad.html").use { it.readBytes() }
        } catch (e: Exception) {
            LinkLog.add("web", "页面读取失败：${e.message}")
            ByteArray(0)
        }
    }

    fun isRunning(): Boolean = running

    fun start(submit: (String) -> Unit) {
        if (running) return
        sink = submit
        running = true
        Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                server = ss
                LinkLog.add("web", "网页触控板已启动，端口 $PORT")
                while (running) {
                    val s = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    sockets.add(s)
                    Thread({ serve(s) }, "web-conn").start()
                }
            } catch (e: Exception) {
                if (running) LinkLog.add("web", "网页服务异常：${e.message}")
            }
        }, "web-accept").start()
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        sockets.forEach { s -> try { s.close() } catch (_: Exception) {} }
        sockets.clear()
        clients = 0
    }

    // ---------------- 单个连接 ----------------

    private fun serve(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            // 必须带缓冲：WebSocket 帧是逐字节解析的，一条几十字节的指令
            // 直接用裸流读就是几十次系统调用，60 包/秒能把接收线程压得来不及处理。
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val head = readHead(input) ?: return
            val isWebSocket = head.lineSequence().any {
                it.trim().equals("Upgrade: websocket", ignoreCase = true)
            }
            if (isWebSocket) {
                val key = head.lineSequence()
                    .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                    .orEmpty()
                if (key.isEmpty()) return
                val out = sock.getOutputStream()
                out.write(handshake(key).toByteArray(Charsets.UTF_8))
                out.flush()
                clients++
                LinkLog.add("web", "网页已连接 ${sock.inetAddress?.hostAddress}")
                RuntimeBus.status(clientsText())
                readFrames(sock, input, out)
                clients = (clients - 1).coerceAtLeast(0)
                LinkLog.add("web", "网页已断开 ${sock.inetAddress?.hostAddress}")
                RuntimeBus.status(clientsText())
            } else {
                respondPage(sock)
            }
        } catch (_: Exception) {
            // 浏览器关页面、切后台、WiFi 抖动都会走到这里，属于正常情况
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
            sockets.remove(sock)
        }
    }

    fun clientsText(): String =
        if (clients > 0) "网页触控板：$clients 个浏览器已连接" else "网页触控板待连接"

    /** 读到空行为止。头部很小，逐字节读最省事，也避免多读把帧数据吞掉。 */
    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(c.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString()
        }
        return null
    }

    private fun handshake(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val accept = Base64.encodeToString(
            sha1.digest((key + GUID).toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )
        return "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
    }

    private fun respondPage(sock: Socket) {
        val out = sock.getOutputStream()
        val body = page
        if (body.isEmpty()) {
            val msg = "页面未加载，请重启平板端 App".toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 500 Internal Server Error\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${msg.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            out.write(msg)
            out.flush()
            return
        }
        // 任何路径都返回页面：用户在手机上少打一个斜杠也能进
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        out.write(body)
        out.flush()
    }

    // ---------------- WebSocket 帧 ----------------

    private fun readFrames(sock: Socket, input: InputStream, out: OutputStream) {
        while (running && !sock.isClosed) {
            val b0 = input.read()
            if (b0 < 0) return
            val b1 = input.read()
            if (b1 < 0) return
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((input.read() shl 8) or input.read()).toLong()
            } else if (len == 127L) {
                var v = 0L
                repeat(8) { v = (v shl 8) or input.read().toLong() }
                len = v
            }
            // 触控指令最长也就几十字节；超过 64KB 一定不是我们的流量
            if (len < 0 || len > 65536) return
            val mask = ByteArray(4)
            if (masked) readFully(input, mask)
            val data = ByteArray(len.toInt())
            readFully(input, data)
            if (masked) {
                for (i in data.indices) {
                    data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x1 -> onText(out, String(data, Charsets.UTF_8))
                0x8 -> return
                0x9 -> sendFrame(out, 0xA, data)   // ping → pong，保住 TCP
                else -> {
                }
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun sendFrame(out: OutputStream, opcode: Int, data: ByteArray) {
        val head = if (data.size < 126) ByteArray(2) else ByteArray(4)
        head[0] = (0x80 or opcode).toByte()
        if (data.size < 126) {
            head[1] = data.size.toByte()
        } else {
            head[1] = 126.toByte()
            head[2] = ((data.size shr 8) and 0xFF).toByte()
            head[3] = (data.size and 0xFF).toByte()
        }
        out.write(head)
        out.write(data)
        out.flush()
    }

    private fun onText(out: OutputStream, text: String) {
        val line = text.trim()
        if (line.isEmpty()) return
        // 页面每 2.5 秒发一次 PING|<发出时刻>。这里原样打回去，
        // 浏览器拿"现在 - 发出时刻"就是真实的 WebSocket 往返时间 ——
        // 为什么不在页面上随便写个数字：假数字比没有数字更误导人。
        // 顺带这条心跳也让链路上一直有流量，不至于被 NAT 或系统判成空闲。
        if (line == "PING" || line.startsWith("PING|")) {
            val tag = if (line.length > 5) line.substring(5) else ""
            try {
                sendFrame(out, 0x1, ("PONG|" + tag).toByteArray(Charsets.UTF_8))
            } catch (_: Exception) {
                // 对端已经走了，下一轮 read 会直接把连接收掉
            }
            return
        }
        sink?.invoke(line)
    }
}
