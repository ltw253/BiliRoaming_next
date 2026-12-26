package me.iacn.biliroaming.hook

import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 数字格式化：把「1.2万」「3.4亿」等中文单位换算成完整数字。 */
class NumberFormatHook(cl: ClassLoader) : BaseHook(cl) {
    private val wan = Regex("(\\d+(?:\\.\\d+)?)\\s*万")
    private val yi = Regex("(\\d+(?:\\.\\d+)?)\\s*亿")

    override fun startHook() {
        if (!sPrefs.getBoolean("number_format", false)) return
        // 仅处理个人统计数字。首页封面按原始短文本分配宽度，展开后会挤掉相邻计数。
        val counters = listOf("following_count", "attention_count", "fans_count", "dynamic_count",
            "likes_count", "like_count").map { getId(it) }.filter { it > 0 }.toSet()
        val amount = getId("amount_layout")
        TextView::class.java.hookBeforeMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            val view = param.thisObject as TextView
            if (view.id !in counters) return@hookBeforeMethod
            val text = param.args[0] as? CharSequence ?: return@hookBeforeMethod
            if (text is android.text.Spanned || ('万' !in text && '亿' !in text)) return@hookBeforeMethod
            val s = text.toString()
            if (!wan.matches(s) && !yi.matches(s)) return@hookBeforeMethod
            var parent = view.parent
            while (parent is android.view.View) {
                if ((amount > 0 && parent.id == amount) || parent.javaClass.name.startsWith("com.bilibili.app.authorspace.")) {
                    param.args[0] = replace(s)
                    return@hookBeforeMethod
                }
                parent = parent.parent
            }
        }
        Log.d("NumberFormatHook: installed")
    }

    private fun replace(text: String): String {
        val digits = if (text.endsWith('亿')) 8 else 4
        return text.dropLast(1).trim().toBigDecimalOrNull()
            ?.movePointRight(digits)?.toBigInteger()?.toString() ?: text
    }
}
