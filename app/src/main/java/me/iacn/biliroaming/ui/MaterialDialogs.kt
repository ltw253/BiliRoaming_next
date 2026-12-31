@file:Suppress("DEPRECATION")

package me.iacn.biliroaming.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import me.iacn.biliroaming.R

/**
 * Material Design 3 二级对话框工厂（第 5 轮：确定性高度方案）。
 *
 * 窗口：`setLayout(屏幕宽 - 48dp, WRAP_CONTENT)` 居中，透明背景 + dim。
 * 内容顺序：标题（固定）→ 可选固定区 → 列表/内容 → 底栏（固定），三者顺序垂直排列。
 * 列表高度在 **show 之前** 通过显式测量得到：
 *   contentH = 列表内容测量高；
 *   maxH = min(屏幕高*0.6, 可用高 - 根padding - 标题高 - 固定区高 - 底栏高 - 32dp)；
 *   listH = min(contentH, maxH)。
 * contentH <= maxH 时直接添加内容（无 ScrollView、不滚动）；否则放进高度为 listH 的
 * ScrollView 内部滚动。标题/底栏始终在列表容器之外。
 */
internal class MaterialDialogFactory(
    private val hostActivity: Activity,
    private val theme: MaterialThemeHelper,
    private val maxCardWidthDp: Int? = null,
    /** 卡片最大高度占屏幕高度的比例；横屏/全屏场景可适当放大以容纳多列内容。 */
    private val maxHeightFraction: Float = 0.7f,
) {

    fun string(id: Int, vararg args: Any): String = theme.string(id, *args)

    /** 创建一个空对话框骨架，供自定义内容（如测速、过滤器）组装。 */
    fun createScaffold(title: CharSequence): MaterialDialogShell {
        val dialog = Dialog(hostActivity, R.style.Theme_BiliRoaming_MaterialDialog)
        dialog.setCanceledOnTouchOutside(true)
        val context = dialog.context
        val t = MaterialThemeHelper(context, hostActivity)
        val available = screenMetrics(context).first - t.dp(48)
        val windowWidthPx = minOf(available, maxCardWidthDp?.let { t.dp(it) } ?: available)

        dialog.window?.let { window ->
            window.setWindowAnimations(R.style.M3DialogWindowAnimation)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // 窗口铺满屏幕，避免 WRAP_CONTENT 时窗口高度随内容超屏；
            // 卡片高度在 show() 里显式钳制，所有内容都在卡片内布局/裁剪。
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            window.setGravity(Gravity.CENTER)
        }

        val rootPaddingPx = t.dp(MaterialDialogShell.ROOT_PADDING_DP)
        val root = FrameLayout(context).apply {
            setPadding(rootPaddingPx, rootPaddingPx, rootPaddingPx, rootPaddingPx)
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = t.rounded(
                t.color(R.attr.mdColorSurfaceContainerHigh, R.color.md3_surface_container_high),
                t.dp(28)
            )
            setPadding(0, 0, 0, 0)
            // 卡片自身裁剪：即使高度计算有偏差，内容也不会画到卡片外或压住标题
            clipChildren = true
            clipToPadding = true
        }
        root.addView(
            card,
            FrameLayout.LayoutParams(
                if (windowWidthPx < available) windowWidthPx else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // 点击卡片外部（透明区域）关闭对话框
        root.isClickable = true
        root.setOnClickListener { runCatching { dialog.dismiss() } }
        card.isClickable = true
        card.setOnClickListener { /* 吃掉卡片内空白点击，避免误关闭 */ }

        val titleArea = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(24), t.dp(20), t.dp(24), t.dp(12))
            clipChildren = false
            clipToPadding = false
        }
        val titleView = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = t.mediumTypeface()
            setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
        }
        titleArea.addView(titleView)
        card.addView(
            titleArea,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val fixedColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        card.addView(
            fixedColumn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        dialog.setContentView(root)
        return MaterialDialogShell(
            dialog = dialog,
            t = t,
            card = card,
            titleView = titleView,
            titleArea = titleArea,
            fixedColumn = fixedColumn,
            windowWidthPx = windowWidthPx,
            rootPaddingPx = rootPaddingPx,
            maxHeightFraction = maxHeightFraction,
        )
    }

    // ------------------------------------------------------------ 单选列表

    fun singleChoice(
        title: CharSequence,
        entries: List<CharSequence>,
        checkedIndex: Int,
        onSelect: (Int) -> Unit,
    ): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        val list = createListContainer(context, t)
        val indicators = ArrayList<ImageView>(entries.size)
        entries.forEachIndexed { index, entry ->
            val row = createRow(context, t)
            val indicator = createRadioIndicator(context, t, index == checkedIndex)
            row.addView(indicator)
            row.addView(createLabel(context, t, entry))
            indicators.add(indicator)
            row.setOnClickListener {
                indicators.forEachIndexed { i, iv -> setRadioChecked(iv, t, i == index) }
                shell.dialog.dismiss()
                onSelect(index)
            }
            list.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        shell.addListContent(list)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_cancel),
            onPositive = { shell.dialog.dismiss() },
        )
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 多选列表

    fun multiChoice(
        title: CharSequence,
        entries: List<CharSequence>,
        checkedIndices: Set<Int>,
        onConfirm: (Set<Int>) -> Unit,
        onReset: (() -> Unit)? = null,
    ): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        val list = createListContainer(context, t)
        val selected = HashSet(checkedIndices)
        entries.forEachIndexed { index, entry ->
            val row = createRow(context, t)
            val indicator = createCheckboxIndicator(context, t, index in selected)
            row.addView(indicator)
            row.addView(createLabel(context, t, entry))
            row.setOnClickListener {
                if (index in selected) selected.remove(index) else selected.add(index)
                setCheckboxChecked(indicator, t, index in selected)
            }
            list.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        shell.addListContent(list)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_ok),
            onPositive = {
                val result = HashSet(selected)
                shell.dialog.dismiss()
                onConfirm(result)
            },
            negativeText = string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = if (onReset != null) string(R.string.material_dialog_reset) else null,
            onNeutral = onReset?.let { reset ->
                {
                    reset()
                    shell.dialog.dismiss()
                }
            },
        )
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 文本输入（无滚动）

    fun input(
        title: CharSequence,
        value: String,
        hint: CharSequence? = null,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        neutralText: CharSequence? = null,
        onNeutral: (() -> Unit)? = null,
        onConfirm: (String) -> Unit,
    ): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        shell.dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
        val edit = EditText(context).apply {
            setText(value)
            setSingleLine(true)
            this.inputType = inputType
            minimumHeight = t.dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            setHintTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            if (!hint.isNullOrEmpty()) this.hint = hint
            background = t.outlined(
                t.color(R.attr.mdColorSurfaceContainer, R.color.md3_surface_container),
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant),
                t.dp(1),
                t.dp(12)
            )
            setPadding(t.dp(16), t.dp(12), t.dp(16), t.dp(12))
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(24), 0, t.dp(24), t.dp(12))
        }
        container.addView(
            edit,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        shell.addContent(container)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_ok),
            onPositive = {
                val text = edit.text?.toString().orEmpty()
                shell.dialog.dismiss()
                onConfirm(text)
            },
            negativeText = string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = neutralText,
            onNeutral = onNeutral?.let { neutral ->
                {
                    shell.dialog.dismiss()
                    neutral()
                }
            },
        )
        shell.dialog.setOnShowListener {
            edit.requestFocus()
            edit.post {
                runCatching {
                    (edit.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(edit, 0)
                }
            }
        }
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 进度条（无滚动）

    fun seekBar(
        title: CharSequence,
        max: Int,
        progress: Int,
        formatter: (Int) -> CharSequence,
        onConfirm: (Int) -> Unit,
    ): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(24), 0, t.dp(24), t.dp(12))
        }
        val valueView = TextView(context).apply {
            M3.style(this, M3.BODY_LARGE, weight = 500)
            setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
            minWidth = t.dp(48)
            gravity = Gravity.END
            text = formatter(progress.coerceIn(0, max))
        }
        val bar = M3Slider(context).apply {
            this.max = max
            this.value = progress.coerceIn(0, max)
            activeColor = primary(t)
            thumbColor = primary(t)
            inactiveColor = t.color(R.attr.mdColorSecondaryContainer, R.color.md3_secondary_container)
            tickColor = t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            layoutParams = LinearLayout.LayoutParams(0, t.dp(40), 1f)
                .apply { marginEnd = t.dp(12) }
            onProgressChanged = { size, _ -> valueView.text = formatter(size) }
        }
        row.addView(bar)
        row.addView(valueView)
        shell.addContent(row)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_ok),
            onPositive = {
                val value = bar.value
                shell.dialog.dismiss()
                onConfirm(value)
            },
            negativeText = string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
        )
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 自定义内容（无滚动）

    fun customView(
        title: CharSequence,
        content: View,
        onPositive: () -> Unit,
        neutralText: CharSequence? = null,
        onNeutral: (() -> Unit)? = null,
    ): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        tintTextViews(
            content,
            t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface),
            t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
        )
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(24), 0, t.dp(24), t.dp(12))
        }
        wrapper.addView(
            content,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        shell.addContent(wrapper)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_ok),
            onPositive = {
                shell.dialog.dismiss()
                onPositive()
            },
            negativeText = string(R.string.material_dialog_cancel),
            onNegative = { shell.dialog.dismiss() },
            neutralText = neutralText,
            onNeutral = onNeutral?.let { neutral ->
                {
                    shell.dialog.dismiss()
                    neutral()
                }
            },
        )
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 提示（无滚动）

    fun message(title: CharSequence, message: CharSequence): Dialog {
        val shell = createScaffold(title)
        val context = shell.dialog.context
        val t = shell.t
        val text = TextView(context).apply {
            this.text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(t.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant))
        }
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(24), 0, t.dp(24), t.dp(12))
        }
        wrapper.addView(
            text,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        shell.addContent(wrapper)
        shell.addButtons(
            positiveText = string(R.string.material_dialog_ok),
            onPositive = { shell.dialog.dismiss() },
        )
        shell.show()
        return shell.dialog
    }

    // ------------------------------------------------------------ 基础组件

    fun primary(t: MaterialThemeHelper): Int =
        t.color(R.attr.mdColorPrimary, R.color.md3_primary)

    /** 列表容器：首项额外 8dp 顶部间距。 */
    fun createListContainer(context: Context, t: MaterialThemeHelper): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, t.dp(MaterialDialogShell.LIST_PADDING_DP), 0, 0)
            clipChildren = false
            clipToPadding = false
        }

    /** 列表项：左右 20dp、上下 8dp、最小高 46dp（10 项可在 0.6 屏高内不滚动）。 */
    fun createRow(context: Context, t: MaterialThemeHelper): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(20), t.dp(8), t.dp(20), t.dp(8))
            minimumHeight = t.dp(MaterialDialogShell.ROW_HEIGHT_DP)
            isClickable = true
            isFocusable = true
            clipChildren = false
            clipToPadding = false
            t.selectableBackground()?.let { setForeground(it) }
        }

    fun createLabel(
        context: Context,
        t: MaterialThemeHelper,
        text: CharSequence,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(t.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    fun tintTextViews(view: View, primary: Int, secondary: Int) {
        if (view is TextView) {
            view.setTextColor(primary)
            if (view is EditText) view.setHintTextColor(secondary)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                tintTextViews(view.getChildAt(i), primary, secondary)
            }
        }
    }

    // ------------------------------------------------------ 单选/多选指示器

    fun createRadioIndicator(
        context: Context,
        t: MaterialThemeHelper,
        checked: Boolean,
    ): ImageView = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(t.dp(20), t.dp(20))
            .apply { marginEnd = t.dp(12) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setRadioChecked(this, t, checked)
    }

    fun setRadioChecked(view: ImageView, t: MaterialThemeHelper, checked: Boolean) {
        view.background = if (checked) radioCheckedDrawable(t) else radioUncheckedDrawable(t)
    }

    /** 圆环整体内缩 1dp，避免 2dp 描边贴 View 边缘被裁掉一半。 */
    private fun radioCheckedDrawable(t: MaterialThemeHelper): LayerDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(t.dp(2), primary(t))
        }
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(primary(t))
        }
        return LayerDrawable(arrayOf(ring, dot)).apply {
            setLayerInset(0, t.dp(1), t.dp(1), t.dp(1), t.dp(1))
            setLayerInset(1, t.dp(6), t.dp(6), t.dp(6), t.dp(6))
        }
    }

    private fun radioUncheckedDrawable(t: MaterialThemeHelper): LayerDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(
                t.dp(2),
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
            )
        }
        return LayerDrawable(arrayOf(ring)).apply {
            setLayerInset(0, t.dp(1), t.dp(1), t.dp(1), t.dp(1))
        }
    }

    fun createCheckboxIndicator(
        context: Context,
        t: MaterialThemeHelper,
        checked: Boolean,
    ): ImageView = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(t.dp(20), t.dp(20))
            .apply { marginEnd = t.dp(12) }
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setCheckboxChecked(this, t, checked)
    }

    fun setCheckboxChecked(view: ImageView, t: MaterialThemeHelper, checked: Boolean) {
        if (checked) {
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = t.dp(4).toFloat()
                setColor(primary(t))
            }
            view.setImageDrawable(t.drawable(R.drawable.ic_md3_check))
            view.imageTintList = ColorStateList.valueOf(
                t.color(R.attr.mdColorOnPrimary, R.color.md3_on_primary)
            )
            view.setPadding(t.dp(3), t.dp(3), t.dp(3), t.dp(3))
        } else {
            val box = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = t.dp(4).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(
                    t.dp(2),
                    t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
                )
            }
            view.background = LayerDrawable(arrayOf(box)).apply {
                setLayerInset(0, t.dp(1), t.dp(1), t.dp(1), t.dp(1))
            }
            view.setImageDrawable(null)
            view.setPadding(0, 0, 0, 0)
        }
    }

    companion object {
        /** 返回 (宽, 高) 的真实屏幕像素与可用高度像素。 */
        fun screenMetrics(context: Context): Triple<Int, Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val usable = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getMetrics(usable)
            val real = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(real)
            return Triple(real.widthPixels, real.heightPixels, usable.heightPixels)
        }
    }
}

/**
 * 统一对话框骨架（确定性高度）：
 * 标题区/固定区/底栏固定；列表内容在 show 前测量并决定是否放进固定高度 ScrollView。
 */
internal class MaterialDialogShell(
    val dialog: Dialog,
    val t: MaterialThemeHelper,
    val card: LinearLayout,
    val titleView: TextView,
    private val titleArea: LinearLayout,
    private val fixedColumn: LinearLayout,
    private val windowWidthPx: Int,
    private val rootPaddingPx: Int,
    private val maxHeightFraction: Float = 0.7f,
) {

    fun addFixed(view: View) {
        fixedColumn.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    /** 固定内容（输入框/消息/进度条等）：不滚动，直接垂直排列。 */
    fun addContent(view: View) {
        card.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    /**
     * 列表内容：显式测量后按需加滚动。
     * @param minContentHeightPx 动态列表（如测速）可预留初始高度
     */
    fun addListContent(content: View, minContentHeightPx: Int = 0) {
        val context = dialog.context
        val cardWidthPx = windowWidthPx - rootPaddingPx * 2

        measureHeight(titleArea, cardWidthPx)
        val titleHeightPx = titleArea.measuredHeight
        measureHeight(fixedColumn, cardWidthPx)
        val fixedHeightPx = fixedColumn.measuredHeight
        val bottomHeightPx = t.dp(BOTTOM_BAR_DP)

        content.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidthPx, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val contentHeightPx = maxOf(content.measuredHeight, minContentHeightPx)

        val (_, realHeightPx, usableHeightPx) = MaterialDialogFactory.screenMetrics(context)
        // 卡片最大高度（窗口铺满屏幕，卡片在根容器内居中）
        val maxCardHeightPx = minOf(
            (realHeightPx * maxHeightFraction).toInt(),
            usableHeightPx - rootPaddingPx * 2
        )
        val maxByLayout = maxCardHeightPx - titleHeightPx - fixedHeightPx - bottomHeightPx
        val maxListHeightPx = maxByLayout.coerceAtLeast(t.dp(MIN_LIST_DP))
        val listHeightPx = minOf(contentHeightPx, maxListHeightPx)

        if (contentHeightPx <= maxListHeightPx) {
            // 内容装得下：不加 ScrollView，高度 = 内容高度（不会滚动）
            card.addView(
                content,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            // 内容超高：固定高度 ScrollView，只有列表内部滚动
            val scroll = ScrollView(context).apply {
                isFillViewport = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                // ScrollView 必须裁剪自身子 View，否则内容会画到标题/底栏上
                clipChildren = true
                clipToPadding = true
                addView(
                    content,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            card.addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    listHeightPx
                )
            )
        }
    }

    fun addButtons(
        positiveText: CharSequence,
        onPositive: () -> Unit,
        negativeText: CharSequence? = null,
        onNegative: (() -> Unit)? = null,
        neutralText: CharSequence? = null,
        onNeutral: (() -> Unit)? = null,
    ) {
        val context = dialog.context
        // 底栏总高固定 53dp：分隔线 1dp + 行 52dp
        val divider = View(context).apply {
            setBackgroundColor(
                t.color(R.attr.mdColorOutlineVariant, R.color.md3_outline_variant)
            )
        }
        card.addView(
            divider,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                t.dp(1)
            )
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(8), 0, t.dp(20), t.dp(12))
            minimumHeight = t.dp(52)
            clipChildren = false
            clipToPadding = false
        }
        if (!neutralText.isNullOrEmpty()) {
            row.addView(textButton(context, neutralText) { onNeutral?.invoke() })
        }
        row.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        if (!negativeText.isNullOrEmpty()) {
            row.addView(textButton(context, negativeText) { onNegative?.invoke() })
        }
        row.addView(textButton(context, positiveText) { onPositive() })
        card.addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    /** 内容高度变化后重新计算卡片高度（≤屏幕 70%），并请求重新布局。 */
    fun refreshHeight() {
        val context = dialog.context
        val cardWidthPx = windowWidthPx - rootPaddingPx * 2
        var childrenHeightPx = card.paddingTop + card.paddingBottom
        for (index in 0 until card.childCount) {
            val child = card.getChildAt(index)
            runCatching {
                child.measure(
                    View.MeasureSpec.makeMeasureSpec(
                        cardWidthPx - card.paddingLeft - card.paddingRight,
                        View.MeasureSpec.AT_MOST
                    ),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
            }
            childrenHeightPx += child.measuredHeight
            val childParams = child.layoutParams as? LinearLayout.LayoutParams
            if (childParams != null) {
                childrenHeightPx += childParams.topMargin + childParams.bottomMargin
            }
        }
        val (_, realHeightPx, usableHeightPx) = MaterialDialogFactory.screenMetrics(context)
        val maxCardHeightPx = minOf(
            (realHeightPx * maxHeightFraction).toInt(),
            usableHeightPx - rootPaddingPx * 2
        ).coerceAtLeast(t.dp(120))
        val heightPx = minOf(childrenHeightPx, maxCardHeightPx).coerceAtLeast(t.dp(80))
        card.layoutParams?.let { it.height = heightPx }
        card.requestLayout()
    }

    fun show() {
        val context = dialog.context
        val (screenWidthPx, realHeightPx, usableHeightPx) =
            MaterialDialogFactory.screenMetrics(context)
        val cardWidthPx = minOf(windowWidthPx, screenWidthPx - rootPaddingPx * 2)
        runCatching {
            card.measure(
                View.MeasureSpec.makeMeasureSpec(cardWidthPx, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        val maxCardHeightPx = minOf(
            (realHeightPx * maxHeightFraction).toInt(),
            usableHeightPx - rootPaddingPx * 2
        ).coerceAtLeast(t.dp(120))
        var childrenHeightPx = card.paddingTop + card.paddingBottom
        for (index in 0 until card.childCount) {
            val child = card.getChildAt(index)
            runCatching {
                child.measure(
                    View.MeasureSpec.makeMeasureSpec(
                        cardWidthPx - card.paddingLeft - card.paddingRight,
                        View.MeasureSpec.AT_MOST
                    ),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
            }
            childrenHeightPx += child.measuredHeight
            val childParams = child.layoutParams as? LinearLayout.LayoutParams
            if (childParams != null) {
                childrenHeightPx += childParams.topMargin + childParams.bottomMargin
            }
        }
        val cardHeightPx = minOf(childrenHeightPx, maxCardHeightPx)
            .coerceAtLeast(t.dp(80))
        card.layoutParams?.let { it.height = cardHeightPx }
        val settingsDialog = MaterialSettingsDialog.activeInstance()
        if (settingsDialog != null) {
            dialog.window?.setDimAmount(0f)
            dialog.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.show()
        if (settingsDialog != null) {
            settingsDialog.acquireScrim()
            dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    settingsDialog.releaseScrim()
                }
            })
        }
        // 铺满屏幕的窗口 + 显式卡片高度：内容不会超出屏幕，也不会压住标题
        runCatching {
            dialog.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
        }
    }

    private fun measureHeight(view: View, widthPx: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
    }

    private fun textButton(
        context: Context,
        text: CharSequence,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = t.mediumTypeface()
        setTextColor(t.color(R.attr.mdColorPrimary, R.color.md3_primary))
        setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
        minimumHeight = t.dp(40)
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        t.selectableBackground(borderless = true)?.let { setForeground(it) }
        setOnClickListener { onClick() }
    }

    companion object {
        /** 对话框根 View 四周 padding。 */
        const val ROOT_PADDING_DP = 24

        /** 列表项高度（左右 20dp + 上下 8dp + 16sp 文本）。 */
        const val ROW_HEIGHT_DP = 46

        /** 列表首项额外间距。 */
        const val LIST_PADDING_DP = 8

        /** 底栏总高：1dp 分隔线 + 52dp 按钮行。 */
        const val BOTTOM_BAR_DP = 53

        /** 列表最小高度。 */
        const val MIN_LIST_DP = 72
    }
}
