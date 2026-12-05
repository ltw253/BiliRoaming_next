package me.iacn.biliroaming.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri

/**
 * 从用户选择的图片中提取一个适合作为 Material 3 主色的颜色。
 *
 * 思路：
 * 1. 按限制尺寸解码（避免大图 OOM）；
 * 2. 采样像素，过滤近黑/近白/低饱和色；
 * 3. 按「饱和度 × 明度」加权统计量化后的颜色，取权重最高的桶；
 * 4. 把结果调整到适合做主色的范围（饱和度、亮度），深色模式用更亮的基色。
 */
object ImageColorExtractor {

    fun extract(context: Context, uri: Uri, dark: Boolean): Int? {
        val bitmap = decodeScaled(context, uri) ?: return null
        return try {
            val color = dominantColor(bitmap) ?: return null
            normalize(color, dark)
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeScaled(context: Context, uri: Uri): Bitmap? = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxSide = 256
        var sample = 1
        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }.getOrNull()

    private fun dominantColor(bitmap: Bitmap): Int? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val step = (width * height / 4096).coerceAtLeast(1).let { (it * 2) / 3 + 1 }
        // 量化到 16 级/通道：键值 -> 加权计数
        val buckets = HashMap<Int, Double>()
        val hsv = FloatArray(3)
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val pixel = bitmap.getPixel(x, y)
                Color.colorToHSV(pixel, hsv)
                val saturation = hsv[1]
                val value = hsv[2]
                if (value > 0.10f && value < 0.97f && saturation > 0.18f) {
                    val key = (Color.red(pixel) / 32 shl 10) or
                            (Color.green(pixel) / 32 shl 5) or
                            (Color.blue(pixel) / 32)
                    val weight = (0.25 + saturation) * (0.35 + value)
                    buckets[key] = (buckets[key] ?: 0.0) + weight
                }
                x += step
            }
            y += step
        }
        if (buckets.isEmpty()) {
            // 退化：整张图平均色
            return averageColor(bitmap)
        }
        // 取权重最高的桶，并用同桶像素平均得到更准确的颜色
        val bestKey = buckets.maxByOrNull { it.value }?.key ?: return averageColor(bitmap)
        var r = 0L
        var g = 0L
        var b = 0L
        var count = 0L
        y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val pixel = bitmap.getPixel(x, y)
                val key = (Color.red(pixel) / 32 shl 10) or
                        (Color.green(pixel) / 32 shl 5) or
                        (Color.blue(pixel) / 32)
                if (key == bestKey) {
                    r += Color.red(pixel)
                    g += Color.green(pixel)
                    b += Color.blue(pixel)
                    count++
                }
                x += step
            }
            y += step
        }
        if (count == 0L) return averageColor(bitmap)
        return Color.rgb((r / count).toInt(), (g / count).toInt(), (b / count).toInt())
    }

    private fun averageColor(bitmap: Bitmap): Int {
        var r = 0L
        var g = 0L
        var b = 0L
        var count = 0L
        val step = ((bitmap.width * bitmap.height) / 1024).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                r += Color.red(pixel)
                g += Color.green(pixel)
                b += Color.blue(pixel)
                count++
                x += step
            }
            y += step
        }
        if (count == 0L) return Color.GRAY
        return Color.rgb((r / count).toInt(), (g / count).toInt(), (b / count).toInt())
    }

    /** 调整饱和度和亮度，保证主色在深色/浅色主题下都有足够对比度。 */
    private fun normalize(color: Int, dark: Boolean): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[1] = hsv[1].coerceIn(0.35f, 0.75f)
        hsv[2] = if (dark) hsv[2].coerceIn(0.55f, 0.85f) else hsv[2].coerceIn(0.45f, 0.80f)
        return Color.HSVToColor(hsv)
    }
}
