package dev.waveflow.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import uniffi.waveflow_mobile.EpisodeMedia

/** 使用所选原片的流参数，缺少视频轨道时仍保留文件信息。 */
internal fun EpisodeMedia.fileAndVideoRows(): List<Pair<Int, String>> = buildList {
    add(R.string.media_filename to fileName)
    add(R.string.file_format to format)
    add(R.string.media_added to addedDate)
    add(R.string.resolution to resolution)
    add(R.string.video_codec to videoCodec)
    add(R.string.dynamic_range to dynamicRange)
    frameRate?.let { rate ->
        val fps = String.format(Locale.ROOT, "%.3f", rate).trimEnd('0').trimEnd('.')
        add(R.string.frame_rate to "$fps fps")
    }
    videoBitrate?.let { rate ->
        add(R.string.video_rate to String.format(Locale.ROOT, "%.2f Mbps", rate / 1_000_000.0))
    }
}

/** 只列出当前版本确实返回的音轨及字幕，保留原始轨道顺序。 */
internal fun EpisodeMedia.trackRows(): List<Pair<Int, String>> = listOf(
    R.string.audio to audio.joinToString("\n") { it.description() },
    R.string.subtitles to subtitles.joinToString("\n") { it.description() },
)

/** 分类顺序在详情页和播放面板保持一致，不把实时丢帧等同于片源属性。 */
private fun mediaSection(label: Int): Int = when (label) {
    R.string.file_format, R.string.file_size, R.string.media_duration,
    R.string.media_filename, R.string.media_added -> R.string.file_info
    R.string.audio, R.string.subtitles, R.string.audio_codec, R.string.audio_output, R.string.audio_track,
    R.string.subtitle_track -> R.string.tracks
    R.string.decode_type, R.string.stream_ahead, R.string.frame_drops, R.string.first_frame_time, R.string.quality_cache,
    R.string.resolve_stream, R.string.range_time, R.string.seek_time, R.string.rebuffer_time,
    R.string.stream_stalls, R.string.first_stream_data, R.string.stream_read_rate -> R.string.playback_status
    else -> R.string.video_info
}

/** 参数均为上下排版，长文件名和多轨内容独占整行，不挤压相邻数值。 */
@Composable
internal fun MediaField(label: Int, value: String, modifier: Modifier, selectable: Boolean = false) {
    Column(modifier.padding(end = 5.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(label), color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
        if (selectable) {
            SelectionContainer {
                Text(value, color = Color.White.copy(alpha = 0.86f), fontSize = 12.sp, lineHeight = 18.sp)
            }
        } else {
            Text(value, color = Color.White, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** 以紧凑参数网格代替设置列表，分割线仅用于区分文件名和下方规格。 */
@Composable
internal fun MediaFacts(
    rows: List<Pair<Int, String>>, compact: Boolean = false,
    checkSize: (() -> Unit)? = null, checking: Boolean = false,
) {
    val groups = rows.filter { it.second.isNotBlank() }.groupBy { mediaSection(it.first) }
    val sections = listOf(R.string.file_info, R.string.video_info, R.string.tracks, R.string.playback_status)
    for (section in sections) {
        val fields = groups[section].orEmpty()
        val sizeAction = checkSize?.takeIf { section == R.string.file_info && fields.none { it.first == R.string.file_size } }
        if (fields.isEmpty() && sizeAction == null) {
            continue
        }
        if (!compact) {
            HorizontalDivider(Modifier.padding(top = 16.dp), color = PanelLine)
        }
        Text(stringResource(section), Modifier.padding(top = 12.dp, bottom = 8.dp)
            .semantics { heading() }, color = Color.White, fontWeight = FontWeight.SemiBold,
            fontSize = if (compact) { 13.sp } else { 15.sp }, lineHeight = 20.sp)
        val surface = if (compact) { Color.White.copy(alpha = 0.055f) } else { Color.Transparent }
        Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(13.dp))
            .padding(if (compact) { 13.dp } else { 0.dp }).testTag("media-section-$section"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val (wide, short) = fields.partition { (label, value) ->
                label == R.string.media_filename || value.contains('\n') || value.length > 20
            }
            for ((label, value) in wide) {
                MediaField(label, value, Modifier.fillMaxWidth(), selectable = true)
            }
            if (short.isEmpty() && sizeAction == null) {
                return@Column
            }
            if (wide.isNotEmpty()) {
                HorizontalDivider(color = Color.White.copy(alpha = 0.09f))
            }
            val count = short.size + if (sizeAction == null) { 0 } else { 1 }
            val fraction = when {
                count == 1 -> 1f
                compact || count == 2 || count == 4 -> 0.499f
                else -> 0.333f
            }
            FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                val cell = Modifier.fillMaxWidth(fraction)
                for ((label, value) in short) {
                    MediaField(label, value, cell)
                }
                if (sizeAction != null) {
                    Column(cell.clickable(enabled = !checking, onClick = sizeAction),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.file_size), color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = Orange, strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.check_size), color = Orange, fontSize = 12.sp, lineHeight = 17.sp)
                        }
                    }
                }
            }
        }
    }
}
