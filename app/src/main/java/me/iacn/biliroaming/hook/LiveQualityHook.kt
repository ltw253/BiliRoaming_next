package me.iacn.biliroaming.hook

import android.net.Uri
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import org.json.JSONArray
import org.json.JSONObject

class LiveQualityHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    override fun startHook() {
        fun targetQuality() = qualityPrefValue("live_quality")
        if (listOf("live_quality_wifi", "live_quality_cell", "live_quality").none {
                (sPrefs.getString(it, null)?.toIntOrNull() ?: 0) > 0
            }) return

        val canSwitchLiveRoom = !sPrefs.getBoolean("forbid_switch_live_room", false)
        Log.d("startHook: LiveQuality qn=${targetQuality()} canSwitch=$canSwitchLiveRoom")
        Log.d(
            "LiveQuality: 锚点 sourceService=${instance.liveRTCSourceServiceImplClass?.name} " +
                    "selectUtil=${instance.livePlayUrlSelectUtilClass?.name}"
        )

        val useBlps = packageName == "tv.danmaku.bili" && getVersionCode(packageName) >= 9230000 &&
                "com.bilibili.bililive.blps.liveplayer.resolver.LiveMediaResourceResolver"
                    .findClassOrNull(mClassLoader) != null

        fun injectQnIntoRequest(param: MethodHookParam) {
            runCatching {
                val request = param.args.getOrNull(0) ?: return@runCatching
                val httpUrl = request.getObjectFieldOrNull(instance.urlField()) ?: return@runCatching
                val url = httpUrl.toString()
                // 9.23 的直播播放接口走 LivePlayerRequestInterceptor / oqb1，不再只走默认拦截器。
                val path = "/xlive/app-room/v2/index/getRoomPlayInfo"
                if (!url.contains(path)) return@runCatching
                val uri = Uri.parse(url)
                if (uri.scheme != "https" || uri.path != path ||
                    uri.host?.endsWith(".bilibili.com") != true) return@runCatching
                // 只补缺失或 qn=0 的请求；已有 qn 的手动选档和已注入请求不覆盖。
                if (uri.getQueryParameters("qn").all { it.isEmpty() || it == "0" }) {
                    val liveQuality = targetQuality()
                    if (liveQuality <= 0) return@runCatching
                    val updated = uri.modified({ it == "qn" }, mapOf("qn" to liveQuality.toString()))
                    val parsed = instance.httpUrlClass?.callStaticMethod(
                        instance.httpUrlParseMethod(), updated.toString()
                    ) ?: return@runCatching
                    request.setObjectField(instance.urlField(), parsed)
                    Log.d("LiveQuality: 已注入 qn=$liveQuality")
                }
            }.onFailure { Log.e("LiveQuality: 注入 qn 失败 ${it.javaClass.simpleName}") }
        }

        instance.defaultRequestInterceptClass?.let { interceptorClass ->
            instance.interceptMethod()?.let { methodName ->
                interceptorClass.hookBeforeAllMethods(methodName) { param -> injectQnIntoRequest(param) }
            }
        }
        // 9.23 解包：rlb1 使用 LivePlayerRequestInterceptor，slb1 使用 oqb1；两者都重写了 intercept。
        if (useBlps) listOf(
            "com.bilibili.bililive.blps.liveplayer.apis.LivePlayerRequestInterceptor",
            "oqb1"
        ).forEach { className ->
            val intercept = className.findClassOrNull(mClassLoader)
                ?.declaredMethods?.firstOrNull { method ->
                    method.name == "intercept" && method.parameterCount == 1 &&
                            method.returnType == method.parameterTypes[0]
                }
            intercept?.hookBeforeMethod { param -> injectQnIntoRequest(param) }
            Log.d("LiveQuality: ${className.substringAfterLast('.')} intercept=${intercept != null}")
        }

        instance.retrofitResponseClass?.hookBeforeAllConstructors { param ->
            // 9.8.0 的直播间列表数据里存在缺少 accept_quality 的条目，
            // 旧实现直接 getJSONArray 会抛 JSONException 并中断整个清晰度处理，
            // 这里整体兜住异常，避免一次脏数据让功能彻底失效。
            runCatching {
                val url = getRetrofitUrl(param.args[0]) ?: return@runCatching
                val body = param.args[1] ?: return@runCatching

                when {
                    instance.generalResponseClass?.isInstance(body) != true -> Unit
                    // 处理上下滑动切换直播间
                    url.startsWith("https://api.live.bilibili.com/xlive/app-interface/v2/room/recList?") && canSwitchLiveRoom -> {
                        val liveQuality = targetQuality()
                        if (liveQuality <= 0) return@runCatching
                        val data = body.getObjectField("data") ?: return@runCatching
                        val info = JSONObject(
                            instance.fastJsonClass?.callStaticMethod("toJSONString", data).toString()
                        )
                        if (fixLiveRoomFeedInfo(info, liveQuality)) {
                            body.setObjectField(
                                "data",
                                instance.fastJsonClass?.callStaticMethod(
                                    instance.fastJsonParse(),
                                    info.toString(),
                                    data.javaClass
                                )
                            )
                            Log.d("LiveQuality: 已修正直播间切换列表清晰度")
                        }
                    }

                    url.startsWith("https://api.live.bilibili.com/xlive/app-room/v2/index/getRoomPlayInfo?") -> {
                        val data = body.getObjectField("data") ?: return@runCatching
                        val info = JSONObject(
                            instance.fastJsonClass?.callStaticMethod("toJSONString", data).toString()
                        )
                        logServerQuality(info)
                    }
                }
            }.onFailure { Log.e("LiveQuality: 处理响应失败 $it") }
        }

        // BLPS 手动切档也会触发 TOP_ORDER；旧决策器再次强制选流会覆盖手选或自动模式。
        if (useBlps) installBlpsQuality(::targetQuality)
        else installLegacyQuality(::targetQuality)

        val selectorClass = instance.livePlayUrlSelectUtilClass
        val selectorMethod = instance.buildSelectorDataMethod()
        if (selectorClass != null && selectorMethod != null) {
            selectorClass.hookBeforeMethod(selectorMethod, Uri::class.java) { param ->
                val originalUri = param.args[0] as? Uri ?: return@hookBeforeMethod
                val liveQuality = targetQuality()
                if (liveQuality <= 0 || !originalUri.isLive()) {
                    return@hookBeforeMethod
                }

                if (originalUri.getQueryParameter("no_playurl") != "1") {
                    param.args[0] = originalUri.modified(
                        removeIf = { it.startsWith("playurl") || it == "no_playurl" },
                        append = mapOf("no_playurl" to "1")
                    )
                }
                Log.d("LiveQuality: 请求直播播放地址 qn=$liveQuality")
            }
        }

        // 9.23 的 Bundle 键是 expected_qn（Int）与 current_qn（String），不存在旧版的 qn 键。
        // 不覆盖已有的非零档位，只在未指定时补目标值。
        "com.bilibili.bililive.liveplayer.params.LiveFastPlayUrlSelector"
            .findClassOrNull(mClassLoader)?.declaredMethods?.firstOrNull {
                it.name == "parsePlayUrlInBundle" && it.parameterTypes.contentEquals(arrayOf(android.os.Bundle::class.java))
            }?.hookBeforeMethod { param ->
                val bundle = param.args[0] as? android.os.Bundle ?: return@hookBeforeMethod
                val liveQuality = targetQuality()
                if (liveQuality <= 0) return@hookBeforeMethod
                if (!useBlps) {
                    if (bundle.getInt("qn", 0) == 0) bundle.putInt("qn", liveQuality)
                    return@hookBeforeMethod
                }
                // 一对字段里只要有一个已指定，就不为另一个填入冲突的默认档位。
                @Suppress("DEPRECATION")
                fun hasQuality(key: String) = bundle.get(key)?.toString()?.let {
                    it.isNotEmpty() && it != "0"
                } == true
                if (hasQuality("expected_qn") || hasQuality("current_qn")) return@hookBeforeMethod
                bundle.putInt("expected_qn", liveQuality)
                bundle.putString("current_qn", liveQuality.toString())
            }
    }

    private fun installLegacyQuality(targetQuality: () -> Int) {
        // Mode 枚举（解包 classes7.dex 确认）：
        //   0 UN_SET / 1 USER_SELECT / 2 AUTO / 3 SELECT_TO_AUTO
        //   4 BIZ_AUTO / 5 QOE_AUTO / 6 ONLY_AUDIO / 7 BROADCAST_AUTO
        // 旧实现只是跳过 AUTO 切换；9.8.0 上播放器内部状态仍停留在自动，
        // 因此这里把 AUTO 改写成 USER_SELECT，让播放器按用户选择的清晰度工作。
        val userSelectMode = runCatchingOrNull {
            "com.bilibili.bililive.source.Mode".findClassOrNull(mClassLoader)
                ?.getStaticObjectField("USER_SELECT")
        }
        Log.d("LiveQuality: USER_SELECT 模式=${userSelectMode?.toString() ?: "null"}")
        val initialized = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
        instance.liveRTCSourceServiceImplClass?.hookBeforeAllMethods(instance.switchAutoMethod()) { param ->
            val mode = param.args[0] as? Enum<*> ?: return@hookBeforeAllMethods
            val service = param.thisObject ?: return@hookBeforeAllMethods
            if (mode.name == "AUTO" && targetQuality() > 0 && synchronized(initialized) { initialized.add(service) }) {
                if (userSelectMode != null) {
                    param.args[0] = userSelectMode
                    Log.d("LiveQuality: 直播模式 AUTO -> USER_SELECT")
                }
            }
        }
        // 记录播放器当前清晰度模式，确认修正是否生效
        var modeLogs = 0
        instance.liveRTCSourceServiceImplClass?.hookAfterMethod("getMode") { param ->
            if (modeLogs < 10) {
                modeLogs++
                Log.d("LiveQuality: 当前播放模式=${param.result}")
            }
        }

        // 9.8.0 直播改用 sistersplayer/HLS 决策器（StreamDecider）：
        // 即使把请求 qn 改对，决策器仍会按自己的策略选流，导致实际画质与设置不符。
        // 这里在决策器选出流之后强制替换为目标清晰度的流。
        runCatchingOrNull {
            "com.bilibili.bililive.player.rtc.decider.StreamDecider"
                .findClassOrNull(mClassLoader)
        }?.let { deciderClass ->
            val selectMethod = deciderClass.declaredMethods.firstOrNull { method ->
                method.parameterTypes.firstOrNull()?.let {
                    java.util.List::class.java.isAssignableFrom(it)
                } == true && method.returnType.name.contains("HLSStreamInf")
            }
            var streamSelectLogs = 0
            selectMethod?.hookAfterMethod { param ->
                runCatching {
                    @Suppress("UNCHECKED_CAST")
                    val streams = param.args[0] as? List<Any> ?: run {
                        Log.d("LiveQuality: 选流调用但首参不是 List")
                        return@runCatching
                    }
                    val expectation = (param.args.getOrNull(2) as? Enum<*>)?.name
                    if (streamSelectLogs < 6) {
                        streamSelectLogs++
                        val qns = streams.take(8).mapNotNull { stream ->
                            runCatchingOrNull {
                                (stream.callMethodAs<Any?>("getQn") as? Number)?.toInt()
                            }
                        }
                        Log.d(
                            "LiveQuality: 选流调用 expect=$expectation size=${streams.size} qns=$qns " +
                                    "当前结果qn=" +
                                    runCatchingOrNull {
                                        (param.result?.callMethodAs<Any?>("getQn") as? Number)
                                            ?.toInt()
                                    }
                        )
                    }
                    val liveQuality = targetQuality()
                    if (liveQuality <= 0 || param.hasThrowable()) return@runCatching
                    // 手动选档后 KEEP 可能返回 null，表示维持当前流。
                    // 不接管后续手动切换和播放器的升降档决策。
                    if (expectation != null && expectation != "TOP_ORDER") return@runCatching
                    val target = findStreamOfQuality(streams, liveQuality) ?: run {
                        Log.d("LiveQuality: 未在流列表中找到目标 qn=$liveQuality")
                        return@runCatching
                    }
                    if (param.result !== target) {
                        param.result = target
                        Log.d(
                            "LiveQuality: 强制选流 qn=" +
                                    (target.callMethodAs<Any?>("getQn") ?: "?")
                        )
                    }
                }.onFailure { Log.e("LiveQuality: 强制选流失败 $it") }
            }
            Log.d("LiveQuality: 选流钩子=${selectMethod?.name ?: "null"}")
        }
    }

    private fun installBlpsQuality(targetQuality: () -> Int) {
        val liveRoomQnClass = "com.bilibili.bililive.blps.liveplayer.apis.beans.url.v2.LiveRoomQn"
            .findClassOrNull(mClassLoader) ?: return
        fun newLiveRoomQn(qn: Int) = liveRoomQnClass.new(qn)

        // 初始清晰度取自 PlayerMediaBusinessInfo.currentQnInfo（来自 LiveRoomFeedItem.currentQn）。
        // 进房前把它改成设置值，后续 getRoomPlayInfo 的 qn 与 LiveP0PlayUrlSelector 都会按目标档位选流；
        // 已记住手选档位（MultiPlayerItemManager.getRememberQn）或正在切档时不干预。
        val multiPlayerItemManager = "com.bilibili.bililive.blps.core.utils.multi.MultiPlayerItemManager"
            .findClassOrNull(mClassLoader)?.getStaticObjectFieldOrNull("INSTANCE")
        "com.bilibili.bililive.blps.liveplayer.resolver.LiveMediaResourceResolver"
            .findClassOrNull(mClassLoader)
            ?.declaredMethods?.firstOrNull { method ->
                method.name == "resolve" && method.parameterCount == 3 &&
                        method.parameterTypes[0] == android.content.Context::class.java
            }?.hookBeforeMethod { param ->
                runCatching {
                    val liveQuality = targetQuality()
                    if (liveQuality <= 0) return@runCatching
                    val playerParams = param.args.getOrNull(1) ?: return@runCatching
                    val businessInfo = playerParams.getObjectFieldOrNull("playerMediaBusinessInfo")
                        ?: return@runCatching

                    val officialRoomId = (businessInfo.callMethodOrNull("getOfficialRoomId") as? Number)?.toLong() ?: 0L
                    val roomId = (businessInfo.callMethodOrNull("getRoomId") as? Number)?.toLong() ?: 0L
                    val rememberKey = if (officialRoomId > 0L) officialRoomId else roomId
                    val rememberedQn = multiPlayerItemManager?.callMethodOrNull("getRememberQn", rememberKey)
                    if (rememberedQn != null) return@runCatching

                    val changingQuality = businessInfo.callMethodOrNull("isChangeQuality") as? Boolean ?: false
                    if (changingQuality) return@runCatching

                    val current = businessInfo.callMethod("getCurrentQnInfo")
                    if (current?.callMethodOrNull("isAutoQuality") == true) return@runCatching
                    val currentQn = (current?.callMethodOrNull("getQn") as? Number)?.toInt()
                    if (currentQn == liveQuality) return@runCatching

                    businessInfo.callMethod("setCurrentQnInfo", newLiveRoomQn(liveQuality))
                    Log.d("LiveQuality: 9.23 默认清晰度 qn=$liveQuality（原 qn=${currentQn ?: "无"}）")
                }.onFailure { Log.e("LiveQuality: 应用 9.23 默认清晰度失败 $it") }
            }

        // 9.23 的 LiveP0PlayUrlSelector 在进房/外部 resolver 场景可能不传 LiveRoomQn（默认档）。
        // 仅在未指定档位且非自动清晰度时补上目标档位；手动选档和自动模式保持原样。
        "com.bilibili.bililive.liveplayer.params.LiveP0PlayUrlSelector"
            .findClassOrNull(mClassLoader)
            ?.declaredMethods?.firstOrNull { method ->
                method.name == "startPlayUrlSelect" && method.parameterCount == 7 &&
                        method.parameterTypes[3] == liveRoomQnClass
            }?.hookBeforeMethod { param ->
                runCatching {
                    val liveQuality = targetQuality()
                    if (liveQuality <= 0) return@runCatching
                    val qnInfo = param.args.getOrNull(3)
                    if (qnInfo != null) {
                        val qn = (qnInfo.callMethodOrNull("getQn") as? Number)?.toInt() ?: 0
                        val auto = qnInfo.callMethodOrNull("isAutoQuality") as? Boolean ?: false
                        if (qn != 0 || auto) {
                            Log.d("LiveQuality: 9.23 保留选流 qn=$qn auto=$auto")
                            return@runCatching
                        }
                    }
                    param.args[3] = newLiveRoomQn(liveQuality)
                    Log.d("LiveQuality: 9.23 选流补默认 qn=$liveQuality")
                }.onFailure { Log.e("LiveQuality: 补 9.23 默认选流档位失败 $it") }
            }
    }

    private fun Uri.isLive(): Boolean {
        return scheme in arrayOf("http", "https")
                && host == "live.bilibili.com"
                && pathSegments.firstOrNull()?.all { it.isDigit() } == true
    }

    /**
     * 从 HLS 流列表里挑出目标清晰度的流。
     *
     * 依据 9.8.0 解包：`com.bilibili.sistersplayer.hls.model.HLSStreamInf` 提供
     * `getQn(): Integer`；优先精确命中，其次取不超过目标的最高档，最后退回最低可用档。
     */
    private fun findStreamOfQuality(streams: List<Any>, expectedQuality: Int): Any? {
        if (expectedQuality <= 0) return null
        fun qnOf(stream: Any): Int = runCatchingOrNull {
            (stream.callMethodAs<Any?>("getQn") as? Number)?.toInt()
        } ?: -1
        val candidates = streams.filter { qnOf(it) > 0 }
        if (candidates.isEmpty()) return null
        // 优先在用户选择的直播编码对应流里匹配清晰度；该编码没有可用流时回退到全部候选。
        val codecPreference = liveCodecPreference()
        val preferred = if (codecPreference.isEnabled) {
            candidates.filter { stream ->
                val codecs = runCatchingOrNull {
                    stream.callMethodAs<Any?>("getCodecs") as? String
                }
                codecPreferenceFromCodecsString(codecs)?.value == codecPreference.value
            }
        } else emptyList()
        val pool = preferred.ifEmpty { candidates }
        return pool.firstOrNull { qnOf(it) == expectedQuality }
            ?: pool.filter { qnOf(it) <= expectedQuality }
                .maxByOrNull { qnOf(it) }
            ?: pool.minByOrNull { qnOf(it) }
    }

    private fun findQuality(acceptQuality: JSONArray, expectQuality: Int): Int {
        val acceptQnList = (0 until acceptQuality.length()).map { acceptQuality.optInt(it) }.filter { it > 0 }.sorted()
        val max = acceptQnList.max()
        val min = acceptQnList.min()
        return when {
            expectQuality > max -> max
            expectQuality < min -> min
            else -> acceptQnList.last { it <= expectQuality }
        }
    }

    private fun Uri.modified(removeIf: (String) -> Boolean, append: Map<String, Any>): Uri {
        val query = encodedQuery.orEmpty().split('&').filter {
            it.isNotEmpty() && !removeIf(Uri.decode(it.substringBefore('=')))
        }
        val extra = append.map { (key, value) -> "${Uri.encode(key)}=${Uri.encode(value.toString())}" }
        return buildUpon().encodedQuery((query + extra).joinToString("&")).build()
    }

    /**
     * 修正直播间上下滑动列表里的清晰度。
     *
     * 9.8.0 起该接口的部分条目不再携带 `accept_quality`（实测会抛
     * `JSONException: No value for accept_quality`），因此这里改为逐条容错：
     * 缺少字段的条目直接跳过，不再让整个处理中断。
     */
    private fun fixLiveRoomFeedInfo(info: JSONObject, expectQuality: Int): Boolean {
        val feedList = info.optJSONArray("list") ?: return false
        var changed = false
        for (index in 0 until feedList.length()) {
            val feedData = feedList.optJSONObject(index) ?: continue
            val acceptQuality = feedData.optJSONArray("accept_quality") ?: continue
            if (acceptQuality.length() == 0) continue
            val newQuality = runCatching {
                findQuality(acceptQuality, expectQuality)
            }.getOrNull() ?: continue
            feedData.put("current_qn", newQuality)
            feedData.put("current_quality", newQuality)
            feedData.put("play_url", "")
            feedData.put("play_url_h265", "")
            feedData.put("playurl_infos", JSONArray())
            changed = true
        }
        return changed
    }

    /** 记录服务端返回的直播清晰度，用于判断 qn 注入是否真的生效。 */
    private fun logServerQuality(data: JSONObject) {
        runCatching {
            val playurlInfo = data.optJSONObject("playurl_info") ?: return@runCatching
            val playurl = playurlInfo.optJSONObject("playurl") ?: return@runCatching
            val streams = playurl.optJSONArray("stream") ?: return@runCatching
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                val formats = stream.optJSONArray("format") ?: continue
                for (j in 0 until formats.length()) {
                    val format = formats.optJSONObject(j) ?: continue
                    val codecs = format.optJSONArray("codec") ?: continue
                    for (k in 0 until codecs.length()) {
                        val codec = codecs.optJSONObject(k) ?: continue
                        Log.d(
                            "LiveQuality: 服务端返回 qn=${codec.optInt("current_qn", -1)} " +
                                    "accept=${codec.optJSONArray("accept_qn")} " +
                                    "format=${format.optString("format_name")}"
                        )
                    }
                }
            }
        }.onFailure { Log.e("LiveQuality: 解析服务端清晰度失败 $it") }
    }
}
