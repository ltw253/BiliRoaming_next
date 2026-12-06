package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.hookAfterAllConstructors
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.sPrefs


class LongPressSpeed(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (sPrefs.getInt("long_press_speed", 300) == 300) return

        // 每次长按都会新建该 lambda，动态读取当前设置（无需重启客户端）
        instance.tripleSpeedServiceClass!!.hookAfterAllConstructors {
            val speed = sPrefs.getInt("long_press_speed", 300) / 100f
            if (speed != 3f) {
                it.thisObject::class.java.getDeclaredField("\$speed").apply {
                    isAccessible = true
                    set(it.thisObject, speed)
                }
            }
        }

        // 兜底：B 站用 F.b(MediaResource) 计算长按倍速，直接覆盖返回值
        runCatching {
            val clazz = ("com.bilibili.playerbizcommonv2.utils.F" from mClassLoader)
                ?: return@runCatching
            clazz.declaredMethods.filter { m ->
                m.name == "b" && m.parameterTypes.size == 1 &&
                        m.returnType == Float::class.javaPrimitiveType
            }.forEach { m ->
                m.hookAfterMethod { param ->
                    param.result = sPrefs.getInt("long_press_speed", 300) / 100f
                }
            }
        }
    }
}
