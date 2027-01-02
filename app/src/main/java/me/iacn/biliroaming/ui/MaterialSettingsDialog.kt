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
import me.iacn.biliroaming.utils.SponsorSegments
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
    private var homeTop: LinearLayout? = null
    private var mainFuncRow: RowBinding? = null
    private lateinit var menu: LinearLayout
    private lateinit var pageTitle: TextView
    private lateinit var navigateUp: ImageView
    private var page: String? = null
    private var homeY = 0
    private var categoryY = 0
    private var subPage: String? = null
    private val subTiles = linkedMapOf<Pair<String, String>, View>()
    private val mergedTerms = mutableMapOf<String, String>()
    private var lastQuery = ""

    override fun onBackPressed() {
        when {
            searchInput.text.isNotEmpty() -> searchInput.setText("")
            subPage != null -> {
                subPage = null
                applyFilter("")
                scrollView.post { scrollView.scrollTo(0, categoryY) }
            }
            page != null -> {
                page = null
                applyFilter("")
                scrollView.post { scrollView.scrollTo(0, homeY) }
            }
            else -> super.onBackPressed()
        }
    }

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
        pageTitle = title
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

        navigateUp = ImageView(context).apply {
            setImageDrawable(theme.drawable(R.drawable.ic_md3_chevron_right))
            rotation = 180f
            imageTintList = ColorStateList.valueOf(theme.color(R.attr.mdColorPrimary, R.color.md3_primary))
            contentDescription = theme.string(R.string.material_settings_back)
            theme.selectableBackground(borderless = true)?.let { setBackground(it) }
            setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
            setOnClickListener { onBackPressed() }
        }
        topRow.addView(navigateUp, LinearLayout.LayoutParams(theme.dp(48), theme.dp(48)))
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
            hint = "搜索全部设置，如倍速、空降、缓存"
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
            md3Button(theme.string(R.string.material_settings_back), filled = false) { onBackPressed() }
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
                minimumHeight = theme.dp(40)
                setPadding(0, theme.dp(6), 0, 0)
                setOnClickListener { preferenceFragment.handleVersionTap() }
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
        homeTop = null
        mainFuncRow = null

        val groups = linkedMapOf<Pair<String, String>, MutableList<Preference>>()
        subTiles.clear()
        mergedTerms.clear()
        // 只合并展示入口，保留原 Preference、别名同步和旧版本回退。
        val destinations = mapOf(
            "home_filter" to listOf("filter_popular", "filter_popular_by_keyword", "filter_story",
                "filter_story_by_type", "filter_story_by_keyword", "filter_home_recommend_by_type",
                "relate_keyword_filter", "block_popular_top_entrance", "block_popular_topic_list",
                "block_popular_rcmd_up"),
            "customize_dynamic" to listOf("filter_dynamic_by_type", "prefer_video_tab",
                "filter_apply_to_video", "purify_city", "purify_campus"),
            "filter_comment" to listOf("block_comment_only_at"),
            "customize_bottom_bar" to listOf("prefer_bottom_tab"),
            "fake_non_multiwindow" to listOf("fake_not_in_multi_window")
        ).filterKeys { preferenceScreen.findPreference(it) != null }
        fun collect(title: String, pref: Preference) {
            val k = pref.key.orEmpty()
            // 「启用模块功能」固定展示在一级菜单最顶部，不再进入二级菜单和分类搜索
            if (k == "main_func") return
            val target = destinations.entries.firstOrNull { k in it.value }?.key
            if (target != null) {
                mergedTerms[target] = mergedTerms[target].orEmpty() + " $k ${pref.title?.toString().orEmpty()} ${pref.summary?.toString().orEmpty()}"
                return
            }
            val group = when {
                k.startsWith("full_screen_quality_") || k.startsWith("half_screen_quality_") ||
                    k == "video_codec" || k == "mini_follow_full" -> "播放与画质" to "视频清晰度"
                k == "home_filter" || k == "block_popular_live" -> "首页与动态" to "推荐与热门过滤"
                k.startsWith("ai_video_filter") -> "字幕、弹幕与 AI" to "AI 视频过滤"
                k.startsWith("ai_") -> "字幕、弹幕与 AI" to "AI 服务与字幕翻译"
                k.startsWith("add_thai") || k in listOf("add_korea", "add_bangumi", "add_movie",
                    "search_area_movie", "search_area_bangumi") -> "网络与地区" to "地区与搜索"
                k.contains("splash") && title == theme.string(R.string.beautify_category) ->
                    "界面与个人页" to "启动画面"
                k.contains("theme") || k == "display_size" -> "界面与个人页" to "主题与显示"
                k in listOf("block_update", "custom_update", "disable_hot_patch", "block_modules",
                    "delay_download_modules") -> "高级设置" to "更新与模块"
                k in listOf("copy_comment", "comment_copy", "comment_copy_enhance", "time_airborne",
                    "unlock_gif", "pic_no_fold", "show_sex", "force_old_comments") -> "视频详情与评论" to "评论阅读与复制"
                k in listOf("filter_comment", "block_comment_only_at") || k.startsWith("block_comment_") ->
                    "视频详情与评论" to "评论过滤"
                k.startsWith("sponsor_") -> "视频详情与评论" to "空降助手 · SponsorBlock"
                k == "number_format" -> "直播" to "直播与空间数据"
                k.startsWith("live_quality") || k == "live_codec" -> "直播" to "直播画质"
                k.contains("subtitle") && !k.startsWith("ai_") -> "字幕、弹幕与 AI" to "字幕工具"
                k.contains("danmaku") || k == "disable_vip_dm_colorful" -> "字幕、弹幕与 AI" to "弹幕"
                k in listOf("save_log", "share_log", "show_info") -> "数据与维护" to "诊断日志"
                k in listOf("upos_host", "test_upos", "force_upos", "block_pcdn") -> "网络与地区" to "播放线路与 CDN"
                k.contains("speed") || k == "forbid_player_long_click_accelerate" -> "播放与画质" to "倍速与长按"
                k.contains("lossless") || k.contains("audio") -> "播放与画质" to "音质与声音"
                k.startsWith("dynamic_") || k in listOf("customize_dynamic", "filter_dynamic_by_type", "prefer_video_tab") -> "首页与动态" to "动态"
                k.contains("popular") -> "首页与动态" to "热门"
                k.startsWith("drawer") || k.contains("_drawer") || k == "customize_bottom_bar" -> "界面与个人页" to "侧栏与导航"
                k == "remove_vip_section" || k == "vip_section_pull_up" -> "界面与个人页" to "我的页面"
                else -> when (title) {
                    theme.string(R.string.main_category) -> "网络与地区" to title
                    theme.string(R.string.cdn_category) -> "播放与画质" to theme.string(R.string.category_player_enhance)
                    theme.string(R.string.category_player_enhance) -> "播放与画质" to title
                    theme.string(R.string.category_video_detail), theme.string(R.string.category_comment) -> "视频详情与评论" to title
                    theme.string(R.string.category_live) -> "直播" to "直播间与手势"
                    theme.string(R.string.category_home_dynamic) -> "首页与动态" to "首页推荐"
                    theme.string(R.string.ai_category_title) -> "字幕、弹幕与 AI" to title
                    theme.string(R.string.filter_category), theme.string(R.string.category_search_space) -> "内容过滤与搜索" to title
                    theme.string(R.string.beautify_category), theme.string(R.string.category_mine) -> "界面与个人页" to title
                    theme.string(R.string.pref_backup), theme.string(R.string.about) -> "数据与维护" to title
                    else -> "高级设置" to title.ifBlank { "其他" }
                }
            }
            groups.getOrPut(group) { arrayListOf() }.add(pref)
        }
        for (i in 0 until preferenceScreen.preferenceCount) {
            val p = preferenceScreen.getPreference(i) ?: continue
            if (p is PreferenceCategory) {
                for (j in 0 until p.preferenceCount) collect(p.title.toString(), p.getPreference(j))
            } else collect("", p)
        }
        menu = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        // 一级菜单顶部：固定放置「启用模块功能」开关（位于「播放与画质」之上）
        val homeTopContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        homeTop = homeTopContainer
        contentColumn.addView(homeTopContainer)
        preferenceScreen.findPreference("main_func")?.let { mainFunc ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = theme.rounded(theme.cardColor(), theme.dp(20))
                clipToOutline = true
            }
            val row = buildRow(mainFunc)
            card.addView(
                row.content,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            homeTopContainer.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = theme.dp(8) }
            )
            rows.add(row)
            mainFuncRow = row
        }
        contentColumn.addView(menu)
        val pages = linkedMapOf(
            "播放与画质" to "清晰度、长按倍速、音质、播放器手势",
            "视频详情与评论" to "空降服务器、赞助片段、视频净化、评论复制",
            "字幕、弹幕与 AI" to "导入字幕、AI 翻译、弹幕过滤",
            "首页与动态" to "推荐、热门、动态、自动刷新",
            "直播" to "画质、弹窗净化、人数与空间粉丝数",
            "内容过滤与搜索" to "广告、搜索、空间、分享",
            "界面与个人页" to "主题、侧栏、底部导航、我的页面",
            "网络与地区" to "CDN、PCDN、地区及代理设置",
            "数据与维护" to "导出缓存、备份与恢复、日志、关于",
            "高级设置" to "更新、模块、兼容性与其他选项"
        )
        val available = groups.keys.map { it.first }.toSet()
        if (page !in available) page = null
        fun addTile(name: String, hint: String, parent: String? = null) {
            val tile = dialogFactory.createRow(context, theme)
            tile.background = theme.rounded(theme.cardColor(), theme.dp(20))
            tile.minimumHeight = theme.dp(72)
            val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(TextView(context).apply {
                text = name
                setTextColor(theme.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                textSize = 17f
            })
            labels.addView(TextView(context).apply {
                text = hint
                setPadding(0, theme.dp(3), 0, 0)
                setTextColor(theme.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
                textSize = 13f
            })
            tile.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            tile.addView(ImageView(context).apply {
                setImageDrawable(theme.drawable(R.drawable.ic_md3_chevron_right))
                imageTintList = ColorStateList.valueOf(theme.color(R.attr.mdColorPrimary, R.color.md3_primary))
            }, LinearLayout.LayoutParams(theme.dp(22), theme.dp(22)))
            tile.setOnClickListener {
                if (parent == null) {
                    homeY = scrollView.scrollY
                    page = name
                } else {
                    categoryY = scrollView.scrollY
                    subPage = name
                }
                applyFilter("")
                scrollView.scrollTo(0, 0)
            }
            if (parent != null) subTiles[parent to name] = tile
            val container = if (parent == null) menu else contentColumn
            container.addView(tile, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(8) })
        }
        for ((name, hint) in pages) if (name in available) addTile(name, hint)
        val nested = linkedMapOf(
            "视频清晰度" to "全屏、小窗 · Wi-Fi 与移动网络",
            "倍速与长按" to "默认倍速、长按加速、记忆倍速",
            "音质与声音" to "无损音质、音频焦点",
            theme.string(R.string.category_player_enhance) to "小窗播放、自动连播、双指缩放",
            "评论阅读与复制" to "自由复制、时间点空降、图片与 GIF",
            "评论过滤" to "关键词、仅 @ 评论、商品与评分",
            "字幕工具" to "样式、导入与保存、自动选择",
            "AI 服务与字幕翻译" to "服务地址、模型、提示词与连接测试",
            "AI 视频过滤" to "严格模式、提示词、清理缓存",
            "首页推荐" to "首页标签、推荐样式、自动刷新",
            "动态" to "净化动态、默认标签、内容过滤",
            "侧栏与导航" to "侧栏样式、红点、底部导航",
            "主题与显示" to "主题颜色、取色、显示大小",
            "启动画面" to "启动图、标志与全屏显示",
            "地区与搜索" to "番剧、电影与地区分页",
            "更新与模块" to "客户端更新、热修复、模块下载",
            "诊断日志" to "保存、分享日志与调试信息",
            theme.string(R.string.about) to "版本、帮助与支持"
        )
        for ((name, hint) in nested) {
            for ((group, items) in groups) {
                if (group.second == name && items.size > 1) addTile(name, hint, group.first)
            }
        }
        if (subPage != null && (page.orEmpty() to subPage.orEmpty()) !in subTiles) subPage = null
        for ((group, items) in groups.entries.sortedBy {
            when (it.key.second) {
                "空降助手 · SponsorBlock", "倍速与长按", "字幕工具" -> 0
                theme.string(R.string.category_comment), "诊断日志" -> 2
                else -> 1
            }
        }) addSection(group.first, group.second, items)

        lastStructure = flattenPreferences()
        emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        updateRows()
    }

    private fun addSection(pageName: String, title: String, preferences: List<Preference>) {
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
        sections.add(SectionBinding(pageName, title, headerView, listOf(card), sectionRows))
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
            setSingleLine(false)
        }
        val badgeView = badgeTypeFor(preference.key)?.let { createBadgeView(it) }
        val summaryView = TextView(context).apply {
            setTextColor(summaryColor)
            M3.style(this, M3.BODY_MEDIUM, weight = 400, letterSpacing = 0.2f)
            setSingleLine(false)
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
                key == "sponsor_server" && preference is EditTextPreference -> showSponsorServer(preference)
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
    private fun showSponsorServer(pref: EditTextPreference) {
        val default = SponsorSegments.DEFAULT
        val current = pref.text.orEmpty().ifBlank { default }
        val shell = dialogFactory.createScaffold("空降服务器")
        val ctx = shell.dialog.context
        val list = dialogFactory.createListContainer(ctx, shell.t)
        fun item(label: String): TextView {
            val row = dialogFactory.createRow(ctx, shell.t)
            list.addView(row)
            return dialogFactory.createLabel(ctx, shell.t, label).also { row.addView(it) }
        }
        fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        fun save(url: String) {
            pref.text = url
            persistPreference(pref)
            shell.dialog.dismiss()
            refresh()
            toast("已保存，重新打开视频生效")
        }
        (item("自定义 HTTPS 地址").parent as View).setOnClickListener {
            dialogFactory.input("服务器地址（不含 /api）", current,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) { raw ->
                val url = SponsorSegments.normalize(raw)
                if (url == null || url.endsWith("/api", true))
                    toast("请填写 HTTPS 基础地址，不含账号、参数或 /api")
                else save(url)
            }
        }
        val label = item("查询官方节点列表")
        val query = label.parent as LinearLayout
        val spinner = android.widget.ProgressBar(ctx).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        query.addView(spinner, LinearLayout.LayoutParams(theme.dp(22), theme.dp(22)))
        val speed = item("测试默认与官方节点 · 延迟和成功率")
        val speedRow = speed.parent as LinearLayout
        val progress = android.widget.ProgressBar(ctx).apply { visibility = View.GONE }
        speedRow.addView(progress, LinearLayout.LayoutParams(theme.dp(22), theme.dp(22)))
        var known = emptyList<String>()
        fun lookup(test: Boolean) {
            query.isEnabled = false
            speedRow.isEnabled = false
            val indicator = if (test) progress else spinner
            val status = if (test) speed else label
            val original = status.text
            status.text = "正在查询官方节点…"
            indicator.visibility = View.VISIBLE
            val ui = android.os.Handler(android.os.Looper.getMainLooper())
            kotlin.concurrent.thread(name = "BR-nodes", isDaemon = true) {
                val nodes = runCatching { SponsorSegments.officialNodes() }.getOrNull().orEmpty()
                ui.post {
                    if (!shell.dialog.isShowing || hostActivity.isFinishing || hostActivity.isDestroyed) return@post
                    query.isEnabled = true
                    speedRow.isEnabled = true
                    indicator.visibility = View.GONE
                    status.text = original
                    if (nodes.isNotEmpty()) known = nodes
                    if (test) {
                        if (nodes.isEmpty()) toast(if (known.isEmpty()) "列表不可用，仅测默认节点" else "使用上次查询的列表")
                        if (shell.dialog.window?.decorView?.hasWindowFocus() == true)
                            showNodeTest((listOf(default) + known).distinct(), current, ::save)
                        return@post
                    }
                    label.text = if (nodes.isEmpty()) "查询失败，点击重试" else "查询官方节点列表"
                    if (nodes.isNotEmpty() && shell.dialog.window?.decorView?.hasWindowFocus() == true)
                        dialogFactory.singleChoice("选择官方节点", nodes, nodes.indexOf(current)) { index ->
                            nodes.getOrNull(index)?.let { save(it) }
                        }
                }
            }
        }
        query.setOnClickListener { lookup(false) }
        speedRow.setOnClickListener { lookup(true) }
        (item("恢复默认：$default").parent as View).setOnClickListener { save(default) }
        shell.addListContent(list)
        shell.addButtons("取消", { shell.dialog.dismiss() })
        shell.show()
    }

    private fun showNodeTest(nodes: List<String>, current: String, save: (String) -> Unit) {
        val shell = dialogFactory.createScaffold("空降节点测速")
        val ctx = shell.dialog.context
        val list = dialogFactory.createListContainer(ctx, shell.t)
        val ui = android.os.Handler(android.os.Looper.getMainLooper())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val count = SponsorSegments.SAMPLES
        var completed = 0
        val note = dialogFactory.createLabel(ctx, shell.t, "").apply {
            textSize = 13f
            setPadding(theme.dp(20), theme.dp(12), theme.dp(20), theme.dp(8))
        }
        list.addView(note, LinearLayout.LayoutParams(-1, -2))
        fun update() {
            val state = if (completed == nodes.size) "已完成" else "测速中"
            note.text = "$state $completed/${nodes.size} · 每站 $count 次 HTTPS 请求\n延迟取成功请求的中位数。点击可用节点可切换服务器。"
        }
        update()
        val jobs = nodes.map { server ->
            val row = dialogFactory.createRow(ctx, shell.t)
            val tag = listOfNotNull(if (server == SponsorSegments.DEFAULT) "默认" else null,
                if (server == current) "当前" else null).joinToString(" · ")
            val name = server.removePrefix("https://") + if (tag.isEmpty()) "" else "（$tag）"
            val text = dialogFactory.createLabel(ctx, shell.t, "$name\n等待测速…").apply { textSize = 15f }
            row.addView(text)
            list.addView(row)
            row.isEnabled = false
            row.setOnClickListener {
                dialogFactory.singleChoice("使用该空降服务器？", listOf(server), -1) {
                    shell.dialog.dismiss()
                    save(server)
                }
            }
            Runnable {
                val samples = mutableListOf<Long?>()
                repeat(count) { i ->
                    if (pool.isShutdown) return@Runnable
                    ui.post { if (!pool.isShutdown) text.text = "$name\n正在测试 ${i + 1}/$count …" }
                    samples.add(SponsorSegments.probe(server))
                }
                ui.post {
                    if (pool.isShutdown || !shell.dialog.isShowing) return@post
                    text.text = "$name\n${SponsorSegments.stats(samples)}"
                    row.isEnabled = samples.any { it != null }
                    completed++
                    update()
                }
            }
        }
        shell.addListContent(list)
        shell.addButtons("返回", { shell.dialog.dismiss() })
        shell.dialog.setOnDismissListener { pool.shutdownNow() }
        shell.show()
        jobs.forEach { pool.execute(it) }
    }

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
        "trial_unified_mode", "trial_legacy_cache",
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
        // 直播间「更多选项 → 统计信息」实时统计面板
        "live_stats",
        // 直播间自由切换全屏朝向（系统横竖屏锁定时）
        "live_free_fullscreen_orientation",
        // 视频页「更多选项 → 统计信息」实时统计面板
        "video_stats",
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
        // 出差账号空间页修复
        "space_limited_fallback",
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
        when (preference.key) {
            "home_filter" -> return "热门顶部入口、话题、推荐关注、关键词及关联视频过滤"
            "customize_dynamic" -> return "类型与关键词、同城与校园、默认视频标签及过滤范围"
        }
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
                ?.let { if (preference.key == "sponsor_server") it.removePrefix("https://") else it }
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
        if (!::menu.isInitialized) return
        val query = rawQuery.trim()
        if (query != lastQuery) scrollView.scrollTo(0, 0)
        lastQuery = query
        val home = query.isEmpty() && page == null
        navigateUp.visibility = if (home) View.GONE else View.VISIBLE
        menu.visibility = if (home) View.VISIBLE else View.GONE
        pageTitle.text = if (query.isNotEmpty()) "搜索全部设置" else subPage ?: page ?: theme.string(R.string.material_settings_title)
        val mainFuncMatched = query.isNotEmpty() && mainFuncRow?.let { row ->
            val badgeText =
                badgeTypeFor(row.preference.key)?.let { theme.string(it.labelRes) } ?: ""
            ("${row.preference.title?.toString().orEmpty()} $badgeText " +
                    "${displaySummary(row.preference)} ${row.preference.key}").contains(query, true)
        } == true
        homeTop?.visibility = if (home || mainFuncMatched) View.VISIBLE else View.GONE
        var anyVisible = home || mainFuncMatched
        subTiles.forEach { (group, tile) ->
            val visible = query.isEmpty() && page == group.first && subPage == null
            tile.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) anyVisible = true
        }
        sections.forEach { section ->
            val nested = (section.pageName to section.title) in subTiles
            val inScope = page == section.pageName && (if (nested) subPage == section.title else subPage == null)
            if (query.isEmpty() && !inScope) {
                section.headerView?.visibility = View.GONE
                section.cardViews.forEach { it.visibility = View.GONE }
                return@forEach
            }
            var sectionVisible = false
            var previousVisible = false
            section.rows.forEach { row ->
                val badgeText =
                    badgeTypeFor(row.preference.key)?.let { theme.string(it.labelRes) } ?: ""
                val searchText =
                    "${row.preference.title?.toString().orEmpty()} $badgeText " +
                            displaySummary(row.preference) + " " + mergedTerms[row.preference.key].orEmpty()
                val aliases = when (row.preference.key) {
                    "sponsor_server" -> "空降助手 BiliFlashDrop SponsorBlock bsb 节点 测速 延迟 丢包率 失败率 成功率"
                    "sponsor_block" -> "空降助手 BiliFlashDrop SponsorBlock 赞助 广告跳过 bsb 节点"
                    "export_video" -> "缓存导出 MP4 合并"
                    "long_press_speed" -> "长按加速 倍速 300%"
                    "unlock_high_fps_speed" -> "高帧率 60帧 120帧 3倍速 长按 倍速 限制"
                    else -> ""
                }
                val matched = query.isEmpty() ||
                    "$searchText ${row.preference.key} ${section.title} ${section.pageName} $aliases".contains(query, true)
                row.content.visibility = if (matched) View.VISIBLE else View.GONE
                row.dividerView?.visibility =
                    if (matched && previousVisible) View.VISIBLE else View.GONE
                if (matched) {
                    sectionVisible = true
                    previousVisible = true
                }
            }
            section.headerView?.visibility = if (sectionVisible && (query.isNotEmpty() || subPage == null)) View.VISIBLE else View.GONE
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
        val pageName: String,
        val title: String,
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
        key.startsWith("half_screen") || key.startsWith("full_screen") || key.startsWith("live_quality") ||
            key.startsWith("video_codec") || key.startsWith("live_codec") -> R.drawable.ic_m3_speed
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
