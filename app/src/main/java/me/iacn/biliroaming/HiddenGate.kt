package me.iacn.biliroaming

import android.content.SharedPreferences
import android.preference.PreferenceGroup
import android.preference.PreferenceScreen

/** 隐藏实验设置项；仅全新安装默认隐藏，解锁后持久化，只影响设置界面显示。 */
object HiddenGate {
    private const val KEY_UNLOCKED = "gate_unlocked"
    private const val KEY_SEEDED = "gate_seeded"
    private val hiddenKeys = setOf("trial_unified_mode", "trial_legacy_cache")

    /** 仅首次启动调用：已有配置视为升级用户并默认解锁，空配置视为全新安装。 */
    fun seed(prefs: SharedPreferences) {
        if (prefs.contains(KEY_SEEDED)) return
        prefs.edit()
            .putBoolean(KEY_UNLOCKED, prefs.all.isNotEmpty())
            .putBoolean(KEY_SEEDED, true)
            .apply()
    }

    fun isUnlocked(prefs: SharedPreferences) = prefs.getBoolean(KEY_UNLOCKED, false)

    fun unlock(prefs: SharedPreferences) {
        prefs.edit()
            .putBoolean(KEY_UNLOCKED, true)
            .putBoolean(KEY_SEEDED, true)
            .apply()
    }

    /** 未解锁时移除隐藏项，列表、分组与搜索索引都基于该树。 */
    fun apply(screen: PreferenceScreen, prefs: SharedPreferences) {
        if (isUnlocked(prefs)) return
        fun walk(group: PreferenceGroup) {
            for (i in group.preferenceCount - 1 downTo 0) {
                val preference = group.getPreference(i) ?: continue
                if (preference is PreferenceGroup) walk(preference)
                if (preference.key.orEmpty() in hiddenKeys) group.removePreference(preference)
            }
        }
        walk(screen)
    }
}
