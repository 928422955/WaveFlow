package dev.waveflow.android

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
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
        val image by produceState(first, entry.coverTag, entry.backdropTag, pending == null) {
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
private fun HomeImage(title: HomeTitle, modifier: Modifier, wide: Boolean = false) {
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
            Image(bitmap, null, Modifier.fillMaxSize().testTag("home-cover"), contentScale = ContentScale.Crop)
        }
    }
}

/** 没有本机续播时用跨来源续播或新入库作品作首屏，保留海报上部主体。 */
@Composable
internal fun FeaturedTitles(
    titles: List<HomeTitle>, source: MediaSource, open: (HomeTitle) -> Unit, play: (HomeTitle) -> Unit,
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
        state = pager, contentPadding = PaddingValues(horizontal = 18.dp), pageSpacing = 12.dp,
        key = { titles[it].key },
    ) { index ->
        val title = titles[index]
        val motion = LocalPosterMotion.current
        val anchor = "feature:${title.key}"
        val progress = title.item.progress
        val action = stringResource(if (progress > 0) { R.string.resume } else { R.string.play })
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.12f).clip(RoundedCornerShape(24.dp))
                .testTag("home-feature").combinedClickable(onLongClick = { motion?.menu?.invoke(title) }) {
                    motion?.selection?.origin = anchor.takeUnless { title.entry.folder }
                    open(title)
                },
        ) {
            val art = Modifier.fillMaxSize()
            HomeImage(title, if (title.entry.folder) { art } else { art.posterBounds(anchor) }, wide = true)
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.90f)))))
            Row(
                Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(20.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    val label = when {
                        progress > 0 -> R.string.resume
                        title.entry.folder -> R.string.home_shows
                        else -> R.string.home_movies
                    }
                    Text(stringResource(label), color = Orange, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    val logo = if (title.item.work?.startsWith("Episode:") != true) {
                        titleArtwork(source, title.entry, null, title.feed)
                    } else {
                        TitleLogo.Absent
                    }
                    TitleHeading(title.entry.name, logo, "featured-logo", Modifier.fillMaxWidth(), featured = true)
                    val detail = title.entry.info().summary
                    if (detail.isNotBlank()) {
                        Text(detail, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!title.entry.folder) {
                    Box(
                        Modifier.size(50.dp).clip(RoundedCornerShape(25.dp)).background(Color.White)
                            .semantics { contentDescription = action }
                            .clickable(enabled = !source.loading) { play(title) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (source.quickPlayKey == title.key) {
                            CircularProgressIndicator(Modifier.size(24.dp), color = Ink, strokeWidth = 2.dp)
                        } else {
                            Icon(painterResource(R.drawable.ic_play), null, Modifier.size(25.dp), Ink)
                        }
                    }
                }
            }
            if (progress > 0) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 20.dp, vertical = 9.dp),
                    color = Orange, trackColor = Color.White.copy(alpha = 0.25f), drawStopIndicator = {},
                )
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
            val art = Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(RoundedCornerShape(13.dp))
            HomeImage(title, if (title.entry.folder) { art } else { art.posterBounds(anchor) })
            if (title.item.progress > 0) {
                LinearProgressIndicator(
                    progress = { title.item.progress / 100f }, modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
                    color = Orange, trackColor = Color.White.copy(alpha = 0.25f), drawStopIndicator = {},
                )
            }
        }
        Text(title.entry.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 多来源片架按用户顺序插入，空栏目不占高度。 */
internal fun LazyListScope.onlineShelf(shelf: Shelf, titles: List<HomeTitle>, open: (HomeTitle) -> Unit) {
    if (titles.isEmpty()) {
        return
    }
    item(shelf.name) {
        Text(stringResource(shelf.label), Modifier.padding(start = 20.dp, bottom = 12.dp), color = Color.White,
            fontSize = 20.sp, fontWeight = FontWeight.Bold)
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
