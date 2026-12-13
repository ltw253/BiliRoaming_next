package me.iacn.biliroaming.hook

import android.app.Activity
import me.iacn.biliroaming.utils.*

/** 关闭 ColorOS 转场动画：拦截 overridePendingTransition 并置空。 */
class DisableColorOsTransitionsHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("disable_coloros_transitions", false)) return
        Activity::class.java.hookBeforeMethod(
            "overridePendingTransition", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ) { param ->
            param.args[0] = 0
            param.args[1] = 0
        }
        Log.d("DisableColorOsTransitionsHook: installed")
    }
}
