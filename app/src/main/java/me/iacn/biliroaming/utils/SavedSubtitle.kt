package me.iacn.biliroaming.utils

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** 只在用户主动选择记忆时保存一份，不保留文件访问权限或原始路径。 */
internal object SavedSubtitle {
    private fun file(dir: File) = AtomicFile(File(dir, "br-local-subtitle-v1"))

    @Synchronized fun save(dir: File, video: String, cues: List<Cue>) {
        require(video.isNotBlank() && video != "0" && cues.size in 1..50000)
        val target = file(dir)
        val stream = target.startWrite()
        try {
            val out = DataOutputStream(stream.buffered())
            out.writeUTF(video)
            out.writeInt(cues.size)
            for (cue in cues) {
                out.writeLong(cue.start)
                out.writeLong(cue.end)
                out.writeUTF(cue.text)
            }
            out.flush()
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    @Synchronized fun read(dir: File, video: String): List<Cue>? {
        val target = file(dir)
        val input = try { target.openRead() } catch (_: java.io.FileNotFoundException) { return null }
        return DataInputStream(input.buffered()).use { data ->
            if (data.readUTF() != video) return null
            val size = data.readInt()
            require(size in 1..50000)
            var total = 0
            var previous = 0L
            List(size) {
                val cue = Cue(data.readLong(), data.readLong(), data.readUTF())
                total += cue.text.length
                require(total <= 4194304 && cue.text.length in 1..8192 &&
                    cue.start >= previous && cue.end > cue.start && cue.end <= 604800000L)
                previous = cue.start
                cue
            }
        }
    }

    @Synchronized fun forget(dir: File) {
        val target = file(dir)
        target.delete()
        check(!target.baseFile.exists())
    }
}
