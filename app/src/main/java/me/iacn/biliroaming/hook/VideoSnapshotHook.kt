package me.iacn.biliroaming.hook

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import me.iacn.biliroaming.utils.*

/** 仅针对客户端本地截图最后附加的图标和编号。不更改视频、封面、弹幕层或截图权限。 */
class VideoSnapshotHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (!sPrefs.getBoolean("remove_video_screenshot_watermark", false)) return
        runCatching {
            // Gemini 的截图合成器。图标和文案是可空参数，和宿主自己的无标注分支一致。
            val composer = mClassLoader.loadClass("idw0").getDeclaredMethod(
                "a", Bitmap::class.java, Rect::class.java, Bitmap::class.java, Drawable::class.java,
                String::class.java, DisplayMetrics::class.java, Boolean::class.javaPrimitiveType
            )
            check(composer.returnType == Bitmap::class.java)
            composer.hookBeforeMethod { p ->
                if (p.args[3] != null && !((p.args[4] as? String).isNullOrEmpty())) {
                    p.args[3] = null
                    p.args[4] = null
                    Log.dThrottled("shotLegacy", "VideoSnapshot: Gemini 不添加截图角标")
                }
            }
        }.onFailure { Log.d("VideoSnapshot: Gemini 跳过 ${it.javaClass.simpleName}") }
        runCatching {
            // Theseus2 已在上一阶段生成有弹幕/无弹幕的图像，此方法仅叠加角标。
            val image = mClassLoader.loadClass("androidx.compose.ui.graphics.ImageBitmap")
            val overlay = mClassLoader.loadClass("com.bilibili.ship.theseus2.united.player.snapshot.e")
                .getDeclaredMethod("f", image, Bitmap::class.java, String::class.java)
            check(overlay.returnType == image)
            overlay.hookBeforeMethod { p ->
                val frame = p.args[0] ?: return@hookBeforeMethod
                p.result = frame
                Log.dThrottled("shotNative", "VideoSnapshot: Theseus2 不添加截图角标")
            }
        }.onFailure { Log.d("VideoSnapshot: Theseus2 跳过 ${it.javaClass.simpleName}") }
    }
}
