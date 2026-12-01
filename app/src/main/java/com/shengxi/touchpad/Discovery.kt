package com.shengxi.touchpad

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets

/** 局域网 UDP 广播发现：平板每 2 秒广播一次，手机监听。 */
object Discovery {
    private const val PORT = 9999
    private const val MAGIC = "TOUCHPAD_BRDGE|"

    @Volatile private var broadcasting = false
    @Volatile private var listenerSocket: DatagramSocket? = null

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

    fun startListener(onFound: (name: String, ip: String) -> Unit) {
        stopListener()
        Thread {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                listenerSocket = socket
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

    fun stopListener() {
        try {
            listenerSocket?.close()
        } catch (_: Exception) {
        }
        listenerSocket = null
    }
}
