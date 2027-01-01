package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.pm.ActivityInfo
import android.provider.Settings
import android.view.MotionEvent
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import me.iacn.biliroaming.utils.from

class LiveRoomHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (sPrefs.getBoolean("disable_slide_left", false) &&
            packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300) {
            // 9230300 的左滑是 k6f1.i → zdg1.onChanged → U0 主动 openDrawer。
            // 按钮经 ydg1 进入同一个 U0；不要锁 DrawerLayout 或禁用整个播放器的触摸事件。
            runCatching {
                val observer = mClassLoader.loadClass("zdg1")
                val panel = mClassLoader.loadClass("com.bilibili.bililive.room.ui.topic.slide.b")
                observer.getDeclaredConstructor(panel, panel)
                observer.getDeclaredMethod("onChanged", Any::class.java).hookBeforeMethod { param ->
                    if (param.args.firstOrNull() != true) return@hookBeforeMethod
                    // false 仍让原逻辑处理引导条和视图初始化。
                    param.args[0] = false
                    Log.dThrottled("lockLiveDrawer", "LiveRoom: 拦截左滑抽屉")
                }
            }.onFailure { Log.d("LiveRoom: 跳过左滑限制 $it") }
        }
        if (sPrefs.getBoolean("disable_auto_float", false) &&
            packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300) {
            // 只跳过点击直播小窗时顺带写入的 true，保留设置页和权限弹窗的显式操作。
            "ajb1".findClassOrNull(mClassLoader)?.hookBeforeMethod("c", Boolean::class.javaPrimitiveType) {
                if (it.args[0] == true && Throwable().stackTrace.any { frame ->
                        frame.className == "com.bilibili.live.miniplayer.coordinator.a" && frame.methodName == "a"
                    }) it.result = null
            }
        }
        if (sPrefs.getBoolean("live_free_fullscreen_orientation", false) &&
            packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300) {
            hookLiveFullscreenOrientation()
        }
        val liveWatermarkSelected =
            sPrefs.getStringSet("purify_live_popups", emptySet())?.contains("liveWatermark") == true
        if (liveWatermarkSelected || sPrefs.getBoolean("hide_live_watermark", false)) {
            hideLiveWatermark()
            // 直播间水印是 LiveWaterMarkView：构造后强制 GONE，并拦截任何 setVisibility(VISIBLE)
            runCatching {
                val watermarkClass = "bilibili.live.player.support.playerv1.worker.view.LiveWaterMarkView"
                val cls = (watermarkClass from mClassLoader) ?: return@runCatching
                cls.hookAfterAllConstructors { param ->
                    (param.thisObject as? android.view.View)?.visibility = android.view.View.GONE
                }
                cls.declaredMethods.filter { it.name.startsWith("setWaterMark") }.forEach { m ->
                    m.hookAfterMethod { param ->
                        (param.thisObject as? android.view.View)?.visibility = android.view.View.GONE
                    }
                }
                android.view.View::class.java.getDeclaredMethod(
                    "setVisibility", Int::class.javaPrimitiveType
                ).hookBeforeMethod { param ->
                    val view = param.thisObject as? android.view.View ?: return@hookBeforeMethod
                    if (view.javaClass.name == watermarkClass) {
                        param.args[0] = android.view.View.GONE
                    }
                }
            }
        }
        if (sPrefs.getBoolean("forbid_switch_live_room", false)) {
            instance.livePagerRecyclerViewClass?.replaceMethod(
                "onInterceptTouchEvent",
                MotionEvent::class.java
            ) { false }
        }
        if (sPrefs.getBoolean("disable_live_room_double_click", false)) {
            instance.liveRoomPlayerViewClass?.declaredMethods?.find { it.name == "onDoubleTap" }
                ?.hookBeforeMethod { param ->
                    runCatching {
                        val player = param.thisObject.callMethod("getPlayerCommonBridge")
                            ?: return@hookBeforeMethod
                        val method = if (player.callMethodAs("isPlaying"))
                            "pause" else "resume"
                        player.callMethod(method)
                    }.onSuccess { param.result = true }
                }
            val lastTouchUpTimeField =
                instance.liveRoomPlayerViewClass?.findFirstFieldByExactTypeOrNull(Long::class.javaPrimitiveType!!)
            if (lastTouchUpTimeField != null) {
                instance.liveRoomPlayerViewClass?.declaredMethods?.filter { m ->
                    m.isPublic && m.returnType == Void.TYPE && m.parameterTypes.let { it.size == 1 && it[0] == MotionEvent::class.java }
                }?.forEach { m ->
                    m.hookAfterMethod { lastTouchUpTimeField.setLong(it.thisObject, 0L) }
                }
            }
        }
    }

    /**
     * 9.23 直播间（旧版 View 体系）自由切换全屏朝向。
     *
     * 系统开启「锁定横竖屏」时：
     * - `qnc1.b(I)` 把 FULL_USER(13)/USER(2) 交给系统，锁定时被固定；
     * - 陀螺仪回调 `g8c2.a(I)` 在 `h8c2.k`（系统自动旋转开关）为 false 时直接返回。
     *
     * 开启后仅在系统锁定时把 USER/FULL_USER 请求改写为 FULL_SENSOR(10)（跟随传感器、忽略系统锁定），
     * 并放行陀螺仪回调；系统未锁定时保持原有行为。
     */
    private fun hookLiveFullscreenOrientation() {
        runCatching {
            "qnc1".findClassOrNull(mClassLoader)?.hookBeforeMethod("b", Int::class.javaPrimitiveType) { param ->
                val orientation = param.args[0] as? Int ?: return@hookBeforeMethod
                if (!isSystemRotationLocked() ||
                    (orientation != ActivityInfo.SCREEN_ORIENTATION_FULL_USER &&
                        orientation != ActivityInfo.SCREEN_ORIENTATION_USER)) return@hookBeforeMethod
                param.args[0] = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                Log.dThrottled("liveOrientation", "直播间全屏朝向 $orientation -> FULL_SENSOR")
            }
        }.onFailure { Log.e(it) }

        runCatching {
            "g8c2".findClassOrNull(mClassLoader)?.hookBeforeMethod("a", Int::class.javaPrimitiveType) { param ->
                if (!isSystemRotationLocked()) return@hookBeforeMethod
                val model = (param.thisObject as? Any)?.getObjectFieldOrNull("a") ?: return@hookBeforeMethod
                if (model.getBooleanFieldOrNull("k") == false) {
                    model.setBooleanField("k", true)
                    Log.dThrottled("liveOrientation", "放行直播间陀螺仪朝向切换")
                }
            }
        }.onFailure { Log.e(it) }
    }

    private fun isSystemRotationLocked(): Boolean = runCatching {
        Settings.System.getInt(
            currentContext.contentResolver,
            Settings.System.ACCELEROMETER_ROTATION,
            0
        ) == 0
    }.getOrDefault(false)

    /** 隐藏直播间左上角的「bilibili直播 / 房间号」水印层。 */
    private fun hideLiveWatermark() {
        val hostUnit = runCatching {
            mClassLoader.loadClass("kotlin.Unit").getField("INSTANCE").get(null)
        }.getOrDefault(Unit)
        // 9.23：WatermarkServiceImpl 根据直播状态把水印类型切到 Live/Round，阻断该 emit 可保持 Hidden
        runCatching {
            listOf(
                "com.bilibili.live.watermark.service.WatermarkServiceImpl\$1\$a",
                "com.bilibili.live.watermark.service.WatermarkServiceImpl\$2\$a"
            ).forEach { className ->
                val cls = className.from(mClassLoader) ?: return@forEach
                cls.declaredMethods.filter {
                    it.name == "emit" && it.parameterTypes.size == 2 &&
                            it.parameterTypes[1].name == "kotlin.coroutines.Continuation"
                }.forEach { method ->
                    method.hookBeforeMethod { param -> param.result = hostUnit }
                }
            }
        }.onFailure { Log.e(it) }
        // 9.23：水印状态由 Compose WatermarkStore 驱动，阻断状态机更新可保持初始 Hidden 状态
        runCatching {
            val storeCls = "com.bilibili.live.watermark.store.WatermarkStore".from(mClassLoader)
            storeCls?.declaredMethods?.filter {
                it.name == "d" && it.parameterTypes.size == 2 &&
                        it.parameterTypes[1].name == "kotlin.coroutines.Continuation"
            }?.forEach { method ->
                method.hookBeforeMethod { param ->
                    param.result = hostUnit
                }
            }
        }.onFailure { Log.e(it) }
        // 通用兜底：9.23 等版本直播 activity 类名/生命周期与 9.8 不同，直接在 onResume 后延迟扫描
        android.app.Activity::class.java.hookAfterMethod("onResume") { param ->
            val activity = param.thisObject as? android.app.Activity ?: return@hookAfterMethod
            if (!activity.javaClass.name.contains("live", true)) return@hookAfterMethod
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            listOf(600L, 1500L, 3000L, 6000L).forEach { delay ->
                handler.postDelayed({ runCatching { hideWatermarkViews(activity) } }, delay)
            }
        }
        val activityClass = instance.liveRoomActivityClass ?: return
        activityClass.hookAfterMethod("onCreate", android.os.Bundle::class.java) { param ->
            val activity = param.thisObject as? android.app.Activity ?: return@hookAfterMethod
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            listOf(0L, 600L, 1500L, 3000L).forEach { delay ->
                handler.postDelayed({ runCatching { hideWatermarkViews(activity) } }, delay)
            }
        }
        // 水印可能是独立 inflate 出来的布局，直接拦截隐藏
        android.view.LayoutInflater::class.java.getDeclaredMethod(
            "inflate", Int::class.javaPrimitiveType, android.view.ViewGroup::class.java,
            Boolean::class.javaPrimitiveType
        ).hookAfterMethod { param ->
            val resId = param.args[0] as Int
            val view = param.result as? android.view.View ?: return@hookAfterMethod
            val activity = view.context as? android.app.Activity
                ?: (view.context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity
            if (activity == null || !activityClass.isInstance(activity) || view === param.args[1])
                return@hookAfterMethod
            val resources = activity.resources
            val name = runCatching { resources.getResourceEntryName(resId) }.getOrNull() ?: return@hookAfterMethod
            if (name.contains("watermark", true) || name.contains("water_mark", true)) {
                view.visibility = android.view.View.GONE
            }
        }
    }

    private fun hideWatermarkViews(activity: android.app.Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val root = activity.window?.decorView ?: return
        fun walk(view: android.view.View) {
            val name = if (view.id != android.view.View.NO_ID) {
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            } else null
            // B 站直播水印是一个无 id 的 TextView（text=bilibili直播 + 房间号）
            if (view is android.widget.TextView) {
                val content = view.text?.toString().orEmpty()
                if (content.contains("bilibili直播") || content.contains("BILIBILI直播")) {
                    view.visibility = android.view.View.GONE
                    (view.parent as? android.view.ViewGroup)?.let { parent ->
                        for (i in 0 until parent.childCount) {
                            val child = parent.getChildAt(i)
                            val childText = (child as? android.widget.TextView)?.text?.toString().orEmpty()
                            if (childText.matches(Regex("^\\d{4,12}$"))) {
                                child.visibility = android.view.View.GONE
                            }
                        }
                    }
                }
            }
            if (name != null &&
                (name.contains("watermark", true) || name.contains("water_mark", true))
            ) {
                view.visibility = android.view.View.GONE
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
    }
}
