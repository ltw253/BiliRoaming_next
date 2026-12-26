package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*
import java.lang.reflect.Modifier

/** #18 粉版 9080300。两项灰度独立下发，只在当前进程选择仍支持菜单注入的实现。 */
class LegacyHomeCompatHook(loader: ClassLoader) : BaseHook(loader) {
    override fun startHook() {
        if (sPrefs.getBoolean("main_func", false)) {
            runCatching { hookCachedTabs() }.onFailure { Log.d("LegacyHomeCompat: 底栏缓存兼容失败 $it") }
        }
        val mine = "tv.danmaku.bili.ui.main2.mine"
        if ("$mine.HomeUserCenterFragment".findClassOrNull(mClassLoader) == null ||
            "tv.danmaku.bili.ui.main2.resource.MainResourceManager".findClassOrNull(mClassLoader) == null
        ) return

        // StartupFragmentV2 和 MainActivityV2 均通过此方法选择首页框架。
        runCatching {
            val frame = mClassLoader.loadClass("tv.danmaku.bili.common.home.c")
            val switch = frame.getDeclaredMethod("b")
            check(Modifier.isStatic(switch.modifiers) && switch.returnType == Boolean::class.javaPrimitiveType)
            check(frame.getDeclaredField("b").type.name == "kotlin.Lazy")
            switch.hookAfterMethod { param ->
                if (param.result == true) {
                    param.result = false
                    Log.dThrottled("legacyHome", "LegacyHomeCompat: 新首页转回 MainResourceManager")
                }
            }
        }.onFailure { Log.d("LegacyHomeCompat: 首页兼容失败 $it") }

        // HomeUserCenterFragment$a.intercept 直接读取 E.a，保留原路由参数和徽章初始化。
        runCatching {
            val field = mClassLoader.loadClass("$mine.E").getDeclaredField("a")
            check(Modifier.isStatic(field.modifiers) && field.type.name == "kotlin.Lazy")
            field.isAccessible = true
            val disabled = mClassLoader.loadClass("kotlin.InitializedLazyImpl")
                .getDeclaredConstructor(Any::class.java).apply { isAccessible = true }.newInstance(false)
            check(field.type.isInstance(disabled))
            field.set(null, disabled)
            check(field.get(null) === disabled)
            Log.d("LegacyHomeCompat: 已选择 HomeUserCenterFragment")
        }.onFailure { Log.d("LegacyHomeCompat: 我的页兼容失败 $it") }
    }

    // MainResourceManager 也会直接使用内存缓存。避免重复过滤已处理的对象，
    // 同时保留设置列表中的隐藏项，允许用户取消隐藏。
    private fun hookCachedTabs() {
        val resource = "tv.danmaku.bili.ui.main2.resource"
        val getter = mClassLoader.loadClass("$resource.CachedResourceResolver").getDeclaredMethod("a")
        check(getter.returnType.name == "$resource.MainResourceManager\$TabResponse")
        getter.hookAfterMethod { param ->
            val hidden = sPrefs.getStringSet("hided_bottom_items", emptySet()).orEmpty()
            if (hidden.isEmpty()) return@hookAfterMethod
            val data = param.result?.getObjectFieldOrNull("tabData") ?: return@hookAfterMethod
            val tabs = data.getObjectFieldOrNullAs<List<*>>("bottom") ?: return@hookAfterMethod
            val kept = tabs.filterTo(arrayListOf()) { tab ->
                tab?.getObjectFieldOrNull("tabId")?.toString() !in hidden
            }
            if (kept.isEmpty() || kept.size == tabs.size) return@hookAfterMethod
            val options = tabs.mapNotNull { tab ->
                val id = tab?.getObjectFieldOrNull("tabId")?.toString() ?: return@mapNotNull null
                JsonHook.BottomItem(tab.getObjectFieldOrNullAs("name"), tab.getObjectFieldOrNullAs("uri"),
                    id, id !in hidden)
            }
            data.setObjectField("bottom", kept)
            if (JsonHook.bottomItems.isEmpty()) JsonHook.bottomItems.addAll(options)
            Log.d("LegacyHomeCompat: 过滤缓存底栏 ${tabs.size} -> ${kept.size}")
        }
    }
}
