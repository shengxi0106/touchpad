package com.shengxi.touchpad

import android.app.Application
import android.content.Intent
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 全局崩溃捕获：把堆栈写到文件，并在独立进程里弹出可查看/可复制的崩溃页。 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        LinkLog.init(this)
        Settings.load(this)
        PadControls.init(this)
        NetLock.init(this)
        // 网页版触控板的页面提前读进内存，之后每个请求直接吐字节
        PadWeb.loadPage(this)
        LinkLog.add("app", "进程启动 pid=${android.os.Process.myPid()}")
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val report = buildReport(thread, throwable)
            Log.e("TouchpadCrash", report)
            saveReport(report)
            try {
                startActivity(
                    Intent(this, CrashActivity::class.java)
                        .putExtra(CrashActivity.EXTRA_REPORT, report)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                        )
                )
                // 给独立进程的崩溃页一点启动时间，再结束本进程
                Thread.sleep(900)
            } catch (_: Throwable) {
            }
            android.os.Process.killProcess(android.os.Process.myPid())
            kotlin.system.exitProcess(10)
        }
    }

    private fun buildReport(thread: Thread, throwable: Throwable): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return "时间：$time\n线程：${thread.name}\n\n${Log.getStackTraceString(throwable)}"
    }

    private fun saveReport(report: String) {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            File(dir, "last_crash.txt").writeText(report)
        } catch (_: Exception) {
            try {
                File(filesDir, "last_crash.txt").writeText(report)
            } catch (_: Exception) {
            }
        }
    }
}
