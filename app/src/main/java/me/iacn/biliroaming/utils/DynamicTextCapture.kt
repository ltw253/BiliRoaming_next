package me.iacn.biliroaming.utils

/**
 * 动态页页面会话与路由记录。
 *
 * 动态正文已改为直接识别 B 站自身“全文复制”写入剪贴板的文本，
 * 这里只保留页面级信息：
 *  - [route]：区分动态页（bilibili://opus/...）与评论详情页（bilibili://comment/...）；
 *  - [generation]：页面代次，供 Compose 文本捕获按页隔离；
 *  - pageIds：Intent 里的页面 ID，路由缺失时兜底解析 opus id（用于预抓评论）。
 */
object DynamicTextCapture {
    /** 当前页面路由（blrouter.pureurl）。 */
    @Volatile
    var route: String? = null
        private set

    /** 页面会话代号：切页/回前台时自增，读取捕获时只认当前代号，避免串页。 */
    @Volatile
    var generation: Int = 0
        private set

    /** 当前页面 Intent 里的 ID（动态 id / opus id 等）。 */
    private val pageIds = java.util.Collections.synchronizedList(ArrayList<String>())

    private val LONG_ID_REGEX = Regex("(\\d{10,})")

    /**
     * 开始新的页面会话：递增代号并清空旧页面的文本捕获。
     * @param clearIds 是否同时清空路由与页面 ID（onCreate/onNewIntent 为 true，onResume 为 false）
     */
    fun newPageSession(clearIds: Boolean = true) {
        generation++
        ComposeTextCapture.clear()
        if (clearIds) {
            route = null
            synchronized(pageIds) { pageIds.clear() }
        }
    }

    fun storeRoute(value: String?) {
        route = value?.trim()
    }

    fun storePageId(value: String?) {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.length < 6) return
        synchronized(pageIds) {
            if (trimmed.all { it.isDigit() } && trimmed.length in 8..32) addPageId(trimmed)
            LONG_ID_REGEX.findAll(trimmed).forEach { addPageId(it.groupValues[1]) }
            while (pageIds.size > 8) pageIds.removeAt(0)
        }
    }

    private fun addPageId(id: String) {
        if (!pageIds.contains(id)) pageIds.add(id)
    }

    fun pageIdSnapshot(): List<String> = synchronized(pageIds) { pageIds.toList() }
}
