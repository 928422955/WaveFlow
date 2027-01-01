package dev.waveflow.android

import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.jdtech.mpv.MPVLib

internal class PlayerOutput(
    private val player: LocalPlayer,
    private val app: WaveFlowApp,
    private val engine: MPVLib,
    private val policy: DecoderPolicy,
    handoff: VersionHandoff?,
) {
    private val closed get() = player.closed
    private val closing get() = player.closing
    private val loaded get() = player.loaded
    private val audio get() = player.audio
    private val display = app.getSystemService(DisplayManager::class.java)
        ?.getDisplay(Display.DEFAULT_DISPLAY)
    var softwareOnly = false
    var quality by mutableStateOf(handoff?.quality ?: app.preferences.quality)
        private set
    val displayFormats get() = policy.formats
    val hardwareAvailable get() = policy.codecs.isNotEmpty()
    val hdrDisplay get() = policy.hdr
    var videoFps by mutableStateOf<Double?>(null)
        private set
    var displayRefreshRate by mutableDoubleStateOf((display?.refreshRate ?: 0f).toDouble())
        private set
    var sourceHdr by mutableStateOf("—")
        private set
    var outputHdr by mutableStateOf("—")
        private set
    var activeDecoder by mutableStateOf("")
        private set
    var matchRefreshRate by mutableStateOf(app.preferences.matchRefreshRate)
        private set

    fun configure() {
        if (hardwareAvailable) {
            engine.setOptionString("hwdec-codecs", policy.codecs)
            engine.setOptionString("hwdec-software-fallback", "yes")
        }
        val decoder = quality.decoder(hardwareAvailable)
        softwareOnly = decoder == "no" || engine.setOptionString("hwdec", decoder) < 0
        if (softwareOnly) {
            engine.setOptionString("hwdec", "no")
        }
        for ((key, value) in quality.picture(policy.hdr) + quality.sound()) {
            engine.setOptionString(key, value)
        }
    }

    fun restoreDolby() {
        if (quality[QualityField.DOLBY] == QualityChoice.BASE &&
            !adjustQuality(QualityField.DOLBY, QualityChoice.BASE)) {
            quality = quality.with(QualityField.DOLBY, QualityChoice.AUTO)
        }
    }

    /** 只写发生变化的选项；失败时恢复旧值，不重建播放器或重载轨道。 */
    fun adjustQuality(field: QualityField, choice: QualityChoice): Boolean {
        if (closed || closing || !loaded || field == QualityField.SOURCE || choice !in field.choices) {
            return false
        }
        val updated = quality.with(field, choice)
        val changes = when (field) {
            QualityField.DECODER -> {
                if (!hardwareAvailable && choice in listOf(QualityChoice.HARDWARE, QualityChoice.COMPATIBLE)) {
                    return false
                }
                mapOf("hwdec" to updated.decoder(hardwareAvailable))
            }
            QualityField.DOLBY -> {
                val filter = updated.videoFilter(dolbyProfile())
                if (choice == QualityChoice.BASE && filter.isEmpty()) {
                    return false
                }
                mapOf("vf" to filter)
            }
            QualityField.SOUND -> updated.sound()
            else -> updated.picture(policy.hdr)
        }
        val previous = mutableMapOf<String, String>()
        for ((key, value) in changes) {
            val option = "options/$key"
            val old = engine.getPropertyString(option)
            if (old == value) {
                continue
            }
            if (old != null) {
                previous[option] = old
                engine.setPropertyString(option, value)
            }
            val accepted = when (key) {
                "ad-lavc-ac3drc" -> engine.getPropertyDouble(option) == value.toDouble()
                else -> engine.getPropertyString(option) == value
            }
            if (old == null || !accepted) {
                for ((name, saved) in previous) {
                    engine.setPropertyString(name, saved)
                }
                return false
            }
        }
        if (field == QualityField.DECODER) {
            softwareOnly = updated.decoder(hardwareAvailable) == "no"
        }
        quality = updated
        refreshOutputStatus()
        return true
    }

    private fun dolbyProfile(): Int? = engine.getPropertyInt("current-tracks/video/dolby-vision-profile")

    /** 刷新率开关只影响当前窗口，退出播放时由 Activity 恢复系统原模式。 */
    fun applyRefreshMatch(enabled: Boolean) {
        matchRefreshRate = enabled
        app.preferences.allowRefreshMatch(enabled)
    }

    internal fun noteDisplayRefresh(rate: Double?) {
        if (rate != null && rate.isFinite() && rate > 0.0) {
            displayRefreshRate = rate
        }
    }

    /** 读取实际解码与输出状态，不把菜单选项当作已经生效的画质结果。 */
    fun refreshOutputStatus() {
        if (closed) {
            return
        }
        val fps = engine.getPropertyDouble("container-fps") ?: engine.getPropertyDouble("estimated-vf-fps")
        if (fps != null && fps.isFinite() && fps > 0.0) {
            videoFps = fps
        }
        val profile = engine.getPropertyInt("current-tracks/video/dolby-vision-profile")
        val sourceGamma = engine.getPropertyString("video-params/gamma")
        sourceHdr = if (sourceGamma.isNullOrBlank() && (profile ?: 0) <= 0) { "—" } else {
            dynamicRangeLabel(sourceGamma, profile)
        }
        outputHdr = outputTransfer(engine.getPropertyString("video-out-params/gamma"))
        val decoder = engine.getPropertyString("hwdec-current")
        activeDecoder = when {
            decoder.isNullOrBlank() -> if (softwareOnly) { "software" } else { "auto" }
            decoder == "no" -> "software"
            else -> decoder
        }
    }

    /** 区分本次可用选项和下次播放偏好，避免不支持的音轨被标成已增强。 */
    fun allowsChoice(choice: QualityChoice): Boolean {
        if (closed || closing || !loaded) {
            return false
        }
        return when (choice) {
            QualityChoice.HARDWARE, QualityChoice.COMPATIBLE -> hardwareAvailable
            QualityChoice.BASE -> dolbyProfile() in listOf(7, 8)
            QualityChoice.NIGHT -> audio.any { it.selected && it.codec in listOf("AC3", "EAC3") }
            QualityChoice.LEVEL -> engine.getPropertyDouble("current-tracks/audio/replaygain-track-gain") != null
            else -> true
        }
    }

    fun activeChoice(field: QualityField): QualityChoice {
        val selected = quality[field]
        if (allowsChoice(selected)) {
            return selected
        }
        return field.choices.first()
    }
}
