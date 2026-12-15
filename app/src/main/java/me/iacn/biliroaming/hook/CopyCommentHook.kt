package me.iacn.biliroaming.hook

import android.content.ClipboardManager
import android.content.Context
import me.iacn.biliroaming.BiliBiliPackage
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Modifier


class CopyCommentHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private companion object {
        /** 同一菜单项的重复 dispatch 去重窗口（毫秒） */
        private const val DISPATCH_DEDUPE_MS = 500L

        /** 相同内容重复弹窗去重窗口（毫秒） */
        private const val DIALOG_DEDUPE_MS = 800L
    }

    private var lastDialogText: String? = null
    private var lastDialogAt = 0L

    override fun startHook() {
        if (!sPrefs.getBoolean("copy_comment", false)) return
        // 对话框需要窗口 token，Application Context 会抛 BadTokenException
        CurrentActivity.install()
        // 主路径扫描很轻量，同步安装避免冷启动后首次点菜单漏 hook；
        // 只有找不到时才回退到全类枚举（耗时，放后台 daemon 线程）。
        hookNewMenuDispatch()
    }

    /**
     * 新版（9.8.0+）: 评论更多菜单改为 Compose 实现，
     * 菜单项点击通过 CommentContainerImpl$attachRepository$xx$2$1
     * 的静态分发方法 (Intent, CommentItem.MenuItem, MutableStateFlow) 转发。
     * 该方法执行完同步的复制逻辑后才返回，因此 after 钩子里读剪贴板即可拿到复制内容。
     */
    private fun hookNewMenuDispatch() {
        val menuItemClass =
            "com.bilibili.app.comment3.data.model.CommentItem\$MenuItem".findClassOrNull(mClassLoader)
                ?: return
        val stateFlowName = "kotlinx.coroutines.flow.MutableStateFlow"
        val primary = runCatchingOrNull {
            "com.bilibili.app.comment3.ui.CommentContainerImpl".findClassOrNull(mClassLoader)
                ?.declaredClasses
                .orEmpty()
                .flatMap { it.declaredMethods.toList() }
                .filter { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterTypes.size == 3 &&
                            m.parameterTypes[1] == menuItemClass &&
                            m.parameterTypes[2].name == stateFlowName
                }
        }
        if (!primary.isNullOrEmpty()) {
            installDispatchHooks(primary)
            return
        }
        Log.d("new comment menu dispatch: primary scan failed, fallback to allClassesList")
        Thread({
            val start = System.currentTimeMillis()
            val fallback = runCatchingOrNull {
                mClassLoader
                    .allClassesList(BiliBiliPackage::findRealClassloader)
                    .asSequence()
                    .filter {
                        it.startsWith("com.bilibili.app.comment3.ui.CommentContainerImpl\$attachRepository\$")
                    }
                    .mapNotNull { it.findClassOrNull(mClassLoader) }
                    .flatMap { c ->
                        c.declaredMethods.asSequence().filter { m ->
                            Modifier.isStatic(m.modifiers) && m.parameterTypes.size == 3 &&
                                    m.parameterTypes[1] == menuItemClass &&
                                    m.parameterTypes[2].name == stateFlowName
                        }
                    }
                    .toList()
            }.orEmpty()
            installDispatchHooks(fallback)
            Log.d(
                "new comment menu dispatch hook took ${System.currentTimeMillis() - start}ms " +
                        "candidates=${fallback.size}"
            )
        }, "BiliRoaming-CopyComment").apply { isDaemon = true }.start()
    }

    private fun installDispatchHooks(candidates: List<java.lang.reflect.Method>) {
        // 同一逻辑链上可能同时存在"桥接方法"与真正的实现：例如 b(...) 只是转调
        // invokeSuspend$lambda$1_0(...)，两者签名都符合筛选条件。若全部 hook，
        // 一次点击会触发两次 after-hook、弹两次对话框。
        // 策略：优先只 hook 名字含 lambda 的实现方法（两条调用路径最终都会落到它）；
        // 若没有实现方法，则全部 hook，并由下面的时间去重兜底。
        val lambdaMethods = candidates.filter { it.name.contains("lambda", ignoreCase = true) }
        val toHook = if (lambdaMethods.isNotEmpty()) lambdaMethods else candidates
        Log.d(
            "CopyCommentHook: dispatch 候选 ${candidates.size} 个，hook ${toHook.size} 个：" +
                    toHook.joinToString { m -> "${m.declaringClass.simpleName}#${m.name}" }
        )
        var lastDispatchAt = 0L
        var lastMenuText: String? = null
        toHook.forEach { method ->
            method.hookAfterMethod { param ->
                val menu = param.args.getOrNull(1) ?: return@hookAfterMethod
                val menuText = menu.toString()
                if (!menuText.contains("COPY", ignoreCase = true)) return@hookAfterMethod
                val now = System.currentTimeMillis()
                if (menuText == lastMenuText && now - lastDispatchAt < DISPATCH_DEDUPE_MS) {
                    Log.d("CopyCommentHook: 忽略重复 dispatch（间隔 ${now - lastDispatchAt}ms）")
                    return@hookAfterMethod
                }
                lastDispatchAt = now
                lastMenuText = menuText
                Log.d("CopyCommentHook: menu dispatch ${method.declaringClass?.name}#${method.name}")
                showCopyDialog()
            }
        }
        if (candidates.isEmpty()) {
            Log.d("new comment menu dispatch not found, skipping")
        }
    }

    private fun showCopyDialog() {
        val clipboard =
            currentContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return
        val txt = readClipboardText(clipboard)
        if (txt.isNullOrBlank()) {
            Log.d("CopyCommentHook: 剪贴板为空，跳过对话框")
            return
        }
        val now = System.currentTimeMillis()
        if (txt == lastDialogText && now - lastDialogAt < DIALOG_DEDUPE_MS) {
            Log.d("CopyCommentHook: 忽略重复弹窗")
            return
        }
        lastDialogText = txt
        lastDialogAt = now
        // Application Context 没有窗口 token，show() 会抛 WindowManager.BadTokenException，
        // 因此使用最近 resumed 的 Activity。
        val dialogContext = CurrentActivity.activity ?: run {
            Log.d("CopyCommentHook: 没有可用的 Activity 上下文，跳过对话框")
            return
        }
        showFreeCopyDialog(dialogContext, txt)
    }

    private fun readClipboardText(clipboard: ClipboardManager): String? {
        val clip = runCatchingOrNull { clipboard.primaryClip } ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0) ?: return null
        val text = runCatchingOrNull { item.text?.toString() }
            ?.takeIf { it.isNotBlank() }
            ?: runCatchingOrNull { item.coerceToText(currentContext)?.toString() }
        return text?.takeIf { it.isNotBlank() }
    }
}
