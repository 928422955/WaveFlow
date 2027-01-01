package dev.waveflow.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

internal class WatchPreferences(private val history: SharedPreferences, private val season: String?) {
    var replay by mutableStateOf(history.getBoolean("replay-after-break", false))
        private set
    var intro by mutableIntStateOf(season?.let { history.getInt("intro:$it", 0) } ?: 0)
        private set
    var credits by mutableIntStateOf(season?.let { history.getInt("credits:$it", 0) } ?: 0)
        private set

    fun toggleReplay() {
        replay = !replay
        history.edit { putBoolean("replay-after-break", replay) }
    }

    fun resume(position: Int, last: Long, now: Long): Int {
        if (!replay || last <= 0 || now - last < 300_000L || position < 6) {
            return position
        }
        return position - 5
    }

    fun mark(position: Int, duration: Int, ending: Boolean): Boolean {
        val key = season ?: return false
        val length = if (ending) { duration - position } else { position }
        if (length !in 2..900 || position !in 1 until duration ||
            (ending && position <= intro) || (!ending && position >= duration - credits)) {
            return false
        }
        if (ending) {
            credits = length
            history.edit { putInt("credits:$key", length) }
        } else {
            intro = length
            history.edit { putInt("intro:$key", length) }
        }
        return true
    }

    fun clear() {
        val key = season ?: return
        intro = 0
        credits = 0
        history.edit { remove("intro:$key"); remove("credits:$key") }
    }

    fun skips(markers: List<ChapterSkip>, duration: Int): List<ChapterSkip> = buildList {
        addAll(markers)
        if (intro in 2 until duration && markers.none { !it.credits || it.start < intro }) {
            add(ChapterSkip(0, intro, false))
        }
        val endStart = duration - credits
        if (credits >= 2 && endStart > intro && markers.none { it.credits || it.end > endStart }) {
            add(ChapterSkip(endStart, duration, true))
        }
    }
}

private val groupMark = Regex("""[\[【]([^\]】]{2,36})[\]】]""")
private val episodeNumber = Regex("""(?i)(?:s\d{1,2})?e\d{1,4}|第\d+集""")

private fun groupLabel(title: String): String =
    groupMark.findAll(title).map { it.groupValues[1].trim().lowercase() }
        .firstOrNull { !episodeNumber.containsMatchIn(it) && it.any(Char::isLetter) &&
            it !in setOf("ass", "srt", "chs", "cht", "简体", "繁体", "双语", "1080p", "2160p") }.orEmpty()

private fun languageTag(language: String): String {
    val tag = language.lowercase().trim().replace('_', '-').substringBefore('-')
    return when (tag) {
        "chi", "zho", "cmn", "chs", "cht" -> "zh"
        "eng" -> "en"
        "jpn" -> "ja"
        "kor" -> "ko"
        "deu", "ger" -> "de"
        "fra", "fre" -> "fr"
        "und" -> ""
        else -> tag
    }
}

private fun codecTag(value: String): String = when (val tag = value.lowercase()) {
    "subrip" -> "srt"
    "ssa" -> "ass"
    "webvtt" -> "vtt"
    else -> tag
}

internal data class TrackPreference(
    val language: String, val codec: String, val group: String, val title: String, val channels: Int,
) {
    fun score(track: PlaybackTrack): Int {
        val sameName = title.isNotEmpty() && title == track.name.lowercase()
        val sameGroup = group.isNotEmpty() && group == groupLabel(track.name)
        val sameLanguage = language.isNotEmpty() && language == languageTag(track.language)
        if (!sameLanguage && language.isNotEmpty() && languageTag(track.language).isNotEmpty()) {
            return -1
        }
        if (!sameLanguage && !sameName && !(sameGroup && language.isEmpty())) {
            return -1
        }
        var score = if (sameName) { 16 } else { 0 }
        if (sameGroup) { score += 8 }
        if (codec == codecTag(track.codec)) { score += 4 }
        if (channels > 0 && channels == track.channels) { score += 2 }
        if (track.selected) { score++ }
        return score
    }

    fun captionScore(name: String): Int {
        val format = codecTag(name.substringAfterLast('.', ""))
        val sameGroup = group.isNotEmpty() && groupLabel(name) == group
        return (if (sameGroup) { 2 } else { 0 }) + (if (format == codec) { 1 } else { 0 })
    }
}

internal fun SharedPreferences.Editor.storeTrack(series: String, property: String, track: PlaybackTrack) {
    val key = "$property:$series"
    putString("$key:language", languageTag(track.language))
    putString("$key:codec", codecTag(track.codec))
    putString("$key:group", groupLabel(track.name))
    putString("$key:title", track.name.lowercase().take(160))
    putInt("$key:channels", track.channels ?: 0)
}

internal fun SharedPreferences.trackPreference(series: String, property: String): TrackPreference? {
    val key = "$property:$series"
    val codec = getString("$key:codec", null) ?: return null
    return TrackPreference(getString("$key:language", "").orEmpty(), codec, getString("$key:group", "").orEmpty(),
        getString("$key:title", "").orEmpty(), getInt("$key:channels", 0))
}

internal fun SharedPreferences.matchTrack(series: String, property: String, tracks: List<PlaybackTrack>): PlaybackTrack? {
    val preference = trackPreference(series, property) ?: return null
    return tracks.maxByOrNull(preference::score)?.takeIf { preference.score(it) >= 0 }
}
