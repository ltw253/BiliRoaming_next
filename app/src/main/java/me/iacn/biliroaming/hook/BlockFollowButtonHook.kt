package me.iacn.biliroaming.hook

import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 屏蔽关注按钮：隐藏文本为「关注 / + 关注 / 已关注」的控件。 */
class BlockFollowButtonHook(cl: ClassLoader) : BaseHook(cl) {
    private val followTexts = setOf("关注", "+ 关注", "＋关注", "已关注")

    override fun startHook() {
        if (!sPrefs.getBoolean("block_follow_button", false) &&
            !sPrefs.getBoolean("follow_button", false)
        ) return
        val guard = ThreadLocal<Boolean>()
        TextView::class.java.hookAfterMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            if (guard.get() == true) return@hookAfterMethod
            val text = (param.args[0] as? CharSequence)?.toString()?.trim() ?: return@hookAfterMethod
            if (text !in followTexts) return@hookAfterMethod
            val view = param.thisObject as? TextView ?: return@hookAfterMethod
            if (view.visibility == android.view.View.GONE) return@hookAfterMethod
            guard.set(true)
            try {
                view.visibility = android.view.View.GONE
            } finally {
                guard.set(false)
            }
        }
        Log.d("BlockFollowButtonHook: installed")
    }
}
