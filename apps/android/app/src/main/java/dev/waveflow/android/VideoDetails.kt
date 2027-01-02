package dev.waveflow.android

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 详情展示同一文件的进度和收藏状态；移除需要确认且不删除原片。 */
@Composable
internal fun VideoDetails(
    video: Video,
    videos: List<Video>,
    source: MediaSource,
    show: (Video) -> Unit,
    failed: Boolean,
    play: (Video) -> Unit,
    favorite: (Video) -> Unit,
    remove: (Video) -> Unit,
    back: () -> Unit,
) {
    var confirm by rememberSaveable(video.uri) { mutableStateOf(false) }
    var repair by rememberSaveable(video.uri) { mutableStateOf(false) }
    key(video.uri) {
        val entered = movieEntranceComplete()
        val cover = remember(video.uri, video.added) {
            video.launchImage()
        }
        MoviePage(
            entered = entered, tone = artworkTone(cover.takeIf { entered }), title = video.title, summary = video.info.summary, overview = video.info.overview,
            library = stringResource(if (video.downloaded) { R.string.downloaded } else { R.string.on_device }),
            duration = video.duration, position = video.position, finished = source.collection.seen(video.uri.toString(), video.finished),
            back = back, play = { play(video) }, artwork = { Artwork(video, it) },
            actions = {
                MovieFavorite(video.favorite) { favorite(video) }
                val removable = !video.downloaded || (!source.running && !source.restoring && !source.fetchingCaptions && !source.removing)
                MovieAction(R.drawable.ic_trash, R.string.remove, removable) { confirm = true }
            },
        ) {
            if (failed) {
                Text(stringResource(R.string.cannot_open), Modifier.padding(18.dp), MaterialTheme.colorScheme.error)
            }
            video.episode?.let { episode ->
                val copies = remember(videos, episode.season) {
                    videos.filter { it.episode?.season == episode.season }.sortedBy { it.episode?.number }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(episode.label, Modifier.weight(1f), Color.White, fontWeight = FontWeight.Bold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.downloaded_episodes), color = Muted, fontSize = 13.sp)
                }
                val start = copies.indexOfFirst { it.uri == video.uri }.coerceAtLeast(0)
                LazyRow(
                    state = rememberLazyListState(initialFirstVisibleItemIndex = start),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(copies, key = { it.uri.toString() }) { entry ->
                        val selected = video.uri == entry.uri
                        Column(Modifier.width(162.dp)) {
                            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(WaveStyle.poster)
                                .clickable(onClickLabel = stringResource(R.string.play)) { play(entry) }) {
                                Artwork(entry, Modifier.fillMaxSize())
                                Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play),
                                    Modifier.align(Alignment.BottomStart).padding(8.dp).size(28.dp)
                                        .background(Ink.copy(alpha = 0.7f), CircleShape).padding(7.dp), Color.White)
                                Progress(entry, Modifier.align(Alignment.BottomCenter))
                            }
                            Text(
                                "#${entry.episode?.number}  ${entry.title}",
                                Modifier.fillMaxWidth().clickable { show(entry) }.padding(vertical = 10.dp),
                                color = if (selected) { Orange } else { Color.White }, fontSize = 13.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (video.downloaded) {
                val check by produceState<CopyCheck?>(null, video, source.captionStatus, source.running) {
                    value = null
                    value = source.inspectCopies(listOf(video), verifyCaptions = true)[video.uri]
                }
                check?.takeIf { it.needsAttention || it.tracks > 0 }?.let {
                    Text(it.label(), Modifier.padding(horizontal = 20.dp, vertical = 6.dp), if (!it.needsAttention) { Muted } else { Orange }, fontSize = 13.sp)
                }
                val enabled = !source.running && !source.restoring && !source.removing && !source.fetchingCaptions
                if (check?.issue != null && !source.offline) {
                    if (source.canRepair(video)) {
                        TextButton(onClick = { repair = true }, enabled = enabled, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(R.string.copy_repair))
                        }
                    } else if (source.repairNeedsLogin(video)) {
                        Text(stringResource(R.string.wrong_account), Modifier.padding(horizontal = 20.dp), Muted, fontSize = 13.sp)
                    }
                }
                if (check != null && check?.issue == null && source.canFetchCaptions(video)) {
                    TextButton(
                        onClick = { source.fetchCaptions(video) }, modifier = Modifier.padding(start = 8.dp),
                        enabled = enabled,
                    ) {
                        Text(stringResource(if (check?.needsAttention == true) { R.string.caption_repair } else { R.string.fetch_subtitles }))
                    }
                    source.captionStatus?.takeIf { it.uri == video.uri }?.let {
                        Text(stringResource(it.label), Modifier.padding(horizontal = 20.dp), Muted)
                    }
                }
            }
            MovieFacts(video.bytes, listOf(R.string.resolution to video.resolution))
        }
    }
    if (repair) {
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = { repair = false },
            text = { Text(stringResource(R.string.copy_repair_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    repair = false
                    if (source.repair(video)) {
                        Toast.makeText(context, R.string.copy_repair_done, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.copy_repair)) }
            },
            dismissButton = { TextButton(onClick = { repair = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.remove)) },
            text = {
                val prompt = if (video.downloaded) {
                    R.string.delete_copy
                } else {
                    R.string.remove_desc
                }
                Text(stringResource(prompt))
            },
            confirmButton = { TextButton(onClick = { remove(video) }) { Text(stringResource(R.string.remove_confirm)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
