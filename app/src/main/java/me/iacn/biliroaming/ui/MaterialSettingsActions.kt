@file:Suppress("DEPRECATION")

package me.iacn.biliroaming.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.preference.ListPreference
import android.preference.Preference
import android.preference.TwoStatePreference
import android.widget.EditText
import me.iacn.biliroaming.R
import me.iacn.biliroaming.SettingDialog
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.hook.JsonHook
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.SettingsBackup
import me.iacn.biliroaming.utils.inflateLayout
import me.iacn.biliroaming.utils.logFile
import me.iacn.biliroaming.utils.maxLongPressPercent
import me.iacn.biliroaming.utils.oldLogFile
import me.iacn.biliroaming.utils.sPrefs
import me.iacn.biliroaming.utils.shouldSaveLog
import java.io.File

/**
 * 原来由 [me.iacn.biliroaming.SettingDialog] 里 onPreferenceClick 弹出的“旧样式” AlertDialog，
 * 这里用 Material Design 3 对话框重写等价逻辑。
 *
 * handle() 返回 true 表示该 key 已被 Material 对话框接管（不会再调用旧回调）。
 */
internal class MaterialSettingsActions(
    private val hostActivity: Activity,
    private val factory: MaterialDialogFactory,
    private val hostFragment: SettingDialog.PrefsFragment? = null,
) {

    fun handle(preference: Preference): Boolean = when (preference.key) {
        "custom_server" -> {
            showCustomServer(preference)
            true
        }

        "customize_accessKey" -> {
            showAccessKey(preference)
            true
        }

        "custom_link" -> {
            showCustomLink(preference)
            true
        }

        "backup", "pref_export" -> {
            backupPrefs()
            true
        }

        "restore", "pref_import" -> {
            restorePrefs()
            true
        }

        "copy_access_key", "export_access_key" -> {
            copyAccessKey()
            true
        }

        "ai_base_url" -> {
            editStringPreference(preference, "ai_base_url", R.string.ai_base_url_title,
                R.string.ai_base_url_summary, android.text.InputType.TYPE_TEXT_VARIATION_URI)
            true
        }

        "ai_api_key" -> {
            editStringPreference(preference, "ai_api_key", R.string.ai_api_key_title,
                R.string.ai_api_key_summary, android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
            true
        }

        "ai_model" -> {
            editStringPreference(preference, "ai_model", R.string.ai_model_title,
                R.string.ai_model_summary, android.text.InputType.TYPE_CLASS_TEXT)
            true
        }

        "ai_subtitle_prompt" -> {
            editStringPreference(preference, "ai_subtitle_prompt", R.string.ai_prompt_title,
                R.string.ai_prompt_summary, android.text.InputType.TYPE_CLASS_TEXT)
            true
        }

        "ai_video_filter_clear_cache" -> {
            me.iacn.biliroaming.network.AiVideoFilter.clearCache()
            android.widget.Toast.makeText(hostActivity, "AI 过滤缓存已清除", android.widget.Toast.LENGTH_SHORT).show()
            true
        }

        "ai_video_filter_prompt" -> {
            editStringPreference(preference, "ai_video_filter_prompt", R.string.ext_ai_video_filter_prompt_title,
                R.string.ext_ai_video_filter_prompt_summary, android.text.InputType.TYPE_CLASS_TEXT)
            true
        }

        "ai_test" -> {
            testAiTranslation()
            true
        }


        
"theme_pick_image" -> {
    pickThemeImage()
    true
}

"theme_custom_color" -> {
        
    showThemeColor(preference)
        
    true
        
}
        "danmaku_filter" -> {
            showDanmakuFilter(preference)
            true
        }

        "test_upos" -> {
            val uposHost = preference.preferenceManager
                ?.findPreference("upos_host") as? ListPreference
            MaterialSpeedTestDialog(
                hostActivity,
                factory,
                preference.sharedPreferences,
            ) { value -> uposHost?.value = value }.show()
            true
        }

        "default_speed" -> {
            showSpeed(preference, key = "default_speed", fallback = 100, titleRes = R.string.default_speed_title)
            true
        }

        "override_speed" -> {
            showSpeed(
                preference, key = "default_speed", fallback = 100,
                titleRes = R.string.default_speed_title
            )
            true
        }

        "long_press_speed" -> {
            showSpeed(preference, key = "long_press_speed", fallback = 300, titleRes = R.string.long_press_speed)
            true
        }

        "half_screen_quality" -> {
            showQuality(
                preference,
                R.string.half_screen_quality_title,
                R.array.half_screen_quality_entries,
                R.array.half_screen_quality_values
            )
            true
        }

        "full_screen_quality" -> {
            showQuality(
                preference,
                R.string.full_screen_quality_title,
                R.array.full_screen_quality_entries,
                R.array.full_screen_quality_values
            )
            true
        }

        "video_codec" -> {
            showQuality(
                preference,
                R.string.video_codec_title,
                R.array.video_codec_entries,
                R.array.video_codec_values
            )
            true
        }

        "live_codec" -> {
            showQuality(
                preference,
                R.string.live_codec_title,
                R.array.live_codec_entries,
                R.array.live_codec_values
            )
            true
        }

        "purify_story_video_ad" -> {
            showPurifyStoryVideoAd(preference)
            true
        }

        "customize_bottom_bar" -> {
            showItemsCustomizer(preference, bottomBar = true)
            true
        }

        "purify_video_page" -> {
            MaterialFilterDialogs.showVideoPurify(factory, preference.sharedPreferences)
            true
        }

        "prefer_bottom_tab" -> {
            showItemsCustomizer(preference, bottomBar = true)
            true
        }

        "export_video" -> {
            val ok = hostFragment?.showVideoExportDialog() ?: false
            if (!ok) Log.toast("导出视频功能不可用，请重启客户端后重试")
            true
        }

        "customize_subtitle_style" -> {
            hostFragment?.showSubtitleStyleDialog()
            true
        }

        "filter_popular", "filter_popular_by_keyword", "filter_story",
        "filter_story_by_type", "filter_story_by_keyword", "filter_home_recommend_by_type" -> {
            MaterialFilterDialogs.showHomeFilter(factory, preference.sharedPreferences)
            true
        }

        "customize_drawer" -> {
            showItemsCustomizer(preference, bottomBar = false)
            true
        }

        "share_log" -> {
            showShareLog(preference)
            true
        }

        "home_filter", "relate_keyword_filter" -> {
            MaterialFilterDialogs.showHomeFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_search" -> {
            MaterialFilterDialogs.showSearchFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_comment" -> {
            MaterialFilterDialogs.showCommentFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_comment_by_keyword" -> {
            MaterialFilterDialogs.showCommentFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_home_recommend_by_keyword" -> {
            MaterialFilterDialogs.showHomeFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_dynamic_by_keyword" -> {
            MaterialFilterDialogs.showDynamicFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_home_recommend" -> {
            MaterialFilterDialogs.showHomeFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_search_type" -> {
            MaterialFilterDialogs.showSearchFilter(factory, preference.sharedPreferences)
            true
        }

        "filter_dynamic_by_type" -> {
            MaterialFilterDialogs.showDynamicFilter(factory, preference.sharedPreferences)
            true
        }

        "customize_dynamic" -> {
            MaterialFilterDialogs.showDynamicFilter(factory, preference.sharedPreferences)
            true
        }

        "add_custom_button" -> {
            // 原逻辑：开关打开时弹旧式编辑框；这里改为 Material 编辑框。
            // 开关从开到关时不弹框，交给通用开关逻辑。
            if (preference is TwoStatePreference && preference.isChecked) {
                false
            } else {
                showAddCustomButton(preference)
                true
            }
        }

        "info_bottom_tab_entry" -> {
            factory.message(
                preference.title ?: "",
                preference.summary ?: ""
            )
            true
        }

        else -> false
    }

    // --------------------------------------------------------- 自定义服务器

    private fun showCustomServer(preference: Preference) {
        val (form, editTexts) = buildServerForm()
        val prefs = preference.sharedPreferences
        editTexts.forEach {
            it.setText(prefs.getString(it.tag.toString(), ""))
        }
        factory.customView(
            title = factory.string(R.string.material_parse_server_title),
            content = form,
            onPositive = {
                val editor = preference.editor
                editTexts.forEach {
                    val host = it.text?.toString().orEmpty()
                    val key = it.tag.toString()
                    if (host.isNotEmpty()) {
                        editor.putString(key, host.replace(Regex("^https?://"), ""))
                    } else {
                        editor.remove(key)
                    }
                }
                editor.apply()
            },
            neutralText = factory.string(R.string.material_dialog_public_server),
            onNeutral = {
                runCatching {
                    val uri = Uri.parse(factory.string(R.string.server_url))
                    hostActivity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                }.onFailure { Log.e(it) }
            },
        )
    }

    /**
     * 代码构建的服务器表单。
     * 旧布局 `customize_backup_dialog.xml` 用 GridLayout + columnWeight，
     * 单独测量高度与真实布局高度不一致（多出 ~40dp），会撑出卡片底部大片空白，
     * 因此这里改为简单的垂直行布局。
     */
    private fun buildServerForm(): Pair<android.view.View, Array<EditText>> {
        val density = hostActivity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val labels = arrayOf("中国大陆", "香港", "台湾", "泰国/东南亚")
        val tags = arrayOf("cn_server", "hk_server", "tw_server", "th_server")
        val edits = ArrayList<EditText>(4)
        val container = android.widget.LinearLayout(hostActivity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        labels.forEachIndexed { index, label ->
            val row = android.widget.LinearLayout(hostActivity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val labelView = android.widget.TextView(hostActivity).apply {
                text = label
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    dp(80),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val edit = EditText(hostActivity).apply {
                tag = tags[index]
                hint = "biliroaming.example.com"
                inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
                setSingleLine(true)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            edits.add(edit)
            row.addView(labelView)
            row.addView(edit)
            container.addView(row)
        }
        return container to edits.toTypedArray()
    }

    // ------------------------------------------------------------- accessKey

    private fun showAccessKey(preference: Preference) {
        val (form, editTexts) = buildServerForm()
        val prefs = preference.sharedPreferences
        editTexts.forEach {
            val tag = it.tag.toString()
            val accessKey = prefs.getString("${tag}_accessKey", "")
            val platform = prefs.getString("${tag}_platform", null)
            it.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            it.setText(if (platform != null) "$accessKey;$platform" else accessKey)
            it.hint = ""
        }
        factory.customView(
            title = factory.string(R.string.customize_accessKey_title),
            content = form,
            onPositive = {
                val editor = preference.editor
                editTexts.forEach {
                    val tag = it.tag.toString()
                    val s = it.text?.toString().orEmpty()
                    val accessKey = s.substringBefore(';')
                    val platform = s.substringAfter(';', "")
                    if (accessKey.isNotEmpty()) {
                        editor.putString("${tag}_accessKey", accessKey)
                    } else {
                        editor.remove("${tag}_accessKey")
                    }
                    if (platform.isNotEmpty()) {
                        editor.putString("${tag}_platform", platform)
                    } else {
                        editor.remove("${tag}_platform")
                    }
                }
                editor.apply()
            },
        )
    }

    private fun serverEditTexts(view: android.view.View): Array<EditText> = arrayOf(
        view.findViewById(R.id.cn_server),
        view.findViewById(R.id.hk_server),
        view.findViewById(R.id.tw_server),
        view.findViewById(R.id.th_server),
    )

    // ------------------------------------------------------------ 自定义链接

    private fun showCustomLink(preference: Preference) {
        val prefs = preference.sharedPreferences
        factory.input(
            title = factory.string(R.string.custom_link_summary),
            value = prefs.getString("custom_link", "").orEmpty(),
            hint = "bilibili://user_center/vip",
            neutralText = factory.string(R.string.material_dialog_clear),
            onNeutral = { preference.editor.remove("custom_link").apply() },
            onConfirm = { text ->
                if (text.startsWith("bilibili://")) {
                    preference.editor.putString("custom_link", text).apply()
                    runCatching {
                        hostActivity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text)))
                    }.onFailure { Log.e(it) }
                } else {
                    Log.toast("格式不正确", force = true)
                }
            },
        )
    }

    // ------------------------------------------------------------ 弹幕屏蔽

    private fun showDanmakuFilter(preference: Preference) {
        val prefs = preference.sharedPreferences
        val current = prefs.getInt("danmaku_filter_weight", 0)
        factory.seekBar(
            title = factory.string(R.string.danmaku_filter_title),
            max = 12,
            progress = current,
            formatter = { value -> factory.string(R.string.danmaku_filter_weight_hint, value) },
            onConfirm = { value -> preference.editor.putInt("danmaku_filter_weight", value).apply() },
        )
    }

    // --------------------------------------------------------- 默认/长按倍速

    private fun showSpeed(preference: Preference, key: String, fallback: Int, titleRes: Int) {
        val prefs = preference.sharedPreferences
        val current = prefs.getInt(key, fallback)
        val steps = if (key == "long_press_speed") maxLongPressPercent / 10 else 100
        factory.seekBar(
            title = factory.string(titleRes),
            max = steps - 1,
            progress = (current / 10).coerceIn(1, steps) - 1,
            formatter = { value -> "${(value + 1) * 10}%" },
            onConfirm = { value ->
                preference.editor.apply {
                    putInt(key, (value + 1) * 10)
                    if (key == "default_speed") remove("remembered_speed_percent")
                }.apply()
            },
        )
    }

    // ------------------------------------------------------------ 清晰度选择

    private fun showQuality(
        preference: Preference,
        titleRes: Int,
        entriesRes: Int,
        valuesRes: Int,
    ) {
        val entries = XposedInit.moduleRes.getStringArray(entriesRes)
        val values = XposedInit.moduleRes.getStringArray(valuesRes)
        val prefs = preference.sharedPreferences
        val key = preference.key
        val fallback = values.firstOrNull() ?: "0"
        val current = prefs.getString(key, fallback) ?: fallback
        val checked = values.indexOf(current).coerceAtLeast(0)
        factory.singleChoice(
            title = factory.string(titleRes),
            entries = entries.toList(),
            checkedIndex = checked,
            onSelect = { index ->
                val value = values.getOrNull(index) ?: fallback
                preference.editor.putString(key, value).apply()
            },
        )
    }

    // ------------------------------------------------------------ 竖屏广告

    private fun showPurifyStoryVideoAd(preference: Preference) {
        val tagMap = linkedMapOf(
            "ad" to "广告（推荐勾选）",
            "short" to "短剧（推荐勾选）",
            "shopping" to "购物（推荐勾选）",
            "tv" to "电视剧（强烈不推荐勾选，此处仅为视频同款电视剧，勾选后将无法见带有此标签视频！",
            "doc" to "纪录片（强烈不推荐勾选，此处仅为视频同款纪录片，勾选后将无法见带有此标签视频！）",
            "ent" to "娱乐（强烈不推荐勾选，此处仅为视频同款内容，勾选后将无法见带有此标签视频！）",
            "movie" to "电影（强烈不推荐勾选，此处仅为视频同款电影，勾选后将无法见带有此标签视频！）",
            "music" to "音乐（强烈不推荐勾选，此处仅为视频同款音乐，勾选后将无法看见带有此标签视频！",
            "topic" to "话题（强烈不推荐勾选，此处仅为视频相关话题，勾选后将无法看见带有此标签视频！",
        )
        val prefKey = "purify_story_video_ad_tags"
        val oldTags = sPrefs.getStringSet(prefKey, emptySet()) ?: emptySet()
        val keys = tagMap.keys.toList()
        val entries = tagMap.values.toList()
        val checked = keys.indices.filter { keys[it] in oldTags }.toSet()
        val blockedCount = sPrefs.getInt("purify_story_video_ad_blocked_count", 0)
        factory.multiChoice(
            title = factory.string(R.string.purify_story_video_ad_title) +
                    "（累计拦截 $blockedCount 条）",
            entries = entries,
            checkedIndices = checked,
            onConfirm = { selected ->
                val newTags = selected.mapNotNull { keys.getOrNull(it) }.toSet()
                sPrefs.edit().putStringSet(prefKey, newTags).apply()
                Log.toast("已保存净化选项，重启客户端生效")
            },
            onReset = {
                sPrefs.edit().remove(prefKey).apply()
            },
        )
    }

    // ------------------------------------------------------- 底部栏/我的页面

    private fun showItemsCustomizer(preference: Preference, bottomBar: Boolean) {
        val prefKey = if (bottomBar) "hided_bottom_items" else "hided_drawer_items"
        val sourceItems: MutableList<JsonHook.BottomItem> =
            if (bottomBar) JsonHook.bottomItems else JsonHook.drawerItems
        val items = ArrayList(sourceItems)
        val ids = items.mapNotNull { it.id }.toHashSet()
        (sPrefs.getStringSet(prefKey, emptySet()) ?: emptySet()).forEach {
            if (it.isNotEmpty() && !ids.contains(it)) {
                items.add(JsonHook.BottomItem("未知", null, it, false))
            }
        }
        if (items.isEmpty()) {
            Log.toast(
                if (bottomBar) {
                    "底部导航栏数据未加载，请先打开一次底部导航栏"
                } else {
                    "侧边栏数据未加载，请先打开一次侧边栏"
                },
                force = true
            )
            return
        }
        val entries = items.map { "${it.name} (${it.id}) (${it.uri})" }
        val checked = items.indices.filter { items[it].showing }.toSet()
        factory.multiChoice(
            title = preference.title ?: "",
            entries = entries,
            checkedIndices = checked,
            onConfirm = { selected ->
                val hideItems = items.filterIndexed { index, _ -> index !in selected }
                    .mapNotNull { it.id }
                    .toMutableSet()
                sPrefs.edit().putStringSet(prefKey, hideItems).apply()
            },
            onReset = {
                sPrefs.edit().remove(prefKey).apply()
            },
        )
    }

    // ------------------------------------------------------- 我的页自定义按钮

    private fun showAddCustomButton(preference: Preference) {
        val view = hostActivity.inflateLayout(R.layout.custom_button)
        val editTexts = arrayOf(
            view.findViewById<EditText>(R.id.custom_button_id),
            view.findViewById(R.id.custom_button_title),
            view.findViewById(R.id.custom_button_uri),
            view.findViewById(R.id.custom_button_icon),
        )
        val prefs = preference.sharedPreferences
        editTexts.forEach { it.setText(prefs.getString(it.tag.toString(), "")) }
        factory.customView(
            title = preference.title ?: "",
            content = view,
            onPositive = {
                val editor = preference.editor
                editTexts.forEach {
                    val key = it.tag.toString()
                    val value = it.text?.toString().orEmpty()
                    if (value.isNotEmpty()) editor.putString(key, value) else editor.remove(key)
                }
                editor.apply()
                (preference as? TwoStatePreference)?.isChecked = true
            },
        )
    }

    // ------------------------------------------------------------ 分享日志

    private fun showShareLog(preference: Preference) {
        if ((!logFile.exists() && !oldLogFile.exists()) || !shouldSaveLog) {
            Log.toast("没有保存过日志", force = true)
            return
        }
        val entries = listOf("log.txt", "old_log.txt (崩溃相关发这个)")
        factory.singleChoice(
            title = preference.title ?: "",
            entries = entries,
            checkedIndex = -1,
            onSelect = { which ->
                val toShareLog = if (which == 0) logFile else oldLogFile
                if (toShareLog.exists()) {
                    toShareLog.copyTo(
                        File(hostActivity.cacheDir, "boxing/log.txt"),
                        overwrite = true
                    )
                    val uri = Uri.parse(
                        "content://${hostActivity.packageName}.fileprovider/internal/log.txt"
                    )
                    runCatching {
                        hostActivity.startActivity(
                            Intent.createChooser(Intent().apply {
                                action = Intent.ACTION_SEND
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                setDataAndType(uri, "text/log")
                            }, factory.string(R.string.share_log_title))
                        )
                    }.onFailure { Log.e(it) }
                } else {
                    Log.toast("日志文件不存在", force = true)
                }
            },
        )
    }
    // ------------------------------------------------------------ 主题颜色

    private fun showThemeColor(preference: Preference) {
        val prefs = preference.sharedPreferences
        val helper = MaterialThemeHelper(hostActivity)
        val currentColor = prefs?.getInt("theme_custom_color", 0)?.takeIf { it != 0 }
            ?: helper.color(R.attr.mdColorPrimary, R.color.md3_primary)
        val initialHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(currentColor, initialHsv)
        var selected = currentColor

        val hex = android.widget.EditText(hostActivity).apply {
            hint = factory.string(R.string.theme_custom_color_hex_hint)
            setSingleLine(true)
            setText(String.format("#%06X", 0xFFFFFF and currentColor))
        }
        val preview = android.view.View(hostActivity)
        fun updatePreview(color: Int) {
            selected = color
            val drawable = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(color)
            }
            preview.background = drawable
            hex.setText(String.format("#%06X", 0xFFFFFF and color))
            hex.setSelection(hex.text.length)
        }

        val palette = M3ColorPaletteView(hostActivity).apply {
            setColor(currentColor)
            onColorChanged = { color -> updatePreview(color) }
        }
        val hueBar = M3HueBar(hostActivity).apply {
            hue = initialHsv[0]
            onHueChanged = { h ->
                palette.hue = h
                updatePreview(palette.currentColor())
            }
        }
        updatePreview(currentColor)
        preview.layoutParams = android.widget.LinearLayout.LayoutParams(
            helper.dp(56), helper.dp(56)
        ).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            bottomMargin = helper.dp(16)
        }

        val content = android.widget.LinearLayout(hostActivity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(preview)
            addView(
                palette,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, helper.dp(180)
                ).apply { bottomMargin = helper.dp(16) }
            )
            addView(
                hueBar,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, helper.dp(28)
                ).apply { bottomMargin = helper.dp(18) }
            )
            addView(hex)
        }

        factory.customView(
            title = factory.string(R.string.theme_custom_color_dialog_title),
            content = content,
            onPositive = {
                val raw = hex.text?.toString()?.trim().orEmpty()
                val parsed = runCatching {
                    if (raw.startsWith("0x") || raw.startsWith("0X")) {
                        raw.substring(2).toLong(16).toInt()
                    } else {
                        android.graphics.Color.parseColor(
                            if (raw.startsWith("#")) raw else "#$raw"
                        )
                    }
                }.getOrNull()
                val color = parsed ?: selected
                prefs?.edit()
                    ?.putInt("theme_custom_color", color)
                    ?.putString("theme_color_mode", "custom")
                    ?.apply()
                me.iacn.biliroaming.ThemeSync.send(hostActivity)
                android.widget.Toast.makeText(
                    hostActivity, "已应用主题色", android.widget.Toast.LENGTH_SHORT
                ).show()
                MaterialSettingsDialog.reopen(hostActivity)
            },
        )
    }


    // ------------------------------------------------------------ 从图片取色

    private fun pickThemeImage() {
        val intent = android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
        }
        val chooser = android.content.Intent.createChooser(
            intent, factory.string(R.string.theme_image_picker_title)
        )
        runCatching {
            hostActivity.startActivityForResult(chooser, IMAGE_PICK_REQUEST)
        }.onFailure {
            android.widget.Toast.makeText(
                hostActivity,
                factory.string(R.string.theme_pick_image_failed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        const val IMAGE_PICK_REQUEST = 0x5B11
        const val PREF_EXPORT_REQUEST = 0x5B12
        const val PREF_IMPORT_REQUEST = 0x5B13

        /** 处理导入/导出配置时系统文件选择器返回的结果。 */
        fun handleConfigResult(activity: Activity, requestCode: Int, resultCode: Int, uri: Uri?) {
            if (resultCode != Activity.RESULT_OK || uri == null) return
            when (requestCode) {
                PREF_EXPORT_REQUEST -> runCatching {
                    requireNotNull(activity.contentResolver.openOutputStream(uri, "wt"))
                        .buffered().use(SettingsBackup::exportTo)
                    Log.toast("已导出配置，不含密钥", true)
                }.onFailure { Log.toast("配置写入失败，请检查文件权限", true) }

                PREF_IMPORT_REQUEST -> runCatching {
                    requireNotNull(activity.contentResolver.openInputStream(uri))
                        .buffered().use(SettingsBackup::restoreFrom)
                    Log.toast("已导入配置，重启客户端后生效", true)
                    // Preference 对象会缓存旧值，重建后重新读取已提交的设置。
                    MaterialSettingsDialog.reopen(activity)
                }.onFailure { Log.toast("配置读取失败，请检查文件格式和权限", true) }
            }
        }

        fun handleImageResult(activity: android.app.Activity, uri: android.net.Uri?) {
            if (uri == null) return
            val dark = (activity.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
            val color = runCatching {
                me.iacn.biliroaming.utils.ImageColorExtractor.extract(activity, uri, dark)
            }.getOrNull()
            if (color == null) {
                android.widget.Toast.makeText(
                    activity, "取色失败，请换一张图片试试", android.widget.Toast.LENGTH_SHORT
                ).show()
                return
            }
            me.iacn.biliroaming.utils.sPrefs.edit()
                .putInt("theme_image_color", color)
                .putString("theme_color_mode", "image")
                .apply()
            me.iacn.biliroaming.ThemeSync.send(activity)
            android.widget.Toast.makeText(
                activity, "已从图片取色并保存", android.widget.Toast.LENGTH_SHORT
            ).show()
            MaterialSettingsDialog.reopen(activity)
        }
    }

    private fun editStringPreference(
        preference: Preference,
        key: String,
        titleRes: Int,
        summaryRes: Int,
        inputType: Int,
    ) {
        val prefs = preference.sharedPreferences ?: return
        val current = prefs.getString(key, "").orEmpty()
        factory.input(
            title = factory.string(titleRes),
            value = current,
            hint = factory.string(summaryRes),
            inputType = inputType,
            onConfirm = { value ->
                prefs.edit().putString(key, value.trim()).apply()
                preference.summary = if (key == "ai_api_key" || key == "ai_base_url")
                    factory.string(summaryRes) else value.trim().ifEmpty { factory.string(summaryRes) }
            }
        )
    }

    private fun testAiTranslation() {
        val activity = hostActivity
        android.widget.Toast.makeText(activity, "正在测试 AI 接口…", android.widget.Toast.LENGTH_SHORT).show()
        Thread {
            val result = me.iacn.biliroaming.network.AiSubtitleTranslator.selfTest()
            activity.runOnUiThread {
                val text = if (result.isSuccess) {
                    factory.string(R.string.ai_test_ok, result.getOrDefault(""))
                } else {
                    factory.string(R.string.ai_test_failed,
                        result.exceptionOrNull()?.message ?: "unknown")
                }
                android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun copyAccessKey() {
        val activity = hostActivity
        val accessKey = runCatching { me.iacn.biliroaming.BiliBiliPackage.Companion.instance.accessKey }
            .getOrNull()
        if (accessKey.isNullOrBlank()) {
            android.widget.Toast.makeText(activity, "当前没有可复制的访问密钥", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val manager = activity.getSystemService(android.content.ClipboardManager::class.java)
        manager?.setPrimaryClip(
            android.content.ClipData.newPlainText("access_key", accessKey)
        )
        android.widget.Toast.makeText(activity, "访问密钥已复制", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun backupPrefs() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = "text/xml"
            putExtra(Intent.EXTRA_TITLE, "biliroaming.xml")
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        launchDocumentPicker(intent, PREF_EXPORT_REQUEST)
    }

    private fun restorePrefs() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/xml", "application/xml", "text/plain"))
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        launchDocumentPicker(intent, PREF_IMPORT_REQUEST)
    }

    private fun launchDocumentPicker(intent: Intent, requestCode: Int) {
        try {
            hostActivity.startActivityForResult(intent, requestCode)
        } catch (e: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(
                hostActivity, "请安装文件管理器", android.widget.Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(
                hostActivity, "无法打开文件选择器", android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }
}
