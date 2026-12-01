package com.shengxi.touchpad

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程内环形日志：记录连接、握手、异常原文，供界面直接展示与复制。
 * 同时落盘到 filesDir/link.log，重启后仍能取到上一次的现场。
 */
object LinkLog {
    private const val TAG = "LinkLog"
    private const val MAX_LINES = 300
    private const val MAX_FILE_BYTES = 128 * 1024L

    private val lines = ArrayDeque<String>()
    private var file: File? = null
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, "link.log")
    }

    fun add(tag: String, message: String) {
        val line = "${fmt.format(Date())} [$tag] $message"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        Log.i(TAG, line)
        append(line)
    }

    private fun append(line: String) {
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_FILE_BYTES) {
                val kept = synchronized(lines) { lines.toList() }
                f.writeText(kept.joinToString("\n") + "\n")
            } else {
                f.appendText(line + "\n")
            }
        } catch (_: Exception) {
        }
    }

    fun recent(count: Int = 8): String {
        synchronized(lines) {
            val list = lines.toList()
            return list.takeLast(count).joinToString("\n")
        }
    }

    fun lastLine(): String {
        synchronized(lines) {
            return lines.lastOrNull() ?: ""
        }
    }

    fun dump(): String {
        val text = synchronized(lines) { lines.toList() }.joinToString("\n")
        val f = file
        val older = try {
            if (f != null && f.exists()) f.readText().takeLast(16000) else ""
        } catch (_: Exception) {
            ""
        }
        return if (older.isBlank() || older.contains(text)) text else "$older\n---\n$text"
    }
}
