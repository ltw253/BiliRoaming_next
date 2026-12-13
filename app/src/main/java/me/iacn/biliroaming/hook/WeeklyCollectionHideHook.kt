package me.iacn.biliroaming.hook

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 隐藏视频页「每周必看」合集横幅。 */
class WeeklyCollectionHideHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("remove_video_popups", false)) return
        val guard = ThreadLocal<Boolean>()
        TextView::class.java.hookAfterMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            if (guard.get() == true) return@hookAfterMethod
            val text = (param.args[0] as? CharSequence)?.toString()?.trim() ?: return@hookAfterMethod
            if (!text.contains("每周必看") && text != "收录") return@hookAfterMethod
            val view = param.thisObject as? TextView ?: return@hookAfterMethod
            if (view.visibility == View.GONE) return@hookAfterMethod
            guard.set(true)
            try {
                view.visibility = View.GONE
                view.postDelayed({
                    runCatching { hideBannerContainer(view) }
                }, 400)
                Log.d("WeeklyCollectionHideHook: hidden $text")
            } finally {
                guard.set(false)
            }
        }
        Log.d("WeeklyCollectionHideHook: installed")
    }

    private fun hideBannerContainer(view: View) {
        val screenWidth = view.resources.displayMetrics.widthPixels
        var target: View? = null
        var node: View? = view.parent as? View
        var depth = 0
        while (node != null && depth < 8) {
            if (node.width >= screenWidth * 0.8 && node.height > 0 && node.height < 700) {
                target = node
                break
            }
            node = node.parent as? View
            depth++
        }
        (target ?: (view.parent as? View))?.visibility = View.GONE
    }
}
