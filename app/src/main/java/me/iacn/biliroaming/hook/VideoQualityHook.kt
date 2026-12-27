package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class VideoQualityHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("main_func", false)) return

        fun halfQnRaw() = qualityPrefValue("half_screen_quality")
        fun fullQnRaw() = qualityPrefValue("full_screen_quality")
        // half_screen_quality == 1 是"跟随全屏/默认"的哨兵值，不是真实 qn。
        fun effectiveHalfQn(): Int {
            val (half, full) = playbackQualities()
            return if (half == 1) full else half
        }
        val hasHalf = hasQualityPreference("half_screen_quality")
        val hasFull = hasQualityPreference("full_screen_quality")
        if (!hasHalf && !hasFull) return
        val halfScreenQuality = halfQnRaw()
        val fullScreenQuality = fullQnRaw()
        val effectiveHalfQuality = effectiveHalfQn()
        Log.d(
            "startHook: VideoQuality half=$halfScreenQuality full=$fullScreenQuality " +
                    "effectiveHalf=$effectiveHalfQuality"
        )
        if (hasHalf) {
            instance.playerPreloadHolderClass?.hookBeforeAllMethods(instance.getPreload()) { param ->
                if (effectiveHalfQn() > 0) param.result = null
            }
            instance.playerQualityServices().forEach { (clazz, getDefaultQnThumb) ->
                clazz?.hookBeforeAllMethods(getDefaultQnThumb) { param ->
                    effectiveHalfQn().takeIf { it > 0 }?.let { param.result = it }
                }
            }
        }
        if (hasFull) {
            instance.playerSettingHelperClass?.hookBeforeMethod(instance.getDefaultQn()) { param ->
                fullQnRaw().takeIf { it > 0 }?.let { param.result = it }
            }
        }

        run {
            // 9.8.0+: 播放器画质为“自动”时会调用 setUserQn(0)，这里强制成设定值；
            // 只调整当前会话的读取，不把默认画质写回宿主的持久设置。
            val abrClass = "tv.danmaku.videoplayer.coreV2.ABRManagerKt"
                .findClassOrNull(mClassLoader)
            Log.d("VideoQuality ABRManagerKt=${abrClass != null}")
            abrClass?.hookBeforeMethod("setUserQn", Int::class.java) { param ->
                val desired = fullQnRaw().takeIf { it != 0 } ?: effectiveHalfQn()
                if (param.args[0] == 0) param.args[0] = desired
            }
            val settingCompanion = "tv.danmaku.biliplayerv2.service.setting.IPlayerSettingService\$Companion"
                .findClassOrNull(mClassLoader)
            Log.d("VideoQuality settingCompanion=${settingCompanion != null}")
            settingCompanion?.hookAfterMethod(
                "getBoolean", String::class.java, Boolean::class.javaPrimitiveType
            ) { param ->
                if (!param.hasThrowable() && param.args[0] == "pref_player_mediaSource_quality_auto_switch" &&
                    (fullQnRaw() > 0 || effectiveHalfQn() > 0)) {
                    param.result = false
                }
            }

            // 9.8.0：旧版 AutoSupremumQuality 已从 APK 移除，"默认/自动画质的最高值"
            // 改由 bp.video.default_quality_max_qn(_small) 控制。
            // 这里不持久化改写 B 站设置，只覆盖播放器设置服务的读取结果，
            // 禁用模块后立即恢复原值。
            val overriddenMaxQnKeys = HashSet<String>()
            if (settingCompanion == null) {
                Log.d("VideoQuality: IPlayerSettingService Companion 缺失，跳过 default_quality_max_qn 覆盖")
            } else {
                runCatching {
                    settingCompanion.hookAfterMethod(
                        "getInt", String::class.java, Int::class.javaPrimitiveType
                    ) { param ->
                        val key = param.args[0] as? String ?: return@hookAfterMethod
                        val qn = if (key == "bp.video.default_quality_max_qn") fullQnRaw()
                        else if (key == "bp.video.default_quality_max_qn_small") effectiveHalfQn()
                        else 0
                        if (qn <= 0) return@hookAfterMethod
                        param.result = qn
                        if (overriddenMaxQnKeys.add(key)) {
                            Log.d("VideoQuality: 已覆盖 $key 的读取值 = $qn")
                        }
                    }
                    settingCompanion.hookAfterMethod(
                        "getLong", String::class.java, Long::class.javaPrimitiveType
                    ) { param ->
                        val key = param.args[0] as? String ?: return@hookAfterMethod
                        val qn = if (key == "bp.video.default_quality_max_qn") fullQnRaw()
                        else if (key == "bp.video.default_quality_max_qn_small") effectiveHalfQn()
                        else 0
                        if (qn <= 0) return@hookAfterMethod
                        param.result = qn.toLong()
                        if (overriddenMaxQnKeys.add(key)) {
                            Log.d("VideoQuality: 已覆盖 $key 的读取值 = $qn(long)")
                        }
                    }
                    settingCompanion.hookAfterMethod(
                        "getString", String::class.java, String::class.java
                    ) { param ->
                        val key = param.args[0] as? String ?: return@hookAfterMethod
                        val qn = if (key == "bp.video.default_quality_max_qn") fullQnRaw()
                        else if (key == "bp.video.default_quality_max_qn_small") effectiveHalfQn()
                        else 0
                        if (qn <= 0) return@hookAfterMethod
                        param.result = qn.toString()
                        if (overriddenMaxQnKeys.add(key)) {
                            Log.d("VideoQuality: 已覆盖 $key 的读取值 = $qn(string)")
                        }
                    }
                    Log.d(
                        "VideoQuality: default_quality_max_qn 覆盖已安装" +
                                " (full=$fullScreenQuality half=$effectiveHalfQuality)"
                    )
                }.onFailure { Log.e("VideoQuality: default_quality_max_qn 覆盖安装失败: $it") }
            }
        }

        run {
            instance.autoSupremumQualityClass?.hookBeforeConstructor(
                *Array(6) { Int::class.javaPrimitiveType }
            ) { param ->
                val (half, fullScreenQuality) = playbackQualities()
                val effectiveHalfQuality = if (half == 1) fullScreenQuality else half
                if (effectiveHalfQuality != 0) {
                    param.args[0] = effectiveHalfQuality    // loginHalf

                    param.args[3] = effectiveHalfQuality    // unloginHalf
                    param.args[4] = effectiveHalfQuality    // unloginFull
                    param.args[5] = effectiveHalfQuality    // unloginMobileFull
                }
                if (fullScreenQuality != 0) {
                    param.args[1] = fullScreenQuality       // loginFull
                    param.args[2] = fullScreenQuality       // loginMobileFull
                }
            }
            instance.qualityStrategyProviderClass?.hookBeforeMethod(
                instance.selectQuality(),
                instance.autoSupremumQualityClass,
                Boolean::class.javaPrimitiveType,           // isFullscreen
                Boolean::class.javaPrimitiveType            // isVideoPortrait
            ) { param ->
                // videoQuality = when {
                //     isVideoPortrait && isFullscreen -> loginFull
                //     isVideoPortrait && !isFullscreen -> unloginFull
                //     isFullscreen -> loginHalf
                //     else -> unloginHalf
                // }
                if (fullQnRaw() > 0 || effectiveHalfQn() > 0) param.args[2] = true
            }
        }
    }
}
