package me.iacn.biliroaming.hook

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.TextView
import me.iacn.biliroaming.utils.*

/** 9.23 视频评论详情的 Compose 菜单。s0w 只处理复制，正文是 invoke 参数。 */
class CommentMenuFreeCopyHook(cl: ClassLoader) : BaseHook(cl) {
    private fun direct() = sPrefs.getBoolean("comment_copy", false) &&
        sPrefs.getBoolean("comment_copy_enhance", false)

    private fun enabled() = sPrefs.getBoolean("copy_comment", false) || direct()

    override fun startHook() {
        val rich = "kntr.common.comment.card.model.comment.CommentRichTextRendererModel"
            .findClassOrNull(mClassLoader)
        if (rich != null) {
            runCatching { installFoldOptions(rich) }.onFailure { Log.d("CommentCard: fold $it") }
            if (direct()) runCatching {
                CurrentActivity.install()
                installLongPress(rich)
            }.onFailure { Log.d("CommentCard: long press $it") }
        }
        // 时间按钮只增强已有的自由复制弹窗，不替换原生复制。
        if (!enabled()) return
        val callback = "s0w".findClassOrNull(mClassLoader) ?: return
        // 限定评论模块，避免其他版本重用混淆类名时误拦截。
        if (callback.declaredFields.none {
                it.type.name == "kntr.common.comment.page.store.PageStore"
            }) return
        val invoke = callback.declaredMethods.singleOrNull {
            it.name == "invoke" && it.parameterTypes.contentEquals(arrayOf(Any::class.java))
        } ?: return
        val hostUnit = "kotlin.Unit".findClassOrNull(mClassLoader)
            ?.getField("INSTANCE")?.get(null) ?: return
        CurrentActivity.install()
        invoke.hookBeforeMethod { param ->
            val text = param.args.firstOrNull() as? String ?: return@hookBeforeMethod
            if (text.isEmpty()) return@hookBeforeMethod
            val activity = CurrentActivity.activity ?: return@hookBeforeMethod
            if (!enabled()) return@hookBeforeMethod
            if (showFreeCopyDialog(activity, text)) {
                param.result = hostUnit
                Log.d("CommentMenuFreeCopy: 已拦截评论复制")
            }
        }
        Log.d("CommentMenuFreeCopy: installed s0w.invoke")
    }

    private fun installFoldOptions(rich: Class<*>) {
        val text = sPrefs.getBoolean("text_fold", false)
        val pictures = sPrefs.getBoolean("pic_no_fold", false)
        if (!text && !pictures) return
        val ctor = rich.declaredConstructors.singleOrNull {
            val types = it.parameterTypes
            types.size == 17 && types[5] == String::class.java &&
                types[7] == Boolean::class.javaPrimitiveType && types[13] == Int::class.javaPrimitiveType &&
                types[16] == Boolean::class.javaPrimitiveType
        } ?: return
        ctor.hookBeforeMethod { param ->
            if (text) param.args[13] = 10000
            if (pictures) param.args[16] = false
        }
        Log.d("CommentCard: expand=$text pictures=$pictures")
    }

    // 仅在同一手势派发 LONG_PRESS 且卡片 ID 一致时使用 rawText。
    private fun installLongPress(rich: Class<*>) {
        val base = "kntr.common.comment.card"
        // 仅保留最近卡片的原文，不持有宿主模型，避免重组回收后长按失效。
        val cards = android.util.LruCache<Long, String>(384)
        val ctor = rich.declaredConstructors.single { it.parameterTypes.size == 17 }
        ctor.hookAfterMethod { param ->
            val id = param.args[0] as? Long ?: return@hookAfterMethod
            if (id <= 0L) return@hookAfterMethod
            val raw = param.args[5] as? String
            if (raw.isNullOrBlank()) cards.remove(id) else cards.put(id, raw)
        }
        val action = mClassLoader.loadClass("$base.action.CardAction")
        val more = mClassLoader.loadClass("$base.action.CardAction\$k")
        val dispatch = mClassLoader.loadClass("$base.store.a").getDeclaredMethod("a", action)
        check(dispatch.returnType == Void.TYPE)
        dispatch.hookBeforeMethod { param ->
            val event = param.args.firstOrNull() ?: return@hookBeforeMethod
            if (!more.isInstance(event) || (event.getObjectFieldOrNull("b") as? Enum<*>)?.name != "LONG_PRESS")
                return@hookBeforeMethod
            CopyHook.commentGestureHandled = true
            val id = event.getObjectFieldOrNull("a") as? Long ?: return@hookBeforeMethod
            val raw = cards.get(id) ?: return@hookBeforeMethod
            val activity = CurrentActivity.activity ?: return@hookBeforeMethod
            if (raw.isNotBlank() && direct() && showFreeCopyDialog(activity, raw)) {
                param.result = null
                Log.d("CommentCard: 长按原文 length=${raw.length}")
            }
        }
        Log.d("CommentCard: long press installed")
    }

    private fun showFreeCopyDialog(context: Context, text: String): Boolean =
        runCatching {
            val appDialogTheme = getResId("AppTheme.Dialog.Alert", "style")
            val points = (context as? android.app.Activity)?.let { PlayerToolsHook.timeActions(it, text) }.orEmpty()
            lateinit var dialog: AlertDialog
            dialog = AlertDialog.Builder(context, appDialogTheme).run {
                setTitle("自由复制内容")
                setMessage(text)
                if (points.isNotEmpty()) {
                    val row = android.widget.LinearLayout(context)
                    val strip = android.widget.HorizontalScrollView(context)
                    strip.addView(row)
                    for ((label, seek) in points) {
                        row.addView(android.widget.Button(context).apply {
                            this.text = "跳至 $label"
                            setOnClickListener {
                                dialog.dismiss()
                                seek()
                            }
                        })
                    }
                    setView(strip)
                }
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
            dialog.show()
            dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
            dialog.isShowing
        }.onFailure {
            Log.e("CommentMenuFreeCopy: 弹窗失败，保留原生复制 $it")
        }.getOrDefault(false)
}
