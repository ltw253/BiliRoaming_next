package me.iacn.biliroaming.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL

/** 更新范围仅限模块自己的公开 Release。预发布版由宿主内的用户开关单独选择。 */
internal object ReleaseUpdates {
    private val tagPattern = Regex("""[vV]?(\d+\.\d+\.\d+)(?:-([a-zA-Z0-9.-]+))?""")

    fun isNewer(tag: String, installed: String): Boolean {
        val next = tagPattern.matchEntire(tag) ?: return false
        val current = tagPattern.matchEntire(installed) ?: return false
        val a = next.groupValues[1].split('.')
        val b = current.groupValues[1].split('.')
        for (i in a.indices) {
            val diff = (a[i].toIntOrNull() ?: return false).compareTo(b[i].toIntOrNull() ?: return false)
            if (diff != 0) return diff > 0
        }
        val suffix = next.groupValues[2]
        val old = current.groupValues[2]
        // 本地同号 dev 包基于已发布的版本，不要把旧正式版提示为更新。
        if (old.isEmpty() || old.startsWith("dev")) return false
        if (suffix.isEmpty()) return true
        val parts = suffix.split('.')
        val prev = old.split('.')
        for (i in 0 until minOf(parts.size, prev.size)) {
            if (parts[i] == prev[i]) continue
            val x = parts[i].toIntOrNull()
            val y = prev[i].toIntOrNull()
            return when {
                x != null && y != null -> x > y
                x != null -> false
                y != null -> true
                else -> parts[i] > prev[i]
            }
        }
        return parts.size > prev.size
    }

    suspend fun latest(api: String, previews: Boolean): JSONObject? = withContext(Dispatchers.IO) {
        fun read(address: String) = URL(address).openConnection().run {
            connectTimeout = 5000
            readTimeout = 7000
            getInputStream().bufferedReader().use { it.readText() }
        }
        if (previews && api.endsWith("/latest")) {
            runCatching {
                val releases = JSONArray(read(api.removeSuffix("/latest") + "?per_page=30"))
                var best: JSONObject? = null
                for (i in 0 until releases.length()) {
                    val item = releases.optJSONObject(i) ?: continue
                    val tag = item.optString("tag_name")
                    if (item.optBoolean("draft") || !tagPattern.matches(tag)) continue
                    if (best == null || isNewer(tag, best.optString("tag_name"))) best = item
                }
                best
            }.getOrNull()?.let { return@withContext it }
        }
        runCatching { JSONObject(read(api)) }.getOrNull()
    }
}
