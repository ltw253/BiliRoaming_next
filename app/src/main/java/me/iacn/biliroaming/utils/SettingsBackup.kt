package me.iacn.biliroaming.utils

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.OutputStream

/** 与 SharedPreferences XML 兼容，保留本机的密钥、服务地址和缓存。 */
internal object SettingsBackup {
    // 旧备份也不能在当前设备上重新开启第三方请求。
    private val deviceKeys = setOf(
        "ai_api_key", "ai_base_url", "ai_test_subtitle_url", "ai_video_filter_cache",
        "ai_video_filter_enabled", "ai_subtitle_translation"
    )
    private fun localOnly(key: String) = key.endsWith("_accessKey", true) || key in deviceKeys ||
        key.startsWith("custom_server") || key.endsWith("_server")

    fun exportTo(stream: OutputStream) {
        val xml = Xml.newSerializer()
        xml.setOutput(stream, "UTF-8")
        xml.startDocument("UTF-8", true)
        xml.startTag(null, "map")
        for ((key, value) in sPrefs.all) {
            if (localOnly(key)) continue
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
        check(editor.commit()) { "配置写入失败" }
    }
}
