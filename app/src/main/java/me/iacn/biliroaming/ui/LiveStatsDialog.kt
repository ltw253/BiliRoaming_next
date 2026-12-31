package me.iacn.biliroaming.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import me.iacn.biliroaming.R
import me.iacn.biliroaming.hook.LiveStatsSnapshot
import me.iacn.biliroaming.utils.addModuleAssets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放器实时统计面板（直播 / 视频共用，类似网页版右键「视频统计信息」）。
 *
 * 每 500ms 读取一次 [LiveStatsSnapshot]，刷新编码模式、分辨率、码率、
 * 音频码率、CDN 服务器等字段；关闭对话框即停止刷新。
 */
internal class LiveStatsDialog(
    private val activity: Activity,
    private val title: String = "直播统计信息",
    private val emptyStatus: String = "正在获取直播播放器信息…",
    private val provider: () -> LiveStatsSnapshot,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val rows = ArrayList<Row>()

    private lateinit var shell: MaterialDialogShell
    private lateinit var t: MaterialThemeHelper
    private lateinit var statusView: TextView

    private var running = false
    private var shown = false
    private var lastHasPlayer = false

    private class Row(val key: String, val label: String, val valueView: TextView)

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            if (activity.isFinishing || activity.isDestroyed) {
                runCatching { shell.dialog.dismiss() }
                return
            }
            refresh()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private var landscape = false

    fun show() {
        activity.addModuleAssets()
        val decor = activity.window.decorView
        landscape = if (decor.width > 0 && decor.height > 0) decor.width > decor.height
            else activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val factory = MaterialDialogFactory(
            activity,
            MaterialThemeHelper(activity, activity),
            maxCardWidthDp = if (landscape) 760 else 400,
            // 横屏（全屏直播）可用高度较矮，放宽卡片高度上限并改用多列排布。
            maxHeightFraction = if (landscape) 0.97f else 0.9f,
        )
        shell = factory.createScaffold(title)
        t = shell.t
        val context = shell.dialog.context

        statusView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            setPadding(t.dp(24), 0, t.dp(24), t.dp(8))
        }
        val list = factory.createListContainer(context, t)
        if (landscape) {
            val header = shell.titleView.parent as LinearLayout
            header.orientation = LinearLayout.HORIZONTAL
            header.gravity = Gravity.CENTER_VERTICAL
            header.setPadding(t.dp(20), t.dp(12), t.dp(20), t.dp(10))
            shell.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            shell.titleView.layoutParams = LinearLayout.LayoutParams(-2, -2)
            statusView.setPadding(t.dp(8), 0, 0, 0)
            statusView.gravity = Gravity.END
            statusView.maxLines = 1
            statusView.ellipsize = TextUtils.TruncateAt.END
            header.addView(statusView, LinearLayout.LayoutParams(0, -2, 1f))

            val root = shell.card.parent as ViewGroup
            root.setPadding(t.dp(16), t.dp(8), t.dp(16), t.dp(8))
            list.setPadding(t.dp(10), 0, t.dp(10), t.dp(4))
            val usable = (decor.width / context.resources.displayMetrics.density - 48f)
                .coerceAtMost(740f) / context.resources.configuration.fontScale
            val columns = when {
                usable >= 600f -> 3
                usable >= 410f -> 2
                else -> 1
            }
            val labels = ROW_SPECS.toMap()
            fun line(keys: List<String>) {
                val group = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                keys.forEach { key ->
                    group.addView(buildRow(context, key, labels.getValue(key), compact = true),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                list.addView(group, LinearLayout.LayoutParams(-1, -2))
            }
            val short = listOf("qn", "codec", "resolution", "fps", "bitrate",
                "audio_bitrate", "drop", "cache", "speed")
            short.chunked(columns).forEach { line(it) }
            listOf("audio_codec", "format", "decoder", "cdn")
                .chunked(if (columns == 3) 2 else 1).forEach { line(it) }

            // Use the actual dialog viewport. Only the statistics scroll; actions stay visible.
            shell.card.addView(ScrollView(context).apply {
                isFillViewport = false
                addView(list, ViewGroup.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(-1, -2, 1f))
        } else {
            shell.addFixed(statusView)
            ROW_SPECS.forEach { (key, label) ->
                list.addView(buildRow(context, key, label, compact = false),
                    LinearLayout.LayoutParams(-1, -2))
            }
            shell.addListContent(list, minContentHeightPx = t.dp(520))
        }
        shell.addButtons(
            positiveText = "关闭",
            onPositive = { shell.dialog.dismiss() },
            neutralText = "复制",
            onNeutral = { copyStats() },
        )
        shell.dialog.setOnDismissListener { stop() }

        // 用首帧真实数据预先填充，避免 show() 时卡片按占位文字测高导致后续内容被裁剪。
        applySnapshot(runCatching { provider() }.getOrNull() ?: LiveStatsSnapshot())
        shell.show()
        if (landscape) {
            shell.card.layoutParams = shell.card.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        }
        shown = true
        start()
    }

    /** 构建一行「标签 + 数值」；compact 用于横屏多列布局，长字段按需换行。 */
    private fun buildRow(
        context: Context,
        key: String,
        label: String,
        compact: Boolean,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val horizontal = if (compact) 10 else 24
            val vertical = if (compact) 3 else 6
            setPadding(t.dp(horizontal), t.dp(vertical), t.dp(horizontal), t.dp(vertical))
            minimumHeight = t.dp(if (compact) 30 else 36)
        }
        val labelView = TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            layoutParams = LinearLayout.LayoutParams(
                if (compact) ViewGroup.LayoutParams.WRAP_CONTENT else t.dp(84),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            maxLines = 1
            if (compact) setPadding(0, 0, t.dp(8), 0)
        }
        val valueView = TextView(context).apply {
            text = "—"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (compact) {
                setHorizontallyScrolling(false)
                if (key == "qn" || key == "resolution") typeface = t.mediumTypeface()
            }
        }
        row.addView(labelView)
        row.addView(valueView)
        rows += Row(key, label, valueView)
        return row
    }

    private fun start() {
        if (running) return
        running = true
        handler.post(ticker)
    }

    private fun stop() {
        running = false
        handler.removeCallbacks(ticker)
    }

    private fun refresh() {
        val snapshot = runCatching { provider() }.getOrNull() ?: LiveStatsSnapshot()
        val hadPlayer = lastHasPlayer
        applySnapshot(snapshot)
        if (!landscape && shown && snapshot.hasPlayer != hadPlayer) {
            // 播放器从「未就绪」变为「已就绪」时重新量一次高度，避免状态变化后卡片尺寸不合适。
            shell.dialog.window?.decorView?.post { runCatching { shell.refreshHeight() } }
        }
    }

    private fun applySnapshot(snapshot: LiveStatsSnapshot) {
        lastHasPlayer = snapshot.hasPlayer
        val time = timeFormat.format(Date())
        statusView.text = if (snapshot.hasPlayer) {
            val kernel = snapshot.playerName?.takeIf { it.isNotBlank() } ?: "IJK"
            "$kernel · 实时刷新中（${REFRESH_INTERVAL_MS / 1000.0} 秒/次）· $time"
        } else {
            "$emptyStatus · $time"
        }
        rows.forEach { row ->
            val value = rowText(row.key, snapshot)
            if (row.valueView.text.toString() != value) row.valueView.text = value
        }
    }

    private fun rowText(key: String, s: LiveStatsSnapshot): String = when (key) {
        "qn" -> qnText(s)
        "codec" -> listOfNotNull(s.codecName, s.decodeMode).joinToString(" · ").ifBlank { "—" }
        "decoder" -> s.decoderImpl?.takeIf { it.isNotBlank() } ?: "—"
        "resolution" -> if (s.width > 0 && s.height > 0) "${s.width} × ${s.height}" else "—"
        "fps" -> fpsText(s.fps)
        "bitrate" -> kbpsText(s.totalBitrateBps)
        "audio_bitrate" -> kbpsText(s.audioBitrateBps)
        "audio_codec" -> audioText(s)
        "format" -> formatText(s)
        "cdn" -> s.cdnHost ?: "—"
        "drop" -> if (s.hasPlayer) dropText(s.dropRate) else "—"
        "cache" -> msText(s.cacheMs)
        "speed" -> kbpsText(s.netSpeedBps)
        else -> "—"
    }

    private fun qnText(s: LiveStatsSnapshot): String {
        val qn = s.qn
        val label = s.qnDesc?.takeIf { it.isNotBlank() } ?: when (qn) {
            30000 -> "杜比"
            20000 -> "4K"
            10000 -> "原画"
            400 -> "蓝光"
            250 -> "超清"
            150 -> "高清"
            80 -> "流畅"
            else -> null
        }
        return when {
            label != null && qn > 0 -> "$label ($qn)"
            label != null -> label
            qn > 0 -> qn.toString()
            else -> "—"
        }
    }

    private fun fpsText(fps: Float): String {
        if (fps.isNaN() || fps <= 0f) return "—"
        return if (kotlin.math.abs(fps - fps.toInt()) < 0.05f) "${fps.toInt()} fps"
        else String.format(Locale.US, "%.1f fps", fps)
    }

    private fun kbpsText(bps: Long): String {
        if (bps <= 0L) return "—"
        val kbps = bps / 1000.0
        return if (kbps >= 100.0) String.format(Locale.US, "%,.0f kbps", kbps)
        else String.format(Locale.US, "%.1f kbps", kbps)
    }

    private fun audioText(s: LiveStatsSnapshot): String {
        val parts = ArrayList<String>()
        s.audioCodec?.takeIf { it.isNotBlank() }?.let { parts += audioCodecLabel(it) }
        if (s.sampleRate > 0) {
            parts += if (s.sampleRate % 1000 == 0) "${s.sampleRate / 1000} kHz"
            else String.format(Locale.US, "%.1f kHz", s.sampleRate / 1000f)
        }
        s.channelLayout?.takeIf { it.isNotBlank() }?.let { parts += channelLabel(it) }
        return parts.joinToString(" · ").ifBlank { "—" }
    }

    private fun audioCodecLabel(raw: String): String {
        val name = raw.trim().lowercase(Locale.ROOT)
        return when {
            name == "aac" || name.startsWith("mp4a") -> "AAC"
            name.startsWith("mp3") -> "MP3"
            name == "opus" -> "Opus"
            name == "flac" -> "FLAC"
            name == "ac3" -> "AC-3"
            name == "eac3" -> "E-AC-3"
            name.startsWith("pcm") -> "PCM"
            else -> raw.uppercase(Locale.ROOT)
        }
    }

    private fun channelLabel(raw: String): String {
        val name = raw.trim().lowercase(Locale.ROOT)
        return when (name) {
            "mono", "1", "1 channels" -> "单声道"
            "stereo", "2", "2 channels" -> "立体声"
            else -> raw
        }
    }

    private fun formatText(s: LiveStatsSnapshot): String {
        val raw = s.format?.takeIf { it.isNotBlank() } ?: return "—"
        return when (raw.trim().lowercase(Locale.ROOT)) {
            "flv", "http_stream" -> "FLV"
            "ts" -> "HLS (TS)"
            "fmp4" -> "HLS (fMP4)"
            "hls", "http_hls", "m3u8" -> "HLS"
            else -> raw.uppercase(Locale.ROOT)
        }
    }

    private fun dropText(rate: Float): String {
        if (rate.isNaN()) return "—"
        val percent = if (rate in 0f..1f) rate * 100f else rate
        return String.format(Locale.US, "%.2f%%", percent)
    }

    private fun msText(ms: Long): String {
        if (ms <= 0L) return "—"
        return if (ms >= 1000L) String.format(Locale.US, "%.2f s", ms / 1000.0)
        else "$ms ms"
    }

    private fun copyStats() {
        val text = buildString {
            appendLine(title)
            ROW_SPECS.forEach { (key, label) ->
                appendLine("$label: ${rows.first { it.key == key }.valueView.text}")
            }
        }
        runCatching {
            val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText(title, text.trimEnd()))
            Toast.makeText(activity, "已复制统计信息", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 500L
        private val ROW_SPECS = listOf(
            "qn" to "清晰度",
            "codec" to "编码模式",
            "decoder" to "解码器",
            "resolution" to "分辨率",
            "fps" to "帧率",
            "bitrate" to "实时码率",
            "audio_bitrate" to "音频码率",
            "audio_codec" to "音频编码",
            "format" to "封装格式",
            "cdn" to "CDN 服务器",
            "drop" to "丢帧率",
            "cache" to "缓存时长",
            "speed" to "下载速度",
        )
    }
}
