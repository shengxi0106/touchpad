package com.shengxi.touchpad

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets

/**
 * 局域网 UDP 发现。
 *
 * 两条方向都走：
 *  1. 平板每 2 秒广播一次，手机被动听（原来的做法，普通同一 WiFi 下最省事）；
 *  2. 手机点"扫描"时主动广播一句「谁在」，平板听到就单播回应。
 *
 * 为什么必须补第 2 条：手机开热点（AP）时，**AP 主机能否收到客户端发来的广播因 ROM 而异**
 * （有的直接丢弃），而反过来——客户端一定收得到 AP 主机发的包。这时"平板广播、手机听"
 * 就完全失灵：App 里扫不到设备，用户只记得上次那台平板的旧 IP，点连接永远失败。
 * 而同一台平板的网页版（浏览器里直接输地址）却好好的，看起来像 App 坏了。
 * 让手机先问、平板单播回答，热点场景就通了。
 */
object Discovery {
    private const val PORT = 9999
    private const val MAGIC = "TOUCHPAD_BRDGE|"

    /** 手机→平板的问询。故意用另一前缀，免得和自己的回应撞上。 */
    private const val PROBE = "TOUCHPAD_FIND|"

    @Volatile private var broadcasting = false
    @Volatile private var responding = false
    @Volatile private var listenerSocket: DatagramSocket? = null
    @Volatile private var responderSocket: DatagramSocket? = null

    // ---------------- 平板端：广播 + 应答 ----------------

    fun startBroadcaster(name: String) {
        if (broadcasting) return
        broadcasting = true
        Thread {
            val socket = try {
                DatagramSocket().apply { broadcast = true }
            } catch (e: Exception) {
                Log.w("Discovery", "broadcast socket: ${e.message}")
                broadcasting = false
                return@Thread
            }
            val payload = "$MAGIC$name|8888".toByteArray(StandardCharsets.UTF_8)
            while (broadcasting) {
                // 全局广播在手机热点（AP）下经常被丢弃，所以同时向本机各网段的定向广播地址再发一遍
                for (target in broadcastTargets()) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, target, PORT))
                    } catch (e: Exception) {
                        Log.w("Discovery", "broadcast ${target.hostAddress}: ${e.message}")
                    }
                }
                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                    break
                }
            }
            socket.close()
        }.start()
    }

    /**
     * 平板端应答器：听到手机的「谁在」就单播回一条和广播同格式的回应。
     *
     * 回给包的来源地址和端口 —— 手机那边就是一个绑在 9999 的 socket，
     * 单播回来它能直接收到，解析逻辑和广播完全一样。
     */
    fun startResponder(name: String) {
        if (responding) return
        responding = true
        Thread {
            val socket = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
            } catch (e: Exception) {
                // 端口被占（极少见）就放弃；广播那条路还在，不影响普通 WiFi 场景
                Log.w("Discovery", "responder bind: ${e.message}")
                responding = false
                return@Thread
            }
            responderSocket = socket
            val reply = "$MAGIC$name|8888".toByteArray(StandardCharsets.UTF_8)
            val buf = ByteArray(256)
            while (responding && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                    if (msg.startsWith(PROBE)) {
                        socket.send(
                            DatagramPacket(reply, reply.size, packet.address, packet.port)
                        )
                    }
                } catch (_: Exception) {
                    if (!responding) break
                }
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }.start()
    }

    fun stopResponder() {
        responding = false
        try {
            responderSocket?.close()
        } catch (_: Exception) {
        }
        responderSocket = null
    }

    /** 255.255.255.255 + 每块网卡自己的定向广播地址（如 192.168.43.255）。 */
    private fun broadcastTargets(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    val b = ia.broadcast ?: continue
                    if (b is Inet4Address) list.add(b)
                }
            }
        } catch (_: Exception) {
        }
        return list.distinctBy { it.hostAddress }
    }

    fun stopBroadcaster() {
        broadcasting = false
    }

    // ---------------- 手机端：监听 + 主动问询 ----------------

    fun startListener(onFound: (name: String, ip: String) -> Unit) {
        stopListener()
        Thread {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                    // 同一个 socket 既收回应、也发问询，省掉一个端口和一套解析
                    broadcast = true
                }
                listenerSocket = socket
                startProber(socket)
                val buffer = ByteArray(512)
                while (!socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                    if (msg.startsWith(MAGIC)) {
                        val parts = msg.split("|")
                        if (parts.size >= 3) onFound(parts[1], packet.address.hostAddress ?: "")
                    }
                }
            } catch (e: Exception) {
                Log.w("Discovery", "listen: ${e.message}")
            }
        }.start()
    }

    /**
     * 扫描期间每 1.5 秒问一次，直到监听 socket 关掉（扫描结束/找到设备）。
     *
     * 为什么问而不是只等：手机当热点时，客户端（平板）的广播到不了 AP 主机；
     * 但从 AP 主机发出去的广播，客户端一定收得到。
     */
    private fun startProber(socket: DatagramSocket) {
        val payload = "$PROBE|phone".toByteArray(StandardCharsets.UTF_8)
        Thread({
            while (!socket.isClosed) {
                for (target in broadcastTargets()) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, target, PORT))
                    } catch (_: Exception) {
                    }
                }
                try {
                    Thread.sleep(1500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "discovery-probe").apply { isDaemon = true }.start()
    }

    fun stopListener() {
        try {
            listenerSocket?.close()
        } catch (_: Exception) {
        }
        listenerSocket = null
    }
}
