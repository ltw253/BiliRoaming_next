package me.iacn.biliroaming.ui

import android.content.res.ColorStateList
import android.preference.ListPreference
import android.preference.Preference
import android.preference.TwoStatePreference
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.iacn.biliroaming.R
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.sPrefs

/**
 * 实验「海外卡顿优化」的二级菜单。
 *
 * 设置主页只在「UPOS 服务器测速」下面放一条入口（`overseas_accel_entry`），其余开关都收在
 * 这个菜单里，避免为一个实验功能单独占一个分类。
 *
 * 这里直接读写 [sPrefs]，没有再建对应的 Preference 对象：这些开关只在本菜单里出现，
 * 交给 Preference 体系反而要多维护一份状态。唯一需要同步的是与它冲突的几项
 * （`force_upos` / `block_pcdn` / `block_pcdn_live` / `upos_host`）——它们仍挂在主页上，
 * 所以通过传进来的 Preference 引用回写，让主页的开关跟着变。
 */
internal class MaterialOverseasAccelDialog(
    private val factory: MaterialDialogFactory,
    private val entry: Preference?,
    private val forceUpos: TwoStatePreference?,
    private val blockPcdn: TwoStatePreference?,
    private val blockPcdnLive: TwoStatePreference?,
    private val uposHost: ListPreference?,
    private val onChanged: () -> Unit,
) {
    private lateinit var shell: MaterialDialogShell
    private lateinit var rows: LinearLayout

    private val prefs get() = sPrefs

    fun show() {
        shell = factory.createScaffold(factory.string(R.string.overseas_accel_title))
        rows = factory.createListContainer(shell.dialog.context, shell.t)
        shell.addListContent(rows)
        shell.addButtons(
            positiveText = factory.string(R.string.material_dialog_close),
            onPositive = { shell.dialog.dismiss() },
        )
        shell.dialog.setOnDismissListener { onChanged() }
        rebuild()
        shell.show()
    }

    // ------------------------------------------------------------------ 行

    private fun rebuild() {
        rows.removeAllViews()
        val masterOn = prefs.getBoolean("overseas_accel", false)
        addSwitchRow(
            title = factory.string(R.string.overseas_accel_enable_title),
            summary = factory.string(R.string.overseas_accel_summary),
            checked = masterOn,
            enabled = true,
            onToggle = { toggleAccel(it) },
        )
        addSwitchRow(
            title = factory.string(R.string.overseas_accel_probe_title),
            summary = factory.string(R.string.overseas_accel_probe_summary),
            checked = prefs.getBoolean("overseas_accel_probe", true),
            enabled = masterOn,
            onToggle = {
                prefs.edit().putBoolean("overseas_accel_probe", it).apply()
                rebuild()
            },
        )
        addValueRow(
            title = factory.string(R.string.overseas_accel_region_title),
            summary = factory.string(R.string.overseas_accel_region_summary),
            value = regionLabel(),
            enabled = masterOn,
            onClick = { showRegionPicker() },
        )
        addSwitchRow(
            title = factory.string(R.string.overseas_accel_backup_title),
            summary = factory.string(R.string.overseas_accel_backup_summary),
            checked = prefs.getBoolean("overseas_accel_backup", true),
            enabled = masterOn,
            onToggle = {
                prefs.edit().putBoolean("overseas_accel_backup", it).apply()
                rebuild()
            },
        )
        addSwitchRow(
            title = factory.string(R.string.overseas_accel_live_title),
            summary = factory.string(R.string.overseas_accel_live_summary),
            checked = prefs.getBoolean("overseas_accel_live", false),
            enabled = masterOn,
            onToggle = {
                prefs.edit().putBoolean("overseas_accel_live", it).apply()
                rebuild()
            },
        )
    }

    private fun addSwitchRow(
        title: CharSequence,
        summary: CharSequence?,
        checked: Boolean,
        enabled: Boolean,
        onToggle: (Boolean) -> Unit,
    ) {
        val context = shell.dialog.context
        val t = shell.t
        val row = factory.createRow(context, t)
        row.addView(textColumn(t, title, summary))
        row.addView(
            M3Switch(context).apply {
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
        )
        if (enabled) row.setOnClickListener { onToggle(!checked) } else row.isEnabled = false
        row.alpha = if (enabled) 1f else DISABLED_ALPHA
        rows.addView(row, matchWidth())
    }

    private fun addValueRow(
        title: CharSequence,
        summary: CharSequence?,
        value: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val context = shell.dialog.context
        val t = shell.t
        val row = factory.createRow(context, t)
        row.addView(textColumn(t, title, summary))
        row.addView(
            TextView(context).apply {
                text = value
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.END
                setPadding(0, 0, t.dp(8), 0)
            }
        )
        row.addView(
            ImageView(context).apply {
                setImageDrawable(t.drawable(R.drawable.ic_md3_chevron_right))
                imageTintList = ColorStateList.valueOf(
                    t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                )
            },
            LinearLayout.LayoutParams(t.dp(18), t.dp(18)),
        )
        if (enabled) row.setOnClickListener { onClick() } else row.isEnabled = false
        row.alpha = if (enabled) 1f else DISABLED_ALPHA
        rows.addView(row, matchWidth())
    }

    private fun textColumn(
        t: MaterialThemeHelper,
        title: CharSequence,
        summary: CharSequence?,
    ): LinearLayout {
        val context = shell.dialog.context
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = t.dp(12) }
            addView(
                TextView(context).apply {
                    text = title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (!summary.isNullOrEmpty()) {
                addView(
                    TextView(context).apply {
                        text = summary
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(
                            t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
                        )
                        setPadding(0, t.dp(2), 0, 0)
                    }
                )
            }
        }
    }

    private fun matchWidth() =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    // ------------------------------------------------------------ 状态变更

    /** 总开关。打开时先把会与它打架的 UPOS 选项关掉，见类注释。 */
    private fun toggleAccel(enabled: Boolean) {
        if (enabled) disableConflictingUposSettings()
        prefs.edit().putBoolean("overseas_accel", enabled).apply()
        entry?.summary = AccelEntrySummary.text(enabled)
        rebuild()
        onChanged()
    }

    /**
     * 关闭与实验冲突的选项：它们都会把播放地址换成 `upos_host` 里那一个固定节点，
     * 正好覆盖实验算出来的“实测最快节点 + 备用链”。
     */
    private fun disableConflictingUposSettings() {
        val hadConflict = prefs.getBoolean("force_upos", false) ||
                prefs.getBoolean("block_pcdn", false) ||
                prefs.getBoolean("block_pcdn_live", false) ||
                (prefs.getString("upos_host", null) ?: "\$1") != "\$1"
        // 先落盘，再同步主页上的 Preference 对象（setter 会持久化并通知依赖项刷新）。
        prefs.edit()
            .putBoolean("force_upos", false)
            .putBoolean("block_pcdn", false)
            .putBoolean("block_pcdn_live", false)
            .putString("upos_host", "\$1")
            .apply()
        forceUpos?.isChecked = false
        blockPcdn?.isChecked = false
        blockPcdnLive?.isChecked = false
        uposHost?.value = "\$1"
        if (hadConflict) {
            Log.toast("已关闭 UPOS 服务器相关设置，避免与海外卡顿优化冲突", force = true)
        }
    }

    private fun showRegionPicker() {
        val entries = XposedInit.moduleRes.getStringArray(R.array.overseas_accel_region_entries)
        val values = XposedInit.moduleRes.getStringArray(R.array.overseas_accel_region_values)
        val checked = values.indexOf(regionValue()).coerceAtLeast(0)
        factory.singleChoice(
            factory.string(R.string.overseas_accel_region_title),
            entries.toList(),
            checked,
        ) { index ->
            prefs.edit().putString("overseas_accel_region", values.getOrNull(index)?.toString()).apply()
            rebuild()
            onChanged()
        }
    }

    private fun regionValue(): String =
        prefs.getString("overseas_accel_region", "mainland") ?: "mainland"

    private fun regionLabel(): String {
        val entries = XposedInit.moduleRes.getStringArray(R.array.overseas_accel_region_entries)
        val values = XposedInit.moduleRes.getStringArray(R.array.overseas_accel_region_values)
        val index = values.indexOf(regionValue())
        return if (index in entries.indices) entries[index] else entries.firstOrNull().orEmpty()
    }

    private companion object {
        const val DISABLED_ALPHA = 0.38f
    }
}

/** 主页入口那一行显示的状态文案（摘要 + 当前开关状态）。 */
internal object AccelEntrySummary {
    fun text(enabled: Boolean): String {
        val res = XposedInit.moduleRes
        val state = res.getString(
            if (enabled) R.string.overseas_accel_state_on else R.string.overseas_accel_state_off
        )
        return res.getString(R.string.overseas_accel_entry_summary) + "\n" + state
    }
}
