package me.iacn.biliroaming.hook

import android.view.View
import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 图片不显示大专属图标：隐藏评论图片上的「大/专属」角标。 */
class UnlockGifHook(cl: ClassLoader) : BaseHook(cl) {
    private val badgeTexts = setOf("大专属", "大 专属", "专属")

    override fun startHook() {
        if (!sPrefs.getBoolean("unlock_gif", false)) return
        val guard = ThreadLocal<Boolean>()
        TextView::class.java.hookAfterMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            if (guard.get() == true) return@hookAfterMethod
            val text = (param.args[0] as? CharSequence)?.toString()?.trim() ?: return@hookAfterMethod
            if (text !in badgeTexts) return@hookAfterMethod
            val view = param.thisObject as? TextView ?: return@hookAfterMethod
            if (view.visibility == View.GONE) return@hookAfterMethod
            guard.set(true)
            try {
                view.visibility = View.GONE
            } finally {
                guard.set(false)
            }
        }
        View::class.java.hookAfterMethod(
            "setContentDescription", CharSequence::class.java
        ) { param ->
            val text = (param.args[0] as? CharSequence)?.toString().orEmpty()
            if (text.contains("专属") || text.contains("大会员")) {
                (param.thisObject as? View)?.visibility = View.GONE
            }
        }
        Log.d("UnlockGifHook: installed")
    }
}
