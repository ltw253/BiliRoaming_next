@file:Suppress("DEPRECATION")

package me.iacn.biliroaming.ui

import android.content.Context
import android.content.SharedPreferences
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.migrateHomeFilterPrefsIfNeeded

/**
 * Material 版「关键词 / 规则列表编辑器」组件。
 *
 * 结构：分区卡片（mdColorSurfaceContainer，16dp 圆角）
 *   ├─ 标题 +（可选）正则模式开关
 *   ├─ 添加输入行（输入框 + 「添加」按钮，回车也可添加）
 *   └─ 条目列表（每项：关键词 +（正则模式时）「正则」副标题 + 删除图标）
 */
internal class MaterialKeywordGroup(
    private val context: Context,
    private val t: MaterialThemeHelper,
    private val factory: MaterialDialogFactory,
    title: CharSequence,
    private val showRegex: Boolean,
    private val inputType: Int = InputType.TYPE_CLASS_TEXT,
) {
    val view: LinearLayout
    private val values = LinkedHashSet<String>()
    private val entriesContainer: LinearLayout
    private val emptyView: TextView
    private val addInput: EditText
    private var regexSwitch: M3Switch? = null

    init {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = t.rounded(
                t.color(R.attr.mdColorSurfaceContainer, R.color.md3_surface_container),
                t.dp(16)
            )
            setPadding(t.dp(16), t.dp(12), t.dp(16), t.dp(12))
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = t.dp(12) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = showRegex
            isFocusable = showRegex
        }
        header.addView(
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = t.mediumTypeface()
                setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        if (showRegex) {
            header.addView(
                TextView(context).apply {
                    text = factory.string(R.string.regex_mode)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(
                        t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                    )
                    setPadding(0, 0, t.dp(8), 0)
                }
            )
            val switcher = M3Switch(context).apply {
                trackOnColor = t.switchOnTrack()
                thumbOnColor = t.switchOnThumb()
                iconOnColor = t.switchOnIcon()
                trackOffColor = android.graphics.Color.TRANSPARENT
                trackOutlineColor = t.switchOffOutline()
                thumbOffColor = t.switchOffThumb()
                iconOffColor = t.switchOffIcon()
                isChecked = false
                isClickable = false
                isFocusable = false
            }
            regexSwitch = switcher
            header.addView(switcher)
            header.setOnClickListener {
                switcher.isChecked = !switcher.isChecked
                rebuildEntries()
            }
        }
        card.addView(header)

        val addRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, t.dp(8), 0, t.dp(4))
        }
        addInput = EditText(context).apply {
            hint = factory.string(R.string.material_filter_add_hint)
            setSingleLine(true)
            this.inputType = inputType
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            setHintTextColor(
                t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            background = t.outlined(
                t.color(R.attr.mdColorSurfaceContainerHigh, R.color.md3_surface_container_high),
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant),
                t.dp(1),
                t.dp(10)
            )
            setPadding(t.dp(12), t.dp(8), t.dp(12), t.dp(8))
            minimumHeight = t.dp(40)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { v, _, _ ->
                addCurrentKeyword()
                if (v is EditText) v.text?.clear()
                true
            }
        }
        val addButton = TextView(context).apply {
            text = factory.string(R.string.material_filter_add)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = t.mediumTypeface()
            setTextColor(t.color(R.attr.mdColorPrimary, R.color.md3_primary))
            setPadding(t.dp(12), t.dp(10), t.dp(4), t.dp(10))
            minimumHeight = t.dp(40)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            t.selectableBackground(borderless = true)?.let { setForeground(it) }
            setOnClickListener { addCurrentKeyword() }
        }
        addRow.addView(addInput)
        addRow.addView(addButton)
        card.addView(addRow)

        entriesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        card.addView(entriesContainer)
        emptyView = TextView(context).apply {
            text = factory.string(R.string.material_filter_empty)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(
                t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            setPadding(0, t.dp(6), 0, t.dp(2))
        }
        card.addView(emptyView)
        view = card
        rebuildEntries()
    }

    fun getKeywords(): Set<String> = LinkedHashSet(values)

    fun setKeywords(keywords: Iterable<String>) {
        values.clear()
        keywords.map { it.trim() }.filter { it.isNotEmpty() }.forEach { values.add(it) }
        rebuildEntries()
    }

    fun isRegexEnabled(): Boolean = regexSwitch?.isChecked == true

    fun setRegexEnabled(enabled: Boolean) {
        if (regexSwitch == null) return
        if (regexSwitch?.isChecked == enabled) return
        regexSwitch?.isChecked = enabled
        // 正则开关会改变条目副标题（“正则”标记），需要重建条目
        rebuildEntries()
    }

    fun reset() {
        values.clear()
        addInput.setText("")
        setRegexEnabled(false)
        rebuildEntries()
    }

    private fun addCurrentKeyword() {
        val keyword = addInput.text?.toString()?.trim().orEmpty()
        if (keyword.isEmpty()) return
        if (values.add(keyword)) {
            addInput.setText("")
            rebuildEntries()
        }
    }

    private fun rebuildEntries() {
        entriesContainer.removeAllViews()
        emptyView.visibility = if (values.isEmpty()) View.VISIBLE else View.GONE
        values.forEachIndexed { index, keyword ->
            if (index > 0) entriesContainer.addView(divider())
            entriesContainer.addView(buildEntryRow(keyword))
        }
    }

    private fun buildEntryRow(keyword: String): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, t.dp(4), 0, t.dp(4))
            minimumHeight = t.dp(40)
            clipChildren = false
            clipToPadding = false
        }
        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textColumn.addView(
            TextView(context).apply {
                text = keyword
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        if (isRegexEnabled()) {
            textColumn.addView(
                TextView(context).apply {
                    text = factory.string(R.string.material_filter_regex_badge)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(t.color(R.attr.mdColorPrimary, R.color.md3_primary))
                }
            )
        }
        row.addView(textColumn)
        row.addView(
            ImageView(context).apply {
                setImageDrawable(t.drawable(R.drawable.ic_md3_close))
                imageTintList = android.content.res.ColorStateList.valueOf(
                    t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                setPadding(t.dp(8), t.dp(8), t.dp(8), t.dp(8))
                layoutParams = LinearLayout.LayoutParams(t.dp(34), t.dp(34))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                t.selectableBackground(borderless = true)?.let { setForeground(it) }
                setOnClickListener {
                    values.remove(keyword)
                    rebuildEntries()
                }
            }
        )
        return row
    }

    private fun divider(): View = View(context).apply {
        setBackgroundColor(
            t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
        )
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            t.dp(1)
        )
    }
}

/** Material 过滤器对话框（首页/搜索/评论/动态），读写原有 prefs key 不变。 */
internal object MaterialFilterDialogs {

    private fun dp(t: MaterialThemeHelper, value: Int): Int = t.dp(value)

    // ------------------------------------------------------------ 首页过滤器

    fun showHomeFilter(factory: MaterialDialogFactory, prefs: SharedPreferences) {
        migrateHomeFilterPrefsIfNeeded()
        val shell = factory.createScaffold(factory.string(R.string.home_filter_title))
        val context = shell.dialog.context
        val t = shell.t
        val content = contentColumn(context, t)

        // 过滤开关
        val switchCard = sectionCard(context, t, factory.string(R.string.material_filter_switch_section))
        val hideTop = addSwitch(switchCard, context, t, factory.string(R.string.hide_top_entrance_popular_summary),
            prefs.getBoolean("hide_top_entrance_popular", false))
        val hideFollow = addSwitch(switchCard, context, t, factory.string(R.string.hide_suggest_follow_popular_summary),
            prefs.getBoolean("hide_suggest_follow_popular", false))
        val hideTopic = addSwitch(switchCard, context, t, factory.string(R.string.hide_topic_list_popular_summary),
            prefs.getBoolean("hide_topic_list_popular", false))
        val applyToRelate = addSwitch(switchCard, context, t, factory.string(R.string.apply_to_relate_title),
            prefs.getBoolean("home_filter_apply_to_relate", false))
        content.addView(switchCard)

        // 数值过滤
        val numberCard = sectionCard(
            context, t,
            factory.string(R.string.hide_low_play_count_recommend_summary)
        )
        val addRow = addInputRow(
            numberCard, context, t,
            factory.string(R.string.hide_low_play_count_recommend_title),
            prefs.getLong("hide_low_play_count_recommend_limit", 0L).takeIf { it > 0 }?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER
        )
        content.addView(numberCard)

        val durationCard = sectionCard(
            context, t,
            factory.string(R.string.hide_duration_recommend_summary)
        )
        val shortRow = addInputRow(
            durationCard, context, t,
            factory.string(R.string.hide_short_duration_recommend_title),
            prefs.getInt("hide_short_duration_recommend_limit", 0).takeIf { it > 0 }?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER
        )
        val longRow = addInputRow(
            durationCard, context, t,
            factory.string(R.string.hide_long_duration_recommend_title),
            prefs.getInt("hide_long_duration_recommend_limit", 0).takeIf { it > 0 }?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER
        )
        content.addView(durationCard)

        // 关键词组
        val titleGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_title, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_title", emptySet()) ?: emptySet()) }
        titleGroup.setRegexEnabled(prefs.getBoolean("home_filter_title_regex_mode", false))
        val reasonGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_rcmd_reason, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_reason", emptySet()) ?: emptySet()) }
        reasonGroup.setRegexEnabled(prefs.getBoolean("home_filter_reason_regex_mode", false))
        val uidGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_uid, InputType.TYPE_CLASS_NUMBER)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_uid", emptySet()) ?: emptySet()) }
        val upGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_up, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_up", emptySet()) ?: emptySet()) }
        upGroup.setRegexEnabled(prefs.getBoolean("home_filter_up_regex_mode", false))
        val categoryGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_category)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_category", emptySet()) ?: emptySet()) }
        val channelGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_channel)
            .also { it.setKeywords(prefs.getStringSet("home_filter_keywords_channel", emptySet()) ?: emptySet()) }
        listOf(titleGroup, reasonGroup, uidGroup, upGroup, categoryGroup, channelGroup)
            .forEach { content.addView(it.view) }

        shell.addListContent(content)
        shell.addButtons(
            positiveText = factory.string(R.string.material_filter_save),
            onPositive = {
                if (!validateRegex(factory, titleGroup, reasonGroup, upGroup)) return@addButtons
                prefs.edit().apply {
                    putBoolean("hide_top_entrance_popular", hideTop.isChecked)
                    putBoolean("hide_topic_list_popular", hideTopic.isChecked)
                    putBoolean("hide_suggest_follow_popular", hideFollow.isChecked)
                    putLong(
                        "hide_low_play_count_recommend_limit",
                        addRow.text?.toString()?.toLongOrNull() ?: 0L
                    )
                    putInt(
                        "hide_short_duration_recommend_limit",
                        shortRow.text?.toString()?.toIntOrNull() ?: 0
                    )
                    putInt(
                        "hide_long_duration_recommend_limit",
                        longRow.text?.toString()?.toIntOrNull() ?: 0
                    )
                    putStringSet("home_filter_keywords_title", titleGroup.getKeywords())
                    putStringSet("home_filter_keywords_reason", reasonGroup.getKeywords())
                    putStringSet("home_filter_keywords_uid", uidGroup.getKeywords())
                    putStringSet("home_filter_keywords_up", upGroup.getKeywords())
                    putStringSet("home_filter_keywords_category", categoryGroup.getKeywords())
                    putStringSet("home_filter_keywords_channel", channelGroup.getKeywords())
                    putBoolean("home_filter_title_regex_mode", titleGroup.isRegexEnabled())
                    putBoolean("home_filter_reason_regex_mode", reasonGroup.isRegexEnabled())
                    putBoolean("home_filter_up_regex_mode", upGroup.isRegexEnabled())
                    putBoolean("home_filter_apply_to_relate", applyToRelate.isChecked)
                }.apply()
                Log.toast(factory.string(R.string.prefs_save_success_and_reboot))
                shell.dialog.dismiss()
            },
            negativeText = factory.string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = factory.string(R.string.material_dialog_reset),
            onNeutral = {
                listOf(hideTop, hideFollow, hideTopic, applyToRelate).forEach { it.isChecked = false }
                addRow.text?.clear()
                shortRow.text?.clear()
                longRow.text?.clear()
                listOf(titleGroup, reasonGroup, uidGroup, upGroup, categoryGroup, channelGroup)
                    .forEach { it.reset() }
            },
        )
        shell.show()
    }

    // ------------------------------------------------------------ 过滤搜索

    fun showSearchFilter(factory: MaterialDialogFactory, prefs: SharedPreferences) {
        val shell = factory.createScaffold(factory.string(R.string.filter_search_title))
        val context = shell.dialog.context
        val t = shell.t
        val content = contentColumn(context, t)

        val contentGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_content, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("search_filter_keyword_content", emptySet()) ?: emptySet()) }
        contentGroup.setRegexEnabled(prefs.getBoolean("search_filter_content_regex_mode", false))
        val upGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_up)
            .also { it.setKeywords(prefs.getStringSet("search_filter_keyword_upname", emptySet()) ?: emptySet()) }
        val uidGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_uid, InputType.TYPE_CLASS_NUMBER)
            .also { it.setKeywords(prefs.getStringSet("search_filter_keyword_uid", emptySet()) ?: emptySet()) }
        listOf(contentGroup, upGroup, uidGroup).forEach { content.addView(it.view) }

        val switchCard = sectionCard(context, t, factory.string(R.string.material_filter_switch_section))
        val removeRelate = addSwitch(
            switchCard, context, t,
            factory.string(R.string.filter_search_remove_relate_promote),
            prefs.getBoolean("search_filter_remove_relate_promote", false)
        )
        content.addView(switchCard)

        shell.addListContent(content)
        shell.addButtons(
            positiveText = factory.string(R.string.material_filter_save),
            onPositive = {
                if (!validateRegex(factory, contentGroup)) return@addButtons
                prefs.edit().apply {
                    putStringSet("search_filter_keyword_content", contentGroup.getKeywords())
                    putStringSet("search_filter_keyword_upname", upGroup.getKeywords())
                    putStringSet("search_filter_keyword_uid", uidGroup.getKeywords())
                    putBoolean("search_filter_content_regex_mode", contentGroup.isRegexEnabled())
                    putBoolean("search_filter_remove_relate_promote", removeRelate.isChecked)
                }.apply()
                Log.toast(factory.string(R.string.prefs_save_success_and_reboot))
                shell.dialog.dismiss()
            },
            negativeText = factory.string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = factory.string(R.string.material_dialog_reset),
            onNeutral = {
                removeRelate.isChecked = false
                listOf(contentGroup, upGroup, uidGroup).forEach { it.reset() }
            },
        )
        shell.show()
    }

    // ------------------------------------------------------------ 过滤评论

    fun showCommentFilter(factory: MaterialDialogFactory, prefs: SharedPreferences) {
        val shell = factory.createScaffold(factory.string(R.string.filter_comment_title))
        val context = shell.dialog.context
        val t = shell.t
        val content = contentColumn(context, t)

        val contentGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_content, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("comment_filter_keyword_content", emptySet()) ?: emptySet()) }
        contentGroup.setRegexEnabled(prefs.getBoolean("comment_filter_content_regex_mode", false))
        val upGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_at_up)
            .also { it.setKeywords(prefs.getStringSet("comment_filter_keyword_at_upname", emptySet()) ?: emptySet()) }
        val uidGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_at_uid, InputType.TYPE_CLASS_NUMBER)
            .also { it.setKeywords(prefs.getStringSet("comment_filter_keyword_at_uid", emptySet()) ?: emptySet()) }
        listOf(contentGroup, upGroup, uidGroup).forEach { content.addView(it.view) }

        val switchCard = sectionCard(context, t, factory.string(R.string.material_filter_switch_section))
        val blockAt = addSwitch(
            switchCard, context, t,
            factory.string(R.string.comment_filter_block_at_comment_title),
            prefs.getBoolean("comment_filter_block_at_comment", false)
        )
        content.addView(switchCard)

        val levelCard = sectionCard(
            context, t,
            factory.string(R.string.target_comment_author_level_title)
        )
        val initialLevel = prefs.getLong("target_comment_author_level", 0L).toInt().coerceIn(0, 6)
        val (levelRow, levelValueView, levelBar) = addSeekRow(
            levelCard, context, t, factory.string(R.string.material_filter_level_off), 6, initialLevel
        ) { value ->
            if (value == 0) factory.string(R.string.material_filter_level_off)
            else factory.string(R.string.danmaku_filter_weight_hint, value)
        }
        content.addView(levelCard)

        shell.addListContent(content)
        shell.addButtons(
            positiveText = factory.string(R.string.material_filter_save),
            onPositive = {
                if (!validateRegex(factory, contentGroup)) return@addButtons
                prefs.edit().apply {
                    putStringSet("comment_filter_keyword_content", contentGroup.getKeywords())
                    putStringSet("comment_filter_keyword_at_upname", upGroup.getKeywords())
                    putStringSet("comment_filter_keyword_at_uid", uidGroup.getKeywords())
                    putBoolean("comment_filter_content_regex_mode", contentGroup.isRegexEnabled())
                    putBoolean("comment_filter_block_at_comment", blockAt.isChecked)
                    putLong("target_comment_author_level", levelBar.value.toLong())
                }.apply()
                Log.toast(factory.string(R.string.prefs_save_success_and_reboot))
                shell.dialog.dismiss()
            },
            negativeText = factory.string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = factory.string(R.string.material_dialog_reset),
            onNeutral = {
                blockAt.isChecked = false
                levelBar.value = 0
                levelValueView.text = factory.string(R.string.material_filter_level_off)
                listOf(contentGroup, upGroup, uidGroup).forEach { it.reset() }
            },
        )
        shell.show()
    }

    // ------------------------------------------------------------ 净化动态

    fun showDynamicFilter(factory: MaterialDialogFactory, prefs: SharedPreferences) {
        val shell = factory.createScaffold(factory.string(R.string.customize_dynamic_title))
        val context = shell.dialog.context
        val t = shell.t
        val content = contentColumn(context, t)

        val switchCard = sectionCard(context, t, factory.string(R.string.material_filter_switch_section))
        val preferVideoTab = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_prefer_video_tab), prefs.getBoolean("prefer_video_tab", false))
        val rmCity = addSwitch(switchCard, context, t, factory.string(R.string.purify_city_title), prefs.getBoolean("purify_city", false))
        val rmCampus = addSwitch(switchCard, context, t, factory.string(R.string.purify_campus_title), prefs.getBoolean("purify_campus", false))
        val rmTopicAll = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_all_rm_topic_title), prefs.getBoolean("customize_dynamic_all_rm_topic", false))
        val rmUpAll = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_all_rm_up_title), prefs.getBoolean("customize_dynamic_all_rm_up", false))
        val rmLiveAll = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_all_rm_live_title), prefs.getBoolean("customize_dynamic_all_rm_live", false))
        val rmUpVideo = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_video_rm_up_title), prefs.getBoolean("customize_dynamic_video_rm_up", false))
        val applyToVideo = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_filter_apply_to_video), prefs.getBoolean("filter_apply_to_video", false))
        val rmBlocked = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_rm_blocked_title), prefs.getBoolean("customize_dynamic_rm_blocked", false))
        val rmAdLink = addSwitch(switchCard, context, t, factory.string(R.string.customize_dynamic_rm_ad_link_title), prefs.getBoolean("customize_dynamic_rm_ad_link", false))
        val allSwitches = listOf(
            preferVideoTab, rmCity, rmCampus, rmTopicAll, rmUpAll, rmLiveAll,
            rmUpVideo, applyToVideo, rmBlocked, rmAdLink
        )
        content.addView(switchCard)

        // 动态类型多选（两列）
        val typeCard = sectionCard(
            context, t,
            factory.string(R.string.customize_dynamic_by_type)
        )
        val typeEntries = XposedInit.moduleRes.getStringArray(R.array.dynamic_entries)
        val typeValues = XposedInit.moduleRes.getStringArray(R.array.dynamic_values)
        val selectedTypes = (prefs.getStringSet("customize_dynamic_type", emptySet()) ?: emptySet()).toMutableSet()
        val typeHolder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        typeHolder.addView(
            buildTypeGrid(factory, context, t, typeEntries, typeValues, selectedTypes)
        )
        typeCard.addView(typeHolder)
        content.addView(typeCard)

        // 关键词组
        val contentGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_content, showRegex = true)
            .also { it.setKeywords(prefs.getStringSet("customize_dynamic_keyword_content", emptySet()) ?: emptySet()) }
        contentGroup.setRegexEnabled(prefs.getBoolean("dynamic_content_regex_mode", false))
        val upGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_up)
            .also { it.setKeywords(prefs.getStringSet("customize_dynamic_keyword_upname", emptySet()) ?: emptySet()) }
        val uidGroup = keywordGroup(factory, context, t, R.string.keyword_group_name_uid, InputType.TYPE_CLASS_NUMBER)
            .also { it.setKeywords(prefs.getStringSet("customize_dynamic_keyword_uid", emptySet()) ?: emptySet()) }
        listOf(contentGroup, upGroup, uidGroup).forEach { content.addView(it.view) }

        shell.addListContent(content)
        shell.addButtons(
            positiveText = factory.string(R.string.material_filter_save),
            onPositive = {
                if (!validateRegex(factory, contentGroup)) return@addButtons
                prefs.edit().apply {
                    putBoolean("prefer_video_tab", preferVideoTab.isChecked)
                    putBoolean("purify_city", rmCity.isChecked)
                    putBoolean("purify_campus", rmCampus.isChecked)
                    putBoolean("customize_dynamic_all_rm_topic", rmTopicAll.isChecked)
                    putBoolean("customize_dynamic_all_rm_up", rmUpAll.isChecked)
                    putBoolean("customize_dynamic_all_rm_live", rmLiveAll.isChecked)
                    putBoolean("customize_dynamic_video_rm_up", rmUpVideo.isChecked)
                    putBoolean("filter_apply_to_video", applyToVideo.isChecked)
                    putBoolean("customize_dynamic_rm_blocked", rmBlocked.isChecked)
                    putBoolean("customize_dynamic_rm_ad_link", rmAdLink.isChecked)
                    putStringSet("customize_dynamic_type", HashSet(selectedTypes))
                    putStringSet("customize_dynamic_keyword_content", contentGroup.getKeywords())
                    putStringSet("customize_dynamic_keyword_upname", upGroup.getKeywords())
                    putStringSet("customize_dynamic_keyword_uid", uidGroup.getKeywords())
                    putBoolean("dynamic_content_regex_mode", contentGroup.isRegexEnabled())
                }.apply()
                Log.toast(factory.string(R.string.prefs_save_success_and_reboot))
                shell.dialog.dismiss()
            },
            negativeText = factory.string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = factory.string(R.string.material_dialog_reset),
            onNeutral = {
                allSwitches.forEach { it.isChecked = false }
                selectedTypes.clear()
                typeHolder.removeAllViews()
                typeHolder.addView(
                    buildTypeGrid(factory, context, t, typeEntries, typeValues, selectedTypes)
                )
                listOf(contentGroup, upGroup, uidGroup).forEach { it.reset() }
            },
        )
        shell.show()
    }

    // ------------------------------------------------------------ 视频页净化

    /**
     * 「视频页净化」的二级菜单。
     *
     * 风格与「净化首页标签」「净化用户空间」「净化竖屏模式广告」一致：一个多选列表 + 确定/取消/重置，
     * 不再拆成多张卡片。条目表见 [VideoPurifySpec]，旧版兜底弹窗共用同一份数据。
     *
     * 存储仍是每个功能自己的 boolean key（不改 prefs 结构），勾选状态 ↔ prefs 一一映射。
     */
    fun showVideoPurify(factory: MaterialDialogFactory, prefs: SharedPreferences) {
        val items = VideoPurifySpec.items
        val checked = items.indices
            .filter { prefs.getBoolean(items[it].key, items[it].default) }
            .toSet()
        factory.multiChoice(
            title = factory.string(R.string.purify_video_page_title),
            entries = items.map { factory.string(it.titleRes) },
            checkedIndices = checked,
            onConfirm = { selected ->
                val keys = VideoPurifySpec.resolve(selected)
                prefs.edit().apply {
                    items.forEach { putBoolean(it.key, it.key in keys) }
                }.apply()
                Log.toast(factory.string(R.string.prefs_save_success_and_reboot))
            },
            onReset = {
                prefs.edit().apply {
                    items.forEach { putBoolean(it.key, it.default) }
                }.apply()
            },
        )
    }

    // ------------------------------------------------------------ 组件工具

    private fun contentColumn(context: Context, t: MaterialThemeHelper): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(16), 0, t.dp(16), t.dp(8))
            clipChildren = false
            clipToPadding = false
        }

    private fun sectionCard(
        context: Context,
        t: MaterialThemeHelper,
        title: CharSequence? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = t.rounded(
            t.color(R.attr.mdColorSurfaceContainer, R.color.md3_surface_container),
            t.dp(16)
        )
        setPadding(t.dp(16), t.dp(12), t.dp(16), t.dp(12))
        clipChildren = false
        clipToPadding = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = t.dp(12) }
        if (!title.isNullOrEmpty()) {
            addView(
                TextView(context).apply {
                    text = title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = t.mediumTypeface()
                    setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                    setPadding(0, 0, 0, t.dp(4))
                }
            )
        }
    }

    private fun addSwitch(
        card: LinearLayout,
        context: Context,
        t: MaterialThemeHelper,
        title: CharSequence,
        checked: Boolean,
    ): M3Switch {
        if (card.childCount > 1) card.addView(divider(context, t))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, t.dp(6), 0, t.dp(6))
            minimumHeight = t.dp(44)
            isClickable = true
            isFocusable = true
            clipChildren = false
            clipToPadding = false
            t.selectableBackground()?.let { setForeground(it) }
        }
        row.addView(
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = t.dp(12) }
            }
        )
        val switcher = M3Switch(context).apply {
            trackOnColor = t.switchOnTrack()
            thumbOnColor = t.switchOnThumb()
            iconOnColor = t.switchOnIcon()
            trackOffColor = android.graphics.Color.TRANSPARENT
            trackOutlineColor = t.switchOffOutline()
            thumbOffColor = t.switchOffThumb()
            iconOffColor = t.switchOffIcon()
            isChecked = checked
            isClickable = false
            isFocusable = false
        }
        row.addView(switcher)
        row.setOnClickListener { switcher.isChecked = !switcher.isChecked }
        card.addView(row)
        return switcher
    }

    private fun addInputRow(
        card: LinearLayout,
        context: Context,
        t: MaterialThemeHelper,
        label: CharSequence,
        value: String,
        inputType: Int,
    ): EditText {
        if (card.childCount > 1) card.addView(divider(context, t))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, t.dp(6), 0, t.dp(6))
        }
        row.addView(
            TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(
                    t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = t.dp(12) }
            }
        )
        val edit = EditText(context).apply {
            setText(value)
            setSingleLine(true)
            this.inputType = inputType
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            background = t.outlined(
                t.color(R.attr.mdColorSurfaceContainerHigh, R.color.md3_surface_container_high),
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant),
                t.dp(1),
                t.dp(10)
            )
            setPadding(t.dp(12), t.dp(8), t.dp(12), t.dp(8))
            minimumHeight = t.dp(40)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(edit)
        card.addView(row)
        return edit
    }

    /** @return (row, valueView, seekBar) */
    private fun addSeekRow(
        card: LinearLayout,
        context: Context,
        t: MaterialThemeHelper,
        title: CharSequence,
        max: Int,
        initial: Int,
        formatter: (Int) -> CharSequence,
    ): Triple<View, TextView, M3Slider> {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, t.dp(4), 0, t.dp(4))
        }
        wrapper.addView(
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(
                    t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
            }
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val valueView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            minWidth = t.dp(40)
            gravity = Gravity.END
            text = formatter(initial)
        }
        val bar = M3Slider(context).apply {
            this.max = max
            this.value = initial.coerceIn(0, max)
            activeColor = t.color(R.attr.mdColorPrimary, R.color.md3_primary)
            thumbColor = t.color(R.attr.mdColorPrimary, R.color.md3_primary)
            inactiveColor = t.color(R.attr.mdColorSecondaryContainer, R.color.md3_secondary_container)
            tickColor = t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            layoutParams = LinearLayout.LayoutParams(0, t.dp(40), 1f)
                .apply { marginEnd = t.dp(12) }
            onProgressChanged = { value, _ -> valueView.text = formatter(value) }
        }
        row.addView(bar)
        row.addView(valueView)
        wrapper.addView(row)
        card.addView(wrapper)
        return Triple(wrapper, valueView, bar)
    }

    private fun buildTypeGrid(
        factory: MaterialDialogFactory,
        context: Context,
        t: MaterialThemeHelper,
        labels: Array<out CharSequence>,
        values: Array<out CharSequence>,
        selected: MutableSet<String>,
    ): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        var currentRow: LinearLayout? = null
        for (index in labels.indices) {
            if (index % 2 == 0) {
                currentRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                }
                container.addView(currentRow)
            }
            val value = values.getOrNull(index)?.toString().orEmpty()
            if (value.isEmpty()) continue
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, t.dp(6), t.dp(8), t.dp(6))
                minimumHeight = t.dp(44)
                isClickable = true
                isFocusable = true
                clipChildren = false
                clipToPadding = false
                t.selectableBackground()?.let { setForeground(it) }
            }
            val indicator = factory.createCheckboxIndicator(context, t, value in selected)
            cell.addView(indicator)
            cell.addView(
                TextView(context).apply {
                    text = labels[index]
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
            )
            cell.setOnClickListener {
                if (selected.remove(value)) {
                    factory.setCheckboxChecked(indicator, t, false)
                } else {
                    selected.add(value)
                    factory.setCheckboxChecked(indicator, t, true)
                }
            }
            currentRow?.addView(
                cell,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        return container
    }

    private fun keywordGroup(
        factory: MaterialDialogFactory,
        context: Context,
        t: MaterialThemeHelper,
        titleRes: Int,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        showRegex: Boolean = false,
    ): MaterialKeywordGroup = MaterialKeywordGroup(
        context = context,
        t = t,
        factory = factory,
        title = factory.string(titleRes),
        showRegex = showRegex,
        inputType = inputType,
    )

    private fun divider(context: Context, t: MaterialThemeHelper): View =
        View(context).apply {
            setBackgroundColor(
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                t.dp(1)
            )
        }

    private fun validateRegex(
        factory: MaterialDialogFactory,
        vararg groups: MaterialKeywordGroup,
    ): Boolean {
        for (group in groups) {
            if (!group.isRegexEnabled()) continue
            val invalid = group.getKeywords().runCatching { forEach { it.toRegex() } }.isFailure
            if (invalid) {
                Log.toast(factory.string(R.string.invalid_regex), force = true)
                return false
            }
        }
        return true
    }
}

/**
 * 「视频页净化」二级菜单的条目表。
 *
 * Material 弹窗（[MaterialFilterDialogs.showVideoPurify]）和旧版兜底弹窗
 * （`SettingDialog.PrefsFragment#onVideoPurifyClick`）共用这份数据，增删项只改这里。
 * 两个界面都按「多选列表」渲染（与净化首页标签、净化用户空间一致），所以只有标题没有副标题。
 *
 * 依赖关系沿用旧版 XML 的 `android:dependency`：勾选了子项就顺手把父项补上——
 * 「仅展示UP主投稿视频」依赖「移除视频下方的相关推广」，「移除视频下方的所有内容」依赖
 * 「仅展示UP主投稿视频」。hook 侧也是这么判的（`removeRelatePromote &&` 前缀），
 * 只勾子项不勾父项时子项不会生效，所以在保存时统一补齐。
 */
internal object VideoPurifySpec {

    class Item(
        val key: String,
        val titleRes: Int,
        /**
         * 必须与 hook 侧 `getBoolean` 的默认值一致，否则界面显示的勾选状态会和实际行为不符。
         * block_view_page_ads / block_upper_recommend_ad 在 ProtoBufHook 里默认 true，
         * 这里跟着用 true（旧版 XML 没写 defaultValue，列表里显示是关的，属于历史不一致）。
         */
        val default: Boolean,
        val dependsOn: String? = null,
    )

    /** 顺序即列表顺序：简介页视图清理 → 播放器广告 → 详情页广告与推荐 → 评论区。 */
    val items = listOf(
        // 简介页视图清理（漫游自己做的）
        Item("purify_video_charge", R.string.purify_video_charge_title, true),
        Item("purify_video_bgm_bar", R.string.purify_video_bgm_bar_title, true),
        Item("purify_video_mention", R.string.purify_video_mention_title, true),

        // 播放器广告
        Item("remove_pause_ad", R.string.remove_pause_ad_title, true),
        Item("skip_reward_ad", R.string.skip_reward_ad_title, false),
        Item("block_up_rcmd_ads", R.string.block_up_rcmd_ads_title, false),

        // 详情页广告与推荐
        Item("block_view_page_ads", R.string.block_view_page_ads_title, true),
        Item("block_upper_recommend_ad", R.string.block_video_ad_title, true),
        Item("remove_video_relate_promote", R.string.remove_video_relate_promote_title, false),
        Item(
            "remove_video_relate_only_av", R.string.remove_video_relate_only_av_title, false,
            "remove_video_relate_promote"
        ),
        Item(
            "remove_video_relate_nothing", R.string.remove_video_relate_nothing_title, false,
            "remove_video_relate_only_av"
        ),
        Item("remove_video_UgcSeason", R.string.remove_video_UgcSeason_title, false),
        Item("remove_video_honor", R.string.remove_video_honor_title, false),
        Item("remove_video_cmd_dms", R.string.remove_video_cmd_dms_title, false),

        // 评论区
        Item("block_word_search", R.string.block_word_search_title, false),
        Item("block_comment_guide", R.string.block_comment_guide_title, false),
        Item("block_video_comment", R.string.block_video_comment_title, false),
    )

    /** 当前勾选集合 → 补齐依赖父项后的 key 集合。 */
    fun resolve(indices: Set<Int>): Set<String> {
        val keys = indices.mapNotNull { items.getOrNull(it)?.key }.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            items.forEach { item ->
                val parent = item.dependsOn ?: return@forEach
                if (item.key in keys && parent !in keys) {
                    keys.add(parent)
                    changed = true
                }
            }
        }
        return keys
    }
}
