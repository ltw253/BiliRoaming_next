package me.iacn.biliroaming.hook

import android.view.View
import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 只匹配关注操作控件，保留个人页统计、导航标签和正文。 */
class BlockFollowButtonHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("block_follow_button", false) &&
            !sPrefs.getBoolean("follow_button", false)) return

        CurrentActivity.install()
        val follow = getResId("follow", "id")
        val buttons = listOf("btn_follow", "follow_button", "btn_attention", "follow_btn")
            .map { getResId(it, "id") }.filter { it > 0 }.toSet()
        fun isButton(view: View): Boolean {
            if (view.id in buttons) return true
            if (follow > 0 && view.id == follow &&
                CurrentActivity.activity?.javaClass?.name?.contains("Detail") == true) return true
            return view is TextView && view.javaClass.simpleName.contains("FollowButton")
        }

        View::class.java.hookAfterMethod("onAttachedToWindow") { param ->
            val view = param.thisObject as View
            if (view.visibility != View.GONE && isButton(view)) view.visibility = View.GONE
        }
        View::class.java.hookBeforeMethod("setVisibility", Int::class.javaPrimitiveType) { param ->
            if (param.args[0] == View.VISIBLE && isButton(param.thisObject as View)) {
                param.args[0] = View.GONE
            }
        }
    }
}
