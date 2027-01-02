package dev.waveflow.android

internal class DecoderTrial(mode: String?) {
    private val choice = when (mode) {
        null, "saved" -> null
        "direct" -> QualityChoice.HARDWARE
        "copy" -> QualityChoice.COMPATIBLE
        "cpu" -> QualityChoice.SOFTWARE
        "auto" -> QualityChoice.AUTO
        else -> error("Unknown decoder mode")
    }

    val requested get() = choice?.name ?: "saved"

    fun handoff(app: WaveFlowApp): VersionHandoff? = choice?.let {
        VersionHandoff(0, 0, false, 1.0, app.preferences.quality.with(QualityField.DECODER, it), false)
    }

    fun matches(actual: String): Boolean = when (choice) {
        QualityChoice.HARDWARE -> actual == "mediacodec"
        QualityChoice.COMPATIBLE -> actual == "mediacodec-copy"
        QualityChoice.SOFTWARE -> actual == "CPU"
        else -> true
    }
}
