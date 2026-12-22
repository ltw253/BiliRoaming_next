package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.NativePlayRateHook
import me.iacn.biliroaming.utils.hookAfterAllConstructors
import me.iacn.biliroaming.utils.hookAfterAllMethods
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.sPrefs


class LongPressSpeed(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        // 播放器 native 层默认把倍速上限锁在 3 倍，这里始终安装 native hook，
        // 保证设置从 300 动态改到 >300 时无需重启客户端也能生效；
        // 设置仍为 300 时下方 Java hook 不改写原逻辑。
        installNativePlayRateHook()

        // 每次长按都会新建该 lambda，动态读取当前设置（无需重启客户端）
        runCatching {
            instance.tripleSpeedServiceClass?.hookAfterAllConstructors {
                val speed = sPrefs.getInt("long_press_speed", 300) / 100f
                if (speed != 3f) {
                    it.thisObject::class.java.getDeclaredField("\$speed").apply {
                        isAccessible = true
                        set(it.thisObject, speed)
                    }
                }
            }
        }.onFailure { Log.e(it) }
    }

    private fun triggerNativeHook() {
        runCatching { NativePlayRateHook.ensureHooked() }.onFailure { Log.e(it) }
    }

    private fun installNativePlayRateHook() {
        triggerNativeHook()
        // 播放器首次加载 libijk.so / libijkffext.so 后立刻打补丁，
        // 避免轮询间隔内播放器已按旧上限读取过最大倍速
        runCatching {
            ("com.bilibili.ijk.utils.IJKLibLoader" from mClassLoader)?.hookAfterMethod("ensureLoaded") {
                triggerNativeHook()
            }
        }.onFailure { Log.d("LongPressSpeed: hook IJKLibLoader failed: ${it.message}") }
        // 旧版 IJK 播放器（libijkplayer.so + libijkffext.so）加载完成后立即打补丁
        runCatching {
            ("tv.danmaku.ijk.media.player.services.IjkMediaPlayerService" from mClassLoader)
                ?.hookAfterMethod("loadLibrariesOnce", android.os.Bundle::class.java) {
                    triggerNativeHook()
                }
        }.onFailure { Log.d("LongPressSpeed: hook loadLibrariesOnce failed: ${it.message}") }
        // 长按倍速 >300% 时强制旧版 IJK 播放器在主进程内运行本地服务：
        // 默认会绑定到独立 :ijkservice 进程，若该进程未被注入模块，native 补丁无法生效；
        // 切到本地服务后播放器库加载在主进程，确保上面的 native hook 可以打上。
        runCatching {
            val resolver = ("tv.danmaku.ijk.media.player.services.IjkMediaPlayerServiceResolver"
                from mClassLoader) ?: return@runCatching
            resolver.hookAfterAllMethods("disableIjkServiceProcess", hooker = { param ->
                if (sPrefs.getInt("long_press_speed", 300) > 300) {
                    param.result = true
                }
            })
            val localService = ("tv.danmaku.ijk.media.player.services.IjkMediaPlayerService"
                from mClassLoader)
            if (localService != null) {
                resolver.hookAfterAllMethods("getServiceClass", hooker = { param ->
                    if (sPrefs.getInt("long_press_speed", 300) > 300) {
                        param.result = localService
                    }
                })
            }
        }.onFailure { Log.d("LongPressSpeed: hook IjkMediaPlayerServiceResolver failed: ${it.message}") }
    }
}
