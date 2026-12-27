package me.iacn.biliroaming.utils

import org.json.JSONArray
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal object SponsorSegments {
    data class Part(val bv: String, val cid: Long)
    data class Span(val start: Int, val end: Int)
    private const val LIMIT = 1024 * 1024
    private val cache = LinkedHashMap<Part, Pair<Long, List<Span>>>()

    fun prefix(bv: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bv.toByteArray())
        return "%02x%02x".format(hash[0], hash[1])
    }

    fun load(part: Part, duration: Int): List<Span> {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(cache) {
            cache[part]?.let { if (now - it.first < 300_000) return it.second }
        }
        val conn = URL("https://bsb.prts.cc/api/skipSegments/${prefix(part.bv)}")
            .openConnection() as HttpsURLConnection
        val spans = try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            conn.useCaches = false
            if (conn.responseCode == 404) emptyList() else {
                check(conn.responseCode == 200)
                val bytes = java.io.ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        check(bytes.size() + n <= LIMIT)
                        bytes.write(buf, 0, n)
                    }
                }
                parse(bytes.toString("UTF-8"), part, duration)
            }
        } finally { conn.disconnect() }
        synchronized(cache) {
            cache[part] = now to spans
            if (cache.size > 48) cache.remove(cache.keys.first())
        }
        return spans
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
