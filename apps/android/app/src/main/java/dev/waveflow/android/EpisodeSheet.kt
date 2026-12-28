package dev.waveflow.android

import android.text.format.Formatter
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.waveflow_mobile.EpisodeMedia
import uniffi.waveflow_mobile.MediaException

/** 同一个底部面板内切换预览、资料和下载；返回时保留选中的集和下载草稿。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EpisodeSheet(
    source: MediaSource, episodes: List<EpisodeState>, current: Int, initial: Int, target: SeriesPanel,
    hidden: Boolean, toggleHidden: () -> Unit, close: () -> Unit, downloads: () -> Unit, queued: () -> Unit,
    play: (EpisodeState, Boolean) -> Unit,
) {
    var stack by remember { mutableStateOf(listOf(target)) }
    val page = stack.last()
    var focus by remember { mutableStateOf(initial) }
    val episode = episodes.getOrNull(focus)
    val batch = source.batch
    val begin = rememberTransferAction()
    val manage = { close(); downloads() }
    val push: (SeriesPanel) -> Unit = { stack = stack + it }
    val available = episodes.filter { candidate ->
        candidate.copy == null && source.downloads.none { it.item == candidate.entry.key && source.matches(it) }
    }
    var draft by remember { mutableStateOf(emptySet<String>()) }
    val back = {
        when {
            source.loading || batch != null -> source.back(close)
            stack.size > 1 -> stack = stack.dropLast(1)
            else -> close()
        }
    }
    val heading = when {
        batch != null -> R.string.originals
        page == SeriesPanel.GRID -> R.string.series_choose
        page == SeriesPanel.DOWNLOAD -> R.string.series_download
        page == SeriesPanel.TRACKS -> R.string.tracks
        page == SeriesPanel.INFO -> R.string.media_info
        page == SeriesPanel.EPISODE -> R.string.series_episode
        else -> R.string.series_more
    }
    ModalBottomSheet(
        onDismissRequest = {
            if (source.loading || batch != null) {
                source.back(close)
            }
            close()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink,
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (stack.size > 1 || batch != null) {
                    RoundIcon(R.drawable.ic_back, R.string.back, click = back)
                }
                Text(stringResource(heading), Modifier.weight(1f).padding(start = 8.dp), Color.White,
                    fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                RoundIcon(R.drawable.ic_close, R.string.dismiss) {
                    if (source.loading || batch != null) {
                        source.back(close)
                    }
                    close()
                }
            }
            if (source.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            source.error?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp), Orange) }
            when {
                batch != null -> BatchVersions(source, batch) { choices ->
                    begin {
                        if (source.selectBatch(choices, it)) {
                            close()
                            queued()
                        }
                    }
                }
                page == SeriesPanel.MORE -> Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    if (episode != null) {
                        SettingsRow(R.drawable.ic_info, R.string.media_info, episode.numberLabel()) { push(SeriesPanel.INFO) }
                        SettingsRow(R.drawable.ic_cc, R.string.tracks, null) { push(SeriesPanel.TRACKS) }
                    }
                    SettingsRow(R.drawable.ic_download, R.string.manage_copies, null, click = manage)
                    Row(Modifier.fillMaxWidth().clickable(onClick = toggleHidden).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.series_hide), Modifier.weight(1f), Color.White)
                        Switch(checked = hidden, onCheckedChange = null)
                    }
                }
                episode == null -> Text(stringResource(R.string.series_no_episodes), Modifier.padding(20.dp), Muted)
                page == SeriesPanel.INFO || page == SeriesPanel.TRACKS -> {
                    val tracks = page == SeriesPanel.TRACKS
                    Column(Modifier.padding(horizontal = 20.dp)) {
                        EpisodeFacts(source, episode, tracks, Modifier.weight(1f, fill = false))
                        Button(
                            enabled = !source.loading, modifier = Modifier.fillMaxWidth().height(48.dp),
                            onClick = {
                                if (tracks) {
                                    play(episode, true)
                                } else {
                                    close()
                                    source.open(episode.entry)
                                }
                            },
                        ) { Text(stringResource(if (tracks) { R.string.play_and_choose_tracks } else { R.string.play_edition })) }
                    }
                }
                page == SeriesPanel.EPISODE -> Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    EpisodeImage(source, episode, Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)))
                    EpisodeDescription(episode, hidden)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EpisodePlay(episode, source, Modifier.weight(1f)) { play(episode, false) }
                        if (episode !in available || source.running) {
                            RoundIcon(R.drawable.ic_download, R.string.manage_copies, click = manage)
                        } else {
                            RoundIcon(R.drawable.ic_download, R.string.series_download) {
                                draft = setOf(episode.entry.key)
                                push(SeriesPanel.DOWNLOAD)
                            }
                        }
                        RoundIcon(R.drawable.ic_info, R.string.media_info) { push(SeriesPanel.INFO) }
                    }
                }
                else -> {
                    val choosing = page == SeriesPanel.DOWNLOAD
                    val allowed = available.map { it.entry.key }.toSet()
                    val chosen = draft.intersect(allowed)
                    Column(Modifier.fillMaxHeight(0.82f).padding(horizontal = 20.dp)) {
                        if (choosing) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                TextButton(onClick = {
                                    draft = episodes.drop(current).filter { it.entry.key in allowed && !it.finished }
                                        .take(3).map { it.entry.key }.toSet()
                                }) { Text(stringResource(R.string.series_next_three)) }
                                TextButton(onClick = { draft = allowed }) { Text(stringResource(R.string.series_all_available)) }
                                TextButton(onClick = { draft = emptySet() }) { Text(stringResource(R.string.clear)) }
                            }
                        } else {
                            AnimatedContent(episode, label = "episode-preview") { preview ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { push(SeriesPanel.EPISODE) }.padding(vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    EpisodeImage(source, preview, Modifier.width(112.dp).clip(RoundedCornerShape(10.dp)))
                                    Column(Modifier.weight(1f)) {
                                        EpisodeDescription(preview, hidden, compact = true)
                                        Text(stringResource(R.string.series_episode), color = Orange, fontSize = 13.sp)
                                    }
                                    Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
                                }
                            }
                        }
                        val grid = rememberLazyGridState(initialFirstVisibleItemIndex = focus)
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(48.dp), state = grid,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(vertical = 12.dp), modifier = Modifier.weight(1f),
                        ) {
                            itemsIndexed(episodes, key = { _, row -> row.entry.key }) { index, row ->
                                val key = row.entry.key
                                val selected = if (choosing) { key in chosen } else { index == focus }
                                val enabled = !source.loading && (!choosing || key in allowed)
                                val background by animateColorAsState(if (selected) { Orange } else { Panel }, label = "episode-choice")
                                val outline = if (index == current && !selected) { Orange } else { Color.Transparent }
                                val tint = when {
                                    selected -> Ink
                                    !enabled -> Muted
                                    else -> Color.White
                                }
                                Row(
                                    Modifier.height(48.dp).testTag("episode-option-$index").clip(RoundedCornerShape(12.dp))
                                        .background(background).border(1.dp, outline, RoundedCornerShape(12.dp))
                                        .selectable(selected, enabled = enabled) {
                                            when {
                                                !choosing -> focus = index
                                                selected -> draft = draft - key
                                                else -> draft = draft + key
                                            }
                                        },
                                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(row.entry.detail.removePrefix("#").ifBlank { (index + 1).toString() },
                                        color = tint, fontWeight = FontWeight.SemiBold)
                                    if (row.copy != null) {
                                        Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(13.dp), tint)
                                    }
                                }
                            }
                        }
                        if (!choosing) {
                            EpisodePlay(episode, source, Modifier.fillMaxWidth().testTag("preview-play")) { play(episode, false) }
                        } else {
                            if (allowed.isEmpty()) {
                                Button(onClick = manage, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.manage_copies)) }
                            } else {
                                Button(
                                    enabled = chosen.isNotEmpty() && !source.loading && !source.running && !source.restoring,
                                    modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { source.prepare(chosen) },
                                ) { Text(stringResource(R.string.choose_versions, chosen.size)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 预览不触发播放，隐藏剧情时不展示未看集的标题和简介。 */
@Composable
private fun EpisodeDescription(episode: EpisodeState, hidden: Boolean, compact: Boolean = false) {
    val conceal = hidden && !episode.finished && episode.position == 0
    val name = episode.entry.name
    val number = episode.numberLabel()
    val title = if (conceal || name == number) { number } else { "$number · $name" }
    Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
        maxLines = if (compact) { 2 } else { Int.MAX_VALUE }, overflow = TextOverflow.Ellipsis)
    if (!compact && !conceal && episode.entry.overview.isNotBlank()) {
        Text(episode.entry.overview, color = Muted, fontSize = 14.sp, lineHeight = 22.sp)
    }
}

/** 仅查看时向媒体库请求轨道清单；选择实际播放轨道仍由播放器回读。 */
@Composable
private fun EpisodeFacts(source: MediaSource, episode: EpisodeState, tracks: Boolean, modifier: Modifier) {
    var failed by remember(episode) { mutableStateOf(false) }
    var retry by remember(episode) { mutableStateOf(0) }
    val data by produceState<List<EpisodeMedia>?>(null, episode, retry) {
        failed = false
        value = try {
            source.episodeMedia(episode.entry)
        } catch (_: MediaException) {
            failed = true
            emptyList()
        }
    }
    val items = data.orEmpty()
    LazyColumn(modifier, contentPadding = PaddingValues(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Text(episode.numberLabel(), color = Orange)
            if (!tracks && episode.duration > 0) {
                Text(stringResource(R.string.series_minutes, (episode.duration + 59) / 60), color = Muted)
            }
        }
        when {
            failed -> item { TextButton(onClick = { retry++ }) { Text(stringResource(R.string.retry)) } }
            data == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            items.isEmpty() -> item { Text(stringResource(R.string.series_no_info), color = Muted) }
            else -> items.forEach { media ->
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (media.title.isNotBlank()) {
                            Text(media.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                        }
                        val rows = if (tracks) {
                            listOf(R.string.subtitles to media.subtitles.joinToString("\n"), R.string.audio to media.audio.joinToString("\n"))
                        } else {
                            val size = media.bytes?.let { Formatter.formatFileSize(LocalContext.current, it) }.orEmpty()
                            listOf(R.string.video_format to media.video, R.string.file_format to media.format, R.string.file_size to size)
                        }
                        if (rows.all { it.second.isBlank() }) {
                            Text(stringResource(if (tracks) { R.string.series_no_tracks } else { R.string.series_no_info }), color = Muted)
                        }
                        for ((label, detail) in rows) {
                            if (detail.isNotBlank()) {
                                Row(Modifier.fillMaxWidth()) {
                                    Text(stringResource(label), Modifier.width(92.dp), Muted)
                                    Text(detail, Modifier.weight(1f), Color.White)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
