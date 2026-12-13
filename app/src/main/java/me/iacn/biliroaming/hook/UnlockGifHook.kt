package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 图片不显示大专属图标：清空评论图片的 pictureBadge。 */
class UnlockGifHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("unlock_gif", false)) return
        val pictureCls = "com.bapis.bilibili.main.community.reply.v1.i0".from(mClassLoader) ?: return
        val badgeCls = "com.bapis.bilibili.main.community.reply.v1.j0".from(mClassLoader) ?: return
        val emptyBadge = runCatching {
            badgeCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrNull()
        pictureCls.hookAfterMethod("getPictureBadge") { param ->
            if (emptyBadge != null) param.result = emptyBadge
        }
        Log.d("UnlockGifHook: installed, emptyBadge=${emptyBadge != null}")
    }
}
