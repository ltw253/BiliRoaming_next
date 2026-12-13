package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.hookAfterAllConstructors
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.sPrefs


class LongPressSpeed(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        if (sPrefs.getInt("long_press_speed", 300) == 300) return

        fun hookSpeedLambda(clazz: Class<*>) {
            clazz.hookAfterAllConstructors {
                val speed = sPrefs.getInt("long_press_speed", 300) / 100f
                Log.d("LongPressSpeed: ctor ${clazz.name} -> $speed")
                if (speed == 3f) return@hookAfterAllConstructors
                val target = it.thisObject
                val field = target.javaClass.declaredFields.firstOrNull { f ->
                    f.type == Float::class.javaPrimitiveType &&
                            (f.name == "\$speed" || f.name.contains("speed", true))
                } ?: return@hookAfterAllConstructors
                runCatching {
                    field.isAccessible = true
                    field.setFloat(target, speed)
                }.onFailure { e -> Log.d("LongPressSpeed: set failed $e") }
            }
            Log.d("LongPressSpeed: hooked ${clazz.name}")
        }

        // 9.8~9.22：旧版 onLongPress lambda；9.23+ 仍保留该旧类，同时新增 theseus2 实现
        sequenceOf(
            "com.bilibili.ship.theseus.united.player.TripleSpeedService\$runOldTripleSpeed\$1\$listener\$1\$onLongPress\$1",
            "com.bilibili.ship.theseus.united.player.TripleSpeedService\$runOldTripleSpeed\$1\$listener\$1",
            "com.bilibili.ship.theseus2.united.player.TripleSpeedService\$beginTemporarySpeed\$1",
            "com.bilibili.ship.theseus2.united.player.TripleSpeedService\$beginTemporarySpeed\$1\$1"
        ).forEach { name ->
            runCatching {
                (name from mClassLoader)?.let { hookSpeedLambda(it) }
            }.onFailure { e -> Log.d("LongPressSpeed: skip $name: $e") }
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
