package me.iacn.biliroaming

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.documentfile.provider.DocumentFile
import me.iacn.biliroaming.utils.Log
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer

internal object CachedMp4 {
    fun export(context: Context, page: File, root: DocumentFile) {
        val meta = JSONObject(page.resolve("entry.json").readText())
        check(meta.optBoolean("is_completed", true))
        val tag = meta.optString("type_tag")
        val dirs = page.listFiles().orEmpty().filter { it.resolve("video.m4s").isFile }
        val dir = dirs.firstOrNull { it.name == tag } ?: dirs.single()
        val video = dir.resolve("video.m4s")
        val audio = dir.resolve("audio.m4s")
        check(video.length() > 0 && audio.length() > 0)
        val title = meta.optString("title").ifBlank { page.parentFile!!.name }
        val part = meta.optJSONObject("page_data")?.optString("part").orEmpty()
        val name = listOf(title, part).filter { it.isNotBlank() }.distinct().joinToString(" - ")
            .map { if (it < ' ' || it in "\\/:*?\"<>|") '_' else it }.joinToString("")
            .take(58).trim(' ', '.').ifBlank { "video" } + "-" + page.name.take(20)
        // SAF providers need not be seekable. Finalize and verify locally before creating a document.
        val tmp = File.createTempFile("br-video-", ".mp4", context.cacheDir)
        try {
            mux(video, audio, tmp)
            val checkFile = MediaExtractor()
            try {
                checkFile.setDataSource(tmp.path)
                check(checkFile.trackCount == 2)
                val expected = meta.optLong("total_time_milli")
                for (i in 0..1) {
                    val format = checkFile.getTrackFormat(i)
                    val ms = format.getLong(MediaFormat.KEY_DURATION) / 1000
                    check(ms > 0 && (expected <= 0 || ms + 2500 >= expected))
                    Log.d("CachedMp4: track=$i durationMs=$ms")
                }
            } finally { checkFile.release() }
            var filename = "$name.mp4"
            var n = 1
            while (root.findFile(filename) != null) filename = "$name (${n++}).mp4"
            val doc = checkNotNull(root.createFile("video/mp4", filename))
            try {
                val bytes = checkNotNull(context.contentResolver.openOutputStream(doc.uri)).use { out ->
                    tmp.inputStream().use { it.copyTo(out, 256 * 1024) }
                }
                check(bytes == tmp.length())
                check(doc.length().let { it == 0L || it == bytes })
                Log.d("CachedMp4: bytes=$bytes")
            } catch (e: Exception) {
                runCatching { doc.delete() }
                throw e
            }
        } finally { tmp.delete() }
    }

    private fun mux(video: File, audio: File, target: File) {
        val inputs = listOf(MediaExtractor(), MediaExtractor())
        try {
            val writer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                var capacity = 4 * 1024 * 1024
                val tracks = inputs.mapIndexed { i, input ->
                    input.setDataSource(if (i == 0) video.path else audio.path)
                    val prefix = if (i == 0) "video/" else "audio/"
                    val index = (0 until input.trackCount).first {
                        input.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
                    }
                    input.selectTrack(index)
                    check(input.sampleTime >= 0)
                    val format = input.getTrackFormat(index)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                        capacity = maxOf(capacity, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    if (i == 0 && format.containsKey(MediaFormat.KEY_ROTATION))
                        writer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
                    writer.addTrack(format)
                }
                val buffer = ByteBuffer.allocateDirect(capacity.coerceAtMost(32 * 1024 * 1024))
                val info = MediaCodec.BufferInfo()
                writer.start()
                while (true) {
                    val v = inputs[0].sampleTime
                    val a = inputs[1].sampleTime
                    if (v < 0 && a < 0) break
                    val i = if (a < 0 || (v >= 0 && v <= a)) 0 else 1
                    val input = inputs[i]
                    val flags = input.sampleFlags
                    check(flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0)
                    buffer.clear()
                    val size = input.readSampleData(buffer, 0)
                    check(size > 0 && size <= buffer.capacity())
                    info.set(0, size, input.sampleTime, if (flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                        MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    writer.writeSampleData(tracks[i], buffer, info)
                    input.advance()
                }
                writer.stop()
            } finally { writer.release() }
        } finally { inputs.forEach { it.release() } }
    }
}
