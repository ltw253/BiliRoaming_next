package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.ui.LiveStatsDialog
import me.iacn.biliroaming.utils.*
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.WeakHashMap

/**
 * 视频页「更多选项 → 统计信息」。
 *
 * 9.23.0 竖屏视频的更多选项面板由 MenuService.showNewMenu 构建：
 *  - 分享行和设置项来自 MenuService$createSettingGroup$2，最终产出 RunningUIComponent 列表；
 *  - 顶部「不感兴趣 / 稍后再看 / 缓存 / 小窗播放 / 投屏」是一组 GROUP_STYLE_HORIZON 设置项，
 *    被包装成 VideoSettingButtonComponent(List<j523>)，由 Compose 横向渲染。
 *
 * 这里在该列表交给适配器前，把一个自定义 j523 按钮插到「不感兴趣」前面；
 * 点击后关闭面板并复用直播统计的 [LiveStatsDialog] 弹出实时视频统计面板。
 * 播放器数据通过 MenuService.w（IPlayerCoreService）读取，视频/直播共用的解析逻辑
 * 在 [PlayerStatsCollector] 中。
 *
 * 全屏（横屏）的「更多」面板走另一条链路：PlayerSettingFunctionWidget2.onWidgetShow
 * 用 c732（标题 StringRes + 图标 DrawableRes + 点击 Function0）构建顶部按钮行
 * （听视频 / 稍后再看 / 小窗播放 / 投屏），由 e732 持有 SnapshotStateList 交给 Compose 渲染。
 * 这里同样在 onWidgetShow 后把自定义 c732 插到「听视频」前面，并复用两个资源钩子
 * 为哨兵资源 id 提供「统计信息」文案与模块图标。
 */
class VideoStatsHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    override fun startHook() {
        if (packageName != "tv.danmaku.bili") return
        if (!sPrefs.getBoolean("video_stats", false)) return

        val lambdaClass =
            "com.bilibili.ship.theseus.united.page.toolbar.MenuService\$createSettingGroup\$2"
                .findClassOrNull(mClassLoader)
        val buttonClass =
            "com.bilibili.playerbizcommonv2.widget.setting.channel.VideoSettingButtonComponent"
                .findClassOrNull(mClassLoader)
        if (lambdaClass == null || buttonClass == null) {
            Log.d("VideoStats: 当前版本没有 9.23 视频更多选项面板，跳过")
            return
        }
        installEntry(lambdaClass, buttonClass)
        installPanelDismiss()
        installFullscreenEntry()
        installResourceOverrides()
    }

    /** 设置列表构建完成后，把自定义按钮插入横向操作组（「不感兴趣」之前）。 */
    private fun installEntry(lambdaClass: Class<*>, buttonClass: Class<*>) {
        val method = lambdaClass.declaredMethods.firstOrNull {
            it.name == "invokeSuspend" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Any::class.java
        }
        if (method == null) {
            Log.d("VideoStats: 未找到 createSettingGroup.invokeSuspend，无法注入统计信息入口")
            return
        }
        method.hookAfterMethod { param ->
            runCatching {
                if (param.hasThrowable()) return@runCatching
                val lambda = param.thisObject ?: return@runCatching
                val list = lambda.getObjectFieldOrNull("\$list") as? List<*>
                if (list == null) {
                    Log.e("VideoStats: createSettingGroup 缺少 \$list")
                    return@runCatching
                }
                val menu = lambda.getObjectFieldOrNull("this\$0")
                if (menu == null) {
                    Log.e("VideoStats: createSettingGroup 缺少 this\$0")
                    return@runCatching
                }
                val activity = menu.getObjectFieldOrNull("b") as? Activity
                if (activity == null) {
                    Log.e("VideoStats: MenuService.b 不是 Activity")
                    return@runCatching
                }
                val core = menu.getObjectFieldOrNull("w")
                VideoStatsStore.register(activity, core)

                val component = list.asSequence()
                    .mapNotNull { it?.getObjectFieldOrNull("a") }
                    .firstOrNull { buttonClass.isInstance(it) }
                if (component == null) {
                    Log.e("VideoStats: 设置列表中没有 VideoSettingButtonComponent")
                    return@runCatching
                }
                ensureStatsEntry(activity, component)
            }.onFailure { Log.e("VideoStats: 注入统计信息入口失败 $it") }
        }
        Log.d("VideoStats: 已安装视频更多选项入口 Hook")
    }

    private fun ensureStatsEntry(activity: Activity, component: Any) {
        val items = component.getObjectFieldOrNull("a") as? List<*>
        if (items == null) {
            Log.d("VideoStats: 横向按钮组缺少 a 列表")
            return
        }
        val iconUrl = statsIconUrl(activity)
        if (iconUrl == null) {
            Log.e("VideoStats: 生成统计图标失败")
            return
        }
        if (items.any { it?.getObjectFieldOrNull("a") == iconUrl }) return

        val item = buildStatsItem(activity, iconUrl)
        if (item == null) {
            Log.e("VideoStats: 构建统计按钮失败")
            return
        }
        // 竖屏横向按钮组首项为「不感兴趣」，插到锚点前面
        val index = items.indexOfFirst { titleOf(it) == DISLIKE_TITLE }.coerceAtLeast(0)
        insertItem(component, items, index, item)
        Log.d("VideoStats: 已插入「$STATS_TITLE」入口 index=$index")
    }

    /** 把自定义条目插入按钮组列表；列表不可变时回退为替换组件字段。 */
    private fun insertItem(component: Any, items: List<*>, index: Int, item: Any) {
        if (items is MutableList<*>) {
            @Suppress("UNCHECKED_CAST")
            (items as MutableList<Any?>).add(index, item)
        } else {
            component.setObjectField("a", items.toMutableList().apply { add(index, item) })
        }
    }

    private fun titleOf(item: Any?): String? =
        item?.getObjectFieldOrNull("d")?.callMethodOrNull("getValue") as? String

    /**
     * 复用直播统计的 j523 构建链路（setting.b.a）：
     * 传入空跳转 URL、false 状态的回调与点击回调，点击时走 me71 的自定义 Function0 分支。
     */
    private fun buildStatsItem(activity: Activity, iconUrl: String): Any? {
        val i523Class = "i523".findClassOrNull(mClassLoader) ?: return null
        val v523Class = "v523".findClassOrNull(mClassLoader) ?: return null
        val nmdClass = "nmd".findClassOrNull(mClassLoader) ?: return null
        val jumpTypeClass =
            "com.bilibili.playerbizcommonv2.widget.setting.VideoSettingJumpType"
                .findClassOrNull(mClassLoader) ?: return null
        val settingBClass =
            "com.bilibili.playerbizcommonv2.widget.setting.b"
                .findClassOrNull(mClassLoader) ?: return null

        val badge = nmdClass.new(
            arrayOf<Class<*>>(
                INT_TYPE, INT_TYPE,
                String::class.java, String::class.java, String::class.java, String::class.java,
                String::class.java, String::class.java, String::class.java, String::class.java
            ),
            0, 0, "", "", "", "", "", "", "", ""
        )
        val i523 = i523Class.new(
            arrayOf<Class<*>>(
                String::class.java, String::class.java, BOOL_TYPE, String::class.java,
                BOOL_TYPE, BOOL_TYPE, Map::class.java, String::class.java
            ),
            iconUrl, STATS_TITLE, false, "", false, false, emptyMap<String, String>(), null
        )
        val jumpType = jumpTypeClass.getStaticObjectFieldOrNull("WEB_IN_APP") ?: return null
        val v523 = v523Class.new(
            arrayOf<Class<*>>(String::class.java, BOOL_TYPE, jumpTypeClass, nmdClass),
            "", false, jumpType, badge
        )

        val activityRef = WeakReference(activity)
        val click: () -> Unit = click@{
            val act = activityRef.get() ?: return@click
            if (act.isFinishing || act.isDestroyed) return@click
            VideoStatsStore.dismissPanel(act)
            openStatsDialog(act)
        }

        // 模块的 Kotlin 标准库会被重定位，Function0/Function1 与宿主的
        // kotlin.jvm.functions.Function0/Function1 不是同一个类；
        // 因此按宿主构造器的参数类型用动态代理实现接口，不能直接传模块 lambda。
        val ctor = settingBClass.declaredConstructors.firstOrNull { it.parameterTypes.size == 4 }
            ?: return null
        val fn0 = ctor.parameterTypes[0]
        val fn1 = ctor.parameterTypes[1]
        if (!fn0.isInterface || !fn1.isInterface) return null
        val unit = hostUnit()
        val noop0 = hostCallback(fn0) { unit }
        val noop1 = hostCallback(fn1) { unit }
        val clickFn = hostCallback(fn0) {
            click()
            unit
        }
        val settingB = try {
            ctor.isAccessible = true
            ctor.newInstance(noop0, noop1, noop1, noop1)
        } catch (t: Throwable) {
            Log.e("VideoStats: 构造 setting.b 失败 $t")
            return null
        }

        val builder = settingBClass.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterTypes.size == 9 && it.returnType.name == "j523"
        } ?: return null
        // 0x4|0x8|0x20|0x100：默认标题 StateFlow、默认返回 false 的 oqv、默认曝光/初始化回调。
        return try {
            builder.invoke(null, settingB, i523, v523, null, null, clickFn, null, null, 0x12c)
        } catch (t: Throwable) {
            Log.e("VideoStats: 构建 j523 按钮失败 $t")
            null
        }
    }

    /** 用宿主侧接口创建 Function0/Function1 动态代理。 */
    private fun hostCallback(iface: Class<*>, action: () -> Any?): Any =
        Proxy.newProxyInstance(
            iface.classLoader ?: mClassLoader,
            arrayOf(iface)
        ) { proxy, method, args ->
            when (method.name) {
                "invoke" -> action()
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "VideoStatsCallback"
                else -> null
            }
        }

    private fun hostUnit(): Any? = runCatchingOrNull {
        Class.forName("kotlin.Unit", false, mClassLoader).getField("INSTANCE").get(null)
    }

    /** 面板关闭动画结束后弹出统计面板。 */
    private fun openStatsDialog(activity: Activity) {
        Handler(Looper.getMainLooper()).postDelayed({
            if (!activity.isFinishing && !activity.isDestroyed) {
                runCatching {
                    LiveStatsDialog(
                        activity,
                        title = VIDEO_STATS_TITLE,
                        emptyStatus = "正在获取视频播放器信息…"
                    ) { VideoStatsCollector.collect(activity) }.show()
                }.onFailure { Log.e("VideoStats: 打开统计信息失败 $it") }
            }
        }, 120L)
    }

    /** 记录 MenuService 的更多选项面板（e 构建器 + gemini 适配器），点击时用它关闭面板。 */
    private fun installPanelDismiss() {
        val builderClass = "com.bilibili.app.screen.adjust.widget.e"
            .findClassOrNull(mClassLoader) ?: return
        builderClass.hookAfterAllConstructors { param ->
            runCatching {
                val builder = param.thisObject ?: return@runCatching
                val activity = builder.getObjectFieldOrNull("a") as? Activity ?: return@runCatching
                val content = builder.getObjectFieldOrNull("b") ?: return@runCatching
                val adapter = content.callMethodOrNull("getAdapter") ?: return@runCatching
                if (adapter.javaClass.name != "com.bilibili.app.gemini.ui.d") return@runCatching
                VideoStatsStore.registerBuilder(activity, builder)
            }.onFailure { Log.e("VideoStats: 记录更多选项面板失败 $it") }
        }
    }

    /**
     * 全屏「更多」面板：PlayerSettingFunctionWidget2.onWidgetShow 构建顶部按钮行后，
     * 把自定义 c732 插到「听视频」前面。
     */
    private fun installFullscreenEntry() {
        val widgetClass =
            "com.bilibili.playerbizcommonv2.widget.setting.PlayerSettingFunctionWidget2"
                .findClassOrNull(mClassLoader) ?: return
        val method = widgetClass.declaredMethods.firstOrNull {
            it.name == "onWidgetShow" && it.parameterTypes.isEmpty()
        } ?: run {
            Log.d("VideoStats: 未找到 PlayerSettingFunctionWidget2.onWidgetShow")
            return
        }
        method.hookAfterMethod { param ->
            runCatching {
                if (param.hasThrowable()) return@runCatching
                val widget = param.thisObject ?: return@runCatching
                val context = widget.getObjectFieldOrNull("j") as? Context
                val activity = findActivity(context)
                val core = widget.getObjectFieldOrNull("l")
                VideoStatsStore.register(activity, core)

                val adapter = widget.getObjectFieldOrNull("x") ?: return@runCatching
                val data = adapter.getObjectFieldOrNull("c") as? List<*> ?: return@runCatching
                // updateData 接收的是 UIComponent 列表，顶部按钮行组件 e732 直接位于其中
                val component = data.asSequence()
                    .mapNotNull { element ->
                        val candidate = element ?: return@mapNotNull null
                        if (isFullscreenTopComponent(candidate)) candidate
                        else candidate.getObjectFieldOrNull("a")
                            ?.takeIf { isFullscreenTopComponent(it) }
                    }
                    .firstOrNull()
                if (component == null) {
                    Log.e("VideoStats: 全屏设置列表中没有顶部按钮组件")
                    return@runCatching
                }
                ensureFullscreenEntry(activity, widget, component)
            }.onFailure { Log.e("VideoStats: 注入全屏统计信息入口失败 $it") }
        }
        Log.d("VideoStats: 已安装全屏更多面板入口 Hook")
    }

    private fun isFullscreenTopComponent(component: Any): Boolean {
        if (component.javaClass.name == FULLSCREEN_TOP_COMPONENT_CLASS) return true
        val items = component.getObjectFieldOrNull("a") as? List<*> ?: return false
        return items.firstOrNull()?.javaClass?.name == FULLSCREEN_ITEM_CLASS
    }

    private fun ensureFullscreenEntry(activity: Activity?, widget: Any, component: Any) {
        val items = component.getObjectFieldOrNull("a") as? List<*> ?: return
        if (items.any { it?.getIntFieldOrNull("a") == SENTINEL_STRING_ID }) return

        val item = buildFullscreenItem(activity, widget)
        if (item == null) {
            Log.e("VideoStats: 构建全屏统计按钮失败")
            return
        }
        val anchorIndex = items.indexOfFirst { it?.getIntFieldOrNull("a") == LISTEN_TITLE_RES }
        val index = if (anchorIndex >= 0) anchorIndex else 0
        insertItem(component, items, index, item)
        Log.d("VideoStats: 已插入全屏「$STATS_TITLE」入口 index=$index")
    }

    /** 构造全屏顶部按钮行使用的 c732（标题资源 id + 图标资源 id + 点击回调 + 可见/可用标记）。 */
    private fun buildFullscreenItem(activity: Activity?, widget: Any): Any? {
        val itemClass = FULLSCREEN_ITEM_CLASS.findClassOrNull(mClassLoader) ?: return null
        val ctor = itemClass.declaredConstructors.firstOrNull { it.parameterTypes.size == 5 }
            ?: return null
        val fn0 = ctor.parameterTypes[2]
        if (!fn0.isInterface) return null
        val unit = hostUnit()
        val activityRef = WeakReference(activity)
        val widgetRef = WeakReference(widget)
        val clickFn = hostCallback(fn0) {
            val act = activityRef.get() ?: VideoStatsStore.latestActivity()
            dismissFullscreenPanel(widgetRef.get())
            if (act != null) openStatsDialog(act)
            unit
        }
        return try {
            ctor.isAccessible = true
            ctor.newInstance(SENTINEL_STRING_ID, SENTINEL_DRAWABLE_ID, clickFn, true, true)
        } catch (t: Throwable) {
            Log.e("VideoStats: 构造 c732 失败 $t")
            null
        }
    }

    /** 全屏面板由 AbsFunctionWidgetService 承载，点击后通过 hideWidget(token) 关闭。 */
    private fun dismissFullscreenPanel(widget: Any?) {
        if (widget == null) return
        runCatching {
            val service = widget.getObjectFieldOrNull("t") ?: return
            val token = widget.callMethodOrNull("getToken") ?: return
            val tokenClass =
                "tv.danmaku.biliplayerv2.service.FunctionWidgetToken"
                    .findClassOrNull(mClassLoader) ?: token.javaClass
            service.callMethodOrNull("hideWidget", arrayOf(tokenClass), token)
        }.onFailure { Log.e("VideoStats: 关闭全屏更多面板失败 $it") }
    }

    private fun findActivity(context: Context?): Activity? {
        var current: Context? = context
        var depth = 0
        while (current != null && depth < MAX_CONTEXT_DEPTH) {
            if (current is Activity) return current
            current = (current as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return VideoStatsStore.latestActivity()
    }

    /**
     * 全屏按钮的标题/图标只能来自宿主资源 id：
     * 选用两个宿主中未被使用的哨兵资源 id，分别在 Compose stringResource 与图标加载处替换为
     * 「统计信息」文案和模块内置的统计图标，避免修改宿主资源表。
     */
    private fun installResourceOverrides() {
        val stringResClass =
            "androidx.compose.ui.res.StringResources_androidKt".findClassOrNull(mClassLoader)
        val stringMethod = stringResClass?.declaredMethods?.firstOrNull {
            it.name == "stringResource" && it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == INT_TYPE && it.parameterTypes[2] == INT_TYPE
        }
        if (stringMethod != null) {
            stringMethod.hookAfterMethod { param ->
                if ((param.args[0] as? Int) == SENTINEL_STRING_ID) {
                    param.result = STATS_TITLE
                }
            }
        } else {
            Log.d("VideoStats: 未找到 Compose stringResource，全屏标题可能无法替换")
        }

        val iconClass = "com.bilibili.iconfont.KtxKt".findClassOrNull(mClassLoader)
        val iconMethod = iconClass?.declaredMethods?.firstOrNull {
            it.name == "getAppCompatDrawable" && it.parameterTypes.size == 2 &&
                    it.parameterTypes[0].name == "android.content.Context" &&
                    it.parameterTypes[1] == INT_TYPE
        }
        if (iconMethod != null) {
            iconMethod.hookAfterMethod { param ->
                if ((param.args[1] as? Int) == SENTINEL_DRAWABLE_ID) {
                    statsDrawable()?.let { param.result = it }
                }
            }
        } else {
            Log.d("VideoStats: 未找到图标加载方法，全屏图标可能无法替换")
        }
    }

    private fun statsDrawable() = runCatchingOrNull {
        XposedInit.moduleRes
            .getDrawable(R.drawable.ic_setting_live_stats, null)?.mutate()
    }

    /** 把模块内置的统计图标渲染到宿主缓存目录，供 Compose 图片加载器以 file:// 读取。 */
    private fun statsIconUrl(context: Context): String? = runCatchingOrNull {
        val file = File(context.cacheDir, ICON_FILE)
        if (!file.exists() || file.length() <= 0L) {
            val drawable = statsDrawable() ?: return@runCatchingOrNull null
            val size = ICON_SIZE
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        "file://${file.absolutePath}"
    }

    companion object {
        private const val STATS_TITLE = "统计信息"
        private const val DISLIKE_TITLE = "不感兴趣"
        private const val VIDEO_STATS_TITLE = "视频统计信息"
        private const val ICON_FILE = "biliroaming_video_stats.png"
        private const val ICON_SIZE = 96
        private const val FULLSCREEN_TOP_COMPONENT_CLASS = "e732"
        private const val FULLSCREEN_ITEM_CLASS = "c732"
        private const val LISTEN_TITLE_RES = 0x7f113505
        // 宿主中未被引用的字符串/图标资源 id，仅作为全屏按钮资源的哨兵占位
        private const val SENTINEL_STRING_ID = 0x7f110002
        private const val SENTINEL_DRAWABLE_ID = 0x7f080002
        private const val MAX_CONTEXT_DEPTH = 5
        private val INT_TYPE: Class<*> = Int::class.javaPrimitiveType!!
        private val BOOL_TYPE: Class<*> = Boolean::class.javaPrimitiveType!!
    }
}

/** 当前视频页的 IPlayerCoreService 与更多选项面板构建器（弱引用，按 Activity 对应）。 */
internal object VideoStatsStore {
    private val lock = Any()
    private val cores = WeakHashMap<Activity, WeakReference<Any>>()
    private val builders = WeakHashMap<Activity, WeakReference<Any>>()
    @Volatile
    private var latestCore: WeakReference<Any>? = null
    @Volatile
    private var latestActivity: WeakReference<Activity>? = null

    fun register(activity: Activity?, core: Any?) {
        synchronized(lock) {
            if (activity != null) {
                latestActivity = WeakReference(activity)
                if (core != null) cores[activity] = WeakReference(core)
            }
            if (core != null) latestCore = WeakReference(core)
        }
    }

    fun latestActivity(): Activity? = synchronized(lock) { latestActivity?.get() }

    fun coreFor(activity: Activity?): Any? = synchronized(lock) {
        if (activity != null) cores[activity]?.get()?.let { return it }
        latestCore?.get()
    }

    fun registerBuilder(activity: Activity?, builder: Any) {
        if (activity == null) return
        synchronized(lock) { builders[activity] = WeakReference(builder) }
    }

    fun dismissPanel(activity: Activity?) {
        val builder = synchronized(lock) { builders.remove(activity)?.get() } ?: return
        runCatching { builder.callMethodOrNull("a") }
    }
}

/** 汇总当前视频播放器（IPlayerCoreService → MediaPlayContextImpl → IJK）与流元数据。 */
internal object VideoStatsCollector {

    fun collect(activity: Activity?): LiveStatsSnapshot {
        val core = VideoStatsStore.coreFor(activity) ?: return LiveStatsSnapshot()
        val mpc = mediaContext(core)
        val adapter = mpc?.getObjectFieldOrNull("b")
        val rawPlayer = adapter?.callMethodOrNull("getMediaPlayer")
            ?: adapter?.getObjectFieldOrNull("b")
        val ijk = rawPlayer?.takeIf { it.javaClass.name == IJK_PLAYER_CLASS }
            ?: currentIjkPlayer(activity)
        val mediaInfo = ijk?.callMethodOrNull("getMediaInfo")
            ?: adapter?.callMethodOrNull("getMediaInfo")
            ?: mpc?.callMethodOrNull("getMediaInfo")

        val mediaResource = core.callMethodOrNull("getMediaResource")
        val playIndex = mediaResource?.callMethodOrNull("getPlayIndex")
        val dash = mediaResource?.callMethodOrNull("getDashResource")
        val videoStreams = dash?.getObjectFieldOrNull("b") as? List<*>
        val audioStreams = dash?.getObjectFieldOrNull("c") as? List<*>

        val urlCandidates = listOf(
            core.callMethodOrNull("getCurrentPlayUrl", false) as? String,
            core.callMethodOrNull("getCurrentPlayUrl", true) as? String,
            ijk?.callMethodOrNull("getDataSource") as? String,
            ijk?.callMethodOrNull("getTrackerUrl", false) as? String,
            ijk?.callMethodOrNull("getTrackerUrl", true) as? String,
            playIndex?.getObjectFieldOrNull("mNormalMrl") as? String,
        )
        val playUrl = firstRemoteHttpUrl(*urlCandidates.toTypedArray())
        val quality = core.callMethodOrNull("getCurrentQuality").intOrZero().takeIf { it > 0 }
            ?: playIndex?.getIntFieldOrNull("mQuality")
            ?: 0
        val qnDesc = (playIndex?.getObjectFieldOrNull("mDescription") as? String)?.takeIf { it.isNotBlank() }
            ?: (playIndex?.getObjectFieldOrNull("mPithyDescription") as? String)?.takeIf { it.isNotBlank() }
            ?: videoQualityLabel(quality)

        val videoId = ijk?.callMethodOrNull("getCurrentVideoId").intOrZero().takeIf { it > 0 }
            ?: quality
        // 同一清晰度可能同时存在多种编码的流，且不同编码的 URL 往往只有 query 不同。
        // 用播放器当前实际编码（item.mVideoCodecType / 原生 MediaInfo codec_name）作为匹配提示，
        // 避免按 path 或按 qn 取到另一种编码的 DashMediaIndex，导致统计的编码模式与解码器不一致。
        val item = ijk?.getObjectFieldOrNull("mItem")
        val nativeVideoStream = mediaInfo?.getObjectFieldOrNull("mMeta")
            ?.getObjectFieldOrNull("mVideoStream")
        val tracker = ijk?.getObjectFieldOrNull("mIjkMediaPlayerTracker")
        val codecHint = codecIdFromName(nativeVideoStream?.getObjectFieldOrNull("mCodecName") as? String)
            ?: codecIdFromName(tracker?.getObjectFieldOrNull("mVcodec") as? String)
            ?: item?.getIntFieldOrNull("mVideoCodecType")
                ?.takeIf {
                    it == CODEC_ID_H264 || it == CODEC_ID_H265 ||
                            it == CODEC_ID_AV1 || it == CODEC_ID_VVC
                }
        val videoStream = findDashStream(videoStreams, playUrl, videoId, codecHint)
            ?: findDashStream(videoStreams, null, quality, codecHint)
            ?: videoStreams?.firstOrNull { codecHint != null && it?.getIntFieldOrNull("g") == codecHint }
            ?: videoStreams?.firstOrNull()
        val audioId = ijk?.callMethodOrNull("getCurrentAudioId").intOrZero()
        val audioIndex = adapter?.callMethodOrNull("getCurrentAudioIndex").intOrZero()
        val audioStream = findDashStream(audioStreams, null, audioId)
            ?: audioStreams?.let { list ->
                if (audioIndex in list.indices) list[audioIndex] else list.firstOrNull()
            }

        val width = videoStream?.getIntFieldOrNull("l")?.takeIf { it > 0 } ?: 0
        val height = videoStream?.getIntFieldOrNull("m")?.takeIf { it > 0 } ?: 0
        val bandwidth = videoStream?.getIntFieldOrNull("f")?.takeIf { it > 0 }
        val audioBandwidth = audioStream?.getIntFieldOrNull("f")?.takeIf { it > 0 }
        val codec = videoStream?.getIntFieldOrNull("g")?.takeIf { it > 0 }
            ?: codecHint
            ?: (mediaResource?.callMethodOrNull("getMVideoCodeId") as? Number)?.toInt()
        val format = (mediaResource?.callMethodOrNull("getMFormat") as? String)?.takeIf { it.isNotBlank() }
            ?: if (videoStreams != null) "dash" else null
        val streamMeta = StatsStreamMeta(
            url = playUrl,
            masterUrl = videoStream?.getObjectFieldOrNull("d") as? String,
            codec = codec,
            qn = quality,
            qnDesc = qnDesc,
            format = format,
            bandwidth = bandwidth,
            width = width.takeIf { it > 0 },
            height = height.takeIf { it > 0 },
            audioBandwidth = audioBandwidth,
        )

        val fpsFallback = core.callMethodOrNull("getVideoFps").floatOrZero().takeIf { it > 0f }
            ?: parseFrameRate(videoStream?.getObjectFieldOrNull("k") as? String)
        val tcpSpeed = core.callMethodOrNull("getTcpSpeed").longOrZero()
        return PlayerStatsCollector.collect(
            PlayerStatsInput(
                hasPlayer = ijk != null || adapter != null,
                ijk = ijk,
                mediaInfo = mediaInfo,
                mediaInfoHolder = mpc,
                urlCandidates = listOf(playUrl, streamMeta.masterUrl),
                streamMeta = streamMeta,
                qn = quality,
                qnDesc = qnDesc,
                codec = codec,
                fpsFallback = fpsFallback,
                netSpeedBpsFallback = if (tcpSpeed > 0L) tcpSpeed * 8L else 0L,
            )
        )
    }

    /**
     * IPlayerCoreService 可能被 TheseusPlayerContainerProvider 的装饰器包装
     * （TheseusPlayerContainerProvider$...$1$1$1：字段 b 为真实核心服务 fj22，字段 c 是无关的 keel.player.b）。
     * 不能直接取 core.c，需沿装饰链向下解包，直到拿到持有 MediaPlayContextImpl 的核心。
     */
    private fun mediaContext(core: Any): Any? {
        var current: Any? = core
        repeat(MAX_CORE_DEPTH) {
            val candidate = current ?: return null
            val context = candidate.getObjectFieldOrNull("c")
            if (context?.javaClass?.name == MEDIA_CONTEXT_CLASS) return context
            val wrapped = candidate.getObjectFieldOrNull("b") ?: return null
            if (wrapped === candidate) return null
            val wrappedContext = wrapped.getObjectFieldOrNull("c")
            if (wrappedContext?.javaClass?.name != MEDIA_CONTEXT_CLASS && !isCoreService(wrapped)) {
                return null
            }
            current = wrapped
        }
        return null
    }

    private fun isCoreService(obj: Any): Boolean {
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null) {
            if (clazz.interfaces.any { it.name == CORE_SERVICE_CLASS }) return true
            clazz = clazz.superclass
        }
        return false
    }

    /** 兜底：IjkMediaPlayer 构造时会把实例写入静态字段 mCurPlayer。 */
    private fun currentIjkPlayer(activity: Activity?): Any? = runCatchingOrNull {
        val clazz = IJK_PLAYER_CLASS.findClassOrNull(activity?.classLoader) ?: return@runCatchingOrNull null
        val player = clazz.getStaticObjectFieldOrNull("mCurPlayer") ?: return@runCatchingOrNull null
        player.takeIf { it.javaClass.name == IJK_PLAYER_CLASS }
    }

    private const val MAX_CORE_DEPTH = 5
    private const val CORE_SERVICE_CLASS = "tv.danmaku.biliplayerv2.service.IPlayerCoreService"
    private const val MEDIA_CONTEXT_CLASS = "tv.danmaku.videoplayer.coreV2.MediaPlayContextImpl"
    private const val IJK_PLAYER_CLASS = "tv.danmaku.ijk.media.player.IjkMediaPlayer"
    private const val CODEC_ID_H264 = 7
    private const val CODEC_ID_H265 = 12
    private const val CODEC_ID_AV1 = 13
    private const val CODEC_ID_VVC = 14

    private fun findDashStream(
        streams: List<*>?,
        playUrl: String?,
        id: Int,
        codecId: Int? = null
    ): Any? {
        if (streams.isNullOrEmpty()) return null
        val fullUrl = playUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeUrl(it) }
        if (fullUrl != null) {
            streams.firstOrNull { stream ->
                val base = stream?.getObjectFieldOrNull("d") as? String
                val backups = stream?.getObjectFieldOrNull("e") as? List<*>
                normalizeUrlOrNull(base) == fullUrl ||
                        backups?.any { normalizeUrlOrNull(it as? String) == fullUrl } == true
            }?.let { return it }
        }
        val key = urlKey(playUrl)
        if (key != null) {
            val matches = streams.filter { stream ->
                val base = stream?.getObjectFieldOrNull("d") as? String
                val backups = stream?.getObjectFieldOrNull("e") as? List<*>
                urlKey(base) == key || backups?.any { urlKey(it as? String) == key } == true
            }
            if (matches.isNotEmpty()) {
                return matches.firstOrNull { codecId != null && it?.getIntFieldOrNull("g") == codecId }
                    ?: matches.first()
            }
        }
        if (id > 0) {
            val sameId = streams.filter { it?.getIntFieldOrNull("b") == id }
            if (sameId.isNotEmpty()) {
                return sameId.firstOrNull { codecId != null && it?.getIntFieldOrNull("g") == codecId }
                    ?: sameId.first()
            }
        }
        return null
    }

    private fun normalizeUrlOrNull(url: String?): String? =
        url?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeUrl(it) }

    private fun videoQualityLabel(qn: Int): String? = when (qn) {
        127 -> "8K"
        126 -> "杜比视界"
        125 -> "HDR"
        120 -> "4K"
        116 -> "1080P60"
        112 -> "1080P+"
        80 -> "1080P"
        74 -> "720P60"
        64 -> "720P"
        32 -> "480P"
        16 -> "360P"
        6 -> "240P"
        else -> null
    }
}
