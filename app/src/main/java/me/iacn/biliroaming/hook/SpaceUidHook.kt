package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*

/** 只处理个人空间的复制请求，不拦截系统剪贴板或评论复制。 */
class SpaceUidHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("uid_copy_no_prefix", false)) return
        val request = "kntr.base.jsb.api.common.ClipboardReq".findClassOrNull(mClassLoader) ?: return
        CurrentActivity.install()
        // Hilo 写入后会再次读出内容并与请求比较，因此从请求端统一处理。
        request.hookBeforeAllConstructors { param ->
            val index = param.args.indexOfFirst { it is String }
            if (index < 0) return@hookBeforeAllConstructors
            val text = param.args[index] as String
            if (!text.startsWith("UID:") && !text.startsWith("UID：")) return@hookBeforeAllConstructors
            val page = CurrentActivity.activity ?: return@hookBeforeAllConstructors
            if (page.javaClass.name != "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity")
                return@hookBeforeAllConstructors
            val id = page.getObjectFieldOrNull("f1")?.getLongFieldOrNull("b")
                ?: return@hookBeforeAllConstructors
            if (id > 0 && text.substring(4).trim() == id.toString()) {
                param.args[index] = id.toString()
                Log.dThrottled("spaceUid", "SpaceUid: 已去除空间 UID 前缀")
            }
        }
    }
}
