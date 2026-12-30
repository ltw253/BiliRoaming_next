package me.iacn.biliroaming.hook

import android.os.Bundle
import me.iacn.biliroaming.utils.*

/**
 * 视频 / 直播编码优先级。
 *
 * 视频：h264 / h265 / av1。
 * 直播：h264 / h265 / av1。
 *
 * 设置项只保存偏好值（video_codec / live_codec），这里在每次解析、请求和创建播放器条目时
 * 动态读取，因此修改设置后无需重新安装 hook；偏好为「默认」时完全不干预宿主逻辑。
 */
class CodecHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private enum class CodecKind(val hostName: String, val mime: String) {
        H264("H264", "video/avc"),
        H265("H265", "video/hevc"),
        AV1("AV1", "video/av01");

        companion object {
            fun fromHostName(name: String?): CodecKind? =
                entries.firstOrNull { it.hostName == name }

            fun fromMime(mime: String?): CodecKind? =
                entries.firstOrNull { it.mime == mime }
        }
    }

    /** fillMediaCodecOptions 执行期间当前播放器条目选中的编码，供 getCodecName 钩子过滤。 */
    private val activeCodecChoice = ThreadLocal<CodecKind?>()

    companion object {
        private const val IJK_CODEC_HELPER = "tv.danmaku.ijk.media.player.IjkCodecHelper"
        private const val ABR_PARAMS = "tv.danmaku.ijk.media.player.AbrParamsInterface"
    }

    override fun startHook() {
        if (!sPrefs.getBoolean("main_func", false)) return
        Log.d("startHook: Codec")
        installVideoRequestHooks()
        installPlayerItemHooks()
        installLiveHooks()
    }

    // ------------------------------------------------------------ 视频请求

    private fun installVideoRequestHooks() {
        // 1) 请求 fnval：设备本身不支持 AV1 时宿主不会带上对应位，
        // 用户显式选择后补上，保证服务端返回目标编码的流。
        val fnHelper = "tv.danmaku.videoplayer.core.media.ijk.IjkFnHelper"
            .findClassOrNull(mClassLoader)
        fnHelper?.hookAfterMethod("getFnVal") { param ->
            applyFnvalPreference(param)
        }
        val fnData = "qqh0".findClassOrNull(mClassLoader)
        fnData?.hookAfterMethod("b") { param ->
            applyFnvalPreference(param)
        }

        // 2) 解析器参数：决定 PlayViewReq / VideoVod 里的 prefer_codec_type。
        "com.bilibili.app.gemini.base.player.GeminiCommonResolverParams"
            .findClassOrNull(mClassLoader)
            ?.hookAfterMethod("getRequestVideoCodecType") { param ->
                forceVideoCodecTypeResult(param)
            }
        "tv.danmaku.video.resolver.UGCResolverParams"
            .findClassOrNull(mClassLoader)
            ?.let { clazz ->
                clazz.hookAfterMethod("getFinalCodecType") { param ->
                    forceVideoCodecTypeResult(param)
                }
                clazz.hookAfterMethod("getPreferCodecType") { param ->
                    forceVideoCodecTypeResult(param)
                }
            }

        // 3) 请求体 setter：统一覆盖所有走 PlayViewReq / VideoVod 的请求路径
        hookPreferCodecSetter(
            "com.bapis.bilibili.app.playurl.v1.PlayViewReq\$b",
            "com.bapis.bilibili.app.playurl.v1.CodeType"
        )
        hookPreferCodecSetter(
            "com.bapis.bilibili.playershared.VideoVod\$b",
            "com.bapis.bilibili.playershared.CodeType"
        )
        // PGC 的 CodeType 只有 CODE264 / CODE265，存在对应常量时才覆盖
        hookPreferCodecSetter(
            "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq\$b",
            "com.bapis.bilibili.pgc.gateway.player.v2.CodeType"
        )
        hookPreferCodecSetter(
            "com.bapis.bilibili.pgc.gateway.player.v1.PlayViewReq\$b",
            "com.bapis.bilibili.app.playurl.v1.CodeType"
        )

        // 4) 新版 dionysus 解析器（KVideoVodScope.setPreferCodecType(KCodeType)）
        "kntr.common.dionysus.parser.KVideoVodScope"
            .findClassOrNull(mClassLoader)
            ?.declaredMethods
            ?.firstOrNull { it.name == "setPreferCodecType" && it.parameterCount == 1 }
            ?.hookBeforeMethod { param ->
                val option = videoCodecPreference()
                if (!option.isEnabled) return@hookBeforeMethod
                kCodeType(option)?.let { param.args[0] = it }
            }
        fnData?.hookAfterMethod("c") { param ->
            val option = videoCodecPreference()
            if (!option.isEnabled) return@hookAfterMethod
            kCodeType(option)?.let { param.result = it }
        }
    }

    private fun applyFnvalPreference(param: MethodHookParam) {
        val option = videoCodecPreference()
        if (!option.isEnabled) return
        val current = (param.result as? Number)?.toInt() ?: return
        val extra = when (option) {
            CodecPreference.H264 -> 0x10
            CodecPreference.H265 -> 0x10 or 0x4
            CodecPreference.AV1 -> 0x10 or 0x800
            else -> return
        }
        // 清掉非首选编码的请求位，避免服务端继续下发其它编码。
        // 0x4 是宿主的 HEVC 请求位（支持 HEVC 的设备 getFnVal 默认为 0x14=0x10|0x4），
        // 选择 H264 时必须一并清掉，否则服务端仍会下发 H265 流。
        val cleared = when (option) {
            CodecPreference.H264 -> 0x4 or 0x800 or 0x10000
            CodecPreference.H265 -> 0x800 or 0x10000
            CodecPreference.AV1 -> 0x10000
            else -> return
        }
        param.result = (current and cleared.inv()) or extra
    }

    private fun forceVideoCodecTypeResult(param: MethodHookParam) {
        val option = videoCodecPreference()
        if (!option.isEnabled) return
        val constant = when (option) {
            CodecPreference.H264 -> "H264"
            CodecPreference.H265 -> "H265"
            CodecPreference.AV1 -> "AV1"
            else -> return
        }
        val clazz = "tv.danmaku.ijk.media.player.IjkMediaAsset\$VideoCodecType"
            .findClassOrNull(mClassLoader) ?: return
        val value = clazz.getStaticObjectFieldOrNull(constant) ?: return
        param.result = value
    }

    private fun hookPreferCodecSetter(className: String, enumClassName: String) {
        val clazz = className.findClassOrNull(mClassLoader) ?: return
        val enumClass = enumClassName.findClassOrNull(mClassLoader) ?: return
        val method = clazz.declaredMethods.firstOrNull {
            it.name == "setPreferCodecType" && it.parameterCount == 1
        } ?: return
        method.hookBeforeMethod { param ->
            val option = videoCodecPreference()
            if (!option.isEnabled) return@hookBeforeMethod
            val constant = playurlCodeTypeName(option) ?: return@hookBeforeMethod
            val value = enumClass.getStaticObjectFieldOrNull(constant) ?: return@hookBeforeMethod
            param.args[0] = value
        }
    }

    private fun playurlCodeTypeName(option: CodecPreference): String? = when (option) {
        CodecPreference.H264 -> "CODE264"
        CodecPreference.H265 -> "CODE265"
        CodecPreference.AV1 -> "CODEAV1"
        else -> null
    }

    private fun kCodeType(option: CodecPreference): Any? {
        val name = playurlCodeTypeName(option) ?: return null
        return "com.bapis.bilibili.playershared.KCodeType\$$name"
            .findClassOrNull(mClassLoader)
            ?.getStaticObjectFieldOrNull("INSTANCE")
    }

    // ------------------------------------------------------- 播放器条目编码

    private fun installPlayerItemHooks() {
        val itemClass = "tv.danmaku.ijk.media.player.IjkMediaPlayerItem"
            .findClassOrNull(mClassLoader) ?: return

        // getCodecName 只在 fillMediaCodecOptions 内部被调用：
        // 只屏蔽优先级高于当前选择、可能被宿主重新打开的编码（宿主选择顺序 AV1 > H265 > H264），
        // 以及模块未提供的未知视频编码，避免被宿主按设备能力重新打开。
        // 不能屏蔽 video/avc：宿主只有在 avc 名称非空时才会写入 mediacodec 主开关和默认 avc 名称，
        // 屏蔽它会导致选择 H265/AV1 时 mediacodec 选项缺失，硬件解码失效或解码器与所选编码不一致。
        itemClass.declaredMethods.firstOrNull {
            it.name == "getCodecName" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == String::class.java
        }?.hookBeforeMethod { param ->
            val chosen = activeCodecChoice.get() ?: return@hookBeforeMethod
            val mime = param.args.getOrNull(0) as? String ?: return@hookBeforeMethod
            val kind = CodecKind.fromMime(mime)
            if (kind == null) {
                if (mime.startsWith("video/") && mime != chosen.mime) param.result = ""
                return@hookBeforeMethod
            }
            // 枚举顺序 H264 < H265 < AV1 即宿主的选择优先级。
            if (kind.ordinal > chosen.ordinal) param.result = ""
        }

        itemClass.declaredMethods.firstOrNull {
            it.name == "fillMediaCodecOptions" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Bundle::class.java
        }?.let { method ->
            method.hookBeforeMethod { param ->
                val item = param.thisObject ?: return@hookBeforeMethod
                preparePlayerItemCodec(item)
            }
            method.hookAfterMethod {
                activeCodecChoice.remove()
            }
        }

        // adjustConfigParams 会在 HDR 场景强制打开 H265，这里再次按偏好校正。
        itemClass.declaredMethods.firstOrNull {
            it.name == "adjustConfigParams" && it.parameterCount == 0
        }?.hookAfterMethod { param ->
            val item = param.thisObject ?: return@hookAfterMethod
            enforcePlayerItemCodec(item)
        }
    }

    private fun preparePlayerItemCodec(item: Any) {
        val order = preferenceOrderFor(item)
        if (order.isEmpty()) {
            activeCodecChoice.remove()
            return
        }
        val params = item.getObjectFieldOrNull("mIjkMediaConfigParams")
        if (params == null) {
            activeCodecChoice.remove()
            return
        }
        val (chosen, hasStreamInfo) = resolveChosenCodec(item, order)
        if (hasStreamInfo) {
            activeCodecChoice.set(chosen)
            applyCodecFlags(params, chosen)
        } else {
            activeCodecChoice.remove()
            // 取不到流列表时只打开首选编码开关，其余保持宿主默认，避免误关可用编码。
            when (chosen) {
                CodecKind.H265 -> params.setBooleanField("mEnableH265Codec", true)
                CodecKind.AV1 -> params.setBooleanField("mEnableAv1Codec", true)
                else -> Unit
            }
        }
    }

    private fun enforcePlayerItemCodec(item: Any) {
        val order = preferenceOrderFor(item)
        if (order.isEmpty()) return
        val params = item.getObjectFieldOrNull("mIjkMediaConfigParams") ?: return
        val (chosen, hasStreamInfo) = resolveChosenCodec(item, order)
        if (hasStreamInfo) applyCodecFlags(params, chosen)
    }

    private fun preferenceOrderFor(item: Any): List<CodecKind> {
        val isLive = (item.callMethodOrNull("isLive") as? Boolean) ?: false
        val pref = if (isLive) liveCodecPreference() else videoCodecPreference()
        return when (pref) {
            CodecPreference.H264 -> listOf(CodecKind.H264, CodecKind.H265, CodecKind.AV1)
            CodecPreference.H265 -> listOf(CodecKind.H265, CodecKind.H264, CodecKind.AV1)
            CodecPreference.AV1 -> listOf(CodecKind.AV1, CodecKind.H265, CodecKind.H264)
            CodecPreference.DEFAULT -> emptyList()
        }
    }

    private fun resolveChosenCodec(
        item: Any,
        order: List<CodecKind>
    ): Pair<CodecKind, Boolean> {
        val asset = item.getObjectFieldOrNull("mMediaAsset")
        val streams = (asset?.getObjectFieldOrNull("streamList") as? List<*>)
            ?: return order.first() to false
        if (streams.isEmpty()) return order.first() to false
        val defaultId = asset?.getIntFieldOrNull("defaultVideoId")

        fun collect(filterByDefault: Boolean, requireSupported: Boolean): Set<CodecKind> {
            val result = HashSet<CodecKind>()
            for (stream in streams) {
                if (stream == null) continue
                if (filterByDefault && defaultId != null && defaultId != 0) {
                    val qualityId = (stream.callMethodOrNull("getQualityId") as? Number)?.toInt()
                    if (qualityId != null && qualityId != defaultId) continue
                }
                val type = stream.callMethodOrNull("getVideoCodecType")?.toString()
                CodecKind.fromHostName(type)?.let { kind ->
                    if (!requireSupported || isCodecSupported(item, kind)) result.add(kind)
                }
            }
            return result
        }

        val available = listOf(true to true, false to true, true to false, false to false)
            .asSequence()
            .map { (byDefault, requireSupported) -> collect(byDefault, requireSupported) }
            .firstOrNull { it.isNotEmpty() }
            ?: return order.first() to false
        val chosen = order.firstOrNull { it in available } ?: available.first()
        return chosen to true
    }

    /**
     * 目标编码必须能被当前播放器实际解码，否则 mediaAssetToJson 会把对应流过滤掉，
     * 但 fillMediaCodecOptions 仍按开关选中该编码，造成编码模式/解码器与实际播放不一致。
     */
    private fun isCodecSupported(item: Any, kind: CodecKind): Boolean = when (kind) {
        CodecKind.H264, CodecKind.H265 -> true
        CodecKind.AV1 -> {
            val softType = item.getObjectFieldOrNull("mSoftActivatedType")?.toString()
            callStaticBoolean(IJK_CODEC_HELPER, "isAv1Support") ||
                    softType == "SOFT_AV1" ||
                    (softType == null && callStaticBoolean(IJK_CODEC_HELPER, "isAv1SupportSoft") &&
                            callStaticBoolean(ABR_PARAMS, "IsEnableVodUseAv1Soft"))
        }
    }

    private fun callStaticBoolean(className: String, methodName: String): Boolean =
        (className.findClassOrNull(mClassLoader)?.callStaticMethodOrNull(methodName) as? Boolean) ?: false

    private fun applyCodecFlags(params: Any, chosen: CodecKind) {
        params.setBooleanField("mEnableAv1Codec", chosen == CodecKind.AV1)
        // 选择 AV1 时保留 H265 作为解码兜底；选择 H264 / H265 时关闭更高优先级编码。
        params.setBooleanField(
            "mEnableH265Codec",
            chosen == CodecKind.H265 || chosen == CodecKind.AV1
        )
    }

    // ------------------------------------------------------------ 直播编码

    private fun installLiveHooks() {
        // 直播请求的 codec 列表与选流优先级都依赖这两个能力判断：
        // LiveUrlReqCodecFactory 用它拼 codec 参数，LiveP0PlayUrlSelector / LiveFastPlayUrlSelector
        // 用它们决定最终选中的编码。
        val selectorClass = "com.bilibili.bililive.liveplayer.params.LiveFastPlayUrlSelector"
            .findClassOrNull(mClassLoader)
        if (selectorClass != null) {
            selectorClass.hookAfterMethod("supportAV1") { param ->
                when (liveCodecPreference()) {
                    CodecPreference.H264, CodecPreference.H265 -> param.result = false
                    CodecPreference.AV1 -> param.result = true
                    else -> Unit
                }
            }
            selectorClass.hookAfterMethod("supportH265") { param ->
                when (liveCodecPreference()) {
                    CodecPreference.H264 -> param.result = false
                    CodecPreference.H265 -> param.result = true
                    else -> Unit
                }
            }
            selectorClass.hookAfterMethod("hwSupportAV1") { param ->
                if (liveCodecPreference() == CodecPreference.AV1) param.result = true
            }
        }

        // 旧版 HLS 决策器（StreamDecider.n）直接调用 live IjkOptionsHelper.isHevcSupport()
        "com.bilibili.bililive.playercore.media.ijk.IjkOptionsHelper"
            .findClassOrNull(mClassLoader)
            ?.hookAfterMethod("isHevcSupport") { param ->
                when (liveCodecPreference()) {
                    CodecPreference.H264 -> param.result = false
                    CodecPreference.H265 -> param.result = true
                    else -> Unit
                }
            }

        val hlsStreamClass = "com.bilibili.sistersplayer.hls.model.HLSStreamInf"
            .findClassOrNull(mClassLoader)
        if (hlsStreamClass != null) {
            "com.bilibili.bililive.player.rtc.decider.StreamDecider"
                .findClassOrNull(mClassLoader)
                ?.declaredMethods
                ?.firstOrNull {
                    it.name == "n" && it.parameterCount == 2 &&
                            it.parameterTypes[0] == hlsStreamClass
                }
                ?.hookAfterMethod { param ->
                    val pref = liveCodecPreference()
                    if (!pref.isEnabled) return@hookAfterMethod
                    val codecs = param.args.getOrNull(0)
                        ?.callMethodOrNull("getCodecs") as? String
                        ?: return@hookAfterMethod
                    if (codecPreferenceFromCodecsString(codecs)?.value == pref.value) {
                        param.result = true
                    }
                }
        }

        // 新版直播决策器（dionysus）的编码支持判断
        "kntr.common.dionysus.live.decider.StreamDecider"
            .findClassOrNull(mClassLoader)
            ?.declaredMethods
            ?.firstOrNull { it.name == "m" && it.parameterCount == 2 }
            ?.hookAfterMethod { param ->
                val pref = liveCodecPreference()
                if (!pref.isEnabled) return@hookAfterMethod
                val stream = param.args.getOrNull(0) ?: return@hookAfterMethod
                val codecs = stream.getObjectFieldOrNull("c") as? String
                    ?: return@hookAfterMethod
                if (codecPreferenceFromCodecsString(codecs)?.value == pref.value) {
                    param.result = true
                }
            }
    }
}
