package me.iacn.biliroaming.utils

import java.net.URI
import java.net.URL

internal object SubtitleSource {
    private val hosts = setOf("aisubtitle.hdslb.com", "i0.hdslb.com", "i1.hdslb.com",
        "i2.hdslb.com", "subtitle.bilibili.com", "subtitle.hdslb.com")

    /** 只升级协议，保留原始路径、转义和查询串；不降级到明文请求。 */
    fun https(raw: String): URL? = runCatching {
        val value = raw.trim()
        val uri = URI(if (value.startsWith("//")) "https:$value" else value)
        val host = uri.host?.lowercase() ?: return null
        if (host !in hosts || uri.rawUserInfo != null || uri.rawPath.isNullOrBlank()) return null
        when (uri.scheme?.lowercase()) {
            "http" -> if (uri.port != -1 && uri.port != 80) return null
            "https" -> if (uri.port != -1 && uri.port != 443) return null
            else -> return null
        }
        URL("https://" + host + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: ""))
    }.getOrNull()
}
