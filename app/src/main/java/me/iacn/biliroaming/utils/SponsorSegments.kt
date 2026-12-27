package me.iacn.biliroaming.utils

import org.json.JSONArray
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal object SponsorSegments {
    data class Part(val bv: String, val cid: Long)
    data class Span(val start: Int, val end: Int)
    private const val LIMIT = 1024 * 1024
    const val DEFAULT = "https://bsb.prts.cc"
    private val cache = LinkedHashMap<Triple<String, Part, Int>, Pair<Long, List<Span>>>()

    // One lookup per stable playback target. A failed request is not an empty response.
    class Lookup {
        private var target: Part? = null
        private var duration = 0
        private var failures = 0
        private var next = 0L

        fun due(part: Part, length: Int, now: Long): Boolean {
            if (target != part || kotlin.math.abs(duration - length) > 2500) {
                target = part
                duration = length
                failures = 0
                next = 0
            }
            return now >= next
        }

        fun success() { next = Long.MAX_VALUE }

        fun failed(now: Long, retryable: Boolean): Long? {
            val wait = if (retryable) longArrayOf(2000, 6000, 20000, 60000, 120000)
                .getOrNull(failures++) else null
            next = if (wait == null) Long.MAX_VALUE else now + wait
            return wait
        }
    }

    fun normalize(raw: String): String? = runCatching {
        val s = raw.trim().trimEnd('/')
        require(s.length in 9..2048 && s.startsWith("https://", true))
        val uri = java.net.URI(s)
        require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535))
        require(uri.rawPath.matches(Regex("[A-Za-z0-9_/~.-]*")) &&
            uri.rawPath.split('/').none { it == "." || it == ".." })
        "https://" + uri.rawAuthority + uri.rawPath
    }.getOrNull()

    fun nodes(body: String): List<String> {
        val root = org.json.JSONObject(body)
        val rows = root.optJSONArray("nodes") ?: root.optJSONObject("data")?.optJSONArray("nodes")
            ?: return emptyList()
        val result = linkedSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (!row.optBoolean("online", true) || !row.optBoolean("ready", true)) continue
            normalize(row.optString("url"))?.let { result.add(it) }
            if (result.size == 40) break
        }
        return result.toList()
    }

    fun officialNodes() = nodes(fetch("$DEFAULT/api/mirror/nodes", 65536) ?: error("No catalog"))

    fun prefix(bv: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bv.toByteArray())
        return "%02x%02x".format(hash[0], hash[1])
    }

    fun load(part: Part, duration: Int, address: String = DEFAULT): List<Span> {
        val server = normalize(address.ifBlank { DEFAULT }) ?: return emptyList()
        val key = Triple(server, part, duration)
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(cache) {
            cache[key]?.let {
                val ttl = if (it.second.isEmpty()) 30_000L else 300_000L
                if (now - it.first < ttl) return it.second
            }
        }
        val spans = fetch("$server/api/skipSegments/${prefix(part.bv)}", LIMIT)
            ?.let { parse(it, part, duration) }.orEmpty()
        synchronized(cache) {
            cache[key] = now to spans
            if (cache.size > 48) cache.remove(cache.keys.first())
        }
        return spans
    }

    const val SAMPLES = 5

    fun valid(span: Span, duration: Int) = span.start >= 0 && span.end <= duration &&
        span.end - span.start > 300 && span.end - span.start <= duration * .95

    private fun randomId(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val random = java.security.SecureRandom()
        return buildString { repeat(36) { append(chars[random.nextInt(chars.length)]) } }
    }

    // Keep the contributor identity private, outside exported settings and scoped to one server.
    @Synchronized private fun contributor(dir: java.io.File, server: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(server.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = java.io.File(dir, "br-sponsor-$hash")
        if (!file.exists()) file.writeText(randomId())
        return file.readText().also { require(it.matches(Regex("[A-Za-z0-9]{36}"))) }
    }

    fun submit(dir: java.io.File, server: String, part: Part, span: Span, duration: Int, version: String): Int {
        require(normalize(server) == server && valid(span, duration) && part.cid > 0)
        val cid = part.cid.toString()
        val segment = org.json.JSONObject().put("cid", cid).put("category", "sponsor")
            .put("actionType", "skip").put("source", 1).put("UUID", randomId())
            .put("segment", JSONArray().put(span.start / 1000.0).put(span.end / 1000.0))
        val body = org.json.JSONObject().put("videoID", part.bv).put("cid", cid)
            .put("videoDuration", duration / 1000.0).put("userID", contributor(dir, server))
            .put("userAgent", "BiliRoaming/v$version").put("segments", JSONArray().put(segment))
            .toString().toByteArray()
        val conn = URL("$server/api/skipSegments").openConnection() as HttpsURLConnection
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 6000
            conn.readTimeout = 10000
            conn.useCaches = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val status = conn.responseCode
            if (status == 200) synchronized(cache) {
                cache.keys.removeAll { it.first == server && it.second == part }
            }
            status
        } finally { conn.disconnect() }
    }

    fun stats(samples: List<Long?>): String {
        val ok = samples.filterNotNull().sorted()
        val median = if (ok.isEmpty()) "—" else
            "${(ok[(ok.size - 1) / 2] + ok[ok.size / 2]) / 2} ms"
        return "$median · 成功率 ${ok.size * 100 / samples.size.coerceAtLeast(1)}% (${ok.size}/${samples.size})"
    }

    // Fixed public sample, never the viewer's BV. Bypass the playback cache.
    fun probe(server: String): Long? = try {
        val start = android.os.SystemClock.elapsedRealtime()
        val body = fetch("$server/api/skipSegments/f0f6", LIMIT, 3000)
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        if (body != null && JSONArray(body).length() > 0) elapsed else null
    } catch (_: Exception) { null }

    private fun fetch(address: String, limit: Int, timeout: Int? = null): String? {
        val conn = URL(address)
            .openConnection() as HttpsURLConnection
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = timeout ?: 6000
            conn.readTimeout = timeout ?: 8000
            conn.useCaches = false
            if (conn.responseCode == 404) null else {
                val status = conn.responseCode
                if (status == 408 || status in 500..599) throw java.io.IOException("HTTP $status")
                check(status == 200) { "HTTP $status" }
                val bytes = java.io.ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        check(bytes.size() + n <= limit)
                        bytes.write(buf, 0, n)
                    }
                }
                bytes.toString("UTF-8")
            }
        } finally { conn.disconnect() }
    }

    fun parse(body: String, part: Part, duration: Int): List<Span> {
        val rows = JSONArray(body)
        val found = mutableListOf<Span>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("videoID") != part.bv) continue
            val items = row.optJSONArray("segments") ?: continue
            for (j in 0 until minOf(512, items.length())) {
                val item = items.optJSONObject(j) ?: continue
                if (item.optString("cid") != part.cid.toString() ||
                    item.optString("category") != "sponsor" || item.optString("actionType") != "skip") continue
                val range = item.optJSONArray("segment") ?: continue
                val start = range.optDouble(0) * 1000
                val end = range.optDouble(1) * 1000
                val reported = item.optDouble("videoDuration") * 1000
                if (!start.isFinite() || !end.isFinite() || !reported.isFinite() ||
                    kotlin.math.abs(reported - duration) > 2500 || start < 0 ||
                    end <= start + 300 || end > duration + 500 || end - start > duration * .95) continue
                found += Span(start.toInt(), minOf(end.toInt(), duration - 1))
            }
        }
        val merged = mutableListOf<Span>()
        for (span in found.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && last.end >= span.start) {
                merged[merged.lastIndex] = Span(last.start, maxOf(last.end, span.end))
            } else merged += span
        }
        return merged.filter { it.end - it.start <= duration * .95 }
    }
}
