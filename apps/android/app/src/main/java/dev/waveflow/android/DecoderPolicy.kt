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

/** 按实际观看时间留六秒余量；低内存机型和慢放不额外扩容。 */
internal fun readAheadSeconds(speed: Double, lowRam: Boolean): Int =
    if (lowRam) { 4 } else { kotlin.math.ceil(6 * speed.coerceIn(1.0, 3.0)).toInt() }

/** 按平均码率折算压缩包预算，限制高码率片源的内存峰值。 */
internal fun readAheadMiB(bytes: Long, seconds: Int, lowRam: Boolean, speed: Double = 1.0,
    ahead: Int = readAheadSeconds(speed, lowRam)): Int {
    if (lowRam) { return 12 }
    if (seconds <= 0 || bytes <= 0) { return 24 }
    val required = bytes.toDouble() / seconds * ahead / (1024 * 1024)
    return kotlin.math.ceil(required).toInt().coerceIn(12, 96)
}

internal fun unconfirmedEnd(position: Int, previous: Int, duration: Int, interrupted: Boolean, playing: Boolean): Boolean {
    if (duration <= 0 || position < (duration - 2).coerceAtLeast(1)) {
        return false
    }
    return interrupted || (playing && position - previous > 5)
}

internal data class ReadBudget(val seconds: Int, val mib: Int, val waitSeconds: Int)

internal class StreamMeter {
    private var bytes = 0L
    private var nanos = 0L
    @Volatile private var rate = 0.0
    @Volatile private var measuredAt = 0L

    fun add(count: Int, elapsedNanos: Long, now: Long) {
        if (count <= 0 || elapsedNanos <= 0L) {
            return
        }
        bytes += count
        nanos += elapsedNanos
        if (bytes < 512 * 1024 && nanos < 500_000_000L) {
            return
        }
        val sample = bytes * 1_000_000_000.0 / nanos
        rate = bytesPerSecond(now)?.let { it * 0.4 + sample * 0.6 } ?: sample
        measuredAt = now
        bytes = 0
        nanos = 0
    }

    fun bytesPerSecond(now: Long): Double? = rate.takeIf { it > 0 && now - measuredAt in 0L..12_000L }
}

internal class BufferPressure {
    private var lastStall: Long? = null
    private var repeated = false

    /** 连续卡顿才扩容；稳定播放一分钟后恢复，内存紧张时直接缩减。 */
    fun budget(now: Long, bytes: Long, duration: Int, rate: Double, lowRam: Boolean, limit: Int,
        stall: Boolean = false, throughput: Double? = null, videoBitsPerSecond: Double? = null): ReadBudget {
        val previous = lastStall
        if (stall) {
            repeated = previous != null && now - previous <= 30_000L
            lastStall = now
        }
        val recent = lastStall?.let { now - it < 60_000L } == true
        val average = if (duration > 0 && bytes > 0) { bytes.toDouble() / duration } else { 0.0 }
        val live = videoBitsPerSecond?.takeIf { it.isFinite() && it > 0.0 }?.div(8.0) ?: 0.0
        val demand = maxOf(average, live)
        val tight = throughput != null && throughput > 0 && throughput < demand * rate * 1.3
        val boosted = (tight || ((repeated || rate >= 1.9) && recent)) && !lowRam && limit >= 24
        val ahead = readAheadSeconds(rate, lowRam) * if (boosted) { 2 } else { 1 }
        val nominal = readAheadMiB(bytes, duration, lowRam, rate, ahead)
        val peak = if (lowRam) { 0 } else { readAheadMiB(demand.toLong(), 1, false, rate, ahead) }
        val size = maxOf(nominal, peak).coerceAtMost(limit)
        return ReadBudget(ahead, size, if (boosted && recent) { 4 } else { 2 })
    }
}

internal class DecoderPolicy(context: Context) {
    val codecs = supportedCodecs(hardware)
    private val manager = context.getSystemService(ActivityManager::class.java)
    val lowRam = manager?.isLowRamDevice != false
    private val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
    val hdr = display?.isHdr == true
    @Suppress("DEPRECATION")
    val formats = display?.hdrCapabilities?.supportedHdrTypes.orEmptyFormats()

    /** 不动用系统低内存保留区，压缩包最多占剩余可用内存的八分之一。 */
    fun memoryLimit(): Int {
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        if (info.lowMemory || lowRam) {
            return 12
        }
        return ((info.availMem - info.threshold) / (8 * 1024 * 1024)).coerceIn(12L, 96L).toInt()
    }
}

private fun IntArray?.orEmptyFormats(): String = this?.asList()?.mapNotNull { type ->
    when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        else -> null
    }
}?.joinToString(" · ")?.takeIf { it.isNotBlank() } ?: "SDR"
