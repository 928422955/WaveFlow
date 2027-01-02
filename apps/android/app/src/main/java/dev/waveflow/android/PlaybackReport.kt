package dev.waveflow.android

internal fun playbackReport(sample: PlayerSample?, rows: List<Pair<Int, String>>): String = buildString {
    appendLine("WaveFlow Android")
    val keys = mapOf(
        R.string.resolve_stream to "resolve", R.string.range_time to "range",
        R.string.first_stream_data to "firstRead", R.string.first_frame_time to "firstFrame",
        R.string.seek_time to "seek", R.string.resolution to "video", R.string.stream_read_rate to "read",
        R.string.video_rate to "bitrate", R.string.stream_ahead to "ahead", R.string.quality_cache to "cache",
    )
    val metric = Regex("""[0-9. ×·]{1,28}(?:ms|Mbps|s|MiB · [0-9]+ s)?""")
    for ((label, value) in rows) {
        val key = keys[label] ?: continue
        if (metric.matches(value)) {
            appendLine("$key=$value")
        }
    }
    sample?.let {
        val decoder = it.decoder.takeIf { name -> name in setOf("CPU", "mediacodec", "mediacodec-copy") } ?: "—"
        appendLine("decoder=$decoder drops=${it.decoderDrops}/${it.outputDrops}")
        appendLine("stalls=${it.stalls} waitMs=${it.rebufferMs}")
        it.syncMs?.let { offset -> appendLine("avSyncMs=$offset") }
    }
}
