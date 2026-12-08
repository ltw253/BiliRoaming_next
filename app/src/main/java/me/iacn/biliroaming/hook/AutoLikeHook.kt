package me.iacn.biliroaming.hook

import android.view.View
import android.widget.LinearLayout
import de.robv.android.xposed.XC_MethodHook.Unhook
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Method

class AutoLikeHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val likedVideos = HashSet<Long>()
    private val hookedLikeComponents = HashSet<Class<*>>()

    companion object {
        var detail: Pair<Long, Int>? = null

        // 绑定点赞控件时，点击监听是在协程里注册的，可能还没准备好，稍作重试
        private const val LIKE_VIEW_RETRY_COUNT = 5
        private const val LIKE_VIEW_RETRY_DELAY = 100L
    }

    // 点赞控件 id：老版本是 frame_like/like_layout; getId 内部会回退到资源表查找
    private val likeIds by lazy {
        arrayOf(
            "frame_like",
            "like_layout"
        ).mapNotNull { runCatchingOrNull { getId(it) }?.takeIf { id -> id != 0 } }
    }

    override fun startHook() {
        if (!sPrefs.getBoolean("auto_like", false)) return

        Log.d("startHook: AutoLike")

        hookViewReply()
        hookLikeComponent()

        // 番剧分集切换
        instance.viewUniteMossClass?.hookBeforeMethod(
            "arcRefresh",
            "com.bapis.bilibili.app.viewunite.v1.ArcRefreshReq",
            instance.mossResponseHandlerClass
        ) { param ->
            val req = param.args[0]
            val aid = req.callMethodAs("getAid")
                ?: req.callMethodAs<String?>("getBvid")?.let { bv2av(it) }
            if (aid == null || aid <= 0L) {
                return@hookBeforeMethod
            }
            param.args[1] = param.args[1].mossResponseHandlerReplaceProxy { reply ->
                reply ?: return@mossResponseHandlerReplaceProxy null
                val like = reply.callMethod("getReqUser")?.callMethodAs<Int?>("getLike")
                    ?: return@mossResponseHandlerReplaceProxy null
                detail = aid to like
                null
            }
        }

        // 竖屏模式
        instance.storyAbsControllerClass?.hookAfterMethod(
            instance.setMDataMethod(),
            instance.storyDetailClass
        ) { param ->
            if (param.thisObject.callMethod(instance.getMPlayerMethod()) == null) {
                return@hookAfterMethod
            }
            val storyDetail = instance.fastJsonClass?.callStaticMethodAs<String>(
                "toJSONString",
                param.args[0]
            ).toJSONObject()
            val playerArgs = storyDetail.optJSONObject("player_args")
            val aid = playerArgs?.optLong("aid")
            val reqUser = storyDetail.optJSONObject("req_user")
            val like = reqUser?.optBoolean("like")
            if (aid == null || like == null) {
                return@hookAfterMethod
            }
            detail = aid to if (like) 1 else 0

            performLike(param.thisObject as View, clickRoot = false)
        }
    }

    /**
     * 自动点赞只需要知道“当前视频是否已点赞”，这里自行 hook 视频详情返回，
     * 不再依赖主功能开关下才安装的 ProtoBufHook（重复设置同一个 detail 无副作用）。
     */
    private fun hookViewReply() {
        val uniteMossClass = instance.viewUniteMossClass
        val uniteReqClass = instance.viewUniteReqClass
        if (uniteMossClass != null && uniteReqClass != null) {
            uniteMossClass.hookAfterMethod("executeView", uniteReqClass) { param ->
                param.result?.let { updateDetail(it) }
            }
        }
        val viewMossClass = instance.viewMossClass
        val viewReqClass = instance.viewReqClass
        if (viewMossClass != null && viewReqClass != null) {
            viewMossClass.hookAfterMethod(
                if (instance.useNewMossFunc) "executeView" else "view",
                viewReqClass
            ) { param ->
                param.result?.let { updateDetail(it) }
            }
        }
    }

    private fun updateDetail(viewReply: Any) {
        val aid = viewReply.callMethod("getArc")?.callMethodAs<Long>("getAid") ?: return
        val like = viewReply.callMethod("getReqUser")?.callMethodAs<Int>("getLike") ?: return
        if (aid > 0 && like != -1) {
            detail = aid to like
        }
    }

    /**
     * 定位并 hook 点赞组件的绑定方法。
     *
     * 旧版本通过“组件 Map 中存在 Runnable 字段”来识别 LikeComponent，
     * 9.8.0 起点赞组件被重写为 KingPositionComponent$LikeComponent，
     * 该字段变成了自定义 Runnable 实现类（m implements Runnable），
     * 原来的判断条件不再成立，导致自动点赞彻底失效。
     *
     * 这里改为按绑定方法签名识别组件：
     * `void xxx(自身, 点赞图标, 点赞数, Context, LinearLayout)`，
     * 同时优先选择仍然持有 Runnable 字段的组件，以兼容旧版本。
     */
    private fun hookLikeComponent() {
        val kingPositionComponentClass = instance.kingPositionComponentClass
        if (kingPositionComponentClass == null) {
            Log.d("AutoLike: 未找到 KingPositionComponent，自动点赞不可用")
            return
        }

        // 新版：LikeComponent 是 KingPositionComponent 的成员类，可直接按签名找到
        runCatchingOrNull {
            findLikeComponentClass(kingPositionComponentClass.declaredClasses.asSequence())
        }?.let {
            if (hookLikeBindMethod(it)) return
        }

        // 旧版：组件实例创建后，从 componentMap 中查找
        val componentMapField = instance.componentMapField() ?: return
        val unhookSet = arrayOf<Set<Unhook>?>(null)
        unhookSet[0] = kingPositionComponentClass.hookAfterAllConstructors { param ->
            val componentMap =
                param.thisObject.getObjectFieldOrNull(componentMapField) as? Map<*, *>
                    ?: return@hookAfterAllConstructors
            val likeComponentClass = findLikeComponentClass(
                componentMap.keys.asSequence().filterNotNull().map { it.javaClass }
            ) ?: return@hookAfterAllConstructors
            if (hookLikeBindMethod(likeComponentClass)) {
                unhookSet[0]?.forEach { it.unhook() }
            }
        }
    }

    private fun findLikeComponentClass(candidates: Sequence<Class<*>>): Class<*>? {
        val componentClasses = candidates.distinct().filter { it.findLikeBindMethod() != null }
        return componentClasses.firstOrNull { it.hasRunnableField() } ?: componentClasses.firstOrNull()
    }

    private fun hookLikeBindMethod(likeComponentClass: Class<*>): Boolean {
        if (likeComponentClass in hookedLikeComponents) return true
        val bindMethod = likeComponentClass.findLikeBindMethod() ?: return false
        bindMethod.hookAfterMethod { param ->
            (param.args.getOrNull(4) as? View)?.let { performLike(it) }
        }
        hookedLikeComponents.add(likeComponentClass)
        Log.d("AutoLike: hook ${likeComponentClass.name}.${bindMethod.name}")
        return true
    }

    private fun Class<*>.findLikeBindMethod(): Method? = this.runCatchingOrNull {
        declaredMethods.firstOrNull {
            it.returnType == Void.TYPE && it.parameterCount == 5 &&
                    it.parameterTypes[0] == this@findLikeBindMethod &&
                    it.parameterTypes[4] == LinearLayout::class.java
        }
    }

    private fun Class<*>.hasRunnableField(): Boolean = this.runCatchingOrNull {
        declaredFields.any { Runnable::class.java.isAssignableFrom(it.type) }
    } ?: false

    /**
     * @param clickRoot 是否允许直接点击传入的 View（9.8.0+ 传入的就是点赞布局 itself）。
     *                  竖屏模式传 false，避免误点多出来的点击/触摸监听。
     */
    private fun performLike(root: View, clickRoot: Boolean = true, attempt: Int = 0) {
        root.post {
            val likeView = findLikeView(root, clickRoot)
            if (likeView == null) {
                retryLike(root, clickRoot, attempt, "未找到可点击的点赞控件")
                return@post
            }
            val current = detail
            if (current == null) {
                retryLike(root, clickRoot, attempt, "尚未获取到视频点赞状态")
                return@post
            }
            if (likedVideos.contains(current.first) || current.second != 0) return@post
            if (likeView.callOnClick()) {
                likedVideos.add(current.first)
                Log.d("AutoLike: 已自动点赞 ${current.first}")
            } else {
                // 点击监听可能还没注册好，重试
                retryLike(root, clickRoot, attempt, "点赞控件尚未就绪")
            }
        }
    }

    private fun retryLike(root: View, clickRoot: Boolean, attempt: Int, reason: String) {
        if (attempt >= LIKE_VIEW_RETRY_COUNT) {
            Log.d("AutoLike: 放弃本次自动点赞（$reason）")
            return
        }
        root.postDelayed({ performLike(root, clickRoot, attempt + 1) }, LIKE_VIEW_RETRY_DELAY)
    }

    private fun findLikeView(root: View, clickRoot: Boolean): View? {
        val candidates = ArrayList<View>(likeIds.size + 1)
        likeIds.forEach { id ->
            runCatchingOrNull { root.findViewById<View>(id) }?.let { candidates.add(it) }
        }
        if (clickRoot) candidates.add(root)
        // 优先点真正挂有监听、能触发点赞的控件；9.8.0 的点赞监听挂在 likeLayout 上
        candidates.firstOrNull { it.hasOnClickListeners() }?.let { return it }
        // 兼容旧版本：仍然按 id 找到控件后直接点击
        return candidates.firstOrNull()
    }
}
