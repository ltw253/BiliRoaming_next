package me.iacn.biliroaming.utils

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlin.math.roundToLong

internal data class Cue(val start: Long, val end: Long, val text: String)

/** 输入限长，不执行 ASS 绘图、脚本或 WebVTT 标记。所有时间在内部用毫秒表示。 */
internal object SubtitleFile {
    private const val LIMIT = 4 * 1024 * 1024
    private const val MAX_TIME = 7L * 24 * 3600 * 1000
    private val range = Regex("""^\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})(?:\s+.*)?$""")
    private val assStyle = Regex("""\{[^{}]*\}""")
    private val html = Regex("""</?(?:b|u|i|c|ruby|rt|v|font|lang)(?:[.\s][^<>]*)?>|<[\d:.]+>""", RegexOption.IGNORE_CASE)

    fun read(stream: InputStream): List<Cue> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            require(out.size() + n <= LIMIT) { "字幕文件超过 4 MB" }
            if (n > 0) out.write(buf, 0, n)
        }
        val bytes = out.toByteArray()
        val text = when {
            bytes.size > 1 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ->
                String(bytes, Charsets.UTF_16LE)
            bytes.size > 1 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() ->
                String(bytes, Charsets.UTF_16BE)
            else -> runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
                .getOrElse { String(bytes, charset("GB18030")) }
        }
        return parse(text)
    }

    private fun millis(time: String): Long? {
        val parts = time.trim().replace(',', '.').split(':')
        if (parts.size !in 2..3) return null
        val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0
        val m = parts[parts.size - 2].toIntOrNull() ?: return null
        val sec = parts.last().split('.')
        val s = sec[0].toIntOrNull() ?: return null
        val ms = sec.getOrNull(1).orEmpty().take(3).padEnd(3, '0').toIntOrNull() ?: return null
        if (h !in 0L..168L || m !in 0..59 || s !in 0..59 || ms !in 0..999) return null
        return ((h * 60 + m) * 60 + s) * 1000 + ms
    }

    fun parse(input: String): List<Cue> {
        val text = input.trimStart('\uFEFF', ' ', '\t', '\n', '\r').replace("\r\n", "\n").replace('\r', '\n')
        val result = ArrayList<Cue>()
        fun add(start: Long?, end: Long?, value: String) {
            if (start == null || end == null || start < 0 || end <= start || end > MAX_TIME) return
            val content = value.replace("\u0000", "").replace("\r\n", "\n").replace('\r', '\n').trim()
            if (content.isEmpty()) return
            require(content.length <= 8192 && result.size < 50000) { "字幕条目过长或过多" }
            result += Cue(start, end, content)
        }
        when {
            text.startsWith("{") || (text.startsWith("[") &&
                text.asSequence().drop(1).firstOrNull { !it.isWhitespace() } == '{') -> {
                val body = if (text.startsWith("[")) JSONArray(text) else JSONObject(text).getJSONArray("body")
                for (i in 0 until body.length()) {
                    val obj = body.optJSONObject(i) ?: continue
                    val from = obj.optDouble("from")
                    val to = obj.optDouble("to")
                    val value = obj.opt("content") as? String ?: continue
                    if (from.isFinite() && to.isFinite()) add((from * 1000).roundToLong(), (to * 1000).roundToLong(), value)
                }
            }
            text.startsWith("[Script Info]", true) || text.startsWith("[Events]", true) ||
                    (text.startsWith("[") && text.lineSequence().any { it.trim().equals("[Events]", true) }) ||
                    text.startsWith("Dialogue:", true) -> {
                var start = 1
                var end = 2
                var content = 9
                for (line in text.lineSequence()) {
                    if (line.startsWith("Format:", true)) {
                        val fields = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                        if ("start" in fields && "end" in fields && fields.last() == "text") {
                            start = fields.indexOf("start")
                            end = fields.indexOf("end")
                            content = fields.lastIndex
                        }
                    }
                    if (!line.startsWith("Dialogue:", true)) continue
                    val fields = line.substringAfter(':').split(',', limit = content + 1)
                    if (fields.size <= maxOf(start, end, content)) continue
                    val value = fields[content].replace(assStyle, "").replace("\\N", "\n")
                        .replace("\\n", "\n").replace("\\h", " ")
                    add(millis(fields[start]), millis(fields[end]), value)
                }
            }
            else -> {
                var from: Long? = null
                var to: Long? = null
                val lines = StringBuilder()
                fun finish() {
                    if (from != null) {
                        val value = lines.toString().replace(html, "").replace("&lt;", "<")
                            .replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&")
                        add(from, to, value)
                    }
                    from = null
                    lines.setLength(0)
                }
                for (line in text.lineSequence()) {
                    if (line.isBlank()) { finish(); continue }
                    val m = if ("-->" in line) range.matchEntire(line) else null
                    if (m != null) {
                        finish()
                        from = millis(m.groupValues[1])
                        to = millis(m.groupValues[2])
                    } else if (from != null) lines.appendLine(line)
                }
                finish()
            }
        }
        require(result.isNotEmpty()) { "没有可用字幕，请检查文件格式和时间轴" }
        return result.sortedBy { it.start }
    }

    fun format(timeMs: Long): String = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
        timeMs / 3600000, timeMs / 60000 % 60, timeMs / 1000 % 60, timeMs % 1000)

    fun render(cues: List<Cue>, bcc: Boolean): String {
        if (!bcc) return buildString {
            cues.forEachIndexed { index, cue ->
                append(index + 1).append("\r\n")
                append(format(cue.start)).append(" --> ").append(format(cue.end)).append("\r\n")
                // SRT 中空行会结束当前条目，直接写入会丢掉后半段正文。
                val body = cue.text.lineSequence().filterNot { it.isBlank() }.joinToString("\r\n")
                append(body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
                    .append("\r\n\r\n")
            }
        }
        val body = JSONArray()
        for (c in cues) body.put(JSONObject().put("from", c.start / 1000.0).put("to", c.end / 1000.0)
            .put("location", 2).put("content", c.text))
        return JSONObject().put("body", body).put("font_size", 0.4).put("font_color", "#FFFFFF")
            .put("background_alpha", 0.5).put("background_color", "#000000").put("Stroke", "none").toString()
    }
}

/** 预计算区间终点前缀最大值，可在二分查找后向前找出重叠字幕。 */
internal class SubtitleTrack(val cues: List<Cue>) {
    private val ends = LongArray(cues.size).also { a ->
        for (i in a.indices) a[i] = maxOf(cues[i].end, if (i == 0) 0L else a[i - 1])
    }
    fun at(ms: Long): String {
        var left = 0
        var right = cues.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (cues[mid].start <= ms) left = mid + 1 else right = mid
        }
        val visible = ArrayList<String>(2)
        var i = left - 1
        while (i >= 0 && ends[i] > ms && visible.size < 3) {
            if (cues[i].end > ms) visible.add(cues[i].text)
            i--
        }
        return visible.asReversed().joinToString("\n")
    }
}
