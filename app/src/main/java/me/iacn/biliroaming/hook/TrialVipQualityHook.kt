package me.iacn.biliroaming.hook

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import de.robv.android.xposed.XposedHelpers
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/** 实验功能，默认关闭：trial_unified_mode 控制播放试用/旧 UGC 接口，trial_legacy_cache 控制缓存补全 4K 流。 */
class TrialVipQualityHook(
    classLoader: ClassLoader,
    private val downloadProcess: Boolean = false
) : BaseHook(classLoader) {

    companion object {
        private const val PLAY_VIEW_UNITE_REPLY =
            "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReply"
        private const val K_PLAYER_MOSS =
            "com.bapis.bilibili.app.playerunite.v1.KPlayerMoss"
        private const val K_PLAY_VIEW_UNITE_REQ =
            "com.bapis.bilibili.app.playerunite.v1.KPlayViewUniteReq"
        private const val K_PLAY_VIEW_UNITE_REPLY =
            "com.bapis.bilibili.app.playerunite.v1.KPlayViewUniteReply"
        private const val K_VOD_INFO = "com.bapis.bilibili.playershared.KVodInfo"
        private const val K_STREAM_INFO = "com.bapis.bilibili.playershared.KStreamInfo"
        private const val K_QN_GROUP = "com.bapis.bilibili.playershared.KQnGroup"
        private const val K_DASH_VIDEO = "com.bapis.bilibili.playershared.KDashVideo"
        private const val K_STREAM_CONTENT = "com.bapis.bilibili.playershared.a1\$c"
        private const val K_CODE_265 = "com.bapis.bilibili.playershared.KCodeType\$CODE265"
        private const val PROTO_DASH_VIDEO = "com.bapis.bilibili.playershared.DashVideo"
        private const val CACHE_QUALITY_SERVICE =
            "com.bilibili.ship.theseus2.ugc.cachevideo.i0"
        private const val BILI_ACCOUNT_INFO = "com.bilibili.lib.accountinfo.BiliAccountInfo"
        private const val VIP_USER_INFO = "com.bilibili.lib.accountinfo.model.VipUserInfo"
        private const val OFFLINE_TASK_GROUP = "video.biz.offline.base.infra.download.TaskGroup"
        private const val DOWNLOAD_EXCEPTION =
            "video.biz.offline.base.model.error.DownloadException"
        private const val PGC_ANY_MODEL =
            "com.bapis.bilibili.app.playerunite.pgcanymodel.PGCAnyModel"
        private const val PGC_ANY_MODEL_TYPE_URL =
            "type.googleapis.com/bilibili.app.playerunite.pgcanymodel.PGCAnyModel"
        private const val PROTO_ANY = "com.google.protobuf.Any"
        private const val PROTO_BYTE_STRING = "com.google.protobuf.ByteString"
        private const val UNITE_VIEW_INFO = "com.bapis.bilibili.playershared.ViewInfo"
        private const val CAP_4K_REQUEST_MASK = 128
        // DASH | HDR | 4K | Dolby audio | Dolby vision | 8K | AV1
        private const val FULL_FNVAL = 4048
        // KPlayArc: isPreview, watchTimeLength, durationMs
        private const val K_ARC_PREVIEW_FIELD = "i"
        private const val K_ARC_WATCH_FIELD = "j"
        private const val K_ARC_DURATION_FIELD = "k"
        private val CACHE_STACK_CLASSES = setOf("ao0", "zn0")
        private val CACHE_STACK_PREFIXES = listOf(
            "com.bilibili.ugc.offline.",
            "video.biz.offline.",
            "com.bilibili.ship.theseus.ogv.intro.download.",
            "com.bilibili.ship.theseus2.ugc.cachevideo."
        )
    }

    private data class PlayContext(
        val aid: Long = 0L,
        val cid: Long = 0L,
        val qn: Long = 0L,
        val preferCodec: Int = 0,
        val trial: Boolean = false,
        val legacyTry: Boolean = false
    ) {
        val active get() = trial || legacyTry
    }

    /** 预加载请求 aid/cid 可能为 0，回退到回复 PlayArc。 */
    private fun PlayContext.withReplyIds(reply: Any?): PlayContext {
        if (aid > 0L && cid > 0L) return this
        val playArc = reply?.callMethodOrNull("getPlayArc")
        val realAid = playArc?.callMethodOrNullAs<Long>("getAid") ?: 0L
        val realCid = playArc?.callMethodOrNullAs<Long>("getCid") ?: 0L
        return if (realAid != aid || realCid != cid) copy(aid = realAid, cid = realCid) else this
    }

    private val cacheEnabled get() = sPrefs.getBoolean("trial_legacy_cache", false)

    private val trialMode: String
        get() {
            val mode = sPrefs.getString("trial_unified_mode", null)
            if (mode != null) return if (mode == "trial" || mode == "legacy") mode else "off"
            return if (sPrefs.getBoolean("trial_vip_quality", false)) "trial" else "off"
        }

    private val trialEnabled get() = trialMode == "trial"
    private val legacyEnabled get() = trialMode == "legacy"
    private val playEnabled get() = trialEnabled || legacyEnabled

    override fun startHook() {
        if (packageName != "tv.danmaku.bili" || getVersionCode(packageName) != 9230300) return
        if (downloadProcess) {
            if (!cacheEnabled) return
            hookAccountVipCompat()
            hookLegacyDownloadMembership()
            hookOfflineVipPreflight()
            hookKPlayerMoss()
            Log.d("QualityCompat: mode=$trialMode download=true")
            return
        }
        if (playEnabled) {
            hookProtoPlayerMoss()
            hookKPlayerMoss()
        }
        if (cacheEnabled) {
            hookAccountVipCompat()
            hookCacheQualityMembership()
            hookLegacyDownloadMembership()
        }
        Log.d("QualityCompat: mode=$trialMode download=false cache=$cacheEnabled")
    }
    private fun hookProtoPlayerMoss() {
        val cls = instance.playerMossClass ?: return
        val reqClass = instance.playViewUniteReqClass ?: return
        for (method in cls.declaredMethods) {
            if (method.name != "executePlayViewUnite" && method.name != "playViewUnite") continue
            val types = method.parameterTypes
            if (types.firstOrNull() != reqClass) continue
            method.hookBeforeLowPriority { param -> prepareProtoRequest(param.args[0]) }
            val handlerIndex = types.indexOf(instance.mossResponseHandlerClass)
            if (handlerIndex >= 0) {
                // 高优先级包装 handler，确保在 BangumiPlayUrlHook 解析替换后清理回复。
                method.hookBeforeHighestPriority { param ->
                    val handler = param.args[handlerIndex] ?: return@hookBeforeHighestPriority
                    val req = param.args[0]
                    val ctx = protoContext(req)
                    if (!ctx.active) return@hookBeforeHighestPriority
                    param.args[handlerIndex] = handler.mossResponseHandlerProxy { reply ->
                        // 请求可能已被 BangumiPlayUrlHook 调整，回复时重新读取上下文。
                        sanitizeProtoUniteReply(reply, protoContext(req))
                    }
                }
            } else if (method.returnType.simpleName == "PlayViewUniteReply") {
                method.hookAfterHighestPriority { param ->
                    val ctx = protoContext(param.args[0])
                    if (ctx.active) sanitizeProtoUniteReply(param.result, ctx)
                }
            }
        }
    }

    private fun protoContext(req: Any?): PlayContext {
        val vod = req?.callMethodOrNull("getVod")
        val aid = vod?.callMethodOrNullAs<Long>("getAid") ?: 0L
        val cid = vod?.callMethodOrNullAs<Long>("getCid") ?: 0L
        val qn = vod?.callMethodOrNullAs<Long>("getQn") ?: 0L
        val codec = vod?.callMethodOrNull("getPreferCodecType")?.callMethodOrNullAs<Int>("getValue")
            ?: vod?.callMethodOrNullAs<Int>("getPreferCodecTypeValue") ?: 0
        return PlayContext(aid, cid, qn, codec, trialEnabled, legacyEnabled)
    }

    private fun prepareProtoRequest(req: Any?) {
        val vod = req?.callMethodOrNull("getVod") ?: return
        if (!trialEnabled) return
        runCatching {
            vod.callMethod("setFnver", ((vod.callMethodOrNull("getFnver") as? Int) ?: 0) or CAP_4K_REQUEST_MASK)
        }
        runCatching {
            vod.callMethod("setFnval", ((vod.callMethodOrNull("getFnval") as? Int) ?: 0) or FULL_FNVAL)
        }
        runCatching { vod.callMethod("setFourk", true) }
        if (vod.callMethodOrNull("getIsNeedTrial") != true) {
            runCatching { vod.callMethod("setIsNeedTrial", true) }
                .onFailure { runCatching { XposedHelpers.setBooleanField(vod, "isNeedTrial_", true) } }
        }
    }

    private fun hookKPlayerMoss() {
        val cls = K_PLAYER_MOSS.findClassOrNull(mClassLoader) ?: return
        for (method in cls.declaredMethods) {
            if (method.name != "playViewUnite") continue
            val types = method.parameterTypes
            val callbackIndex = types.indexOfFirst { isKCallback(it) }
            if (callbackIndex < 0) continue
            val reqIndex = types.indexOfFirst { it.name == K_PLAY_VIEW_UNITE_REQ }
                .takeIf { it >= 0 } ?: types.indexOfFirst { it == Any::class.java }
            if (reqIndex < 0) continue
            val callbackType = types[callbackIndex]
            method.hookBeforeLowPriority { param ->
                if (!kEnabled()) return@hookBeforeLowPriority
                val ctx = prepareKRequest(param.args[reqIndex])
                if (!ctx.active) return@hookBeforeLowPriority
                val callback = param.args[callbackIndex] ?: return@hookBeforeLowPriority
                param.args[callbackIndex] = wrapKCallback(callback, callbackType, ctx)
            }
        }
    }

    private fun kEnabled() = if (downloadProcess) cacheEnabled else playEnabled

    private fun prepareKRequest(req: Any?): PlayContext {
        if (downloadProcess && !cacheEnabled) return PlayContext()
        if (req == null || req.javaClass.name != K_PLAY_VIEW_UNITE_REQ) return PlayContext()
        val vod = req.callMethodOrNull("getVod") ?: return PlayContext()
        if (vod.javaClass.name != "com.bapis.bilibili.playershared.KVideoVod") return PlayContext()
        val trial = !downloadProcess && trialEnabled
        val legacyTry = if (downloadProcess) cacheEnabled else legacyEnabled
        if (!trial && !legacyTry) return PlayContext()
        val ctx = runCatching {
            PlayContext(
                aid = vod.callMethodOrNullAs<Long>("getAid") ?: 0L,
                cid = vod.callMethodOrNullAs<Long>("getCid") ?: 0L,
                qn = vod.callMethodOrNullAs<Long>("getQn") ?: 0L,
                preferCodec = vod.callMethodOrNull("getPreferCodecType")
                    ?.callMethodOrNullAs<Int>("getValue") ?: 0,
                trial = trial,
                legacyTry = legacyTry
            )
        }.getOrDefault(PlayContext(trial = trial, legacyTry = legacyTry))
        if (downloadProcess || trial) updateKVodRequest(vod, trial, ctx.preferCodec)
        return ctx
    }

    private fun updateKVodRequest(vod: Any, trial: Boolean, codec: Int) {
        val cls = vod.javaClass
        val fnverField = cls.fieldOrNull("d", Int::class.javaPrimitiveType) ?: return
        val fnvalField = cls.fieldOrNull("e", Int::class.javaPrimitiveType) ?: return
        val fourkField = cls.fieldOrNull("h", Boolean::class.javaPrimitiveType) ?: return
        val trialField = cls.fieldOrNull("k", Boolean::class.javaPrimitiveType) ?: return
        val codecField = cls.fieldOrNull("i")?.takeIf {
            it.type.name == "com.bapis.bilibili.playershared.KCodeType"
        }
        runCatching { fnverField.setInt(vod, fnverField.getInt(vod) or CAP_4K_REQUEST_MASK) }
        runCatching { fnvalField.setInt(vod, fnvalField.getInt(vod) or FULL_FNVAL) }
        runCatching { fourkField.setBoolean(vod, true) }
        runCatching { trialField.setBoolean(vod, trial) }
        if (!videoCodecPreference().isEnabled && codec == 0 && (downloadProcess || trial)) {
            val hevc = K_CODE_265.findClassOrNull(mClassLoader)
                ?.let { XposedHelpers.getStaticObjectField(it, "INSTANCE") } ?: return
            if (codecField != null) runCatching { codecField.set(vod, hevc) }
        }
    }

    private fun Class<*>.fieldOrNull(name: String, type: Class<*>? = null): Field? =
        runCatching { getDeclaredField(name) }.getOrNull()
            ?.takeIf { type == null || it.type == type }
            ?.also { runCatching { it.isAccessible = true } }

    private fun codecCandidates(prefer: Int): List<Int> = when (prefer) {
        3 -> listOf(3, 2, 1) // AV1 -> HEVC -> H.264
        2 -> listOf(2, 3, 1) // HEVC -> AV1 -> H.264
        1 -> listOf(1, 2, 3)
        else -> listOf(2, 3, 1)
    }

    private fun fetchLegacyDash(
        aid: Long,
        cid: Long,
        qn: Long,
        preferCodec: Int,
        wanted: Set<Int>
    ): Map<Int, Any> {
        if (wanted.isEmpty() || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return emptyMap()
        val result = HashMap<Int, Any>()
        val codes = codecCandidates(when (videoCodecPreference()) {
            CodecPreference.H264 -> 1
            CodecPreference.H265 -> 2
            CodecPreference.AV1 -> 3
            else -> preferCodec
        })
        for (code in codes) {
            if (result.keys.containsAll(wanted)) break
            val streams = fetchLegacyStreamList(aid, cid, qn, code, if (downloadProcess) 2 else 0, 2)
            fillLegacyResult(streams, wanted, result)
        }
        return result
    }

    private fun fillLegacyResult(streams: List<Any>?, wanted: Set<Int>, result: MutableMap<Int, Any>) {
        streams?.forEach { s ->
            val q = s.callMethodOrNull("getStreamInfo")
                ?.callMethodOrNullAs<Int>("getQuality") ?: return@forEach
            if (q !in wanted || result.containsKey(q)) return@forEach
            val dash = s.callMethodOrNull("getDashVideo") ?: return@forEach
            val base = dash.callMethodOrNullAs<String>("getBaseUrl") ?: ""
            if (base.isNotBlank()) result[q] = dash
        }
    }

    private fun fetchLegacyStreamList(
        aid: Long,
        cid: Long,
        qn: Long,
        codeType: Int,
        download: Int,
        forceHost: Int
    ): List<Any>? {
        return try {
            val reqClass = instance.playViewReqClass ?: return null
            val b = reqClass.callStaticMethodOrNull("newBuilder") ?: return null
            b.callMethod("setAid", aid)
            b.callMethod("setCid", cid)
            b.callMethod("setQn", qn)
            b.callMethod("setFnver", 0)
            b.callMethod("setFnval", FULL_FNVAL)
            b.callMethod("setFourk", true)
            b.callMethod("setDownload", download)
            b.callMethod("setForceHost", forceHost)
            b.callMethod("setPreferCodecTypeValue", codeType)
            val req = b.callMethod("build")
            val mossClass = instance.playURLMossClass ?: return null
            val moss = mossClass.new() ?: return null
            val reply = moss.callMethodOrNull("executePlayView", req) ?: return null
            val info = reply.callMethodOrNull("getVideoInfo") ?: return null
            return (info.callMethodOrNull("getStreamListList") as? List<*>)
                ?.filterNotNull() ?: emptyList()
        } catch (_: Throwable) {
            null
        }
    }

    private fun needsLegacyDash(s: Any?): Boolean {
        if (s == null) return false
        val hasDash = s.callMethodOrNull("hasDashVideo") as? Boolean ?: false
        if (hasDash) {
            val base = s.callMethodOrNull("getDashVideo")
                ?.callMethodOrNullAs<String>("getBaseUrl") ?: ""
            return base.isBlank()
        }
        val hasSegment = s.callMethodOrNull("hasSegmentVideo") as? Boolean ?: false
        val hasMulti = s.callMethodOrNull("hasMultiDashVideo") as? Boolean ?: false
        return !hasSegment && !hasMulti
    }

    private fun setStreamDashVideo(stream: Any, dash: Any) {
        runCatching {
            val method = stream.javaClass.getDeclaredMethod("setDashVideo", dash.javaClass)
            method.isAccessible = true
            method.invoke(stream, dash)
        }
    }

    private fun toProtoDashVideo(dash: Any): Any? {
        return runCatching {
            val cls = PROTO_DASH_VIDEO.findClassOrNull(mClassLoader) ?: return@runCatching null
            val b = cls.callStaticMethodOrNull("newBuilder") ?: return@runCatching null
            b.callMethod("setBaseUrl", dash.callMethodOrNullAs<String>("getBaseUrl") ?: "")
            b.callMethod("addAllBackupUrl", dash.callMethodOrNull("getBackupUrlList") as? List<*> ?: emptyList<Any>())
            b.callMethod("setBandwidth", dash.callMethodOrNullAs<Int>("getBandwidth") ?: 0)
            b.callMethod("setCodecid", dash.callMethodOrNullAs<Int>("getCodecid") ?: 0)
            b.callMethod("setMd5", dash.callMethodOrNullAs<String>("getMd5") ?: "")
            b.callMethod("setSize", dash.callMethodOrNullAs<Long>("getSize") ?: 0L)
            b.callMethod("setAudioId", dash.callMethodOrNullAs<Int>("getAudioId") ?: 0)
            b.callMethod("setNoRexcode", (dash.callMethodOrNull("getNoRexcode") as? Boolean) ?: false)
            b.callMethod("setBilidrmUri", dash.callMethodOrNullAs<String>("getBilidrmUri") ?: "")
            b.callMethod("setWidth", dash.callMethodOrNullAs<Int>("getWidth") ?: 0)
            b.callMethod("setHeight", dash.callMethodOrNullAs<Int>("getHeight") ?: 0)
            b.callMethod("setFrameRate", dash.callMethodOrNullAs<String>("getFrameRate") ?: "")
            b.callMethod("setWidevinePssh", dash.callMethodOrNullAs<String>("getWidevinePssh") ?: "")
            b.callMethod("build")
        }.getOrNull()
    }

    private fun injectLegacyProtoStreams(vodInfo: Any?, ctx: PlayContext) {
        if (vodInfo == null) return
        runCatching {
            val streams = vodInfo.callMethodOrNull("getStreamListList") as? List<*> ?: return
            val pending = streams.filter { s ->
                val q = s?.callMethodOrNull("getStreamInfo")
                    ?.callMethodOrNullAs<Int>("getQuality") ?: 0
                q > 80 && needsLegacyDash(s)
            }
            if (pending.isEmpty()) return
            if (ctx.qn > 0L && ctx.qn <= 80L) return
            val wanted = pending.mapNotNull { s ->
                s?.callMethodOrNull("getStreamInfo")?.callMethodOrNullAs<Int>("getQuality")
            }.filter { ctx.qn <= 0L || it <= ctx.qn }.toSet()
            if (wanted.isEmpty()) return
            if (ctx.aid <= 0L || ctx.cid <= 0L) return
            val requestQn = maxOf(ctx.qn, wanted.maxOrNull()?.toLong() ?: 0L)
            val dashes = fetchLegacyDash(ctx.aid, ctx.cid, requestQn, ctx.preferCodec, wanted)
            for (s in pending) {
                val q = s?.callMethodOrNull("getStreamInfo")
                    ?.callMethodOrNullAs<Int>("getQuality") ?: continue
                if (q !in wanted) continue
                val dash = dashes[q] ?: continue
                val protoDash = toProtoDashVideo(dash) ?: continue
                setStreamDashVideo(s, protoDash)
            }
        }
    }

    private fun injectLegacyK(vod: Any?, ctx: PlayContext) {
        if (vod == null) return
        runCatching {
            val streams = vod.callMethodOrNull("getStreamList") as? List<*> ?: return
            val pending = streams.filter { s ->
                val q = s?.callMethodOrNull("getStreamInfo")
                    ?.callMethodOrNullAs<Int>("getQuality") ?: 0
                q > 80 && s?.callMethodOrNull("getContent") == null
            }
            if (pending.isEmpty()) return
            if (ctx.qn > 0L && ctx.qn <= 80L) return
            val wanted = pending.mapNotNull { s ->
                s?.callMethodOrNull("getStreamInfo")?.callMethodOrNullAs<Int>("getQuality")
            }.filter { ctx.qn <= 0L || it <= ctx.qn }.toSet()
            if (wanted.isEmpty()) return
            if (ctx.aid <= 0L || ctx.cid <= 0L) return
            val contentClass = K_STREAM_CONTENT.findClassOrNull(mClassLoader) ?: return
            val requestQn = maxOf(ctx.qn, wanted.maxOrNull()?.toLong() ?: 0L)
            val dashes = fetchLegacyDash(ctx.aid, ctx.cid, requestQn, ctx.preferCodec, wanted)
            for (s in pending) {
                runCatching {
                    val q = s?.callMethodOrNull("getStreamInfo")
                        ?.callMethodOrNullAs<Int>("getQuality") ?: return@runCatching
                    if (q !in wanted) return@runCatching
                    val dash = dashes[q] ?: return@runCatching
                    val kDash = toKDashVideo(dash) ?: return@runCatching
                    XposedHelpers.setObjectField(s, "b", XposedHelpers.newInstance(contentClass, kDash))
                }
            }
        }
    }

    private fun hookAccountVipCompat() {
        val cls = VIP_USER_INFO.findClassOrNull(mClassLoader) ?: return
        cls.declaredMethods.filter {
            it.name in setOf("isEffectiveVip", "isEffectiveYearVip") && it.parameterCount == 0
        }.forEach { m ->
            m.hookBeforeLowPriority { if (cacheEnabled && isCacheOrDownloadStack()) it.result = true }
        }
    }

    private fun hookCacheQualityMembership() {
        val cls = CACHE_QUALITY_SERVICE.findClassOrNull(mClassLoader) ?: return
        cls.declaredMethods.filter {
            it.name == "f" && it.parameterCount == 0 && it.returnType.name == "java.lang.Integer"
        }.forEach { m -> m.hookBeforeLowPriority { if (cacheEnabled) it.result = Integer.valueOf(1) } }
    }

    private fun hookLegacyDownloadMembership() {
        val cls = BILI_ACCOUNT_INFO.findClassOrNull(mClassLoader) ?: return
        cls.declaredMethods.filter {
            it.name == "isEffectiveVip" && it.parameterCount == 0
        }.forEach { m ->
            m.hookBeforeLowPriority { if (cacheEnabled && isCacheOrDownloadStack()) it.result = true }
        }
    }

    private fun hookOfflineVipPreflight() {
        val cls = OFFLINE_TASK_GROUP.findClassOrNull(mClassLoader) ?: return
        cls.declaredMethods.filter {
            Modifier.isStatic(it.modifiers) && it.parameterCount == 1 &&
                    it.parameterTypes[0] == cls && it.returnType.name == DOWNLOAD_EXCEPTION
        }.forEach { m ->
            m.hookAfterLowPriority { param ->
                if (cacheEnabled && param.result != null) param.result = null
            }
        }
    }

    /** 仅缓存/下载调用栈内伪造大会员状态，避免影响其他功能。 */
    private fun isCacheOrDownloadStack(): Boolean {
        for (frame in Thread.currentThread().stackTrace) {
            val cls = frame.className
            if (cls in CACHE_STACK_CLASSES ||
                CACHE_STACK_PREFIXES.any { cls.startsWith(it) }
            ) return true
        }
        return false
    }

    private fun toKDashVideo(dash: Any): Any? = runCatching {
        val cls = K_DASH_VIDEO.findClassOrNull(mClassLoader) ?: return@runCatching null
        val ctor = XposedHelpers.findConstructorBestMatch(
            cls,
            Integer.TYPE, String::class.java, List::class.java,
            Integer.TYPE, Integer.TYPE, String::class.java, java.lang.Long.TYPE,
            Integer.TYPE, java.lang.Boolean.TYPE, String::class.java,
            Integer.TYPE, Integer.TYPE, String::class.java, String::class.java
        )
        ctor.isAccessible = true
        ctor.newInstance(
            0x1FFF,
            dash.callMethodOrNullAs<String>("getBaseUrl") ?: "",
            dash.callMethodOrNull("getBackupUrlList") as? List<*> ?: emptyList<Any>(),
            dash.callMethodOrNullAs<Int>("getBandwidth") ?: 0,
            dash.callMethodOrNullAs<Int>("getCodecid") ?: 0,
            dash.callMethodOrNullAs<String>("getMd5") ?: "",
            dash.callMethodOrNullAs<Long>("getSize") ?: 0L,
            dash.callMethodOrNullAs<Int>("getAudioId") ?: 0,
            (dash.callMethodOrNull("getNoRexcode") as? Boolean) ?: false,
            dash.callMethodOrNullAs<String>("getBilidrmUri") ?: "",
            dash.callMethodOrNullAs<Int>("getWidth") ?: 0,
            dash.callMethodOrNullAs<Int>("getHeight") ?: 0,
            dash.callMethodOrNullAs<String>("getFrameRate") ?: "",
            dash.callMethodOrNullAs<String>("getWidevinePssh") ?: ""
        )
    }.getOrNull()

    private fun sanitizeProtoUniteReply(reply: Any?, ctx: PlayContext) {
        if (reply == null || reply.javaClass.name != PLAY_VIEW_UNITE_REPLY || !ctx.active) return
        // 解析服务器失败的回复没有 vodInfo，清理弹窗会导致只看到黑屏。
        if (reply.callMethodOrNull("hasVodInfo") != true) return
        runCatching {
            val vodInfo = reply.callMethodOrNull("getVodInfo")
            val effectiveCtx = ctx.withReplyIds(reply)
            val fullMs = vodInfo?.callMethodOrNullAs<Long>("getTimelength") ?: 0L
            sanitizeProtoVodInfo(vodInfo)
            sanitizeUniteAuxiliary(reply, fullMs)
            resetProtoPlayArc(reply, fullMs)
            if (effectiveCtx.legacyTry) injectLegacyProtoStreams(vodInfo, effectiveCtx)
            if (reply.callMethodOrNull("hasQnTrialInfo") == true) {
                runCatching { reply.callMethod("clearQnTrialInfo") }
                    .onFailure { runCatching { XposedHelpers.setObjectField(reply, "qnTrialInfo_", null) } }
            }
        }
    }

    private fun resetProtoPlayArc(reply: Any?, fullMs: Long) {
        val arc = reply?.callMethodOrNull("getPlayArc") ?: return
        runCatching { XposedHelpers.setBooleanField(arc, "isPreview_", false) }
        runCatching { XposedHelpers.setLongField(arc, "watchTimeLength_", 0L) }
        if (fullMs > 0L) {
            runCatching { XposedHelpers.setLongField(arc, "durationMs_", fullMs) }
            runCatching { XposedHelpers.setLongField(arc, "duration_", fullMs / 1000) }
        }
    }

    private fun clearPgcViewInfoPopups(viewInfo: Any?) {
        if (viewInfo == null || viewInfo.javaClass.name != "com.bapis.bilibili.pgc.gateway.player.v2.ViewInfo") return
        listOf("dialog_", "endPage_", "toast_", "popWin_", "payTip_", "tryWatchPromptBar_", "highDefinitionTrialInfo_")
            .forEach { field -> runCatching { XposedHelpers.setObjectField(viewInfo, field, null) } }
        replaceMapFields(viewInfo, listOf("extDialog_", "extToast_"))
    }

    /** MapFieldLite 不可变时直接替换为空实例。 */
    private fun replaceMapFields(target: Any, fields: List<String>) {
        for (field in fields) {
            runCatching {
                val map = XposedHelpers.getObjectField(target, field) ?: return@runCatching
                if (((map.callMethodOrNull("size") as? Int) ?: 0) > 0) {
                    XposedHelpers.setObjectField(target, field, XposedHelpers.newInstance(map.javaClass))
                }
            }
        }
    }

    private fun sanitizeUniteAuxiliary(reply: Any, fullMs: Long) {
        // playershared.ViewInfo 的会员提示字段
        runCatching {
            val view = reply.callMethodOrNull("getViewInfo")
            if (view != null && view.javaClass.name == UNITE_VIEW_INFO) {
                listOf("promptBar_", "fullPromptBar_", "residentBar_", "payWallOnshowAction_", "expSwitch_", "sponsor_")
                    .forEach { field -> runCatching { XposedHelpers.setObjectField(view, field, null) } }
                replaceMapFields(view, listOf("dialogMap_"))
                runCatching { view.callMethod("clearToasts") }
                    .onFailure {
                        runCatching { (XposedHelpers.getObjectField(view, "toasts_") as? MutableList<*>)?.clear() }
                    }
            }
        }
        // supplement 中的 PGCAnyModel 携带番剧会员弹窗/付费提示。
        runCatching {
            val sup = reply.callMethodOrNull("getSupplement") ?: return@runCatching
            val typeUrl = sup.callMethodOrNull("getTypeUrl") as? String
            if (typeUrl != PGC_ANY_MODEL_TYPE_URL) return@runCatching
            val bytes = sup.callMethodOrNull("getValue")?.callMethodOrNull("toByteArray") as? ByteArray ?: return@runCatching
            val model = PGC_ANY_MODEL.findClassOrNull(mClassLoader)?.callStaticMethodOrNull("parseFrom", bytes) ?: return@runCatching
            val business = model.callMethodOrNull("getBusiness")
            resetPgcBusiness(business, fullMs)
            clearPgcViewInfoPopups(model.callMethodOrNull("getViewInfo"))
            val newBytes = model.callMethodOrNull("toByteArray") as? ByteArray ?: return@runCatching
            val anyCls = PROTO_ANY.findClassOrNull(mClassLoader) ?: return@runCatching
            val bsCls = PROTO_BYTE_STRING.findClassOrNull(mClassLoader) ?: return@runCatching
            val bs = bsCls.callStaticMethodOrNull("copyFrom", newBytes) ?: return@runCatching
            val newAny = anyCls.callStaticMethodOrNull("newBuilder")?.callMethod("setTypeUrl", typeUrl)?.callMethod("setValue", bs)?.callMethod("build") ?: return@runCatching
            XposedHelpers.setObjectField(reply, "supplement_", newAny)
        }
    }

    private fun resetPgcBusiness(business: Any?, fullMs: Long) {
        if (business == null ||
            business.javaClass.name != "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewBusinessInfo"
        ) return
        runCatching { XposedHelpers.setBooleanField(business, "isPreview_", false) }
        runCatching { XposedHelpers.setIntField(business, "limitActionType_", 0) }
        runCatching { XposedHelpers.setLongField(business, "watchTimeLength_", 0L) }
        runCatching { XposedHelpers.setIntField(business, "vipStatus_", 1) }
        if (fullMs > 0L) runCatching { XposedHelpers.setIntField(business, "epWholeDuration_", fullMs.toInt()) }
    }

    private fun sanitizeProtoVodInfo(vod: Any?) {
        if (vod == null) return
        val streams = vod.callMethodOrNull("getStreamListList") as? List<*> ?: emptyList<Any>()
        streams.forEach { sanitizeProtoStreamInfo(it?.callMethodOrNull("getStreamInfo")) }
        val panel = vod.callMethodOrNull("getQnPanel") ?: return
        val items = panel.callMethodOrNull("getQnItemsList") as? List<*> ?: return
        items.forEach { item ->
            if (item?.callMethodOrNull("hasQnGroup") == true) {
                sanitizeProtoQnGroup(item.callMethodOrNull("getQnGroup"))
            }
            if (item?.callMethodOrNull("hasStreamInfo") == true) {
                sanitizeProtoStreamInfo(item.callMethodOrNull("getStreamInfo"))
            }
        }
    }

    private fun sanitizeProtoQnGroup(group: Any?) {
        if (group == null) return
        if (group.callMethodOrNull("getNeedVip") == true) {
            runCatching { group.callMethod("setNeedVip", false) }
                .onFailure { runCatching { XposedHelpers.setBooleanField(group, "needVip_", false) } }
            runCatching { group.callMethod("setVipFree", true) }
                .onFailure { runCatching { XposedHelpers.setBooleanField(group, "vipFree_", true) } }
        }
        (group.callMethodOrNull("getStreamInfosList") as? List<*>)
            ?.forEach { sanitizeProtoStreamInfo(it) }
    }

    private fun sanitizeProtoStreamInfo(info: Any?) {
        if (info == null || info.callMethodOrNull("getNeedVip") != true) return
        runCatching { info.callMethod("setNeedVip", false) }
            .onFailure { runCatching { XposedHelpers.setBooleanField(info, "needVip_", false) } }
        runCatching { info.callMethod("setVipFree", true) }
            .onFailure { runCatching { XposedHelpers.setBooleanField(info, "vipFree_", true) } }
    }

    private fun sanitizeKUniteReply(reply: Any?, ctx: PlayContext): Any? {
        if (reply == null || reply.javaClass.name != K_PLAY_VIEW_UNITE_REPLY) return reply
        return try {
            val vod = reply.callMethodOrNull("getVodInfo")
            val effectiveCtx = ctx.withReplyIds(reply)
            val fullMs = vod?.callMethodOrNullAs<Long>("getTimelength") ?: 0L
            if (effectiveCtx.legacyTry) injectLegacyK(vod, effectiveCtx)
            if (downloadProcess || ctx.active) {
                sanitizeKVodInfo(vod)
                sanitizeKViewInfo(reply)
                resetKPlayArc(reply, fullMs)
                sanitizeKSupplement(reply, fullMs)
                clearKQnTrialInfo(reply)
            }
            reply
        } catch (_: Throwable) {
            reply
        }
    }

    private fun sanitizeKViewInfo(reply: Any?) {
        val view = reply?.callMethodOrNull("getViewInfo") ?: return
        for (field in view.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            runCatching {
                field.isAccessible = true
                when {
                    Map::class.java.isAssignableFrom(field.type) -> field.set(view, emptyMap<Any?, Any?>())
                    List::class.java.isAssignableFrom(field.type) -> field.set(view, emptyList<Any?>())
                    field.type.isArray -> Unit
                    else -> field.set(view, null)
                }
            }
        }
    }

    private fun resetKPlayArc(reply: Any?, fullMs: Long) {
        val arc = reply?.callMethodOrNull("getPlayArc") ?: return
        val cls = arc.javaClass
        val preview = cls.fieldOrNull(K_ARC_PREVIEW_FIELD, Boolean::class.javaPrimitiveType) ?: return
        val watch = cls.fieldOrNull(K_ARC_WATCH_FIELD, Long::class.javaPrimitiveType) ?: return
        val duration = if (fullMs > 0L) {
            cls.fieldOrNull(K_ARC_DURATION_FIELD, Long::class.javaPrimitiveType)
        } else null
        runCatching { preview.setBoolean(arc, false) }
        runCatching { watch.setLong(arc, 0L) }
        if (fullMs > 0L) runCatching { duration?.setLong(arc, fullMs) }
    }

    private fun sanitizeKSupplement(reply: Any?, fullMs: Long) {
        val sup = reply?.callMethodOrNull("getSupplement") ?: return
        val typeUrl = sup.callMethodOrNullAs<String>("getTypeUrl") ?: return
        if (typeUrl != PGC_ANY_MODEL_TYPE_URL) return
        val bytes = sup.callMethodOrNull("getValue") as? ByteArray ?: return
        val model = PGC_ANY_MODEL.findClassOrNull(mClassLoader)
            ?.callStaticMethodOrNull("parseFrom", bytes) ?: return
        resetPgcBusiness(model.callMethodOrNull("getBusiness"), fullMs)
        clearPgcViewInfoPopups(model.callMethodOrNull("getViewInfo"))
        val newBytes = model.callMethodOrNull("toByteArray") as? ByteArray ?: return
        val newSup = runCatching { XposedHelpers.newInstance(sup.javaClass, typeUrl, newBytes) }.getOrNull() ?: return
        val field = reply.javaClass.declaredFields.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == sup.javaClass
        } ?: return
        runCatching {
            field.isAccessible = true
            field.set(reply, newSup)
        }
    }

    private fun clearKQnTrialInfo(reply: Any) {
        val trial = reply.callMethodOrNull("getQnTrialInfo") ?: return
        val field = reply.javaClass.declaredFields.firstOrNull { f ->
            if (Modifier.isStatic(f.modifiers)) return@firstOrNull false
            f.type == trial.javaClass ||
                runCatching { f.isAccessible = true; f.get(reply) === trial }.getOrDefault(false)
        } ?: return
        runCatching {
            field.isAccessible = true
            field.set(reply, null)
        }
    }

    private fun sanitizeKVodInfo(vod: Any?) {
        if (vod == null || vod.javaClass.name != K_VOD_INFO) return
        (vod.callMethodOrNull("getStreamList") as? List<*>)
            ?.forEach { sanitizeKStreamInfo(it?.callMethodOrNull("getStreamInfo")) }
        val qnItems = vod.callMethodOrNull("getQnPanel")
            ?.callMethodOrNull("getQnItems") as? List<*> ?: return
        qnItems.forEach { item ->
            val value = item?.callMethodOrNull("getContent")
                ?.callMethodOrNull("getValue") ?: return@forEach
            when (value.javaClass.name) {
                K_STREAM_INFO -> sanitizeKStreamInfo(value)
                K_QN_GROUP -> sanitizeKQnGroup(value)
            }
        }
    }

    private fun sanitizeKQnGroup(group: Any?) {
        if (group == null || group.javaClass.name != K_QN_GROUP) return
        if (group.callMethodOrNull("getNeedVip") == true) {
            setBooleanPreferMethod(group, "setNeedVip", "a", false)
            setBooleanPreferMethod(group, "setVipFree", "c", true)
        }
        (group.callMethodOrNull("getStreamInfos") as? List<*>)
            ?.forEach { sanitizeKStreamInfo(it) }
    }

    private fun sanitizeKStreamInfo(info: Any?) {
        if (info == null || info.javaClass.name != K_STREAM_INFO) return
        if (info.callMethodOrNull("getNeedVip") != true) return
        setBooleanPreferMethod(info, "setNeedVip", "f", false)
        setBooleanPreferMethod(info, "setVipFree", "n", true)
    }

    private fun setBooleanPreferMethod(target: Any, methodName: String, fieldName: String, value: Boolean) {
        runCatching { target.callMethod(methodName, value) }
            .onFailure { runCatching { XposedHelpers.setBooleanField(target, fieldName, value) } }
    }

    private fun isKCallback(type: Class<*>): Boolean =
        type.isInterface &&
                type.declaredMethods.any { it.name == "onNext" && it.parameterCount == 1 } &&
                type.declaredMethods.any { it.name == "onError" && it.parameterCount == 1 }

    private fun wrapKCallback(original: Any, callbackType: Class<*>, ctx: PlayContext): Any =
        Proxy.newProxyInstance(callbackType.classLoader ?: mClassLoader, arrayOf(callbackType)) { proxy, method, args ->
            try {
                when {
                    method.name == "onNext" && args != null && args.isNotEmpty() -> {
                        val newArgs = arrayOfNulls<Any?>(args.size)
                        for (i in args.indices) newArgs[i] = args[i]
                        newArgs[0] = if (ctx.active) sanitizeKUniteReply(args[0], ctx) else args[0]
                        invokeOnOriginal(original, method, newArgs)
                    }
                    method.name == "equals" -> args != null && args.size == 1 && proxy === args[0]
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "toString" -> "TrialVipQualityCallbackProxy($original)"
                    else -> invokeOnOriginal(original, method, args)
                }
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }

    private fun invokeOnOriginal(original: Any, method: Method, args: Array<out Any?>?): Any? {
        method.isAccessible = true
        return method.invoke(original, *(args ?: emptyArray()))
    }

    private fun Method.hookBeforeLowPriority(hooker: (MethodHookParam) -> Unit) {
        hookMethod(object : XC_MethodHook(XC_MethodHook.PRIORITY_LOWEST) {
            override fun beforeHookedMethod(param: MethodHookParam) = param.callHooker(hooker)
        })
    }

    private fun Method.hookAfterLowPriority(hooker: (MethodHookParam) -> Unit) {
        hookMethod(object : XC_MethodHook(XC_MethodHook.PRIORITY_LOWEST) {
            override fun afterHookedMethod(param: MethodHookParam) = param.callHooker(hooker)
        })
    }

    private fun Method.hookBeforeHighestPriority(hooker: (MethodHookParam) -> Unit) {
        hookMethod(object : XC_MethodHook(XC_MethodHook.PRIORITY_HIGHEST) {
            override fun beforeHookedMethod(param: MethodHookParam) = param.callHooker(hooker)
        })
    }

    /** 在默认优先级 after hook 之后执行。 */
    private fun Method.hookAfterHighestPriority(hooker: (MethodHookParam) -> Unit) {
        hookMethod(object : XC_MethodHook(XC_MethodHook.PRIORITY_HIGHEST) {
            override fun afterHookedMethod(param: MethodHookParam) = param.callHooker(hooker)
        })
    }
}
