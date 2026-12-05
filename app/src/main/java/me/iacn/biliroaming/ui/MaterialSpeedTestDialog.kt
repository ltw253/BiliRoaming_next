@file:Suppress("DEPRECATION")

package me.iacn.biliroaming.ui

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.iacn.biliroaming.R
import me.iacn.biliroaming.SpeedTestResult
import me.iacn.biliroaming.XposedInit
import me.iacn.biliroaming.network.BiliRoamingApi
import me.iacn.biliroaming.network.BiliRoamingApi.getPlayUrl
import me.iacn.biliroaming.network.BiliRoamingApi.mainlandTestParams
import me.iacn.biliroaming.network.BiliRoamingApi.overseaTestParams
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.asSequence
import me.iacn.biliroaming.utils.runCatchingOrNull
import me.iacn.biliroaming.utils.toJSONObject
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Material Design 3 版的 CDN / UPOS 测速对话框。
 *
 * 网络逻辑（获取测试地址、逐服务器测速、点击行写回 upos_host）与旧
 * [me.iacn.biliroaming.SpeedTestDialog] 完全一致，展示层用统一对话框骨架：
 * 固定标题 → 固定状态行 → 固定表头（UPOS | 速度）→ 可滚动结果列表 → 固定「关闭」按钮。
 */
internal class MaterialSpeedTestDialog(
    private val hostActivity: Activity,
    private val factory: MaterialDialogFactory,
    private val prefs: SharedPreferences,
    private val onSelected: ((String) -> Unit)? = null,
) {
    private val scope = MainScope()
    private val speedTestDispatcher = Executors.newFixedThreadPool(1).asCoroutineDispatcher()
    private val results = ArrayList<SpeedTestResult>()

    private lateinit var shell: MaterialDialogShell
    private lateinit var themeHelper: MaterialThemeHelper
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var progressView: ProgressBar
    private lateinit var rowsContainer: LinearLayout

    fun show() {
        shell = factory.createScaffold(factory.string(R.string.material_speed_test_title))
        themeHelper = shell.t
        titleView = shell.titleView
        val context = shell.dialog.context

        // 固定状态行
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(themeHelper.dp(20), 0, themeHelper.dp(20), themeHelper.dp(8))
        }
        progressView = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(factory.primary(themeHelper))
            layoutParams = LinearLayout.LayoutParams(
                themeHelper.dp(20),
                themeHelper.dp(20)
            ).apply { marginEnd = themeHelper.dp(12) }
        }
        statusView = TextView(context).apply {
            text = factory.string(R.string.material_speed_test_testing)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(
                themeHelper.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusRow.addView(progressView)
        statusRow.addView(statusView)
        shell.addFixed(statusRow)

        // 固定表头
        shell.addFixed(buildHeaderRow(context))

        // 可滚动结果列表（按 UPOS 条目数预留初始高度，21 项时内部滚动）
        rowsContainer = factory.createListContainer(context, themeHelper)
        val reserveHeightPx = XposedInit.moduleRes.getStringArray(R.array.upos_entries).size *
                themeHelper.dp(MaterialDialogShell.ROW_HEIGHT_DP) +
                themeHelper.dp(MaterialDialogShell.LIST_PADDING_DP)
        shell.addListContent(rowsContainer, minContentHeightPx = reserveHeightPx)

        // 固定底栏
        shell.addButtons(
            positiveText = factory.string(R.string.material_dialog_close),
            onPositive = { shell.dialog.dismiss() },
        )
        shell.dialog.setOnDismissListener {
            runCatching { scope.cancel() }
        }
        shell.show()
        scope.launch { runTest() }
    }

    // ------------------------------------------------------------ 测速流程

    private suspend fun runTest() {
        val url = getTestUrl()
        if (url == null) {
            setTitle(factory.string(R.string.material_speed_test_failed))
            progressView.visibility = View.GONE
            statusView.text = factory.string(R.string.material_speed_test_failed)
            return
        }
        setTitle(factory.string(R.string.material_speed_test_testing))
        val entries = XposedInit.moduleRes.getStringArray(R.array.upos_entries)
        val values = XposedInit.moduleRes.getStringArray(R.array.upos_values)
        val jobs = entries.zip(values).map { (name, value) ->
            scope.launch {
                val item = SpeedTestResult(name, value, "...")
                results.add(item)
                renderRows()
                item.speed = speedTest(value, url).toString()
                renderRows()
            }
        }
        jobs.joinAll()
        setTitle(factory.string(R.string.material_speed_test_done))
        progressView.visibility = View.GONE
        statusView.text = factory.string(R.string.material_speed_test_hint)
    }

    private fun setTitle(text: CharSequence) {
        if (::titleView.isInitialized) titleView.text = text
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun speedTest(upos: String, rawUrl: String): Long = try {
        withContext(speedTestDispatcher) {
            withTimeout(5000) {
                val url = if (upos == "\$1") {
                    URL(rawUrl)
                } else {
                    URL(Uri.parse(rawUrl).buildUpon().authority(upos).build().toString())
                }
                val connection = url.openConnection()
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.setRequestProperty("User-Agent", "Bilibili Freedoooooom/MarkII")
                connection.connect()
                val buffer = ByteArray(2048)
                var size = 0
                val start = System.currentTimeMillis()
                connection.getInputStream().use { stream ->
                    while (isActive) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        size += read
                    }
                }
                size / (System.currentTimeMillis() - start) // KB/s
            }
        }
    } catch (e: Throwable) {
        0L
    }

    private suspend fun getTestUrl(): String? = try {
        withContext(speedTestDispatcher) {
            withTimeout(5000) {
                val cn = runCatchingOrNull {
                    XposedInit.country.get(5L, TimeUnit.SECONDS)
                } == "cn"
                val json = if (cn) {
                    getPlayUrl(overseaTestParams, arrayOf("hk", "tw"))
                } else {
                    getPlayUrl(mainlandTestParams, arrayOf("cn"))
                }
                json?.toJSONObject()?.optJSONObject("dash")?.getJSONArray("audio")
                    ?.asSequence<JSONObject>()
                    ?.minWithOrNull { a, b -> a.optInt("bandwidth") - b.optInt("bandwidth") }
                    ?.optString("base_url")?.replace("https", "http")
            }
        }
    } catch (e: BiliRoamingApi.CustomServerException) {
        Log.w("请求解析服务器发生错误: ${e.message}")
        null
    } catch (e: Throwable) {
        null
    }

    // ------------------------------------------------------------ 结果列表

    private fun buildHeaderRow(context: android.content.Context): View {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                themeHelper.dp(20),
                themeHelper.dp(4),
                themeHelper.dp(20),
                themeHelper.dp(4)
            )
        }
        row.addView(createHeaderText(context, XposedInit.moduleRes.getString(R.string.upos), 3f))
        row.addView(createHeaderText(context, XposedInit.moduleRes.getString(R.string.speed), 2f, true))
        wrapper.addView(row)
        wrapper.addView(divider(context))
        return wrapper
    }

    private fun createHeaderText(
        context: android.content.Context,
        text: CharSequence,
        weight: Float,
        alignEnd: Boolean = false,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = themeHelper.mediumTypeface()
        if (alignEnd) gravity = Gravity.END
        setTextColor(
            themeHelper.color(R.attr.mdColorOnSurfaceVariant, R.color.md3_on_surface_variant)
        )
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
    }

    private fun renderRows() {
        if (!::rowsContainer.isInitialized) return
        val context = shell.dialog.context
        rowsContainer.removeAllViews()
        sortedResults().forEachIndexed { index, result ->
            if (index > 0) rowsContainer.addView(divider(context))
            rowsContainer.addView(buildResultRow(context, result))
        }
        // 结果行变化后按内容重新计算卡片高度（窗口铺满屏幕，卡片自适应）
        rowsContainer.post { shell.refreshHeight() }
    }

    private fun buildResultRow(context: android.content.Context, result: SpeedTestResult): View {
        val row = factory.createRow(context, themeHelper)
        val name = TextView(context).apply {
            text = result.name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(themeHelper.color(R.attr.mdColorOnSurface, R.color.md3_on_surface))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f)
        }
        val speedText = result.speed.toLongOrNull()?.let {
            factory.string(R.string.speed_formatter, it.toString())
        } ?: "…"
        val speed = TextView(context).apply {
            text = speedText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.END
            setTextColor(
                themeHelper.color(
                    R.attr.mdColorOnSurfaceVariant,
                    R.color.md3_on_surface_variant
                )
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        }
        row.addView(name)
        row.addView(speed)
        row.setOnClickListener { select(result) }
        return row
    }

    private fun sortedResults(): List<SpeedTestResult> = results.sortedWith(
        compareByDescending { it.speed.toLongOrNull() ?: Long.MIN_VALUE }
    )

    private fun select(result: SpeedTestResult) {
        runCatching { prefs.edit().putString("upos_host", result.value).apply() }
            .onFailure { Log.e(it) }
        onSelected?.invoke(result.value)
        Log.d("Use UPOS Server ${result.name}: ${result.value}")
        Log.toast(
            factory.string(R.string.material_speed_test_enabled, result.name),
            force = true
        )
    }

    private fun divider(context: android.content.Context): View =
        View(context).apply {
            setBackgroundColor(
                themeHelper.color(
                    R.attr.mdColorOutlineVariant,
                    R.color.md3_outline_variant
                )
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                themeHelper.dp(1)
            ).apply {
                marginStart = themeHelper.dp(20)
                marginEnd = themeHelper.dp(20)
            }
        }
}
