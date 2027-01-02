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
import java.util.concurrent.atomic.AtomicBoolean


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

        // 9.23.0 宿主在 BiliApp.attachBaseContext 里（Application.onCreate 与 callApplicationOnCreate
        // 之前）就启动 Gripper 预加载：SetupPreLoad 会在 IO 线程读取首页 Tab 磁盘缓存
        // （home_tab_v2.data，经 JSON.parseObject(String, Class) 解析）。若仍等到
        // callApplicationOnCreate 才装 hook，预加载等早期解析会先于 hook 执行，净化被跳过，
        // 未过滤的结果还会被写回缓存。Application.attachBaseContext 执行完 super 后宿主
        // Application 已经可以作为 Context 使用，此时立即完成主进程初始化；
        // callApplicationOnCreate 保留为兜底。
        if (lpparam.packageName == "tv.danmaku.bili" && !lpparam.processName.contains(":")) runCatching {
            Application::class.java.hookAfterMethod("attachBaseContext", Context::class.java) { param ->
                if (getVersionCode(lpparam.packageName) != 9230300) return@hookAfterMethod
                val app = param.thisObject as? Application ?: return@hookAfterMethod
                if (app.packageName != lpparam.packageName) return@hookAfterMethod
                rememberHostContext(app)
                initMainProcessOnce(lpparam, app)
            }
        }

        Instrumentation::class.java.hookBeforeMethod(
            "callApplicationOnCreate",
            Application::class.java
        ) { param ->
            // Hook main process and download process
            when {
                !lpparam.processName.contains(":") -> {
                    // 正常情况下主进程已在 attachBaseContext 阶段初始化完成；这里兜底模块加载较晚
                    // 或 attachBaseContext hook 未命中的情况，避免整次启动所有 hook 都不安装。
                    initMainProcessOnce(lpparam, param.args[0] as Context)
                }

                lpparam.processName == "tv.danmaku.bili:ijkservice" -> {
                    if (lpparam.packageName == "tv.danmaku.bili" &&
                        getVersionCode(lpparam.packageName) == 9230300) {
                        runCatching { IjkPressRate.install(lpparam.classLoader, lpparam.processName) }
                            .onFailure { Log.e(it) }
                    }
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
                    if (sPrefs.getBoolean("main_func", false) && sPrefs.getBoolean("trial_legacy_cache", false)) {
                        startHook { TrialVipQualityHook(lpparam.classLoader, downloadProcess = true) }
                    }
                }
            }
        }
        lateInitHook = Activity::class.java.hookBeforeMethod("onResume") {
            startLateHook()
            lateInitHook?.unhook()
        }
    }

    /**
     * 主进程初始化只做一次。早期初始化（attachBaseContext）成功后，callApplicationOnCreate
     * 不再重复；若早期初始化抛异常则保留标记为未完成，让 callApplicationOnCreate 还能兜底重试。
     */
    @Synchronized
    private fun initMainProcessOnce(lpparam: LoadPackageParam, context: Context) {
        if (mainProcessInitialized.get()) return
        try {
            initMainProcess(lpparam, context)
            mainProcessInitialized.set(true)
        } catch (e: Throwable) {
            Log.e(e)
        }
    }

    private fun initMainProcess(lpparam: LoadPackageParam, context: Context) {
        val hooksBeginAt = android.os.SystemClock.elapsedRealtime()
        if (shouldSaveLog) {
            startLog()
        }
        Log.d("BiliBili process launched ...")
        Log.d("BiliRoaming version: ${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) from $modulePath${if (isBuiltIn) "(BuiltIn)" else ""}")
        Log.d("Bilibili version: ${getPackageVersion(lpparam.packageName)} (${if (is64) "64" else "32"}bit)")
        Log.d("SDK: ${Build.VERSION.RELEASE}(${Build.VERSION.SDK_INT}); Phone: ${Build.BRAND} ${Build.MODEL}")
        val freshPreferences = sPrefs.all.isEmpty()
        HiddenGate.seed(sPrefs)
        // PR #26: fresh installs opt in. Do not materialize missing keys on existing installs,
        // where absent keys can still inherit legacy preferences.
        if (freshPreferences) {
            val editor = sPrefs.edit()
            for (key in listOf("purify_video_charge", "purify_video_bgm_bar", "purify_video_mention",
                    "remove_pause_ad", "block_view_page_ads", "block_upper_recommend_ad")) {
                editor.putBoolean(key, false)
            }
            editor.apply()
        }
        // 在主进程读取清晰度、初始化设置界面之前迁移，不依赖主功能是否启用。
        runCatching { SettingsBackup.migrateLiveQuality() }.onFailure { Log.e(it) }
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
        BiliBiliPackage(lpparam.classLoader, context)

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
            if (sPrefs.getBoolean("live_stats", false)) {
                startHook { LiveStatsHook(lpparam.classLoader) }
            }
            if (sPrefs.getBoolean("video_stats", false)) {
                startHook { VideoStatsHook(lpparam.classLoader) }
            }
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
            if (pink && hostVersion == 9230300) startHook { TrialVipQualityHook(lpparam.classLoader) }
            if (videoCodecPreference().isEnabled || liveCodecPreference().isEnabled) {
                startHook { CodecHook(lpparam.classLoader) }
            }
            // startHook(PublishToFollowingHook(lpparam.classLoader))
            startHook { UposReplaceHook(lpparam.classLoader) }
            startHook { SpeedHook(lpparam.classLoader) }
            startHook { MultiWindowHook(lpparam.classLoader) }
            startHook { LiveQualityHook(lpparam.classLoader) }
            startHook { StoryPlayerAdHook(lpparam.classLoader) }
            startHook { LongPressSpeed(lpparam.classLoader) }
            if (pink && hostVersion == 9230300) {
                startHook { HighFpsSpeedHook(lpparam.classLoader) }
                // 播放器可能在 :ijkservice（远程播放服务），也可能在主进程（本地播放服务）。
                // 两处都安装 hook，只有真正承载播放器的进程会触发属性调用并执行原生补丁。
                runCatching { IjkPressRate.install(lpparam.classLoader, lpparam.processName) }
                    .onFailure { Log.e(it) }
            }
            // PR #14：视频页净化（充电按钮/歌曲剧集栏/视频提及），按 9.8 视图结构编写，9.23 实测
            startHookDeferred { VideoPagePurifyHook(lpparam.classLoader) }
        }
        Log.d("HookTime: 全部 hook 安装耗时 = " + (android.os.SystemClock.elapsedRealtime() - hooksBeginAt) + "ms")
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
        // #31: record Java-initiated exits without changing their status or suppressing them.
        runCatching {
            Runtime::class.java.getDeclaredMethod("exit", Integer.TYPE).hookBeforeMethod { param ->
                runCatching {
                    val frames = Throwable().stackTrace.take(28).joinToString("\n")
                    Log.d("JavaExit: status=${param.args[0]}\n$frames")
                    Log.flushPendingLog()
                }
            }
            Log.d("JavaExit: monitoring")
        }.onFailure { Log.d("JavaExit: unavailable") }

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

        /** 主进程初始化只执行一次：attachBaseContext 提前初始化成功后，callApplicationOnCreate 不再重复。 */
        private val mainProcessInitialized = AtomicBoolean(false)


        @JvmStatic
        fun getModuleRes(path: String): Resources {
            return XModuleResources.createInstance(path, null)
        }
    }
}
