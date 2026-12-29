package dev.waveflow.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
internal fun heroImage(source: MediaSource, entry: LibraryEntry?, pending: HomeTitle?): ImageBitmap? {
    if (entry == null) {
        return null
    }
    val first = remember(entry.key) { source.previewArt(entry, pending)?.asImageBitmap() }
    val image by produceState(first, entry.key, entry.coverTag, entry.backdropTag, pending == null) {
        val art = if (pending != null) { pending.feed.poster(entry, true) } else { source.poster(entry, true) }
        if (art != null) {
            value = art.asImageBitmap()
        }
    }
    return image
}

/** 首页只拉取可见条目的图片，图片按服务器账号隔离。 */
@Composable
private fun HomeImage(title: HomeTitle, modifier: Modifier, wide: Boolean = false) {
    val poster by key(title.feed, title.entry.key, wide) {
        produceState<ImageBitmap?>(null, title.entry.coverTag, title.entry.backdropTag) {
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
private fun FeaturedTitles(
    titles: List<HomeTitle>, source: MediaSource, open: (HomeTitle) -> Unit, play: (HomeTitle) -> Unit,
) {
    val pager = rememberPagerState { titles.size }
    HorizontalPager(
        state = pager, contentPadding = PaddingValues(horizontal = 18.dp), pageSpacing = 12.dp,
        key = { titles[it].key },
    ) { index ->
        val title = titles[index]
        val progress = title.item.progress
        val action = stringResource(if (progress > 0) { R.string.resume } else { R.string.play })
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.12f).clip(RoundedCornerShape(24.dp))
                .testTag("home-feature").clickable { open(title) },
        ) {
            HomeImage(title, Modifier.fillMaxSize(), wide = true)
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
                    Text(title.entry.name, color = Color.White, fontSize = 27.sp, lineHeight = 31.sp,
                        fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
internal fun HomePoster(title: HomeTitle, modifier: Modifier, open: (HomeTitle) -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) { 0.95f } else { 1f }, label = "online-press")
    Column(modifier.graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = touches, indication = null) { open(title) }, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Box {
            HomeImage(title, Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(RoundedCornerShape(13.dp)))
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

/** 按内容分类混排多台服务器；没有结果的片架不占空间。 */
internal fun LazyListScope.onlineShelves(
    source: MediaSource, localResume: Boolean, open: (HomeTitle) -> Unit, play: (HomeTitle) -> Unit,
) {
    val catalog = source.catalog
    val resume = catalog.section("Resume")
    val movies = catalog.section("Movie")
    val shows = catalog.section("Series")
    val featured = resume.ifEmpty { (movies + shows).sortedByDescending { it.item.date } }.take(6)
    if (featured.isEmpty() && !localResume && (source.restoring || source.listingServers || catalog.feeds.any { it.loading })) {
        item("catalog-loading") {
            Box(Modifier.fillMaxWidth().padding(horizontal = 18.dp).aspectRatio(1.12f).clip(RoundedCornerShape(24.dp)).background(Panel))
        }
    }
    if (!localResume && featured.isNotEmpty()) {
        item("remote-feature") { FeaturedTitles(featured, source, open, play) }
    }
    val rows = listOf(R.string.resume to resume, R.string.home_movies to movies, R.string.home_shows to shows)
    for ((label, titles) in rows) {
        if (titles.isEmpty() || (label == R.string.resume && !localResume && titles.size <= featured.size)) {
            continue
        }
        item(label) {
            Text(stringResource(label), Modifier.padding(start = 20.dp, bottom = 12.dp), color = Color.White,
                fontSize = 20.sp, fontWeight = FontWeight.Bold)
            LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(titles, key = { it.key }) { title ->
                    HomePoster(title, Modifier.fillParentMaxWidth(0.31f).animateItem(), open)
                }
            }
        }
    }
}
