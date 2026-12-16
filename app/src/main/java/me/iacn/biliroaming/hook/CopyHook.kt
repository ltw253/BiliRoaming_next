package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class CopyHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {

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
         * 9.8.0 的动态/opus 详情页类名不一定包含 "detail"，因此放宽为一组关键字；
         * 私信会话页为 com.bilibili.bplus.im.conversation.ConversationActivity，需包含 "conversation"。
         */
        private val TARGET_PAGE_KEYWORDS = arrayOf(
            "detail", "opus", "dynamic", "followinglist", "intro", "bangumi", "vertex",
            "conversation"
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
        private val BADGE_REGEX = Regex("^[A-Za-z]{2,4}\\.\\s*\\d+$")
        private val REPLY_COUNT_REGEX = Regex("^.*共\\d+条回复$")

        /** 动态评论详情页头部：“评论详情”或“相关回复共N条”。 */
        private val COMMENT_DETAIL_HEADER_REGEX = Regex("^(评论详情|相关回复共\\d+条)$")

        /** 不属于正文的界面标签，长按命中时直接忽略，避免误复制标签或回落到评论区。 */
        private val META_WORDS = setOf(
            "回复", "热门评论", "全部评论", "按热度", "按时间", "展开", "收起",
            "查看更多", "查看对话", "点我发评论", "评论详情", "关注", "已关注",
            "转发", "收藏", "点赞", "投币", "分享", "不喜欢", "发送弹幕", "关闭弹幕",
            "点踩", "更多", "举报", "删除", "翻译", "查看翻译", "保存图片",
            "user level", "translate", "like", "dislike", "more"
        )
    }

    /** 复制弹窗去重（同一内容 1.5s 内只弹一次）。 */
    private var lastCopyDialogText: String? = null
    private var lastCopyDialogAt = 0L

    /** 任意复制弹窗的最后显示时间：同一次长按只允许弹一个窗口。 */
    private var lastAnyCopyDialogAt = 0L

    /** 当前页面路由（blrouter.pureurl），用于区分动态页与评论详情页（bilibili://comment/...）。 */
    @Volatile
    private var pageRoute: String? = null

    /** 评论自由复制弹窗去重。 */
    private var lastCommentCopyDialogText: String? = null
    private var lastCommentCopyDialogAt = 0L

    /** View 版评论菜单弹层（vl.h）弱引用，拦截 COPY 后用于主动关闭菜单。 */
    private var lastCommentMenuLayer: java.lang.ref.WeakReference<Any>? = null
    private var lastCommentMenuLayerAt = 0L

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

    /** 最近一次抬手时的按下信息：部分路径的原生全文复制在抬手后才执行，用它在复制前拦截。 */
    @Volatile
    private var releaseDownAt = 0L

    @Volatile
    private var releaseX = 0f

    @Volatile
    private var releaseY = 0f

    @Volatile
    private var releaseAt = 0L

    @Volatile
    private var releaseActivity: java.lang.ref.WeakReference<Activity>? = null

    /** 已由 J81.a 复制前拦截处理的按下时间戳（对应的一次长按不再重复弹窗）。 */
    @Volatile
    private var handledPressDownAt = 0L

    /** 拦截原生全文复制后，原生“复制成功”toast 的抑制截止时间（仅吞紧随其后的那一次提示）。 */
    @Volatile
    private var suppressCopyToastUntil = 0L

    /** 已经安装过长按监听的 View（弱引用），避免重复安装。 */
    private val deepLongClickViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    override fun startHook() {
        val longPressCopyEnabled = sPrefs.getBoolean("comment_copy_enhance", false)
        val commentCopyEnabled = sPrefs.getBoolean("copy_comment", false)
        // 对话框需要窗口 token，Application Context 会抛 BadTokenException
        CurrentActivity.install()

        if (commentCopyEnabled) {
            // 「评论自由复制」：视频评论（comment3 菜单）+ 动态评论（kntr 菜单）
            // 把菜单“复制”文案替换为“自由复制”，点击后弹自由复制窗口
            installNativeCommentMenuHook()
        }

        if (longPressCopyEnabled) {
            // 「长按自由复制」：私信、视频标题、视频简介、动态文章
            installPageIdCapture()
            installAppCopyCapture()
            installDetailLongPressFallback()
            installVideoDescHooks()
            hookDynamicDescHolders()
        }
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
                // 9.8.0 的简介控件在 setter 触发时尚未挂载，真正的文字控件是之后才添加的子 View，
                // 由 Activity 层长按兜底按坐标统一处理（见 installDetailLongPressFallback）。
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
                        handledPressDownAt = 0L
                        releaseDownAt = 0L
                        releaseAt = 0L
                        releaseActivity = null
                        val metrics = activity.resources.displayMetrics
                        pressSlopPx = LONG_PRESS_SLOP_DP * metrics.density
                        // 与系统长按阈值对齐，确保与 App 原生长按判定一致
                        pressThresholdMs = maxOf(
                            LONG_PRESS_MS,
                            ViewConfiguration.getLongPressTimeout().toLong() + 50L
                        )
                        pressFromGestureZone =
                            event.rawY > metrics.heightPixels - 90f * metrics.density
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
                        if (downAt == handledPressDownAt) return@hookBeforeMethod
                        if (SystemClock.uptimeMillis() - downAt >= pressThresholdMs) {
                            runCatching {
                                finishLongPress(activity, event.rawX, event.rawY, downAt)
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
                        // 记录本次抬手信息，供“抬手后才执行原生全文复制”的路径在复制前拦截
                        releaseDownAt = downAt
                        releaseX = event.rawX
                        releaseY = event.rawY
                        releaseAt = SystemClock.uptimeMillis()
                        releaseActivity = java.lang.ref.WeakReference(activity)
                        if (downAt == handledPressDownAt) {
                            // 已在原生全文复制前拦截并弹出自由复制窗口：吞掉抬手事件，避免原生继续处理
                            param.result = true
                            return@hookBeforeMethod
                        }
                        if (SystemClock.uptimeMillis() - downAt < pressThresholdMs) {
                            return@hookBeforeMethod
                        }
                        if (finishLongPress(activity, event.rawX, event.rawY, downAt)) {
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
        downAt: Long
    ): Boolean {
        val hits = runCatchingOrNull {
            viewsAtPoint(activity.window?.decorView, x, y)
        }.orEmpty()
        // 播放器/视频画面区域长按是"快进"等操作，不触发复制
        if (hits.any { isPlayerSurface(it) }) return false
        return handleLongPress(activity, hits, x, y, downAt)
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
        downAt: Long
    ): Boolean {
        val pageName = activity.javaClass.name
        val isVertex = pageName.contains("VertexActivity", true)

        if (isVertex) {
            // 本次长按已在原生全文复制前拦截并弹出窗口
            if (downAt == handledPressDownAt) return true
            val composeViews = hits.filter { it.javaClass.name.contains("AndroidComposeView", true) }
                .ifEmpty { hits.filter { it.javaClass.name.contains("ComposeView", true) } }
            val composeNodes = composeViews.map { cv -> cv to collectSemanticNodes(cv) }
                .filter { it.second.isNotEmpty() }
            val allNodes = composeNodes.flatMap { it.second }

            // 评论详情页 / 动态评论区长按：完全交由 App 原生底部菜单处理。
            // 菜单里的“复制”由 installNativeCommentMenuHook 替换为“自由复制”，
            // 点击时直接从复制动作读取评论文字，长按阶段不再自行匹配评论。
            val route = pageRoute.orEmpty()
            val isCommentDetailPage = route.startsWith("bilibili://comment/") ||
                allNodes.any { COMMENT_DETAIL_HEADER_REGEX.matches(it.text.trim()) }
            if (isCommentDetailPage) {
                Log.d("CopyHook: 评论详情页长按交由原生菜单处理 y=$y")
                return false
            }
            val commentTopY = findCommentTopY(allNodes)
            if (commentTopY != null && y >= commentTopY) {
                Log.d("CopyHook: 动态评论区长按交由原生菜单处理 y=$y commentTopY=$commentTopY")
                return false
            }

            if (composeNodes.isEmpty()) return false

            // 动态正文区：真实 TextView（若有）优先
            val viewText = findTextAtPoint(activity.window?.decorView, x, y)
            if (!viewText.isNullOrEmpty()) {
                val trimmed = viewText.toString().trim()
                if (isMetaText(trimmed)) return false
                if (trimmed.length >= 5) {
                    showLongPressCopyDialog(activity, viewText)
                    return true
                }
                return false
            }

            // 动态正文区：手指正下方是语义文本节点（作者名、标签等）：精确复制该元素
            findSemanticTextAt(composeNodes, x, y)?.let { text ->
                val trimmed = text.trim()
                if (isMetaText(trimmed)) return false
                if (trimmed.length >= 2) {
                    showLongPressCopyDialog(activity, text)
                    return true
                }
            }

            // 动态正文：未命中 TextView/语义节点时返回 false 交还 App 处理；
            // 若 App 因此触发原生全文复制，会由 J81.a 复制前拦截弹出自由复制窗口。
            return false
        }

        // 视频评论区：长按评论由 App 原生底部菜单处理（菜单里的“复制”已替换为“自由复制”），
        // 这里不再自动弹自由复制窗口，也不吞掉事件，避免与原生菜单重叠。
        if (isCommentAreaHit(hits)) {
            Log.d("CopyHook: 评论区命中评论控件，交由原生菜单处理 y=$y")
            return false
        }

        // 非动态页（视频简介、视频评论等）：真实 TextView 直接取手指下最深处的文本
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

        // 非动态页的 Compose 页面：命中语义文本节点则复制该元素
        val composeViews = hits.filter { it.javaClass.name.contains("AndroidComposeView", true) }
            .ifEmpty { hits.filter { it.javaClass.name.contains("ComposeView", true) } }
        if (composeViews.isEmpty()) return false
        val composeNodes = composeViews.map { cv -> cv to collectSemanticNodes(cv) }
            .filter { it.second.isNotEmpty() }
        if (composeNodes.isEmpty()) return false
        findSemanticTextAt(composeNodes, x, y)?.let { text ->
            val trimmed = text.trim()
            if (isMetaText(trimmed)) return false
            if (trimmed.length >= 2) {
                showLongPressCopyDialog(activity, text)
                return true
            }
        }
        return false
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

    /** 命中的视图链是否属于评论区（评论正文控件/评论容器），用于交还原生评论菜单。 */
    private fun isCommentAreaHit(hits: List<View>): Boolean {
        for (v in hits) {
            val name = v.javaClass.name
            if (name.contains("comment3", ignoreCase = true) ||
                name.contains("comment2", ignoreCase = true)
            ) {
                return true
            }
            val id = v.id
            if (id != View.NO_ID) {
                val idName = runCatchingOrNull {
                    v.resources.getResourceEntryName(id)
                }.orEmpty()
                if (idName.contains("comment", ignoreCase = true)) return true
            }
        }
        return false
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

    // ------------------------------------------------------------------ 文本捕获探针

    /**
     * 动态文章正文长按：在 App 原生“全文复制”写入剪贴板前拦截。
     *
     * 9.8.0 的 opus 详情页长按正文会触发 App 自带的全文复制，最终经 kntr 剪贴板封装
     * `J81/a.a(String)` 写入剪贴板。这里在它执行前拿到文本：
     *  - 若本次复制来自动态文章正文区的长按（VertexActivity、非评论详情页、非评论区），
     *    直接弹出自由复制窗口并跳过原生复制（不写剪贴板、不弹“已复制”），返回 true；
     *  - 其它场景返回 false，不做处理（交还原生复制）。
     */
    private fun installAppCopyCapture() {
        runCatching {
            val cls = "J81.a".findClassOrNull(mClassLoader)
            if (cls == null) {
                Log.d("CopyHook: 未找到原生长按复制实现类 J81.a")
            } else {
                cls.hookBeforeMethod("a", String::class.java) { param ->
                    if (!targetPageActive) return@hookBeforeMethod
                    val text = (param.args.getOrNull(0) as? String)?.trim().orEmpty()
                    if (text.length < 2) return@hookBeforeMethod
                    if (interceptNativeArticleCopy(text)) {
                        // 跳过原生全文复制（不写剪贴板）
                        param.result = null
                    }
                }
                Log.d("CopyHook: 已安装 J81.a 长按复制捕获")
            }
        }.onFailure { Log.e("CopyHook: J81.a 复制捕获安装失败 $it") }

        // 动态正文长按协程在 J81/c.a(String) 之后会紧接着调用 G51.d.a(Toaster, String) 弹原生“复制成功”提示。
        // J81.a.a 被拦截跳过剪贴板写入后，该提示仍会弹出，这里把紧随其后的那一次提示一并吞掉。
        runCatching {
            val helper = "G51.d".findClassOrNull(mClassLoader)
            val toasterCls = "kntr.common.trio.toast.Toaster".findClassOrNull(mClassLoader)
            if (helper == null || toasterCls == null) {
                Log.d("CopyHook: 未找到原生复制提示工具类 G51.d")
            } else {
                helper.hookBeforeMethod("a", toasterCls, String::class.java) { param ->
                    val until = suppressCopyToastUntil
                    if (until <= 0L) return@hookBeforeMethod
                    suppressCopyToastUntil = 0L
                    if (SystemClock.uptimeMillis() > until) return@hookBeforeMethod
                    param.result = null
                    Log.d("CopyHook: 已拦截原生复制成功提示")
                }
                Log.d("CopyHook: 已安装原生复制提示拦截")
            }
        }.onFailure { Log.e("CopyHook: 原生复制提示拦截安装失败 $it") }
    }

    /**
     * 判断本次 `J81.a.a(text)` 是否来自动态文章正文区长按：是则直接弹自由复制窗口并返回 true。
     */
    private fun interceptNativeArticleCopy(text: String): Boolean {
        if (isMetaText(text)) return false
        val now = SystemClock.uptimeMillis()
        val pressing = pressDownAt > 0L
        val downAt = if (pressing) {
            pressDownAt
        } else {
            if (releaseDownAt <= 0L || now - releaseAt > 800L) return false
            releaseDownAt
        }
        val activity = if (pressing) {
            CurrentActivity.activity
        } else {
            releaseActivity?.get()
        } ?: return false
        if (!activity.javaClass.name.contains("VertexActivity", true)) return false
        if (pageRoute.orEmpty().startsWith("bilibili://comment/")) return false
        if (downAt == handledPressDownAt) {
            suppressCopyToastUntil = now + 500L
            return true
        }

        val x = if (pressing) pressDownX else releaseX
        val y = if (pressing) pressDownY else releaseY
        val hits = runCatchingOrNull {
            viewsAtPoint(activity.window?.decorView, x, y)
        }.orEmpty()
        val composeViews = hits.filter { it.javaClass.name.contains("AndroidComposeView", true) }
            .ifEmpty { hits.filter { it.javaClass.name.contains("ComposeView", true) } }
        val allNodes = composeViews.map { cv -> cv to collectSemanticNodes(cv) }
            .filter { it.second.isNotEmpty() }
            .flatMap { it.second }
        if (allNodes.any { COMMENT_DETAIL_HEADER_REGEX.matches(it.text.trim()) }) return false
        val commentTopY = findCommentTopY(allNodes)
        if (commentTopY != null && y >= commentTopY) return false

        handledPressDownAt = downAt
        suppressCopyToastUntil = now + 500L
        Log.d(
            "CopyHook: 在原生全文复制前拦截动态正文 len=${text.length} " +
                "preview=${text.take(40).replace("\n", "\\n")}"
        )
        showLongPressCopyDialog(activity, text)
        return true
    }

    /**
     * 记录 Compose 动态详情页（VertexActivity）的路由。
     * 路由用于区分动态页（bilibili://opus/...）与评论详情页（bilibili://comment/...）：
     * 评论详情页与动态评论区长按直接交给 App 原生菜单处理。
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
                    // 新页面：清空旧页面路由，避免串页
                    pageRoute = null
                    val extras = intent.callMethodAs<Any?>("getExtras")
                    val keys = runCatchingOrNull {
                        extras?.callMethodAs<Set<String>>("keySet")
                    }.orEmpty()
                    for (key in keys) {
                        val lower = key.lowercase()
                        if (key != "blrouter.pureurl" &&
                            !lower.contains("pureurl") && !lower.contains("route")
                        ) continue
                        val value = runCatchingOrNull {
                            extras?.callMethodAs<Any?>("get", key)
                        }?.toString()
                        if (value.isNullOrEmpty()) continue
                        if (key == "blrouter.pureurl" ||
                            value.startsWith("bilibili://") || value.startsWith("brouter://")
                        ) {
                            pageRoute = value.trim()
                        }
                    }
                }.onFailure { Log.e("CopyHook: 读取 Intent 失败 $it") }
            }
        }
        runCatching {
            activityClass.hookAfterMethod("onCreate", android.os.Bundle::class.java) { param ->
                reader(runCatchingOrNull { param.thisObject?.callMethodAs<Any?>("getIntent") })
            }
            Activity::class.java.hookAfterMethod("onResume") { param ->
                val target = param.thisObject as? Activity ?: return@hookAfterMethod
                val targetName = target.javaClass.name
                targetPageActive = TARGET_PAGE_KEYWORDS.any {
                    targetName.contains(it, true)
                }
            }
        }.onFailure { Log.e("CopyHook: 安装失败 $it") }
    }

    /**
     * 评论长按菜单（原生底部工作表）：“复制”文案改为“自由复制”，点击后弹自由复制窗口。
     *
     * 9.8.0 评论区有两套菜单实现需要兼容：
     *  - comment3 旧版（视频评论区）：View 版由适配器 `vl.e` 绑定 `CommentItem$MenuItem`、
     *      `vl.h` 展示，点击经 `holder.U.invoke(Action)`；
     *  - kntr 新版 Compose 评论模块（`kntr.common.comment.*`，动态/图文评论页 VertexActivity 使用）：
     *      菜单行由 `kntr.common.comment.page.ui.O0.c/d` 渲染（参数 1 为已解析的标题字符串），
     *      点击“复制”经 `O0` 里的 `S0` 协程关闭工作表后回调 `kntr.common.comment.page.ui.x0.invoke(String)`，
     *      参数 0 就是该条评论的正文，随后 `x0` 调 `J81.a.a(String)` 写剪贴板并弹 toast。
     *
     * 这里统一处理：
     *  1. 把 COPY 项文案替换为“自由复制”；
     *  2. 拦截复制动作，读取评论正文弹出自由复制弹窗并跳过原生复制与 toast。
     */
    private fun installNativeCommentMenuHook() {
        // 1) comment3 View 版菜单：适配器 vl.e 绑定 COPY 项时替换 TextView 文案
        runCatching {
            val adapterClass = "vl.e".findClassOrNull(mClassLoader)
            if (adapterClass == null) {
                Log.d("CopyHook: 评论长按菜单适配器 vl.e 未找到")
            } else {
                adapterClass.hookAfterAllMethods("onBindViewHolder") { param ->
                    val position = param.args.getOrNull(1) as? Int
                        ?: return@hookAfterAllMethods
                    val holder = param.args.getOrNull(0) ?: return@hookAfterAllMethods
                    val items = param.thisObject?.getObjectFieldOrNull("a") as? List<*>
                        ?: return@hookAfterAllMethods
                    val item = items.getOrNull(position) ?: return@hookAfterAllMethods
                    val action = item.getObjectFieldOrNull("a") as? Enum<*>
                        ?: return@hookAfterAllMethods
                    if (action.name != "COPY") return@hookAfterAllMethods
                    val label = holder.getObjectFieldOrNull("b") as? TextView
                        ?: return@hookAfterAllMethods
                    if (label.text?.toString() != "自由复制") {
                        label.text = "自由复制"
                        label.contentDescription?.toString()?.let { desc ->
                            if (desc.contains("复制")) {
                                label.contentDescription = desc.replace("复制", "自由复制")
                            }
                        }
                        Log.d("CopyHook: 评论长按菜单复制按钮文案已替换为自由复制")
                    }
                }
                Log.d("CopyHook: 已安装评论长按菜单文案替换(View)")
            }
        }.onFailure { Log.e("CopyHook: 评论长按菜单文案替换安装失败 $it") }

        // 记录 View 版评论菜单弹层实例，拦截 COPY 后可主动关闭菜单
        runCatching {
            "vl.h".findClassOrNull(mClassLoader)?.hookAllConstructors(object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    lastCommentMenuLayer = java.lang.ref.WeakReference(param.thisObject)
                    lastCommentMenuLayerAt = SystemClock.uptimeMillis()
                }
            })
        }.onFailure { Log.e("CopyHook: 评论菜单弹层捕获安装失败 $it") }

        // 2) comment3 View 版菜单动作处理 U.invoke(Action)：字段 h 为复制按钮对应的评论正文
        runCatching {
            val handlerClass = "com.bilibili.app.comment3.ui.holder.U"
                .findClassOrNull(mClassLoader)
            if (handlerClass == null) {
                Log.d("CopyHook: 评论长按菜单动作处理类 U 未找到")
            } else {
                handlerClass.hookBeforeAllMethods("invoke") { param ->
                    val action = param.args.getOrNull(0) as? Enum<*>
                        ?: return@hookBeforeAllMethods
                    if (action.name != "COPY") return@hookBeforeAllMethods
                    val handler = param.thisObject ?: return@hookBeforeAllMethods
                    val text = extractCommentCopyText(handler).orEmpty()
                    if (text.isEmpty()) {
                        Log.d("CopyHook: 评论菜单复制动作文字为空，交还原生处理")
                        return@hookBeforeAllMethods
                    }
                    Log.d(
                        "CopyHook: 从评论菜单复制按钮获取评论 len=${text.length} " +
                            "preview=${text.take(40).replace("\n", "\\n")}"
                    )
                    showCommentFreeCopy(text)
                    dismissCommentMenuLayer()
                    param.result = Unit
                }
                Log.d("CopyHook: 已安装评论菜单复制按钮捕获")
            }
        }.onFailure { Log.e("CopyHook: 评论菜单复制按钮捕获安装失败 $it") }

        // 3) kntr 新版 Compose 评论菜单（动态/图文评论页实际使用的实现）：
        //    - `kntr.common.comment.page.ui.O0` 的 `c`/`d` 负责渲染菜单项行，第 2 个参数是
        //      已解析好的标题字符串（`O0$b` 里由 `stringResource(...)` 得到），这里直接把
        //      “复制/Copy”改成“自由复制”，改的是方法实参，渲染结果必然是“自由复制”。
        //    - 点击复制：`O0` 内 `S0` 协程先关闭底部工作表，再回调 `x0.invoke(overlay.h)`，
        //      其中 `overlay.h` 就是当前这条评论的正文；拦截 `x0.invoke` 即可拿到评论文字并
        //      弹出自由复制窗口，同时跳过原生写剪贴板与“已复制”toast。
        runCatching {
            val menuClass = "kntr.common.comment.page.ui.O0".findClassOrNull(mClassLoader)
            if (menuClass == null) {
                Log.d("CopyHook: kntr 评论菜单 O0 未找到")
            } else {
                val titleMethods = menuClass.declaredMethods.filter { m ->
                    (m.name == "c" || m.name == "d") &&
                        m.parameterTypes.size >= 2 &&
                        m.parameterTypes[1] == String::class.java
                }
                titleMethods.forEach { method ->
                    method.hookBeforeMethod { param ->
                        val title = param.args.getOrNull(1) as? String
                            ?: return@hookBeforeMethod
                        if (title != "复制" && title != "Copy") return@hookBeforeMethod
                        param.args[1] = "自由复制"
                        Log.d("CopyHook: kntr 评论菜单复制按钮文案已替换为自由复制")
                    }
                }
                Log.d("CopyHook: 已安装 kntr 评论菜单文案替换 count=${titleMethods.size}")
            }
        }.onFailure { Log.e("CopyHook: kntr 评论菜单文案替换安装失败 $it") }

        runCatching {
            val copyCallbackClass = "kntr.common.comment.page.ui.x0".findClassOrNull(mClassLoader)
            if (copyCallbackClass == null) {
                Log.d("CopyHook: kntr 评论菜单复制回调 x0 未找到")
            } else {
                copyCallbackClass.hookBeforeAllMethods("invoke") { param ->
                    val text = (param.args.getOrNull(0) as? String)?.trim().orEmpty()
                    if (text.isEmpty()) return@hookBeforeAllMethods
                    Log.d(
                        "CopyHook: 从 kntr 评论菜单复制回调获取评论 len=${text.length} " +
                            "preview=${text.take(40).replace("\n", "\\n")}"
                    )
                    showCommentFreeCopy(text)
                    param.result = Unit
                }
                Log.d("CopyHook: 已安装 kntr 评论菜单复制回调捕获")
            }
        }.onFailure { Log.e("CopyHook: kntr 评论菜单复制回调捕获安装失败 $it") }
    }

    /** 从菜单动作处理对象（U）或其绑定的 CommentItem 读取复制文字。 */
    private fun extractCommentCopyText(handler: Any?): String? {
        if (handler == null) return null
        handler.getObjectFieldOrNullAs<String>("h")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        // 兜底：从绑定的 CommentItem 正文读取
        val item = handler.getObjectFieldOrNull("b") ?: return null
        runCatchingOrNull {
            item.callMethodOrNull("f")?.getObjectFieldOrNull("a") as? String
        }?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        runCatchingOrNull {
            item.getObjectFieldOrNull("s") as? String
        }?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }

    /** 弹出评论自由复制窗口（带短暂去重，避免多个 hook 同时触发）。 */
    private fun showCommentFreeCopy(text: String) {
        val value = text.trim()
        if (value.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        if (value == lastCommentCopyDialogText && now - lastCommentCopyDialogAt < 800L) {
            Log.d("CopyHook: 忽略重复评论自由复制弹窗")
            return
        }
        lastCommentCopyDialogText = value
        lastCommentCopyDialogAt = now
        val dialogContext = CurrentActivity.activity ?: currentContext
        runCatching { showFreeCopyDialog(dialogContext, value) }
            .onFailure { Log.e("CopyHook: 评论自由复制弹窗失败 $it") }
    }

    /** 主动关闭最近展示的 View 版评论菜单弹层（vl.h.q() 会分发关闭事件）。 */
    private fun dismissCommentMenuLayer() {
        val now = SystemClock.uptimeMillis()
        if (now - lastCommentMenuLayerAt > 3000L) return
        val layer = lastCommentMenuLayer?.get() ?: return
        runCatchingOrNull { layer.callMethodOrNull("q") }
    }

    // ------------------------------------------------------------------ 弹窗

    private fun showLongPressCopyDialog(context: Context, text: CharSequence) {
        // 去重：同一次长按可能同时触发我们的兜底与 App 原生长按，导致连续弹两次
        val content = text.toString()
        val now = System.currentTimeMillis()
        if (now - lastAnyCopyDialogAt < 400L) {
            Log.d("CopyHook: 跳过重复弹窗(400ms 内已有窗口)")
            return
        }
        if (content == lastCopyDialogText && now - lastCopyDialogAt < 1500L) {
            Log.d("CopyHook: 跳过重复复制弹窗 len=${content.length}")
            return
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
