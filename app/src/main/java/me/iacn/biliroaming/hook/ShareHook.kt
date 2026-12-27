package me.iacn.biliroaming.hook

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.content.ClipboardManager
import me.iacn.biliroaming.utils.currentContext
import me.iacn.biliroaming.utils.CurrentActivity
import de.robv.android.xposed.XposedBridge
import android.os.Looper
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.MethodHookParam
import me.iacn.biliroaming.utils.bv2av
import me.iacn.biliroaming.utils.findClassOrNull
import me.iacn.biliroaming.utils.getObjectField
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.hookBeforeMethod
import me.iacn.biliroaming.utils.runCatchingOrNull
import me.iacn.biliroaming.utils.sPrefs
import me.iacn.biliroaming.utils.setObjectField
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors


class ShareHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    companion object {
        // b23.tv 及备用短链域名
        private const val SHORT_LINK_HOSTS =
            "b23\\.tv|bili2233\\.cn|bili23\\.cn|bili33\\.cn|bili22\\.cn"

        /**
         * 短链在分享文案中的位置并不固定：可能在结尾，也可能后面还跟着其他文字
         * （9.8.0 起服务端返回的 content 已经不是「短链结尾」的形式了）。
         * 这里匹配文本中任意位置的短链，并把结尾的中文标点排除在 URL 之外。
         */
        private val shortLinkRegex = Regex(
            """(?<![\w.\-/=&?%])(?:(?:https?:)?//)?(?:[\w-]+\.)*(?:$SHORT_LINK_HOSTS)/[^\s"'<>，。；、）】》]*""",
            RegexOption.IGNORE_CASE
        )

        // 短链 -> 直链；同一次分享会多次取 getLink/getContent，缓存后不必反复联网
        private val resolvedLinks = HashMap<String, String>()
        private val videoLink = Regex(
            """(?<![\w./=&?%-])https?://(?:www\.|m\.)?bilibili\.com/video/(?:BV[A-Za-z0-9]{10}|av\d+)/?\?[A-Za-z0-9%_&=.+~-]+"""
        )

        private val pending = mutableSetOf<String>()
        private val resolver by lazy { Executors.newSingleThreadExecutor() }
        private const val HTTP_TIMEOUT_MS = 2000

        // 9.23.0 新版分享框架（KShare）中的分享结果模型（kntr.common.share.core.model.ShareClickResult）
        private const val KSHARE_CLICK_RESULT_CLASS = "kli2"

        // 9.23.0 新版分享框架中的分享内容模型
        private const val KSHARE_CONTENT_CLASS = "kntr.common.share.domain.v1.ShareContent"

        // 9.23.0 KShare 剪贴板写入工具类
        private const val KSHARE_CLIPBOARD_CLASS = "vt30"
    }

    private var miniProgramEnabled = false

    private fun String.isShortLink(): Boolean = shortLinkRegex.containsMatchIn(this)

    private fun String.withScheme(): String = when {
        startsWith("//") -> "https:$this"
        startsWith("http://", true) || startsWith("https://", true) -> this
        else -> "https://$this"
    }

    // 解析短链时带 query/fragment 有可能不跳转，去掉后再请求
    private fun String.stripQuery(): String = substringBefore('?').substringBefore('#')

    /**
     * 把短链解析成直链：b23.tv 会返回 302 + Location，
     * 正常情况下可以直接拿到 `https://www.bilibili.com/video/BVxxx` 这样的直链。
     */
    private fun resolveShortLink(shortLink: String): String {
        val url = shortLink.trim().trimEnd('?')
        if (url.isEmpty()) return shortLink
        val requestUrl = url.stripQuery()
        synchronized(resolvedLinks) {
            resolvedLinks[url]?.let { return it }
            resolvedLinks[requestUrl]?.let { return it }
        }

        val resolved = localResolve(requestUrl) ?: networkResolve(requestUrl)
        if (resolved.isNullOrBlank() || resolved == requestUrl) return url

        synchronized(resolvedLinks) {
            if (resolvedLinks.size >= 256) resolvedLinks.clear()
            resolvedLinks[url] = resolved
            resolvedLinks[requestUrl] = resolved
        }
        return resolved
    }

    /**
     * 短链路径本身就是稿件/番剧 id 时（如 b23.tv/BV1xx411c7mD），不必联网就能转换。
     */
    private fun localResolve(url: String): String? {
        val path = runCatchingOrNull { Uri.parse(url.withScheme()).path } ?: return null
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        val id = segments.firstOrNull() ?: return null
        val target = when {
            id.startsWith("BV") && id.length == 12 -> "https://www.bilibili.com/video/$id"
            id.matches(Regex("av[0-9]+")) -> "https://www.bilibili.com/video/$id"
            id.matches(Regex("(ep|ss)[0-9]+")) -> "https://www.bilibili.com/bangumi/play/$id"
            else -> return null
        }
        return if (segments.size > 1) "$target/${segments.drop(1).joinToString("/")}" else target
    }

    private fun networkResolve(url: String): String? {
        // 主线程只用本地解析和缓存。短链首次未命中时异步预热，保留原文。
        if (Looper.myLooper() != Looper.getMainLooper()) return doResolve(url)
        synchronized(pending) {
            if (pending.size >= 8 || !pending.add(url)) return null
        }
        resolver.execute {
            try {
                resolveShortLink(url)
            } finally {
                synchronized(pending) { pending.remove(url) }
            }
        }
        return null
    }
    private fun doResolve(url: String): String? = try {
        val requestUrl = url.withScheme()
        val conn = URL(requestUrl).openConnection() as? HttpURLConnection
        if (conn == null) {
            null
        } else {
            try {
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                conn.connectTimeout = HTTP_TIMEOUT_MS
                conn.readTimeout = HTTP_TIMEOUT_MS
                conn.setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
                )
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                when {
                    code !in 300..399 || location.isNullOrBlank() -> null
                    location.startsWith("http", true) -> location
                    else -> URL(URL(requestUrl), location).toString()
                }
            } finally {
                runCatchingOrNull { conn.disconnect() }
            }
        }
    } catch (e: Throwable) {
        Log.d("ShareHook: 解析短链异常 ${e.javaClass.simpleName}")
        null
    }

    /**
     * 只做净化：去掉分享链接里的追踪参数，保留有用的 p / t / start_progress。
     * p=1 是默认分P，等价于不带 p，直接丢弃；其他分P保留。
     */
    private fun transformUrl(url: String, transformAv: Boolean): String {
        val base = url.substringBefore('?').substringBefore('#')
        val query = url.substringAfter('?', "").substringBefore('#')
        var newBase = base
        if (transformAv) {
            val bv = base.split("/").firstOrNull { it.startsWith("BV") && it.length == 12 }
            if (bv != null) {
                newBase = base.replace(bv, "av${bv2av(bv)}")
            }
        }
        if (query.isEmpty()) return newBase
        val hasTime = query.split("&").any { it.startsWith("t=") && it.length > 2 }
        val kept = query.split("&").map {
            it.split("=", limit = 2)
        }.filter {
            it.size == 2
        }.mapNotNull {
            when {
                // p=1 是默认分P，直接丢弃；非数字或非 1 的 p 原样保留
                it[0] == "p" -> if (it[1].toIntOrNull() == 1) null else "p=${it[1]}"
                it[0] == "t" -> "t=${it[1]}"
                it[0] == "start_progress" -> it[1].toLongOrNull()?.let { t ->
                    "start_progress=${it[1]}" + if (hasTime) "" else "&t=${t / 1000}"
                }
                else -> null
            }
        }.joinToString("&")
        return if (kept.isEmpty()) newBase else "$newBase?$kept"
    }

    /**
     * 净化单个分享链接：短链先解析成直链，再去掉追踪参数。
     * 解析不出来时保持原样，不做破坏性替换。
     */
    private fun purifyLink(link: String): String {
        val resolved = if (link.isShortLink()) {
            val r = resolveShortLink(link.trim())
            if (r.isShortLink()) return link
            r
        } else link
        val host = Uri.parse(resolved).host ?: return link
        if (host != "bilibili.com" && !host.endsWith(".bilibili.com")) return link
        return transformUrl(resolved, miniProgramEnabled)
    }

    /**
     * 把文案里出现的所有短链替换成直链（只清掉追踪参数，不追加任何额外参数）。
     * 解析不出来时保持原样，不做破坏性替换。
     */
    private fun purifyContent(content: String): String {
        var result = videoLink.replace(content) { match ->
            val link = match.value.trimEnd('.')
            transformUrl(link, miniProgramEnabled) + match.value.removePrefix(link)
        }
        if (!content.isShortLink()) return result
        shortLinkRegex.findAll(content).map { it.value }.distinct().forEach { matched ->
            // 文案里的短链后面可能跟着标点，解析时去掉、替换时保留
            val shortLink = matched.trim().trimEnd('?', ',', '.', ';', '!', ')', ']', '}', '"', '\'', '，', '。', '；', '、', '）', '】', '》')
            if (shortLink.isEmpty()) return@forEach
            val suffix = matched.removePrefix(shortLink)
            val resolved = purifyLink(shortLink)
            // 没解析成功（还是短链）就保持原样，避免破坏文案
            if (resolved.isShortLink()) return@forEach
            result = result.replace(matched, resolved + suffix)
            Log.d("ShareHook: 已解析短链")
        }
        return result
    }

    private fun purifyStringArg(param: MethodHookParam, index: Int, transform: (String) -> String) {
        val value = param.args.getOrNull(index) as? String ?: return
        val purified = runCatching { transform(value) }.getOrNull() ?: return
        if (purified != value) {
            param.args[index] = purified
        }
    }

    /**
     * 兜底：交给分享 SDK 之前再净化一次。部分入口（复制链接等）的文案来自页面自己
     * 组装的内容而不是 ShareClickResult，getLink/getContent 上的 hook 覆盖不到。
     */
    private fun purifyBundle(bundle: Bundle) {
        arrayOf("params_content", "share_description").forEach { key ->
            val value = runCatchingOrNull { bundle.getString(key) } ?: return@forEach
            val purified = purifyContent(value)
            if (purified != value) {
                bundle.putString(key, purified)
                Log.d("ShareHook: 已净化 $key")
            }
        }
        arrayOf("params_target_url", "share_content_url").forEach { key ->
            val value = runCatchingOrNull { bundle.getString(key) } ?: return@forEach
            val purified = purifyLink(value)
            if (purified != value) {
                bundle.putString(key, purified)
                Log.d("ShareHook: 已净化 $key")
            }
        }
    }

    private fun hookPurifyShare() {
        // 旧分享框架：com.bilibili.lib.sharewrapper.online.api.ShareClickResult
        instance.shareClickResultClass?.apply {
            hookAfterMethod("getLink") { param ->
                val link = param.result as? String ?: return@hookAfterMethod
                val purified = purifyLink(link)
                if (purified == link) return@hookAfterMethod
                param.result = purified
                param.thisObject.setObjectField("link", purified)
                Log.d("ShareHook: 已净化分享链接")
            }

            hookAfterMethod("getContent") { param ->
                val content = param.result as? String ?: return@hookAfterMethod
                val purified = purifyContent(content)
                if (purified == content) return@hookAfterMethod
                param.result = purified
                param.thisObject.setObjectField("content", purified)
            }
        }

        if (instance.clientVersionCode == 9230300) hookKShareShare()

        // 兜底 1：旧分享框架交给分享 SDK 之前再净化一次
        hookShareToBundle("com.bilibili.lib.sharewrapper.ShareHelperV2", 2)

        // 兜底 2：分享面板里的「复制链接」直接走分享 SDK 的剪贴板 handler
        hookShareCopy()
    }

    /**
     * 9.23.0 新版分享框架（KShare）：
     * - 分享点击结果 kli2 的 content/link 是 public final 字段，下游直接读字段而不是 getter，
     *   所以在构造前替换构造参数；
     * - ShareContent 是后续所有分享渠道共用的内容模型，同样在构造前净化；
     * - KShare 桥接旧分享框架时会直接调用 o1j/fmt2 的 shareTo(String, Bundle, Callback)，
     *   不经过 ShareHelperV2，这里补上 Bundle 兜底。
     */
    private fun hookKShareShare() {
        KSHARE_CLICK_RESULT_CLASS.findClassOrNull(mClassLoader)?.declaredConstructors
            ?.filter { ctor ->
                ctor.parameterCount >= 4 &&
                    ctor.parameterTypes[2] == String::class.java &&
                    ctor.parameterTypes[3] == String::class.java &&
                    ctor.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.forEach { ctor ->
                ctor.hookBeforeMethod { param ->
                    purifyStringArg(param, 2) { purifyContent(it) }
                    purifyStringArg(param, 3) { purifyLink(it) }
                }
            }

        KSHARE_CONTENT_CLASS.findClassOrNull(mClassLoader)?.declaredConstructors
            ?.filter { ctor ->
                ctor.parameterCount >= 4 &&
                    ctor.parameterTypes[2] == String::class.java &&
                    ctor.parameterTypes[3] == String::class.java
            }?.forEach { ctor ->
                ctor.hookBeforeMethod { param ->
                    purifyStringArg(param, 2) { purifyContent(it) }
                    purifyStringArg(param, 3) { purifyLink(it) }
                }
            }

        hookShareToBundle("o1j", 3)
        hookShareToBundle("fmt2", 3)
    }

    private fun hookShareToBundle(className: String, parameterCount: Int) {
        className.findClassOrNull(mClassLoader)?.declaredMethods
            ?.filter { method ->
                method.name == "shareTo" &&
                    method.parameterCount == parameterCount &&
                    method.parameterTypes[0] == String::class.java &&
                    method.parameterTypes[1] == Bundle::class.java
            }?.forEach { method ->
                method.hookBeforeMethod { param ->
                    (param.args.getOrNull(1) as? Bundle)?.let { purifyBundle(it) }
                }
            }
    }

    private fun hookShareCopy() {
        val copyClass = "kntr.common.share.common.handler.copy.a".findClassOrNull(mClassLoader)
        if (copyClass != null) {
            // 9.23.0: CopyShareHandler.d(Lyt30, ShareLocalContext, ContinuationImpl)
            // 从 yt30.g 读取剪贴板文案，没有旧版的单参 String 方法
            val handleMethod = copyClass.declaredMethods.firstOrNull { method ->
                method.name == "d" && method.parameterCount == 3
            }
            val copyContentClass = handleMethod?.parameterTypes?.firstOrNull()
            copyContentClass?.declaredConstructors
                ?.filter { ctor ->
                    ctor.parameterCount == 1 && ctor.parameterTypes[0] == String::class.java
                }?.forEach { ctor ->
                    ctor.hookBeforeMethod { param ->
                        purifyStringArg(param, 0) { purifyContent(it) }
                    }
                }

            // 兼容旧版的单参 String 方法
            runCatchingOrNull {
                copyClass.declaredMethods.filter { method ->
                    method.parameterCount == 1 && method.parameterTypes[0] == String::class.java
                }.forEach { method ->
                    method.hookBeforeMethod { param ->
                        purifyStringArg(param, 0) { purifyContent(it) }
                    }
                }
            }
        }

        // 9.23.0 KShare 剪贴板实际写入入口：vt30.a(String)
        if (instance.clientVersionCode != 9230300) return
        KSHARE_CLIPBOARD_CLASS.findClassOrNull(mClassLoader)?.declaredMethods
            ?.filter { method ->
                method.name == "a" &&
                    method.parameterCount == 1 &&
                    method.parameterTypes[0] == String::class.java &&
                    Modifier.isStatic(method.modifiers)
            }?.forEach { method ->
                val bridge = runCatching {
                    method.returnType.takeIf {
                        it.name == "kntr.common.share.domain.model.ShareResultBridge\$a\$c"
                    }?.getDeclaredField("a")?.get(null)
                }.getOrNull()
                method.hookBeforeMethod { param ->
                    purifyStringArg(param, 0) { purifyContent(it) }
                    val text = param.args[0] as? String ?: return@hookBeforeMethod
                    if (bridge != null && text.isShortLink() && Looper.myLooper() == Looper.getMainLooper()) {
                        // 仅延迟本次 KShare 写入。用户切换应用或另一次复制时不覆盖新内容。
                        val a = CurrentActivity.activity ?: return@hookBeforeMethod
                        val clip = currentContext.getSystemService(ClipboardManager::class.java)
                            ?: return@hookBeforeMethod
                        val handler = Handler(Looper.getMainLooper())
                        var done = false
                        val listener = ClipboardManager.OnPrimaryClipChangedListener { done = true }
                        clip.addPrimaryClipChangedListener(listener)
                        val sequence = ++copySequence
                        val task = object : Runnable {
                            override fun run() {
                                handler.removeCallbacks(this)
                                clip.removePrimaryClipChangedListener(listener)
                                if (done || sequence != copySequence || CurrentActivity.activity !== a) return
                                done = true
                                val clean = runCatching { purifyContent(text) }.getOrDefault(text)
                                runCatching {
                                    XposedBridge.invokeOriginalMethod(method, null, arrayOf<Any>(clean))
                                    Log.d("ShareHook: 延迟复制完成，仍为短链=${clean.isShortLink()}")
                                }.onFailure { Log.d("ShareHook: 延迟复制失败") }
                            }
                        }
                        handler.postDelayed(task, 2300)
                        resolver.execute { handler.post(task) }
                        param.result = bridge
                    }
                }
            }
    }

    private var copySequence = 0L

    private fun hookMiniProgram() {
        instance.shareClickResultClass?.hookAfterMethod("getShareMode") { param ->
            // ShareMode Definition
            // 1: PARAMS_TYPE_TEXT
            // 2: PARAMS_TYPE_AUDIO
            // 4: PARAMS_TYPE_VIDEO
            // 5: PARAMS_TYPE_IMAGE
            // 6 / 7: PARAMS_TYPE_MIN_PROGRAM
            // 21: PARAMS_TYPE_PURE_IMAGE
            // Others: PARAMS_TYPE_WEB
            // 9.23.0 的 getShareMode 返回 java.lang.Integer，需要按 Number 取 int 再比较
            val mode = (param.result as? Number)?.toInt() ?: return@hookAfterMethod
            if (mode == 6 || mode == 7) {
                param.result = 0
                param.thisObject.apply {
                    getObjectField("title")?.takeIf { it == "哔哩哔哩" }?.let {
                        setObjectField("title", getObjectField("content"))
                        setObjectField("content", "由哔哩漫游分享")
                    }
                    getObjectField("content")?.let { it as? String }
                        ?.takeIf { it.startsWith("已观看") }?.let { content ->
                            setObjectField("content", "$content\n由哔哩漫游分享")
                        }
                }
            }
        }
        if (instance.clientVersionCode == 9230300) hookKShareMiniProgram()
    }

    /**
     * 9.23.0 新版分享框架的分享模式同样在 kli2.shareMode 中，6/7 为小程序分享。
     */
    private fun hookKShareMiniProgram() {
        KSHARE_CLICK_RESULT_CLASS.findClassOrNull(mClassLoader)?.declaredConstructors
            ?.filter { ctor ->
                ctor.parameterCount >= 8 &&
                    ctor.parameterTypes[2] == String::class.java &&
                    ctor.parameterTypes[3] == String::class.java &&
                    ctor.parameterTypes[5] == String::class.java &&
                    ctor.parameterTypes[7] == Int::class.javaObjectType
            }?.forEach { ctor ->
                ctor.hookBeforeMethod { param ->
                    val mode = (param.args.getOrNull(7) as? Number)?.toInt() ?: return@hookBeforeMethod
                    if (mode != 6 && mode != 7) return@hookBeforeMethod
                    param.args[7] = 0
                    val content = param.args[2] as? String
                    val title = param.args[5] as? String
                    if (title == "哔哩哔哩") {
                        param.args[5] = content
                        param.args[2] = "由哔哩漫游分享"
                    }
                    val currentContent = param.args[2] as? String
                    if (currentContent != null && currentContent.startsWith("已观看")) {
                        param.args[2] = "$currentContent\n由哔哩漫游分享"
                    }
                }
            }
    }

    override fun startHook() {
        miniProgramEnabled = sPrefs.getBoolean("mini_program", false)
        val purifyShareEnabled = sPrefs.getBoolean("purify_share", false)
        if (!miniProgramEnabled && !purifyShareEnabled) return
        Log.d("startHook: ShareHook")

        if (purifyShareEnabled) {
            if (instance.clientVersionCode == 9230300) CurrentActivity.install()
            hookPurifyShare()
        }
        if (miniProgramEnabled) hookMiniProgram()
    }
}
