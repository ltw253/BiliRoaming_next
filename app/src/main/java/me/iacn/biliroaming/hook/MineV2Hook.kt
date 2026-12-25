package me.iacn.biliroaming.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import me.iacn.biliroaming.SettingDialog
import me.iacn.biliroaming.utils.*
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * 9.8.0 新版 Compose「我的」页（MineV2）适配。
 *
 * 大屏 / 折叠屏 / 灰度设备在云控生效后会切到：
 *  - AccountMineData：tv.danmaku.bili.ui.main2.mineV2.a，字段 e 为 List<MenuGroupV2>
 *  - MenuGroupV2 / MenuGroupV2$Item：com.bilibili.lib.homepage.mine.*
 *  - 点击执行类：tv.danmaku.bili.ui.main2.mineV2.Q$k（持有 MenuGroupV2.Item 字段 a）
 *
 * 这里只处理数据副本，绝不原地修改 AccountMineData 持有的原始 AccountMineV2 /
 * MenuGroupV2，避免 AccountMineStorageV2 把过滤后的结果写回 account_mine_2.data。
 */
class MineV2Hook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var groupCtor: Constructor<*>? = null
    private var itemCopyMethod: Method? = null
    private var itemCtor: Constructor<*>? = null

    /** 防止 processGroups 重入（例如构造副本时再次触发 AccountMineData 构造钩子）。 */
    private val processingGuard = ThreadLocal<Boolean>()

    override fun startHook() {
        val accountMineDataClass = "tv.danmaku.bili.ui.main2.mineV2.a"
            .findClassOrNull(mClassLoader) ?: run {
                Log.d("MineV2Hook: 未找到 AccountMineData（当前版本非 MineV2 架构）")
                return
            }
        val groupClass = "com.bilibili.lib.homepage.mine.MenuGroupV2"
            .findClassOrNull(mClassLoader) ?: run {
                Log.d("MineV2Hook: 未找到 MenuGroupV2")
                return
            }
        val itemClass = "com.bilibili.lib.homepage.mine.MenuGroupV2\$Item"
            .findClassOrNull(mClassLoader) ?: run {
                Log.d("MineV2Hook: 未找到 MenuGroupV2\$Item")
                return
            }

        resolveReflection(groupClass, itemClass)
        hookAccountMineData(accountMineDataClass, groupClass, itemClass)
        hookSettingItemClick(itemClass)
        hookRouterFallback()
        Log.d("MineV2Hook: 已安装（AccountMineData=${accountMineDataClass.name}）")
    }

    private fun resolveReflection(groupClass: Class<*>, itemClass: Class<*>) {
        val buttonType = fieldType(groupClass, "button")
        val moduleMngType = fieldType(groupClass, "moduleMngInfo")
        groupCtor = runCatchingOrNull {
            groupClass.getConstructor(
                String::class.java, List::class.java, Int::class.javaPrimitiveType,
                buttonType, moduleMngType, Int::class.javaPrimitiveType,
                String::class.java, String::class.java, String::class.java, String::class.java,
                Int::class.javaPrimitiveType, String::class.java, String::class.java,
                Int::class.javaPrimitiveType, List::class.java
            ).apply { isAccessible = true }
        }
        itemCopyMethod = (itemClass.declaredMethods.firstOrNull {
            it.name == "copy" && it.parameterTypes.size == 22
        } ?: itemClass.methods.firstOrNull {
            it.name == "copy" && it.parameterTypes.size == 22
        })?.apply { isAccessible = true }
        itemCtor = itemCopyMethod?.let { copy ->
            runCatchingOrNull {
                itemClass.getConstructor(*copy.parameterTypes).apply { isAccessible = true }
            } ?: runCatchingOrNull {
                itemClass.declaredConstructors.firstOrNull {
                    it.parameterTypes.size == 22
                }?.apply { isAccessible = true }
            }
        }
        if (groupCtor == null) Log.d("MineV2Hook: MenuGroupV2 构造函数未找到")
        if (itemCopyMethod == null) Log.d("MineV2Hook: MenuGroupV2\$Item.copy 未找到")
        if (itemCtor == null) Log.d("MineV2Hook: MenuGroupV2\$Item 构造函数未找到")
    }

    private fun fieldType(cls: Class<*>, name: String): Class<*> =
        runCatchingOrNull { cls.getDeclaredField(name).type } ?: Any::class.java

    private fun hookAccountMineData(
        cls: Class<*>,
        groupClass: Class<*>,
        itemClass: Class<*>
    ) {
        val ctor = cls.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size == 10 && c.parameterTypes.getOrNull(4) == List::class.java
        } ?: cls.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size >= 5 && c.parameterTypes.getOrNull(4) == List::class.java
        }
        if (ctor == null) {
            Log.d("MineV2Hook: 未找到 AccountMineData 主构造函数")
            return
        }
        ctor.hookBeforeMethod { param ->
            val raw = param.args.getOrNull(4) as? List<*> ?: return@hookBeforeMethod
            param.args[4] = processGroups(raw, groupClass, itemClass)
            // remove_vip_section：V2 Compose 大会员模组由 AccountMineData 的
            // VipThemeDetailInfo / MineVipModuleManager 驱动；这两个字段可空，
            // 置空即可关闭模组，且不会改到被 AccountMineStorageV2 缓存的 AccountMineV2。
            if (sPrefs.getBoolean("main_func", false) &&
                sPrefs.getBoolean("remove_vip_section", false)
            ) {
                if (param.args.size > 2) param.args[2] = null
                if (param.args.size > 3) param.args[3] = null
            }
        }
    }

    private fun processGroups(
        rawGroups: List<*>,
        groupClass: Class<*>,
        itemClass: Class<*>
    ): List<Any?> {
        if (processingGuard.get() == true) return rawGroups
        processingGuard.set(true)
        try {
            return processGroupsInternal(rawGroups, groupClass, itemClass)
        } finally {
            processingGuard.set(false)
        }
    }

    private fun processGroupsInternal(
        rawGroups: List<*>,
        groupClass: Class<*>,
        itemClass: Class<*>
    ): List<Any?> {
        // 净化/自定义开关都受 main_func 总开关控制；仅「哔哩漫游设置」入口注入不受影响。
        val mainEnabled = sPrefs.getBoolean("main_func", false)
        val hides: Set<String> = if (mainEnabled) {
            sPrefs.getStringSet("hided_drawer_items", mutableSetOf()) ?: emptySet()
        } else emptySet()
        val purifyRedDot = mainEnabled && sPrefs.getBoolean("purify_drawer_reddot", false)
        // drawer_style_switch 才是样式改写总开关，未开启时保留分组原始 style。
        val styleSwitch = mainEnabled && sPrefs.getBoolean("drawer_style_switch", false)
        val style2 = styleSwitch && sPrefs.getBoolean("drawer_style", false)
        val addCustom = mainEnabled && sPrefs.getBoolean("add_custom_button", false)
        val customId = sPrefs.getString("custom_button_id", "") ?: ""
        val removeVip = mainEnabled && sPrefs.getBoolean("remove_vip_section", false)

        // 1) 收集原始分组与条目，供设置页「自定义我的页面」使用。
        //    必须在过滤前收集，否则隐藏过的项会从候选列表里消失。
        JsonHook.drawerItems.clear()
        for (g in rawGroups) {
            if (g == null || !groupClass.isInstance(g)) continue
            val title = groupTitle(g)
            if (title != null && title.isNotEmpty() && title != "null") {
                JsonHook.drawerItems.add(
                    JsonHook.BottomItem("【标题项目】", null, title, title !in hides)
                )
            }
            val items = g.getObjectFieldOrNull("itemList") as? List<*> ?: emptyList<Any?>()
            for (item in items) {
                if (item == null || !itemClass.isInstance(item)) continue
                // 已注入的「哔哩漫游设置」不进入候选列表，避免出现在自定义我的页面里。
                if (isSettingItem(item)) continue
                val titleText = itemTitle(item)
                if (titleText == null || titleText.isEmpty() || titleText == "null") continue
                val id = itemIdString(item) ?: continue
                if (addCustom && id == customId) continue
                JsonHook.drawerItems.add(
                    JsonHook.BottomItem(titleText, itemUri(item), id, id !in hides)
                )
            }
            val button = g.getObjectFieldOrNull("button")
            if (button != null) {
                val text = buttonText(button)
                if (text != null && text.isNotEmpty() && text != "null") {
                    JsonHook.drawerItems.add(
                        JsonHook.BottomItem(
                            "按钮：", buttonJumpUrl(button), text, text !in hides
                        )
                    )
                }
            }
        }

        // 2) 按设置构造新的分组/条目副本。
        var deleteTitle = true
        val processedGroups = ArrayList<Any?>()
        for (g in rawGroups) {
            if (g == null || !groupClass.isInstance(g)) {
                processedGroups.add(g)
                continue
            }
            val title = groupTitle(g)
            if (removeVip && isVipTitle(title)) continue

            val rawItems = g.getObjectFieldOrNull("itemList") as? List<*> ?: emptyList<Any?>()
            val newItems = ArrayList<Any?>()
            for (item in rawItems) {
                if (item == null || !itemClass.isInstance(item)) {
                    newItems.add(item)
                    continue
                }
                // 已注入的设置项保持原样，不允许被隐藏/自定义改写。
                if (isSettingItem(item)) {
                    newItems.add(cloneItem(item) ?: item)
                    continue
                }
                val titleText = itemTitle(item)
                val id = itemIdString(item)
                if (titleText == null || titleText.isEmpty() || titleText == "null") {
                    newItems.add(cloneItem(item) ?: item)
                    continue
                }
                if (removeVip && isVipTitle(titleText)) continue
                if (addCustom && id == customId) {
                    val oldUri = itemUri(item)
                    val oldIcon = itemIcon(item)
                    val newTitle = sPrefs.getString("custom_button_title", titleText) ?: titleText
                    val newUri = sPrefs.getString("custom_button_uri", oldUri) ?: oldUri
                    val newIcon = sPrefs.getString("custom_button_icon", oldIcon) ?: oldIcon
                    newItems.add(
                        cloneItem(item, title = newTitle, uri = newUri, icon = newIcon) ?: item
                    )
                    continue
                }
                if (id != null && id in hides) continue
                newItems.add(
                    cloneItem(item, redDot = if (purifyRedDot) 0 else null) ?: item
                )
            }

            var newButton = g.getObjectFieldOrNull("button")
            if (newButton != null) {
                val text = buttonText(newButton)
                if (text != null && text.isNotEmpty() && text in hides) newButton = null
            }

            var removeGroup = false
            if (title != null && title.isNotEmpty() && title in hides) {
                if ((title == "更多服务" || title == "更多服務") && !deleteTitle) {
                    Log.toast(
                        "自定义我的页面，【标题项目】不能只保留【创作中心】或【游戏中心】，" +
                                "因此不删除【更多服务】，请修改你的漫游设置",
                        true
                    )
                } else {
                    removeGroup = true
                }
            } else if (title != null && title.isNotEmpty()) {
                if (title == "创作中心" || title == "游戏中心" ||
                    title == "創作中心" || title == "遊戲中心"
                ) {
                    deleteTitle = false
                } else if (title == "推荐服务" || title == "推薦服務") {
                    deleteTitle = true
                }
            }
            if (removeGroup) continue

            val originalStyle = (g.getObjectFieldOrNull("style") as? Int) ?: 1
            val newStyle = if (styleSwitch) (if (style2) 2 else 1) else originalStyle
            val newGroup = cloneGroup(g, newItems, newStyle, newButton)
            processedGroups.add(newGroup ?: g)
        }

        // 3) 注入原生设置项（不受 main_func 开关影响）。
        injectSettingItem(processedGroups, rawGroups, groupClass, itemClass, styleSwitch, style2)
        return processedGroups
    }

    private fun injectSettingItem(
        groups: MutableList<Any?>,
        rawGroups: List<*>,
        groupClass: Class<*>,
        itemClass: Class<*>,
        styleSwitch: Boolean,
        style2: Boolean
    ) {
        val settingItem = makeSettingItem() ?: run {
            Log.d("MineV2Hook: 构造设置项失败")
            return
        }
        var targetIndex = groups.indexOfFirst { g ->
            val title = groupTitle(g)
            title != null && (title.contains("更多服务") || title.contains("更多服務"))
        }
        if (targetIndex < 0 && groups.isNotEmpty()) targetIndex = groups.lastIndex

        if (targetIndex < 0) {
            // 用户把全部分组都隐藏了：从原始分组克隆一个保底分组承载设置项。
            val source = rawGroups.firstOrNull { g ->
                g != null && groupClass.isInstance(g) && run {
                    val t = groupTitle(g)
                    t != null && (t.contains("更多服务") || t.contains("更多服務"))
                }
            } ?: rawGroups.firstOrNull { it != null && groupClass.isInstance(it) }
            val fallbackItems = ArrayList<Any?>()
            fallbackItems.add(settingItem)
            val fallback = source?.let {
                val originalStyle = (it.getObjectFieldOrNull("style") as? Int) ?: 1
                val style = if (styleSwitch) (if (style2) 2 else 1) else originalStyle
                cloneGroup(it, fallbackItems, style, null)
            }
            if (fallback != null) {
                groups.add(fallback)
                Log.d("MineV2Hook: 全部分组被隐藏，已克隆保底分组并注入设置项")
            } else {
                Log.d("MineV2Hook: 无可用分组，无法注入设置项")
            }
            return
        }

        val group = groups[targetIndex] ?: return
        val existing = group.getObjectFieldOrNull("itemList") as? List<*>
        val newItems = ArrayList<Any?>()
        if (existing != null) newItems.addAll(existing)
        if (containsSettingItem(newItems, itemClass)) return
        newItems.add(if (newItems.isEmpty()) 0 else newItems.lastIndex, settingItem)
        val originalStyle = (group.getObjectFieldOrNull("style") as? Int) ?: 1
        val style = if (styleSwitch) (if (style2) 2 else 1) else originalStyle
        val newGroup = cloneGroup(
            group, newItems, style, group.getObjectFieldOrNull("button")
        )
        if (newGroup != null) {
            groups[targetIndex] = newGroup
            Log.d("MineV2Hook: 已注入设置项（组数=${groups.size}，项数=${newItems.size}）")
        } else {
            Log.d("MineV2Hook: 克隆分组失败，无法注入设置项")
        }
    }

    private fun hookSettingItemClick(itemClass: Class<*>) {
        val clickClass = "tv.danmaku.bili.ui.main2.mineV2.Q\$k"
            .findClassOrNull(mClassLoader) ?: run {
                Log.d("MineV2Hook: 未找到 Q\$k 点击执行类")
                return
            }
        val method = clickClass.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].name == "tv.danmaku.bili.ui.main2.mineV2.b"
        } ?: clickClass.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterTypes.size == 1
        } ?: run {
            Log.d("MineV2Hook: 未找到 Q\$k 点击处理方法")
            return
        }
        method.hookBeforeMethod { param ->
            val item = param.thisObject.getObjectFieldOrNull("a") ?: return@hookBeforeMethod
            if (!itemClass.isInstance(item) || !isSettingItem(item)) return@hookBeforeMethod
            val fieldContext = param.args.getOrNull(0)
                ?.getObjectFieldOrNull("a") as? Context
            val context = CurrentActivity.activity
                ?: findActivity(fieldContext)
                ?: fieldContext
            if (context != null) {
                Log.d("MineV2Hook: 点击设置项，打开设置对话框")
                runCatching { SettingDialog.show(context) }
                    .onFailure { Log.e("MineV2Hook: 打开设置失败 $it") }
            }
            param.result = null
        }
    }

    private fun hookRouterFallback() {
        val routerClass = "com.bilibili.lib.blrouter.BLRouter"
            .findClassOrNull(mClassLoader) ?: return
        val requestClass = "com.bilibili.lib.blrouter.RouteRequest"
            .findClassOrNull(mClassLoader) ?: return
        routerClass.declaredMethods.filter { m ->
            m.name == "routeTo" && m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == requestClass &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[1])
        }.forEach { method ->
            method.hookBeforeMethod { param ->
                val request = param.args.getOrNull(0) ?: return@hookBeforeMethod
                val uri = runCatchingOrNull {
                    request.callMethodOrNull("getTargetUri")?.toString()
                } ?: runCatchingOrNull {
                    request.callMethodOrNull("getUniformUrl")?.toString()
                } ?: return@hookBeforeMethod
                if (uri != SettingHook.SETTING_URI &&
                    !uri.startsWith(SettingHook.SETTING_URI + "?")
                ) return@hookBeforeMethod
                val context = param.args.getOrNull(1) as? Context ?: return@hookBeforeMethod
                Log.d("MineV2Hook: BLRouter 兜底拦截 $uri")
                runCatching { SettingDialog.show(context) }
                    .onFailure { Log.e("MineV2Hook: BLRouter 打开设置失败 $it") }
                val response = runCatchingOrNull {
                    val responseClass = "com.bilibili.lib.blrouter.RouteResponse"
                        .findClassOrNull(mClassLoader) ?: return@runCatchingOrNull null
                    val codeClass = "com.bilibili.lib.blrouter.RouteResponse\$Code"
                        .findClassOrNull(mClassLoader) ?: return@runCatchingOrNull null
                    val ok = codeClass.getField("OK").get(null)
                    responseClass.getConstructor(codeClass, requestClass)
                        .newInstance(ok, request)
                }
                if (response != null) param.result = response
            }
        }
    }

    private fun findActivity(context: Context?): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }

    private fun groupTitle(group: Any?): String? =
        group?.getObjectFieldOrNull("title")?.toString()

    private fun itemTitle(item: Any?): String? =
        item?.getObjectFieldOrNull("title")?.toString()

    private fun itemUri(item: Any?): String? =
        item?.getObjectFieldOrNull("uri")?.toString()

    private fun itemIcon(item: Any?): String? =
        item?.getObjectFieldOrNull("icon")?.toString()

    private fun itemIdString(item: Any?): String? =
        item?.getObjectFieldOrNull("id")?.toString()

    private fun itemId(item: Any?): Long =
        (item?.getObjectFieldOrNull("id") as? Number)?.toLong() ?: -1L

    private fun buttonText(button: Any?): String? =
        runCatchingOrNull { button?.callMethodOrNull("getText")?.toString() }
            ?: button?.getObjectFieldOrNull("text")?.toString()

    private fun buttonJumpUrl(button: Any?): String? =
        runCatchingOrNull { button?.callMethodOrNull("getJumpUrl")?.toString() }
            ?: button?.getObjectFieldOrNull("jumpUrl")?.toString()

    private fun isSettingItem(item: Any?): Boolean =
        itemId(item) == SettingHook.SETTING_ID.toLong() ||
                itemUri(item) == SettingHook.SETTING_URI

    private fun containsSettingItem(items: List<*>, itemClass: Class<*>): Boolean =
        items.any { it != null && itemClass.isInstance(it) && isSettingItem(it) }

    private fun isVipTitle(title: String?): Boolean =
        title != null && (title.contains("大会员") || title.contains("大會員"))

    private fun cloneGroup(
        group: Any,
        itemList: List<*>,
        style: Int,
        button: Any?
    ): Any? {
        val ctor = groupCtor ?: return null
        return runCatchingOrNull {
            ctor.newInstance(
                group.getObjectFieldOrNull("title"),
                itemList,
                style,
                button,
                group.getObjectFieldOrNull("moduleMngInfo"),
                group.getObjectFieldOrNull("moduleType"),
                group.getObjectFieldOrNull("upTitle"),
                group.getObjectFieldOrNull("beUpTitle"),
                group.getObjectFieldOrNull("tipIcon"),
                group.getObjectFieldOrNull("tipTitle"),
                group.getObjectFieldOrNull("gwType"),
                group.getObjectFieldOrNull("clickBarTips"),
                group.getObjectFieldOrNull("clickLink"),
                group.getObjectFieldOrNull("viewType"),
                group.getObjectFieldOrNull("menuItemTips"),
            )
        }
    }

    private fun cloneItem(
        item: Any,
        title: String? = null,
        uri: String? = null,
        icon: String? = null,
        redDot: Int? = null,
        localShow: Boolean? = null,
        visible: Int? = null
    ): Any? {
        val copy = itemCopyMethod ?: return null
        val args = arrayOfNulls<Any?>(22)
        args[0] = item.getObjectFieldOrNull("id")
        args[1] = title ?: item.getObjectFieldOrNull("title")
        args[2] = uri ?: item.getObjectFieldOrNull("uri")
        args[3] = icon ?: item.getObjectFieldOrNull("icon")
        args[4] = item.getObjectFieldOrNull("bizKey")
        args[5] = redDot ?: item.getObjectFieldOrNull("redDot")
        args[6] = item.getObjectFieldOrNull("globalRedDot")
        args[7] = item.getObjectFieldOrNull("needLogin")
        args[8] = visible ?: item.getObjectFieldOrNull("visible")
        args[9] = item.getObjectFieldOrNull("itemMngResource")
        args[10] = item.getObjectFieldOrNull("commonOpItem")
        args[11] = item.getObjectFieldOrNull("redDotRorNew")
        args[12] = item.getObjectFieldOrNull("redDotSecond")
        args[13] = item.getObjectFieldOrNull("type")
        args[14] = item.getObjectFieldOrNull("iconResId")
        args[15] = localShow ?: item.getObjectFieldOrNull("localShow")
        args[16] = item.getObjectFieldOrNull("localRedDot")
        args[17] = item.getObjectFieldOrNull("dismissRedDotOnClicked")
        args[18] = item.getObjectFieldOrNull("hasExposure")
        args[19] = item.getObjectFieldOrNull("tempIcon")
        args[20] = item.getObjectFieldOrNull("isReportMngResourceId")
        args[21] = item.getObjectFieldOrNull("localDefault")
        return runCatchingOrNull { copy.invoke(item, *args) }
    }

    private fun makeSettingItem(): Any? {
        val ctor = itemCtor ?: return null
        return runCatchingOrNull {
            ctor.newInstance(
                SettingHook.SETTING_ID.toLong(),
                "哔哩漫游设置",
                SettingHook.SETTING_URI,
                "https://i0.hdslb.com/bfs/album/276769577d2a5db1d9f914364abad7c5253086f6.png",
                null,
                0, 0, 0, 1,
                null, null, false, null,
                0, 0, true, 0,
                false, false, null, false, false
            )
        }
    }
}
