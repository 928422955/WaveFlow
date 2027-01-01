package dev.waveflow.android

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.scale
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.waveflow_mobile.LibraryEntry

/** 从首页进入时先沿用片架资料，原片解析完成后原位补齐版本、演职员和技术参数。 */
@Composable
internal fun MovieScreen(
    source: MediaSource, entry: LibraryEntry, pending: HomeTitle?, editions: Editions?,
    back: () -> Unit, downloads: () -> Unit, queued: () -> Unit, dismissNotice: () -> Unit,
    play: (Video, Boolean) -> Unit, stream: (OnlineMovie, Boolean) -> Unit, entered: Boolean,
) {
    val section by produceState(0, entered, entry.key, editions != null) {
        if (entered && editions != null) {
            withFrameNanos { }
            for (next in 1..3) {
                withFrameNanos { value = next }
            }
        }
    }
    val watch = if (entered) { rememberTransferAction(playing = true) } else { null }
    var options by remember { mutableStateOf(false) }
    var choosingVersion by remember(entry.key) { mutableStateOf(false) }
    var chosen by rememberSaveable(entry.key, source.libraryName) { mutableStateOf<String?>(null) }
    val versions = editions?.versions.orEmpty()
    val selected = chosen ?: remember(entered, entry.key, source.artworkOwner) {
        if (entered) { source.preferredVersion(entry.key) } else { null }
    }
    val version = versions.find { it.id == selected }
        ?: versions.firstOrNull { source.localVersion(it) != null }
        ?: versions.firstOrNull { it.resumeAt > 0 }
        ?: source.preferredOriginal(versions)
    val copy = version?.let(source::localVersion)
    val state = remember(entry, version, copy, source.playbackRevision) {
        version?.let { source.movieState(entry, it, copy) }
    }
    val details = editions?.details
    val media = version?.let { details?.media?.get(it.id) }
    val logo = titleArtwork(
        source, entry, details?.logo, feed = pending?.feed,
        resolved = editions != null, wait = editions == null,
    )
    val image = heroImage(source, entry, pending, holdPreview = !entered)
    val tone = artworkTone(image.takeIf { entered })
    val related by produceState(emptyList<HomeTitle>(), section >= 2, editions?.video?.key, source.canRecommend, source.catalog.searchable) {
        if (section >= 2 && editions != null && source.canRecommend) {
            value = source.recommendations(entry)
        }
    }
    val summary = remember(entry, details) {
        entry.titleSummary(details?.countries.orEmpty(), details?.classification.orEmpty())
    }
    val library = source.libraryName.ifBlank { source.provider?.let { stringResource(it.label) }.orEmpty() }
    val start: (Boolean) -> Unit = { tracks ->
        when {
            copy != null -> play(copy, tracks)
            version != null -> watch?.invoke { approved ->
                source.play(version, approved, { play(it, tracks) }, { stream(it, tracks) })
            }
            pending != null -> source.openTitle(pending)
        }
    }
    MoviePage(
        modifier = if (options) { Modifier.clearAndSetSemantics {} } else { Modifier },
        title = entry.name, summary = summary, overview = entry.overview, library = library,
        duration = state?.duration ?: (entry.minutes * 60), position = state?.position ?: entry.position,
        finished = state?.finished ?: entry.finished, back = back, play = { start(false) },
        tone = tone, entered = entered, rating = entry.rating, logo = logo,
        hasArt = entry.backdropTag.isNotBlank() || entry.coverTag.isNotBlank(),
        busy = entered && source.loading, retry = entered && version == null && !source.loading,
        artwork = { modifier ->
            val backdrop = image
            if (backdrop != null) {
                Image(backdrop, null, modifier.testTag("movie-art"), contentScale = ContentScale.Crop)
            }
        },
        format = {
            if (version != null) {
                MovieFormat(media, version.takeIf { versions.size > 1 }, copy != null, source.loading,
                    choose = { choosingVersion = true }, playWithTracks = { start(true) })
            } else {
                Spacer(Modifier.height(30.dp))
            }
        },
        actions = {
            if (source.mediaServer) {
                val liked = pending?.let { source.favoriteTitle(entry.key, it.feed.id) } ?: source.favoriteTitle(entry.key)
                MovieFavorite(liked, enabled = version != null) { source.toggleTitle(entry.key) }
            }
            if (editions != null) {
                MovieDownload(source, editions, downloads) {
                    dismissNotice()
                    source.refreshEstimate()
                    options = true
                }
            } else {
                MovieAction(R.drawable.ic_download, R.string.originals, enabled = false) {}
            }
        },
        notice = {
            if (!options) {
                source.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
    ) {
        if (section < 1) {
            return@MoviePage
        }
        val alternatives = remember(entry, pending, source.catalog.allTitles, source.artworkOwner) {
            source.sourcesOf(entry, pending)
        }
        if (alternatives.size > 1) {
            SourceChoices(source, alternatives)
        }
        if (details?.hasTrailer == true) {
            TextButton(modifier = Modifier.padding(horizontal = 12.dp), onClick = {
                watch?.invoke { approved -> source.playTrailer(entry, approved) { stream(it, false) } }
            }) {
                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(16.dp))
                Text(stringResource(R.string.trailer_clip), Modifier.padding(start = 6.dp))
            }
        }
        if (details != null && details.people.isNotEmpty()) {
            TitlePeople(source, details.people)
        }
        if (section < 2) {
            return@MoviePage
        }
        val fields = remember(media) {
            media?.let { it.fileAndVideoRows() + it.trackRows() }.orEmpty()
        }
        val size = version?.bytes ?: media?.bytes ?: copy?.bytes?.takeIf { it > 0 }
        val querySize: (() -> Unit)? = if (size == null && version != null && !source.offline &&
            !source.running && source.batch == null && editions?.remaining?.get(version.id) == null
        ) {
            { source.checkSizes(mapOf(entry.key to version.id)) }
        } else {
            null
        }
        MovieFacts(size, fields, checkSize = querySize, checking = source.loading)
        if (section >= 3 && related.isNotEmpty()) {
            Text(stringResource(R.string.related), Modifier.padding(start = 20.dp, top = 24.dp, bottom = 12.dp),
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(related, key = { it.key }) { title ->
                    CompositionLocalProvider(LocalPosterMotion provides null) {
                        HomePoster(title, Modifier.fillParentMaxWidth(0.31f), source::openRelated)
                    }
                }
            }
        }
    }
    if (choosingVersion && version != null) {
        GestureSheet(stringResource(R.string.play_edition), dismiss = { choosingVersion = false }, background = Panel) { hide ->
            val context = LocalContext.current
            LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
                items(versions, key = { it.id }) { option ->
                    val facts = details?.media?.get(option.id)
                    val active = option.id == version.id
                    if (option != versions.first()) {
                        SheetDivider(inset = true)
                    }
                    Row(Modifier.fillMaxWidth().selectable(active) {
                        chosen = option.id
                        source.chooseVersion(entry.key, option.id)
                        hide()
                    }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(option.title, color = if (active) { Orange } else { Color.White }, fontSize = WaveStyle.body)
                            val description = listOfNotNull(facts?.resolution, facts?.videoCodec, facts?.dynamicRange,
                                facts?.videoBitrate?.takeIf { it > 0 }?.let { "%.1f Mbps".format(it / 1_000_000.0) },
                                facts?.audio?.firstOrNull()?.description(),
                                (option.bytes ?: facts?.bytes)?.let { Formatter.formatFileSize(context, it) })
                                .filter(String::isNotBlank).joinToString(" · ")
                            if (description.isNotBlank()) {
                                Text(description, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (source.localVersion(option) != null) {
                            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(18.dp), Orange)
                        }
                    }
                }
            }
        }
    }
    if (options && editions != null) {
        val begin = rememberTransferAction()
        DownloadOptions(source, editions, { options = false }) { option ->
            begin {
                if (source.select(option)) {
                    options = false
                    queued()
                }
            }
        }
    }
}

/** 只显示本账号当前作品的任务，已入队或已下载时直接进入管理页。 */
@Composable
private fun MovieDownload(source: MediaSource, editions: Editions, downloads: () -> Unit, select: () -> Unit) {
    val task = source.downloads.firstOrNull { it.item == editions.video.key && source.matches(it) }
    when {
        editions.versions.all { source.localVersion(it) != null } ->
            MovieAction(R.drawable.ic_storage, R.string.downloads, click = downloads)
        task != null && (source.running || editions.versions.size == 1) -> {
            val status = if (task.error == null) { "${task.percent}%" } else { stringResource(R.string.manage_copies) }
            val label = stringResource(R.string.downloads)
            TextButton(onClick = downloads, modifier = Modifier.semantics { contentDescription = label }) { Text(status) }
        }
        else -> MovieAction(R.drawable.ic_download, R.string.originals, !source.loading && !source.removing, select)
    }
}

/** 从背景缩略图提取暗色调，失效图回退到片库底色，标题保持高对比度。 */
@Composable
internal fun artworkTone(image: ImageBitmap?): State<Color> {
    val sampled by produceState(Ink, image) {
        if (image == null) {
            value = Ink
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            val bitmap = image.asAndroidBitmap()
            if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) {
                return@withContext Ink
            }
            val small = bitmap.scale(8, 8)
            val pixels = IntArray(64)
            small.getPixels(pixels, 0, 8, 0, 0, 8, 8)
            if (small !== bitmap) {
                small.recycle()
            }
            val red = pixels.sumOf { it shr 16 and 255 } / 64
            val green = pixels.sumOf { it shr 8 and 255 } / 64
            val blue = pixels.sumOf { it and 255 } / 64
            Color(10 + red / 4, 11 + green / 4, 15 + blue / 4)
        }
    }
    return animateColorAsState(sampled, animationSpec = tween(220), label = "movie-tone")
}

/** 切源只打开对应版本页，不直接耗费流量播放；离线时仍可从本机入口播放。 */
@Composable
internal fun SourceChoices(source: MediaSource, titles: List<HomeTitle>) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
        items(titles, key = { it.key }) { candidate ->
            val server = candidate.feed.server
            val label = listOfNotNull(server?.label, candidate.item.library, server?.username)
                .filter(String::isNotBlank).distinct().joinToString(" · ")
            val active = source.currentFeed(candidate) && candidate.entry.key == source.editions?.video?.key
            TextButton(onClick = { source.openTitle(candidate) }, enabled = !active && !source.loading && !source.offline) {
                if (source.homeCopy(candidate) != null) {
                    Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(16.dp))
                }
                Text(label.ifBlank { stringResource(R.string.sources) }, color = if (active) { Orange } else { Color.White })
            }
        }
    }
}
