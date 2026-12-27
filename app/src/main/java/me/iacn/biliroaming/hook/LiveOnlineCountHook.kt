package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 直播间显示完整观看人数（跟随「数量精确展示」设置项 number_format）。
 *
 * 竖屏直播间顶部栏是 Lynx 卡片（firstline/main.lynx.bundle），人数取自
 * `online_gold_rank_info_v2.count_text`、`room_rank_info...count_text` 等服务端下发的
 * 格式化文案（超过一万为「1万+」「1.2万」）；同一份数据里同时带有精确的 `count`。
 * socket 广播（ONLINE_RANK_COUNT 等）经 liveRoomHalf.receiveBroadcast 推送时也会覆盖该文案。
 *
 * 在两条数据出口统一改写 JSON：保留数值字段不变，把配对的格式化文案替换为完整数值：
 *  - kntr.base.jsb.api.live.LiveRoomInfoResp(String)：房间信息 / 自定义信息流；
 *  - kntr.base.jsb.api.live.ReceiveBroadcastResp(String)：socket 广播流。
 * 9.23.0 中两个类的 String 构造函数仍直接保存原始 JSON，可直接沿用。
 */
class LiveOnlineCountHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    companion object {
        private const val TAG = "LiveOnlineCount"
        private const val PREF_KEY = "number_format"

        /** 只有包含这些字段的 JSON 才值得解析。 */
        private val QUICK_KEYS = arrayOf(
            "count_text", "online_count_text", "online_text", "watched_text",
            "popularity_text", "text_small", "text_large", "\"text\""
        )

        /** 文本开头的「数字 + 可选 万/亿 + 可选 +」部分，用于保留「人看过」等后缀。 */
        private val LEADING_NUMBER = Regex("^\\s*[0-9][0-9.,]*\\s*[万亿]?\\s*\\+?")
        private val logCount = AtomicInteger(0)

        private fun positiveLong(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val number = when (val value = obj.opt(key)) {
                is Number -> value.toLong()
                is String -> value.trim().toLongOrNull()
                else -> null
            } ?: return null
            return number.takeIf { it > 0 }
        }

        private fun replaceText(
            obj: JSONObject,
            key: String,
            count: Long,
            keepSuffix: Boolean = false
        ): Boolean {
            if (!obj.has(key) || obj.isNull(key)) return false
            val old = obj.opt(key) as? String ?: return false
            if (old.isNotEmpty() && !LEADING_NUMBER.containsMatchIn(old)) return false
            val exact = count.toString()
            if (old == exact) return false
            if (keepSuffix) {
                if (old.isEmpty()) {
                    if (count < 10000) return false
                    obj.put(key, exact)
                    return true
                }
                val newText = LEADING_NUMBER.replaceFirst(old, exact)
                if (newText == old) return false
                obj.put(key, newText)
                return true
            }
            if (count < 10000 && !old.contains('万') && !old.contains('亿') && !old.endsWith('+')) {
                return false
            }
            obj.put(key, exact)
            return true
        }

        private fun replacePair(
            obj: JSONObject,
            countKey: String,
            textKey: String,
            keepSuffix: Boolean = false
        ): Boolean {
            val count = positiveLong(obj, countKey) ?: return false
            return replaceText(obj, textKey, count, keepSuffix)
        }

        private fun rewritePopularity(obj: JSONObject): Boolean {
            val count = positiveLong(obj, "popularity") ?: return false
            return replaceText(obj, "popularity_text", count) or
                    replaceText(obj, "popularity_text_large", count, keepSuffix = true)
        }

        private fun rewriteWatched(obj: JSONObject): Boolean {
            val count = positiveLong(obj, "num") ?: return false
            return replaceText(obj, "text_small", count) or
                    replaceText(obj, "text_large", count, keepSuffix = true) or
                    replaceText(obj, "text", count, keepSuffix = true)
        }

        private fun rewriteCollaboration(obj: JSONObject): Boolean {
            return replacePair(obj, "online", "online_text") or
                    replacePair(obj, "watched", "watched_text", keepSuffix = true) or
                    rewritePopularity(obj)
        }

        private fun isEventKey(key: String): Boolean {
            val name = key.uppercase()
            return name.contains("ONLINE_RANK") || name.contains("REFRESH_COUNT") ||
                    name.contains("COLLABORATION_LIVE")
        }

        private fun rewriteArray(array: JSONArray, depth: Int, event: String?): Boolean {
            var changed = false
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                if (item is JSONObject && rewriteObject(item, event, depth + 1)) changed = true
            }
            return changed
        }

        /** 单次遍历：按当前层级及事件名改写人数文案，返回是否有改动。 */
        private fun rewriteObject(obj: JSONObject, event: String?, depth: Int): Boolean {
            if (depth > 6) return false
            val name = event?.uppercase().orEmpty()
            var changed = false
            if (name.contains("COLLABORATION_LIVE_ONLINE")) {
                changed = replacePair(obj, "num", "text") or changed
            }
            if (name.contains("COLLABORATION_LIVE_INFO")) {
                changed = rewriteCollaboration(obj) or changed
            }
            changed = replacePair(obj, "count", "count_text") or changed
            changed = replacePair(obj, "online_count", "online_count_text") or changed
            obj.optJSONObject("popularity")?.let { changed = rewritePopularity(it) or changed }
            (obj.optJSONObject("watched_show") ?: obj.optJSONObject("watched"))?.let {
                changed = rewriteWatched(it) or changed
            }
            obj.optJSONObject("collaboration_live_info")?.let {
                changed = rewriteCollaboration(it) or changed
            }

            val keys = ArrayList<String>()
            val iterator = obj.keys()
            while (iterator.hasNext()) keys.add(iterator.next())
            for (key in keys) {
                when (val value = obj.opt(key)) {
                    is JSONObject -> {
                        val childEvent = when {
                            key == "data" -> event
                            isEventKey(key) -> key
                            else -> null
                        }
                        if (rewriteObject(value, childEvent, depth + 1)) changed = true
                    }
                    is JSONArray -> {
                        val arrayEvent = when {
                            key == "data" -> event
                            isEventKey(key) -> key
                            else -> null
                        }
                        if (rewriteArray(value, depth, arrayEvent)) changed = true
                    }
                }
            }
            return changed
        }

        /**
         * 改写一条 JSON 文本；返回 null 表示无需改动。
         * 兼容 {"data":{...}}（房间/自定义信息）、{"cmd":"...","data":{...}}（socket 广播）
         * 以及直接的事件 payload。
         */
        fun rewriteLiveCountJson(text: String?): String? {
            if (text.isNullOrEmpty() || QUICK_KEYS.none { text.contains(it) }) return null
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
            val cmd = root.optString("cmd", "")
            val changed = if (cmd.isNotEmpty()) {
                when (val payload = root.opt("data")) {
                    is JSONObject -> rewriteObject(payload, cmd, 0)
                    is JSONArray -> rewriteArray(payload, 0, cmd)
                    else -> false
                }
            } else {
                rewriteObject(root, null, 0)
            }
            if (!changed) return null
            if (logCount.getAndIncrement() < 3) Log.d("$TAG: 已改写人数显示文案")
            return root.toString()
        }
    }

    override fun startHook() {
        if (!sPrefs.getBoolean(PREF_KEY, false)) return

        val roomInfoClass = "kntr.base.jsb.api.live.LiveRoomInfoResp".findClassOrNull(mClassLoader)
        val broadcastClass = "kntr.base.jsb.api.live.ReceiveBroadcastResp".findClassOrNull(mClassLoader)
        val hooker: (MethodHookParam) -> Unit = { param ->
            val raw = param.args[0] as? String
            if (raw != null) runCatching { rewriteLiveCountJson(raw) }.getOrNull()?.let { param.args[0] = it }
        }
        roomInfoClass?.hookBeforeConstructor(String::class.java, hooker = hooker)
        broadcastClass?.hookBeforeConstructor(String::class.java, hooker = hooker)

        Log.d("$TAG: startHook roomInfo=${roomInfoClass != null} broadcast=${broadcastClass != null}")
    }
}
