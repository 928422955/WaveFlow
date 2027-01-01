package dev.waveflow.android

import androidx.compose.foundation.layout.Spacer
import kotlinx.coroutines.delay
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.SeriesCast
import uniffi.waveflow_mobile.SeriesDetails

internal enum class SeriesPanel { GRID, EPISODE, DOWNLOAD, INFO, TRACKS, MORE }

/** 优先最近的未完断点，再看完播集的紧邻集；没有记录时定位第一集。 */
internal fun List<EpisodeState>.watchIndex(): Int {
    val recent = compareBy<Int>({ this[it].played }, { this[it].entry.updated })
    val started = indices.filter { !this[it].finished && this[it].position > 0 }
    started.maxWithOrNull(recent)?.let { return it }
    val watched = indices.filter { this[it].finished && (this[it].played > 0 || this[it].entry.updated.isNotEmpty()) }
        .maxWithOrNull(recent)
    if (watched != null) {
        val next = map { it.entry }.adjacentTo(this[watched].entry)
        if (next != null) {
            indices.firstOrNull { !this[it].finished && this[it].entry.key == next.key }?.let { return it }
        }
    }
    return indexOfFirst { !it.finished }.coerceAtLeast(0)
}

/** 显示服务器集号；缺集时不把数组下标当作真实集号。 */
@Composable
internal fun EpisodeState.numberLabel(): String {
    val number = entry.detail.removePrefix("#").toIntOrNull()
    return if (number != null) { stringResource(R.string.series_number, number) } else { entry.name }
}

/** 播放按钮只面向明确的一集，预览不修改续播记录。 */
@Composable
internal fun EpisodePlay(episode: EpisodeState, source: MediaSource, modifier: Modifier, play: () -> Unit) {
    val label = when {
        episode.finished -> R.string.replay
        episode.position > 0 -> R.string.resume
        else -> R.string.play
    }
    Button(
        onClick = play, enabled = !source.loading, modifier = modifier.heightIn(min = 48.dp),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Ink),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (source.quickPlayKey == episode.entry.key) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Icon(painterResource(R.drawable.ic_play), null, Modifier.size(18.dp))
        }
        Text(stringResource(label) + " · " + episode.numberLabel(), Modifier.padding(start = 8.dp),
            fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 剧集页将当前观看、临时预览和下载草稿分离；单季不占用额外的筛选行。 */
@Composable
internal fun SeriesScreen(
    source: MediaSource, folder: Folder, back: () -> Unit, downloads: () -> Unit, queued: () -> Unit,
    play: (Video, Boolean) -> Unit, stream: (OnlineMovie, Boolean) -> Unit, dismissNotice: () -> Unit,
    pending: HomeTitle?,
) {
    val show = folder.show
    val listState = remember(show?.key ?: folder.key) { folder.listState }
    val prepared by key(folder, source.artworkOwner) {
        produceState<List<EpisodeState>?>(null, source.videos, source.playbackRevision) {
            value = source.prepareEpisodes(folder)
        }
    }
    val episodes = prepared.orEmpty()
    var stage by remember(listState) { mutableIntStateOf(0) }
    LaunchedEffect(listState, pending == null, prepared != null) {
        if (pending == null && prepared != null && stage == 0) {
            for (step in 1..5) {
                withFrameNanos { stage = step }
            }
        }
    }
    val details by produceState<SeriesDetails?>(null, show?.key, source.provider, pending == null) {
        value = null
        if (show != null && pending == null) {
            value = try {
                source.seriesDetails(show)
            } catch (_: MediaException) {
                null
            }
        }
    }
    val current = remember(episodes) { episodes.watchIndex() }
    val watching = episodes.getOrNull(current)
    var filter by remember(folder) { mutableStateOf(LibraryGroup.ALL) }
    val selection = remember(episodes, filter) {
        episodes.withIndex().filter { (_, row) ->
            when (filter) {
                LibraryGroup.WATCHED -> row.finished
                LibraryGroup.UNWATCHED -> !row.finished && row.position == 0
                LibraryGroup.STARTED -> !row.finished && row.position > 0
                else -> true
            }
        }
    }
    val season = folder.seasons.firstOrNull { it.key == folder.key }
    val entry = details?.entry ?: show ?: season
    val overview = entry?.overview.orEmpty().ifBlank { show?.overview.orEmpty() }
    val summary = remember(entry, show) {
        entry?.titleSummary().orEmpty().ifBlank { show?.titleSummary().orEmpty() }
    }
    val library = source.libraryName.ifBlank { source.provider?.let { stringResource(it.label) }.orEmpty() }
    val watch = rememberTransferAction(playing = true)
    var panel by remember(folder) { mutableStateOf<SeriesPanel?>(null) }
    var cached by remember(folder) { mutableStateOf<SeriesPanel?>(null) }
    var focused by remember(folder, prepared != null) { mutableIntStateOf(current) }
    var expanded by rememberSaveable(show?.key) { mutableStateOf(false) }
    var hidden by rememberSaveable { mutableStateOf(false) }
    val glassHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 56.dp
    val barHeight = with(LocalDensity.current) { glassHeight.roundToPx() }
    val fadeDistance = with(LocalDensity.current) { 48.dp.toPx() }
    val compact by remember(folder, barHeight) { derivedStateOf { listState.heroBottom() <= barHeight } }
    val open: (SeriesPanel, Int) -> Unit = { target, index ->
        dismissNotice()
        focused = index
        cached = null
        panel = target
    }
    val start: (EpisodeState, Boolean) -> Unit = { episode, tracks ->
        val copy = episode.copy
        if (copy != null) {
            panel = null
            play(copy, tracks)
        } else {
            watch { approved ->
                source.playEpisode(episode.entry, approved) {
                    panel = null
                    stream(it, tracks)
                }
            }
        }
    }
    val target = panel
    val behind = if (target == null) { Modifier } else { Modifier.clearAndSetSemantics {} }
    Box(Modifier.fillMaxSize().background(Ink).navigationBarsPadding().testTag("series-detail").then(behind)) {
        LazyColumn(Modifier.frostedTop(glassHeight) {
            1f - (listState.heroBottom() - barHeight) / fadeDistance
        }, state = listState, contentPadding = PaddingValues(bottom = 28.dp)) {
            item("hero") {
                val artwork = listOfNotNull(entry, show, season).firstOrNull {
                    it.backdropTag.isNotBlank() || it.coverTag.isNotBlank()
                }
                val logo = titleArtwork(
                    source, entry, details?.logo, feed = pending?.feed,
                    resolved = details != null, wait = details == null && pending == null,
                )
                SeriesHero(source, artwork, show?.name ?: folder.title, logo, pending)
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.Bottom) {
                    val count = if (episodes.isEmpty()) { "" } else {
                        pluralStringResource(R.plurals.series_count, episodes.size, episodes.size)
                    }
                    Column(Modifier.weight(1f).clickable(enabled = watching != null, onClickLabel = stringResource(R.string.media_info)) {
                        open(SeriesPanel.INFO, current)
                    }
                    .padding(vertical = 5.dp)) {
                        TitleMetadata(summary, count, library, entry?.rating)
                    }
                    if (watching != null) {
                        Row(Modifier.testTag("series-tracks").clickable { open(SeriesPanel.TRACKS, current) }
                            .padding(start = 8.dp, top = 12.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_cc), null, Modifier.size(16.dp), Muted)
                            Text(stringResource(R.string.tracks), Modifier.padding(start = 4.dp), Muted, fontSize = 12.sp, lineHeight = 17.sp)
                            Icon(painterResource(R.drawable.ic_down), null, Modifier.size(13.dp), Muted)
                        }
                    }
                }
                val alternatives = remember(show, pending, source.catalog.allTitles, source.artworkOwner) {
                    show?.let { source.sourcesOf(it, pending) }.orEmpty()
                }
                if (alternatives.size > 1) {
                    SourceChoices(source, alternatives)
                }
            }
            if (pending != null) {
                if (!source.loading && source.openingTitle == pending) {
                    item {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = { source.openTitle(pending) }) { Text(stringResource(R.string.retry)) }
                        }
                    }
                }
                return@LazyColumn
            }
            if (stage < 1 || prepared == null) {
                return@LazyColumn
            }
            if (watching != null) {
                item("play") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        EpisodePlay(watching, source, Modifier.weight(1f).testTag("series-play")) { start(watching, false) }
                        RoundIcon(R.drawable.ic_download, R.string.series_download) {
                            if (source.running) { downloads() } else { open(SeriesPanel.DOWNLOAD, current) }
                        }
                        if (show != null) {
                            val liked = source.favoriteTitle(show.key)
                            RoundIcon(
                                if (liked) { R.drawable.ic_starred } else { R.drawable.ic_heart },
                                if (liked) { R.string.unfavorite } else { R.string.favorite },
                            ) { source.toggleTitle(show.key) }
                        }
                    }
                }
            }
            if (stage < 2) {
                return@LazyColumn
            }
            if (overview.isNotBlank()) {
                item("overview") {
                    Column(Modifier.padding(horizontal = 20.dp).animateContentSize().clickable { expanded = !expanded }) {
                        SheetDivider()
                        Spacer(Modifier.height(9.dp))
                        var overflow by remember(overview) { mutableStateOf(false) }
                        Text(overview, color = Color(0xFFD1D2D8), fontSize = 13.sp, lineHeight = 20.sp,
                            maxLines = if (expanded) { Int.MAX_VALUE } else { 2 }, overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) { overflow = it.hasVisualOverflow } })
                        if (expanded || overflow) {
                            Text(stringResource(if (expanded) { R.string.series_intro_less } else { R.string.series_intro_more }),
                                color = Orange, fontSize = 13.sp)
                        }
                    }
                }
            }
            if (stage < 3) {
                return@LazyColumn
            }
            item("season") {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (folder.seasons.size > 1 && season != null) {
                        val tabs = remember(folder.seasons) {
                            folder.seasons.mapIndexed { index, item -> SheetTab(item.name, "series-season-$index") }
                        }
                        SheetTabRow(tabs, folder.seasons.indexOf(season), Modifier.weight(1f), enabled = !source.loading) {
                            source.chooseSeason(folder.seasons[it])
                        }
                    } else {
                        Text(stringResource(R.string.series_choose), Modifier.weight(1f), color = Color.White,
                            fontSize = WaveStyle.section, fontWeight = FontWeight.Bold)
                    }
                    if (watching != null) {
                        TextButton(onClick = { open(SeriesPanel.GRID, current) }, modifier = Modifier.testTag("series-all")) {
                            Text(pluralStringResource(R.plurals.series_total, episodes.size, episodes.size), color = Muted)
                            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(15.dp), Muted)
                        }
                    }
                }
                if (watching == null) {
                    Text(stringResource(R.string.series_no_episodes), Modifier.padding(20.dp), Muted)
                }
                if (episodes.size > 1) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp)) {
                        for (group in listOf(LibraryGroup.ALL, LibraryGroup.STARTED, LibraryGroup.UNWATCHED, LibraryGroup.WATCHED)) {
                            Box(Modifier.height(48.dp).clip(CircleShape).clickable { filter = group }
                                .padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(if (group == LibraryGroup.ALL) { R.string.start_filter } else { group.label }),
                                    fontSize = 12.sp, color = if (filter == group) { Orange } else { Muted })
                            }
                        }
                    }
                }
            }
            if (stage < 4) {
                return@LazyColumn
            }
            if (watching != null) {
                item("rail") {
                    if (selection.isEmpty()) {
                        Text(stringResource(R.string.results_empty), Modifier.padding(20.dp), color = Muted)
                    }
                    val offset = selection.indexOfFirst { it.index == current }.coerceAtLeast(0)
                    val rail = key(folder, filter, current) { rememberLazyListState(initialFirstVisibleItemIndex = offset) }
                    LazyRow(state = rail, contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(selection, key = { _, row -> row.value.entry.key }) { _, row ->
                            val (index, episode) = row
                            Column(Modifier.width(166.dp)) {
                                EpisodeImage(source, episode, Modifier.fillMaxWidth().clip(WaveStyle.poster)
                                    .clickable(enabled = !source.loading) { start(episode, false) }, playIcon = true)
                                Column(Modifier.fillMaxWidth().clickable { open(SeriesPanel.EPISODE, index) }.padding(top = 8.dp)) {
                                    Text(episode.numberLabel(), color = if (index == current) { Orange } else { Color.White },
                                        fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val caption = if (hidden && !episode.finished && episode.position == 0) {
                                        stringResource(R.string.series_episode)
                                    } else {
                                        episode.entry.name
                                    }
                                    Text(caption, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
            if (stage < 5) {
                return@LazyColumn
            }
            val people = details?.people.orEmpty()
            if (people.isNotEmpty()) {
                item { TitlePeople(source, people) }
            }
        }
        Row(Modifier.fillMaxWidth().statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                CollapsedSeriesTitle(folder.title, compact)
            }
            IconButton(onClick = { open(SeriesPanel.MORE, current) }) {
                Box(Modifier.size(36.dp).background(Panel.copy(alpha = 0.9f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_more), stringResource(R.string.series_more), Modifier.size(20.dp), Color.White)
                }
            }
        }
        if (source.loading && pending == null && source.quickPlayKey == null && panel == null) {
            var delayed by remember { mutableStateOf(false) }
            LaunchedEffect(folder) {
                delay(450)
                delayed = true
            }
            if (delayed) {
                CircularProgressIndicator(Modifier.align(Alignment.BottomCenter).padding(20.dp)
                    .size(24.dp), strokeWidth = 2.dp)
            }
        }
        source.error?.takeIf { panel == null }?.let {
            Text(stringResource(it), Modifier.align(Alignment.BottomCenter).background(Panel).padding(12.dp), Orange)
        }
    }
    val sheet = target ?: cached
    if (sheet != null) {
        EpisodeSheet(source, episodes, current, focused, sheet, target != null, hidden, { hidden = !hidden },
            close = { panel = null }, retain = { cached = sheet; panel = null },
            downloads = downloads, queued = queued, play = start)
    }
}

/** 用第一项的实际底边决定顶栏过渡，尚未完成测量时保持透明。 */
private fun LazyListState.heroBottom(): Int {
    val first = layoutInfo.visibleItemsInfo.firstOrNull() ?: return Int.MAX_VALUE
    if (first.index > 0) {
        return 0
    }
    return first.offset + first.size
}

@Composable
internal fun SeriesPreview(source: MediaSource, pending: HomeTitle, back: () -> Unit) {
    val entry = pending.entry
    val art = entry.takeIf { it.backdropTag.isNotBlank() || it.coverTag.isNotBlank() }
    val logo = titleArtwork(source, entry, null, feed = pending.feed, wait = true)
    val library = source.libraryName.ifBlank { source.provider?.let { stringResource(it.label) }.orEmpty() }
    Box(Modifier.fillMaxSize().background(Ink).navigationBarsPadding().testTag("series-detail")) {
        Column(Modifier.fillMaxWidth()) {
            SeriesHero(source, art, entry.name, logo, pending)
            Column(Modifier.padding(horizontal = 20.dp, vertical = 5.dp)) {
                TitleMetadata(entry.titleSummary(), "", library, entry.rating)
            }
            if (!source.loading && source.openingTitle == pending) {
                TextButton(onClick = { source.openTitle(pending) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
        Box(Modifier.statusBarsPadding().padding(horizontal = 10.dp, vertical = 4.dp)) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
        }
        source.error?.let {
            Text(stringResource(it), Modifier.align(Alignment.BottomCenter).background(Panel).padding(12.dp), Orange)
        }
    }
}

@Composable
private fun CollapsedSeriesTitle(title: String, compact: Boolean) {
    AnimatedVisibility(visible = compact) {
        Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
    }
}

/** 海报和横幅使用服务端图片，缺图时保留标题和真实元数据。 */
@Composable
private fun SeriesHero(
    source: MediaSource, artwork: LibraryEntry?, title: String, logo: TitleLogo,
    pending: HomeTitle?,
) {
    val image = heroImage(source, artwork, pending, holdPreview = pending != null)
    val alpha = animateFloatAsState(if (image == null) { 0f } else { 1f }, tween(250), label = "series-art")
    val size = if (artwork == null) { Modifier.height(195.dp) } else { Modifier.heroFrame(detail = true) }
    Box(Modifier.fillMaxWidth().then(size).background(Panel)) {
        image?.let {
            Image(it, null, Modifier.matchParentSize().graphicsLayer { this.alpha = alpha.value }.testTag("series-art"),
                contentScale = ContentScale.Crop)
        }
        Box(Modifier.matchParentSize().background(WaveStyle.heroShade))
        TitleHeading(title, logo, "series-logo", Modifier.align(Alignment.BottomStart)
            .padding(horizontal = 20.dp, vertical = 7.dp))
    }
}

/** 只请求可见分集的剧照，无图时显示集号，不拿剧级海报冒充不同分集的画面。 */
@Composable
internal fun EpisodeImage(source: MediaSource, episode: EpisodeState, modifier: Modifier, playIcon: Boolean = false) {
    val entry = episode.entry
    key(entry.key, entry.coverTag) {
        val bitmap by produceState<ImageBitmap?>(null) { value = source.poster(entry, wide = true)?.asImageBitmap() }
        val pending = source.downloads.firstOrNull { it.item == entry.key && source.matches(it) }
        Box(modifier.aspectRatio(16f / 9).background(Brush.linearGradient(listOf(Color(0xFF363946), Panel)))) {
            val image = bitmap
            when {
                image != null -> Image(image, null, Modifier.matchParentSize().testTag("episode-art"), contentScale = ContentScale.Crop)
                episode.copy != null -> Artwork(episode.copy, Modifier.matchParentSize())
                else -> Text(entry.detail, Modifier.align(Alignment.Center), Color.White.copy(alpha = 0.24f),
                    fontWeight = FontWeight.Bold, fontSize = 30.sp)
            }
            if (playIcon) {
                val badge = Modifier.align(Alignment.BottomStart).padding(8.dp).size(24.dp)
                    .background(Color.Black.copy(alpha = 0.65f), CircleShape).padding(5.dp)
                if (source.quickPlayKey == entry.key) {
                    CircularProgressIndicator(badge, color = Color.White, strokeWidth = 2.dp)
                } else {
                    Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play), badge, Color.White)
                }
            }
            if (episode.copy != null) {
                DownloadMark(Modifier.align(Alignment.TopEnd).padding(7.dp))
            }
            val badge = when {
                pending != null -> "${pending.percent}%"
                episode.finished -> stringResource(R.string.watched)
                episode.duration > episode.position && episode.position > 0 -> stringResource(R.string.series_left, (episode.duration - episode.position + 59) / 60)
                episode.duration > 0 -> stringResource(R.string.series_minutes, (episode.duration + 59) / 60)
                else -> null
            }
            if (badge != null) {
                Text(badge, Modifier.align(Alignment.BottomEnd).padding(7.dp).background(Color.Black.copy(alpha = 0.65f),
                    RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 2.dp), Color.White, fontSize = 11.sp)
            }
            if (episode.position > 0 && episode.duration > 0 && !episode.finished) {
                LinearProgressIndicator(progress = { (episode.position.toFloat() / episode.duration).coerceIn(0f, 1f) },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp), color = Orange,
                    trackColor = Color.White.copy(alpha = 0.2f), drawStopIndicator = {})
            }
        }
    }
}

/** 只展示服务器实际提供的演员和导演，头像缺失时使用姓名首字。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TitlePeople(source: MediaSource, people: List<SeriesCast>) {
    val actors = remember(people) { people.sortedByDescending { it.director } }
    var focused by remember(actors) { mutableStateOf<Int?>(null) }
    if (actors.isNotEmpty()) {
        Text(stringResource(R.string.series_cast), Modifier.padding(start = 20.dp, top = 24.dp, bottom = 14.dp),
            Color.White, fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold)
        LazyRow(contentPadding = PaddingValues(horizontal = WaveStyle.gutter), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(actors) { index, actor ->
                val image by produceState<ImageBitmap?>(null, actor) {
                    val id = actor.id
                    val tag = actor.tag
                    if (id != null && tag != null) {
                        value = source.artwork("person:$id", tag)?.asImageBitmap()
                    }
                }
                Column(Modifier.width(78.dp).clip(RoundedCornerShape(14.dp)).clickable { focused = index },
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(70.dp).clip(CircleShape).background(Panel), contentAlignment = Alignment.Center) {
                        val photo = image
                        if (photo != null) {
                            Image(photo, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                        } else {
                            Text(actor.name.take(1), color = Muted, fontSize = 22.sp)
                        }
                    }
                    Text(actor.name, Modifier.padding(top = 7.dp), Color.White, fontSize = 12.sp, lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val role = if (actor.director) { stringResource(R.string.series_director) } else { actor.role }
                    if (role.isNotBlank()) {
                        Text(role, color = Muted, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    focused?.let { index ->
        WaveModalSheet(stringResource(R.string.series_cast), { focused = null }) {
            val pager = rememberPagerState(initialPage = index) { actors.size }
            HorizontalPager(pager, contentPadding = PaddingValues(horizontal = 28.dp), pageSpacing = 14.dp) { page ->
                val actor = actors[page]
                val photo by produceState<ImageBitmap?>(null, actor) {
                    val id = actor.id
                    val tag = actor.tag
                    if (id != null && tag != null) {
                        value = source.artwork("person:$id", tag)?.asImageBitmap()
                    }
                }
                Column(Modifier.fillMaxWidth().padding(bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(128.dp).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
                        val portrait = photo
                        if (portrait != null) {
                            Image(portrait, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                        } else {
                            Text(actor.name.take(1), color = Muted, fontSize = 34.sp)
                        }
                    }
                    Text(actor.name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    val role = if (actor.director) { stringResource(R.string.series_director) } else { actor.role }
                    if (role.isNotBlank()) {
                        Text(role, color = Muted)
                    }
                    val titles = remember(actor, source.catalog.allTitles) { source.filmography(actor.name) }
                    if (titles.isNotEmpty()) {
                        Text(stringResource(R.string.more_credits), color = Muted, fontSize = 13.sp)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            itemsIndexed(titles, key = { _, title -> title.key }) { _, title ->
                                HomePoster(title, Modifier.width(96.dp), { focused = null; source.openTitle(it) }, "person:${actor.id}")
                            }
                        }
                    }
                }
            }
        }
    }
}
