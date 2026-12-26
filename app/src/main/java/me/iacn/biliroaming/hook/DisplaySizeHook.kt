package me.iacn.biliroaming.hook

import android.content.res.Resources
import android.util.DisplayMetrics
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.sPrefs

/**
 * 显示大小：按比例缩放宿主 Resources 的密度，实现整体界面放大/缩小。
 * 只改 DisplayMetrics，不改 Configuration，避免影响 B 站自身的布局计算。
 */
class DisplaySizeHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        val value = sPrefs.getString("display_size", "1.0") ?: "1.0"
        if (value == "system") return
        val scale = value.toFloatOrNull() ?: return
        if (scale == 1f || !scale.isFinite() || scale <= 0f) return

        Resources::class.java.hookAfterMethod("getDisplayMetrics") { param ->
            if (param.thisObject === Resources.getSystem()) return@hookAfterMethod
            val original = param.result as? DisplayMetrics ?: return@hookAfterMethod
            param.result = DisplayMetrics().apply {
                setTo(original)
                density *= scale
                scaledDensity *= scale
                densityDpi = (densityDpi * scale).toInt().coerceAtLeast(1)
            }
        }
        Log.d("DisplaySizeHook: installed, scale=$scale")
    }
}
