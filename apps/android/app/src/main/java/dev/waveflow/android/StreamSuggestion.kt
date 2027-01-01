package dev.waveflow.android

import uniffi.waveflow_mobile.StreamQuality

internal fun suggestedStream(
    profiles: List<StreamQuality>, bytesPerSecond: Double?, speed: Double, decoder: String,
    stalls: Int, decoderDrops: Int,
): StreamQuality? {
    if (bytesPerSecond == null || !bytesPerSecond.isFinite() || bytesPerSecond <= 0 ||
        !speed.isFinite() || speed <= 0 || profiles.size < 2) { return null }
    val margin = if (stalls > 0) { 0.60 } else { 0.78 }
    val budget = bytesPerSecond * 8.0 * margin / speed
    val software = decoder == "software" || decoderDrops >= 3
    return profiles.filter { profile ->
        val height = profile.resolution.lowercase().substringAfterLast('x').trim().removeSuffix("p").toIntOrNull()
        profile.bitrate > 0 && profile.bitrate <= budget && (!software || height != null && height <= 1080)
    }.maxByOrNull { it.bitrate }
}
