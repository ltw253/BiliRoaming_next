package me.iacn.biliroaming.hook

import android.content.Context
import android.os.Bundle
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class P2pHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    /**
     * 实验「海外卡顿优化」同样要停掉 P2P 客户端：卡顿的主要来源之一就是 mcdn 这类 P2P
     * 中继。这一项只关引擎、不改播放地址，因此和实验不冲突，属于实验的组成部分，
     * 而不是被实验关掉的那几项。
     */
    private val overseasAccel = sPrefs.getBoolean("overseas_accel", false)
    private val blockPcdn = overseasAccel || sPrefs.getBoolean("block_pcdn", false)
    private val blockPcdnLive = sPrefs.getBoolean("block_pcdn_live", false) ||
            (overseasAccel && sPrefs.getBoolean("overseas_accel_live", false))
    override fun startHook() {
        if (!blockPcdn && !blockPcdnLive) return
        Log.d("startHook: P2P")
        "tv.danmaku.ijk.media.player.IjkMediaPlayer\$IjkMediaPlayerServiceConnection".from(
            mClassLoader
        )?.replaceMethod("initP2PClient") {}
        if (blockPcdn) {
            "tv.danmaku.ijk.media.player.P2P".from(mClassLoader)?.run {
                hookBeforeMethod("getInstance", Context::class.java, Bundle::class.java) { param ->
                    param.args[0] = null
                    param.args[1].callMethod("clear")
                }
                hookBeforeConstructor(Context::class.java, Bundle::class.java) { param ->
                    param.args[0] = null
                    param.args[1].callMethod("clear")
                }
            }
        }
        if (blockPcdnLive) {
            instance.liveRtcEnable()?.let {
                instance.liveRtcEnableClass?.replaceMethod(it) { false }
            }
            "com.bilibili.bililive.playercore.p2p.P2PType".from(mClassLoader)?.run {
                hookBeforeMethod("create", Int::class.javaPrimitiveType) { it.args[0] = 0 }
                hookBeforeMethod("createTo", Int::class.javaPrimitiveType) { it.args[0] = 0 }
            }
        }
    }
}
