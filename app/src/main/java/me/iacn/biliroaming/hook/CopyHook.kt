package me.iacn.biliroaming.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.style.ClickableSpan
import android.view.MotionEvent
import android.view.View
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
        var captureEnabled = false

        /** 当前前台是否是长按复制目标页面；非目标页面触摸回调直接返回。 */
        @Volatile
        var targetPageActive = false
        private val DYNAMIC_COPYABLE_IDS = arrayOf(
            "dy_card_text",
            "dy_opus_paragraph_desc",
            "dy_opus_paragraph_title",
            "dy_opus_copy_right_id",
            "dy_opus_paragraph_text",
        )

        // 简介视图 -> 完整简介文本
        private val descFullText = java.util.WeakHashMap<View, String>()

        /** Activity 层长按识别阈值 */
        private const val LONG_PRESS_MS = 450L
        private const val LONG_PRESS_SLOP = 24f

        /**
         * 启用长按兜底的页面类名关键字。
         * 9.8.0 的动态/opus 详情页类名不一定包含 "detail"，因此放宽为一组关键字；
         * 非目标页面只记录一次日志，便于后续定位新页面。
         */
        private val TARGET_PAGE_KEYWORDS = arrayOf(
            "detail", "opus", "dynamic", "followinglist", "intro", "bangumi", "vertex"
        )
    }

    private val enhanceLongClickCopy = sPrefs.getBoolean("comment_copy_enhance", false)

    /** 复制弹窗去重（同一内容 1.5s 内只弹一次）。 */
    private var lastCopyDialogText: String? = null
    private var lastCopyDialogAt = 0L

    /** 任意复制弹窗的最后显示时间：同一次长按只允许弹一个窗口。 */
    private var lastAnyCopyDialogAt = 0L

    /** 9.23：记录最近一次评论区/详情页长按抬起时间，用于原生「复制」写入剪贴板后弹出自由复制对话框。 */
    private var lastLongPressUpAt = 0L
    private var lastLongPressPage = ""

    /** 长按允许的手指抖动范围（按屏幕密度换算成 px，默认 20dp）。 */
    private var pressSlopPx = 48f

    /** 本次按下是否来自屏幕底部手势区（全面屏上滑退出），此类触摸不参与长按。 */
    private var pressFromGestureZone = false

    // Activity 层长按兜底：9.8.0 的简介控件只在带 span 的小区域回调 performLongClick，
    // 而且它的继承方法无法用 findAndHookMethod 挂载，没法靠给视图装监听覆盖整块文字。
    // 因此在 dispatchTouchEvent 里自行识别长按，再按坐标命中真正显示文本的视图。
    @Volatile
    private var pressDownAt = 0L

    @Volatile
    private var pressDownX = 0f

    @Volatile
    private var pressDownY = 0f

    // 已装过长按监听的 RichTextView（弱引用），用于只记录"首次覆盖 App 监听"的诊断
    private val longClickViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    // 已给哪些简介视图装过长按监听（弱引用），避免 setText/setter 反复安装
    private val descLongClickViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    // 已经深度安装过长按监听的 View（弱引用）：简介/评论的文字常由子 View 绘制，
    // 只给容器装监听会出现"只有容器空白处（左侧一小块）能长按"的问题。
    private val deepLongClickViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    // 长按兜底"跳过"过的页面类名（只记一次，避免刷屏）
    private val loggedSkipPages =
        java.util.Collections.synchronizedSet(java.util.LinkedHashSet<String>())

    // 长按兜底"取不到文本"过的页面类名（只记一次，用于定位 Compose 页面）
    private val loggedEmptyTextPages =
        java.util.Collections.synchronizedSet(java.util.LinkedHashSet<String>())

    override fun startHook() {
        if (!sPrefs.getBoolean("comment_copy", false)) return

        // 记录当前 Activity，供需要窗口 token 的对话框使用（不再记录 URL / 界面类名，避免隐私外泄）
        CurrentActivity.install()
        installComposeTextCapture()
        installPageIdCapture()
        if (sPrefs.getBoolean("copy_comment", false)) {
            installClipboardFreeCopyHook()
        }
        instance.descCopyView().zip(instance.descCopy()).forEach { p ->
            val clazz = p.first ?: return@forEach
            val method = p.second ?: return@forEach
            clazz.replaceMethod(
                method,
                View::class.java,
                ClickableSpan::class.java
            ) { param ->
                if (!enhanceLongClickCopy) return@replaceMethod Unit

                param.thisObject.getFirstFieldByExactTypeOrNull<SpannableStringBuilder>()?.let {
                    val view = param.args[0] as View
                    showCopyDialog(view.context, it, param)
                } ?: (param.args[0] as? TextView)?.let { tv ->
                    showCopyDialog(tv.context, tv.text, param)
                }
            }
        }

        // 9.8.0+: 视频简介视图为 tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView，
        // 不再自带复制监听器，且原 (View, ClickableSpan) 渲染方法已不存在。
        // 在简介文本 setter 触发时捕获全文，并拦截 performLongClick 弹复制对话框
        if (enhanceLongClickCopy) {
            installDetailLongPressFallback()
            "tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView"
                .findClassOrNull(mClassLoader)?.let { clazz ->
                    Log.d("hooked desc copy view: ${clazz.name}")
                    // 诊断（有界）：记录实际收到长按的 View 类名，用于定位 9.8.0 简介控件真实类型。
                    // 每个类只记一次，最多 40 个，避免刷屏。
                    val loggedLongClickClasses =
                        java.util.Collections.synchronizedSet(java.util.LinkedHashSet<String>())
                    View::class.java.hookAfterMethod("performLongClick") { param ->
                        val cls = param.thisObject.javaClass.name
                        if (cls.startsWith("android.") || cls.startsWith("androidx.") ||
                            cls.startsWith("kotlin.")
                        ) {
                            return@hookAfterMethod
                        }
                        if (loggedLongClickClasses.size < 40 && loggedLongClickClasses.add(cls)) {
                            Log.d("CopyHook: longClick view class=$cls")
                        }
                    }
                    fun installDescLongClick(view: View) {
                        if (view.javaClass.name.endsWith("ExpandableTextView") &&
                            descLongClickViews.add(view)
                        ) {
                            Log.d(
                                "CopyHook: 简介视图状态 class=${view.javaClass.name} " +
                                        "attached=${view.isAttachedToWindow} shown=${view.isShown} " +
                                        "longClickable=${view.isLongClickable} " +
                                        "hasLongClick=${view.hasOnLongClickListeners()}"
                            )
                        }
                        installLongClickDeep(view, { pressed ->
                            val full = descFullText[pressed]?.takeIf { it.isNotEmpty() }
                                ?: descFullText[view]?.takeIf { it.isNotEmpty() }
                            if (full.isNullOrEmpty()) return@installLongClickDeep false
                            Log.d(
                                "CopyHook: 简介长按触发 class=${pressed.javaClass.name} " +
                                        "textLen=${full.length}"
                            )
                            showLongPressCopyDialog(pressed.context, full)
                            true
                        }, "简介")
                    }
                    listOf("T", "setOriginText", "setExpandedDesc", "setRetractedDesc").forEach { name ->
                        var loggedOnce = false
                        clazz.hookAfterAllMethods(name) { param ->
                            if (!loggedOnce) {
                                loggedOnce = true
                                Log.d("CopyHook: 简介 setter 命中 $name")
                            }
                            val view = param.thisObject as? View ?: return@hookAfterAllMethods
                            val text = extractDescText(param.args.getOrNull(0))?.toString()
                            if (text != null) {
                                // 展开态/收起态的 setter 调用顺序不固定，后写入的可能反而是
                                // 更短的收起态文本。这里只保留最长的一份，保证"复制全部"拿到全文。
                                val old = descFullText[view]
                                if (old == null || text.length > old.length) {
                                    descFullText[view] = text
                                }
                            }
                            installDescLongClick(view)
                        }
                    }
                    // 部分路径直接用 setText 设置简介文本，同样要捕获全文并安装长按监听
                    clazz.hookAfterIfDeclared(
                        "setText", CharSequence::class.java, TextView.BufferType::class.java
                    ) { param ->
                        val view = param.thisObject as? View ?: return@hookAfterIfDeclared
                        val text = (param.args.getOrNull(0) as? CharSequence)?.toString()
                        if (!text.isNullOrEmpty()) {
                            val old = descFullText[view]
                            if (old == null || text.length > old.length) descFullText[view] = text
                        }
                        installDescLongClick(view)
                    }
                    // 诊断：触摸是否真的到达简介视图（用于判断长按是否被上层拦截）
                    var touchLogged = false
                    clazz.hookAfterIfDeclared("onTouchEvent", MotionEvent::class.java) { _ ->
                        if (!touchLogged) {
                            touchLogged = true
                            Log.d("CopyHook: 简介视图收到触摸事件")
                        }
                    }
                    // 9.8.0 的简介控件在 setter 触发时尚未挂载/布局（日志显示 attached=false、
                    // 遍历只有 1 个 View），真正的文字控件是之后才添加的子 View。
                    // 因此在挂载与每次布局时重新递归安装监听，覆盖后来加入的子 View。
                    clazz.hookAfterIfDeclared("onAttachedToWindow") { param ->
                        (param.thisObject as? View)?.let { installDescLongClick(it) }
                    }
                    clazz.hookAfterIfDeclared(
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
                                (view.callMethodOrNull("getTextBuilder")?.callMethodOrNull("a")) as? CharSequence
                            }?.takeIf { !it.isNullOrEmpty() }
                            ?: runCatchingOrNull {
                                view.getFirstFieldByExactTypeOrNull<CharSequence>() as? CharSequence
                            }?.takeIf { !it.isNullOrEmpty() }
                            ?: (view as? TextView)?.text?.takeIf { !it.isNullOrEmpty() }
                        Log.d("desc performLongClick fired: textLen=${text?.length ?: -1}")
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

        val dynamicHolders = instance.dynamicDescHolderListeners()
        Log.d(
            "CopyHook: dynamicDesc holders=${dynamicHolders.size}：" +
                    dynamicHolders.joinToString { it?.name ?: "null" }
        )
        dynamicHolders.forEach { c ->
            c?.replaceMethod("onLongClick", View::class.java) { param ->
                if (!enhanceLongClickCopy)
                    return@replaceMethod true
                Log.d("CopyHook: dynamicDesc onLongClick holder=${c?.name}")
                val itemView = param.args[0] as? View
                DYNAMIC_COPYABLE_IDS.asSequence().firstNotNullOfOrNull { n ->
                    getId(n).takeIf { it != 0 }?.let { itemView?.findViewById<TextView>(it) }
                }?.let { v ->
                    (if (instance.ellipsizingTextViewClass?.isInstance(v) == true) {
                        v.getFirstFieldByExactTypeOrNull()
                    } else v.text)?.also { text ->
                        showCopyDialog(v.context, text, param)
                    }
                } ?: Log.toast("找不到动态内容", true)
                true
            }
        }

        val commentCopyHook = fun(param: MethodHookParam, idName: String): Any? {
            if (!enhanceLongClickCopy) return true
            if (param.args[0] is FrameLayout) return param.invokeOriginalMethod()
            (param.args[0] as? View)?.findViewById<View>(getId(idName))?.let {
                if (instance.commentSpanTextViewClass?.isInstance(it) == true ||
                    instance.commentSpanEllipsisTextViewClass?.isInstance(it) == true
                ) it else null
            }?.let { view ->
                view.getFirstFieldByExactTypeOrNull<CharSequence>()?.also { text ->
                    showCopyDialog(view.context, text, param)
                }
            } ?: Log.toast("找不到评论内容", true)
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
                instance.comment3ViewIndex().let { i ->
                    c.replaceAllMethods(m) { param ->
                        if (!enhanceLongClickCopy) return@replaceAllMethods true
                        val view = param.args[i] as View
                        view.getFirstFieldByExactTypeOrNull<CharSequence>()?.also { text ->
                            showCopyDialog(view.context, text, param)
                        }
                        return@replaceAllMethods true
                    }
                }
            }
        }

        // 9.8.0+: 评论内容渲染改为 Compose/新 holder，内容视图为 RichTextView，
        // 原 CommentContentRichTextHandler 已不存在，长按复制增强直接挂载在 setText 上
        if (enhanceLongClickCopy) {
            // 9.8.0 的评论/动态评论存在多个渲染控件，逐个挂载以覆盖不同页面的评论
            listOf(
                "com.bilibili.app.comment3.ui.widget.RichTextView",
                "com.bilibili.app.comment3.ui.nextwidget.NextExpandableTextView",
                "com.bilibili.app.comment3.ui.nextwidget.NextExperiment3ExpandableTextView",
                "com.bilibili.app.comment3.ui.widget.ExpandableTextView",
                "com.bilibili.app.comm.comment2.widget.CommentExpandableTextView",
                "com.bilibili.app.comment3.ui.widget.imagecardviewer.ui.widget.CardExpandableTextView"
            ).forEach { className ->
                val commentViewClass = className.findClassOrNull(mClassLoader) ?: return@forEach
                Log.d("CopyHook: 评论长按 hook 已挂载 ${commentViewClass.name}")
                commentViewClass.hookAfterIfDeclared(
                    "setText", CharSequence::class.java, TextView.BufferType::class.java
                ) { param ->
                    val view = param.thisObject as? View ?: return@hookAfterIfDeclared
                    // 首次安装监听时，若 App 已自行注册长按监听，说明模块会覆盖它
                    if (longClickViews.add(view) && view.hasOnLongClickListeners()) {
                        Log.d("CopyHook: 评论控件已有长按监听，将被模块覆盖 class=${view.javaClass.name}")
                    }
                    installLongClickDeep(view, { pressed ->
                        val tv = pressed as? TextView
                        Log.d(
                            "CopyHook: 评论长按 class=${pressed.javaClass.name} " +
                                    "textLen=${tv?.text?.length ?: -1}"
                        )
                        tv?.text?.let { text -> showLongPressCopyDialog(pressed.context, text) }
                        true
                    }, "评论")
                }
            }
        }

        if (!enhanceLongClickCopy) return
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
            if (param.args.size >= 2 && param.args.last() != param.args.first()) return@hookBeforeMethod

            val hostClass = param.thisObject.javaClass

            // Activity: try this first, then search for captured field
            val activity = (param.thisObject as? Activity)
                ?: hostClass.declaredFields.find {
                    Activity::class.java.isAssignableFrom(it.type)
                }?.apply { isAccessible = true }?.get(param.thisObject) as? Activity
                ?: return@hookBeforeMethod

            // Typed message: try args[1] first, then search for field with getContentString
            val typedMsg = param.args.getOrNull(1)
                ?: hostClass.declaredFields.find {
                    runCatching { it.type.getMethod(contentStringName) }.isSuccess
                }?.apply { isAccessible = true }?.get(param.thisObject)
                ?: return@hookBeforeMethod

            val json = typedMsg.callMethodOrNullAs<String>(contentStringName) ?: return@hookBeforeMethod
            val text = parseContentText(json) ?: return@hookBeforeMethod
            showCopyDialog(activity, text, param)

            // Dismiss popup: try args[6] first, then search for PopupWindow field
            (param.args.getOrNull(6)
                ?: hostClass.declaredFields.find {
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

    /**
     * Activity 层长按兜底。
     *
     * 9.8.0 的简介控件只在带 span 的小区域回调 `performLongClick(x, y)`，正文空白处
     * 完全不回调；同时它的继承方法（onTouchEvent/onAttachedToWindow 等）无法用
     * findAndHookMethod 挂载。因此只能在 Activity.dispatchTouchEvent 里识别长按，
     * 再按坐标命中当时真正承载文本的视图（优先取捕获到的简介全文）。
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
                        pressSlopPx = 20f * activity.resources.displayMetrics.density
                        val screenH = activity.resources.displayMetrics.heightPixels
                        pressFromGestureZone =
                            event.rawY > screenH - 90f * activity.resources.displayMetrics.density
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
                        // 全面屏手势（底部上滑退出）是 DOWN→CANCEL；之前无条件合成 UP，
                        // 会让 App 把这次滑动当成一次点击。这里：
                        //  1) 底部手势区的按下直接忽略；
                        //  2) 只有"时长达到长按 + 未移动"的 CANCEL 才按长按处理；
                        //  3) 其余情况只清理状态，绝不伪造 UP 事件。
                        val downAt = pressDownAt
                        pressDownAt = 0L
                        if (pressFromGestureZone) {
                            pressFromGestureZone = false
                            return@hookBeforeMethod
                        }
                        if (downAt > 0L &&
                            SystemClock.uptimeMillis() - downAt >= LONG_PRESS_MS &&
                            Math.abs(event.rawX - pressDownX) <= pressSlopPx &&
                            Math.abs(event.rawY - pressDownY) <= pressSlopPx
                        ) {
                            runCatching {
                                val fake = MotionEvent.obtain(event)
                                fake.action = MotionEvent.ACTION_UP
                                activity.dispatchTouchEvent(fake)
                                fake.recycle()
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
                        if (SystemClock.uptimeMillis() - downAt < LONG_PRESS_MS) {
                            return@hookBeforeMethod
                        }
                        // 只在详情类页面启用，避免影响首页/播放器等处的长按。
                        // 9.8.0 的动态/opus 页类名不一定含 detail，这里放宽为一组关键字。
                        val pageName = activity.javaClass.name
                        val isTargetPage = TARGET_PAGE_KEYWORDS.any { pageName.contains(it, true) }
                        if (isTargetPage) {
                            // 记录这次长按：部分页面（9.23 评论区）正文在 Compose 里取不到，
                            // 用户随后点原生菜单「复制」时由剪贴板 hook 弹出自由复制对话框。
                            lastLongPressUpAt = SystemClock.uptimeMillis()
                            lastLongPressPage = pageName
                        }
                        if (!isTargetPage) {
                            if (loggedSkipPages.size < 30 && loggedSkipPages.add(pageName)) {
                                Log.d("CopyHook: 长按兜底跳过 class=$pageName（非目标页面）")
                            }
                        }
                        // 播放器/视频画面区域长按是"快进"等操作，不触发复制；
                        // 避免长按播放画面弹出旧捕获内容。
                        val pressHits = runCatchingOrNull {
                            viewsAtPoint(activity.window?.decorView, event.rawX, event.rawY)
                        }.orEmpty()
                        if (pressHits.any {
                                val className = it.javaClass.name.lowercase()
                                className.contains("surfaceview") || className.contains("textureview") ||
                                    className.contains("playerview") || className.contains("ijk")
                            }
                        ) {
                            return@hookBeforeMethod
                        }
                        val rawText = runCatchingOrNull {
                            findTextAtPoint(
                                activity.window?.decorView, event.rawX, event.rawY
                            )
                        }
                        // 9.23：评论区为 Compose 渲染，按坐标取到的往往是「938000播放」这类
                        // 数据/元信息 TextView。把它当成正文会弹出错误的自由复制内容，
                        // 这里过滤掉，让流程继续尝试 Compose 语义/原生菜单。
                        val text = rawText?.takeUnless { looksLikeChromeText(it) }
                        if (text.isNullOrEmpty() || text.length < 5) {
                            val hits = runCatchingOrNull {
                                viewsAtPoint(
                                    activity.window?.decorView, event.rawX, event.rawY
                                )
                            }.orEmpty()
                            // 动态等页面是纯 Compose 渲染（View 树到 AndroidComposeView 就到底），
                            // 改从 Compose 语义树按坐标取文本。
                            // 页面里可能有多个 ComposeView（外壳 + 正文容器），逐个尝试命中。
                            val composeViews = hits.filter {
                                it.javaClass.name.contains("AndroidComposeView", true)
                            }
                            Log.d("CopyHook: ComposeView 数量=${composeViews.size}")
                            var composeText: String? = null
                            for ((index, cv) in composeViews.withIndex()) {
                                val hit = runCatchingOrNull {
                                    composeTextAt(cv, event.rawX, event.rawY, true)
                                }
                                if (!hit.isNullOrEmpty()) {
                                    composeText = hit
                                    Log.d(
                                        "CopyHook: ComposeView[$index] 命中 textLen=${hit.length}"
                                    )
                                    break
                                }
                                Log.d("CopyHook: ComposeView[$index] 无命中")
                            }
                            if (composeText.isNullOrEmpty()) {
                                composeText = runCatchingOrNull {
                                    composeViews.lastOrNull()?.let { cv ->
                                        composeTextAt(cv, event.rawX, event.rawY, false)
                                    }
                                }
                                Log.d(
                                    "CopyHook: Compose 兜底(最近文本) " +
                                            "textLen=${composeText?.length ?: -1}"
                                )
                            }
                            Log.d(
                                "CopyHook: Compose 提取 class=$pageName " +
                                        "textLen=${composeText?.length ?: -1}"
                            )
                        // 非动态页：没有文字命中就不处理（例如视频播放画面、空白处的长按）
                        if (!pageName.contains("VertexActivity") &&
                            (text.isNullOrEmpty() && composeText.isNullOrEmpty())
                        ) {
                            return@hookBeforeMethod
                        }
                            // 语义树命中且看起来是正文/评论内容时直接复制。
                            // 否则 opus 页长按评论会被误当成"正文长按"去抓整篇正文。
                            if (!composeText.isNullOrEmpty() && looksLikeContentText(composeText)) {
                                Log.d(
                                    "CopyHook: 长按命中(语义文本) class=$pageName " +
                                            "textLen=${composeText.length}"
                                )
                                showLongPressCopyDialog(activity, composeText)
                                param.result = true
                                return@hookBeforeMethod
                            }
                            // 评论区长按：不依赖屏幕位置（滚动后评论可能在上半屏），
                            // 而是看长按点附近是否出现"评论作者名 / 评论元数据"；
                            // 正文区域没有这些语义（正文不进入语义树）。
                            val webCommentPairs = DynamicTextCapture.currentOpusId
                                ?.let { OpusWebFetcher.getCachedComments(it) }
                                .orEmpty()
                            val textNodes = runCatching {
                                val hitViews = viewsAtPoint(activity.window?.decorView, event.rawX, event.rawY)
                                val nearComposeViews = hitViews.filter {
                                    it.javaClass.name.contains("AndroidComposeView", true)
                                }
                                nearComposeViews.flatMap { composeTextsWithY(it, event.rawY + 700f) }
                            }.getOrDefault(emptyList())
                            val nearbyTexts = textNodes.filter { Math.abs(it.second - event.rawY) <= 800f }
                            val screenHeightPx = activity.resources.displayMetrics.heightPixels
                            val isCommentArea = nearbyTexts.any { (text, _) ->
                                webCommentPairs.any { pair ->
                                    pair.first.length >= 2 &&
                                        (text.contains(pair.first) || pair.first.contains(text))
                                }
                            } || nearbyTexts.any { (text, _) ->
                                Regex("(刚刚|分钟前|小时前|天前|共\\\\d+条回复|回复$|IP属地)")
                                    .containsMatchIn(text)
                            } || event.rawY > screenHeightPx * 0.45f
                            Log.d(
                                "CopyHook: 评论区判断 isComment=$isCommentArea " +
                                    "nearby=${nearbyTexts.size} webComments=${webCommentPairs.size}"
                            )
                            if (isCommentArea && webCommentPairs.isNotEmpty()) {
                                val matched = webCommentPairs
                                    .filter { (uname, _) -> uname.length >= 2 }
                                    .mapNotNull { pair ->
                                        val uname = pair.first
                                        val node = nearbyTexts
                                            .filter { (text, _) -> text.contains(uname) || uname.contains(text) }
                                            .minByOrNull { (_, y) -> Math.abs(y - event.rawY) }
                                        if (node == null) null else pair to Math.abs(node.second - event.rawY)
                                    }
                                    .minByOrNull { it.second }
                                    ?.first
                                if (matched != null) {
                                    Log.d("CopyHook: 长按命中(网页评论匹配) user=${matched.first}")
                                    showLongPressCopyDialog(activity, matched.second)
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                                val webMessages = webCommentPairs.map { it.second }
                                    .filter { looksLikeCommentText(it) }
                                    .distinct()
                                if (webMessages.isNotEmpty()) {
                                    Log.d("CopyHook: 长按候选(网页评论) count=${webMessages.size}")
                                    if (webMessages.size == 1) {
                                        showLongPressCopyDialog(activity, webMessages[0])
                                    } else {
                                        showComposeCandidatesDialog(activity, webMessages)
                                    }
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                            }
                            if (isCommentArea) {
                                val commentCandidates = ArrayList<String>()
                                runCatching {
                                    for ((nearText, _) in nearbyTexts) {
                                        if (looksLikeCommentText(nearText) &&
                                            commentCandidates.none { it == nearText }
                                        ) {
                                            commentCandidates.add(nearText)
                                            if (commentCandidates.size >= 12) break
                                        }
                                    }
                                }
                                val mossCommentTexts = DynamicTextCapture.recentMossComments()
                                    .filter { looksLikeCommentText(it) }
                                    .distinct()
                                if (mossCommentTexts.isNotEmpty()) {
                                    Log.d("CopyHook: 长按候选(评论数据源) count=${mossCommentTexts.size}")
                                    if (mossCommentTexts.size == 1) {
                                        showLongPressCopyDialog(activity, mossCommentTexts[0])
                                    } else {
                                        showComposeCandidatesDialog(activity, mossCommentTexts)
                                    }
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                                val canvasCommentTexts = CanvasTextCapture.fresh()
                                    .filter { looksLikeCommentText(it) }
                                    .distinct()
                                if (canvasCommentTexts.isNotEmpty()) {
                                    Log.d("CopyHook: 长按候选(Canvas评论) count=${canvasCommentTexts.size}")
                                    if (canvasCommentTexts.size == 1) {
                                        showLongPressCopyDialog(activity, canvasCommentTexts[0])
                                    } else {
                                        showComposeCandidatesDialog(activity, canvasCommentTexts)
                                    }
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                                if (commentCandidates.isNotEmpty()) {
                                    Log.d("CopyHook: 长按候选(评论) count=${commentCandidates.size}")
                                    if (commentCandidates.size == 1) {
                                        showLongPressCopyDialog(activity, commentCandidates[0])
                                    } else {
                                        showComposeCandidatesDialog(activity, commentCandidates)
                                    }
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                            }
                            // 动态/Opus 详情页（VertexActivity）：正文既不在语义树也不经过
                            // AnnotatedString，只能从网络响应 JSON 里取。
                            // 自动定位优先级：页面 ID（最准）→ 发布时间 → 作者名 → 最长正文兜底。
                            if (!composeTextCaptureInstalled) installComposeTextCapture()
                            if (pageName.contains("VertexActivity") &&
                                DynamicTextCapture.isOpusDetail()
                            ) {
                                val rendered = ComposeTextCapture.fresh()
                                var body: String? = null
                                var reason = ""

                                val byMoss = DynamicTextCapture.detailMossText()
                                    ?: DynamicTextCapture.extractBodyFromMossReplies()
                                if (byMoss != null) {
                                    body = byMoss.text
                                    reason = "moss=${byMoss.url}"
                                }
                                val byId = if (body.isNullOrEmpty()) {
                                    DynamicTextCapture.extractBodyByPageIds()
                                } else {
                                    null
                                }
                                if (byId != null) {
                                    body = byId.text
                                    reason = "pageId=${DynamicTextCapture.pageIdSnapshot()} " +
                                            "url=${byId.url}"
                                } else {
                                    Log.d(
                                        "CopyHook: pageId 未命中 ids=" +
                                                DynamicTextCapture.pageIdSnapshot() +
                                                " jsonCount=" +
                                                DynamicTextCapture.recentJsons().size
                                    )
                                }
                                if (body.isNullOrEmpty()) {
                                    val dateRegex = Regex(
                                        "(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})"
                                    )
                                    for (candidate in rendered) {
                                        val match = dateRegex.find(candidate) ?: continue
                                        val byDate =
                                            DynamicTextCapture.extractBodyByDateText(candidate)
                                        if (byDate != null) {
                                            body = byDate.text
                                            reason = "dateText url=${byDate.url}"
                                            break
                                        }
                                        val epoch = parseEpochSeconds(match.groupValues)
                                        val byEpoch = DynamicTextCapture.extractBodyByEpoch(epoch)
                                        if (byEpoch != null) {
                                            body = byEpoch.text
                                            reason = "epoch=$epoch url=${byEpoch.url}"
                                            break
                                        }
                                    }
                                }
                                if (body.isNullOrEmpty()) {
                                // 优先使用预抓的网页正文（真实正文），Canvas 文本只作最后兜底
                                if (body.isNullOrEmpty()) {
                                    val opusId = DynamicTextCapture.currentOpusId
                                        ?: DynamicTextCapture.pageIdSnapshot().firstOrNull { it.length >= 10 }
                                    val cachedBody = opusId?.let { OpusWebFetcher.getCached(it) }
                                    if (!cachedBody.isNullOrEmpty()) {
                                        body = cachedBody
                                        reason = "webCache"
                                    }
                                }
                                
                                    // 网络/JSON 都拿不到时，退到 Canvas.drawText 捕获的文本
                                    val canvasText = CanvasTextCapture.fresh().maxByOrNull { it.length }
                                    if (!canvasText.isNullOrEmpty()) {
                                        body = canvasText
                                        reason = "canvasText"
                                    }
                                }
                                if (!body.isNullOrEmpty()) {
                                    Log.d(
                                        "CopyHook: 长按兜底命中(自动定位) $reason " +
                                                "ids=${DynamicTextCapture.pageIdSnapshot().size} " +
                                                "textLen=${body.length}"
                                    )
                                    showLongPressCopyDialog(activity, body)
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                                Log.d(
                                    "CopyHook: 自动定位失败 ids=${DynamicTextCapture.pageIdSnapshot().size} " +
                                            "jsonCount=${DynamicTextCapture.recentJsons().size}"
                                )
                                // 最后兜底：按 opus id 直接抓网页版正文（后台线程）
                                val opusId = DynamicTextCapture.currentOpusId
                                    ?: DynamicTextCapture.pageIdSnapshot().firstOrNull { it.length >= 10 }
                                if (opusId != null) {
                                    val cached = OpusWebFetcher.getCached(opusId)
                                    if (!cached.isNullOrEmpty()) {
                                        Log.d(
                                            "CopyHook: 长按命中(网页缓存) len=${cached.length}"
                                        )
                                        showLongPressCopyDialog(activity, cached)
                                        param.result = true
                                        return@hookBeforeMethod
                                    }
                                    Log.d("CopyHook: 改用网页抓取正文 id=$opusId")
                                    Thread {
                                        val fetched = runCatching {
                                            OpusWebFetcher.fetchText(
                                                activity.applicationContext,
                                                opusId
                                            )
                                        }.getOrNull()
                                        if (!fetched.isNullOrEmpty()) {
                                            Log.d(
                                                "CopyHook: 网页抓取正文成功 len=${fetched.length}"
                                            )
                                            activity.runOnUiThread {
                                                showLongPressCopyDialog(activity, fetched)
                                            }
                                        } else {
                                            Log.d("CopyHook: 网页抓取正文失败 id=$opusId")
                                        }
                                    }.start()
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                            }
                            // JSON 最长文本不可靠（log79 抓到 9397 字错误内容），不再使用
                            val capturedDynamic: String? = null
                            if (!capturedDynamic.isNullOrEmpty()) {
                                Log.d(
                                    "CopyHook: 长按兜底命中(动态正文捕获) class=$pageName " +
                                            "textLen=${capturedDynamic.length}"
                                )
                                showLongPressCopyDialog(activity, capturedDynamic)
                                param.result = true
                                return@hookBeforeMethod
                            }
                            // 再次：渲染层捕获到的 Compose 文本候选
                            if (pageName.contains("VertexActivity")) {
                                val rendered = ComposeTextCapture.fresh()
                                if (rendered.isNotEmpty()) {
                                    Log.d(
                                        "CopyHook: 长按兜底(Compose 渲染文本候选) " +
                                                "count=${rendered.size} " +
                                                "maxLen=${rendered.first().length}"
                                    )
                                    showComposeCandidatesDialog(activity, rendered)
                                    param.result = true
                                    return@hookBeforeMethod
                                }
                            }
                            if (!composeText.isNullOrEmpty() && composeText.length >= 3) {
                                Log.d(
                                    "CopyHook: 长按兜底命中(Compose) class=$pageName " +
                                            "textLen=${composeText.length}"
                                )
                                showLongPressCopyDialog(activity, composeText)
                                param.result = true
                                return@hookBeforeMethod
                            }
                            if (loggedEmptyTextPages.size < 30 &&
                                loggedEmptyTextPages.add(pageName)
                            ) {
                                Log.d(
                                    "CopyHook: 长按兜底未取到文本 class=$pageName " +
                                            "textLen=${text?.length ?: -1} hits=" +
                                            hits.takeLast(8).joinToString(",") {
                                                it.javaClass.simpleName
                                            }
                                )
                            }
                            return@hookBeforeMethod
                        }
                        Log.d(
                            "CopyHook: 长按兜底命中 class=$pageName textLen=${text.length}"
                        )
                        showLongPressCopyDialog(activity, text)
                        // 吞掉事件，避免 App 自己也弹一次菜单
                        param.result = true
                    }
                }
            }
            Log.d("CopyHook: 长按兜底已安装（Activity.dispatchTouchEvent）")
        }.onFailure { Log.e("CopyHook: 长按兜底安装失败: $it") }
    }


    /** 从语义节点尽量取出文本（类名被混淆，用启发式：有 iterator() 的对象视作 config）。 */
    private fun extractComposeText(node: Any): String? {
        val config = node.javaClass.declaredMethods.asSequence()
            .filter { it.parameterTypes.isEmpty() && !it.returnType.isPrimitive }
            .firstNotNullOfOrNull { m ->
                runCatchingOrNull {
                    m.apply { isAccessible = true }.invoke(node)?.takeIf { v ->
                        v.javaClass.declaredMethods.any { it.name == "iterator" }
                    }
                }
            } ?: return null
        val iterator = runCatchingOrNull {
            config.javaClass.declaredMethods.firstOrNull { it.name == "iterator" }
                ?.apply { isAccessible = true }?.invoke(config) as? java.util.Iterator<*>
        } ?: return null
        val parts = ArrayList<String>()
        var guard = 0
        while (iterator.hasNext() && guard++ < 64) {
            val entry = iterator.next() ?: continue
            val value = runCatchingOrNull {
                entry.javaClass.declaredMethods.firstOrNull { it.name == "getValue" }
                    ?.apply { isAccessible = true }?.invoke(entry)
            } ?: continue
            anyToText(value)?.let { if (it.isNotEmpty()) parts.add(it) }
        }
        return parts.joinToString("").takeIf { it.isNotEmpty() }
    }

    /**
     * 只把"文本型"值转成字符串（兼容 AnnotatedString，取 getText()）。
     *
     * 不再对任意对象调 toString()：否则 RectangleShape、true 这类值会被误当成文本，
     * 用户会看到弹框里显示 "RectangleShape" 而不是动态正文。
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

    /**
     * 从 Compose 语义树按屏幕坐标取文本。
     *
     * 9.8.0 的语义树 API 被 R8 混淆/内联，只能按签名定位：
     *  - 子节点：`(boolean,boolean,boolean)->List`
     *  - 边界：`()->Rect`
     *  - 配置：`()->` 带 `iterator()` 的对象
     *
     * 实测 rect 可能处于两种坐标系（视图本地 / 屏幕绝对），因此对每个节点
     * 同时用本地坐标与屏幕坐标判断命中，取"层级最深、面积最小"的节点；
     * 无命中时用两种坐标里距离更近的文本节点兜底。
     */
    private fun composeTextAt(
        composeView: View,
        screenX: Float,
        screenY: Float,
        onlyOnHit: Boolean
    ): String? {
        val owner = runCatchingOrNull {
            composeView.javaClass.declaredMethods.firstOrNull {
                it.parameterTypes.isEmpty() && it.name.contains("semantic", true)
            }?.apply { isAccessible = true }?.invoke(composeView)
        } ?: run {
            Log.d("CopyHook: Compose 提取失败：semanticsOwner=null")
            return null
        }
        val rootNode = runCatchingOrNull {
            owner.javaClass.declaredMethods.firstOrNull { it.parameterTypes.isEmpty() }
                ?.apply { isAccessible = true }?.invoke(owner)
        } ?: run {
            Log.d("CopyHook: Compose 提取失败：rootNode=null")
            return null
        }
        val nodeClass = rootNode.javaClass
        val childrenMethod = nodeClass.methods.firstOrNull { m ->
            java.util.List::class.java.isAssignableFrom(m.returnType) &&
                m.parameterTypes.size == 3 &&
                m.parameterTypes.all { it == java.lang.Boolean.TYPE }
        }
        val rectMethods = nodeClass.methods.filter {
            it.parameterTypes.isEmpty() && it.returnType.simpleName == "Rect"
        }
        if (childrenMethod == null || rectMethods.isEmpty()) {
            Log.d(
                "CopyHook: Compose 提取失败：children=$childrenMethod rects=${rectMethods.size}"
            )
            return null
        }
        val location = IntArray(2)
        composeView.getLocationOnScreen(location)
        val localX = screenX - location[0]
        val localY = screenY - location[1]
        Log.d(
            "CopyHook: Compose 点击点=$composeView class=${composeView.javaClass.name} " +
                    "screen=($screenX,$screenY) local=($localX,$localY) " +
                    "viewLoc=(${location[0]},${location[1]}) " +
                    "size=${composeView.width}x${composeView.height} " +
                    "rectMethods=${rectMethods.size} onlyOnHit=$onlyOnHit"
        )

        var bestText: String? = null
        var bestDepth = -1
        var bestArea = Double.MAX_VALUE
        var bestSpace = -1
        val nearestText = arrayOfNulls<String>(2)
        val nearestDist = doubleArrayOf(Double.MAX_VALUE, Double.MAX_VALUE)
        val nearestRect = arrayOf("", "")
        val nearestDepth = intArrayOf(-1, -1)
        var visited = 0
        var candidates = 0
        var textNodes = 0
        var xCompatCount = 0
        var xBestText: String? = null
        var xBestDy = Float.MAX_VALUE
        var xBestRect = ""
        var xBestDepth = -1
        var deepestNode: Any? = null
        var deepestNodeDepth = -1
        val numberRegex = Regex("[-\\d.]+")
        val points = arrayOf(floatArrayOf(localX, localY), floatArrayOf(screenX, screenY))

        fun visit(node: Any?, depth: Int) {
            if (node == null || depth > 40 || visited > 3000) return
            visited++
            // 记录"包含点击点且最深"的节点（即使没有可识别文本），用于诊断正文结构
            runCatchingOrNull {
                var contains = false
                rectMethods.forEach { rectMethod ->
                    val nums = runCatchingOrNull {
                        rectMethod.apply { isAccessible = true }.invoke(node)?.toString()
                    }?.let { raw ->
                        numberRegex.findAll(raw)
                            .mapNotNull { it.value.toFloatOrNull() }.toList()
                    } ?: return@forEach
                    if (nums.size < 4) return@forEach
                    val left = nums[0]
                    val top = nums[1]
                    val right = nums[2]
                    val bottom = nums[3]
                    for (space in 0..1) {
                        val qx = points[space][0]
                        val qy = points[space][1]
                        if (qx >= left && qx <= right && qy >= top && qy <= bottom) {
                            contains = true
                        }
                    }
                }
                if (contains && depth > deepestNodeDepth) {
                    deepestNodeDepth = depth
                    deepestNode = node
                }
            }
            if (depth >= bestDepth) {
                val text = semanticTextOf(node)
                if (!text.isNullOrEmpty() && text.length >= 2) {
                    textNodes++
                    if (textNodes <= 60) {
                        val rectTexts = rectMethods.map { method ->
                            runCatchingOrNull {
                                method.apply { isAccessible = true }
                                    .invoke(node)?.toString()
                            } ?: "null"
                        }
                        Log.d(
                            "CopyHook: Compose 文本节点#$textNodes depth=$depth " +
                                    "textLen=${text.length} " +
                                    "rects=" + rectTexts.joinToString(" | ") +
                                    " preview=" + text.take(16).replace("\n", "\\n")
                        )
                    }
                    var matchedArea = Double.MAX_VALUE
                    var matchedRect = ""
                    var matchedSpace = -1
                    rectMethods.forEach { rectMethod ->
                        val nums = runCatchingOrNull {
                            rectMethod.apply { isAccessible = true }.invoke(node)?.toString()
                        }?.let { raw ->
                            numberRegex.findAll(raw)
                                .mapNotNull { it.value.toFloatOrNull() }.toList()
                        } ?: return@forEach
                        if (nums.size < 4) return@forEach
                        val left = nums[0]
                        val top = nums[1]
                        val right = nums[2]
                        val bottom = nums[3]
                        // 同列判断：横向包含点击点的节点。Compose 页面纵向常有滚动偏移，
                        // 但横向通常准确，用它可以排除"上方不对齐"的干扰节点。
                        val xCompat = (localX >= left && localX <= right) ||
                                (screenX >= left && screenX <= right)
                        if (xCompat) {
                            val dyLocal = when {
                                localY < top -> top - localY
                                localY > bottom -> localY - bottom
                                else -> 0f
                            }
                            val dyScreen = when {
                                screenY < top -> top - screenY
                                screenY > bottom -> screenY - bottom
                                else -> 0f
                            }
                            val dy = Math.min(dyLocal, dyScreen)
                            xCompatCount++
                            if (xCompatCount <= 8) {
                                Log.d(
                                    "CopyHook: Compose 同列节点 depth=$depth " +
                                            "rect=[$left,$top,$right,$bottom] dy=$dy " +
                                            "textLen=${text.length} " +
                                            "preview=${text.take(20).replace("\n", "\\n")}"
                                )
                            }
                            if (xBestText == null || dy < xBestDy ||
                                (dy == xBestDy && text.length > (xBestText?.length ?: 0))
                            ) {
                                xBestText = text
                                xBestDy = dy
                                xBestRect = "[$left,$top,$right,$bottom]"
                                xBestDepth = depth
                            }
                        }
                        for (space in 0..1) {
                            val qx = points[space][0]
                            val qy = points[space][1]
                            val contained = qx >= left && qx <= right &&
                                    qy >= top && qy <= bottom
                            val dx = when {
                                qx < left -> left - qx
                                qx > right -> qx - right
                                else -> 0f
                            }
                            val dy = when {
                                qy < top -> top - qy
                                qy > bottom -> qy - bottom
                                else -> 0f
                            }
                            val distance = Math.hypot(dx.toDouble(), dy.toDouble())
                            if (distance < nearestDist[space]) {
                                nearestDist[space] = distance
                                nearestText[space] = text
                                nearestRect[space] = "[$left,$top,$right,$bottom]"
                                nearestDepth[space] = depth
                            }
                            if (contained) {
                                val area = ((right - left) * (bottom - top)).toDouble()
                                if (area < matchedArea) {
                                    matchedArea = area
                                    matchedRect = "[$left,$top,$right,$bottom]"
                                    matchedSpace = space
                                }
                            }
                        }
                    }
                    if (matchedRect.isNotEmpty()) {
                        candidates++
                        if (candidates <= 8) {
                            Log.d(
                                "CopyHook: Compose 候选 depth=$depth space=$matchedSpace " +
                                        "area=$matchedArea rect=$matchedRect " +
                                        "textLen=${text.length} " +
                                        "preview=${text.take(24).replace("\n", "\\n")}"
                            )
                        }
                        if (depth > bestDepth ||
                            (depth == bestDepth && matchedArea < bestArea)
                        ) {
                            bestDepth = depth
                            bestArea = matchedArea
                            bestText = text
                            bestSpace = matchedSpace
                        }
                    }
                }
            }
            val children = runCatchingOrNull {
                childrenMethod.apply { isAccessible = true }
                    .invoke(node, false, false, false) as? List<*>
            }.orEmpty()
            children.forEach { visit(it, depth + 1) }
        }

        visit(rootNode, 0)
        Log.d(
            "CopyHook: Compose 遍历 visited=$visited 文本节点=$textNodes 候选=$candidates " +
                    "选中depth=$bestDepth space=$bestSpace " +
                    "textLen=${bestText?.length ?: -1} " +
                    "preview=${bestText?.take(24)?.replace("\n", "\\n")} | " +
                    "同列节点数=$xCompatCount 同列最佳 depth=$xBestDepth dy=$xBestDy " +
                    "rect=$xBestRect textLen=${xBestText?.length ?: -1} " +
                    "preview=${xBestText?.take(24)?.replace("\n", "\\n")} | " +
                    "localNearest dist=${nearestDist[0]} rect=${nearestRect[0]} | " +
                    "screenNearest dist=${nearestDist[1]} rect=${nearestRect[1]}"
        )
        // 诊断：把"包含点击点的最深节点"的语义配置整体转储，用于确认正文到底以什么
        // 形式存在（是否有文本属性、属性值类型是什么）。
        if (bestText == null && deepestNode != null) {
            logNodeConfig("最深命中节点(depth=$deepestNodeDepth)", deepestNode!!)
        }
        // 主遍历未命中时：长文本/富文本常被合并（merged semantics）进父节点，
        // 默认 children(false,false,false) 会跳过它们，这里用多组参数重新遍历提取。
        if (bestText == null) {
            val flagCombos = arrayOf(
                booleanArrayOf(true, false, false),
                booleanArrayOf(false, true, false),
                booleanArrayOf(true, true, false),
                booleanArrayOf(true, true, true)
            )
            for (flags in flagCombos) {
                var mergedVisited = 0
                var mergedTexts = 0
                var mergedTextMatch = 0
                var mergedBest: String? = null
                var mergedBestDepth = -1
                var mergedBestArea = Double.MAX_VALUE

                fun visitMerged(node: Any?, depth: Int) {
                    if (node == null || depth > 40 || mergedVisited > 4000) return
                    mergedVisited++
                    if (depth >= mergedBestDepth) {
                        val text = semanticTextOf(node)
                        if (!text.isNullOrEmpty() && text.length >= 2) {
                            mergedTexts++
                            if (mergedTexts <= 20) {
                                Log.d(
                                    "CopyHook: 合并遍历${flags.contentToString()} 文本 depth=$depth " +
                                            "textLen=${text.length} " +
                                            "preview=${text.take(16).replace("\n", "\\n")}"
                                )
                            }
                            var area = Double.MAX_VALUE
                            rectMethods.forEach { rectMethod ->
                                val nums = runCatchingOrNull {
                                    rectMethod.apply { isAccessible = true }
                                        .invoke(node)?.toString()
                                }?.let { raw ->
                                    numberRegex.findAll(raw)
                                        .mapNotNull { it.value.toFloatOrNull() }.toList()
                                } ?: return@forEach
                                if (nums.size < 4) return@forEach
                                val left = nums[0]
                                val top = nums[1]
                                val right = nums[2]
                                val bottom = nums[3]
                                for (space in 0..1) {
                                    val qx = points[space][0]
                                    val qy = points[space][1]
                                    if (qx >= left && qx <= right &&
                                        qy >= top && qy <= bottom
                                    ) {
                                        val value =
                                            ((right - left) * (bottom - top)).toDouble()
                                        if (value < area) area = value
                                    }
                                }
                            }
                            if (area != Double.MAX_VALUE) {
                                mergedTextMatch++
                                if (depth > mergedBestDepth ||
                                    (depth == mergedBestDepth && area < mergedBestArea)
                                ) {
                                    mergedBestDepth = depth
                                    mergedBestArea = area
                                    mergedBest = text
                                }
                            }
                        }
                    }
                    val children = runCatchingOrNull {
                        childrenMethod.apply { isAccessible = true }
                            .invoke(node, flags[0], flags[1], flags[2]) as? List<*>
                    }.orEmpty()
                    children.forEach { visitMerged(it, depth + 1) }
                }

                visitMerged(rootNode, 0)
                Log.d(
                    "CopyHook: 合并遍历${flags.contentToString()} visited=$mergedVisited " +
                            "文本=$mergedTexts 命中=$mergedTextMatch " +
                            "选中长度=${mergedBest?.length ?: -1}"
                )
                if (mergedBest != null) return mergedBest
            }
        }
        if (bestText != null) return bestText
        if (onlyOnHit) {
            Log.d("CopyHook: Compose 仅命中模式无结果")
            return null
        }
        if (xBestText != null && xBestDy < 400f) return xBestText
        val useScreen = nearestDist[1] < nearestDist[0]
        return if (useScreen) nearestText[1] else nearestText[0]
    }

    /** 转储语义节点配置（键/值类型 + 值预览），用于诊断正文数据结构。 */
    private fun logNodeConfig(tag: String, node: Any) {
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
        }
        if (config == null) {
            Log.d("CopyHook: $tag config=null")
            return
        }
        val iterator = runCatchingOrNull {
            config.javaClass.methods
                .firstOrNull { it.name == "iterator" && it.parameterTypes.isEmpty() }
                ?.invoke(config) as? java.util.Iterator<*>
        } ?: run {
            Log.d("CopyHook: $tag iterator=null")
            return
        }
        var count = 0
        while (iterator.hasNext() && count++ < 20) {
            val entry = iterator.next() ?: continue
            val key = runCatchingOrNull {
                entry.javaClass.declaredMethods.firstOrNull { it.name == "getKey" }
                    ?.apply { isAccessible = true }?.invoke(entry)
            }
            val value = runCatchingOrNull {
                entry.javaClass.declaredMethods.firstOrNull { it.name == "getValue" }
                    ?.apply { isAccessible = true }?.invoke(entry)
            }
            Log.d(
                "CopyHook: $tag 条目 key=${key?.javaClass?.name} " +
                        "keyText=${key?.toString()?.take(40)} " +
                        "value=${value?.javaClass?.name} " +
                        "valueText=${value?.toString()?.take(120)}"
            )
        }
    }

    /** 收集合并语义树中纵向靠近 [screenY] 的文本（评论区内容常被合并，用于长按候选）。 */
    private fun composeTextsNear(
        composeView: View,
        screenY: Float,
        maxDy: Float = 1200f
    ): List<String> {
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
        val rectMethod = nodeClass.methods.firstOrNull {
            it.parameterTypes.isEmpty() && it.returnType.simpleName == "Rect"
        } ?: return emptyList()
        val numberRegex = Regex("[-\\d.]+")
        val result = ArrayList<Pair<String, Float>>()
        var visited = 0

        fun visit(node: Any?, depth: Int) {
            if (node == null || depth > 40 || visited > 2500) return
            visited++
            val text = semanticTextOf(node)
            if (!text.isNullOrEmpty() && text.length >= 4 &&
                text.any { it.code > 0x2E80 }
            ) {
                val nums = runCatchingOrNull {
                    rectMethod.apply { isAccessible = true }.invoke(node)?.toString()
                }?.let { raw ->
                    numberRegex.findAll(raw).mapNotNull { it.value.toFloatOrNull() }.toList()
                }
                if (nums != null && nums.size >= 4) {
                    val centerY = (nums[1] + nums[3]) / 2f
                    val dy = Math.abs(centerY - screenY)
                    if (dy <= maxDy) result.add(text to dy)
                }
            }
            val children = runCatchingOrNull {
                childrenMethod.apply { isAccessible = true }
                    .invoke(node, true, true, true) as? List<*>
            }.orEmpty()
            children.forEach { visit(it, depth + 1) }
        }

        visit(rootNode, 0)
        return result.sortedBy { it.second }.map { it.first }
    }
    /** 与 [composeTextsNear] 相同，但返回 (文本, 屏幕Y)，用于按位置匹配评论。 */
    private fun composeTextsWithY(composeView: View, maxScanY: Float): List<Pair<String, Float>> {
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
        val rectMethod = nodeClass.methods.firstOrNull {
            it.parameterTypes.isEmpty() && it.returnType.simpleName == "Rect"
        } ?: return emptyList()
        val numberRegex = Regex("[-\\d.]+")
        val result = ArrayList<Pair<String, Float>>()
        var visited = 0

        fun visit(node: Any?, depth: Int) {
            if (node == null || depth > 40 || visited > 2500) return
            visited++
            val text = semanticTextOf(node)
            if (!text.isNullOrEmpty() && text.length >= 2 &&
                text.any { it.code > 0x2E80 }
            ) {
                val nums = runCatchingOrNull {
                    rectMethod.apply { isAccessible = true }.invoke(node)?.toString()
                }?.let { raw ->
                    numberRegex.findAll(raw).mapNotNull { it.value.toFloatOrNull() }.toList()
                }
                if (nums != null && nums.size >= 4) {
                    val centerY = (nums[1] + nums[3]) / 2f
                    if (centerY <= maxScanY) result.add(text to centerY)
                }
            }
            val children = runCatchingOrNull {
                childrenMethod.apply { isAccessible = true }
                    .invoke(node, true, true, true) as? List<*>
            }.orEmpty()
            children.forEach { visit(it, depth + 1) }
        }

        visit(rootNode, 0)
        return result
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
            // 优先按 SemanticsProperties.Text 的键精确匹配；拿不到键时退回"值形态"判断，
            // 两者都不满足则跳过（避免把 RectangleShape / true 当成正文）
            val matchedByKey = expectedKey != null && key != null && key == expectedKey
            if (!matchedByKey && !isTextValue(value)) continue
            val text = anyToText(value)
            if (!text.isNullOrBlank()) {
                val current = best
                if (current == null || text.length > current.length) {
                    best = text
                }
            }
        }
        return best
    }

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
        // 由深到浅：先看有没有捕获到的简介全文，再看普通 TextView 文本
        for (v in viewsAtPoint(root, x, y).asReversed()) {
            descFullText[v]?.takeIf { it.isNotEmpty() }?.let { return it }
            (v as? TextView)?.text?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    @Volatile
    private var composeTextCaptureInstalled = false

    /**
     * 捕获 Compose 动态详情页（VertexActivity）Intent 里的 ID。
     * 有了动态 id / opus id，就能在 JSON 里精确匹配当前这一条动态，避免同名作者/缓存串内容。
     */
    /**
     * Canvas.drawText 探针：动态详情正文可能由 Java Canvas 绘制（不经 AnnotatedString、
     * 也不在语义树里），这里截获绘制文本，作为长按复制的兜底来源。
     */
    private fun installCanvasTextProbe() {
        runCatching {
            val canvasClass = android.graphics.Canvas::class.java
            val methods = canvasClass.declaredMethods.filter { it.name == "drawText" }
            var logged = 0
            for (method in methods) {
                runCatching {
                    method.hookBeforeMethod { param ->
                        runCatching {
                            val args = param.args
                            val text = when (val first = args.firstOrNull()) {
                                is CharSequence -> first.toString()
                                is CharArray -> {
                                    val start = (param.args.getOrNull(1) as? Int) ?: 0
                                    val end = (param.args.getOrNull(2) as? Int) ?: first.size
                                    if (start in 0..end && end <= first.size) {
                                        String(first, start, end - start)
                                    } else {
                                        null
                                    }
                                }
                                else -> null
                            } ?: return@runCatching
                            if (text.length < 8) return@runCatching
                            if (text.none { it.code in 0x4E00..0x9FFF }) return@runCatching
                            if (!captureEnabled) return@runCatching
                            var drawX = 0f
                            var drawY = 0f
                            val floats = args.filterIsInstance<Float>()
                            when {
                                args.size == 4 && args[1] is Float && args[2] is Float -> {
                                    drawX = args[1] as Float
                                    drawY = args[2] as Float
                                }
                                args.size == 6 && args[3] is Float && args[4] is Float -> {
                                    drawX = args[3] as Float
                                    drawY = args[4] as Float
                                }
                                floats.size >= 2 -> {
                                    drawX = floats[0]
                                    drawY = floats[1]
                                }
                            }
                            CanvasTextCapture.store(text, drawX, drawY)
                            if (logged < 60) {
                                logged++
                                Log.d(
                                    "DrawText: len=${text.length} xy=($drawX,$drawY) " +
                                            "preview=${text.take(40).replace("\n", "\\n")}"
                                )
                            }
                        }
                    }
                }
            }
            Log.d("DrawText: 已安装 Canvas.drawText 探针（方法数=${methods.size}）")
        }.onFailure { Log.e("DrawText: 安装失败 $it") }
    }

    private fun installPageIdCapture() {
        val activityClass = "kntr.common.compose.launcher.VertexActivity"
            .findClassOrNull(mClassLoader) ?: run {
            Log.d("PageId: VertexActivity 未找到")
            return
        }
        var logs = 0

        val reader = { intent: Any? ->
            if (intent != null) {
                runCatching {
                    // 新页面：递增页面代次并清空旧页面所有文本捕获，避免串页（log86+ 的 bug）
                    DynamicTextCapture.newPageSession()

                    val extras = intent.callMethodAs<Any?>("getExtras")
                    val keys = runCatchingOrNull {
                        extras?.callMethodAs<Set<String>>("keySet")
                    }.orEmpty()
                    for (key in keys) {
                        val value = runCatchingOrNull {
                            extras?.callMethodAs<Any?>("get", key)
                        }?.toString()
                        if (logs < 40) {
                            logs++
                            Log.d("PageId: $key=$value")
                        }
                        if (key == "blrouter.pureurl") {
                            DynamicTextCapture.storeRoute(value)
                        }
                        if (value != null && key.lowercase().contains("id")) {
                            DynamicTextCapture.storePageId(value)
                        }
                        if (!value.isNullOrEmpty()) {
                            Regex("(\\d{10,})").findAll(value).forEach { match ->
                                DynamicTextCapture.storePageId(match.groupValues[1])
                            }
                        }
                    }
                    val data = intent.callMethodAs<Any?>("getData")?.toString()
                    if (!data.isNullOrEmpty()) {
                        if (logs < 40) {
                            logs++
                            Log.d("PageId: data=$data")
                        }
                        Regex("(\\d{10,})").findAll(data).forEach { match ->
                            DynamicTextCapture.storePageId(match.groupValues[1])
                        }
                    }
                    // opus 详情页：拿到 id 后立刻在后台预抓正文，长按时直接命中缓存
                    val currentRoute = DynamicTextCapture.route
                    if (currentRoute != null && currentRoute.startsWith("bilibili://opus/")) {
                        val opusId = DynamicTextCapture.currentOpusId
                            ?: DynamicTextCapture.pageIdSnapshot().firstOrNull { it.length >= 10 }
                        if (opusId != null) {
                            Log.d("PageId: 预抓正文 id=$opusId")
                            OpusWebFetcher.prefetch(currentContext, opusId)
                        }
                    }
                }.onFailure { Log.e("PageId: 读取 Intent 失败 $it") }
            }
        }
        runCatching {
            activityClass.hookAfterMethod("onCreate", android.os.Bundle::class.java) { param ->
                reader(runCatchingOrNull {
                    param.thisObject?.callMethodAs<Any?>("getIntent")
                })
            }
            val onNewIntentHooker: Hooker = { param -> reader(param.args[0]) }
            if (activityClass.declaredMethods.any { it.name == "onNewIntent" }) {
                activityClass.hookAfterMethod(
                    "onNewIntent",
                    android.content.Intent::class.java,
                    hooker = onNewIntentHooker
                )
            } else {
                // 9.23 的 VertexActivity 不重写 onNewIntent，挂基类并按类名过滤
                Activity::class.java.hookAfterMethod(
                    "onNewIntent",
                    android.content.Intent::class.java
                ) { param ->
                    if (param.thisObject?.javaClass?.name == activityClass.name) {
                        reader(param.args[0])
                    }
                }
            }
            // 回到前台（例如从视频页/评论页返回）：新代次并清空捕获，丢弃其它页面的数据。
            // VertexActivity 未覆写 onResume（exact 查找会 NoSuchMethodError），改挂基类 Activity.onResume，
            // 只对 VertexActivity 生效；onResume 触发频率极低，性能开销可忽略。
            runCatching {
        Activity::class.java.hookAfterMethod("onResume") { param ->
            val target = param.thisObject as? Activity ?: return@hookAfterMethod
            val targetName = target.javaClass.name
            // 只有详情/动态/番剧等目标页面才开启文本捕获，普通浏览零捕获开销
            // 只有动态/opus 详情页（VertexActivity）需要文本捕获；
            // 视频详情页的标题/简介走 TextView 命中，不需要捕获（也避免捕获弹幕）。
            captureEnabled = targetName.contains("VertexActivity", true)
            targetPageActive = TARGET_PAGE_KEYWORDS.any { targetName.contains(it, true) }
            if (targetName.contains("VertexActivity", true)) {
                DynamicTextCapture.newPageSession(clearIds = false)
            }
        }
                Log.d("PageId: 已安装 Activity.onResume 会话刷新")
            }.onFailure { Log.e("PageId: onResume 钩子失败 $it") }
            Log.d("PageId: 已安装 VertexActivity ID 捕获")
        }.onFailure { Log.e("PageId: 安装失败 $it") }
    }

    /**
     * 安装 Compose 文本捕获：`AnnotatedString` 构造时记录文本。
     *
     * 动态详情等页面的正文/评论没有进入语义树，但渲染时一定经过 AnnotatedString，
     * 长按时可从捕获列表里让用户选择要复制的内容。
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
            Log.d("CopyHook: 已安装 Compose 文本捕获")
            // 注释：评论正文/富文本在 Compose 里通常通过 AnnotatedString.Builder.append 逐段构建，
            // 直接 hook Builder 的 append/build，能拿到正文（原先只 hook 了 AnnotatedString 构造器）。
            runCatching {
                val builderClass = "androidx.compose.ui.text.AnnotatedString\$Builder"
                    .findClassOrNull(mClassLoader)
                if (builderClass != null) {
                    for (method in builderClass.declaredMethods) {
                        if (method.name != "append") continue
                        val params = method.parameterTypes
                        if (params.size != 1) continue
                        if (params[0] != String::class.java &&
                            !CharSequence::class.java.isAssignableFrom(params[0])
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
                    }
                    for (method in builderClass.declaredMethods) {
                        if (method.name != "build" || method.parameterTypes.isNotEmpty()) continue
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
                    Log.d("CopyHook: 已安装 AnnotatedString.Builder 捕获")
                } else {
                    Log.d("CopyHook: AnnotatedString.Builder 未找到")
                }
            }
            
        }.onFailure { Log.e("CopyHook: Compose 文本捕获安装失败 $it") }
    }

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
                candidates.getOrNull(which)?.let { showLongPressCopyDialog(context, it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 语义树命中的文本是否"像内容"（评论/正文），用于长按直接复制、避免误抓整篇正文。 */
    private fun looksLikeContentText(text: String): Boolean {
        if (text.length < 12) return false
        if (Regex("\\d{4}年\\d{1,2}月\\d{1,2}日").containsMatchIn(text)) return false
        val cjk = text.count { it.code in 0x4E00..0x9FFF }
        if (cjk < 6) return false
        if (text.startsWith("@")) return false
        val meta = arrayOf("回复", "评论", "赞和转发", "热门评论", "IP属地", "关注", "点击")
        if (meta.any { text == it || text.endsWith(it) }) return false
        val hasPunct = text.any { it in "，。！？；：、,.!?;:…—" }
        if (!hasPunct && text.length < 20) return false
        return true
    }

    /** 评论候选的宽松过滤：评论可能很短（4 字以上），但不能是日期/元数据。 */
    private fun looksLikeCommentText(text: String): Boolean {
        if (text.length < 4) return false
        if (Regex("^\\d{1,2}月\\d{1,2}日").containsMatchIn(text)) return false
        if (Regex("\\d{4}年").containsMatchIn(text)) return false
        if (text.contains("赞和转发") || text.contains("IP属地")) return false
        if (Regex("^评论\\s*\\d+$").containsMatchIn(text)) return false
        if (Regex("\\d{4}年\\d{1,2}月\\d{1,2}日").containsMatchIn(text)) return false
        val cjk = text.count { it.code in 0x4E00..0x9FFF }
        if (cjk < 2) return false
        if (text.startsWith("@")) return false
        val meta = arrayOf(
            "回复", "评论", "赞和转发", "热门评论", "IP属地", "关注", "点击",
            "展开", "收起", "查看更多"
        )
        if (meta.any { text == it || text.endsWith(it) }) return false
        if (text.all { it.isDigit() || it in " .:/-" }) return false
        return true
    }
    /** 把页面上的 "2026年10月8日 08:36" 解析成本地时区 epoch 秒。 */
    private fun parseEpochSeconds(values: List<String>): Long {
        return runCatchingOrNull {
            val year = values[1].toInt()
            val month = values[2].toInt()
            val day = values[3].toInt()
            val hour = values[4].toInt()
            val minute = values[5].toInt()
            val calendar = java.util.Calendar.getInstance()
            calendar.clear()
            calendar.set(year, month - 1, day, hour, minute, 0)
            calendar.timeInMillis / 1000
        } ?: 0L
    }

    /**
     * 9.23 评论区是 Compose 原生菜单，无法像 9.8 那样挂到「复制」菜单项上；
     * 改在原生「复制」写入剪贴板后捕获文本，弹出同样的自由复制对话框（复制的文本已正确）。
     */
    private fun installClipboardFreeCopyHook() {
        runCatching {
            android.content.ClipboardManager::class.java.hookAfterMethod(
                "setPrimaryClip",
                android.content.ClipData::class.java
            ) { param ->
                if (!sPrefs.getBoolean("copy_comment", false)) return@hookAfterMethod
                val now = SystemClock.uptimeMillis()
                if (lastLongPressUpAt == 0L || now - lastLongPressUpAt > 15000L) {
                    return@hookAfterMethod
                }
                if (lastLongPressPage.isEmpty()) return@hookAfterMethod
                val activity = CurrentActivity.activity ?: return@hookAfterMethod
                val clip = param.args.getOrNull(0) as? android.content.ClipData ?: return@hookAfterMethod
                if (clip.itemCount <= 0) return@hookAfterMethod
                val text = runCatching {
                    clip.getItemAt(0).coerceToText(activity)?.toString()
                }.getOrNull()?.trim().orEmpty()
                if (text.length < 2) return@hookAfterMethod
                // 只消费一次长按，避免后续其它复制重复弹窗
                lastLongPressUpAt = 0L
                lastLongPressPage = ""
                Log.d("CopyHook: 捕获评论原生复制 len=${text.length} preview=${text.take(30).replace("\n", "\\n")}")
                activity.runOnUiThread {
                    runCatching { showLongPressCopyDialog(activity, text) }
                        .onFailure { Log.e("CopyHook: 自由复制弹窗失败 $it") }
                }
            }
            Log.d("CopyHook: 已安装评论原生复制捕获（剪贴板）")
        }.onFailure { Log.e("CopyHook: 评论原生复制捕获安装失败 $it") }
    }

    private fun showLongPressCopyDialog(context: Context, text: CharSequence) {
        // 去重：同一次长按可能同时触发我们的兜底与 App 原生长按，导致连续弹两次
        val content = text.toString()
        if (System.currentTimeMillis() - lastAnyCopyDialogAt < 400L) {
            Log.d("CopyHook: 跳过重复弹窗(400ms 内已有窗口)")
            return
        }
        lastAnyCopyDialogAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        if (content == lastCopyDialogText && now - lastCopyDialogAt < 1500L) {
            Log.d("CopyHook: 跳过重复复制弹窗 len=${content.length}")
            return
        }
        lastCopyDialogText = content
        lastCopyDialogAt = now
        val appDialogTheme = getResId("AppTheme.Dialog.Alert", "style")
        AlertDialog.Builder(context, appDialogTheme).run {
            setTitle("自由复制内容")
            setMessage(text)
            setPositiveButton("分享") { _, _ ->
                context.startActivity(
                    Intent.createChooser(
                        Intent().apply {
                            action = Intent.ACTION_SEND
                            putExtra(Intent.EXTRA_TEXT, text)
                            type = "text/plain"
                        }, "分享评论内容"
                    )
                )
            }
            setNeutralButton("复制全部") { _, _ ->
                val clipboard =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("comment", text))
            }
            setNegativeButton(android.R.string.cancel, null)
            show()
        }.apply {
            findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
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
        // 只在真正新增了监听时记录，避免每次 setter/layout 都刷屏
        if (added > 0) {
            Log.d("CopyHook: $tag 深度长按监听 root=${root.javaClass.name} 新增=$added 遍历=$visited")
        }
    }

    private fun showCopyDialog(context: Context, text: CharSequence, param: MethodHookParam) {
        val appDialogTheme = getResId("AppTheme.Dialog.Alert", "style")
        AlertDialog.Builder(context, appDialogTheme).run {
            setTitle("自由复制内容")
            setMessage(text)
            setPositiveButton("分享") { _, _ ->
                context.startActivity(
                    Intent.createChooser(
                        Intent().apply {
                            action = Intent.ACTION_SEND
                            putExtra(Intent.EXTRA_TEXT, text)
                            type = "text/plain"
                        }, "分享评论内容"
                    )
                )
            }
            setNeutralButton("复制全部") { _, _ ->
                param.invokeOriginalMethod()
            }
            setNegativeButton(android.R.string.cancel, null)
            show()
        }.apply {
            findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
    }

    /** 是否为播放量/点赞数/日期等界面元信息，而非可复制正文。 */
    private fun looksLikeChromeText(text: CharSequence): Boolean {
        val t = text.toString().trim()
        if (t.isEmpty()) return true
        if (t.matches(Regex("^\\d+(\\.\\d+)?[万亿]?\\s*(播放|点赞|投币|收藏|评论|弹幕|分享)?$"))) return true
        if (t.matches(Regex("^(播放|点赞|投币|收藏|评论|弹幕|分享)\\s*\\d+(\\.\\d+)?[万亿]?$"))) return true
        if (t.matches(Regex("^\\d{4}[-/.年]\\d{1,2}.*$"))) return true
        return false
    }

    /** 仅在类自己声明了该方法时才安装精确 hook，避免 9.23 上继承方法导致的 NoSuchMethodError 日志。 */
    private fun Class<*>.hookAfterIfDeclared(
        method: String,
        vararg params: Any?,
        hooker: (MethodHookParam) -> Unit,
    ) {
        if (declaredMethods.none { it.name == method }) return
        hookAfterMethod(method, *params, hooker = hooker)
    }

    private fun Class<*>.hookBeforeIfDeclared(
        method: String,
        vararg params: Any?,
        hooker: (MethodHookParam) -> Unit,
    ) {
        if (declaredMethods.none { it.name == method }) return
        hookBeforeMethod(method, *params, hooker = hooker)
    }
}
