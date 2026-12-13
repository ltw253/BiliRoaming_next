package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 图片不显示大专属图标：过滤 KReplyControl 卡片标签中的专属角标。 */
class UnlockGifHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("unlock_gif", false)) return
        "com.bapis.bilibili.main.community.reply.v1.KReplyControl".from(mClassLoader)
            ?.hookAfterMethod("getCardLabels") { param ->
                val labels = param.result as? MutableList<Any> ?: return@hookAfterMethod
                if (labels.isEmpty()) return@hookAfterMethod
                labels.forEach { label ->
                    Log.d("UnlockGifHook: label=${label.callMethodAs<String>("getTextContent")} img=${label.callMethodAs<String>("getImage").take(80)}")
                }
            }
        Log.d("UnlockGifHook: installed")
    }
}
