package me.iacn.biliroaming.hook

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import me.iacn.biliroaming.utils.*

/** Never expand rounded labels. Only use raw data for the current author. */
class NumberFormatHook(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (!sPrefs.getBoolean("number_format", false)) return
        val space = "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity"
            .findClassOrNull(mClassLoader) ?: return
        Activity::class.java.hookAfterMethod("onResume") { p ->
            val activity = p.thisObject as? Activity ?: return@hookAfterMethod
            if (!space.isInstance(activity)) return@hookAfterMethod
            val root = activity.window.decorView
            fun inspect(attempt: Int) {
                if (activity.isFinishing || activity.isDestroyed || !root.isAttachedToWindow) return
                val web = findSpace(root)
                if (web == null && attempt < 6) {
                    root.postDelayed({ inspect(attempt + 1) }, 500L)
                    return
                }
                val id = activity.getObjectFieldOrNull("f1")?.getLongFieldOrNull("b") ?: 0L
                web?.evaluateJavascript(script.replace("__MID__", id.toString())) { result ->
                    Log.dThrottled("spaceCount", "SpaceCount: $result")
                }
            }
            root.postDelayed({ inspect(0) }, 550L)
        }
    }

    private fun findSpace(view: View): WebView? {
        if (view is WebView) {
            val uri = view.url?.let { android.net.Uri.parse(it) } ?: return null
            return view.takeIf { uri.host == "hilo.bilibili.com" &&
                uri.path.orEmpty().startsWith("/author_space/") }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findSpace(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private val script = """
        (function(){
          if (location.hostname !== 'hilo.bilibili.com' || !location.pathname.startsWith('/author_space/')) return 'other';
          const expected = '__MID__';
          const selector = '.user-relation__follower .user-relation__item__text__normal';
          if (window.__brCountStop) window.__brCountStop();
          const href = location.href;
          let stopped = false, tries = 0, timer, observer;
          function stop(){
            stopped = true;
            clearTimeout(timer);
            if (observer) observer.disconnect();
          }
          window.__brCountStop = stop;
          function retry(){ if (!stopped && ++tries < 15) timer = setTimeout(read, 550); }
          function read(){
            if (stopped || location.href !== href) return stop();
            if (typeof window.getSpaceMainData !== 'function' || !document.querySelector(selector)) return retry();
            Promise.resolve().then(() => window.getSpaceMainData()).then(raw => {
              if (stopped || location.href !== href) return;
              const obj = typeof raw === 'string' ? JSON.parse(raw) : raw;
              const data = obj && (obj.data || obj);
              if (!data) return retry();
              const card = data.card || {};
              const mid = String(card.mid || data.mid || '');
              if (!mid || expected === '0' || mid !== expected) return;
              const value = data.fans == null ? card.fans : data.fans;
              if (typeof value !== 'number' && typeof value !== 'string') return;
              const fans = String(value);
              if (!/^[0-9]{1,15}$/.test(fans)) return;
              const node = document.querySelector(selector);
              if (!node) return retry();
              function paint(){
                if (stopped || location.href !== href || !node.isConnected) return stop();
                if (!node.children.length && node.textContent !== fans) node.textContent = fans;
              }
              observer = new MutationObserver(paint);
              observer.observe(node, {childList:true,characterData:true,subtree:true});
              paint();
            }).catch(retry);
          }
          read();
          return [typeof window.getSpaceMainData, !!document.querySelector(selector), expected !== '0'];
        })()
    """.trimIndent()
}
