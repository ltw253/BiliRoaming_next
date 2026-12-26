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
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private const val CACHE_PREF = "ai_video_filter_cache"
    @Volatile
    private var loaded = false
    private val cache = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 256
    }

    private var generation = 0L

    fun clearCache() {
        synchronized(cache) {
            generation++
            cache.clear()
            loaded = true
            sPrefs.edit().remove(CACHE_PREF).apply()
        }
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

    private fun persist(requestGeneration: Long) {
        synchronized(cache) {
            if (generation != requestGeneration) return
            val values = cache.entries.toList().takeLast(256).map { "${it.key}:${if (it.value) "1" else "0"}" }.toSet()
            sPrefs.edit().putStringSet(CACHE_PREF, values).apply()
        }
    }

    fun enabled() = sPrefs.getBoolean("ai_video_filter_enabled", false)
    private fun baseUrl() = AiSubtitleTranslator.baseUrl()
    private fun apiKey() = (sPrefs.getString("ai_api_key", "") ?: "").trim()
    private fun model() = AiSubtitleTranslator.model()
    private fun rule() = (sPrefs.getString("ai_video_filter_prompt", DEFAULT_RULE) ?: "").trim().ifEmpty { DEFAULT_RULE }

    /** 返回与 titles 等长的保留标记；失败返回 null（全部保留）。 */
    fun keepTitles(titles: List<String>): List<Boolean>? {
        if (titles.isEmpty()) return emptyList()
        if (!enabled()) return null
        ensureLoaded()
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
        val requestGeneration = synchronized(cache) { generation }
        val rule = rule()
        val endpoint = baseUrl()
        val modelName = model()
        if (endpoint.isEmpty() || modelName.isEmpty()) return null
        val token = apiKey()
        val prefix = JSONArray().put(endpoint).put(modelName).put(rule).toString()
        val keys = titles.map { cacheKey(prefix + it) }
        val result = synchronized(cache) { keys.map { cache[it] }.toMutableList() }
        val missing = keys.indices.filter { result[it] == null }.distinctBy { keys[it] }
        if (missing.isEmpty()) return result.map { it ?: true }
        // 推荐解析线程同步等待，限制整批等待时间，不能随标题数成倍增长。
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500)
        for (batch in missing.chunked(20)) {
            val uncached = batch.map { titles[it] }
            val payload = JSONObject().apply {
                put("model", modelName)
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
                            put("rule", rule)
                            put("titles", JSONArray(uncached))
                        }.toString())
                    })
                })
            }
            val request = runCatching {
                Request.Builder().url(endpoint + "/chat/completions")
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(mediaType))
                    .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
                    .build()
            }.getOrNull() ?: return null
            val content = runCatching {
                val call = client.newCall(request)
                if (!enabled() || System.nanoTime() >= deadline) return null
                call.timeout().deadlineNanoTime(deadline)
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.e("AiVideoFilter: HTTP ${resp.code}")
                        return null
                    }
                    JSONObject(resp.body?.string().orEmpty())
                        .optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty()
                }
            }.onFailure { Log.d("AiVideoFilter: ${it.javaClass.simpleName}") }.getOrNull() ?: return null
            val parsed = parseBooleans(content, uncached.size) ?: return null
            synchronized(cache) {
                if (generation != requestGeneration) return null
                batch.forEachIndexed { i, index ->
                    cache[keys[index]] = parsed[i]
                    result[index] = parsed[i]
                }
            }
        }
        persist(requestGeneration)
        return synchronized(cache) { keys.mapIndexed { i, key -> result[i] ?: cache[key] ?: true } }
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
                if (arr.length() == expected && (0 until expected).all { arr.opt(it) is Boolean }) {
                    return (0 until expected).map { arr.getBoolean(it) }
                }
            }
        }
        Log.d("AiVideoFilter: 无效响应，保留原列表")
        return null
    }
}
