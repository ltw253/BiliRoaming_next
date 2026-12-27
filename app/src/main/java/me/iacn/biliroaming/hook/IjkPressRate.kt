package me.iacn.biliroaming.hook

import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.utils.*

/** IJK 的 setSpeed 消息由播放服务处理，主进程中的播放器只是代理。 */
internal object IjkPressRate {
    private const val PLAYBACK_RATE = 10003
    private const val CHANGED = "biliroaming.press.changed"
    private external fun changeLimit(speed: Float, restore: Boolean): Boolean

    private val nativeReady by lazy {
        runCatching { System.loadLibrary("biliroaming") }.onFailure { Log.e(it) }.isSuccess
    }

    @Suppress("DEPRECATION")
    fun install(loader: ClassLoader) {
        if (!is64 || packageName != "tv.danmaku.bili" || getVersionCode(packageName) != 9230300 ||
            !sPrefs.getBoolean("main_func", false)) return
        val player = "tv.danmaku.ijk.media.player.services.IjkMediaPlayerClient"
            .findClassOrNull(loader) ?: return
        val setter = player.getDeclaredMethod("setPropertyFloat", Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType)
        setter.hookMethod(object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.args[0] != PLAYBACK_RATE) return
                val target = param.args[1] as? Float ?: return
                if (target <= 3f || target > 10f) return
                // 设置页重启主进程时播放服务可能还存活，仅在 >3x 的请求时重读。
                val prefs = currentContext.getSharedPreferences("biliroaming", Context.MODE_MULTI_PROCESS)
                if (!prefs.getBoolean("main_func", false) ||
                    target != prefs.getInt("long_press_speed", 300) / 100f || !nativeReady) return
                if (changeLimit(target, false)) param.setObjectExtra(CHANGED, target)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.args[0] != PLAYBACK_RATE) return
                val target = param.getObjectExtra(CHANGED) as? Float ?: return
                if (!changeLimit(target, true)) Log.d("IjkPressRate: 播放器已调整倍速上限")
            }
        })
    }
}
