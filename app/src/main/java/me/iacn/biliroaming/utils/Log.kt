@file:Suppress("unused")

package me.iacn.biliroaming.utils

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import de.robv.android.xposed.XposedBridge
import me.iacn.biliroaming.BiliBiliPackage
import me.iacn.biliroaming.Constant.TAG
import android.util.Log as ALog
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

object Log {

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var toast: Toast? = null

    @Volatile
    var fileLoggingEnabled = false

    private val fileLock = Any()
    private var fileWriter: FileOutputStream? = null

    /** [dThrottled] 每个调用点的上次输出时间（key 为固定调用点标识，因此有界）。 */
    private val throttledLastAt = ConcurrentHashMap<Any, Long>()

    fun toast(msg: String, force: Boolean = false, duration: Int = Toast.LENGTH_SHORT, alsoLog: Boolean = true) {
        if (!force && !sPrefs.getBoolean("show_info", true)) return
        handler.post {
            val inst = runCatchingOrNull { BiliBiliPackage.instance } ?: return@post
            inst.toastHelperClass?.runCatchingOrNull {
                callStaticMethod(inst.cancelShowToast())
                callStaticMethod(
                    inst.showToast(),
                    currentContext,
                    "哔哩漫游：$msg",
                    duration
                )
                Unit
            } ?: run {
                toast?.cancel()
                toast = Toast.makeText(currentContext, "", duration).apply {
                    setText("哔哩漫游：$msg")
                    show()
                }
            }
        }
        if (alsoLog) w(msg)
    }

private val pendingBuffer = StringBuilder()

private fun writeToFile(level: String, str: String) {
    // 低成本判断：fileLoggingEnabled 在启动时一次性确定，热路径不再读 SharedPreferences
    if (!fileLoggingEnabled) return
    runCatchingOrNull {
        synchronized(pendingBuffer) {
            // Bound memory even when shared storage is stalled.
            if (pendingBuffer.length >= 256 * 1024) return@synchronized
            pendingBuffer.append("[$level] ").append(System.currentTimeMillis()).append(": ")
                .append(str).append("\n")
        }
    }
}

private fun flushBufferLocked() {
    val data = synchronized(pendingBuffer) {
        if (pendingBuffer.isEmpty()) return
        pendingBuffer.toString().also { pendingBuffer.setLength(0) }
    }
    val file = logFile
    if (!file.exists()) {
        file.parentFile?.mkdirs()
        file.createNewFile()
    }
    if (file.length() > MAX_LOG_FILE_SIZE) {
        val old = oldLogFile
        if (old.exists()) old.delete()
        file.renameTo(old)
        file.createNewFile()
        runCatching { fileWriter?.close() }
        fileWriter = null
    }
    val out = fileWriter ?: FileOutputStream(file, true).also { fileWriter = it }
    out.write(data.toByteArray())
    out.flush()
}

@JvmStatic
fun flushPendingLog() = synchronized(fileLock) { runCatching { flushBufferLocked() } }

    /** 仅在启用文件日志时启动。不在 UI 线程访问存储，卡顿期间最多挂一个探针。 */
    private var flushScheduled = false

    fun startPeriodicFlush() {
        if (flushScheduled) return
        flushScheduled = true
        kotlin.concurrent.thread(name = "BR-log", isDaemon = true) {
            val pending = java.util.concurrent.atomic.AtomicBoolean()
            var sentAt = 0L
            var reported = false
            while (fileLoggingEnabled) {
                val now = SystemClock.uptimeMillis()
                if (pending.compareAndSet(false, true)) {
                    if (reported) d("MainStall: recovered")
                    reported = false
                    sentAt = now
                    handler.post { pending.set(false) }
                } else if (!reported && now - sentAt >= 3000L) {
                    val stack = handler.looper.thread.stackTrace.take(24)
                    if (pending.get()) {
                        d("MainStall: ${now - sentAt}ms\n${stack.joinToString("\n")}")
                        reported = true
                    }
                }
                flushPendingLog()
                Thread.sleep(1500L)
            }
        }
    }

    @JvmStatic
    private fun doLog(
        f: (String, String) -> Int,
        level: String,
        obj: Any?,
        toXposed: Boolean = false
    ) {
        val str = if (obj is Throwable) ALog.getStackTraceString(obj) else obj.toString()

        if (str.length > maxLength) {
            val chunkCount: Int = str.length / maxLength
            for (i in 0..chunkCount) {
                val max: Int = maxLength * (i + 1)
                if (max >= str.length) {
                    doLog(f, level, str.substring(maxLength * i))
                } else {
                    doLog(f, level, str.substring(maxLength * i, max))
                }
            }
        } else {
            f(TAG, str)
            if (toXposed)
                XposedBridge.log("$TAG : $str")
            writeToFile(level, str)
        }
    }

    @JvmStatic
    fun d(obj: Any?) {
        doLog(ALog::d, "D", obj)
    }

    /**
     * 仅在热路径可能被高频触发的调试日志使用：同一调用点 1 秒内只输出一次。
     *
     * 存在的意义：`writeToFile` 每条日志都会经 [shouldSaveLog] 读 2 次 sPrefs
     * （MODE_MULTI_PROCESS 下还有文件 stat），高频日志即高频 IO。这里不改变全局日志行为，
     * 也不静默任何日志，只做「同一位置的重复日志合并」。
     *
     * @param key 固定调用点标识（必须是常量/单例，例如字符串字面量）。**不要**传消息内容，
     *            否则 [throttledLastAt] 会随内容增长；key 数量与调用点数量一致即有界。
     * @param obj 日志对象（与 [d] 相同，字符串会在调用前拼好，故只用于低频日志点）。
     * @param intervalMs 允许同一 key 输出的最小间隔，默认 1 秒。
     */
    @JvmStatic
    fun dThrottled(key: Any, obj: Any?, intervalMs: Long = 1000L) {
        val now = SystemClock.uptimeMillis()
        val last = throttledLastAt[key]
        if (last != null && now - last < intervalMs) return
        throttledLastAt[key] = now
        d(obj)
    }

    @JvmStatic
    fun i(obj: Any?) {
        doLog(ALog::i, "I", obj)
    }

    @JvmStatic
    fun e(obj: Any?) {
        doLog(ALog::e, "E", obj, true)
    }

    @JvmStatic
    fun v(obj: Any?) {
        doLog(ALog::v, "V", obj)
    }

    @JvmStatic
    fun w(obj: Any?) {
        doLog(ALog::w, "W", obj)
    }

    private const val maxLength = 3000
    private const val MAX_LOG_FILE_SIZE = 4L * 1024 * 1024
}
