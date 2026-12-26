package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.findClassOrNull
import me.iacn.biliroaming.utils.getVersionCode
import me.iacn.biliroaming.utils.hookBeforeMethod
import me.iacn.biliroaming.utils.packageName
import me.iacn.biliroaming.utils.sPrefs

/**
 * 使用播放器已有的临时音频焦点模式，允许先前的音源在视频暂停或结束时恢复。
 * 由播放器管理各自的监听器和焦点归还，保留来电等暂时失焦后的恢复逻辑。
 */
class ReleaseAudioFocusHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("release_audio_focus", false) ||
            packageName != "tv.danmaku.bili" || getVersionCode(packageName) != 9230300) return

        // 旧播放器在 tryToGetAudioFocus() 中根据 ff_player_audio_focus_gain 选择 1 或 2。
        "tv.danmaku.biliplayerv2.service.audio.AudioFocusService".findClassOrNull(mClassLoader)
            ?.declaredMethods?.singleOrNull {
                it.name.startsWith("getHitAudioFocusGain\$") && it.parameterTypes.isEmpty() &&
                    it.returnType == Boolean::class.javaPrimitiveType
            }?.hookBeforeMethod { it.result = false }

        // 新版点播直接使用 Playback(1)，不读上述配置。在 tryToGetAudioFocusLocked
        // 选择临时模式 AudioOnly(2)，不改直播卡片共用的 Android 焦点管理器。
        val mode = "kntr.common.player.audiofocus.AudioFocusMode".findClassOrNull(mClassLoader)
            ?: return
        val temporary = mode.enumConstants?.firstOrNull { (it as Enum<*>).name == "AudioOnly" }
            ?: return
        "kntr.common.player.audiofocus.AudioFocusService".findClassOrNull(mClassLoader)
            ?.hookBeforeMethod("g", mode, "kotlin.coroutines.jvm.internal.ContinuationImpl") {
                if ((it.args[0] as? Enum<*>)?.name == "Playback") it.args[0] = temporary
            }
    }
}
