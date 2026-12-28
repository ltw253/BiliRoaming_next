package me.iacn.biliroaming

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.res.Resources
import android.content.res.XModuleResources
import android.os.Build
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.future.future
import me.iacn.biliroaming.hook.*
import me.iacn.biliroaming.hook.KotlinxJsonHook
import me.iacn.biliroaming.utils.*
import java.util.concurrent.CompletableFuture


/**
 * Created by iAcn on 2019/3/24
 * Email i@iacn.me
 */
class XposedInit : IXposedHookLoadPackage, IXposedHookZygoteInit {
    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        modulePath = startupParam.modulePath
        moduleRes = getModuleRes(modulePath)
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        if (BuildConfig.APPLICATION_ID == lpparam.packageName) {
            MainActivity.Companion::class.java.name.replaceMethod(
                lpparam.classLoader,
                "isModuleActive"
            ) { true }
            return
        }
        if (!Constant.BILIBILI_PACKAGE_NAME.containsValue(lpparam.packageName) &&
            "tv.danmaku.bili.MainActivityV2".findClassOrNull(lpparam.classLoader) == null
        ) return
        Instrumentation::class.java.hookBeforeMethod(
            "callApplicationOnCreate",
            Application::class.java
        ) { param ->
            // Hook main process and download process
            when {
                !lpparam.processName.contains(":") -> {
                    val hooksBeginAt = android.os.SystemClock.elapsedRealtime()
                    if (shouldSaveLog) {
                        startLog()
                    }
                    Log.d("BiliBili process launched ...")
                    Log.d("BiliRoaming version: ${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) from $modulePath${if (isBuiltIn) "(BuiltIn)" else ""}")
                    Log.d("Bilibili version: ${getPackageVersion(lpparam.packageName)} (${if (is64) "64" else "32"}bit)")
                    Log.d("SDK: ${Build.VERSION.RELEASE}(${Build.VERSION.SDK_INT}); Phone: ${Build.BRAND} ${Build.MODEL}")
                    // 在主进程读取清晰度、初始化设置界面之前迁移，不依赖主功能是否启用。
                    // 门禁播种必须在任何设置写入之前。
                    HiddenGate.seed(sPrefs)
                    SettingsBackup.migrateLiveQuality()
                    // 「启用隐藏功能」已合并进主开关：模块生效即启用隐藏功能（不再单独显示开关）
                    if (!sPrefs.getBoolean("hidden", false)) {
                        sPrefs.edit().putBoolean("hidden", true).apply()
                    }
                    XposedBridge.log(
                        "BiliRoaming ${BuildConfig.VERSION_NAME} loaded in ${lpparam.processName}, " +
                                "bilibili ${getPackageVersion(lpparam.packageName)}"
                    )
                    Log.toast(
                        "哔哩漫游已激活${
                            if (sPrefs.getBoolean("main_func", false) &&
                                (!sPrefs.getString("hk_server", null).isNullOrEmpty() ||
                                        !sPrefs.getString("th_server", null).isNullOrEmpty() ||
                                        !sPrefs.getString("tw_server", null).isNullOrEmpty() ||
                                        !sPrefs.getString("cn_server", null).isNullOrEmpty())
                            ) ""
                            else "。\n但未启用番剧解锁功能，请检查解析服务器设置。"
                        }\n请勿在B站任何地方宣传漫游。\n漫游插件开源免费，谨防被骗。"
                    )

                    country = MainScope().future(Dispatchers.IO) {
                        when (fetchJson(Constant.zoneUrl)?.optJSONObject("data")?.optInt("country_code", 0)?.or(0)) {
                            86 -> "cn"
                            852, 853 -> "hk"
                            886 -> "tw"
                            else -> "global"
                        }.also { Log.d("当前地区: $it") }
                    }

                    val pink = lpparam.packageName == "tv.danmaku.bili"
                    val hostVersion = getVersionCode(lpparam.packageName)
                    if (pink && hostVersion == 9080300) {
                        startHook { LegacyHomeCompatHook(lpparam.classLoader) }
                    }
                    BiliBiliPackage(lpparam.classLoader, param.args[0] as Context)
                    // 实验功能：会员画质模式 / 缓存使用旧接口。
                    startHook { TrialVipQualityHook(lpparam.classLoader) }
                    
                    // 按用户开关裁剪 hook：关闭的功能不安装，减少启动与运行期开销
                    val mainEnabled = sPrefs.getBoolean("main_func", false)
                    val copyEnabled = sPrefs.getBoolean("comment_copy", false) ||
                            sPrefs.getBoolean("copy_comment", false)
                    if (BuildConfig.DEBUG) {
                        startHook { SSLHook(lpparam.classLoader) }
                    }
                    startHook { KillDelayBootHook(lpparam.classLoader) }
                    startHook { HintHook(lpparam.classLoader) }
                    if (mainEnabled) {
                    if (pink && hostVersion == 9230300) {
                        startHook { HomeExtrasHook(lpparam.classLoader) }
                        startHook { SpaceUidHook(lpparam.classLoader) }
                        startHook { NightSwitchHook(lpparam.classLoader) }
                        startHook { ReleaseAudioFocusHook(lpparam.classLoader) }
                        startHook { MiniPlaybackHook(lpparam.classLoader) }
                        startHook { VideoSnapshotHook(lpparam.classLoader) }
                        startHook { PlayerToolsHook(lpparam.classLoader) }
                        startHook { PinchRatioHook(lpparam.classLoader) }
                        startHook { LosslessAudioHook(lpparam.classLoader) }
                    }
                    startHook { BangumiSeasonHook(lpparam.classLoader) }
                    startHook { BangumiPlayUrlHook(lpparam.classLoader) }
                    startHook { PegasusHook(lpparam.classLoader) }
                    startHook { CustomThemeHook(lpparam.classLoader) }
                    startHook { TeenagersModeHook(lpparam.classLoader) }
                    startHook { JsonHook(lpparam.classLoader) }
                    startHook { GsonHook(lpparam.classLoader) }
                    startHook { KotlinxJsonHook(lpparam.classLoader) }
                    }
                    
                    startHook { SettingHook(lpparam.classLoader) }
                    startHook { DisplaySizeHook(lpparam.classLoader) }
                    startHook { ForceTabletModeHook(lpparam.classLoader) }
                    startHook { ImageFormatHook(lpparam.classLoader) }
                    startHook { NumberFormatHook(lpparam.classLoader) }
                    startHook { BlockFollowButtonHook(lpparam.classLoader) }
                    startHook { DisableColorOsTransitionsHook(lpparam.classLoader) }
                    startHook { ShowSexHook(lpparam.classLoader) }
                    startHook { PicNoFoldHook(lpparam.classLoader) }
                    startHook { WeeklyCollectionHideHook(lpparam.classLoader) }
                    startHook { UnlockGifHook(lpparam.classLoader) }
                    startHook { DisableHotPatchHook(lpparam.classLoader) }
                    startHook { TextFoldHook(lpparam.classLoader) }
                    // 自动点赞、净化分享/小程序分享都是高级设置里的独立开关，不跟主功能开关绑定
                    startHookDeferred { AutoLikeHook(lpparam.classLoader) }
                    startHookDeferred { ShareHook(lpparam.classLoader) }
                    if (sPrefs.getBoolean("number_format", false)) {
                        startHook { LiveOnlineCountHook(lpparam.classLoader) }
                    }
                    
                    if (mainEnabled) {
                    startHook { SplashHook(lpparam.classLoader) }
                    if (pink && hostVersion >= 9230000) startHook { LongPressSaveCoverHook(lpparam.classLoader) }
                    startHook { AdBlockHook(lpparam.classLoader) }
                    startHook { EnvHook(lpparam.classLoader) }
                    startHook { DownloadThreadHook(lpparam.classLoader) }
                    startHookDeferred { MusicNotificationHook(lpparam.classLoader) }
                    startHookDeferred { DrawerHook(lpparam.classLoader) }
                    startHookDeferred { CoverHook(lpparam.classLoader) }
                    startHook { SubtitleHook(lpparam.classLoader) }
                    if (copyEnabled) {
                        startHook { CopyHook(lpparam.classLoader) }
                        startHookDeferred { CopyCommentHook(lpparam.classLoader) }
                    }
                    if (pink && hostVersion >= 9230000) {
                        startHook { CommentMenuFreeCopyHook(lpparam.classLoader) }
                    }
                    startHook { LiveRoomHook(lpparam.classLoader) }
                    startHook { QualityHook(lpparam.classLoader) }
                    startHook { DynamicHook(lpparam.classLoader) }
                    startHook { ProtoBufHook(lpparam.classLoader) }
                    startHook { PlayArcConfHook(lpparam.classLoader) }
                    startHook { TryWatchVipQualityHook(lpparam.classLoader) }
                    startHook { AllowMiniPlayHook(lpparam.classLoader) }
                    startHook { StartActivityHook(lpparam.classLoader) }
                    startHook { FullStoryHook(lpparam.classLoader) }
                    startHook { DialogBlurBackgroundHook(lpparam.classLoader) }
                    startHook { PlayerLongPressHook(lpparam.classLoader) }
                    startHook { BlockUpdateHook(lpparam.classLoader) }
                    startHook { VipSectionHook(lpparam.classLoader) }
                    startHookDeferred { CommentImageHook(lpparam.classLoader) }
                    startHook { WebViewHook(lpparam.classLoader) }
                    startHook { P2pHook(lpparam.classLoader) }
                    startHook { DanmakuHook(lpparam.classLoader) }
                    startHook { BangumiPageAdHook(lpparam.classLoader) }
                    startHook { VideoQualityHook(lpparam.classLoader) }
                    // startHook(PublishToFollowingHook(lpparam.classLoader))
                    startHook { UposReplaceHook(lpparam.classLoader) }
                    startHook { SpeedHook(lpparam.classLoader) }
                    startHook { MultiWindowHook(lpparam.classLoader) }
                    startHook { LiveQualityHook(lpparam.classLoader) }
                    startHook { StoryPlayerAdHook(lpparam.classLoader) }
                    startHook { LongPressSpeed(lpparam.classLoader) }
                    runCatching { IjkPressRate.install(lpparam.classLoader) }.onFailure { Log.e(it) }
                    // PR #14：视频页净化（充电按钮/歌曲剧集栏/视频提及），按 9.8 视图结构编写，9.23 实测
                    startHookDeferred { VideoPagePurifyHook(lpparam.classLoader) }
                    }
                    Log.d("HookTime: 全部 hook 安装耗时 = " + (android.os.SystemClock.elapsedRealtime() - hooksBeginAt) + "ms")
                }

                lpparam.processName == "tv.danmaku.bili:ijkservice" -> {
                    runCatching { IjkPressRate.install(lpparam.classLoader) }
                        .onFailure { Log.e(it) }
                }

                lpparam.processName.endsWith(":web") -> {
                    BiliBiliPackage(lpparam.classLoader, param.args[0] as Context)
                    startHook { DisableHotPatchHook(lpparam.classLoader) }
                    CustomThemeHook(lpparam.classLoader).insertColorForWebProcess()
                    startHook { WebViewHook(lpparam.classLoader) }
                    startHook { ShareHook(lpparam.classLoader) }
                    startHook { DialogBlurBackgroundHook(lpparam.classLoader) }
                    startHook { RewardAdHook(lpparam.classLoader) }
                }

                lpparam.processName.endsWith(":download") -> {
                    BiliBiliPackage(lpparam.classLoader, param.args[0] as Context)
                    startHook { BangumiPlayUrlHook(lpparam.classLoader) }
                    startHook { TrialVipQualityHook(lpparam.classLoader, downloadProcess = true) }
                }
            }
        }
        lateInitHook = Activity::class.java.hookBeforeMethod("onResume") {
            startLateHook()
            lateInitHook?.unhook()
        }
    }

    @Deprecated(
        "Use startHook(hookerCreater: () -> BaseHook) instead",
        ReplaceWith("startHook { hooker }")
    )
    private fun startHook(hooker: BaseHook) {
        startHook { hooker }
    }

private fun startHook(hookerCreater: () -> BaseHook) {
    try {
        val beginAt = android.os.SystemClock.elapsedRealtime()
        val hooker = hookerCreater()
        hookers.add(hooker)
        hooker.startHook()
        val cost = android.os.SystemClock.elapsedRealtime() - beginAt
        if (cost >= 10L) {
            Log.d("HookTime: ${hooker.javaClass.simpleName} = ${cost}ms")
        }
    } catch (e: Throwable) {
            Log.e(e)
            Log.toast("出现错误\n${e.message}\n部分功能可能失效。${e.stackTrace.joinToString("\n")}")
        }
    }

    /** 延迟到首次 Activity.onResume 后再安装（减少启动期安装耗时）。 */
    private fun startHookDeferred(hookerCreater: () -> BaseHook) {
        deferredHookCreators.add(hookerCreater)
    }

    private fun startLateHook() {
        hookers.forEach {
            try {
                it.lateInitHook()
            } catch (e: Throwable) {
                Log.e(e)
                Log.toast("出现错误\n${e.message}\n部分功能可能失效。${e.stackTrace.joinToString("\n")}")
            }
        }

    if (deferredHookCreators.isNotEmpty()) {
        val pending = ArrayList(deferredHookCreators)
        deferredHookCreators.clear()
        pending.forEach { creator -> runCatching { startHook(creator) } }
        Log.d("HookTime: 延迟安装 ${pending.size} 个 hook")
    }
    }

    private fun startLog() = try {
        // 日志直接写入文件，不依赖 logcat 子进程（部分机型/新系统上 logcat exec 会静默失败）
        if (logFile.exists()) {
            if (oldLogFile.exists()) {
                oldLogFile.delete()
            }
            logFile.renameTo(oldLogFile)
        }
        logFile.parentFile?.mkdirs()
        logFile.delete()
        logFile.createNewFile()
        Log.fileLoggingEnabled = true
        Log.startPeriodicFlush()
        if (Build.VERSION.SDK_INT >= 30) {
            kotlin.concurrent.thread(name = "BR-exit", isDaemon = true) {
                runCatching {
                    val manager = currentContext.getSystemService(android.app.ActivityManager::class.java)
                    manager.getHistoricalProcessExitReasons(null, 0, 16)
                        .filter { it.processName == currentContext.packageName ||
                            it.processName == currentContext.packageName + ":ijkservice" }
                        .distinctBy { it.processName }.forEach {
                            val role = if (it.processName.endsWith(":ijkservice")) "player" else "main"
                            Log.d("PreviousExit: $role time=${it.timestamp} reason=${it.reason} status=${it.status} pssKB=${it.pss}")
                        }
                }.onFailure { Log.d("PreviousExit: unavailable") }
            }
        }
        XposedBridge.log("BiliRoaming log file: ${logFile.absolutePath}")
    } catch (e: Throwable) {
        Log.e(e)
        null
    }

    companion object {
        lateinit var modulePath: String
        lateinit var moduleRes: Resources
        lateinit var country: CompletableFuture<String>

        private val hookers = ArrayList<BaseHook>()
        private val deferredHookCreators = ArrayList<() -> BaseHook>()
        private var lateInitHook: XC_MethodHook.Unhook? = null


        @JvmStatic
        fun getModuleRes(path: String): Resources {
            return XModuleResources.createInstance(path, null)
        }
    }
}
