package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import kotlin.math.roundToInt

class SpeedHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        val remember = sPrefs.getBoolean("remember_playback_speed", false) &&
            packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300
        val defaultPercent = sPrefs.getInt("default_speed", 100)
        if (!remember && (defaultPercent == 100 || defaultPercent !in 10..1000)) return
        val manager = instance.playSpeedManager ?: return
        if (remember) installSelectionListener(manager)
        manager.hookAfterAllConstructors { param ->
            val percent = if (remember) sPrefs.getInt("remembered_speed_percent", defaultPercent)
                else defaultPercent
            if (percent == 100 || percent !in 10..1000) return@hookAfterAllConstructors
            val speed = percent / 100f
            for (field in manager.declaredFields) {
                if (remember && field.name != "a") continue
                val state = param.thisObject.getObjectField(field.name) ?: continue
                if (state.callMethodOrNull("getValue") != 1f) continue
                state.callMethod("setValue", speed)
                Log.d("SpeedHook: 播放器初始化 $percent%")
                if (!remember) Log.toast("已设置 $speed 倍速")
                break
            }
        }
    }

    private fun installSelectionListener(manager: Class<*>) {
        val player = "com.bilibili.ship.theseus.keel.player.b".findClassOrNull(mClassLoader) ?: return
        if (player.declaredFields.none { it.name == "b" && it.type == manager }) return
        val setter = player.declaredMethods.firstOrNull {
            it.name == "s" && it.returnType == Void.TYPE &&
                it.parameterTypes.singleOrNull() == Float::class.javaPrimitiveType
        } ?: return
        // 初始化、清晰度变化和互动视频也会写入常规速度，只记录三个手动选择入口。
        val selectors = setOf(
            "com.bilibili.ship.theseus.united.page.speed.TheseusSpeedFunctionWidget\$a",
            "h1o1", "wft2"
        )
        setter.hookAfterMethod { param ->
            val speed = param.args[0] as? Float ?: return@hookAfterMethod
            if (param.hasThrowable() || speed !in 0.1f..10f) return@hookAfterMethod
            if (Throwable().stackTrace.none { it.className in selectors }) return@hookAfterMethod
            val percent = (speed * 100).roundToInt()
            sPrefs.edit().putInt("remembered_speed_percent", percent).apply()
            Log.d("SpeedHook: 手动选择 $percent%")
        }
    }
}
