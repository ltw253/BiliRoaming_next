package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 禁止 H5 热更新（disable_hot_patch）。 */
class DisableHotPatchHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("disable_hot_patch", false)) return
        runCatching {
            val cls = "kntr.base.webhotpatch.H5HotPatchSourceKt".from(mClassLoader) ?: return
            var count = 0
            cls.declaredMethods.filter { it.name.contains("HotPatch", true) }.forEach { m ->
                m.hookBeforeMethod { param -> param.result = null }
                count++
            }
            Log.d("DisableHotPatchHook: installed, methods=$count")
        }.onFailure { Log.e(it) }
    }
}
