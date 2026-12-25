package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.SettingDialog
import me.iacn.biliroaming.ui.MaterialSettingsActions
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Constructor
import java.lang.reflect.Proxy
import kotlin.math.abs


class SettingHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var startSetting = false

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

    /** 底部标签长按入口是否已提示过失败（避免刷屏）。 */
    @Volatile
    private var bottomTabEntryReported = false

    /** Compose 底部栏宿主（app:id/tab_host，弱引用）。 */
    private var composeTabHostRef: java.lang.ref.WeakReference<View>? = null

    /** Compose 底部栏长按的 dispatchTouchEvent 钩子是否已安装（全局只装一次）。 */
    @Volatile
    private var composeTouchHookInstalled = false

    /** Compose 底部栏长按状态。 */
    private val composeMainHandler = Handler(Looper.getMainLooper())
    private var composeLongPressRunnable: Runnable? = null
    private var composeDownEvent: MotionEvent? = null
    private var composeDownX = 0f
    private var composeDownY = 0f
    private var composeDownOnMine = false
    private var composeDownSlop = 0f
    private var composeLongPressFired = false
    private var composeDownActivityRef: java.lang.ref.WeakReference<Activity>? = null
    private var composeDownTabHostRef: java.lang.ref.WeakReference<View>? = null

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

    override fun startHook() {
        Log.d("startHook: Setting")

        instance.splashActivityClass?.hookBeforeMethod("onCreate", Bundle::class.java) { param ->
            val self = param.thisObject as Activity
            startSetting = self.intent.hasExtra(START_SETTING_KEY)
        }

        instance.mainActivityClass?.hookAfterMethod("onNewIntent", Intent::class.java) { param ->
            val activity = param.thisObject as? Activity ?: return@hookAfterMethod
            val intent = param.args[0] as? Intent
            // 独立模块 App 改用 NEW_TASK | SINGLE_TOP | CLEAR_TOP 后，已有实例会走
            // onNewIntent 而不是 onResume 检查 Intent；这里补上 START_SETTING_KEY 的处理。
            if (startSetting || intent?.hasExtra(START_SETTING_KEY) == true) {
                startSetting = false
                intent?.removeExtra(START_SETTING_KEY)
                activity.intent?.removeExtra(START_SETTING_KEY)
                SettingDialog.show(activity)
            }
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
            // 底部「我的」标签长按入口：原先在同一个 onResume 上又单独挂了一个 hook（报告 D-08），
            // 这里合并为一个 hook，两项行为都保留。
            activity.window?.decorView?.postDelayed({
                runCatching {
                    installMineTabLongPress(activity)
                }.onFailure { Log.d("SettingHook: 底部标签入口安装失败 $it") }
            }, BOTTOM_TAB_ENTRY_DELAY_MS)
        }

        // 图片取色：监听宿主 Activity 的 onActivityResult 拿到用户选择的图片
        instance.mainActivityClass?.hookAfterMethod(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            android.content.Intent::class.java
        ) { param ->
            val requestCode = param.args[0] as? Int ?: return@hookAfterMethod
            if (requestCode != MaterialSettingsActions.IMAGE_PICK_REQUEST) {
                return@hookAfterMethod
            }
            val resultCode = param.args[1] as? Int ?: return@hookAfterMethod
            val activity = param.thisObject as? Activity ?: return@hookAfterMethod
            if (resultCode == Activity.RESULT_OK) {
                val data = param.args[2] as? android.content.Intent
                MaterialSettingsActions.handleImageResult(activity, data?.data)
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

        // 9.8.0 新版 Compose「我的」页（MineV2）：数据层注入 + 点击处理 + BLRouter 兜底
        runCatching { MineV2Hook(mClassLoader).startHook() }
            .onFailure { Log.e("SettingHook: MineV2Hook 启动失败 $it") }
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
            val first = list.firstOrNull() ?: continue
            val itemList = first.getObjectFieldOrNullAs<MutableList<Any>>("itemList")
                ?: continue
            if (itemList.any { it != null && it.javaClass == menuGroupItemClass }) {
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
    private fun installMineTabLongPress(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        if (decor.width <= 0 || decor.height <= 0) return
        val target = findBottomMineTab(decor, decor.height)
        if (target == null) {
            // 9.8.0 大屏/折叠屏/灰度设备切到全 Compose 底部栏后，View 树里没有 TextView，
            // 传统 findBottomMineTab 必然返回 null，改用 Compose 语义树 + 触摸兜底。
            installComposeMineTabLongPress(activity)
            if (!bottomTabEntryReported) {
                bottomTabEntryReported = true
                Log.d("SettingHook: 未找到底部「我的」标签（尝试 Compose 兜底）")
            }
            return
        }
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
            if (location[1] > screenHeight * 0.85) {
                val label = when (view) {
                    is android.widget.TextView -> view.text?.toString()
                    else -> view.contentDescription?.toString()
                }
                if (!label.isNullOrEmpty() && label.contains("我的")) {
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

    // ------------------------------------------------------------------ Compose 底部栏长按

    /**
     * Compose 底部栏长按打开设置。
     *
     * 1) 定位 app:id/tab_host 内的 AndroidComposeView，通过 accessibilityNodeProvider
     *    遍历语义节点，取文本/描述含「我的」的屏幕矩形；语义树尚未就绪时退回右侧区域；
     * 2) 沿 superclass 找到真正声明 dispatchTouchEvent(MotionEvent) 的类（MainActivityV2
     *    本身没有覆写，通常是 android.app.Activity）挂 before hook，按 mainCls.isInstance
     *    过滤；检测到在「我的」标签区域长按后弹出设置并吞掉抬手事件，同时向 tab_host
     *    补发 ACTION_CANCEL，避免 Compose 把这次抬手当成点击切页。
     */
    private fun installComposeMineTabLongPress(activity: Activity) {
        val tabHostId = runCatchingOrNull { getId("tab_host") } ?: 0
        if (tabHostId == 0) return
        val decor = activity.window?.decorView ?: return
        val tabHost = runCatchingOrNull { decor.findViewById<View>(tabHostId) }
            ?: runCatchingOrNull { activity.findViewById<View>(tabHostId) }
            ?: return
        if (!tabHost.isShown) return
        composeTabHostRef = java.lang.ref.WeakReference(tabHost)
        if (!composeTouchHookInstalled) {
            installComposeTouchHook()
        }
        Log.dThrottled(
            "composeTabEntry",
            "SettingHook: 已为 Compose 底部栏安装长按设置入口"
        )
    }

    private fun installComposeTouchHook() {
        val mainCls = instance.mainActivityClass ?: return
        var declaring: Class<*>? = mainCls
        var target: java.lang.reflect.Method? = null
        while (declaring != null && declaring != Any::class.java) {
            target = declaring.declaredMethods.firstOrNull { m ->
                m.name == "dispatchTouchEvent" &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == MotionEvent::class.java
            }
            if (target != null) break
            declaring = declaring.superclass
        }
        val method = target ?: run {
            Log.d("SettingHook: 未找到 dispatchTouchEvent(MotionEvent) 声明类")
            return
        }
        method.hookBeforeMethod { param ->
            if (!mainCls.isInstance(param.thisObject)) return@hookBeforeMethod
            val activity = param.thisObject as? Activity ?: return@hookBeforeMethod
            val event = param.args.getOrNull(0) as? MotionEvent ?: return@hookBeforeMethod
            handleComposeTouch(activity, event, param)
        }
        composeTouchHookInstalled = true
        Log.d("SettingHook: Compose 底部栏触摸钩子已安装（${declaring?.name}）")
    }

    private fun handleComposeTouch(
        activity: Activity,
        event: MotionEvent,
        param: de.robv.android.xposed.XC_MethodHook.MethodHookParam
    ) {
        val action = event.actionMasked
        // 长按已经触发：吞掉本次手势剩余事件（MOVE/UP），等抬手后复位；
        // 若等不到抬手就来了新的 DOWN，则直接复位并正常处理。
        if (composeLongPressFired) {
            if (action == MotionEvent.ACTION_DOWN) {
                composeLongPressFired = false
            } else {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    composeLongPressFired = false
                }
                param.result = true
                return
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                cancelComposeLongPress()
                composeDownOnMine = false
                val tabHost = composeTabHostRef?.get()
                    ?.takeIf { it.isAttachedToWindow && it.isShown }
                    ?: findTabHost(activity) ?: return
                composeTabHostRef = java.lang.ref.WeakReference(tabHost)
                val hostRect = viewScreenRect(tabHost)
                if (hostRect.width() <= 0 || hostRect.height() <= 0) return
                val x = event.rawX.toInt()
                val y = event.rawY.toInt()
                if (!hostRect.contains(x, y)) return
                val mineRect = findComposeMineTabRect(tabHost, hostRect)
                    ?: fallbackMineRect(hostRect)
                if (!mineRect.contains(x, y)) return
                composeDownX = event.rawX
                composeDownY = event.rawY
                composeDownSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
                composeDownOnMine = true
                composeDownActivityRef = java.lang.ref.WeakReference(activity)
                composeDownTabHostRef = java.lang.ref.WeakReference(tabHost)
                composeDownEvent = runCatchingOrNull { MotionEvent.obtain(event) }
                scheduleComposeLongPress()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!composeDownOnMine) return
                if (abs(event.rawX - composeDownX) > composeDownSlop ||
                    abs(event.rawY - composeDownY) > composeDownSlop
                ) {
                    composeDownOnMine = false
                    cancelComposeLongPress()
                }
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                composeDownOnMine = false
                cancelComposeLongPress()
            }
        }
    }

    /** 到点直接触发长按并立即补发 ACTION_CANCEL，不必等抬手，手感更自然。 */
    private fun scheduleComposeLongPress() {
        val threshold = ViewConfiguration.getLongPressTimeout()
            .toLong().coerceAtLeast(400L)
        val runnable = Runnable {
            composeLongPressRunnable = null
            if (!composeDownOnMine) return@Runnable
            composeDownOnMine = false
            composeLongPressFired = true
            val downEvent = composeDownEvent
            composeDownEvent = null
            val host = composeDownTabHostRef?.get() ?: composeTabHostRef?.get()
            if (host != null && downEvent != null) sendComposeCancel(host, downEvent)
            downEvent?.let { runCatching { it.recycle() } }
            val act = composeDownActivityRef?.get()
            if (act == null || act.isFinishing || act.isDestroyed) return@Runnable
            Log.d("SettingHook: 通过底部「我的」标签长按打开设置（Compose）")
            runCatching { SettingDialog.show(act) }
                .onFailure { Log.e("SettingHook: Compose 长按打开设置失败 $it") }
        }
        composeLongPressRunnable = runnable
        composeMainHandler.postDelayed(runnable, threshold)
    }

    private fun cancelComposeLongPress() {
        composeLongPressRunnable?.let { composeMainHandler.removeCallbacks(it) }
        composeLongPressRunnable = null
        composeDownEvent?.let { runCatching { it.recycle() } }
        composeDownEvent = null
    }

    private fun findTabHost(activity: Activity): View? {
        val id = runCatchingOrNull { getId("tab_host") } ?: 0
        if (id == 0) return null
        val decor = activity.window?.decorView ?: return null
        return runCatchingOrNull { decor.findViewById<View>(id) }
            ?: runCatchingOrNull { activity.findViewById<View>(id) }
    }

    private fun viewScreenRect(view: View): Rect {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Rect(
            location[0], location[1],
            location[0] + view.width, location[1] + view.height
        )
    }

    private fun fallbackMineRect(hostRect: Rect): Rect {
        val width = hostRect.width()
        return Rect(hostRect.left + width * 3 / 4, hostRect.top, hostRect.right, hostRect.bottom)
    }

    private fun findAndroidComposeView(root: View): View? {
        if (root.javaClass.name.contains("AndroidComposeView", true)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = runCatchingOrNull { root.getChildAt(i) } ?: continue
                findAndroidComposeView(child)?.let { return it }
            }
        }
        return null
    }

    /**
     * 遍历 Compose 语义树，返回文本/描述含「我的」的节点屏幕矩形并集；
     * 同时把矩形扩展到 tab_host 的完整高度，避免只点到文字本身才算命中。
     */
    private fun findComposeMineTabRect(tabHost: View, hostRect: Rect): Rect? {
        val composeView = findAndroidComposeView(tabHost) ?: return null
        val provider = runCatchingOrNull { composeView.accessibilityNodeProvider } ?: return null
        val root = runCatchingOrNull {
            provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        } ?: return null
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val union = Rect()
        var found = false
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 3000) {
            val node = queue.removeFirst()
            val text = runCatchingOrNull { node.text?.toString() }.orEmpty()
            val desc = runCatchingOrNull { node.contentDescription?.toString() }.orEmpty()
            if (text.contains("我的") || desc.contains("我的")) {
                val rect = Rect()
                runCatching { node.getBoundsInScreen(rect) }
                if (rect.width() > 0 && rect.height() > 0) {
                    if (!found) {
                        union.set(rect)
                        found = true
                    } else {
                        union.union(rect)
                    }
                }
            }
            val childCount = runCatchingOrNull { node.childCount } ?: 0
            for (i in 0 until childCount) {
                val child = getAccessibilityChild(provider, node, i) ?: continue
                queue.add(child)
            }
        }
        if (!found) return null
        val density = tabHost.resources.displayMetrics.density
        val horizontalPad = (16f * density).toInt()
        union.left -= horizontalPad
        union.right += horizontalPad
        union.top = minOf(union.top, hostRect.top)
        union.bottom = maxOf(union.bottom, hostRect.bottom)
        if (!union.intersect(hostRect)) return null
        return union
    }

    private fun getAccessibilityChild(
        provider: AccessibilityNodeProvider,
        node: AccessibilityNodeInfo,
        index: Int
    ): AccessibilityNodeInfo? {
        runCatchingOrNull { node.getChild(index) }?.let { return it }
        // 部分 ROM 上直接 getChild 拿不到虚拟子节点，退回 hidden getChildId + provider 构造
        val childId = runCatchingOrNull {
            val method = AccessibilityNodeInfo::class.java.getMethod(
                "getChildId", Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            (method.invoke(node, index) as Number).toLong()
        } ?: return null
        // AccessibilityNodeInfo.getChildId 返回的 long 中，高 32 位才是虚拟节点 ID，
        // 低 32 位是宿主视图 ID；直接 toInt() 会拿到宿主 ID，导致遍历不到 Compose 子节点。
        val virtualViewId = (childId ushr 32).toInt()
        return runCatchingOrNull { provider.createAccessibilityNodeInfo(virtualViewId) }
    }

    private fun sendComposeCancel(tabHost: View, event: MotionEvent) {
        runCatching {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            tabHost.dispatchTouchEvent(cancel)
            cancel.recycle()
        }.onFailure { Log.d("SettingHook: 补发 ACTION_CANCEL 失败 $it") }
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

        val targetList = data.lastOrNull()
            ?.getObjectFieldOrNullAs<MutableList<Any>>("itemList")
            ?: run {
                Log.dThrottled(
                    "settingInjectNoItemList",
                    "SettingHook: 最后一组没有 itemList，跳过注入（data=${data.size}）"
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
