package me.iacn.biliroaming.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.utils.sPrefs

/**
 * Material 3 样式辅助工具。
 *
 * 颜色优先级：
 * 1. 用户选择「自定义颜色」→ 由自定义基色推导主色系；
 * 2. 用户选择「跟随系统」(Material You) 或系统支持 Monet → 读取系统 accent 色；
 * 3. 否则读取模块主题里的语义颜色属性（默认紫/暗色调）。
 *
 * 深浅色由 values / values-night 资源切换。
 */
internal class MaterialThemeHelper(private val context: Context) {

    private val isNight: Boolean
        get() = (context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun prefs(): android.content.SharedPreferences? = runCatching {
        // 模块 App 进程里没有 Xposed 环境，读自己的偏好文件；宿主进程读漫游设置。
        if (context.packageName == me.iacn.biliroaming.BuildConfig.APPLICATION_ID) {
            context.getSharedPreferences("biliroaming", Context.MODE_PRIVATE)
        } else {
            sPrefs
        }
    }.getOrNull() ?: runCatching {
        context.getSharedPreferences("biliroaming", Context.MODE_PRIVATE)
    }.getOrNull()

    private fun themeMode(): String = runCatching {
        prefs()?.getString("theme_color_mode", "auto") ?: "auto"
    }.getOrDefault("auto")

    private fun customColor(): Int = runCatching {
        prefs()?.getInt("theme_custom_color", 0) ?: 0
    }.getOrDefault(0)

    /** 读取主题颜色属性；优先动态取色，最后回退到模块语义色。 */
    fun color(attr: Int, fallback: Int = 0): Int {
        dynamicColor(attr)?.let { return it }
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
        if (fallback != 0) {
            runCatching { return context.getColor(fallback) }
            moduleColor(fallback)?.let { return it }
        }
        return 0
    }

    /** 动态取色（Monet / 自定义），只覆盖主色系，表面色仍走模块主题。 */
    private fun dynamicColor(attr: Int): Int? {
        val mode = themeMode()
        return when {
            mode == "custom" -> {
                val base = customColor()
                if (base == 0) null else customRole(attr, base)
            }

            mode == "default" -> null

            else -> monetRole(attr) // auto / monet
        }
    }

    // ---------------------------------------------------------------- 自定义色

    private fun customRole(attr: Int, base: Int): Int? {
        val dark = isNight
        val primary = base
        val primaryContainer = if (dark) blend(base, Color.BLACK, 0.55f) else blend(base, Color.WHITE, 0.82f)
        val secondaryContainer = if (dark) blend(base, Color.BLACK, 0.70f) else blend(base, Color.WHITE, 0.90f)
        return when (attr) {
            R.attr.mdColorPrimary -> primary
            R.attr.mdColorOnPrimary -> contrastColor(primary)
            R.attr.mdColorPrimaryContainer -> primaryContainer
            R.attr.mdColorOnPrimaryContainer -> contrastColor(primaryContainer)
            R.attr.mdColorSecondaryContainer -> secondaryContainer
            R.attr.mdColorOnSecondaryContainer -> contrastColor(secondaryContainer)
            else -> null
        }
    }

    // ---------------------------------------------------------------- Monet

    private fun monetRole(attr: Int): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        // 壁纸主色优先（HyperOS/MIUI 的 accent 不走 android.R.color.system_accent1_*），
        // 读不到再退回系统 accent 色。
        // 壁纸主色：用反射读取，避免不同 compileSdk 下 WallpaperColors 元数据差异。
        val wallpaperBase: Int = runCatching {
            val wm = android.app.WallpaperManager.getInstance(context)
            val method = wm.javaClass.getMethod(
                "getWallpaperColors", Int::class.javaPrimitiveType
            )
            val colors = method.invoke(wm, android.app.WallpaperManager.FLAG_SYSTEM)
                ?: return@runCatching 0
            colors.javaClass.getMethod("getPrimaryColor").invoke(colors) as? Int ?: 0
        }.getOrDefault(0)
        val base: Int = if (wallpaperBase != 0) wallpaperBase else runCatching {
            context.getColor(android.R.color.system_accent1_500)
        }.getOrNull() ?: return null
        val dark = isNight
        val primaryContainer =
            if (dark) blend(base, Color.BLACK, 0.55f) else blend(base, Color.WHITE, 0.82f)
        val secondaryContainer =
            if (dark) blend(base, Color.BLACK, 0.70f) else blend(base, Color.WHITE, 0.90f)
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

    // ---------------------------------------------------------------- 资源兜底

    private fun moduleColor(id: Int): Int? = runCatching {
        XposedInit.moduleRes.getColor(id)
    }.getOrNull()

    private fun moduleString(id: Int, vararg args: Any): String? = runCatching {
        if (args.isEmpty()) XposedInit.moduleRes.getString(id)
        else XposedInit.moduleRes.getString(id, *args)
    }.getOrNull()

    fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    /** 让平台 Switch 跟随动态主色（主题里的 colorControlActivated 是静态资源）。 */
    fun tintSwitch(switcher: android.widget.Switch) {
        val on = color(R.attr.mdColorPrimary, R.color.md3_primary)
        val offThumb = color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
        val trackOff = color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
        val checked = intArrayOf(android.R.attr.state_checked)
        val normal = intArrayOf()
        switcher.thumbTintList = android.content.res.ColorStateList(
            arrayOf(checked, normal), intArrayOf(on, offThumb)
        )
        switcher.trackTintList = android.content.res.ColorStateList(
            arrayOf(checked, normal), intArrayOf(withAlpha(on, 0.5f), withAlpha(trackOff, 0.5f))
        )
    }

    private fun withAlpha(color: Int, alpha: Float): Int = android.graphics.Color.argb(
        (alpha * 255).toInt(),
        android.graphics.Color.red(color),
        android.graphics.Color.green(color),
        android.graphics.Color.blue(color)
    )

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

    /** 读取模块资源字符串：宿主进程里资源已通过 addModuleAssets 合入，模块 App 进程直接读资源。 */
    fun string(id: Int, vararg args: Any): String =
        moduleString(id, *args)
            ?: runCatching {
                if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
            }.getOrDefault("")

    companion object {
        /** 按比例混色（ratio 为 color2 的权重）。 */
        private fun blend(color1: Int, color2: Int, ratio: Float): Int {
            val r = ((Color.red(color1) * (1 - ratio)) + (Color.red(color2) * ratio)).toInt()
            val g = ((Color.green(color1) * (1 - ratio)) + (Color.green(color2) * ratio)).toInt()
            val b = ((Color.blue(color1) * (1 - ratio)) + (Color.blue(color2) * ratio)).toInt()
            return Color.rgb(
                r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255)
            )
        }

        /** 根据背景亮度选择黑/白前景，保证对比度。 */
        private fun contrastColor(color: Int): Int {
            val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) +
                    0.114 * Color.blue(color)) / 255.0
            return if (luminance > 0.6) Color.BLACK else Color.WHITE
        }
    }
}
