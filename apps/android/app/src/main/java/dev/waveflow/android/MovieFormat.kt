package dev.waveflow.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import uniffi.waveflow_mobile.EpisodeMedia
import uniffi.waveflow_mobile.MediaTrack
import uniffi.waveflow_mobile.Original

/** 展开时保留原始轨名，只补上未标明的编码与声道。 */
internal fun MediaTrack.description(): String = buildList {
    if (label.isNotBlank()) {
        add(label)
    }
    if (codec.isNotBlank() && !label.contains(codec, ignoreCase = true)) {
        add(codec)
    }
    channels?.let { count ->
        if (!label.contains("${count}ch", ignoreCase = true) && !label.contains(".1") && !label.contains(".0")) {
            add("${count}ch")
        }
    }
}.joinToString(" · ")

/** 优先使用轨道语言码，未标注时只从明确的语言名称回退。 */
private fun MediaTrack.languageName(locale: Locale): String? {
    val tag = when (val code = language.lowercase().substringBefore('-').substringBefore('_')) {
        "zh", "zho", "chi", "cmn", "chs", "cht" -> "zh"
        "eng" -> "en"
        "jpn" -> "ja"
        "kor" -> "ko"
        "fre", "fra" -> "fr"
        "ger", "deu" -> "de"
        "", "und", "unk", "unknown" -> when {
            listOf("中文", "国语", "國語", "普通话", "普通話", "Chinese", "Mandarin").any { label.contains(it, true) } -> "zh"
            label.contains("English", true) || label.contains("英语") -> "en"
            else -> return null
        }
        else -> code
    }
    return Locale.forLanguageTag(tag).getDisplayLanguage(locale).takeIf { it.isNotBlank() && !it.equals(tag, true) }
}

/** 轨道入口只展开当前版本的信息，必须显式点播放才会打开原片。 */
@Composable
private fun TrackSummary(tracks: List<MediaTrack>, audio: Boolean, busy: Boolean, play: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val language = remember(tracks, locale) { tracks.map { it.languageName(locale) }.distinct().singleOrNull() }
    val caption = if (language != null) {
        stringResource(if (audio) { R.string.audio_language } else { R.string.subtitle_language }, language)
    } else {
        stringResource(if (audio) { R.string.movie_audio } else { R.string.movie_captions }, tracks.size)
    }
    var open by remember(tracks) { mutableStateOf(false) }
    Box {
        Row(Modifier.testTag(if (audio) { "movie-audio" } else { "movie-subtitles" })
            .clickable { open = true }.heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(caption, color = Color.White, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold)
            Icon(painterResource(R.drawable.ic_down), null, Modifier.padding(start = 2.dp).size(13.dp), Color.White)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Panel,
            modifier = Modifier.widthIn(max = 286.dp).heightIn(max = 320.dp).testTag("movie-track-details")
                .semantics { dismiss { open = false; true } }) {
            tracks.forEachIndexed { index, track ->
                Text(track.description().ifBlank { "#${index + 1}" }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    color = Color.White, fontSize = 12.sp, lineHeight = 17.sp)
            }
            HorizontalDivider(Modifier.padding(top = 6.dp), color = Color.White.copy(alpha = 0.09f))
            TextButton(onClick = { open = false; play() }, enabled = !busy) {
                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(14.dp))
                Text(stringResource(R.string.play_and_choose_tracks), Modifier.padding(start = 6.dp), fontSize = 12.sp)
            }
        }
    }
}

/** 仅标记片源明确提供的音频规格，杜比编码本身不代表全景声。 */
private fun MediaTrack.audioMark(): String? {
    val description = "$profile $label"
    return when {
        description.contains("Atmos", true) || description.contains("全景声") -> "Atmos"
        codec.startsWith("DTS") || codec == "DCA" || description.contains("DTS", true) -> "DTS"
        codec == "TRUEHD" -> "TrueHD"
        codec == "EAC3" -> "DD+"
        codec == "AC3" -> "DD"
        codec in listOf("AAC", "FLAC", "OPUS") -> codec
        else -> null
    }
}

/** 画幅实底、动态范围细框、声音独立排印；避免把参数做成一排按钮。 */
@Composable
private fun FormatMark(mark: String, resolution: Boolean = false) {
    val silver = Color.White.copy(alpha = 0.64f)
    val shape = RoundedCornerShape(3.dp)
    when {
        resolution -> Text(mark, Modifier.background(silver, shape).padding(horizontal = 4.dp),
            color = Ink, fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.Black)
        mark == "DTS" -> Text(mark, color = silver, fontSize = 13.sp, lineHeight = 15.sp, fontWeight = FontWeight.Black,
            fontStyle = FontStyle.Italic, letterSpacing = (-0.7).sp)
        mark == "Atmos" -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Dolby", color = silver, fontSize = 9.sp, lineHeight = 9.sp, fontWeight = FontWeight.Bold)
            Text("ATMOS", color = silver, fontSize = 7.sp, lineHeight = 8.sp, letterSpacing = 0.6.sp, fontWeight = FontWeight.Bold)
        }
        else -> Text(mark, Modifier.border(0.85.dp, silver, shape).padding(horizontal = 4.dp),
            color = silver, fontSize = 9.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold)
    }
}

/** 多版本独占可切换的一行，其余信息按字幕、音频和技术标识的顺序自然折行。 */
@Composable
internal fun MovieFormat(
    media: EpisodeMedia?, edition: Original?, downloaded: Boolean, busy: Boolean,
    choose: () -> Unit, playWithTracks: () -> Unit,
) {
    if (edition != null) {
        val label = stringResource(R.string.play_edition)
        Row(Modifier.semantics { contentDescription = label }.clickable(enabled = !busy, onClick = choose)
            .heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(edition.title.ifBlank { label }, Modifier.weight(1f, fill = false), color = Color.White,
                fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(painterResource(R.drawable.ic_down), null, Modifier.size(14.dp), Muted)
        }
    }
    val quality = when (media?.resolution?.substringBefore(" × ")?.toIntOrNull()) {
        7680, 8192 -> "8K"
        3840, 4096 -> "4K"
        1920 -> "FHD"
        1280 -> "HD"
        else -> null
    }
    val marks = remember(media) { media?.audio.orEmpty().mapNotNull { it.audioMark() }.distinct() }
    val stereo = media?.audio.orEmpty().any { it.channels == 2 }
    FlowRow(Modifier.fillMaxWidth().testTag("movie-format"), horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (media != null) {
            if (media.subtitles.isNotEmpty()) {
                TrackSummary(media.subtitles, false, busy, playWithTracks)
            } else {
                if (media.video.isNotBlank()) {
                    Text(stringResource(R.string.no_subtitle_tracks), color = Color.White, fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp, lineHeight = 17.sp)
                }
            }
            if (media.audio.isNotEmpty()) {
                TrackSummary(media.audio, true, busy, playWithTracks)
            }
            if (quality != null) {
                FormatMark(quality, resolution = true)
            }
            if (media.dynamicRange.isNotBlank()) {
                FormatMark(media.dynamicRange)
            }
            for (mark in marks) {
                FormatMark(mark)
            }
            if (stereo) {
                FormatMark(stringResource(R.string.audio_stereo))
            }
        }
        if (downloaded) {
            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(15.dp), Orange)
        }
    }
}
