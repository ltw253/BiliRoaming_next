package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.OverseasAccel
import me.iacn.biliroaming.utils.UposReplaceHelper.enableLivePcdnBlock
import me.iacn.biliroaming.utils.UposReplaceHelper.enablePcdnBlock
import me.iacn.biliroaming.utils.UposReplaceHelper.enableUposReplace
import me.iacn.biliroaming.utils.UposReplaceHelper.forceUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.gotchaRegex
import me.iacn.biliroaming.utils.UposReplaceHelper.initVideoUposList
import me.iacn.biliroaming.utils.UposReplaceHelper.isNeedReplaceVideoUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.isOverseaUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.isPCdnUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.liveUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.overseasAccelEnabled
import me.iacn.biliroaming.utils.UposReplaceHelper.overseasAccelLiveEnabled
import me.iacn.biliroaming.utils.UposReplaceHelper.replaceUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.videoUposBackups
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.getObjectFieldOrNull
import me.iacn.biliroaming.utils.getObjectFieldOrNullAs
import me.iacn.biliroaming.utils.hookBeforeConstructor
import me.iacn.biliroaming.utils.hookBeforeMethod
import me.iacn.biliroaming.utils.setObjectField


/**
 * 播放地址（UPOS / PCDN）改写。
 *
 * 这里有两条互斥的路径：
 *
 * - **常规路径**（`force_upos` / `block_pcdn` / `block_pcdn_live`）：把地址换成
 *   `upos_host` 里选定的那一个固定节点，备用地址固定两条。
 * - **实验路径**（`overseas_accel`，见 [OverseasAccel]）：换成实测最快的节点，
 *   备用地址按速度补齐成一条节点链，并顺带屏蔽 P2P 中继。
 *
 * 两者改的是同一个字段（Builder 的 url、`setBackupUrls` 的列表），同时生效时后写的那份
 * 会覆盖先写的，行为不可预期；因此 [me.iacn.biliroaming.utils.UposReplaceHelper] 在实验
 * 开启时会把常规路径的三个开关在运行时强制关掉，设置界面也会在打开实验时把它们写回关闭。
 */
class UposReplaceHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (!enableUposReplace ||
            !(forceUpos || enablePcdnBlock || enableLivePcdnBlock || overseasAccelEnabled)
        ) return
        Log.d("startHook: UposReplaceHook")
        "tv.danmaku.ijk.media.player.IjkMediaAsset\$MediaAssertSegment\$Builder".from(mClassLoader)
            ?.run {
                hookBeforeConstructor(String::class.java, Int::class.javaPrimitiveType) { param ->
                    val baseUrl = param.args[0] as String
                    if (overseasAccelEnabled) {
                        // 实验：视频一律换成最快节点；直播看「同时优化直播」是否打开。
                        OverseasAccel.rewriteSegment(baseUrl, overseasAccelLiveEnabled)?.let {
                            param.args[0] = it
                        }
                    } else if (baseUrl.contains("live-bvc")) {
                        if (enableLivePcdnBlock && !baseUrl.contains(gotchaRegex)) {
                            param.args[0] = baseUrl.replaceUpos(liveUpos)
                        }
                    } else if (baseUrl.isNeedReplaceVideoUpos()) {
                        param.args[0] = baseUrl.replaceUpos()
                    }
                }

                if (!(enablePcdnBlock || forceUpos || overseasAccelEnabled)) return@run
                hookBeforeMethod("setBackupUrls", MutableCollection::class.java) { param ->
                    val mediaAssertSegment = param.thisObject.getObjectFieldOrNull("target")
                    val baseUrl =
                        mediaAssertSegment?.getObjectFieldOrNullAs<String>("url").orEmpty()
                    if (baseUrl.isEmpty()) return@hookBeforeMethod
                    if (overseasAccelEnabled) {
                        // 直播流没有备用地址列表；视频按实测速度补齐节点链，交给播放器回退。
                        if (baseUrl.contains("live-bvc")) return@hookBeforeMethod
                        val chain = OverseasAccel.buildBackupChain(baseUrl)
                        // 客户端自己给的原设备份仍然留在链尾：万一节点池整体不可用，
                        // 还能退回原来的地址，不至于直接播不了（对应脚本里的 allowedOriginals）。
                        val originals = (param.args[0] as? Collection<*>)
                            ?.mapNotNull { it as? String }
                            .orEmpty()
                            .filter { !it.isPCdnUpos() && it != baseUrl && it !in chain }
                        val merged = (chain + originals).take(4)
                        if (merged.isNotEmpty()) param.args[0] = merged
                        return@hookBeforeMethod
                    }
                    val backupUrls = if (param.args[0] == null) {
                        if (baseUrl.contains("live-bvc")) return@hookBeforeMethod else {
                            emptyList<String>()
                        }
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        (param.args[0] as List<String>).filter { !it.isPCdnUpos() }
                            .takeIf { backupUrls ->
                                backupUrls.isEmpty() || !backupUrls.any { it.contains("live-bvc") }
                            } ?: return@hookBeforeMethod
                    }
                    reconstructBackupUposList(
                        baseUrl, backupUrls, mediaAssertSegment
                    ).takeIf { it.isNotEmpty() }?.let {
                        param.args[0] = it
                    }
                }
            }
    }

    override fun lateInitHook() {
        initVideoUposList(mClassLoader)
    }

    private fun reconstructBackupUposList(
        baseUrl: String, backupUrls: List<String>, mediaAssertSegment: Any?
    ): List<String> {
        val rawUrl = backupUrls.firstOrNull() ?: baseUrl
        return if (baseUrl.isPCdnUpos()) {
            if (backupUrls.isNotEmpty()) {
                mediaAssertSegment?.setObjectField("url", rawUrl.replaceUpos())
                listOf(rawUrl.replaceUpos(videoUposBackups[0], rawUrl.isOverseaUpos()), baseUrl)
            } else emptyList()
        } else {
            if (enablePcdnBlock || forceUpos || backupUrls.isEmpty() || rawUrl.isOverseaUpos()) {
                listOf(
                    rawUrl.replaceUpos(videoUposBackups[0]), rawUrl.replaceUpos(videoUposBackups[1])
                )
            } else emptyList()
        }
    }
}
