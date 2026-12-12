package me.iacn.biliroaming.hook

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference
import java.lang.reflect.Type
import java.util.concurrent.atomic.AtomicBoolean

class JsonHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {
        val bottomItems = mutableListOf<BottomItem>()
        val drawerItems = mutableListOf<BottomItem>()

        /**
         * 「净化直播间浮窗」的视图层规则：key 与 `res/values/arrays.xml` 的
         * `live_popup_values` 一一对应；id / 类名均来自 B 站 9.8.0 直播间界面的扫描结果。
         */
        private val PURIFY_RULES: Map<String, PurifyRule> = mapOf(
            // 顶部广告：顶部运营位右侧的 lynx 卡片
            "topOperationLynx" to PurifyRule(
                listOf("top_operation_right_lynx_container"),
                emptyList()
            ),
            // 赛事卡片
            "matchCard" to PurifyRule(listOf("match_card_root_view"), emptyList()),
            // 底部购物车按钮：互动外挂面板及其内部 RecyclerView
            "outerPanel" to PurifyRule(
                listOf("live_outer_panel", "rv_outer_panel"),
                listOf("LiveOuterPanelViewV2")
            ),
            // 底部送礼按钮：送礼入口 + 图标 + 数量角标
            "sendGiftButton" to PurifyRule(
                listOf("send_gift_layout", "live_send_gift", "iv_gift_icon", "tv_gift_num"),
                emptyList()
            ),
            // 底部送人气票按钮：极速送礼连击进度
            "speedySendGift" to PurifyRule(
                listOf("fr_speedy_send_gift", "v_speedy_send_progress"),
                listOf("LiveSpeedySendGiftProgress")
            )
        )
    }

    override fun startHook() {
        Log.d("startHook: Json")

        val hidden = sPrefs.getBoolean("hidden", false)
        val purifyLivePopups = sPrefs.getStringSet("purify_live_popups", null) ?: setOf()
        val unlockPlayLimit = sPrefs.getBoolean("play_arc_conf", false)

        val tabResponseClass =
            "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse".findClassOrNull(
                mClassLoader
            )
        val accountMineClass =
            "tv.danmaku.bili.ui.main2.api.AccountMine".findClassOrNull(mClassLoader)
        val garbEntranceClass =
            "tv.danmaku.bili.ui.main2.api.AccountMine\$GarbEntrance".from(mClassLoader)
        val splashClass = "tv.danmaku.bili.ui.splash.SplashData".findClassOrNull(mClassLoader)
            ?: "tv.danmaku.bili.ui.splash.ad.model.SplashData".findClassOrNull(mClassLoader)
        val splashShowClass = "tv.danmaku.bili.ui.splash.ad.model.SplashShowData".findClassOrNull(mClassLoader)
        val tabClass =
            "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$Tab".findClassOrNull(
                mClassLoader
            )
        val defaultWordClass =
            "tv.danmaku.bili.ui.main2.api.SearchDefaultWord".findClassOrNull(mClassLoader)
                ?: "tv.danmaku.bili.khomeapi.frame.SearchDefaultWord".findClassOrNull(mClassLoader)
        val defaultKeywordClass =
            "com.bilibili.search.api.DefaultKeyword".findClassOrNull(mClassLoader)
                ?: "com.bilibili.search2.api.DefaultKeyword".findClassOrNull(mClassLoader)
        val brandSplashDataClass =
            "tv.danmaku.bili.ui.splash.brand.BrandSplashData".findClassOrNull(mClassLoader)
                ?: "tv.danmaku.bili.ui.splash.brand.model.BrandSplashData".findClassOrNull(mClassLoader)
        val eventEntranceClass =
            "tv.danmaku.bili.ui.main.event.model.EventEntranceModel".findClassOrNull(mClassLoader)
        val searchRanksClass = "com.bilibili.search.api.SearchRanks".findClassOrNull(mClassLoader)
        val searchReferralClass =
            "com.bilibili.search.api.SearchReferral".findClassOrNull(mClassLoader)
        val searchReferralV2Class =
            "com.bilibili.search2.api.SearchReferral".findClassOrNull(mClassLoader)
        val followingcardSearchRanksClass =
            "com.bilibili.bplus.followingcard.net.entity.b".findClassOrNull(mClassLoader)
        val spaceClass =
            "com.bilibili.app.authorspace.api.BiliSpace".findClassOrNull(mClassLoader)
        val ogvApiResponseClass =
            "tv.danmaku.bili.ui.offline.api.OgvApiResponse".findClassOrNull(mClassLoader)
        val ogvApiResponseV2Class =
            "tv.danmaku.bili.ui.offline.api.OgvApiResponseV2".findClassOrNull(mClassLoader)
        val dmAdvertClass =
            "com.bilibili.ad.adview.videodetail.danmakuv2.model.DmAdvert".from(mClassLoader)
                ?: "com.bilibili.adcommon.data.model.DmAdvert".from(mClassLoader)
        val liveShoppingInfoClass =
            "com.bilibili.bililive.room.biz.shopping.beans.LiveShoppingInfo".from(mClassLoader)
        val liveGoodsCardInfoClass =
            "com.bilibili.bililive.room.biz.shopping.beans.LiveGoodsCardInfo".from(mClassLoader)
        val liveRecommendCardGoodsClass =
            "com.bilibili.bililive.room.biz.shopping.beans.LiveShoppingRecommendCardGoodsDetail"
                .from(mClassLoader)
        val biliLiveRoomInfoClass =
            "com.bilibili.bililive.videoliveplayer.net.beans.gateway.roominfo.BiliLiveRoomInfo"
                .from(mClassLoader)
        val liveRoomReserveInfoClass =
            "com.bilibili.bililive.room.biz.reverse.bean.LiveRoomReserveInfo".from(mClassLoader)
        val biliLiveRoomUserInfoClass =
            "com.bilibili.bililive.videoliveplayer.net.beans.gateway.userinfo.BiliLiveRoomUserInfo"
                .from(mClassLoader)
        val liveRoomRecommendCardClass =
            "com.bilibili.bililive.videoliveplayer.net.beans.attentioncard.LiveRoomRecommendCard"
                .from(mClassLoader)
        val liveShoppingGotoBuyInfoClass =
            "com.bilibili.bililive.room.biz.shopping.beans.LiveShoppingGotoBuyInfo"
                .from(mClassLoader)
        val shareChannelsClass = "com.bilibili.lib.sharewrapper.online.api.ShareChannels"
            .from(mClassLoader)
        val channelItemClass = "com.bilibili.lib.sharewrapper.online.api.ShareChannels\$ChannelItem"
            .from(mClassLoader)

        instance.fastJsonClass?.hookAfterMethod(
            instance.fastJsonParse(),
            String::class.java,
            Type::class.java,
            Int::class.javaPrimitiveType,
            "com.alibaba.fastjson.parser.Feature[]"
        ) { param ->
            var result = param.result ?: return@hookAfterMethod
            if (result.javaClass == instance.generalResponseClass) {
                result = result.getObjectField("data") ?: return@hookAfterMethod
            }

            when (result.javaClass) {
                tabResponseClass -> {
                    val data = result.getObjectField("tabData")

                    bottomItems.clear()
                    val hides = sPrefs.getStringSet("hided_bottom_items", mutableSetOf())!!
                    data?.getObjectFieldAs<MutableList<*>?>("bottom")?.removeAll {
                        val uri = it?.getObjectFieldAs<String>("uri")
                        val id = it?.getObjectFieldAs<String>("tabId")
                        val showing = id !in hides
                        bottomItems.add(
                            BottomItem(
                                it?.getObjectFieldAs("name"),
                                uri, id, showing
                            )
                        )
                        showing.not()
                    }

                    if (sPrefs.getBoolean("drawer", false) && !sPrefs.getBoolean("hidden", false)) {
                        data?.getObjectFieldAs<MutableList<*>?>("bottom")?.removeAll {
                            it?.getObjectFieldAs<String?>("uri")
                                ?.startsWith("bilibili://user_center/mine")
                                ?: false
                        }
                    }

                    configTab(data, tabClass)

                    if (sPrefs.getBoolean("purify_game", false) &&
                        sPrefs.getBoolean("hidden", false)
                    ) {
                        val top = data?.getObjectFieldAs<MutableList<*>?>("top")
                        top?.removeAll {
                            val uri = it?.getObjectFieldAs<String?>("uri")
                            uri?.startsWith("bilibili://game_center/home") ?: false
                        }
                    }

                }
                accountMineClass -> {
                    drawerItems.clear()
                    val hides = sPrefs.getStringSet("hided_drawer_items", mutableSetOf())!!
                    if (platform == "android_hd") {
                        listOf(result.getObjectFieldOrNullAs<MutableList<*>?>("padSectionList"),
                               result.getObjectFieldOrNullAs<MutableList<*>?>("recommendSectionList"),
                               result.getObjectFieldOrNullAs<MutableList<*>?>("moreSectionList")
                        ).forEach {
                            it?.removeAll { items ->
                                // 分析内容
                                val title = items?.getObjectFieldAs<String>("title")
                                val uri = items?.getObjectFieldAs<String>("uri")
                                val id = items?.getObjectField("id").toString()

                                // 修改成自定义按钮
                                if (sPrefs.getBoolean("add_custom_button", false) && id == sPrefs.getString("custom_button_id", "")){
                                    val icon = items?.getObjectFieldAs<String>("icon").toString()
                                    items?.setObjectField("title", sPrefs.getString("custom_button_title", title))
                                        ?.setObjectField("uri", sPrefs.getString("custom_button_uri", uri))
                                        ?.setObjectField("icon", sPrefs.getString("custom_button_icon", icon))
                                    return@removeAll false
                                }

                                val showing = id !in hides
                                // 将结果写入 drawerItems
                                drawerItems.add(BottomItem(title, uri, id, showing))
                                // 去除红点
                                if (sPrefs.getBoolean("purify_drawer_reddot", false)) items?.setIntField("redDot",0)
                                showing.not()
                            }
                        }
                    } else {
                        result.getObjectFieldOrNullAs<MutableList<*>?>("sectionListV2")?.forEach { sections ->
                            try {
                                // 将标题写入 drawerItems
                                val bigTitle = sections?.getObjectFieldOrNull("title").toString()
                                if (bigTitle != "null") drawerItems.add(BottomItem("【标题项目】", null, bigTitle, bigTitle !in hides))
                                // 去除项目
                                sections?.getObjectFieldOrNullAs<MutableList<*>?>("itemList")
                                    ?.removeAll { items ->
                                        // 分析内容
                                        val title = try {
                                            items?.getObjectFieldAs<String>("title")
                                        } catch (thr: Throwable) {
                                            return@removeAll false
                                        }
                                        if (title == "null") return@removeAll false
                                        val uri = items?.getObjectFieldAs<String>("uri")
                                        val id = items?.getObjectField("id").toString()

                                        // 修改成自定义按钮
                                        if (sPrefs.getBoolean("add_custom_button", false) && id == sPrefs.getString("custom_button_id", "")){
                                            val icon = items?.getObjectFieldAs<String>("icon").toString()
                                            items?.setObjectField("title", sPrefs.getString("custom_button_title", title))
                                                ?.setObjectField("uri", sPrefs.getString("custom_button_uri", uri))
                                                ?.setObjectField("icon", sPrefs.getString("custom_button_icon", icon))
                                            return@removeAll false
                                        }

                                        val showing = id !in hides
                                        // 将结果写入 drawerItems
                                        drawerItems.add(BottomItem(title, uri, id, showing))
                                        // 去除红点
                                        if (sPrefs.getBoolean("purify_drawer_reddot", false)) items?.setIntField("redDot", 0)
                                        showing.not()
                                    }
                                // 去除按钮
                                val button = sections?.getObjectFieldOrNull("button")
                                if (button != null) {
                                    val buttonText = button.getObjectField("text").toString()
                                    val showing = buttonText !in hides
                                    if (buttonText != "null") {
                                        val uri = button.getObjectFieldAs<String>("jumpUrl")
                                        drawerItems.add(BottomItem("按钮：", uri, buttonText, showing))
                                        if (!showing) sections.setObjectField("button", null)
                                    }
                                }
                                // 改变样式
                                if (sPrefs.getBoolean("drawer_style_switch", false)) {
                                    sections?.setIntField(
                                        "style",
                                        when {
                                            sPrefs.getBoolean("drawer_style", false) -> 2
                                            else -> 1
                                        }
                                    )
                                }
                            } catch (e: Exception) {
                                Log.d(e)
                            }
                        }
                        // 删除标题组
                        var deleteTitle = true
                        result.getObjectFieldOrNullAs<MutableList<*>?>("sectionListV2")?.removeAll { sections ->
                            val title = sections?.getObjectFieldOrNull("title").toString()
                            if (title !in hides) {
                                if (title == "创作中心" || title == "游戏中心" || title == "創作中心" || title == "遊戲中心")
                                    deleteTitle = false // 标记
                                else if (title == "推荐服务" || title == "推薦服務")
                                    deleteTitle = true // 取消标记
                            } else {
                                if ((title == "更多服务" || title == "更多服務") && !deleteTitle) {
                                    Log.toast("自定义我的页面，【标题项目】不能只保留【创作中心】或【游戏中心】，因此不删除【更多服务】，请修改你的漫游设置", true)
                                    return@removeAll false
                                }
                            }
                            title in hides
                        }

                        // liveTip
                        // 就是通常在 我的 -> 创做中心 下 但不属于创作中心的提示
                        result.getObjectFieldOrNull("liveTip")?.let { liveTip ->
                            val text = liveTip.getObjectFieldAs<String>("text")
                            val id = liveTip.getObjectField("id").toString()
                            val url = liveTip.getObjectFieldAs<String>("url")
                            val showing = id !in hides
                            drawerItems.add(BottomItem(
                                name = text, id = id, uri = url, showing = showing
                            ))
                            if (!showing) {
                                result.setObjectField("liveTip", null)
                            }
                        }

                    }
                    accountMineClass.findFieldOrNull("vipSectionRight")?.set(result, null)
                    if (sPrefs.getBoolean("custom_theme", false)) {
                        if (instance.clientVersionCode >= 7480200) {
                            garbEntranceClass?.new()?.apply {
                                setObjectField("uri", "activity://navigation/theme/")
                            }?.let { result.setObjectField("garbEntrance", it) }
                        } else {
                            result.setObjectField("garbEntrance", null)
                        }
                    }
                }
                splashClass, splashShowClass -> if (sPrefs.getBoolean("purify_splash", false) &&
                    sPrefs.getBoolean("hidden", false)
                ) {
                    result.getObjectFieldOrNullAs<MutableList<*>>("splashList")?.clear()
                    result.getObjectFieldOrNullAs<MutableList<*>>("strategyList")?.clear()
                }
                defaultWordClass, defaultKeywordClass, searchRanksClass, searchReferralClass, followingcardSearchRanksClass -> if (sPrefs.getBoolean(
                        "purify_search",
                        false
                    ) &&
                    sPrefs.getBoolean("hidden", false)
                ) {
                    result.javaClass.fields.forEach {
                        if (!it.type.isPrimitive)
                            result.setObjectField(it.name, null)
                    }
                }
                searchReferralV2Class -> if (sPrefs.getBoolean(
                        "purify_search",
                        false
                    ) &&
                    sPrefs.getBoolean("hidden", false)
                ) {
                    result.javaClass.declaredFields.forEach {
                        it.isAccessible = true
                        it.set(result, it.type.let { type ->
                            when (type) {
                                Int::class.javaPrimitiveType -> 0
                                else -> null
                            }
                        })
                    }
                }
                brandSplashDataClass -> if (sPrefs.getBoolean("custom_splash", false) ||
                    sPrefs.getBoolean("custom_splash_logo", false)
                ) {
                    result.getObjectFieldOrNullAs<MutableList<Any>>("brandList")?.clear()
                    result.getObjectFieldOrNullAs<MutableList<Any>>("showList")?.clear()
                }
                eventEntranceClass -> if (sPrefs.getBoolean("purify_game", false) &&
                    sPrefs.getBoolean("hidden", false)
                ) {
                    result.setObjectField("online", null)
                    result.setObjectField("hash", "")
                }
                spaceClass -> {
                    val purifySpaceSet =
                        sPrefs.getStringSet("customize_space", emptySet()).orEmpty()
                    if (purifySpaceSet.isNotEmpty()) {
                        purifySpaceSet.forEach {
                            if (!it.contains(".")) result.setObjectField(
                                it,
                                null
                            )
                        }
                        // Exceptions (adV2 -> ad + adV2)
                        if (purifySpaceSet.contains("adV2")) result.setObjectField("ad", null)

                        result.getObjectFieldAs<MutableList<*>?>("tab")?.removeAll {
                            when (it?.getObjectFieldAs<String?>("param")) {
                                "home" -> purifySpaceSet.contains("tab.home")
                                "dynamic" -> purifySpaceSet.contains("tab.dynamic")
                                "contribute" -> purifySpaceSet.contains("tab.contribute")
                                "shop" -> purifySpaceSet.contains("tab.shop")
                                "bangumi" -> purifySpaceSet.contains("tab.bangumi")
                                "cheese" -> purifySpaceSet.contains("tab.cheese")
                                else -> false
                            }
                        }
                    }
                }

                ogvApiResponseClass -> if (sPrefs.getBoolean("allow_download", false)) {
                    result.getObjectFieldOrNullAs<ArrayList<*>>("result")?.forEach {
                        it?.setIntField("isPlayable", 1)
                    }
                }

                ogvApiResponseV2Class -> if (sPrefs.getBoolean("allow_download", false)) {
                    result.getObjectFieldOrNull("data")
                        ?.getObjectFieldOrNullAs<MutableList<*>>("epPlayableParams")
                        ?.forEach { it?.setIntField("playableType", 0) }
                }

                dmAdvertClass -> if (hidden && sPrefs.getBoolean("block_up_rcmd_ads", false))
                    result.setObjectField("ads", null)

                shareChannelsClass -> if (unlockPlayLimit) runCatchingOrNull {
                    val belowChannels = result.getObjectFieldAs<ArrayList<Any>?>("belowChannels")
                        .takeUnless { it.isNullOrEmpty() } ?: return@hookAfterMethod
                    var alreadyHas = false
                    var toInsertIdx = -1
                    belowChannels.forEachIndexed { idx, item ->
                        val shareChannel = item.getObjectFieldAs<String?>("shareChannel")
                        if (shareChannel == "PLAY_BACKGROUND_OFF")
                            toInsertIdx = idx
                        if (shareChannel == "LISTEN")
                            alreadyHas = true
                    }
                    if (alreadyHas || toInsertIdx == -1)
                        return@hookAfterMethod
                    val listenChannel = channelItemClass?.new()
                        ?.setObjectField("name", "听视频")
                        ?.setObjectField("shareChannel", "LISTEN")
                        ?.setObjectField(
                            "picture",
                            "https://i0.hdslb.com/bfs/share/f88d8c420a59ff1ca5975b38722408056e7337b7.png"
                        ) ?: return@hookAfterMethod
                    belowChannels.add(toInsertIdx, listenChannel)
                }
            }
        }

        val searchRankClass = "com.bilibili.search.api.SearchRank".findClassOrNull(mClassLoader)
        val searchGuessClass =
            "com.bilibili.search.api.SearchReferral\$Guess".findClassOrNull(mClassLoader)
        val searchRankV2Class = "com.bilibili.search2.api.SearchRank".findClassOrNull(mClassLoader)
        val searchGuessV2Class = "com.bilibili.search2.api.SearchReferral\$Guess".findClassOrNull(mClassLoader)

        instance.fastJsonClass?.hookAfterMethod(
            "parseArray",
            String::class.java,
            Class::class.java
        ) { param ->
            @Suppress("UNCHECKED_CAST")
            val result = param.result as? MutableList<Any>
            when (param.args[1] as Class<*>) {
                searchRankClass, searchGuessClass, searchRankV2Class, searchGuessV2Class ->
                    if (sPrefs.getBoolean("purify_search", false) && sPrefs.getBoolean(
                            "hidden",
                            false
                        )
                    ) {
                        result?.clear()
                    }
            }
        }

        instance.fastJsonClass?.hookAfterMethod(
            instance.fastJsonParse(),
            String::class.java,
            Type::class.java,
            "com.alibaba.fastjson.parser.Feature[]"
        ) { param ->
            // 净化直播间浮窗的视图层部分：顶部广告 / 赛事卡片 / 底部购物车 / 送礼 / 人气票按钮
            // 都写死在布局里，没有接口字段可删，所以在这里借一次 parse 回调做初始化
            // （id、类名规则 + 直播间生命周期 hook，内部只跑一次）
            startLivePopupPurify(purifyLivePopups)

            var result = param.result ?: return@hookAfterMethod
            if (result.javaClass == instance.generalResponseClass)
                result = result.getObjectField("data") ?: return@hookAfterMethod

            when (result.javaClass) {
                liveShoppingInfoClass -> {
                    if (hidden && purifyLivePopups.contains("shoppingCard")) {
                        result.setObjectField("shoppingCardDetail", null)
                        result.runCatchingOrNull {
                            setObjectField("recommendCardDetail", null)
                        }
                    }
                    if (hidden && purifyLivePopups.contains("shoppingSelected"))
                        result.runCatchingOrNull {
                            setObjectField("selectedGoods", null)
                        }
                }

                liveGoodsCardInfoClass, liveRecommendCardGoodsClass -> {
                    if (hidden && purifyLivePopups.contains("shoppingCard"))
                        param.result = null
                }

                biliLiveRoomInfoClass -> {
                    if (hidden && purifyLivePopups.contains("follow"))
                        result.getObjectFieldOrNull("functionCard")
                            ?.setObjectField("followCard", null)
                    if (hidden && purifyLivePopups.contains("banner"))
                        result.setObjectField("bannerInfo", null)
                    if (hidden && sPrefs.getBoolean("no_live_mask", false))
                        result.setObjectField("areaMaskInfo", null)
                }

                liveRoomRecommendCardClass -> {
                    if (hidden && purifyLivePopups.contains("follow"))
                        param.result = null
                }

                liveRoomReserveInfoClass -> {
                    if (hidden && purifyLivePopups.contains("reserve"))
                        result.setBooleanField("showReserveDetail", false)
                }

                biliLiveRoomUserInfoClass -> {
                    if (hidden && purifyLivePopups.contains("gift"))
                        result.getObjectFieldOrNull("functionCard")
                            ?.setObjectField("sengGiftCard", null)
                    if (hidden && purifyLivePopups.contains("task"))
                        result.runCatchingOrNull {
                            setObjectField("taskInfo", null)
                        }
                }

                liveShoppingGotoBuyInfoClass -> {
                    if (hidden && purifyLivePopups.contains("gotoBuy"))
                        param.result = null
                }
            }
        }
    }

    // region 净化直播间浮窗（视图层）

    /** 命中即隐藏的资源 id（启动时按名字解析成 int，运行期只做 O(1) 查表）。 */
    private val purifyIds = HashSet<Int>()

    /** 命中即隐藏的类简名（有些浮层没有稳定 id，只能按类名认）。 */
    private val purifyClasses = ArrayList<String>()

    /** 当前是否在直播间，热路径靠它最快短路。 */
    @Volatile
    private var inLiveRoom = false

    private var liveActivityRef: WeakReference<Activity>? = null

    /** 正在隐藏时置位，避免 setVisibility hook 递归。 */
    private var purifying = false

    private val uiHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 进入直播间才安装的临时 hook，离开时卸载。 */
    private val purifyHooks = ArrayList<XC_MethodHook.Unhook>()

    /** parse hook 会被高频调用，这里保证初始化只做一次。 */
    private val purifyInited = AtomicBoolean(false)

    private fun startLivePopupPurify(selected: Set<String>) {
        if (!purifyInited.compareAndSet(false, true)) return
        if (selected.isEmpty()) return
        selected.forEach { applyPurifyRule(it) }
        // 关掉底部送礼按钮时，极速送礼（送人气票）的进度层也一起藏掉，否则会留下空浮层
        if (selected.contains("sendGiftButton")) applyPurifyRule("speedySendGift")
        if (purifyIds.isEmpty() && purifyClasses.isEmpty()) return

        Log.d("[LivePurify] 视图层净化启用：${purifyIds.size} 个 id，${purifyClasses.size} 个类")

        hookPurifyLifecycle()
        hookPurifyWindowAddView()
    }

    private fun applyPurifyRule(key: String) {
        val rule = PURIFY_RULES[key] ?: return
        rule.ids.forEach { name ->
            val id = runCatching { getResId(name, "id") }.getOrDefault(0)
            if (id != 0) purifyIds.add(id)
        }
        purifyClasses.addAll(rule.classes)
    }

    private fun purifyMatches(view: View): Boolean {
        val id = view.id
        if (id != View.NO_ID && purifyIds.contains(id)) return true
        if (purifyClasses.isEmpty()) return false
        val name = view.javaClass.name
        return purifyClasses.any { name.endsWith(".$it") }
    }

    private fun hookPurifyLifecycle() {
        Activity::class.java.hookAfterMethod("onResume") { param ->
            (param.thisObject as? Activity)?.let { onLiveRoomResume(it) }
        }
        Activity::class.java.hookBeforeMethod("onPause") { param ->
            (param.thisObject as? Activity)?.let { onLiveRoomPause(it) }
        }
        // 兜底：某些版本房间页不回调 super.onResume，直接挂到房间 Activity 上
        instance.liveRoomActivityClass?.let { cls ->
            runCatching {
                cls.hookAfterMethod("onResume") { param ->
                    (param.thisObject as? Activity)?.let { onLiveRoomResume(it) }
                }
                cls.hookBeforeMethod("onPause") { param ->
                    (param.thisObject as? Activity)?.let { onLiveRoomPause(it) }
                }
            }
        }
    }

    private fun onLiveRoomResume(activity: Activity) {
        if (!isLiveRoomActivity(activity)) return
        if (inLiveRoom && liveActivityRef?.get() === activity) return
        inLiveRoom = true
        liveActivityRef = WeakReference(activity)
        installPurifyHooks()
        // 直播间是分帧 inflate 的，多扫几个时间点，晚出现的浮层也能被藏掉
        listOf(300L, 800L, 1500L, 3000L, 6000L, 10000L).forEach { delay ->
            uiHandler.postDelayed({
                if (!activity.isFinishing) purifyTree(activity)
            }, delay)
        }
    }

    private fun onLiveRoomPause(activity: Activity) {
        if (!isLiveRoomActivity(activity)) return
        if (liveActivityRef?.get() !== activity) return
        uninstallPurifyHooks()
        inLiveRoom = false
        liveActivityRef = null
    }

    private fun isLiveRoomActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        if (name.startsWith("com.bilibili.bililive.room")) return true
        if (name.startsWith("com.bilibili.bililive.videoliveplayer")) return true
        return instance.liveRoomActivityClass?.isInstance(activity) == true
    }

    private fun purifyTree(activity: Activity) {
        val root = activity.window?.decorView ?: return
        purifyHideTree(root)
    }

    private fun purifyHideTree(view: View) {
        purifyHide(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = runCatching { view.getChildAt(i) }.getOrNull() ?: continue
                purifyHideTree(child)
            }
        }
    }

    private fun purifyHide(view: View) {
        if (view.visibility == View.GONE) return
        if (!purifyMatches(view)) return
        runCatching {
            purifying = true
            view.visibility = View.GONE
        }
        purifying = false
    }

    private fun installPurifyHooks() {
        if (purifyHooks.isNotEmpty()) return

        // 被选中控件再次被置为 VISIBLE 时立刻改回 GONE
        runCatching {
            View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType!!)
                .hookMethod(object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (purifying || !inLiveRoom) return
                        if (param.args[0] as? Int != View.VISIBLE) return
                        val view = param.thisObject as? View ?: return
                        if (!purifyMatches(view)) return
                        runCatching {
                            purifying = true
                            view.visibility = View.GONE
                        }
                        purifying = false
                    }
                })?.let { purifyHooks.add(it) }
        }

        // 新 addView 进来的浮层同样处理
        runCatching {
            ViewGroup::class.java.declaredMethods
                .filter { it.name == "addView" }
                .forEach { m ->
                    m.hookMethod(object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (purifying || !inLiveRoom) return
                            val view = param.args.firstOrNull() as? View ?: return
                            purifyHideTree(view)
                        }
                    })?.let { purifyHooks.add(it) }
                }
        }
    }

    /** 独立窗口型浮层（不在 decorView 里），挂到窗口时也处理一次。 */
    private fun hookPurifyWindowAddView() {
        runCatching {
            val wmg = "android.view.WindowManagerGlobal".findClassOrNull(mClassLoader)
                ?: return@runCatching
            wmg.hookAllMethods("addView", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (purifying || !inLiveRoom) return
                    val view = param.args.firstOrNull() as? View ?: return
                    purifyHideTree(view)
                }
            })
        }.onFailure { Log.d("[LivePurify] 跳过 WindowManagerGlobal hook: $it") }
    }

    private fun uninstallPurifyHooks() {
        purifyHooks.forEach { runCatching { it.unhook() } }
        purifyHooks.clear()
    }

    private class PurifyRule(val ids: List<String>, val classes: List<String>)

    // endregion

    private fun configTab(data: Any?, tabClass: Class<*>?) {
        val tab = data?.getObjectFieldAs<MutableList<Any>>("tab") ?: return
        if (tabClass == null) return

        var hasBangumiCN = false
        var hasBangumiTW = false
        var hasMovieCN = false
        var hasMovieTW = false
        var hasKoreaHK = false
        var hasKoreaTW = false
        tab.forEach {
            when (it.getObjectFieldAs<String>("uri")) {
                "bilibili://pgc/bangumi_v2",
                "bilibili://pgc/home" -> hasBangumiCN = true

                "bilibili://following/home_activity_tab/6544" -> hasBangumiTW = true

                "bilibili://pgc/cinema_v2",
                "bilibili://pgc/home?home_flow_type=2" -> hasMovieCN = true

                "bilibili://following/home_activity_tab/168644" -> hasMovieTW = true
                "bilibili://following/home_activity_tab/163541" -> hasKoreaHK = true
                "bilibili://following/home_activity_tab/95636" -> hasKoreaTW = true
            }
        }

        if (sPrefs.getBoolean("add_bangumi", false)) {
            if (!hasBangumiCN) {
                val bangumiCN = tabClass.new()
                    .setObjectField("tabId", "50")
                    .setObjectField("name", "追番（大陸）")
                    .setObjectField("uri", "bilibili://pgc/home")
                    .setObjectField("reportId", "bangumi")
                    .setIntField("pos", 50)
                tab.add(bangumiCN)
            }
            if (!hasBangumiTW) {
                val bangumiTW = tabClass.new()
                    .setObjectField("tabId", "60")
                    .setObjectField("name", "追番（港澳台）")
                    .setObjectField("uri", "bilibili://following/home_activity_tab/6544")
                    .setObjectField("reportId", "bangumi")
                    .setIntField("pos", 60)
                tab.add(bangumiTW)
            }
        }

        if (sPrefs.getBoolean("add_movie", false)) {
            if (!hasMovieCN) {
                val movieCN = tabClass.new()
                    .setObjectField("tabId", "70")
                    .setObjectField("name", "影視（大陸）")
                    .setObjectField("uri", "bilibili://pgc/home?home_flow_type=2")
                    .setObjectField("reportId", "film")
                    .setIntField("pos", 70)
                tab.add(movieCN)
            }
            if (!hasMovieTW) {
                val movieTW = tabClass.new()
                    .setObjectField("tabId", "80")
                    .setObjectField("name", "戏剧（港澳台）")
                    .setObjectField("uri", "bilibili://following/home_activity_tab/168644")
                    .setObjectField("reportId", "jptv")
                    .setIntField("pos", 80)
                tab.add(movieTW)
            }
        }

        if (sPrefs.getBoolean("add_korea", false)) {
            if (!hasKoreaHK) {
                val koreaHK = tabClass.new()
                    .setObjectField("tabId", "803")
                    .setObjectField("name", "韩综（港澳）")
                    .setObjectField("uri", "bilibili://following/home_activity_tab/163541")
                    .setObjectField("reportId", "koreavhk")
                    .setIntField("pos", 803)
                tab.add(koreaHK)
            }
            if (!hasKoreaTW) {
                val koreaTW = tabClass.new()
                    .setObjectField("tabId", "804")
                    .setObjectField("name", "韩综（台湾）")
                    .setObjectField("uri", "bilibili://following/home_activity_tab/95636")
                    .setObjectField("reportId", "koreavtw")
                    .setIntField("pos", 804)
                tab.add(koreaTW)
            }
        }

        val purifytabset = sPrefs.getStringSet("customize_home_tab", emptySet())!!
        if (purifytabset.isEmpty()) return
        tab.removeAll {
            when (it.getObjectFieldAs<String>("uri")) {
                "bilibili://live/home"
                -> purifytabset.contains("live")

                "bilibili://pegasus/promo"
                -> purifytabset.contains("promo")

                "bilibili://pegasus/hottopic"
                -> purifytabset.contains("hottopic")

                "bilibili://pgc/bangumi_v2",
                "bilibili://pgc/home",
                "bilibili://following/home_activity_tab/6544"
                -> purifytabset.contains("bangumi")

                "bilibili://pgc/cinema_v2",
                "bilibili://pgc/home?home_flow_type=2",
                "bilibili://following/home_activity_tab/168644"
                -> purifytabset.contains("movie")

                "bilibili://following/home_activity_tab/95636",
                "bilibili://following/home_activity_tab/163541"
                -> purifytabset.contains("korea")

                else -> purifytabset.contains("other_tabs")
            }
        }
    }

    data class BottomItem(
        val name: String?,
        val uri: String?,
        val id: String?,
        var showing: Boolean
    )
}
