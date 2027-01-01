package dev.waveflow.android

import android.content.Context
import android.text.format.Formatter
import dev.jdtech.mpv.MPVLib
import java.util.Locale

/** 只在用户打开信息面板时读取当前文件的真实解码属性，不根据扩展名猜测。 */
internal fun LocalPlayer.mediaRows(
    context: Context, engine: MPVLib, firstFrameMs: Long?, openedAt: Long, stalls: Int,
    rebufferMs: Long, budget: ReadBudget?,
): List<Pair<Int, String>> {
    if (closed || !loaded || closing) {
        return emptyList()
    }
    val rows = mutableListOf<Pair<Int, String>>()
    val width = engine.getPropertyInt("video-params/w")
    val height = engine.getPropertyInt("video-params/h")
    if (width != null && height != null) {
        rows.add(R.string.resolution to "$width × $height")
    }
    val profile = engine.getPropertyInt("current-tracks/video/dolby-vision-profile")
    val matrix = engine.getPropertyString("video-params/colormatrix")
    val range = when {
        profile != null && profile > 0 -> "Dolby Vision · P$profile"
        matrix == "dolbyvision" -> "Dolby Vision"
        else -> when (engine.getPropertyString("video-params/gamma")) {
            "pq" -> "HDR · PQ"
            "hlg" -> "HDR · HLG"
            else -> null
        }
    }
    if (range != null) {
        rows.add(R.string.dynamic_range to range)
    }
    rows.add(R.string.quality_display to displayFormats)
    rows.add(R.string.quality_output_range to outputHdr)
    val target = engine.getPropertyString("options/target-trc")
    if (target == "bt.1886") {
        rows.add(R.string.quality_mapping to "SDR · BT.709")
    }
    val fields = listOf(
        R.string.file_format to "file-format",
        R.string.video_codec to "video-format",
        R.string.audio_codec to "audio-codec-name",
        R.string.audio_output to "audio-out-params/hr-channels",
        R.string.decode_type to "hwdec-current",
    )
    for ((label, property) in fields) {
        val value = engine.getPropertyString(property)?.takeIf { it.isNotBlank() } ?: continue
        val text = when {
            property == "hwdec-current" && value == "no" -> "CPU"
            property == "audio-codec-name" -> audioCodecLabel(value)
            property == "audio-out-params/hr-channels" -> {
                val format = engine.getPropertyString("audio-out-params/format").orEmpty()
                when {
                    format.startsWith("spdif") -> "$value · S/PDIF"
                    format.removeSuffix("p") in setOf("u8", "s16", "s32", "s64", "float", "double") -> "$value · PCM"
                    else -> value
                }
            }
            else -> value
        }
        rows.add(label to text)
    }
    audio.firstOrNull { it.selected }?.let { track ->
        val description = listOf(track.name, track.attributes).filter { it.isNotBlank() }.joinToString(" · ")
        if (description.isNotBlank()) {
            rows.add(R.string.audio_track to description)
        }
    }
    if (subtitlesEnabled) {
        val captions = subtitles.filter { it.selected || it.id == secondaryId }.map { track ->
            listOf(track.name, track.codec).filter { it.isNotBlank() }.joinToString(" · ")
        }
        if (captions.isNotEmpty()) {
            rows.add(R.string.subtitle_track to captions.joinToString("\n"))
        }
    }
    engine.getPropertyDouble("container-fps")?.takeIf { it.isFinite() && it > 0 }?.let {
        rows.add(R.string.frame_rate to String.format(Locale.ROOT, "%.3f fps", it))
    }
    engine.getPropertyString("file-size")?.toLongOrNull()?.takeIf { it > 0 }?.let {
        rows.add(R.string.file_size to Formatter.formatFileSize(context, it))
    }
    if (duration > 0) {
        rows.add(R.string.media_duration to clock(duration))
    }
    val dropped = engine.getPropertyInt("frame-drop-count")
    val skipped = engine.getPropertyInt("decoder-frame-drop-count")
    if (dropped != null || skipped != null) {
        rows.add(R.string.frame_drops to ((dropped ?: 0) + (skipped ?: 0)).toString())
    }
    firstFrameMs?.let { rows.add(R.string.first_frame_time to "$it ms") }
    seekMs?.let { rows.add(R.string.seek_time to "$it ms") }
    engine.getPropertyDouble("video-bitrate")?.takeIf { it.isFinite() && it > 0 }?.let {
        rows.add(R.string.video_rate to String.format(Locale.ROOT, "%.1f Mbps", it / 1_000_000))
    }
    input?.let { input ->
        if (!transcoding) {
            input.resolutionMs?.let { rows.add(R.string.resolve_stream to "$it ms") }
            input.rangeTimeMs?.let { rows.add(R.string.range_time to "$it ms") }
            val firstRead = input.firstReadAt - openedAt
            if (openedAt > 0 && firstRead in 0..(firstFrameMs ?: Long.MAX_VALUE)) {
                rows.add(R.string.first_stream_data to "$firstRead ms")
            }
        }
        engine.getPropertyDouble("demuxer-cache-duration")?.takeIf { it.isFinite() && it >= 0 }?.let {
            rows.add(R.string.stream_ahead to String.format(Locale.ROOT, "%.1f s", it / speed))
        }
        rows.add(R.string.stream_stalls to stalls.toString())
        rows.add(R.string.rebuffer_time to String.format(Locale.ROOT, "%.1f s", rebufferMs / 1000.0))
        budget?.let { rows.add(R.string.quality_cache to "${it.mib} MiB · ${it.seconds} s") }
    }
    return rows
}
