package dev.waveflow.android

import dev.jdtech.mpv.MPVLib

internal fun LocalPlayer.configurePlayback(
    engine: MPVLib, output: PlayerOutput, policy: DecoderPolicy, seekTarget: Int,
) {
    engine.requestLogMessages("no")
    engine.setOptionString("config", "no")
    engine.setOptionString("idle", "yes")
    engine.setOptionString("force-window", "no")
    engine.setOptionString("vo", "gpu")
    engine.setOptionString("gpu-context", "android")
    output.configure()
    if (paused) {
        engine.setOptionString("pause", "yes")
    }
    engine.setOptionString("ao", "audiotrack,opensles")
    engine.setOptionString("audio-delay", (audioDelay / 10.0).toString())
    engine.setOptionString("sub-ass-override", "scale")
    engine.setOptionString("sub-auto", "no")
    engine.setOptionString("sub-use-margins", "no")
    engine.setOptionString("sub-scale-with-window", "no")
    engine.setOptionString("sub-color", captionPreset.color)
    engine.setOptionString("sub-outline-size", captionPreset.outline)
    engine.setOptionString("sub-font", captionPreset.font)
    engine.setOptionString("sub-bold", if (captionPreset.bold) { "yes" } else { "no" })
    engine.setOptionString("sub-scale", (subtitleSize / 100.0).toString())
    engine.setOptionString("sub-pos", (100 - subtitleRaise).toString())
    engine.setOptionString("secondary-sub-scale", (secondarySize / 100.0).toString())
    engine.setOptionString("secondary-sub-pos", secondaryPosition.toString())
    engine.setOptionString("speed", speed.toString())
    engine.setOptionString("video-aspect-override", framing.ratio?.toString() ?: "no")
    engine.setOptionString("start", seekTarget.toString())
    if (online) {
        when (preferredLanguage) {
            R.string.caption_simple -> engine.setOptionString("slang", "zh-Hans,chs,zh,chi,zho")
            R.string.caption_traditional -> engine.setOptionString("slang", "zh-Hant,cht,zh,chi,zho")
            R.string.caption_english -> engine.setOptionString("slang", "en,eng")
        }
        engine.setOptionString("cache", "yes")
        engine.setOptionString("cache-on-disk", "no")
        engine.setOptionString("cache-secs", readAheadSeconds(speed, policy.lowRam).toString())
        engine.setOptionString("cache-pause-initial", "no")
        engine.setOptionString("cache-pause-wait", "2")
        engine.setOptionString("demuxer-max-bytes", "${minOf(48, policy.memoryLimit())}MiB")
        val rewind = if (policy.lowRam) { 2 } else { (policy.memoryLimit() / 8).coerceIn(2, 12) }
        engine.setOptionString("demuxer-max-back-bytes", "${rewind}MiB")
        engine.setOptionString("demuxer-seekable-cache", "yes")
    }
    engine.init()
    engine.addObserver(this)
    if (online) {
        engine.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
    }
    engine.observeProperty("seeking", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
    engine.observeProperty("dwidth", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    engine.observeProperty("dheight", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    engine.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    engine.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    engine.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
}
