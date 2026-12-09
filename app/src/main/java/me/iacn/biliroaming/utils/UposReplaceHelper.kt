package me.iacn.biliroaming.utils

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.future.future
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.R
import me.iacn.biliroaming.UGCPlayViewReply
import me.iacn.biliroaming.XposedInit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

object UposReplaceHelper {
    private val aliHost = string(R.string.ali_host)
    private val cosHost = string(R.string.cos_host)
    private val hwHost = string(R.string.hw_host)
    private val aliovHost = string(R.string.aliov_host)
    private val hwovHost = string(R.string.hwov_host)
    private val hkBcacheHost = string(R.string.hk_bcache_host)

    val isLocatedCn by lazy {
        (runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } ?: "cn") == "cn"
    }

    /**
     * 实验「海外卡顿优化」总开关。打开后由 [OverseasAccel] 独占播放地址改写：
     * 按实测速度挑节点、生成备用节点链、并顺带屏蔽 PCDN 中继。
     */
    val overseasAccelEnabled = sPrefs.getBoolean("overseas_accel", false)
    val overseasAccelLiveEnabled = sPrefs.getBoolean("overseas_accel_live", false)

    // 这三项在实验开启时被强制关闭：它们和实验写的是同一批播放地址，但只会换成
    // upos_host 里那一个固定节点，正好把实验的“实测最快节点 + 备用链”覆盖掉。
    // 设置界面在打开实验时也会主动把它们写回关闭，这里再兜一层，防止导入配置或
    // 旧版本残留的值让两套逻辑同时生效。
    val forceUpos = !overseasAccelEnabled && sPrefs.getBoolean("force_upos", false)
    val enablePcdnBlock = !overseasAccelEnabled && sPrefs.getBoolean("block_pcdn", false)
    val enableLivePcdnBlock =
        if (overseasAccelEnabled) overseasAccelLiveEnabled
        else sPrefs.getBoolean("block_pcdn_live", false)

    private lateinit var videoUposList: CompletableFuture<List<String>>
    private val mainVideoUpos =
        sPrefs.getString("upos_host", null) ?: if (isLocatedCn) hwHost else aliovHost
    private val serverList = XposedInit.moduleRes.getStringArray(R.array.upos_values)
    private val extraVideoUposList = when (serverList.indexOf(mainVideoUpos)) {
        in 1..3 -> listOf(hwHost, cosHost)
        in 5..7 -> listOf(hwHost, aliHost)
        in 8..15 -> listOf(aliHost, cosHost)
        else -> listOf(aliHost, hkBcacheHost)
    }
    private val videoUposBase by lazy {
        runCatchingOrNull { videoUposList.get(500L, TimeUnit.MILLISECONDS) }?.get(0)
            ?: mainVideoUpos
    }
    val videoUposBackups by lazy {
        runCatchingOrNull { videoUposList.get(500L, TimeUnit.MILLISECONDS) }?.subList(1, 3)
            ?: extraVideoUposList
    }
    const val liveUpos = "c1--cn-gotcha01.bilivideo.com"

    // 实验模式下 upos_host 会被写成 `$1`（不替换），这里必须额外放行，
    // 否则 UposReplaceHook 会在入口直接 return，实验等于没开。
    val enableUposReplace = (mainVideoUpos != "\$1") || overseasAccelEnabled

    private val overseaVideoUposRegex by lazy {
        Regex("""(akamai|(ali|hw|cos)\w*ov|hk-eq-bcache|bstar1)""")
    }
    private val urlBwRegex by lazy { Regex("""(bw=[^&]*)""") }
    private val ipPCdnRegex by lazy { Regex("""^https?://\d{1,3}\.\d{1,3}""") }
    val gotchaRegex by lazy { Regex("""https?://\w*--\w*-gotcha\d*\.bilivideo""") }

    fun initVideoUposList(mClassLoader: ClassLoader) {
        videoUposList = MainScope().future(Dispatchers.IO) {
            val bCacheRegex = Regex("""cn-.*\.bilivideo""")
            mutableListOf(mainVideoUpos).apply {
                // 8K video sample, without area limitation, reply probably contains Mirror CDN
                val playViewReply = instance.playViewReqClass?.new()?.apply {
                    callMethod("setAid", 355749246L)
                    callMethod("setCid", 1115447032L)
                    callMethod("setQn", 127)
                    callMethod("setFnval", 4048)
                    callMethod("setFourk", true)
                    callMethod("setForceHost", 2)
                }?.let { playViewReqUgc ->
                    instance.playURLMossClass?.new()?.callMethod("playView", playViewReqUgc)
                        ?.callMethodAs<ByteArray>("toByteArray")?.let {
                            UGCPlayViewReply.parseFrom(it)
                        }
                }
                val officialList = playViewReply?.videoInfo?.let { info ->
                    mutableListOf<String>().apply {
                        info.streamListList?.forEach { stream ->
                            add(stream.dashVideo.baseUrl)
                            addAll(stream.dashVideo.backupUrlList)
                        }
                        info.dashAudioList?.forEach { dashItem ->
                            add(dashItem.baseUrl)
                            addAll(dashItem.backupUrlList)
                        }
                    }
                }?.mapNotNull { Uri.parse(it).encodedAuthority }?.distinct()
                    ?.filter { !it.isPCdnUpos() }.orEmpty()
                addAll(officialList.filter { !(it.contains(bCacheRegex) || it == mainVideoUpos) }
                    .ifEmpty { officialList })
                addAll(extraVideoUposList)
                // 实验模式借用这条真实签名地址给节点池测速（缓存过期才跑，不阻塞播放）。
                if (overseasAccelEnabled) {
                    playViewReply?.videoInfo?.streamListList?.firstOrNull()?.dashVideo?.baseUrl
                        ?.let { OverseasAccel.maybeProbe(it) }
                }
            }.also { hookTf(mClassLoader) }
        }
    }

    fun String.isPCdnUpos() =
        contains("szbdyd.com") || contains(".mcdn.bilivideo") || contains(ipPCdnRegex)

    fun String.isOverseaUpos() = isLocatedCn == contains(overseaVideoUposRegex)

    fun String.isNeedReplaceVideoUpos() =
        if (contains(".mcdn.bilivideo") || contains(ipPCdnRegex)) {
            // IP:Port type PCDN currently only exists in Live and Thai Video.
            // Cannot simply replace IP:Port or 'mcdn.bilivideo' like PCDN's host
            false
        } else {
            // only 'szbdyd.com' like PCDN can be replace
            (forceUpos && startsWith("http")) || (enablePcdnBlock && contains("szbdyd.com")) || isOverseaUpos()
        }

    fun String.replaceUpos(
        upos: String = videoUposBase, needReplace: Boolean = true
    ): String {
        fun String.replaceUposBw(): String = replace(urlBwRegex, "bw=1280000")

        return if (needReplace) {
            val uri = Uri.parse(this)
            val newUpos = uri.getQueryParameter("xy_usource") ?: upos
            uri.replaceUpos(newUpos).toString().replaceUposBw()
        } else replaceUposBw()
    }

    fun Uri.replaceUpos(upos: String): Uri = buildUpon().authority(upos).build()

    private fun hookTf(mClassLoader: ClassLoader) {
        // 实验同样需要这个 TF 头：它让服务端只回镜像类型的 playurl，正是实验要换的那批地址。
        if (!(enablePcdnBlock || forceUpos || overseasAccelEnabled)) return
        // fake grpc TF header then only reply with mirror type playurl
        "com.bilibili.lib.moss.utils.RuntimeHelper".from(mClassLoader)
            ?.hookAfterMethod("tf") { param ->
                val result = param.result
                if (result.callMethodOrNullAs<Int>("getNumber") != 0) return@hookAfterMethod
                result.javaClass.callStaticMethodOrNull("forNumber", 1)?.let {
                    param.result = it
                }
            }
    }

    private fun string(resId: Int) = XposedInit.moduleRes.getString(resId)
}
