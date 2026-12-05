package me.iacn.biliroaming.utils.json

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import java.lang.reflect.Field

/**
 * fastjson 版 JsonHelper。
 *
 * 性能优化（报告 N-02，P0）：原实现每次 [getField] 都会遍历「本类 + 父类」的
 * declaredFields，并对每个字段做一次 getAnnotation（精确类型）+ 一次反射调用
 * annotation.name()。现改为按类缓存「@JSONField.name -> Field」（与 [GsonHelper]
 * 共用 [JsonFieldCache]），每个类只扫描一次，注解的 name() 通过缓存的 Method 调用。
 * 语义保持不变：父类字段参与查找、首个命中优先、找不到抛 NoSuchFieldException。
 */
class FastjsonHelper : JsonHelper {
    private lateinit var _data: Any

    override var data: Any
        get() = _data
        set(value) {
            _data = value
        }

    override fun getField(key: String): Field {
        // 注解类型来自 App 侧的 fastjson，极早期可能尚未解析出来。此时没有可用于匹配的
        // 注解类，按「没有该字段」处理（调用方 getObjectOrNull 等会退化为 null），
        // 而不是每张卡片重复做一次全字段扫描。
        val annotationType = instance.fastjsonFieldAnnotation
            ?: throw NoSuchFieldException(
                "No field found for key: $key in ${data.javaClass.name} or its superclasses"
            )
        return JsonFieldCache.fastjsonFieldMap(data.javaClass, annotationType)[key]
            ?: throw NoSuchFieldException(
                "No field found for key: $key in ${data.javaClass.name} or its superclasses"
            )
    }
}
