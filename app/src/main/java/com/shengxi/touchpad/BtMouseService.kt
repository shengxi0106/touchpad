package com.shengxi.touchpad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build

/**
 * 蓝牙键鼠的前台服务。它自己不做任何蓝牙的事，只为了一件事：**别被系统杀掉**。
 *
 * 之前 HID 注册挂在 Activity 上，用户一退出界面就注销 —— 手机屏幕一锁、切个别的
 * App，鼠标就断，回头还得重连。而这个 App 的用法恰恰是"手机放在一边，眼睛看平板"，
 * 界面在后台是常态。
 *
 * 有前台服务之后：界面退到后台，进程还活着，注册还在，光标继续能动；
 * 想在通知栏里断开也有一键。真正注销只发生在服务被停掉的时候。
 */
class BtMouseService : Service() {

    override fun onCreate() {
        super.onCreate()
        HidSession.ensure(this)
        if (!startFg()) {
            // 前台服务起不来（个别 ROM 限制），会话照样能用，只是不保活
            RuntimeBus.status("蓝牙模式未能转入后台，请让界面保持在前台")
        }
        alive = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 通知栏里点"断开"：等于用户明确退出蓝牙模式
            stopSelf()
            return START_NOT_STICKY
        }
        refresh()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (alive === this) alive = null
        HidSession.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun startFg(): Boolean {
        return try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFY_ID, n)
            }
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            ch.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, PhoneActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, BtMouseService::class.java).setAction(ACTION_STOP),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
        return b
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title())
            .setContentText(text())
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开蓝牙", stopPi)
            .setOngoing(true)
            .build()
    }

    private fun title(): String = when (HidSession.state) {
        2 -> "蓝牙鼠标已连接"
        1 -> "蓝牙鼠标准备中"
        3 -> "蓝牙鼠标连接失败"
        else -> "蓝牙鼠标"
    }

    private fun text(): String {
        val n = HidSession.name
        return when (HidSession.state) {
            2 -> if (n.isEmpty()) "触控板可用" else "正在控制 $n"
            1 -> "等待设备连接，开关在 App 顶栏的 BT"
            else -> "点这里回到触控板"
        }
    }

    companion object {
        private const val CHANNEL_ID = "touchpad_bt"
        const val ACTION_STOP = "com.shengxi.touchpad.BT_STOP"
        private const val NOTIFY_ID = 1002

        @Volatile
        private var alive: BtMouseService? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, BtMouseService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } catch (e: Exception) {
                RuntimeBus.status("蓝牙后台服务启动失败：${e.message}")
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, BtMouseService::class.java))
            } catch (_: Exception) {
            }
        }

        /** 状态变了刷新通知（服务没在跑就什么也不做）。 */
        fun refresh() {
            val s = alive ?: return
            try {
                val nm = s.getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFY_ID, s.buildNotification())
            } catch (_: Exception) {
            }
        }
    }
}
