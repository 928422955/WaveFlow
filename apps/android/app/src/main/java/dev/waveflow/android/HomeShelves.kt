package dev.waveflow.android

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.TextButton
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.waveflow_mobile.LibraryEntry

/** 首帧复用同账号的缩略图，后台补横图，失败时不清空原图。 */
@Composable
internal fun heroImage(source: MediaSource, entry: LibraryEntry?, pending: HomeTitle?, holdPreview: Boolean = false): ImageBitmap? {
    if (entry == null) {
        return null
    }
    val owner = pending?.feed?.owner ?: source.artworkOwner
    return key(owner, entry.key) {
        val first = remember { source.previewArt(entry, pending)?.asImageBitmap() }
        val defer = holdPreview && first != null
        val image by produceState(first, entry.coverTag, entry.backdropTag, pending == null, defer) {
            if (defer) { return@produceState }
            val art = if (pending != null) { pending.feed.poster(entry, true) } else { source.poster(entry, true) }
            if (art != null) {
                value = art.asImageBitmap()
            }
        }
        if (holdPreview && first != null) { first } else { image }
    }
}

/** 首页只拉取可见条目的图片，图片按服务器账号隔离。 */
@Composable
internal fun HomeImage(title: HomeTitle, modifier: Modifier, wide: Boolean = false) {
    val poster by key(title.feed, title.entry.key, wide) {
        val initial = remember(title.feed.owner, title.entry.coverTag, title.entry.backdropTag) {
            title.feed.thumbnail(title.entry, wide)?.asImageBitmap()
        }
        produceState(initial, title.feed.owner, title.entry.coverTag, title.entry.backdropTag) {
            title.feed.poster(title.entry, wide)?.let { value = it.asImageBitmap() }
        }
    }
    val bitmap = poster
    Box(modifier.background(Panel), contentAlignment = Alignment.Center) {
        if (bitmap != null) {
            Image(bitmap, null, Modifier.fillMaxSize().testTag("home-cover"), contentScale = ContentScale.Crop,
                alignment = if (wide) { BiasAlignment(0f, -0.32f) } else { Alignment.Center })
        } else {
            Icon(painterResource(R.drawable.wave_mark), null, Modifier.size(26.dp).testTag("home-cover-loading"), Muted.copy(alpha = 0.38f))
        }
    }
}

/** 首页优先展示新入库作品，没有可用新片时显示跨来源续播。 */
@Composable
internal fun FeaturedTitles(
    titles: List<HomeTitle>, source: MediaSource, open: (HomeTitle) -> Unit, play: (HomeTitle) -> Unit,
    upcoming: Boolean = false,
) {
    val pager = rememberPagerState { titles.size }
    LaunchedEffect(pager.settledPage, titles) {
        delay(380)
        if (source.posters.unmeteredRoute == null) {
            return@LaunchedEffect
        }
        for (offset in listOf(1, -1)) {
            val adjacent = titles.getOrNull(pager.settledPage + offset) ?: continue
            adjacent.feed.poster(adjacent.entry, true)
            if (adjacent.item.work?.startsWith("Episode:") != true) {
                source.titleImage(adjacent.entry, null, adjacent.feed)
            }
        }
    }
    HorizontalPager(
        state = pager, pageSpacing = 0.dp,
        key = { titles[it].key },
    ) { index ->
        val title = titles[index]
        val motion = LocalPosterMotion.current
        val anchor = "feature:${title.key}"
        val progress = title.item.progress
        val action = stringResource(when {
            upcoming -> R.string.next_episode
            title.entry.position > 0 -> R.string.resume
            else -> R.string.play
        })
        Box(
            Modifier.heroFrame()
                .testTag("home-feature").combinedClickable(onLongClick = { motion?.menu?.invoke(title) }) {
                    motion?.selection?.origin = anchor.takeUnless { title.entry.folder }
                    if (title.seriesGroup != null) { play(title) } else { open(title) }
                },
        ) {
            val art = Modifier.fillMaxSize()
            HomeImage(title, if (title.entry.folder) { art } else { art.posterBounds(anchor) }, wide = true)
            Box(Modifier.matchParentSize().background(WaveStyle.heroShade).background(WaveStyle.titleShade))
            Column(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .padding(horizontal = WaveStyle.gutter, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val logo = if (title.seriesGroup == null) {
                    titleArtwork(source, title.entry, null, title.feed)
                } else {
                    TitleLogo.Absent
                }
                TitleHeading(title.entry.name, logo, "featured-logo", Modifier.fillMaxWidth(), featured = true)
                val duration = if (title.entry.minutes > 0) { movieTime(title.entry.minutes * 60) } else { "" }
                val detail = listOf(title.entry.detail, title.entry.genres.firstOrNull().orEmpty(), duration, title.item.library)
                    .filter(String::isNotBlank).joinToString("   ")
                if (detail.isNotBlank()) {
                    Text(detail, color = Color.White.copy(alpha = 0.84f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (progress > 0) {
                    LinearProgressIndicator(
                        progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = Orange, trackColor = Color.White.copy(alpha = 0.25f), drawStopIndicator = {},
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val label = if (title.entry.folder) { stringResource(R.string.series_choose) } else { action }
                    Row(
                        Modifier.clip(CircleShape).background(Color.White)
                            .semantics { contentDescription = label }
                            .clickable(enabled = !source.loading) {
                                if (title.entry.folder) {
                                    motion?.selection?.origin = null
                                    open(title)
                                } else {
                                    play(title)
                                }
                            }.heightIn(min = 48.dp).padding(horizontal = 23.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (source.quickPlayKey == title.key) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = Ink, strokeWidth = 2.dp)
                        } else {
                            Icon(painterResource(if (title.entry.folder) { R.drawable.ic_library } else { R.drawable.ic_play }),
                                null, Modifier.size(16.dp), Ink)
                        }
                        Text(label, color = Ink, fontSize = WaveStyle.body, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    val saved = source.favoriteTitle(title.entry.key, title.feed.id)
                    MovieFavorite(saved) {
                        source.toggleTitle(title.entry.key, title.feed.id)
                    }
                    FeatureDots(pager.currentPage, titles.size, Modifier.weight(1f))
                }
            }
        }
    }
}

/** 片架和搜索结果点击直达对应来源的详情，不依赖当前浏览器目录。 */
@Composable
internal fun HomePoster(title: HomeTitle, modifier: Modifier, open: (HomeTitle) -> Unit, row: String = "grid") {
    val motion = LocalPosterMotion.current
    val anchor = "$row:${title.key}"
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) { 0.95f } else { 1f }, label = "online-press")
    Column(modifier.graphicsLayer { scaleX = scale; scaleY = scale }
        .combinedClickable(interactionSource = touches, indication = null,
            onLongClick = motion?.let { { it.menu(title) } }) {
            motion?.selection?.origin = anchor.takeUnless { title.entry.folder }
            open(title)
        }, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Box {
            val art = Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(WaveStyle.poster)
            HomeImage(title, if (title.entry.folder) { art } else { art.posterBounds(anchor) })
            if (title.item.progress > 0) {
                LinearProgressIndicator(
                    progress = { title.item.progress / 100f }, modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                    color = Orange, trackColor = Color.White.copy(alpha = 0.25f), drawStopIndicator = {},
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title.entry.name, color = Color.White, fontSize = WaveStyle.body, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val label = listOf(title.entry.detail, title.entry.genres.firstOrNull().orEmpty())
                .filter(String::isNotBlank).joinToString(" · ")
            if (label.isNotBlank()) {
                Text(label, color = Muted, fontSize = WaveStyle.note, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** 多来源片架按用户顺序插入，空栏目不占高度。 */
internal fun LazyListScope.onlineShelf(shelf: Shelf, titles: List<HomeTitle>, open: (HomeTitle) -> Unit) {
    if (titles.isEmpty()) {
        return
    }
    item(shelf.name) {
        Text(stringResource(shelf.label), Modifier.padding(start = 20.dp, bottom = 12.dp), color = Color.White,
            fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold)
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(titles, key = { it.key }) { title ->
                HomePoster(title, Modifier.fillParentMaxWidth(0.31f).animateItem(), open, shelf.name)
            }
        }
    }
}

/** 长按只操作当前海报所属账号，不用切换浏览会话。 */
@Composable
internal fun OnlineActions(
    source: MediaSource, title: HomeTitle, close: () -> Unit, open: (HomeTitle) -> Unit, play: (HomeTitle) -> Unit,
) {
    val liked = source.favoriteTitle(title.entry.key, title.feed.id)
    GestureSheet(stringResource(R.string.quick_actions), dismiss = close, background = Panel) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HomeImage(title, Modifier.size(58.dp, 86.dp).clip(RoundedCornerShape(10.dp)))
                Column(Modifier.weight(1f)) {
                    Text(title.entry.name, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(title.item.library.ifBlank { title.feed.server?.label.orEmpty() }, fontSize = 13.sp, color = Muted, maxLines = 1)
                }
                if (!title.entry.folder) {
                    RoundIcon(R.drawable.ic_play, R.string.play) { close(); play(title) }
                }
                RoundIcon(if (liked) { R.drawable.ic_starred } else { R.drawable.ic_heart },
                    if (liked) { R.string.unfavorite } else { R.string.favorite }) {
                    source.toggleTitle(title.entry.key, title.feed.id)
                    close()
                }
                RoundIcon(R.drawable.ic_info, R.string.detail) { close(); open(title) }
            }
            SheetDivider()
            val watched = source.collection.seen(title.key, title.entry.finished)
            TextButton(onClick = { source.collection.mark(title.key, !watched); close() }) {
                Text(stringResource(if (watched) { R.string.mark_unseen } else { R.string.mark_seen }))
            }
            if (title.item.progress > 0 && source.collection.visible(title.key, title.item.date)) {
                TextButton(onClick = { source.collection.dismiss(title.key, title.item.date); close() }) {
                    Text(stringResource(R.string.hide_resume))
                }
            }
        }
    }
}
