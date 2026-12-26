package me.iacn.biliroaming.hook

import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Method

/** 粉版 9230300。只调整音质选择及用户偏好，不修改返回的音轨和播放权限。 */
class LosslessAudioHook(loader: ClassLoader) : BaseHook(loader) {
    private val remember = sPrefs.getBoolean("remember_lossless_setting", false)
    private val prefer = sPrefs.getBoolean("prefer_lossless", false)
    private val choosing = ThreadLocal<Boolean>()

    override fun startHook() {
        if (!remember && !prefer) return
        if (remember) {
            runCatching {
                val cloud = "com.bilibili.lib.media.util.PlayerCloudSetting"
                val type = mClassLoader.loadClass("$cloud\$Setting")
                val hires = type.getField("HiRes").get(null) ?: return@runCatching
                restore(mClassLoader.loadClass(cloud).getDeclaredMethod("b", type), hires)
            }.onFailure { Log.e(it) }
            runCatching {
                val type = mClassLoader.loadClass("com.bapis.bilibili.app.playurl.v1.KConfType")
                val hires = mClassLoader.loadClass("${type.name}\$LOSSLESS").getField("INSTANCE").get(null)
                    ?: return@runCatching
                restore(mClassLoader.loadClass("ze22").getDeclaredMethod("b", type), hires)
                val service = mClassLoader.loadClass("$AUDIO.AudioEnhancementService")
                duringSelection(service.getDeclaredMethod("n", mClassLoader.loadClass("ur12")))
                save(service, "p")
            }.onFailure { Log.e(it) }
        }
        for ((name, setter) in listOf("iya" to "r", "jya" to "u")) {
            val service = runCatching { mClassLoader.loadClass(name) }.onFailure { Log.e(it) }
                .getOrNull() ?: continue
            if (prefer) runCatching { legacy(service) }.onFailure { Log.e(it) }
            if (remember) runCatching {
                duringSelection(service.getDeclaredMethod("l", Int::class.javaPrimitiveType))
                save(service, setter)
            }.onFailure { Log.e(it) }
        }
        if (prefer) runCatching { theseus2() }.onFailure { Log.e(it) }
    }

    // 仅手动开关会走这三个写入方法。自动播放、云端配置刷新、无音轨均不覆盖偏好。
    private fun save(service: Class<*>, name: String) {
        service.getDeclaredMethod(name, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .hookAfterMethod { param ->
                if (param.hasThrowable() || param.args[0] != HIRES) return@hookAfterMethod
                val enabled = param.args[1] as Boolean
                sPrefs.edit().putBoolean(LOCAL, enabled).apply()
                Log.d("LosslessAudio: saved=$enabled")
            }
    }

    // 只在播放器判断是否自动开启时读取本地值，避免影响宿主写回云设置时的判等。
    private fun duringSelection(method: Method) {
        method.hookMethod(object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra(PREVIOUS, choosing.get())
                choosing.set(true)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.getObjectExtra(PREVIOUS) == true) choosing.set(true) else choosing.remove()
            }
        })
    }

    private fun restore(read: Method, hires: Any) {
        read.hookAfterMethod { param ->
            if (param.hasThrowable() || param.args[0] !== hires || choosing.get() != true ||
                !sPrefs.contains(LOCAL)) return@hookAfterMethod
            val local = sPrefs.getBoolean(LOCAL, false)
            if (param.result != local) {
                param.result = local
                Log.dThrottled("hires-$local", "LosslessAudio: restored=$local")
            }
        }
    }

    private fun firstId(resource: Any?): Int? {
        val list = resource?.getObjectFieldOrNull("c") as? List<*> ?: return null
        return list.firstOrNull()?.getIntFieldOrNull("b")
    }

    private fun legacy(service: Class<*>) {
        val media = mClassLoader.loadClass("com.bilibili.lib.media.resource.MediaResource")
        val select = service.getDeclaredMethod("a", media)
        val update = service.getDeclaredMethod("onUpdated", media)
        // 两个入口都先用 f(type) 检查 Dolby，然后才回退到 Hi-Res。
        // 仅让这一次分支转向 Hi-Res，不修改共享 MediaResource 或后续的音轨检查。
        val pending = ThreadLocal<Int>()
        service.getDeclaredMethod("f", Int::class.javaPrimitiveType).hookBeforeMethod { param ->
            val type = pending.get() ?: return@hookBeforeMethod
            pending.remove()
            if (param.args[0] == type) {
                param.result = false
                Log.dThrottled("prefer-hires", "LosslessAudio: ${service.name} prefer Hi-Res")
            }
        }
        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra(PREVIOUS, pending.get())
                pending.remove()
                val source = param.args[0] ?: return
                val dolby = source.getObjectFieldOrNull("dolbyResource") ?: return
                val type = dolby.getIntFieldOrNull("b")
                if ((type != 1 && type != 2) || !isDolby(firstId(dolby))) return
                val hires = source.callMethodOrNull("getHiResResource") ?: return
                if (hires.getIntFieldOrNull("b") != HIRES || firstId(hires) != HIRES_ID) return
                // getIjkAudioStreams 只会追加缺失的 Dolby，Hi-Res 必须已在 DASH 列表中。
                val dash = source.callMethodOrNull("getDashResource")?.getObjectFieldOrNull("c") as? List<*>
                if (dash?.any { it?.getIntFieldOrNull("b") == HIRES_ID } == true) pending.set(type)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val previous = param.getObjectExtra(PREVIOUS) as? Int
                if (previous == null) pending.remove() else pending.set(previous)
            }
        }
        select.hookMethod(callback)
        update.hookMethod(callback)
    }

    private fun theseus2() {
        val utils = mClassLoader.loadClass("$AUDIO.e")
        val data = mClassLoader.loadClass("vr12")
        // a() 是宿主对已下发音轨与实际可播放列表的交集，排除仅有入口的占位项。
        val available = utils.getDeclaredMethod("a", data)
        utils.getDeclaredMethod("c", data, Boolean::class.javaPrimitiveType).hookAfterMethod { param ->
            if (param.hasThrowable()) return@hookAfterMethod
            val source = param.args[0] ?: return@hookAfterMethod
            val original = (param.result as? List<*>)?.singleOrNull() ?: return@hookAfterMethod
            if (original != 1 && original != 2) return@hookAfterMethod
            val tracks = available.invoke(null, source) as? List<*> ?: return@hookAfterMethod
            val ids = tracks.mapNotNull { it?.getIntFieldOrNull("b") }
            if (ids.any(::isDolby) && HIRES_ID in ids) param.result = listOf(HIRES)
        }
    }

    private fun isDolby(id: Int?) = id == 30250 || id == 30255

    private companion object {
        const val AUDIO = "com.bilibili.playerbizcommon3.service.audio"
        const val HIRES = 3
        const val HIRES_ID = 30251
        const val PREVIOUS = "biliroaming.lossless.previous"
        const val LOCAL = "remembered_hires_enabled"
    }
}
