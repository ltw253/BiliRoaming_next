package me.iacn.biliroaming.hook

import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 文本折叠控制：对 Expandable 文本控件不限制最大行数，避免评论/简介被折叠。 */
class TextFoldHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("text_fold", false)) return
        fun expandable(view: TextView): Boolean {
            val cls = view.javaClass
            return cls.simpleName.contains("ExpandableTextView") ||
                (cls.simpleName.contains("RichTextView") &&
                    listOf("comment", "reply", "dynamic", "detail").any { cls.name.contains(it, true) })
        }
        TextView::class.java.hookBeforeMethod("setMaxLines", Int::class.javaPrimitiveType) { param ->
            val view = param.thisObject as? TextView ?: return@hookBeforeMethod
            if (expandable(view)) {
                val maxLines = param.args[0] as Int
                if (maxLines in 2..10) {
                    param.args[0] = Int.MAX_VALUE
                }
            }
        }
        TextView::class.java.hookBeforeMethod("setEllipsize", android.text.TextUtils.TruncateAt::class.java) { param ->
            val view = param.thisObject as? TextView ?: return@hookBeforeMethod
            if (expandable(view)) {
                param.args[0] = null
            }
        }
        Log.d("TextFoldHook: installed")
    }
}
