package me.iacn.biliroaming.hook

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.TextView
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Modifier

/**
 * 9.23 评论菜单「自由复制」——按 BiliRoamingX 的原始逻辑实现。
 *
 * 参考包（BiliRoamingX 9.22）在评论菜单点击 lambda `yfv.invoke` 最前面插入了
 * `if (jyY.NNp(this, action)) return null;`：
 *   - 若 `comment_copy_enhance` 开启且 action 名为 COPY：
 *       从 lambda 捕获字段反射取 Context 与 String（评论正文）→ 弹自由复制框 → 短路原生复制
 *   - 其它 Action 原样走原逻辑。
 *
 * 9.23 对应的宿主类已定位为 `defpackage.ynv`：
 *   - 字段：b=Context, c=CommentItem, d=icv, e=view.d, f=Map, g=Integer,
 *           h=List(菜单项), i=String(评论正文), j=Integer, k=Function0
 *   - 方法：invoke(Object) → Function1<CommentItem.MenuItem.Action, Unit>
 * 这与参考包 yfv 的字段布局一一对应（Context + CommentItem + List + String），
 * 所以直接 hook `ynv.invoke`，行为与 BiliRoamingX 相同。
 */
class CommentMenuFreeCopyHook(cl: ClassLoader) : BaseHook(cl) {
    private var lastDialogText: String? = null
    private var lastDialogAt = 0L
    private var loggedMiss = false

    override fun startHook() {
        if (!sPrefs.getBoolean("copy_comment", false) &&
            !sPrefs.getBoolean("comment_copy_enhance", false)
        ) return
        val callbackCls = "ynv".findClassOrNull(mClassLoader)
        if (callbackCls == null) {
            Log.d("CommentMenuFreeCopy: 未找到 ynv 评论菜单回调")
            return
        }
        val invoke = callbackCls.declaredMethods.firstOrNull {
            it.name == "invoke" && it.parameterTypes.size == 1
        }
        if (invoke == null) {
            Log.d("CommentMenuFreeCopy: ynv 未找到 invoke(Object)")
            return
        }
        invoke.hookBeforeMethod { param ->
            val action = param.args.getOrNull(0) as? Enum<*> ?: return@hookBeforeMethod
            if (action.name != "COPY") return@hookBeforeMethod
            if (!sPrefs.getBoolean("copy_comment", false) &&
                !sPrefs.getBoolean("comment_copy_enhance", false)
            ) return@hookBeforeMethod
            val self = param.thisObject ?: return@hookBeforeMethod
            // 与 BiliRoamingX 的 heZ.FWH 一致：取对象类/父类中第一个精确类型字段
            val context = findFieldByType(self, Context::class.java) as? Context
            val text = findFieldByType(self, String::class.java) as? String
            if (context == null || text.isNullOrEmpty()) {
                logMissOnce(self, context != null, text?.length ?: -1)
                return@hookBeforeMethod
            }
            Log.d("CommentMenuFreeCopy: COPY 命中 callback=${self.javaClass.name} len=${text.length} preview=${text.take(40).replace("\n", "\\n")}")
            showFreeCopyDialog(context, text)
            // 短路原生点击逻辑（原生复制不会执行）
            param.result = null
        }
        Log.d("CommentMenuFreeCopy: installed（ynv.invoke，BiliRoamingX 同款逻辑）")
    }

    private fun findFieldByType(obj: Any, type: Class<*>): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (f.type == type) {
                    return runCatching {
                        f.isAccessible = true
                        f.get(obj)
                    }.getOrNull()
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun logMissOnce(callback: Any, hasContext: Boolean, textLen: Int) {
        if (loggedMiss) return
        loggedMiss = true
        val fields = runCatching {
            val list = ArrayList<String>()
            var c: Class<*>? = callback.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers) && !f.isSynthetic) {
                        list.add("${c.simpleName}.${f.name}:${f.type.name}")
                    }
                }
                c = c.superclass
            }
            list.joinToString(", ")
        }.getOrDefault("?")
        Log.d("CommentMenuFreeCopy: COPY 未提取到 Context/String hasContext=$hasContext textLen=$textLen callback=${callback.javaClass.name} fields=[$fields]")
    }

    /** 与 BiliRoamingX jyY.zHq 一致的自由复制对话框。 */
    private fun showFreeCopyDialog(context: Context, text: String) {
        val now = System.currentTimeMillis()
        if (text == lastDialogText && now - lastDialogAt < 1500L) return
        lastDialogText = text
        lastDialogAt = now
        val appDialogTheme = getResId("AppTheme.Dialog.Alert", "style")
        runCatching {
            val dialog = AlertDialog.Builder(context, appDialogTheme).run {
                setTitle("自由复制内容")
                setMessage(text)
                setPositiveButton("分享") { _, _ ->
                    context.startActivity(
                        Intent.createChooser(
                            Intent().apply {
                                action = Intent.ACTION_SEND
                                putExtra(Intent.EXTRA_TEXT, text)
                                type = "text/plain"
                            }, "分享评论内容"
                        )
                    )
                }
                setNeutralButton("复制全部") { _, _ ->
                    val clipboard =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("comment", text))
                }
                setNegativeButton(android.R.string.cancel, null)
                create()
            }
            val metrics = context.resources.displayMetrics
            dialog.window?.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (metrics.heightPixels * 0.8f).toInt()
            )
            dialog.show()
            dialog.findViewById<TextView>(android.R.id.message)?.apply {
                setTextIsSelectable(true)
                movementMethod = android.text.method.LinkMovementMethod.getInstance()
            }
        }.onFailure {
            Log.e("CommentMenuFreeCopy: 弹窗失败 $it")
            Log.toast("自由复制弹窗失败：${it.message}", true)
        }
    }
}
