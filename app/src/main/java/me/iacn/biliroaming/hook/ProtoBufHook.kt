package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class ProtoBufHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {
        fun Any.removeCmdDms() {
            // 仅移除目标字段，保留新版协议中的字幕及其它未知字段。
            callMethodOrNull("clearActivityMeta")
            callMethodOrNull("clearCommand")
        }
    }

    private val mainListReplyClass by Weak { "com.bapis.bilibili.main.community.reply.v1.MainListReply" from mClassLoader }
    private val emptyPageV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.EmptyPage" from mClassLoader }
    private val textV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.EmptyPage\$Text" from mClassLoader }
    private val textStyleV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.TextStyle" from mClassLoader }
    private val videoGuideClass by Weak { "com.bapis.bilibili.app.view.v1.VideoGuide" from mClassLoader }


    private val unlockPlayLimit = sPrefs.getBoolean("play_arc_conf", false)
    private val blockCommentGuide = sPrefs.getBoolean("block_comment_guide", false)
    private val disableMainPageStory = sPrefs.getBoolean("disable_main_page_story", false)

    // 以下为隐藏功能配置
    private val hidden = sPrefs.getBoolean("hidden", false)

    private val removeHonor = hidden && sPrefs.getBoolean("remove_video_honor", false)
    private val removeUgcSeason = hidden && sPrefs.getBoolean("remove_video_UgcSeason", false)
    private val removeCmdDms = hidden && sPrefs.getBoolean("remove_video_cmd_dms", false)
    private val removeUpVipLabel = hidden && sPrefs.getBoolean("remove_up_vip_label", false)

    // 搜索过滤
    private val searchFilterUid = run {
        sPrefs.getStringSet("search_filter_keyword_uid", null)
            ?.mapNotNull { it.toLongOrNull() }.orEmpty()
    }
    private val searchFilterContents = run {
        sPrefs.getStringSet("search_filter_keyword_content", null).orEmpty()
    }
    private val searchFilterContentRegexes by lazy { searchFilterContents.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val searchFilterContentRegexMode = sPrefs.getBoolean("search_filter_content_regex_mode", false)
    private val searchFilterUpNames = run {
        sPrefs.getStringSet("search_filter_keyword_upname", null).orEmpty()
    }
    private val searchRemoveRelatePromote = sPrefs.getBoolean("search_filter_remove_relate_promote", false)

    // 评论过滤
    private val commentFilterBlockAtComment = sPrefs.getBoolean("comment_filter_block_at_comment", false)
    private val commentFilterAtUid = run {
        sPrefs.getStringSet("comment_filter_keyword_at_uid", null)
            ?.mapNotNull { it.toLongOrNull() }.orEmpty()
    }
    private val commentFilterContents = run {
        sPrefs.getStringSet("comment_filter_keyword_content", null).orEmpty()
    }
    private val commentFilterContentRegexes by lazy { commentFilterContents.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val commentFilterContentRegexMode = sPrefs.getBoolean("comment_filter_content_regex_mode", false)
    private val commentFilterAtUpNames = run {
        sPrefs.getStringSet("comment_filter_keyword_at_upname", null).orEmpty()
    }
    private val targetCommentAuthorLevel = sPrefs.getLong("target_comment_author_level", 0L)
    private val blockCommentGoods = sPrefs.getBoolean("block_comment_goods", false)
    private val blockCommentOpSearch = sPrefs.getBoolean("block_comment_op_search", false)

    private val purifySearch = hidden && sPrefs.getBoolean("purify_search", false)
    private val purifyCity = hidden && sPrefs.getBoolean("purify_city", false)
    private val purifyCampus = hidden && sPrefs.getBoolean("purify_campus", false)

    private val blockLiveOrder = hidden && sPrefs.getBoolean("block_live_order", false)
    private val blockWordSearch = hidden && sPrefs.getBoolean("block_word_search", false)
    private val blockModules = hidden && sPrefs.getBoolean("block_modules", false)
    private val blockUpperRecommendAd = sPrefs.getBoolean("block_upper_recommend_ad", false)
    private val blockVideoComment = hidden && sPrefs.getBoolean("block_video_comment", false)
    private val isPink923 = packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300
    // 旧版布尔键已没有对应入口。只有用户尚未在新版菜单做过选择时才读取它。
    private fun videoOption(key: String, legacy: String): Boolean {
        if (isPink923 && sPrefs.contains(key)) return hidden && sPrefs.getBoolean(key, false)
        return (hidden && sPrefs.getBoolean(key, false)) || sPrefs.getBoolean(legacy, false)
    }
    private val blockActivityTab = videoOption("purify_video_mention", "block_activity_tab")
    private val blockFanGuide = sPrefs.getBoolean("block_fan_guide", false)
    private val blockDmFeedback = sPrefs.getBoolean("block_dm_feedback", false)
    private val blockActivityLabel = sPrefs.getBoolean("block_activity_label", false)
    private val removeVideoPopups = sPrefs.getBoolean("remove_video_popups", false)
    private val hideMentions = blockActivityTab ||
        (removeVideoPopups && (!isPink923 || !sPrefs.contains("purify_video_mention")))
    private val blockCommentRating = sPrefs.getBoolean("block_comment_rating", false)
    private val blockCommentFeedback = sPrefs.getBoolean("block_comment_feedback", false)
    private val removeElecButton = videoOption("purify_video_charge", "remove_elec_button")
    private val blockViewPageAds = sPrefs.getBoolean("block_view_page_ads", false)


    override fun startHook() {

        hookMossView()

        if (hidden && (purifyCity || purifyCampus)) {
            listOf(
                "com.bapis.bilibili.app.dynamic.v1.DynTabReply",
                "com.bapis.bilibili.app.dynamic.v2.DynTabReply"
            ).forEach { clazz ->
                clazz.hookAfterMethod(
                    mClassLoader,
                    "getDynTabList"
                ) { param ->
                    param.result = (param.result as List<*>).filterNot {
                        purifyCity && it?.callMethodAs<Long>("getCityId") != 0L
                                || purifyCampus && it?.callMethodAs<String>("getAnchor") == "campus"
                    }
                }
            }
        }

        if (hidden && removeCmdDms) {
            if (isPink923) {
                // Kotlin 模型不经过旧 DmViewReply 的 clearCommand，单独处理指令列表。
                "com.bapis.bilibili.community.service.dm.v1.KCommand".findClassOrNull(mClassLoader)
                    ?.declaredMethods?.singleOrNull {
                        it.name == "getCommandDms" && it.parameterTypes.isEmpty() &&
                            it.returnType == List::class.java
                    }?.hookAfterMethod { param ->
                        if (!param.hasThrowable() && (param.result as? List<*>)?.isNotEmpty() == true) {
                            param.result = emptyList<Any>()
                            Log.dThrottled("cmd-k", "CmdDms: filtered KCommand")
                        }
                    }
            }
            for (service in listOfNotNull(instance.viewMossClass, instance.viewUniteMossClass)) {
                val prefix = service.name.substringBeforeLast('.')
                fun clean(reply: Any?, async: Boolean) {
                    if (reply == null || reply.javaClass.name != "$prefix.ViewProgressReply") return
                    if (prefix.endsWith(".viewunite.v1")) {
                        reply.callMethodOrNull("clearDm")
                        if (reply.callMethodOrNull("hasVideoGuide") == true)
                            reply.callMethodOrNull("getVideoGuide")?.callMethodOrNull("clearContractCard")
                    } else {
                        reply.callMethodOrNull("setVideoGuide", videoGuideClass?.new())
                    }
                    Log.dThrottled("progress-$async", "CmdDms: progress async=$async")
                }
                for (method in service.declaredMethods) {
                    val types = method.parameterTypes
                    if (types.firstOrNull()?.name != "$prefix.ViewProgressReq") continue
                    if (types.size == 1 && method.returnType.name == "$prefix.ViewProgressReply") {
                        method.hookAfterMethod { if (!it.hasThrowable()) clean(it.result, false) }
                    } else if (isPink923 && method.name == "viewProgress" && types.size == 2 &&
                        types[1] == instance.mossResponseHandlerClass) {
                        method.hookBeforeMethod { param ->
                            val handler = param.args[1] ?: return@hookBeforeMethod
                            param.args[1] = handler.mossResponseHandlerProxy { reply ->
                                runCatching { clean(reply, true) }.onFailure { Log.e(it) }
                            }
                        }
                    }
                }
            }
            instance.viewMossClass?.replaceMethod(
                if (instance.useNewMossFunc) "executeTFInfo" else "tFInfo",
                "com.bapis.bilibili.app.view.v1.TFInfoReq"
            ) { null }
            instance.dmMossClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeDmView" else "dmView",
                instance.dmViewReqClass,
            ) { it.result?.removeCmdDms() }
        }
        if (hidden && purifySearch) {
            "com.bapis.bilibili.app.interfaces.v1.SearchMoss".hookAfterMethod(
                mClassLoader,
                if (instance.useNewMossFunc) "executeDefaultWords" else "defaultWords",
                "com.bapis.bilibili.app.interfaces.v1.DefaultWordsReq"
            ) { param ->
                param.result = null
            }
        }
        if (hidden && blockWordSearch) {
            // protobuf 的内部 MapFieldLite 可能已冻结，使用只读访问器的过滤副本。
            for (model in listOf("Content", "KContent")) {
                val cls = "com.bapis.bilibili.main.community.reply.v1.$model"
                    .findClassOrNull(mClassLoader) ?: continue
                cls.declaredMethods.filter {
                    (it.name == "getUrlsMap" || it.name == "getUrls") &&
                        it.parameterTypes.isEmpty() && it.returnType == Map::class.java
                }.forEach { method ->
                    method.hookAfterMethod { param ->
                        val urls = param.result as? Map<*, *> ?: return@hookAfterMethod
                        if (urls.isEmpty()) return@hookAfterMethod
                        val kept = urls.filterValues { value ->
                            val link = value?.callMethodOrNullAs<String>("getAppUrlSchema")
                            link == null || !link.startsWith("bilibili://search?") ||
                                android.net.Uri.parse(link).getQueryParameter("from") != "appcommentline_search"
                        }
                        if (kept.size != urls.size) {
                            param.result = kept
                            Log.dThrottled("word-search", "ProtoBufHook: filtered comment search links")
                        }
                    }
                }
            }
        }
        if (hidden && blockModules) {
            "com.bapis.bilibili.app.resource.v1.ModuleMoss".hookAfterMethod(
                mClassLoader,
                if (instance.useNewMossFunc) "executeList" else "list",
                "com.bapis.bilibili.app.resource.v1.ListReq"
            ) {
                it.result?.callMethod("clearPools")
            }
        }
        if (blockUpperRecommendAd) {
            "com.bapis.bilibili.ad.v1.SourceContentDto".from(mClassLoader)
                ?.replaceMethod("getAdContent") { null }
        }
        if (disableMainPageStory) {
            "com.bapis.bilibili.app.distribution.setting.experimental.MultipleTusConfig"
                .from(mClassLoader)?.hookAfterMethod("getTopLeft") { param ->
                    param.result?.runCatchingOrNull {
                        callMethod("clearBadge")
                        callMethod("clearListenBackgroundImage")
                        callMethod("clearListenForegroundImage")
                        callMethod("clearStoryBackgroundImage")
                        callMethod("clearStoryForegroundImage")
                        val tabUrl = "bilibili://root?tab_name=我的"
                        callMethod("getUrl")?.callMethod("setValue", tabUrl)
                        callMethod("getUrlV2")?.callMethod("setValue", tabUrl)
                        callMethod("getGoto")?.callMethod("setValue", "1")
                        callMethod("getGotoV2")?.callMethod("setValue", 1)
                    }
                }
        }
        if (blockVideoComment) {
            "com.bapis.bilibili.main.community.reply.v1.ReplyMoss".hookBeforeMethod(
                mClassLoader,
                if (instance.useNewMossFunc) "executeMainList" else "mainList",
                "com.bapis.bilibili.main.community.reply.v1.MainListReq",
            ) { param ->
                val type = param.args[0].callMethodAs<Long>("getType")
                if (hidden && blockVideoComment && type == 1L) {
                    val reply = mainListReplyClass?.new()?.apply {
                        val subjectControl = "com.bapis.bilibili.main.community.reply.v1.SubjectControl"
                            .findClassOrNull(mClassLoader)?.new() ?: return@hookBeforeMethod
                        callMethod("setSubjectControl", subjectControl)
                        val emptyPage = emptyPageV1Class?.new()?.also {
                            subjectControl?.callMethod("setEmptyPage", it)
                        }
                        emptyPage?.callMethod(
                            "setImageUrl",
                            "https://i0.hdslb.com/bfs/app-res/android/img_holder_forbid_style1.webp"
                        )
                        textV1Class?.new()?.apply {
                            callMethod("setRaw", "评论区已由漫游屏蔽")
                            textStyleV1Class?.new()?.apply {
                                callMethod("setFontSize", 14)
                                callMethod("setTextDayColor", "#FF61666D")
                                callMethod("setTextNightColor", "#FFA2A7AE")
                            }?.let {
                                callMethod("setStyle", it)
                            }
                        }?.let {
                            emptyPage?.callMethod("addTexts", it)
                        }
                    }
                    if (reply != null) param.result = reply
                }
            }
        }
        if (blockCommentGuide || blockCommentOpSearch || blockCommentRating || blockCommentFeedback) {
            hookCommentModules()
        }
        val needSearchFilter = hidden and (searchFilterContents.isNotEmpty() or searchFilterUid.isNotEmpty() or searchFilterUpNames.isNotEmpty()) or searchRemoveRelatePromote
        if (needSearchFilter) {
            instance.searchAllResponseClass?.hookAfterMethod("getItemList") { p ->
                val items = p.result as? List<Any?> ?: return@hookAfterMethod
                p.result = items.filter { item ->
                    val videoCard = item?.getObjectField("cardItem_") ?: return@filter true
                    if (instance.searchVideoCardClass?.isInstance(videoCard) == false) {
                        if (searchRemoveRelatePromote) {
                            if (item.callMethodAs<Boolean>("hasCm")) return@filter false
                            if (item.callMethodAs<Boolean>("hasSpecial")) return@filter false
                        }
                        return@filter true
                    }
                    if (videoCard.getLongField("mid_") in searchFilterUid) return@filter false
                    if (videoCard.getObjectFieldAs<String>("author_") in searchFilterUpNames) return@filter false
                    if (searchFilterContentRegexMode) {
                        if (searchFilterContentRegexes.any { it.containsMatchIn(videoCard.getObjectFieldAs<String>("title_")) })
                            return@filter false
                    } else {
                        if (searchFilterContents.any { videoCard.getObjectFieldAs<String>("title_").contains(it) }) return@filter false
                    }
                    true
                }
            }
        }

        val needCommentFilter =
            hidden && (commentFilterBlockAtComment || commentFilterContents.isNotEmpty() || commentFilterAtUid.isNotEmpty() || commentFilterAtUpNames.isNotEmpty() || targetCommentAuthorLevel != 0L || blockCommentGoods)
        if (needCommentFilter) {
            val separator = Regex("\\s+")
            fun keepComment(reply: Any): Boolean {
                if (targetCommentAuthorLevel > 0L) {
                    val level = reply.callMethodOrNull("getMember")?.callMethodOrNull("getLevel") as? Number
                    if (level != null && level.toLong() < targetCommentAuthorLevel) return false
                }
                val content = reply.callMethodOrNull("getContent") ?: return true
                val message = content.callMethodOrNullAs<String>("getMessage").orEmpty()
                if (commentFilterContentRegexMode) {
                    if (commentFilterContentRegexes.any { it.containsMatchIn(message) }) return false
                } else if (commentFilterContents.any { message.contains(it) }) return false
                if (commentFilterBlockAtComment && message.trim().split(separator).all { it.startsWith("@") })
                    return false
                if (blockCommentGoods) {
                    if (reply.callMethodOrNull("hasGoodsCard") == true ||
                        content.callMethodOrNull("hasCardInfo") == true) return false
                    if (content.javaClass.simpleName == "KContent" &&
                        content.callMethodOrNull("getCardInfo") != null) return false
                }
                if (commentFilterAtUpNames.isEmpty() && commentFilterAtUid.isEmpty()) return true
                val mentions = (content.callMethodOrNull("getAtNameToMidMap")
                    ?: content.callMethodOrNull("getAtNameToMid")) as? Map<*, *> ?: return true
                return mentions.keys.none { it in commentFilterAtUpNames } &&
                    mentions.values.none { it in commentFilterAtUid }
            }

            for (version in listOf("v1", "v2")) {
                for (name in listOf("MainListReply", "ReplyInfo", "KMainListReply", "KReplyInfo")) {
                    val cls = "com.bapis.bilibili.main.community.reply.$version.$name"
                        .findClassOrNull(mClassLoader) ?: continue
                    cls.declaredMethods.filter {
                        it.name in setOf("getRepliesList", "getTopRepliesList", "getReplies", "getTopReplies") &&
                            it.parameterTypes.isEmpty() && it.returnType == List::class.java
                    }.forEach { method ->
                        method.hookAfterMethod { param ->
                            val original = param.result as? List<*> ?: return@hookAfterMethod
                            val kept = original.filter { it == null || keepComment(it) }
                            if (kept.size != original.size) param.result = kept
                        }
                    }
                }
            }
        }

        val config = "com.bapis.bilibili.app.distribution"
        fun disableFlag(model: String, getters: Set<String>) {
            for (prefix in listOf("", "K")) {
                val cls = "$config.setting.play.$prefix$model".findClassOrNull(mClassLoader) ?: continue
                for (method in cls.declaredMethods) {
                    if (method.name !in getters || method.parameterTypes.isNotEmpty() ||
                        method.returnType.name != "$config.${prefix}BoolValue") continue
                    val off = if (prefix.isEmpty()) method.returnType.callStaticMethodOrNull("getDefaultInstance")
                        else runCatching { method.returnType.new(false, 0L, false, "") }.getOrNull()
                    if (off != null) method.replaceMethod { off }
                }
            }
        }
        if (sPrefs.getBoolean("disable_segmented_section", false))
            disableFlag("SpecificPlayConfig", setOf("getEnableSegmentedSection"))
        if (sPrefs.getBoolean("replace_story_video", false))
            disableFlag("PlayConfig", setOf("getLandscapeAutoStory", "getShouldAutoStory"))
    }

    private fun hookCommentModules() {
        val root = "com.bapis.bilibili.main.community.reply"
        fun Any.isSearch(): Boolean {
            val type = callMethodOrNull("getType")
            return type?.javaClass?.simpleName == "SEARCH" || type?.toString() == "SEARCH" ||
                callMethodOrNullAs<String>("getLink")?.startsWith("bilibili://search?") == true
        }

        fun cleanGuide(control: Any) {
            if (control.callMethodOrNull("hasEmptyPage") != true) return
            val page = control.callMethodOrNull("getEmptyPage") ?: return
            page.callMethodOrNull("clearLeftButton")
            page.callMethodOrNull("clearRightButton")
            val texts = page.callMethodOrNull("getTextsList") as? List<*> ?: return
            if (texts.size > 1) {
                val first = texts.first() ?: return
                page.callMethod("clearTexts")
                page.callMethod("addTexts", first)
            }
        }

        fun clean(reply: Any, v1: Boolean) {
            if (v1) {
                if (blockCommentRating) reply.callMethodOrNull("clearEsportsGradeCard")
                if (blockCommentFeedback) {
                    reply.callMethodOrNull("clearActivity")
                    reply.callMethodOrNull("clearQoe")
                }
                if (blockCommentOpSearch) {
                    for (field in listOf("Operation", "OperationV2")) {
                        if (reply.callMethodOrNull("get$field")?.isSearch() == true)
                            reply.callMethodOrNull("clear$field")
                    }
                }
            }
            if (!blockCommentGuide) return
            if (!v1) return cleanGuide(reply)
            if (reply.callMethodOrNull("hasSubjectControl") != true) return
            val control = reply.callMethodOrNull("getSubjectControl") ?: return
            control.callMethodOrNull("clearEmptyBackgroundTextPlain")
            control.callMethodOrNull("clearEmptyBackgroundTextHighlight")
            control.callMethodOrNull("clearEmptyBackgroundUri")
            cleanGuide(control)
        }

        // 同步接口需在响应返回后处理。异步接口仅处理 onNext，错误原样传递。
        for ((version, request) in listOf("v1" to "MainList", "v2" to "SubjectDescription")) {
            val v1 = version == "v1"
            if (!v1 && !blockCommentGuide) continue
            val moss = "$root.$version.ReplyMoss".findClassOrNull(mClassLoader) ?: continue
            val req = "$root.$version.${request}Req"
            for (method in moss.declaredMethods) {
                val types = method.parameterTypes
                if (types.firstOrNull()?.name != req) continue
                if (types.size == 1 && method.returnType.name == "$root.$version.${request}Reply") {
                    method.hookAfterMethod { param -> param.result?.let { clean(it, v1) } }
                } else if (types.size == 2 && types[1] == instance.mossResponseHandlerClass) {
                    method.hookBeforeMethod { param ->
                        val handler = param.args[1] ?: return@hookBeforeMethod
                        param.args[1] = handler.mossResponseHandlerProxy { reply ->
                            if (reply != null) runCatching { clean(reply, v1) }
                        }
                    }
                }
            }
        }

        for (model in listOf("MainListReply", "KMainListReply")) {
            val cls = "$root.v1.$model".findClassOrNull(mClassLoader) ?: continue
            for (method in cls.declaredMethods) {
                if (method.parameterTypes.isNotEmpty()) continue
                if (method.name in setOf("getSubjectTopCardsList", "getSubjectTopCards") &&
                    (blockCommentRating || blockCommentOpSearch)) {
                    method.hookAfterMethod { param ->
                        val cards = param.result as? List<*> ?: return@hookAfterMethod
                        val kept = cards.filterNot { card ->
                            if (card == null) return@filterNot false
                            val type = card.callMethodOrNull("getType")
                            val kind = if (type is Enum<*>) type.name else type?.javaClass?.simpleName
                            when (kind) {
                                "OGV_GRADE", "ESPORTS_GRADE" -> blockCommentRating
                                "OPERATION" -> blockCommentOpSearch &&
                                    card.callMethodOrNull("getOperation")?.isSearch() == true
                                else -> false
                            }
                        }
                        if (kept.size != cards.size) param.result = kept
                    }
                }
                if (model != "KMainListReply") continue
                when (method.name) {
                    "getOperation", "getOperationV2" -> if (blockCommentOpSearch)
                        method.hookAfterMethod { if (it.result?.isSearch() == true) it.result = null }
                    "getEsportsGradeCard" -> if (blockCommentRating) method.replaceMethod { null }
                    "getActivity", "getQoe" -> if (blockCommentFeedback) method.replaceMethod { null }
                }
            }
        }
    }

    private fun hookMossView() {
        instance.viewUniteMossClass?.hookAfterMethod(
            "executeView",
            instance.viewUniteReqClass
        ) { param ->
            param.result?.let {
                handleViewReply(it, true)
            }
        }

        instance.viewMossClass?.hookAfterMethod(
            if (instance.useNewMossFunc) "executeView" else "view",
            instance.viewReqClass
        ) { param ->
            param.result?.let {
                handleViewReply(it, false)
            }
        }
    }

    private fun handleViewReply(viewReply: Any, isUnite: Boolean) {
        if (sPrefs.getBoolean("view_diag", false)) {
            runCatching {
                val supplement = viewReply.callMethod("getSupplement")
                val viewBase = viewReply.callMethod("getViewBase")
                Log.d("ProtoBufHook: diag hasCm=${viewReply.callMethodAs<Boolean>("hasCm")} " +
                        "cm=${viewReply.callMethod("getCm")?.javaClass?.name} " +
                        "supplement=${supplement?.javaClass?.name} " +
                        "supplementUrl=${runCatching { supplement?.callMethodAs<String>("getTypeUrl") }.getOrNull()} " +
                        "viewBase=${viewBase?.javaClass?.name} " +
                        "activityResource=${viewBase?.callMethod("getActivityResource")?.javaClass?.name}")
                val tab = viewReply.callMethod("getTab")
                val modules = tab?.callMethodAs<List<Any>>("getTabModuleList").orEmpty()
                modules.forEachIndexed { i, m ->
                    Log.d("ProtoBufHook: diag tab[$i] ${m.javaClass.simpleName} type=${m.callMethod("getTabType")}")
                }
                val intro = modules.firstOrNull { it.callMethodAs<Boolean>("hasIntroduction") }
                    ?.callMethod("getIntroduction")
                intro?.callMethodAs<List<Any>>("getModulesList")?.forEachIndexed { i, m ->
                    val case = runCatching { m.callMethod("getDataCase")?.toString() }.getOrNull()
                    Log.d("ProtoBufHook: diag intro[$i] case=$case")
                }
            }.onFailure { Log.e("view diag: $it") }
        }
        val aid = viewReply.callMethod("getArc")
            ?.callMethodAs("getAid") ?: -1L
        val like = viewReply.callMethod("getReqUser")
            ?.callMethodAs("getLike") ?: -1

        if (aid > 0 && like != -1) {
            AutoLikeHook.detail = aid to like
        }

        BangumiPlayUrlHook.qnApplied.set(false)

        // 视频详情页荣誉卡片
        fun Any.hasModule(name: String) = callMethodOrNull(name) == true
        fun Any.isHonor() = removeHonor && hasModule("hasHonor")

        // 视频详情页活动卡片(含会员购等), 区分于视频下方推荐处的广告卡片
        fun Any.isActivityEntranceModule() = blockViewPageAds && hasModule("hasActivityEntranceModule")

        // 视频详情页直播预约卡片
        fun Any.isLiveOrder() = blockLiveOrder && hasModule("hasLiveOrder")

        // 视频下方分集列表
        fun Any.isUgcSeason() = removeUgcSeason && hasModule("hasUgcSeason")

        fun Any.isLikeComment() = blockCommentGuide && hasModule("hasLikeComment")
        fun Any.isLiveReserve() = blockActivityTab && (
                hasModule("hasActivityReserve") || hasModule("hasOgvLiveReserve") ||
                        hasModule("hasActivityGuidanceBar"))
        fun Any.isFanGuide() = blockFanGuide && (
                hasModule("hasAttentionRecommend") || hasModule("hasFollowLayer"))
        fun Any.isDmFeedback() = blockDmFeedback && hasModule("hasLikeComment")
        fun Any.isActivityLabel(): Boolean {
            if (!blockActivityLabel) return false
            // HeadLine 同时承载标题内容和标签。只能清理已存在的标签，不能删除整个模块。
            if (hasModule("hasHeadLine")) {
                val headline = callMethodOrNull("getHeadLine")
                if (headline?.callMethodOrNull("hasLabel") == true) headline.callMethodOrNull("clearLabel")
                return false
            }
            return hasModule("hasSpecialTag")
        }
        fun Any.isVideoMentions() = hideMentions && hasModule("hasVideoMentions")
        fun Any.isPopup() = removeVideoPopups && (
                hasModule("hasDeliveryData") || hasModule("hasBanner") ||
                        hasModule("hasActivityIframe") || hasModule("hasKingPosition") ||
                        hasModule("hasMerchandise"))

        fun MutableList<Any>.filter() = removeAll {
            it.isActivityEntranceModule() || it.isHonor() || it.isLiveOrder() || it.isUgcSeason() ||
                    it.isLikeComment() || it.isLiveReserve() || it.isFanGuide() ||
                    it.isDmFeedback() || it.isActivityLabel() || it.isPopup() || it.isVideoMentions()
        }

        if (isUnite) {
            if (removeElecButton) {
                runCatching {
                    viewReply.callMethod("getReqUser")?.apply {
                        callMethod("clearElecPlusBtn")
                        callMethod("clearChargingPlus")
                    }
                    Log.d("ProtoBufHook: 已清理充电按钮数据")
                }.onFailure { Log.e(it) }
            }
            if (blockViewPageAds) {
                viewReply.callMethod("clearCm")
            }
            if (blockViewPageAds || removeVideoPopups) {
                runCatching {
                    viewReply.callMethod("getViewBase")?.callMethod("clearActivityResource")
                    Log.d("ProtoBufHook: 已清理 ViewBase 活动资源")
                }
                runCatching {
                    val tabModules = viewReply.callMethod("getTab")
                        ?.callMethodAs<List<Any>>("getTabModuleList").orEmpty()
                    val introModules = tabModules.firstOrNull {
                        it.callMethodAs<Boolean>("hasIntroduction")
                    }?.callMethod("getIntroduction")
                        ?.callMethodAs<List<Any>>("getModulesList").orEmpty()
                    val relatesModule = introModules.firstOrNull {
                        it.callMethodAs<Boolean>("hasRelates")
                    } ?: return@runCatching
                    val relates = relatesModule.callMethod("getRelates") ?: return@runCatching
                    relates.callMethod("ensureCardsIsMutable")
                    val cards = relates.callMethodAs<MutableList<Any>>("getCardsList")
                    val before = cards.size
                    cards.removeAll {
                        it.hasModule("hasCm") || it.hasModule("hasCmStock") ||
                                it.hasModule("hasGame") || it.hasModule("hasCourse") ||
                                it.hasModule("hasSpecial")
                    }
                    Log.d("ProtoBufHook: 相关推荐广告过滤 ${before - cards.size}/${before}")
                }.onFailure { Log.e(it) }
            }

            if (hidden && removeUpVipLabel) {
                viewReply.callMethod("getOwner")?.callMethod("getVip")?.callMethod("clearLabel")
            }

            viewReply.callMethod("getTab")?.run {
                callMethod("ensureTabModuleIsMutable")
                val tabModuleList = callMethodAs<MutableList<Any>>("getTabModuleList")
                // 评论审查报告与评论页签的可见性无关。
                if (blockVideoComment) {
                    tabModuleList.removeAll {
                        it.callMethodAs("hasReply")
                    }
                }
                if (!(blockCommentGuide || blockLiveOrder || blockViewPageAds || removeHonor || removeUgcSeason ||
                            blockActivityTab || blockFanGuide || blockDmFeedback ||
                            blockActivityLabel || removeVideoPopups)) return@run
                tabModuleList.firstOrNull { it.callMethod("hasIntroduction") == true }?.let {
                    it.callMethodAs<Any>("getIntroduction").run {
                        callMethod("ensureModulesIsMutable")
                        callMethodAs<MutableList<Any>>("getModulesList").filter()
                    }
                }
                if (blockCommentGuide) {
                    tabModuleList.firstOrNull { it.callMethod("hasReply") == true }?.let { tabModule ->
                        tabModule.callMethod("getReply")?.callMethod("getReplyStyle")
                            ?.callMethod("clearBadgeType")
                    }
                }
            }

            return
        }

        if (unlockPlayLimit)
            viewReply.callMethod("getConfig")?.callMethod("setShowListenButton", true)
        if (blockCommentGuide) {
            viewReply.runCatchingOrNull {
                callMethod("getLikeCustom")
                    ?.callMethod("clearLikeComment")
                callMethod("getReplyPreface")
                    ?.callMethod("clearBadgeType")
            }
        }

        if (hidden && removeHonor) {
            viewReply.callMethod("clearHonor")
        }
        if (hidden && removeUgcSeason) {
            viewReply.callMethod("clearUgcSeason")
        }
        if (hidden && blockLiveOrder) {
            viewReply.callMethod("clearLiveOrderInfo")
        }
        if (hidden && removeUpVipLabel) {
            viewReply.callMethod("getOwnerExt")?.callMethod("getVip")?.callMethod("clearLabel")
        }
    }
}
