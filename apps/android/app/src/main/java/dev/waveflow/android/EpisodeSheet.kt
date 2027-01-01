package dev.waveflow.android

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import android.graphics.Paint
import android.text.format.Formatter
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.toArgb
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
@Composable
internal fun EpisodeSheet(
    source: MediaSource, episodes: List<EpisodeState>, current: Int, initial: Int, target: SeriesPanel, visible: Boolean,
    hidden: Boolean, toggleHidden: () -> Unit, close: () -> Unit, retain: () -> Unit, downloads: () -> Unit, queued: () -> Unit,
    play: (EpisodeState, Boolean) -> Unit,
) {
    var stack by remember(target) { mutableStateOf(listOf(target)) }
    val page = stack.last()
    var focus by remember(initial) { mutableStateOf(initial) }
    val episode = episodes.getOrNull(focus)
    val batch = source.batch
    val manage = { close(); downloads() }
    val push: (SeriesPanel) -> Unit = { stack = stack + it }
    val allowed = if (page == SeriesPanel.DOWNLOAD || page == SeriesPanel.EPISODE) {
        remember(episodes, source.downloads) {
            val queuedKeys = source.downloads.filter(source::matches).mapTo(mutableSetOf()) { it.item }
            episodes.filter { it.copy == null && it.entry.key !in queuedKeys }.mapTo(linkedSetOf()) { it.entry.key }
        }
    } else {
        emptySet()
    }
    var draft by remember(target) { mutableStateOf(emptySet<String>()) }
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
    GestureSheet(
        label = stringResource(heading), visible = visible,
        previous = back.takeIf { stack.size > 1 || batch != null || source.loading },
        dismiss = {
            when {
                source.loading || batch != null -> {
                    source.back(close)
                    close()
                }
                page == target && (page == SeriesPanel.GRID || page == SeriesPanel.DOWNLOAD) -> {
                    draft = emptySet()
                    focus = initial
                    retain()
                }
                else -> close()
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().animateContentSize(tween(190)).padding(bottom = 12.dp)) {
            if (source.loading && source.quickPlayKey == null) {
                var waiting by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    delay(450)
                    waiting = true
                }
                if (waiting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            source.error?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp), Orange) }
            when {
                batch != null -> {
                    val begin = rememberTransferAction()
                    BatchVersions(source, batch) { choices ->
                        begin {
                            if (source.selectBatch(choices)) {
                                close()
                                queued()
                            }
                        }
                    }
                }
                page == SeriesPanel.MORE -> Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    if (episode != null) {
                        SettingsRow(R.drawable.ic_info, R.string.media_info, episode.numberLabel()) { push(SeriesPanel.INFO) }
                        SettingRule()
                        SettingsRow(R.drawable.ic_cc, R.string.tracks, null) { push(SeriesPanel.TRACKS) }
                        SettingRule()
                    }
                    SettingsRow(R.drawable.ic_download, R.string.manage_copies, null, click = manage)
                    Row(Modifier.fillMaxWidth().clickable(onClick = toggleHidden).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.series_hide), Modifier.weight(1f), Color.White)
                        Switch(checked = hidden, onCheckedChange = null, colors = waveSwitchColors())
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
                        if (episode.entry.key !in allowed || source.running) {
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
                            val preview = episode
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
                        EpisodeNumbers(episodes, current, focus, choosing, chosen, allowed, !source.loading, Modifier.weight(1f)) { index ->
                            val key = episodes[index].entry.key
                            when {
                                !choosing -> focus = index
                                key in draft -> draft = draft - key
                                else -> draft = draft + key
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

/** 按行复用集号布局。绘制数字不创建单独的文字段落，每集仍有独立的触摸与无障碍目标。 */
@Composable
private fun EpisodeNumbers(
    episodes: List<EpisodeState>, current: Int, focus: Int, choosing: Boolean, chosen: Set<String>,
    allowed: Set<String>, enabled: Boolean, modifier: Modifier, select: (Int) -> Unit,
) {
    val density = LocalDensity.current
    val paint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = with(density) { 15.sp.toPx() }
            isFakeBoldText = true
        }
    }
    val spacing = 8.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = ((maxWidth + spacing) / (48.dp + spacing)).toInt().coerceAtLeast(1)
        val rows = (episodes.size + columns - 1) / columns
        val grid = rememberLazyListState(initialFirstVisibleItemIndex = focus / columns)
        LazyColumn(
            state = grid, verticalArrangement = Arrangement.spacedBy(spacing),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            items(rows) { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    for (column in 0 until columns) {
                        val index = line * columns + column
                        val row = episodes.getOrNull(index)
                        if (row == null) {
                            Box(Modifier.weight(1f))
                            continue
                        }
                        val key = row.entry.key
                        val selected = if (choosing) { key in chosen } else { index == focus }
                        val active = enabled && (!choosing || key in allowed)
                        val tint = when {
                            selected -> Ink
                            !active -> Muted
                            else -> Color.White
                        }
                        val label = row.entry.detail.removePrefix("#").ifBlank { (index + 1).toString() }
                        Box(
                            Modifier.weight(1f).height(48.dp).testTag("episode-option-$index")
                                .semantics { contentDescription = label }
                                .selectable(selected, enabled = active, interactionSource = null, indication = null) { select(index) }
                                .drawBehind {
                                    val radius = CornerRadius(12.dp.toPx())
                                    drawRoundRect(
                                        if (selected) { Orange } else { Color.White.copy(alpha = 0.05f) },
                                        cornerRadius = radius,
                                    )
                                    if (index == current && !selected) {
                                        drawRoundRect(Orange, cornerRadius = radius, style = Stroke(1.dp.toPx()))
                                    }
                                    paint.color = tint.toArgb()
                                    val baseline = center.y - (paint.ascent() + paint.descent()) / 2
                                    drawContext.canvas.nativeCanvas.drawText(label, center.x, baseline, paint)
                                },
                        ) {
                            if (row.copy != null) {
                                Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded),
                                    Modifier.align(Alignment.TopEnd).padding(3.dp).size(11.dp), tint)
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
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            MediaMarks(media)
                        }
                        val rows = if (tracks) {
                            media.trackRows()
                        } else {
                            val size = media.bytes?.let { Formatter.formatFileSize(LocalContext.current, it) }.orEmpty()
                            media.fileAndVideoRows() + (R.string.file_size to size)
                        }
                        if (rows.all { it.second.isBlank() }) {
                            Text(stringResource(if (tracks) { R.string.series_no_tracks } else { R.string.series_no_info }), color = Muted)
                        }
                        MediaFacts(rows, compact = true)
                    }
                }
            }
        }
    }
}
