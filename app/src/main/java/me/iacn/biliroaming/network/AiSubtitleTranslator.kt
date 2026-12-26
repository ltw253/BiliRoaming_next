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

/**
 * AI 字幕翻译：调用 OpenAI 兼容的 /chat/completions 接口。
 * 字幕 JSON 的 body[].content 会按行批量翻译成简体中文。
 */
object AiSubtitleTranslator {
    private const val DEFAULT_PROMPT =
        "你是一个字幕翻译器。把输入的每一行字幕翻译成简体中文，保持原有顺序和行数，只输出一个 JSON 字符串数组，不要输出任何解释。"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val cache = object : LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 64
    }

    fun enabled() = sPrefs.getBoolean("ai_subtitle_translation", false)
    fun baseUrl() = (sPrefs.getString("ai_base_url", "") ?: "").trim().trimEnd('/')
    fun apiKey() = (sPrefs.getString("ai_api_key", "") ?: "").trim()
    fun model() = (sPrefs.getString("ai_model", "") ?: "").trim()
    fun prompt() = (sPrefs.getString("ai_subtitle_prompt", DEFAULT_PROMPT) ?: "").trim().ifEmpty { DEFAULT_PROMPT }

    private fun cacheKey(lines: List<String>, prompt: String, endpoint: String, modelName: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val input = JSONArray().put(endpoint).put(modelName).put(prompt).put(JSONArray(lines))
        md.update(input.toString().toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 翻译整份 B 站字幕 JSON，失败返回 null（调用方保留原字幕）。 */
    fun translateSubtitleJson(json: String): String? = runCatching {
        val root = JSONObject(json)
        val body = root.optJSONArray("body") ?: return@runCatching null
        val items = ArrayList<JSONObject>(body.length())
        val lines = ArrayList<String>(body.length())
        for (i in 0 until body.length()) {
            val obj = body.optJSONObject(i) ?: return@runCatching null
            if (obj.opt("content") !is String) return@runCatching null
            items.add(obj)
            lines.add(obj.optString("content"))
        }
        if (lines.isEmpty()) return@runCatching null
        val translated = translateLines(lines) ?: return@runCatching null
        items.forEachIndexed { i, obj -> obj.put("content", translated[i]) }
        root.put("body", JSONArray(items))
        root.toString()
    }.onFailure { Log.e("AiSubtitleTranslator: ${it.javaClass.simpleName}") }.getOrNull()

    private fun translateLines(lines: List<String>, sample: Boolean = false): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val endpoint = baseUrl()
        val modelName = model()
        if (endpoint.isBlank() || modelName.isBlank()) return null
        val token = apiKey()
        val promptText = prompt()
        val result = ArrayList<String>(lines.size)
        var index = 0
        while (index < lines.size) {
            if (!sample && !enabled()) return null
            val end = (index + 16).coerceAtMost(lines.size)
            val batch = lines.subList(index, end)
            val translated = translateBatch(batch, endpoint, modelName, token, promptText) ?: return null
            result.addAll(translated)
            index = end
        }
        return result
    }

    private fun translateBatch(
        lines: List<String>, endpoint: String, modelName: String, token: String, promptText: String
    ): List<String>? {
        val key = cacheKey(lines, promptText, endpoint, modelName)
        synchronized(cache) { cache[key] }?.let { return it }
        val user = JSONArray().apply { lines.forEach { put(it) } }.toString()
        val payload = JSONObject().apply {
            put("model", modelName)
            put("temperature", 0.2)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system"); put("content", promptText)
                })
                put(JSONObject().apply {
                    put("role", "user"); put("content", user)
                })
            })
        }
        val url = endpoint + "/chat/completions"
        val builder = Request.Builder().url(url)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(mediaType))
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        val response = client.newCall(builder.build()).execute()
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.e("AiSubtitleTranslator: HTTP ${resp.code}")
                return null
            }
            val content = JSONObject(text).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
                ?: return null
            val parsed = parseTranslatedLines(content, lines.size) ?: return null
            if (lines.indices.any { lines[it].isNotBlank() && parsed[it].isBlank() }) return null
            synchronized(cache) { cache[key] = parsed }
            return parsed
        }
    }

    private fun parseTranslatedLines(content: String, expected: Int): List<String>? {
        var text = content.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start >= 0 && end > start) {
            runCatching {
                val arr = JSONArray(text.substring(start, end + 1))
                if (arr.length() == expected && (0 until expected).all { arr.opt(it) is String }) {
                    return (0 until expected).map { arr.getString(it) }
                }
            }
        }
        Log.d("AiSubtitleTranslator: unexpected response format")
        return null
    }

    /** 设置页测试：返回翻译后的第一条示例。 */
    fun selfTest(): Result<String> = runCatching {
        require(baseUrl().isNotBlank() && model().isNotBlank()) { "请填写 AI 接口地址和模型名称" }
        val translated = translateLines(listOf("Hello world", "This is a subtitle test."), sample = true)
            ?: error("接口无有效响应")
        translated.firstOrNull()?.takeIf { it.isNotBlank() } ?: error("返回为空")
    }
}
