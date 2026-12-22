package me.iacn.biliroaming.utils

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 解除播放器 native 层的倍速上限（默认 3 倍）。
 *
 * 9.8.0 的新旧播放器（libijkplayer.so / libijk.so）都通过 libijkffext.so 导出的
 * `GetAICenterOutput(9, &out, 4, ...)` 读取最大倍速，默认上限为 3.0，导致长按倍速
 * 设置超过 300% 时被 native 层截断。
 *
 * 这里由 native 定位 `GetAICenterOutput` 的 opcode 9 处理入口，直接改写为写入 10.0
 * （设置滑块最大值即 1000%），不依赖版本字符串。
 *
 * 注意：相关库由播放器首次初始化时加载（`:ijkservice` 进程的
 * `IjkMediaPlayerService.loadLibrariesOnce`，或新播放器的 `IJKLibLoader.ensureLoaded`），
 * 启动时可能尚未加载，native 返回 0 表示未加载，此时启动后台线程轮询等待；定位失败也会
 * 以较慢间隔持续重试。
 */
object NativePlayRateHook {
    private const val MAX_PLAY_RATE = 10f
    private const val SUCCESS = 1
    private const val FAILED = -1

    private val installed = AtomicBoolean(false)

    @Volatile
    private var watching = false

    @Volatile
    private var jniErrorLogged = false

    // hookinfo 命中缓存时 BiliBiliPackage.initHookInfo 不会执行，主进程从未 loadLibrary，
    // 直接调 native 方法会抛 UnsatisfiedLinkError，这里自行确保模块 native 库已加载。
    private val libraryReady: Boolean by lazy {
        runCatching { System.loadLibrary("biliroaming") }
            .onFailure { Log.e(it) }
            .isSuccess
    }

    /** 返回 1 成功；0 库尚未加载；-1 定位或写入失败。 */
    external fun hookMaxPlayRate(rate: Float): Int

    private fun invokeHook(rate: Float): Int {
        if (!libraryReady) return FAILED
        return try {
            hookMaxPlayRate(rate)
        } catch (t: Throwable) {
            if (!jniErrorLogged) {
                jniErrorLogged = true
                Log.e(t)
            }
            FAILED
        }
    }

    /** 立即尝试安装；未成功时启动后台线程等待播放器库加载并重试。 */
    fun ensureHooked() {
        if (installed.get()) return
        if (!libraryReady) return
        when (invokeHook(MAX_PLAY_RATE)) {
            SUCCESS -> markInstalled()
            else -> startWatcher()
        }
    }

    private fun markInstalled() {
        if (installed.compareAndSet(false, true)) {
            Log.d("NativePlayRateHook: player max play rate -> ${MAX_PLAY_RATE}x")
        }
    }

    @Synchronized
    private fun startWatcher() {
        if (watching || installed.get()) return
        watching = true
        Thread({
            var failures = 0
            while (!installed.get()) {
                when (invokeHook(MAX_PLAY_RATE)) {
                    SUCCESS -> {
                        markInstalled()
                        break
                    }
                    FAILED -> {
                        failures++
                        if (failures == 1 || failures % 10 == 0) {
                            Log.d("NativePlayRateHook: patch not ready yet (failures=$failures)")
                        }
                    }
                    else -> failures = 0
                }
                try {
                    Thread.sleep(if (failures > 0) 1000L else 200L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "BiliRoaming-PlayRateHook").apply {
            isDaemon = true
            start()
        }
    }
}
