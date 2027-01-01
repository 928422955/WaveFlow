package dev.waveflow.android

import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class DisplayModeRate(
    val id: Int,
    val width: Int,
    val height: Int,
    val refreshRate: Double,
)

/** 优先匹配影片帧率的整数倍，避免 24p 在 60 Hz 上出现 3:2 抖动。 */
internal fun matchDisplayMode(modes: List<DisplayModeRate>, fps: Double): DisplayModeRate? {
    if (!fps.isFinite() || fps <= 0.0) {
        return null
    }
    var best: DisplayModeRate? = null
    var bestError = Double.MAX_VALUE
    for (mode in modes) {
        if (!mode.refreshRate.isFinite() || mode.refreshRate <= 0.0) {
            continue
        }
        val ratio = mode.refreshRate / fps
        val multiple = ratio.roundToInt()
        if (multiple < 1) {
            continue
        }
        val error = abs(ratio - multiple)
        if (error > 0.02) {
            continue
        }
        val better = error < bestError - 0.0005
        val quieter = abs(error - bestError) <= 0.0005 && mode.refreshRate < (best?.refreshRate ?: Double.MAX_VALUE)
        if (best == null || better || quieter) {
            best = mode
            bestError = error
        }
    }
    return best
}

/** 把 libmpv 的色彩传递曲线归一成界面上可读的动态范围名称。 */
internal fun outputTransfer(gamma: String?): String = when (gamma?.trim()?.lowercase()) {
    "pq", "smpte2084", "st2084" -> "PQ"
    "hlg", "arib-std-b67" -> "HLG"
    "bt.1886", "srgb", "bt.709", "gamma2.2", "gamma2.4" -> "SDR"
    else -> "—"
}

internal fun dynamicRangeLabel(gamma: String?, dolbyProfile: Int?): String {
    if (dolbyProfile != null && dolbyProfile > 0) {
        return "Dolby Vision P$dolbyProfile"
    }
    val value = gamma?.trim()?.lowercase()
    return when {
        value != null && (value == "pq" || value.endsWith("2084")) -> "HDR10"
        value == "hlg" || value == "arib-std-b67" -> "HLG"
        else -> "SDR"
    }
}

internal fun String?.isHdrGamma(): Boolean {
    val value = this?.trim()?.lowercase() ?: return false
    return value == "pq" || value.endsWith("2084") || value == "hlg" || value == "arib-std-b67"
}

internal class PlaybackDisplay(private val activity: MainActivity) {
    private val window get() = activity.window
    private val displayManager get() = activity.getSystemService(DisplayManager::class.java)
    private var originalDisplayModeId: Int? = null
    private var appliedDisplayModeId: Int? = null

    /** 只在当前播放窗口内匹配影片帧率，退出播放或关闭开关时恢复系统原模式。 */
    fun sync(current: LocalPlayer, fps: Double?, enabled: Boolean) {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val modes = display.supportedModes.map { mode ->
            DisplayModeRate(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate.toDouble())
        }
        val best = if (enabled) { matchDisplayMode(modes, fps ?: 0.0) } else { null }
        if (best == null) {
            restore(current)
            current.noteDisplayRefresh(display.mode?.refreshRate?.toDouble() ?: display.refreshRate.toDouble())
            return
        }
        if (appliedDisplayModeId == best.id && window.attributes.preferredDisplayModeId == best.id) {
            current.noteDisplayRefresh(best.refreshRate)
            return
        }
        if (originalDisplayModeId == null) {
            originalDisplayModeId = window.attributes.preferredDisplayModeId
        }
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.id }
        appliedDisplayModeId = best.id
        current.noteDisplayRefresh(best.refreshRate)
    }

    fun restore(player: LocalPlayer?) {
        val original = originalDisplayModeId ?: return
        if (window.attributes.preferredDisplayModeId != original) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = original }
        }
        originalDisplayModeId = null
        appliedDisplayModeId = null
        player?.noteDisplayRefresh(
            displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate?.toDouble(),
        )
    }

}
