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
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import me.iacn.biliroaming.utils.*
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.WeakHashMap

/**
 * 长按保存封面。
 *
 * 首页视频 / 首页直播卡片原本就有长按反馈菜单，本功能不再接管任何 View 的
 * OnLongClickListener，而是把「保存封面」作为一项注入到原有反馈菜单数据里：
 *
 * 1. 首页视频（three_point_v == "v5"，Compose 菜单）：
 *    长按 -> Ns0.v.c -> Ns0.v.i 请求负反馈接口 -> Ns0.y.onDataSuccess 拿到
 *    NegativeFeedbackResponse.threePointV5（List<ThreePointV5>）-> Qs0.a.a 映射成
 *    Feedback 列表 -> com.bilibili.pegasus.feedbackdialog.a.b 展示 FeedbackDialogV5。
 *    这里在 Ns0.y.onDataSuccess 执行前，往 threePointV5 最前面插入一个 style=list 的
 *    ThreePointV5 分组（内含单个 type=save_cover 的条目），由原有映射逻辑生成菜单行；
 *    点击时 Ns0.x 会回调 Ns0.v.b，我们在 Ns0.v.b 前按 id + title 识别并保存封面后返回，
 *    其它条目继续走原逻辑。
 *
 * 2. 首页直播（three_point_v2 经典菜单）：
 *    长按 -> Ns0.v.c -> Ns0.v.h -> Ns0.v.a(holder, data, List<ThreePointItem>) 把
 *    ThreePointItem 列表转成 ListWithTitleData / ImageTitleData 菜单项。
 *    参考 PegasusHook 向 three_point_v2 追加「漫游屏蔽」ThreePointItem 的做法，这里在
 *    Ns0.v.a 执行前向传入的列表最前面插入一个 type=feedback（无 reasons）的「保存封面」条目，
 *    原逻辑会把它渲染成普通菜单行（点击回调为 Ns0.q）；在 Ns0.q.invoke 前按 id + title
 *    识别并保存封面后返回，其它条目仍走原逻辑。
 *
 * 3. 关注页（dy_item_archive / dy_item_livercmd）与番剧页（bangumi_item_common_vcard）
 *    卡片没有上述反馈菜单入口：仅在这些 View 原本没有长按监听时才补挂直接保存封面的
 *    长按监听；已有长按监听的 View（包括原有反馈菜单）一律不接管、不覆盖。
 */
class LongPressSaveCoverHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private data class CoverInfo(val url: String?, val title: String?, val coverId: Int)

    /** itemView -> 该卡片当前绑定的封面信息；holder 复用时会被下一次绑定覆盖。 */
    private val coverInfoMap = WeakHashMap<View, CoverInfo>()

    /** 记录由本 hook 自己挂上长按监听的 View，避免把旧监听误判成“原有长按监听”。 */
    private val attachedLongClickViews = WeakHashMap<View, Boolean>()

    private val coverId by lazy { getId(ID_COVER) }
    private val dyVideoCoverId by lazy { getId(ID_DY_VIDEO_COVER) }
    private val dyLiveCoverId by lazy { getId(ID_DY_LIVE_COVER) }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val enabled: Boolean
        get() = sPrefs.getBoolean(PREF_KEY, false)

    override fun startHook() {
        Log.d("startHook: LongPressSaveCover, enabled = $enabled")
        // 首页视频（V5 Compose 反馈菜单）：注入菜单数据 + 拦截注入项的点击。
        runCatching { hookV5FeedbackMenuData() }.onFailure { Log.e(it) }
        runCatching { hookV5FeedbackMenuClick() }.onFailure { Log.e(it) }
        // 首页直播（经典三点反馈菜单）：注入菜单数据 + 拦截注入项的点击。
        runCatching { hookClassicThreePointMenuData() }.onFailure { Log.e(it) }
        runCatching { hookClassicThreePointMenuClick() }.onFailure { Log.e(it) }
        // 关注页 / 番剧页没有上述反馈菜单入口，只在原本没有长按监听时补挂直接保存。
        runCatching { hookFollowingPlayableCard() }.onFailure { Log.e(it) }
        runCatching { hookFollowingLiveCard() }.onFailure { Log.e(it) }
        runCatching { hookBangumiPageCard() }.onFailure { Log.e(it) }
    }

    // ---------------------------------------------------------------- 首页视频（V5 反馈菜单）

    /**
     * 在负反馈接口回调前，往 NegativeFeedbackResponse.threePointV5 最前面插入「保存封面」分组。
     * 原响应为空时不注入，避免只剩本功能一项时触发原逻辑“单菜单项直接执行”的分支。
     */
    private fun hookV5FeedbackMenuData() {
        val callbackClass = "Ns0.y".findClassOrNull(mClassLoader) ?: return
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
        Log.d("LongPressSaveCover: hooked V5 feedback menu data")
    }

    /**
     * V5 菜单条目点击统一走 Ns0.x.invoke -> Ns0.v.b(holder, FeedbackItem, data, ..., fragment, z)。
     * 这里只拦截注入的条目（id + title 双匹配），保存封面后跳过原反馈处理；其它条目原样执行。
     */
    private fun hookV5FeedbackMenuClick() {
        val menuHandler = "Ns0.v".findClassOrNull(mClassLoader) ?: return
        menuHandler.hookBeforeAllMethods("b") { param ->
            if (param.args.size != 6) return@hookBeforeAllMethods
            val item = param.args.getOrNull(1) ?: return@hookBeforeAllMethods
            if (!isSaveCoverV5Item(item)) return@hookBeforeAllMethods
            val holder = param.args.getOrNull(0)
            val data = param.args.getOrNull(2)
            val context = resolveContext(holder, param.args.getOrNull(4))
            if (context != null) {
                saveCoverAsync(
                    context,
                    data?.callMethodOrNull("getCover") as? String,
                    null,
                    data?.callMethodOrNull("getTitle") as? String
                )
            } else {
                Log.toast("封面保存失败", force = true)
            }
            // 注入项永远不走原反馈处理，避免误发不感兴趣/反馈请求。
            param.result = null
        }
        Log.d("LongPressSaveCover: hooked V5 feedback menu click")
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

    // ---------------------------------------------------------------- 首页直播（经典三点菜单）

    /**
     * 参考 PegasusHook 向 three_point_v2 追加「漫游屏蔽」ThreePointItem 的注入方式：
     * 在 Ns0.v.a 把 List<ThreePointItem> 转成底部菜单行之前，往列表最前面插入一个
     * type=feedback、无 reasons 的「保存封面」条目。原逻辑会把它渲染成普通 ImageTitleData 行，
     * 点击回调为 Ns0.q；原列表里的其它条目完全不动。
     */
    private fun hookClassicThreePointMenuData() {
        val menuClass = "Ns0.v".findClassOrNull(mClassLoader) ?: return
        val itemClass = "com.bilibili.app.comm.list.common.data.ThreePointItem"
            .findClassOrNull(mClassLoader) ?: return
        menuClass.hookBeforeMethod(
            "a",
            "com.bilibili.pegasus.holders.b",
            "com.bilibili.pegasus.data.base.BasePegasusData",
            "java.util.List"
        ) { param ->
            if (!enabled) return@hookBeforeMethod
            val original = param.args.getOrNull(2) as? List<*> ?: return@hookBeforeMethod
            // 原菜单为空时不注入，避免凭空弹出只有“保存封面”的菜单。
            if (original.isEmpty()) return@hookBeforeMethod
            if (original.any { isSaveCoverThreePointItem(it) }) return@hookBeforeMethod

            val item = runCatchingOrNull {
                itemClass.getDeclaredConstructor().newInstance().also {
                    it.setLongField("id", SAVE_COVER_THREE_POINT_ID)
                    it.setObjectField("title", MENU_TITLE_SAVE_COVER)
                    it.setObjectField("type", TYPE_FEEDBACK_THREE_POINT)
                }
            } ?: return@hookBeforeMethod
            param.args[2] = ArrayList<Any?>(original.size + 1).apply {
                // 放在最顶上，排在原有菜单项之前。
                add(item)
                original.forEach { add(it) }
            }
            Log.d("LongPressSaveCover: injected save-cover entry into classic three-point menu")
        }
        Log.d("LongPressSaveCover: hooked classic three-point menu data")
    }

    /**
     * 经典菜单中 type=feedback（无 reasons）条目的点击回调是 Ns0.q.invoke()。
     * 只拦截注入的「保存封面」条目（id + title + type），其它条目继续走原逻辑。
     */
    private fun hookClassicThreePointMenuClick() {
        val clickLambda = "Ns0.q".findClassOrNull(mClassLoader) ?: return
        clickLambda.hookBeforeAllMethods("invoke") { param ->
            val self = param.thisObject ?: return@hookBeforeAllMethods
            val item = self.getObjectFieldOrNull("a") ?: return@hookBeforeAllMethods
            if (!isSaveCoverThreePointItem(item)) return@hookBeforeAllMethods
            val data = self.getObjectFieldOrNull("b")
            val holder = self.getObjectFieldOrNull("c")
            val context = resolveContext(holder, null)
            if (context != null) {
                saveCoverAsync(
                    context,
                    data?.callMethodOrNull("getCover") as? String,
                    null,
                    data?.callMethodOrNull("getTitle") as? String
                )
            } else {
                Log.toast("封面保存失败", force = true)
            }
            // 注入项永远不走原反馈处理，避免误发反馈请求。
            param.result = Unit
        }
        Log.d("LongPressSaveCover: hooked classic three-point menu click")
    }

    private fun isSaveCoverThreePointItem(item: Any?): Boolean {
        if (item == null) return false
        val id = item.getLongFieldOrNull("id") ?: return false
        val title = item.getObjectFieldOrNull("title") as? String ?: return false
        val type = item.getObjectFieldOrNull("type") as? String
        return id == SAVE_COVER_THREE_POINT_ID &&
                title == MENU_TITLE_SAVE_COVER &&
                type == TYPE_FEEDBACK_THREE_POINT
    }

    // ---------------------------------------------------------------- 关注页 / 番剧页卡片

    /** 关注页视频 / 番剧动态卡（dy_item_archive）。 */
    private fun hookFollowingPlayableCard() {
        val holder = "com.bilibili.bplus.followinglist.module.item.playable.y"
            .findClassOrNull(mClassLoader) ?: return
        holder.hookAfterAllMethods("w0") { param ->
            val data = param.args.getOrNull(0) ?: return@hookAfterAllMethods
            attachCoverLongClickIfAbsent(
                holder = param.thisObject,
                coverUrl = data.getObjectFieldOrNull("m") as? String,
                title = data.getObjectFieldOrNull("l") as? String,
                coverId = dyVideoCoverId
            )
        }
        Log.d("LongPressSaveCover: hooked following playable card")
    }

    /** 关注页直播卡（dy_item_livercmd）。 */
    private fun hookFollowingLiveCard() {
        val holder = "PS.m".findClassOrNull(mClassLoader) ?: return
        holder.hookAfterAllMethods("q0") { param ->
            val data = param.args.getOrNull(0) ?: return@hookAfterAllMethods
            attachCoverLongClickIfAbsent(
                holder = param.thisObject,
                coverUrl = data.getObjectFieldOrNull("m") as? String,
                title = data.getObjectFieldOrNull("l") as? String,
                coverId = dyLiveCoverId
            )
        }
        Log.d("LongPressSaveCover: hooked following live card")
    }

    /** 番剧页列表卡（bangumi_item_common_vcard）。 */
    private fun hookBangumiPageCard() {
        val adapter = "Sn0.b".findClassOrNull(mClassLoader) ?: return
        val holderClass = "Sn0.f".findClassOrNull(mClassLoader) ?: return
        adapter.hookAfterAllMethods("j0") { param ->
            val holder = param.args.getOrNull(1) ?: return@hookAfterAllMethods
            if (!holderClass.isInstance(holder)) return@hookAfterAllMethods
            val brief = holder.getObjectFieldOrNull("f") ?: return@hookAfterAllMethods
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
        coverInfoMap[itemView] = info

        val attachedByUs = attachedLongClickViews.containsKey(itemView)
        if (!attachedByUs && itemView.hasOnLongClickListeners()) {
            // 保留客户端原有的长按监听，不覆盖。
            coverInfoMap.remove(itemView)
            return
        }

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
        if (preferredId != 0) {
            runCatching { root.findViewById<View>(preferredId) as? ImageView }.getOrNull()?.let { return it }
        }
        for (id in intArrayOf(coverId, dyVideoCoverId, dyLiveCoverId)) {
            if (id == 0) continue
            runCatching { root.findViewById<View>(id) as? ImageView }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun resolveContext(holder: Any?, fragment: Any?): Context? {
        val fromHolder = (holder?.getObjectFieldOrNull("itemView") as? View)?.context
        if (fromHolder != null) return fromHolder
        val fromFragment = fragment?.callMethodOrNull("getContext") as? Context
        if (fromFragment != null) return fromFragment
        return AndroidAppHelper.currentApplication()
    }

    // ---------------------------------------------------------------- save helpers

    private fun saveCoverAsync(context: Context, coverUrl: String?, coverView: ImageView?, title: String?) {
        val appContext = context.applicationContext
        val url = normalizeCoverUrl(coverUrl)
        if (url == null) {
            val bitmap = coverView?.let { drawableToBitmap(it) }
            if (bitmap == null) {
                Log.toast("封面保存失败：未找到可保存的封面", force = true)
                return
            }
            Thread({ saveBitmapAndToast(appContext, bitmap, title) }, THREAD_NAME).start()
            return
        }
        Thread({
            val bitmap = runCatching { downloadBitmap(url) }.getOrNull()
            if (bitmap != null) {
                saveBitmapAndToast(appContext, bitmap, title)
            } else {
                // 下载失败时退回使用 ImageView 里已经加载好的封面
                mainHandler.post {
                    val fallback = coverView?.let { drawableToBitmap(it) }
                    if (fallback == null) {
                        Log.toast("封面保存失败", force = true)
                    } else {
                        Thread({ saveBitmapAndToast(appContext, fallback, title) }, THREAD_NAME).start()
                    }
                }
            }
        }, THREAD_NAME).start()
    }

    private fun saveBitmapAndToast(context: Context, bitmap: Bitmap, title: String?) {
        val error = runCatching { saveBitmapToGallery(context, bitmap, title) }
            .getOrElse {
                Log.e(it)
                "封面保存失败"
            }
        Log.toast(error ?: "已保存到相册", force = true)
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
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_")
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
        }.getOrNull() ?: return "封面保存失败"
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
            "封面保存失败"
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
            if (!dir.exists() && !dir.mkdirs()) return "封面保存失败"
            val file = File(dir, fileName)
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    return "封面保存失败"
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(MIME_JPEG), null)
            null
        } catch (e: Throwable) {
            Log.e(e)
            "封面保存失败"
        }
    }

    companion object {
        private const val PREF_KEY = "long_press_save_cover"
        private const val THREAD_NAME = "BiliRoaming-SaveCover"
        private const val ALBUM_NAME = "BiliRoaming"
        private const val MIME_JPEG = "image/jpeg"

        private const val ID_COVER = "cover"
        private const val ID_DY_VIDEO_COVER = "dy_video_cover"
        private const val ID_DY_LIVE_COVER = "dy_live_img_cover"

        // 注入到原有长按反馈菜单中的「保存封面」条目
        private const val MENU_TITLE_SAVE_COVER = "保存封面"
        // V5（首页视频）Compose 菜单：style=list 对应 ListIconText 行样式，type 映射为 DEFAULT 菜单项
        private const val STYLE_LIST_V5 = "list"
        private const val TYPE_SAVE_COVER_V5 = "save_cover"
        private const val SAVE_COVER_V5_ITEM_ID = 114514200L
        // 经典三点菜单（首页直播）：type=feedback 且无 reasons 会被渲染成普通单行 ImageTitleData
        private const val TYPE_FEEDBACK_THREE_POINT = "feedback"
        private const val SAVE_COVER_THREE_POINT_ID = 114514201L
    }
}
