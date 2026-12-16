package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class ProtoBufHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {
        fun Any.removeCmdDms() {
            callMethod("clearActivityMeta")
            runCatchingOrNull {
                callMethod("clearCommand")
            }
            setObjectField("unknownFields", instance.unknownFieldSetLiteInstance)
        }
    }

    private val mainListReplyClass by Weak { "com.bapis.bilibili.main.community.reply.v1.MainListReply" from mClassLoader }
    private val emptyPageV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.EmptyPage" from mClassLoader }
    private val textV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.EmptyPage\$Text" from mClassLoader }
    private val textStyleV1Class by Weak { "com.bapis.bilibili.main.community.reply.v1.TextStyle" from mClassLoader }
    private val textV2Class by Weak { "com.bapis.bilibili.main.community.reply.v2.EmptyPage\$Text" from mClassLoader }
    private val textStyleV2Class by Weak { "com.bapis.bilibili.main.community.reply.v2.TextStyle" from mClassLoader }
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
    private val searchFilterContentRegexes by lazy { searchFilterContents.map { it.toRegex() } }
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
    private val commentFilterContentRegexes by lazy { commentFilterContents.map { it.toRegex() } }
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
    private val blockUpperRecommendAd = sPrefs.getBoolean("block_upper_recommend_ad", true)
    private val blockVideoComment = hidden && sPrefs.getBoolean("block_video_comment", false)
    private val blockActivityTab =
        (hidden && sPrefs.getBoolean("purify_video_mention", true)) ||
                sPrefs.getBoolean("block_activity_tab", false)
    private val blockFanGuide = sPrefs.getBoolean("block_fan_guide", false)
    private val blockDmFeedback = sPrefs.getBoolean("block_dm_feedback", false)
    private val blockActivityLabel = sPrefs.getBoolean("block_activity_label", false)
    private val removeVideoPopups = sPrefs.getBoolean("remove_video_popups", false)
    private val checkComment = sPrefs.getBoolean("check_comment", false)
    private val blockCommentRating = sPrefs.getBoolean("block_comment_rating", false)
    private val blockCommentFeedback = sPrefs.getBoolean("block_comment_feedback", false)
    private val removeElecButton =
        (hidden && sPrefs.getBoolean("purify_video_charge", true)) ||
                sPrefs.getBoolean("remove_elec_button", false)
    private val blockViewPageAds = sPrefs.getBoolean("block_view_page_ads", true)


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
            instance.viewMossClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeViewProgress" else "viewProgress",
                "com.bapis.bilibili.app.view.v1.ViewProgressReq"
            ) { param ->
                param.result?.callMethod("setVideoGuide", videoGuideClass?.new())
            }
            instance.viewUniteMossClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeViewProgress" else "viewProgress",
                "com.bapis.bilibili.app.viewunite.v1.ViewProgressReq"
            ) { param ->
                param.result?.run {
                    callMethod("clearDm")
                    callMethod("getVideoGuide")?.callMethod("clearContractCard")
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
            "com.bapis.bilibili.main.community.reply.v1.Content".hookAfterMethod(
                mClassLoader,
                "internalGetUrls"
            ) { param ->
                (param.result as LinkedHashMap<*, *>?)?.let { m ->
                    val iterator = m.iterator()
                    while (iterator.hasNext()) {
                        iterator.next().value.callMethodAs<String?>("getAppUrlSchema")
                            ?.takeIf {
                                it.startsWith("bilibili://search?from=appcommentline_search")
                            }?.run {
                                iterator.remove()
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
        if (blockCommentGuide || (hidden && blockVideoComment)) {
            "com.bapis.bilibili.main.community.reply.v1.ReplyMoss".hookBeforeMethod(
                mClassLoader,
                if (instance.useNewMossFunc) "executeMainList" else "mainList",
                "com.bapis.bilibili.main.community.reply.v1.MainListReq",
            ) { param ->
                val type = param.args[0].callMethodAs<Long>("getType")
                if (hidden && blockVideoComment && type == 1L) {
                    val reply = mainListReplyClass?.new()?.apply {
                        val subjectControl = callMethod("getSubjectControl")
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
                    param.result = reply
                    return@hookBeforeMethod
                }
                if (!blockCommentGuide) return@hookBeforeMethod
                param.result.runCatchingOrNull {
                    callMethod("getSubjectControl")?.run {
                        callMethod("clearEmptyBackgroundTextPlain")
                        callMethod("clearEmptyBackgroundTextHighlight")
                        callMethod("clearEmptyBackgroundUri")
                        callMethod("getEmptyPage")?.let { page ->
                            page.callMethod("clearLeftButton")
                            page.callMethod("clearRightButton")
                            page.callMethodAs<List<Any>>("getTextsList").takeIf { it.size > 1 }
                                ?.let {
                                    page.callMethod("clearTexts")
                                    page.callMethod("addTexts", it.first().apply {
                                        callMethod("setRaw", "还没有评论哦")
                                    })
                                }
                        }
                    }
                }
            }
            "com.bapis.bilibili.main.community.reply.v2.ReplyMoss".from(mClassLoader)
                ?.hookBeforeMethod(
                    if (instance.useNewMossFunc) "executeSubjectDescription" else "subjectDescription",
                    "com.bapis.bilibili.main.community.reply.v2.SubjectDescriptionReq"
                ) { param ->
                    val defaultText = textV2Class?.new()?.apply {
                        val tipStr = if (hidden && blockVideoComment) {
                            "评论区已由漫游屏蔽"
                        } else {
                            "还没有评论哦"
                        }
                        callMethod("setRaw", tipStr)
                        textStyleV2Class?.new()?.apply {
                            callMethod("setFontSize", 14)
                            callMethod("setTextDayColor", "#FF61666D")
                            callMethod("setTextNightColor", "#FFA2A7AE")
                        }?.let {
                            callMethod("setStyle", it)
                        }
                    } ?: return@hookBeforeMethod
                    param.result.runCatchingOrNull {
                        callMethod("getEmptyPage")?.run {
                            callMethod("clearLeftButton")
                            callMethod("clearRightButton")
                            callMethod("ensureTextsIsMutable")
                            callMethodAs<MutableList<Any>>("getTextsList").run {
                                clear()
                                add(defaultText)
                            }
                            if (!(hidden && blockVideoComment)) return@run
                            callMethod(
                                "setImageUrl",
                                "https://i0.hdslb.com/bfs/app-res/android/img_holder_forbid_style1.webp"
                            )
                        }
                    }
                }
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
            val blockAtCommentSplitRegex = Regex("\\s+")

            fun Any.validCommentAuthorLevel(): Boolean {
                if (targetCommentAuthorLevel == 0L) return true
                val authorLevel = getObjectField("member_")?.getObjectFieldAs<Long>("level_") ?: 6L
                return authorLevel >= targetCommentAuthorLevel
            }

            fun Any.validCommentContent(): Boolean {
                val content = getObjectField("content_") ?: return true
                val commentMessage = content.getObjectFieldAs<String>("message_")

                val contentIsToBlock = commentFilterContents.isNotEmpty() && if (commentFilterContentRegexMode) {
                    commentFilterContentRegexes.any { commentMessage.contains(it) }
                } else {
                    commentFilterContents.any { commentMessage.contains(it) }
                }
                if (contentIsToBlock) return false

                if (commentFilterBlockAtComment && commentMessage.trim()
                        .split(blockAtCommentSplitRegex).all { it.startsWith("@") }
                ) return false

                if (blockCommentGoods) {
                    val goods = runCatching {
                        callMethodAs<Boolean>("hasGoodsCard") ||
                                getObjectField("goodsCard_") != null ||
                                getObjectField("content_")?.let { content2 ->
                                    runCatching { content2.callMethodAs<Boolean>("hasUrl") }.getOrDefault(false) &&
                                            runCatching {
                                                content2.callMethodAs<Any?>("getUrl")
                                                    ?.callMethodAs<Boolean>("hasExtra") == true
                                            }.getOrDefault(false)
                                } == true
                    }.getOrDefault(false)
                    if (goods) return false
                }
                if (commentFilterAtUpNames.isEmpty() && commentFilterAtUid.isEmpty()) return true
                val atNameToMid = content.getObjectFieldAs<Map<String, Long>>("atNameToMid_")
                return !(atNameToMid.keys.any { it in commentFilterAtUpNames } || atNameToMid.values.any { it in commentFilterAtUid })
            }

            fun Any.filterComment() = validCommentAuthorLevel() && validCommentContent()

        if (needCommentFilter) {
            arrayOf("v1", "v2").forEach { ver ->
                val mainCls = "com.bapis.bilibili.main.community.reply.$ver.MainListReply".from(mClassLoader)
                val replyCls = "com.bapis.bilibili.main.community.reply.$ver.ReplyInfo".from(mClassLoader)
                Log.d("ProtoBufHook: comment $ver MainListReply=${mainCls?.name} ReplyInfo=${replyCls?.name}")
                mainCls?.hookAfterMethod("getRepliesList") { p ->
                        val l = p.result as? List<*> ?: return@hookAfterMethod
                        if (l.isNotEmpty()) Log.d("ProtoBufHook: $ver replies=${l.size}")
                        p.result = l.filter { it?.filterComment() ?: true }
                        if (blockCommentOpSearch) {
                            val reply = p.thisObject
                            var cleared = false
                            listOf(
                                "clearSearchItem", "clearSearchItemPreHook",
                                "clearOpSearch", "clearSearch"
                            ).forEach { name ->
                                runCatching {
                                    reply.callMethod(name)
                                    cleared = true
                                }
                            }
                            runCatching {
                                if (reply.getObjectField("searchItem_") != null) {
                                    reply.setObjectField("searchItem_", null)
                                    cleared = true
                                }
                            }
                            if (cleared) Log.d("ProtoBufHook: 已清理评论区搜索推荐($ver)")
                        }
                    }
                mainCls?.hookAfterMethod("getTopRepliesList") { p ->
                    val l = p.result as? List<*> ?: return@hookAfterMethod
                    if (l.isNotEmpty()) Log.d("ProtoBufHook: topReplies=${l.size}")
                    p.result = l.filter { it?.filterComment() ?: true }
                }
                replyCls?.hookAfterMethod("getRepliesList") { p ->
                        val l = p.result as? List<*> ?: return@hookAfterMethod
                        p.result = l.filter { it?.filterComment() ?: true }
                    }
            }
        }

        if (needCommentFilter) {
            fun Any.kFilterComment(): Boolean {
                val content = runCatching { callMethod("getContent") }.getOrNull()
                    ?: return true
                val message = runCatching { content.callMethodAs<String>("getMessage") }
                    .getOrDefault("")
                val contentIsToBlock = commentFilterContents.isNotEmpty() && if (commentFilterContentRegexMode) {
                    commentFilterContentRegexes.any { message.contains(it) }
                } else {
                    commentFilterContents.any { message.contains(it) }
                }
                if (contentIsToBlock) return false
                if (commentFilterBlockAtComment && message.trim()
                        .split(Regex("\\s+")).all { it.startsWith("@") }
                ) return false
                if (blockCommentGoods) {
                    val hasGoods = runCatching { content.callMethod("getCardInfo") != null }
                        .getOrDefault(false)
                    if (hasGoods) return false
                }
                if (commentFilterAtUpNames.isEmpty() && commentFilterAtUid.isEmpty()) return true
                val atNameToMid = runCatching {
                    content.callMethodAs<Map<String, Long>>("getAtNameToMid")
                }.getOrNull() ?: return true
                return !(atNameToMid.keys.any { it in commentFilterAtUpNames } ||
                        atNameToMid.values.any { it in commentFilterAtUid })
            }
            val kMainCls = "com.bapis.bilibili.main.community.reply.v1.KMainListReply".from(mClassLoader)
            Log.d("ProtoBufHook: KMainListReply=${kMainCls?.name}")
            kMainCls?.let { cls ->
                listOf("getReplies", "getTopReplies").forEach { method ->
                    runCatching {
                        cls.hookAfterMethod(method) { p ->
                            val l = p.result as? List<*> ?: return@hookAfterMethod
                            val filtered = l.filter { it?.kFilterComment() ?: true }
                            if (filtered.size != l.size) {
                                Log.d("ProtoBufHook: K $method 过滤 ${l.size - filtered.size} 条")
                            }
                            p.result = filtered
                        }
                    }.onFailure { Log.e(it) }
                }
                if (blockCommentRating) {
                    listOf("getEsportsGradeCard", "getVoteCard").forEach { m ->
                        runCatching {
                            cls.hookAfterMethod(m) { p ->
                                val cur = p.result ?: return@hookAfterMethod
                                p.result = cur.javaClass.callStaticMethod("getDefaultInstance")
                            }
                        }
                    }
                    runCatching {
                        cls.hookAfterMethod("getSubjectTopCards") { p ->
                            p.result = emptyList<Any>()
                        }
                    }
                }
                if (blockCommentFeedback) {
                    listOf("getNotice", "getActivity").forEach { m ->
                        runCatching {
                            cls.hookAfterMethod(m) { p ->
                                val cur = p.result ?: return@hookAfterMethod
                                p.result = cur.javaClass.callStaticMethod("getDefaultInstance")
                            }
                        }
                    }
                }
                if (blockCommentOpSearch) {
                    runCatching {
                        cls.hookAfterMethod("getSubjectTopCards") { p ->
                            val l = p.result as? List<*> ?: return@hookAfterMethod
                            if (l.isNotEmpty()) Log.d("ProtoBufHook: 清空评论区顶部卡片 ${l.size}")
                            p.result = emptyList<Any>()
                        }
                    }.onFailure { Log.e(it) }
                }
            }
        }

        val replyMossClass = "com.bapis.bilibili.main.community.reply.v1.ReplyMoss".from(mClassLoader)
        val mainListReqClass = "com.bapis.bilibili.main.community.reply.v1.MainListReq".from(mClassLoader)
        if (replyMossClass != null && mainListReqClass != null && needCommentFilter) {
            replyMossClass.hookAfterMethod("executeMainList", mainListReqClass) { p ->
                val reply = p.result ?: return@hookAfterMethod
                Log.d("ProtoBufHook: executeMainList -> ${reply.javaClass.name}")
                runCatching {
                    val list = reply.callMethodAs<MutableList<Any>>("getRepliesList")
                    val filtered = list.filter { it.filterComment() }
                    if (filtered.size != list.size) {
                        list.clear()
                        list.addAll(filtered)
                        Log.d("ProtoBufHook: 评论已过滤 ${list.size} 条")
                    }
                }.onFailure { Log.e(it) }
                runCatching {
                    val list = reply.callMethodAs<MutableList<Any>>("getTopRepliesList")
                    val filtered = list.filter { it.filterComment() }
                    if (filtered.size != list.size) {
                        list.clear()
                        list.addAll(filtered)
                        Log.d("ProtoBufHook: 热门评论已过滤 ${list.size} 条")
                    }
                }.onFailure { Log.e(it) }
            }
        }

        if (!sPrefs.getBoolean("replace_story_video", false)) return
        val disableBooleanValue = "com.bapis.bilibili.app.distribution.BoolValue".from(mClassLoader)?.callStaticMethod("getDefaultInstance") ?: return
        "com.bapis.bilibili.app.distribution.setting.play.PlayConfig".from(mClassLoader)?.run {
            replaceAllMethods("getLandscapeAutoStory") { disableBooleanValue }
            replaceAllMethods("getShouldAutoStory") { disableBooleanValue }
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
                val activityText = runCatching {
                    viewBase?.callMethod("getActivityResource")?.toString()
                }.getOrNull()
                Log.d("ProtoBufHook: diag activityResourceText=${activityText?.take(500)}")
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
                    val extra = when {
                        runCatching { m.callMethodAs<Boolean>("hasHeadLine") }.getOrDefault(false) ->
                            " headline=" + runCatching {
                                m.callMethod("getHeadLine")?.callMethodAs<String>("getContent")
                            }.getOrNull()
                        runCatching { m.callMethodAs<Boolean>("hasSpecialTag") }.getOrDefault(false) ->
                            " special=" + runCatching {
                                m.callMethod("getSpecialTag")?.toString()?.take(200)
                            }.getOrNull()
                        else -> ""
                    }
                    Log.d("ProtoBufHook: diag intro[$i] case=$case$extra")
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
        fun Any.isHonor() = removeHonor && callMethodAs("hasHonor")

        // 视频详情页活动卡片(含会员购等), 区分于视频下方推荐处的广告卡片
        fun Any.isActivityEntranceModule() = blockViewPageAds && callMethodAs("hasActivityEntranceModule")

        // 视频详情页直播预约卡片
        fun Any.isLiveOrder() = blockLiveOrder && callMethodAs("hasLiveOrder")

        // 视频下方分集列表
        fun Any.isUgcSeason() = removeUgcSeason && callMethodAs("hasUgcSeason")

        fun Any.isLikeComment() = blockCommentGuide && callMethodAs("hasLikeComment")
        fun Any.isLiveReserve() = blockActivityTab && (
                callMethodAs("hasActivityReserve") || callMethodAs("hasOgvLiveReserve") ||
                        callMethodAs("hasActivityGuidanceBar"))
        fun Any.isFanGuide() = blockFanGuide && (
                callMethodAs("hasAttentionRecommend") || callMethodAs("hasFollowLayer"))
        fun Any.isDmFeedback() = blockDmFeedback && callMethodAs("hasLikeComment")
        fun Any.isActivityLabel() = blockActivityLabel && (
                callMethodAs("hasSpecialTag") || callMethodAs("hasHeadLine"))
        fun Any.isVideoMentions() = (blockActivityTab || removeVideoPopups) && callMethodAs("hasVideoMentions")
        fun Any.isPopup() = removeVideoPopups && (
                callMethodAs("hasDeliveryData") || callMethodAs("hasBanner") ||
                        callMethodAs("hasActivityIframe") || callMethodAs("hasKingPosition") ||
                        callMethodAs("hasMerchandise"))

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
                        it.callMethodAs<Boolean>("hasCm") || it.callMethodAs<Boolean>("hasCmStock") ||
                                it.callMethodAs<Boolean>("hasGame") || it.callMethodAs<Boolean>("hasCourse") ||
                                it.callMethodAs<Boolean>("hasSpecial")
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
                if (blockVideoComment || checkComment) {
                    tabModuleList.removeAll {
                        it.callMethodAs("hasReply")
                    }
                }
                if (!(blockCommentGuide || blockViewPageAds || removeHonor || removeUgcSeason ||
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
