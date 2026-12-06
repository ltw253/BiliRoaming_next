package me.iacn.biliroaming.hook

import android.os.Bundle
import android.view.MotionEvent
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import me.iacn.biliroaming.utils.from

class LiveRoomHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {

        if (sPrefs.getBoolean("hide_live_watermark", false)) {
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
        if (!sPrefs.getBoolean("revert_live_room_feed", false)) {
            return
        }

        instance.liveKvConfigHelperClass?.hookAfterMethod(
            "getLocalValue",
            String::class.java
        ) { param ->
            if (param.args[0] == "live_new_room_setting") {
                if (param.result != null) {
                    val obj = (param.result as String).toJSONObject()
                    if (obj.get("all_new_room_enable") == "2") {
                        obj.put("all_new_room_enable", "0")
                        param.result = obj.toString()
                    }
                }
            }
        }
        instance.liveRoomActivityClass?.hookBeforeMethod(
            "onCreate",
            Bundle::class.java
        ) { param ->
            val intent = (param.thisObject as android.app.Activity).intent
            if (intent.getStringExtra("is_room_feed") == "1") {
                intent.putExtra("is_room_feed", "0")
                Log.toast("已强制直播间使用旧版样式")
            }
        }
    }

    /** 隐藏直播间左上角的「bilibili直播 / 房间号」水印层。 */
    private fun hideLiveWatermark() {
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
            val resources = activity?.resources ?: view.resources
            val name = runCatching { resources.getResourceEntryName(resId) }.getOrNull() ?: return@hookAfterMethod
            if (name.contains("watermark", true) || name.contains("water_mark", true)) {
                view.visibility = android.view.View.GONE
            }
        }
    }

    private fun hideWatermarkViews(activity: android.app.Activity) {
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
