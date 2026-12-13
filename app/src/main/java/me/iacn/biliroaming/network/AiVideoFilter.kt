package me.iacn.biliroaming.network

import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.sPrefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** AI 视频过滤：根据用户规则判断首页标题是否保留。 */
object AiVideoFilter {
    private const val DEFAULT_RULE = "过滤掉标题党、低俗、广告、低质量或与普通用户兴趣无关的视频。"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private const val CACHE_PREF = "ai_video_filter_cache"
    @Volatile
    private var loaded = false
    private val cache = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 256
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(cache) {
            if (loaded) return
            sPrefs.getStringSet(CACHE_PREF, null).orEmpty().forEach { entry ->
                val idx = entry.indexOf(':')
                if (idx > 0) cache[entry.substring(0, idx)] = entry.substring(idx + 1) == "1"
            }
            loaded = true
        }
    }

    private fun persist() {
        synchronized(cache) {
            val values = cache.entries.toList().takeLast(256).map { "${it.key}:${if (it.value) "1" else "0"}" }.toSet()
            sPrefs.edit().putStringSet(CACHE_PREF, values).apply()
        }
    }

    fun enabled() = sPrefs.getBoolean("ai_video_filter_enabled", false)
    private fun baseUrl() = (sPrefs.getString("ai_base_url", "https://api.deepseek.com/v1") ?: "").trimEnd('/')
    private fun apiKey() = (sPrefs.getString("ai_api_key", "") ?: "").trim()
    private fun model() = (sPrefs.getString("ai_model", "deepseek-chat") ?: "deepseek-chat").trim()
    private fun rule() = (sPrefs.getString("ai_video_filter_prompt", DEFAULT_RULE) ?: "").trim().ifEmpty { DEFAULT_RULE }

    /** 返回与 titles 等长的保留标记；失败返回 null（全部保留）。 */
    fun keepTitles(titles: List<String>): List<Boolean>? {
        if (titles.isEmpty()) return emptyList()
        ensureLoaded()
        Log.d("AiVideoFilter: 当前缓存 ${cache.size} 条")
        val result = ArrayList<Boolean>(titles.size)
        var index = 0
        while (index < titles.size) {
            val end = (index + 20).coerceAtMost(titles.size)
            val batch = titles.subList(index, end)
            val keep = requestBatch(batch) ?: return null
            result.addAll(keep)
            index = end
        }
        return result
    }

    private fun requestBatch(titles: List<String>): List<Boolean>? {
        val uncached = titles.filter { cacheKey(it) !in cache }
        if (uncached.isNotEmpty()) {
            Log.d("AiVideoFilter: 请求 ${uncached.size} 条，缓存命中 ${titles.size - uncached.size} 条")
            val payload = JSONObject().apply {
                put("model", model())
                put("temperature", 0)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", "你是视频推荐过滤器。根据用户规则判断每个视频标题是否保留，" +
                                "只输出与输入等长的 JSON 布尔数组，true 表示保留，false 表示过滤，不要输出解释。")
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONObject().apply {
                            put("rule", rule())
                            put("titles", JSONArray(uncached))
                        }.toString())
                    })
                })
            }
            val request = Request.Builder().url(baseUrl() + "/chat/completions")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(mediaType))
                .apply { if (apiKey().isNotEmpty()) header("Authorization", "Bearer ${apiKey()}") }
                .build()
            val content = runCatching {
                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.e("AiVideoFilter: HTTP ${resp.code}")
                        return null
                    }
                    JSONObject(resp.body?.string().orEmpty())
                        .optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty()
                }
            }.onFailure { Log.e(it) }.getOrNull() ?: return null
            val parsed = parseBooleans(content, uncached.size) ?: return null
            uncached.forEachIndexed { i, t -> cache[cacheKey(t)] = parsed[i] }
            persist()
        }
        return titles.map { cache[cacheKey(it)] ?: true }
    }

    private fun cacheKey(title: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(title.toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun parseBooleans(content: String, expected: Int): List<Boolean>? {
        var text = content.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start >= 0 && end > start) {
            runCatching {
                val arr = JSONArray(text.substring(start, end + 1))
                if (arr.length() == expected) {
                    return (0 until expected).map { arr.optBoolean(it, true) }
                }
            }
        }
        Log.d("AiVideoFilter: unexpected response=$content")
        return null
    }
}
