package me.iacn.biliroaming.hook

import android.app.Activity
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.SettingDialog
import me.iacn.biliroaming.ui.MaterialSettingsActions
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Constructor
import java.lang.reflect.Proxy


class SettingHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var startSetting = false

    // 由宿主主进程显示，不依赖主功能开关。成功显示后才标记，窗口失效下次再试。
    private fun showArm32Notice(activity: Activity) {
        if (is64 || sPrefs.getBoolean(SettingsBackup.ARM32_NOTICE, false)) return
        activity.window.decorView.post {
            if (activity.isFinishing || activity.isDestroyed ||
                sPrefs.getBoolean(SettingsBackup.ARM32_NOTICE, false)) return@post
            runCatching {
                android.app.AlertDialog.Builder(activity)
                    .setTitle("哔哩漫游 · 32 位客户端")
                    .setMessage("当前使用的是 32 位哔哩哔哩，长按倍速暂不支持超过 300%（3 倍速）。如需更高倍速，请使用受支持的 64 位客户端。")
                    .setPositiveButton("知道了", null)
                    .show()
                sPrefs.edit().putBoolean(SettingsBackup.ARM32_NOTICE, true).apply()
                Log.d("Arm32Notice: shown")
            }.onFailure { Log.e(it) }
        }
    }

    /** 已确认含菜单数据的适配器类（弱引用，避免泄漏）。 */
    private val knownMenuAdapterClasses: MutableSet<Class<*>> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())

    /**
     * 类名含 "mine" 的适配器类（弱引用）。
     * 类名判断只在 setAdapter / 每个类的首次 notify 时做一次，notify 热路径只做 O(1) 集合查找。
     */
    private val mineNamedAdapterClasses: MutableSet<Class<*>> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())

    /** hookinfo 里的「我的」页适配器类（可能为 null）。 */
    private var mineAdapterClass: Class<*>? = null

    /** 「我的」页适配器里存放菜单数据的字段（可能为 null）。 */
    private var mineAdapterDataField: java.lang.reflect.Field? = null

    /** 已挂过长按入口的底部「我的」标签视图（弱引用）。 */
    private var mineTabViewRef: java.lang.ref.WeakReference<View>? = null

    /** 恢复前台或布局切换后，取消上一轮待执行的扫描。 */
    @Volatile
    private var tabScanGeneration = 0

    /**
     * RecyclerView.Adapter.notify* 的统一回调。
     *
     * 原先基类（5 个重载）与「我的」页具体 adapter 类各挂一份 hook；`Class.methods` 包含
     * 继承来的方法，同一 Member 会被 hook 两次（报告 D-03）。现在只保留这一份回调，由基类
     * hook 与具体类「覆写」方法共用，功能合并、不再重复安装。
     */
    private val adapterNotifyHooker: Hooker = hooker@{ param ->
        val adapter = param.thisObject ?: return@hooker
        val adapterClass = adapter.javaClass
        // 1) 已知「我的」页适配器：按安装时解析好的数据字段直接注入（等价于原先
        //    hookAdapterFallback 内部单独安装的那套 notify hook）。
        val knownAdapterClass = mineAdapterClass
        if (knownAdapterClass != null && knownAdapterClass.isInstance(adapter)) {
            val data = runCatching { mineAdapterDataField?.get(adapter) as? MutableList<*> }.getOrNull()
            if (data != null) injectSettingItem(data)
        }
        // 2) 内容形态扫描（等价于原先基类 notify hook）。热路径 gate 只有两次弱集合 O(1)
        //    查找；类名 ignoreCase 判断每个适配器类只做一次，之后走缓存集合。
        if (!knownMenuAdapterClasses.contains(adapterClass) &&
            !mineNamedAdapterClasses.contains(adapterClass)
        ) {
            if (!adapterClass.name.contains("mine", true)) return@hooker
            mineNamedAdapterClasses.add(adapterClass)
        }
        val groups = scanMenuGroups(adapter) ?: return@hooker
        knownMenuAdapterClasses.add(adapterClass)
        injectSettingItem(groups)
    }

    private val aliasMap = mapOf(
        "remove_live_mask" to "no_live_mask",
        "remove_live_watermark" to "hide_live_watermark",
        "block_comment_only_at" to "comment_filter_block_at_comment",
        "always_mini_play" to "allow_mini_play",
        "no_colorful_danmaku" to "disable_vip_dm_colorful",
        "force_old_favorite" to "old_fav",
        "disable_p2p_upload" to "block_pcdn",
        "block_play_pause_ad" to "remove_pause_ad",
        "fake_not_in_multi_window" to "fake_non_multiwindow",
        "block_popular_top_entrance" to "hide_top_entrance_popular",
        "block_popular_topic_list" to "hide_topic_list_popular",
        "block_popular_rcmd_up" to "hide_suggest_follow_popular",
        "block_bangumi_page_ads" to "block_view_page_ads",
        "disable_player_long_press" to "forbid_player_long_click_accelerate"
    )
    private val reverseAliasMap = aliasMap.entries.associate { (k, v) -> v to k }

    private val aliasListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            val mapped = aliasMap[key] ?: reverseAliasMap[key] ?: return@OnSharedPreferenceChangeListener
            runCatching {
                val value = prefs.getBoolean(key, false)
                if (prefs.getBoolean(mapped, false) != value) {
                    prefs.edit().putBoolean(mapped, value).apply()
                }
            }
        }

    /** 旧版 hide_live_watermark/no_live_mask 迁移到新的「净化直播间浮窗」多选。 */
    private fun migrateLivePurifyPrefs() {
        runCatching {
            val oldWatermark = sPrefs.getBoolean("hide_live_watermark", false)
            val oldMask = sPrefs.getBoolean("no_live_mask", false)
            if (!oldWatermark && !oldMask) return
            val selected = (sPrefs.getStringSet("purify_live_popups", emptySet()) ?: emptySet()).toMutableSet()
            if (oldWatermark) selected.add("liveWatermark")
            if (oldMask) selected.add("liveMask")
            sPrefs.edit().putStringSet("purify_live_popups", selected)
                .putBoolean("hide_live_watermark", false)
                .putBoolean("no_live_mask", false).apply()
            Log.d("SettingHook: 已迁移直播水印/遮罩选项到净化直播间浮窗")
        }
    }

    private fun initAliases() {
        runCatching {
            aliasMap.forEach { (ref, old) ->
                if (sPrefs.contains(old) && !sPrefs.contains(ref)) {
                    sPrefs.edit().putBoolean(ref, sPrefs.getBoolean(old, false)).apply()
                } else if (sPrefs.contains(ref) && !sPrefs.contains(old)) {
                    sPrefs.edit().putBoolean(old, sPrefs.getBoolean(ref, false)).apply()
                }
            }
            sPrefs.registerOnSharedPreferenceChangeListener(aliasListener)
        }
    }

    override fun startHook() {
        Log.d("startHook: Setting")
        initAliases()
        migrateLivePurifyPrefs()

        instance.splashActivityClass?.hookBeforeMethod("onCreate", Bundle::class.java) { param ->
            val self = param.thisObject as Activity
            startSetting = self.intent.hasExtra(START_SETTING_KEY)
        }

        instance.mainActivityClass?.let { main ->
            main.declaredMethods.firstOrNull {
                it.name == "onNewIntent" && it.parameterTypes.contentEquals(arrayOf(android.content.Intent::class.java))
            }?.hookBeforeMethod { param ->
                val intent = param.args[0] as? android.content.Intent ?: return@hookBeforeMethod
                if (intent.getBooleanExtra(START_SETTING_KEY, false)) {
                    intent.removeExtra(START_SETTING_KEY)
                    startSetting = true
                }
            }
            main.declaredMethods.firstOrNull {
                it.name == "onConfigurationChanged" &&
                    it.parameterTypes.contentEquals(arrayOf(android.content.res.Configuration::class.java))
            }?.hookAfterMethod { param -> scheduleTabScan(param.thisObject as Activity) }
        }

        instance.mainActivityClass?.hookAfterMethod("onResume") { param ->
            val activity = param.thisObject as? Activity ?: return@hookAfterMethod
            // 冷启动时由 splash 捕获标记；部分机型/场景 splash 不会创建，
            // 这里再检查主 Activity 的 Intent，保证从模块 App 跳转一定能打开设置。
            if (startSetting || activity.intent?.hasExtra(START_SETTING_KEY) == true) {
                startSetting = false
                activity.intent?.removeExtra(START_SETTING_KEY)
                SettingDialog.show(activity)
            }
            scheduleTabScan(activity)
            showArm32Notice(activity)
        }

        // 设置页：监听宿主 Activity 的 onActivityResult 拿到图片取色 / 导入导出配置文件的结果
        instance.mainActivityClass?.hookAfterMethod(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            android.content.Intent::class.java
        ) { param ->
            val requestCode = param.args[0] as? Int ?: return@hookAfterMethod
            val activity = param.thisObject as? Activity ?: return@hookAfterMethod
            val resultCode = param.args[1] as? Int ?: return@hookAfterMethod
            val data = param.args[2] as? android.content.Intent
            when (requestCode) {
                MaterialSettingsActions.IMAGE_PICK_REQUEST -> {
                    if (resultCode == Activity.RESULT_OK) {
                        MaterialSettingsActions.handleImageResult(activity, data?.data)
                    }
                }
                MaterialSettingsActions.PREF_EXPORT_REQUEST,
                MaterialSettingsActions.PREF_IMPORT_REQUEST -> {
                    MaterialSettingsActions.handleConfigResult(activity, requestCode, resultCode, data?.data)
                }
            }
        }

        instance.mainActivityClass?.hookBeforeMethod(
            "onCreate",
            Bundle::class.java
        ) { param ->
            val bundle = param.args[0] as? Bundle
            bundle?.remove("android:fragments")
        }

        instance.drawerClass?.hookAfterMethod(
            "onCreateView",
            LayoutInflater::class.java,
            ViewGroup::class.java,
            Bundle::class.java
        ) { param ->
            val navSettingId = getId("nav_settings")
            val nav =
                param.thisObject.javaClass.declaredFields.first { it.type.name == "android.support.design.widget.NavigationView" }.name
            (param.thisObject.getObjectField(nav)
                ?: param.result).callMethodAs<View>("findViewById", navSettingId)
                .setOnLongClickListener {
                    SettingDialog.show(param.thisObject.callMethodAs<Activity>("getActivity"))
                    true
                }
        }

        instance.homeCenters().forEach { (c, m) ->
            c?.hookBeforeAllMethods(m) { param ->
                @Suppress("UNCHECKED_CAST")
                val list = param.args[1] as? MutableList<Any>
                    ?: param.args[1]?.getObjectFieldOrNullAs<MutableList<Any>>("moreSectionList")
                    ?: return@hookBeforeAllMethods

                val itemList = list.lastOrNull()?.let {
                    if (it.javaClass != instance.menuGroupItemClass) it.getObjectFieldOrNullAs<MutableList<Any>>(
                        "itemList"
                    ) else list
                } ?: list

                // 报告 U-12：先做去重判断，已含设置项时不再反射构造 item
                itemList.forEach {
                    if (try {
                            it.getIntField("id") == SETTING_ID
                        } catch (t: Throwable) {
                            it.getLongField("id") == SETTING_ID.toLong()
                        }
                    ) return@hookBeforeAllMethods
                }
                val item = makeSettingItem() ?: return@hookBeforeAllMethods
                itemList.add(item)
            }
        }

        instance.settingRouterClass?.hookBeforeAllConstructors { param ->
            if (param.args[1] != SETTING_URI) return@hookBeforeAllConstructors
            val routerType = (param.method as Constructor<*>).parameterTypes[3]
            param.args[3] = Proxy.newProxyInstance(
                routerType.classLoader,
                arrayOf(routerType)
            ) { _, method, _ ->
                val returnType = method.returnType
                Proxy.newProxyInstance(
                    returnType.classLoader,
                    arrayOf(returnType)
                ) { _, method2, args ->
                    when (method2.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        else -> {
                            if (method2.parameterTypes.isNotEmpty() &&
                                method2.parameterTypes[0].name == "android.app.Activity"
                            ) {
                                val currentActivity = args[0] as Activity
                                SettingDialog.show(currentActivity)
                            }
                            null
                        }
                    }
                }
            }
        }

        // 8.97.0+: 解析「我的」页适配器数据字段。setAdapter / notify* 的 hook 已统一到
        // installGenericAdapterInjection（原 hookAdapterAttach 的 setAdapter hook 与
        // hookAdapterFallback 里的 notify hook 已合并，避免同一 Member 重复挂载）。
        instance.mineAdapterClass?.let { adapterClass ->
            mineAdapterClass = adapterClass
            mineAdapterDataField = hookAdapterFallback(adapterClass)
            if (mineAdapterDataField == null) {
                Log.e(
                    "SettingHook: 我的页适配器数据字段未找到，入口注入不可用" +
                            "（${adapterClass.name}）"
                )
            }
        }

        installGenericAdapterInjection()
    }

    /**
     * 通用注入：不依赖具体适配器类名，按"内容形态"识别「我的」页适配器。
     *
     * 部分设备/改版包上，[instance.mineAdapterClass] 记录的类名可能与实际运行的类不一致，
     * 导致针对该类的 notify / setAdapter 钩子永不触发。这里改为全局 hook：
     *  - RecyclerView.setAdapter（任意适配器）
     *  - RecyclerView.Adapter 基类的 notify* 全量重载
     * 对类名带 "mine" 的适配器，扫描字段找 "MenuGroup 列表"，找到就注入。
     *
     * 去重（报告 D-02 / D-03）：setAdapter 与 notify* 原先各有两个安装点
     * （本函数 + 已删除的 hookAdapterAttach / hookAdapterFallback 内的 notify 分支），
     * 同一 Member 会被 hook 两次。现在每个 Member 只安装一次：
     *  - setAdapter 保留本函数这一份，并合并原先「我的页适配器主动注入」的兜底；
     *  - notify* 仅保留基类这份 + 具体 adapter 真正「覆写」的方法（见文件底部）。
     */
    private fun installGenericAdapterInjection() {
        val recyclerViewClass =
            "androidx.recyclerview.widget.RecyclerView".findClassOrNull(mClassLoader) ?: return
        var setAdapterHooks = 0
        recyclerViewClass.declaredMethods
            .filter { it.name == "setAdapter" }
            .forEach { method ->
                runCatching {
                    method.hookAfterMethod { param ->
                        val adapter = param.args[0] ?: return@hookAfterMethod
                        val view = param.thisObject as? View ?: return@hookAfterMethod
                        val adapterClass = adapter.javaClass
                        // 类名判断从 notify 热路径挪到这里：每个适配器实例的 setAdapter 只判断一次
                        if (adapterClass.name.contains("mine", true)) {
                            mineNamedAdapterClasses.add(adapterClass)
                        }
                        view.postDelayed({
                            runCatching {
                                // 先按内容扫描（通用、可覆盖 hookinfo 类名不一致的情况）；
                                // 扫不到时退回已解析的「我的」页适配器数据字段
                                // （等价于原先 hookAdapterAttach 的 setAdapter 兜底）。
                                val groups: MutableList<*>? = scanMenuGroups(adapter)
                                    ?: mineAdapterDataField
                                        ?.takeIf { mineAdapterClass?.isInstance(adapter) == true }
                                        ?.let { field ->
                                            runCatching {
                                                field.get(adapter) as? MutableList<*>
                                            }.getOrNull()
                                        }
                                if (groups != null) {
                                    knownMenuAdapterClasses.add(adapterClass)
                                    Log.d(
                                        "SettingHook: 通用注入 setAdapter adapter=" +
                                                adapterClass.name
                                    )
                                    injectSettingItem(groups)
                                    runCatchingOrNull {
                                        adapter.callMethodAs<Any?>("notifyDataSetChanged")
                                    }
                                }
                            }
                        }, SET_ADAPTER_INJECT_DELAY_MS)
                    }
                    setAdapterHooks++
                }.onFailure { Log.d("SettingHook: 通用 setAdapter hook 失败 $it") }
            }
        Log.d("SettingHook: 通用 setAdapter 钩子=$setAdapterHooks")

        val adapterBase = "androidx.recyclerview.widget.RecyclerView\$Adapter"
            .findClassOrNull(mClassLoader) ?: return
        var notifyHooks = 0
        NOTIFY_METHOD_NAMES.forEach { methodName ->
            adapterBase.methods.filter { it.name == methodName }.forEach { method ->
                runCatching {
                    method.hookBeforeMethod(adapterNotifyHooker)
                    notifyHooks++
                }.onFailure { Log.d("SettingHook: 通用 notify hook 失败 $it") }
            }
        }
        Log.d("SettingHook: 通用 notify 钩子=$notifyHooks")

        // 只对「我的」页适配器「自己声明/覆写」的 notify* 补钩：继承来的方法就是上面基类
        // hook 的同一 Member（原先这里会重复安装）；按 declaringClass 过滤后既去重，又不丢
        // 「覆写 notify 且不调用 super」的场景。
        mineAdapterClass?.let { mineClass ->
            var overrideHooks = 0
            NOTIFY_METHOD_NAMES.forEach { methodName ->
                mineClass.methods
                    .filter { it.name == methodName && it.declaringClass != adapterBase }
                    .forEach { method ->
                        runCatching {
                            method.hookBeforeMethod(adapterNotifyHooker)
                            overrideHooks++
                        }.onFailure { Log.d("SettingHook: notify 覆写补钩失败 ${method.name}: $it") }
                    }
            }
            if (overrideHooks > 0) {
                Log.d("SettingHook: 我的页适配器 notify 覆写补钩=$overrideHooks")
            }
        }
    }

    /** 按内容形态从适配器字段里找出「MenuGroup 列表」（元素有 itemList 且含 MenuGroup.Item）。 */
    private fun scanMenuGroups(adapter: Any): MutableList<Any>? {
        val menuGroupItemClass = instance.menuGroupItemClass ?: return null
        for (field in adapter.javaClass.declaredFields) {
            if (!List::class.java.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val list = runCatchingOrNull { field.get(adapter) as? MutableList<Any> }
                ?: continue
            if (list.isEmpty()) continue
            if (list.any { group ->
                    group.getObjectFieldOrNullAs<List<*>>("itemList")
                        ?.any { it?.javaClass == menuGroupItemClass } == true
                }) {
                return list
            }
        }
        return null
    }

    /**
     * 底部「我的」标签长按打开模块设置。
     *
     * 9.8.0 的「我的」页存在三套实现（V1 RecyclerView / V2、V3 Compose），
     * 不同账号/设备可能命中不同实现，菜单适配器注入在 Compose 实现上无法生效。
     * 这条入口不依赖「我的」页内部结构，任何实现下都能打开设置。
     * 触发时机已合并进 startHook 里的 mainActivity.onResume hook（报告 D-08）。
     */
    private fun scheduleTabScan(activity: Activity) {
        val decor = activity.window.decorView
        val generation = ++tabScanGeneration
        fun scan(attempt: Int) {
            decor.postDelayed({
                if (generation != tabScanGeneration || activity.isDestroyed || activity.isFinishing ||
                    !decor.isAttachedToWindow) return@postDelayed
                val target = runCatching { findBottomMineTab(decor, decor.height) }.getOrNull()
                if (target != null) installMineTabLongPress(activity, target)
                else if (attempt < 3) scan(attempt + 1)
                else Log.d("SettingHook: 重试后仍未找到「我的」标签")
            }, BOTTOM_TAB_ENTRY_DELAY_MS)
        }
        scan(0)
    }

    private fun installMineTabLongPress(activity: Activity, target: View) {
        if (mineTabViewRef?.get() === target) return
        mineTabViewRef = java.lang.ref.WeakReference(target)
        target.isLongClickable = true
        target.setOnLongClickListener {
            Log.d("SettingHook: 通过底部「我的」标签长按打开设置")
            SettingDialog.show(activity)
            true
        }
        Log.d("SettingHook: 已为底部「我的」标签安装长按设置入口")
    }

    /** 在视图树底部区域按文字「我的」定位底部标签，并向上取可点击容器。 */
    private fun findBottomMineTab(root: View, screenHeight: Int): View? {
        var found: View? = null
        fun walk(view: View, depth: Int) {
            if (found != null || depth > 30 || !view.isShown) return
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            if (location[1] > screenHeight * 0.85 || (root.width > screenHeight && location[0] < root.width * 0.15)) {
                val label = (view as? android.widget.TextView)?.text?.toString()?.trim()
                val description = view.contentDescription?.toString()?.trim()
                if (label == "我的" || description == "我的" || description?.startsWith("我的，") == true ||
                    description?.startsWith("我的,") == true || description?.startsWith("我的 ") == true) {
                    var target: View = view
                    var parent: Any? = view.parent
                    var guard = 0
                    while (parent is View && guard++ < 3) {
                        if (parent.isClickable) {
                            target = parent
                            break
                        }
                        parent = parent.parent
                    }
                    found = target
                    return
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        return found
    }

    private fun hookAdapterFallback(adapterClass: Class<*>): java.lang.reflect.Field? {
        val menuGroupItemClass = instance.menuGroupItemClass ?: return null
        val dataField = adapterClass.declaredFields.firstOrNull {
            List::class.java.isAssignableFrom(it.type)
        } ?: return null
        dataField.isAccessible = true
        Log.d(
            "SettingHook: 我的页适配器=${adapterClass.name} " +
                    "数据字段=${dataField.name}:${dataField.type.simpleName}"
        )

        // notify* 的 hook 已统一到 installGenericAdapterInjection 的基类统一回调
        // （报告 D-03：原先这里与基类各挂一份，继承来的方法会被重复 hook），此处不再重复安装。

        // 兜底 2：部分版本会直接整体替换 data 列表（不走 notify），或者 notify 时数据仍为空
        // 导致上面的注入被跳过。这里再 hook 适配器上所有"单个 List 参数"的方法，数据一到就注入。
        var listHooks = 0
        adapterClass.declaredMethods.filter { m ->
            !java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.size == 1 &&
                List::class.java.isAssignableFrom(m.parameterTypes[0])
        }.forEach { method ->
            runCatching {
                method.hookAfterMethod { param ->
                    if (!adapterClass.isInstance(param.thisObject)) return@hookAfterMethod
                    @Suppress("UNCHECKED_CAST")
                    val list = param.args[0] as? MutableList<Any> ?: return@hookAfterMethod
                    injectSettingItem(list)
                }
                listHooks++
            }.onFailure { Log.d("SettingHook: 列表注入 hook 安装失败 ${method.name}: $it") }
        }
        Log.d("SettingHook: 注入点已安装 list=$listHooks")

        // 为注入的设置项绑定点击监听
        // 8.97.0+ 为双层 RecyclerView：外层分组适配器 → 内层条目适配器
        // 从外层 data 定位包含注入项的 MenuGroup，post 后遍历 View 树找到内层 RecyclerView
        fun bindSettingClick(holder: Any, position: Int, adapter: Any) {
            val data = dataField.get(adapter) as? List<*> ?: return
            val group = data.getOrNull(position) ?: return
            val itemList = group.getObjectFieldOrNullAs<List<*>>("itemList") ?: return
            itemList.find {
                it?.javaClass == menuGroupItemClass && it.getObjectField("uri") == SETTING_URI
            } ?: return
            val itemView = holder.getObjectFieldOrNullAs<View>("itemView") ?: return
            itemView.post {
                val rv = findFirstRecyclerView(itemView) ?: return@post
                val innerAdapter = rv.callMethodAs<Any?>("getAdapter") ?: return@post

                @Suppress("UNCHECKED_CAST")
                val innerData = innerAdapter.javaClass.declaredFields
                    .firstOrNull { List::class.java.isAssignableFrom(it.type) }
                    ?.also { it.isAccessible = true }
                    ?.get(innerAdapter) as? List<Any> ?: return@post
                val idx = innerData.indexOfFirst {
                    it.javaClass == menuGroupItemClass &&
                            it.getObjectField("uri") == SETTING_URI
                }
                if (idx < 0) return@post
                val lm = rv.callMethodAs<Any?>("getLayoutManager") ?: return@post
                val child = lm.callMethodAs<View?>("findViewByPosition", idx) ?: return@post
                child.setOnClickListener {
                    val ctx = it.context
                    if (ctx is Activity) SettingDialog.show(ctx)
                }
            }
        }

        // 2-param onBindViewHolder (首次 bind、全量刷新)
        adapterClass.methods.firstOrNull { m ->
            m.name == "onBindViewHolder" && m.parameterTypes.size == 2
        }?.hookAfterMethod { param ->
            bindSettingClick(param.args[0], param.args[1] as Int, param.thisObject)
        }
        return dataField
    }

    /**
     * 把「哔哩漫游设置」项注入到菜单数据里（去重，可重复调用）。
     *
     * notify* / setAdapter 去重后只剩一个回调，本函数仍可能被同一回调的多个分支调用，
     * 因此保持「可重复调用、内部去重」的语义不变。
     */
    private fun injectSettingItem(data: MutableList<*>) {
        val menuGroupItemClass = instance.menuGroupItemClass ?: return
        if (data.isEmpty()) {
            // 适配器加载过程中 notify 可能连续触发，原先每条都打日志（每条还会经
            // shouldSaveLog 读两次 sPrefs）；这里改为 1 秒节流，避免刷屏与无谓 IO。
            Log.dThrottled("settingInjectEmpty", "SettingHook: 适配器数据为空，跳过注入")
            return
        }

        // 去重：检查 data 中所有 MenuGroup 的 itemList 是否已含设置项
        for (group in data) {
            group?.getObjectFieldOrNullAs<MutableList<Any>>("itemList")?.forEach { item ->
                if (item.javaClass == menuGroupItemClass &&
                    (try {
                        item.getIntField("id") == SETTING_ID
                    } catch (_: Throwable) {
                        item.getLongField("id") == SETTING_ID.toLong()
                    })
                ) return
            }
        }

        val targetList = data.asReversed().firstNotNullOfOrNull { group ->
            group?.getObjectFieldOrNullAs<MutableList<Any>>("itemList")
                ?.takeIf { items -> items.isEmpty() || items.any { it.javaClass == menuGroupItemClass } }
        } ?: run {
                Log.dThrottled(
                    "settingInjectNoItemList",
                    "SettingHook: 未找到可注入的菜单分组，跳过注入（data=${data.size}）"
                )
                return
            }

        // 同一个列表实例内去重（App 可能复用 group 对象反复 notify）
        val alreadyInTarget = targetList.any { item ->
            item?.javaClass == menuGroupItemClass &&
                (try {
                    item.getIntField("id") == SETTING_ID
                } catch (_: Throwable) {
                    item.getLongField("id") == SETTING_ID.toLong()
                })
        }
        if (alreadyInTarget) return

        val item = makeSettingItem() ?: run {
            Log.d("SettingHook: makeSettingItem 返回 null，跳过注入")
            return
        }
        targetList.add(if (targetList.isEmpty()) 0 else targetList.lastIndex, item)
        Log.d("SettingHook: 已注入设置项（组数=${data.size}，项数=${targetList.size}）")
    }

    /**
     * 递归遍历 View 树，查找第一个 RecyclerView 实例。
     */
    private fun findFirstRecyclerView(root: View): View? {
        if (rvClass?.isInstance(root) == true) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) {
            findFirstRecyclerView(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    private val rvClass: Class<*>? by lazy {
        "androidx.recyclerview.widget.RecyclerView".findClassOrNull(mClassLoader)
            ?: "android.support.v7.widget.RecyclerView".findClassOrNull(mClassLoader)
    }

    companion object {
        const val START_SETTING_KEY = "biliroaming_start_setting"
        const val SETTING_URI = "bilibili://biliroaming"
        const val SETTING_ID = 114514

        /** setAdapter 后延迟注入（保留原 1200ms：部分版本数据晚于 setAdapter 就绪）。 */
        private const val SET_ADAPTER_INJECT_DELAY_MS = 1200L

        /** 底部「我的」标签长按入口的延迟（原 1200ms）。 */
        private const val BOTTOM_TAB_ENTRY_DELAY_MS = 1200L

        /** RecyclerView.Adapter 需要挂载的 notify* 方法名（基类 + 覆写补钩共用）。 */
        private val NOTIFY_METHOD_NAMES = listOf(
            "notifyDataSetChanged", "notifyItemRangeChanged",
            "notifyItemRangeInserted", "notifyItemRangeRemoved", "notifyItemChanged"
        )

        fun makeSettingItem(): Any? {
            val item = instance.menuGroupItemClass?.new() ?: return null
            try {
                item.setIntField("id", SETTING_ID)
            } catch (_: Throwable) {
                item.setLongField("id", SETTING_ID.toLong())
            }
            item.setObjectField("title", "哔哩漫游设置")
                .setObjectField(
                    "icon",
                    "https://i0.hdslb.com/bfs/album/276769577d2a5db1d9f914364abad7c5253086f6.png"
                )
                .setObjectField("uri", SETTING_URI)
            item.setIntField("visible", 1)
            return item
        }
    }
}
