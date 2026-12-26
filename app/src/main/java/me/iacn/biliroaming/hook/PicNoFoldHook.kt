package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 兼容 Kotlin 和 Java 两套评论数据模型。 */
class PicNoFoldHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("pic_no_fold", false)) return
        for (model in listOf("KReplyControl", "ReplyControl")) {
            val cls = "com.bapis.bilibili.main.community.reply.v1.$model".findClassOrNull(mClassLoader) ?: continue
            cls.declaredMethods.singleOrNull {
                it.name == "getFoldPictures" && it.parameterTypes.isEmpty() &&
                    it.returnType == Boolean::class.javaPrimitiveType
            }?.hookAfterMethod { it.result = false }
        }
    }
}
