package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.sPrefs

/**
 * 解除 9.23.0 高帧率视频的倍速限制（默认关闭，由 XposedInit 保证仅粉版 9230300 启用）。
 *
 * 宿主用 `bde2.c(float)` 判断帧率是否低于 50fps，并据此把 3 倍速标记为不可用。
 * 这里只把「帧率 ≥ 50」这一种情况改判为可用，帧率未知/为 0 时保持宿主原判断；
 * 原生播放器对高帧率视频的 2 倍上限由 [IjkPressRate] 的补丁处理。
 */
class HighFpsSpeedHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("unlock_high_fps_speed", false)) return
        val clazz = "bde2" from mClassLoader ?: return
        val method = clazz.declaredMethods.firstOrNull { m ->
            m.name == "c" && m.returnType == Boolean::class.javaPrimitiveType &&
                m.parameterTypes.singleOrNull() == Float::class.javaPrimitiveType
        } ?: return
        method.hookAfterMethod { param ->
            if (param.hasThrowable()) return@hookAfterMethod
            val fps = param.args.getOrNull(0) as? Float ?: return@hookAfterMethod
            if (fps >= 50f) param.result = true
        }
        Log.d("HighFpsSpeedHook: 已解除高帧率视频 3 倍速限制")
    }
}
