package me.iacn.biliroaming.hook

import me.iacn.biliroaming.network.AiSubtitleTranslator

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** 粉版 9230300 的 Gemini 详情播放器。仅在用户打开相应选项时安装。 */
class PlayerToolsHook(loader: ClassLoader) : BaseHook(loader) {
    companion object {
        private const val DETAIL = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"
        private const val OPEN = 0x43a1
        private const val SAVE = 0x43a2
        private val sessions = WeakHashMap<Activity, Session>()
        private val main = Handler(Looper.getMainLooper())

        fun timeActions(activity: Activity, text: CharSequence): List<Pair<String, () -> Unit>> {
            if (!sPrefs.getBoolean("time_airborne", false)) return emptyList()
            val session = sessions[activity] ?: return emptyList()
            val key = session.key() ?: return emptyList()
            return TimePoint.extract(text, session.duration()).map { ms ->
                TimePoint.label(ms) to { session.seek(key, ms) }
            }
        }

        private fun Context.activity(): Activity? {
            var c: Context = this
            repeat(12) {
                if (c is Activity) return c as Activity
                c = (c as? ContextWrapper)?.baseContext ?: return null
            }
            return null
        }
    }

    override fun startHook() {
        val files = sPrefs.getBoolean("subtitle_import_save", false)
        val tools = files || AiSubtitleTranslator.enabled()
        val sponsor = sPrefs.getBoolean("sponsor_block", false)
        if (!tools && !sponsor && !sPrefs.getBoolean("time_airborne", false)) return
        val activity = mClassLoader.loadClass(DETAIL)
        val source = mClassLoader.loadClass("com.bilibili.app.gemini.player.feature.snapshot.f")
        check(source.getDeclaredField("o").type.name == "tv.danmaku.biliplayerv2.service.IPlayerCoreService")
        check(source.getDeclaredField("s").type.name == "tv.danmaku.biliplayerv2.service.IPlayDirector")
        source.hookAfterAllMethods("onStart") { p ->
            val owner = p.thisObject ?: return@hookAfterAllMethods
            val ctx = owner.getObjectFieldOrNull("q") as? Context ?: return@hookAfterAllMethods
            val a = ctx.activity()
            if (a == null || !activity.isInstance(a)) return@hookAfterAllMethods
            main.post {
                if (a.isFinishing || a.isDestroyed) return@post
                val session = sessions.getOrPut(a) { Session(a) }
                session.owner = WeakReference(owner)
                Log.d("PlayerTools: 绑定详情播放器")
                if (tools) session.bindControl()
                if (sponsor) session.bindSponsor()
            }
        }
        source.hookBeforeAllMethods("onStop") { p ->
            val owner = p.thisObject
            main.post {
                sessions.values.firstOrNull { it.owner.get() === owner }?.detach()
            }
        }
        activity.hookBeforeMethod("onDestroy") { p ->
            sessions.remove(p.thisObject as? Activity)?.close()
        }
        if (files) installFiles(activity)
    }

    private fun installFiles(activity: Class<*>) {
        activity.hookBeforeMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java) { p ->
            val a = p.thisObject as? Activity ?: return@hookBeforeMethod
            val code = p.args[0] as? Int ?: return@hookBeforeMethod
            val uri = if (p.args[1] == Activity.RESULT_OK) (p.args[2] as? Intent)?.data else null
            // 仍将回调交给宿主，避免跳过 FragmentActivity 的请求清理。
            sessions[a]?.complete(code, uri)
        }
        activity.hookAfterMethod("onConfigurationChanged", android.content.res.Configuration::class.java) { p ->
            val a = p.thisObject as? Activity ?: return@hookAfterMethod
            sessions[a]?.bindControl()
        }
        for (suffix in listOf("b", "e")) {
            val widget = "com.bilibili.playerbizcommonv2.widget.subtitle.$suffix".findClassOrNull(mClassLoader)
            widget?.hookAfterMethod("contentView", Context::class.java) { p ->
                val view = p.result as? View ?: return@hookAfterMethod
                val a = view.context.activity() ?: return@hookAfterMethod
                if (!activity.isInstance(a) || view.parent != null) return@hookAfterMethod
                val wrapper = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
                wrapper.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
                wrapper.addView(TextView(a).apply {
                    text = "导入及保存字幕"
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setBackgroundColor(0xdd26262b.toInt())
                    setOnClickListener { sessions[a]?.menu() }
                }, -1, (48 * a.resources.displayMetrics.density).toInt())
                p.result = wrapper
            }
        }
    }

    private class Session(activity: Activity) {
        private val screen = WeakReference(activity)
        var owner = WeakReference<Any>(null)
        private val scope = MainScope()
        private var pending: FileAction? = null
        private var caption = WeakReference<TextView>(null)
        private var entry = WeakReference<View>(null)
        private var track: SubtitleTrack? = null
        private var trackKey: String? = null
        private var render: Job? = null
        private var binding: Job? = null
        private var restore: Job? = null
        private var lastVideo: String? = null
        private val core get() = owner.get()?.getObjectFieldOrNull("o")
        private val layer get() = owner.get()?.getObjectFieldOrNull("p")

        private var sponsorJob: Job? = null
        private var sponsorPart: SponsorSegments.Part? = null
        private val skipped = mutableSetOf<SponsorSegments.Span>()
        private fun currentPart(): SponsorSegments.Part? {
            val params = owner.get()?.getObjectFieldOrNull("s")
                ?.callMethodOrNull("getCurrentPlayableParams") ?: return null
            val report = params.callMethodOrNull("getReportCommonParams") ?: return null
            if (((report.callMethodOrNull("getSeasonId") as? Long) ?: 0L) > 0) return null
            val cid = report.callMethodOrNull("getCid") as? Long ?: return null
            val aid = report.callMethodOrNull("getAvid") as? Long ?: return null
            if (cid <= 0 || aid !in 1L until (1L shl 51)) return null
            return SponsorSegments.Part(av2bv(aid), cid)
        }

        fun bindSponsor() {
            sponsorJob?.cancel()
            sponsorJob = scope.launch {
                var loaded: SponsorSegments.Part? = null
                var ranges = emptyList<SponsorSegments.Span>()
                var previous = -1
                while (isActive && owner.get() != null) {
                    delay(if (ranges.isEmpty()) 1000L else 300L)
                    if (screen.get()?.hasWindowFocus() != true) continue
                    val length = duration()
                    if (length <= 0) continue
                    val part = currentPart() ?: continue
                    if (part != loaded) {
                        previous = -1
                        if (part != sponsorPart) {
                            sponsorPart = part
                            skipped.clear()
                        }
                        ranges = withContext(Dispatchers.IO) {
                            runCatching { SponsorSegments.load(part, length) }.getOrElse {
                                Log.d("SponsorBlock: unavailable ${it.javaClass.simpleName}")
                                emptyList()
                            }
                        }
                        loaded = part
                        Log.d("SponsorBlock: segments=${ranges.size}")
                        continue
                    }
                    if (ranges.isEmpty()) continue
                    val pos = core?.callMethodOrNull("getCurrentPosition") as? Int ?: continue
                    val advancing = previous >= 0 && pos > previous
                    previous = pos
                    if (!advancing) continue
                    val span = ranges.firstOrNull { pos >= it.start && pos < it.end - 250 } ?: continue
                    if (span in skipped || span.end >= length || currentPart() != part) continue
                    val id = key() ?: continue
                    skipped += span
                    seek(id, span.end)
                }
            }
        }

        fun key() = owner.get()?.getObjectFieldOrNull("s")?.callMethodOrNull("getCurrentPlayableParams")
            ?.callMethodOrNull("id")?.toString()?.takeIf { it.isNotBlank() }
        fun duration() = (core?.callMethodOrNull("getDuration") as? Int) ?: 0
        private fun notify(text: String) {
            screen.get()?.let { Toast.makeText(it, text, Toast.LENGTH_SHORT).show() }
        }
        fun seek(key: String, ms: Int) {
            if (key != key() || ms !in 0 until duration()) return notify("视频已切换或时间超出范围")
            runCatching {
                val service = checkNotNull(core)
                service.callMethod("seekTo", ms, false)
                Log.d("PlayerTools: 跳转 $ms ms")
            }.onFailure { notify("当前播放器不支持跳转") }
        }
        private fun controls(a: Activity): FrameLayout? {
            val id = getId("control_container")
            if (id == 0) return null
            val view = a.findViewById<FrameLayout>(id) ?: return null
            return view.takeIf { it.javaClass.name.endsWith(".ControlContainer") }
        }
        fun bindControl() {
            restore?.cancel()
            restore = scope.launch {
                val dir = screen.get()?.noBackupFilesDir ?: return@launch
                while (isActive && owner.get() != null) {
                    val video = key()
                    if (video != null && video != "0" && duration() > 0 && video != lastVideo) {
                        lastVideo = video
                        val cached = if (trackKey == video) track else null
                        if (cached != null) display(video, cached)
                        else {
                            clearTrack()
                              val saved = if (!sPrefs.getBoolean("subtitle_import_save", false)) null else withContext(Dispatchers.IO) {
                                runCatching { SavedSubtitle.read(dir, video)?.let(::SubtitleTrack) }.getOrNull()
                            }
                            if (saved != null && key() == video && track == null) display(video, saved)
                        }
                    }
                    delay(1000)
                }
            }
            binding?.cancel()
            binding = scope.launch {
                repeat(12) {
                    delay(320)
                    val a = screen.get() ?: return@launch
                    val control = controls(a) ?: return@repeat
                    val progress = findProgress(control) ?: return@repeat
                    if (entry.get() === progress) return@launch
                    progress.setOnLongClickListener {
                        // 同一手势的 ACTION_UP 不应再被详情页文本复制兜底消费。
                        CopyHook.commentGestureHandled = true
                        menu()
                        true
                    }
                    entry = WeakReference(progress)
                    Log.d("PlayerTools: 已绑定长按进度时间")
                    return@launch
                }
            }
        }

        private fun findProgress(view: View): View? {
            if (view.javaClass.name.endsWith(".PlayerProgressTextWidget")) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                findProgress(view.getChildAt(i))?.let { return it }
            }
            return null
        }

        private data class FileAction(val code: Int, val video: String, val text: String? = null)

        fun menu() {
            val a = screen.get() ?: return
            val video = key() ?: return notify("请先开始播放视频")
            val active = track?.takeIf { trackKey == video }
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            val files = sPrefs.getBoolean("subtitle_import_save", false)
            if (files) actions += "导入本地字幕" to {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                requestFile(a, FileAction(OPEN, video), intent)
            }
            if (files && active != null) {
                actions += "保存为 SRT" to { save(video, active.cues, false) }
                actions += "保存为 BCC" to { save(video, active.cues, true) }
                actions += "记住本视频字幕（仅保留最近一份）" to {
                    if (video == key()) changeMemory(a, video, active)
                }
                actions += "关闭本地字幕" to { clearTrack() }
            }
            if (files) actions += "清除已记住的字幕" to { changeMemory(a, video, null) }
            if (!files && active != null) actions += "关闭翻译字幕" to { clearTrack() }
            val selected = layer?.callMethodOrNull("getMainSubtitle")
            val link = (selected?.callMethodOrNull("getSubtitleUrl") as? String).orEmpty()
            if (AiSubtitleTranslator.enabled() && link.isNotBlank() && "ai_translate=" !in link) {
                actions += "AI 翻译当前 CC 字幕" to {
                    AlertDialog.Builder(a).setTitle("翻译当前字幕？")
                        .setMessage("将当前字幕全文发送给已配置的翻译服务，可能产生费用。译文显示在画面上方。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("翻译") { _, _ -> saveOnline(video, link, null) }.show()
                    Unit
                }
            }
            if (actions.isEmpty()) return notify("请先开启原视频 CC 字幕")
            if (files && link.isNotBlank()) {
                actions += "保存当前 CC 字幕为 SRT" to { saveOnline(video, link, false) }
                actions += "保存当前 CC 字幕为 BCC" to { saveOnline(video, link, true) }
            }
            AlertDialog.Builder(a).setTitle("字幕文件")
                .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
                .setNegativeButton(android.R.string.cancel, null).show()
        }

        private fun changeMemory(a: Activity, video: String, data: SubtitleTrack?) {
            val dir = a.noBackupFilesDir
            scope.launch {
                val success = withContext(Dispatchers.IO) {
                    runCatching {
                        if (data == null) SavedSubtitle.forget(dir)
                        else SavedSubtitle.save(dir, video, data.cues)
                    }.isSuccess
                }
                notify(when {
                    !success -> "无法更新字幕记忆"
                    data == null -> "已清除字幕记忆"
                    else -> "已记住本视频字幕"
                })
            }
        }

        private fun requestFile(a: Activity, file: FileAction, intent: Intent) {
            if (pending != null) return
            pending = file
            try {
                a.startActivityForResult(intent, file.code)
            } catch (_: Exception) {
                pending = null
                notify("无法打开文件选择器")
            }
        }
        private fun save(video: String, cues: List<Cue>, bcc: Boolean) {
            scope.launch {
                val text = withContext(Dispatchers.Default) { SubtitleFile.render(cues, bcc) }
                val a = screen.get() ?: return@launch
                if (key() != video) return@launch notify("视频已切换")
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                    .format(java.util.Date())
                val name = "字幕-$stamp." + if (bcc) "bcc" else "srt"
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name)
                requestFile(a, FileAction(SAVE, video, text), intent)
            }
        }
        private var translating: Job? = null
        private var translation: SubtitleTrack? = null
        private fun saveOnline(video: String, link: String, bcc: Boolean?) {
            val url = SubtitleSource.https(link) ?: run {
                val source = Uri.parse(link)
                val name = source.host?.takeIf { it.matches(Regex("[a-zA-Z0-9.-]{1,80}")) } ?: "未知域名"
                return notify("不支持此字幕来源：$name")
            }
            if (bcc == null) {
                if (translating?.isActive == true) return notify("翻译进行中")
                if (key() != video || video == "0") return notify("视频已切换")
                notify("正在翻译 CC 字幕")
            }
            val job = scope.launch {
                val cues = withContext(Dispatchers.IO) {
                    runCatching {
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        try {
                            conn.instanceFollowRedirects = false
                            conn.connectTimeout = 6000
                            conn.readTimeout = 10000
                            check(conn.responseCode == 200)
                            conn.inputStream.use(SubtitleFile::read)
                        } finally { conn.disconnect() }
                    }.getOrNull()
                } ?: return@launch notify("无法读取当前字幕")
                if (bcc != null) return@launch save(video, cues, bcc)
                if (key() != video || !AiSubtitleTranslator.enabled()) return@launch
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val json = SubtitleFile.render(cues, true)
                        val translated = checkNotNull(AiSubtitleTranslator.translateSubtitleJson(json))
                        SubtitleTrack(SubtitleFile.parse(translated))
                    }.getOrNull()
                } ?: return@launch notify("翻译失败，已保留原字幕")
                if (key() != video || !AiSubtitleTranslator.enabled()) return@launch
                translation = result
                display(video, result)
                Log.d("PlayerTools: AI CC ready ${result.cues.size}")
            }
            if (bcc == null) translating = job
        }

        fun complete(code: Int, uri: Uri?): Boolean {
            val file = pending?.takeIf { it.code == code } ?: return false
            pending = null
            val context = screen.get()?.applicationContext ?: return true
            if (uri == null || uri.scheme != "content") return true
            scope.launch {
                try {
                    if (code == OPEN) {
                        val cues = withContext(Dispatchers.IO) {
                            checkNotNull(context.contentResolver.openInputStream(uri)).use(SubtitleFile::read)
                        }
                        if (file.video != key()) return@launch notify("视频已切换，取消导入")
                        display(file.video, SubtitleTrack(cues))
                        notify("已导入 ${cues.size} 条字幕")
                    } else {
                        withContext(Dispatchers.IO) {
                            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                                it.write(checkNotNull(file.text).toByteArray(Charsets.UTF_8))
                            }
                        }
                        notify("字幕已保存")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notify(if (code == OPEN) "无法导入，请检查字幕格式及大小（上限 4 MB）" else "保存失败，请检查文件权限")
                }
            }
            return true
        }

        private fun display(video: String, data: SubtitleTrack) {
            clearTrack()
            trackKey = video
            track = data
            render = scope.launch {
                val rect = Rect()
                while (isActive) {
                    val a = screen.get() ?: break
                    val current = key()
                    if (current != null && current != video) break
                    val container = controls(a)
                    val position = core?.callMethodOrNull("getCurrentPosition") as? Int
                    val text = if (current == video && a.hasWindowFocus() && container != null &&
                        container.getGlobalVisibleRect(rect) && position != null) data.at(position.toLong()) else ""
                    if (text.isBlank()) {
                        caption.get()?.visibility = View.GONE
                    } else {
                        val root = a.window.decorView as? FrameLayout ?: break
                        val label = caption.get()?.takeIf { it.parent === root } ?: TextView(a).apply {
                            gravity = Gravity.CENTER
                            setTextColor(Color.WHITE)
                            setShadowLayer(4f, 1f, 1f, Color.BLACK)
                            setBackgroundColor(0x88000000.toInt())
                            setPadding(12, 5, 12, 5)
                            textSize = 16f
                            maxLines = 4
                            root.addView(this, FrameLayout.LayoutParams(-2, -2))
                            caption = WeakReference(this)
                        }
                        if (label.text != text) label.text = text
                        val max = (rect.width() * 0.9).toInt()
                        if (label.maxWidth != max) label.maxWidth = max
                        label.visibility = View.VISIBLE
                        val visible = entry.get()?.let { it.isShown && it.alpha > 0.1f } == true
                        val bottom = if (visible) rect.height() / 5 else rect.height() / 8
                        label.x = (rect.centerX() - label.width / 2).coerceAtLeast(rect.left).toFloat()
                          label.y = if (data === translation) (rect.top + bottom).toFloat()
                              else (rect.bottom - bottom - label.height).coerceAtLeast(rect.top).toFloat()
                    }
                    delay(if (a.hasWindowFocus()) 120L else 500L)
                }
                clearTrack()
            }
        }

        private fun clearTrack() {
            render?.cancel()
            caption.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            caption.clear()
            track = null
            trackKey = null
        }
        fun detach() {
            sponsorJob?.cancel()
            owner.clear()
            binding?.cancel()
            restore?.cancel()
            lastVideo = null
            render?.cancel()
            caption.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            caption.clear()
        }
        fun close() {
            scope.cancel()
            pending = null
            detach()
            clearTrack()
        }
    }
}
