package dev.waveflow.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.util.Locale

internal enum class CaptionLanguage(val label: Int) {
    SYSTEM(R.string.caption_system),
    SIMPLE(R.string.caption_simple),
    TRADITIONAL(R.string.caption_traditional),
    ENGLISH(R.string.caption_english),
    BILINGUAL(R.string.caption_bilingual),
    OFF(R.string.caption_disabled);

    /** 跟随界面语言区分简繁；未提供匹配规则时沿用英文排序。 */
    fun preferred(locale: Locale): Int = when {
        this != SYSTEM -> label
        locale.language != "zh" -> ENGLISH.label
        locale.country in listOf("TW", "HK", "MO") || locale.script == "Hant" -> TRADITIONAL.label
        else -> SIMPLE.label
    }
}

internal enum class CaptionSize(val label: Int, val percent: Int) {
    SMALL(R.string.caption_small, 80),
    NORMAL(R.string.caption_normal, 100),
    LARGE(R.string.caption_large, 120),
}

internal data class GestureOptions(
    val rewind: Int = 10,
    val forward: Int = 10,
    val holdRate: Double = 2.0,
) {
    companion object {
        val steps = listOf(5, 10, 15, 30)
        val rates = listOf(1.5, 2.0, 2.5, 3.0)
    }

    /** 过滤旧版本遗留的无效选项，保留其余有效选择。 */
    fun validated(): GestureOptions = GestureOptions(
        rewind.takeIf { it in steps } ?: 10,
        forward.takeIf { it in steps } ?: 10,
        holdRate.takeIf { it in rates } ?: 2.0,
    )
}

internal class PlaybackPreferences(context: Context) {
    private val store = context.getSharedPreferences("playback_options", Context.MODE_PRIVATE)
    private val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    var captionSize by mutableStateOf(history.getInt("subtitle-size", 100).let { percent ->
        CaptionSize.entries.minBy { kotlin.math.abs(it.percent - percent) }
    })
        private set
    var language by mutableStateOf(
        CaptionLanguage.entries.find { it.name == store.getString("language", null) }
            ?: CaptionLanguage.SYSTEM,
    )
        private set
    var online by mutableStateOf(store.getBoolean("online", false))
        private set
    var sync by mutableStateOf(store.getBoolean("sync", false))
        private set

    var autoplay by mutableStateOf(store.getBoolean("autoplay", false))
        private set

    var gestures by mutableStateOf(
        GestureOptions(
            store.getInt("rewind-seconds", 10),
            store.getInt("forward-seconds", 10),
            store.getFloat("hold-rate", 2f).toDouble(),
        ).validated(),
    )
        private set

    /** 手势配置跨影片生效，不覆盖按季保存的常规倍速。 */
    fun changeGestures(options: GestureOptions) {
        val updated = options.validated()
        if (gestures == updated) {
            return
        }
        gestures = updated
        store.edit {
            putInt("rewind-seconds", updated.rewind)
            putInt("forward-seconds", updated.forward)
            putFloat("hold-rate", updated.holdRate.toFloat())
        }
    }

    /** 连播只在已确认的播放场景生效，不自动下载或越过缺集。 */
    fun allowNext(enabled: Boolean) {
        autoplay = enabled
        store.edit { putBoolean("autoplay", enabled) }
    }

    /** 只修改全局文字字幕字号，不覆盖影片或整季已保存的微调值。 */
    fun resizeCaptions(size: CaptionSize) {
        captionSize = size
        history.edit { putInt("subtitle-size", size.percent) }
    }

    /** 只影响没有手动选择的影片。 */
    fun prefer(choice: CaptionLanguage) {
        language = choice
        store.edit { putString("language", choice.name) }
    }

    /** 联网补字幕独立授权，不随语种选择自动开启。 */
    fun allowSearch(enabled: Boolean) {
        online = enabled
        store.edit { putBoolean("online", enabled) }
    }

    /** 关闭后保留待同步记录，仍可从来源手动提交。 */
    fun allowSync(enabled: Boolean) {
        sync = enabled
        store.edit { putBoolean("sync", enabled) }
    }
}
