package me.iacn.biliroaming.hook

import android.graphics.Bitmap
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import me.iacn.biliroaming.BuildConfig
import me.iacn.biliroaming.XposedInit.Companion.moduleRes
import me.iacn.biliroaming.utils.*
import java.io.ByteArrayInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * 净化用户空间（B 站 9.8.0）。
 *
 * 9.8.0 的空间页是 APK 内置 H5（hilo.bilibili.com/author_space/index.html），主数据由
 * `fetch /x/v2/space` 预取，页面元素全部由这份 JSON 渲染，原生层只有 WebView，所以只能在
 * 响应体上做。真实结构（snake_case）：data.tab2[] 分页列表、data.tab{} 分页布尔、
 * data.space_button_list 入口卡、data.card 个人信息、data.images 装扮入口、
 * data.ad_source_content_v2 + ad_container_path 广告与小店 CPS 跳转。
 *
 * 策略统一为「置空对象 + 计数归零」而不是删键：H5 里大量 `data.x.y` 直接取值，
 * 删键会让它读到 undefined 白屏，置空同样能隐藏且不炸。
 */

private const val SPACE_API_PATH = "/x/v2/space"

/** 分页项 key 后缀（space_tab_<x>）-> tab2[].param，同时也是 data.tab{} 的布尔字段名。 */
private val SPACE_TABS = listOf("dynamic", "favorite", "bangumi", "shop", "cheese")

/** 入口卡项 key 后缀（space_btn_<x>）-> space_button_list[].title。 */
private val SPACE_BUTTONS = mapOf(
    "charge" to "充电", "shop" to "小店", "qa" to "充电问答", "guard" to "大航海"
)

/** 构造占位对象，把某个子树整体清空。 */
private fun stub(vararg pairs: Pair<String, Any?>): JSONObject =
    JSONObject().apply { for ((k, v) in pairs) put(k, v ?: JSONObject.NULL) }

/**
 * 一条清理规则：设置项 key + 目标容器路径（相对 data，点分；"data" 表示自身）+ 要覆盖的键值。
 */
private class SpaceRule(val key: String, val target: String, val pairs: Array<out Pair<String, Any?>>)

private fun rule(key: String, target: String, vararg pairs: Pair<String, Any?>) =
    SpaceRule(key, target, pairs)

/** 18 项设置对应的清理表：所有项都是「把某个子树换成空壳」，用一张表描述即可。 */
private val SPACE_RULES = arrayOf(
    // 广告卡片 + 小店 CPS 推广跳转
    rule("space_ad", "data", "ad_source_content_v2" to stub("ad_content" to JSONObject()), "ad_container_path" to ""),
    // 装扮商品入口：去购买 / 精选头图 / 装扮设置 / 会员装扮到期 / 装扮「更多」
    rule("space_garb", "images", "purchase_button" to JSONObject(), "entrance_button" to JSONObject(),
        "collection_top_simple" to stub("top" to null, "max" to 0, "preference" to JSONObject())),
    rule("space_garb", "data", "vip_space_label" to stub("show_expire" to false)),
    rule("space_garb", "fans_dress", "more_url" to ""),
    // 活动入口图标
    rule("space_entrance", "card", "entrance" to stub("icon" to "", "jump_url" to "", "is_show_entrance" to false)),
    // 大会员标 + 硬核会员出题入口（等级徽章不动）
    rule("space_badge", "card", "vip" to stub("vipType" to 0, "vipDueDate" to 0, "vipStatus" to 0,
        "accessStatus" to 0, "themeType" to 0, "label" to JSONObject())),
    rule("space_badge", "card.level_info", "senior_inquiry" to JSONObject()),
    // 粉丝牌 / 粉丝铭牌 / 头像挂件
    rule("space_medal", "card", "live_fans_wearing" to JSONObject(),
        "nameplate" to stub("nid" to 0, "name" to "", "image" to ""),
        "pendant" to stub("pid" to 0, "name" to "", "image" to "")),
    rule("space_medal", "data", "medal" to 0),
    // 认证与荣誉
    rule("space_verify", "card", "official_verify" to stub("type" to -1, "desc" to "", "role" to 0, "title" to "", "icon" to ""),
        "profession_verify" to stub("icon" to "", "show_desc" to ""),
        "honours" to stub("colour" to JSONObject(), "tags" to JSONArray())),
    // IP 属地
    rule("space_ip", "card", "space_tag" to JSONArray()),
    // 学校 / 职业
    rule("space_school", "card", "school" to JSONObject(), "profession" to JSONObject()),
    // NFT 头像 / 数字藏品
    rule("space_nft", "card", "face_nft_new" to 0, "has_face_nft" to false, "nft_id" to "", "nft_face_icon" to null,
        "digital_id" to "", "digital_type" to -2, "has_digital_asset" to false),
    rule("space_nft", "images", "digital_info" to stub("active" to false)),
    rule("space_nft", "data", "digital_button" to null),
    // 我的游戏（含 Steam 绑定推广）
    rule("space_game", "data", "my_game" to stub("cards" to JSONArray())),
    // 最近投币 / 最近点赞
    rule("space_recent", "data", "coin_archive" to stub("count" to 0, "item" to JSONArray()),
        "like_archive" to stub("count" to 0, "item" to JSONArray(), "has_next" to false)),
    rule("space_recent", "setting", "coins_video" to 0, "likes_video" to 0),
    // 直播间 / 正在轮播
    rule("space_live", "data", "live" to stub("liveStatus" to 0, "roomStatus" to 0, "roundStatus" to 0,
        "url" to "", "title" to "", "cover" to "", "online" to 0, "roomid" to 0)),
    // 充电面板
    rule("space_elec", "data", "elec" to stub("show" to false, "total" to 0, "count" to 0, "state" to 0, "upower_state" to 0)),
    // 区块：追番 / 课堂 / 漫画
    rule("space_season", "data", "season" to stub("count" to 0, "item" to JSONArray()),
        "cheese" to stub("count" to 0, "item" to JSONArray()),
        "comic" to stub("count" to 0, "item" to JSONArray()),
        "sub_comic" to stub("count" to 0, "item" to JSONArray())),
    // 区块：音频 / 专栏图文
    rule("space_media", "data", "audios" to stub("count" to 0, "item" to JSONArray()),
        "article" to stub("count" to 0, "item" to JSONArray(), "lists_count" to 0, "lists" to JSONArray())),
    // 区块：收藏夹 / 合集与系列
    rule("space_favorite", "data", "favourite2" to stub("count" to 0, "item" to JSONArray()),
        "ugc_season" to stub("count" to 0, "item" to JSONArray()),
        "series" to stub("count" to 0, "item" to JSONArray()))
)

/** 快速判断是不是空间主数据，避免对每个 H5 响应都跑一遍 JSON 解析。 */
private fun looksLikeSpaceJson(text: String): Boolean =
    text.contains("\"tab2\"") || text.contains("\"space_button_list\"") ||
            text.contains("\"default_tab\"") ||
            (text.contains("\"card\"") && (text.contains("\"fans_dress\"") ||
                    text.contains("\"my_game\"") || text.contains("\"coin_archive\"")))

/** 批量覆盖已存在的键，返回是否有任何改动。 */
private fun JSONObject.fill(vararg pairs: Pair<String, Any?>): Boolean {
    var touched = false
    for ((key, value) in pairs) {
        if (!has(key)) continue
        put(key, value ?: JSONObject.NULL)
        touched = true
    }
    return touched
}

/** 按点分路径取子对象，"data" 表示自身。 */
private fun JSONObject.at(path: String): JSONObject? {
    var cur = this
    for (part in path.split('.')) {
        if (part == "data") continue
        cur = cur.optJSONObject(part) ?: return null
    }
    return cur
}

/**
 * 入口卡是否命中要删的类型。标题存在时只按标题精确匹配（"充电"不会误伤"充电问答"），
 * 标题为空才用类型/链接兜底。
 */
private fun shouldDropButton(title: String, moduleType: String, url: String, label: String): Boolean {
    if (title.isNotEmpty()) return title == label
    return when (label) {
        "充电" -> moduleType == "charge" || url.contains("upower/charge")
        "小店" -> url.contains("smallshop") || url.contains("/mall/")
        "大航海" -> moduleType == "navigation" || url.contains("guard")
        else -> false
    }
}

/** 过滤 space_button_list，按需删掉指定标题的入口卡。 */
private fun purifyButtons(data: JSONObject, labels: Set<String>): Boolean {
    val list = data.optJSONArray("space_button_list") ?: return false
    val kept = JSONArray()
    var removed = false
    for (i in 0 until list.length()) {
        val item = list.optJSONObject(i)
        val title = item?.optString("title").orEmpty().trim()
        val drop = item != null && labels.any { label ->
            shouldDropButton(title, item.optString("module_type"), item.optString("url"), label)
        }
        if (drop) removed = true else kept.put(list.opt(i) ?: JSONObject.NULL)
    }
    if (!removed) return false
    data.put("space_button_list", kept)
    return true
}

/** 过滤 tab2 数组、关掉 tab 布尔、必要时回退默认分页。 */
private fun purifyTabs(data: JSONObject, params: Set<String>): Boolean {
    var changed = false
    data.optJSONArray("tab2")?.let { tab2 ->
        val kept = JSONArray()
        var removed = false
        for (i in 0 until tab2.length()) {
            val item = tab2.optJSONObject(i)
            if (item != null && item.optString("param") in params) removed = true
            else kept.put(tab2.opt(i) ?: JSONObject.NULL)
        }
        if (removed) {
            data.put("tab2", kept)
            changed = true
        }
    }
    val flags = data.optJSONObject("tab")
    params.forEach { flag ->
        if (flags != null && flags.optBoolean(flag)) {
            flags.put(flag, false)
            changed = true
        }
    }
    // 默认分页被删会落到空白页，回退主页
    if (data.optString("default_tab") in params) {
        data.put("default_tab", "home")
        changed = true
    }
    return changed
}

// 9.23 的作者空间使用 card.avatar 绘制头像。动态和静态回退两套图层都要处理。
private fun purifySpaceHeader923(data: JSONObject, options: Set<String>): Boolean {
    val card = data.optJSONObject("card") ?: return false
    var changed = false
    if ("space_entrance" in options && !data.isNull("space_entrance")) {
        data.put("space_entrance", JSONObject.NULL)
        changed = true
    }
    val hidePendant = "space_medal" in options
    val hideVerify = "space_verify" in options
    // 9.23 在昵称旁单独渲染成就勋章，仅清空 honours 不会移除它。
    if (hideVerify && !card.isNull("achieve")) {
        card.put("achieve", JSONObject.NULL)
        changed = true
    }
    val avatar = card.optJSONObject("avatar") ?: return changed
    val hideVip = "space_badge" in options
    val hideNft = "space_nft" in options
    if (!hidePendant && !hideVerify && !hideVip && !hideNft) return changed

    // ICON_LAYER 是通用角标，不能因为隐藏认证就一起删除会员或数字藏品。
    fun hideIcon(layer: JSONObject): Boolean {
        val resource = layer.optJSONObject("resource") ?: return false
        val source = resource.optJSONObject("res_image")?.optJSONObject("image_src")
            ?: resource.optJSONObject("res_animation")?.optJSONObject("webp_src")
            ?: return false
        return when (source.optInt("local", 0).takeIf { it > 0 } ?: source.optInt("placeholder", 0)) {
            1, 2 -> hideVip
            3, 4 -> hideVerify
            5 -> hideNft
            else -> false
        }
    }

    fun clean(group: JSONObject, depth: Int) {
        val layers = group.optJSONArray("layers") ?: return
        for (i in layers.length() - 1 downTo 0) {
            val layer = layers.optJSONObject(i) ?: continue
            val tags = layer.optJSONObject("layer_config")?.optJSONObject("tags")
            if (tags != null && !tags.has("AVATAR_LAYER") && !tags.has("BACKGROUND_LAYER") &&
                ((hidePendant && tags.has("PENDENT_LAYER")) ||
                    (tags.has("ICON_LAYER") && hideIcon(layer)))) {
                layers.remove(i)
                changed = true
            } else if (depth < 4) {
                clean(layer, depth + 1)
            }
        }
    }
    clean(avatar, 0)
    avatar.optJSONObject("fallback_layers")?.let { clean(it, 0) }
    return changed
}

/** 净化空间页 JSON。返回 null 表示无需改写（调用方保持原文）。 */
internal fun purifySpaceJson(text: String, prefetch: Boolean = false): String? {
    val purifySet = sPrefs.getStringSet("customize_space", emptySet()).orEmpty()
    if (purifySet.isEmpty() || !looksLikeSpaceJson(text)) return null

    val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val data = root.optJSONObject("data") ?: return null
    var changed = false

    if (prefetch && (!data.has("card") || !(data.has("tab2") || data.has("space_button_list") || data.has("fans_dress")))) return null
    if (packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300 &&
        purifySpaceHeader923(data, purifySet)) {
        changed = true
        Log.dThrottled("space-header-923", "purifySpace: 9.23 header updated")
    }
    // 固定字段：走规则表
    for (entry in SPACE_RULES) {
        if (entry.key in purifySet && data.at(entry.target)?.fill(*entry.pairs) == true) changed = true
    }

    // 入口卡：充电 / 小店 / 充电问答 / 大航海，各自独立
    val dropButtons = SPACE_BUTTONS.filterKeys { "space_btn_$it" in purifySet }.values.toSet()
    if (dropButtons.isNotEmpty() && purifyButtons(data, dropButtons)) changed = true

    // 分页：动态 / 收藏 / 追番 / 小店 / 课堂
    val dropTabs = SPACE_TABS.filter { "space_tab_$it" in purifySet }.toSet()
    if (dropTabs.isNotEmpty() && purifyTabs(data, dropTabs)) changed = true

    return if (changed) root.toString() else null
}

private fun isSpaceMainApi(url: String): Boolean =
    url.substringBefore('?').substringBefore('#').endsWith(SPACE_API_PATH)

class WebViewHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val hookedClient = HashSet<Class<*>>()

    private val jsHooker = object : Any() {
        @Suppress("UNUSED")
        @JavascriptInterface
        fun hook(url: String, text: String): String {
            return this@WebViewHook.hook(url, text)
        }
    }

    private val js by lazy {
        runCatching {
            moduleRes.assets.open("xhook.js").use { it.bufferedReader().readText() }
        }.getOrNull() ?: ""
    }

    /**
     * 空间页 H5 用 window.fetch 预取主数据，xhook 只接管了 XMLHttpRequest，
     * 这里补一个 fetch 包装，让走 fetch 的请求也能被改写。
     */
    private val fetchPatch by lazy {
        """
        (function(){
          if (window.__biliRoamingFetchHooked) return; window.__biliRoamingFetchHooked = true;
          var of = window.fetch;
          if (typeof of !== 'function' || typeof Response !== 'function') return;
          window.fetch = function(input, init){
            var url = '';
            try { url = (typeof input === 'string') ? input : (input && input.url) || ''; } catch (e) {}
            return of.apply(this, arguments).then(function(res){
              if (!url) return res;
              try {
                return res.clone().text().then(function(t){
                  var nt = hooker.hook(url, t);
                  if (typeof nt === 'string' && nt !== t) {
                    return new Response(nt, {status: res.status, statusText: res.statusText, headers: res.headers});
                  }
                  return res;
                }).catch(function(){ return res; });
              } catch (e) { return res; }
            });
          };
        })();
        """.trimIndent()
    }

    override fun startHook() {
        Log.d("startHook: WebView")
        WebView::class.java.hookBeforeMethod(
            "setWebViewClient", WebViewClient::class.java
        ) { param ->
            val clazz = param.args[0].javaClass
            (param.thisObject as WebView).addJavascriptInterface(jsHooker, "hooker")
            if (hookedClient.contains(clazz)) return@hookBeforeMethod
            runCatching {
                clazz.getDeclaredMethod(
                    "onPageStarted", WebView::class.java, String::class.java, Bitmap::class.java
                ).hookBeforeMethod { p ->
                    (p.args[0] as WebView).evaluateJavascript("(function(){$js\n$fetchPatch})()", null)
                }
                hookedClient.add(clazz)
                Log.d("hook webview $clazz")
            }
        }

        // 9.23 空间页预取成功时，SpaceMainRequest 会把缓存字节包装成 e$b。
        if (sPrefs.getStringSet("customize_space", emptySet()).isNullOrEmpty()) return
        val success = if (packageName != "tv.danmaku.bili" || getVersionCode(packageName) < 9230000) null
        else "com.bilibili.common.hilowebview.http.e\$b".findClassOrNull(mClassLoader)
        success?.hookBeforeAllConstructors { param ->
            val input = param.args.getOrNull(3) as? java.io.InputStream ?: return@hookBeforeAllConstructors
            // 只读取 SpaceApi.loadSpaceData 回调产生的流，避免消费其他页面的资源。
            if (input is ByteArrayInputStream || Throwable().stackTrace.none {
                    it.className == "z3l2" && it.methodName == "onResponse"
                }) return@hookBeforeAllConstructors
            val limit = 4 * 1024 * 1024
            val stream = input.buffered()
            param.args[3] = stream
            stream.mark(limit + 1)
            val bytes = try {
                val output = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (output.size() <= limit) {
                    val n = stream.read(chunk, 0, minOf(chunk.size, limit + 1 - output.size()))
                    if (n < 0) break
                    output.write(chunk, 0, n)
                }
                if (output.size() > limit) return@hookBeforeAllConstructors
                output.toByteArray()
            } finally {
                stream.reset()
            }
            val body = bytes.toString(Charsets.UTF_8)
            val purified = runCatching { purifySpaceJson(body, prefetch = true) }.getOrNull()
                ?: return@hookBeforeAllConstructors
            val updated = purified.toByteArray(Charsets.UTF_8)
            val headers = param.args[2] as? Map<*, *> ?: return@hookBeforeAllConstructors
            param.args[2] = headers.filterKeys { !it.toString().equals("Content-Length", true) }
            param.args[3] = ByteArrayInputStream(updated)
            runCatching { stream.close() }
            Log.d("purifySpace: SpaceMainRequest ${bytes.size} -> ${updated.size}")
        }
        for (name in listOf("l\$a")) {
            val response = "com.bilibili.common.hilowebview.http.$name".findClassOrNull(mClassLoader)
                ?: continue
            val constructor = response.declaredConstructors.firstOrNull {
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, String::class.java))
            } ?: continue
            constructor.hookBeforeMethod { param ->
                val body = param.args.getOrNull(1) as? String ?: return@hookBeforeMethod
                val purified = runCatching { purifySpaceJson(body) }.getOrNull()
                    ?: return@hookBeforeMethod
                param.args[1] = purified
                Log.d("purifySpace: $name body replaced (${body.length} -> ${purified.length})")
            }
        }
    }

    fun hook(url: String, text: String): String {
        if (text.isEmpty() || !isSpaceMainApi(url)) return text
        return runCatching { purifySpaceJson(text) }.getOrNull() ?: text
    }

    override fun lateInitHook() {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
    }
}
