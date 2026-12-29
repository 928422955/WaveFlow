package dev.waveflow.android

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.scale
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.asImageBitmap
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
import uniffi.waveflow_mobile.EpisodeMedia
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.Original

/** 从首页进入时先沿用片架资料，原片解析完成后原位补齐版本、演职员和技术参数。 */
@Composable
internal fun MovieScreen(
    source: MediaSource, entry: LibraryEntry, pending: HomeTitle?, editions: Editions?,
    back: () -> Unit, downloads: () -> Unit, queued: () -> Unit, dismissNotice: () -> Unit,
    play: (Video, Boolean) -> Unit, stream: (OnlineMovie, Boolean) -> Unit,
) {
    val watch = rememberTransferAction(playing = true)
    val begin = rememberTransferAction()
    var options by remember { mutableStateOf(false) }
    var chosen by rememberSaveable(entry.key, source.libraryName) { mutableStateOf<String?>(null) }
    val versions = editions?.versions.orEmpty()
    val selected = chosen ?: source.preferredVersion(entry.key)
    val version = versions.find { it.id == selected }
        ?: versions.firstOrNull { source.localVersion(it) != null }
        ?: versions.firstOrNull { it.resumeAt > 0 }
        ?: versions.firstOrNull()
    val copy = version?.let(source::localVersion)
    val state = remember(entry, version, copy, source.playbackRevision) {
        version?.let { source.movieState(entry, it, copy) }
    }
    val details = editions?.details
    val media = version?.let { details?.media?.get(it.id) }
    val logo by produceState<ImageBitmap?>(null, details?.logo) {
        val tag = details?.logo
        if (tag != null) {
            value = source.artwork("logo:" + entry.key.removePrefix("video:"), tag)?.asImageBitmap()
        }
    }
    val image = heroImage(source, entry, pending)
    val tone = artworkTone(image)
    val related by produceState(emptyList<HomeTitle>(), editions?.video?.key, source.canRecommend, source.catalog.searchable) {
        if (editions != null && source.canRecommend) {
            value = source.recommendations(entry)
        }
    }
    val summary = listOf(details?.classification.orEmpty(), details?.countries.orEmpty().joinToString(" / "), entry.info().summary)
        .filter { it.isNotBlank() }.joinToString("  ·  ")
    val library = source.libraryName.ifBlank { source.provider?.let { stringResource(it.label) }.orEmpty() }
    val start: (Boolean) -> Unit = { tracks ->
        when {
            copy != null -> play(copy, tracks)
            version != null -> watch { approved ->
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
        tone = tone, logo = logo, hasArt = entry.backdropTag.isNotBlank() || entry.coverTag.isNotBlank(),
        busy = source.loading, retry = version == null && !source.loading,
        artwork = { modifier ->
            val backdrop = image
            if (backdrop != null) {
                Image(backdrop, null, modifier.testTag("movie-art"), contentScale = ContentScale.Crop)
            }
        },
        format = {
            if (version != null) {
                MovieFormat(source, versions, version, media, copy != null) {
                    chosen = it
                    source.chooseVersion(entry.key, it)
                }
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
        val alternatives = source.sourcesOf(entry, pending)
        if (alternatives.size > 1) {
            SourceChoices(source, alternatives)
        }
        if (details?.hasTrailer == true) {
            TextButton(modifier = Modifier.padding(horizontal = 12.dp), onClick = {
                watch { approved -> source.playTrailer(entry, approved) { stream(it, false) } }
            }) {
                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(16.dp))
                Text(stringResource(R.string.trailer_clip), Modifier.padding(start = 6.dp))
            }
        }
        if (details != null && details.people.isNotEmpty()) {
            TitlePeople(source, details.people)
        }
        val fields = listOf(
            R.string.video_format to media?.video.orEmpty(),
            R.string.file_format to media?.format.orEmpty(),
            R.string.audio to media?.audio.orEmpty().joinToString("\n"),
            R.string.subtitles to media?.subtitles.orEmpty().joinToString("\n"),
        )
        MovieFacts(version?.bytes ?: media?.bytes, fields) {
            if (media != null && (media.audio.isNotEmpty() || media.subtitles.isNotEmpty())) {
                TextButton(onClick = { start(true) }, enabled = !source.loading) {
                    Icon(painterResource(R.drawable.ic_cc), null, Modifier.size(18.dp))
                    Text(stringResource(R.string.play_and_choose_tracks), Modifier.padding(start = 8.dp))
                }
            }
        }
        if (related.isNotEmpty()) {
            Text(stringResource(R.string.related), Modifier.padding(start = 20.dp, top = 24.dp, bottom = 12.dp),
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(related, key = { it.key }) { title ->
                    CompositionLocalProvider(LocalPosterMotion provides null) {
                        HomePoster(title, Modifier.fillParentMaxWidth(0.31f), source::openRelated)
                    }
                }
            }
        }
    }
    if (options && editions != null) {
        DownloadOptions(source, editions, { options = false }) { option ->
            begin {
                if (source.select(option, it)) {
                    options = false
                    queued()
                }
            }
        }
    }
}

/** 版本独立于播放按钮，明确选择后不随下载任务变化自动切换。 */
@Composable
private fun MovieFormat(
    source: MediaSource, versions: List<Original>, current: Original, media: EpisodeMedia?,
    downloaded: Boolean, choose: (String) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val multiple = versions.size > 1
    val video = media?.video.orEmpty()
    val label = when {
        multiple -> current.title
        video.startsWith("3840 × ") || video.startsWith("4096 × ") -> "4K  " + video.substringAfter(" × ").substringAfter(" ")
        else -> video
    }
    if (label.isBlank() && !downloaded && !multiple) {
        return
    }
    Box {
        val edition = stringResource(R.string.play_edition)
        val selector = if (multiple) {
            Modifier.semantics { contentDescription = edition }.clickable(enabled = !source.loading) { menu = true }
        } else {
            Modifier
        }
        Row(selector.padding(vertical = if (multiple) { 10.dp } else { 3.dp }),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (downloaded) {
                Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(16.dp), Orange)
            }
            if (label.isNotBlank()) {
                Text(label, Modifier.weight(1f, fill = false).background(Panel, RoundedCornerShape(5.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp), Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!multiple && media != null) {
                if (media.audio.isNotEmpty()) {
                    Text(stringResource(R.string.movie_audio, media.audio.size), color = Muted, fontSize = 12.sp)
                }
                if (media.subtitles.isNotEmpty()) {
                    Text(stringResource(R.string.movie_captions, media.subtitles.size), color = Muted, fontSize = 12.sp)
                }
            }
            if (multiple) {
                Icon(painterResource(R.drawable.ic_down), null, Modifier.size(16.dp), Muted)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Panel) {
            for (option in versions) {
                DropdownMenuItem(
                    text = {
                        val facts = source.editions?.details?.media?.get(option.id)
                        val context = LocalContext.current
                        Column {
                            Text(option.title, color = if (option.id == current.id) { Orange } else { Color.White })
                            val description = listOfNotNull(facts?.video, facts?.audio?.firstOrNull(),
                                (option.bytes ?: facts?.bytes)?.let { Formatter.formatFileSize(context, it) })
                                .filter(String::isNotBlank).joinToString(" · ")
                            if (description.isNotBlank()) {
                                Text(description, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    trailingIcon = {
                        if (source.localVersion(option) != null) {
                            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(18.dp), Orange)
                        }
                    },
                    onClick = { choose(option.id); menu = false },
                )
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
internal fun artworkTone(image: ImageBitmap?): Color {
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
    val color by animateColorAsState(sampled, label = "movie-tone")
    return color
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
