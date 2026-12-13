package me.iacn.biliroaming.hook

import android.content.res.Configuration
import android.content.res.Resources
import me.iacn.biliroaming.utils.*

/** 强制平板模式：把 smallestScreenWidthDp/screenWidthDp 提升到 600，触发宿主平板布局。 */
class ForceTabletModeHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("force_tablet_mode", false)) return
        "com.bilibili.droid.PhoneUtils".from(mClassLoader)?.let { cls ->
            cls.hookAfterMethod("isPad", android.content.Context::class.java) { param ->
                param.result = true
            }
            cls.hookAfterMethod("isPhone", android.content.Context::class.java) { param ->
                param.result = false
            }
            Log.d("ForceTabletModeHook: PhoneUtils.isPad -> true")
        }
        Resources::class.java.hookAfterMethod("getConfiguration") { param ->
            val config = param.result as? Configuration ?: return@hookAfterMethod
            if (config.smallestScreenWidthDp < 600) config.smallestScreenWidthDp = 600
            if (config.screenWidthDp < 600) config.screenWidthDp = 600
        }
        Log.d("ForceTabletModeHook: installed")
    }
}
