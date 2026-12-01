package com.shengxi.touchpad

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** 独立进程的崩溃展示页，避免主进程 UI 线程崩溃导致页面起不来。 */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crash)
        val report = intent.getStringExtra(EXTRA_REPORT) ?: readSavedReport()
        findViewById<TextView>(R.id.tv_crash).text = report
        findViewById<Button>(R.id.btn_copy).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("crash", report))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btn_close).setOnClickListener {
            finish()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun readSavedReport(): String {
        val candidates = listOfNotNull(getExternalFilesDir(null), filesDir)
        for (dir in candidates) {
            val file = File(dir, "last_crash.txt")
            if (file.exists()) return file.readText()
        }
        return "没有找到崩溃记录"
    }

    companion object {
        const val EXTRA_REPORT = "report"
    }
}
