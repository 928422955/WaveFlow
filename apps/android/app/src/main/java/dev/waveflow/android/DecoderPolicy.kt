package dev.waveflow.android

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.view.Display

private val hardware by lazy {
    try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.isHardwareAccelerated }
            .flatMap { it.supportedTypes.toList() }.toSet()
    } catch (_: RuntimeException) {
        emptySet()
    }
}

/** 区分音轨编码和最终设备输出，不把 E-AC-3 或 TrueHD 误标为全景声。 */
internal fun audioCodecLabel(codec: String): String = when (codec.lowercase()) {
    "ac3", "ac-3" -> "Dolby Digital"
    "eac3", "e-ac-3" -> "Dolby Digital Plus"
    "truehd" -> "Dolby TrueHD"
    else -> codec
}

/** 只允许系统报告的硬解格式；分辨率和 profile 再由解码器检查。 */
internal fun supportedCodecs(types: Set<String>): String = listOfNotNull(
    "h264".takeIf { "video/avc" in types },
    "hevc".takeIf { "video/hevc" in types },
    "vp9".takeIf { "video/x-vnd.on2.vp9" in types },
    "vp8".takeIf { "video/x-vnd.on2.vp8" in types },
    "av1".takeIf { "video/av01" in types },
    "mpeg2video".takeIf { "video/mpeg2" in types },
).joinToString(",")

/** 在线按约四秒原片预读，限制峰值，低内存机型不扩容。 */
internal fun readAheadMiB(bytes: Long, seconds: Int, lowRam: Boolean): Int {
    if (lowRam) { return 12 }
    if (seconds <= 0 || bytes <= 0) { return 24 }
    return kotlin.math.ceil(bytes.toDouble() / seconds / 262144).toInt().coerceIn(12, 64)
}

internal class DecoderPolicy(context: Context) {
    val codecs = supportedCodecs(hardware)
    val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice != false
    val hdr = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.isHdr == true
}
