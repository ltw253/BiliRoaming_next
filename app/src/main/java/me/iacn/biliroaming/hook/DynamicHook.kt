package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class DynamicHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private val dynamicMossV1 by Weak { "com.bapis.bilibili.app.dynamic.v1.DynamicMoss" from mClassLoader }
    private val dynamicMossV2 by Weak { "com.bapis.bilibili.app.dynamic.v2.DynamicMoss" from mClassLoader }

    private val purifyTypes = run {
        sPrefs.getStringSet("customize_dynamic_type", null)
            ?.mapNotNull { it.toIntOrNull() }.orEmpty()
    }
    private val purifyContents = run {
        sPrefs.getStringSet("customize_dynamic_keyword_content", null).orEmpty()
    }
    private val purifyContentRegexes by lazy { purifyContents.mapNotNull { pattern -> runCatching { pattern.toRegex() }.getOrNull() } }
    private val contentRegexMode = sPrefs.getBoolean("dynamic_content_regex_mode", false)
    private val purifyUpNames = run {
        sPrefs.getStringSet("customize_dynamic_keyword_upname", null).orEmpty()
    }
    private val purifyUidList = run {
        sPrefs.getStringSet("customize_dynamic_keyword_uid", null)
            ?.mapNotNull { it.toLongOrNull() }.orEmpty()
    }
    private val removeTopicOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_topic", false)
    private val removeUpOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_up", false)
    private val removeLiveOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_live", false)
    private val removeUpOfVideo = sPrefs.getBoolean("customize_dynamic_video_rm_up", false)
    private val preferVideoTab = sPrefs.getBoolean("prefer_video_tab", false)
    private val filterApplyToVideo = sPrefs.getBoolean("filter_apply_to_video", false)
    private val rmBlocked = sPrefs.getBoolean("customize_dynamic_rm_blocked", false)
    private val rmAdLink = sPrefs.getBoolean("customize_dynamic_rm_ad_link", false)

    private val removePromotions = sPrefs.getBoolean("dynamic_rm_cm", false)
    private val removeStories = sPrefs.getBoolean("dynamic_rm_story", false)
    private val needFilterDynamic = rmAdLink || removePromotions || removeStories ||
            purifyTypes.isNotEmpty() || purifyContents.isNotEmpty()
            || purifyUpNames.isNotEmpty() || purifyUidList.isNotEmpty() || rmBlocked

    override fun startHook() {
        val hidden = sPrefs.getBoolean("hidden", false)
        if (hidden && (needFilterDynamic || removeTopicOfAll || removeUpOfAll || removeLiveOfAll)) {
            dynamicMossV2?.hookBeforeMethod(
                "dynAll",
                "com.bapis.bilibili.app.dynamic.v2.DynAllReq",
                instance.mossResponseHandlerClass
            ) { param ->
                param.args[1] = param.args[1].mossResponseHandlerProxy { reply ->
                    reply ?: return@mossResponseHandlerProxy
                    if (removeTopicOfAll)
                        reply.callMethod("clearTopicList")
                    if (removeUpOfAll || removeLiveOfAll) {
                        reply.callMethod("getUpList")?.runCatching UpList@{
                            val upList = this@UpList
                            val firstList =
                                upList.callMethodAs("getListList") ?: emptyList<Any>()
                            val secondList =
                                upList.callMethodAs("getListSecondList") ?: emptyList<Any>()
                            val allUpItems = firstList + secondList
                            val newItems = allUpItems.filter { item ->
                                val liveState = item.callMethodAs<Int>("getLiveStateValue")
                                val isLive = liveState > 0
                                when {
                                    removeUpOfAll && removeLiveOfAll -> false
                                    removeUpOfAll -> isLive
                                    else -> !isLive
                                }
                            }.onEachIndexed { index, item ->
                                item.callMethod("setPos", index + 1L)
                            }
                            upList.callMethod("clearList")
                            upList.callMethod("clearListSecond")
                            upList.callMethod("addAllList", newItems)
                        }?.onFailure { Log.e(it) }
                    }
                    if (needFilterDynamic)
                        filterDynamic(reply)
                }
            }
        }
        if (hidden && ((filterApplyToVideo && needFilterDynamic) || removeUpOfVideo)) {
            dynamicMossV2?.hookBeforeMethod(
                "dynVideo",
                "com.bapis.bilibili.app.dynamic.v2.DynVideoReq",
                instance.mossResponseHandlerClass
            ) {
                it.args[1] = it.args[1].mossResponseHandlerProxy { result ->
                    result?.let {
                        if (removeUpOfVideo)
                            it.callMethod("clearVideoUpList")
                        if (filterApplyToVideo && needFilterDynamic)
                            filterDynamic(it)
                    }
                }
            }
        }
        // 新版同步接口与异步回调并存。过滤按类型执行，重复进入时保持幂等。
        if (hidden && needFilterDynamic) {
            dynamicMossV2?.declaredMethods?.filter {
                (it.name == "executeDynAll" || (filterApplyToVideo && it.name == "executeDynVideo")) &&
                    it.parameterTypes.size == 1 && it.returnType.name.endsWith("Reply")
            }?.forEach { method ->
                method.hookAfterMethod { param -> param.result?.let { filterDynamic(it) } }
            }
        }
        if (hidden && preferVideoTab) {
            dynamicMossV2?.hookBeforeMethod(
                "dynTab",
                "com.bapis.bilibili.app.dynamic.v2.DynTabReq",
                instance.mossResponseHandlerClass
            ) {
                it.args[1] = it.args[1].mossResponseHandlerReplaceProxy { reply ->
                    reply?.callMethod("ensureScreenTabIsMutable")
                    reply?.callMethodAs<MutableList<Any>>("getScreenTabList")?.map {
                        it.callMethod(
                            "setDefaultTab",
                            it.callMethodAs<String>("getName") == "video"
                        )
                    }
                    reply
                }
            }
            dynamicMossV1?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeDynRed" else "dynRed",
                "com.bapis.bilibili.app.dynamic.v1.DynRedReq"
            ) { param ->
                param.result?.callMethod("setDefaultTab", "video")
            }
        }

        // 动态详情页正文捕获：
        // 9.8.0 详情页正文由 Compose 绘制但未暴露语义文本，长按无法取到；
        // 改为在 Moss 响应里提取正文，供长按兜底使用。
        if (sPrefs.getBoolean("comment_copy", false)) {
            val detailReqClass = "com.bapis.bilibili.app.dynamic.v2.DynDetailReq"
            for (methodName in arrayOf("dynDetail", "executeDynDetail")) {
                runCatching {
                    val moss = dynamicMossV2 ?: run {
                        Log.d("DynamicText: DynamicMoss 未找到")
                        return@runCatching
                    }
                    if (moss.declaredMethods.none {
                            it.name == methodName && it.parameterTypes.size == 2
                        }) {
                        Log.d("DynamicText: 钩子 $methodName 未找到")
                        return@runCatching
                    }
                    moss.hookBeforeMethod(
                        methodName,
                        detailReqClass,
                        instance.mossResponseHandlerClass
                    ) { param ->
                        param.args[1] = param.args[1].mossResponseHandlerProxy { reply ->
                            runCatching { captureDynamicText(reply) }
                                .onFailure { Log.e("DynamicText: 捕获失败 $it") }
                        }
                    }
                    Log.d("DynamicText: 已安装详情正文捕获 $methodName")
                }.onFailure { Log.d("DynamicText: 钩子 $methodName 未找到") }
            }

            // 实测（log61）：详情页实际请求的是 OpusMoss.opusDetail，不是 DynamicMoss.dynDetail。
            // 解包 classes24.dex 确认：
            //   OpusMoss.opusDetail(OpusDetailReq, MossResponseHandler)
            //   OpusDetailResp.getOpusItem() -> OpusItem.getModulesList()
            runCatching {
                var cls = "com.bapis.bilibili.app.dynamic.v2.OpusMoss"
                    .findClassOrNull(mClassLoader)
                if (cls == null) {
                    Log.d("DynamicText: OpusMoss 类未找到")
                    return@runCatching
                }
                runCatching {
                    cls.hookBeforeMethod(
                        "opusDetail",
                        "com.bapis.bilibili.app.dynamic.v2.OpusDetailReq",
                        instance.mossResponseHandlerClass
                    ) { param ->
                        param.args[1] = param.args[1].mossResponseHandlerProxy { reply ->
                            runCatching { captureDynamicText(reply) }
                                .onFailure { Log.e("DynamicText: Opus 捕获失败 $it") }
                        }
                    }
                    Log.d("DynamicText: 已安装 OpusMoss.opusDetail 捕获")
                }.onFailure { Log.d("DynamicText: opusDetail 钩子失败 $it") }
                runCatching {
                    // 部分调用方直接拿返回值（协程封装）：executeOpusDetail(Req): Resp
                    cls.hookAfterMethod(
                        "executeOpusDetail",
                        "com.bapis.bilibili.app.dynamic.v2.OpusDetailReq"
                    ) { param ->
                        runCatching { captureDynamicText(param.result) }
                            .onFailure { Log.e("DynamicText: Opus execute 捕获失败 $it") }
                    }
                    Log.d("DynamicText: 已安装 executeOpusDetail 捕获")
                }.onFailure { Log.d("DynamicText: executeOpusDetail 钩子失败 $it") }
            }.onFailure { Log.e("DynamicText: Opus 钩子安装失败 $it") }

        }
    }
    /**
     * OkHttp 响应体窥探：
     * Retrofit 类被混淆（log69: OkHttpCall 未找到），改用 okhttp3.Response 的
     * peekBody() 读取响应前若干字节（不会消费原 body，不影响 App 解析），
     * 从 JSON 字符串字面量里挑出最长的中文文本作为正文候选。
     */
    private fun installResponsePeekProbe() {
        val keywords = arrayOf("dyn/space", "dynamic", "opus")
        var logs = 0
        runCatching {
            if (!CopyHook.captureEnabled) return@runCatching
            val builderClass = "okhttp3.Response\$Builder".findClassOrNull(mClassLoader)
            if (builderClass == null) {
                Log.d("PeekProbe: Response\$Builder 未找到")
                return@runCatching
            }
            builderClass.hookAfterMethod("build") { param ->
                runCatching {
                    val response = param.result ?: return@runCatching
                    val request = response.callMethodAs<Any?>("request")
                        ?: return@runCatching
                    val url = request.callMethodAs<Any?>("url")?.toString()
                        ?: return@runCatching
                    val lower = url.lowercase()
                    val burst = RouteBurst.active()
                    if (!burst && keywords.none { lower.contains(it) }) return@runCatching
                    if (burst) {
                        Log.d("PeekBurst: " + sanitizeUrl(url))
                    } else if (logs < 30) {
                        logs++
                        Log.d("PeekProbe: " + sanitizeUrl(url))
                    }
                    val peeked = response.callMethodAs<Any?>("peekBody", 2_000_000L)
                        ?: return@runCatching
                    val bodyText = peeked.callMethodAs<String?>("string")
                        ?: return@runCatching
                    // 只处理 JSON（图片等二进制响应的 URL 也可能含 dynamic 关键字）
                    val trimmed = bodyText.trimStart()
                    if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                        return@runCatching
                    }
                    Log.d("PeekProbe: body len=${bodyText.length}")
                    DynamicTextCapture.storeJson(sanitizeUrl(url), bodyText)
                    val best = extractLongestJsonText(bodyText)
                    if (best != null) {
                        DynamicTextCapture.store(best)
                        Log.d(
                            "PeekProbe: 捕获正文 len=${best.length} " +
                                    "preview=${best.take(60).replace("\n", "\\n")}"
                        )
                    }
                }.onFailure { Log.e("PeekProbe: 失败 $it") }
            }
            Log.d("PeekProbe: 已安装 Response peek 探针")
        }.onFailure { Log.e("PeekProbe: 安装失败 $it") }
    }

    /** 从 JSON 文本里找最长的、含中文的字符串字面量。 */
    private fun extractLongestJsonText(json: String): String? {
        val regex = Regex("\"((?:[^\"\\\\]|\\\\.){20,})\"")
        var best: String? = null
        for (match in regex.findAll(json)) {
            val raw = match.groupValues[1]
            val text = raw.replace("\\n", "\n")
                .replace("\\\"", "\"")
                .replace("\\u003c", "<")
                .replace("\\u003e", ">")
            if (text.any { it.code > 0x2E80 } && (best == null || text.length > best.length)) {
                best = text
            }
        }
        return best
    }

    /**
     * Retrofit 响应探针：网络日志显示动态数据来自
     * `api.bilibili.com/x/v2/dynamic/dyn/space`。
     * 该接口的 Retrofit 定义在 dex 里搜不到（运行时拼接），所以直接 hook
     * `retrofit2.OkHttpCall.parseResponse` 的返回值，从解析好的对象里递归提取长文本。
     * 不读取原始 body，避免破坏 App 的正常解析。
     */
    /**
     * 通用 Moss 探针：详情页真实数据走 MossServiceImp.asyncUnaryCall，
     * 之前按具体 Moss 类名 hook 全部落空。这里从通用入口取方法名与响应对象。
     */
    private fun installMossGenericProbe() {
        runCatching {
            val cls = "com.bilibili.lib.moss.api.MossServiceImp".findClassOrNull(mClassLoader)
            if (cls == null) {
                Log.d("MossGeneric: MossServiceImp 未找到")
                return@runCatching
            }
            var logs = 0
            val asyncMethods = cls.declaredMethods.filter { it.name == "asyncUnaryCall" }
            for (method in asyncMethods) {
                runCatching {
                    method.hookBeforeMethod { param ->
                        if (!CopyHook.captureEnabled) return@hookBeforeMethod
                        runCatching {
                            val descriptor = param.args.getOrNull(0)
                            val methodName = runCatchingOrNull {
                                descriptor?.callMethodAs<String?>("getFullMethodName")
                            } ?: "?"
                            if (logs < 120) {
                                logs++
                                Log.d("MossGeneric: asyncUnaryCall $methodName")
                            }
                            val handlerIndex = param.args.indexOfFirst { arg ->
                                arg != null &&
                                        instance.mossResponseHandlerClass?.isInstance(arg) == true
                            }
                            if (handlerIndex >= 0) {
                                param.args[handlerIndex] =
                                    param.args[handlerIndex].mossResponseHandlerProxy { reply ->
                                        captureMossReplyText(reply, methodName)
                                    }
                            }
                        }
                    }
                }
            }
            val blockingMethods = cls.declaredMethods.filter { it.name == "blockingUnaryCall" }
            for (method in blockingMethods) {
                runCatching {
                    method.hookAfterMethod { param ->
                        runCatching {
                            val descriptor = param.args.getOrNull(0)
                            val methodName = runCatchingOrNull {
                                descriptor?.callMethodAs<String?>("getFullMethodName")
                            } ?: "?"
                            captureMossReplyText(param.result, methodName)
                        }
                    }
                }
            }
            Log.d(
                "MossGeneric: 已安装（async=${asyncMethods.size} " +
                        "blocking=${blockingMethods.size}）"
            )
        }.onFailure { Log.e("MossGeneric: 安装失败 $it") }
    }

    private fun captureMossReplyText(reply: Any?, methodName: String) {
        if (!CopyHook.captureEnabled) return
        reply ?: return
        DynamicTextCapture.storeMossReply(methodName, reply)
        runCatching {
            val candidates = ArrayList<String>()
            collectLongStrings(reply, 0, candidates)
            val best = candidates.filter { text ->
                text.length >= 10 && text.any { it.code > 0x2E80 }
            }.maxByOrNull { it.length }
        // 评论接口（Reply/DetailList 等）：保存多条评论文本，供长按评论时选择
        val methodLower = methodName.lowercase()
        if (methodLower.contains("reply") || methodLower.contains("comment")) {
            DynamicTextCapture.storeMossComments(methodName, candidates)
        }
        
            if (best != null) {
                DynamicTextCapture.storeMossText(methodName, best)
                Log.d(
                    "MossGeneric: $methodName len=${best.length} " +
                            "preview=${best.take(40).replace("\n", "\\n")}"
                )
            }
        }.onFailure { Log.e("MossGeneric: 解析失败 $it") }
    }

    private fun installRetrofitProbe() {
        var logs = 0
        runCatching {
            val callClass = "retrofit2.OkHttpCall".findClassOrNull(mClassLoader)
            if (callClass == null) {
                Log.d("RetrofitProbe: OkHttpCall 类未找到")
                return@runCatching
            }
            val parseMethod = callClass.declaredMethods.firstOrNull {
                it.name == "parseResponse" && it.parameterTypes.size == 1
            }
            if (parseMethod == null) {
                Log.d("RetrofitProbe: parseResponse 未找到")
                return@runCatching
            }
            parseMethod.hookAfterMethod { param ->
                runCatching {
                    val response = param.result ?: return@runCatching
                    val raw = response.callMethodAs<Any?>("raw") ?: return@runCatching
                    val request = raw.callMethodAs<Any?>("request") ?: return@runCatching
                    val url = request.callMethodAs<Any?>("url")?.toString()
                        ?: return@runCatching
                    val lower = url.lowercase()
                    if (!lower.contains("dynamic") && !lower.contains("opus")) {
                        return@runCatching
                    }
                    if (logs < 60) {
                        logs++
                        Log.d("RetrofitProbe: " + sanitizeUrl(url))
                    }
                    val body = response.callMethodAs<Any?>("body") ?: return@runCatching
                    val candidates = ArrayList<String>()
                    collectLongStrings(body, 0, candidates)
                    val best = candidates.maxByOrNull { it.length }
                    Log.d(
                        "RetrofitProbe: 响应 ${body.javaClass.name} " +
                                "长文本=${candidates.size} 最长=${best?.length ?: 0}"
                    )
                    if (best != null && best.length >= 20) {
                        DynamicTextCapture.store(best)
                        Log.d(
                            "RetrofitProbe: 捕获正文 len=${best.length} " +
                                    "preview=${best.take(60).replace("\n", "\\n")}"
                        )
                    }
                }.onFailure { Log.e("RetrofitProbe: 解析失败 $it") }
            }
            Log.d("RetrofitProbe: 已安装 parseResponse 探针")
        }.onFailure { Log.e("RetrofitProbe: 安装失败 $it") }
    }

    /** 去掉 URL 的 query（避免把 access_key/签名写进日志）。 */
    private fun sanitizeUrl(url: String): String {
        val index = url.indexOf('?')
        return if (index > 0) url.substring(0, index) else url
    }

    /**
     * 网络请求探针：日志里 Moss 类完全没被调用，说明详情页数据走的是别处。
     * 先打印实际请求的 URL，定位接口后再做正文提取。
     *
     * 注意：启动阶段请求很多，log67 的 300 条配额被启动请求占满，
     * 因此这里改为「关键词命中优先记录 + 少量全量样本」。
     */
    private fun installNetworkProbe() {
        val keywords = arrayOf(
            "dynamic", "opus", "detail", "theseus", "polymer", "article",
            "grpc", "moss", "community", "reply", "comment", "space"
        )
        var matchedLogs = 0
        var sampleLogs = 0
        var burstLogs = 0
        runCatching {
            val builderClass = "okhttp3.Request\$Builder".findClassOrNull(mClassLoader)
            if (builderClass == null) {
                Log.d("NetProbe: okhttp Request\$Builder 未找到")
                return@runCatching
            }
            builderClass.hookAfterMethod("build") { param ->
                runCatching {
                    val request = param.result ?: return@runCatching
                    val url = request.callMethodAs<Any?>("url")?.toString()
                        ?: return@runCatching
                    val lower = url.lowercase()
                    // 打开动态详情页后的 20 秒内记录所有请求，用于定位正文数据源
                    if (RouteBurst.active()) {
                        if (burstLogs < 200) {
                            burstLogs++
                            Log.d("NetBurst: " + sanitizeUrl(url))
                        }
                        return@runCatching
                    }
                    val matched = keywords.any { lower.contains(it) }
                    if (matched && matchedLogs < 500) {
                        matchedLogs++
                        Log.d("NetProbe: " + sanitizeUrl(url))
                    } else if (!matched && sampleLogs < 40) {
                        sampleLogs++
                        Log.d("NetProbeSample: " + sanitizeUrl(url))
                    }
                }
            }
            Log.d("NetProbe: 已安装 okhttp 请求探针（关键词过滤）")
        }.onFailure { Log.e("NetProbe: 安装失败 $it") }
    }

    /**
     * 泛化 Moss 探针：
     * 详情页正文不在语义树、也不是 AnnotatedString 渲染，只能从数据层拿。
     * 这里 hook 所有动态/Opus 相关 Moss 类的全部方法：
     *  - 打印实际调用的服务方法名（定位页面数据源）
     *  - 包装响应回调，把响应对象里的长字符串递归抓出来存为候选正文
     */
    private fun installGenericMossProbe() {
        val mossClassNames = arrayOf(
            "com.bapis.bilibili.app.dynamic.v2.DynamicMoss",
            "com.bapis.bilibili.app.dynamic.v2.KDynamicMoss",
            "com.bapis.bilibili.app.dynamic.v2.KTribeeMoss",
            "com.bapis.bilibili.app.dynamic.v2.OpusMoss",
            "com.bapis.bilibili.app.dynamic.v2.CampusMoss",
            "com.bapis.bilibili.app.community.v1.CommunityMoss",
            "com.bapis.bilibili.app.opus.v1.OpusMoss"
        )
        var hookedMethods = 0
        var invocationLogs = 0
        for (className in mossClassNames) {
            val cls = className.findClassOrNull(mClassLoader) ?: continue
            val simpleName = cls.simpleName
            for (method in cls.declaredMethods) {
                if (method.name == "<init>" || method.name == "<clinit>") continue
                if (method.parameterTypes.isEmpty()) continue
                runCatching {
                    method.hookBeforeMethod { param ->
                        runCatching {
                            val handlerIndex = param.args.indexOfFirst { arg ->
                                arg != null &&
                                        instance.mossResponseHandlerClass?.isInstance(arg) == true
                            }
                            if (invocationLogs < 120) {
                                invocationLogs++
                                Log.d(
                                    "MossProbe: $simpleName#${method.name} " +
                                            "params=${method.parameterTypes.size} " +
                                            "handler=$handlerIndex"
                                )
                            }
                            if (handlerIndex >= 0) {
                                val tag = "$simpleName#${method.name}"
                                param.args[handlerIndex] =
                                    param.args[handlerIndex].mossResponseHandlerProxy { reply ->
                                        probeMossReply(reply, tag)
                                    }
                            } else if (method.returnType.name.contains("Resp", true) ||
                                method.returnType.name.contains("Reply", true)
                            ) {
                                // 直接返回响应对象时在 after 中处理，这里不做事
                            }
                        }
                    }
                    hookedMethods++
                }
            }
            // 协程封装：executeXxx 直接返回响应
            for (method in cls.declaredMethods) {
                if (!method.name.startsWith("execute")) continue
                if (method.parameterTypes.isEmpty()) continue
                runCatching {
                    method.hookAfterMethod { param ->
                        probeMossReply(param.result, "$simpleName#${method.name}")
                    }
                    hookedMethods++
                }
            }
            Log.d("MossProbe: 已挂载 $simpleName")
        }
        Log.d("MossProbe: 共挂载方法数=$hookedMethods")
    }

    /** 从 Moss 响应里抓长文本作为正文候选。 */
    private fun probeMossReply(reply: Any?, tag: String) {
        reply ?: return
        runCatching {
            val candidates = ArrayList<String>()
            collectLongStrings(reply, 0, candidates)
            val best = candidates.maxByOrNull { it.length }
            if (best != null && best.length >= 20) {
                DynamicTextCapture.store(best)
                Log.d(
                    "MossProbe: $tag 捕获正文 len=${best.length} " +
                            "preview=${best.take(40).replace("\n", "\\n")}"
                )
            }
        }.onFailure { Log.e("MossProbe: 解析 $tag 失败 $it") }
    }

    /** 从动态/Opus 详情响应里提取正文（模块描述文本优先，其次递归扫描长字符串）。 */
    private fun captureDynamicText(reply: Any?) {
        reply ?: return
        val item = reply.callMethodOrNull("getItem")
            ?: reply.callMethodOrNull("getOpusItem")
            ?: run {
                Log.d("DynamicText: 响应缺少 item/opusItem")
                return
            }
        val candidates = ArrayList<String>()
        runCatching {
            item.callMethodAs<List<Any>>("getModulesList").forEach { module ->
                runCatchingOrNull {
                    module.callMethodOrNull("getModuleDesc")
                        ?.callMethodAs<String>("getText")
                }?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                runCatchingOrNull {
                    module.callMethodOrNull("getModuleDynamic")
                }?.let { collectLongStrings(it, 0, candidates) }
            }
        }.onFailure { Log.e("DynamicText: 读取模块失败 $it") }
        collectLongStrings(item, 0, candidates)
        val best = candidates.maxByOrNull { it.length }
        if (best != null && best.length >= 20) {
            DynamicTextCapture.store(best)
            Log.d(
                "DynamicText: 捕获正文 len=${best.length} " +
                        "preview=${best.take(40).replace("\n", "\\n")}"
            )
        } else {
            Log.d("DynamicText: 未捕获到正文 candidates=${candidates.size}")
        }
    }

    /** 递归收集 protobuf 对象里的长字符串（限制深度/数量，避免性能问题）。 */
    private fun collectLongStrings(obj: Any?, depth: Int, out: MutableList<String>) {
        if (obj == null || depth > 3) return
        val methods = runCatchingOrNull { obj.javaClass.methods } ?: return
        var scanned = 0
        for (method in methods) {
            if (scanned++ > 160) break
            if (method.parameterTypes.isNotEmpty()) continue
            val name = method.name
            if (!name.startsWith("get")) continue
            if (name == "getClass" || name == "getDefaultInstance" ||
                name.contains("Bytes")
            ) {
                continue
            }
            val value = runCatchingOrNull {
                method.apply { isAccessible = true }.invoke(obj)
            } ?: continue
            when (value) {
                is String -> if (value.length in 20..20000) out.add(value)
                is List<*> -> value.take(40).forEach {
                    collectLongStrings(it, depth + 1, out)
                }
                is Number, is Boolean, is Enum<*> -> Unit
                else -> if (value.javaClass.name.startsWith("com.bapis")) {
                    collectLongStrings(value, depth + 1, out)
                }
            }
        }
    }

    private fun filterDynamic(reply: Any) {
        runCatching { filterDynamicItems(reply) }
            .onFailure { Log.d("动态过滤失败：${it.javaClass.simpleName}") }
    }

    private fun filterDynamicItems(reply: Any) {
        val dynamicList = reply.callMethod("getDynamicList") ?: return
        dynamicList.callMethod("ensureListIsMutable")
        val contentList = dynamicList.callMethodAs<MutableList<Any>>("getListList")
        val idxList = mutableSetOf<Int>()
        for ((idx, e) in contentList.withIndex()) {
            if (removePromotions || removeStories) {
                val kind = (e.callMethodOrNull("getCardType") as? Enum<*>)?.name
                val modules = e.callMethodOrNullAs<List<Any>>("getModulesList").orEmpty()
                if ((removePromotions && (kind == "ad" || modules.any {
                        it.callMethodOrNull("hasModuleAd") == true ||
                            it.callMethodOrNull("hasModuleSneakingAd") == true
                    })) || (removeStories && (kind == "story" ||
                        modules.any { it.callMethodOrNull("hasModuleStory") == true }))) {
                    idxList.add(idx)
                    continue
                }
            }
            if (purifyTypes.isNotEmpty()) {
                val cardType = e.callMethodAs<Int>("getCardTypeValue")
                if (purifyTypes.contains(cardType)) {
                    idxList.add(idx)
                    continue
                }
            }

            val extend = e.callMethod("getExtend") ?: continue
            if (rmBlocked
                && extend.callMethodOrNull("hasOnlyFansProperty") == true
                && extend.callMethod("getOnlyFansProperty")?.callMethod("getHasPrivilege") == false
            ) {
                idxList.add(idx)
                continue
            }

            if (rmAdLink || purifyContents.isNotEmpty()) {
                val moduleList = e.callMethodAs<List<Any>>("getModulesList")
                if (rmAdLink && moduleList.any {
                        it.callMethodOrNull("hasModuleAdditional") == true
                                && it.callMethod("getModuleAdditional")
                            ?.callMethod("getTypeValue").let {
                                it == 2 || it == 6
                            } // additional_type_goods, additional_type_up_rcmd
                    }) {
                    idxList.add(idx)
                    continue
                }
                val modulesText = moduleList.joinToString(separator = "") {
                    it.callMethod("getModuleDesc")
                        ?.callMethodAs<String>("getText").orEmpty()
                }
                if (modulesText.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { modulesText.contains(it) }
                    else purifyContents.any { modulesText.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyContents.isNotEmpty()) {
                val contentOrig = extend
                    .callMethodAs<List<Any>>("getOrigDescList")
                    .joinToString(separator = "") {
                        it.callMethodAs<String>("getOrigText")
                    }
                if (contentOrig.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { contentOrig.contains(it) }
                    else purifyContents.any { contentOrig.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyContents.isNotEmpty()) {
                val content = extend
                    .callMethodAs<List<Any>>("getDescList")
                    .joinToString(separator = "") {
                        it.callMethodAs<String>("getOrigText")
                    }
                if (content.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { content.contains(it) }
                    else purifyContents.any { content.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyUpNames.isNotEmpty()) {
                val origName = extend.callMethodAs<String>("getOrigName")
                if (origName.isNotEmpty() && purifyUpNames.any { origName == it }) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyUidList.isNotEmpty()) {
                val uid = extend.callMethodAs<Long>("getUid")
                if (uid > 0L && purifyUidList.any { uid == it }) {
                    idxList.add(idx)
                    continue
                }
            }
        }
        idxList.reversed().forEach {
            contentList.removeAt(it)
        }
    }
}
