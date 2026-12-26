package me.iacn.biliroaming.hook

import android.view.View
import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 视频详情页文字控件隐藏：充电按钮等。 */
class VideoDetailTextHideHook(cl: ClassLoader) : BaseHook(cl) {
    private val removeElec = sPrefs.getBoolean("remove_elec_button", false)

    override fun startHook() {
        if (!removeElec) return
        CurrentActivity.install()
        val guard = ThreadLocal<Boolean>()
        TextView::class.java.hookAfterMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            if (guard.get() == true || (param.args[0] as? CharSequence)?.length != 2) return@hookAfterMethod
            val text = (param.args[0] as? CharSequence)?.toString()?.trim() ?: return@hookAfterMethod
            if (text != "充电" || CurrentActivity.activity?.javaClass?.name?.contains("Detail") != true) return@hookAfterMethod
            val view = param.thisObject as? TextView ?: return@hookAfterMethod
            if (view.visibility == View.GONE) return@hookAfterMethod
            guard.set(true)
            try {
                view.visibility = View.GONE
            } finally {
                guard.set(false)
            }
        }
        View::class.java.hookBeforeMethod("setVisibility", Int::class.javaPrimitiveType) { param ->
            if ((param.args[0] as Int) == View.VISIBLE) {
                val tv = param.thisObject as? TextView ?: return@hookBeforeMethod
                if (tv.text == "充电" && CurrentActivity.activity?.javaClass?.name?.contains("Detail") == true) param.args[0] = View.GONE
            }
        }
        android.app.Activity::class.java.hookAfterMethod("onResume") { param ->
            val activity = param.thisObject as? android.app.Activity ?: return@hookAfterMethod
            if (!activity.javaClass.name.contains("Detail", true)) return@hookAfterMethod
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            listOf(800L, 2000L, 5000L).forEach { delay ->
                handler.postDelayed({
                    runCatching { hideElecViews(activity) }
                }, delay)
            }
        }
        Log.d("VideoDetailTextHideHook: installed, removeElec=$removeElec")
    }

    private fun hideElecViews(activity: android.app.Activity) {
        if (activity.isDestroyed || activity.isFinishing) return
        val root = activity.window?.decorView ?: return
        fun walk(view: android.view.View) {
            if (view is TextView && view.text?.toString()?.trim() == "充电") {
                view.visibility = View.GONE
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
    }
}
