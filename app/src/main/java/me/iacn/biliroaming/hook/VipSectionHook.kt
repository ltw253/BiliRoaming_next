package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference

/**
 * 移除「我的」页里的大会员模组。
 *
 * 解包依据（9.8.0）：
 *  - 主布局 `bili_layout_main_user_center` 通过 `<include id=0x7f092fa9>` 引入
 *    `bili_layout_mine_vip_module_refactoring`；
 *  - 渲染入口是 `MineVipModuleManager$renderEnums$2.invokeSuspend`；
 *  - 头部 `head_layout` 是 wrap_content 的 ConstraintLayout，自上而下依次是
 *    `mine_top_view` → `mine_user_info_layout` → `amount_layout`（关注/粉丝/获赞）
 *    → 大会员模组；装扮背景 `main_top_layout` 的底部也约束在这个模组底部；
 *  - include 引入的根节点是 wrap_content 的 FrameLayout，里面是 `shadow`（74dp 阴影底）
 *    和 `container`（54dp 横幅内容），所以模组固定占 74dp。跳过 `renderEnums` 只是停掉
 *    渲染，这层 74dp 的空壳还在，列表就被原样顶下去 74dp —— 也就是那块「空缺」。
 *
 * 两种模式（由设置页开关决定）：
 *  - 关闭「整体上提」（默认）：保留 include 占位（头部装扮区不塌陷），只把横幅子 View
 *    置 INVISIBLE，再用一层和页面背景同色的渐变把这块空缺遮住；
 *  - 开启「整体上提」：把模组折叠成 0 高度（子 View 全 GONE + 容器高度/最小高度/间距归零），
 *    `head_layout` 是 wrap_content 会随之减少 74dp，装扮背景跟着收，下面的
 *    `refresh_layout` / `mine_recycle`（我的服务列表）自然上移填补空位。
 *
 * 视觉处理（遮盖模式）：
 *  - 保留 include 占位（头部装扮区不塌陷），隐藏横幅子 View；
 *  - 遮盖色**从页面实际背景取样**（沿父链查找 ColorDrawable → decor → 主题），
 *    避免与下方内容色不一致；
 *  - 覆盖层为「透明 → 中间半透明 → 纯色」的加强渐变，铺满整块区域、不做圆角；
 *  - 监听 onConfigurationChanged，深浅色切换立即刷新颜色。
 *
 * 两种模式共同点：都递归摘掉「跳转大会员页」的点击/长按/触摸监听，避免点到隐形区域
 * 被带去大会员页。
 */
class VipSectionHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var coverRootRef: WeakReference<View>? = null

    /** 把下面的「我的服务」列表整体上提（折叠模组）；关闭时沿用遮盖方案。 */
    private val pullUpMode: Boolean
        get() = sPrefs.getBoolean("vip_section_pull_up", false)

    override fun startHook() {
        if (!sPrefs.getBoolean("hidden", false)
            || !sPrefs.getBoolean("remove_vip_section", false)
        ) {
            Log.d("VipSection: 开关未开启，跳过（hidden/remove_vip_section）")
            return
        }

        // 1) 跳过大会员模块渲染
        val renderStateClass =
            "tv.danmaku.bili.ui.main2.mine.modularvip.MineVipModuleManager\$renderEnums\$2"
                .findClassOrNull(mClassLoader)
        val renderHook = renderStateClass?.declaredMethods
            ?.firstOrNull { it.name == "invokeSuspend" }
        if (renderHook != null) {
            renderHook.hookBeforeMethod { param -> param.result = Unit }
            Log.d("VipSection: 已跳过大会员模块渲染")
        } else {
            Log.d("VipSection: 未找到 renderEnums 渲染入口")
        }

        // 9.23 的 MineVipModuleManager 构造参数是专用 ViewBinding，直接取根节点可避开跨版本资源编号变化。
        val manager = "tv.danmaku.bili.ui.main2.mine.modularvip.MineVipModuleManager"
            .findClassOrNull(mClassLoader)
        val hasBinding = manager?.declaredConstructors?.any { it.parameterTypes.firstOrNull()?.name == "f9i" } == true
        if (hasBinding && manager != null) {
            manager.hookAfterAllConstructors { param ->
                val root = param.args.firstOrNull()?.callMethodOrNull("getRoot") as? View
                    ?: return@hookAfterAllConstructors
                root.post { applyVipTreatment(root, root) }
            }
        } else {
            val fragmentClass = instance.homeUserCenterClass
                ?: "tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment"
                    .findClassOrNull(mClassLoader)
            if (fragmentClass == null) {
                Log.d("VipSection: 未找到「我的」页 Fragment")
                return
            }

            Log.d("VipSection: 模式 = ${if (pullUpMode) "整体上提" else "遮盖占位"}")

            // 2) 页面创建 / 恢复时处理模组
            fragmentClass.hookAfterMethod(
                "onViewCreated",
                View::class.java,
                Bundle::class.java
            ) { param ->
                val view = param.args[0] as? View ?: return@hookAfterMethod
                runCatching { applyVipTreatment(view) }
                    .onFailure { Log.e("VipSection: 处理失败 $it") }
                // 首帧布局完成（子 View 都量过）后再来一次，改布局参数才不会被打回去
                view.post {
                    runCatching { applyVipTreatment(view) }
                        .onFailure { Log.e("VipSection: 处理失败(post) $it") }
                }
            }
            fragmentClass.hookAfterMethod("onResume") { param ->
                val view = param.thisObject?.callMethodAs<View?>("getView")
                    ?: return@hookAfterMethod
                view.post {
                    runCatching { applyVipTreatment(view) }
                        .onFailure { Log.e("VipSection: 恢复时处理失败 $it") }
                }
            }

        }
        // 3) 深浅色切换立即生效
        Activity::class.java.hookAfterMethod(
            "onConfigurationChanged",
            Configuration::class.java
        ) { _ ->
            val root = coverRootRef?.get() ?: return@hookAfterMethod
            if (!root.isAttachedToWindow) return@hookAfterMethod
            root.post {
                runCatching { applyVipTreatment(root, if (hasBinding) root else null) }
                    .onFailure { Log.e("VipSection: 主题切换重新处理失败 $it") }
                Log.d("VipSection: 主题切换后已刷新")
            }
        }
    }

    /** 两种模式共用的入口：摘点击，再按开关决定折叠还是遮盖。 */
    private fun applyVipTreatment(root: View, bound: View? = null) {
        val vipContainer = bound ?: root.findViewById<View>(ID_VIP_INCLUDE) ?: run {
            Log.d("VipSection: 未找到大会员模块容器")
            return
        }
        coverRootRef = WeakReference(root)

        // 先摘掉「跳转大会员页」的监听：折叠/遮盖生效前的一瞬间也点不到
        disableVipClicks(vipContainer)

        if (pullUpMode) collapseVipModule(vipContainer) else applyVipCover(root, vipContainer)
    }

    // ------------------------------------------------------------ 遮盖（保持原样）

    private fun applyVipCover(root: View, vipContainer: View) {
        (vipContainer as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child.visibility != View.INVISIBLE) child.visibility = View.INVISIBLE
            }
        }

        val resources = vipContainer.resources

        val isNight =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
        val backgroundColor = resolveBackgroundColor(root, isNight)

        // 回到 dev12 的简单形式：整块区域一层渐变覆盖（纯矩形，不做圆角）。
        // 用「平滑曲线 + 多色标 + 抖动」的自绘 Drawable，避免三色标线性渐变
        // 在暗色纯色背景上出现的可见色带。
        vipContainer.background = SmoothFadeDrawable(backgroundColor)
        Log.d(
            "VipSection: 已应用平滑渐变遮盖 night=$isNight " +
                    "color=#${Integer.toHexString(backgroundColor)}"
        )
    }

    /**
     * 透明 → 纯色的平滑渐变。
     *
     * 采用 smoothstep 曲线生成 48 个色标（透明 → 中间半透明 → 纯色），并开启 dither，
     * 消除线性 alpha 渐变在暗色背景上的色带（banding）；覆盖层铺满整个容器，不加圆角。
     */
    private class SmoothFadeDrawable(private val targetColor: Int) : Drawable() {
        private val paint = Paint().apply { isDither = true }

        override fun onBoundsChange(bounds: Rect) {
            val stopCount = 48
            val colors = IntArray(stopCount)
            val positions = FloatArray(stopCount)
            for (index in 0 until stopCount) {
                val t = index.toFloat() / (stopCount - 1)
                val eased = t * t * (3f - 2f * t)
                val alpha = (255 * eased).toInt().coerceIn(0, 255)
                colors[index] = (targetColor and 0x00FFFFFF) or (alpha shl 24)
                positions[index] = t
            }
            paint.shader = LinearGradient(
                bounds.left.toFloat(),
                bounds.top.toFloat(),
                bounds.left.toFloat(),
                bounds.bottom.toFloat(),
                colors,
                positions,
                Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            canvas.drawRect(bounds, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** 沿视图父链取样页面实际背景色，取不到时退回主题色。 */
    private fun resolveBackgroundColor(root: View, isNight: Boolean): Int {
        var current: View? = root
        var depth = 0
        while (current != null && depth < 8) {
            colorOf(current.background)?.let { return it }
            current = current.parent as? View
            depth++
        }
        val activity = root.context as? Activity
        colorOf(activity?.window?.decorView?.background)?.let { return it }
        runCatchingOrNull {
            val typedValue = android.util.TypedValue()
            if (activity?.theme?.resolveAttribute(
                    android.R.attr.colorBackground, typedValue, true
                ) == true
            ) {
                typedValue.data
            } else {
                null
            }
        }?.let { return it }
        return if (isNight) 0xFF121212.toInt() else Color.WHITE
    }

    private fun colorOf(drawable: Drawable?): Int? =
        runCatchingOrNull { (drawable as? ColorDrawable)?.color }

    // ------------------------------------------------------------ 整体上提

    /** 把大会员模组折叠成 0 高度，让下面的我的服务列表上移。 */
    private fun collapseVipModule(container: View) {
        // 内部内容全部 GONE：74dp 阴影底和横幅都不再绘制、不再参与测量，
        // 这样即便页面事后把 layout_height 改回 wrap_content，量出来也是 0。
        (container as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child.visibility != View.GONE) child.visibility = View.GONE
            }
        }

        // 容器高度归零：head_layout 是 wrap_content，随之减少 74dp，列表上移。
        // 容器只压高度、保持 VISIBLE：`amount_layout` 的 bottom 约束在模组 top 上，
        // 模组又约束在 `amount_layout` 的 bottom 上，两者互为锚点；若把容器置 GONE，
        // ConstraintLayout 解析这段互约束时有可能把关注/粉丝栏一起挪位。
        var changed = false
        val params = container.layoutParams
        if (params != null && params.height != 0) {
            params.height = 0
            if (params is ViewGroup.MarginLayoutParams) {
                params.topMargin = 0
                params.bottomMargin = 0
            }
            container.layoutParams = params
            changed = true
        }
        if (container.minimumHeight != 0) {
            container.minimumHeight = 0
            changed = true
        }

        if (changed) {
            container.requestLayout()
            (container.parent as? View)?.requestLayout()
            Log.d("VipSection: 已把大会员模组折叠为 0 高度，下面的列表随之上移")
        }
    }

    /**
     * 递归移除点击/长按/触摸监听并关闭可点击状态。
     *
     * 大会员模组把「跳转大会员页」的监听挂在容器或子 View 上，
     * 折叠/遮盖前后的瞬态里还会被点到，所以顺手清掉。
     */
    private fun disableVipClicks(view: View) {
        view.setOnClickListener(null)
        view.setOnLongClickListener(null)
        view.setOnTouchListener(null)
        view.isClickable = false
        view.isLongClickable = false
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                disableVipClicks(view.getChildAt(index))
            }
        }
    }

    companion object {
        /** 从 9.8.0 布局 bili_layout_main_user_center 解包确认的 include id。 */
        private const val ID_VIP_INCLUDE = 0x7f092fa9
    }
}
