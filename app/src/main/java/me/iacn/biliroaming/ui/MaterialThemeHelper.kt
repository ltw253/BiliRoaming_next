package me.iacn.biliroaming.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue

/**
 * Material 3 样式辅助工具。
 *
 * 所有颜色都通过主题里的语义属性（colorPrimary / colorSurface / colorOnSurface ...）
 * 读取，并带一个语义色资源兜底；深浅色由 values / values-night 资源切换，
 * 代码里不出现写死的黑/白。
 */
internal class MaterialThemeHelper(private val context: Context) {

    /** 读取主题颜色属性；[fallback] 为语义色资源 id（0 表示没有兜底）。 */
    fun color(attr: Int, fallback: Int = 0): Int {
        val value = TypedValue()
        if (context.theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return context.getColor(value.resourceId)
            }
            if (value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data
            }
        }
        return if (fallback != 0) context.getColor(fallback) else 0
    }

    fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun mediumTypeface(): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /** Material 3 圆角卡片 / 胶囊背景。 */
    fun rounded(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusPx.toFloat()
    }

    /** 带描边的圆角背景（搜索框等）。 */
    fun outlined(color: Int, strokeColor: Int, strokeWidthPx: Int, radiusPx: Int): GradientDrawable =
        rounded(color, radiusPx).apply { setStroke(strokeWidthPx, strokeColor) }

    /** 平台主题里的 ripple（selectedItemBackground / borderless）。 */
    fun selectableBackground(borderless: Boolean = false): Drawable? {
        val attr = if (borderless) {
            android.R.attr.selectableItemBackgroundBorderless
        } else {
            android.R.attr.selectableItemBackground
        }
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true) || value.resourceId == 0) {
            return null
        }
        return context.getDrawable(value.resourceId)
    }

    /** 读取模块资源字符串（宿主进程里资源已通过 addModuleAssets 合入）。 */
    fun string(id: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
}
