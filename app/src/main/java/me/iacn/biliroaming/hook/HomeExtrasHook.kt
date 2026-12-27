package me.iacn.biliroaming.hook

import android.view.View
import android.view.ViewGroup
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Modifier

/** 粉版 9.23.0 首页。各入口独立安装，只调整显示，不改账户偏好和缓存。 */
class HomeExtrasHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (packageName != "tv.danmaku.bili" || getVersionCode(packageName) != 9230300) return

        install("hide_live_banner") {
            // 只折叠带 V8Banner 的专用横幅 holder；普通直播卡、预约和关注行不复用它。
            val holder = mClassLoader.loadClass("com.bilibili.bililive.biz.livehome.indexfeed.ui.live.home.banner.a")
            check(holder.declaredFields.any { it.type.name.endsWith(".home.banner.V8Banner") })
            holder.getDeclaredMethod("onBind", Any::class.java).hookAfterMethod { param ->
                if (param.hasThrowable()) return@hookAfterMethod
                val row = param.thisObject.getObjectFieldOrNull("itemView") as? View ?: return@hookAfterMethod
                row.visibility = View.GONE
                row.layoutParams?.let { params ->
                    if (params is ViewGroup.MarginLayoutParams) params.setMargins(0, 0, 0, 0)
                    params.height = 0
                    row.layoutParams = params
                }
                Log.dThrottled("liveBanner", "HomeExtras: 已隐藏直播顶部横幅")
            }
        }
        install("block_home_recent_used") {
            // KRecentRes → RecentPageState。原生界面允许这一项为空，其他分区独立读取。
            val recent = mClassLoader.loadClass("com.bapis.bilibili.app.home.v1.v")
                .getDeclaredMethod("getRecentUsed")
            check(recent.returnType.name == "com.bapis.bilibili.app.home.v1.KRecentUsed")
            recent.hookAfterMethod { param ->
                if (!param.hasThrowable() && param.result != null) {
                    param.result = null
                    Log.dThrottled("recentUsed", "HomeExtras: 已隐藏最近使用")
                }
            }
        }
        install("block_top_activity") {
            // EventEntranceHelper.d() 只控制 action://fission/entrance_menu。
            val helper = mClassLoader.loadClass("htd0")
            check(helper.getDeclaredField("a").type.name ==
                "tv.danmaku.bili.ui.main.event.model.EventEntranceModel")
            val visible = helper.getDeclaredMethod("d")
            check(Modifier.isStatic(visible.modifiers) && visible.returnType == Boolean::class.javaPrimitiveType)
            visible.hookAfterMethod { param ->
                if (param.result == true) {
                    param.result = false
                    Log.dThrottled("topActivity", "HomeExtras: 已隐藏热门活动图标")
                }
            }
        }
        install("dynamic_no_up_recall") {
            // FollowingRemindHelper 通过 getBgType 选择头像分支，未读数由 CornerInfo 提供。
            val style = mClassLoader.loadClass("com.bapis.bilibili.app.dynamic.v1.DynRedStyle")
            val background = style.getDeclaredMethod("getBgType")
            val type = background.returnType
            check(type.name == "com.bapis.bilibili.app.dynamic.v1.BgType" && type.isEnum)
            val face = type.getField("bg_type_face").get(null)
            val normal = type.getField("bg_type_default").get(null)
            background.hookAfterMethod { param ->
                if (param.result === face) {
                    param.result = normal
                    Log.dThrottled("dynamicBadge", "HomeExtras: 动态角标已切回普通样式")
                }
            }
        }
        install("block_recommend_guidance") {
            val dialog = mClassLoader.loadClass(
                "com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceDialog"
            )
            val show = dialog.getDeclaredMethod("showRecommend",
                mClassLoader.loadClass("androidx.fragment.app.FragmentManager"),
                Boolean::class.javaPrimitiveType)
            check(show.returnType == Void.TYPE)
            show.hookBeforeMethod { param ->
                // 冷启动指引会登记关闭回调，跳过弹窗时也让宿主继续处理队列。
                param.result = null
                param.thisObject.callMethodOrNull("getDismissCallback")?.callMethodOrNull("invoke")
                Log.dThrottled("recommendGuide", "HomeExtras: 已跳过个性化推荐指引")
            }
        }
    }

    private inline fun install(key: String, hook: () -> Unit) {
        if (sPrefs.getBoolean(key, false)) {
            runCatching(hook).onFailure { Log.d("HomeExtras: 跳过 $key，$it") }
        }
    }
}
