package com.shengxi.touchpad

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket

/**
 * 出站网卡选择：挑"能把包送到目标"的那一块网卡，而不是"随便一块 Wi-Fi"。
 *
 * 为什么必须按目标地址挑：手机开热点时，平板拿到的是热点网段的地址
 * （常见 192.168.43.x / 192.168.137.x）。如果手机同时还连着家里的 Wi-Fi，
 * 或者系统里同时挂着 Wi-Fi 直连、随身 Wi-Fi 之类，随手挑一个 TRANSPORT_WIFI
 * 的网络把 socket 钉上去，去往热点网段的包就从错误的网卡出门了 ——
 * UDP 收不到回执、TCP 也连不上，而同一台平板的网页版（浏览器走系统默认路由）
 * 一切正常，看起来就像"这个 App 坏了"。
 *
 * 规则只有一条：**本机地址与目标在同一网段，才把 socket 钉到那个网络**。
 * 找不到就不绑定，交给系统按路由表选 —— 热点/AP 网段的直连路由本来就在 main 表里，
 * 系统选出来的往往比我们猜的准。
 */
object LanRoute {

    /** 能找到同网段的网络就返回它；找不到返回 null（调用方应当"不绑定"继续走）。 */
    fun networkFor(ctx: Context, target: InetAddress): Network? {
        if (target !is Inet4Address) return null
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val local = la.address
                    if (local is Inet4Address && sameSubnet(local, target, la.prefixLength)) return n
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** @return 是否真的绑定成功。绑不上不是错误，继续用默认路由即可。 */
    fun bind(ctx: Context, socket: Socket, target: InetAddress): Boolean {
        val n = networkFor(ctx, target) ?: return false
        return try {
            n.bindSocket(socket)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun bind(ctx: Context, socket: DatagramSocket, target: InetAddress): Boolean {
        val n = networkFor(ctx, target) ?: return false
        return try {
            n.bindSocket(socket)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sameSubnet(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
        val bits = prefix.coerceIn(0, 32)
        // 前缀 0（0.0.0.0/0）等于"全都算同网段"，那不是我们想要的判断依据
        if (bits == 0) return false
        val mask = if (bits == 32) -1 else (-1 shl (32 - bits))
        return (toInt(a) and mask) == (toInt(b) and mask)
    }

    private fun toInt(address: InetAddress): Int {
        val b = address.address
        if (b.size != 4) return 0
        return ((b[0].toInt() and 0xFF) shl 24) or
                ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or
                (b[3].toInt() and 0xFF)
    }
}
