package me.iacn.biliroaming.hook

import android.app.AlertDialog
import android.view.View
import me.iacn.biliroaming.utils.*

/** 仅拦截「我的」页手动切换。系统深色变化与主题商店的设置仍由宿主处理。 */
class NightSwitchHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("switch_dark_dialog", false)) return
        val theme = "com.bilibili.lib.ui.util.MultipleThemeUtils".findClassOrNull(mClassLoader)
            ?: return
        CurrentActivity.install()
        val confirm: Hooker = confirm@{ param ->
            val activity = CurrentActivity.activity ?: return@confirm
            if (theme.callStaticMethodOrNull("isNightFollowSystem", activity) != true) return@confirm
            AlertDialog.Builder(activity)
                .setTitle("切换深色模式？")
                .setMessage("手动切换后，哔哩哔哩将不再跟随系统的深色模式。")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("切换") { _, _ ->
                    if (CurrentActivity.activity === activity) {
                        runCatching { param.invokeOriginalMethod() }.onFailure { Log.e(it) }
                    }
                }
                .show()
            param.result = null
        }
        val mine = "tv.danmaku.bili.ui.main2"
        "$mine.mineV2.k\$e".findClassOrNull(mClassLoader)?.declaredMethods
            ?.firstOrNull { it.name == "a" && it.parameterTypes.singleOrNull()?.name == "w81" &&
                it.returnType == Void.TYPE }?.hookBeforeMethod(confirm)
        "$mine.mine.HomeUserCenterFragment".findClassOrNull(mClassLoader)
            ?.hookBeforeMethod("onClick", View::class.java) { param ->
                val view = param.args[0] as? View ?: return@hookBeforeMethod
                if (view.id == 0x7f092e38) confirm(param) // 9230300 mine_day_night_setting
            }
    }
}
