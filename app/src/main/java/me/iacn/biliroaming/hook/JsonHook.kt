package me.iacn.biliroaming.hook

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference
import java.lang.reflect.Type
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

class JsonHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {
        val bottomItems = mutableListOf<BottomItem>()
        val drawerItems = mutableListOf<BottomItem>()

        /**
         * 「净化直播间浮窗」的视图层规则：key 与 `res/values/arrays.xml` 的
         * `live_popup_values` 一一对应，顺序也跟数组一致（左上 → 右上 → 左下 → 右下）；
         * id / contentDescription / 文案均来自 B 站 9.8.0 直播间界面快照的扫描结果。
         *
         * 三类命中方式：
         *  - ids：有稳定资源 id 的浮层，直接按 id 认；
         *  - descs：lynx 浮层没有 id，B 站把容器名写进 contentDescription
         *    （second-line-appointment-entry 等），按 desc 精确匹配；
         *  - texts：系统提示是弹幕列表里的一条 item，只能按文案前缀认。
         */
        private val PURIFY_RULES: Map<String, PurifyRule> = mapOf(
            // 左上：直播间画面水印（「bilibili直播」+ 房间号），整块就是一个 water_mark 线性布局
            "liveWatermark" to PurifyRule(ids = listOf("water_mark")),
            // 左上：模糊遮罩。它没有对应视图，要在接口层清 areaMaskInfo 字段，
            // 见 startHook 里的 biliLiveRoomInfoClass 分支；这里登记空规则只为和数组顺序对齐。
            "liveMask" to PurifyRule(),
            // 左上：弹幕列表 recycler_v2 里那条「系统提示：…」
            "systemToast" to PurifyRule(texts = listOf("系统提示")),
            // 右上 + 底部：second line 的预约入口 + 底部 chronos 预约引导卡
            "appointment" to PurifyRule(
                ids = listOf("chronos_guide_card_root_view"),
                descs = listOf("second-line-appointment-entry")
            ),
            // 右上：top_operation_container 右侧的 lynx 运营位
            "topOperationAd" to PurifyRule(ids = listOf("top_operation_right_lynx_container")),
            // 右上：second line 的「更多直播 / 更多帮玩」入口（无 id 的 ViewGroup，全屏与竖屏共用 desc 标识）
            "moreLiveEntry" to PurifyRule(
                descs = listOf("second-line-more-live-entry", "second-line-more-game-together-entry")
            ),
            // 右下：live_operation_banner_container 里竖排的 lynx 浮窗
            "verticalPopup" to PurifyRule(ids = listOf("vertical_container")),
            // 右下：一起玩 / 购物面板本体及其内部 RecyclerView
            // tv_shopping_bubble（「快抢啊」气泡）虽然挂在底部送礼布局旁边，但属于购物入口，
            // 勾选「一起玩/购物」时也要一并隐藏
            "outerPanel" to PurifyRule(
                ids = listOf("live_outer_panel", "rv_outer_panel", "tv_shopping_bubble"),
                classes = listOf("LiveOuterPanelViewV2")
            ),
            // 右下：送人气票（极速送礼连击进度 + 底栏礼物图标）
            // `iv_gift_icon` 依据 1.json：在 ll_bottom_area 的 idx 7，是紧挨弹幕输入框、
            // 送人气票入口里那个 ImageView（送礼按钮 send_gift_layout 在它的下一个 idx）。
            "speedySendGift" to PurifyRule(
                ids = listOf(
                    "fr_speedy_send_gift", "v_speedy_send_progress", "iv_gift_icon"
                ),
                classes = listOf("LiveSpeedySendGiftProgress")
            ),
            // 右下：送礼（入口 + 图标 + 数量角标 + 购物气泡）
            "sendGift" to PurifyRule(
                ids = listOf(
                    "send_gift_layout", "live_send_gift", "tv_gift_num", "tv_shopping_bubble"
                )
            ),
            // 右下：9.23 爱心入口（关注 / 粉丝团）：竖屏为 live_bottom_follow_slot，
            // 全屏底栏为 live_bottom_fans_club_action；隐藏后送礼按钮由 goneMarginEnd 贴回右侧
            "followHeart" to PurifyRule(
                ids = listOf("live_bottom_follow_slot", "live_bottom_fans_club_action")
            ),
            // 右下：未关注主播时全屏底栏的「关注」按钮（live_bottom_follow_action）
            "followAction" to PurifyRule(ids = listOf("live_bottom_follow_action"))
        )
    }

    override fun startHook() {
        Log.d("startHook: Json")

        val hidden = sPrefs.getBoolean("hidden", false)
        val purifyLivePopups = sPrefs.getStringSet("purify_live_popups", null).orEmpty().toMutableSet()
        if (sPrefs.getBoolean("no_live_mask", false)) purifyLivePopups.add("liveMask")
        if (sPrefs.getBoolean("hide_live_watermark", false)) purifyLivePopups.add("liveWatermark")
        runCatching { startLivePopupPurify(purifyLivePopups) }
            .onFailure { Log.e(it) }
        val unlockPlayLimit = sPrefs.getBoolean("play_arc_conf", false)

        val accountMineClass =
            "tv.danmaku.bili.ui.main2.api.AccountMine".findClassOrNull(mClassLoader)
        val garbEntranceClass =
            "tv.danmaku.bili.ui.main2.api.AccountMine\$GarbEntrance".from(mClassLoader)
        val splashClass = "tv.danmaku.bili.ui.splash.SplashData".findClassOrNull(mClassLoader)
            ?: "tv.danmaku.bili.ui.splash.ad.model.SplashData".findClassOrNull(mClassLoader)
        val splashShowClass = "tv.danmaku.bili.ui.splash.ad.model.SplashShowData".findClassOrNull(mClassLoader)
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
        val ogvApiResponseClass =
            "tv.danmaku.bili.ui.offline.api.OgvApiResponse".findClassOrNull(mClassLoader)
        val ogvApiResponseV2Class =
            "tv.danmaku.bili.ui.offline.api.OgvApiResponseV2".findClassOrNull(mClassLoader)
        val dmAdvertClass =
            "com.bilibili.ad.adview.videodetail.danmakuv2.model.DmAdvert".from(mClassLoader)
                ?: "com.bilibili.adcommon.data.model.DmAdvert".from(mClassLoader)
        // 9.23 还会从包装对象、缓存读取广告列表，不一定经由顶层 fastjson 回调。
        if (hidden && sPrefs.getBoolean("block_up_rcmd_ads", false) &&
            packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300) {
            dmAdvertClass?.declaredMethods?.singleOrNull {
                it.name == "getAds" && it.parameterTypes.isEmpty() && it.returnType == List::class.java
            }?.hookAfterMethod { param ->
                if (!param.hasThrowable() && (param.result as? List<*>)?.isNotEmpty() == true) {
                    param.result = ArrayList<Any>()
                    Log.dThrottled("dm-advert", "VideoPurify: 已过滤 UP 推荐广告列表")
                }
            }
        }
        val biliLiveRoomInfoClass =
            "com.bilibili.bililive.videoliveplayer.net.beans.gateway.roominfo.BiliLiveRoomInfo"
                .from(mClassLoader)
        val shareChannelsClass = "com.bilibili.lib.sharewrapper.online.api.ShareChannels"
            .from(mClassLoader)
        val channelItemClass = "com.bilibili.lib.sharewrapper.online.api.ShareChannels\$ChannelItem"
            .from(mClassLoader)

        val fastJsonClass = instance.fastJsonClass
            ?: "com.alibaba.fastjson.JSON".findClassOrNull(mClassLoader)
        val fastJsonParse = instance.fastJsonParse() ?: "parseObject"

        fun handleParsedResult(rawResult: Any?) {
            var result = rawResult ?: return
            if (result.javaClass == instance.generalResponseClass) {
                result = result.getObjectField("data") ?: return
            }

            when (result.javaClass) {
                tabResponseClass -> purifyTabResponse(result)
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
                                // 主开关关闭时完全保留客户端返回的样式。
                                if (sPrefs.getBoolean("drawer_style_switch", false)) {
                                    sections?.setIntField(
                                        "style",
                                        if (sPrefs.getBoolean("drawer_style", false)) 2 else 1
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
                        .takeUnless { it.isNullOrEmpty() } ?: return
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
                        return
                    val listenChannel = channelItemClass?.new()
                        ?.setObjectField("name", "听视频")
                        ?.setObjectField("shareChannel", "LISTEN")
                        ?.setObjectField(
                            "picture",
                            "https://i0.hdslb.com/bfs/share/f88d8c420a59ff1ca5975b38722408056e7337b7.png"
                        ) ?: return
                    belowChannels.add(toInsertIdx, listenChannel)
                }
            }
        }

        // 4 参终结重载：BiliCall 的 w7f0 转换器解析网络响应走这条。
        runCatching {
            fastJsonClass?.hookAfterMethod(
                fastJsonParse,
                String::class.java,
                Type::class.java,
                Int::class.javaPrimitiveType,
                "com.alibaba.fastjson.parser.Feature[]"
            ) { param ->
                if (param.hasThrowable()) return@hookAfterMethod
                handleParsedResult(param.result)
            }
        }.onFailure { Log.e(it) }

        // 6 参终结重载：parseObject(String, Class)、parseObject(String, Class, Feature[])、
        // parseObject(String, Type, Feature[]) 等重载都会汇合到这里，不经过上面的 4 参重载。
        // 9.23.0 首页 Tab 磁盘缓存（CachedResourceResolver 读 home_tab_v2.data，走 parseObject(String, Class)）
        // 以及 RxJava 适配器都走这条，只挂 4 参重载会漏掉缓存里的 TabResponse（顶栏/底栏/游戏中心都不净化）。
        runCatching {
            fastJsonClass?.hookAfterMethod(
                fastJsonParse,
                String::class.java,
                Type::class.java,
                "com.alibaba.fastjson.parser.ParserConfig",
                "com.alibaba.fastjson.parser.deserializer.ParseProcess",
                Int::class.javaPrimitiveType,
                "com.alibaba.fastjson.parser.Feature[]"
            ) { param ->
                if (param.hasThrowable()) return@hookAfterMethod
                handleParsedResult(param.result)
            }
        }.onFailure { Log.e(it) }

        // 9.23.0 首页 Tab 先用磁盘缓存渲染、再请求网络刷新；缓存对象可能在本模块装好 hook 之前
        // 就被 Gripper 预加载（SetupPreLoad → CachedResourceResolver.preload）解析并放进内存，
        // 也可能本身就是未过滤的数据。在 CachedResourceResolver.a() 把缓存对象交给界面前再过滤一次，
        // 这样即使网络刷新失败/304，首屏的顶栏、底栏、游戏中心也是净化后的。
        if (packageName == "tv.danmaku.bili" && getVersionCode(packageName) >= 9230000) {
            runCatching {
                val resource = "tv.danmaku.bili.ui.main2.resource"
                val resolverClass = "$resource.CachedResourceResolver".findClassOrNull(mClassLoader)
                    ?: return@runCatching
                val getter = resolverClass.declaredMethods.firstOrNull {
                    it.parameterTypes.isEmpty() &&
                        it.returnType.name == "$resource.MainResourceManager\$TabResponse"
                } ?: return@runCatching
                getter.hookAfterMethod { param ->
                    if (param.hasThrowable()) return@hookAfterMethod
                    purifyTabResponse(param.result)
                }
            }.onFailure { Log.d("JsonHook: 首页 Tab 缓存兜底过滤挂载失败 $it") }
        }

        val searchRankClass = "com.bilibili.search.api.SearchRank".findClassOrNull(mClassLoader)
        val searchGuessClass =
            "com.bilibili.search.api.SearchReferral\$Guess".findClassOrNull(mClassLoader)
        val searchRankV2Class = "com.bilibili.search2.api.SearchRank".findClassOrNull(mClassLoader)
        val searchGuessV2Class = "com.bilibili.search2.api.SearchReferral\$Guess".findClassOrNull(mClassLoader)

        runCatching {
            fastJsonClass?.hookAfterMethod(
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
        }.onFailure { Log.e(it) }

        runCatching {
            fastJsonClass?.hookAfterMethod(
                fastJsonParse,
                String::class.java,
                Type::class.java,
                "com.alibaba.fastjson.parser.Feature[]"
            ) { param ->
                var result = param.result ?: return@hookAfterMethod
                if (result.javaClass == instance.generalResponseClass)
                    result = result.getObjectField("data") ?: return@hookAfterMethod

                when (result.javaClass) {
                    // 浮窗净化改成按视图 id / contentDescription 匹配后，这里只剩「隐藏直播模糊遮罩」
                    // （那条要清接口字段 areaMaskInfo，没有对应的视图规则）
                    biliLiveRoomInfoClass -> {
                        if ("liveMask" in purifyLivePopups)
                            result.setObjectField("areaMaskInfo", null)
                    }
                }
            }
        }.onFailure { Log.e(it) }
    }

    private val tabResponseClass by lazy {
        "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse"
            .findClassOrNull(mClassLoader)
    }

    private val tabClass by lazy {
        "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$Tab"
            .findClassOrNull(mClassLoader)
    }

    /**
     * 已处理过的 TabResponse（按对象身份去重）：同一个对象可能同时经过 6 参 parseObject、
     * CachedResourceResolver.a() 以及后续刷新回调，不能重复重建 bottomItems，否则已隐藏的
     * 底栏项会从设置列表里丢失。
     */
    private val processedTabResponses: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()))

    /**
     * 首页 Tab（顶栏、底栏、游戏中心入口）净化。网络解析与磁盘缓存解析都会调用这里。
     */
    private fun purifyTabResponse(result: Any?) {
        if (result == null || result.javaClass != tabResponseClass) return
        if (!processedTabResponses.add(result)) return

        val data = result.getObjectField("tabData")
        val hides = sPrefs.getStringSet("hided_bottom_items", mutableSetOf())!!

        val bottom = data?.getObjectFieldAs<MutableList<*>?>("bottom")
        if (bottom != null) {
            // 缓存里保存的可能是上一次已经过滤过的底栏：只有拿到完整列表（含被隐藏项）时才清空重建，
            // 否则只补齐/更新条目，避免把已隐藏项从「自定义底栏」设置列表里丢掉。
            val completeList = hides.isEmpty() || bottom.any { item ->
                val id = item?.getObjectFieldAs<String?>("tabId")
                id != null && hides.contains(id)
            }
            if (completeList) bottomItems.clear()
            bottom.removeAll { item ->
                val uri = item?.getObjectFieldAs<String>("uri")
                val id = item?.getObjectFieldAs<String>("tabId")
                val showing = id !in hides
                val existing = bottomItems.firstOrNull { it.id == id }
                if (existing != null) {
                    existing.showing = showing
                } else {
                    bottomItems.add(
                        BottomItem(
                            item?.getObjectFieldAs("name"),
                            uri, id, showing
                        )
                    )
                }
                showing.not()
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

    // region 净化直播间浮窗（视图层）

    /** 命中即隐藏的资源 id（启动时按名字解析成 int，运行期只做 O(1) 查表）。 */
    private val purifyIds = HashSet<Int>()

    /** 命中即隐藏的类简名（有些浮层没有稳定 id，只能按类名认）。 */
    private val purifyClasses = ArrayList<String>()

    /** 命中即隐藏的 contentDescription（lynx 浮层没有 id，但会把容器名塞进 desc）。 */
    private val purifyDescs = HashSet<String>()

    /** 命中即隐藏的文案前缀（系统提示这类列表 item 只能按文案认）。 */
    private val purifyTexts = ArrayList<String>()

    /** 是否勾选了「直播预约」：需要去掉 B 站为预约引导卡预留的弹幕区高度。 */
    @Volatile
    private var purifyAppointment = false

    /** 是否勾选了「右下角浮窗」：需要去掉 B 站为右下浮窗预留的弹幕区右内边距。 */
    @Volatile
    private var purifyVerticalPopup = false

    /** 当前是否在直播间，热路径靠它最快短路。 */
    @Volatile
    private var inLiveRoom = false

    private var liveActivityRef: WeakReference<Activity>? = null

    /** 正在隐藏时置位，避免 setVisibility hook 递归。 */
    private var purifying = false

    private val uiHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 已经藏掉的槽位（弱引用）：B 站刷新时会把它重新置 VISIBLE，要再按回去。 */
    private val hiddenSlots: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 送人气票的图标 id：它外面那格空槽位要跟着一起清掉。 */
    private val giftIconId by lazy { runCatching { getResId("iv_gift_icon", "id") }.getOrDefault(0) }

    /** 底部操作栏（横排 LinearLayout）的 id。 */
    private val bottomBarId by lazy { runCatching { getResId("ll_bottom_area", "id") }.getOrDefault(0) }

    /** 弹幕列表外层 LinearLayout：B 站会把右下浮窗的宽度写成它的 paddingRight。 */
    private val danmakuListAreaId by lazy {
        runCatching { getResId("danmaku_list_area", "id") }.getOrDefault(0)
    }

    /** 弹幕区（InteractionBarrageView）：B 站会按预约引导卡高度把它压矮。 */
    private val brandAnimContainerId by lazy {
        runCatching { getResId("brand_anim_container", "id") }.getOrDefault(0)
    }

    /** 右侧运营位里的横排 chronos 浮窗；它还在显示时不能收掉弹幕区右内边距。 */
    private val horizontalContainerId by lazy {
        runCatching { getResId("horizontal_container", "id") }.getOrDefault(0)
    }

    /** 互动区根容器（LiveInteractionMaskView）。 */
    private val interactionContainerId by lazy {
        runCatching { getResId("interaction_container", "id") }.getOrDefault(0)
    }

    /** 直播预约引导卡高度 hook 是否挂上（没挂上时用兜底恢复弹幕区高度）。 */
    private var chronosHeightHookInstalled = false

    /** 弹幕区默认右内边距 = 40dp - LiveKvUtils 的 extendRight。 */
    private val extendRightDp by lazy {
        runCatching {
            val kvClass = "com.bilibili.bililive.tec.kvfactory.LiveKvUtils"
                .findClassOrNull(mClassLoader) ?: return@runCatching 0
            val instance = kvClass.getField("INSTANCE").get(null) ?: return@runCatching 0
            val expansion = kvClass.getMethod("getInteractionAreaExpansion").invoke(instance)
                ?: return@runCatching 0
            (expansion.javaClass.getMethod("getExtendRight").invoke(expansion) as? Int) ?: 0
        }.getOrDefault(0)
    }

    /** 进入直播间才安装的临时 hook，离开时卸载。 */
    private val purifyHooks = ArrayList<XC_MethodHook.Unhook>()

    private fun startLivePopupPurify(selected: Set<String>) {
        if (selected.isEmpty()) return
        purifyAppointment = "appointment" in selected
        purifyVerticalPopup = "verticalPopup" in selected
        selected.forEach { applyPurifyRule(it) }
        if (purifyIds.isEmpty() && purifyClasses.isEmpty() &&
            purifyDescs.isEmpty() && purifyTexts.isEmpty()
        ) return

        Log.d(
            "[LivePurify] 视图层净化启用：" +
                    "${purifyIds.size} 个 id / ${purifyClasses.size} 个类 / " +
                    "${purifyDescs.size} 个 desc / ${purifyTexts.size} 个文案"
        )

        hookPurifyLifecycle()
        hookPurifyWindowAddView()
        if (purifyVerticalPopup) hookDanmakuRightPadding()
        if (purifyAppointment) hookChronosGuideHeight()
    }

    /**
     * 隐藏右下角浮窗后，B 站仍按浮窗/大卡片的显示状态给 `danmaku_list_area`
     * 预留右内边距（`FK.g.f()` → `PaddingUtilsKt.setPaddingRight`），导致弹幕右侧
     * 出现一大块空白。这里拦截该工具方法，把弹幕区的右内边距还原成默认值；
     * 右侧横排 chronos 浮窗还在显示时保持原样。
     */
    private fun hookDanmakuRightPadding() {
        runCatching {
            val cls = "com.bilibili.app.comm.list.widget.utils.PaddingUtilsKt"
                .findClassOrNull(mClassLoader) ?: return@runCatching
            cls.hookAfterMethod(
                "setPaddingRight",
                View::class.java,
                Int::class.javaPrimitiveType!!
            ) { param ->
                if (!purifyVerticalPopup) return@hookAfterMethod
                val view = param.args.getOrNull(0) as? View ?: return@hookAfterMethod
                if (danmakuListAreaId == 0 || view.id != danmakuListAreaId) {
                    return@hookAfterMethod
                }
                applyDanmakuRightPadding(view)
            }
        }.onFailure { Log.d("[LivePurify] 跳过弹幕区右内边距 hook: $it") }
    }

    /**
     * 隐藏「直播预约」引导卡后，B 站仍按引导卡高度压缩弹幕区高度
     * 9.8 使用 Fd，9.23 使用 Of。仅匹配无参整型高度方法。
     */
    private fun hookChronosGuideHeight() {
        runCatching {
            val cls = "com.bilibili.bililive.room.ui.chronosguidecard.service.LiveRoomChronosGuideServiceImpl"
                .findClassOrNull(mClassLoader) ?: return@runCatching
            val height = cls.declaredMethods.singleOrNull {
                (it.name == "Fd" || it.name == "Of") &&
                    it.parameterTypes.isEmpty() && it.returnType == Int::class.javaPrimitiveType
            } ?: return@runCatching
            val unhook = height.hookBeforeMethod { param ->
                param.result = 0
            }
            chronosHeightHookInstalled = unhook != null
            Log.d("[LivePurify] 直播预约引导卡高度接管：${chronosHeightHookInstalled}")
        }.onFailure { Log.d("[LivePurify] 跳过直播预约引导卡高度 hook: $it") }
    }

    private fun applyDanmakuRightPadding(area: View) {
        if (hasVisibleRightBanner(area.rootView)) return
        val target = defaultDanmakuRightPadding(area)
        if (area.paddingRight == target) return
        runCatching {
            area.setPadding(area.paddingLeft, area.paddingTop, target, area.paddingBottom)
        }
    }

    private fun defaultDanmakuRightPadding(area: View): Int {
        val dp = (40 - extendRightDp).coerceAtLeast(0)
        return (dp * area.resources.displayMetrics.density + 0.5f).toInt()
    }

    /** 右侧横排 chronos 浮窗还在显示时，弹幕区仍需要给它留位置。 */
    private fun hasVisibleRightBanner(root: View): Boolean {
        if (horizontalContainerId == 0) return false
        val horizontal = runCatching { root.findViewById<View>(horizontalContainerId) }
            .getOrNull() ?: return false
        return horizontal.visibility == View.VISIBLE && !isBlankSubtree(horizontal)
    }

    /** 视图层兜底：B 站直接 setPadding / 改高度时，把被隐藏浮窗占用的空间收回来。 */
    private fun fixPurifiedLayout(root: View) {
        if (purifyVerticalPopup && danmakuListAreaId != 0) {
            val area = runCatching { root.findViewById<View>(danmakuListAreaId) }.getOrNull()
            if (area != null) applyDanmakuRightPadding(area)
        }
        // Fd() hook 没挂上时的兜底：恢复弹幕区高度，避免预约引导卡位置留白
        if (purifyAppointment && !chronosHeightHookInstalled && brandAnimContainerId != 0) {
            val brand = runCatching { root.findViewById<View>(brandAnimContainerId) }
                .getOrNull() ?: return
            val lp = brand.layoutParams ?: return
            if (lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                brand.layoutParams = lp
            }
        }
    }

    private fun applyPurifyRule(key: String) {
        val rule = PURIFY_RULES[key] ?: return
        rule.ids.forEach { name ->
            val id = runCatching { getResId(name, "id") }.getOrDefault(0)
            if (id != 0) purifyIds.add(id)
        }
        purifyClasses.addAll(rule.classes)
        purifyDescs.addAll(rule.descs)
        purifyTexts.addAll(rule.texts)
    }

    /** 有稳定标识的浮层：id / 类名 / contentDescription 三选一命中。 */
    private fun purifyMatchesIdentity(view: View): Boolean {
        val id = view.id
        if (id != View.NO_ID && purifyIds.contains(id)) return true
        if (purifyClasses.isNotEmpty()) {
            val name = view.javaClass.name
            if (purifyClasses.any { name.endsWith(".$it") }) return true
        }
        if (purifyDescs.isNotEmpty()) {
            val desc = runCatching { view.contentDescription?.toString() }.getOrNull()
            if (desc != null && purifyDescs.contains(desc)) return true
        }
        return false
    }

    /** 没有 id 的列表 item（系统提示）：只能按文案前缀认。 */
    private fun purifyMatchesText(view: View): Boolean {
        if (purifyTexts.isEmpty()) return false
        val text = (view as? TextView)?.text?.toString() ?: return false
        return purifyTexts.any { text.startsWith(it) }
    }

    /** 文案命中的是里层 TextView，往上找到列表 item（RecyclerView 的直接子 View）再整条隐藏。 */
    private fun purifyItemOf(view: View): View {
        var current = view
        repeat(4) {
            val parent = current.parent as? View ?: return view
            if (parent.javaClass.name.endsWith("RecyclerView")) return current
            current = parent
        }
        return view
    }

    private fun hookPurifyLifecycle() {
        Activity::class.java.hookAfterMethod("onResume") { param ->
            (param.thisObject as? Activity)?.let { onLiveRoomResume(it) }
        }
        Activity::class.java.hookBeforeMethod("onPause") { param ->
            (param.thisObject as? Activity)?.let { onLiveRoomPause(it) }
        }
        // 兜底：某些版本房间页不回调 super.onResume，直接挂到房间 Activity 声明的方法上。
        // 9.23 的 LiveRoomActivityV3 不重写 onResume，exact hook 会抛 NoSuchMethodError；
        // 只挂它自己声明的方法（继承来的由上面的 Activity 全局 hook 覆盖）。
        instance.liveRoomActivityClass?.let { cls ->
            runCatching {
                cls.declaredMethods.firstOrNull {
                    it.name == "onResume" && it.parameterTypes.isEmpty()
                }?.hookAfterMethod { param ->
                    (param.thisObject as? Activity)?.let { onLiveRoomResume(it) }
                }
                cls.declaredMethods.firstOrNull {
                    it.name == "onPause" && it.parameterTypes.isEmpty()
                }?.hookBeforeMethod { param ->
                    (param.thisObject as? Activity)?.let { onLiveRoomPause(it) }
                }
            }
        }
    }

    private fun onLiveRoomResume(activity: Activity) {
        if (!isLiveRoomActivity(activity)) return
        if (inLiveRoom && liveActivityRef?.get() === activity) return
        inLiveRoom = true
        val room = WeakReference(activity)
        liveActivityRef = room
        installPurifyHooks()
        // 直播间是分帧 inflate 的，多扫几个时间点，晚出现的浮层也能被藏掉
        listOf(300L, 800L, 1500L, 3000L, 6000L, 10000L).forEach { delay ->
            uiHandler.postDelayed({
                val active = room.get() ?: return@postDelayed
                if (liveActivityRef === room && !active.isFinishing && !active.isDestroyed)
                    purifyTree(active)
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
        cleanupGiftSlot(root)
        fixPurifiedLayout(root)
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
        val target = when {
            purifyMatchesIdentity(view) -> view
            // 系统提示：命中的是里层 TextView，要连它所在的列表 item 一起藏
            purifyMatchesText(view) -> purifyItemOf(view)
            else -> return
        }
        purifying = true
        try {
            val previousVisibility = target.visibility
            if (previousVisibility == View.GONE) return
            val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
                ?: view.javaClass.simpleName
            Log.dThrottled("live-hidden-$name", "[LivePurify] hidden=$name")
            target.visibility = View.GONE
            // 列表 item 只置 GONE 仍会占着原位（RecyclerView 量高时不看 visibility），
            // 顺手把高度和上下间距归零，弹幕区才不会留一条空白
            if ((target.parent as? View)?.javaClass?.name?.endsWith("RecyclerView") == true) {
                collapseItem(target, previousVisibility)
            }
        } catch (t: Throwable) {
            Log.e("[LivePurify] 隐藏失败：$t")
        } finally {
            purifying = false
        }
    }

    /**
     * 清掉「送人气票」那格槽位（`ll_bottom_area` 的直接子 View）。
     *
     * 4.json：底栏剩下 `FrameLayout 119x119 > LinearLayout > ViewGroup`，图标已经不在了，
     * 三层空壳照样占着 119 宽。只藏图标不够，横排 LinearLayout 是按槽位量宽的。
     *
     *  1. 槽位子树里能找到 `iv_gift_icon`（GONE 也在树里）→ 藏那一格；
     *  2. 图标整个没建出来 → 认「无 id 的 FrameLayout 且整棵子树没有可见内容」那格。
     *     底栏其它格子要么是 ImageView、要么带 id（输入框 / 送礼 / 清晰度），不会误伤。
     *
     * 只在「右下角送人气票」勾选时执行（giftIconId 进了 purifyIds）。
     */
    private fun cleanupGiftSlot(root: View) {
        if (giftIconId == 0 || bottomBarId == 0) return
        if (!purifyIds.contains(giftIconId)) return
        val bar = runCatching { root.findViewById<ViewGroup>(bottomBarId) }.getOrNull() ?: return
        val slot = findGiftSlot(bar) ?: return
        if (hiddenSlots.add(slot)) Log.d("[LivePurify] 清掉底栏送人气票的空槽位")
        if (slot.visibility != View.GONE) {
            purifying = true
            try {
                slot.visibility = View.GONE
            } finally {
                purifying = false
            }
        }
    }

    private fun findGiftSlot(bar: ViewGroup): View? {
        for (i in 0 until bar.childCount) {
            val child = runCatching { bar.getChildAt(i) }.getOrNull() ?: continue
            val icon = runCatching { child.findViewById<View>(giftIconId) }.getOrNull()
            if (icon != null) return child
        }
        // 图标整个没建出来：退一步认那格空壳
        for (i in 0 until bar.childCount) {
            val child = runCatching { bar.getChildAt(i) }.getOrNull() ?: continue
            if (child.id != View.NO_ID) continue
            if (!child.javaClass.name.endsWith("FrameLayout")) continue
            if (isBlankSubtree(child)) return child
        }
        return null
    }

    /** 整棵子树里有没有「看得见的内容」：可见的叶子算有，可见的空容器不算。 */
    private fun isBlankSubtree(view: View): Boolean {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = runCatching { view.getChildAt(i) }.getOrNull() ?: continue
                if (child.visibility == View.VISIBLE && !isBlankSubtree(child)) return false
            }
            return true
        }
        return view.visibility != View.VISIBLE
    }

    private fun collapseItem(view: View, previousVisibility: Int) {
        val params = view.layoutParams ?: return
        val margin = params as? ViewGroup.MarginLayoutParams
        if (params.height == 0 && (margin == null || (margin.topMargin == 0 && margin.bottomMargin == 0))) return
        // 回收前恢复宿主的布局，避免下一条普通弹幕继承零高度。
        val previousHeight = params.height
        val minimum = view.minimumHeight
        val top = margin?.topMargin ?: 0
        val bottom = margin?.bottomMargin ?: 0
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                val previousGuard = purifying
                purifying = true
                try {
                    if (v.layoutParams === params && params.height == 0) {
                        params.height = previousHeight
                        margin?.topMargin = top
                        margin?.bottomMargin = bottom
                    }
                    if (v.minimumHeight == 0) v.minimumHeight = minimum
                    if (v.visibility == View.GONE) v.visibility = previousVisibility
                } finally {
                    purifying = previousGuard
                }
            }
        })
        params.height = 0
        if (margin != null) {
            margin.topMargin = 0
            margin.bottomMargin = 0
        }
        view.layoutParams = params
        if (view.minimumHeight != 0) view.minimumHeight = 0
        view.requestLayout()
        (view.parent as? View)?.requestLayout()
    }

    private fun installPurifyHooks() {
        if (purifyHooks.isNotEmpty()) return

        // 9.23 部分提示在 addView 后才绑定，下一帧再次核对窗口和文字，避免误伤复用行。
        if (purifyTexts.isNotEmpty() && packageName == "tv.danmaku.bili" &&
            getVersionCode(packageName) == 9230300) {
            TextView::class.java.getDeclaredMethod(
                "setText", CharSequence::class.java, TextView.BufferType::class.java
            ).hookAfterMethod { param ->
                if (!inLiveRoom || purifying) return@hookAfterMethod
                val value = param.args[0] as? CharSequence ?: return@hookAfterMethod
                if (purifyTexts.none { value.startsWith(it) }) return@hookAfterMethod
                val label = param.thisObject as? TextView ?: return@hookAfterMethod
                val room = liveActivityRef ?: return@hookAfterMethod
                label.post {
                    if (inLiveRoom && liveActivityRef === room && label.isAttachedToWindow &&
                        label.rootView === room.get()?.window?.decorView && purifyMatchesText(label))
                        purifyHide(label)
                }
            }?.let { purifyHooks.add(it) }
        }

        // 被选中控件再次被置为 VISIBLE 时立刻改回 GONE
        runCatching {
            View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType!!)
                .hookMethod(object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (purifying || !inLiveRoom) return
                        if (param.args[0] as? Int != View.VISIBLE) return
                        val view = param.thisObject as? View ?: return
                        // 底栏槽位本身没有 id，规则匹配不到它，单独按集合拦住
                        if (view in hiddenSlots) {
                            purifying = true
                            try {
                                view.visibility = View.GONE
                            } finally {
                                purifying = false
                            }
                            return
                        }
                        // 命中规则就再藏一次（purifyHide 内部自己判断，文案型规则也走这里）
                        purifyHide(view)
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
                            // 弹幕区/互动区刚挂上来时同步收掉被隐藏浮窗预留的空间
                            if (purifyVerticalPopup || purifyAppointment) {
                                val id = view.id
                                if (id != View.NO_ID && (id == danmakuListAreaId ||
                                            id == brandAnimContainerId || id == interactionContainerId)
                                ) {
                                    fixPurifiedLayout(view.rootView)
                                }
                            }
                            // 只在「直接加进底栏」时清槽位，弹幕那种高频 addView 不参与
                            val parent = param.thisObject as? View
                            if (parent != null && bottomBarId != 0 && parent.id == bottomBarId) {
                                cleanupGiftSlot(parent)
                            }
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

    private class PurifyRule(
        val ids: List<String> = emptyList(),
        val classes: List<String> = emptyList(),
        val descs: List<String> = emptyList(),
        val texts: List<String> = emptyList(),
    )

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
