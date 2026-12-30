package me.iacn.biliroaming.hook

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import me.iacn.biliroaming.utils.*
import java.util.Collections
import java.util.WeakHashMap

/**
 * 视频页净化：移除视频详情页里这几块和看视频无关的东西。
 *
 * 解包依据（9.8.0 详情页快照 1797220668116.json）：
 *  - 简介页的内容都是 `fl_intro_container` 那一页里 `tv.danmaku.bili:id/recycler`
 *    这个 RecyclerView 的 item，自上而下依次是：
 *    UP主信息行 → 标题 → 播放数据 → 点赞/投币/收藏/分享行 → `root_layout`（歌曲/剧集栏）
 *    → 无 id 的 ComposeView（视频提及）→ 相关推荐 ……
 *
 * 三个目标：
 *  1. 充电按钮：UP主信息行里的 `tv.danmaku.bili:id/charge_container`（ComposeView），
 *     紧挨在 `follow`（已关注）左边；
 *  2. 点赞栏下方的 `root_layout`：`android.view.ViewGroup` 类型的 item，自身内部又嵌了
 *     一个 id 为 `recycler` 的横向列表（「发现《Nocturne No 9》等2首歌曲」「三角洲欢乐剧场」）。
 *     注意列表里单条 item 的 id 也叫 `root_layout`，但它们内部没有再嵌 RecyclerView，
 *     用这一点区分，不会误伤；
 *  3. 「视频提及」卡片：简介页里唯一一个没有 id 的 `ComposeView`（充电按钮、弹幕输入框
 *     的 ComposeView 都带 id），里面是游戏卡片（ivGameIcon / tvGameTitle / 下载按钮）。
 *     注意「唯一」只对普通 UGC 页成立：番剧详情页同属一个详情 Activity、共用简介列表，
 *     播放数据行 / 选集 / PV 预告都是无 id 的 ComposeView（#29 实测 3 个），
 *     只看结构会把它们全误折。所以提及卡片不立即折叠，延迟一拍数同列表的候选数，
 *     恰好 1 个才折；多于 1 个说明不是 UGC 页的提及卡片，全部放行（宁可漏删不误伤）。
 *
 * 实现要点：
 *  - 三个目标都在列表里动态绑定、还会被复用，类名混淆后不可靠，所以统一在
 *    `ViewGroup.addView` 上拦一次：按 id / 结构就地处理，不依赖 adapter 类名；
 *  - 列表 item 只置 GONE 不够：LinearLayoutManager 量高度时不看 visibility，
 *    GONE 的 item 照样占着原来的高度，会留一条空白。所以 item 折叠要把
 *    layoutParams.height 和上下间距一起归零；
 *  - 处理过的 View 记进弱引用集合，并拦一次 `View.setVisibility`：数据回填时 B 站
 *    可能把这些模块重新置回 VISIBLE，拦一下才不会「闪回来」；
 *  - 详情页是复用 Activity，onResume 再整树扫一遍，兜住 hook 安装前就已存在的 item
 *    （例如从后台恢复、从全屏返回半屏）。
 */
class VideoPagePurifyHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val hidden = sPrefs.getBoolean("hidden", false)
    // 三项各自独立，没有总开关：默认值与 VideoPurifySpec 里保持一致
    private val removeCharge = hidden && sPrefs.getBoolean("purify_video_charge", false)
    private val removeBgmBar = hidden && sPrefs.getBoolean("purify_video_bgm_bar", false)
    private val removeMention = hidden && sPrefs.getBoolean("purify_video_mention", false)

    private val handler = Handler(Looper.getMainLooper())

    /** 已处理过的 View（弱引用），用于拦住后续被重新置 VISIBLE 的情况。 */
    private val handled: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 已排队等待唯一性判定的提及卡片候选，避免 addView / sweep 重复排队。 */
    private val pendingMention: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /**
     * 已判定为非 UGC 页的简介列表（候选多于 1 个）。滚动回收后番剧模块可能
     * 暂时只剩 1 个候选在绑定中，不记下来会被二次判定误折；记下后该列表
     * 永久放行，代价是同一列表复用到 UGC 页时提及卡片漏删（可接受）。
     */
    private val mentionExemptLists: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val chargeId by lazy { getId("charge_container") }
    private val rootLayoutId by lazy { getId("root_layout") }
    private val recyclerId by lazy { getId("recycler") }
    private val introContainerId by lazy { getId("fl_intro_container") }

    override fun startHook() {
        if (!removeCharge && !removeBgmBar && !removeMention) {
            Log.d("VideoPurify: 三个开关都没开，跳过（hidden/purify_video_*）")
            return
        }
        Log.d(
            "VideoPurify: 充电=${removeCharge} " +
                    "歌曲剧集栏=${removeBgmBar} 视频提及=${removeMention}"
        )
        hookAddView()
        hookSetVisibility()
        hookVideoDetailActivity()
    }

    // ------------------------------------------------------------ hook 安装

    /**
     * 所有 addView 重载最终都会走到这个三参数版本，挂一处就够。
     * 进 hooker 先做「两个 id + 一个类名」的快速过滤，避免在滚动时做任何树遍历。
     */
    private fun hookAddView() {
        runCatching {
            ViewGroup::class.java.getDeclaredMethod(
                "addView",
                View::class.java,
                Int::class.javaPrimitiveType,
                ViewGroup.LayoutParams::class.java
            ).hookAfterMethod { param ->
                if (param.hasThrowable() || Looper.myLooper() != Looper.getMainLooper()) return@hookAfterMethod
                val child = param.args[0] as? View ?: return@hookAfterMethod
                if (child.id != chargeId && child.id != rootLayoutId &&
                    child.javaClass.name != COMPOSE_VIEW_CLASS
                ) return@hookAfterMethod
                runCatching { applyRules(child) }.onFailure { Log.e(it) }
            }
        }.onFailure { Log.e("VideoPurify: addView hook 安装失败 $it") }
    }

    /** 被清掉的模块如果又被置回 VISIBLE，就地改回 GONE。 */
    private fun hookSetVisibility() {
        runCatching {
            View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
                .hookBeforeMethod { param ->
                    val visibility = param.args[0] as? Int ?: return@hookBeforeMethod
                    if (visibility == View.GONE) return@hookBeforeMethod
                    if (Looper.myLooper() != Looper.getMainLooper() || handled.isEmpty()) return@hookBeforeMethod
                    val view = param.thisObject as? View ?: return@hookBeforeMethod
                    if (view in handled) {
                        param.args[0] = View.GONE
                    }
                }
        }.onFailure { Log.e("VideoPurify: setVisibility hook 安装失败 $it") }
    }

    /**
     * 详情页 onResume 时整树扫一遍。
     * 9.8.0 起详情页是 theseus 的 `UnitedBizDetailsActivity`，旧版本是
     * `VideoDetailsActivity`，两个都尝试挂，挂不上也不影响 addView 那条路。
     */
    private fun hookVideoDetailActivity() {
        val installed = mutableSetOf<java.lang.reflect.Method>()
        VIDEO_DETAIL_ACTIVITIES.forEach { name ->
            val cls = name.findClassOrNull(mClassLoader) ?: return@forEach
            // 9.23 的 Activity 不重写 onResume，直接 exact hook 会 NoSuchMethodError；
            // 优先取类上声明的方法，否则挂 Activity.onResume 并按类名过滤。
            val resume = cls.methods.firstOrNull {
                it.name == "onResume" && it.parameterTypes.isEmpty()
            } ?: Activity::class.java.getDeclaredMethod("onResume")
            if (!installed.add(resume)) return@forEach
            resume.hookAfterMethod { param ->
                val activity = param.thisObject as? Activity ?: return@hookAfterMethod
                if (activity.javaClass.name !in VIDEO_DETAIL_ACTIVITIES) return@hookAfterMethod
                // 首帧之后再扫：此时 adapter 已经把 item 挂上来了
                handler.postDelayed({
                    if (activity.isFinishing || activity.isDestroyed || !activity.hasWindowFocus()) return@postDelayed
                    runCatching {
                        sweep(activity.window?.decorView ?: return@runCatching)
                    }.onFailure { Log.e("VideoPurify: 扫描失败 $it") }
                }, 300L)
            }
        }
        if (installed.isEmpty()) {
            Log.d("VideoPurify: 未找到视频详情页类，仅依赖 addView 拦截")
        }
    }

    // ------------------------------------------------------------ 规则

    private fun applyRules(view: View) {
        if (removeCharge && chargeId != 0 && view.id == chargeId) {
            hideChargeButton(view)
            return
        }
        if (removeBgmBar && isBgmBar(view)) {
            collapseListItem(view, "点赞下方的歌曲/剧集栏")
            return
        }
        if (removeMention && isMentionCandidate(view)) {
            scheduleMentionCheck(view)
        }
    }

    /** 充电按钮：UP主信息行里的 ComposeView（0x7f…/charge_container）。 */
    private fun hideChargeButton(view: View) {
        if (handled.add(view)) Log.d("VideoPurify: 已隐藏充电按钮")
        if (view.visibility != View.GONE) view.visibility = View.GONE
        // 信息行是横排 LinearLayout，GONE 的 child 在测量阶段就会被跳过，
        // 「已关注」自然左移，不用再动 layoutParams。
    }

    /** 点赞栏下面那条 `root_layout`（歌曲 / 剧集推荐）。 */
    private fun isBgmBar(view: View): Boolean {
        if (rootLayoutId == 0 || view.id != rootLayoutId) return false
        if (view !is ViewGroup) return false
        if (!isIntroListItem(view)) return false
        // 这条栏自身嵌着 id 为 recycler 的横向列表；
        // 列表内单条 item（同样是 root_layout）内部不含 RecyclerView，不会被误伤。
        return view.findViewById<View>(recyclerId) != null
    }

    /** 「视频提及」卡片候选：简介列表里没有 id 的 ComposeView（结构条件）。 */
    private fun isMentionCandidate(view: View): Boolean {
        if (view !is ViewGroup) return false
        if (view.javaClass.name != COMPOSE_VIEW_CLASS) return false
        if (view.id != View.NO_ID) return false
        return isIntroListItem(view)
    }

    /**
     * 提及卡片延迟判定：结构条件在番剧页也成立（播放数据 / 选集 / PV 都是
     * 无 id ComposeView，#29），区别只在数量——UGC 页恰好 1 个，番剧页多个。
     * addView 时同批 item 可能还没挂全，立即数会把番剧页第一个模块误折，
     * 所以等一拍（与 onResume 扫描相同的 300ms）再数同列表的候选：
     * 恰好 1 个才折叠，多于 1 个全部放行。代价是 UGC 页若以后再多出一个
     * 无 id ComposeView 模块，提及卡片会漏删——漏删可接受，误伤选集不行。
     */
    private fun scheduleMentionCheck(view: View) {
        val parent = view.parent as? View
        if (view in handled || (parent != null && parent in mentionExemptLists)) return
        if (!pendingMention.add(view)) return
        handler.postDelayed({
            pendingMention.remove(view)
            runCatching {
                if (view in handled || !isMentionCandidate(view)) return@runCatching
                val list = view.parent as? ViewGroup ?: return@runCatching
                if (list in mentionExemptLists) return@runCatching
                var candidates = 0
                for (index in 0 until list.childCount) {
                    if (isMentionCandidate(list.getChildAt(index))) candidates++
                }
                if (candidates == 1) {
                    collapseListItem(view, "视频提及卡片")
                } else {
                    mentionExemptLists.add(list)
                    Log.d("VideoPurify: 简介列表有 $candidates 个无 id ComposeView，非 UGC 提及卡片，放行")
                }
            }.onFailure { Log.e(it) }
        }, MENTION_CHECK_DELAY_MS)
    }

    /**
     * 判断 view 是不是「简介」页那个列表的 item。
     *
     * 简介页的 RecyclerView 和评论区、相关推荐一样都在 ViewPager 的某一页里，
     * 他们的父容器是同一个 ViewGroup 的子页；只有简介那一页带 `fl_intro_container`，
     * 用它当锚点区分，不会把评论区里的同名 id 一起处理掉。
     */
    private fun isIntroListItem(view: View): Boolean {
        val list = view.parent as? ViewGroup ?: return false
        if (!list.javaClass.name.endsWith(RECYCLER_CLASS_SUFFIX)) return false
        val page = list.parent as? ViewGroup ?: return false
        // 资源映射缺失时不能把全站所有无 ID 的 Compose 列表项当作视频提及。
        if (introContainerId == 0 || recyclerId == 0) return false
        return page.findViewById<View>(introContainerId) != null
    }

    // ------------------------------------------------------------ 折叠 / 扫描

    /**
     * 把列表 item 折叠成 0 高度。
     *
     * 只置 GONE 不生效：LinearLayoutManager 量 item 时不看 visibility，
     * 依旧按 layoutParams 的高度量、按量出来的高度布局，空白会留在那里。
     */
    private fun collapseListItem(view: View, label: String) {
        if (handled.add(view)) Log.d("VideoPurify: 已折叠「$label」")
        if (view.visibility != View.GONE) view.visibility = View.GONE

        val params = view.layoutParams
        if (params != null) {
            val margin = params as? ViewGroup.MarginLayoutParams
            val needFix = params.height != 0 ||
                    (margin != null && (margin.topMargin != 0 || margin.bottomMargin != 0))
            if (needFix) {
                params.height = 0
                if (margin != null) {
                    margin.topMargin = 0
                    margin.bottomMargin = 0
                }
                view.layoutParams = params
            }
        }
        if (view.minimumHeight != 0) view.minimumHeight = 0

    }

    private fun sweep(view: View) {
        if (view !is ViewGroup) return
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index)
            runCatching { applyRules(child) }
            sweep(child)
        }
    }

    companion object {
        private const val MENTION_CHECK_DELAY_MS = 300L
        private const val COMPOSE_VIEW_CLASS = "androidx.compose.ui.platform.ComposeView"
        private const val RECYCLER_CLASS_SUFFIX = "RecyclerView"

        private val VIDEO_DETAIL_ACTIVITIES = listOf(
            "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity",
            "com.bilibili.video.videodetail.VideoDetailsActivity"
        )
    }
}
