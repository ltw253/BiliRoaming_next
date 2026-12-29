package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.PorterDuff
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.ui.LiveStatsDialog
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * 直播间「更多选项 → 统计信息」。
 *
 * 9.23.0 的更多选项面板是 LiveRoomSettingInteractionPanel：
 *  - 设置项数据为 es61，由适配器字段 Z 驱动（duf1 负责绑定）；
 *  - 点击事件统一回调到 LiveRoomSettingInteractionPanel$f.e(position, panelType, item)。
 *
 * 这里在 jg(List) 把列表交给适配器之后插入一个自定义 es61 条目，
 * 拦截该条目的点击并弹出实时统计面板。流信息来自选流结果
 * （LiveP0PlayUrlSelector / LiveFastPlayUrlSelector），实时数据来自
 * IjkMediaPlayer 的原生属性与 MediaInfo。
 */
class LiveStatsHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    override fun startHook() {
        if (packageName != "tv.danmaku.bili") return
        if (!sPrefs.getBoolean("live_stats", true)) return
        CurrentActivity.install()

        val panelClass =
            "com.bilibili.bililive.room.ui.roomv3.settinginteractionpanel.LiveRoomSettingInteractionPanel"
                .findClassOrNull(mClassLoader)
        val itemClass = "es61".findClassOrNull(mClassLoader)
        if (panelClass == null || itemClass == null) {
            Log.d("LiveStats: 当前版本没有 9.23 直播更多选项面板，跳过")
            return
        }

        LiveStatsStore.init(mClassLoader)
        installEntry(panelClass, itemClass)
        installClick(panelClass, itemClass)
        installIcon(itemClass)
        installStreamHooks()
        installPlayerHooks()
    }

    /** 在更多选项列表刷新完成后，把「统计信息」插到列表首位，保证半屏/全屏都能直接看到。 */
    private fun installEntry(panelClass: Class<*>, itemClass: Class<*>) {
        val method = panelClass.declaredMethods.firstOrNull {
            it.name == "jg" && it.parameterTypes.size == 1 &&
                    List::class.java.isAssignableFrom(it.parameterTypes[0])
        }
        if (method == null) {
            Log.d("LiveStats: 未找到 jg(List)，无法注入统计信息入口")
            return
        }
        method.hookAfterMethod { param ->
            runCatching {
                val panel = param.thisObject ?: return@runCatching
                val adapter = panel.getObjectFieldOrNull("Z") ?: return@runCatching
                val add = Runnable {
                    runCatching { ensureStatsEntry(adapter, itemClass) }
                        .onFailure { Log.e("LiveStats: 注入统计信息入口失败 $it") }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) add.run()
                else Handler(Looper.getMainLooper()).post(add)
            }.onFailure { Log.e("LiveStats: 处理更多选项列表失败 $it") }
        }
        Log.d("LiveStats: 已安装更多选项入口 Hook")
    }

    private fun ensureStatsEntry(adapter: Any, itemClass: Class<*>) {
        val existing = runCatchingOrNull {
            adapter.callMethod("getItems", itemClass) as? List<*>
        }
        if (existing?.any { isStatsItem(it) } == true) return

        val item = itemClass.new()
        item.setIntField("a", STATS_BIZ_ID)
        item.setObjectField("b", "")
        item.setObjectField("c", STATS_TITLE)
        item.setObjectField("d", "")
        item.setIntField("f", 0)

        adapter.callMethod("insertItem", item, 0)
        adapter.callMethod("notifyDataSetChanged")
        Log.d("LiveStats: 已插入「$STATS_TITLE」入口")
    }

    /** 拦截「统计信息」的点击，关闭更多选项面板并打开实时统计对话框。 */
    private fun installClick(panelClass: Class<*>, itemClass: Class<*>) {
        val callbackClass = findCallbackClass(panelClass, itemClass)
        if (callbackClass == null) {
            Log.d("LiveStats: 未找到更多选项点击回调类")
            return
        }

        callbackClass.declaredMethods.firstOrNull { matchesClick(it, "e", itemClass) }
            ?.hookBeforeMethod { param ->
                if (!isStatsItem(param.args.getOrNull(2))) return@hookBeforeMethod
                val panel = param.thisObject.getObjectFieldOrNull("a")
                val activity = (panel?.callMethodOrNull("getActivity") as? Activity)
                    ?: CurrentActivity.activity
                panel?.callMethodOrNull("dismiss")
                param.result = null
                if (activity == null) {
                    Log.d("LiveStats: 无法获取直播间 Activity")
                    return@hookBeforeMethod
                }
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        runCatching {
                            LiveStatsDialog(activity) { LiveStatsCollector.collect(activity) }.show()
                        }.onFailure { Log.e("LiveStats: 打开统计信息失败 $it") }
                    }
                }, 120L)
            }

        // 曝光埋点直接跳过自定义条目，避免把伪造的 bizId 上报给宿主统计。
        callbackClass.declaredMethods.firstOrNull { matchesClick(it, "c", itemClass) }
            ?.hookBeforeMethod { param ->
                if (isStatsItem(param.args.getOrNull(2))) param.result = null
            }

        Log.d("LiveStats: 已安装统计信息点击 Hook (${callbackClass.simpleName})")
    }

    /**
     * 更多选项条目的图标由 duf1 按 es61.b（网络 URL）加载；自定义条目没有 URL，
     * 宿主会落到默认的抽奖占位图（live_icon_lottery_default_small）。
     * 绑定完成后用模块内置的统计图标替换，并沿用宿主原本的着色（手机白色 / 大屏灰色）。
     */
    private fun installIcon(itemClass: Class<*>) {
        val holderClass = "duf1".findClassOrNull(mClassLoader) ?: return
        val onBind = holderClass.declaredMethods.firstOrNull {
            it.name == "onBind" && it.parameterTypes.size == 1
        } ?: return
        onBind.hookAfterMethod { param ->
            runCatching {
                if (!isStatsItem(param.args.getOrNull(0))) return@runCatching
                val holder = param.thisObject ?: return@runCatching
                val iconView = holder.getObjectFieldOrNull("f") as? ImageView ?: return@runCatching
                applyStatsIcon(holder, iconView)
                // 图片加载失败回调可能晚于 onBind，下一帧再覆盖一次，避免被占位图盖回。
                iconView.post { runCatching { applyStatsIcon(holder, iconView) } }
            }.onFailure { Log.e("LiveStats: 替换统计信息图标失败 $it") }
        }
    }

    private fun applyStatsIcon(holder: Any, iconView: ImageView) {
        val drawable = XposedInit.moduleRes
            .getDrawable(R.drawable.ic_setting_live_stats, null)?.mutate() ?: return
        // 优先沿用宿主刚给图标设置的着色；取不到时按 duf1.j（大屏/手机）回退到对应色值。
        val tint = iconView.imageTintList?.defaultColor ?: run {
            val largeScreen = holder.getBooleanFieldOrNull("j") == true
            if (largeScreen) 0xFF757575.toInt() else 0xFFFFFFFF.toInt()
        }
        // 宿主图标是 44dp 圆底 + 约 24dp 图形，这里保持 24dp 原尺寸居中，避免撑满圆底。
        iconView.scaleType = ImageView.ScaleType.CENTER
        iconView.setImageDrawable(drawable)
        iconView.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
    }

    private fun findCallbackClass(panelClass: Class<*>, itemClass: Class<*>): Class<*>? {
        val direct = runCatchingOrNull { Class.forName(panelClass.name + "\$f", false, mClassLoader) }
        if (direct != null && direct.declaredMethods.any { matchesClick(it, "e", itemClass) }) return direct
        return runCatchingOrNull {
            panelClass.declaredClasses.firstOrNull { clazz ->
                clazz.declaredMethods.any { matchesClick(it, "e", itemClass) }
            }
        }
    }

    /** 记录当前直播流元数据（清晰度、编码、封装、CDN 地址等）。 */
    private fun installStreamHooks() {
        val p0Selector =
            "com.bilibili.bililive.liveplayer.params.LiveP0PlayUrlSelector".findClassOrNull(mClassLoader)
        p0Selector?.declaredMethods?.firstOrNull {
            it.name == "startPlayUrlSelect" && it.parameterTypes.size == 7
        }?.hookResult(LiveStatsStore::updateFromSelectedUrl)

        val fastSelector =
            "com.bilibili.bililive.liveplayer.params.LiveFastPlayUrlSelector".findClassOrNull(mClassLoader)
        fastSelector?.declaredMethods?.filter {
            (it.name == "parsePlayUrlFromTianma" || it.name == "parsePlayUrlInBundle") &&
                    it.parameterTypes.size == 1
        }?.forEach { it.hookResult(LiveStatsStore::updateFromSelectorData) }

        // 主 CDN 失败切换备用地址时，同步更新实际选中的 Url（host / 格式等）。
        val backupSelector =
            "com.bilibili.bililive.liveplayer.params.LiveBackUpUrlSelector".findClassOrNull(mClassLoader)
        backupSelector?.declaredMethods?.filter { it.name == "backUpPlayUrlSelect" }
            ?.forEach { it.hookResult(LiveStatsStore::updateFromSelectedUrl) }
        Log.d("LiveStats: 流信息 Hook p0=${p0Selector != null} fast=${fastSelector != null} backup=${backupSelector != null}")
    }

    /** 记录直播间播放器上下文，统计面板据此读取当前 IjkMediaPlayer 的实时数据。 */
    private fun installPlayerHooks() {
        val ctxClass =
            "com.bilibili.bililive.playercore.context.LivePlayerBaseContextV2".findClassOrNull(mClassLoader)
                ?: "com.bilibili.bililive.playercore.context.LivePlayerContextV2".findClassOrNull(mClassLoader)
        ctxClass?.hookAfterAllConstructors { param ->
            param.thisObject?.let(LiveStatsStore::registerContext)
        }
        Log.d("LiveStats: 播放器上下文 Hook=${ctxClass?.simpleName}")
    }

    /** 选流器方法返回的对象交给 [update] 缓存，异常不影响宿主逻辑。 */
    private fun java.lang.reflect.Method.hookResult(update: (Any) -> Unit) {
        hookAfterMethod { param ->
            runCatchingOrNull { param.result?.let(update) }
        }
    }

    companion object {
        private const val STATS_TITLE = "统计信息"
        private const val STATS_BIZ_ID = 0x53544154

        internal fun isStatsItem(item: Any?): Boolean =
            item != null && item.getIntFieldOrNull("a") == STATS_BIZ_ID &&
                    item.getObjectFieldOrNull("c") == STATS_TITLE
    }
}

/** 更多选项点击/曝光回调签名：(position: Int, panelType: String, item: es61)。 */
private fun matchesClick(method: java.lang.reflect.Method, name: String, itemClass: Class<*>): Boolean =
    method.name == name && method.parameterTypes.size == 3 &&
            method.parameterTypes[0] == Integer.TYPE &&
            method.parameterTypes[1] == String::class.java &&
            method.parameterTypes[2] == itemClass

/** 直播统计面板的一次数据快照。 */
internal data class LiveStatsSnapshot(
    val hasPlayer: Boolean = false,
    val playerName: String? = null,
    val qn: Int = 0,
    val qnDesc: String? = null,
    val codecName: String? = null,
    val decodeMode: String? = null,
    val decoderImpl: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Float = 0f,
    val totalBitrateBps: Long = 0L,
    val audioBitrateBps: Long = 0L,
    val audioCodec: String? = null,
    val sampleRate: Int = 0,
    val channelLayout: String? = null,
    val format: String? = null,
    val cdnHost: String? = null,
    val dropRate: Float = 0f,
    val cacheMs: Long = 0L,
    val netSpeedBps: Long = 0L,
)

/** 直播流元数据与播放器上下文仓库（跨线程访问，全部加锁/弱引用）。 */
internal object LiveStatsStore {
    data class StreamMeta(
        val url: String?,
        val masterUrl: String?,
        val codec: Int?,
        val qn: Int?,
        val qnDesc: String?,
        val format: String?,
        val bandwidth: Int?,
        val width: Int?,
        val height: Int?,
    )

    private val lock = Any()
    private val byKey = LinkedHashMap<String, StreamMeta>()
    private val contexts = ArrayList<WeakReference<Any>>()
    @Volatile
    private var latest: StreamMeta? = null
    @Volatile
    private var classLoader: ClassLoader? = null

    fun init(loader: ClassLoader) {
        classLoader = loader
    }

    fun registerContext(ctx: Any) {
        synchronized(lock) {
            contexts.removeAll { it.get() == null || it.get() === ctx }
            contexts.add(WeakReference(ctx))
            while (contexts.size > 8) contexts.removeAt(0)
        }
    }

    fun updateFromSelectedUrl(obj: Any) {
        val url = obj.callMethodOrNull("getUrl") as? String
        val master = obj.callMethodOrNull("getMasterUrl") as? String
        if (url.isNullOrBlank() && master.isNullOrBlank()) return
        // codec 0 是合法值（H.264），缺失时保持 null 以便回退到 MediaInfo。
        val codec = (obj.callMethodOrNull("getCodec") as? Number)?.toInt()
        val qnInfo = obj.callMethodOrNull("getQnInfo")
        store(
            StreamMeta(
                url = url,
                masterUrl = master,
                codec = codec,
                qn = qnInfo?.callMethodOrNull("getQn").intOrZero(),
                qnDesc = (qnInfo?.callMethodOrNull("getDesc") as? String)?.takeIf { it.isNotBlank() },
                format = obj.callMethodOrNull("getFormat") as? String,
                bandwidth = obj.callMethodOrNull("getBw").intOrZero(),
                width = null,
                height = null,
            )
        )
    }

    fun updateFromSelectorData(obj: Any) {
        val url = obj.callMethodOrNull("getPlayUrl") as? String
        val master = obj.callMethodOrNull("getMasterUrl") as? String
        if (url.isNullOrBlank() && master.isNullOrBlank()) return
        val info = obj.callMethodOrNull("parseMediaInfo")
        store(
            StreamMeta(
                url = url,
                masterUrl = master,
                codec = (obj.callMethodOrNull("getCodecType") as? Number)?.toInt(),
                qn = obj.callMethodOrNull("getCurrentQn").intOrZero(),
                qnDesc = null,
                format = null,
                bandwidth = info?.getObjectFieldOrNull("realtime_avg_bw").intOrZero(),
                width = info?.getObjectFieldOrNull("width").intOrZero(),
                height = info?.getObjectFieldOrNull("height").intOrZero(),
            )
        )
    }

    private fun store(meta: StreamMeta) {
        latest = meta
        synchronized(lock) {
            listOfNotNull(urlKey(meta.url), urlKey(meta.masterUrl)).distinct().forEach { key ->
                byKey.remove(key)
                byKey[key] = meta
            }
            while (byKey.size > 12) {
                val first = byKey.keys.firstOrNull() ?: break
                byKey.remove(first)
            }
        }
    }

    fun latestMeta(): StreamMeta? = latest

    fun findMeta(url: String?): StreamMeta? {
        val key = urlKey(url)
        if (key != null) {
            synchronized(lock) { byKey[key] }?.let { return it }
        }
        val last = latest ?: return null
        if (key == null) return last
        return if (urlKey(last.url) == key || urlKey(last.masterUrl) == key) last else null
    }

    fun pickContext(activity: Activity?): Any? {
        val alive = synchronized(lock) { contexts.mapNotNull { it.get() } }.toMutableList()
        if (alive.isEmpty()) sharedBundleContext()?.let { alive += it }
        if (alive.isEmpty()) return null

        fun playing(ctx: Any): Boolean = (ctx.callMethodOrNull("isPlaying") as? Boolean) == true
        fun belongs(ctx: Any): Boolean {
            var c: Context? = ctx.callMethodOrNull("getMContext") as? Context ?: return false
            var depth = 0
            while (depth++ < 8) {
                if (c === activity) return true
                c = (c as? ContextWrapper)?.baseContext ?: break
            }
            return false
        }

        if (activity != null) {
            alive.lastOrNull { belongs(it) && playing(it) }?.let { return it }
            alive.lastOrNull { belongs(it) }?.let { return it }
        }
        alive.lastOrNull { playing(it) }?.let { return it }
        return alive.last()
    }

    private fun sharedBundleContext(): Any? = runCatchingOrNull {
        val loader = classLoader ?: return@runCatchingOrNull null
        val managerClass =
            "com.bilibili.bililive.blps.core.business.share.LivePlayerShareBundleManager"
                .findClassOrNull(loader) ?: return@runCatchingOrNull null
        val manager = managerClass.callStaticMethodOrNull("getInstance") ?: return@runCatchingOrNull null
        manager.callMethodOrNull("getPlayerBundle")?.getObjectFieldOrNull("mPlayerContext")
    }
}

/** 汇总当前直播间播放器与流元数据，生成统计面板快照。 */
internal object LiveStatsCollector {

    fun collect(activity: Activity?): LiveStatsSnapshot {
        val ctx = LiveStatsStore.pickContext(activity)
        val mpc = ctx?.callMethodOrNull("getMLiveMediaPlayerContext")
        val adapter = mpc?.getObjectFieldOrNull("b")
        val rawPlayer = adapter?.callMethodOrNull("getMediaPlayer")
        val ijk = rawPlayer?.takeIf { it.javaClass.name == "tv.danmaku.ijk.media.player.IjkMediaPlayer" }

        val liveItem = ctx?.callMethodOrNull("getCurrentLivePlayerItem")
        val liveItemData = liveItem?.callMethodOrNull("getPlayerItemData")
        val urlCandidates = listOf(
            mpc?.callMethodOrNull("getCurrentPlayUrl", false) as? String,
            mpc?.callMethodOrNull("getCurrentPlayUrl", true) as? String,
            ijk?.callMethodOrNull("getDataSource") as? String,
            ijk?.callMethodOrNull("getTrackerUrl", false) as? String,
            ijk?.callMethodOrNull("getTrackerUrl", true) as? String,
            liveItem?.callMethodOrNull("getPlayerUrl") as? String,
            liveItem?.callMethodOrNull("getProxyPlayUrl") as? String,
            liveItem?.callMethodOrNull("getMasterUrl") as? String,
            liveItemData?.callMethodOrNull("getPlayUrl") as? String,
            liveItemData?.callMethodOrNull("getProxyPlayUrl") as? String,
            liveItemData?.callMethodOrNull("getMasterUrl") as? String,
        )
        // PCDN 开启时播放器数据源会被改写为 127.0.0.1 本地代理，过滤掉它，
        // 优先使用真实 CDN 地址；地址无法匹配时回退到最近一次选流缓存的元数据。
        var playUrl = firstRemoteHttpUrl(*urlCandidates.toTypedArray())
        val streamMeta = LiveStatsStore.findMeta(playUrl) ?: LiveStatsStore.latestMeta()
        if (playUrl == null) {
            playUrl = firstRemoteHttpUrl(streamMeta?.url, streamMeta?.masterUrl)
        }

        val mediaInfoHolder = ctx?.callMethodOrNull("getMediaInfo")
        val mediaInfo = ijk?.callMethodOrNull("getMediaInfo")
            ?: mpc?.callMethodOrNull("getMediaInfo")
            ?: mediaInfoHolder?.getObjectFieldOrNull("mMediaInfo")
        val meta = mediaInfo?.getObjectFieldOrNull("mMeta")
        val videoStream = meta?.getObjectFieldOrNull("mVideoStream")
        val audioStream = meta?.getObjectFieldOrNull("mAudioStream")

        val playerName = (mediaInfo?.getObjectFieldOrNull("mMediaPlayerName") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: if (ijk != null) "ijkplayer" else null

        val decoder = (mediaInfo?.getObjectFieldOrNull("mVideoDecoder") as? String).orEmpty()
        val decoderImpl = (mediaInfo?.getObjectFieldOrNull("mVideoDecoderImpl") as? String).orEmpty()
        val decodeMode = when {
            decoder.contains("mediacodec", true) ||
                    decoderImpl.startsWith("c2.", true) ||
                    decoderImpl.startsWith("omx.", true) -> "硬解"
            decoder.contains("avcodec", true) || decoder.contains("ffmpeg", true) -> "软解"
            else -> null
        }

        val codecName = streamMeta?.codec?.let { codecLabel(it) }
            ?: liveItemData?.callMethodOrNull("getCodec")
                ?.let { (it as? Number)?.toInt() }
                ?.let { codecLabel(it) }
            ?: (videoStream?.getObjectFieldOrNull("mCodecName") as? String)?.let { codecLabel(it) }

        fun pickSize(w: Any?, h: Any?): Pair<Int, Int>? {
            val width = w.intOrZero()
            val height = h.intOrZero()
            return if (width > 0 && height > 0) width to height else null
        }
        val size = pickSize(
            ijk?.callMethodOrNull("getVideoWidth"), ijk?.callMethodOrNull("getVideoHeight")
        ) ?: pickSize(
            mpc?.callMethodOrNull("getVideoWidth"), mpc?.callMethodOrNull("getVideoHeight")
        ) ?: pickSize(
            mediaInfoHolder?.getObjectFieldOrNull("mVideoWidth"),
            mediaInfoHolder?.getObjectFieldOrNull("mVideoHeight")
        ) ?: pickSize(
            videoStream?.getObjectFieldOrNull("mWidth"), videoStream?.getObjectFieldOrNull("mHeight")
        ) ?: pickSize(streamMeta?.width, streamMeta?.height)
        val width = size?.first ?: 0
        val height = size?.second ?: 0

        val fps = sequenceOf(
            ijk?.callMethodOrNull("getVideoFps"),
            videoStream?.callMethodOrNull("getFps"),
            ijk?.callMethodOrNull("getVideoDecodeFramesPerSecond"),
        ).map { it.floatOrZero() }.firstOrNull { it > 0f } ?: 0f

        // 0x4f3a/0x4f3b 为 IJK 缓存视频/音频码率。
        val props = ijk?.runCatchingOrNull {
            callMethodOrNull("getPropertiesBundle", intArrayOf(0x4f3a, 0x4f3b)) as? android.os.Bundle
        }
        val totalBps = ijk?.callMethodOrNull("getCacheCurBitrate").longOrZero() * 8L
        val netSpeedBps = ijk?.callMethodOrNull("getCacheCurTcpSpeed").longOrZero() * 8L

        var videoBps = bundleLong(props, 0x4f3a)
        var audioBps = bundleLong(props, 0x4f3b)
        if (videoBps <= 0L && audioBps <= 0L) {
            videoBps = ijk?.callMethodOrNull("getTrackerBitrate", false).longOrZero()
            audioBps = ijk?.callMethodOrNull("getTrackerBitrate", true).longOrZero()
        }
        if (videoBps <= 0L) videoBps = videoStream?.getLongFieldOrNull("mBitrate") ?: 0L
        if (audioBps <= 0L) audioBps = audioStream?.getLongFieldOrNull("mBitrate") ?: 0L
        if (videoBps <= 0L) {
            val bandwidth = streamMeta?.bandwidth ?: 0
            if (bandwidth > 50) videoBps = bandwidth.toLong()
        }
        val scale = bitrateScale(videoBps, audioBps, totalBps)
        videoBps *= scale
        audioBps *= scale
        var total = totalBps
        if (total <= 0L) total = videoBps + audioBps

        // 只展示一个缓存时长：优先视频，取不到时回退音频。
        val cacheMs = ijk?.callMethodOrNull("getVideoCachedDuration").longOrZero()
            .takeIf { it > 0L }
            ?: ijk?.callMethodOrNull("getAudioCachedDuration").longOrZero()
        val dropRate = ijk?.callMethodOrNull("getDropFrameRate").floatOrZero()

        val audioCodec = (audioStream?.getObjectFieldOrNull("mCodecName") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: (mediaInfo?.getObjectFieldOrNull("mAudioDecoder") as? String)?.takeIf { it.isNotBlank() }
        val sampleRate = audioStream?.getObjectFieldOrNull("mSampleRate").intOrZero()
        val channelLayout = (audioStream?.getObjectFieldOrNull("mChannelLayout") as? String)
            ?.takeIf { it.isNotBlank() }

        val format = streamMeta?.format?.takeIf { it.isNotBlank() } ?: when {
            playUrl?.contains(".flv", true) == true -> "flv"
            playUrl?.contains(".m3u8", true) == true -> "hls"
            else -> null
        }
        val cdnHost = hostOf(playUrl)
            ?: hostOf(streamMeta?.url)
            ?: hostOf(streamMeta?.masterUrl)

        return LiveStatsSnapshot(
            hasPlayer = ctx != null && (ijk != null || adapter != null),
            playerName = playerName,
            qn = streamMeta?.qn?.takeIf { it > 0 }
                ?: liveItemData?.callMethodOrNull("getCurrentQN").intOrZero(),
            qnDesc = streamMeta?.qnDesc,
            codecName = codecName,
            decodeMode = decodeMode,
            decoderImpl = decoderImpl.takeIf { it.isNotBlank() },
            width = width,
            height = height,
            fps = fps,
            totalBitrateBps = total,
            audioBitrateBps = audioBps,
            audioCodec = audioCodec,
            sampleRate = sampleRate,
            channelLayout = channelLayout,
            format = format,
            cdnHost = cdnHost,
            dropRate = dropRate,
            cacheMs = cacheMs,
            netSpeedBps = netSpeedBps,
        )
    }

    private fun bundleLong(bundle: android.os.Bundle?, key: Int): Long =
        runCatchingOrNull { bundle?.getString(key.toString())?.toLong() } ?: 0L

    /**
     * 0x4f3a/0x4f3b 在不同版本内核里可能是 bps、kbps 或 bytes/s，
     * 用已知单位的总码率做一次量级校准。
     */
    private fun bitrateScale(video: Long, audio: Long, total: Long): Long {
        val sum = video + audio
        if (sum <= 0L) return 1L
        if (total > 0L) {
            val sumD = sum.toDouble()
            val totalD = total.toDouble()
            for (scale in longArrayOf(1L, 1000L, 8L, 8000L)) {
                val scaled = sumD * scale
                if (scaled >= totalD * 0.5 && scaled <= totalD * 2.0) return scale
            }
        }
        return if (sum < 100_000L) 1000L else 1L
    }

    private fun codecLabel(codec: Int): String? = when (codec) {
        0, 7 -> "H.264 (AVC)"
        1, 12 -> "H.265 (HEVC)"
        2, 13 -> "AV1"
        else -> null
    }

    private fun codecLabel(raw: String): String? {
        val name = raw.trim().lowercase(Locale.ROOT)
        return when {
            name.isEmpty() || name == "n/a" -> null
            name.contains("264") || name == "avc" || name == "avc1" -> "H.264 (AVC)"
            name.contains("265") || name == "hevc" || name == "hvc" || name == "hvc1" || name == "hev1" ->
                "H.265 (HEVC)"
            name.contains("av1") || name == "av01" -> "AV1"
            else -> raw.uppercase(Locale.ROOT)
        }
    }

}

private fun normalizeUrl(raw: String): String = when {
    raw.startsWith("//") -> "https:$raw"
    "://" !in raw -> "http://$raw"
    else -> raw
}

private fun firstRemoteHttpUrl(vararg values: String?): String? {
    val remote = values.firstOrNull { value ->
        val url = value?.trim().orEmpty()
        (url.startsWith("http://", true) || url.startsWith("https://", true) || url.startsWith("//")) &&
                !isLocalUrl(url)
    }?.trim() ?: return null
    return normalizeUrl(remote)
}

private fun hostOf(url: String?): String? {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val host = runCatching { Uri.parse(normalizeUrl(raw)).host?.takeIf { it.isNotBlank() } }.getOrNull()
    return host?.takeIf { !isLocalHost(it) }
}

private fun isLocalUrl(url: String?): Boolean {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return false
    val host = runCatching { Uri.parse(normalizeUrl(raw)).host }.getOrNull() ?: return false
    return isLocalHost(host)
}

private fun isLocalHost(host: String): Boolean {
    val h = host.trim().lowercase(Locale.ROOT).trimEnd('.')
    return h == "localhost" || h == "::1" || h == "[::1]" || h == "0.0.0.0" ||
            h.startsWith("127.") || h.endsWith(".localhost")
}

private fun urlKey(url: String?): String? {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val parsed = runCatching { Uri.parse(normalizeUrl(raw)) }.getOrNull()
    return parsed?.path?.takeIf { it.isNotBlank() && it != "/" }
        ?: parsed?.host?.takeIf { it.isNotBlank() }
}

private fun Any?.intOrZero(): Int = (this as? Number)?.toInt() ?: 0
private fun Any?.longOrZero(): Long = (this as? Number)?.toLong() ?: 0L
private fun Any?.floatOrZero(): Float = (this as? Number)?.toFloat() ?: 0f
