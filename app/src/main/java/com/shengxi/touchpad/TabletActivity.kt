package com.shengxi.touchpad

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SysSettings
import android.content.res.ColorStateList
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/** 平板端界面：权限入口 + 状态显示 + 启动接收服务。 */
class TabletActivity : Activity() {
    /** 一句话状态 + 状态点。技术参数都在 tvDetail 里，默认收起。 */
    private lateinit var tvState: TextView
    private lateinit var stateDot: View
    private lateinit var tvKvIp: TextView
    private lateinit var tvKvWeb: TextView
    private lateinit var tvKvLink: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvDetailToggle: TextView
    private var detailOpen = false
    private val handler = Handler(Looper.getMainLooper())
    private var server: PadServer? = null
    private var lastStatus = "未启动"
    private var lastCanWrite: Boolean? = null
    private var lastAccOk: Boolean? = null
    private var lastOverlayOk: Boolean? = null
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tablet)
        tvState = findViewById(R.id.tv_state)
        stateDot = findViewById(R.id.state_dot)
        tvKvIp = findViewById(R.id.tv_kv_ip)
        tvKvWeb = findViewById(R.id.tv_kv_web)
        tvKvLink = findViewById(R.id.tv_kv_link)
        tvDetail = findViewById(R.id.tv_detail)
        tvDetailToggle = findViewById(R.id.tv_detail_toggle)

        // 长按状态卡可复制诊断信息（整张卡都算热区，比只按一行字好找）
        findViewById<View>(R.id.card_status).setOnLongClickListener {
            copyDiag()
            true
        }

        // 详细诊断默认收起：平时看四行就够，出问题再展开
        findViewById<View>(R.id.row_detail).setOnClickListener { toggleDetail() }

        findViewById<Button>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        RuntimeBus.statusListener = { text -> lastStatus = text }

        findViewById<Button>(R.id.btn_acc).setOnClickListener {
            try {
                startActivity(Intent(SysSettings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "打不开无障碍设置：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btn_overlay).setOnClickListener {
            try {
                startActivity(Intent(SysSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                Toast.makeText(this, "打不开悬浮窗设置：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btn_write).setOnClickListener {
            try {
                startActivity(
                    Intent(SysSettings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                Toast.makeText(this, "打不开系统设置页：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btn_start).setOnClickListener {
            startReceiving()
        }

        findViewById<Button>(R.id.btn_selftest).setOnClickListener {
            lastStatus = "正在自检…"
            render()
            Thread {
                val result = PadServer.get().selfTest()
                runOnUiThread {
                    lastStatus = result
                    render()
                }
            }.start()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        startReceiving()
        handler.post(refresh)
    }

    override fun onResume() {
        super.onResume()
        // 用户可能刚在系统设置里给了权限，回来就自动接管
        startReceiving()
    }

    private fun startReceiving() {
        try {
            if (!SysSettings.canDrawOverlays(this)) {
                lastStatus = "请先开启悬浮窗权限（第 2 步）"
                render()
                return
            }
            // 用 startService 而不是 startForegroundService：App 在前台时合法，
            // 且服务内部 startForeground 失败时不会触发 5 秒强制的 ANR 崩溃。
            startService(Intent(this, CursorOverlayService::class.java))
            val padServer = PadServer.get()
            if (!padServer.isRunning()) {
                padServer.start()
            }
            server = padServer
            if (!accessibilityEnabled() && lastStatus == "未启动") {
                lastStatus = "等待开启无障碍服务"
            }
        } catch (e: Throwable) {
            lastStatus = "启动失败：${e.javaClass.simpleName} ${e.message}"
            Toast.makeText(this, "启动失败：${e.message}", Toast.LENGTH_LONG).show()
        }
        render()
    }

    private fun accessibilityEnabled(): Boolean {
        return try {
            val enabled = SysSettings.Secure.getInt(contentResolver, SysSettings.Secure.ACCESSIBILITY_ENABLED, 0)
            if (enabled == 0) return false
            val services = SysSettings.Secure.getString(contentResolver, SysSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            services.split(":").any {
                it.contains(packageName, ignoreCase = true) &&
                        it.contains("PadAccessibilityService", ignoreCase = true)
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 取局域网 IPv4。
     * 不能用 ConnectivityManager.activeNetwork —— 开了 VPN 时它指向 tun 网卡，
     * 返回的是 10.x / 172.x 之类对端根本连不到的地址。
     * 这里直接枚举物理网卡，跳过 VPN / 点对点 / 蜂窝接口。
     */
    private fun localIp(): String {
        val candidates = mutableListOf<Pair<String, String>>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase(Locale.ROOT)
                if (name.startsWith("tun") || name.startsWith("tap") ||
                    name.startsWith("ppp") || name.startsWith("dummy") ||
                    name.startsWith("ipsec") || name.startsWith("clat") ||
                    name.contains("rmnet") || name.contains("ccmni")
                ) continue
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val host = addr.hostAddress ?: continue
                    if (host.startsWith("169.254")) continue
                    candidates.add(name to host)
                }
            }
        } catch (_: Exception) {
        }

        if (candidates.isEmpty()) {
            // 实在枚举不到（少见），退回系统接口，至少有个值可看
            return try {
                val cm = getSystemService(ConnectivityManager::class.java) ?: return "未知"
                val network = cm.activeNetwork ?: return "未连网"
                val props = cm.getLinkProperties(network) ?: return "未知"
                props.linkAddresses.map { it.address }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress ?: "未获取到 IPv4"
            } catch (e: Exception) {
                "获取失败"
            }
        }

        // 优先 WiFi / 热点 / 有线接口
        val preferred = candidates.firstOrNull { (name, _) ->
            name.startsWith("wlan") || name.startsWith("ap") ||
                name.startsWith("eth") || name.startsWith("swlan")
        }
        return (preferred ?: candidates.first()).second
    }

    private fun render() {
        try {
            val acc = accessibilityEnabled()
            val overlay = SysSettings.canDrawOverlays(this)

            // 权限按钮文字跟着实际授权状态变，用户不用去系统设置里反复确认
            val canWrite = PadControls.canWriteSettings()
            val accOkNow = acc && PadAccessibilityService.isAlive()
            val overlayOkNow = overlay && RuntimeBus.overlayReady
            if (accOkNow != lastAccOk) {
                lastAccOk = accOkNow
                findViewById<Button>(R.id.btn_acc).apply {
                    text = when {
                        accOkNow -> "✓ 无障碍服务已开启"
                        acc -> "勾着但没连上 · 关掉再开一次"
                        else -> "开启无障碍服务（往屏幕上点）"
                    }
                    setTextColor(if (accOkNow) DONE_GREY else 0xFFE9EFF8.toInt())
                }
            }
            if (overlayOkNow != lastOverlayOk) {
                lastOverlayOk = overlayOkNow
                findViewById<Button>(R.id.btn_overlay).apply {
                    text = if (overlayOkNow) "✓ 悬浮窗权限已开启" else "开启悬浮窗权限（画出光标）"
                    setTextColor(if (overlayOkNow) DONE_GREY else 0xFFE9EFF8.toInt())
                }
            }
            if (canWrite != lastCanWrite) {
                lastCanWrite = canWrite
                findViewById<Button>(R.id.btn_write).text =
                    if (canWrite) "✓ 已允许修改系统设置（调亮度可用）"
                    else "允许修改系统设置（调亮度用）"
            }
            val srv = server ?: PadServer.get()
            val receiving = srv.isRunning()

            val udpOn = srv.udpActive()
            val linkLine = srv.phoneLinkLine()
            val channelLine = when {
                udpOn -> "局域网 · UDP 直连"
                receiving -> "局域网 · TCP（等待手机）"
                else -> "未启动"
            }
            val udpAge = if (srv.udpLastAt == 0L) "从未收到" else
                "${(System.currentTimeMillis() - srv.udpLastAt) / 1000} 秒前"
            val lastLine = if (srv.lastLineAt == 0L) {
                "无"
            } else {
                val age = (System.currentTimeMillis() - srv.lastLineAt) / 1000.0
                String.format(Locale.US, "%s · %.1fs 前", srv.lastLine, age)
            }

            // 网页版触控板的地址：iPhone 就用这个，不用装任何东西
            val ip = localIp()
            val webLine = if (PadWeb.isRunning()) {
                "http://$ip:${PadWeb.PORT}" +
                        if (PadWeb.clients > 0) "（已连接 ${PadWeb.clients}）" else "（等待连接）"
            } else {
                "未运行（端口 ${PadWeb.PORT} 可能被占用）"
            }

            // ---- 一句话状态：只回答"现在能不能用" ----
            val accOk = acc && PadAccessibilityService.isAlive()
            val overlayOk = overlay && RuntimeBus.overlayReady
            val phoneOn = srv.phoneOnline()
            val state: String
            val stateColor: Int
            when {
                !accOk -> { state = "无障碍未开启"; stateColor = WARN }
                !overlayOk -> { state = "光标未显示"; stateColor = WARN }
                !receiving -> { state = "接收未启动"; stateColor = WARN }
                phoneOn -> { state = "手机已连接 · 可以操作了"; stateColor = OK }
                else -> { state = "等待手机连接"; stateColor = IDLE_GREY }
            }
            if (tvState.text != state) tvState.text = state
            // 就绪时文字保持中性白，只有出问题才让文字本身变色
            tvState.setTextColor(if (stateColor == OK) 0xFFE9EFF8.toInt() else stateColor)
            stateDot.backgroundTintList = ColorStateList.valueOf(stateColor)

            // ---- 三行关键信息：手机要填的、iPhone 要打开的、手机连没连上 ----
            if (tvKvIp.text != ip) tvKvIp.text = ip
            val webShort = if (PadWeb.isRunning()) "http://$ip:${PadWeb.PORT}" else "未启动"
            if (tvKvWeb.text != webShort) tvKvWeb.text = webShort
            tvKvWeb.setTextColor(if (PadWeb.isRunning()) ACCENT else WARN)
            val linkShort = when {
                phoneOn -> "已连接 · 局域网"
                else -> "等待手机连接"
            }
            if (tvKvLink.text != linkShort) tvKvLink.text = linkShort
            tvKvLink.setTextColor(if (phoneOn) OK else IDLE_GREY)

            // ---- 详细诊断：全部技术参数，收起时不占高度 ----
            val detailText = "网页触控板：$webLine\n" +
                    "通道：$channelLine\n" +
                    "接收端口：${PadServer.PORT}（${if (receiving) "运行中" else "未运行"}）\n" +
                    "手机连接：$linkLine\n" +
                    "UDP：${srv.udpPacketCount} 包（心跳 ${srv.udpPingCount}）来自 ${srv.udpPeerIp ?: "无"}，$udpAge\n" +
                    "收到触摸：${srv.receivedCount} 条\n" +
                    "最近一条：$lastLine\n" +
                    "平板端版本：${PadServer.VERSION}　手机版本：${if (srv.peerVersion.isEmpty()) "未知" else srv.peerVersion}\n" +
                    "虚拟光标：${if (RuntimeBus.overlayReady) "已显示" else "未显示"}\n" +
                    "光标坐标：${RuntimeBus.shownX},${RuntimeBus.shownY} / 屏幕 ${RuntimeBus.screenW}x${RuntimeBus.screenH}\n" +
                    "窗口原点偏移：${RuntimeBus.windowOffX},${RuntimeBus.windowOffY}　点击微调：${Settings.tapOffsetX},${Settings.tapOffsetY}\n" +
                    "无障碍服务：" + (when {
                        accOk -> "已连接（手势 ${RuntimeBus.gestureCount} 次）"
                        acc -> "系统里勾着，但服务没连上 → 把无障碍开关关掉再开一次"
                        else -> "未开启 → 点击、长按、滑动都不会生效"
                    }) + (if (srv.droppedGestures > 0) "（已丢弃 ${srv.droppedGestures} 条手势命令）" else "") + "\n" +
                    "累计连接：${srv.acceptCount} 次\n" +
                    "状态：$lastStatus"
            if (tvDetail.text != detailText) tvDetail.text = detailText
        } catch (_: Exception) {
        }
    }

    private fun copyDiag() {
        val srv = server ?: PadServer.get()
        val diag = buildString {
            appendLine("===== 平板端诊断 =====")
            appendLine("版本：${PadServer.VERSION}")
            appendLine("本机 IP：${localIp()}")
            appendLine(
                "网页触控板：" + if (PadWeb.isRunning())
                    "端口 ${PadWeb.PORT}，浏览器 ${PadWeb.clients} 个" else "未运行"
            )
            appendLine("端口运行：${srv.isRunning()}")
            appendLine("手机连接：${srv.phoneLinkLine()}")
            appendLine("手机 IP：UDP ${srv.udpPeerIp ?: "无"} / TCP ${srv.clientIp ?: "无"}")
            appendLine("累计连接：${srv.acceptCount} 次　TCP 心跳：${srv.pingCount} 次　UDP 心跳：${srv.udpPingCount} 次")
            appendLine("UDP：${srv.udpPacketCount} 包，来自 ${srv.udpPeerIp ?: "无"}")
            appendLine("收到触摸：${srv.receivedCount} 条")
            appendLine("最近一条：${srv.lastLine}")
            appendLine("手机版本：${srv.peerVersion}")
            appendLine("无障碍：${accessibilityEnabled()}　光标：${RuntimeBus.overlayReady}")
            appendLine("状态：$lastStatus")
            appendLine("----- 日志 -----")
            append(LinkLog.dump())
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("touchpad-diag", diag))
        Toast.makeText(this, "诊断信息已复制，可以发给我", Toast.LENGTH_SHORT).show()
    }

    /** 展开/收起详细诊断。收起态下那十几行参数完全不占高度。 */
    private fun toggleDetail() {
        detailOpen = !detailOpen
        tvDetail.visibility = if (detailOpen) View.VISIBLE else View.GONE
        tvDetailToggle.text = if (detailOpen) "收起" else "展开"
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        RuntimeBus.statusListener = null
        super.onDestroy()
    }

    companion object {
        // 状态色：和 colors.xml 里的 ok / warn / accent 保持一致
        private const val OK = 0xFF3DDC97.toInt()
        private const val WARN = 0xFFF5A524.toInt()
        private const val ACCENT = 0xFF4D8DFF.toInt()
        private const val IDLE_GREY = 0xFF96A5B9.toInt()
        /** 已经完成的步骤：变灰 + 打勾，不再吸引注意力 */
        private const val DONE_GREY = 0xFF5A6A7E.toInt()
    }
}