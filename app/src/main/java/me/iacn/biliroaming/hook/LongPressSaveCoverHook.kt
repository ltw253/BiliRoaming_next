package me.iacn.biliroaming.hook

import android.Manifest
import android.app.AndroidAppHelper
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.iacn.biliroaming.utils.*
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.util.WeakHashMap

/**
 * 长按保存封面（9.23.0）。
 *
 * 1. 首页视频（V5 Compose 反馈菜单）：frt2.a / CardClickProcessor.e 点击「保存封面」时保存封面。
 * 2. 首页直播（V2 经典三点菜单）：frt2.h 构建菜单前向 threePoint 列表最前面插入
 *    type=dislike、无 reasons 的「保存封面」条目（渲染为 ImageTitleData，点击回调 wqt2），
 *    点击时拦截 wqt2.invoke 保存封面并跳过原反馈处理。
 * 3. 首页「直播」标签页 / 分区列表：
 *    - 直播卡片由 viewholders.a 绑定 vag0 -> LiveHomeSmallCard，绑定后记录封面 ImageView；
 *    - 有反馈面板的直播间：LiveHomeFeedBackAdapter 构造后把同款 bili_list_image_title_item 行
 *      插入 z571 弹窗根布局的指示条与 RecyclerView 之间，点击保存封面；
 *    - 没有反馈面板的直播间（feedback 为空或 null）：长按回调执行前直接保存封面并跳过原逻辑。
 * 4. 关注页（dy_item_archive / dy_item_course / dy_item_livercmd）与番剧页
 *    （bangumi_item_common_vcard）卡片没有上述反馈菜单入口：仅在这些 View 原本没有长按
 *    监听时才补挂直接保存封面的长按监听；已有长按监听的 View 一律不接管、不覆盖。
 * 5. 用户页（WebView H5）投稿页：HiloWebView 创建时注入 JS 桥接对象，HiloClient.onPageFinished
 *    后注入事件委托脚本，长按投稿列表中的视频封面时直接回调原生保存封面并提示结果。
 */
class LongPressSaveCoverHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private data class CoverInfo(val url: String?, val title: String?, val coverId: Int)

    /** itemView -> 该卡片当前绑定的封面信息；holder 复用时会被下一次绑定覆盖。 */
    private val coverInfoMap = WeakHashMap<View, CoverInfo>()

    /** 记录由本 hook 自己挂上长按监听的 View，避免把旧监听误判成“原有长按监听”。 */
    private val attachedLongClickViews = WeakHashMap<View, Boolean>()

    /** 首页「直播」标签页 / 分区列表卡片：卡片数据 -> 封面 ImageView，用于下载失败时回退。 */
    private val liveCoverViewMap = WeakHashMap<Any, ImageView>()

    /** 已经注入过保存封面 JS 桥接对象的 WebView。 */
    private val injectedCoverBridgeViews = WeakHashMap<WebView, Boolean>()

    private val coverId by lazy { getId("cover") }
    private val dyVideoCoverId by lazy { getId("dy_video_cover") }
    private val dyLiveCoverId by lazy { getId("dy_live_img_cover") }
    private val ivCoverId by lazy { getId("ivCover") }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val enabled: Boolean
        get() = sPrefs.getBoolean(PREF_KEY, false)

    override fun startHook() {
        Log.d("startHook: LongPressSaveCover, enabled = $enabled")
        // 首页视频（V5 Compose 反馈菜单）：注入菜单数据 + 拦截注入项的点击。
        runCatching { installMenu("frt2", "a", 8, "ert2", "xl90") }.onFailure { Log.e(it) }
        runCatching {
            installMenu("com.bilibili.pegasus.card.base.CardClickProcessor", "e", 5,
                "com.bilibili.pegasus.card.base.CardClickProcessor\$d", "on90\$a")
        }.onFailure { Log.e(it) }
        runCatching { installMenu("Ns0.v", "b", 6, "Ns0.y") }.onFailure { Log.e(it) }
        // 首页直播（V2 经典三点菜单）：注入菜单数据 + 拦截注入项的点击。
        runCatching { hookClassicThreePointMenuData() }.onFailure { Log.e(it) }
        runCatching { hookClassicThreePointMenuClick() }.onFailure { Log.e(it) }
        // 首页「直播」标签页 / 分区列表：记录封面 ImageView、向反馈面板插入「保存封面」行、
        // 没有反馈面板的直播卡片长按直接保存封面。
        runCatching { hookLiveTabCards() }.onFailure { Log.e(it) }
        runCatching { hookLiveTabFeedbackPanel() }.onFailure { Log.e(it) }
        runCatching { hookLiveTabDirectLongClick() }.onFailure { Log.e(it) }
        // 关注页 / 番剧页没有上述反馈菜单入口，只在原本没有长按监听时补挂直接保存。
        runCatching { hookFollowingPlayableCard() }.onFailure { Log.e(it) }
        runCatching { hookFollowingLiveCard() }.onFailure { Log.e(it) }
        runCatching { hookBangumiPageCard() }.onFailure { Log.e(it) }
        // 经典三点菜单里注入的「保存封面」行：统一文字居中。
        runCatching { hookThreePointMenuRowStyle() }.onFailure { Log.e(it) }
        // 用户页（WebView H5）投稿页：长按视频封面直接保存。
        runCatching { hookAuthorSpaceCoverWebView() }.onFailure { Log.e(it) }
    }

    // ---------------------------------------------------------------- 首页视频（V5 反馈菜单）

    private fun installMenu(name: String, method: String, count: Int, vararg callbacks: String) {
        val handler = name.findClassOrNull(mClassLoader) ?: return
        val click = handler.declaredMethods.singleOrNull {
            it.name == method && it.parameterTypes.size == count &&
                it.parameterTypes[1].simpleName == "FeedbackItem" && it.returnType == Void.TYPE
        } ?: return
        click.hookBeforeMethod { param ->
            if (!enabled) return@hookBeforeMethod
            if (!isSaveCoverV5Item(param.args[1])) return@hookBeforeMethod
            param.result = null
            val data = param.args[2]
            val context = resolveContext(param.args[0], param.args[if (count == 5) 3 else 4])
            saveCoverFromMenuData(context, data)
        }
        callbacks.forEach { it.findClassOrNull(mClassLoader)?.let(::installResponse) }
        Log.d("LongPressSaveCover: installed $name")
    }

    private fun installResponse(callbackClass: Class<*>) {
        val responseClass = "com.bilibili.pegasus.feedbackdialog.model.NegativeFeedbackResponse"
            .findClassOrNull(mClassLoader) ?: return
        val groupClass = "com.bilibili.pegasus.feedbackdialog.model.ThreePointV5"
            .findClassOrNull(mClassLoader) ?: return
        val itemClass = "com.bilibili.pegasus.feedbackdialog.model.ThreePointV5Item"
            .findClassOrNull(mClassLoader) ?: return
        val responseCtor = runCatchingOrNull {
            responseClass.getConstructor(List::class.java)
        } ?: return
        val groupCtor = runCatchingOrNull {
            groupClass.getConstructor(String::class.java, String::class.java, List::class.java)
        } ?: return
        val itemCtor = runCatchingOrNull {
            itemClass.getConstructor(
                Long::class.javaPrimitiveType!!,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                String::class.java,
                Boolean::class.javaPrimitiveType!!,
                List::class.java,
                String::class.java
            )
        } ?: return

        callbackClass.hookBeforeAllMethods("onDataSuccess") { param ->
            if (!enabled) return@hookBeforeAllMethods
            val response = param.args.getOrNull(0) ?: return@hookBeforeAllMethods
            if (!responseClass.isInstance(response)) return@hookBeforeAllMethods
            val oldList = response.callMethodOrNull("getThreePointV5") as? List<*>
                ?: return@hookBeforeAllMethods
            if (oldList.isEmpty()) return@hookBeforeAllMethods
            if (oldList.any { groupHasSaveCoverV5Item(it) }) return@hookBeforeAllMethods

            val item = runCatchingOrNull {
                itemCtor.newInstance(
                    SAVE_COVER_V5_ITEM_ID,
                    null,
                    0,
                    0,
                    null,
                    MENU_TITLE_SAVE_COVER,
                    null,
                    TYPE_SAVE_COVER_V5,
                    null,
                    0,
                    null,
                    false,
                    null,
                    null
                )
            } ?: return@hookBeforeAllMethods
            val group = runCatchingOrNull {
                groupCtor.newInstance(STYLE_LIST_V5, null, arrayListOf(item))
            } ?: return@hookBeforeAllMethods
            val newList = ArrayList<Any?>(oldList.size + 1).apply {
                // 放在最顶上，排在原有菜单项之前。
                add(group)
                oldList.forEach { add(it) }
            }
            val newResponse = runCatchingOrNull {
                responseCtor.newInstance(newList)
            } ?: return@hookBeforeAllMethods
            param.args[0] = newResponse
            Log.d("LongPressSaveCover: injected save-cover entry into V5 feedback menu")
        }
    }

    private fun groupHasSaveCoverV5Item(group: Any?): Boolean {
        val items = group?.callMethodOrNull("getItems") as? List<*> ?: return false
        return items.any { item ->
            (item?.callMethodOrNull("getType") as? String) == TYPE_SAVE_COVER_V5 ||
                    (item?.callMethodOrNull("getTitle") as? String) == MENU_TITLE_SAVE_COVER
        }
    }

    private fun isSaveCoverV5Item(item: Any?): Boolean {
        if (item == null) return false
        val id = item.callMethodOrNull("getId") as? Long ?: return false
        val title = item.callMethodOrNull("getTitle") as? String ?: return false
        return id == SAVE_COVER_V5_ITEM_ID && title == MENU_TITLE_SAVE_COVER
    }

    // ---------------------------------------------------------------- 首页直播（V2 经典三点菜单）

    /**
     * 9.23 的经典三点菜单由 frt2.h(g3f, Rect) 根据 BasePegasusData.getThreePoint() 构建：
     * 在构建前向 threePoint 列表最前面插入一个 type=dislike、无 reasons 的「保存封面」条目，
     * 原逻辑会把它渲染成普通 ImageTitleData 行（点击回调为 wqt2）；原列表里的其它条目完全不动。
     */
    private fun hookClassicThreePointMenuData() {
        val menuBuilder = "frt2".findClassOrNull(mClassLoader) ?: return
        val itemClass = "com.bilibili.app.comm.list.common.data.ThreePointItem"
            .findClassOrNull(mClassLoader) ?: return
        menuBuilder.hookBeforeMethod("h", "g3f", "android.graphics.Rect") { param ->
            if (!enabled) return@hookBeforeMethod
            val holder = param.args.getOrNull(0) ?: return@hookBeforeMethod
            val data = holder.callMethodOrNull("getBindData") ?: return@hookBeforeMethod
            val original = data.callMethodOrNull("getThreePoint") as? List<*> ?: return@hookBeforeMethod
            // 原菜单为空时不注入，避免凭空弹出只有「保存封面」的菜单。
            if (original.isEmpty()) return@hookBeforeMethod
            if (original.any { isSaveCoverThreePointItem(it) }) return@hookBeforeMethod

            val item = runCatchingOrNull {
                itemClass.getDeclaredConstructor().newInstance().also {
                    it.setLongField("id", SAVE_COVER_THREE_POINT_ID)
                    it.setObjectField("title", MENU_TITLE_SAVE_COVER)
                    it.setObjectField("type", TYPE_DISLIKE_THREE_POINT)
                }
            } ?: return@hookBeforeMethod
            if (prependThreePointItem(data, original, item)) {
                Log.d("LongPressSaveCover: injected save-cover entry into V2 three-point menu")
            } else {
                Log.e("LongPressSaveCover: failed to inject save-cover entry into V2 three-point menu")
            }
        }
        Log.d("LongPressSaveCover: hooked V2 three-point menu data")
    }

    /**
     * 把注入的 ThreePointItem 放到 threePoint 列表最前面：优先直接修改原列表（Gson 反序列化得到
     * 的通常是 ArrayList），不可修改时再替换数据对象上持有该列表的字段。
     */
    private fun prependThreePointItem(data: Any, original: List<*>, item: Any): Boolean {
        val mutable = original as? MutableList<Any?>
        if (mutable != null) {
            val added = runCatching { mutable.add(0, item) }.isSuccess
            if (added) return true
        }
        val newList = ArrayList<Any?>(original.size + 1).apply {
            add(item)
            original.forEach { add(it) }
        }
        var cur: Class<*>? = data.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!List::class.java.isAssignableFrom(field.type)) continue
                val sameList = runCatching {
                    field.isAccessible = true
                    field.get(data) === original
                }.getOrDefault(false)
                val nameMatches = field.name.contains("threePoint", ignoreCase = true) ||
                        field.name.contains("three_point", ignoreCase = true)
                if (!sameList && !nameMatches) continue
                val replaced = runCatching {
                    field.isAccessible = true
                    field.set(data, newList)
                }.isSuccess
                if (replaced) return true
            }
            cur = cur.superclass
        }
        return false
    }

    /**
     * 经典菜单中 type=dislike 且无 reasons 条目的点击回调是 wqt2.invoke()。
     * 只拦截注入的「保存封面」条目（id + title + type），其它条目继续走原逻辑。
     */
    private fun hookClassicThreePointMenuClick() {
        val clickLambda = "wqt2".findClassOrNull(mClassLoader) ?: return
        clickLambda.hookBeforeAllMethods("invoke") { param ->
            if (!enabled) return@hookBeforeAllMethods
            val self = param.thisObject ?: return@hookBeforeAllMethods
            val item = self.getObjectFieldOrNull("b") ?: return@hookBeforeAllMethods
            if (!isSaveCoverThreePointItem(item)) return@hookBeforeAllMethods
            val data = self.getObjectFieldOrNull("c")
            val holder = self.getObjectFieldOrNull("d")
            saveCoverFromMenuData(resolveContext(holder, null), data)
            // 注入项永远不走原反馈处理，避免误发反馈请求。
            param.result = Unit
        }
        Log.d("LongPressSaveCover: hooked V2 three-point menu click")
    }

    private fun isSaveCoverThreePointItem(item: Any?): Boolean {
        if (item == null) return false
        val id = item.getLongFieldOrNull("id") ?: return false
        val title = item.getObjectFieldOrNull("title") as? String ?: return false
        val type = item.getObjectFieldOrNull("type") as? String
        return id == SAVE_COVER_THREE_POINT_ID &&
                title == MENU_TITLE_SAVE_COVER &&
                type == TYPE_DISLIKE_THREE_POINT
    }

    // ---------------------------------------------------------------- 首页「直播」标签页 / 分区列表

    /**
     * 9.23 首页「直播」标签页与分区列表的直播卡片统一由 viewholders.a 绑定
     * vag0 -> LiveHomeSmallCard：
     * - q0(vag0) 为 onBind 调用路径，p0(vag0) 为内嵌卡片（inline）绑定路径；
     * - 卡片布局 bili_live_home_card_with_feedback 中封面 ImageView 为 ivCover（字段 k）。
     * 绑定后记录封面 ImageView，供下载失败时从 ImageView 回退取图。
     */
    private fun hookLiveTabCards() {
        val homeHolder = "com.bilibili.bililive.biz.livehome.indexfeed.ui.live.home.viewholders.a"
            .findClassOrNull(mClassLoader) ?: return
        listOf("q0", "p0").forEach { methodName ->
            homeHolder.hookAfterAllMethods(methodName) { param ->
                if (!enabled) return@hookAfterAllMethods
                val wrapper = param.args.getOrNull(0) ?: return@hookAfterAllMethods
                rememberLiveCoverView(wrapper, param.thisObject)
            }
        }
        Log.d("LongPressSaveCover: hooked live tab card holder")
    }

    private fun rememberLiveCoverView(wrapper: Any, holder: Any?) {
        val card = wrapper.getObjectFieldOrNull("j") ?: wrapper
        val itemView = holder?.getObjectFieldOrNull("itemView") as? View ?: return
        val coverView = findImageView(itemView, ivCoverId)
            ?: (holder.getObjectFieldOrNull("k") as? ImageView)
            ?: (holder.getObjectFieldOrNull("i") as? ImageView)
        if (coverView != null) {
            liveCoverViewMap[card] = coverView
            liveCoverViewMap[wrapper] = coverView
        }
    }

    /**
     * 直播标签页长按反馈面板：LiveHomeFragment$registerViewHolders$6 / eo41.a 会创建
     * z571（BottomSheetDialog）+ LiveHomeFeedBackAdapter(List<LiveHomeFeedback>, Function3)。
     * 在适配器构造后把「保存封面」行（bili_list_image_title_item）插入到弹窗根布局的
     * 指示条与 RecyclerView 之间，并将标题文字左右居中；点击时保存当前直播间封面。
     */
    private fun hookLiveTabFeedbackPanel() {
        val adapter = "com.bilibili.bililive.biz.livehome.indexfeed.ui.live.home.LiveHomeFeedBackAdapter"
            .findClassOrNull(mClassLoader) ?: return
        adapter.hookAfterAllConstructors { param ->
            if (!enabled) return@hookAfterAllConstructors
            val self = param.thisObject ?: return@hookAfterAllConstructors
            insertLiveTabSaveCoverRow(self)
        }
        Log.d("LongPressSaveCover: hooked live tab feedback panel")
    }

    private fun insertLiveTabSaveCoverRow(adapter: Any) {
        // 9.23 适配器的点击回调字段为 c（Function3）：
        // ax81（首页 / 内嵌卡片）字段 c=vag0、d=z571 弹窗；
        // co41（分区页）字段 c=vag0、f=z571 弹窗。
        val click = adapter.getObjectFieldOrNull("c") ?: return
        val wrapper = findFieldValueByType(click, "vag0")
            ?: click.getObjectFieldOrNull("c")
            ?: return
        val dialog = findFieldValueByType(click, "z571")
            ?: click.getObjectFieldOrNull("d")
            ?: click.getObjectFieldOrNull("f")
            ?: return
        val card = wrapper.getObjectFieldOrNull("j") ?: wrapper

        // z571 弹窗字段 b=dei（b=根布局 TintLinearLayout、c=RecyclerView）；兼容旧版 a 字段。
        val binding = dialog.getObjectFieldOrNull("b") ?: dialog.getObjectFieldOrNull("a") ?: return
        val root = binding.getObjectFieldOrNull("b") as? ViewGroup
            ?: binding.callMethodOrNull("getRoot") as? ViewGroup
            ?: binding.getObjectFieldOrNull("a") as? ViewGroup
            ?: return
        if (root.findViewWithTag<View>(SAVE_COVER_ROW_TAG) != null) return

        val context = dialog.callMethodOrNull("getContext") as? Context ?: root.context
        // 与首页长按直播间反馈面板中的「保存封面」行使用同一布局，保证背景 / 圆角 / 高度 / 边距一致。
        val layoutId = getResId("bili_list_image_title_item", "layout")
        if (layoutId == 0) {
            Log.e("LongPressSaveCover: save cover row layout not found")
            return
        }
        val row = runCatchingOrNull {
            LayoutInflater.from(context).inflate(layoutId, root, false)
        } ?: return
        row.tag = SAVE_COVER_ROW_TAG
        val titleId = getId("title")
        if (titleId != 0) {
            (row.findViewById<View>(titleId) as? TextView)?.let { titleView ->
                titleView.text = MENU_TITLE_SAVE_COVER
                centerRowTitle(titleView)
            }
        }
        val iconId = getId("icon")
        if (iconId != 0) {
            row.findViewById<View>(iconId)?.visibility = View.GONE
        }
        row.setOnClickListener {
            performLiveTabSaveCover(card, dialog)
        }
        val lp = row.layoutParams
            ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val index = if (root.childCount > 1) 1 else root.childCount
        root.addView(row, index, lp)
        Log.d("LongPressSaveCover: inserted save-cover row into live tab feedback panel")
    }

    /**
     * 经典三点菜单（V2 底部弹窗）的「保存封面」行由 mh31 绑定 ImageTitleData（holder qbw0，
     * 绑定对象 q9i：b=根布局、c=图标、d=标题）。绑定后把标题文字改为左右居中。
     */
    private fun hookThreePointMenuRowStyle() {
        val adapter = "mh31".findClassOrNull(mClassLoader) ?: return
        val holderClass = "qbw0".findClassOrNull(mClassLoader) ?: return
        adapter.hookAfterAllMethods("onBindViewHolder") { param ->
            if (!enabled) return@hookAfterAllMethods
            val holder = param.args.getOrNull(0) ?: return@hookAfterAllMethods
            if (!holderClass.isInstance(holder)) return@hookAfterAllMethods
            val binding = holder.getObjectFieldOrNull("b") ?: return@hookAfterAllMethods
            val titleView = binding.getObjectFieldOrNull("d") as? TextView ?: return@hookAfterAllMethods
            if (titleView.text?.toString() != MENU_TITLE_SAVE_COVER) return@hookAfterAllMethods
            centerRowTitle(titleView)
        }
        Log.d("LongPressSaveCover: hooked three-point menu row style")
    }

    /** 让行内标题 TextView 占满剩余宽度并左右居中（图标已隐藏，不会挤压标题）。 */
    private fun centerRowTitle(titleView: TextView) {
        titleView.gravity = Gravity.CENTER
        val lp = titleView.layoutParams ?: LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT
        titleView.layoutParams = lp
    }

    /**
     * 首页「直播」标签页 / 分区列表里没有反馈面板的直播卡片（feedback 为空或 null）：
     * - 首页回调：LiveHomeFragment$registerViewHolders$6.invoke(vag0, View)；
     * - 分区列表回调：LiveVideoListFragment$onCreate$3.invoke(vag0, View)。
     * 原逻辑在 feedback 为空时直接 return（或弹不出面板），这里在回调执行前直接保存封面并跳过原逻辑；
     * feedback 非空的卡片仍走原逻辑弹出反馈面板（面板中已注入「保存封面」行）。
     */
    private fun hookLiveTabDirectLongClick() {
        hookLiveCardLongClick(LIVE_HOME_LONG_CLICK_CLASS)
        hookLiveCardLongClick(LIVE_AREA_LONG_CLICK_CLASS)
    }

    /**
     * 两个长按回调类都是 Kotlin Function2，同时存在 bridge invoke(Object, Object) 与
     * 类型化 invoke(vag0, View)。只处理后者，避免同一次长按被处理两次。
     */
    private fun hookLiveCardLongClick(callbackClass: String) {
        val clazz = callbackClass.findClassOrNull(mClassLoader) ?: return
        clazz.hookBeforeAllMethods("invoke") { param ->
            if ((param.method as? Method)?.parameterTypes?.firstOrNull() == Any::class.java) return@hookBeforeAllMethods
            if (!enabled) return@hookBeforeAllMethods
            val wrapper = param.args.getOrNull(0) ?: return@hookBeforeAllMethods
            val clickedView = param.args.getOrNull(1) as? View ?: return@hookBeforeAllMethods
            val card = wrapper.getObjectFieldOrNull("j") ?: wrapper
            if (hasFeedback(card)) return@hookBeforeAllMethods
            performDirectLiveTabSaveCover(wrapper, card, clickedView)
            param.result = null
        }
        Log.d("LongPressSaveCover: hooked live card long click $callbackClass")
    }

    private fun hasFeedback(card: Any): Boolean {
        val feedback = card.getObjectFieldOrNull("feedback") as? List<*> ?: return false
        return feedback.isNotEmpty()
    }

    private fun performDirectLiveTabSaveCover(wrapper: Any, card: Any, clickedView: View) {
        val coverView = liveCoverViewMap[card]
            ?: liveCoverViewMap[wrapper]
            ?: findCoverViewInHierarchy(clickedView)
        saveCoverAsync(clickedView.context, extractLiveCoverUrl(card), coverView, extractLiveTitle(card))
    }

    private fun findCoverViewInHierarchy(view: View?): ImageView? {
        var cur: View? = view
        while (cur != null) {
            findImageView(cur, ivCoverId)?.let { return it }
            cur = cur.parent as? View
        }
        return null
    }

    private fun findImageView(root: View, id: Int): ImageView? {
        if (id == 0) return null
        return runCatching { root.findViewById<View>(id) as? ImageView }.getOrNull()
    }

    private fun extractLiveCoverUrl(card: Any): String? =
        (card.getObjectFieldOrNull("cover") as? String)
            ?: (card.callMethodOrNull("getCover") as? String)
            ?: (card.callMethodOrNull("getSystemCover") as? String)
            ?: (card.getObjectFieldOrNull("mShowCover") as? String)
            ?: (card.getObjectFieldOrNull("mSystemCover") as? String)

    private fun extractLiveTitle(card: Any): String? =
        (card.getObjectFieldOrNull("title") as? String)
            ?: (card.getObjectFieldOrNull("uname") as? String)
            ?: (card.getObjectFieldOrNull("mTitle") as? String)
            ?: (card.getObjectFieldOrNull("mUname") as? String)

    private fun performLiveTabSaveCover(card: Any, dialog: Any?) {
        val context = dialog?.callMethodOrNull("getContext") as? Context
            ?: AndroidAppHelper.currentApplication()
        val coverUrl = extractLiveCoverUrl(card)
        val title = extractLiveTitle(card)
        if (context != null) {
            saveCoverAsync(context, coverUrl, liveCoverViewMap[card], title)
        } else {
            Log.toast(MSG_SAVE_FAILED, force = true)
        }
        (dialog as? android.app.Dialog)?.let { runCatching { it.dismiss() } }
    }

    /** 按字段类型名在对象（含父类）中查找第一个非空字段值，避免依赖易变的混淆字段名。 */
    private fun findFieldValueByType(target: Any, typeName: String): Any? {
        var cur: Class<*>? = target.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.name != typeName) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull()
                if (value != null) return value
            }
            cur = cur.superclass
        }
        return null
    }

    // ---------------------------------------------------------------- 关注页 / 番剧页卡片

    /**
     * 关注页视频 / 番剧 / 课程等动态卡（dy_item_archive / dy_item_course）：
     * 9.23 各类卡片均继承 trb0，统一复用 trb0 的绑定方法 t0(c6q1, sy70, wub0, List)，
     * 数据字段 n=封面、m=标题；子类对应关系：
     * - e7b0：Archive 视频卡（dy_item_archive）；
     * - wpb0：PGC 番剧卡（dy_item_archive）；
     * - tab0：CollectionCard 合集卡（dy_item_archive）；
     * - gcb0：CourSeason 课程卡（dy_item_course，同样含 dy_video_cover）；
     * - DynamicChargingArchiveHolder：充电动态视频卡（dy_item_archive）；
     * - bkw1：AdditionOpusAdvancedVideo 视频卡。
     * 各卡片布局的封面 ImageView 都是 dy_video_cover；绑定后仅在卡片原本没有长按监听时补挂直接保存。
     */
    private fun hookFollowingPlayableCard() {
        val holderBase = "trb0".findClassOrNull(mClassLoader) ?: return
        holderBase.hookAfterAllMethods("t0") { param ->
            val data = param.args.getOrNull(0) ?: return@hookAfterAllMethods
            attachCoverLongClickIfAbsent(
                holder = param.thisObject,
                coverUrl = data.getObjectFieldOrNull("n") as? String,
                title = data.getObjectFieldOrNull("m") as? String,
                coverId = dyVideoCoverId
            )
        }
        Log.d("LongPressSaveCover: hooked following playable card")
    }

    /**
     * 关注页直播卡（dy_item_livercmd）：
     * 9.23 由 fmb0 承载，绑定方法 p0(ckb0, dkb0, wub0, List)；
     * 数据字段 n=封面、m=UP 主名、L=直播标题（标题优先取 L，回退 m）。
     */
    private fun hookFollowingLiveCard() {
        val holder = "fmb0".findClassOrNull(mClassLoader) ?: return
        holder.hookAfterAllMethods("p0") { param ->
            val data = param.args.getOrNull(0) ?: return@hookAfterAllMethods
            attachCoverLongClickIfAbsent(
                holder = param.thisObject,
                coverUrl = data.getObjectFieldOrNull("n") as? String,
                title = (data.getObjectFieldOrNull("L") as? String)
                    ?: (data.getObjectFieldOrNull("m") as? String),
                coverId = dyLiveCoverId
            )
        }
        Log.d("LongPressSaveCover: hooked following live card")
    }

    /**
     * 番剧页列表卡（bangumi_item_common_vcard）：
     * 9.23 适配器 b1e 的 h0(int, ViewHolder) 绑定，Holder 为 lly（字段 g=BangumiBrief），
     * BangumiBrief 字段 d=封面、a=标题。
     */
    private fun hookBangumiPageCard() {
        val adapter = "b1e".findClassOrNull(mClassLoader) ?: return
        val holderClass = "lly".findClassOrNull(mClassLoader) ?: return
        adapter.hookAfterAllMethods("h0") { param ->
            val holder = param.args.getOrNull(1) ?: return@hookAfterAllMethods
            if (!holderClass.isInstance(holder)) return@hookAfterAllMethods
            val brief = holder.getObjectFieldOrNull("g") ?: return@hookAfterAllMethods
            attachCoverLongClickIfAbsent(
                holder = holder,
                coverUrl = brief.getObjectFieldOrNull("d") as? String,
                title = brief.getObjectFieldOrNull("a") as? String,
                coverId = coverId
            )
        }
        Log.d("LongPressSaveCover: hooked bangumi page card")
    }

    // ---------------------------------------------------------------- attach helpers

    /**
     * 只在 itemView 原本没有长按监听时补挂直接保存封面的长按监听。
     * 若 itemView 已存在长按监听（例如客户端原有的长按反馈菜单），整张卡片都不接管，
     * 避免替换或影响原有长按行为。
     */
    private fun attachCoverLongClickIfAbsent(
        holder: Any?,
        coverUrl: String?,
        title: String?,
        coverId: Int
    ) {
        if (!enabled) return
        val itemView = holder?.getObjectFieldOrNull("itemView") as? View ?: return
        val info = CoverInfo(coverUrl, title, coverId)

        val attachedByUs = attachedLongClickViews.containsKey(itemView)
        if (!attachedByUs && itemView.hasOnLongClickListeners()) {
            // 保留客户端原有的长按监听，不覆盖。
            return
        }
        coverInfoMap[itemView] = info

        val listener = View.OnLongClickListener { v ->
            if (!enabled) {
                false
            } else {
                val root = findMappedRoot(v) ?: itemView
                val cur = coverInfoMap[root] ?: info
                val coverView = findCoverView(root, cur.coverId)
                saveCoverAsync(v.context, cur.url, coverView, cur.title)
                true
            }
        }
        if (!attachedByUs) {
            itemView.setOnLongClickListener(listener)
            attachedLongClickViews[itemView] = true
        }
        attachToClickableChildrenIfAbsent(itemView, listener)
    }

    /**
     * 只给已可点击 / 可长按、且原本没有长按监听的子 View 补挂长按监听；
     * 已有长按监听的子 View 一律不动，避免影响其原有长按功能，也不会吞掉单击。
     */
    private fun attachToClickableChildrenIfAbsent(parent: View, listener: View.OnLongClickListener) {
        val group = parent as? ViewGroup ?: return
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            if ((child.isClickable || child.isLongClickable) &&
                !attachedLongClickViews.containsKey(child) &&
                !child.hasOnLongClickListeners()
            ) {
                child.setOnLongClickListener(listener)
                attachedLongClickViews[child] = true
            }
            attachToClickableChildrenIfAbsent(child, listener)
        }
    }

    private fun findMappedRoot(view: View): View? {
        var cur: View? = view
        while (cur != null) {
            if (coverInfoMap.containsKey(cur)) return cur
            cur = cur.parent as? View
        }
        return null
    }

    private fun findCoverView(root: View, preferredId: Int): ImageView? {
        findImageView(root, preferredId)?.let { return it }
        for (id in intArrayOf(coverId, dyVideoCoverId, dyLiveCoverId)) {
            findImageView(root, id)?.let { return it }
        }
        return null
    }

    // ---------------------------------------------------------------- 用户页（WebView H5）

    /**
     * 用户空间页（LocalAuthorSpaceActivity）使用 HiloWebView 渲染本地 H5：
     * - 9.23 的 HiloWebView 内部持有 android.webkit.WebView（字段 b，9.8 为 a），
     *   WebViewClient 为 HiloClient；
     * - 投稿 tab（ArchiveVideo / ArchiveChargingVideo）的视频卡片由 VideoListCard 渲染，
     *   封面结构为 .video-list-card__cover__content 内的 BImg（div.video-list-card__cover > img）。
     *
     * H5 自身没有处理长按，这里在 HiloWebView 创建时向内部 WebView 注入 JS 桥接对象，
     * 页面加载完成后注入事件委托脚本：长按视频封面时取封面地址和标题回调原生保存，
     * 复用 saveCoverAsync 完成下载、写入相册以及成功 / 失败提示。
     */
    private fun hookAuthorSpaceCoverWebView() {
        val hiloWebViewClass = "com.bilibili.common.hilowebview.view.HiloWebView"
            .findClassOrNull(mClassLoader)
        if (hiloWebViewClass != null) {
            hiloWebViewClass.hookAfterAllConstructors { param ->
                if (!enabled) return@hookAfterAllConstructors
                val self = param.thisObject ?: return@hookAfterAllConstructors
                val webView = findWebViewField(self) ?: return@hookAfterAllConstructors
                ensureCoverJsBridge(webView)
            }
            Log.d("LongPressSaveCover: hooked HiloWebView constructors")
        }
        val clientClass = "com.bilibili.common.hilowebview.client.HiloClient"
            .findClassOrNull(mClassLoader) ?: return
        clientClass.hookAfterAllMethods("onPageFinished") { param ->
            if (!enabled) return@hookAfterAllMethods
            val webView = param.args.getOrNull(0) as? WebView ?: return@hookAfterAllMethods
            val url = param.args.getOrNull(1) as? String ?: return@hookAfterAllMethods
            if (!isAuthorSpaceUrl(url)) return@hookAfterAllMethods
            ensureCoverJsBridge(webView)
            webView.evaluateJavascript(AUTHOR_SPACE_COVER_JS, null)
        }
        Log.d("LongPressSaveCover: hooked author space web view")
    }

    private fun findWebViewField(target: Any): WebView? {
        // 9.23: HiloWebView.b；9.8: HiloWebView.a；其余版本按字段类型兜底扫描。
        (target.getObjectFieldOrNull("b") as? WebView)?.let { return it }
        (target.getObjectFieldOrNull("a") as? WebView)?.let { return it }
        var cur: Class<*>? = target.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!WebView::class.java.isAssignableFrom(field.type)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target) as? WebView
                }.getOrNull()
                if (value != null) return value
            }
            cur = cur.superclass
        }
        return null
    }

    private fun isAuthorSpaceUrl(url: String): Boolean =
        url.contains("hilo.bilibili.com/author_space") || url.contains("/author_space/")

    private fun ensureCoverJsBridge(webView: WebView) {
        if (injectedCoverBridgeViews.containsKey(webView)) return
        val context = webView.context.applicationContext
            ?: AndroidAppHelper.currentApplication() ?: return
        val bridge = object : Any() {
            @Suppress("unused")
            @JavascriptInterface
            fun saveCover(url: String?, title: String?) {
                if (!enabled) return
                saveCoverAsync(context, stripCoverResizeSuffix(url), null, title)
            }
        }
        runCatching {
            webView.addJavascriptInterface(bridge, JS_BRIDGE_SAVE_COVER)
        }.onSuccess {
            injectedCoverBridgeViews[webView] = true
            Log.d("LongPressSaveCover: injected cover js bridge into web view")
        }.onFailure { Log.e(it) }
    }

    /**
     * BImg 会在封面地址末尾拼接图片处理参数（如 @128w_72h_1e_1c_85q.webp），
     * 直接下载只能拿到 128x72 的缩略图；去掉处理后缀以保存原封面图。
     */
    private fun stripCoverResizeSuffix(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return url
        val queryIndex = raw.indexOf('?')
        val base = if (queryIndex >= 0) raw.substring(0, queryIndex) else raw
        val query = if (queryIndex >= 0) raw.substring(queryIndex) else ""
        val at = base.lastIndexOf('@')
        if (at <= base.lastIndexOf('/')) return raw
        return base.substring(0, at) + query
    }

    // ---------------------------------------------------------------- shared helpers

    private fun resolveContext(holder: Any?, fragment: Any?): Context? {
        val fromHolder = (holder?.getObjectFieldOrNull("itemView") as? View)?.context
        if (fromHolder != null) return fromHolder
        val fromFragment = fragment?.callMethodOrNull("getContext") as? Context
        if (fromFragment != null) return fromFragment
        return AndroidAppHelper.currentApplication()
    }

    /** 首页视频 / 首页直播反馈菜单里点击「保存封面」后，从卡片数据取封面与标题保存。 */
    private fun saveCoverFromMenuData(context: Context?, data: Any?) {
        if (context == null) {
            Log.toast(MSG_SAVE_FAILED, force = true)
            return
        }
        saveCoverAsync(
            context,
            (data?.callMethodOrNull("getCover") ?: data?.getObjectFieldOrNull("cover")) as? String,
            null,
            (data?.callMethodOrNull("getTitle") ?: data?.getObjectFieldOrNull("title")) as? String
        )
    }

    // ---------------------------------------------------------------- save helpers

    private fun saveCoverAsync(context: Context, coverUrl: String?, coverView: ImageView?, title: String?) {
        val appContext = context.applicationContext
        val url = normalizeCoverUrl(coverUrl)
        if (url == null) {
            val bitmap = coverView?.let { drawableToBitmap(it) }
            if (bitmap == null) {
                Log.toast("封面保存失败：未找到可保存的封面", force = true)
            } else {
                startSaveTask(appContext, bitmap, title)
            }
            return
        }
        Thread({
            val bitmap = runCatching { downloadBitmap(url) }.getOrNull()
            if (bitmap != null) {
                saveBitmapAndToast(appContext, bitmap, title)
            } else {
                // 下载失败时退回使用 ImageView 里已经加载好的封面
                mainHandler.post { saveFallbackCover(appContext, coverView, title) }
            }
        }, THREAD_NAME).start()
    }

    private fun saveFallbackCover(context: Context, coverView: ImageView?, title: String?) {
        val fallback = coverView?.let { drawableToBitmap(it) }
        if (fallback == null) {
            Log.toast(MSG_SAVE_FAILED, force = true)
        } else {
            startSaveTask(context, fallback, title)
        }
    }

    private fun startSaveTask(context: Context, bitmap: Bitmap, title: String?) {
        Thread({ saveBitmapAndToast(context, bitmap, title) }, THREAD_NAME).start()
    }

    private fun saveBitmapAndToast(context: Context, bitmap: Bitmap, title: String?) {
        val error = runCatching { saveBitmapToGallery(context, bitmap, title) }
            .getOrElse {
                Log.e(it)
                MSG_SAVE_FAILED
            }
        Log.toast(error ?: MSG_SAVE_SUCCESS, force = true)
    }

    private fun normalizeCoverUrl(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty() || raw.startsWith("data:", ignoreCase = true)) return null
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://", ignoreCase = true) -> "https://${raw.substring(7)}"
            else -> raw
        }
    }

    private fun downloadBitmap(url: String): Bitmap? {
        val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) BiliRoaming")
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun drawableToBitmap(imageView: ImageView): Bitmap? {
        val drawable = imageView.drawable ?: return null
        if (drawable is BitmapDrawable) return drawable.bitmap
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
            copy.setBounds(0, 0, width, height)
            copy.draw(canvas)
            bitmap
        }.onFailure { Log.e(it) }.getOrNull()
    }

    /** 返回 null 表示保存成功，否则返回给用户看的失败原因。 */
    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap, title: String?): String? {
        val fileName = buildFileName(title)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveBitmapScoped(context, bitmap, fileName)
        } else {
            saveBitmapLegacy(context, bitmap, fileName)
        }
    }

    private fun buildFileName(title: String?): String {
        val safe = title.orEmpty()
            .replace(INVALID_FILE_NAME_CHARS, "_")
            .trim()
            .trim('.')
            .take(40)
            .ifBlank { "cover" }
        return "bili_${safe}_${System.currentTimeMillis()}.jpg"
    }

    private fun saveBitmapScoped(context: Context, bitmap: Bitmap, fileName: String): String? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return MSG_SAVE_FAILED
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("openOutputStream returned null")
            out.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)) {
                    throw IOException("compress failed")
                }
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            null
        } catch (e: Throwable) {
            Log.e(e)
            runCatching { resolver.delete(uri, null, null) }
            MSG_SAVE_FAILED
        }
    }

    @Suppress("DEPRECATION")
    private fun saveBitmapLegacy(context: Context, bitmap: Bitmap, fileName: String): String? {
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "封面保存失败：未授予存储权限"
        }
        return try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                ALBUM_NAME
            )
            if (!dir.exists() && !dir.mkdirs()) return MSG_SAVE_FAILED
            val file = File(dir, fileName)
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    return MSG_SAVE_FAILED
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(MIME_JPEG), null)
            null
        } catch (e: Throwable) {
            Log.e(e)
            MSG_SAVE_FAILED
        }
    }

    companion object {
        private const val PREF_KEY = "long_press_save_cover"
        private const val THREAD_NAME = "BiliRoaming-SaveCover"
        private const val ALBUM_NAME = "BiliRoaming"
        private const val MIME_JPEG = "image/jpeg"
        private const val MSG_SAVE_FAILED = "封面保存失败"
        private const val MSG_SAVE_SUCCESS = "已保存到相册"
        private val INVALID_FILE_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\r\\n\\t]")

        private const val ID_IV_COVER = "ivCover"

        // 注入到原有长按反馈菜单中的「保存封面」条目
        private const val MENU_TITLE_SAVE_COVER = "保存封面"
        // 首页「直播」标签页反馈面板中插入的「保存封面」行（与首页长按直播间同款行布局）
        private const val SAVE_COVER_ROW_TAG = "biliroaming_save_cover_row"

        // 9.23 直播标签页 / 分区列表的长按回调（普通推荐卡 / 分区列表卡）
        private const val LIVE_HOME_LONG_CLICK_CLASS =
            "com.bilibili.bililive.biz.livehome.indexfeed.ui.live.home.LiveHomeFragment\$registerViewHolders\$6"
        private const val LIVE_AREA_LONG_CLICK_CLASS =
            "com.bilibili.bililive.biz.livehome.indexfeed.ui.live.area.LiveVideoListFragment\$onCreate\$3"

        // V5（首页视频）Compose 菜单：style=list 对应 ListIconText 行样式，type 映射为 DEFAULT 菜单项
        private const val STYLE_LIST_V5 = "list"
        private const val TYPE_SAVE_COVER_V5 = "save_cover"
        private const val SAVE_COVER_V5_ITEM_ID = 114514200L

        // V2 经典三点菜单（首页直播）：type=dislike 且无 reasons 会被渲染成普通单行 ImageTitleData
        private const val TYPE_DISLIKE_THREE_POINT = "dislike"
        private const val SAVE_COVER_THREE_POINT_ID = 114514201L

        // 用户页（WebView H5）投稿页：注入到 HiloWebView 内部 WebView 的 JS 桥接对象名称
        private const val JS_BRIDGE_SAVE_COVER = "biliRoamingSaveCover"

        /**
         * 注入到用户空间页（author_space H5）的事件委托脚本：
         * - 仅处理投稿 tab（.archive-video-wrap / .archive-charging-video-wrap）内视频卡片
         *   （.video-list-card-wrap）的封面区域（.video-list-card__cover__content），
         *   不处理头像、头图、动态图片等其它图片；
         * - 同时监听 contextmenu（WebView 长按图片默认派发）与 touch 长按计时（兜底），
         *   通过时间戳去重，保证一次长按只触发一次保存；
         * - 命中后阻止默认长按菜单，并吞掉松手后紧随的 click，避免误进视频详情页。
         */
        private val AUTHOR_SPACE_COVER_JS = """
            (function () {
              if (window.__biliRoamingSaveCoverHooked) return;
              window.__biliRoamingSaveCoverHooked = true;

              var BRIDGE_NAME = 'biliRoamingSaveCover';
              var LONG_PRESS_MS = 500;
              var MOVE_TOLERANCE = 12;
              var SAVE_DEDUPE_MS = 1000;
              var CLICK_SUPPRESS_MS = 800;
              var lastSaveAt = 0;
              var suppressClickUntil = 0;

              function closest(el, selector) {
                while (el) {
                  if (el.nodeType === 1 && el.matches && el.matches(selector)) return el;
                  el = el.parentNode;
                }
                return null;
              }

              function findCover(target) {
                var cover = closest(target, '.video-list-card__cover__content');
                if (!cover) return null;
                var card = closest(cover, '.video-list-card-wrap');
                if (!card) return null;
                if (!closest(card, '.archive-video-wrap') &&
                    !closest(card, '.archive-charging-video-wrap')) {
                  return null;
                }
                var img = cover.querySelector('.video-list-card__cover img') || cover.querySelector('img');
                if (!img) return null;
                var url = img.currentSrc || img.src || img.getAttribute('data-src') || '';
                if (!url) return null;
                if (url.indexOf('data:') === 0 || url.indexOf('blob:') === 0) return null;
                if (url.indexOf('//') === 0) url = 'https:' + url;
                var titleEl = card.querySelector('.video-list-card__title');
                var title = titleEl ? (titleEl.textContent || '').replace(/\s+/g, ' ').trim() : '';
                return { url: url, title: title };
              }

              function triggerSave(cover) {
                if (!cover || !cover.url) return false;
                var now = Date.now();
                if (now - lastSaveAt < SAVE_DEDUPE_MS) return false;
                lastSaveAt = now;
                try {
                  var bridge = window[BRIDGE_NAME];
                  if (bridge && typeof bridge.saveCover === 'function') {
                    bridge.saveCover(cover.url, cover.title || '');
                    return true;
                  }
                } catch (e) {}
                return false;
              }

              document.addEventListener('contextmenu', function (e) {
                var cover = findCover(e.target);
                if (!cover) return;
                e.preventDefault();
                e.stopPropagation();
                if (triggerSave(cover)) {
                  suppressClickUntil = Date.now() + CLICK_SUPPRESS_MS;
                }
              }, true);

              document.addEventListener('click', function (e) {
                if (Date.now() < suppressClickUntil) {
                  suppressClickUntil = 0;
                  e.preventDefault();
                  e.stopPropagation();
                }
              }, true);

              var pressTimer = null;
              var pressTarget = null;
              var pressX = 0;
              var pressY = 0;
              var pressHandled = false;

              function cancelPress() {
                if (pressTimer !== null) {
                  clearTimeout(pressTimer);
                  pressTimer = null;
                }
                pressTarget = null;
              }

              document.addEventListener('touchstart', function (e) {
                cancelPress();
                pressHandled = false;
                if (!e.touches || e.touches.length !== 1) return;
                var touch = e.touches[0];
                pressTarget = e.target;
                pressX = touch.clientX;
                pressY = touch.clientY;
                pressTimer = setTimeout(function () {
                  pressTimer = null;
                  var cover = findCover(pressTarget);
                  if (cover && triggerSave(cover)) {
                    pressHandled = true;
                    suppressClickUntil = Date.now() + CLICK_SUPPRESS_MS;
                  }
                }, LONG_PRESS_MS);
              }, true);

              document.addEventListener('touchmove', function (e) {
                if (pressTimer === null || !e.touches || !e.touches.length) return;
                var touch = e.touches[0];
                if (Math.abs(touch.clientX - pressX) > MOVE_TOLERANCE ||
                    Math.abs(touch.clientY - pressY) > MOVE_TOLERANCE) {
                  cancelPress();
                }
              }, true);

              document.addEventListener('touchend', function (e) {
                cancelPress();
                if (pressHandled) {
                  pressHandled = false;
                  e.preventDefault();
                  e.stopPropagation();
                }
              }, true);

              document.addEventListener('touchcancel', function () {
                cancelPress();
                pressHandled = false;
              }, true);
            })();
        """.trimIndent()
    }
}
