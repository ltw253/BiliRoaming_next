package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 关闭缩略图 AVIF 协商，已有缓存和原生 AVIF 图片仍能解码。 */
class ImageFormatHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("disable_avif", false)) return
        val config = "com.bilibili.lib.image2.BiliImageGlobalConfigHolder"
            .findClassOrNull(mClassLoader) ?: return
        val flag = Boolean::class.javaPrimitiveType
        config.declaredMethods.forEach { method ->
            when {
                method.name == "getEnableAvif" && method.parameterTypes.isEmpty() &&
                    method.returnType == flag -> method.replaceMethod { false }
                method.name == "setEnableAvif" && method.parameterTypes.singleOrNull() == flag ->
                    method.hookBeforeMethod { param ->
                        param.args[0] = false
                        Log.dThrottled("disableAvif", "ImageFormatHook: 已关闭 AVIF 请求")
                    }
            }
        }
    }
}
