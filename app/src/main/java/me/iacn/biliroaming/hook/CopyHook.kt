package me.iacn.biliroaming.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.style.ClickableSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.PopupWindow
import android.widget.TextView
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import org.json.JSONObject

class CopyHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {

        /** 仅详情/动态页开启文本捕获，避免普通浏览时的捕获开销。 */
        @Volatile
        private var captureEnabled = false

        /** 当前前台是否是长按复制目标页面；非目标页面触摸回调直接返回。 */
        @Volatile
        private var targetPageActive = false

        // 9.8.0 resources.arsc 中实际存在的动态文字 id（dy_opus_copy_right_id 不存在，不再列出）
        private val DYNAMIC_COPYABLE_IDS = arrayOf(
            "dy_card_text",
            "dy_opus_paragraph_desc",
            "dy_opus_paragraph_title",
            "dy_opus_paragraph_text",
        )

        // 简介视图 -> 完整简介文本
        private val descFullText = java.util.WeakHashMap<View, String>()

        /** Activity 层长按识别阈值 */
        private const val LONG_PRESS_MS = 450L
        private const val LONG_PRESS_SLOP_DP = 20f

        /**
         * 启用长按兜底的页面类名关键字。
         * 9.8.0 的动态/opus 详情页类名不一定包含 "detail"，因此放宽为一组关键字。
         */
        private val TARGET_PAGE_KEYWORDS = arrayOf(
            "detail", "opus", "dynamic", "followinglist", "intro", "bangumi", "vertex"
        )

        /** 评论区起始标记：页面标题/排序栏/评论详情头。 */
        private val COMMENT_HEADER_REGEX =
            Regex("^(热门评论|全部评论|相关回复共\\d+条|评论详情)$")

        /** 动态页顶部的“评论 N / 赞和转发 N”页签。 */
        private val COMMENT_TAB_REGEX = Regex("^(评论|赞和转发)(\\s*\\d+)?$")

        /** 评论元数据里的相对时间，如“4小时前 山西”。 */
        private val COMMENT_TIME_REGEX =
            Regex("^(刚刚|\\d+秒前|\\d+分钟前|\\d+小时前|\\d+天前|\\d+周前|昨天|前天)(\\s+.*)?$")

        private val DATE_TIME_REGEX =
            Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})")
        private val DATE_ONLY_REGEX = Regex("^\\d{1,2}月\\d{1,2}日(\\s+.*)?$")
        private val BADGE_REGEX = Regex("^CD\\.\\s*\\d+$")
        private val REPLY_COUNT_REGEX = Regex("^.*共\\d+条回复$")

        /** 动态评论详情页头部：“评论详情”或“相关回复共N条”。 */
        private val COMMENT_DETAIL_HEADER_REGEX = Regex("^(评论详情|相关回复共\\d+条)$")

        /** Intent 里这些 key 虽然含 "id"，但属于作者/用户/房间/评论/视频等，不能当动态 id。 */
        private val NON_CONTENT_ID_KEYWORDS = arrayOf(
            "mid", "uid", "user", "author", "up_", "upid", "room", "live",
            "cover", "avatar", "title", "comment", "reply", "aid", "bvid",
            "spmid", "track", "session"
        )

        /** 不属于正文的界面标签，长按命中时直接忽略，避免误复制标签或回落到评论区。 */
        private val META_WORDS = setOf(
            "回复", "热门评论", "全部评论", "按热度", "按时间", "展开", "收起",
            "查看更多", "查看对话", "点我发评论", "评论详情", "关注", "已关注",
            "转发", "收藏", "点赞", "投币", "分享", "不喜欢", "发送弹幕", "关闭弹幕"
        )
    }

    /** 复制弹窗去重（同一内容 1.5s 内只弹一次）。 */
    private var lastCopyDialogText: String? = null
    private var lastCopyDialogAt = 0L

    /** 任意复制弹窗的最后显示时间：同一次长按只允许弹一个窗口。 */
    private var lastAnyCopyDialogAt = 0L

    /** 长按允许的手指抖动范围（按屏幕密度换算成 px）。 */
    private var pressSlopPx = 48f

    /** 本次按下的长按判定时长（不低于系统长按阈值，确保 App 原生长按复制先触发）。 */
    private var pressThresholdMs = LONG_PRESS_MS

    /** 本次按下是否来自屏幕底部手势区（全面屏上滑退出），此类触摸不参与长按。 */
    private var pressFromGestureZone = false

    @Volatile
    private var pressDownAt = 0L

    @Volatile
    private var pressDownX = 0f

    @Volatile
    private var pressDownY = 0f

    /**
     * B 站自身长按“全文复制”写入剪贴板的文本。
     *
     * 9.8.0 的 opus 详情页长按正文会触发 App 自带的复制（`J81/a` 的 `a(String)` /
     * `c(String)`，最终写入系统剪贴板）。这里同时拦截 `J81/a` 与
     * `ClipboardManager.setPrimaryClip`，记录这份文本作为动态正文的唯一识别来源，
     * 不再走缓存/接口推断，避免误取到评论区文字。
     */
    @Volatile
    private var appCopiedText: String? = null

    @Volatile
    private var appCopiedAt = 0L

    /** 本次按下前的剪贴板文本，用于识别长按后新增的“全文复制”内容。 */
    @Volatile
    private var clipboardBeforePress: String? = null

    /** 最近一次捕获的全文复制文本（动态正文），用于评论区候选反向排除。 */
    @Volatile
    private var lastNativeCopyText: String? = null

    /** 已经安装过长按监听的 View（弱引用），避免重复安装。 */
    private val deepLongClickViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    @Volatile
    private var composeTextCaptureInstalled = false

    override fun startHook() {
        // 记录当前 Activity，供需要窗口 token 的对话框使用
        CurrentActivity.install()
        installComposeTextCapture()
        installPageIdCapture()

        // 旧版视频简介复制入口（UgcIntroductionComponent）
        instance.descCopyView().zip(instance.descCopy()).forEach { p ->
            val clazz = p.first ?: return@forEach
            val method = p.second ?: return@forEach
            clazz.replaceMethod(
                method,
                View::class.java,
                ClickableSpan::class.java
            ) { param ->
                param.thisObject.getFirstFieldByExactTypeOrNull<SpannableStringBuilder>()?.let {
                    val view = param.args[0] as View
                    showCopyDialog(view.context, it, param)
                } ?: (param.args[0] as? TextView)?.let { tv ->
                    showCopyDialog(tv.context, tv.text, param)
                }
            }
        }

        installAppCopyCapture()
        installDetailLongPressFallback()
        installVideoDescHooks()

        hookDynamicDescHolders()
        hookCommentCopies()
        hookOperateClickCopy()
    }

    // ------------------------------------------------------------------ 各类控件的长按复制 hook

    /**
     * 9.8.0 的视频简介视图为 tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView，
     * 不再自带复制监听器。这里在简介 setter 触发时捕获全文，并拦截 performLongClick
     * 弹复制对话框。
     */
    private fun installVideoDescHooks() {
        "tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView"
            .findClassOrNull(mClassLoader)?.let { clazz ->
                fun capture(view: View, text: CharSequence?) {
                    val value = text?.toString()?.takeIf { it.isNotEmpty() } ?: return
                    // 展开态/收起态的 setter 调用顺序不固定，只保留最长的一份，保证"复制全部"拿到全文。
                    val old = descFullText[view]
                    if (old == null || value.length > old.length) descFullText[view] = value
                }

                fun installDescLongClick(view: View) {
                    installLongClickDeep(view, { pressed ->
                        val full = descFullText[pressed]?.takeIf { it.isNotEmpty() }
                            ?: descFullText[view]?.takeIf { it.isNotEmpty() }
                        if (full.isNullOrEmpty()) return@installLongClickDeep false
                        showLongPressCopyDialog(pressed.context, full)
                        true
                    }, "简介")
                }

                listOf("T", "setOriginText", "setExpandedDesc", "setRetractedDesc").forEach { name ->
                    clazz.hookAfterAllMethods(name) { param ->
                        val view = param.thisObject as? View ?: return@hookAfterAllMethods
                        capture(view, extractDescText(param.args.getOrNull(0)))
                        installDescLongClick(view)
                    }
                }
                // 部分路径直接用 setText 设置简介文本，同样要捕获全文并安装长按监听
                clazz.hookAfterMethod(
                    "setText", CharSequence::class.java, TextView.BufferType::class.java
                ) { param ->
                    val view = param.thisObject as? View ?: return@hookAfterMethod
                    capture(view, param.args.getOrNull(0) as? CharSequence)
                    installDescLongClick(view)
                }
                // 9.8.0 的简介控件在 setter 触发时尚未挂载/布局，真正的文字控件是之后才添加的子 View。
                // 因此在挂载与每次布局时重新递归安装监听，覆盖后来加入的子 View。
                clazz.hookAfterMethod("onAttachedToWindow") { param ->
                    (param.thisObject as? View)?.let { installDescLongClick(it) }
                }
                clazz.hookAfterMethod(
                    "onLayout",
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ) { param ->
                    (param.thisObject as? View)?.let { installDescLongClick(it) }
                }

                val longClickHooker: Hooker = hooker@{ param ->
                    val view = param.thisObject as? View ?: return@hooker
                    val text = descFullText[view]?.takeIf { it.isNotEmpty() }
                        ?: runCatchingOrNull {
                            (view.callMethodOrNull("getTextBuilder")?.callMethodOrNull("a") as? CharSequence)
                        }?.takeIf { !it.isNullOrEmpty() }
                        ?: runCatchingOrNull {
                            view.getFirstFieldByExactTypeOrNull<CharSequence>() as? CharSequence
                        }?.takeIf { !it.isNullOrEmpty() }
                        ?: (view as? TextView)?.text?.takeIf { !it.isNullOrEmpty() }
                    if (text.isNullOrEmpty()) return@hooker
                    showLongPressCopyDialog(view.context, text)
                    param.result = true
                }
                clazz.hookBeforeMethod("performLongClick", hooker = longClickHooker)
                if (runCatchingOrNull {
                        clazz.getDeclaredMethod(
                            "performLongClick",
                            Float::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType
                        )
                    } != null
                ) {
                    clazz.hookBeforeMethod(
                        "performLongClick",
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        hooker = longClickHooker
                    )
                }
            }
    }

    private fun hookDynamicDescHolders() {
        instance.dynamicDescHolderListeners().forEach { c ->
            c?.replaceMethod("onLongClick", View::class.java) { param ->
                val itemView = param.args[0] as? View
                val textView = DYNAMIC_COPYABLE_IDS.asSequence()
                    .mapNotNull { getId(it).takeIf { id -> id != 0 } }
                    .mapNotNull { itemView?.findViewById<TextView>(it) }
                    .firstOrNull()
                if (textView == null) {
                    Log.toast("找不到动态内容", true)
                } else {
                    val text: CharSequence? =
                        if (instance.ellipsizingTextViewClass?.isInstance(textView) == true) {
                            textView.getFirstFieldByExactTypeOrNull<CharSequence>()
                        } else {
                            textView.text
                        }
                    if (!text.isNullOrEmpty()) showCopyDialog(textView.context, text, param)
                }
                true
            }
        }
    }

    private fun hookCommentCopies() {
        val commentCopyHook = fun(param: MethodHookParam, idName: String): Any? {
            if (param.args[0] is FrameLayout) return param.invokeOriginalMethod()
            val view = (param.args[0] as? View)
                ?.findViewById<View>(getId(idName))
                ?.takeIf {
                    instance.commentSpanTextViewClass?.isInstance(it) == true ||
                        instance.commentSpanEllipsisTextViewClass?.isInstance(it) == true
                }
            val text = view?.getFirstFieldByExactTypeOrNull<CharSequence>()
            if (view != null && text != null) {
                showCopyDialog(view.context, text, param)
            } else {
                Log.toast("找不到评论内容", true)
            }
            return true
        }
        instance.commentCopyClass?.replaceMethod("onLongClick", View::class.java) {
            commentCopyHook(it, "message")
        }
        instance.commentCopyNewClass?.replaceMethod("onLongClick", View::class.java) {
            commentCopyHook(it, "comment_message")
        }

        instance.comment3CopyClass?.let { c ->
            instance.comment3Copy()?.let { m ->
                val index = instance.comment3ViewIndex()
                c.replaceAllMethods(m) { param ->
                    val view = param.args[index] as View
                    view.getFirstFieldByExactTypeOrNull<CharSequence>()?.let { text ->
                        showCopyDialog(view.context, text, param)
                    }
                    true
                }
            }
        }

        // 9.8.0 的评论/动态评论存在多个渲染控件，逐个挂载以覆盖不同页面的评论
        listOf(
            "com.bilibili.app.comment3.ui.widget.RichTextView",
            "com.bilibili.app.comment3.ui.nextwidget.NextExpandableTextView",
            "com.bilibili.app.comment3.ui.nextwidget.NextExperiment3ExpandableTextView",
            "com.bilibili.app.comment3.ui.widget.ExpandableTextView",
            "com.bilibili.app.comm.comment2.widget.CommentExpandableTextView",
            "com.bilibili.app.comment3.ui.widget.imagecardviewer.ui.widget.CardExpandableTextView"
        ).forEach { className ->
            val cls = className.findClassOrNull(mClassLoader) ?: return@forEach
            cls.hookAfterMethod(
                "setText", CharSequence::class.java, TextView.BufferType::class.java
            ) { param ->
                val view = param.thisObject as? View ?: return@hookAfterMethod
                installLongClickDeep(view, { pressed ->
                    (pressed as? TextView)?.text?.let { text ->
                        showLongPressCopyDialog(pressed.context, text)
                    }
                    true
                }, "评论")
            }
        }
    }

    /** 旧版分享面板的“复制”内容解析（保留旧版本兼容）。 */
    private fun hookOperateClickCopy() {
        val onClickName = instance.onOperateClick() ?: return
        val contentStringName = instance.getContentString() ?: return
        val hostClassName = instance.operateClickHostClass() ?: return
        val hostClass = hostClassName.from(mClassLoader) ?: return
        val hookMethod = hostClass.declaredMethods.find { it.name == onClickName } ?: return

        fun parseContentText(json: String): String? = runCatchingOrNull { json.toJSONObject() }?.run {
            optString("content").ifEmpty {
                buildString {
                    appendLine(optString("title").trim())
                    appendLine(optString("text").trim())
                    optJSONArray("modules")?.run {
                        asSequence<JSONObject>().map {
                            it.optString("title") + "：" + it.optString("detail")
                        }.joinToString("\n").run { append(this) }
                    }
                }.run { removeSuffix("\n") }
            }.ifEmpty { null }
        }

        hookMethod.hookBeforeMethod { param ->
            // Repost guard: last arg == first arg
            if (param.args.size >= 2 && param.args.last() != param.args.first()) {
                return@hookBeforeMethod
            }
            val targetClass = param.thisObject.javaClass
            val activity = (param.thisObject as? Activity)
                ?: targetClass.declaredFields.find {
                    Activity::class.java.isAssignableFrom(it.type)
                }?.apply { isAccessible = true }?.get(param.thisObject) as? Activity
                ?: return@hookBeforeMethod

            val typedMsg = param.args.getOrNull(1)
                ?: targetClass.declaredFields.find {
                    runCatching { it.type.getMethod(contentStringName) }.isSuccess
                }?.apply { isAccessible = true }?.get(param.thisObject)
                ?: return@hookBeforeMethod

            val json = typedMsg.callMethodOrNullAs<String>(contentStringName)
                ?: return@hookBeforeMethod
            val text = parseContentText(json) ?: return@hookBeforeMethod
            showCopyDialog(activity, text, param)

            (param.args.getOrNull(6)
                ?: targetClass.declaredFields.find {
                    PopupWindow::class.java.isAssignableFrom(it.type)
                }?.apply { isAccessible = true }?.get(param.thisObject))
                ?.callMethodOrNull("dismiss")
            param.result = null
        }
    }

    private fun extractDescText(arg: Any?): CharSequence? {
        arg ?: return null
        runCatchingOrNull {
            arg.getFirstFieldByExactTypeOrNull<CharSequence>() as? CharSequence
        }?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatchingOrNull {
            arg.callMethodOrNull("a") as? CharSequence
        }?.takeIf { !it.isNullOrEmpty() }
    }

    // ------------------------------------------------------------------ Activity 层长按兜底

    /**
     * Activity 层长按兜底。
     *
     * 9.8.0 的简介控件只在带 span 的小区域回调 `performLongClick(x, y)`，正文空白处
     * 完全不回调；动态/opus 详情页（VertexActivity）则由 Compose 渲染，正文不在普通
     * TextView 里。因此统一在 Activity.dispatchTouchEvent 里识别长按，再按坐标和语义树
     * 精确判断手指下的界面元素。
     */
    private fun installDetailLongPressFallback() {
        runCatching {
            Activity::class.java.hookBeforeMethod(
                "dispatchTouchEvent", MotionEvent::class.java
            ) { param ->
                // 非目标页面（首页/列表/播放器等）触摸直接返回，减少热路径回调开销
                if (!targetPageActive) return@hookBeforeMethod
                val activity = param.thisObject as? Activity ?: return@hookBeforeMethod
                val event = param.args[0] as? MotionEvent ?: return@hookBeforeMethod
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pressDownAt = SystemClock.uptimeMillis()
                        pressDownX = event.rawX
                        pressDownY = event.rawY
                        val metrics = activity.resources.displayMetrics
                        pressSlopPx = LONG_PRESS_SLOP_DP * metrics.density
                        // 不低于系统长按阈值：确保 App 原生“段落长按复制”先触发并写入剪贴板
                        pressThresholdMs = maxOf(
                            LONG_PRESS_MS,
                            ViewConfiguration.getLongPressTimeout().toLong() + 50L
                        )
                        pressFromGestureZone =
                            event.rawY > metrics.heightPixels - 90f * metrics.density
                        // 记录按下前的剪贴板内容，用于判断长按后 App 全文复制写入的新文本
                        clipboardBeforePress = readClipboardText(activity)
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (pressDownAt > 0L &&
                            (Math.abs(event.rawX - pressDownX) > pressSlopPx ||
                                Math.abs(event.rawY - pressDownY) > pressSlopPx)
                        ) {
                            pressDownAt = 0L
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        // 全面屏手势（底部上滑退出）是 DOWN→CANCEL：只有"达到长按 + 未移动"
                        // 的 CANCEL 才按长按处理，其余只清理状态；不伪造 UP，避免产生误点击。
                        val downAt = pressDownAt
                        pressDownAt = 0L
                        if (pressFromGestureZone) {
                            pressFromGestureZone = false
                            return@hookBeforeMethod
                        }
                        if (downAt <= 0L) return@hookBeforeMethod
                        val appCopied = consumeAppCopiedText(downAt)
                        val longPressed = appCopied != null ||
                            SystemClock.uptimeMillis() - downAt >= pressThresholdMs
                        if (longPressed) {
                            runCatching {
                                finishLongPress(
                                    activity, event.rawX, event.rawY, downAt, appCopied
                                )
                            }
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (pressFromGestureZone) {
                            pressFromGestureZone = false
                            pressDownAt = 0L
                            return@hookBeforeMethod
                        }
                        val downAt = pressDownAt
                        pressDownAt = 0L
                        if (downAt <= 0L) return@hookBeforeMethod
                        // App 原生段落长按复制一旦已捕获，即使未到我们的阈值也按长按处理
                        val appCopied = consumeAppCopiedText(downAt)
                        val held = SystemClock.uptimeMillis() - downAt
                        if (appCopied == null && held < pressThresholdMs) {
                            return@hookBeforeMethod
                        }
                        if (finishLongPress(activity, event.rawX, event.rawY, downAt, appCopied)) {
                            // 吞掉事件，避免 App 自己也弹一次菜单
                            param.result = true
                        }
                    }
                }
            }
            Log.d("CopyHook: 长按兜底已安装（Activity.dispatchTouchEvent）")
        }.onFailure { Log.e("CopyHook: 长按兜底安装失败: $it") }
    }

    private fun isPlayerSurface(view: View): Boolean {
        val name = view.javaClass.name.lowercase()
        return name.contains("surfaceview") || name.contains("textureview") ||
            name.contains("playerview") || name.contains("ijk")
    }

    private fun finishLongPress(
        activity: Activity,
        x: Float,
        y: Float,
        downAt: Long,
        appCopied: String?
    ): Boolean {
        val hits = runCatchingOrNull {
            viewsAtPoint(activity.window?.decorView, x, y)
        }.orEmpty()
        // 播放器/视频画面区域长按是"快进"等操作，不触发复制
        if (hits.any { isPlayerSurface(it) }) return false
        return handleLongPress(activity, hits, x, y, downAt, appCopied)
    }

    /**
     * 长按最终分发：先精确命中手指下的 View/语义节点，再按页面区域决定是动态正文还是评论。
     *
     * @return true 表示已处理并消费本次事件
     */
    private fun handleLongPress(
        activity: Activity,
        hits: List<View>,
        x: Float,
        y: Float,
        downAt: Long,
        appCopied: String?
    ): Boolean {
        // 1. 真实 TextView（视频简介、视频评论等）：直接取手指下最深处的文本
        val viewText = findTextAtPoint(activity.window?.decorView, x, y)
        if (!viewText.isNullOrEmpty()) {
            val trimmed = viewText.toString().trim()
            // 元数据/按钮类文本不拦截，交还 App 处理，保持正常交互
            if (isMetaText(trimmed)) return false
            if (trimmed.length >= 5) {
                showLongPressCopyDialog(activity, viewText)
                return true
            }
            return false
        }

        // 2. Compose 页面（动态/opus 详情、动态评论详情）
        val composeViews = hits.filter { it.javaClass.name.contains("AndroidComposeView", true) }
            .ifEmpty { hits.filter { it.javaClass.name.contains("ComposeView", true) } }
        if (composeViews.isEmpty()) return false

        val composeNodes = composeViews.map { cv -> cv to collectSemanticNodes(cv) }
            .filter { it.second.isNotEmpty() }
        if (composeNodes.isEmpty()) return false
        val allNodes = composeNodes.flatMap { it.second }

        // 2.1 手指正下方就是语义文本节点（作者名、标签等）：精确复制该元素
        findSemanticTextAt(composeNodes, x, y)?.let { text ->
            val trimmed = text.trim()
            // 元数据/页签/按钮类节点不拦截，交还 App 处理，保持正常交互
            if (isMetaText(trimmed)) return false
            if (trimmed.length >= 2) {
                showLongPressCopyDialog(activity, text)
                return true
            }
        }

        val pageName = activity.javaClass.name
        val isVertex = pageName.contains("VertexActivity", true)
        if (!isVertex) return false

        // B 站自身全文复制已写入剪贴板：这份文本就是手指下内容的准确文本，
        // 优先直接弹窗，不再按评论区/正文区推断（避免边界异常时误取评论区候选）。
        val nativeCopy = appCopied?.takeIf { isNativeCopyText(it) }
        if (!nativeCopy.isNullOrBlank()) {
            Log.d("CopyHook: 使用全文复制文本 len=${nativeCopy.length}")
            showLongPressCopyDialog(activity, nativeCopy)
            return true
        }

        // 评论详情页：路由是 bilibili://comment/...，或页面头部有“评论详情 / 相关回复共N条”。
        // 动态/opus 详情页（含评论区未滚动出来的情况）没有这些头部，一律按动态页处理，
        // 避免路由缺失时把整页误判成评论区而复制到评论文字。
        val route = DynamicTextCapture.route.orEmpty()
        val isCommentDetailPage = route.startsWith("bilibili://comment/") ||
            allNodes.any { COMMENT_DETAIL_HEADER_REGEX.matches(it.text.trim()) }
        if (isCommentDetailPage) {
            return resolveCommentCopy(activity, allNodes, y, null)
        }

        // 动态页关键：用“评论区起始位置”把页面切成上下两个区域，
        // 动态正文区只解析动态正文，绝不回落到评论区候选。
        val commentTopY = findCommentTopY(allNodes)
        val inCommentArea = commentTopY != null && y >= commentTopY
        Log.d(
            "CopyHook: 动态页长按 y=$y commentTopY=$commentTopY inComment=$inCommentArea " +
                "route=${DynamicTextCapture.route} nativeLen=${appCopied?.length ?: 0}"
        )
        return if (inCommentArea) {
            resolveCommentCopy(activity, allNodes, y, commentTopY)
        } else {
            copyOpusDynamicText(activity, downAt)
        }
    }

    /**
     * 动态正文区域：正文识别方式为 B 站自身“全文复制”写入剪贴板的文本。
     *
     * 能走到这里说明长按过程中尚未捕获到复制文本（例如复制在抬手后才执行）：
     * 不消费事件，让 App 正常执行全文复制，稍后读取本次按下后新写入剪贴板的文本再弹窗。
     */
    private fun copyOpusDynamicText(activity: Activity, downAt: Long): Boolean {
        scheduleNativeCopyDialog(activity, downAt)
        return false
    }

    private fun isNativeCopyText(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (value.length < 2) return false
        return !isMetaText(value)
    }

    /** 抬手后延迟检查：读取长按期间 App 全文复制写入剪贴板的新文本并弹窗。 */
    private fun scheduleNativeCopyDialog(activity: Activity, downAt: Long) {
        val before = clipboardBeforePress
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val captured = consumeAppCopiedText(downAt)?.takeIf { isNativeCopyText(it) }
            val current = readClipboardText(activity)
            // 只有按下前成功读到剪贴板时才用“内容变化”判断，避免把旧剪贴板当成新复制
            val freshClip = if (before != null) {
                current?.takeIf {
                    it.isNotBlank() && it != before && isNativeCopyText(it)
                }
            } else {
                null
            }
            val text = captured ?: freshClip
            if (!text.isNullOrBlank()) {
                runCatching { showLongPressCopyDialog(activity, text) }
            } else {
                Log.d("CopyHook: 动态长按后未捕获到全文复制文本")
            }
        }, 220L)
    }

    private fun readClipboardText(context: Context): String? = runCatchingOrNull {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = manager?.primaryClip
        if (clip == null || clip.itemCount <= 0) return@runCatchingOrNull null
        clip.getItemAt(0)?.coerceToText(context)?.toString()
    }?.takeIf { it.isNotBlank() }

    /**
     * 评论区：按“作者名位置 + 评论数据源”匹配手指下的评论，
     * 优先使用网页版预抓的评论（作者名 <-> 评论正文一一对应）。
     */
    private fun resolveCommentCopy(
        activity: Activity,
        nodes: List<SemanticNode>,
        y: Float,
        commentTopY: Float?
    ): Boolean {
        val nearby = nodes.filter { node ->
            node.isValid &&
                Math.abs(node.centerY - y) <= 800f &&
                (commentTopY == null || node.bottom >= commentTopY - 40f)
        }
        val opusId = currentOpusId()
        val webPairs = opusId?.let { OpusWebFetcher.getCachedComments(it) }.orEmpty()

        // 已捕获的动态正文：评论区兜底候选必须排除，避免"复制评论却拿到动态正文"的反向串扰
        val bodyText = lastNativeCopyText
        fun isBody(text: String): Boolean {
            val b = bodyText?.takeIf { it.length >= 6 } ?: return false
            return text == b || text.contains(b) || (text.length >= 6 && b.contains(text))
        }

        if (webPairs.isNotEmpty()) {
            // 评论作者名在正文上方，取按压点上方最近的一个作者名匹配
            val matched = webPairs.asSequence()
                .filter { it.first.length >= 2 }
                .mapNotNull { pair ->
                    val uname = pair.first
                    val node = nearby
                        .filter {
                            val t = it.text.trim()
                            t.length >= 2 && !isMetaText(t) &&
                                it.centerY <= y + 30f &&
                                (t.contains(uname) || uname.contains(t))
                        }
                        .maxByOrNull { it.centerY }
                    if (node == null) null else pair to (y - node.centerY)
                }
                .filter { it.second in 0f..700f }
                .minByOrNull { it.second }
                ?.first
            if (matched != null) {
                showLongPressCopyDialog(activity, matched.second)
                return true
            }
            val messages = webPairs.map { it.second }
                .filter { looksLikeCommentText(it) && !isBody(it) }
                .distinct()
            if (messages.isNotEmpty()) {
                showCandidatesOrSingle(activity, messages)
                return true
            }
        }

        val rendered = ComposeTextCapture.fresh()
            .filter { looksLikeCommentText(it) && !isBody(it) }
            .take(12)
        if (rendered.isNotEmpty()) {
            showCandidatesOrSingle(activity, rendered)
            return true
        }

        val nearbyTexts = nearby.map { it.text }
            .filter { looksLikeCommentText(it) && !isBody(it) }
            .distinct()
            .take(12)
        if (nearbyTexts.isNotEmpty()) {
            showCandidatesOrSingle(activity, nearbyTexts)
            return true
        }
        return false
    }

    private fun showCandidatesOrSingle(context: Context, candidates: List<String>) {
        val list = candidates.filter { it.isNotBlank() }.distinct().take(8)
        if (list.isEmpty()) return
        if (list.size == 1) {
            showLongPressCopyDialog(context, list[0], force = true)
        } else {
            showComposeCandidatesDialog(context, list)
        }
    }

    /**
     * 评论区起始 Y 坐标。
     *
     * 动态页布局（结合 9.8.0 快照）：上方是动态正文/标题/作者/IP 属地，随后是
     * “评论 N / 赞和转发 N”页签，再往下是“热门评论”与评论列表。优先用页签底边
     * 或“热门评论”顶边作为分界线；都滚出屏幕时退回第一条评论元数据（x 小时前/回复）估算。
     */
    private fun findCommentTopY(nodes: List<SemanticNode>): Float? {
        // 只用边界有效的节点：部分 Rect 方法会返回空矩形(0,0,0,0)，
        // 若不排除会把评论区边界算成 0，导致整个页面被误判为评论区。
        val valid = nodes.filter { it.isValid }
        valid.filter { COMMENT_HEADER_REGEX.matches(it.text.trim()) }
            .minOfOrNull { it.top }?.takeIf { it > 0f }?.let { return it }

        valid.filter { COMMENT_TAB_REGEX.matches(it.text.trim()) }
            .maxOfOrNull { it.bottom }?.takeIf { it > 0f }?.let { return it }

        val metas = valid.filter {
            val t = it.text.trim()
            COMMENT_TIME_REGEX.matches(t) || t == "回复"
        }
        metas.minOfOrNull { it.top }?.let { return (it - 250f).coerceAtLeast(0f) }
        return null
    }

    // ------------------------------------------------------------------ Compose 语义树

    private class SemanticNode(
        val text: String,
        val rects: List<FloatArray>,
        val depth: Int
    ) {
        /**
         * 主矩形：优先取面积最大的有效矩形。
         * Compose 节点有多个返回 Rect 的方法（如 boundsInRoot / touchBounds），
         * 其中部分可能返回 (0,0,0,0)；直接取第一个会导致坐标/面积全部为 0。
         */
        private val primary: FloatArray? = rects
            .filter { it.size >= 4 && it[2] > it[0] && it[3] > it[1] }
            .maxByOrNull { (it[2] - it[0]) * (it[3] - it[1]) }
            ?: rects.firstOrNull()

        val isValid: Boolean
            get() {
                val r = primary ?: return false
                return r.size >= 4 && r[2] > r[0] && r[3] > r[1]
            }
        val top: Float get() = primary?.get(1) ?: 0f
        val bottom: Float get() = primary?.get(3) ?: 0f
        val centerY: Float get() = (top + bottom) / 2f
        val area: Float
            get() = primary?.let { (it[2] - it[0]) * (it[3] - it[1]) } ?: Float.MAX_VALUE
    }

    /**
     * 一次遍历 Compose 语义树，收集所有带文本的节点及其边界。
     * 替代原先 composeTextAt / composeTextsNear / composeTextsWithY 三套重复遍历。
     */
    private fun collectSemanticNodes(composeView: View, merged: Boolean = false): List<SemanticNode> {
        val owner = runCatchingOrNull {
            composeView.javaClass.declaredMethods.firstOrNull {
                it.parameterTypes.isEmpty() && it.name.contains("semantic", true)
            }?.apply { isAccessible = true }?.invoke(composeView)
        } ?: return emptyList()
        val rootNode = runCatchingOrNull {
            owner.javaClass.declaredMethods.firstOrNull { it.parameterTypes.isEmpty() }
                ?.apply { isAccessible = true }?.invoke(owner)
        } ?: return emptyList()
        val nodeClass = rootNode.javaClass
        val childrenMethod = nodeClass.methods.firstOrNull { m ->
            java.util.List::class.java.isAssignableFrom(m.returnType) &&
                m.parameterTypes.size == 3 &&
                m.parameterTypes.all { it == java.lang.Boolean.TYPE }
        } ?: return emptyList()
        val rectMethods = nodeClass.methods.filter {
            it.parameterTypes.isEmpty() && it.returnType.simpleName == "Rect"
        }
        if (rectMethods.isEmpty()) return emptyList()

        val numberRegex = Regex("[-\\d.]+")
        val result = ArrayList<SemanticNode>()
        var visited = 0

        fun visit(node: Any?, depth: Int) {
            if (node == null || depth > 40 || visited > 3000) return
            visited++
            val text = semanticTextOf(node)
            if (!text.isNullOrBlank()) {
                val rects = ArrayList<FloatArray>(rectMethods.size)
                for (method in rectMethods) {
                    val nums = runCatchingOrNull {
                        method.apply { isAccessible = true }.invoke(node)?.toString()
                    }?.let { raw ->
                        numberRegex.findAll(raw).mapNotNull { it.value.toFloatOrNull() }.toList()
                    }
                    if (nums != null && nums.size >= 4) {
                        rects.add(floatArrayOf(nums[0], nums[1], nums[2], nums[3]))
                    }
                }
                if (rects.isNotEmpty()) result.add(SemanticNode(text, rects, depth))
            }
            val children = runCatchingOrNull {
                childrenMethod.apply { isAccessible = true }
                    .invoke(node, merged, merged, merged) as? List<*>
            }.orEmpty()
            children.forEach { visit(it, depth + 1) }
        }

        visit(rootNode, 0)
        // 主遍历拿不到文本时，再尝试合并语义（部分版本文本只存在于 merged 节点）
        if (result.isEmpty() && !merged) return collectSemanticNodes(composeView, merged = true)
        return result
    }

    /** 手指坐标命中的最深/最小语义文本节点。 */
    private fun findSemanticTextAt(
        composeNodes: List<Pair<View, List<SemanticNode>>>,
        screenX: Float,
        screenY: Float
    ): String? {
        var best: SemanticNode? = null
        val location = IntArray(2)
        for ((view, nodes) in composeNodes) {
            view.getLocationOnScreen(location)
            val localX = screenX - location[0]
            val localY = screenY - location[1]
            for (node in nodes) {
                val hit = node.rects.any { r ->
                    (screenX >= r[0] && screenX <= r[2] &&
                        screenY >= r[1] && screenY <= r[3]) ||
                        (localX >= r[0] && localX <= r[2] &&
                            localY >= r[1] && localY <= r[3])
                }
                if (!hit) continue
                val current = best
                if (current == null || node.depth > current.depth ||
                    (node.depth == current.depth && node.area < current.area)
                ) {
                    best = node
                }
            }
        }
        return best?.text
    }

    /** `SemanticsProperties.Text` 的键（若该版本保留了该类名，用于精确匹配文本属性）。 */
    private val composeTextKey: Any? by lazy {
        runCatchingOrNull {
            "androidx.compose.ui.semantics.SemanticsProperties".findClassOrNull(mClassLoader)
                ?.let { cls ->
                    runCatchingOrNull { cls.getStaticObjectField("Text") }
                        ?: runCatchingOrNull {
                            cls.getStaticObjectField("INSTANCE")
                                ?.callMethodOrNull("getText")
                        }
                }
        }
    }

    /**
     * 值是否是文本型属性。
     *
     * Compose 里 Text / EditableText / ContentDescription 的值都是 `List<AnnotatedString>`；
     * Shape、Boolean、Role 等值不是 List，直接排除。
     */
    private fun isTextValue(value: Any?): Boolean {
        if (value !is List<*> || value.isEmpty()) return false
        return value.all { item ->
            if (item == null) return@all true
            val cls = item.javaClass
            cls.name.contains("AnnotatedString", true) ||
                cls.methods.any { m ->
                    m.parameterTypes.isEmpty() && m.returnType == String::class.java &&
                        m.name.equals("getText", true)
                }
        }
    }

    /** 读取语义节点配置里的文本（取最长的一段，兼容 AnnotatedString）。 */
    private fun semanticTextOf(node: Any): String? {
        val config = runCatchingOrNull {
            node.javaClass.methods.firstOrNull { m ->
                if (m.parameterTypes.isNotEmpty() || m.returnType.isPrimitive) {
                    return@firstOrNull false
                }
                if (m.declaringClass == Any::class.java) return@firstOrNull false
                runCatchingOrNull {
                    m.apply { isAccessible = true }.invoke(node)?.javaClass
                        ?.methods?.any { it.name == "iterator" }
                } == true
            }?.apply { isAccessible = true }?.invoke(node)
        } ?: return null
        val iterator = runCatchingOrNull {
            config.javaClass.methods
                .firstOrNull { it.name == "iterator" && it.parameterTypes.isEmpty() }
                ?.invoke(config) as? java.util.Iterator<*>
        } ?: return null
        var best: String? = null
        var count = 0
        val expectedKey = composeTextKey
        while (iterator.hasNext() && count++ < 40) {
            val entry = iterator.next() ?: continue
            val key = runCatchingOrNull {
                entry.javaClass.declaredMethods.firstOrNull { it.name == "getKey" }
                    ?.apply { isAccessible = true }?.invoke(entry)
            }
            val value = runCatchingOrNull {
                entry.javaClass.declaredMethods.firstOrNull { it.name == "getValue" }
                    ?.apply { isAccessible = true }?.invoke(entry)
            } ?: continue
            // 优先按 SemanticsProperties.Text 的键精确匹配；拿不到键时退回"值形态"判断
            val matchedByKey = expectedKey != null && key != null && key == expectedKey
            if (!matchedByKey && !isTextValue(value)) continue
            val text = anyToText(value)
            if (!text.isNullOrBlank()) {
                val current = best
                if (current == null || text.length > current.length) best = text
            }
        }
        return best
    }

    /**
     * 只把"文本型"值转成字符串（兼容 AnnotatedString，取 getText()）。
     * 不再对任意对象调 toString()，否则 RectangleShape / true 会被误当成文本。
     */
    private fun anyToText(value: Any?): String? {
        if (value == null) return null
        if (value is CharSequence) return value.toString()
        if (value is List<*>) {
            val s = value.mapNotNull { anyToText(it) }.joinToString("")
            return s.takeIf { it.isNotEmpty() }
        }
        val textGetter = value.javaClass.methods.firstOrNull { m ->
            m.parameterTypes.isEmpty() && m.returnType == String::class.java &&
                m.name.equals("getText", true)
        }
        return runCatchingOrNull {
            textGetter?.apply { isAccessible = true }?.invoke(value) as? String
        }
    }

    // ------------------------------------------------------------------ 坐标 / View 工具

    /** 按屏幕坐标收集命中的视图链（由浅到深）。 */
    private fun viewsAtPoint(root: View?, x: Float, y: Float): List<View> {
        if (root == null) return emptyList()
        val hits = ArrayList<View>()
        val location = IntArray(2)

        fun walk(v: View) {
            if (!v.isShown) return
            v.getLocationOnScreen(location)
            val vx = location[0]
            val vy = location[1]
            if (x < vx || y < vy || x >= vx + v.width || y >= vy + v.height) return
            hits.add(v)
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) walk(v.getChildAt(i))
            }
        }

        walk(root)
        return hits
    }

    /** 在 [root] 中按屏幕坐标找到最深处的文本视图，优先返回简介全文缓存。 */
    private fun findTextAtPoint(root: View?, x: Float, y: Float): CharSequence? {
        for (v in viewsAtPoint(root, x, y).asReversed()) {
            descFullText[v]?.takeIf { it.isNotEmpty() }?.let { return it }
            (v as? TextView)?.text?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ 文本类型判断

    private fun isMetaText(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return true
        if (s in META_WORDS) return true
        if (s.all { it.isDigit() || it in " .:/-" }) return true
        if (BADGE_REGEX.matches(s)) return true
        if (COMMENT_HEADER_REGEX.matches(s) || COMMENT_TAB_REGEX.matches(s)) return true
        if (REPLY_COUNT_REGEX.matches(s)) return true
        if (COMMENT_TIME_REGEX.matches(s)) return true
        if (s.startsWith("IP属地")) return true
        if (DATE_TIME_REGEX.matches(s) || DATE_ONLY_REGEX.matches(s)) return true
        return false
    }

    /** 评论候选：评论可能很短（4 字以上），但不能是日期/元数据。 */
    private fun looksLikeCommentText(text: String): Boolean {
        val s = text.trim()
        if (s.length < 4) return false
        if (isMetaText(s)) return false
        if (DATE_TIME_REGEX.containsMatchIn(s) || DATE_ONLY_REGEX.containsMatchIn(s)) return false
        val cjk = s.count { it.code in 0x4E00..0x9FFF }
        if (cjk < 2) return false
        if (s.startsWith("@")) return false
        if (s.all { it.isDigit() || it in " .:/-" }) return false
        return true
    }

    // ------------------------------------------------------------------ 文本捕获探针

    /**
     * 捕获 B 站自身长按“全文复制”写入剪贴板的文本。
     *
     * 9.8.0 的 opus 详情页长按正文会触发 App 自带的复制逻辑，最终把全文写入剪贴板：
     *  - kntr 剪贴板封装 `J81/a.a(String)`（写入系统剪贴板）与 `J81/a.c(String)`（返回 ClipEntry）；
     *  - 部分路径直接走 `android.content.ClipboardManager.setPrimaryClip`。
     * 同时拦截这两层，确保无论 App 走哪条复制路径都能拿到它实际复制的文本。
     */
    private fun installAppCopyCapture() {
        runCatching {
            val cls = "J81.a".findClassOrNull(mClassLoader)
            if (cls == null) {
                Log.d("CopyHook: 未找到原生长按复制实现类 J81.a")
            } else {
                cls.hookBeforeMethod("a", String::class.java) { param ->
                    if (!targetPageActive) return@hookBeforeMethod
                    recordNativeCopied(param.args.getOrNull(0) as? String)
                }
                runCatching {
                    cls.hookBeforeMethod("c", String::class.java) { param ->
                        if (!targetPageActive) return@hookBeforeMethod
                        recordNativeCopied(param.args.getOrNull(0) as? String)
                    }
                }
                Log.d("CopyHook: 已安装 J81.a 长按复制捕获")
            }
        }.onFailure { Log.e("CopyHook: J81.a 复制捕获安装失败 $it") }

        // 系统剪贴板写入：覆盖 App 自身全文复制/段落复制的所有最终路径
        runCatching {
            val hooker: Hooker = hooker@{ param ->
                if (!targetPageActive) return@hooker
                val clip = param.args.getOrNull(0) as? ClipData ?: return@hooker
                val text = runCatchingOrNull {
                    clip.getItemAt(0)?.text?.toString()
                }?.takeIf { it.isNotBlank() } ?: runCatchingOrNull {
                    clip.getItemAt(0)?.coerceToText(currentContext)?.toString()
                }
                recordNativeCopied(text)
            }
            ClipboardManager::class.java.hookBeforeMethod(
                "setPrimaryClip", ClipData::class.java, hooker = hooker
            )
            runCatching {
                ClipboardManager::class.java.hookBeforeMethod(
                    "setPrimaryClipNoPreview", ClipData::class.java, hooker = hooker
                )
            }
            Log.d("CopyHook: 已安装系统剪贴板写入捕获")
        }.onFailure { Log.e("CopyHook: 剪贴板写入捕获安装失败 $it") }
    }

    private fun recordNativeCopied(text: String?) {
        val value = text?.trim().orEmpty()
        if (value.length < 2) return
        appCopiedText = value
        appCopiedAt = SystemClock.uptimeMillis()
        lastNativeCopyText = value
        Log.d(
            "CopyHook: 捕获全文复制文本 len=${value.length} " +
                "preview=${value.take(40).replace("\n", "\\n")}"
        )
    }

    private fun consumeAppCopiedText(downAt: Long): String? {
        val at = appCopiedAt
        if (at <= 0L || at < downAt) return null
        if (SystemClock.uptimeMillis() - at > 2500L) return null
        val text = appCopiedText?.takeIf { it.isNotBlank() } ?: return null
        appCopiedText = null
        appCopiedAt = 0L
        return text
    }

    /**
     * 捕获 Compose 动态详情页（VertexActivity）Intent 里的 ID。
     * 有了动态 id / opus id，就能在 JSON 里精确匹配当前这一条动态，避免同名作者/缓存串内容。
     */
    private fun installPageIdCapture() {
        val activityClass = "kntr.common.compose.launcher.VertexActivity"
            .findClassOrNull(mClassLoader) ?: run {
            Log.d("CopyHook: VertexActivity 未找到")
            return
        }

        val reader = { intent: Any? ->
            if (intent != null) {
                runCatching {
                    // 新页面：递增页面代次并清空旧页面所有文本捕获，避免串页
                    DynamicTextCapture.newPageSession()

                    val extras = intent.callMethodAs<Any?>("getExtras")
                    val keys = runCatchingOrNull {
                        extras?.callMethodAs<Set<String>>("keySet")
                    }.orEmpty()

                    // 先解析路由并把它里面的 opus id 排在页面 ID 列表首位，
                    // 保证 currentOpusId() 优先拿到真正的动态 id。
                    val routeKeys = keys.filter { key ->
                        key == "blrouter.pureurl" || key.lowercase().let {
                            it.contains("pureurl") || it.contains("route")
                        }
                    }
                    for (key in routeKeys) {
                        val value = runCatchingOrNull {
                            extras?.callMethodAs<Any?>("get", key)
                        }?.toString()
                        if (value.isNullOrEmpty()) continue
                        if (key == "blrouter.pureurl" ||
                            value.startsWith("bilibili://") || value.startsWith("brouter://")
                        ) {
                            DynamicTextCapture.storeRoute(value)
                        }
                        Regex("opus/(?:cmp/)?detail/(\\d{6,})")
                            .find(value)?.groupValues?.get(1)
                            ?.let { DynamicTextCapture.storePageId(it) }
                    }

                    for (key in keys) {
                        if (key in routeKeys) continue
                        val lowerKey = key.lowercase()
                        val value = runCatchingOrNull {
                            extras?.callMethodAs<Any?>("get", key)
                        }?.toString() ?: continue
                        if (value.isEmpty()) continue
                        val isIdKey = lowerKey.contains("id")
                        val isUrlKey = lowerKey.contains("url") || lowerKey.contains("uri")
                        // 只采集页面内容相关 ID，排除作者/用户/房间/评论/视频等无关 ID，
                        // 避免 Moss/JSON 按 ID 匹配时串到评论或其它动态。
                        if (isIdKey && NON_CONTENT_ID_KEYWORDS.none { lowerKey.contains(it) }) {
                            DynamicTextCapture.storePageId(value)
                        } else if (isIdKey || isUrlKey) {
                            Regex("(\\d{10,})").findAll(value).forEach {
                                DynamicTextCapture.storePageId(it.groupValues[1])
                            }
                        }
                    }
                    val data = intent.callMethodAs<Any?>("getData")?.toString()
                    if (!data.isNullOrEmpty() &&
                        !DynamicTextCapture.route.orEmpty().startsWith("bilibili://comment/")
                    ) {
                        Regex("(\\d{10,})").findAll(data).forEach {
                            DynamicTextCapture.storePageId(it.groupValues[1])
                        }
                    }
                    // opus 详情页：拿到 id 后立刻在后台预抓正文，长按时直接命中缓存
                    if (DynamicTextCapture.route.orEmpty().startsWith("bilibili://opus/")) {
                        currentOpusId()?.let { OpusWebFetcher.prefetch(currentContext, it) }
                    }
                }.onFailure { Log.e("CopyHook: 读取 Intent 失败 $it") }
            }
        }
        runCatching {
            activityClass.hookAfterMethod("onCreate", android.os.Bundle::class.java) { param ->
                reader(runCatchingOrNull { param.thisObject?.callMethodAs<Any?>("getIntent") })
            }
            activityClass.hookAfterMethod(
                "onNewIntent", android.content.Intent::class.java
            ) { param ->
                reader(param.args[0])
            }
            // 回到前台（例如从视频页/评论页返回）：新代次并清空捕获，丢弃其它页面的数据。
            // 只对 VertexActivity 开启文本捕获；视频详情页走 TextView 命中，不需要捕获。
            runCatching {
                Activity::class.java.hookAfterMethod("onResume") { param ->
                    val target = param.thisObject as? Activity ?: return@hookAfterMethod
                    val targetName = target.javaClass.name
                    captureEnabled = targetName.contains("VertexActivity", true)
                    targetPageActive = TARGET_PAGE_KEYWORDS.any {
                        targetName.contains(it, true)
                    }
                    if (targetName.contains("VertexActivity", true)) {
                        DynamicTextCapture.newPageSession(clearIds = false)
                    }
                }
            }.onFailure { Log.e("CopyHook: onResume 钩子失败 $it") }
        }.onFailure { Log.e("CopyHook: 安装失败 $it") }
    }

    /** 当前 opus 详情页的 opus id（路由优先，兼容 /opus/detail/ 与 /opus/cmp/detail/）。 */
    private fun currentOpusId(): String? {
        val route = DynamicTextCapture.route
        if (!route.isNullOrEmpty()) {
            // 明确是其它路由（如评论详情 bilibili://comment/...）时不能用页面 id 兜底
            if (!route.startsWith("bilibili://opus/")) return null
            Regex("opus/(?:cmp/)?detail/(\\d{6,})").find(route)
                ?.groupValues?.get(1)?.let { return it }
        }
        // 路由未取到（Intent 没有 blrouter.pureurl）时退回 Intent 里的页面 id
        return DynamicTextCapture.pageIdSnapshot().firstOrNull { it.length >= 10 }
    }

    /**
     * 安装 Compose 文本捕获：`AnnotatedString` 构造 / Builder 构建时记录文本。
     * 动态详情等页面的正文/评论没有进入语义树，但渲染时一定经过 AnnotatedString，
     * 用于日期匹配和候选兜底。
     */
    private fun installComposeTextCapture() {
        if (composeTextCaptureInstalled) return
        val cls = "androidx.compose.ui.text.AnnotatedString"
            .findClassOrNull(mClassLoader) ?: run {
            Log.d("CopyHook: AnnotatedString 未加载，稍后重试")
            return
        }
        composeTextCaptureInstalled = true
        runCatching {
            cls.hookAfterAllConstructors { param ->
                if (!captureEnabled) return@hookAfterAllConstructors
                val text = runCatchingOrNull {
                    param.thisObject?.callMethodAs<String?>("getText")
                }
                if (!text.isNullOrEmpty()) ComposeTextCapture.store(text)
            }
            val builderClass = "androidx.compose.ui.text.AnnotatedString\$Builder"
                .findClassOrNull(mClassLoader)
            if (builderClass != null) {
                for (method in builderClass.declaredMethods) {
                    if (method.name == "append" && method.parameterTypes.size == 1) {
                        val paramType = method.parameterTypes[0]
                        if (paramType != String::class.java &&
                            !CharSequence::class.java.isAssignableFrom(paramType)
                        ) {
                            continue
                        }
                        runCatching {
                            method.hookAfterMethod { param ->
                                if (!captureEnabled) return@hookAfterMethod
                                val value = param.args.firstOrNull()?.toString()
                                if (!value.isNullOrEmpty() && value.any { it.code > 0x2E80 }) {
                                    ComposeTextCapture.store(value)
                                }
                            }
                        }
                    } else if (method.name == "build" && method.parameterTypes.isEmpty()) {
                        runCatching {
                            method.hookAfterMethod { param ->
                                if (!captureEnabled) return@hookAfterMethod
                                val text = runCatchingOrNull {
                                    param.result?.callMethodAs<String?>("getText")
                                }
                                if (!text.isNullOrEmpty()) ComposeTextCapture.store(text)
                            }
                        }
                    }
                }
            }
            Log.d("CopyHook: 已安装 Compose 文本捕获")
        }.onFailure { Log.e("CopyHook: Compose 文本捕获安装失败 $it") }
    }

    // ------------------------------------------------------------------ 弹窗

    /** 列出最近渲染的 Compose 文本，供用户选择要复制的内容。 */
    private fun showComposeCandidatesDialog(context: Context, candidates: List<String>) {
        if (System.currentTimeMillis() - lastAnyCopyDialogAt < 400L) {
            Log.d("CopyHook: 跳过重复候选弹窗(400ms 内已有窗口)")
            return
        }
        lastAnyCopyDialogAt = System.currentTimeMillis()
        val appDialogTheme = getResId("AppTheme.Dialog.Alert", "style")
        val items = candidates.take(8).map { text ->
            text.replace("\n", " ").take(40)
        }.toTypedArray()
        AlertDialog.Builder(context, appDialogTheme)
            .setTitle("选择要复制的内容")
            .setItems(items) { _, which ->
                candidates.getOrNull(which)?.let {
                    showLongPressCopyDialog(context, it, force = true)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLongPressCopyDialog(
        context: Context,
        text: CharSequence,
        force: Boolean = false
    ) {
        // 去重：同一次长按可能同时触发我们的兜底与 App 原生长按，导致连续弹两次
        val content = text.toString()
        val now = System.currentTimeMillis()
        if (!force) {
            if (now - lastAnyCopyDialogAt < 400L) {
                Log.d("CopyHook: 跳过重复弹窗(400ms 内已有窗口)")
                return
            }
            if (content == lastCopyDialogText && now - lastCopyDialogAt < 1500L) {
                Log.d("CopyHook: 跳过重复复制弹窗 len=${content.length}")
                return
            }
        }
        lastAnyCopyDialogAt = now
        lastCopyDialogText = content
        lastCopyDialogAt = now
        showFreeCopyDialog(context, text)
    }

    /**
     * 递归给 [root] 及其所有子 View 安装长按监听。
     *
     * 9.8.0 的简介/评论文字常由子 View 绘制并消费触摸，只给容器装监听会出现
     * "只有容器空白处（左侧一小块区域）能触发长按"的问题。
     */
    private fun installLongClickDeep(root: View, onLongClick: (View) -> Boolean, tag: String) {
        val stack = ArrayDeque<View>()
        stack.add(root)
        var visited = 0
        var added = 0
        while (stack.isNotEmpty() && visited < 200) {
            val v = stack.removeFirst()
            visited++
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
            }
            if (!deepLongClickViews.add(v)) continue
            v.isLongClickable = true
            v.setOnLongClickListener { pressed -> onLongClick(pressed) }
            added++
        }
        if (added > 0) {
            Log.d("CopyHook: $tag 深度长按监听 root=${root.javaClass.name} 新增=$added 遍历=$visited")
        }
    }

    private fun showCopyDialog(context: Context, text: CharSequence, param: MethodHookParam) {
        showFreeCopyDialog(context, text) { param.invokeOriginalMethod() }
    }
}
