package me.iacn.biliroaming.hook

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.utils.*
import java.io.File
import java.lang.reflect.Method

/**
 * IJK 的 setSpeed 消息最终由播放服务进程处理，但播放器既可能运行在 `:ijkservice`
 * （远程播放服务），也可能运行在主进程（本地播放服务，由设备决策开关决定）。
 * 因此两个进程都安装 hook，只在真正收到播放器属性调用时才加载 native 并补丁代码页；
 * 没承载播放器的进程不会触发补丁，也不碰任何原生内存。
 */
internal object IjkPressRate {
    private const val PLAYBACK_RATE = 10003
    private const val MAX_SPEED = 10011
    private const val CHANGED = "biliroaming.press.changed"
    private const val SERVICE_PROCESS = "tv.danmaku.bili:ijkservice"
    private const val UNLOCK_RETRY_INTERVAL_MS = 1000L
    private const val PREFS_NAME = "biliroaming"
    private const val PREFS_XML = "shared_prefs/$PREFS_NAME.xml"
    private const val PLAYER_CLASS = "tv.danmaku.ijk.media.player.services.IjkMediaPlayerClient"

    private val mainFuncRegex = booleanPrefRegex("main_func")
    private val unlockHighFpsRegex = booleanPrefRegex("unlock_high_fps_speed")

    private external fun changeLimit(speed: Float, restore: Boolean): Boolean

    /** 返回补丁命中情况：bit0 = libijkffext 高帧率分支，bit1 = libijkplayer 倍速钳制。 */
    private external fun unlockHighFps(): Int

    private val nativeReady by lazy {
        runCatching { System.loadLibrary("biliroaming") }.onFailure { Log.e(it) }.isSuccess
    }

    @Volatile
    private var installed = false

    @Volatile
    private var highFpsUnlocked = false

    @Volatile
    private var lastUnlockAttemptAt = 0L

    @Volatile
    private var loggedFailure = false

    fun install(loader: ClassLoader, processName: String) {
        if (!is64 || installed) return
        // 主进程与 :ijkservice 都可能承载播放器，其它子进程不处理。
        if (processName != SERVICE_PROCESS && processName.contains(":")) return
        runCatching {
            val player = PLAYER_CLASS.findClassOrNull(loader) ?: return
            val setter = findMethod(player, "setPropertyFloat", Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType)
            val getter = findMethod(player, "getPropertyFloat", Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType)
            val bundleGetter = findMethod(player, "getPropertiesBundle", IntArray::class.java)
            if (setter == null && getter == null && bundleGetter == null) return

            // 播放器读取最大倍速前先完成补丁，避免首次查询仍拿到 2x。
            getter?.hookBeforeMethod { param ->
                runCatching {
                    if (param.args.getOrNull(0) == MAX_SPEED) ensureHighFpsUnlocked()
                }.onFailure { Log.e(it) }
            }
            bundleGetter?.hookBeforeMethod {
                runCatching { ensureHighFpsUnlocked() }.onFailure { Log.e(it) }
            }
            setter?.hookMethod(object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (param.args.getOrNull(0) != PLAYBACK_RATE) return@runCatching
                        // 每次倍速请求时补做一次：播放服务可能早于设置读取就已启动。
                        ensureHighFpsUnlocked()
                        val target = param.args.getOrNull(1) as? Float ?: return@runCatching
                        if (target <= 3f || target > 10f || !nativeReady) return@runCatching
                        val prefs = prefs() ?: return@runCatching
                        if (!prefs.getBoolean("main_func", false) ||
                            target != prefs.getInt("long_press_speed", 300) / 100f) return@runCatching
                        if (changeLimit(target, false)) param.setObjectExtra(CHANGED, target)
                    }.onFailure { Log.e(it) }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val target = param.getObjectExtra(CHANGED) as? Float ?: return@runCatching
                        if (!changeLimit(target, true)) Log.d("IjkPressRate: 播放器已调整倍速上限")
                    }.onFailure { Log.e(it) }
                }
            })
            installed = true
            Log.d("IjkPressRate: hooked ${player.name} in $processName")
        }.onFailure { Log.e(it) }
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg types: Class<*>?): Method? =
        runCatching { clazz.getDeclaredMethod(name, *types) }.getOrNull()

    @Suppress("DEPRECATION")
    private fun prefs(): SharedPreferences? = runCatching {
        currentContext.getSharedPreferences(PREFS_NAME, Context.MODE_MULTI_PROCESS)
    }.getOrNull()

    /**
     * 直接读模块自己的 prefs XML。:ijkservice 进程里 SharedPreferences 可能因进程级缓存
     * 读不到主进程刚写入的新值，这里以磁盘文件为准，读不到再退回 SharedPreferences。
     */
    private fun readFlag(xml: String?, regex: Regex, key: String): Boolean {
        val fromXml = xml?.let { regex.find(it)?.groupValues?.get(1)?.toBoolean() }
        return fromXml ?: (prefs()?.getBoolean(key, false) ?: false)
    }

    private fun prefsFile(): File? {
        val candidates = ArrayList<File>(3)
        runCatching { candidates.add(File(currentContext.applicationInfo.dataDir, PREFS_XML)) }
        candidates.add(File("/data/user/0/tv.danmaku.bili/$PREFS_XML"))
        candidates.add(File("/data/data/tv.danmaku.bili/$PREFS_XML"))
        return candidates.firstOrNull { it.canRead() }
    }

    private fun ensureHighFpsUnlocked() {
        if (highFpsUnlocked || !nativeReady) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastUnlockAttemptAt < UNLOCK_RETRY_INTERVAL_MS) return
        lastUnlockAttemptAt = now
        runCatching {
            val xml = runCatching { prefsFile()?.readText() }.getOrNull()
            if (!readFlag(xml, mainFuncRegex, "main_func") ||
                !readFlag(xml, unlockHighFpsRegex, "unlock_high_fps_speed")) return
            val status = unlockHighFps()
            if (status != 0) {
                highFpsUnlocked = true
                Log.d("IjkPressRate: 已解除高帧率视频倍速上限(status=$status)")
            } else if (!loggedFailure) {
                loggedFailure = true
                Log.d("IjkPressRate: 倍速上限补丁未命中，稍后重试")
            }
        }.onFailure { Log.e(it) }
    }

    private fun booleanPrefRegex(key: String) =
        Regex("""<boolean[^>]*\bname="${Regex.escape(key)}"[^>]*\bvalue="(true|false)"[^>]*/>""")
}
