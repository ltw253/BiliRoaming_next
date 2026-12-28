package me.iacn.biliroaming.network

import android.annotation.SuppressLint
import android.app.AndroidAppHelper
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.BuildConfig
import me.iacn.biliroaming.UGCPlayViewReply
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.hook.BangumiSeasonHook.Companion.lastSeasonInfo
import me.iacn.biliroaming.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream


/**
 * Created by iAcn on 2019/3/27
 * Email i@iacn.me
 */
object BiliRoamingApi {
    private const val BILI_SEASON_URL = "api.bilibili.com/pgc/view/v2/app/season"
    private const val BILI_SEARCH_URL = "/x/v2/search/type"
    private const val BILIPLUS_VIEW_URL = "www.biliplus.com/api/view"
    private const val BILI_MEDIA_URL = "www.bilibili.com/bangumi/media/md"
    private const val BILI_SECTION_URL = "api.bilibili.com/pgc/web/season/section"
    private const val BILI_PAGELIST = "api.bilibili.com/x/player/pagelist"
    private const val BILI_MODULE_TEMPLATE =
        "{\"data\": {},\"id\": 0,\"module_style\": {\"hidden\": 0,\"line\": 1},\"more\": \"查看更多\",\"style\": \"positive\",\"title\": \"选集\"}"
    private const val BILI_RIGHT_TEMPLATE =
        "{\"allow_demand\":0,\"allow_dm\":1,\"allow_download\":0,\"area_limit\":0}"
    private const val BILI_VIP_BADGE_TEMPLATE =
        "{\"bg_color\":\"#FB7299\",\"bg_color_night\":\"#BB5B76\",\"text\":\"%s\"}"

    private const val PATH_PLAYURL = "/pgc/player/api/playurl"
    private const val THAILAND_PATH_PLAYURL = "/intl/gateway/v2/ogv/playurl"
    private const val THAILAND_PATH_SUBTITLES = "/intl/gateway/v2/app/subtitle"
    private const val THAILAND_PATH_SEARCH = "/intl/gateway/v2/app/search/type"
    private const val THAILAND_PATH_SEASON = "/intl/gateway/v2/ogv/view/app/season"

    const val overseaTestParams =
        "cid=120453316&ep_id=285145&otype=json&fnval=16&module=pgc&platform=android&test=true"
    const val mainlandTestParams =
        "cid=13073143&ep_id=100615&otype=json&fnval=16&module=pgc&platform=android&test=true"

    // 测速取样用的公开稿件：B 站 8K 演示片，无需解析服务器即可取流
    private const val TEST_UGC_AID = 355749246L
    private const val TEST_UGC_CID = 1115447032L

    private val seasonCache: AtomicReference<Triple<Int, AtomicReference<String?>, CountDownLatch>?> =
        AtomicReference(null)

    @JvmStatic
    fun getSeason(info: Map<String, String?>, season: JSONObject?): String? {
        val seasonId = info.getOrDefault("season_id", null)?.toInt() ?: return null
        val cache = seasonCache.get()
        val cacheTuple = if (seasonId != 0) {
            if (cache?.first == seasonId) {
                cache.third.await()
                return cache.second.get()
            } else {
                Triple(seasonId, AtomicReference<String?>(null), CountDownLatch(1)).also {
                    seasonCache.compareAndSet(cache, it)
                }
            }
        } else null

        var seasonJson = season

        seasonJson = seasonJson ?: run {
            val query = mapOf(
                    "season_id" to seasonId.toString(),
            )
            val content = getContent(Uri.Builder().scheme("https").encodedAuthority(BILI_SEASON_URL).encodedQuery(signQuery(query)).toString())
            content?.toJSONObject()?.optJSONObject("data")
        } ?: run {
            val content = getContent(Uri.Builder().scheme("https").encodedAuthority("${BILI_MEDIA_URL}${seasonId}").toString()) ?: return@run null
            val json = Regex("""[\w\W]*window\.__INITIAL_STATE__=(.*);\(function\(\)[\w\W]*""").matchEntire(content)?.groupValues?.get(1)?.toJSONObject() ?: return@run null
            json.optJSONObject("mediaInfo")?.also {
                it.put("modules", JSONArray().put(JSONObject().put("data", JSONObject().put("seasons", it.optJSONObject("seasons")))))
            }
        }

        seasonJson = seasonJson?.let {
            fixSection(it)
            fixEpisodes(it)
            fixPrevueSection(it)
            reconstructModules(it)
            fixRight(it)
            JSONObject().put("code", 0).put("result", it)
        } ?: run {
            val thUrl = normalizeServerHost(sPrefs.getString("th_server", null))
            val mobiApp = sPrefs.getString("th_server_platform", platform)!!
            if (thUrl != null) {
                val builder = Uri.Builder()
                builder.scheme("https").encodedAuthority(thUrl)
                        .encodedPath(THAILAND_PATH_SEASON)
                        .appendQueryParameter("s_locale", "zh_SG")
                        .appendQueryParameter("access_key", instance.getCustomizeAccessKey("th_server"))
                        .appendQueryParameter("mobi_app", "bstar_a")
                        .appendQueryParameter("build", "1080003")
                        .appendQueryParameter("season_id", seasonId.toString())
                        .appendQueryParameter("ep_id", info.getOrDefault("ep_id", "0"))
                getContent(builder.toString(), mobiApp)?.toJSONObject()?.also {
                    it.optJSONObject("result")?.let { result ->
                        fixThailandSeason(result)
                        return@run it
                    }
                    checkErrorToast(it, true)
                }
            } else {
                checkErrorToast("""{"code" = -404, "message" = "未设置泰区解析服务器"}""".toJSONObject())
            }
            null
        }
        return seasonJson?.toString().also {
            if (seasonJson?.optInt("code", -1) == 0)
                cacheTuple?.second?.set(it)
            cacheTuple?.third?.countDown()
        }
    }

    @JvmStatic
    fun getAreaSeason(area: String, seasonId: String): JSONObject? {
        val host = normalizeServerHost(sPrefs.getString("${area}_server", null)) ?: return null
        val accessKey = instance.getCustomizeAccessKey("${area}_server") ?: ""
        val mobiApp = sPrefs.getString("${area}_server_platform", platform) ?: platform
        val uri = Uri.Builder().scheme("https").encodedAuthority(host)
            .encodedPath("/pgc/view/v2/app/season")
            .encodedQuery(
                signQuery(
                    mapOf("season_id" to seasonId, "ep_id" to "0"),
                    mapOf("area" to area, "access_key" to accessKey)
                )
            )
            .toString()
        val content = getContent(uri, mobiApp) ?: return null
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return null
        if (json.optInt("code", -1) != 0) {
            Log.w("getAreaSeason failed area=$area season=$seasonId msg=${json.optString("message")}")
            return null
        }
        return json.optJSONObject("result") ?: json.optJSONObject("data")
    }

    private fun collectSeasonEpisodes(season: JSONObject): List<JSONObject> {
        val result = LinkedHashMap<Long, JSONObject>()
        fun add(arr: JSONArray?) {
            arr ?: return
            for (i in 0 until arr.length()) {
                val ep = arr.optJSONObject(i) ?: continue
                val id = ep.optLong("id").takeIf { it > 0 } ?: ep.optLong("ep_id")
                if (id > 0) result.putIfAbsent(id, ep)
            }
        }
        add(season.optJSONArray("episodes"))
        val sections = season.optJSONArray("section")
        if (sections != null) {
            for (i in 0 until sections.length()) add(sections.optJSONObject(i)?.optJSONArray("episodes"))
        }
        val modules = season.optJSONArray("modules")
        if (modules != null) {
            for (i in 0 until modules.length()) {
                val data = modules.optJSONObject(i)?.optJSONObject("data") ?: continue
                add(data.optJSONArray("episodes"))
                val seasons = data.optJSONArray("seasons") ?: continue
                for (j in 0 until seasons.length()) add(seasons.optJSONObject(j)?.optJSONArray("episodes"))
            }
        }
        return result.values.toList()
    }

    @JvmStatic
    fun getAreaSeasonByEpId(area: String, epId: String): JSONObject? {
        val host = normalizeServerHost(sPrefs.getString("${area}_server", null)) ?: return null
        val accessKey = instance.getCustomizeAccessKey("${area}_server") ?: ""
        val mobiApp = sPrefs.getString("${area}_server_platform", platform) ?: platform
        val uri = Uri.Builder().scheme("https").encodedAuthority(host)
            .encodedPath("/pgc/view/web/season")
            .encodedQuery(
                signQuery(
                    mapOf("ep_id" to epId),
                    mapOf("area" to area, "access_key" to accessKey)
                )
            )
            .toString()
        val content = getContent(uri, mobiApp) ?: return null
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return null
        if (json.optInt("code", -1) != 0) {
            Log.w("getAreaSeasonByEpId failed area=$area ep=$epId msg=${json.optString("message")}")
            return null
        }
        return json.optJSONObject("result") ?: json.optJSONObject("data")
    }

    @JvmStatic
    fun getSeasonEpisodesByEpId(
        epId: Long,
        preferredArea: String? = null
    ): Pair<JSONObject, List<JSONObject>>? {
        val areas = ArrayList<String>()
        preferredArea?.takeIf { it.isNotBlank() }?.let { areas.add(it) }
        areas.addAll(listOf("hk", "tw", "cn"))
        for (area in areas.distinct()) {
            val season = getAreaSeasonByEpId(area, epId.toString()) ?: continue
            val episodes = collectSeasonEpisodes(season)
            if (episodes.isNotEmpty()) return season to episodes
        }
        return null
    }

    @JvmStatic
    fun getSeasonEpisodes(
        seasonId: String,
        preferredArea: String? = null
    ): Pair<JSONObject, List<JSONObject>>? {
        val areas = ArrayList<String>()
        preferredArea?.takeIf { it.isNotBlank() }?.let { areas.add(it) }
        areas.addAll(listOf("hk", "tw", "cn"))
        for (area in areas.distinct()) {
            val season = getAreaSeason(area, seasonId) ?: continue
            val episodes = collectSeasonEpisodes(season)
            if (episodes.isNotEmpty()) return season to episodes
        }
        val direct = getSeason(mapOf("season_id" to seasonId, "ep_id" to "0"), null)
            ?.toJSONObject()?.optJSONObject("result") ?: return null
        val episodes = collectSeasonEpisodes(direct)
        return if (episodes.isNotEmpty()) direct to episodes else null
    }

    @JvmStatic
    private fun fixSection(result: JSONObject) {
        val seasonId = result.optString("season_id")
        val uri = Uri.Builder()
            .scheme("https")
            .encodedAuthority(BILI_SECTION_URL)
            .appendQueryParameter("season_id", seasonId)
            .toString()
        val sectionJson = getContent(uri).toJSONObject().optJSONObject("result") ?: return
        val sections = sectionJson.optJSONArray("section") ?: return

        for ((i, section) in sections.iterator().withIndex()) {
            section.put("episode_id", i)
            val newEpisodes = JSONArray()
            for (episode in section.optJSONArray("episodes").orEmpty()) {
                newEpisodes.put(episode)
            }
            section.put("episodes", newEpisodes)
        }
        result.put("section", sections)
        result.optJSONObject("newest_ep")?.run {
            put("title", optString("index"))
            result.put("new_ep", this)
        }

        val newEpisodes = JSONArray()
        for (episode in sectionJson.optJSONObject("main_section")?.optJSONArray("episodes")
            .orEmpty()) {
            newEpisodes.put(episode)
        }
        result.put("episodes", newEpisodes)
    }

    @JvmStatic
    fun getPagelist(aid: String) = getContent(
        Uri.Builder().scheme("https")
            .encodedAuthority(BILI_PAGELIST)
            .appendQueryParameter("aid", aid).toString()
    )?.toJSONObject()?.let {
        if (it.optInt("code", -1) == 0) it else null
    }

    @JvmStatic
    fun getThailandSubtitles(epId: String?): String? {
        Log.d("Getting subtitle $epId form thailand")
        epId ?: return null
        val thUrl = normalizeServerHost(sPrefs.getString("th_server", null)) ?: return null
        val uri = Uri.Builder()
            .scheme("https")
            .encodedAuthority(thUrl)
            .encodedPath(THAILAND_PATH_SUBTITLES)
            .appendQueryParameter("ep_id", epId)
            .toString()
        return getContent(uri)
    }

    @JvmStatic
    fun getAreaSearchBangumi(query: Map<String, String>, area: String, type: String): String? {
        if (area == "th") {
            return getThailandSearchBangumi(query, type)
        }
        val hostUrl = normalizeServerHost(sPrefs.getString(area + "_server", null)) ?: return null
        val uri = Uri.Builder()
            .scheme("https")
            .encodedAuthority(hostUrl)
            .encodedPath(BILI_SEARCH_URL)
            .encodedQuery(
                signQuery(
                    query, mapOf(
                        "type" to type,
                        "build" to "6400000",
                        "area" to area,
                    )
                )
            )
            .toString()
        return getContent(uri)
    }

    @JvmStatic
    fun getThailandSearchBangumi(query: Map<String, String>, type: String): String? {
        val thUrl = normalizeServerHost(sPrefs.getString("th_server", null)) ?: return null
        val uri = Uri.Builder()
            .scheme("https")
            .encodedAuthority(thUrl)
            .encodedPath(THAILAND_PATH_SEARCH)
            .encodedQuery(
                signQuery(
                    query, mapOf(
                        "type" to type,
                        "appkey" to "7d089525d3611b1c",
                        "build" to "1001310",
                        "mobi_app" to "bstar_a",
                        "platform" to "android",
                        "s_locale" to "zh_SG",
                        "c_locale" to "zh_SG",
                        "sim_code" to "52004",
                        "lang" to "hans",
                    )
                )
            )
            .toString()
        return getContent(uri)?.replace(
            "bstar://bangumi/season/",
            "https://bangumi.bilibili.com/anime/"
        )
    }

    @JvmStatic
    private fun fixPrevueSection(result: JSONObject) {
        result.put("prevueSection", result.optJSONObject("section"))
    }

    @JvmStatic
    private fun fixEpisodes(result: JSONObject, sid: Int = 0) {
        val episodes = result.optJSONArray("episodes")
        for ((eid, episode) in episodes.orEmpty().iterator().withIndex()) {
            fixRight(episode)
            if (episode.optInt("badge_type", -1) == 0)
                episode.remove("badge_info")
            if (episode.optString("badge") != "受限")
                episode.put(
                    "badge_info",
                    JSONObject(BILI_VIP_BADGE_TEMPLATE.format(episode.optString("badge")))
                )
            episode.put("ep_index", eid + 1)
            episode.put("section_index", sid + 1)
        }
        for ((off, section) in result.optJSONArray("section").orEmpty().iterator().withIndex()) {
            fixEpisodes(section, sid + off + 1)
        }
    }

    @JvmStatic
    private fun reconstructModules(result: JSONObject) {
        var id = 0
        val module = BILI_MODULE_TEMPLATE.toJSONObject()
        val episodes = result.optJSONArray("episodes")
        module.optJSONObject("data")?.put("episodes", episodes)
        module.put("id", ++id)
        val modules = arrayListOf(module)

        if (result.has("section")) {
            val sections = result.optJSONArray("section")
            for (section in sections.orEmpty()) {
                val sectionModule = BILI_MODULE_TEMPLATE.toJSONObject()
                    .put("data", section)
                    .put("style", "section")
                    .put("title", section.optString("title"))
                    .put("id", ++id)
                modules.add(sectionModule)
            }
        }
        if (result.has("seasons")) {
            val seasons = result.optJSONArray("seasons")
            for (season in seasons.orEmpty()) {
                season.put("title", season.optString("season_title"))
            }
            val seasonModule = BILI_MODULE_TEMPLATE.toJSONObject()
            seasonModule.put("data", JSONObject().put("seasons", seasons))
                .put("style", "season")
                .put("title", "")
                .put("id", ++id)
                .put("module_style", JSONObject("{\"line\": 1}"))
            modules.add(seasonModule)

        }
        // work around
        result.put("modules", JSONArray(modules))
    }

    @JvmStatic
    private fun fixRight(result: JSONObject) {
        result.optJSONObject("rights")?.run {
            put("area_limit", 0)
            put("allow_dm", 1)
        } ?: run { result.put("rights", BILI_RIGHT_TEMPLATE.toJSONObject()) }
    }
    class CustomServerException(private val errors: Map<String, String>) : Throwable() {
        override val message: String
            get() = errors.asSequence().joinToString("\n") { "${it.key}: ${it.value}" }.trim()
    }

    @JvmStatic
    fun getPlayUrl(queryString: String?, priorityArea: Array<String>? = null): String? {
        queryString ?: return null
        val twUrl = normalizeServerHost(sPrefs.getString("tw_server", null))
        val hkUrl = normalizeServerHost(sPrefs.getString("hk_server", null))
        val cnUrl = normalizeServerHost(sPrefs.getString("cn_server", null))
        val thUrl = normalizeServerHost(sPrefs.getString("th_server", null))

        val hostList = LinkedHashMap<String, String>(4, 1f, true)

        if (hostList.isEmpty())
        // reversely
            linkedMapOf("tw" to twUrl, "hk" to hkUrl, "th" to thUrl, "cn" to cnUrl).filterKeys {
                if (!sPrefs.getString("${it}_server_accessKey", null).isNullOrEmpty())
                    return@filterKeys true
                it != (runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } ?: true)
            }.filterValues {
                it != null
            }.mapValuesTo(hostList) {
                it.value!!
            }

        val epIdStartIdx = queryString.indexOf("ep_id=")
        val epIdEndIdx = queryString.indexOf("&", epIdStartIdx)
        val epId = queryString.substring(epIdStartIdx + 6, epIdEndIdx)

        if (!lastSeasonInfo.containsKey("ep_ids") || lastSeasonInfo["ep_ids"]?.contains(epId) != true)
            lastSeasonInfo.clear()

        lastSeasonInfo["title"]?.run {
            if (contains(Regex("僅.*台")) && twUrl != null) hostList["tw"]
            if (contains(Regex("僅.*港")) && hkUrl != null) hostList["hk"]
            if (contains(Regex("[仅|僅].*[东南亚|其他]")) && thUrl != null) hostList["th"]
        }

        priorityArea?.forEach { area ->
            if (hostList.containsKey(area)) hostList[area]
        }

        if (hostList.isEmpty()) return null

        Log.d(
            "getPlayUrl areas=${hostList.keys.joinToString(",")} ep=${queryParam(queryString, "ep_id")} " +
                "cid=${queryParam(queryString, "cid")} qn=${queryParam(queryString, "qn")} " +
                "fnval=${queryParam(queryString, "fnval")}"
        )

        val seasonId = lastSeasonInfo["season_id"] ?: if (epId.isEmpty()) null else "ep$epId"

        if (seasonId != null && sCaches.contains(seasonId)) {
            val cachedArea = sCaches.getString(seasonId, null)
            if (hostList.containsKey(cachedArea)) {
                Log.d("use cached area $cachedArea for $seasonId")
                hostList[cachedArea]
            }
        }

        val errors: MutableMap<String, String> = mutableMapOf()

        for ((area, host) in hostList.toList().asReversed()) {
            val accessKey = instance.getCustomizeAccessKey("${area}_server") ?: ""
            val mobiApp = sPrefs.getString("${area}_server_platform", platform)!!
            val extraMap = if (area == "th") mapOf(
                "area" to area,
                "appkey" to "7d089525d3611b1c",
                "build" to "1001310",
                "mobi_app" to "bstar_a",
                "platform" to "android",
                "access_key" to accessKey,
            )
            else mapOf(
                "area" to area,
                "access_key" to accessKey,
            )
            val path = if (area == "th") THAILAND_PATH_PLAYURL else PATH_PLAYURL
            val uri = Uri.Builder()
                .scheme("https")
                .encodedAuthority(host)
                .encodedPath(path)
                .encodedQuery(signQuery(queryString, extraMap))
                .toString()
            val result = getContentResult(uri, mobiApp)
            val body = result.body
            if (body != null) {
                Log.d("use server $area $host for playurl")
                if (body.contains("\"code\":0")) {
                    lastSeasonInfo["area"] = area
                    lastSeasonInfo["epid"] = epId
                    if (seasonId != null && !sCaches.contains(seasonId) || sCaches.getString(
                            seasonId,
                            null
                        ) != area
                    ) {
                        sCaches.edit().run {
                            putString(seasonId, area)
                            lastSeasonInfo["ep_ids"]?.split(";")
                                ?.forEach { epId -> putString("ep$epId", area) }
                            apply()
                        }
                    }
                    return if (area == "th") fixThailandPlayurl(body) else body
                }
                val json = runCatching { JSONObject(body) }.getOrNull()
                val code = json?.optInt("code", Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
                val message = json?.optString("message").orEmpty()
                Log.w("playurl $area failed code=${code ?: "-"} msg=$message")
                errors.put(
                    area,
                    when {
                        message.isNotEmpty() -> message
                        code != null -> "code=$code"
                        else -> "响应格式错误"
                    }
                )
            } else {
                Log.w("playurl $area request failed: ${result.error}")
                errors.putIfAbsent(area, "服务器不可用(${result.error ?: "unknown"})")
            }
        }
        throw CustomServerException(errors)
    }

    private fun normalizeServerHost(raw: String?): String? =
        raw?.trim()
            ?.replace(Regex("^https?://"), "")
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() }

    private fun queryParam(query: String?, key: String): String =
        query?.split('&')
            ?.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')
            ?.takeIf { it.length <= 32 }
            ?: "-"

    /**
     * 获取 UPOS / CDN 测速用的播放地址。
     *
     * 旧实现只从自有解析服务器取地址：未配置解析服务器、或解析服务器对测试剧集返回错误时，
     * 测速会直接失败。这里按可用性依次回退，任一来源失败都不会中断整个测速：
     * 1. 客户端内 playView（gRPC），复用 App 自身登录态，不依赖解析服务器；
     * 2. 官方 playurl 接口；
     * 3. 自有解析服务器（与原行为一致，优先用与当前地区相反的服务器）。
     *
     * 各来源拿到的都是 upgcxcode 直链，路径与签名与 host 无关，替换 authority 即可测各镜像服务器。
     */
    @JvmStatic
    fun getSpeedTestUrl(): String? {
        // 1. 客户端内 playView，无需解析服务器，通常也是最快的一条
        runCatchingOrNull { getPlayViewTestUrl() }?.let {
            Log.d("测速地址来源: 客户端 playView")
            return it
        }

        // 2. 官方 playurl 接口
        runCatchingOrNull { getOfficialTestUrl() }?.let {
            Log.d("测速地址来源: 官方 playurl 接口")
            return it
        }

        // 3. 自有解析服务器
        runCatchingOrNull {
            val cn = runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } == "cn"
            val json = if (cn) {
                getPlayUrl(overseaTestParams, arrayOf("hk", "tw"))
            } else {
                getPlayUrl(mainlandTestParams, arrayOf("cn"))
            }
            json?.toJSONObject()?.extractSpeedTestUrl()
        }?.let {
            Log.d("测速地址来源: 解析服务器")
            return it
        }

        Log.w("获取测速地址失败：playView / 官方接口 / 解析服务器均不可用")
        return null
    }

    /** 直连官方接口取一条直链，不依赖解析服务器。 */
    private fun getOfficialTestUrl(): String? {
        val cn = runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } == "cn"
        val testParams = if (cn) mainlandTestParams else overseaTestParams

        // PGC 播放接口：返回结构里 dash 直接在顶层
        runCatchingOrNull {
            val uri = Uri.Builder()
                .scheme("https")
                .encodedAuthority("api.bilibili.com")
                .encodedPath(PATH_PLAYURL)
                .encodedQuery(signQuery(testParams))
                .toString()
            getContent(uri)?.toJSONObject()?.extractSpeedTestUrl()
        }?.let { return it }

        // UGC 播放接口：dash 在 data 里
        runCatchingOrNull {
            val uri = Uri.Builder()
                .scheme("https")
                .encodedAuthority("api.bilibili.com")
                .encodedPath("/x/player/playurl")
                .encodedQuery(
                    signQuery(
                        mapOf(
                            "avid" to TEST_UGC_AID.toString(),
                            "cid" to TEST_UGC_CID.toString(),
                            "qn" to "64",
                            "fnval" to "16",
                            "fnver" to "0",
                            "fourk" to "1",
                        )
                    )
                )
                .toString()
            getContent(uri)?.toJSONObject()?.optJSONObject("data")?.extractSpeedTestUrl()
        }?.let { return it }

        return null
    }

    /** 走客户端内部的 gRPC 播放接口，复用 App 自身的登录态，无需解析服务器。 */
    private fun getPlayViewTestUrl(): String? {
        val request = instance.playViewReqClass?.new()?.apply {
            callMethod("setAid", TEST_UGC_AID)
            callMethod("setCid", TEST_UGC_CID)
            callMethod("setQn", 64)
            callMethod("setFnval", 16)
            callMethod("setFourk", true)
            callMethod("setForceHost", 2)
        } ?: return null
        val data = instance.playURLMossClass?.new()
            ?.callMethod("playView", request)
            ?.callMethodAs<ByteArray>("toByteArray") ?: return null
        val info = UGCPlayViewReply.parseFrom(data).videoInfo ?: return null
        // 优先音频：文件小，测速快且省流量；没有音频（如纯 BGM 片段）时退回低码率视频
        for (item in info.dashAudioList.sortedBy { it.bandwidth }) {
            normalizeTestUrl(item.baseUrl)?.let { return it }
        }
        val streams = info.streamListList.orEmpty()
            .sortedBy { it.dashVideo.bandwidth }
        for (stream in streams) {
            normalizeTestUrl(stream.dashVideo.baseUrl)?.let { return it }
        }
        return null
    }

    /**
     * 兼容 audio / dolby / flac / video 等不同返回结构。
     * 优先取码率最低的音频：文件小、测速耗时短，流量占用也少。
     */
    private fun JSONObject.extractSpeedTestUrl(): String? {
        val dash = optJSONObject("dash") ?: return null
        val audios = mutableListOf<JSONObject>()
        for (item in dash.optJSONArray("audio") ?: JSONArray()) audios.add(item)
        dash.optJSONObject("dolby")?.optJSONArray("audio")?.let { array ->
            for (item in array) audios.add(item)
        }
        dash.optJSONObject("flac")?.optJSONObject("audio")?.let { audios.add(it) }

        audios.sortedBy { it.optInt("bandwidth", Int.MAX_VALUE) }.forEach { item ->
            normalizeTestUrl(item.optString("base_url"))?.let { return it }
        }
        val videos = dash.optJSONArray("video")?.asSequence<JSONObject>()?.toList().orEmpty()
            .sortedBy { it.optInt("id", Int.MAX_VALUE) }
        for (item in videos) {
            normalizeTestUrl(item.optString("base_url"))?.let { return it }
        }
        return null
    }

    /**
     * 归一化为可测速的地址：
     * UPOS 镜像只提供 http 服务，这里仅降级协议头；
     * PCDN（IP:Port）地址无法替换成镜像域名，直接跳过。
     */
    private fun normalizeTestUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val authority = runCatchingOrNull { Uri.parse(url).authority }.orEmpty()
        if (Regex("""^\d{1,3}(\.\d{1,3}){3}""").containsMatchIn(authority)) return null
        return url.replaceFirst("https://", "http://")
    }

    @JvmStatic
    fun fixThailandPlayurl(result: String): String {
        val input = JSONObject(result)
        val videoInfo = result.toJSONObject().optJSONObject("data")?.optJSONObject("video_info")
        val streamList = videoInfo?.optJSONArray("stream_list")
        val dashAudio = videoInfo?.optJSONArray("dash_audio")

        val output = JSONObject().apply {
            put("format", "flv720")
            put("type", "DASH")
            put("result", "suee")
            put("video_codecid", 7)
            put("no_rexcode", 0)

            put("code", input.optInt("code"))
            put("message", input.optInt("message"))
            put("timelength", videoInfo?.optInt("timelength"))
            put("quality", videoInfo?.optInt("quality"))
            put("accept_format", "hdflv2_4k,hdflv2_hdr,hdflv2_dolby,hdflv2,flv,flv720,flv480,mp4")
        }

        val acceptQuality = JSONArray()
        val acceptDescription = JSONArray()

        val dash = JSONObject().apply {
            put("duration", 0)
            put("minBufferTime", 0.0)
            put("min_buffer_time", 0.0)
        }
        val fixedAudio = JSONArray().apply {
            for (audio in dashAudio.orEmpty()) {
                put(audio)
            }
        }
        dash.put("audio", fixedAudio)

        val supportFormats = JSONArray()
        val dashVideo = JSONArray()
        for (stream in streamList.orEmpty()) {
            if (stream.optJSONObject("dash_video")?.optString("base_url").isNullOrBlank()) {
                continue
            }
            stream.optJSONObject("stream_info")?.let {
                supportFormats.put(it)
            }
            stream.optJSONObject("stream_info")?.let {
                acceptQuality.put(it.optInt("quality"))
            }
            stream.optJSONObject("stream_info")?.let {
                acceptDescription.put(it.optString("new_description"))
            }
            stream.optJSONObject("dash_video")?.let {
                it.put("id", stream.optJSONObject("stream_info")?.optInt("quality"))
                dashVideo.put(it)
            }
        }
        dash.put("video", dashVideo)

        output.put("accept_quality", acceptQuality)
        output.put("accept_description", acceptDescription)
        output.put("support_formats", supportFormats)
        output.put("dash", dash)

        return output.toString()
    }

    @JvmStatic
    fun fixThailandSeason(result: JSONObject) {
        val episodes = JSONArray()

        // 强制已追番
        result.optJSONObject("user_status")?.put("follow", 1)

        for ((mid, module) in result.optJSONArray("modules").orEmpty().iterator().withIndex()) {
            val data = module.optJSONObject("data") ?: continue
            val sid = module.optInt("id", mid + 1)
            for ((eid, ep) in data.optJSONArray("episodes").orEmpty()
                .iterator().withIndex()) {
                if (ep.optInt("status") == 13) {
                    ep.put("badge", "泰区会员")
                    ep.put("badge_info", JSONObject().apply {
                        put("bg_color", "#FB7299")
                        put("bg_color_night", "#BB5B76")
                        put("text", "泰区会员")
                    })
                }
                ep.put("status", 2)
                ep.put("episode_status", 2)
                ep.put("ep_id", ep.optInt("id"))
                ep.put("index", ep.optString("title"))
                ep.put("link", "https://www.bilibili.com/bangumi/play/ep${ep.optInt("id")}")
                ep.put("indexTitle", ep.optString("long_title"))
                ep.put("ep_index", eid + 1)
                ep.put("section_index", sid + 1)
                fixRight(ep)
                if (ep.optInt("cid", 0) == 0) {
                    ep.put("cid", ep.optInt("id"))
                    if (!sPrefs.getBoolean("force_th_comment", false))
                        ep.optJSONObject("rights")?.put("allow_dm", 0)
                }
                if (ep.optInt("aid", 0) == 0) {
                    ep.put("aid", result.optInt("season_id"))
                    if (!sPrefs.getBoolean("force_th_comment", false))
                        ep.optJSONObject("rights")?.put("area_limit", 1)
                }
                ep.put("duration", 114514)
                episodes.put(ep)
            }
            data.put("id", sid)
        }

        result.put("episodes", episodes)
        val style = JSONArray()
        for (i in result.optJSONArray("styles").orEmpty()) {
            style.put(i.optString("name"))
        }
        result.put("style", style)
        result.optJSONObject("rights")?.put("watch_platform", 1)
            ?.put("allow_comment", 0)
        result.apply {
            put("actors", result.optJSONObject("actor")?.optString("info"))
            put("is_paster_ads", 0)
            put("jp_title", result.optString("origin_name"))
            put("newest_ep", result.optJSONObject("new_ep"))
            put("season_status", result.optInt("status"))
            put("season_title", result.optString("title"))
            put("total_ep", episodes.length())
        }
    }

    @JvmStatic
    fun getView(queryString: String?): String? {
        val builder = Uri.Builder()
        builder.scheme("https").encodedAuthority(BILIPLUS_VIEW_URL)
        builder.encodedQuery(queryString)
        builder.appendQueryParameter("module", "bangumi")
        builder.appendQueryParameter("otype", "json")
        builder.appendQueryParameter("platform", "android")
        return getContent(builder.toString())
    }

    data class HttpResult(val body: String?, val error: String?)

    private const val MAIN_THREAD_WAIT_MS = 4000L
    private const val MAIN_THREAD_SKIP_MS = 5000L
    @Volatile
    private var lastMainThreadTimeoutAt = 0L

    private val networkExecutor by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "BiliRoaming-net").apply { isDaemon = true }
        }
    }

    fun getContent(urlString: String, mobiApp: String = platform): String? =
        getContentResult(urlString, mobiApp).body

    /** 主线程调用时把网络 I/O 放到后台线程，避免 NetworkOnMainThreadException。 */
    fun getContentResult(urlString: String, mobiApp: String = platform): HttpResult {
        val android7WebView = Build.VERSION.SDK_INT == Build.VERSION_CODES.N &&
            urlString.startsWith("https") &&
            !urlString.contains("bilibili.com")
        if (!android7WebView && Looper.myLooper() == Looper.getMainLooper()) {
            val now = SystemClock.elapsedRealtime()
            if (lastMainThreadTimeoutAt != 0L && now - lastMainThreadTimeoutAt < MAIN_THREAD_SKIP_MS) {
                return HttpResult(null, "上一个请求超时，跳过")
            }
            val future = networkExecutor.submit<HttpResult> {
                getContentResultBlocking(urlString, mobiApp)
            }
            return try {
                future.get(MAIN_THREAD_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                lastMainThreadTimeoutAt = SystemClock.elapsedRealtime()
                val host = runCatching { URL(urlString).host }.getOrDefault("-")
                Log.e("getContent error: 主线程等待超时 host=$host")
                HttpResult(null, "主线程等待超时")
            } catch (e: Throwable) {
                val cause = e.cause ?: e
                val detail = "${cause.javaClass.simpleName}${cause.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}".take(160)
                Log.e("getContent error: $detail")
                HttpResult(null, detail)
            }
        }
        return getContentResultBlocking(urlString, mobiApp)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getContentResultBlocking(urlString: String, mobiApp: String = platform): HttpResult {
        val timeout = 10000
        return try {
            // Work around for android 7
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.N &&
                urlString.startsWith("https") &&
                !urlString.contains("bilibili.com")
            ) {
                Log.d("Found Android 7, try to bypass ssl issue")
                val handler = Handler(AndroidAppHelper.currentApplication().mainLooper)
                val listener = object : Any() {
                    val latch = CountDownLatch(1)
                    var result = ""

                    @Suppress("UNUSED")
                    @JavascriptInterface
                    fun callback(r: String) {
                        result = r
                        latch.countDown()
                    }
                }
                handler.post {
                    val webView = WebView(currentContext, null)
                    webView.addJavascriptInterface(listener, "listener")
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.settings?.javaScriptEnabled = true
                            view?.loadUrl("javascript:listener.callback(document.documentElement.innerText)")
                        }
                    }
                    webView.loadUrl(
                        urlString, mapOf(
                            "x-from-biliroaming" to BuildConfig.VERSION_NAME,
                            "platform-from-biliroaming" to mobiApp,
                            "Build" to BuildConfig.VERSION_CODE.toString()
                        )
                    )
                }
                try {
                    if (!listener.latch.await((timeout * 2).toLong(), TimeUnit.MILLISECONDS)) {
                        Log.toast("连接超时，请重试")
                        return HttpResult(null, "连接超时")
                    }
                } catch (e: InterruptedException) {
                    return HttpResult(null, "连接中断")
                }
                return HttpResult(listener.result, null)
            } else {
                val url = URL(urlString)
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("Build", BuildConfig.VERSION_CODE.toString())
                connection.connectTimeout = timeout
                connection.readTimeout = timeout
                connection.setRequestProperty("x-from-biliroaming", BuildConfig.VERSION_NAME)
                connection.setRequestProperty(
                    "Accept-Encoding",
                    "${if (instance.brotliInputStreamClass != null) "br," else ""}gzip,deflate"
                )
                connection.setRequestProperty("platform-from-biliroaming", mobiApp)
                connection.connect()

                val code = connection.responseCode
                val enc = connection.contentEncoding?.lowercase()
                val contentLength = connection.contentLengthLong
                val transferEncoding = connection.getHeaderField("Transfer-Encoding")
                if (code != HttpURLConnection.HTTP_OK) {
                    val errText = runCatching {
                        connection.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }
                    }.getOrNull().orEmpty().replace(Regex("\\s+"), " ").take(160)
                    Log.e(
                        "getContent HTTP $code host=${url.host} path=${url.path} " +
                            "enc=${enc ?: "-"} len=$contentLength te=${transferEncoding ?: "-"} " +
                            "body=${errText.take(120)}"
                    )
                    return HttpResult(null, "HTTP $code" + if (errText.isNotBlank()) ": $errText" else "")
                }

                val inputStream = connection.inputStream
                val decoded = when (enc) {
                    "gzip" -> GZIPInputStream(inputStream)
                    "br" -> {
                        val cls = instance.brotliInputStreamClass
                        if (cls == null) {
                            inputStream.close()
                            return HttpResult(null, "Content-Encoding=br 但 BrotliInputStream 不可用")
                        }
                        cls.new(inputStream) as InputStream
                    }
                    "deflate" -> InflaterInputStream(inputStream)
                    null, "", "identity" -> inputStream
                    else -> {
                        inputStream.close()
                        Log.e("getContent unsupported enc=$enc host=${url.host} path=${url.path}")
                        return HttpResult(null, "不支持的 Content-Encoding: $enc")
                    }
                }
                val bytes = decoded.use { it.readBytes() }
                val text = String(bytes, Charsets.UTF_8)
                Log.d(
                    "getContent host=${url.host} path=${url.path} code=$code enc=${enc ?: "-"} " +
                        "len=$contentLength te=${transferEncoding ?: "-"} bytes=${bytes.size}"
                )
                HttpResult(text, null)
            }
        } catch (e: Throwable) {
            val detail = "${e.javaClass.simpleName}${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}".take(160)
            Log.e("getContent error: $detail")
            HttpResult(null, detail)
        }
    }

}
