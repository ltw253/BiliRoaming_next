@file:Suppress("DEPRECATION")

package me.iacn.biliroaming

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.iacn.biliroaming.hook.SettingHook
import me.iacn.biliroaming.ui.M3
import me.iacn.biliroaming.ui.M3Switch
import me.iacn.biliroaming.ui.MaterialThemeHelper
import me.iacn.biliroaming.utils.ReleaseUpdates
import org.json.JSONObject

/**
 * 模块自身的 App 页面：Material 3 风格。
 *
 * 与 B 站内「哔哩漫游设置」保持一致的配色（支持 Monet / 自定义颜色），
 * 提供功能说明、打开模块设置、隐藏桌面图标、清除 Hook 缓存、检查更新与项目链接。
 */
class MainActivity : Activity() {

    private lateinit var theme: MaterialThemeHelper
    private lateinit var dialogFactory: me.iacn.biliroaming.ui.MaterialDialogFactory
    private val scope = MainScope()

    private lateinit var statusChip: TextView
    private lateinit var versionSummary: TextView
    private lateinit var updateSummary: TextView

    private var latestVersion: String? = null
    private var latestBody: String? = null
    private var themeSignature: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme = MaterialThemeHelper(this)
        dialogFactory = me.iacn.biliroaming.ui.MaterialDialogFactory(this, theme)
        configureWindow()
        setContentView(buildRoot())
        checkUpdate()
    }

    override fun onResume() {
        super.onResume()
        // 主题可能刚从 B 站设置同步过来，重建界面让颜色生效
        val prefs = getSharedPreferences("biliroaming", MODE_PRIVATE)
        val signature = "${prefs.getString("theme_color_mode", "default")}:" +
                "${prefs.getInt("theme_custom_color", 0)}:" +
                prefs.getInt("theme_image_color", 0)
        if (themeSignature.isNotEmpty() && signature != themeSignature) {
            themeSignature = signature
            recreate()
            return
        }
        themeSignature = signature
        updateStatus()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ---------------------------------------------------------------- window

    private fun configureWindow() {
        val surface = theme.color(R.attr.mdColorSurface, R.color.md3_surface)
        window.statusBarColor = surface
        window.navigationBarColor = surface
        val night = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        var flags = window.decorView.systemUiVisibility
        flags = if (night) {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        } else {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = if (night) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        window.decorView.systemUiVisibility = flags
    }

    // ---------------------------------------------------------------- UI

    private fun dp(value: Int): Int = theme.dp(value)

    private fun systemBarHeight(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun buildRoot(): View {
        val surface = theme.color(R.attr.mdColorSurface, R.color.md3_surface)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(surface)
            isFillViewport = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16) + systemBarHeight("status_bar_height"), dp(16),
                dp(16) + systemBarHeight("navigation_bar_height"))
        }
        scroll.addView(
            column,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        column.addView(buildHeader())
        column.addView(space(20))

        column.addView(sectionTitle("使用"))
        column.addView(space(12))
        column.addView(buildUsageCard())
        column.addView(space(12))

        column.addView(sectionTitle("关于"))
        column.addView(buildAboutCard())
        column.addView(space(20))
        column.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(extendedFab(
                    getString(R.string.setting_title),
                    R.drawable.ic_m3_settings_filled
                ) { openModuleSetting() })
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(space(24))

        column.addView(TextView(this).apply {
            text = "版本 ${BuildConfig.VERSION_NAME} · 基于 BiliRoaming"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            gravity = Gravity.CENTER
        })
        column.addView(TextView(this).apply {
            text = "仅供学习与技术研究使用，请勿宣传"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        return scroll
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) }
        }
        row.addView(icon)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = getString(R.string.app_name) + "（漫游模块）"
            M3.style(this, M3.HEADLINE_SMALL, weight = 400)
            setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
        })
        versionSummary = TextView(this).apply {
            text = "版本 ${BuildConfig.VERSION_NAME}"
            M3.style(this, M3.BODY_MEDIUM, weight = 400)
            setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            setPadding(0, dp(4), 0, 0)
        }
        texts.addView(versionSummary)
        statusChip = TextView(this).apply {
            text = "检测中…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            setTextColor(theme.color(R.attr.mdColorOnPrimaryContainer, R.color.md3_on_primary_container))
            background = theme.rounded(
                theme.color(R.attr.mdColorPrimaryContainer, R.color.md3_primary_container), dp(10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        texts.addView(statusChip)
        row.addView(texts)
        return row
    }

    private fun sectionTitle(title: String): View = TextView(this).apply {
        text = title
        M3.style(
            this, M3.LABEL_LARGE, weight = 500, letterSpacing = 0.05f,
            color = theme.color(R.attr.mdColorPrimary, R.color.md3_primary)
        )
        setPadding(dp(8), dp(20), dp(8), dp(8))
    }

    private fun buildUsageCard(): View {
        val card = cardContainer()
        card.addView(row(
            getString(R.string.feature_title),
            getString(R.string.feature_summary),
            R.drawable.ic_m3_info
        ) { showMessage(getString(R.string.feature_title), getString(R.string.feature_dialog)) })
        card.addView(divider())
        card.addView(divider())
        card.addView(switchRow(
            getString(R.string.hide_icon_title),
            getString(R.string.hide_icon_summary),
            isIconHidden(),
            R.drawable.ic_m3_visibility
        ) { toggleHideIcon(it) })
        card.addView(divider())
        card.addView(row(
            getString(R.string.clear_hook_cache_title),
            getString(R.string.clear_hook_cache_summary),
            R.drawable.ic_m3_update
        ) { clearHookCache() })
        card.addView(divider())
        updateSummary = TextView(this).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
        }
        card.addView(row(getString(R.string.update_title), "点击检查最新版本",
            R.drawable.ic_m3_update) {
            onClickUpdate()
        }.also {
            (it as LinearLayout).addView(updateSummary)
        })
        return card
    }

    private fun buildAboutCard(): View {
        val card = cardContainer()
        card.addView(row("项目主页", getString(R.string.github_url), R.drawable.ic_m3_open) {
            openUrl(getString(R.string.github_url))
        })
        card.addView(divider())
        card.addView(row("反馈问题", "GitHub Issues", R.drawable.ic_m3_bug) {
            openUrl(getString(R.string.github_url) + "/issues")
        })
        card.addView(divider())
        card.addView(row(getString(R.string.author), getString(R.string.author_list), R.drawable.ic_m3_info) {
            openUrl(getString(R.string.github_url))
        })
        return card
    }

    private fun cardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = theme.rounded(theme.cardColor(), dp(24))
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }

    private fun space(heightDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(theme.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { marginStart = dp(16); marginEnd = dp(16) }
    }

    private fun row(
        title: String,
        summary: String,
        iconRes: Int = 0,
        onClick: () -> Unit,
    ): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            minimumHeight = dp(72)
            isClickable = true
            isFocusable = true
            background = M3.ripple(this@MainActivity, withAlpha(
                theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface), 0.10f
            ))
            setOnClickListener { onClick() }
        }
        if (iconRes != 0) {
            outer.addView(ImageView(this).apply {
                setImageDrawable(theme.drawable(iconRes))
                imageTintList = ColorStateList.valueOf(
                    theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                    .apply { marginEnd = dp(16) }
            })
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        container.addView(TextView(this).apply {
            text = title
            M3.style(
                this, M3.BODY_LARGE, weight = 500,
                color = theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface)
            )
        })
        container.addView(TextView(this).apply {
            text = summary
            M3.style(
                this, M3.BODY_MEDIUM, weight = 400, letterSpacing = 0.2f,
                color = theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            setPadding(0, dp(2), 0, 0)
        })
        outer.addView(container)
        return outer
    }

    private fun extendedFab(label: String, iconRes: Int, onClick: () -> Unit): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            minimumHeight = dp(56)
            val onContainer = theme.color(
                R.attr.mdColorOnPrimaryContainer, R.color.md3_on_primary_container
            )
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(withAlpha(onContainer, 0.12f)),
                theme.rounded(
                    theme.color(R.attr.mdColorPrimaryContainer, R.color.md3_primary_container),
                    dp(16)
                ),
                null
            )
            elevation = dp(3).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)
            )
        }
        container.addView(ImageView(this).apply {
            setImageDrawable(theme.drawable(iconRes))
            imageTintList = ColorStateList.valueOf(
                theme.color(R.attr.mdColorOnPrimaryContainer, R.color.md3_on_primary_container)
            )
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) }
        })
        container.addView(TextView(this).apply {
            text = label
            M3.style(
                this, M3.LABEL_LARGE, weight = 500,
                color = theme.color(R.attr.mdColorOnPrimaryContainer, R.color.md3_on_primary_container)
            )
        })
        return container
    }

    private fun switchRow(
        title: String,
        summary: String,
        checked: Boolean,
        iconRes: Int = 0,
        onChanged: (Boolean) -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minimumHeight = dp(72)
        }
        if (iconRes != 0) {
            container.addView(ImageView(this).apply {
                setImageDrawable(theme.drawable(iconRes))
                imageTintList = ColorStateList.valueOf(
                    theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                    .apply { marginEnd = dp(16) }
            })
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
        })
        texts.addView(TextView(this).apply {
            text = summary
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            setPadding(0, dp(3), 0, 0)
        })
        container.addView(texts)
        val switch = M3Switch(this).apply {
            trackOnColor = theme.switchOnTrack()
            thumbOnColor = theme.switchOnThumb()
            iconOnColor = theme.switchOnIcon()
            trackOffColor = android.graphics.Color.TRANSPARENT
            trackOutlineColor = theme.switchOffOutline()
            thumbOffColor = theme.switchOffThumb()
            iconOffColor = theme.switchOffIcon()
            isChecked = checked
            onCheckedChange = { onChanged(it) }
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(32))
                .apply { marginStart = dp(12) }
        }
        container.addView(switch)
        return container
    }

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb(
        (alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color)
    )

    // ---------------------------------------------------------------- 状态

    private fun updateStatus() {
        val running = isModuleActive() || isTaiChiModuleActive(this)
        statusChip.text = if (running) "模块已激活" else "模块未激活"
        val bg = if (running) {
            theme.color(R.attr.mdColorPrimaryContainer, R.color.md3_primary_container)
        } else {
            theme.color(R.attr.mdColorWarningContainer, R.color.md3_warning_container)
        }
        val fg = if (running) {
            theme.color(R.attr.mdColorOnPrimaryContainer, R.color.md3_on_primary_container)
        } else {
            theme.color(R.attr.mdColorOnWarningContainer, R.color.md3_on_warning_container)
        }
        statusChip.background = theme.rounded(bg, dp(10))
        statusChip.setTextColor(fg)
    }

    // ---------------------------------------------------------------- 功能

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun showMessage(title: String, message: String) {
        dialogFactory.message(title, message).show()
    }

    private fun openModuleSetting() {
        val packages = Constant.BILIBILI_PACKAGE_NAME.filter { isPackageInstalled(it.value) }
        val original = packages.entries.firstOrNull { it.key.contains("原版") || it.key.contains("正式") }
        when {
            original != null -> startSetting(original.value)
            packages.size == 1 -> startSetting(packages.values.first())
            packages.isEmpty() -> Toast.makeText(this, "未检测到已安装的客户端", Toast.LENGTH_LONG).show()
            else -> {
                val keys = packages.keys.toTypedArray()
                dialogFactory.customView(
                    title = "请选择版本",
                    content = android.widget.LinearLayout(this).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        keys.forEachIndexed { index, key ->
                            addView(TextView(this@MainActivity).apply {
                                text = key
                                setPadding(dp(8), dp(14), dp(8), dp(14))
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                                setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                                setOnClickListener { startSetting(packages[keys[index]] ?: return@setOnClickListener) }
                            })
                        }
                    },
                    onPositive = { },
                )
            }
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean = try {
        packageManager.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun startSetting(packageName: String) {
        packageManager.getLaunchIntentForPackage(packageName)?.run {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(SettingHook.START_SETTING_KEY, true)
            startActivity(this)
        }
    }

    private fun isIconHidden(): Boolean = getDefaultPrefs().getBoolean("hide_icon", false)

    private fun toggleHideIcon(hide: Boolean) {
        getDefaultPrefs().edit().putBoolean("hide_icon", hide).apply()
        val aliasName = ComponentName(this, MainActivity::class.java.name + "Alias")
        val state = if (hide) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        if (packageManager.getComponentEnabledSetting(aliasName) != state) {
            packageManager.setComponentEnabledSetting(
                aliasName, state, PackageManager.DONT_KILL_APP
            )
        }
        Toast.makeText(
            this,
            if (hide) "已隐藏桌面图标（可从 LSPosed 管理器进入）" else "已显示桌面图标",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun getDefaultPrefs() =
        android.preference.PreferenceManager.getDefaultSharedPreferences(this)

    private fun clearHookCache() {
        val prefs = getSharedPreferences("biliroaming_hookinfo", Context.MODE_PRIVATE)
        prefs.edit().putInt("generation", prefs.getInt("generation", 0) + 1).apply()
        Toast.makeText(this, "将在下次启动哔哩哔哩时重新扫描", Toast.LENGTH_SHORT).show()
    }

    private fun checkUpdate() {
        scope.launch {
            val result = ReleaseUpdates.latest(getString(R.string.version_url), false)
            if (result == null) {
                updateSummary.text = "无法检查更新，点击查看发布页"
                return@launch
            }
            val newest = parseLatestVersion(result)
            if (newest.isNotEmpty()) {
                latestVersion = newest
                latestBody = result.optString("body").lineSequence()
                    .filter { it.isNotBlank() }
                    .joinToString("\n") { it.trimStart('#', ' ') }
                versionSummary.text = "版本 ${BuildConfig.VERSION_NAME}"
                updateSummary.text = if (!ReleaseUpdates.isNewer(newest, BuildConfig.VERSION_NAME)) {
                    "没有更新的正式版本"
                } else {
                    "发现新版本 $newest"
                }
            }
        }
    }

    private fun parseLatestVersion(result: JSONObject): String =
        result.optString("tag_name").removePrefix("v")
            .ifEmpty { result.optString("name").removePrefix("v") }

    private fun onClickUpdate() {
        val newest = latestVersion
        if (newest != null && ReleaseUpdates.isNewer(newest, BuildConfig.VERSION_NAME)) {
            AlertDialog.Builder(this, R.style.Theme_BiliRoaming_MaterialDialog)
                .setTitle("发现新版本 $newest")
                .setMessage(latestBody?.take(600)?.ifEmpty { null } ?: "点击确定打开下载页面")
                .setPositiveButton("打开下载页") { _, _ ->
                    openUrl(getString(R.string.update_url))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            if (newest != null) Toast.makeText(this, "没有更新的正式版本", Toast.LENGTH_SHORT).show()
            openUrl(getString(R.string.update_url))
        }
    }

    companion object {
        fun isModuleActive(): Boolean {
            Log.i("大不自多", "海纳江河")
            return false
        }

        private fun isTaiChiModuleActive(context: Context): Boolean {
            val uri = Uri.parse("content://me.weishu.exposed.CP/")
            return try {
                val result = context.contentResolver.call(uri, "active", null, null)
                result?.getBoolean("active", false) ?: false
            } catch (e: Exception) {
                false
            }
        }
    }
}
