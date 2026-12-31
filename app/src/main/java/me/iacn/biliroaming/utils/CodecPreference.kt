package me.iacn.biliroaming.utils

/** 模块设置中保存的编码偏好值，与 arrays.xml 中 video_codec_values / live_codec_values 对应。 */
internal const val VIDEO_CODEC_PREF_KEY = "video_codec"
internal const val LIVE_CODEC_PREF_KEY = "live_codec"
internal const val CODEC_PREF_DEFAULT = "default"

internal enum class CodecPreference(val value: String) {
    DEFAULT(CODEC_PREF_DEFAULT),
    H264("h264"),
    H265("h265"),
    AV1("av1");

    val isEnabled: Boolean get() = this != DEFAULT

    companion object {
        fun fromValue(value: String?): CodecPreference =
            entries.firstOrNull { it.value.equals(value, ignoreCase = true) } ?: DEFAULT
    }
}

internal fun videoCodecPreference(): CodecPreference =
    CodecPreference.fromValue(sPrefs.getString(VIDEO_CODEC_PREF_KEY, null))

internal fun liveCodecPreference(): CodecPreference =
    CodecPreference.fromValue(sPrefs.getString(LIVE_CODEC_PREF_KEY, null))

/**
 * 从 HLS 的 CODECS 字符串（如 "avc1.640028"、"hev1.1.6..."、"av01.0.08M..."）识别编码。
 */
internal fun codecPreferenceFromCodecsString(codecs: String?): CodecPreference? {
    val normalized = codecs?.lowercase() ?: return null
    return when {
        normalized.contains("av01") || normalized.contains("av1") -> CodecPreference.AV1
        normalized.contains("hev1") || normalized.contains("hvc1") ||
                normalized.contains("hevc") || normalized.contains("h265") -> CodecPreference.H265
        normalized.contains("avc1") || normalized.contains("avc") ||
                normalized.contains("h264") -> CodecPreference.H264
        else -> null
    }
}
