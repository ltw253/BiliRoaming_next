package me.iacn.biliroaming.hook

import me.iacn.biliroaming.network.AiSubtitleTranslator
import me.iacn.biliroaming.R
import me.iacn.biliroaming.ui.MaterialDialogFactory
import me.iacn.biliroaming.ui.MaterialThemeHelper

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
        val tools = files || AiSubtitleTranslator.enabled() || sPrefs.getBoolean("sponsor_submit", false)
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
                Log.d("PlayerTools: 绑定播放器 ${a.javaClass.simpleName}")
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
        if (sPrefs.getBoolean("sponsor_submit", false)) runCatching {
            val story = mClassLoader.loadClass("com.bilibili.video.story.StoryVideoActivity")
            story.hookAfterMethod("onCreate", android.os.Bundle::class.java) { p ->
                val a = p.thisObject as Activity
                main.post {
                    if (!a.isDestroyed && !a.isFinishing) {
                        val session = sessions.getOrPut(a) { Session(a, true) }
                        session.bindControl()
                    }
                }
            }
            story.hookBeforeMethod("onDestroy") { p ->
                sessions.remove(p.thisObject as? Activity)?.close()
            }
        }.onFailure { Log.d("PlayerTools: 当前版本无竖屏播放器入口") }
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

    private class Session(activity: Activity, private val story: Boolean = false) {
        private val screen = WeakReference(activity)
        var owner = WeakReference<Any>(null)
        private val scope = MainScope()
        private var pending: FileAction? = null
        private var caption = WeakReference<TextView>(null)
        private var entry = WeakReference<View>(null)
        private var toolButton = WeakReference<TextView>(null)
        private var track: SubtitleTrack? = null
        private var trackKey: String? = null
        private var render: Job? = null
        private var binding: Job? = null
        private var restore: Job? = null
        private var lastVideo: String? = null
        private fun storyPlayer(): Any? {
            val a = screen.get() ?: return null
            val index = a.getObjectFieldOrNull("j1")?.callMethodOrNull("getCurrentItem") as? Int ?: return null
            return a.callMethodOrNull("K9", index)?.getObjectFieldOrNull("h")
        }
        private val core get() = if (story) storyPlayer() else owner.get()?.getObjectFieldOrNull("o")
        private val layer get() = owner.get()?.getObjectFieldOrNull("p")

        private var sponsorJob: Job? = null
        private var sponsorPart: SponsorSegments.Part? = null
        private val skipped = mutableSetOf<SponsorSegments.Span>()
        private var draftPart: SponsorSegments.Part? = null
        private var startMs = 0
        private var endMs: Int? = null
        private var posting = false
        private val known = mutableMapOf<SponsorSegments.Part, List<SponsorSegments.Span>>()
        private fun currentPart(): SponsorSegments.Part? {
            val params = if (story) storyPlayer()?.callMethodOrNull("getCurrentPlayableParam")
                else owner.get()?.getObjectFieldOrNull("s")?.callMethodOrNull("getCurrentPlayableParams")
            if (params == null) return null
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
                val lookup = SponsorSegments.Lookup()
                var ranges = emptyList<SponsorSegments.Span>()
                var previous = -1
                while (isActive && owner.get() != null) {
                    delay(if (ranges.isEmpty()) 1000L else 300L)
                    if (screen.get()?.hasWindowFocus() != true) continue
                    val length = duration()
                    if (length <= 0) continue
                    val part = currentPart() ?: continue
                    if (draftPart == part && endMs == null) {
                        previous = -1
                        continue
                    }
                    if (lookup.due(part, length, android.os.SystemClock.elapsedRealtime())) {
                        previous = -1
                        ranges = emptyList()
                        if (part != sponsorPart) {
                            sponsorPart = part
                            skipped.clear()
                        }
                        val result = try {
                            withContext(Dispatchers.IO) {
                                SponsorSegments.load(part, length, sPrefs.getString("sponsor_server", "").orEmpty())
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            val wait = lookup.failed(android.os.SystemClock.elapsedRealtime(),
                                error is java.io.IOException && error !is javax.net.ssl.SSLException)
                            val reason = error.message?.takeIf { it.matches(Regex("HTTP [0-9]{3}")) }
                                ?: error.javaClass.simpleName
                            Log.d("SponsorBlock: unavailable $reason retryMs=${wait ?: "none"}")
                            continue
                        }
                        if (currentPart() != part || kotlin.math.abs(duration() - length) > 2500) continue
                        lookup.success()
                        ranges = result
                        if (result.isNotEmpty()) known[part] = (known[part].orEmpty() + result).distinct()
                        Log.d(if (ranges.isEmpty()) "SponsorBlock: no matching sponsor/skip"
                            else "SponsorBlock: segments=${ranges.size}")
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
            return view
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
                val area = Rect()
                val time = Rect()
                val anchor = Rect()
                val searchId = if (story) getId("container_top_search") else 0
                val moreId = if (story) getId("container_top_more") else 0
                val submit = sPrefs.getBoolean("sponsor_submit", false)
                var previousLayout = ""
                while (isActive && (story || owner.get() != null)) {
                    delay(if (screen.get()?.hasWindowFocus() == true) 240L else 750L)
                    val a = screen.get() ?: return@launch
                    val root = a.window.decorView as? FrameLayout ?: continue
                    val control = if (story) root else controls(a)
                    val old = toolButton.get()
                    if (!a.hasWindowFocus() || control == null || !control.getGlobalVisibleRect(area)) {
                        old?.visibility = View.GONE
                        continue
                    }
                    val progress = if (story) null else findProgress(control)
                    val wide = root.width > root.height
                    val layout = "$wide/$story/${progress != null}"
                    if (previousLayout != layout) {
                        Log.d("PlayerTools: 横屏/故事/进度控件=$layout")
                        previousLayout = layout
                    }
                    if (entry.get() !== progress) entry = WeakReference(progress)
                    if (story) {
                        val search = a.findViewById<View>(searchId)
                        val button = search?.takeIf { it.isShown } ?: a.findViewById<View>(moreId)
                        if (button == null || !button.isShown || !button.getGlobalVisibleRect(anchor)) {
                            old?.visibility = View.GONE
                            continue
                        }
                    }
                    if ((!story && (progress == null || !progress.getGlobalVisibleRect(time))) ||
                        duration() <= 0 || (story && currentPart() == null)) {
                        old?.visibility = View.GONE
                        continue
                    }
                    // Do not intercept the client's time widget or its long-press copy gesture.
                    val chip = old ?: run {
                        a.addModuleAssets()
                        val t = MaterialThemeHelper(a, a)
                        TextView(a).apply {
                            gravity = Gravity.CENTER
                            textSize = if (story) 12f else 13f
                            setTextColor(t.color(R.attr.mdColorOnPrimary, R.color.md3_on_primary))
                            background = t.rounded(t.color(R.attr.mdColorPrimary, R.color.md3_primary), t.dp(18))
                            setOnClickListener { menu() }
                            val widthPx = t.dp(if (story) 48 else 64)
                            val heightPx = t.dp(if (story) 26 else 34)
                            root.addView(this, FrameLayout.LayoutParams(widthPx, heightPx, Gravity.TOP or Gravity.LEFT))
                            toolButton = WeakReference(this)
                        }
                    }
                    val title = when {
                        !submit -> "字幕"
                        draftPart != null && draftPart == currentPart() && endMs == null -> "标结束"
                        else -> "标记"
                    }
                    if (title != chip.text) chip.text = title
                    val dp = a.resources.displayMetrics.density
                    val w = chip.layoutParams.width
                    val h = chip.layoutParams.height
                    // Normal portrait fullscreen puts time on the left, unlike the inline player.
                    val besideTime = !story && (wide ||
                        (time.right < root.width / 2 && time.centerY() > root.height * 0.75f))
                    val x = when {
                        story -> anchor.left - w - 2 * dp
                        besideTime -> time.right + 12 * dp
                        else -> area.right - w - 14 * dp
                    }
                    val y = when {
                        story -> anchor.exactCenterY() - h / 2f
                        besideTime -> time.exactCenterY() - h / 2f
                        else -> time.top - h - 4 * dp
                    }
                    if (x < area.left || x + w > area.right || y < area.top || y + h > area.bottom) {
                        chip.visibility = View.GONE
                        continue
                    }
                    chip.x = x
                    chip.y = y
                    chip.visibility = View.VISIBLE
                }
            }
        }

        private fun findProgress(view: View): View? {
            if (view.visibility != View.VISIBLE || view.alpha < 0.1f) return null
            if (view.javaClass.name.endsWith(".PlayerProgressTextWidget")) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                findProgress(view.getChildAt(i))?.let { return it }
            }
            return null
        }

        private data class FileAction(val code: Int, val video: String, val text: String? = null)

        private fun stamp(ms: Int) = TimePoint.label(ms) + "." + (ms % 1000).toString().padStart(3, '0')

        private fun markActions(a: Activity, actions: MutableList<Pair<String, () -> Unit>>) {
            if (!sPrefs.getBoolean("sponsor_submit", false)) return
            val part = currentPart() ?: return
            val pos = core?.callMethodOrNull("getCurrentPosition") as? Int ?: return
            if (pos !in 0..duration()) return
            if (posting) {
                actions += "正在提交广告片段…" to { notify("请勿重复提交") }
                return
            }
            val active = draftPart == part
            if (active) {
                actions += "标记结束  ${stamp(pos)}（起点 ${stamp(startMs)}）" to {
                    if (currentPart() != part) notify("视频已切换")
                    else if (pos <= startMs) notify("请先播放到广告结束位置")
                    else {
                        endMs = pos
                        editSpan(a, part)
                    }
                }
                if (endMs != null) actions += "编辑并提交草稿" to { editSpan(a, part) }
            }
            actions += (if (active) "重设起点  " else "标记广告开始  ") + stamp(pos) to {
                if (currentPart() != part) notify("视频已切换") else {
                    draftPart = part
                    startMs = pos
                    endMs = null
                    notify("已标记起点，点「标结束」记录终点")
                }
            }
            if (active) actions += "放弃本段标记" to {
                draftPart = null
                endMs = null
                notify("已放弃标记")
            }
        }

        private fun dialogs(a: Activity): MaterialDialogFactory {
            a.addModuleAssets()
            return MaterialDialogFactory(a, MaterialThemeHelper(a, a), maxCardWidthDp = 360)
        }

        private fun editSpan(a: Activity, part: SponsorSegments.Part) {
            if (currentPart() != part || draftPart != part) return notify("视频已切换")
            val length = duration()
            val factory = dialogs(a)
            val editor = factory.createScaffold("编辑商业推广片段")
            val ctx = editor.dialog.context
            val t = editor.t
            val primary = t.color(R.attr.mdColorPrimary, R.color.md3_primary)
            val wide = a.window.decorView.width > a.window.decorView.height
            val form = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(t.dp(24), 0, t.dp(24), if (wide) 0 else t.dp(12))
            }
            fun field(title: String, ms: Int): android.widget.EditText {
                form.addView(TextView(ctx).apply {
                    text = title
                    setTextColor(primary)
                    textSize = 14f
                    setPadding(0, t.dp(if (wide) 2 else 8), 0, t.dp(if (wide) 2 else 6))
                })
                return android.widget.EditText(ctx).apply {
                    setSingleLine(true)
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                    setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                    textSize = 17f
                    minimumHeight = t.dp(if (wide) 40 else 48)
                    fun outline(active: Boolean) = t.outlined(
                        t.color(R.attr.mdColorSurfaceContainer, R.color.md3_surface_container),
                        if (active) primary else t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant),
                        t.dp(if (active) 2 else 1), t.dp(12))
                    background = outline(false)
                    setOnFocusChangeListener { _, focus -> background = outline(focus) }
                    val v = t.dp(if (wide) 6 else 12)
                    setPadding(t.dp(16), v, t.dp(16), v)
                    setText((ms / 1000.0).toString())
                    form.addView(this, LinearLayout.LayoutParams(-1, -2))
                }
            }
            val start = field("开始时间（秒）", startMs)
            val end = field("结束时间（秒）", endMs ?: return)
            fun read(box: android.widget.EditText): Int? = box.text.toString().toBigDecimalOrNull()
                ?.let { runCatching { it.movePointRight(3).intValueExact() }.getOrNull() }
            editor.addListContent(form)
            editor.addButtons("下一步", next@{
                val span = SponsorSegments.Span(read(start) ?: -1, read(end) ?: -1)
                if (!SponsorSegments.valid(span, length)) {
                    notify("请检查起止秒数，片段须超过 0.3 秒且不超过视频的 95%")
                    return@next
                }
                if (known[part].orEmpty().any { it.start < span.end && it.end > span.start }) {
                    notify("与已知广告片段重叠，请勿重复提交")
                    return@next
                }
                val server = SponsorSegments.normalize(sPrefs.getString("sponsor_server", "").orEmpty()
                    .ifBlank { SponsorSegments.DEFAULT }) ?: return@next notify("请检查空降服务器地址")
                startMs = span.start
                endMs = span.end
                editor.dialog.dismiss()
                val confirm = factory.createScaffold("提交到社区？")
                val c = confirm.dialog.context
                val ct = confirm.t
                val info = LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ct.dp(24), 0, ct.dp(24), ct.dp(12))
                }
                info.addView(TextView(c).apply {
                    text = "商业推广 · 自动跳过\n${stamp(span.start)} → ${stamp(span.end)}"
                    textSize = 16f
                    setTextColor(ct.color(R.attr.mdColorPrimary, R.color.md3_primary))
                    background = ct.rounded(ct.cardColor(), ct.dp(16))
                    setPadding(ct.dp(14), ct.dp(12), ct.dp(14), ct.dp(12))
                }, LinearLayout.LayoutParams(-1, -2))
                info.addView(TextView(c).apply {
                    text = "${part.bv} · CID ${part.cid}\n$server\n\n将发送上述信息、视频时长、模块版本和该站专用的随机投稿标识。请确认片段准确、未重复，且服务器可信。"
                    textSize = 14f
                    setPadding(0, ct.dp(12), 0, 0)
                    setTextColor(ct.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
                })
                confirm.addListContent(info)
                confirm.addButtons("确认提交", {
                        confirm.dialog.dismiss()
                        if (posting || draftPart != part || currentPart() != part ||
                            kotlin.math.abs(duration() - length) > 2500) {
                            notify("播放状态已变化，未提交")
                        } else {
                            posting = true
                            val dir = a.noBackupFilesDir
                            scope.launch {
                                try {
                                    val code = withContext(Dispatchers.IO) {
                                        runCatching { SponsorSegments.submit(dir, server, part, span, length,
                                            me.iacn.biliroaming.BuildConfig.VERSION_NAME) }.getOrNull()
                                    }
                                    when (code) {
                                        200 -> {
                                            known[part] = known[part].orEmpty() + span
                                            draftPart = null
                                            endMs = null
                                            notify("广告片段已提交")
                                        }
                                        409 -> notify("服务器已有相同片段，请勿重复提交")
                                        429 -> notify("提交频率过高，草稿已保留")
                                        null -> notify("提交结果未知，请先查询，勿重复提交")
                                        else -> notify("提交未确认（HTTP $code），已保留草稿")
                                    }
                                } finally { posting = false }
                            }
                        }
                    }, "保留草稿", { confirm.dialog.dismiss() })
                confirm.show()
            }, "返回", { editor.dialog.dismiss() })
            editor.show()
        }

        fun menu() {
            val a = screen.get() ?: return
            val video = (if (story) currentPart()?.bv else key()) ?: return notify("请先开始播放视频")
            val active = track?.takeIf { trackKey == video }
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            markActions(a, actions)
            val files = !story && sPrefs.getBoolean("subtitle_import_save", false)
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
            val factory = dialogs(a)
            val sheet = factory.createScaffold("播放器工具")
            val ctx = sheet.dialog.context
            val list = factory.createListContainer(ctx, sheet.t)
            val wide = a.window.decorView.width > a.window.decorView.height
            val discard = if (wide) actions.firstOrNull { it.first == "放弃本段标记" } else null
            if (discard != null) actions.remove(discard)
            actions.forEachIndexed { index, (title, action) ->
                val row = factory.createRow(ctx, sheet.t)
                val t = sheet.t
                val primary = t.color(R.attr.mdColorPrimary, R.color.md3_primary)
                val label = factory.createLabel(ctx, t, title)
                label.gravity = Gravity.CENTER
                label.textSize = 15f
                row.minimumHeight = t.dp(48)
                row.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
                if (index == 0) {
                    row.background = t.rounded(primary, t.dp(24))
                    label.setTextColor(t.color(R.attr.mdColorOnPrimary, R.color.md3_on_primary))
                } else {
                    row.background = t.outlined(t.cardColor(), primary, t.dp(1), t.dp(24))
                    label.setTextColor(primary)
                }
                row.addView(label)
                row.setOnClickListener {
                    sheet.dialog.dismiss()
                    action()
                }
                list.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    setMargins(t.dp(12), t.dp(6), t.dp(12), t.dp(6))
                })
            }
            sheet.addListContent(list)
            sheet.addButtons("取消", { sheet.dialog.dismiss() },
                neutralText = if (discard != null) "放弃标记" else null,
                onNeutral = { sheet.dialog.dismiss(); discard?.second?.invoke() })
            sheet.show()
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
            toolButton.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            toolButton.clear()
            entry.clear()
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
