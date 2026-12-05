package me.iacn.biliroaming.utils

/**
 * 动态详情页正文的临时捕获缓存。
 *
 * 9.8.0 的动态详情页由 Compose 渲染，正文既不在语义树、也不经过 AnnotatedString，
 * 只能从网络响应 JSON 里提取。
 *
 * 实测：页面数据可能来自多个接口（dyn/space、opus/detail 等），且 App 会复用缓存，
 * 因此这里保存**最近若干个 JSON 响应**，长按时逐个用「发布时间/日期文本/作者名」匹配。
 */
object DynamicTextCapture {
    data class JsonEntry(val url: String, val json: String, val at: Long)

    data class Match(val text: String, val url: String)

    /** 通过通用 Moss 层捕获的响应正文（带服务方法名）。 */
    private data class MossEntry(val method: String, val text: String, val at: Long)

    private val mossEntries = java.util.Collections.synchronizedList(ArrayList<MossEntry>())

    /** 保存最近几个 Moss 响应对象，长按时按页面 ID 在对象树里定位动态条目。 */
    private data class MossReplyEntry(val method: String, val reply: Any, val at: Long)

    private val mossReplies = java.util.Collections.synchronizedList(ArrayList<MossReplyEntry>())

    fun storeMossReply(method: String, reply: Any?) {
        reply ?: return
        val now = System.currentTimeMillis()
        synchronized(mossReplies) {
            mossReplies.add(MossReplyEntry(method, reply, now))
            while (mossReplies.size > 6) mossReplies.removeAt(0)
        }
    }

    fun clearMossReplies() {
        synchronized(mossReplies) { mossReplies.clear() }
    }

    /**
     * 在缓存的 Moss 响应对象里，按当前页面 ID 找到动态条目，并取条目内最长的中文文本。
     *
     * 动态列表（DynAll）响应里每条动态都是 protobuf 对象，正文在 module_desc/text 等字段；
     * 页面详情是直接复用列表数据的，所以这里用页面 ID 做锚点，能精确区分同一作者的多条动态。
     */
    fun extractBodyFromMossReplies(maxAgeMs: Long = 180_000L): Match? {
        val ids = pageIdSnapshot()
        if (ids.isEmpty()) return null
        val now = System.currentTimeMillis()
        val entries = synchronized(mossReplies) {
            mossReplies.filter { now - it.at <= maxAgeMs }
        }
        for (entry in entries.asReversed()) {
            // 评论/历史/播放器等接口里也会出现同一个 oid，但它们不是正文来源，必须排除
            val methodLower = entry.method.lowercase()
            if (methodLower.contains("reply") || methodLower.contains("comment") ||
                methodLower.contains("history") || methodLower.contains("playurl") ||
                methodLower.contains("dm/") || methodLower.contains("heartbeat")
            ) {
                continue
            }
            val item = runCatchingOrNull {
                findObjectContainingAnyId(
                    entry.reply, ids, 0,
                    java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
                    intArrayOf(0)
                )
            }
            if (item != null) {
                val text = runCatchingOrNull {
                    findLongestChineseText(
                        item, 0,
                        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
                        intArrayOf(0)
                    )
                }
                if (!text.isNullOrEmpty()) {
                    return Match(text, "mossObj:${entry.method}")
                }
            }
        }
        return null
    }

    private fun findObjectContainingAnyId(
        obj: Any?,
        ids: List<String>,
        depth: Int,
        visited: MutableSet<Any>,
        counter: IntArray
    ): Any? {
        if (obj == null || depth > 6 || counter[0] > 4000) return null
        if (obj is String || obj is Number || obj is Boolean) return null
        if (!visited.add(obj)) return null
        counter[0]++
        val methods = runCatchingOrNull { obj.javaClass.methods } ?: return null
        var scanned = 0
        var idMatch = false
        val children = ArrayList<Any?>()
        for (method in methods) {
            if (scanned++ > 120) break
            if (method.parameterTypes.isNotEmpty()) continue
            val name = method.name
            if (!name.startsWith("get") && !name.startsWith("is")) continue
            if (name == "getClass" || name == "getDefaultInstance" ||
                name.contains("Bytes") || name.contains("OrBuilder")
            ) {
                continue
            }
            val value = runCatchingOrNull {
                method.apply { isAccessible = true }.invoke(obj)
            } ?: continue
            when (value) {
                is String -> if (value.isNotEmpty() && ids.contains(value)) idMatch = true
                is List<*> -> value.take(20).forEach { child ->
                    if (child != null && child !is String && child !is Number &&
                        child !is Boolean
                    ) {
                        children.add(child)
                    }
                }
                is Number, is Boolean -> Unit
                else -> if (!value.javaClass.name.startsWith("java.")) children.add(value)
            }
        }
        if (idMatch) {
            val text = findLongestChineseText(
                obj, 0,
                java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
                intArrayOf(0)
            )
            if (!text.isNullOrEmpty()) return obj
        }
        for (child in children) {
            val result = findObjectContainingAnyId(child, ids, depth + 1, visited, counter)
            if (result != null) return result
        }
        return null
    }

    private fun findLongestChineseText(
        obj: Any?,
        depth: Int,
        visited: MutableSet<Any>,
        counter: IntArray
    ): String? {
        if (obj == null || depth > 4 || counter[0] > 3000) return null
        if (obj is CharSequence || obj is Number || obj is Boolean) return null
        if (!visited.add(obj)) return null
        counter[0]++
        var best: String? = null
        val methods = runCatchingOrNull { obj.javaClass.methods } ?: return null
        var scanned = 0
        for (method in methods) {
            if (scanned++ > 100) break
            if (method.parameterTypes.isNotEmpty()) continue
            val name = method.name
            if (!name.startsWith("get") && !name.startsWith("is")) continue
            if (name == "getClass" || name == "getDefaultInstance" ||
                name.contains("Bytes") || name.contains("OrBuilder")
            ) {
                continue
            }
            val value = runCatchingOrNull {
                method.apply { isAccessible = true }.invoke(obj)
            } ?: continue
            when (value) {
                is String -> if (value.length >= 10 && value.any { it.code > 0x2E80 }) {
                    if (best == null || value.length > best.length) best = value
                }
                is List<*> -> value.take(20).forEach { child ->
                    if (child != null && child !is String && child !is Number &&
                        child !is Boolean
                    ) {
                        val text = findLongestChineseText(child, depth + 1, visited, counter)
                        if (!text.isNullOrEmpty() && (best == null || text.length > best.length)) {
                            best = text
                        }
                    }
                }
                is Number, is Boolean -> Unit
                else -> if (!value.javaClass.name.startsWith("java.")) {
                    val text = findLongestChineseText(value, depth + 1, visited, counter)
                    if (!text.isNullOrEmpty() && (best == null || text.length > best.length)) {
                        best = text
                    }
                }
            }
        }
        return best
    }

    /** 评论区响应（Reply/DetailList 等）里的多条评论文本。 */
    private data class MossComment(val text: String, val at: Long)

    private val mossComments = java.util.Collections.synchronizedList(ArrayList<MossComment>())

    fun storeMossComments(method: String, texts: List<String>) {
        val now = System.currentTimeMillis()
        synchronized(mossComments) {
            for (text in texts) {
                if (text.length < 4) continue
                if (text.none { it.code > 0x2E80 }) continue
                mossComments.add(MossComment(text, now))
            }
            while (mossComments.size > 40) mossComments.removeAt(0)
        }
    }

    fun recentMossComments(maxAgeMs: Long = 120_000L): List<String> {
        val now = System.currentTimeMillis()
        return synchronized(mossComments) {
            mossComments.filter { now - it.at <= maxAgeMs }
                .map { it.text }
                .distinct()
        }
    }

    fun clearMossComments() {
        synchronized(mossComments) { mossComments.clear() }
    }
    fun storeMossText(method: String, text: String?) {
        val value = text?.trim().orEmpty()
        if (value.length < 10) return
        // 拒绝 JSON 字面量（log80：DynRed 的 tab 配置 JSON 被误当正文）
        if (value.startsWith("{") || value.startsWith("[")) return
        val now = System.currentTimeMillis()
        synchronized(mossEntries) {
            mossEntries.add(MossEntry(method, value, now))
            while (mossEntries.size > 10) mossEntries.removeAt(0)
        }
    }

    /** 取详情类 Moss 方法（opus/detail/dynamic）捕获的正文。 */
    fun detailMossText(maxAgeMs: Long = 120_000L): Match? {
        val now = System.currentTimeMillis()
        return synchronized(mossEntries) {
            mossEntries.filter { now - it.at <= maxAgeMs }
                .filter {
                    val m = it.method.lowercase()
                    val detailLike = m.contains("opus") || m.contains("detail") ||
                        (m.contains("dynamic") && !m.contains("dynred"))
                    detailLike && !m.contains("history") && !m.contains("heartbeat") &&
                        !m.contains("widget") && !m.contains("playurl")
                }
                .maxByOrNull { it.text.length }
                ?.let { Match(it.text, "moss:${it.method}") }
        }
    }

    private val jsonEntries = java.util.Collections.synchronizedList(ArrayList<JsonEntry>())

    @Volatile
    var text: String? = null
        private set

    @Volatile
    var rawJson: String? = null
        private set

    @Volatile
    var capturedAt: Long = 0L
        private set

    fun store(value: String?) {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.length < 8) return
        text = trimmed
        capturedAt = System.currentTimeMillis()
    }

    fun storeJson(url: String, json: String?) {
        val value = json?.trim().orEmpty()
        if (value.length < 64 || value.length > 2_000_000) return
        if (!value.startsWith("{") && !value.startsWith("[")) return
        val now = System.currentTimeMillis()
        synchronized(jsonEntries) {
            jsonEntries.add(JsonEntry(url, value, now))
            while (jsonEntries.size > 6) jsonEntries.removeAt(0)
        }
        rawJson = value
        capturedAt = now
    }

    fun recentJsons(maxAgeMs: Long = 180_000L): List<JsonEntry> {
        val now = System.currentTimeMillis()
        return synchronized(jsonEntries) {
            jsonEntries.filter { now - it.at <= maxAgeMs }
        }
    }

    fun takeFresh(maxAgeMs: Long = 180_000L): String? {
        val current = text ?: return null
        return if (System.currentTimeMillis() - capturedAt <= maxAgeMs) current else null
    }

    fun jsonFresh(maxAgeMs: Long = 180_000L): String? {
        val current = rawJson ?: return null
        return if (System.currentTimeMillis() - capturedAt <= maxAgeMs) current else null
    }

    /**
     * 按页面显示的日期文本匹配动态：
     * JSON 里的时间可能是 "2026年10月8日 08:36" 或 "2026-10-08 08:36" 等格式。
     */
    fun extractBodyByDateText(dateText: String, maxAgeMs: Long = 180_000L): Match? {
        val textRegex = textFieldRegex()
        val needles = ArrayList<String>()
        needles.add(dateText)
        val match = DATE_REGEX.find(dateText)
        if (match != null) {
            val year = match.groupValues[1]
            val month = match.groupValues[2]
            val day = match.groupValues[3]
            val hour = match.groupValues[4]
            val minute = match.groupValues[5]
            val month2 = month.padStart(2, '0')
            val day2 = day.padStart(2, '0')
            val hour2 = hour.padStart(2, '0')
            needles.add("$year-$month2-$day2 $hour2:$minute")
            needles.add("$year-$month2-$day2 $hour:$minute")
            needles.add("$year/$month2/$day2 $hour2:$minute")
        }
        for (entry in recentJsons(maxAgeMs)) {
            for (needle in needles) {
                var index = entry.json.indexOf(needle)
                while (index >= 0) {
                    val end = minOf(entry.json.length, index + 30_000)
                    val window = entry.json.substring(index, end)
                    for (textMatch in textRegex.findAll(window)) {
                        val candidate = unescapeJson(textMatch.groupValues[1])
                        if (candidate.length >= 10 && candidate.any { it.code > 0x2E80 }) {
                            return Match(candidate, entry.url)
                        }
                    }
                    index = entry.json.indexOf(needle, index + 1)
                }
            }
        }
        return null
    }

    /** 按发布时间（epoch 秒）匹配动态。 */
    fun extractBodyByEpoch(epochSeconds: Long, maxAgeMs: Long = 180_000L): Match? {
        if (epochSeconds <= 0) return null
        val timeRegex = Regex(
            "\"(?:ctime|pub_time|publish_time|pub_ts|publish_ts)\"\\s*:\\s*(\\d{9,11})"
        )
        val textRegex = textFieldRegex()
        for (entry in recentJsons(maxAgeMs)) {
            for (match in timeRegex.findAll(entry.json)) {
                val value = match.groupValues[1].toLongOrNull() ?: continue
                if (Math.abs(value - epochSeconds) > 600) continue
                val start = maxOf(0, match.range.first - 6_000)
                val end = minOf(entry.json.length, match.range.last + 30_000)
                val window = entry.json.substring(start, end)
                for (textMatch in textRegex.findAll(window)) {
                    val candidate = unescapeJson(textMatch.groupValues[1])
                    if (candidate.length >= 10 && candidate.any { it.code > 0x2E80 }) {
                        return Match(candidate, entry.url)
                    }
                }
            }
        }
        return null
    }

    /** 按作者名匹配动态（最后兜底）。 */
    fun extractBodyFor(author: String, maxAgeMs: Long = 180_000L): Match? {
        if (author.isBlank()) return null
        val textRegex = textFieldRegex()
        for (entry in recentJsons(maxAgeMs)) {
            val json = entry.json
            var searchFrom = 0
            while (searchFrom < json.length) {
                val authorIndex = json.indexOf("\"$author\"", searchFrom)
                if (authorIndex < 0) break
                val end = minOf(json.length, authorIndex + 20_000)
                val window = json.substring(authorIndex, end)
                for (textMatch in textRegex.findAll(window)) {
                    val candidate = unescapeJson(textMatch.groupValues[1])
                    if (candidate.length >= 10 && candidate.any { it.code > 0x2E80 }) {
                        return Match(candidate, entry.url)
                    }
                }
                searchFrom = authorIndex + 1
            }
        }
        return null
    }

    /** 当前页面路由（blrouter.pureurl），用于区分 opus 详情页与评论详情页。 */
    @Volatile
    var route: String? = null
        private set

    /** 页面会话代号：切页/回前台时自增，读取捕获时只认当前代号，避免串页。 */
    @Volatile
    var generation: Int = 0
        private set

    /** 当前 opus id（从页面路由解析，比从 Intent 里猜更可靠）。 */
    @Volatile
    var currentOpusId: String? = null
        private set

    /**
     * 开始新的页面会话：递增代号并清空旧页面的文本捕获（O(条目数)，条目均为有界小列表）。
     * @param clearIds 是否同时清空页面 ID（onCreate/onNewIntent 为 true，onResume 为 false）
     */
    fun newPageSession(clearIds: Boolean = true) {
        generation++
        clearMossReplies()
        clearMossComments()
        CanvasTextCapture.clear()
        ComposeTextCapture.clear()
        text = null
        rawJson = null
        synchronized(jsonEntries) { jsonEntries.clear() }
        synchronized(mossEntries) { mossEntries.clear() }
        if (clearIds) resetPageIds()
    }

    fun storeRoute(value: String?) {
        route = value?.trim()
        // 直接从路由里解析 opus id，比从 Intent 里猜更可靠（Intent 可能带多个 id）
        currentOpusId = runCatchingOrNull {
            Regex("opus/cmp/detail/(\\d{6,})")
                .find(route.orEmpty())?.groupValues?.get(1)
        } ?: currentOpusId
    }

    fun isOpusDetail(): Boolean = route?.startsWith("bilibili://opus/") == true

    /** 当前页面 Intent 里的 ID（动态 id / opus id 等），用于精确匹配 JSON 条目。 */
    private val pageIds = java.util.Collections.synchronizedList(ArrayList<String>())

    /** 打开新页面时重置，避免用上一篇的 id 命中旧内容。 */
    fun resetPageIds() {
        synchronized(pageIds) { pageIds.clear() }
    }

    fun storePageId(value: String?) {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.length < 6) return
        synchronized(pageIds) {
            if (trimmed.all { it.isDigit() } && trimmed.length in 8..32) {
                if (!pageIds.contains(trimmed)) pageIds.add(trimmed)
            }
            Regex("(\\d{10,})").findAll(trimmed).forEach { match ->
                val id = match.groupValues[1]
                if (!pageIds.contains(id)) pageIds.add(id)
            }
            while (pageIds.size > 8) pageIds.removeAt(0)
        }
    }

    fun pageIdSnapshot(): List<String> = synchronized(pageIds) { pageIds.toList() }

    /**
     * 自动定位：用当前页面 ID 在最近的 JSON 里找对应条目，再取距离最近的正文文本。
     *
     * 约束（log74 踩过的坑）：
     *  - 最新 JSON 优先，且 id 前后必须是数字边界，避免子串误命中；
     *  - 文本与 id 的距离必须 ≤ 20KB，否则认为不是同一条动态；
     *  - 页面 id 已重置，只用当前页面的 id。
     */
    fun extractBodyByPageIds(maxAgeMs: Long = 180_000L): Match? {
        val ids = pageIdSnapshot()
        if (ids.isEmpty()) return null
        val textRegex = textFieldRegex()
        // 评论/回复接口里也会出现动态 id，但那里取到的是评论内容，必须排除；
        // 优先动态/opus 详情类接口。
        val entries = recentJsons(maxAgeMs).asReversed()
        val preferred = entries.filter {
            val url = it.url.lowercase()
            (url.contains("dynamic") || url.contains("opus") || url.contains("dyn/space")) &&
                !url.contains("comment") && !url.contains("reply")
        }
        val others = entries.filter {
            val url = it.url.lowercase()
            !url.contains("comment") && !url.contains("reply")
        }
        for (entry in (preferred + others).distinct()) {
            for (id in ids) {
                var index = entry.json.indexOf(id)
                while (index >= 0) {
                    val prevOk = index == 0 || !entry.json[index - 1].isDigit()
                    val after = index + id.length
                    val nextOk = after >= entry.json.length || !entry.json[after].isDigit()
                    if (prevOk && nextOk) {
                        // 取出 id 所在的 JSON 对象（一条动态），只在该对象内部找正文，
                        // 避免取到相邻动态/评论的内容。
                        val item = enclosingObject(entry.json, index)
                        if (item != null) {
                            val candidate = bodyInsideItem(item)
                            if (!candidate.isNullOrEmpty()) {
                                return Match(candidate, entry.url)
                            }
                        }
                    }
                    index = entry.json.indexOf(id, index + 1)
                }
            }
        }
        return null
    }

    /** 在单条动态对象内提取正文：优先 module_desc/text，其次最长 text。 */
    private fun bodyInsideItem(item: String): String? {
        val textRegex = textFieldRegex()
        // 1) module_desc 对象的 text 字段（动态正文模块）
        val descIndex = item.indexOf("\"module_desc\"")
        if (descIndex >= 0) {
            val tail = item.substring(descIndex)
            for (match in textRegex.findAll(tail)) {
                val candidate = unescapeJson(match.groupValues[1])
                if (candidate.length >= 10 && candidate.any { it.code > 0x2E80 }) {
                    return candidate
                }
            }
        }
        // 2) 对象内最长的中文 text 字段
        var best: String? = null
        for (match in textRegex.findAll(item)) {
            val candidate = unescapeJson(match.groupValues[1])
            if (candidate.length < 10 || candidate.none { it.code > 0x2E80 }) continue
            if (best == null || candidate.length > best.length) best = candidate
        }
        return best
    }

    /**
     * 找到包含指定位置的最内层 JSON 对象 `{...}`。
     * 用于"按 id 定位动态条目"，比"取附近 text"可靠得多。
     */
    private fun enclosingObject(json: String, index: Int): String? {
        var depth = 0
        var i = index
        var start = -1
        while (i >= 0) {
            val c = json[i]
            if (c == '"') {
                var j = i - 1
                while (j >= 0) {
                    if (json[j] == '\\') {
                        j -= 2
                        continue
                    }
                    if (json[j] == '"') break
                    j--
                }
                i = j - 1
                continue
            }
            if (c == '}') {
                depth++
            } else if (c == '{') {
                if (depth == 0) {
                    start = i
                    break
                }
                depth--
            }
            i--
        }
        if (start < 0) return null
        var d = 0
        var j = start
        var inString = false
        var escape = false
        while (j < json.length) {
            val c = json[j]
            if (inString) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == '"') inString = false
            } else {
                if (c == '"') inString = true
                else if (c == '{') d++
                else if (c == '}') {
                    d--
                    if (d == 0) return json.substring(start, j + 1)
                }
            }
            j++
        }
        return null
    }

    /**
     * 收集最近 JSON 里所有正文型文本（含中文、长度 ≥ minLen），供长按选择列表使用。
     * 这是"自动定位"不可靠时的兜底：把候选都列出来让用户选。
     */
    fun allJsonTexts(
        maxAgeMs: Long = 180_000L,
        minLen: Int = 10,
        limit: Int = 20
    ): List<String> {
        val regex = textFieldRegex()
        val result = LinkedHashSet<String>()
        for (entry in recentJsons(maxAgeMs)) {
            for (match in regex.findAll(entry.json)) {
                val candidate = unescapeJson(match.groupValues[1])
                if (candidate.length < minLen) continue
                if (candidate.none { it.code > 0x2E80 }) continue
                result.add(candidate)
                if (result.size >= limit) return result.toList()
            }
        }
        return result.toList()
    }

    private fun textFieldRegex() = Regex(
        "\"(?:text|summary|description|orig_text)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){10,})\""
    )

    private val DATE_REGEX =
        Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})")

    private fun unescapeJson(raw: String): String = raw
        .replace("\\n", "\n")
        .replace("\\r", "")
        .replace("\\t", "\t")
        .replace("\\\"", "\"")
        .replace("\\u003c", "<")
        .replace("\\u003e", ">")
}
