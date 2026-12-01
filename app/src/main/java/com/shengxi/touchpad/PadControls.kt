package com.shengxi.touchpad

import android.content.Context
import android.media.AudioManager
import android.provider.Settings as SysSettings

/**
 * 平板端的系统控制：音量、静音、亮度。
 *
 * 为什么不走无障碍服务：调音量调亮度跟"往屏幕上注入手势"没有任何关系，
 * 无障碍没开时也该能用（用户常常只是躺床上想调个音量，不想再开一堆权限）。
 * 所以这些命令在 PadServer 的接收侧直接执行，只有点按/滑动才交给无障碍。
 *
 * 亮度是唯一需要额外授权的：改系统亮度要 WRITE_SETTINGS（"修改系统设置"），
 * 这是特殊权限，只能由用户去系统设置里手动打开，代码没法直接要。
 */
object PadControls {
    private var app: Context? = null

    /** 亮度步进。255 的一半是 128，18 大约相当于一次调 7%。 */
    private const val BRIGHT_STEP = 18
    private const val BRIGHT_MIN = 10
    private const val BRIGHT_MAX = 255

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun audio(): AudioManager? =
        app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** 有没有"修改系统设置"权限（调亮度必需）。 */
    fun canWriteSettings(): Boolean {
        val ctx = app ?: return false
        return try {
            SysSettings.System.canWrite(ctx)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 媒体音量。
     *
     * @param dir 1 = 加，-1 = 减，0 = 静音/取消静音切换
     * @return 一句给状态栏看的结果
     */
    fun volume(dir: Int): String {
        val am = audio() ?: return "拿不到音频服务"
        return try {
            if (dir == 0) {
                val muted = try {
                    am.isStreamMute(AudioManager.STREAM_MUSIC)
                } catch (_: Exception) {
                    false
                }
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                if (muted) "已取消静音" else "已静音"
            } else {
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (dir > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                "音量 ${cur * 100 / max}%"
            }
        } catch (e: Exception) {
            "调音量失败：${e.message}"
        }
    }

    /**
     * 屏幕亮度。
     *
     * 两个必须处理的现实问题：
     * 1. 没有 WRITE_SETTINGS 时 putInt 会静默失败（返回 false 但不抛异常），
     *    界面上看起来"点了没反应"，所以要提前判断并说明。
     * 2. 开着自动亮度时，系统会在下一次采样把亮度盖回去，用户会以为坏了。
     *    调之前先切到手动模式——这也是用户按"亮度+"时的真实意图。
     *
     * @param dir 1 = 亮，-1 = 暗
     */
    fun brightness(dir: Int): String {
        val ctx = app ?: return "控制模块未就绪"
        if (!canWriteSettings()) {
            return "调亮度需要「修改系统设置」权限，请在平板端点第 3 步授权"
        }
        return try {
            val cr = ctx.contentResolver
            val auto = SysSettings.System.getInt(
                cr, SysSettings.System.SCREEN_BRIGHTNESS_MODE, 0
            ) == SysSettings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            if (auto) {
                SysSettings.System.putInt(
                    cr,
                    SysSettings.System.SCREEN_BRIGHTNESS_MODE,
                    SysSettings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
            }
            val cur = SysSettings.System.getInt(
                cr, SysSettings.System.SCREEN_BRIGHTNESS, 128
            )
            val next = (cur + dir * BRIGHT_STEP).coerceIn(BRIGHT_MIN, BRIGHT_MAX)
            val ok = SysSettings.System.putInt(
                cr, SysSettings.System.SCREEN_BRIGHTNESS, next
            )
            when {
                !ok -> "亮度写入被拒绝"
                auto -> "亮度 ${next * 100 / BRIGHT_MAX}%（已关自动亮度）"
                else -> "亮度 ${next * 100 / BRIGHT_MAX}%"
            }
        } catch (e: Exception) {
            "调亮度失败：${e.javaClass.simpleName} ${e.message}"
        }
    }
}
