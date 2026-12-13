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
    fun baseUrl() = (sPrefs.getString("ai_base_url", "https://api.openai.com/v1") ?: "").trim().trimEnd('/')
    fun apiKey() = (sPrefs.getString("ai_api_key", "") ?: "").trim()
    fun model() = (sPrefs.getString("ai_model", "gpt-4o-mini") ?: "gpt-4o-mini").trim()
    fun prompt() = (sPrefs.getString("ai_subtitle_prompt", DEFAULT_PROMPT) ?: "").trim().ifEmpty { DEFAULT_PROMPT }

    private fun cacheKey(lines: List<String>, prompt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(prompt.toByteArray())
        lines.forEach { md.update(it.toByteArray()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 翻译整份 B 站字幕 JSON，失败返回 null（调用方保留原字幕）。 */
    fun translateSubtitleJson(json: String): String? = runCatching {
        val root = JSONObject(json)
        val body = root.optJSONArray("body") ?: return@runCatching null
        val items = ArrayList<JSONObject>(body.length())
        val lines = ArrayList<String>(body.length())
        for (i in 0 until body.length()) {
            val obj = body.optJSONObject(i) ?: continue
            items.add(obj)
            lines.add(obj.optString("content"))
        }
        if (lines.isEmpty()) return@runCatching null
        val translated = translateLines(lines) ?: return@runCatching null
        items.forEachIndexed { i, obj -> obj.put("content", translated[i]) }
        root.put("body", JSONArray(items))
        root.toString()
    }.onFailure { Log.e("AiSubtitleTranslator: $it") }.getOrNull()

    fun translateLines(lines: List<String>): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val result = ArrayList<String>(lines.size)
        var index = 0
        while (index < lines.size) {
            val end = (index + 16).coerceAtMost(lines.size)
            val batch = lines.subList(index, end)
            val translated = translateBatch(batch) ?: return null
            result.addAll(translated)
            index = end
        }
        return result
    }

    private fun translateBatch(lines: List<String>): List<String>? {
        val promptText = prompt()
        val key = cacheKey(lines, promptText)
        cache[key]?.let { return it }
        val user = JSONArray().apply { lines.forEach { put(it) } }.toString()
        val payload = JSONObject().apply {
            put("model", model())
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
        val url = baseUrl() + "/chat/completions"
        val builder = Request.Builder().url(url)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(mediaType))
        if (apiKey().isNotEmpty()) builder.header("Authorization", "Bearer ${apiKey()}")
        val response = client.newCall(builder.build()).execute()
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.e("AiSubtitleTranslator: HTTP ${resp.code} $text")
                return null
            }
            val content = JSONObject(text).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
                ?: return null
            val parsed = parseTranslatedLines(content, lines.size) ?: return null
            cache[key] = parsed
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
                if (arr.length() == expected) {
                    return (0 until arr.length()).map { arr.optString(it) }
                }
            }
        }
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size == expected) return lines
        Log.d("AiSubtitleTranslator: unexpected content=$content")
        return null
    }

    /** 设置页测试：返回翻译后的第一条示例。 */
    fun selfTest(): Result<String> = runCatching {
        val translated = translateLines(listOf("Hello world", "This is a subtitle test."))
            ?: error("接口无有效响应")
        translated.firstOrNull()?.takeIf { it.isNotBlank() } ?: error("返回为空")
    }
}
