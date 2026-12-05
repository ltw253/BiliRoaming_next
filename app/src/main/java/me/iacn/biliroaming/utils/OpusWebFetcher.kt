package me.iacn.biliroaming.utils

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Opus（动态）网页数据抓取：正文 + 评论。
 *
 * 9.8.0 的动态详情页把正文/评论交给原生渲染，Java 侧拿不到文本；
 * 但 m 站页面是服务端渲染 HTML：
 *  - 正文在 div.opus-module-content 的 <p> 里
 *  - 评论参数在页面 JSON 里：comment_type / comment_id_str
 * 用这两个参数调公开评论接口即可拿到完整评论列表。
 *
 * 页面打开时会预抓并缓存，长按时直接命中，避免等待。
 */
object OpusWebFetcher {
    private val bodyCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val commentCache = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun getCached(opusId: String): String? = bodyCache[opusId]

    fun getCachedComments(opusId: String): List<Pair<String, String>>? = commentCache[opusId]

    /** 页面打开时预抓正文 + 评论（后台线程调用）。 */
    fun prefetch(context: Context, opusId: String) {
        if (opusId.length < 6) return
        if (bodyCache.containsKey(opusId) && commentCache.containsKey(opusId)) return
        if (pending.putIfAbsent(opusId, true) != null) return
        Thread {
            try {
                fetchAll(context, opusId)
            } finally {
                pending.remove(opusId)
            }
        }.apply { isDaemon = true }.start()
    }

    fun fetchText(context: Context, opusId: String): String? {
        if (opusId.length < 6) return null
        bodyCache[opusId]?.let { return it }
        return fetchAll(context, opusId)?.first
    }

    /** @return Pair(正文, 评论列表) */
    private fun fetchAll(context: Context, opusId: String): Pair<String?, List<Pair<String, String>>>? {
        // 实测（设备 curl）：m 站返回完整数据（~27KB），www 站只是 JS 壳（~1.3KB），
        // 因此优先 m 站，其次 t 站，最后 www。
        val urls = arrayOf(
            "https://m.bilibili.com/opus/$opusId",
            "https://t.bilibili.com/$opusId",
            "https://www.bilibili.com/opus/$opusId"
        )
        for (url in urls) {
            val html = runCatching { request(context, url) }
                .onFailure {
                    Log.d("OpusWeb: 请求异常 $url ${it.javaClass.simpleName}: ${it.message}")
                }
                .getOrNull()
            if (html.isNullOrEmpty()) continue
            val body = extractFromHtml(html) ?: extractBestText(html)
            val commentType = Regex("\"comment_type\"\\s*:\\s*(\\d+)")
                .find(html)?.groupValues?.get(1)?.toIntOrNull()
            val commentOid = Regex("\"comment_id_str\"\\s*:\\s*\"?(\\d+)\"?")
                .find(html)?.groupValues?.get(1)
                ?: Regex("\"rid_str\"\\s*:\\s*\"?(\\d+)\"?")
                    .find(html)?.groupValues?.get(1)
            Log.d(
                "OpusWeb: $url htmlLen=${html.length} textLen=${body?.length ?: -1} " +
                        "commentType=$commentType commentOid=$commentOid"
            )
            val comments = if (commentType != null && !commentOid.isNullOrEmpty()) {
                runCatching { fetchComments(context, commentType, commentOid) }
                    .onFailure { Log.d("OpusWeb: 评论抓取异常 ${it.javaClass.simpleName}: ${it.message}") }
                    .getOrNull().orEmpty()
            } else {
                emptyList()
            }
            if (comments.isNotEmpty()) {
                commentCache[opusId] = comments
                Log.d("OpusWeb: 评论抓取成功 count=${comments.size}")
            }
            if (!body.isNullOrEmpty()) {
                bodyCache[opusId] = body
            }
            if (!body.isNullOrEmpty() || comments.isNotEmpty()) {
                return body to comments
            }
        }
        return null
    }

    /** 用 legacy 评论接口拉评论正文（type/oid 来自 m 站页面 JSON）。 */
    private fun fetchComments(context: Context, type: Int, oid: String): List<Pair<String, String>> {
        // 1) 新版评论接口（App 页面实际使用的接口，需要 WBI 签名）
        runCatching {
            ensureWbiKeys(context)
            val query = signWbi(
                mapOf(
                    "oid" to oid,
                    "type" to type.toString(),
                    "mode" to "3",
                    "pagination_str" to "{\"offset\":\"\"}",
                    "plat" to "1",
                    "ps" to "20",
                    "next" to "0",
                    "seek_rpid" to "",
                    "web_location" to "1315875"
                )
            )
            if (query.isNotEmpty()) {
                val wbiJson = request(
                    context,
                    "https://api.bilibili.com/x/v2/reply/wbi/main?$query"
                )
                if (wbiJson != null) {
                    val wbiComments = parseComments(wbiJson)
                    if (wbiComments.isNotEmpty()) {
                        Log.d("OpusWeb: WBI 评论成功 count=${wbiComments.size}")
                        return wbiComments
                    }
                }
            }
        }.onFailure {
            Log.d("OpusWeb: WBI 评论异常 ${it.javaClass.simpleName}: ${it.message}")
        }
        // 2) 兜底：legacy 评论接口
        val url = "https://api.bilibili.com/x/v2/reply?type=$type&oid=$oid&sort=2&ps=20&pn=1"
        val json = request(context, url) ?: return emptyList()
        val legacy = parseComments(json)
        if (legacy.isNotEmpty()) {
            Log.d("OpusWeb: legacy 评论成功 count=${legacy.size}")
        }
        return legacy
    }

    /** 解析评论 JSON（新版/legacy 结构一致）。 */
    private fun parseComments(json: String): List<Pair<String, String>> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 0) {
            Log.d("OpusWeb: 评论接口 code=${root.optInt("code")} msg=${root.optString("message")}")
            return emptyList()
        }
        val data = root.optJSONObject("data") ?: return emptyList()
        val result = ArrayList<Pair<String, String>>()
        val topReplies = data.optJSONArray("top_replies")
        if (topReplies != null) {
            for (index in 0 until topReplies.length()) {
                collectReply(topReplies.optJSONObject(index), result)
            }
        }
        val replies = data.optJSONArray("replies")
        if (replies != null) {
            for (index in 0 until replies.length()) {
                collectReply(replies.optJSONObject(index), result)
            }
        }
        return result.distinctBy { it.second }
    }

    private fun collectReply(reply: JSONObject?, result: MutableList<Pair<String, String>>) {
        if (reply == null) return
        val message = reply.optJSONObject("content")?.optString("message").orEmpty()
        val uname = reply.optJSONObject("member")?.optString("uname").orEmpty()
        if (message.length >= 2 && message.any { it.code > 0x2E80 }) {
            result.add(uname to message)
        }
        val replies = reply.optJSONArray("replies")
        if (replies != null) {
            for (index in 0 until replies.length()) {
                collectReply(replies.optJSONObject(index), result)
            }
        }
    }

    // ---------------------------------------------------------------- WBI 签名

    private val mixinKeyEncTab = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    @Volatile
    private var wbiImgKey: String? = null

    @Volatile
    private var wbiSubKey: String? = null

    /** 拉取 WBI 密钥（nav 接口），带 10 分钟缓存。 */
    private fun ensureWbiKeys(context: Context) {
        if (wbiImgKey != null && wbiSubKey != null) return
        val json = runCatching {
            request(context, "https://api.bilibili.com/x/web-interface/nav")
        }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(json)
            val data = root.optJSONObject("data") ?: return@runCatching
            val wbiImg = data.optJSONObject("wbi_img") ?: return@runCatching
            val imgUrl = wbiImg.optString("img_url")
            val subUrl = wbiImg.optString("sub_url")
            wbiImgKey = imgUrl.substringAfterLast('/').substringBefore('.')
            wbiSubKey = subUrl.substringAfterLast('/').substringBefore('.')
            Log.d("OpusWeb: WBI 密钥 img=${wbiImgKey?.take(6)} sub=${wbiSubKey?.take(6)}")
        }
    }

    /** 对参数做 WBI 签名，返回带 w_rid/wts 的查询串。 */
    private fun signWbi(params: Map<String, String>): String {
        val imgKey = wbiImgKey ?: return ""
        val subKey = wbiSubKey ?: return ""
        val mixinKey = buildString {
            val raw = imgKey + subKey
            for (index in mixinKeyEncTab) {
                if (index < raw.length) append(raw[index])
            }
        }.take(32)
        val wts = (System.currentTimeMillis() / 1000).toString()
        val all = params + ("wts" to wts)
        val query = all.entries
            .sortedBy { it.key }
            .joinToString("&") { (key, value) ->
                "${urlEncode(key)}=${urlEncode(filterWbiValue(value))}"
            }
        val wRid = md5(query + mixinKey)
        return "$query&w_rid=$wRid"
    }

    private fun filterWbiValue(value: String): String =
        value.replace(Regex("[!'()*]"), "")

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private fun md5(input: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
        val bytes = digest.digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
    private fun request(context: Context, url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 6_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
            )
            connection.setRequestProperty(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            )
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            connection.setRequestProperty("Referer", "https://www.bilibili.com/")
            val cookie = runCatching {
                CookieManager.getInstance().getCookie(url)
            }.getOrNull()
            if (!cookie.isNullOrEmpty()) {
                connection.setRequestProperty("Cookie", cookie)
            }
            connection.inputStream.bufferedReader().use { reader ->
                return reader.readText()
            }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** m 站是服务端渲染 HTML：正文在 div.opus-module-content 的 <p> 段落里。 */
    private fun extractFromHtml(html: String): String? {
        val marker = html.indexOf("opus-module-content")
        if (marker < 0) return null
        val slice = html.substring(marker, minOf(html.length, marker + 60_000))
        val paragraphRegex = Regex("<p[^>]*>([\\s\\S]*?)</p>")
        val parts = ArrayList<String>()
        for (match in paragraphRegex.findAll(slice)) {
            var text = match.groupValues[1].replace(Regex("<[^>]+>"), " ")
            text = decodeEntities(text).trim()
            if (text.length < 2) continue
            if (text == "展开阅读全文" || text == "收起") continue
            if (text.none { it.code > 0x2E80 }) continue
            parts.add(text)
            if (parts.size >= 80) break
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("\n")
    }

    private fun decodeEntities(raw: String): String {
        var text = raw
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        val numeric = Regex("&#(\\d+);")
        text = numeric.replace(text) { match ->
            val value = match.groupValues[1].toIntOrNull()
            if (value == null) match.value else String(Character.toChars(value))
        }
        return text
    }

    /** 从 HTML 中找最长的中文文本（优先 text/summary/words 字段）。 */
    private fun extractBestText(html: String): String? {
        val textFieldRegex = Regex(
            "\"(?:text|summary|words|description|content)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){10,})\""
        )
        var best: String? = null
        for (match in textFieldRegex.findAll(html)) {
            val candidate = unescape(match.groupValues[1])
            if (candidate.length < 10) continue
            if (candidate.none { it.code > 0x2E80 }) continue
            if (best == null || candidate.length > best.length) best = candidate
        }
        return best
    }

    private fun unescape(raw: String): String = raw
        .replace("\\u003c", "<")
        .replace("\\u003e", ">")
        .replace("\\\"", "\"")
        .replace("\\n", "\n")
        .replace("\\r", "")
        .replace("\\t", " ")
        .replace("\\/", "/")
}
