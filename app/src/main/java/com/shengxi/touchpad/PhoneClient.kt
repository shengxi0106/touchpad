package com.shengxi.touchpad

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * 手机端 TCP 客户端。
 *
 * v1.6 关键改动：
 * 1. socket 显式绑定到 WiFi 网卡（Network.bindSocket）。开着 VPN/代理时，
 *    tun 虚拟网卡能完成 TCP 握手却把局域网数据包丢掉，表现就是"连上了但一条数据都不通"。
 *    绑定到 WiFi 网卡可以绕开这类路由劫持。
 * 2. 连上后立刻握手：手机发 HELLO，平板回 WELCOME（带版本号），
 *    用来区分"链路不通"和"平板版本太旧"。
 * 3. 重连只在 socket 真的断了时发生；"连着但没回应"不再触发反复重建。
 */
class PhoneClient(private val context: Context) {
    private val lock = Any()
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var generation = 0

    /** 触摸事件发送成功/失败条数（不含心跳）。 */
    @Volatile var sentCount = 0
        private set
    @Volatile var failedCount = 0
        private set

    /** 最近一次心跳往返耗时（毫秒），-1 表示还没测到。 */
    @Volatile var pingMs = -1L
        private set
    @Volatile private var lastPongAt = 0L
    @Volatile private var lastPingAt = 0L

    @Volatile var connected = false
        private set

    /** 是否收到平板的 WELCOME（证明平板端是新版且下行通）。 */
    @Volatile var handshakeOk = false
        private set
    @Volatile var tabletVersion = ""
        private set
    @Volatile var tabletName = ""
        private set

    /** socket 已断开（读到 EOF 或写入异常），需要重连。 */
    @Volatile var linkDead = false
        private set

    /** 本次连接是否成功绑定到 WiFi 网卡。 */
    @Volatile var boundToWifi = false
        private set

    /** 当前活动网络是否走 VPN。 */
    @Volatile var vpnActive = false
        private set

    fun connect(ip: String, callback: (Boolean, String) -> Unit) {
        val gen: Int
        synchronized(lock) {
            generation++
            gen = generation
            closeQuietly()
            linkDead = false
            handshakeOk = false
            tabletVersion = ""
            tabletName = ""
        }
        Thread({
            try {
                vpnActive = detectVpn()
                val s = Socket()
                s.tcpNoDelay = true
                // 关键：把 socket 钉在 WiFi 网卡上，绕开 VPN/代理对局域网流量的劫持
                val wifi = findWifiNetwork()
                var bound = false
                if (wifi != null) {
                    try {
                        wifi.bindSocket(s)
                        bound = true
                    } catch (_: Exception) {
                    }
                }
                s.connect(InetSocketAddress(ip, PadServer.PORT), 3000)
                val stream = s.getOutputStream()
                val accepted = synchronized(lock) {
                    if (gen == generation) {
                        socket = s
                        out = stream
                        connected = true
                        boundToWifi = bound
                        lastPongAt = 0L
                        lastPingAt = 0L
                        pingMs = -1L
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                    return@Thread
                }
                synchronized(lock) {
                    try {
                        out?.write("HELLO|1.6|${android.os.Build.MODEL}\n".toByteArray(StandardCharsets.UTF_8))
                        out?.flush()
                    } catch (_: Exception) {
                    }
                }
                startReader(s, gen)
                startPinger(gen)
                callback(true, "已连接 $ip")
            } catch (e: Exception) {
                if (gen == generation) {
                    callback(false, "连接失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }, "phone-connect").start()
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

    /** 发送一条触摸事件，返回是否成功写出去。 */
    fun send(line: String): Boolean {
        val ok = writeRaw(line)
        synchronized(lock) {
            if (ok) sentCount++ else failedCount++
        }
        return ok
    }

    private fun writeRaw(line: String): Boolean {
        synchronized(lock) {
            val stream = out
            if (stream == null) return false
            return try {
                stream.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                true
            } catch (_: Exception) {
                markDead()
                false
            }
        }
    }

    private fun startReader(s: Socket, gen: Int) {
        Thread({
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                while (gen == generation && !s.isClosed) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("PONG") -> {
                            val now = SystemClock.uptimeMillis()
                            lastPongAt = now
                            if (lastPingAt > 0 && now >= lastPingAt) pingMs = now - lastPingAt
                        }
                        line.startsWith("WELCOME") -> {
                            val parts = line.split("|")
                            tabletVersion = parts.getOrNull(1) ?: ""
                            tabletName = parts.getOrNull(2) ?: ""
                            handshakeOk = true
                        }
                    }
                }
            } catch (_: Exception) {
            }
            synchronized(lock) {
                if (gen == generation) markDead()
            }
        }, "phone-reader").start()
    }

    private fun startPinger(gen: Int) {
        Thread({
            while (gen == generation) {
                try {
                    Thread.sleep(1200)
                } catch (_: InterruptedException) {
                    break
                }
                if (gen != generation) break
                lastPingAt = SystemClock.uptimeMillis()
                if (!writeRaw("PING")) break
            }
        }, "phone-ping").start()
    }

    private fun markDead() {
        connected = false
        linkDead = true
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        out = null
    }

    fun isConnected(): Boolean = connected && out != null

    /** 距离上次收到回应过了多久；从没收到过返回 Long.MAX_VALUE。 */
    fun responseAgeMs(): Long {
        val t = lastPongAt
        return if (t == 0L) Long.MAX_VALUE else SystemClock.uptimeMillis() - t
    }

    fun isHealthy(): Boolean = isConnected() && handshakeOk && responseAgeMs() < 4000

    fun disconnect() {
        synchronized(lock) {
            generation++
            closeQuietly()
            linkDead = false
        }
    }

    private fun closeQuietly() {
        connected = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        out = null
        lastPongAt = 0L
        pingMs = -1L
    }
}
