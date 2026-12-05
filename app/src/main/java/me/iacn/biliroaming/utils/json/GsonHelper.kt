package me.iacn.biliroaming.utils.json

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Gson 版 JsonHelper。
 *
 * 性能优化（报告 N-02，P0）：原实现每次 [getField] 都会：
 *  1. 遍历「本类 + 父类」的 declaredFields；
 *  2. 对每个字段遍历其 annotations，用 `annotation.toString().startsWith("@com.google.gson.annotations.SerializedName(")`
 *     判断注解类型（每次调用都新建 String）；
 *  3. 命中后再用 XposedHelpers.callMethod("value") 反射读取注解值。
 *
 * 首页 / 推荐流 feed 在默认配置（remove_home_ads = true）下每张卡片要取 5~10 个字段，
 * 一次刷新或上拉加载就有上百次「全字段扫描 + 注解 toString + 反射调用」。
 *
 * 现在按 Class 缓存「SerializedName 值 -> Field」映射（见 [JsonFieldCache]）：每个类只
 * 扫描一次，之后一次 hash 查找。语义保持不变：仍包含父类字段、仍按「本类先于父类、
 * 声明顺序靠前者优先」、找不到时抛 NoSuchFieldException（调用方 getObjectOrNull 等
 * 行为不变）。
 */
class GsonHelper : JsonHelper {
    lateinit var _data: Any

    override var data: Any
        get() = _data
        set(value) {
            _data = value
        }

    override fun getField(key: String): Field {
        return JsonFieldCache.gsonFieldMap(data.javaClass)[key]
            ?: throw NoSuchFieldException(
                "No field found for key: $key in ${data.javaClass.name} or its superclasses"
            )
    }
}

/**
 * [GsonHelper] / [FastjsonHelper] 共用的「注解字段名 -> Field」按类缓存。
 *
 * 只缓存反射元数据（Field / Method），不缓存任何字段值，因此不影响对象内容；
 * key 为 Class 对象（应用类由 ClassLoader 强引用，生命周期与进程一致）。
 */
internal object JsonFieldCache {

    private const val GSON_SERIALIZED_NAME = "com.google.gson.annotations.SerializedName"

    /** 注解方法（value()/name()）缓存：构建字段表时只需反射查找一次。 */
    private val annotationMethods = ConcurrentHashMap<Class<*>, Method>()

    private val gsonFieldMaps = ConcurrentHashMap<Class<*>, Map<String, Field>>()
    private val fastjsonFieldMaps = ConcurrentHashMap<Class<*>, Map<String, Field>>()

    fun gsonFieldMap(clazz: Class<*>): Map<String, Field> = gsonFieldMaps.getOrPut(clazz) {
        buildFieldMap(clazz) { annotation ->
            // 与原 `annotation.toString().startsWith("@...SerializedName(")` 等价：
            // toString 的前缀只由注解类型名决定，这里直接比较类型名，省掉临时 String。
            if (annotation.annotationClass.java.name != GSON_SERIALIZED_NAME) {
                null
            } else {
                annotationValue(annotation, "value")
            }
        }
    }

    fun fastjsonFieldMap(clazz: Class<*>, annotationType: Class<*>): Map<String, Field> =
        fastjsonFieldMaps.getOrPut(clazz) {
            buildFieldMap(clazz) { annotation ->
                // 原实现用 field.getAnnotation(annotationType) 精确匹配注解类型；这里用注解
                // 实例的类型做身份比较，语义等价（fastjson 的 @JSONField 不支持继承）。
                if (annotation.annotationClass.java != annotationType) {
                    null
                } else {
                    annotationValue(annotation, "name")
                }
            }
        }

    private fun annotationValue(annotation: Annotation, methodName: String): String? {
        val annotationClass = annotation.annotationClass.java
        // 每个注解类只用到固定的一个方法（Gson 用 value、fastjson 用 name），直接按类缓存。
        val method = annotationMethods.getOrPut(annotationClass) {
            annotationClass.getMethod(methodName).apply { isAccessible = true }
        }
        return method.invoke(annotation) as? String
    }

    /**
     * 遍历 [clazz] 及全部父类，构建「注解里的字段名 -> Field」表。
     * [resolveName] 返回 null 表示该注解不匹配。
     * 遍历顺序与原 `Utils.findField` 一致，用 putIfAbsent 保证「本类先于父类、
     * 声明顺序靠前者优先」。
     */
    private fun buildFieldMap(
        clazz: Class<*>,
        resolveName: (Annotation) -> String?
    ): Map<String, Field> {
        val map = HashMap<String, Field>()
        var current: Class<*>? = clazz
        // 与原 `Utils.findField` 一样逐级向上扫描（java.lang.Object 没有字段，扫到即自然结束）
        while (current != null) {
            for (field in current.declaredFields) {
                var resolved: String? = null
                for (annotation in field.annotations) {
                    resolved = resolveName(annotation)
                    if (resolved != null) break
                }
                val name = resolved ?: continue
                if (map.containsKey(name)) continue
                field.isAccessible = true
                map[name] = field
            }
            current = current.superclass
        }
        return map
    }
}
