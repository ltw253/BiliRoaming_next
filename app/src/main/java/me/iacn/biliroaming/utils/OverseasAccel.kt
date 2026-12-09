package me.iacn.biliroaming.utils

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import me.iacn.biliroaming.utils.UposReplaceHelper.replaceUpos
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 海外卡顿优化（实验）。
 *
 * 移植自 Bilibili-thread-ripper（bilibili-thread-ripper.user.js）中 `src/cdn-resolver.js`
 * 的可移植部分。原脚本的完整链路是：
 *
 * 1. 改写播放地址的 host，把国际边缘节点 / Akamai / P2P 中继换成大陆 upos 镜像节点。
 *    地址里的 path 与 query（含签名）原样保留 —— 签名对所有镜像节点都有效，这是整套
 *    加速能成立的前提。
 * 2. 对每个节点做测速，按实测带宽排序，慢节点和失败节点进冷却/黑名单，换分片时复用
 *    已有的测量结果（`createResolver` 里的 `routes` / `banList`）。
 * 3. 把一个分片拆成多段 range，同时向多个节点并发拉取（也就是脚本名里的 “线程撕裂”，
 *    跑满带宽）。
 * 4. 识别 P2P 中继：mcdn 型地址带的是中继签名，普通节点会 403，只在没有普通地址时保留；
 *    szbdyd 那一类 PCDN 的地址在镜像节点上能播（本模块旧的 block_pcdn 就是直接换 host），
 *    所以照换不误。
 *
 * 移植时的取舍：
 *
 * - 第 1、4 条可以等价搬过来，[rewriteSegment] / [buildBackupChain] 就是它们。
 * - 第 2 条只保留“按节点测速排序”：测速在后台跑一次并缓存，不会在播放热路径上阻塞；
 *   原脚本那种按分片实时测速在原生播放器里做不到。
 * - 第 3 条无法移植：安卓端由 ijkplayer 原生解码播放，没有可以注入自研下载器的入口。
 *   这里的等价物是“主节点 + 备用节点链”，播放器在主节点失败时按顺序回退，效果弱于并发
 *   撕裂，但同样是多节点接力。
 *
 * 与原有 UPOS 设置的关系见 [me.iacn.biliroaming.hook.UposReplaceHook] 的说明：实验开启后
 * 由本对象独占播放地址改写，`force_upos` / `block_pcdn` / `block_pcdn_live` 会被强制关闭。
 */
object OverseasAccel {
    /** 单节点测速最多读取的字节数。9 个节点全测约 3.4 MB。 */
    private const val PROBE_BYTES = 384 * 1024

    /** 单节点测速的连接 / 读取超时。 */
    private const val PROBE_TIMEOUT_MS = 4000

    /** 单节点测速最长取样时间，超过即按已读字节计算速度。 */
    private const val PROBE_SAMPLE_MS = 1500L

    /** 测速结果的缓存键前缀，值与节点 host 拼接后存在 [sCaches] 里，单位 KB/s。 */
    private const val CACHE_PREFIX = "overseas_accel_bps_"
    private const val CACHE_AT = "overseas_accel_probe_at"

    /** 测速结果的保鲜期；过期后下次进入视频会重新测。 */
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L

    /** 备用节点链的长度。给多了收益递减，还会拖长播放器的故障切换。 */
    private const val MAX_BACKUPS = 3

    /**
     * 大陆镜像节点，与脚本的 `MAINLAND_HOSTS` 一致。
     *
     * 这里不复用 `R.array.upos_values`：那个列表是给用户单选用的，含 `$1`、海外节点和
     * 部分已下线的别名；实验需要的是“可以互相顶替的一组镜像”。
     */
    private val MAINLAND_NODES = listOf(
        "upos-sz-mirrorali.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorbos.bilivideo.com",
        "upos-sz-mirror08c.bilivideo.com",
        "upos-sz-mirrorbd.bilivideo.com",
        "upos-sz-mirror14b.bilivideo.com",
        "upos-sz-estgoss.bilivideo.com",
        "upos-sz-mirrorcoso1.bilivideo.com"
    )

    /** 海外镜像节点，与脚本的 `OVERSEAS_HOSTS` 一致。 */
    private val OVERSEAS_NODES = listOf(
        "upos-sz-mirrorcosov.bilivideo.com",
        "upos-sz-mirroraliov.bilivideo.com",
        "cn-hk-eq-01-01.bilivideo.com",
        "cn-hk-eq-01-03.bilivideo.com"
    )

    /** 脚本的 `MEDIA_HOST_RE`：只碰这些域名，别的地址一概不动。 */
    private val MEDIA_HOST = Regex(
        """(?:^|\.)(?:bilivideo\.(?:com|cn|net)|akamaized\.net|szbdyd\.com|hdslb\.com|xycdn\.com|""" +
                """mountaintoys\.cn|nexusedgeio\.com|ahdohpiechei\.com|smtcdns\.(?:net|com))$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * mcdn 型中继。它的地址带着中继自己的签名和路径，换到镜像节点会 403，
     * 对应脚本 `isRelayUrl` 里被排除在 `ordinary` 之外的那一类。
     */
    private val MCDN_HOST = Regex("""(?:^|\.)mcdn\.""", RegexOption.IGNORE_CASE)
    private val RESOURCE_PATH = Regex("""^/v1/resource/""", RegexOption.IGNORE_CASE)
    private val OS_MCDN = Regex("""[?&]os=mcdn(?:&|$)""", RegexOption.IGNORE_CASE)

    private val IP_HOST = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    val enabled = sPrefs.getBoolean("overseas_accel", false)
    private val autoProbe = sPrefs.getBoolean("overseas_accel_probe", true)
    private val backupEnabled = sPrefs.getBoolean("overseas_accel_backup", true)
    private val regionOverseas = sPrefs.getString("overseas_accel_region", "mainland") == "overseas"

    private val probing = AtomicBoolean(false)

    @Volatile
    private var loggedCount = 0

    // ------------------------------------------------------------------ 地址改写

    /**
     * 改写一条播放地址。
     *
     * 直播地址（含 `live-bvc`）只在 [allowLive] 打开时处理，且已经是 gotcha 节点时不动，
     * 与原来 `block_pcdn_live` 的行为保持一致。
     */
    fun rewriteSegment(rawUrl: String, allowLive: Boolean): String? {
        if (!enabled) return null
        if (rawUrl.contains("live-bvc")) {
            if (!allowLive) return null
            if (rawUrl.contains(UposReplaceHelper.gotchaRegex)) return null
            return rawUrl.replaceUpos(UposReplaceHelper.liveUpos)
        }
        return rewriteVideo(rawUrl)
    }

    private fun rewriteVideo(rawUrl: String): String? {
        val host = hostOf(rawUrl) ?: return null
        if (!MEDIA_HOST.containsMatchIn(host)) return null
        // IP:Port 型 PCDN 换 host 就丢了原地址的语义（旧实现同样是放行），原样保留。
        if (IP_HOST.matches(host)) return null
        // mcdn 型中继的签名只在中继上有效，换过去必然 403 —— 与脚本一致，原样放行。
        // （szbdyd 那一类 PCDN 的地址在镜像节点上是能播的，旧 block_pcdn 也是直接换 host。）
        if (isMcdnRelay(rawUrl, host)) return null
        val target = orderedNodes().firstOrNull() ?: return null
        if (host == target) return null
        val swapped = swapHost(rawUrl, target) ?: return null
        if (loggedCount < 3) {
            loggedCount += 1
            Log.d("OverseasAccel: $host -> $target")
        }
        return swapped
    }

    /**
     * 生成备用节点链：除主节点外，其余节点按实测速度排序后依次顶替 path/query。
     *
     * 中继地址（mcdn）的签名只有中继认，换过去必然失败，所以不生成。
     */
    fun buildBackupChain(rawUrl: String): List<String> {
        if (!enabled || !backupEnabled) return emptyList()
        val host = hostOf(rawUrl) ?: return emptyList()
        if (!MEDIA_HOST.containsMatchIn(host)) return emptyList()
        if (IP_HOST.matches(host) || isMcdnRelay(rawUrl, host)) return emptyList()
        return orderedNodes()
            .filter { it != host }
            .take(MAX_BACKUPS)
            .mapNotNull { swapHost(rawUrl, it) }
    }

    /** 脚本 `isRelayUrl` 判定：mcdn 域名、`/v1/resource/` 路径、或 `os=mcdn` 参数。 */
    private fun isMcdnRelay(rawUrl: String, host: String): Boolean {
        if (MCDN_HOST.containsMatchIn(host)) return true
        if (OS_MCDN.containsMatchIn(rawUrl)) return true
        val path = runCatching { Uri.parse(rawUrl).path }.getOrNull().orEmpty()
        return RESOURCE_PATH.containsMatchIn(path)
    }

    // -------------------------------------------------------------------- 测速

    /**
     * 首次拿到真实播放地址时，在后台给节点池测一次速。
     *
     * 只在 [enabled] 且开启“启动时自动测速”、缓存过期时才跑；同一进程内只跑一次。
     * 测速用真实签名地址，不会向第三方站点泄露播放地址。
     */
    fun maybeProbe(sampleUrl: String?) {
        if (!enabled || !autoProbe || sampleUrl.isNullOrEmpty()) return
        if (System.currentTimeMillis() - sCaches.getLong(CACHE_AT, 0L) < CACHE_TTL_MS) return
        if (!probing.compareAndSet(false, true)) return
        MainScope().launch(Dispatchers.IO) {
            try {
                val results = linkedMapOf<String, Long>()
                for (node in pool()) {
                    val bps = probeOne(sampleUrl, node)
                    results[node] = bps
                    if (bps > 0) sCaches.edit().putLong(CACHE_PREFIX + node, bps).apply()
                }
                sCaches.edit().putLong(CACHE_AT, System.currentTimeMillis()).apply()
                Log.d("OverseasAccel: 测速完成 " + results.entries.joinToString { "${it.key}=${it.value}KB/s" })
            } catch (t: Throwable) {
                Log.e(t)
            } finally {
                probing.set(false)
            }
        }
    }

    private fun probeOne(rawUrl: String, node: String): Long {
        val target = swapHost(rawUrl, node) ?: return 0L
        val connection = try {
            (URL(target).openConnection() as HttpURLConnection).apply {
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Bilibili Freedoooooom/MarkII")
                setRequestProperty("Range", "bytes=0-$PROBE_BYTES")
                setRequestProperty("Accept-Encoding", "identity")
            }
        } catch (t: Throwable) {
            return 0L
        }
        return try {
            connection.connect()
            val code = connection.responseCode
            var speed = 0L
            if (code in 200..299) {
                var size = 0L
                val start = System.currentTimeMillis()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        size += read
                        if (size >= PROBE_BYTES ||
                            System.currentTimeMillis() - start >= PROBE_SAMPLE_MS
                        ) break
                    }
                }
                // 字节 / 毫秒 恰好等于 KB/s
                val cost = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                if (size > 0L) speed = size / cost
            }
            speed
        } catch (t: Throwable) {
            0L
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    // -------------------------------------------------------------------- 工具

    private fun pool(): List<String> = if (regionOverseas) OVERSEAS_NODES else MAINLAND_NODES

    /**
     * 按实测速度降序的节点顺序；没测过的节点速度为 0，稳定排序后仍在各自原来的位置。
     *
     * 每个分片都会问一次，所以结果在内存里存 30 秒，避免播放线程反复读 SharedPreferences。
     */
    private fun orderedNodes(): List<String> {
        val now = System.currentTimeMillis()
        val cached = cachedOrder
        if (cached != null && now - cachedOrderAt < 30_000L) return cached
        return pool().sortedByDescending { sCaches.getLong(CACHE_PREFIX + it, 0L) }.also {
            cachedOrder = it
            cachedOrderAt = now
        }
    }

    @Volatile
    private var cachedOrder: List<String>? = null

    @Volatile
    private var cachedOrderAt = 0L

    private fun hostOf(rawUrl: String): String? =
        runCatching { Uri.parse(rawUrl).host }.getOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    private fun swapHost(rawUrl: String, host: String): String? =
        runCatching { Uri.parse(rawUrl).buildUpon().authority(host).build().toString() }.getOrNull()
}
