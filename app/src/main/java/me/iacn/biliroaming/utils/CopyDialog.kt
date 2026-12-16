package me.iacn.biliroaming.utils

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.TextView

/**
 * 公共“自由复制内容”弹窗：标题、可选中文本、“复制全部”与“取消”。
 *
 * 调用方负责上下文（必须是 Activity）与弹窗去重；[onCopyAll] 为空时默认把文本写入剪贴板，
 * 非空时执行调用方提供的复制逻辑（例如调用被 hook 的原方法）。
 */
fun showFreeCopyDialog(
    context: Context,
    text: CharSequence,
    onCopyAll: (() -> Unit)? = null
) {
    AlertDialog.Builder(context, getResId("AppTheme.Dialog.Alert", "style")).run {
        setTitle("自由复制内容")
        setMessage(text)
        setNeutralButton("复制全部") { _, _ ->
            if (onCopyAll != null) {
                onCopyAll()
            } else {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("comment", text))
            }
        }
        setNegativeButton(android.R.string.cancel, null)
        show()
    }.apply {
        findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }
}
