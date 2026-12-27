package me.iacn.biliroaming.hook

import android.app.Activity
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.iacn.biliroaming.utils.*
import java.util.LinkedList

/** 只处理粉版 9.23.0 的视频小窗，直播和普通详情页有各自的播放队列。 */
class MiniPlaybackHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (packageName != "tv.danmaku.bili" || getVersionCode(packageName) != 9230300 ||
            !sPrefs.getBoolean("main_func", false)) return
        if (sPrefs.getBoolean("disable_auto_next_play", false))
            runCatching { blockRelatedQueue() }.onFailure { Log.e(it) }
        if (sPrefs.getBoolean("mini_follow_full", true))
            runCatching { followQuality() }.onFailure { Log.e(it) }
        if (sPrefs.getBoolean("not_suicide", false))
            runCatching { keepMiniOnExit() }.onFailure { Log.e(it) }
        val danmaku = sPrefs.getBoolean("mini_danmaku", false)
        val subtitle = sPrefs.getBoolean("mini_subtitle", false)
        if (danmaku || subtitle)
            runCatching { shareLayers(danmaku, subtitle) }.onFailure { Log.e(it) }
    }

    // F9 是 9230300 首页完成返回确认后的 doExitMain，不拦截视频页返回、关闭小窗或普通退出。
    private fun keepMiniOnExit() {
        val main = "tv.danmaku.bili.MainActivityV2".findClassOrNull(mClassLoader) ?: return
        val api = "com.bilibili.playerbizcommon.miniplayer.IMiniPlayerWindowManager"
            .findClassOrNull(mClassLoader) ?: return
        val router = "com.bilibili.lib.blrouter.BLRouter".findClassOrNull(mClassLoader) ?: return
        val get = router.declaredMethods.singleOrNull {
            it.name == "get\$default" && it.parameterTypes.contentEquals(arrayOf(
                router, Class::class.java, String::class.java, Int::class.javaPrimitiveType, Any::class.java))
        } ?: return
        val active = api.getMethod("isMiniPlayerActive", Boolean::class.javaPrimitiveType)
        val exit = main.getDeclaredMethod("F9")
        if (exit.returnType != Void.TYPE) return
        exit.hookBeforeMethod { param ->
            val activity = param.thisObject as? Activity ?: return@hookBeforeMethod
            if (activity.isFinishing || activity.isDestroyed) return@hookBeforeMethod
            val playing = runCatching {
                val service = get.invoke(null, router.getStaticObjectField("INSTANCE"), api, null, 2, null)
                    ?: return@runCatching false
                active.invoke(service, false) == true
            }.getOrDefault(false)
            if (playing && activity.moveTaskToBack(true)) {
                param.result = null
                Log.d("MiniPlayback: 保留小窗并将首页移到后台")
            } else Log.d("MiniPlayback: 使用原生退出 active=$playing")
        }
    }

    private fun blockRelatedQueue() {
        // theseus2 的 MiniPlayerAIRelatesLoader 在达到上限后返回 false，调用方会停止补充队列。
        val loader = "com.bilibili.ship.theseus2.miniplayer.d".findClassOrNull(mClassLoader)
        if (loader?.declaredMethods?.any { m ->
                m.name == "b" && m.parameterTypes.map { it.name } ==
                    listOf("e8t2", "sbp1", "kotlin.coroutines.jvm.internal.ContinuationImpl")
            } == true) {
            loader.declaredMethods.firstOrNull { it.name == "a" && it.parameterTypes.isEmpty() &&
                it.returnType == Boolean::class.javaPrimitiveType }?.hookBeforeMethod {
                it.result = false
            }
        }
        // 旧播放器小窗有两套 UgcMiniPlayerAIRelatesLoader。直接返回正常的空队列，
        // 不修改分 P、合集或后台播放共用的 ContinuousPlayReply。
        for (name in listOf("com.bilibili.ship.theseus.miniplayer.ai.a",
            "com.bilibili.app.comm.ugc.miniplayer.common.a")) {
            name.findClassOrNull(mClassLoader)?.declaredMethods?.firstOrNull { m ->
                m.name == "a" && m.returnType == Any::class.java &&
                    m.parameterTypes.map { it.name } == listOf(
                        "tv.danmaku.biliplayerv2.service.Video\$PlayableParams",
                        "int", "kotlin.coroutines.jvm.internal.ContinuationImpl")
            }?.hookBeforeMethod { it.result = LinkedList<Any>() }
        }
    }

    private fun followQuality() {
        // theseus2 在构造 MiniPlayerQualityRequest 时将手动档限制到 720P。
        val session = "com.bilibili.ship.theseus2.miniplayer.MiniPlayerPlaybackSession"
            .findClassOrNull(mClassLoader) ?: return
        val request = session.declaredMethods.firstOrNull { it.name == "r" &&
            it.parameterTypes.isEmpty() && it.returnType.name == "sbp1" } ?: return
        val policy = "com.bapis.bilibili.playershared.KQnPolicy"
        val default = "$policy\$QN_POLICY_DEFAULT".findClassOrNull(mClassLoader)
            ?.getStaticObjectFieldOrNull("INSTANCE") ?: return
        val constructor = request.returnType.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.map { it.name } == listOf("long", policy)
        } ?: return
        constructor.isAccessible = true
        request.hookAfterMethod { param ->
            if (param.hasThrowable() || param.result == null) return@hookAfterMethod
            val qn = qualityPrefValue("full_screen_quality")
            if (qn > 1) {
                param.result = constructor.newInstance(qn.toLong(), default)
                Log.dThrottled("miniQuality", "MiniPlayback: 跟随全屏 qn=$qn")
            }
        }
    }

    private fun shareLayers(danmaku: Boolean, subtitle: Boolean) {
        val card = "tv.danmaku.video.bilicardplayer.player"
        val player = "$card.b".findClassOrNull(mClassLoader) ?: return
        val layer = "tv.danmaku.biliplayerv2.service.interact.biz.InteractLayerService"
            .findClassOrNull(mClassLoader) ?: return
        val scene = "$card.ICardPlayTask\$CardPlayerReportScene".findClassOrNull(mClassLoader)
            ?.getStaticObjectFieldOrNull("MiniScreen") ?: return
        val bind = player.declaredMethods.firstOrNull { it.name == "c" &&
            it.returnType == Void.TYPE && it.parameterTypes.singleOrNull()?.name == "$card.ICardPlayTask"
        } ?: return
        // 同一个卡片播放器会被不同场景复用。只在绑定小窗任务的同步调用内调整图层，
        // 绑定其他场景时移除标记，保留首页卡片原有的字幕和弹幕行为。
        val binding = ThreadLocal<Boolean>()
        val marker = "biliroaming.mini.layer"
        bind.hookMethod(object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra(marker, binding.get())
                val task = param.args[0]
                val mini = task?.callMethodOrNull("getCardPlayerReportScene") === scene
                binding.set(mini)
            if (mini) {
                    task.callMethodOrNull("setChronosEnable", true)
                    task.callMethodOrNull("setDanmakuSwitchShareEnable", danmaku)
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val previous = param.getObjectExtra(marker) as? Boolean
                if (previous == null) binding.remove() else binding.set(previous)
            }
        })
        layer.hookBeforeMethod("setAutomaticViewProgressRequestDisabled", Boolean::class.javaPrimitiveType) {
            val mini = binding.get() ?: return@hookBeforeMethod
            val service = it.thisObject
            if (mini) {
                if (XposedHelpers.getAdditionalInstanceField(service, marker) == null) {
                    val previous = service.getBooleanFieldOrNull("q") ?: false
                    XposedHelpers.setAdditionalInstanceField(service, marker, previous)
                }
                it.args[0] = false
                service.callMethodOrNull("setSubtitleStateShareEnable", subtitle)
                Log.d("MiniPlayback: 小窗弹幕=$danmaku 字幕=$subtitle")
            } else {
                val previous = XposedHelpers.removeAdditionalInstanceField(service, marker) as? Boolean
                if (previous != null) service.callMethodOrNull("setSubtitleStateShareEnable", previous)
            }
        }
        fun isMini(service: Any) = XposedHelpers.getAdditionalInstanceField(service, marker) != null
        if (!subtitle) {
            layer.hookBeforeAllMethods("loadSubtitle") {
                if (isMini(it.thisObject)) it.result = null
            }
        }
        // showDanmaku 的布尔参数不是可见性。仅开启字幕时禁止小窗主动显示弹幕。
        if (!danmaku) {
            layer.hookBeforeMethod("showDanmaku", Boolean::class.javaPrimitiveType) {
                if (isMini(it.thisObject)) it.result = null
            }
        } else {
            layer.hookBeforeMethod("showDanmaku", Boolean::class.javaPrimitiveType) {
                if (it.args[0] == false && isMini(it.thisObject) &&
                    (it.thisObject.callMethodOrNull("getDanmakuState") as? Enum<*>)?.name == "OFF") {
                    it.result = null
                }
            }
        }
    }
}
