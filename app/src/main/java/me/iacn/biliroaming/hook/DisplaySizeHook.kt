package me.iacn.biliroaming.hook

import android.content.res.Configuration
import android.content.res.Resources
import android.util.DisplayMetrics
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.sPrefs
import java.util.WeakHashMap

/**
 * 显示大小：按比例缩放宿主 Resources 的密度，实现整体界面放大/缩小。
 * 只改 DisplayMetrics，不改 Configuration，避免影响 B 站自身的布局计算。
 */
class DisplaySizeHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        val value = sPrefs.getString("display_size", "1.0") ?: "1.0"
        if (value == "system") return
        val scale = value.toFloatOrNull() ?: return
        if (scale == 1f || scale <= 0f) return

        val base = WeakHashMap<Resources, DisplayMetrics>()

        Resources::class.java.hookAfterMethod("getDisplayMetrics") { param ->
            val res = param.thisObject as? Resources ?: return@hookAfterMethod
            val metrics = param.result as? DisplayMetrics ?: return@hookAfterMethod
            val original = base.getOrPut(res) { DisplayMetrics().also { it.setTo(metrics) } }
            metrics.density = original.density * scale
            metrics.scaledDensity = original.scaledDensity * scale
            metrics.densityDpi = (original.densityDpi * scale).toInt()
        }
        Resources::class.java.hookAfterMethod(
            "updateConfiguration", Configuration::class.java, DisplayMetrics::class.java
        ) { param ->
            (param.thisObject as? Resources)?.let { base.remove(it) }
        }
        Log.d("DisplaySizeHook: installed, scale=$scale")
    }
}
