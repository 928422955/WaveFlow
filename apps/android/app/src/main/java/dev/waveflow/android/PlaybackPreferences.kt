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

internal enum class CaptionPreset(
    val label: Int,
    val color: String,
    val outline: String,
    val font: String,
    val bold: Boolean,
) {
    STANDARD(R.string.caption_preset_standard, "#FFFFFF", "2.5", "sans-serif", false),
    WARM(R.string.caption_preset_warm, "#FFE2A6", "2.5", "sans-serif", false),
    SERIF(R.string.caption_preset_serif, "#FFFFFF", "2.5", "serif", false),
    CONTRAST(R.string.caption_preset_contrast, "#FFFFFF", "3", "sans-serif", true),
}

internal enum class AudioLanguage(val label: Int, val tag: String) {
    ORIGINAL(R.string.audio_original, "original"),
    CHINESE(R.string.caption_chinese, "zh"),
    ENGLISH(R.string.caption_english, "en"),
    JAPANESE(R.string.audio_japanese, "ja"),
    KOREAN(R.string.audio_korean, "ko");

    /** 兼容常见三字母和带地区后缀的轨道标签，未知标签不强制改选。 */
    fun matches(language: String): Boolean {
        val value = language.trim().lowercase().replace('_', '-')
        if (this == ORIGINAL || value.isEmpty() || value == "und") {
            return false
        }
        val primary = value.substringBefore('-')
        return when (this) {
            ORIGINAL -> false
            CHINESE -> primary in setOf("zh", "chi", "zho", "cmn", "yue", "chs", "cht") ||
                value.startsWith("zh-")
            ENGLISH -> primary in setOf("en", "eng")
            JAPANESE -> primary in setOf("ja", "jpn")
            KOREAN -> primary in setOf("ko", "kor")
        }
    }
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
    var quality by mutableStateOf(PlaybackQuality(QualityField.entries.associateWith { field ->
        val saved = store.getString(field.key, null)
        field.choices.firstOrNull { it.name == saved } ?: field.choices.first()
    }))
        private set

    /** 只修改下次打开影片时的默认值。 */
    fun changeQuality(field: QualityField, choice: QualityChoice) {
        quality = quality.with(field, choice)
        store.edit { putString(field.key, choice.name) }
    }

    var captionSize by mutableStateOf(history.getInt("subtitle-size", 100).let { percent ->
        CaptionSize.entries.minBy { kotlin.math.abs(it.percent - percent) }
    })
        private set
    var captionPreset by mutableStateOf(
        CaptionPreset.entries.find { it.name == store.getString("caption-preset", null) }
            ?: CaptionPreset.STANDARD,
    )
        private set
    var language by mutableStateOf(
        CaptionLanguage.entries.find { it.name == store.getString("language", null) }
            ?: CaptionLanguage.SYSTEM,
    )
        private set
    var audioLanguage by mutableStateOf(
        AudioLanguage.entries.find { it.name == store.getString("audio-language", null) }
            ?: AudioLanguage.ORIGINAL,
    )
        private set
    var online by mutableStateOf(store.getBoolean("online", false))
        private set
    var sync by mutableStateOf(store.getBoolean("sync", false))
        private set
    var matchRefreshRate by mutableStateOf(store.getBoolean("match-refresh", false))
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

    /** 文字字幕预设只影响普通文本字幕，不覆盖 ASS 自带版式。 */
    fun styleCaptions(preset: CaptionPreset) {
        captionPreset = preset
        store.edit { putString("caption-preset", preset.name) }
    }

    /** 只影响没有手动选择的影片。 */
    fun prefer(choice: CaptionLanguage) {
        language = choice
        store.edit { putString("language", choice.name) }
    }

    /** 只在影片、整季都没有保存音轨时生效。 */
    fun preferAudio(language: AudioLanguage) {
        audioLanguage = language
        store.edit { putString("audio-language", language.name) }
    }

    /** 播放器内切换后立即作用于当前显示模式，并记住下次是否匹配。 */
    fun allowRefreshMatch(enabled: Boolean) {
        matchRefreshRate = enabled
        store.edit { putBoolean("match-refresh", enabled) }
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
