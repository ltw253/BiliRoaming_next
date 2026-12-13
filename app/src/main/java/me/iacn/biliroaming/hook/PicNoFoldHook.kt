package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 禁止折叠图片：KReplyControl.getFoldPictures 强制 false。 */
class PicNoFoldHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("pic_no_fold", false)) return
        "com.bapis.bilibili.main.community.reply.v1.KReplyControl".from(mClassLoader)
            ?.hookAfterMethod("getFoldPictures") { param ->
                param.result = false
            }
        Log.d("PicNoFoldHook: installed")
    }
}
