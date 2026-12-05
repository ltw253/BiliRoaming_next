package me.iacn.biliroaming.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.utils.sPrefs

/**
 * Material 3 颜色 / 排版辅助。
 *
 * 颜色使用**代码内调色板**（浅色/深色两套），并根据宿主 Activity 的主题背景亮度判断
 * 当前是日间还是夜间——不能依赖 values-night 资源，因为 B 站的深色模式是应用内主题，
 * 系统 uiMode 可能仍是日间，导致设置弹窗变白。
 *
 * 动态取色（从图片/自定义）只覆盖主色系，其余颜色仍走调色板。
 */
internal class MaterialThemeHelper(
    private val context: Context,
    private val hostContext: Context? = null,
) {

    private data class Palette(
        val primary: Int, val onPrimary: Int,
        val primaryContainer: Int, val onPrimaryContainer: Int,
        val secondaryContainer: Int, val onSecondaryContainer: Int,
        val surface: Int, val onSurface: Int,
        val surfaceContainer: Int, val surfaceContainerHigh: Int,
        val onSurfaceVariant: Int, val outlineVariant: Int,
        val warningContainer: Int, val onWarningContainer: Int,
        val errorContainer: Int, val onErrorContainer: Int,
    )

    private val light = Palette(
        primary = 0xFF6750A4.toInt(), onPrimary = 0xFFFFFFFF.toInt(),
        primaryContainer = 0xFFEADDFF.toInt(), onPrimaryContainer = 0xFF21005D.toInt(),
        secondaryContainer = 0xFFE8DEF8.toInt(), onSecondaryContainer = 0xFF1D192B.toInt(),
        surface = 0xFFFEF7FF.toInt(), onSurface = 0xFF1D1B20.toInt(),
        surfaceContainer = 0xFFF3EDF7.toInt(), surfaceContainerHigh = 0xFFECE6F0.toInt(),
        onSurfaceVariant = 0xFF49454F.toInt(), outlineVariant = 0xFFCAC4D0.toInt(),
        warningContainer = 0xFFFFF4E5.toInt(), onWarningContainer = 0xFFB26A00.toInt(),
        errorContainer = 0xFFF9DEDC.toInt(), onErrorContainer = 0xFF410E0B.toInt(),
    )

    private val dark = Palette(
        primary = 0xFFD0BCFF.toInt(), onPrimary = 0xFF381E72.toInt(),
        primaryContainer = 0xFF4F378B.toInt(), onPrimaryContainer = 0xFFEADDFF.toInt(),
        secondaryContainer = 0xFF4A4458.toInt(), onSecondaryContainer = 0xFFE8DEF8.toInt(),
        surface = 0xFF141218.toInt(), onSurface = 0xFFE6E0E9.toInt(),
        surfaceContainer = 0xFF211F26.toInt(), surfaceContainerHigh = 0xFF2B2930.toInt(),
        onSurfaceVariant = 0xFFCAC4D0.toInt(), outlineVariant = 0xFF49454F.toInt(),
        warningContainer = 0xFF3D2A00.toInt(), onWarningContainer = 0xFFFFB74D.toInt(),
        errorContainer = 0xFF8C1D18.toInt(), onErrorContainer = 0xFFF9DEDC.toInt(),
    )

    /** 是否夜间：优先看宿主 Activity 主题的背景亮度（兼容 B 站应用内深色模式）。 */
    val isNight: Boolean = detectNightMode()

    private fun detectNightMode(): Boolean {
        val host = hostContext ?: context
        // 模块 App 自身没有应用内主题，直接跟随系统
        if (host.packageName == me.iacn.biliroaming.BuildConfig.APPLICATION_ID) {
            return (host.resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        val value = TypedValue()
        val theme = (host as? Activity)?.theme ?: host.theme
        if (theme.resolveAttribute(android.R.attr.windowBackground, value, true)) {
            val color = when {
                value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT ->
                    value.data

                value.resourceId != 0 ->
                    runCatching { host.resources.getColor(value.resourceId) }.getOrNull() ?: 0

                else -> 0
            }
            if (color != 0 && Color.alpha(color) > 0x20) {
                val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) +
                        0.114 * Color.blue(color)) / 255.0
                return luminance < 0.5
            }
        }
        return (host.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun palette(): Palette = if (isNight) dark else light

    private fun themeMode(): String = runCatching {
        prefs()?.getString("theme_color_mode", "default") ?: "default"
    }.getOrDefault("default")

    private fun customColor(): Int = runCatching {
        prefs()?.getInt("theme_custom_color", 0) ?: 0
    }.getOrDefault(0)

    private fun imageColor(): Int = runCatching {
        prefs()?.getInt("theme_image_color", 0) ?: 0
    }.getOrDefault(0)

    private fun prefs(): android.content.SharedPreferences? = runCatching {
        if (context.packageName == me.iacn.biliroaming.BuildConfig.APPLICATION_ID) {
            context.getSharedPreferences("biliroaming", Context.MODE_PRIVATE)
        } else {
            sPrefs
        }
    }.getOrNull() ?: runCatching {
        context.getSharedPreferences("biliroaming", Context.MODE_PRIVATE)
    }.getOrNull()

    /** 读取语义颜色；主色系优先动态色，其余走调色板。 */
    fun color(attr: Int, fallback: Int = 0): Int {
        dynamicColor(attr)?.let { return it }
        paletteColor(attr)?.let { return it }
        // 未知属性时回退到主题解析（兼容宿主自定义色）
        val value = TypedValue()
        if (context.theme.resolveAttribute(attr, value, true)) {
            if (value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data
            }
            if (value.resourceId != 0) {
                runCatching { return context.getColor(value.resourceId) }
                moduleColor(value.resourceId)?.let { return it }
            }
        }
        if (fallback != 0) moduleColor(fallback)?.let { return it }
        return 0
    }

    private fun paletteColor(attr: Int): Int? = palette().let { p ->
        when (attr) {
            R.attr.mdColorPrimary -> p.primary
            R.attr.mdColorOnPrimary -> p.onPrimary
            R.attr.mdColorPrimaryContainer -> p.primaryContainer
            R.attr.mdColorOnPrimaryContainer -> p.onPrimaryContainer
            R.attr.mdColorSecondaryContainer -> p.secondaryContainer
            R.attr.mdColorOnSecondaryContainer -> p.onSecondaryContainer
            R.attr.mdColorSurface -> p.surface
            R.attr.mdColorOnSurface -> p.onSurface
            R.attr.mdColorSurfaceContainer -> p.surfaceContainer
            R.attr.mdColorSurfaceContainerHigh -> p.surfaceContainerHigh
            R.attr.mdColorOnSurfaceVariant -> p.onSurfaceVariant
            R.attr.mdColorOutlineVariant -> p.outlineVariant
            R.attr.mdColorWarningContainer -> p.warningContainer
            R.attr.mdColorOnWarningContainer -> p.onWarningContainer
            R.attr.mdColorErrorContainer -> p.errorContainer
            R.attr.mdColorOnErrorContainer -> p.onErrorContainer
            else -> null
        }
    }

    /** 卡片色：深色用 surfaceContainerHigh（比背景亮一档），浅色用纯白卡片。 */
    fun cardColor(): Int = if (isNight) palette().surfaceContainerHigh else 0xFFFFFFFF.toInt()

    /** 开启态开关：跟随主题色（自定义/图片取色也会同步）。 */
    fun switchOnTrack(): Int = color(R.attr.mdColorPrimary, R.color.md3_primary)
    fun switchOnThumb(): Int = color(R.attr.mdColorOnPrimary, R.color.md3_on_primary)
    fun switchOnIcon(): Int = color(R.attr.mdColorPrimary, R.color.md3_primary)

    /** 关闭态开关：thumb / 描边 / 图标（参考 Gboard：灰底、深色描边、深色图标）。 */
    fun switchOffThumb(): Int = if (isNight) 0xFF8E8A94.toInt() else 0xFF6E6A73.toInt()
    fun switchOffOutline(): Int = if (isNight) 0xFF8B8792.toInt() else 0xFF5A5660.toInt()
    fun switchOffIcon(): Int = if (isNight) 0xFF141218.toInt() else 0xFFFFFFFF.toInt()

    private fun dynamicColor(attr: Int): Int? {
        val mode = themeMode()
        val base = when (mode) {
            "default" -> return null
            "custom" -> customColor().takeIf { it != 0 }
            else -> imageColor().takeIf { it != 0 } ?: customColor().takeIf { it != 0 }
        } ?: return null
        return customRole(attr, base)
    }

    private fun customRole(attr: Int, base: Int): Int? {
        val darkMode = isNight
        val primaryContainer =
            if (darkMode) blend(base, Color.BLACK, 0.55f) else blend(base, Color.WHITE, 0.82f)
        val secondaryContainer =
            if (darkMode) blend(base, Color.BLACK, 0.70f) else blend(base, Color.WHITE, 0.90f)
        return when (attr) {
            R.attr.mdColorPrimary -> base
            R.attr.mdColorOnPrimary -> contrastColor(base)
            R.attr.mdColorPrimaryContainer -> primaryContainer
            R.attr.mdColorOnPrimaryContainer -> contrastColor(primaryContainer)
            R.attr.mdColorSecondaryContainer -> secondaryContainer
            R.attr.mdColorOnSecondaryContainer -> contrastColor(secondaryContainer)
            else -> null
        }
    }

    private fun moduleColor(id: Int): Int? = runCatching {
        XposedInit.moduleRes.getColor(id)
    }.getOrNull()

    private fun moduleString(id: Int, vararg args: Any): String? = runCatching {
        if (args.isEmpty()) XposedInit.moduleRes.getString(id)
        else XposedInit.moduleRes.getString(id, *args)
    }.getOrNull()

    /** 读取模块 drawable：宿主进程走 moduleRes，模块 App 进程走自身资源。 */
    fun drawable(id: Int): android.graphics.drawable.Drawable? =
        runCatching { XposedInit.moduleRes.getDrawable(id, null) }.getOrNull()
            ?: runCatching { context.getDrawable(id) }.getOrNull()

    fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun mediumTypeface(): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun rounded(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusPx.toFloat()
    }

    fun outlined(color: Int, strokeColor: Int, strokeWidthPx: Int, radiusPx: Int): GradientDrawable =
        rounded(color, radiusPx).apply { setStroke(strokeWidthPx, strokeColor) }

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

    fun tintSwitch(switcher: android.widget.Switch) {
        val on = color(R.attr.mdColorPrimary, R.color.md3_primary)
        val trackOff = color(R.attr.mdColorSurfaceContainerHigh, R.color.md3_surface_container_high)
        val checked = intArrayOf(android.R.attr.state_checked)
        val normal = intArrayOf()
        switcher.thumbTintList = android.content.res.ColorStateList(
            arrayOf(checked, normal),
            intArrayOf(color(R.attr.mdColorOnPrimary, R.color.md3_on_primary), trackOff)
        )
        switcher.trackTintList = android.content.res.ColorStateList(
            arrayOf(checked, normal),
            intArrayOf(on, trackOff)
        )
    }

    /** 模块资源字符串：宿主进程用 moduleRes，模块 App 直接读自己的资源。 */
    fun string(id: Int, vararg args: Any): String =
        moduleString(id, *args)
            ?: runCatching {
                if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
            }.getOrDefault("")

    companion object {
        private fun blend(color1: Int, color2: Int, ratio: Float): Int {
            val r = ((Color.red(color1) * (1 - ratio)) + (Color.red(color2) * ratio)).toInt()
            val g = ((Color.green(color1) * (1 - ratio)) + (Color.green(color2) * ratio)).toInt()
            val b = ((Color.blue(color1) * (1 - ratio)) + (Color.blue(color2) * ratio)).toInt()
            return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }

        private fun contrastColor(color: Int): Int {
            val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) +
                    0.114 * Color.blue(color)) / 255.0
            return if (luminance > 0.6) Color.BLACK else Color.WHITE
        }
    }
}
