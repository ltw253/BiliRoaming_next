package me.iacn.biliroaming.hook

import android.view.MotionEvent
import me.iacn.biliroaming.utils.*

/**
 * 禁用播放器长按加速。
 *
 * 9.8.0 起客户端由统一播放器（theseus）接管长按加速：
 * `TripleSpeedService$runOldTripleSpeed$1$listener$1` 实现 `OnLongPressListener`，
 * 在 `runOldTripleSpeed` 里通过 `IGestureService.addOnLongPressListener` 注册。
 * 它的 `onLongPress` 内部做三件事：算出倍速、弹倍速悬浮层、振动一下，然后返回 true 消费事件。
 * 同版本里 `GestureService` 的内部类已被混淆成 `$a` ~ `$t`，`initInnerLongPressListener` 也已移除，
 * 按老类名硬编码的 hook 全部找不到目标，`findClassOrNull` 静默返回 null —— 开关打开也毫无反应。
 *
 * 因此这里改为 hook 住该监听器的 `onLongPress`：不进原方法、直接返回「已消费」，
 * 加速协程与振动都不会发生；`onLongPressEnd` 只是取消协程（job 为 null 时什么都不做），无需处理。
 */
class PlayerLongPressHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    /** 每次手势都重新读设置：开关切换后立即生效，不必等客户端重启。 */
    private val enabled: Boolean
        get() = sPrefs.getBoolean("forbid_player_long_click_accelerate", false)

    /** 吞掉长按：不执行原逻辑，并返回「已消费」，避免后面的监听器继续处理。 */
    private val swallow: Hooker = { param ->
        if (enabled) param.result = true
    }

    override fun startHook() {
        Log.d("startHook: PlayerLongPress, enabled = $enabled")

        // 9.8.0+ 的长按加速监听器
        runCatching { hookTripleSpeedListener() }.onFailure { Log.e(it) }
    }

    /** 9.8.0+：直接拦长按加速监听器本身（类名不混淆，9.8.0 实测存在）。 */
    private fun hookTripleSpeedListener() {
        val clazz = TRIPLE_SPEED_LISTENER.findClassOrNull(mClassLoader) ?: run {
            Log.d("PlayerLongPress: $TRIPLE_SPEED_LISTENER not found")
            return
        }
        clazz.hookBeforeMethod("onLongPress", MotionEvent::class.java, hooker = swallow)
        Log.d("PlayerLongPress: hooked $TRIPLE_SPEED_LISTENER")
    }

    companion object {
        private const val TRIPLE_SPEED_LISTENER =
            "com.bilibili.ship.theseus.united.player.TripleSpeedService\$runOldTripleSpeed\$1\$listener\$1"
    }
}