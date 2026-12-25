package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*
import java.lang.reflect.Constructor
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 9.8.0 新版首页框架（HomeFrame）适配：自定义底部栏 / 顶部频道 / 右上角游戏中心净化。
 *
 * 新版不再走 fastjson 的 MainResourceManager$TabResponse，而是 kotlinx.serialization 的
 * HomeTabResponse -> HomeTabData（9.8.0 为 qk1.j，字段 a/b/c 即序列化名 top/tab/bottom）
 * -> HomeTabItemData（9.8.0 为 qk1.k，字段 a 为 JSON 的 "id"，即旧版 tabId）。
 *
 * 数据源：
 *  - HomeFrameDataRepo（tv.danmaku.bili.khomedata.repo.a）静态字段 b 是
 *    MutableStateFlow<HomeTabData>，挂它的 setValue；
 *  - HomeFrameState（kk1.a）构造函数第二个参数也是 HomeTabData，作为双保险。
 *
 * 所有处理都生成新的 HomeTabData 副本，绝不修改原对象，避免污染 home_tab_v2_new.data 缓存。
 */
class HomeTabV2Hook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var homeTabDataClass: Class<*>? = null
    private var homeTabItemClass: Class<*>? = null
    private var homeTabDataCtor: Constructor<*>? = null
    private var homeTabItemCtor: Constructor<*>? = null

    /** 已经处理过的副本（按对象身份比较），避免二次过滤把已隐藏项从候选列表里丢掉。 */
    private val processedTabs: MutableSet<Any> =
        Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    override fun startHook() {
        val dataClass = "qk1.j".findClassOrNull(mClassLoader)
            ?: "tv.danmaku.bili.khomeapi.frame.HomeTabData".findClassOrNull(mClassLoader)
            ?: run {
                Log.d("HomeTabV2Hook: 未找到 HomeTabData")
                return
            }
        val itemClass = "qk1.k".findClassOrNull(mClassLoader)
            ?: "tv.danmaku.bili.khomeapi.frame.HomeTabItemData".findClassOrNull(mClassLoader)
            ?: run {
                Log.d("HomeTabV2Hook: 未找到 HomeTabItemData")
                return
            }
        homeTabDataClass = dataClass
        homeTabItemClass = itemClass

        val topLeftType = runCatchingOrNull {
            dataClass.getDeclaredField("e").type
        } ?: Any::class.java
        homeTabDataCtor = runCatchingOrNull {
            dataClass.getConstructor(
                List::class.java, List::class.java, List::class.java,
                List::class.java, topLeftType
            ).apply { isAccessible = true }
        }
        homeTabItemCtor = runCatchingOrNull {
            itemClass.declaredConstructors.firstOrNull { it.parameterTypes.size == 18 }
                ?.apply { isAccessible = true }
        }
        if (homeTabDataCtor == null) {
            Log.d("HomeTabV2Hook: HomeTabData 五参构造函数未找到")
            return
        }
        if (homeTabItemCtor == null) {
            Log.d("HomeTabV2Hook: HomeTabItemData 构造函数未找到")
        }

        hookHomeFrameDataRepo(dataClass)
        hookHomeFrameState(dataClass)
        Log.d("HomeTabV2Hook: 已安装（HomeTabData=${dataClass.name}）")
    }

    private fun hookHomeFrameDataRepo(dataClass: Class<*>) {
        val repoClass = "tv.danmaku.bili.khomedata.repo.a".findClassOrNull(mClassLoader)
            ?: run {
                Log.d("HomeTabV2Hook: 未找到 HomeFrameDataRepo")
                return
            }
        val flow = runCatchingOrNull {
            repoClass.getStaticObjectField("b")
        } ?: run {
            Log.d("HomeTabV2Hook: HomeFrameDataRepo.b 静态流未找到")
            return
        }
        val setValue = flow.javaClass.methods.firstOrNull {
            it.name == "setValue" && it.parameterTypes.size == 1
        } ?: flow.javaClass.declaredMethods.firstOrNull {
            it.name == "setValue" && it.parameterTypes.size == 1
        } ?: run {
            Log.d("HomeTabV2Hook: MutableStateFlow.setValue 未找到")
            return
        }
        setValue.hookBeforeMethod { param ->
            // 按对象引用过滤，避免影响其它 StateFlowImpl
            if (param.thisObject !== flow) return@hookBeforeMethod
            val value = param.args.getOrNull(0) ?: return@hookBeforeMethod
            if (!dataClass.isInstance(value)) return@hookBeforeMethod
            val processed = processHomeTabData(value) ?: return@hookBeforeMethod
            if (processed !== value) param.args[0] = processed
        }
        Log.d("HomeTabV2Hook: HomeFrameDataRepo 静态 StateFlow 已挂钩")
    }

    private fun hookHomeFrameState(dataClass: Class<*>) {
        val stateClass = "kk1.a".findClassOrNull(mClassLoader) ?: run {
            Log.d("HomeTabV2Hook: 未找到 HomeFrameState")
            return
        }
        var hooked = 0
        stateClass.declaredConstructors.forEach { ctor ->
            val index = ctor.parameterTypes.indexOfFirst { it == dataClass }
            if (index < 0) return@forEach
            ctor.hookBeforeMethod { param ->
                val value = param.args.getOrNull(index) ?: return@hookBeforeMethod
                if (!dataClass.isInstance(value)) return@hookBeforeMethod
                val processed = processHomeTabData(value) ?: return@hookBeforeMethod
                if (processed !== value) param.args[index] = processed
            }
            hooked++
        }
        Log.d("HomeTabV2Hook: HomeFrameState 构造函数钩子=$hooked")
    }

    private fun processHomeTabData(data: Any): Any? {
        if (processedTabs.contains(data)) return data
        val itemClass = homeTabItemClass ?: return data

        val rawTop = data.getObjectFieldOrNull("a") as? List<*>
        val rawTab = data.getObjectFieldOrNull("b") as? List<*>
        val rawBottom = data.getObjectFieldOrNull("c") as? List<*>
        // 初始化占位对象（top/tab/bottom 全空）直接跳过，避免误清空 bottomItems 候选列表。
        if (rawTop.isNullOrEmpty() && rawTab.isNullOrEmpty() && rawBottom.isNullOrEmpty()) {
            return data
        }

        val newTop = processTopList(rawTop, itemClass)
        val newTab = processTopTabs(rawTab, itemClass)
        val newBottom = processBottomList(rawBottom, itemClass)

        val ctor = homeTabDataCtor ?: return data
        val copy = runCatchingOrNull {
            ctor.newInstance(
                newTop,
                newTab,
                newBottom,
                data.getObjectFieldOrNull("d"),
                data.getObjectFieldOrNull("e")
            )
        } ?: run {
            Log.d("HomeTabV2Hook: 生成 HomeTabData 副本失败")
            return data
        }
        processedTabs.add(copy)
        return copy
    }

    /** 顶部频道：customize_home_tab 隐藏 + add_bangumi/add_movie/add_korea 追加。 */
    private fun processTopTabs(raw: List<*>?, itemClass: Class<*>): List<*>? {
        if (raw == null) return null
        val tab = raw.toMutableList()

        var hasBangumiCN = false
        var hasBangumiTW = false
        var hasMovieCN = false
        var hasMovieTW = false
        var hasKoreaHK = false
        var hasKoreaTW = false
        tab.forEach { item ->
            if (item == null || !itemClass.isInstance(item)) return@forEach
            when (itemUri(item)) {
                "bilibili://pgc/bangumi_v2",
                "bilibili://pgc/home" -> hasBangumiCN = true

                "bilibili://following/home_activity_tab/6544" -> hasBangumiTW = true

                "bilibili://pgc/cinema_v2",
                "bilibili://pgc/home?home_flow_type=2" -> hasMovieCN = true

                "bilibili://following/home_activity_tab/168644" -> hasMovieTW = true
                "bilibili://following/home_activity_tab/163541" -> hasKoreaHK = true
                "bilibili://following/home_activity_tab/95636" -> hasKoreaTW = true
            }
        }

        if (sPrefs.getBoolean("add_bangumi", false)) {
            if (!hasBangumiCN) {
                createTabItem("50", "追番（大陸）", "bilibili://pgc/home", "bangumi", 50)
                    ?.let { tab.add(it) }
            }
            if (!hasBangumiTW) {
                createTabItem(
                    "60", "追番（港澳台）",
                    "bilibili://following/home_activity_tab/6544", "bangumi", 60
                )?.let { tab.add(it) }
            }
        }
        if (sPrefs.getBoolean("add_movie", false)) {
            if (!hasMovieCN) {
                createTabItem(
                    "70", "影視（大陸）",
                    "bilibili://pgc/home?home_flow_type=2", "film", 70
                )?.let { tab.add(it) }
            }
            if (!hasMovieTW) {
                createTabItem(
                    "80", "戏剧（港澳台）",
                    "bilibili://following/home_activity_tab/168644", "jptv", 80
                )?.let { tab.add(it) }
            }
        }
        if (sPrefs.getBoolean("add_korea", false)) {
            if (!hasKoreaHK) {
                createTabItem(
                    "803", "韩综（港澳）",
                    "bilibili://following/home_activity_tab/163541", "koreavhk", 803
                )?.let { tab.add(it) }
            }
            if (!hasKoreaTW) {
                createTabItem(
                    "804", "韩综（台湾）",
                    "bilibili://following/home_activity_tab/95636", "koreavtw", 804
                )?.let { tab.add(it) }
            }
        }

        val purifyTabSet = sPrefs.getStringSet("customize_home_tab", emptySet()) ?: emptySet()
        if (purifyTabSet.isEmpty()) return tab
        tab.removeAll { item ->
            if (item == null || !itemClass.isInstance(item)) return@removeAll false
            when (itemUri(item)) {
                "bilibili://live/home" -> purifyTabSet.contains("live")
                "bilibili://pegasus/promo" -> purifyTabSet.contains("promo")
                "bilibili://pegasus/hottopic" -> purifyTabSet.contains("hottopic")
                "bilibili://pgc/bangumi_v2",
                "bilibili://pgc/home",
                "bilibili://following/home_activity_tab/6544" -> purifyTabSet.contains("bangumi")

                "bilibili://pgc/cinema_v2",
                "bilibili://pgc/home?home_flow_type=2",
                "bilibili://following/home_activity_tab/168644" -> purifyTabSet.contains("movie")

                "bilibili://following/home_activity_tab/95636",
                "bilibili://following/home_activity_tab/163541" -> purifyTabSet.contains("korea")

                else -> purifyTabSet.contains("other_tabs")
            }
        }
        return tab
    }

    /** 底部导航栏：写入 JsonHook.bottomItems 候选列表并过滤 hided_bottom_items。 */
    private fun processBottomList(raw: List<*>?, itemClass: Class<*>): List<*>? {
        if (raw == null) return null
        // 空列表通常是初始化/占位数据，不清空已有候选项。
        if (raw.isEmpty()) return raw
        val hides = sPrefs.getStringSet("hided_bottom_items", mutableSetOf()) ?: mutableSetOf()
        JsonHook.bottomItems.clear()
        val result = ArrayList<Any?>()
        for (item in raw) {
            if (item == null || !itemClass.isInstance(item)) {
                result.add(item)
                continue
            }
            val id = item.getObjectFieldOrNull("a")?.toString()
            val rawName = item.getObjectFieldOrNull("b")?.toString()
            val uri = item.getObjectFieldOrNull("c")?.toString()
            val name = bottomItemName(rawName, id, uri)
            val showing = id == null || id !in hides
            JsonHook.bottomItems.add(JsonHook.BottomItem(name, uri, id, showing))
            if (showing) result.add(item)
        }
        return result
    }

    /** 底栏中间「发布」等按钮没有 name，给一个可读的默认名称，避免设置页显示 null。 */
    private fun bottomItemName(rawName: String?, id: String?, uri: String?): String {
        if (!rawName.isNullOrBlank() && rawName != "null") return rawName
        if (uri?.contains("publish", true) == true ||
            uri?.contains("upload", true) == true ||
            id?.contains("publish", true) == true ||
            id?.contains("upload", true) == true
        ) return "发布"
        return "未命名"
    }

    /** 右上角 game_center 净化（对应旧版 data.top 的处理）。 */
    private fun processTopList(raw: List<*>?, itemClass: Class<*>): List<*>? {
        if (raw == null) return null
        if (!(sPrefs.getBoolean("purify_game", false) &&
                    sPrefs.getBoolean("hidden", false))
        ) return raw
        val result = ArrayList<Any?>()
        for (item in raw) {
            if (item != null && itemClass.isInstance(item)) {
                val uri = itemUri(item)
                if (uri != null && uri.startsWith("bilibili://game_center/home")) continue
            }
            result.add(item)
        }
        return result
    }

    private fun createTabItem(
        tabId: String,
        name: String,
        uri: String,
        reportId: String,
        pos: Int
    ): Any? {
        val ctor = homeTabItemCtor ?: return null
        return runCatchingOrNull {
            // HomeTabItemData(mask, id, name, uri, icon, iconSelected, selected, pos,
            //                 reportId, redDot, animateIcon, extension, dialogItems,
            //                 type, tabBubble, clickAnim, expiredAt, extras)
            ctor.newInstance(
                // seen1 掩码：0xC7 = 1 | 2 | 4 | 64 | 128，对应字段 a/b/c/g/h
                // （id / name / uri / pos / tab_id）；传 0 会被构造函数覆写成 null/0。
                0xC7,
                tabId, name, uri, null, null,
                0, pos, reportId,
                null, null, null, null,
                0, null, null, 0L, null
            )
        }
    }

    private fun itemUri(item: Any?): String? =
        item?.getObjectFieldOrNull("c")?.toString()
}
