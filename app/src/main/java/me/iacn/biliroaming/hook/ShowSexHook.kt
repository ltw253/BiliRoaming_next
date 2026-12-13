package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** IP 属地旁显示性别：KReplyInfo.getReplyControl -> KReplyControl.getLocation 追加性别。 */
class ShowSexHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("show_sex", false)) return
        val sexHolder = ThreadLocal<String?>()
        "com.bapis.bilibili.main.community.reply.v1.KReplyInfo".from(mClassLoader)
            ?.hookBeforeMethod("getReplyControl") { param ->
                val sex = runCatching {
                    param.thisObject.callMethod("getMember")?.callMethodAs<String>("getSex")
                }.getOrNull().orEmpty()
                sexHolder.set(sex)
            }
        "com.bapis.bilibili.main.community.reply.v1.KReplyControl".from(mClassLoader)
            ?.hookAfterMethod("getLocation") { param ->
                val sex = sexHolder.get()
                sexHolder.remove()
                if (sex.isNullOrEmpty()) return@hookAfterMethod
                val label = when (sex) {
                    "男" -> "男"
                    "女" -> "女"
                    else -> return@hookAfterMethod
                }
                val location = param.result as? String
                if (!location.isNullOrEmpty()) {
                    param.result = "$location $label"
                }
            }
        Log.d("ShowSexHook: installed")
    }
}
