@file:Suppress("DEPRECATION")

package me.iacn.biliroaming.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.preference.EditTextPreference
import android.preference.ListPreference
import android.preference.MultiSelectListPreference
import android.preference.Preference
import android.preference.PreferenceCategory
import android.preference.PreferenceGroup
import android.preference.PreferenceScreen
import android.preference.TwoStatePreference
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import me.iacn.biliroaming.BuildConfig
import me.iacn.biliroaming.R
import me.iacn.biliroaming.SettingDialog
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.addModuleAssets

/**
 * Material Design 3 风格的模块设置界面。
 *
 * 说明（重要）：模块的实际设置保存在「B 站宿主进程」的私有 SharedPreferences
 * （`AndroidAppHelper.currentApplication()` 的 `biliroaming` 偏好）里，模块自己的
 * 独立 Activity 运行在 `me.iacn.biliroaming` 进程，无法读写宿主的私有数据。
 * 因此新 UI 作为宿主 Activity 之上的全屏 Dialog 呈现（视觉与交互等价于一个独立设置页），
 * 而不是模块 APK 里声明的 Activity；这样也能复用 [SettingDialog.PrefsFragment]，
 * 保持所有设置项、点击回调、兼容性判断、搜索/导出等行为完全不变。
 *
 * 页面结构：大标题 + 搜索栏 + 分区卡片列表（标题/副标题/开关或箭头）+ 底部操作栏。
 */
class MaterialSettingsDialog private constructor(
    private val hostActivity: Activity,
) : Dialog(hostActivity, R.style.Theme_BiliRoaming_MaterialSettings) {

    companion object {
        private const val FRAGMENT_TAG = "BiliRoamingMaterialSetting"
        private const val DISABLED_ALPHA = 0.38f

        private var activeDialog: java.lang.ref.WeakReference<MaterialSettingsDialog>? = null

        /** 当前设置页实例（二级菜单用来给主菜单加遮罩）。 */
        @JvmStatic
        fun activeInstance(): MaterialSettingsDialog? = activeDialog?.get()

        /** 主题变化后重建设置界面（旧界面颜色已固化）。 */
        @JvmStatic
        fun reopen(activity: android.app.Activity) {
            val old = activeDialog?.get()
            activeDialog = null
            runCatching { old?.dismiss() }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { show(activity) }
            }, 180L)
        }

        /**
         * 在宿主 Activity 上展示新的 Material 设置界面。
         * 必须在宿主进程（B 站进程）中调用。
         */
        @JvmStatic
        fun show(context: Context) {
            val activity = context as? Activity ?: return
            // 把模块 APK 的资源合入宿主，才能解析模块的 theme / color / drawable
            activity.addModuleAssets()
            val dialog = MaterialSettingsDialog(activity)
            activeDialog = java.lang.ref.WeakReference(dialog)
            try {
                dialog.show()
                dialog.window?.decorView?.let { M3.playEntrance(it) }
            } catch (t: Throwable) {
                activeDialog = null
                runCatching { dialog.dismiss() }
                throw t
            }
        }
    }

    private val theme = MaterialThemeHelper(context, hostActivity)
    private val rows = ArrayList<RowBinding>()
    private val sections = ArrayList<SectionBinding>()

    private lateinit var preferenceFragment: SettingDialog.PrefsFragment
    private lateinit var preferenceScreen: PreferenceScreen
    private lateinit var scrollView: ScrollView
    private lateinit var contentColumn: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var searchInput: EditText
    private lateinit var dialogFactory: MaterialDialogFactory
    private lateinit var actions: MaterialSettingsActions
    private var lastStructure: List<Preference> = emptyList()
    private var engineReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureWindow()
        attachPreferenceEngine()
        dialogFactory = MaterialDialogFactory(hostActivity, theme)
        actions = MaterialSettingsActions(hostActivity, dialogFactory, preferenceFragment)
        setContentView(buildRootView())
        renderPreferences()
        // checkUpdate() 可能在几分钟后才往「关于」里插入“更新”项，延迟刷新一次
        window?.decorView?.postDelayed({ runCatching { refresh() }.onFailure { Log.e("MaterialSettingsDialog: refresh 失败 $it") } }, 2000L)
    }

    // ---------------------------------------------------------------- window

    private fun configureWindow() {
        val window = window ?: return
        val surface = safeSurface()
        window.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.setBackgroundDrawable(ColorDrawable(surface))
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.statusBarColor = surface
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.navigationBarColor = surface
        }
        val night = isNightMode()
        var flags = window.decorView.systemUiVisibility
        val lightStatus = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        flags = if (night) flags and lightStatus.inv() else flags or lightStatus
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val lightNavigation = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            flags = if (night) flags and lightNavigation.inv() else flags or lightNavigation
        }
        window.decorView.systemUiVisibility = flags
    }

    private fun isNightMode(): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

    // ------------------------------------------------------ preference engine

    /**
     * 复用原有 [SettingDialog.PrefsFragment] 作为“设置数据 + 行为”的引擎：
     * 设置项仍然来自 res/xml/prefs_setting.xml，点击仍然走原有
     * onPreferenceClick / onPreferenceChange / onPreferenceClickListener 逻辑。
     */
    private fun attachPreferenceEngine() {
        val fragmentManager = hostActivity.fragmentManager
        preferenceFragment = SettingDialog.PrefsFragment()
        fragmentManager.beginTransaction().add(preferenceFragment, FRAGMENT_TAG).commit()
        fragmentManager.executePendingTransactions()
        preferenceFragment.onActivityCreated(null)
        preferenceScreen = preferenceFragment.preferenceScreen
        engineReady = true
        setOnDismissListener { detachPreferenceEngine() }
    }

    private fun detachPreferenceEngine() {
        if (!engineReady) return
        engineReady = false
        hideKeyboard()
        runCatching {
            if (!hostActivity.isFinishing && !hostActivity.isDestroyed) {
                hostActivity.fragmentManager.beginTransaction()
                    .remove(preferenceFragment)
                    .commitAllowingStateLoss()
            }
        }.onFailure { Log.e(it) }
    }

    // ------------------------------------------------------------- root view

    private fun buildRootView(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(safeSurface())
        }
        root.addView(buildHeader())
        root.addView(buildSearchBar())
        root.addView(
            buildScrollArea(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        root.addView(buildFooter())

        // 打开二级菜单时，在主菜单上盖一层可淡入淡出的遮罩
        val scrim = View(context).apply {
            setBackgroundColor(0x99000000.toInt())
            alpha = 0f
            visibility = View.GONE
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        scrimView = scrim
        val wrapper = FrameLayout(context)
        wrapper.addView(
            root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        wrapper.addView(
            scrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return wrapper
    }

    private var scrimView: View? = null
    private var scrimCount = 0

    /** 二级菜单打开时调用（可嵌套）。 */
    fun acquireScrim() {
        scrimCount++
        val scrim = scrimView ?: return
        scrim.visibility = View.VISIBLE
        scrim.animate().cancel()
        scrim.animate().alpha(1f).setDuration(180L).start()
    }

    /** 二级菜单关闭时调用。 */
    fun releaseScrim() {
        scrimCount = (scrimCount - 1).coerceAtLeast(0)
        if (scrimCount > 0) return
        val scrim = scrimView ?: return
        scrim.animate().cancel()
        scrim.animate().alpha(0f).setDuration(160L)
            .withEndAction { scrim.visibility = View.GONE }
            .start()
    }

    private fun buildHeader(): View {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // 顶部不在状态栏方向预留任何空间：标题直接贴窗口上沿。
            setPadding(theme.dp(24), 0, theme.dp(16), theme.dp(4))
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(context).apply {
            text = theme.string(R.string.material_settings_title)
            setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            M3.style(this, M3.HEADLINE_MEDIUM, weight = 400, letterSpacing = 0f)
            maxLines = 2
        }
        titleColumn.addView(title)

        val close = ImageView(context).apply {
            setImageDrawable(theme.drawable(R.drawable.ic_md3_close))
            imageTintList = ColorStateList.valueOf(
                theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            setPadding(theme.dp(12), theme.dp(12), theme.dp(12), theme.dp(12))
            theme.selectableBackground(borderless = true)?.let { setBackground(it) }
            contentDescription = theme.string(R.string.material_settings_close)
            setOnClickListener { dismiss() }
        }

        topRow.addView(titleColumn)
        topRow.addView(close, LinearLayout.LayoutParams(theme.dp(48), theme.dp(48)))
        header.addView(topRow)
        return header
    }

    private fun buildSearchBar(): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = theme.outlined(
                theme.color(R.attr.mdColorSurfaceContainerHigh, R.color.md3_surface_container_high),
                theme.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant),
                theme.dp(1),
                theme.dp(28)
            )
            setPadding(theme.dp(16), 0, theme.dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                theme.dp(56)
            ).apply {
                marginStart = theme.dp(16)
                marginEnd = theme.dp(16)
                topMargin = theme.dp(8)
                bottomMargin = theme.dp(8)
            }
        }

        val searchIcon = ImageView(context).apply {
            setImageDrawable(theme.drawable(R.drawable.ic_md3_search))
            imageTintList = ColorStateList.valueOf(
                theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            layoutParams = LinearLayout.LayoutParams(theme.dp(24), theme.dp(24))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val clearButton = ImageView(context).apply {
            setImageDrawable(theme.drawable(R.drawable.ic_md3_close))
            imageTintList = ColorStateList.valueOf(
                theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            setPadding(theme.dp(8), theme.dp(8), theme.dp(8), theme.dp(8))
            layoutParams = LinearLayout.LayoutParams(theme.dp(36), theme.dp(36))
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener {
                searchInput.setText("")
                hideKeyboard()
            }
        }

        searchInput = EditText(context).apply {
            background = null
            setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            setHintTextColor(
                theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            hint = theme.string(R.string.material_settings_search_hint)
            M3.style(this, M3.BODY_LARGE, weight = 400)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            maxLines = 1
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                .apply { marginStart = theme.dp(12) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    clearButton.visibility =
                        if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    applyFilter(s?.toString().orEmpty())
                }
            })
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard()
                    applyFilter(v.text?.toString().orEmpty())
                    true
                } else {
                    false
                }
            }
        }

        container.addView(searchIcon)
        container.addView(searchInput)
        container.addView(clearButton)
        return container
    }

    private fun buildScrollArea(): View {
        scrollView = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(theme.dp(16), theme.dp(4), theme.dp(16), theme.dp(8))
            clipToPadding = false
        }
        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(
            contentColumn,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        emptyView = TextView(context).apply {
            text = theme.string(R.string.material_settings_no_result)
            setTextColor(
                theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(theme.dp(24), theme.dp(48), theme.dp(24), theme.dp(48))
            visibility = View.GONE
        }
        val wrapper = FrameLayout(context)
        wrapper.addView(
            scrollView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        wrapper.addView(
            emptyView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        return wrapper
    }

    private fun buildFooter(): View {
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // 底部不在导航栏/屏幕底边方向预留任何空间：版本号直接贴窗口下沿。
            setPadding(theme.dp(16), 0, theme.dp(16), 0)
            setBackgroundColor(safeSurface())
        }
        footer.addView(
            View(context).apply {
                setBackgroundColor(
                    theme.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(1)
                )
            }
        )
        footer.addView(
            TextView(context).apply {
                text = theme.string(R.string.material_settings_save_hint)
                setTextColor(
                    theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, theme.dp(8), 0, 0)
            }
        )
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, theme.dp(4), 0, 0)
        }
        buttons.addView(
            md3Button(theme.string(R.string.material_settings_back), filled = false) { dismiss() }
        )
        buttons.addView(
            md3Button(theme.string(R.string.material_settings_restart), filled = true) {
                onRestartClicked()
            }
        )
        footer.addView(buttons)
        // 版本号放在页面底部小字（顶部只保留主标题）
        footer.addView(
            TextView(context).apply {
                text = theme.string(R.string.material_settings_version, BuildConfig.VERSION_NAME)
                setTextColor(
                    theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                setPadding(0, theme.dp(6), 0, 0)
            }
        )
        return footer
    }

    private fun md3Button(label: String, filled: Boolean, onClick: () -> Unit): TextView {
        val primary = theme.color(R.attr.mdColorPrimary, R.color.md3_primary)
        return TextView(context).apply {
            text = label
            M3.style(this, M3.LABEL_LARGE, weight = 500, letterSpacing = 0.02f)
            gravity = Gravity.CENTER
            setPadding(theme.dp(24), 0, theme.dp(24), 0)
            minimumHeight = theme.dp(40)
            isClickable = true
            isFocusable = true
            if (filled) {
                background = android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(
                        theme.color(R.attr.mdColorOnPrimary, R.color.md3_on_primary)
                    ),
                    theme.rounded(primary, theme.dp(20)),
                    null
                )
                setTextColor(theme.color(R.attr.mdColorOnPrimary, R.color.md3_on_primary))
            } else {
                setTextColor(primary)
                foreground = M3.ripple(context, primary, theme.dp(20).toFloat())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(40)
            ).apply {
                marginStart = if (filled) theme.dp(8) else 0
            }
            setOnClickListener { onClick() }
        }
    }

    // --------------------------------------------------------------- content

    private fun renderPreferences() {
        contentColumn.removeAllViews()
        rows.clear()
        sections.clear()

        var pending = ArrayList<Preference>()
        fun flushPending() {
            if (pending.isNotEmpty()) {
                addSection(null, pending)
                pending = ArrayList()
            }
        }

        for (i in 0 until preferenceScreen.preferenceCount) {
            val preference = preferenceScreen.getPreference(i) ?: continue
            if (preference is PreferenceCategory) {
                flushPending()
                val children = ArrayList<Preference>()
                for (j in 0 until preference.preferenceCount) {
                    val child = preference.getPreference(j) ?: continue
                    children.add(child)
                }
                if (children.isNotEmpty()) {
                    addSection(preference.title, children)
                }
            } else {
                pending.add(preference)
            }
        }
        flushPending()

        lastStructure = flattenPreferences()
        emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        updateRows()
    }

    private fun addSection(title: CharSequence?, preferences: List<Preference>) {
        val headerView: View? = if (!title.isNullOrEmpty()) {
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(theme.dp(8), theme.dp(24), theme.dp(8), theme.dp(8))
                val iconRes = sectionIconRes(title.toString())
                if (iconRes != 0) {
                    addView(
                        ImageView(context).apply {
                            setImageDrawable(theme.drawable(iconRes))
                            imageTintList = ColorStateList.valueOf(
                                theme.color(R.attr.mdColorPrimary, R.color.md3_primary)
                            )
                            layoutParams = LinearLayout.LayoutParams(theme.dp(18), theme.dp(18))
                                .apply { marginEnd = theme.dp(8) }
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                    )
                }
                addView(TextView(context).apply {
                    text = title
                    M3.style(
                        this, M3.LABEL_LARGE, weight = 500, letterSpacing = 0.05f,
                        color = theme.color(R.attr.mdColorPrimary, R.color.md3_primary)
                    )
                })
            }
        } else {
            null
        }
        headerView?.let {
            contentColumn.addView(
                it,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val sectionRows = ArrayList<RowBinding>(preferences.size)
        // 参考 Gboard：同组共用一张 24dp 圆角卡片，行之间用 1dp 横线分割；
        // 组与组之间是独立卡片，靠分类标题 + 间距区分。
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = theme.rounded(theme.cardColor(), theme.dp(24))
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = theme.dp(12) }
        }
        preferences.forEachIndexed { index, preference ->
            val row = buildRow(preference)
            if (index > 0) {
                val divider = View(context).apply {
                    setBackgroundColor(
                        theme.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(1)
                    ).apply {
                        marginStart = theme.dp(16)
                        marginEnd = theme.dp(16)
                    }
                }
                row.dividerView = divider
                card.addView(divider)
            }
            card.addView(
                row.content,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            sectionRows.add(row)
        }
        contentColumn.addView(card)
        sections.add(SectionBinding(headerView, listOf(card), sectionRows))
        rows.addAll(sectionRows)
    }

    private fun buildRow(preference: Preference): RowBinding {
        val enabled = preference.isEnabled
        val titleColor = theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface)
        val summaryColor = theme.color(
            R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant
        )

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(16), theme.dp(14), theme.dp(16), theme.dp(14))
            minimumHeight = theme.dp(76)
            isClickable = true
            isFocusable = true
            alpha = if (enabled) 1f else DISABLED_ALPHA
            theme.selectableBackground()?.let { setForeground(it) }
        }
        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(context).apply {
            text = preference.title
            setTextColor(titleColor)
            M3.style(this, M3.BODY_LARGE, weight = 500)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val badgeView = badgeTypeFor(preference.key)?.let { createBadgeView(it) }
        val summaryView = TextView(context).apply {
            setTextColor(summaryColor)
            M3.style(this, M3.BODY_MEDIUM, weight = 400, letterSpacing = 0.2f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, theme.dp(2), 0, 0)
        }
        textColumn.addView(titleView)
        badgeView?.let {
            textColumn.addView(
                it,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    // 与标题文字间距 8dp
                    topMargin = theme.dp(8)
                    bottomMargin = theme.dp(2)
                }
            )
        }
        textColumn.addView(summaryView)
        val leadingIconRes = rowIconRes(preference.key.orEmpty())
        var iconView: ImageView? = null
        if (leadingIconRes != 0) {
            val icon = ImageView(context).apply {
                setImageDrawable(theme.drawable(leadingIconRes))
                imageTintList = ColorStateList.valueOf(summaryColor)
                layoutParams = LinearLayout.LayoutParams(theme.dp(24), theme.dp(24))
                    .apply { marginEnd = theme.dp(16) }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            iconView = icon
            content.addView(icon)
        }
        content.addView(textColumn)

        var switchView: M3Switch? = null
        var chevronView: ImageView? = null
        if (preference is TwoStatePreference) {
            val widget = M3Switch(context).apply {
                trackOnColor = theme.switchOnTrack()
                thumbOnColor = theme.switchOnThumb()
                iconOnColor = theme.switchOnIcon()
                trackOffColor = android.graphics.Color.TRANSPARENT
                trackOutlineColor = theme.switchOffOutline()
                thumbOffColor = theme.switchOffThumb()
                iconOffColor = theme.switchOffIcon()
                isChecked = preference.isChecked
                isClickable = false
                isFocusable = false
                isEnabled = enabled
                // M3Switch 自己消费触摸并只改视觉状态；这里把它接回设置项逻辑，
                // 否则点击开关不会写入 Preference（LSPatch 下尤为明显）。
                onCheckedChange = {
                    onRowClick(preference, this)
                }
                layoutParams = LinearLayout.LayoutParams(
                    theme.dp(52), theme.dp(32)
                ).apply { marginStart = theme.dp(12) }
            }
            content.addView(widget)
            switchView = widget
        } else {
            val widget = ImageView(context).apply {
                setImageDrawable(theme.drawable(R.drawable.ic_md3_chevron_right))
                imageTintList = ColorStateList.valueOf(summaryColor)
                layoutParams = LinearLayout.LayoutParams(theme.dp(20), theme.dp(20))
                    .apply { marginStart = theme.dp(8) }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (!enabled) alpha = DISABLED_ALPHA
            }
            content.addView(widget)
            chevronView = widget
        }

        content.setOnClickListener { onRowClick(preference, content) }
        if (!enabled) content.isClickable = false
        return RowBinding(
            preference, content, titleView, badgeView, summaryView, switchView, chevronView,
            iconView
        )
    }

    // ---------------------------------------------------------------- clicks

    private fun onRowClick(preference: Preference, rowView: View) {
        val key = preference.key.orEmpty()
        val type = preference.javaClass.simpleName
        if (!preference.isEnabled) {
            val reason = disabledReason(preference)
            Log.d(
                "MaterialSettings: click key=${key.ifEmpty { "-" }} type=$type " +
                        "via=disabled ok=false reason=$reason"
            )
            Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            when {
                actions.handle(preference) -> logClick(key, type, "material-action", true)
                preference is ListPreference -> showListPreferenceDialog(preference)
                preference is MultiSelectListPreference -> showMultiSelectDialog(preference)
                preference is EditTextPreference -> showEditTextDialog(preference)
                preference is TwoStatePreference -> toggleTwoState(preference, key, type)
                else -> dispatchPlainPreference(preference, key, type)
            }
        } catch (t: Throwable) {
            logClick(key, type, "exception", false, t)
            Log.e(t)
            return
        }
        refresh()
        rowView.postDelayed({ runCatching { refresh() }.onFailure { Log.e("MaterialSettingsDialog: refresh 失败 $it") } }, 350L)
    }

    /** ListPreference：Material 单选对话框，按原逻辑回调 OnPreferenceChangeListener 并写回 value。 */
    private fun showListPreferenceDialog(preference: ListPreference) {
        val key = preference.key.orEmpty()
        val type = preference.javaClass.simpleName
        val entries = preference.entries
        val values = preference.entryValues
        if (entries == null || values == null) {
            logClick(key, type, "material-list", false)
            return
        }
        val checked = preference.findIndexOfValue(preference.value).coerceAtLeast(0)
        dialogFactory.singleChoice(preference.title ?: "", entries.toList(), checked) { index ->
            val newValue = values.getOrNull(index)?.toString()
            if (newValue != null) {
                try {
                    val listener = preference.onPreferenceChangeListener
                    if (listener == null || listener.onPreferenceChange(preference, newValue)) {
                        preference.value = newValue
                        persistPreference(preference)
                        Log.d(
                            "MaterialSettings: click key=$key type=$type " +
                                    "via=material-list-save ok=true value=$newValue"
                        )
                    } else {
                        Log.d(
                            "MaterialSettings: click key=$key type=$type " +
                                    "via=material-list-save ok=false reason=change-listener-rejected"
                        )
                    }
                } catch (t: Throwable) {
                    logClick(key, type, "material-list-save", false, t)
                }
                refresh()
            }
        }
        logClick(key, type, "material-list", true)
    }

    /** MultiSelectListPreference：Material 多选对话框（取消 / 确定 / 可选重置）。 */
    private fun showMultiSelectDialog(preference: MultiSelectListPreference) {
        val key = preference.key.orEmpty()
        val type = preference.javaClass.simpleName
        val entries = preference.entries
        val values = preference.entryValues
        if (entries == null || values == null) {
            logClick(key, type, "material-multi", false)
            return
        }
        val current = preference.values ?: emptySet()
        val checked = values.indices.filter { values[it].toString() in current }.toSet()
        dialogFactory.multiChoice(
            title = preference.title ?: "",
            entries = entries.toList(),
            checkedIndices = checked,
            onConfirm = { selected ->
                val newValues = selected.mapNotNull { values.getOrNull(it)?.toString() }.toSet()
                try {
                    val listener = preference.onPreferenceChangeListener
                    if (listener == null || listener.onPreferenceChange(preference, newValues)) {
                        preference.values = newValues
                        persistPreference(preference)
                        Log.d(
                            "MaterialSettings: click key=$key type=$type " +
                                    "via=material-multi-save ok=true count=${newValues.size}"
                        )
                    }
                } catch (t: Throwable) {
                    logClick(key, type, "material-multi-save", false, t)
                }
                refresh()
            },
            onReset = {
                preference.values = emptySet()
                persistPreference(preference)
                refresh()
            },
        )
        logClick(key, type, "material-multi", true)
    }

    /** EditTextPreference：Material 输入框 + 确定/取消。 */
    private fun showEditTextDialog(preference: EditTextPreference) {
        val key = preference.key.orEmpty()
        val type = preference.javaClass.simpleName
        val inputType = when {
            key.contains("duration") || key.contains("countdown") ->
                InputType.TYPE_CLASS_NUMBER

            else -> InputType.TYPE_CLASS_TEXT
        }
        dialogFactory.input(
            title = preference.title ?: "",
            value = preference.text ?: "",
            inputType = inputType,
        ) { text ->
            try {
                val listener = preference.onPreferenceChangeListener
                if (listener == null || listener.onPreferenceChange(preference, text)) {
                    preference.text = text
                    persistPreference(preference)
                    Log.d("MaterialSettings: click key=$key type=$type via=material-input-save ok=true")
                }
            } catch (t: Throwable) {
                logClick(key, type, "material-input-save", false, t)
            }
            refresh()
        }
        logClick(key, type, "material-input", true)
    }

    /** 开关类：等价 TwoStatePreference#onClick（先问 OnPreferenceChangeListener 再写回）。 */
    private fun toggleTwoState(preference: TwoStatePreference, key: String, type: String) {
        val newValue = !preference.isChecked
        try {
            val listener = preference.onPreferenceChangeListener
            if (listener != null && !listener.onPreferenceChange(preference, newValue)) {
                logClick(key, type, "two-state", false)
                return
            }
            preference.isChecked = newValue
            persistPreference(preference)
            logClick(key, type, "two-state", true)
        } catch (t: Throwable) {
            logClick(key, type, "two-state", false, t)
            Log.e(t)
        }
    }

    /**
     * 普通 Preference：优先调用它注册的 OnPreferenceClickListener（等价平台 onClick 行为），
     * 其次处理 <intent>，最后才回退到反射 performClick()/onClick()。
     */
    private fun dispatchPlainPreference(preference: Preference, key: String, type: String) {
        val listener = preference.onPreferenceClickListener
        if (listener != null) {
            try {
                if (listener.onPreferenceClick(preference)) {
                    logClick(key, type, "click-listener", true)
                    return
                }
            } catch (t: Throwable) {
                logClick(key, type, "click-listener", false, t)
                Log.e(t)
                return
            }
        }
        val intent = preference.intent
        if (intent != null) {
            try {
                hostActivity.startActivity(intent)
                logClick(key, type, "intent", true)
            } catch (t: Throwable) {
                logClick(key, type, "intent", false, t)
            }
            return
        }
        tryPerformClick(preference, key, type)
    }

    private fun tryPerformClick(preference: Preference, key: String, type: String) {
        val performClick = findZeroArgMethod(preference.javaClass, "performClick")
        if (performClick != null) {
            val error = invokeMethod(performClick, preference)
            if (error == null) {
                logClick(key, type, "performClick", true)
                return
            }
            logClick(key, type, "performClick", false, error)
        }
        val onClick = findZeroArgMethod(preference.javaClass, "onClick")
        if (onClick != null) {
            val error = invokeMethod(onClick, preference)
            if (error == null) {
                logClick(key, type, "onClick", true)
                return
            }
            logClick(key, type, "onClick", false, error)
        }
        val listener = preference.onPreferenceClickListener
        if (listener != null) {
            try {
                listener.onPreferenceClick(preference)
                logClick(key, type, "listener-field", true)
            } catch (t: Throwable) {
                logClick(key, type, "listener-field", false, t)
            }
            return
        }
        logClick(key, type, "none", false)
    }

    private fun findZeroArgMethod(clazz: Class<*>, name: String): java.lang.reflect.Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun invokeMethod(method: java.lang.reflect.Method, target: Any): Throwable? = try {
        method.isAccessible = true
        method.invoke(target)
        null
    } catch (t: Throwable) {
        t
    }

    private fun logClick(
        key: String,
        type: String,
        via: String,
        ok: Boolean,
        error: Throwable? = null,
    ) {
        val keyPart = key.ifEmpty { "-" }
        if (ok) {
            Log.d("MaterialSettings: click key=$keyPart type=$type via=$via ok=true")
        } else {
            val errorPart = error?.let { " err=${it.javaClass.simpleName}: ${it.message}" } ?: ""
            Log.e("MaterialSettings: click key=$keyPart type=$type via=$via ok=false$errorPart")
        }
    }

    private fun disabledReason(preference: Preference): String {
        val dependency = preference.dependency
        if (!dependency.isNullOrEmpty()) {
            val dependencyTitle = preferenceScreen.findPreference(dependency)?.title?.toString()
            if (!dependencyTitle.isNullOrEmpty()) {
                return theme.string(R.string.material_settings_enable_first, dependencyTitle)
            }
        }
        val summary = preference.summary?.toString().orEmpty()
        return summary.ifEmpty { theme.string(R.string.material_settings_disabled) }
    }

    // ------------------------------------------------------- 胶囊 Badge / 备注

    /** 胶囊标签类型。优先级：已废弃 > 已知问题 > 未实现 > 实验。 */
    private enum class BadgeType(
        val labelRes: Int,
        val containerAttr: Int,
        val onContainerAttr: Int,
        val containerFallback: Int,
        val onContainerFallback: Int,
    ) {
        EXPERIMENT(
            R.string.material_badge_experimental,
            R.attr.mdColorPrimaryContainer,
            R.attr.mdColorOnPrimaryContainer,
            R.color.md3_primary_container,
            R.color.md3_on_primary_container,
        ),
        KNOWN_ISSUE(
            R.string.material_badge_known_issue,
            R.attr.mdColorWarningContainer,
            R.attr.mdColorOnWarningContainer,
            R.color.md3_warning_container,
            R.color.md3_on_warning_container,
        ),
        DEPRECATED(
            R.string.material_badge_deprecated,
            R.attr.mdColorErrorContainer,
            R.attr.mdColorOnErrorContainer,
            R.color.md3_error_container,
            R.color.md3_on_error_container,
        ),
        UNIMPLEMENTED(
            R.string.material_badge_unimplemented,
            R.attr.mdColorWarningContainer,
            R.attr.mdColorOnWarningContainer,
            R.color.md3_warning_container,
            R.color.md3_on_warning_container,
        ),
    }

    // key -> badge 类型映射（调样式/加标记只改这里）
    private val experimentalKeys = setOf(
        // 粉版 9230300，需按设备、页面与播放器分别验证
        "scale_to_switch_ratio", "mini_follow_full", "mini_subtitle", "mini_danmaku", "disable_auto_next_play",
        "remember_lossless_setting", "prefer_lossless",
        "release_audio_focus", "disable_auto_float", "uid_copy_no_prefix", "switch_dark_dialog",
        "block_home_recent_used", "block_top_activity", "dynamic_no_up_recall", "block_recommend_guidance",
        // 原有实验项
        "info_bottom_tab_entry", "auto_generate_subtitle", "fake_non_multiwindow",
        "force_th_comment", "add_custom_button",
        // 播放器增强（参考包移植，尚待逐项验证）
        "auto_select_ai_subtitle", "remember_playback_speed",
        "disable_segmented_section", "clear_audio", "remove_video_screenshot_watermark",
        "subtitle_import_save", "time_airborne", "sponsor_block",
        // 视频详情页
        "block_fan_guide", "block_activity_label", "block_dm_feedback",
        "relate_keyword_filter", "block_back", "fake_not_in_multi_window",
        // 评论区
        "comment_copy", "comment_copy_enhance", "copy_comment",
        "block_comment_only_at", "block_comment_goods", "block_comment_op_search",
        "block_comment_rating", "block_comment_feedback", "pic_no_fold",
        "block_follow_button",
        // 直播（PR #14 新净化规则；9.23 部分场景已验证）
        "purify_live_popups", "disable_slide_left", "hide_live_banner", "not_suicide",
        // 首页与动态
        "force_tablet_mode", "prefer_video_tab",
        "purify_city", "purify_campus", "filter_apply_to_video",
        "dynamic_rm_cm", "dynamic_rm_story", "filter_dynamic_by_type",
        "block_popular_top_entrance", "block_popular_topic_list", "block_popular_rcmd_up",
        "block_popular_live",
        // AI 字幕翻译（画面渲染尚未最终验证）
        "ai_subtitle_translation",
        // 杂项
        "text_fold",
        "disable_coloros_transitions", "disable_avif",
        "disable_hot_patch",
        // PR #14 WebView 空间净化：9.23 Hilo 预取与旧版 H5 响应分别处理
        "customize_space",
        // PR #14 视频页净化二级菜单（9.23 需实测）
        "purify_video_page", "purify_video_charge", "purify_video_bgm_bar", "purify_video_mention",
        // 本次接线后待实机确认的项
        "follow_button", "prefer_bottom_tab", "filter_popular", "filter_popular_by_keyword",
        "filter_story", "filter_story_by_type", "filter_story_by_keyword",
        "filter_home_recommend_by_type",
    )
    private val knownIssueKeys = emptySet<String>()
    // 已尝试定位/接线但仍未实现的功能（诚实标注为「未实现」）
    private val unimplementedKeys = setOf(
        "old_fav",
        "subtitle_translate_server",
        "trial_vip_quality",
        "force_old_comments", "live_no_block",
        "dynamic_force_old_tab", "add_article_tab", "ignore_blacklist",
        "block_tips", "add_thai_animation", "add_thai_movie",
        "grpc_proxies", "delay_download_modules", "auto_receive_coupon", "enable_doc_provider",
        "disallow_collect_privacy_info", "disable_non_official_alert", "disable_comm_skin",
        "skin",
    )
    private val deprecatedKeys = emptySet<String>()

    private fun badgeTypeFor(key: String?): BadgeType? = when {
        key == null -> null
        key in deprecatedKeys -> BadgeType.DEPRECATED
        key in knownIssueKeys -> BadgeType.KNOWN_ISSUE
        key in unimplementedKeys -> BadgeType.UNIMPLEMENTED
        key in experimentalKeys -> BadgeType.EXPERIMENT
        else -> null
    }

    /** 18dp 高、9dp 圆角、左右 8dp、10sp medium 的胶囊标签。 */
    private fun createBadgeView(type: BadgeType): TextView {
        val container = theme.color(type.containerAttr, type.containerFallback)
        val onContainer = theme.color(type.onContainerAttr, type.onContainerFallback)
        return TextView(context).apply {
            text = theme.string(type.labelRes)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = theme.mediumTypeface()
            setTextColor(onContainer)
            gravity = Gravity.CENTER
            includeFontPadding = false
            minHeight = theme.dp(18)
            minimumHeight = theme.dp(18)
            setPadding(theme.dp(8), 0, theme.dp(8), 0)
            background = theme.rounded(container, theme.dp(9))
        }
    }

    private fun noteRes(key: String?): Int? = when (key) {
        "live_quality", "live_quality_wifi", "live_quality_cell" -> R.string.material_note_live_quality
        "hidden" -> R.string.material_note_hidden_gate
        in unimplementedKeys -> R.string.material_note_unimplemented
        else -> null
    }

    private fun displaySummary(preference: Preference): String {
        val base = summaryText(preference)
        val note = noteRes(preference.key)?.let { theme.string(it) }
        return when {
            note.isNullOrEmpty() -> base
            base.isEmpty() -> note
            else -> "$base\n$note"
        }
    }

    // --------------------------------------------------------------- refresh

    private fun refresh() {
        if (!engineReady || !this::contentColumn.isInitialized) return
        if (flattenPreferences() != lastStructure) {
            val scrollY = scrollView.scrollY
            renderPreferences()
            scrollView.post { scrollView.scrollTo(0, scrollY) }
        } else {
            updateRows()
        }
    }

    private fun updateRows() {
        rows.forEach { row ->
            val preference = row.preference
            row.titleView.text = preference.title
            val summary = displaySummary(preference)
            row.summaryView.text = summary
            row.summaryView.visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
            row.iconView?.let { icon ->
                val res = rowIconRes(preference.key.orEmpty())
                if (res != 0) icon.setImageDrawable(theme.drawable(res))
                icon.imageTintList = ColorStateList.valueOf(
                    theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
            }
            row.switchView?.let { widget ->
                if (preference is TwoStatePreference) {
                    widget.isChecked = preference.isChecked
                }
                widget.isEnabled = preference.isEnabled
            }
            val enabled = preference.isEnabled
            row.content.alpha = if (enabled) 1f else DISABLED_ALPHA
            row.content.isClickable = enabled
            row.chevronView?.alpha = if (enabled) 1f else DISABLED_ALPHA
        }
        applyFilter(searchInput.text?.toString().orEmpty())
    }

    private fun summaryText(preference: Preference): String {
        val base = preference.summary?.toString().orEmpty()
        val extra = when (preference) {
            is ListPreference -> preference.entry?.takeIf { it.isNotEmpty() }
                ?.let { theme.string(R.string.material_settings_current_value, it) }

            is MultiSelectListPreference -> preference.values?.takeIf { it.isNotEmpty() }
                ?.let { theme.string(R.string.material_settings_selected_count, it.size) }

            is EditTextPreference -> preference.text?.takeIf { it.isNotEmpty() }
                ?.let { theme.string(R.string.material_settings_current_value, it) }

            else -> null
        }

        return when {
            extra.isNullOrEmpty() -> base
            base.isEmpty() -> extra
            else -> "$base · $extra"
        }
    }

    /** 显式把编辑后的偏好写回 SharedPreferences。
     *  LSPatch 整合包环境下 PreferenceManager 的自动持久化可能不生效，这里兜底。 */
    private fun persistPreference(p: Preference) {
        val key = p.key ?: return
        val editor = p.sharedPreferences?.edit() ?: return
        when (p) {
            is TwoStatePreference -> editor.putBoolean(key, p.isChecked)
            is ListPreference -> p.value?.let { editor.putString(key, it) }
            is MultiSelectListPreference -> editor.putStringSet(key, p.values.toSet())
            is EditTextPreference -> p.text?.let { editor.putString(key, it) }
        }
        editor.apply()
    }

    private fun applyFilter(rawQuery: String) {
        val query = rawQuery.trim()
        var anyVisible = false
        sections.forEach { section ->
            var sectionVisible = false
            var previousVisible = false
            section.rows.forEach { row ->
                val badgeText =
                    badgeTypeFor(row.preference.key)?.let { theme.string(it.labelRes) } ?: ""
                val searchText =
                    "${row.preference.title?.toString().orEmpty()} $badgeText " +
                            displaySummary(row.preference)
                val matched = query.isEmpty() || searchText.contains(query, ignoreCase = true) ||
                        row.preference.key?.contains(query, ignoreCase = true) == true
                row.content.visibility = if (matched) View.VISIBLE else View.GONE
                row.dividerView?.visibility =
                    if (matched && previousVisible) View.VISIBLE else View.GONE
                if (matched) {
                    sectionVisible = true
                    previousVisible = true
                }
            }
            section.headerView?.visibility = if (sectionVisible) View.VISIBLE else View.GONE
            section.cardViews.forEach {
                it.visibility = if (sectionVisible) View.VISIBLE else View.GONE
            }
            if (sectionVisible) anyVisible = true
        }
        emptyView.visibility = if (anyVisible) View.GONE else View.VISIBLE
    }

    private fun flattenPreferences(): List<Preference> {
        if (!this::preferenceScreen.isInitialized) return emptyList()
        val result = ArrayList<Preference>()
        for (i in 0 until preferenceScreen.preferenceCount) {
            val preference = preferenceScreen.getPreference(i) ?: continue
            result.add(preference)
            if (preference is PreferenceGroup) {
                for (j in 0 until preference.preferenceCount) {
                    preference.getPreference(j)?.let { result.add(it) }
                }
            }
        }
        return result
    }

    // --------------------------------------------------------------- footer

    private fun onRestartClicked() {
        runCatching {
            SettingDialog.savePreferenceManager(preferenceFragment.preferenceManager)
        }.onFailure { Log.e(it) }
        hideKeyboard()
        SettingDialog.restartApplication(hostActivity)
    }

    private fun hideKeyboard() {
        runCatching {
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && engineReady && this::contentColumn.isInitialized) {
            contentColumn.post { refresh() }
        }
    }

    private class RowBinding(
        val preference: Preference,
        val content: LinearLayout,
        val titleView: TextView,
        val badgeView: TextView?,
        val summaryView: TextView,
        val switchView: M3Switch?,
        val chevronView: ImageView?,
        val iconView: ImageView?,
    ) {
        var dividerView: View? = null
    }

    private class SectionBinding(
        val headerView: View?,
        val cardViews: List<LinearLayout>,
        val rows: List<RowBinding>,
    )

    /** 页面底色：解析失败时按深浅色回退。 */
    private fun safeSurface(): Int {
        val resolved = theme.color(R.attr.mdColorSurface, R.color.md3_surface)
        if (resolved != 0 && android.graphics.Color.alpha(resolved) != 0) return resolved
        val night = (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) 0xFF141218.toInt() else 0xFFFEF7FF.toInt()
    }

    /** 卡片容器色：解析失败时按深浅色回退，避免切换主题后出现白/透明卡片。 */
    private fun safeSurfaceContainer(): Int {
        val resolved = theme.color(
            R.attr.mdColorSurfaceContainer, R.color.md3_surface_container
        )
        if (resolved != 0 && android.graphics.Color.alpha(resolved) != 0) return resolved
        val night = (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) 0xFF211F26.toInt() else 0xFFF3EDF7.toInt()
    }

    private fun sectionIconRes(title: String): Int = when {
        title.contains("解锁") || title.contains("降级") -> R.drawable.ic_m3_lock
        title.contains("播放") || title.contains("画质") -> R.drawable.ic_m3_speed
        title.contains("美化") || title.contains("界面") -> R.drawable.ic_m3_palette
        title.contains("过滤") -> R.drawable.ic_m3_filter
        title.contains("备份") -> R.drawable.ic_m3_backup
        title.contains("高级") -> R.drawable.ic_m3_tune
        title.contains("设置") -> R.drawable.ic_m3_settings
        title.contains("关于") -> R.drawable.ic_m3_info
        else -> 0
    }

    private fun rowIconRes(key: String): Int {
        val designed = SettingIcons.res(key)
        if (designed != 0) return designed
        return when {
        key.startsWith("main_func") -> R.drawable.ic_m3_lock
        key.startsWith("custom_server") || key.startsWith("customize_accessKey") -> R.drawable.ic_m3_lock
        key.startsWith("upos") || key.startsWith("test_upos") || key.startsWith("force_upos") -> R.drawable.ic_m3_speed
        key.startsWith("block_pcdn") -> R.drawable.ic_m3_block
        key.startsWith("half_screen") || key.startsWith("full_screen") || key.startsWith("live_quality") -> R.drawable.ic_m3_speed
        key.startsWith("default_speed") || key.startsWith("long_press_speed") -> R.drawable.ic_m3_speed
        key.startsWith("custom_subtitle") || key.startsWith("auto_generate_subtitle") -> R.drawable.ic_m3_subtitles
        key.startsWith("custom_theme") || key.startsWith("theme_") -> R.drawable.ic_m3_palette
        key.startsWith("purify") || key.startsWith("customize_") || key.startsWith("keywords_") -> R.drawable.ic_m3_filter
        key.startsWith("pref_backup") || key.startsWith("backup") -> R.drawable.ic_m3_backup
        key.startsWith("share_log") || key.startsWith("save_log") -> R.drawable.ic_m3_save
        key.startsWith("show_info") -> R.drawable.ic_m3_info
        key.startsWith("danmaku_filter") -> R.drawable.ic_m3_filter_list
        key.startsWith("author") -> R.drawable.ic_m3_info
        key.startsWith("update") || key.startsWith("version") -> R.drawable.ic_m3_update
        key.startsWith("help") -> R.drawable.ic_m3_info
        key.startsWith("github") -> R.drawable.ic_m3_open
        key.startsWith("author") || key.startsWith("help") || key.startsWith("tg") ||
                key.startsWith("group") || key.startsWith("support") -> R.drawable.ic_m3_info
        key.startsWith("custom_link") || key.startsWith("customize_accessKey") -> R.drawable.ic_m3_open
        key.startsWith("teenagers") || key.startsWith("disable_") -> R.drawable.ic_m3_block
        key.startsWith("allow_") || key.startsWith("fix_download") || key.startsWith("add_") -> R.drawable.ic_m3_download
        key.startsWith("play_") || key.startsWith("forbid_") || key.startsWith("replace_") -> R.drawable.ic_m3_play
        key.startsWith("customize_") || key.startsWith("keyword") -> R.drawable.ic_m3_widgets
        key.startsWith("hide_") -> R.drawable.ic_m3_visibility
        key.startsWith("ai_") -> R.drawable.ic_m3_info
        key.startsWith("show_") -> R.drawable.ic_m3_visibility
        key.startsWith("search_") -> R.drawable.ic_m3_filter_list
        else -> R.drawable.ic_m3_tune
    }

    }

    override fun dismiss() {
        runCatching { me.iacn.biliroaming.ThemeSync.send(hostActivity) }
        super.dismiss()
    }
}
