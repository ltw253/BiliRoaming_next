package me.iacn.biliroaming.hook

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

/**
 * 移除「我的」页里的大会员模组，并把下面的内容（我的服务列表）整体提上来。
 *
 * 解包依据（bilibili_9.8.0.apk）：
 *  - `bili_layout_main_user_center` 的头部 `head_layout` 是 wrap_content 的
 *    ConstraintLayout，自上而下依次是：
 *    `mine_top_view`（44dp 顶栏）→ `mine_user_info_layout`（头像/昵称，min 100dp）
 *    → `amount_layout`（46dp，关注/粉丝/获赞）→ `<include id=mine_vip_layout_refactoring>`
 *    （大会员模组，紧跟在关注/粉丝栏下面）；装扮背景 `main_top_layout` 的底部也
 *    约束在这个大会员模组的底部；
 *  - include 引入的 `bili_layout_mine_vip_module_refactoring` 根节点是 wrap_content
 *    的 FrameLayout，里面是 `shadow`（74dp 阴影底）和 `container`（54dp 横幅内容），
 *    所以模组固定占 74dp；跳过 `MineVipModuleManager$renderEnums$2` 只是停掉了渲染，
 *    这层 74dp 的空壳还在，列表就被原样顶下去 74dp —— 也就是那块「空缺」；
 *  - 因此只要把模组折叠成 0 高度：`head_layout` 是 wrap_content 会随之外 74dp，
 *    装扮背景跟着收，下面的 `refresh_layout` / `mine_recycle` 自然上移。
 *
 * 做法：
 *  - 跳过 renderEnums，避免主题/渲染逻辑再往模组里塞内容；
 *  - 模组内所有子 View 置 GONE：横幅和 74dp 阴影底都不再绘制、不再参与测量，
 *    这样即便页面事后把 layout_height 改回 wrap_content，量出来也是 0；
 *  - 再把 include 容器的高度 / 最小高度 / 上下间距归零作为双保险；
 *  - 容器只压高度、保持 VISIBLE：`amount_layout` 的 bottom 约束在模组 top 上，
 *    模组又约束在 `amount_layout` 的 bottom 上，两者互为锚点；若把容器置 GONE，
 *    ConstraintLayout 解析这段互约束时有可能把关注/粉丝栏一起挪位。
 */
class VipSectionHook(classLoader: ClassLoader) : BaseHook(classLoader) {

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

        val fragmentClass = instance.homeUserCenterClass
            ?: "tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment"
                .findClassOrNull(mClassLoader)
        if (fragmentClass == null) {
            Log.d("VipSection: 未找到「我的」页 Fragment")
            return
        }

        // 2) 页面创建 / 恢复时把模组折叠掉
        fragmentClass.hookAfterMethod(
            "onViewCreated",
            View::class.java,
            Bundle::class.java
        ) { param ->
            val view = param.args[0] as? View ?: return@hookAfterMethod
            collapseVipModule(view)
            // 首帧布局完成（子 View 都量过）后再来一次，改布局参数才不会被打回去
            view.post { collapseVipModule(view) }
        }
        fragmentClass.hookAfterMethod("onResume") { param ->
            val view = param.thisObject?.callMethodAs<View?>("getView")
                ?: return@hookAfterMethod
            view.post { collapseVipModule(view) }
        }
    }

    /** 找到大会员模组容器，折叠成 0 高度，让下面的我的服务列表上移。 */
    private fun collapseVipModule(root: View) {
        val container = root.findViewById<View>(ID_VIP_INCLUDE) ?: run {
            Log.d("VipSection: 未找到大会员模块容器")
            return
        }

        // 2.1 内部内容全部 GONE：74dp 阴影底和横幅都不再绘制、不再参与测量
        (container as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child.visibility != View.GONE) child.visibility = View.GONE
            }
        }

        // 2.2 摘掉「跳转大会员页」的监听：折叠生效前的一瞬间也点不到
        disableVipClicks(container)

        // 2.3 容器高度归零：head_layout 是 wrap_content，随之外 74dp，列表上移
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
     * 折叠前后的瞬态里还会被点到，所以顺手清掉。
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