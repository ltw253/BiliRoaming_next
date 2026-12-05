package me.iacn.biliroaming.utils

/**
 * Java Canvas 绘制文本的捕获缓存（带绘制坐标）。
 *
 * 动态详情页（kntr Compose）正文/评论由原生渲染，Java 层拿不到文本；
 * 但部分文本（视频卡标题、部分评论）会走 `android.graphics.Canvas.drawText`。
 * 这里记录文本与绘制坐标，长按时用坐标找"离手指最近的那段文字"，
 * 用于区分"评论"和"整篇正文"。
 */
object CanvasTextCapture {
    data class Entry(val text: String, val x: Float, val y: Float, val at: Long, val gen: Int)

    private val entries = java.util.Collections.synchronizedList(ArrayList<Entry>())

    fun store(value: String?, x: Float, y: Float) {
        val text = value?.trim().orEmpty()
        if (text.length < 6) return
        if (text.none { it.code > 0x2E80 }) return
        val now = System.currentTimeMillis()
        synchronized(entries) {
            if (entries.any { it.text == text && it.x == x && it.y == y && now - it.at < 3_000L }) {
                return
            }
            entries.add(Entry(text, x, y, now, DynamicTextCapture.generation))
            while (entries.size > 80) entries.removeAt(0)
        }
    }

    fun fresh(maxAgeMs: Long = 120_000L): List<String> {
        val now = System.currentTimeMillis()
        return synchronized(entries) {
            entries.filter { it.gen == DynamicTextCapture.generation && now - it.at <= maxAgeMs }
                .map { it.text }
                .distinct()
                .sortedByDescending { it.length }
        }
    }

    /**
     * 找离长按点最近的一段绘制文本。
     * drawText 的 (x, y) 是文本起点与基线坐标；对全屏 Compose 画布可近似当作屏幕坐标。
     */
    fun nearestText(
        touchX: Float,
        touchY: Float,
        maxDy: Float = 160f,
        maxDx: Float = 240f,
        maxAgeMs: Long = 30_000L
    ): String? {
        val now = System.currentTimeMillis()
        var best: Entry? = null
        var bestScore = Float.MAX_VALUE
        synchronized(entries) {
            for (entry in entries) {
                if (entry.gen != DynamicTextCapture.generation) continue
                if (now - entry.at > maxAgeMs) continue
                val dx = entry.x - touchX
                val dy = entry.y - touchY
                if (Math.abs(dy) > maxDy) continue
                // 文本从 (x,y) 向右延伸；允许手指在起点右侧一定范围内
                if (dx < -maxDx || dx > maxDx * 4) continue
                val score = Math.abs(dy) + Math.abs(dx.coerceAtLeast(0f)) * 0.2f
                if (score < bestScore) {
                    bestScore = score
                    best = entry
                }
            }
        }
        return best?.text
    }

    fun clear() {
        entries.clear()
    }
}
