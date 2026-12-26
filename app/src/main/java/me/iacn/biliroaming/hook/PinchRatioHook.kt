package me.iacn.biliroaming.hook

import android.view.ScaleGestureDetector
import de.robv.android.xposed.XposedHelpers
import me.iacn.biliroaming.utils.*
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** 粉版 9230300。使用播放器已经识别的缩放手势，保留锁屏和手势禁用判断。 */
class PinchRatioHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("scale_to_switch_ratio", false)) return
        runCatching { theseus2() }.onFailure { Log.e(it) }
        runCatching { legacy() }.onFailure { Log.e(it) }
    }

    // 每帧给出的是相对上一帧的倍率。累计超过阈值后每次手势只切换一次。
    private class Pinch(val applyRatio: (Boolean) -> Unit) {
        private var scale = 1f
        private var done = false
        fun update(delta: Float) {
            if (done || !delta.isFinite() || delta <= 0f) return
            scale *= delta
            if (scale in (1f / 1.12f)..1.12f) return
            done = true
            applyRatio(scale > 1f)
        }
    }

    private val key = "biliroaming.pinchRatio"
    private fun attach(owner: Any, state: Pinch?) {
        if (state == null) XposedHelpers.removeAdditionalInstanceField(owner, key)
        else XposedHelpers.setAdditionalInstanceField(owner, key, state)
    }
    // 设置接口不可用时，当前事件和后续事件都交还原生缩放。
    private fun consume(owner: Any, delta: Float): Boolean {
        val pinch = XposedHelpers.getAdditionalInstanceField(owner, key) as? Pinch ?: return false
        return try {
            pinch.update(delta)
            true
        } catch (e: Throwable) {
            attach(owner, null)
            Log.e(e)
            false
        }
    }

    private fun theseus2() {
        val root = "com.bilibili.ship.theseus2.united.player"
        val gesture = mClassLoader.loadClass("$root.gesture.TheseusPlayerGestureService")
        val settings = mClassLoader.loadClass("$root.settings.AspectRatioSettingsService")
        val mode = mClassLoader.loadClass("$root.settings.AspectRatioMode")
        val fill = mode.getField("CenterCrop").get(null)
        val fit = mode.getField("AdjustContent").get(null)
        val change = settings.getDeclaredMethod("b", mode, Boolean::class.javaPrimitiveType)
        val current = mClassLoader.loadClass("com.bilibili.ship.theseus2.keel.player.e")
            .getDeclaredMethod("a", gesture.getDeclaredField("b").type)
        val update = gesture.getDeclaredMethod("G", Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        // 两个服务共享当前播放器。不能把另一个视频的设置服务用于当前手势。
        val services = WeakHashMap<Any, WeakReference<Any>>()
        settings.hookAfterAllConstructors { param ->
            val player = param.thisObject.getObjectFieldOrNull("b") ?: return@hookAfterAllConstructors
            synchronized(services) { services[player] = WeakReference(param.thisObject) }
        }
        gesture.hookAfterMethod("g") { param ->
            val owner = param.thisObject
            if (param.result != true) return@hookAfterMethod
            attach(owner, null)
            if ((owner.getObjectFieldOrNull("E0") as? Enum<*>)?.name != "Default") return@hookAfterMethod
            val player = owner.getObjectFieldOrNull("b") ?: return@hookAfterMethod
            val video = owner.getObjectFieldOrNull("U") ?: return@hookAfterMethod
            val service = synchronized(services) { services[player]?.get() } ?: return@hookAfterMethod
            if (service.getObjectFieldOrNull("b") !== player) return@hookAfterMethod
            attach(owner, Pinch apply@{ crop ->
                // 与原生 G 一致，手势中途切换视频时不能修改下一条视频。
                if (current.invoke(null, player) !== video) return@apply
                change.invoke(service, if (crop) fill else fit, true)
                Log.d("PinchRatio: theseus2 fill=$crop")
            })
        }
        update.hookBeforeMethod { param ->
            if (consume(param.thisObject, param.args[0] as Float)) param.result = null
        }
        for (end in listOf("u", "k")) gesture.hookBeforeMethod(end) { attach(it.thisObject, null) }
    }

    private fun legacy() {
        val service = mClassLoader.loadClass("com.bilibili.playerbizcommon.gesture.GestureService")
        val listener = mClassLoader.loadClass("${service.name}\$m")
        val parent = listener.declaredFields.single { it.type == service }.apply { isAccessible = true }
        val mode = mClassLoader.loadClass("tv.danmaku.videoplayer.core.videoview.AspectRatio")
        val fill = mode.getField("RATIO_CENTER_CROP").get(null)
        val fit = mode.getField("RATIO_ADJUST_CONTENT").get(null)
        val change = mClassLoader.loadClass("tv.danmaku.biliplayerv2.service.IRenderContainerService")
            .getMethod("setAspectRatio", mode)
        val detector = ScaleGestureDetector::class.java
        listener.hookAfterMethod("onScaleBegin", detector) { param ->
            val owner = param.thisObject
            attach(owner, null)
            if (param.result != true || owner.getBooleanFieldOrNull("c") != true) return@hookAfterMethod
            val render = parent.get(owner)?.getObjectFieldOrNull("b")
                ?.callMethodOrNull("getRenderContainerService") ?: return@hookAfterMethod
            attach(owner, Pinch apply@{ crop ->
                if (owner.getBooleanFieldOrNull("c") != true) return@apply
                change.invoke(render, if (crop) fill else fit)
                Log.d("PinchRatio: legacy fill=$crop")
            })
        }
        listener.hookBeforeMethod("onScale", detector) { param ->
            val delta = (param.args[0] as ScaleGestureDetector).scaleFactor
            if (consume(param.thisObject, delta)) param.result = true
        }
        listener.hookAfterMethod("onScaleEnd", detector) { attach(it.thisObject, null) }
    }
}
