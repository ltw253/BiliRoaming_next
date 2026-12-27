package me.iacn.biliroaming.utils

import java.util.Locale

internal object TimePoint {
    private val pattern = Regex("""(?<![\d:：])(?:(\d{1,2})[:：])?(\d{1,3})[:：]([0-5]\d)(?![\d:：])""")

    fun extract(text: CharSequence, duration: Int): List<Int> {
        if (duration <= 0) return emptyList()
        return pattern.findAll(text).mapNotNull {
            val (hours, minutes, seconds) = it.destructured
            if (hours.isNotEmpty() && minutes.toInt() >= 60) return@mapNotNull null
            val ms = ((hours.toIntOrNull() ?: 0) * 3600 + minutes.toInt() * 60 + seconds.toInt()) * 1000
            ms.takeIf { value -> value < duration }
        }.distinct().take(32).toList()
    }

    fun label(ms: Int): String {
        val sec = ms / 1000
        return if (sec < 3600) String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60)
        else String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    }
}
