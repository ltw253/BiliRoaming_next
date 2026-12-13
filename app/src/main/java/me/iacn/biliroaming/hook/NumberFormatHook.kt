package me.iacn.biliroaming.hook

import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 数字格式化：把「1.2万」「3.4亿」等中文单位换算成完整数字。 */
class NumberFormatHook(cl: ClassLoader) : BaseHook(cl) {
    private val wan = Regex("(\\d+(?:\\.\\d+)?)\\s*万")
    private val yi = Regex("(\\d+(?:\\.\\d+)?)\\s*亿")

    override fun startHook() {
        if (!sPrefs.getBoolean("number_format", false)) return
        val threadLocal = ThreadLocal<Boolean>()
        TextView::class.java.hookAfterMethod(
            "setText", CharSequence::class.java, TextView.BufferType::class.java
        ) { param ->
            if (threadLocal.get() == true) return@hookAfterMethod
            val text = param.args[0] as? CharSequence ?: return@hookAfterMethod
            val s = text.toString()
            if (!s.contains('万') && !s.contains('亿')) return@hookAfterMethod
            val replaced = replace(s)
            if (replaced == s) return@hookAfterMethod
            threadLocal.set(true)
            try {
                (param.thisObject as TextView).text = replaced
            } finally {
                threadLocal.set(false)
            }
        }
        Log.d("NumberFormatHook: installed")
    }

    private fun replace(text: String): String {
        var s = text
        yi.findAll(s).toList().asReversed().forEach { m ->
            val v = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            s = s.replaceRange(m.range, (v * 100000000).toLong().toString())
        }
        wan.findAll(s).toList().asReversed().forEach { m ->
            val v = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            s = s.replaceRange(m.range, (v * 10000).toLong().toString())
        }
        return s
    }
}
