package me.iacn.biliroaming.utils

/**
 * 路由触发式的网络"爆破"日志开关。
 *
 * 打开动态详情页（VertexActivity）时触发，让网络探针在接下来 20 秒内
 * 记录所有请求 URL / JSON 响应，用于定位正文的真实数据来源。
 */
object RouteBurst {
    @Volatile
    private var until: Long = 0L

    fun trigger(durationMs: Long = 20_000L) {
        until = System.currentTimeMillis() + durationMs
    }

    fun active(): Boolean = System.currentTimeMillis() < until
}
