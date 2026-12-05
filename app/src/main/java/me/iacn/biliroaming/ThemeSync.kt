package me.iacn.biliroaming

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.iacn.biliroaming.utils.sPrefs

/**
 * 主题同步：B 站进程内设置主题后，通过广播把主题模式/颜色同步给模块 App 进程，
 * 让模块 App 的设置页、开关、卡片颜色与宿主保持一致（两个进程不能直接读对方 SharedPreferences）。
 */
object ThemeSync {

    const val ACTION = "me.iacn.biliroaming.THEME_SYNC"
    const val EXTRA_MODE = "mode"
    const val EXTRA_COLOR = "color"

    /** 在宿主进程内调用：读取漫游设置并广播。 */
    fun send(context: Context) {
        runCatching {
            val mode = sPrefs.getString("theme_color_mode", "default") ?: "default"
            val color = if (mode == "custom") {
                sPrefs.getInt("theme_custom_color", 0)
            } else {
                sPrefs.getInt("theme_image_color", 0)
            }
            val intent = Intent(ACTION).apply {
                setPackage(context.packageName.let { BuildConfig.APPLICATION_ID })
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_COLOR, color)
            }
            context.sendBroadcast(intent)
        }
    }

    /** 在模块 App 进程内调用：把收到的主题写入自己的偏好。 */
    fun handle(context: Context, intent: Intent?) {
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: return
        val color = intent.getIntExtra(EXTRA_COLOR, 0)
        context.getSharedPreferences("biliroaming", Context.MODE_PRIVATE).edit().apply {
            putString("theme_color_mode", mode)
            if (mode == "custom") putInt("theme_custom_color", color)
            else putInt("theme_image_color", color)
        }.apply()
    }
}

/** 跨进程接收主题同步广播。 */
class ThemeSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ThemeSync.ACTION) ThemeSync.handle(context, intent)
    }
}
