package me.iacn.biliroaming.utils

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Opus（动态）网页评论抓取。
 *
 * 动态页评论区由 Compose 渲染，长按评论区时需要“作者名 <-> 评论正文”对应关系；
 * m 站页面是服务端渲染 HTML，评论参数在页面 JSON 里：comment_type / comment_id_str。
 * 用这两个参数调公开评论接口即可拿到评论列表，页面打开时预抓并缓存，长按时直接命中。
 */
object OpusWebFetcher {
    private val commentCache = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val COMMENT_TYPE_REGEX = Regex("\"comment_type\"\\s*:\\s*(\\d+)")
    private val COMMENT_ID_REGEX = Regex("\"comment_id_str\"\\s*:\\s*\"?(\\d+)\"?")
    private val RID_REGEX = Regex("\"rid_str\"\\s*:\\s*\"?(\\d+)\"?")

    fun getCachedComments(opusId: String): List<Pair<String, String>>? = commentCache[opusId]

    /** 页面打开时预抓评论（后台线程调用）。 */
    fun prefetch(context: Context, opusId: String) {
        if (opusId.length < 6) return
        if (commentCache.containsKey(opusId)) return
        if (pending.putIfAbsent(opusId, true) != null) return
        Thread {
            try {
                fetchCommentsForOpus(context, opusId)
            } finally {
                pending.remove(opusId)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun fetchCommentsForOpus(context: Context, opusId: String) {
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
            val commentType = COMMENT_TYPE_REGEX
                .find(html)?.groupValues?.get(1)?.toIntOrNull()
            val commentOid = COMMENT_ID_REGEX.find(html)?.groupValues?.get(1)
                ?: RID_REGEX.find(html)?.groupValues?.get(1)
            Log.d("OpusWeb: $url htmlLen=${html.length} commentType=$commentType commentOid=$commentOid")
            if (commentType == null || commentOid.isNullOrEmpty()) continue
            val comments = runCatching { fetchComments(context, commentType, commentOid) }
                .onFailure { Log.d("OpusWeb: 评论抓取异常 ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull().orEmpty()
            if (comments.isNotEmpty()) {
                commentCache[opusId] = comments
                Log.d("OpusWeb: 评论抓取成功 count=${comments.size}")
                return
            }
        }
    }

    /** 用评论接口拉评论正文（type/oid 来自 m 站页面 JSON）。 */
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
        for (key in arrayOf("top_replies", "replies")) {
            val array = data.optJSONArray(key) ?: continue
            for (index in 0 until array.length()) {
                collectReply(array.optJSONObject(index), result)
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

    /** 拉取并全局缓存 WBI 密钥（nav 接口）。 */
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
}
