package me.iacn.biliroaming.hook

import de.robv.android.xposed.XC_MethodHook
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import me.iacn.biliroaming.utils.json.FastjsonHelper
import me.iacn.biliroaming.utils.json.GsonHelper
import me.iacn.biliroaming.utils.json.JsonHelper
import me.iacn.biliroaming.utils.json.getObjectAs
import me.iacn.biliroaming.utils.json.getObjectAsHelperOrNull
import me.iacn.biliroaming.utils.json.getObjectOrNull
import me.iacn.biliroaming.utils.json.toJsonHelper
import java.lang.reflect.Field
import java.lang.ref.WeakReference

class PegasusHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val hidden = sPrefs.getBoolean("hidden", false)

    // 去除首页广告（无需开启净化推荐流）
    private val removeHomeAds = sPrefs.getBoolean("remove_home_ads", true)

    @Volatile
    private var loggedFeedItems = false

    /** 封面比例写入失败只提示一次。 */
    @Volatile
    private var loggedCoverRatioFailure = false

    /**
     * PR #14：同一份解析结果可能同时命中 convert(Object) 桥接方法与真实解析方法，
     * 两个 after hook 会处理同一个 GeneralResponse。按对象身份做线程内去重，避免同一次 feed
     * 被处理两遍（例如「漫游屏蔽」重复注入、AI 过滤重复执行）。
     */
    private val lastConvertedResult = ThreadLocal<WeakReference<Any>?>()

    private fun shouldSkipDuplicateConvert(result: Any): Boolean {
        if (lastConvertedResult.get()?.get() === result) {
            return true
        }
        lastConvertedResult.set(WeakReference(result))
        return false
    }

    private val filterSet = sPrefs.getStringSet("customize_home_recommend", emptySet()).orEmpty()

    private val hideLowPlayCountLimit = sPrefs.getLong("hide_low_play_count_recommend_limit", 0)
    private val hideShortDurationLimit = sPrefs.getInt("hide_short_duration_recommend_limit", 0)
    private val hideLongDurationLimit = sPrefs.getInt("hide_long_duration_recommend_limit", 0)
    private val kwdFilterTitleList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_title", null).orEmpty()
    }
    private val kwdFilterTitleRegexes by lazy { kwdFilterTitleList.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val kwdFilterTitleRegexMode = sPrefs.getBoolean("home_filter_title_regex_mode", false)
    private val kwdFilterReasonList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_reason", null).orEmpty()
    }
    private val kwdFilterReasonRegexes by lazy { kwdFilterReasonList.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val kwdFilterReasonRegexMode = sPrefs.getBoolean("home_filter_reason_regex_mode", false)
    private val kwdFilterUidList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_uid", null)
            ?.mapNotNull { it.toLongOrNull() }.orEmpty()
    }
    private val kwdFilterUpnameList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_up", null).orEmpty()
    }
    private val kwdFilterUpnameRegexes by lazy { kwdFilterUpnameList.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val kwdFilterUpnameRegexMode = sPrefs.getBoolean("home_filter_up_regex_mode", false)
    private val kwdFilterRnameList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_category", null).orEmpty()
    }
    private val kwdFilterTnameList by lazy {
        migrateHomeFilterPrefsIfNeeded()
        sPrefs.getStringSet("home_filter_keywords_channel", null).orEmpty()
    }
    private val disableAutoRefresh = sPrefs.getBoolean("disable_auto_refresh", false)
    // 默认值必须与设置界面一致：prefs_setting.xml 里该 SwitchPreference 没有 defaultValue，
    // 显示为"关"；此开关又依赖 hidden，未开隐藏功能时是置灰的，用户改不了。
    // 若这里默认 true，就会出现"界面显示关、实际默认移除相关推广"且无法关闭。
    private val removeRelatePromote = sPrefs.getBoolean("remove_video_relate_promote", false)
    private val removeRelateOnlyAv = sPrefs.getBoolean("remove_video_relate_only_av", false)
    private val removeRelateNothing = sPrefs.getBoolean("remove_video_relate_nothing", false)
    private val applyToRelate = sPrefs.getBoolean("home_filter_apply_to_relate", false)

    private val hideTopEntrance = sPrefs.getBoolean("hide_top_entrance_popular", false)
    private val hideSuggestFollow = sPrefs.getBoolean("hide_suggest_follow_popular", false)
    // 同上：HomeFilterDialog 读取的默认值是 false，这里保持一致，
    // 否则默认就会隐藏热门页话题卡片，且用户无法在界面关闭。
    private val hidePopularLive = sPrefs.getBoolean("block_popular_live", false)
    private val hideTopicList = sPrefs.getBoolean("hide_topic_list_popular", false)

    private val filterMap = mapOf(
        "advertisement" to listOf("ad", "cm", "cm_v2"),
        "article" to listOf("article"),
        "bangumi" to listOf("bangumi", "special", "pgc"),
        "game" to listOf("game"),
        "picture" to listOf("picture"),
        "vertical" to listOf("vertical", "story"),
        "banner" to listOf("banner"),
        "live" to listOf("live"),
        "inline" to listOf("inline"),
        "notify" to listOf("notify_tunnel"),
        "large_cover" to listOf("large_cover"),
        "middle_cover" to listOf("middle_cover"),
        "small_cover" to listOf("small_cover"),
    )

    private val filter = filterSet.flatMap {
        filterMap[it].orEmpty()
    }

    val handleCoverRatio = sPrefs.getString("pegasus_cover_ratio", "0")?.toFloat() ?: 0f

    /**
     * feed 转换入口 gate（报告 N-02，P0）。
     *
     * 默认配置下每张卡片都会走一遍 JsonHelper 字段查找 + items 遍历。这里复用构造函数
     * 里已经读好的开关，判断「feed 转换是否还有任何要做的事」：
     *  - hidden：净化推荐流（关键词/播放量/时长/推荐理由过滤 + appendReasons）
     *  - removeHomeAds：去除首页广告
     *  - disableAutoRefresh / handleCoverRatio：改写 feed config
     * 全部关闭时直接 return，不做任何字段查找。
     *
     * 注意：以后新增「feed 转换阶段生效」的开关时必须同步加到这里，否则该功能会失效。
     */
    private val aiVideoFilterEnabled = sPrefs.getBoolean("ai_video_filter_enabled", false)

    private val feedConvertEnabled =
        hidden || removeHomeAds || disableAutoRefresh || handleCoverRatio != 0f || aiVideoFilterEnabled

    companion object {
        /** 首页广告 goto/card_type 关键词（原先在每张卡片的 lambda 里新建 list）。 */
        private val adGotoTokens = arrayOf("ad", "cm", "cm_v2", "banner")

        /**
         * 封面比例字段名候选。
         * 旧版本模型属性名是 smallCoverWhRatio；9.8.0 起该属性改成了与 JSON key 同名的
         * small_cover_wh_ratio（原字段名在 dex 里已经不存在，只剩 toString 里的字面量），
         * 所以只按旧名字找会抛 NoSuchFieldException 并被吞掉，表现为「功能失效」。
         */
        private val coverRatioKeys = arrayOf("smallCoverWhRatio", "small_cover_wh_ratio")

        private const val REASON_ID_TITLE = 1145140L
        private const val REASON_ID_RCMD_REASON = 1145141L
        private const val REASON_ID_UP_ID = 1145142L
        private const val REASON_ID_UP_NAME = 1145143L
        private const val REASON_ID_CATEGORY_NAME = 1145144L
        private const val REASON_ID_CHANNEL_NAME = 1145145L
        private val blockReasonIds = arrayOf(
            REASON_ID_TITLE,
            REASON_ID_RCMD_REASON,
            REASON_ID_UP_ID,
            REASON_ID_UP_NAME,
            REASON_ID_CATEGORY_NAME,
            REASON_ID_CHANNEL_NAME,
        )

        private var popularDataVersion = ""
        private var popularDataCount = 0L
    }

    private fun String.isNum() = isNotEmpty() && all { it.isDigit() }

    private fun String.toPlayCount() = runCatchingOrNull {
        when {
            isNum() -> toDouble().toLong()
            contains("万") -> (replace("万", "").toDouble() * 10_000).toLong()
            contains("亿") -> (replace("亿", "").toDouble() * 100_000_000).toLong()
            else -> -1L
        }
    } ?: -1L

    // 屏蔽过低的播放数
    private fun isLowCountVideo(obj: JsonHelper): Boolean {
        if (hideLowPlayCountLimit == 0L) return false
        val text = obj.runCatchingOrNull {
            getObjectAs<String?>("cover_left_text_1")
        }.orEmpty()
        return text.toPlayCount().let {
            if (it == -1L) false
            else it < hideLowPlayCountLimit
        }
    }
    private fun isLowCountVideoUnite(count: Long): Boolean {
        if (hideLowPlayCountLimit == 0L) return false
        return count < hideLowPlayCountLimit
    }

    // 屏蔽指定播放时长
    private fun durationVideo(obj: JsonHelper): Boolean {
        if (hideLongDurationLimit == 0 && hideShortDurationLimit == 0)
            return false
        val duration = obj.getObjectAsHelperOrNull("player_args")
            ?.getObjectAs("duration") ?: 0
        if (hideLongDurationLimit != 0 && duration > hideLongDurationLimit)
            return true
        return hideShortDurationLimit != 0 && duration < hideShortDurationLimit
    }
    private fun durationVideoUnite(duration: Long): Boolean {
        if (hideLongDurationLimit == 0 && hideShortDurationLimit == 0)
            return false
        if (hideLongDurationLimit != 0 && duration > hideLongDurationLimit)
            return true
        return hideShortDurationLimit != 0 && duration < hideShortDurationLimit
    }

    private fun isContainsBlockKwd(obj: JsonHelper): Boolean {
        // 屏蔽标题关键词
        if (kwdFilterTitleList.isNotEmpty()) {
            val title = obj.getObjectAs<String?>("title").orEmpty()
            if (kwdFilterTitleRegexMode && title.isNotEmpty()) {
                if (kwdFilterTitleRegexes.any { title.contains(it) })
                    return true
            } else if (title.isNotEmpty()) {
                if (kwdFilterTitleList.any { title.contains(it) })
                    return true
            }
        }

        // 屏蔽UID
        if (kwdFilterUidList.isNotEmpty()) {
            val uid = obj.getObjectAsHelperOrNull("args")?.getObjectAs<Long>("up_id") ?: 0L
            if (uid != 0L && kwdFilterUidList.any { it == uid })
                return true
        }

        // 屏蔽UP主
        if (kwdFilterUpnameList.isNotEmpty()) {
            val upname = if (obj.getObjectAs<String?>("goto") == "picture") {
                obj.runCatchingOrNull { getObjectAs<String?>("desc") }.orEmpty()
            } else {
                obj.getObjectAsHelperOrNull("args")?.getObjectAs<String?>("up_name").orEmpty()
            }
            if (kwdFilterUpnameRegexMode && upname.isNotEmpty()) {
                if (kwdFilterUpnameRegexes.any { upname.contains(it) })
                    return true
            } else if (upname.isNotEmpty()) {
                if (kwdFilterUpnameList.any { upname.contains(it) })
                    return true
            }
        }

        // 屏蔽分区
        if (kwdFilterRnameList.isNotEmpty()) {
            val rname = obj.getObjectAsHelperOrNull("args")
                ?.getObjectAs<String?>("rname").orEmpty()
            if (rname.isNotEmpty() && kwdFilterRnameList.any { rname.contains(it) })
                return true
        }

        // 屏蔽频道
        if (kwdFilterTnameList.isNotEmpty()) {
            val tname = obj.getObjectAsHelperOrNull("args")
                ?.getObjectAs<String?>("tname").orEmpty()
            if (tname.isNotEmpty() && kwdFilterTnameList.any { tname.contains(it) })
                return true
        }

        // 屏蔽推荐关键词（可能不存在，必须放最后）
        if (kwdFilterReasonList.isNotEmpty()) {
            val reason = obj.runCatchingOrNull {
                getObjectAsHelperOrNull("rcmd_reason")?.getObjectAs<String?>("text").orEmpty()
            }.orEmpty()
            if (kwdFilterReasonRegexMode && reason.isNotEmpty()) {
                if (kwdFilterReasonRegexes.any { reason.contains(it) })
                    return true
            } else if (reason.isNotEmpty()) {
                if (kwdFilterReasonList.any { reason.contains(it) })
                    return true
            }
        }

        return false
    }

    private fun isContainsBlockKwdUnite(card: Any): Boolean {
        if (card.callMethodAs("hasBasicInfo")) {
            card.callMethodAs<Any>("getBasicInfo").let { basicInfo ->
                // 屏蔽标题关键词
                if (kwdFilterTitleList.isNotEmpty()) {
                    val title = basicInfo.callMethodAs<String>("getTitle")
                    if (kwdFilterTitleRegexMode && title.isNotEmpty()) {
                        if (kwdFilterTitleRegexes.any { title.contains(it) })
                            return true
                    } else if (title.isNotEmpty()) {
                        if (kwdFilterTitleList.any { title.contains(it) })
                            return true
                    }
                }

                basicInfo.callMethodAs<Any>("getAuthor").let { author ->
                    // 屏蔽UID
                    if (kwdFilterUidList.isNotEmpty()) {
                        val uid = author.callMethodAs<Long>("getMid")
                        if (uid != 0L && kwdFilterUidList.any { it == uid })
                            return true
                    }

                    // 屏蔽UP主
                    if (kwdFilterUpnameList.isNotEmpty()) {
                        val upName = author.callMethodAs<String>("getTitle")
                        if (kwdFilterUpnameRegexMode && upName.isNotEmpty()) {
                            if (kwdFilterUpnameRegexes.any { upName.contains(it) })
                                return true
                        } else if (upName.isNotEmpty()) {
                            if (kwdFilterUpnameList.any { upName.contains(it) })
                                return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun ArrayList<Any>.appendReasons(jsonHelper: Class<JsonHelper>) = this.forEach {
        val item = it.toJsonHelper(jsonHelper)
        // PR #14：已注入过「漫游屏蔽」分组时跳过，避免长按菜单出现两个同名项
        val existingPoints = (item.getObjectOrNull("three_point_v2") as? List<*>)
            ?: (item.getObjectOrNull("threePoint") as? List<*>)
        if (existingPoints?.any { point ->
                val p = point?.toJsonHelper(jsonHelper)
                val t = p?.getObjectAs<String?>("title") ?: p?.getObjectAs<String?>("string")
                val type = p?.getObjectAs<String?>("type") ?: p?.getObjectAs<String?>("string")
                t == "漫游屏蔽" && (type == null || type == "dislike")
            } == true) {
            return@forEach
        }
        val title = item.getObjectAs<String?>("title").orEmpty()
        val rcmdReason = item.runCatchingOrNull {
            getObjectAsHelperOrNull("rcmd_reason")?.getObjectAs<String?>("text")
        }.orEmpty()
        val args = item.getObjectAsHelperOrNull("args")
        val upId = args?.getObjectAs<Long>("up_id") ?: 0L
        val upName = if (item.getObject("goto") == "picture") {
            item.runCatchingOrNull { getObjectAs<String?>("desc") }.orEmpty()
        } else {
            args?.getObjectAs<String?>("up_name").orEmpty()
        }
        val categoryName = args?.getObjectAs<String?>("rname").orEmpty()
        val channelName = args?.getObjectAs<String?>("tname").orEmpty()
        val treePoint = item.getObjectAs<MutableList<Any>?>("three_point_v2")
        val reasons = mutableListOf<Any>()
        instance.treePointItemClass?.new()?.apply {
            setObjectField("title", "漫游屏蔽")
            setObjectField("subtitle", "（本地屏蔽，重启生效，可前往首页推送过滤器查看）")
            setObjectField("type", "dislike")
            if (title.isNotEmpty()) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_TITLE)
                    setObjectField("name", "标题:$title")
                }?.let { reasons.add(it) }
            }
            if (rcmdReason.isNotEmpty()) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_RCMD_REASON)
                    setObjectField("name", "推荐原因:$rcmdReason")
                }?.let { reasons.add(it) }
            }
            if (upId != 0L) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_UP_ID)
                    setObjectField("name", "UID:$upId")
                }?.let { reasons.add(it) }
            }
            if (upName.isNotEmpty()) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_UP_NAME)
                    setObjectField("name", "UP主:$upName")
                }?.let { reasons.add(it) }
            }
            if (categoryName.isNotEmpty()) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_CATEGORY_NAME)
                    setObjectField("name", "分区:$categoryName")
                }?.let { reasons.add(it) }
            }
            if (channelName.isNotEmpty()) {
                instance.dislikeReasonClass?.new()?.apply {
                    setLongField("id", REASON_ID_CHANNEL_NAME)
                    setObjectField("name", "频道:$channelName")
                }?.let { reasons.add(it) }
            }
            setObjectField("reasons", reasons)
        }?.let {
            if (treePoint != null && reasons.isNotEmpty()) {
                treePoint.add(it)
            } else if (reasons.isNotEmpty()) {
                item.setObjectField("threePoint", mutableListOf(it))
            }
        }
    }

    private fun Any.disableAutoRefresh() {
        if (!disableAutoRefresh) return
        // only exist on android and android_i now
        runCatchingOrNull {
            setLongField("autoRefreshTimeByActive", -1L)
            setLongField("autoRefreshTimeByAppear", -1L)
            setIntField("autoRefreshTimeByBehavior", -1)
        }
        // only exist on android now
        runCatchingOrNull {
            setIntField("autoRefreshByBehavior", -1)
        }
        // only exist on android_hd now
        runCatchingOrNull {
            setIntField("auto_refresh_time", 0)
        }
    }

    private fun Any.customSmallCoverWhRatio(json: JsonHelper) {
        if (handleCoverRatio == 0f) return

        // 1) Map / JSONObject 载体：fastjson 的 JSONObject 实现 Map，直接按 key 写值，
        //    完全不依赖模型类字段名。
        if (this is MutableMap<*, *>) {
            @Suppress("UNCHECKED_CAST")
            val map = this as MutableMap<String, Any?>
            val key = coverRatioKeys.firstOrNull { map.containsKey(it) } ?: coverRatioKeys.last()
            if (runCatchingOrNull { map[key] = handleCoverRatio } != null) {
                Log.d("PegasusHook: 封面比例已写入 map key=$key value=$handleCoverRatio")
                return
            }
        }

        // 2) Java 模型：先按「序列化名」（@SerializedName / @JSONField 的 value）取字段，再退回
        //    「字段名」。9.8.0 起模型属性名与 JSON key 不再一致，只按字段名找必然落空。
        val helper = runCatchingOrNull { toJsonHelper(json.javaClass) }
        val field = coverRatioKeys.asSequence().mapNotNull { key ->
            runCatchingOrNull { helper?.getField(key) }
        }.firstOrNull() ?: coverRatioKeys.asSequence().mapNotNull { key ->
            runCatchingOrNull { javaClass.findField(key) }
        }.firstOrNull()

        if (field?.writeCoverRatio(this) == true) {
            Log.d("PegasusHook: 封面比例已写入字段 ${field.name} value=$handleCoverRatio")
            return
        }

        // 3) 兜底：字段名没被混淆但写法不同（如 coverWhRatio）时按类型 + 名字特征找一次。
        val looseField = generateSequence(javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { f ->
                (f.type == Float::class.javaPrimitiveType || f.type == Double::class.javaPrimitiveType
                        || f.type == Float::class.javaObjectType || f.type == Double::class.javaObjectType)
                        && f.name.contains("cover", ignoreCase = true)
                        && f.name.contains("ratio", ignoreCase = true)
            }
        if (looseField?.writeCoverRatio(this) == true) {
            Log.d("PegasusHook: 封面比例已写入兜底字段 ${looseField.name} value=$handleCoverRatio")
            return
        }

        // 失败不再静默：只提示一次，避免刷日志，也方便定位新版本又改了什么。
        if (!loggedCoverRatioFailure) {
            loggedCoverRatioFailure = true
            Log.d("PegasusHook: 自定义封面比例写入失败，config=${javaClass.name}")
        }
    }

    /** 按字段实际类型写入比例值；类型不认识则视为失败，交给上层继续尝试。 */
    private fun Field.writeCoverRatio(target: Any): Boolean = runCatchingOrNull {
        isAccessible = true
        when {
            type == Float::class.javaPrimitiveType || type == Float::class.javaObjectType ->
                set(target, handleCoverRatio)

            type == Double::class.javaPrimitiveType || type == Double::class.javaObjectType ->
                set(target, handleCoverRatio.toDouble())

            type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType ->
                set(target, handleCoverRatio.toInt())

            type == String::class.java ->
                set(target, handleCoverRatio.toString())

            else -> return@runCatchingOrNull null
        }
        true
    } ?: false

    private fun isPromoteRelate(item: Any) = removeRelatePromote
            && (item.callMethod("getFromSourceType") == 2L ||
            item.callMethod("getGoto") == "cm")

    private fun isNotAvRelate(item: Any) = removeRelatePromote && removeRelateOnlyAv
            && item.callMethod("getGoto") != "av"

    private fun isLowCountRelate(item: Any): Boolean {
        if (hideLowPlayCountLimit == 0L) return false
        val text = item.callMethod("getStatV2")?.callMethod("getViewVt")
            ?.callMethodAs<String>("getText").orEmpty()
        return text.toPlayCount().let {
            if (it == -1L) false
            else it < hideLowPlayCountLimit
        }
    }

    private fun isDurationInvalidRelate(item: Any): Boolean {
        if (hideLongDurationLimit == 0 && hideShortDurationLimit == 0)
            return false
        val duration = item.callMethodAs("getDuration") ?: 0L
        if (hideLongDurationLimit != 0 && duration > hideLongDurationLimit)
            return true
        return hideShortDurationLimit != 0 && duration < hideShortDurationLimit
    }

    private fun isContainsBlockKwdRelate(item: Any): Boolean {
        if (kwdFilterTitleList.isNotEmpty()) {
            val title = item.callMethodAs<String>("getTitle")
            if (kwdFilterTitleRegexMode && title.isNotEmpty()) {
                if (kwdFilterTitleRegexes.any { title.contains(it) })
                    return true
            } else if (title.isNotEmpty()) {
                if (kwdFilterTitleList.any { title.contains(it) })
                    return true
            }
        }
        if (kwdFilterUidList.isNotEmpty()) {
            val uid = item.callMethod("getAuthor")
                ?.callMethodAs("getMid") ?: 0L
            if (uid != 0L && kwdFilterUidList.any { it == uid })
                return true
        }
        if (kwdFilterUpnameList.isNotEmpty()) {
            val upname = item.callMethod("getAuthor")
                ?.callMethodAs<String>("getName").orEmpty()
            if (kwdFilterUpnameRegexMode && upname.isNotEmpty()) {
                if (kwdFilterUpnameRegexes.any { upname.contains(it) })
                    return true
            } else if (upname.isNotEmpty()) {
                if (kwdFilterUpnameList.any { upname.contains(it) })
                    return true
            }
        }
        if (kwdFilterReasonList.isNotEmpty()) {
            val reason = item.callMethod("getRcmdReasonStyle")
                ?.callMethodAs<String>("getText").orEmpty()
            if (kwdFilterReasonRegexMode && reason.isNotEmpty()) {
                if (kwdFilterReasonRegexes.any { reason.contains(it) })
                    return true
            } else if (reason.isNotEmpty()) {
                if (kwdFilterReasonList.any { reason.contains(it) })
                    return true
            }
        }
        return false
    }

    private fun isLowCountVideoPopular(obj: Any): Boolean {
        if (hideLowPlayCountLimit == 0L) return false
        val rightDesc2 = obj.callMethodAs<String>("getRightDesc2")

        val text = rightDesc2.split(' ').first().removeSuffix("观看")
        return text.toPlayCount().let {
            if (it == -1L) false
            else it < hideLowPlayCountLimit
        }
    }

    private fun durationVideoPopular(obj: Any): Boolean {
        fun getTimeInSeconds(time: String): Long? {
            val parts = time.trim().split(":").map { it.toIntOrNull() ?: return null }
            if (parts.any { it < 0 }) return null

            val seconds: Long = when (parts.size) {
                2 -> parts[0] * 60L + parts[1]
                3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
                else -> return null
            }

            return seconds
        }

        if (hideLongDurationLimit == 0 && hideShortDurationLimit == 0)
            return false
        val text = obj.callMethodAs<String>("getCoverRightText1")
        val duration = getTimeInSeconds(text) ?: return false

        if (hideLongDurationLimit != 0 && duration > hideLongDurationLimit)
            return true
        return hideShortDurationLimit != 0 && duration < hideShortDurationLimit
    }

    private fun isContainsBlockKwdPopular(obj: Any, base: Any?): Boolean {
        base?: return false

        val threePointV4 = base.callMethod("getThreePointV4")
        val sharePlane = threePointV4?.callMethod("getSharePlane")

        if (kwdFilterTitleList.isNotEmpty()) {
            val title = base.callMethodAs<String>("getTitle")
            if (kwdFilterTitleRegexMode && title.isNotEmpty()) {
                if (kwdFilterTitleRegexes.any { title.contains(it) })
                    return true
            } else if (title.isNotEmpty()) {
                if (kwdFilterTitleList.any { title.contains(it) }) {
                    return true
                }
            }
        }

        if (kwdFilterUidList.isNotEmpty()) {
            val uid = sharePlane?.callMethodAs<Long>("getAuthorId") ?: 0
            if (uid != 0L && kwdFilterUidList.any { it == uid })
                return true
        }

        if (kwdFilterUpnameList.isNotEmpty()) {
            val upname = obj.callMethodAs<String>("getRightDesc1")
            if (kwdFilterUpnameRegexMode && upname.isNotEmpty()) {
                if (kwdFilterUpnameRegexes.any { upname.contains(it) })
                    return true
            } else if (upname.isNotEmpty()) {
                if (kwdFilterUpnameList.any { upname.contains(it) })
                    return true
            }
        }

        if (kwdFilterReasonList.isNotEmpty()) {
            val reasonStyle = obj.callMethod("getRcmdReasonStyle")
            val reasonText = reasonStyle?.callMethodAs<String>("getText")

            do {
                if (reasonText.isNullOrEmpty()) {
                    break
                }
                if (kwdFilterReasonRegexMode && kwdFilterReasonRegexes.any { reasonText.contains(it) }) {
                    return true
                } else if (kwdFilterReasonList.any { reasonText.contains(it) }) {
                    return true
                }
            } while (false)
        }

        return false
    }
    private fun cardV5Handle(obj: Any?): Boolean {
        obj ?: return false

        val base = obj.callMethod("getBase")
        if (popularDataCount % 10 == 0L) {
            popularDataVersion = base?.callMethodAs<String>("getParam") ?: popularDataVersion
        }

        if (hidePopularLive && base != null &&
            (base.callMethodOrNull("getGoto") == "live" ||
                base.callMethodOrNull("getCardGoto") == "live" ||
                base.callMethodOrNullAs<String>("getUri")?.startsWith("bilibili://live/") == true)
        ) return true
        return hidden && (isLowCountVideoPopular(obj) || durationVideoPopular(obj) || isContainsBlockKwdPopular(obj, base))
    }

    override fun startHook() {
        Log.d("startHook: Pegasus")

        fun hookPegasusFeedConvert(json: JsonHelper) {
            // P0 gate：所有 feed 相关开关都关闭时直接返回，不做任何字段查找/遍历。
            if (!feedConvertEnabled) return
            json.getObjectOrNull("config")?.apply {
                disableAutoRefresh()
                customSmallCoverWhRatio(json)
            }
            if (!hidden && !removeHomeAds && !aiVideoFilterEnabled) return
            val items = json.getObjectOrNull("items") as? ArrayList<Any> ?: return
            val before = items.size
            // P0：原先为了「首次 feed 打印每张卡片类型」先完整遍历一次 items（每项 new 一个
            // JsonHelper + 3 次字段查找），随后 removeAll 再遍历一次。这里合并进同一遍：
            // 日志仍然只在进程内第一次 feed 输出，但少了一整轮反射 + helper 分配。
            items.removeAll {
                val item = it.toJsonHelper(json.javaClass)
                val cardGoto = item.getObjectAs<String?>("card_goto").orEmpty()
                val cardType = item.getObjectAs<String?>("card_type").orEmpty()
                val goto = item.getObjectAs<String?>("goto").orEmpty()
                if (!loggedFeedItems) {
                    Log.d("pegasus item: card_goto=$cardGoto card_type=$cardType goto=$goto")
                }
                val isAd = adGotoTokens.any {
                    it in cardGoto || it in cardType || it in goto
                } || (item.getObjectOrNull("is_ad") as? Boolean) == true
                        || ((item.getObjectOrNull("cm_mark") as? Int) ?: 0) > 0
                val shouldRemove = (removeHomeAds && isAd) || (hidden && (filter.any {
                    it in cardGoto || it in cardType || it in goto
                } || isLowCountVideo(item) || isContainsBlockKwd(item) || durationVideo(item)))
                if (shouldRemove && isAd) {
                    Log.d("removed home ad: card_goto=$cardGoto card_type=$cardType goto=$goto")
                }
                shouldRemove
            }
            // 双列首页一次通常只有 10 张卡。先执行本地规则，AI 仅在剩余卡片中筛选。
            // 严格模式保留旧行为；默认至少留三行，避免空批次导致客户端停止补页。
            val minCards = if (sPrefs.getBoolean("ai_video_filter_strict", false)) 0 else 6
            if (aiVideoFilterEnabled && items.size > minCards) {
                runCatching {
                    val titles = items.map {
                        it.toJsonHelper(json.javaClass).getObjectAs<String?>("title").orEmpty()
                    }
                    val candidates = titles.indices.filter { titles[it].isNotBlank() }
                    val keep = me.iacn.biliroaming.network.AiVideoFilter.keepTitles(candidates.map { titles[it] })
                        ?: return@runCatching
                    val rejected = candidates.filterIndexed { i, _ -> keep.getOrNull(i) == false }
                    val remove = rejected.takeLast((items.size - minCards).coerceAtMost(rejected.size))
                    // 从后往前按下标删除，避免内容相同的卡片被 removeAll 一并删除。
                    for (index in remove.asReversed()) items.removeAt(index)
                    Log.d("Pegasus: AI 建议过滤 ${rejected.size}，实际过滤 ${remove.size}，保留 ${items.size}")
                }.onFailure { Log.e(it) }
            }
            if (!loggedFeedItems) loggedFeedItems = true
            Log.d("pegasus feed filtered: ${before - items.size}/${before} items removed")
            if (hidden) items.appendReasons(json.javaClass)
        }

        val feedConvertHooker: Hooker = hooker@{ param ->
            // gate 放在反射取 data 之前：未启用时连 getObjectField 都不做
            if (!feedConvertEnabled) return@hooker
            val result = param.result ?: return@hooker
            if (shouldSkipDuplicateConvert(result)) return@hooker
            val data = result.getObjectField("data") ?: return@hooker
            val json = data.toJsonHelper<FastjsonHelper>()
            hookPegasusFeedConvert(json)
        }
        instance.pegasusFeedClass?.let { clazz ->
            // 9.8.0: convert 被 R8 改名（如 e），参数为 ResponseBody，按签名动态查找
            val methodName = clazz.declaredMethods.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == instance.responseBodyClass
            }?.name ?: instance.pegasusFeed() ?: "convert"
            clazz.hookAfterMethod(
                methodName,
                instance.responseBodyClass ?: Object::class.java,
                hooker = feedConvertHooker
            )
            // 旧版兼容: convert(Object)
            if (methodName != "convert") {
                clazz.hookAfterMethod("convert", Object::class.java, hooker = feedConvertHooker)
            }
        }

        val parserConvertHooker: Hooker = hooker@{ param ->
            // gate 放在反射取 data 之前：未启用时连 getObjectField 都不做
            if (!feedConvertEnabled) return@hooker
            val result = param.result ?: return@hooker
            if (shouldSkipDuplicateConvert(result)) return@hooker
            val data = result.getObjectField("data") ?: return@hooker
            val json = data.toJsonHelper<GsonHelper>()
            hookPegasusFeedConvert(json)
        }
        instance.pegasusParserClass?.let { clazz ->
            val methodName = clazz.declaredMethods.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == instance.responseBodyClass
            }?.name ?: "convert"
            clazz.hookAfterMethod(
                methodName,
                instance.responseBodyClass ?: Object::class.java,
                hooker = parserConvertHooker
            )
            if (methodName != "convert") {
                clazz.hookAfterMethod("convert", Object::class.java, hooker = parserConvertHooker)
            }
        }

        // 热门流广告卡片（无需 hidden，随 remove_home_ads 生效）
        if (removeHomeAds) {
            instance.popularClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeIndex" else "index",
                "com.bapis.bilibili.app.show.popular.v1.PopularResultReq"
            ) { param ->
                param.result ?: return@hookAfterMethod
                param.result.callMethod("ensureItemsIsMutable")
                val items = param.result.callMethodAs<MutableList<Any>>("getItemsList")
                val beforeCount = items.size
                items.removeIf {
                    it.callMethod("getItemCase")?.toString() == "SMALL_COVER_V5_AD"
                }
                Log.d("popular ad filtered: ${beforeCount - items.size}/$beforeCount items removed")
            }
        }

        if (removeRelatePromote || removeRelateOnlyAv || removeRelateNothing || applyToRelate) {
            fun MutableList<Any>.filter() = removeAll {
                removeRelateNothing || isPromoteRelate(it) || isNotAvRelate(it) || (applyToRelate && (isLowCountRelate(it)
                        || isDurationInvalidRelate(it) || isContainsBlockKwdRelate(it)))
            }

            val promotedTypes = setOf(3, 4, 5, 6, 7, 8, 10)
            fun MutableList<Any>.filterUnite() = removeAll {
                if (removeRelateNothing) return@removeAll true
                // 新版本增加了番剧、历史记录等卡片，未选过滤时保留未知类型。
                if (removeRelateOnlyAv || removeRelatePromote) {
                    val type = it.callMethodOrNullAs<Int>("getRelateCardTypeValue")
                    if (removeRelateOnlyAv && type != null && type != 1) return@removeAll true
                    if (removeRelatePromote && type in promotedTypes) return@removeAll true
                }
                var shouldFiltered = false
                // av filter
                if (applyToRelate) {
                    if (it.callMethodAs("hasAv")) {
                        it.callMethodAs<Any>("getAv").let { av ->
                            val duration = av.callMethodAs<Long>("getDuration")
                            if (durationVideoUnite(duration)) {
                                shouldFiltered = true
                                return@let
                            }
                            if (av.callMethodAs("hasStat")) {
                                av.callMethodAs<Any>("getStat").let { stat ->
                                    if (stat.callMethodAs("hasVt")) {
                                        stat.callMethodAs<Any>("getVt").let { vt ->
                                            if (isLowCountVideoUnite(vt.callMethodAs<Long>("getValue"))) {
                                                shouldFiltered = true
                                                return@let
                                            }
                                        }
                                    }
                                }
                            }
                            // rcmd_reason 推荐理由
                            if (av.callMethodAs("hasRcmdReason")) {
                                av.callMethodAs<Any>("getRcmdReason").let { rcmd ->
                                    if (kwdFilterReasonList.isNotEmpty()) {
                                        val reason = rcmd.callMethodAs<String>("getText")
                                        if (kwdFilterReasonRegexMode && reason.isNotEmpty()) {
                                            if (kwdFilterReasonRegexes.any { reason.contains(it) })
                                                shouldFiltered = true
                                        } else if (reason.isNotEmpty()) {
                                            if (kwdFilterReasonList.any { reason.contains(it) })
                                                shouldFiltered = true
                                        }
                                    }
                                }
                            }
                        }
                        if (isContainsBlockKwdUnite(it)) {
                            shouldFiltered = true
                        }
                    }
                }
                shouldFiltered
            }

            instance.viewMossClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeView" else "view",
                instance.viewReqClass
            ) { param ->
                param.result ?: return@hookAfterMethod
                if (removeRelatePromote && removeRelateOnlyAv && removeRelateNothing) {
                    param.result.callMethod("clearRelates")
                    param.result.callMethod("clearPagination")
                    return@hookAfterMethod
                }
                param.result.callMethod("ensureRelatesIsMutable")
                param.result.callMethodAs<MutableList<Any>>("getRelatesList").filter()
            }
            instance.viewMossClass?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeRelatesFeed" else "relatesFeed",
                "com.bapis.bilibili.app.view.v1.RelatesFeedReq"
            ) { param ->
                param.result ?: return@hookAfterMethod
                param.result.callMethod("ensureListIsMutable")
                param.result.callMethodAs<MutableList<Any>>("getListList").filter()
            }

            instance.viewUniteMossClass?.run {
                hookAfterMethod(
                    if (instance.useNewMossFunc) "executeView" else "view",
                    instance.viewUniteReqClass
                ) { param ->
                    param.result ?: return@hookAfterMethod
                    param.result.callMethod("getTab")?.run {
                        callMethod("ensureTabModuleIsMutable")
                        callMethodAs<MutableList<Any>>("getTabModuleList").map { originalTabModules ->
                            if (!originalTabModules.callMethodAs<Boolean>("hasIntroduction")) return@map
                            originalTabModules.callMethodAs<Any>("getIntroduction").run {
                                callMethod("ensureModulesIsMutable")
                                callMethodAs<MutableList<Any>>("getModulesList").map { module ->
                                    if (!module.callMethodAs<Boolean>("hasRelates")) return@map
                                    module.callMethodAs<Any>("getRelates").run {
                                        callMethod("ensureCardsIsMutable")
                                        callMethodAs<MutableList<Any>>("getCardsList").filterUnite()
                                    }
                                }
                            }
                        }
                    }
                }
                hookAfterMethod(
                    if (instance.useNewMossFunc) "executeRelatesFeed" else "relatesFeed",
                    "com.bapis.bilibili.app.viewunite.v1.RelatesFeedReq"
                ) { param ->
                    param.result?.run {
                        callMethod("ensureRelatesIsMutable")
                        callMethodAs<MutableList<Any>>("getRelatesList").filterUnite()
                    }
                }
            }
        }

        fun hookDislikeReason(reason: Any?): Boolean {
            if (reason == null || reason.getLongField("id") !in blockReasonIds)
                return false
            val id = reason.getLongField("id")
            val name = reason.getObjectFieldAs<String?>("name").orEmpty()
            val value = name.substringAfter(":")
            when (id) {
                REASON_ID_TITLE -> {
                    val validValue =
                        if (kwdFilterTitleRegexMode) Regex.escape(value) else value
                    sPrefs.appendStringForSet("home_filter_keywords_title", validValue)
                }

                REASON_ID_RCMD_REASON -> {
                    val validValue =
                        if (kwdFilterReasonRegexMode) Regex.escape(value) else value
                    sPrefs.appendStringForSet("home_filter_keywords_reason", validValue)
                }

                REASON_ID_UP_ID -> {
                    sPrefs.appendStringForSet("home_filter_keywords_uid", value)
                }

                REASON_ID_UP_NAME -> {
                    val validValue =
                        if (kwdFilterUpnameRegexMode) Regex.escape(value) else value
                    sPrefs.appendStringForSet("home_filter_keywords_up", validValue)
                }

                REASON_ID_CATEGORY_NAME -> {
                    sPrefs.appendStringForSet("home_filter_keywords_category", value)
                }

                REASON_ID_CHANNEL_NAME -> {
                    sPrefs.appendStringForSet("home_filter_keywords_channel", value)
                }
            }
            Log.toast("添加成功", force = true)
            return true
        }

        if (hidden) instance.cardClickProcessorClass?.declaredMethods
            ?.find { it.name == instance.onFeedClicked() }?.hookBeforeMethod { param ->
                if (hookDislikeReason(param.args[2])) {
                    param.result = null
                }
            }

        if (hidden) "com.bilibili.pegasus.ext.threepoint.ThreePointKt".findClassOrNull(mClassLoader)
            ?.declaredMethods?.find { it.parameterTypes.size == 8 }
            ?.hookBeforeMethod {
                if (hookDislikeReason(it.args[3])) {
                    it.result = null
                }
            }

        if (!hidden && !hideTopEntrance && !hideSuggestFollow && !hideTopicList && !hidePopularLive) return
        fun MutableList<Any>.filterPopular() = removeIf {
            when (it.callMethod("getItemCase")?.toString()) {
                "SMALL_COVER_V5" -> {
                    val v5 = it.callMethod("getSmallCoverV5")
                    popularDataCount++
                    return@removeIf cardV5Handle(v5)
                }
                "POPULAR_TOP_ENTRANCE" -> {
                    return@removeIf hideTopEntrance
                }
                "RCMD_ONE_ITEM" -> {
                    popularDataCount++
                    return@removeIf hideSuggestFollow
                }
                "TOPIC_LIST" -> {
                    popularDataCount++
                    return@removeIf hideTopicList
                }
                else -> {
                    popularDataCount++
                    return@removeIf false
                }
            }
        }

        instance.popularClass?.hookBeforeMethod(
            if (instance.useNewMossFunc) "executeIndex" else "index",
            "com.bapis.bilibili.app.show.popular.v1.PopularResultReq"
        ) { param ->
            param.args ?: return@hookBeforeMethod

            val idx = param.args[0].getLongFieldOrNull("idx_")
            if (idx == null || idx == 0L) {
                popularDataCount = 0
                popularDataVersion = ""
                return@hookBeforeMethod
            }

            if (popularDataCount == 0L || popularDataVersion.isEmpty()) return@hookBeforeMethod
            param.args[0].setObjectField("lastParam_", popularDataVersion)
            param.args[0].setLongField("idx_", popularDataCount)
        }
        instance.popularClass?.hookAfterMethod(
            if (instance.useNewMossFunc) "executeIndex" else "index",
            "com.bapis.bilibili.app.show.popular.v1.PopularResultReq"
        ) { param ->
            param.result ?: return@hookAfterMethod

            param.result.callMethod("ensureItemsIsMutable")
            param.result.callMethodAs<MutableList<Any>>("getItemsList").filterPopular()
        }
    }
}
