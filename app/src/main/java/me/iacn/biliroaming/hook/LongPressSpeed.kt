package me.iacn.biliroaming.hook

import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.getVersionCode
import me.iacn.biliroaming.utils.packageName
import me.iacn.biliroaming.utils.maxLongPressPercent
import me.iacn.biliroaming.utils.hookAfterAllConstructors
import me.iacn.biliroaming.utils.hookAfterMethod
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.sPrefs

class LongPressSpeed(cl: ClassLoader) : BaseHook(cl) {
    override fun startHook() {
        val percent = sPrefs.getInt("long_press_speed", 300)
        val pink923 = packageName == "tv.danmaku.bili" && getVersionCode(packageName) == 9230300
        // 高帧率限制解除后，300% 也需要显式覆盖宿主默认的 2 倍长按速度。
        val unlockHighFps = pink923 && sPrefs.getBoolean("unlock_high_fps_speed", false)
        if ((percent == 300 && !unlockHighFps) || percent !in 10..maxLongPressPercent) return
        val speed = percent / 100f

        // 9230300 的普通视频、theseus2 与竖屏入口也用这里的值生成提示。
        if (pink923) {
            for ((name, method, types) in listOf(
                Triple("bde2", "b", listOf("com.bilibili.lib.media.resource.MediaResource")),
                Triple("lwj0", "h", listOf("a8t2", "java.lang.Float"))
            )) {
                runCatching {
                    (name from mClassLoader)?.declaredMethods?.firstOrNull { m ->
                        m.name == method && m.returnType == Float::class.javaPrimitiveType &&
                            m.parameterTypes.map { it.name } == types
                    }?.hookAfterMethod { param -> if (!param.hasThrowable()) param.result = speed }
                }.onFailure { Log.e(it) }
            }
        }

        fun hookSpeedLambda(clazz: Class<*>) {
            clazz.hookAfterAllConstructors {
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
                    param.result = speed
                }
            }
        }
    }
}
