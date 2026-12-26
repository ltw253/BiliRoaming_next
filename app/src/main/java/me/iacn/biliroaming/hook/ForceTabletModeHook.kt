package me.iacn.biliroaming.hook

import android.content.res.Configuration
import android.content.res.Resources
import me.iacn.biliroaming.utils.*

/** 强制平板模式：把 smallestScreenWidthDp/screenWidthDp 提升到 600，触发宿主平板布局。 */
class ForceTabletModeHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("force_tablet_mode", false)) return
        "com.bilibili.droid.PhoneUtils".from(mClassLoader)?.let { cls ->
            cls.declaredMethods.filter {
                (it.name == "isPad" || it.name == "isPhone") &&
                    it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.contentEquals(arrayOf(android.content.Context::class.java))
            }.forEach { method ->
                method.hookAfterMethod { it.result = method.name == "isPad" }
            }
        }
        Resources::class.java.hookAfterMethod("getConfiguration") { param ->
            val config = param.result as? Configuration ?: return@hookAfterMethod
            if (param.thisObject === Resources.getSystem() ||
                (config.smallestScreenWidthDp >= 600 && config.screenWidthDp >= 600)) return@hookAfterMethod
            param.result = Configuration(config).apply {
                smallestScreenWidthDp = maxOf(600, smallestScreenWidthDp)
                screenWidthDp = maxOf(600, screenWidthDp)
            }
        }
        Log.d("ForceTabletModeHook: installed")
    }
}
