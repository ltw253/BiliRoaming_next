package me.iacn.biliroaming.hook

import android.graphics.Bitmap
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import me.iacn.biliroaming.BuildConfig
import me.iacn.biliroaming.XposedInit.Companion.moduleRes
import me.iacn.biliroaming.utils.*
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
        if (drop) removed = true else kept.put(item ?: JSONObject.NULL)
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
            else kept.put(item ?: JSONObject.NULL)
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

/** 净化空间页 JSON 根对象，返回是否有改动。 */
private fun purifySpaceRoot(root: JSONObject, purifySet: Set<String>): Boolean {
    val data = root.optJSONObject("data") ?: return false
    var changed = false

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

    return changed
}

private fun isSpaceMainApi(url: String): Boolean =
    url.substringBefore('?').substringBefore('#').endsWith(SPACE_API_PATH)

/** 从空间页主数据根对象中取后端返回的精确粉丝数（data.fans / data.card.fans）。 */
private fun extractSpaceFans(root: JSONObject): String? {
    val data = root.optJSONObject("data") ?: root
    val raw = when {
        data.has("fans") && !data.isNull("fans") -> data.opt("fans")
        else -> data.optJSONObject("card")?.takeIf { it.has("fans") && !it.isNull("fans") }?.opt("fans")
    } ?: return null
    return when (raw) {
        is Number -> raw.toLong().toString()
        is String -> raw.trim().toLongOrNull()?.toString()
        else -> null
    }
}

class WebViewHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val hookedClient = HashSet<Class<*>>()

    @Volatile
    private var spaceFansFull: String? = null

    private val jsHooker = object : Any() {
        @Suppress("UNUSED")
        @JavascriptInterface
        fun hook(url: String, text: String): String {
            return this@WebViewHook.hook(url, text)
        }

        @Suppress("UNUSED")
        @JavascriptInterface
        fun getSpaceFans(): String = spaceFansFull.orEmpty()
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
                  try {
                    if (url.indexOf('/x/v2/space') !== -1) {
                      var sj = JSON.parse(t), sd = sj && (sj.data || sj);
                      var sf = sd && (sd.fans != null ? sd.fans : sd.card && sd.card.fans);
                      if (sf != null) {
                        window.__biliRoamingSpaceFans = String(sf);
                        if (window.__biliRoamingPatchSpaceFans) window.__biliRoamingPatchSpaceFans();
                      }
                    }
                  } catch (e) {}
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

    /**
     * 用户空间 H5 粉丝数：H5 的 format 函数会把超过 1 万的 fans 格式化成「12.3万」，
     * 这里把粉丝数字节点替换成后端返回的原始 fans 数值，并持续跟随页面更新。
     */
    private val spaceFansPatch by lazy {
        """
        (function(){
          if (window.__biliRoamingSpaceFansHooked) return;
          window.__biliRoamingSpaceFansHooked = true;
          var scheduled = false;
          function pickFans(res){
            var d = res && (res.data || res);
            var f = d && (d.fans != null ? d.fans : d.card && d.card.fans);
            return f == null ? '' : String(f);
          }
          function getFans(){
            if (window.__biliRoamingSpaceFans) return window.__biliRoamingSpaceFans;
            if (!window.__biliRoamingSpacePrefetchRead && typeof window.getSpaceMainData === 'function') {
              window.__biliRoamingSpacePrefetchRead = true;
              try {
                Promise.resolve(window.getSpaceMainData()).then(function(res){
                  var f = pickFans(res);
                  if (f) { window.__biliRoamingSpaceFans = f; patch(); }
                }).catch(function(){});
              } catch (e) {}
            }
            try {
              var v = (window.hooker && window.hooker.getSpaceFans) ? window.hooker.getSpaceFans() : '';
              if (v) { window.__biliRoamingSpaceFans = String(v); return window.__biliRoamingSpaceFans; }
            } catch (e) {}
            return '';
          }
          function patch(){
            var fans = getFans();
            if (!fans) return;
            var nodes = document.querySelectorAll('.user-relation__follower .user-relation__item__text__normal');
            for (var i = 0; i < nodes.length; i++) {
              if (nodes[i].textContent !== fans) nodes[i].textContent = fans;
            }
          }
          function schedule(){
            if (scheduled) return;
            scheduled = true;
            var run = function(){ scheduled = false; patch(); };
            if (window.requestAnimationFrame) window.requestAnimationFrame(run); else setTimeout(run, 16);
          }
          window.__biliRoamingPatchSpaceFans = patch;
          try {
            var attach = function(){
              if (!document.documentElement) return;
              new MutationObserver(schedule).observe(document.documentElement, {
                childList: true, subtree: true, characterData: true
              });
              patch();
            };
            if (document.documentElement) attach();
            else document.addEventListener('DOMContentLoaded', attach);
          } catch (e) {}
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
                    val webView = p.args[0] as WebView
                    val url = p.args[1] as? String ?: ""
                    val injectFans = sPrefs.getBoolean("space_full_fans_count", false) &&
                            (url.contains("/author_space") || url.isBlank() ||
                                    url.startsWith("about:") || url.startsWith("data:"))
                    if (injectFans) spaceFansFull = null
                    val fansPatch = if (injectFans) "\n$spaceFansPatch" else ""
                    webView.evaluateJavascript("(function(){$js\n$fetchPatch$fansPatch})()", null)
                }
                hookedClient.add(clazz)
                Log.d("hook webview $clazz")
            }
        }

        // 兜底：空间页请求也可能走 hilowebview 的原生代理，结果封装成 http.l$a(状态码, body)，
        // 在构造前改 body，与 JS 桥共用同一套规则。
        "com.bilibili.common.hilowebview.http.l\$a".findClassOrNull(mClassLoader)
            ?.hookBeforeConstructor(Int::class.javaPrimitiveType, String::class.java) { param ->
                val body = param.args.getOrNull(1) as? String ?: return@hookBeforeConstructor
                if (body.isEmpty()) return@hookBeforeConstructor
                val replaced = runCatching { handleSpaceResponse(body) }.getOrNull()
                    ?: return@hookBeforeConstructor
                param.args[1] = replaced
                Log.d("purifySpace: body replaced (${body.length} -> ${replaced.length})")
            }
    }

    /** 一次解析同时处理空间页粉丝数提取与净化，返回改写后的 JSON（无需改写返回 null）。 */
    private fun handleSpaceResponse(text: String): String? {
        val fansEnabled = sPrefs.getBoolean("space_full_fans_count", false) && text.contains("\"fans\"")
        val purifySet = sPrefs.getStringSet("customize_space", emptySet()).orEmpty()
        val purifyEnabled = purifySet.isNotEmpty() && looksLikeSpaceJson(text)
        if (!fansEnabled && !purifyEnabled) return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (fansEnabled) extractSpaceFans(root)?.let { spaceFansFull = it }
        return if (purifyEnabled && purifySpaceRoot(root, purifySet)) root.toString() else null
    }

    fun hook(url: String, text: String): String {
        if (text.isEmpty() || !isSpaceMainApi(url)) return text
        return runCatching { handleSpaceResponse(text) }.getOrNull() ?: text
    }

    override fun lateInitHook() {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
    }
}
