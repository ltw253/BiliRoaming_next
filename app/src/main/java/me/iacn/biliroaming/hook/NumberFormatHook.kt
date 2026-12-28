package me.iacn.biliroaming.hook

import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import me.iacn.biliroaming.utils.*

/**
 * Never expand rounded labels. Only use raw data for the current author.
 *
 * 9.23 空间页是 Hilo WebView 里的 H5：Vue 模板会先用「万/亿」格式化 fans，再写入
 * `.user-relation__follower .user-relation__item__text__normal`。为了不在首帧先闪现
 * 格式化文案，这里在 onPageStarted 就注入脚本，在 document 上挂 MutationObserver，
 * 节点插入或文本变化的同一轮微任务里就替换成后端返回的原始数值；自己的空间还会先读
 * localStorage 缓存里的精确值，网络返回后再更新。
 */
class NumberFormatHook(cl: ClassLoader) : BaseHook(cl) {
    private val hookedClients = HashSet<Class<*>>()

    override fun startHook() {
        if (!sPrefs.getBoolean("number_format", false)) return
        "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity"
            .findClassOrNull(mClassLoader) ?: return

        // 页面开始加载时立即注入，早于 H5 首帧渲染
        WebView::class.java.hookBeforeMethod("setWebViewClient", WebViewClient::class.java) { param ->
            val client = param.args[0] as? WebViewClient ?: return@hookBeforeMethod
            hookPageStarted(client.javaClass)
        }
    }

    private fun hookPageStarted(clazz: Class<*>) {
        var c: Class<*>? = clazz
        while (c != null && c != WebViewClient::class.java && c != Any::class.java) {
            val current = c
            if (!hookedClients.add(current)) return
            val method = runCatching {
                current.getDeclaredMethod(
                    "onPageStarted", WebView::class.java, String::class.java, Bitmap::class.java
                )
            }.getOrNull()
            if (method != null) {
                method.hookBeforeMethod { p ->
                    val web = p.args[0] as? WebView ?: return@hookBeforeMethod
                    val url = p.args[1] as? String ?: return@hookBeforeMethod
                    if (!isSpaceUrl(url)) return@hookBeforeMethod
                    val id = spaceMid(url)
                    runCatching {
                        web.evaluateJavascript(script.replace("__MID__", id.toString()), null)
                    }
                }
                return
            }
            c = current.superclass
        }
    }

    private fun isSpaceUrl(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.host?.equals("hilo.bilibili.com", ignoreCase = true) == true &&
            uri.path.orEmpty().startsWith("/author_space/")
    }

    private fun spaceMid(url: String): Long = runCatching {
        val uri = Uri.parse(url)
        uri.getQueryParameter("ownerMid")?.toLongOrNull()
            ?: uri.getQueryParameter("mid")?.toLongOrNull()
            ?: uri.getQueryParameter("vmid")?.toLongOrNull()
            ?: 0L
    }.getOrDefault(0L)

    private val script = """
        (function(){
          if (location.hostname !== 'hilo.bilibili.com' || !location.pathname.startsWith('/author_space/')) return 'other';
          const selector = '.user-relation__follower .user-relation__item__text__normal';
          function urlMid(){
            try {
              const p = new URLSearchParams(location.search);
              return p.get('ownerMid') || p.get('mid') || p.get('vmid') || '';
            } catch (e) { return ''; }
          }
          const given = '__MID__';
          const expected = given !== '0' ? given : urlMid();
          if (!expected) return 'no-mid';
          if (window.__brCountStop) window.__brCountStop();
          let stopped = false, timer, observer, polls = 0, retries = 0;
          const prev = window.__brFansMid === expected ? String(window.__brFans || '') : '';
          let fans = /^[0-9]{1,15}$/.test(prev) ? prev : '';
          function stop(){
            stopped = true;
            if (timer) clearTimeout(timer);
            if (observer) observer.disconnect();
          }
          window.__brCountStop = stop;
          function alive(){
            if (stopped) return false;
            if (location.hostname !== 'hilo.bilibili.com' || !location.pathname.startsWith('/author_space/')) {
              stop(); return false;
            }
            const cur = urlMid();
            if (cur && cur !== expected) { stop(); return false; }
            return true;
          }
          function apply(value){
            if (typeof value === 'number') value = String(value);
            if (typeof value !== 'string') return;
            value = value.trim();
            if (value === fans || !/^[0-9]{1,15}$/.test(value)) return;
            fans = value;
            window.__brFans = value;
            window.__brFansMid = expected;
          }
          function pick(obj){
            const data = obj && (obj.data || obj);
            if (!data) return '';
            const card = data.card || {};
            const mid = String(card.mid || data.mid || '');
            if (mid !== expected) return '';
            const value = data.fans == null ? card.fans : data.fans;
            if (typeof value === 'number') return String(value);
            if (typeof value === 'string') return value.trim();
            return '';
          }
          function patch(){
            if (!alive()) return;
            try {
              if (window.__SPACE_MAIN__) apply(pick(window.__SPACE_MAIN__));
            } catch (e) {}
            if (!fans) return;
            const nodes = document.querySelectorAll(selector);
            for (let i = 0; i < nodes.length; i++) {
              const node = nodes[i];
              if (!node.children.length && node.textContent !== fans) node.textContent = fans;
            }
          }
          function loadCache(){
            try {
              if (!window.localStorage) return;
              if (localStorage.getItem('space_main_mid') !== expected) return;
              const raw = localStorage.getItem('space_main_owner');
              if (!raw) return;
              apply(pick(JSON.parse(raw)));
            } catch (e) {}
          }
          function waitPrefetch(){
            if (!alive() || ++polls > 300) return;
            if (typeof window.getSpaceMainData !== 'function') {
              timer = setTimeout(waitPrefetch, 30);
              return;
            }
            Promise.resolve().then(function(){ return window.getSpaceMainData(); }).then(function(raw){
              if (!alive()) return;
              let obj = raw;
              if (typeof obj === 'string') { try { obj = JSON.parse(obj); } catch (e) { return; } }
              const value = pick(obj);
              if (!value) return;
              apply(value);
              patch();
            }).catch(function(){
              if (alive() && ++retries < 15) timer = setTimeout(waitPrefetch, 550);
            });
          }
          observer = new MutationObserver(patch);
          observer.observe(document, {childList: true, characterData: true, subtree: true});
          if (!fans) loadCache();
          patch();
          waitPrefetch();
          return [typeof window.getSpaceMainData, !!document.querySelector(selector), expected];
        })()
    """.trimIndent()
}
