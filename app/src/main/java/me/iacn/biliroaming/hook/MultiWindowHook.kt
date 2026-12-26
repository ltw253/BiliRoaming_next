package me.iacn.biliroaming.hook

import android.app.Activity
import android.os.Build
import de.robv.android.xposed.XposedBridge
import me.iacn.biliroaming.utils.*

class MultiWindowHook(mClassLoader: ClassLoader) : BaseHook(mClassLoader) {
    override fun startHook() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val mode = Activity::class.java.getDeclaredMethod("isInMultiWindowMode")
        val fake = sPrefs.getBoolean("fake_non_multiwindow", false)
        if (sPrefs.getBoolean("block_back", false)) {
            val pages = listOf(
                "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity",
                "com.bilibili.video.videodetail.VideoDetailsActivity"
            ).mapNotNull { it.findClassOrNull(mClassLoader) }
            // 两个播放页可能共用父类实现。只拦截当前播放页，保留其他页面的返回。
            pages.mapNotNull { runCatching { it.getMethod("onBackPressed") }.getOrNull() }
                .distinct().forEach { method ->
                    method.hookBeforeMethod { param ->
                        val page = param.thisObject as? Activity ?: return@hookBeforeMethod
                        if (pages.none { it.isInstance(page) } || page.isInPictureInPictureMode)
                            return@hookBeforeMethod
                        val split = if (fake) {
                            XposedBridge.invokeOriginalMethod(mode, page, emptyArray()) == true
                        } else page.isInMultiWindowMode
                        if (split) param.result = null
                    }
                }
        }
        if (!fake) return
        mode.replaceMethod { false }
        Activity::class.java.hookBeforeAllMethods("onMultiWindowModeChanged") { param ->
            param.args[0] = false
        }
    }
}
