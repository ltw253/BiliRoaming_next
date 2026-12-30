package me.iacn.biliroaming.hook

import android.view.View
import android.widget.LinearLayout
import me.iacn.biliroaming.utils.*
import java.util.Collections
import java.util.WeakHashMap

class AdBlockHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    /**
     * 暂停广告倒计时浮层：「3秒 / 后将展示广告 / 取消」。
     *
     * 依据 9.8.0 播放器界面快照：它在播放器 `video_container` 里，是个**没有 id 的
     * ComposeView**，父链是
     * `video_container > FrameLayout > FrameLayout > RecyclerView > LinearLayout > ComposeView`。
     *
     * 注意不能只按「video_container 内无 id 的 ComposeView」来认：播放器画面区里还有
     * 其他正常的无 id ComposeView（长按倍速提示、全屏右下角「清晰度调节」、顶栏互动按钮等），
     * 一刀切会把它们一起藏掉。因此这里必须同时校验固定父链结构：
     * 直接父节点是 LinearLayout、祖父节点是 RecyclerView，且祖先链上存在 video_container。
     *
     * 为什么按结构认、不按文案认：
     *  - 里面的「3秒」「后将展示广告」「取消」是 Compose 语义节点，真机上没有对应的
     *    TextView，按文案匹配拿不到（和详情页「视频提及」卡片同一个坑）；
     *  - 该 ComposeView 本身没有 id，只能靠结构定位。
     */
    private val videoContainerId by lazy { runCatching { getId("video_container") }.getOrDefault(0) }

    /** 已经藏掉的倒计时浮层（弱引用），用于拦住后续被重新置 VISIBLE。 */
    private val hiddenBanners: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    override fun startHook() {
        if (!sPrefs.getBoolean("remove_pause_ad", false)) return
        Log.d("startHook: AdBlock")

        // 9.8.0+: 暂停数秒后弹出的广告面板由 AdPanelHelper.showPanel 展示，
        // 跳过该方法即可去掉暂停广告，同时保留暂停页的推荐内容
        "com.bilibili.ship.theseus.united.page.ad.AdPanelHelper".findClassOrNull(mClassLoader)
            ?.hookBeforeMethod("showPanel") { param ->
                Log.d("blocked pause ad panel showPanel")
                param.result = null
            }

        // 面板弹出前的倒计时浮层是独立的一块 ComposeView，showPanel 被跳过它也不会消失
        hookPauseAdCountDown()
    }

    // ------------------------------------------------------------ 倒计时浮层

    /**
     * 两道 hook：
     *  - `View.onAttachedToWindow`：倒计时浮层每次暂停基本是新挂上来的，挂上时祖先链
     *    已经完整，可以顺着父链认 `video_container`；
     *  - `View.setVisibility`：同一份实例被复用时只是切 VISIBLE，按弱引用集合改回 GONE。
     */
    private fun hookPauseAdCountDown() {
        runCatching {
            View::class.java.getDeclaredMethod("onAttachedToWindow")
                .hookAfterMethod { param ->
                    val view = param.thisObject as? View ?: return@hookAfterMethod
                    // 便宜的两道过滤：先看类名，再看有没有 id（浮层恒为无 id）
                    if (!view.javaClass.name.endsWith(COMPOSE_VIEW_SUFFIX)) return@hookAfterMethod
                    if (view.id != View.NO_ID) return@hookAfterMethod
                    hideIfPauseAdCountDown(view)
                }
        }.onFailure { Log.e("AdBlock: onAttachedToWindow hook 安装失败 $it") }

        runCatching {
            View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
                .hookBeforeMethod { param ->
                    if (param.args[0] as? Int != View.VISIBLE) return@hookBeforeMethod
                    if (hiddenBanners.isEmpty()) return@hookBeforeMethod
                    val view = param.thisObject as? View ?: return@hookBeforeMethod
                    if (view in hiddenBanners) param.args[0] = View.GONE
                }
        }.onFailure { Log.e("AdBlock: setVisibility hook 安装失败 $it") }
    }

    private fun hideIfPauseAdCountDown(view: View) {
        if (!isPauseAdCountDown(view)) return
        if (hiddenBanners.add(view)) Log.d("AdBlock: 已隐藏暂停广告倒计时浮层")
        if (view.visibility != View.GONE) view.visibility = View.GONE
        (view.parent as? View)?.requestLayout()
    }

    /**
     * 只匹配暂停广告倒计时浮层的固定结构：
     * `... > RecyclerView > LinearLayout > ComposeView`，且位于 `video_container` 内。
     * 避免误伤长按倍速提示、清晰度调节等正常的 ComposeView。
     */
    private fun isPauseAdCountDown(view: View): Boolean {
        if (videoContainerId == 0) return false
        val parent = view.parent as? LinearLayout ?: return false
        val grandParent = parent.parent as? View ?: return false
        if (!isRecyclerView(grandParent)) return false
        return isInsideVideoContainer(view)
    }

    /** 按类继承链判断是否为 RecyclerView（模块不直接依赖 recyclerview）。 */
    private fun isRecyclerView(view: View): Boolean {
        var clazz: Class<*>? = view.javaClass
        while (clazz != null) {
            if (clazz.name == RECYCLER_VIEW_CLASS) return true
            clazz = clazz.superclass
        }
        return false
    }

    /** 父链上有没有 id 为 `video_container` 的容器（播放器画面区）。 */
    private fun isInsideVideoContainer(view: View): Boolean {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth++ < 24) {
            if (parent.id == videoContainerId) return true
            parent = parent.parent
        }
        return false
    }

    companion object {
        /** 9.8.0 里是 `androidx.compose.ui.platform.ComposeView`，用后缀认兼容子类。 */
        private const val COMPOSE_VIEW_SUFFIX = "ComposeView"

        private const val RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"
    }
}
