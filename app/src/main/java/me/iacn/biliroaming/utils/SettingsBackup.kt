package me.iacn.biliroaming.utils

import android.content.SharedPreferences
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.OutputStream

/** 与 SharedPreferences XML 兼容，保留本机的密钥、服务地址和缓存。 */
internal object SettingsBackup {
    private const val LEGACY_MAX_QN = "default_max_qn"
    private val liveKeys = listOf("live_quality_wifi", "live_quality_cell")

    fun migrateLiveQuality() {
        val prefs = sPrefs
        if (!prefs.contains(LEGACY_MAX_QN)) return
        val editor = prefs.edit()
        migrateLiveQuality(prefs.all, editor)
        editor.apply()
    }

    // 删除旧键即表示已迁移。导入备份时与其余设置一次提交，不能在下次启动再覆盖用户修改。
    private fun migrateLiveQuality(values: Map<String, *>, editor: SharedPreferences.Editor) {
        if (LEGACY_MAX_QN !in values) return
        if (values[LEGACY_MAX_QN] == true) {
            val legacy = (values["live_quality"] as? String)?.toIntOrNull() ?: 0
            for (key in liveKeys) {
                val specific = (values[key] as? String)?.toIntOrNull()
                if (specific != null && specific > 0) continue
                // 缺失或 -1 从更早的统一清晰度继承；显式 0 是「默认」。
                val inherited = if (specific == null || specific == -1) legacy else 0
                editor.putString(key, if (inherited > 0) inherited.toString() else "10000")
            }
        }
        editor.remove(LEGACY_MAX_QN)
    }

    // 旧备份也不能在当前设备上重新开启第三方请求。
    const val ARM32_NOTICE = "arm32_speed_notice_seen"
    private val deviceKeys = setOf(
        ARM32_NOTICE,
        "ai_api_key", "ai_base_url", "ai_test_subtitle_url", "ai_video_filter_cache",
        "ai_video_filter_enabled", "ai_subtitle_translation",
        "gate_unlocked", "gate_seeded"
    )
    private fun localOnly(key: String) = key.endsWith("_accessKey", true) || key in deviceKeys ||
        key.startsWith("custom_server") || key.endsWith("_server")

    fun exportTo(stream: OutputStream) {
        val xml = Xml.newSerializer()
        xml.setOutput(stream, "UTF-8")
        xml.startDocument("UTF-8", true)
        xml.startTag(null, "map")
        for ((key, value) in sPrefs.all) {
            if (localOnly(key) || key == LEGACY_MAX_QN) continue
            val tag = when (value) {
                is Boolean -> "boolean"
                is Int -> "int"
                is Long -> "long"
                is Float -> "float"
                is String -> "string"
                is Set<*> -> "set"
                else -> continue
            }
            xml.startTag(null, tag).attribute(null, "name", key)
            when (value) {
                is String -> xml.text(value)
                is Set<*> -> value.filterIsInstance<String>().forEach {
                    xml.startTag(null, "string").text(it).endTag(null, "string")
                }
                else -> xml.attribute(null, "value", value.toString())
            }
            xml.endTag(null, tag)
        }
        xml.endTag(null, "map")
        xml.endDocument()
        xml.flush()
    }

    fun restoreFrom(stream: InputStream) {
        val xml = Xml.newPullParser()
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        xml.setInput(stream, "UTF-8")
        xml.nextTag()
        xml.require(XmlPullParser.START_TAG, null, "map")
        val existing = sPrefs.all
        val editor = sPrefs.edit()
        val keys = mutableSetOf<String>()
        val liveValues = mutableMapOf<String, Any>()
        // 完整校验前不提交，不覆盖新版本增加的选项。
        while (xml.nextTag() == XmlPullParser.START_TAG) {
            val tag = xml.name
            val key = requireNotNull(xml.getAttributeValue(null, "name"))
            require(key.isNotBlank() && keys.add(key))
            val raw = xml.getAttributeValue(null, "value")
            val value: Any = when (tag) {
                "string" -> xml.nextText()
                "set" -> {
                    val set = mutableSetOf<String>()
                    while (xml.nextTag() == XmlPullParser.START_TAG) {
                        xml.require(XmlPullParser.START_TAG, null, "string")
                        set.add(xml.nextText())
                    }
                    set
                }
                else -> {
                    requireNotNull(raw)
                    xml.nextTag()
                    when (tag) {
                        "boolean" -> raw.toBooleanStrict()
                        "int" -> raw.toInt()
                        "long" -> raw.toLong()
                        "float" -> raw.toFloat().also { require(it.isFinite()) }
                        else -> error("不支持的配置格式")
                    }
                }
            }
            xml.require(XmlPullParser.END_TAG, null, tag)
            if (localOnly(key)) continue
            if (key == LEGACY_MAX_QN) {
                require(value is Boolean) { "默认原画配置类型不匹配" }
                liveValues[key] = value
                continue
            }
            if (key in liveKeys || key == "live_quality") {
                require(value is String) { "直播清晰度配置类型不匹配" }
                liveValues[key] = value
            }
            val old = existing[key]
            require(old == null || old.javaClass == value.javaClass ||
                old is Set<*> && value is Set<*>) { "配置类型不匹配" }
            when (value) {
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
            }
        }
        xml.require(XmlPullParser.END_TAG, null, "map")
        require(keys.any { !localOnly(it) })
        var end = xml.next()
        while (end == XmlPullParser.TEXT && xml.isWhitespace) end = xml.next()
        require(end == XmlPullParser.END_DOCUMENT)
        // 部分旧备份只有开关，没有分网设置。不要覆盖本机已明确设置的档位。
        if (liveValues[LEGACY_MAX_QN] == true && "live_quality" !in liveValues) {
            for (key in liveKeys) {
                if (key !in liveValues) (existing[key] as? String)?.let { liveValues[key] = it }
            }
        }
        migrateLiveQuality(liveValues, editor)
        check(editor.commit()) { "配置写入失败" }
    }
}
