package com.shengxi.touchpad

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // 入口卡片改成了可点击的布局（图标 + 说明 + 箭头），不再是普通按钮
        findViewById<View>(R.id.btn_phone).setOnClickListener {
            startActivity(Intent(this, PhoneActivity::class.java))
        }
        findViewById<View>(R.id.btn_tablet).setOnClickListener {
            startActivity(Intent(this, TabletActivity::class.java))
        }
        findViewById<View>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 有历史崩溃记录时给出入口，方便把堆栈发出去定位
        val crashEntry = findViewById<TextView>(R.id.tv_crash_entry)
        val crashFile = File(getExternalFilesDir(null) ?: filesDir, "last_crash.txt")
        if (crashFile.exists()) {
            crashEntry.visibility = View.VISIBLE
            crashEntry.setOnClickListener {
                startActivity(Intent(this, CrashActivity::class.java))
            }
        }
    }
}
