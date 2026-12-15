package me.iacn.biliroaming.utils

/**
 * Compose 渲染文本的临时捕获。
 *
 * 9.8.0 的动态详情页把正文/评论内容从语义树里清掉了（长按拿不到），
 * 但所有 Compose 文本最终都会构造 `androidx.compose.ui.text.AnnotatedString`。
 * 这里在构造时捕获较长文本，长按时作为候选内容让用户选择复制。
 */
object ComposeTextCapture {
    private data class Entry(val text: String, val at: Long, val gen: Int)

    private val entries = java.util.Collections.synchronizedList(ArrayList<Entry>())

    fun store(value: String?) {
        val text = value?.trim().orEmpty()
        if (text.length < 8) return
        val now = System.currentTimeMillis()
        synchronized(entries) {
            if (entries.any { it.text == text && now - it.at < 10_000L }) return
            entries.add(Entry(text, now, DynamicTextCapture.generation))
            while (entries.size > 30) entries.removeAt(0)
        }
    }

    /** 最近渲染过的文本，按长度降序（正文通常最长）。 */
    fun fresh(maxAgeMs: Long = 120_000L): List<String> {
        val now = System.currentTimeMillis()
        return synchronized(entries) {
            entries.filter { it.gen == DynamicTextCapture.generation && now - it.at <= maxAgeMs }
                .map { it.text }
                .distinct()
                .sortedByDescending { it.length }
        }
    }

    fun clear() {
        entries.clear()
    }
}
