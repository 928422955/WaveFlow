package dev.waveflow.android

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected as isSelected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.absoluteValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 使用原片时间显示进度，不用文件大小推测视频时长。 */
@Composable
private fun Video.subtitle(): String = when {
    position > 0 && duration > 0 -> "${clock(position)} / ${clock(duration)}"
    position > 0 -> clock(position)
    (LocalContext.current.applicationContext as WaveFlowApp).source.collection.seen(uri.toString(), finished) ->
        stringResource(R.string.watched)
    duration > 0 -> clock(duration)
    else -> stringResource(R.string.on_device)
}

private val localArtwork = object : LruCache<String, ImageBitmap>(16 * 1024 * 1024) {
    /** 两种比例共用有限的内存预算，不缓存无法读取的图片。 */
    override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
}

/** 只从应用私有目录读取已生成的缩略图，缺图时显示品牌占位。 */
@Composable
internal fun Artwork(video: Video, modifier: Modifier, portrait: Boolean = false) {
    val cacheKey = "${video.cover.name}:${video.added}:$portrait"
    val cached = remember(cacheKey) { localArtwork.get(cacheKey) }
    val image by key(cacheKey) {
        produceState(cached) {
            if (cached != null) { return@produceState }
            value = withContext(Dispatchers.IO) {
                val first = if (portrait) { video.poster } else { video.cover }
                val fallback = if (portrait) { video.cover } else { video.poster }
                val bitmap = first.takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
                    ?: fallback.takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
                bitmap?.asImageBitmap()?.also { localArtwork.put(cacheKey, it) }
            }
        }
    }
    val reveal = animateFloatAsState(
        targetValue = if (image == null) { 0f } else { 1f },
        animationSpec = tween(220), label = "artwork",
    )
    Box(modifier.background(Panel), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap == null) {
            val tone = remember(video.uri) {
                val colors = listOf(Color(0xFF78533F), Color(0xFF304962), Color(0xFF474065), Color(0xFF285453))
                colors[Math.floorMod(video.uri.hashCode(), colors.size)]
            }
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(tone, Panel))), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.wave_mark), null, Modifier.size(38.dp), Color.White.copy(alpha = 0.38f))
            }
        } else {
            Image(bitmap, null, Modifier.fillMaxSize().graphicsLayer { alpha = reveal.value }, contentScale = ContentScale.Crop)
        }
    }
}

/** 仅显示有可靠时长的本地断点。 */
@Composable
private fun Progress(video: Video, modifier: Modifier) {
    if (video.duration <= 0 || video.position <= 0) {
        return
    }
    Box(modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.42f), CircleShape)) {
        val fraction = (video.position.toFloat() / video.duration).coerceIn(0f, 1f)
        Box(Modifier.fillMaxWidth(fraction).height(3.dp).background(Orange, CircleShape))
    }
}

/** 有断点时优先继续观看，否则展示最近加入的影片，横向滑动切换主视觉。 */
@Composable
internal fun Home(
    videos: List<Video>,
    onPlay: (Video) -> Unit,
    show: (Video) -> Unit,
    quick: (Video) -> Unit,
    browse: (LibraryGroup) -> Unit,
    source: MediaSource,
    openTitle: (HomeTitle) -> Unit,
    playTitle: (HomeTitle) -> Unit,
    scroll: ShelfScroll,
) {
    val options = source.collection
    val hidden = options.hidden
    val featured by remember(videos, options) {
        derivedStateOf {
            videos.asSequence().filter { video ->
                video.position > 0 && options.visible(video.uri.toString(), video.played.toString())
            }.sortedByDescending { it.played }.take(8).toList()
        }
    }
    val favorites = remember(videos) { videos.filter(Video::favorite).take(12) }
    val remoteFavorites = catalogRows(source, LibraryGroup.FAVORITES)?.first.orEmpty()
    val catalog = source.catalog
    val localOnly = source.offline || catalog.feeds.isEmpty()
    val history = remember(videos) { videos.filter { it.played > 0L && (it.position > 0 || it.finished) }.sortedByDescending { it.played }.take(12) }
    val activeShows = remember(videos) {
        videos.filter { it.position > 0 && it.episode != null }.sortedByDescending { it.played }.distinctBy { it.episode?.season }
    }
    val resume by remember(source) {
        derivedStateOf { catalog.section("Resume").filter { options.visible(it.key, it.item.date) && source.homeCopy(it) == null } }
    }
    val movies by remember(source) { derivedStateOf { catalog.section("Movie").map(source::playableTitle) } }
    val shows = catalog.section("Series")
    val fallback = remember(movies, shows) { (movies + shows).sortedByDescending { it.item.date }.take(6) }
    val hasRows = options.order.any { shelf ->
        shelf.name !in hidden && when (shelf) {
            Shelf.RESUME -> featured.isNotEmpty() || resume.isNotEmpty() || fallback.isNotEmpty() ||
                (localOnly && videos.any { it.position == 0 })
            Shelf.HISTORY -> history.isNotEmpty()
            Shelf.UNFINISHED -> activeShows.isNotEmpty()
            Shelf.SETS -> catalog.collections.isNotEmpty()
            Shelf.RECENT -> videos.isNotEmpty()
            Shelf.MOVIES -> movies.isNotEmpty()
            Shelf.SHOWS -> shows.isNotEmpty()
            Shelf.FAVORITES -> favorites.isNotEmpty() || remoteFavorites.isNotEmpty()
        }
    }
    if (!hasRows) {
        if (source.restoring || source.listingServers || catalog.feeds.any { it.loading }) {
            Box(Modifier.fillMaxWidth().padding(top = scroll.inset).padding(horizontal = 18.dp).aspectRatio(1.12f)
                .clip(RoundedCornerShape(24.dp)).background(Panel))
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                TextButton(onClick = { browse(LibraryGroup.ALL) }) { Text(stringResource(R.string.all)) }
            }
        }
        return
    }
    val state = rememberLazyListState()
    scroll.Track(state)
    LazyColumn(
        state = state,
        contentPadding = PaddingValues(top = scroll.inset + 6.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        for (shelf in options.order) {
            if (shelf.name in hidden) {
                continue
            }
            when (shelf) {
                Shelf.RESUME -> {
                    val local = featured.ifEmpty {
                        if (!source.listingServers && localOnly) { videos.filter { it.position == 0 }.take(8) } else { emptyList() }
                    }
                    if (local.isNotEmpty()) {
                        item("local-feature") { LocalFeature(local, onPlay, show, quick) }
                    }
                    val remote = resume.ifEmpty { fallback }
                    if (local.isEmpty() && remote.isNotEmpty()) {
                        item("remote-feature") { FeaturedTitles(remote.take(6), source, openTitle, playTitle) }
                    }
                    if (local.isNotEmpty() || resume.size > 6) {
                        onlineShelf(shelf, resume, openTitle)
                    }
                }
                Shelf.HISTORY -> if (history.isNotEmpty()) {
                    item("history") { VideoShelf(history, shelf.label, show, quick) { browse(LibraryGroup.ALL) } }
                }
                Shelf.UNFINISHED -> if (activeShows.isNotEmpty()) {
                    item("unfinished") { VideoShelf(activeShows, shelf.label, show, quick) { browse(LibraryGroup.STARTED) } }
                }
                Shelf.SETS -> for ((name, films) in catalog.collections.entries.take(6)) {
                    item("set:$name") {
                        Text(name, Modifier.padding(start = 20.dp, bottom = 12.dp), Color.White,
                            fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(films, key = { it.key }) { film ->
                                HomePoster(film, Modifier.fillParentMaxWidth(0.31f), openTitle, "set:$name")
                            }
                        }
                    }
                }
                Shelf.MOVIES -> onlineShelf(shelf, movies, openTitle)
                Shelf.SHOWS -> onlineShelf(shelf, shows, openTitle)
                Shelf.RECENT -> if (videos.isNotEmpty()) {
                    item("recent") { VideoShelf(videos.take(15), R.string.recent, show, quick) { browse(LibraryGroup.ALL) } }
                }
                Shelf.FAVORITES -> {
                    if (favorites.isNotEmpty()) {
                        item("favorites") { VideoShelf(favorites, R.string.favorites, show, quick) { browse(LibraryGroup.FAVORITES) } }
                    }
                    onlineShelf(shelf, remoteFavorites, openTitle)
                }
            }
        }
    }
}

/** 有本机影片时才创建轮播，断网时保留原有的续播交互。 */
@Composable
private fun LocalFeature(featured: List<Video>, onPlay: (Video) -> Unit, show: (Video) -> Unit, quick: (Video) -> Unit) {
    val pager = rememberPagerState { featured.size }
    HorizontalPager(
        state = pager,
        contentPadding = PaddingValues(horizontal = 18.dp),
        pageSpacing = 12.dp,
        key = { featured[it].uri.toString() },
    ) { index ->
        val video = featured[index]
        val anchor = "hero:${video.uri}"
        val motion = LocalPosterMotion.current
        val action = if (video.position > 0) { R.string.resume } else { R.string.play }
        val description = stringResource(action)
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.18f).graphicsLayer {
                val offset = (pager.currentPage - index + pager.currentPageOffsetFraction).absoluteValue.coerceAtMost(1f)
                scaleY = 1f - 0.08f * offset
                alpha = 1f - 0.38f * offset
            }.clip(RoundedCornerShape(24.dp))
                .semantics { testTagsAsResourceId = true }.testTag("resume_card")
                .combinedClickable(onClickLabel = description, onLongClick = { quick(video) }, onClick = { onPlay(video) }),
        ) {
            Artwork(video, Modifier.fillMaxSize().posterBounds(anchor).graphicsLayer {
                val fraction = (pager.currentPage - index + pager.currentPageOffsetFraction).coerceIn(-1f, 1f)
                translationX = size.width * fraction * 0.08f
                scaleX = 1.16f
                scaleY = 1.16f
            })
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to Color.Transparent, 0.35f to Color.Black.copy(alpha = 0.1f),
                0.78f to Color.Black.copy(alpha = 0.76f), 1f to Color(0xFF12141A),
            )))
            if (video.downloaded) {
                DownloadMark(Modifier.align(Alignment.TopEnd).padding(14.dp))
            }
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text(video.title, color = Color.White, fontSize = 26.sp, letterSpacing = (-0.5).sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(video.subtitle(), color = Color.White.copy(alpha = 0.84f), fontSize = 13.sp)
                    Progress(video, Modifier.padding(start = 14.dp).weight(1f))
                }
                Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.background(Color.White, CircleShape).padding(horizontal = 18.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.ic_play), description, Modifier.size(15.dp), Ink)
                        Text(description, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    RoundIcon(R.drawable.ic_info, R.string.detail) { motion?.selection?.origin = anchor; show(video) }
                }
            }
        }
    }
    if (featured.size > 1) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.Center) {
            repeat(featured.size) { index ->
                val active = pager.currentPage == index
                val width by animateDpAsState(if (active) { 18.dp } else { 5.dp }, label = "page-dot")
                Box(Modifier.padding(horizontal = 3.dp).width(width).height(5.dp)
                    .background(if (active) { Orange } else { Muted.copy(alpha = 0.36f) }, CircleShape))
            }
        }
    }
}

/** 首页片架按内容生成，空分类不占位置。 */
@Composable
private fun VideoShelf(
    videos: List<Video>,
    label: Int,
    show: (Video) -> Unit,
    quick: (Video) -> Unit,
    more: () -> Unit,
) {
    Section(label, more)
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(videos, key = { it.uri.toString() }) { video ->
            Poster(video, Modifier.fillParentMaxWidth(0.31f), show, quick, label)
        }
    }
}

/** 下载标识贴在封面上，不与收藏或播放进度共用语义。 */
@Composable
internal fun DownloadMark(modifier: Modifier) {
    Icon(
        painterResource(R.drawable.ic_download), stringResource(R.string.downloaded),
        modifier.size(21.dp).background(Color(0xFF64E2AB), CircleShape).padding(4.dp), Ink,
    )
}

/** 分区标题只在能跳转时显示全部入口。 */
@Composable
private fun Section(@StringRes label: Int, more: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (more != null) {
            Row(Modifier.clickable(onClick = more), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.all), color = Orange, fontSize = 13.sp)
                Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Orange)
            }
        }
    }
}

/** 长片名省略尾部，详情仍显示完整文件名。 */
@Composable
private fun Title(name: String, modifier: Modifier = Modifier) {
    Text(name, modifier, Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** 在媒体库与首页复用单个封面，缩略图点击进入详情而非误触开播。 */
@Composable
private fun Poster(video: Video, modifier: Modifier, show: (Video) -> Unit, quick: (Video) -> Unit, row: Int = 0) {
    val motion = LocalPosterMotion.current
    val anchor = "local:$row:${video.uri}"
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) { 0.95f } else { 1f }, label = "poster-press")
    Column(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .combinedClickable(
                interactionSource = touches, indication = null,
                onClickLabel = stringResource(R.string.detail),
                onLongClickLabel = stringResource(R.string.quick_actions),
                onLongClick = { quick(video) },
                onClick = { motion?.selection?.origin = anchor; show(video) },
            ),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(RoundedCornerShape(10.dp))) {
            Artwork(video, Modifier.fillMaxSize().posterBounds(anchor), portrait = true)
            Progress(video, Modifier.align(Alignment.BottomCenter))
            if (video.downloaded) {
                DownloadMark(Modifier.align(Alignment.TopStart).padding(7.dp))
            }
            if (video.favorite) {
                Icon(
                    painterResource(R.drawable.ic_starred), stringResource(R.string.saved),
                    Modifier.align(Alignment.TopEnd).padding(6.dp).background(Ink.copy(alpha = 0.65f), CircleShape)
                        .padding(6.dp).size(15.dp), Orange,
                )
            }
        }
        Title(video.title, Modifier.padding(top = 7.dp))
        if (video.duration > 0 || video.played > 0 || video.position > 0) {
            Text(video.subtitle(), color = Muted, fontSize = 12.sp, maxLines = 1)
        }
    }
}

/** 长按只打开操作面板，播放、收藏和查看详情都需要用户再次选择。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickActions(
    video: Video,
    close: () -> Unit,
    play: (Video) -> Unit,
    favorite: (Video) -> Unit,
    show: (Video) -> Unit,
    options: CollectionOptions,
) {
    ModalBottomSheet(onDismissRequest = close, containerColor = Panel) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Artwork(video, Modifier.size(62.dp, 88.dp).clip(RoundedCornerShape(10.dp)), portrait = true)
                Column(Modifier.weight(1f)) {
                    Text(video.title, fontSize = 18.sp, color = Color.White, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(video.subtitle(), color = Muted, fontSize = 14.sp)
                }
                if (video.downloaded) {
                    DownloadMark(Modifier)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = { close(); play(video) }, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_play), null, Modifier.size(15.dp))
                    val action = if (video.position > 0) { R.string.resume } else { R.string.play }
                    Text(stringResource(action), Modifier.padding(start = 8.dp), maxLines = 1)
                }
                val icon = if (video.favorite) { R.drawable.ic_starred } else { R.drawable.ic_heart }
                val label = if (video.favorite) { R.string.unfavorite } else { R.string.favorite }
                RoundIcon(icon, label) { close(); favorite(video) }
                RoundIcon(R.drawable.ic_info, R.string.detail) { close(); show(video) }
            }
            val watched = options.seen(video.uri.toString(), video.finished)
            TextButton(onClick = { options.mark(video.uri.toString(), !watched); close() }) {
                Text(stringResource(if (watched) { R.string.mark_unseen } else { R.string.mark_seen }))
            }
            if (video.position > 0 && options.visible(video.uri.toString(), video.played.toString())) {
                TextButton(onClick = {
                    options.dismiss(video.uri.toString(), video.played.toString())
                    close()
                }) { Text(stringResource(R.string.hide_resume)) }
            }
        }
    }
}

/** 选中分类保留在媒体库，横向滚动以适应长翻译。 */
@Composable
internal fun Filters(selected: LibraryGroup, change: (LibraryGroup) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        items(LibraryGroup.entries) { group ->
            val active = selected == group
            val surface by animateColorAsState(if (active) { Orange } else { Panel }, label = "filter")
            Text(
                stringResource(group.label),
                Modifier.clip(CircleShape).semantics { isSelected = active }
                    .background(surface)
                    .clickable { change(group) }.padding(horizontal = 15.dp, vertical = 9.dp),
                color = if (active) {
                    Ink
                } else {
                    Color.White
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/** 按可用宽度自适应列数，稳定索引保证收藏及排序后不串图。 */
@Composable
internal fun PosterGrid(
    videos: List<Video>, show: (Video) -> Unit, quick: (Video) -> Unit,
    remote: List<HomeTitle>, open: (HomeTitle) -> Unit, options: CollectionOptions, group: LibraryGroup, scroll: ShelfScroll,
) {
    val start = remember(group) {
        val anchor = options.scrollAnchor(group) ?: return@remember 0
        val index = videos.indexOfFirst { it.uri.toString() == anchor }
        if (index >= 0) {
            index
        } else {
            val online = remote.indexOfFirst { it.key == anchor }
            if (online >= 0) { videos.size + online } else { 0 }
        }
    }
    val state = rememberLazyGridState(initialFirstVisibleItemIndex = start)
    scroll.Track(state)
    LaunchedEffect(state, group) {
        snapshotFlow { state.isScrollInProgress }.collect { moving ->
            if (!moving && state.layoutInfo.totalItemsCount > 0) {
                options.saveAnchor(group, state.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String)
            }
        }
    }
    LazyVerticalGrid(
        state = state,
        modifier = Modifier.testTag("library-posters").posterDensity(options),
        columns = GridCells.Fixed(options.columns),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = scroll.inset + 12.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(videos, key = { it.uri.toString() }) { video ->
            Poster(video, Modifier.fillMaxWidth().animateItem(), show, quick)
        }
        items(remote, key = { it.key }) { title ->
            HomePoster(title, Modifier.fillMaxWidth().animateItem(), open)
        }
    }
}

/** 同时匹配本机文件和加载过的远端片架，不把关键词发给服务器。 */
@Composable
internal fun SearchResults(
    matches: List<Video>, show: (Video) -> Unit, quick: (Video) -> Unit,
    online: Map<Boolean, List<HomeTitle>>, open: (HomeTitle) -> Unit,
    people: List<String>, change: (String) -> Unit, indexing: Boolean,
) {
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (people.isNotEmpty()) {
            item {
                Text(stringResource(R.string.performers), color = Muted)
                LazyRow {
                    items(people) { name -> TextButton(onClick = { change(name) }) { Text(name, color = Orange) } }
                }
            }
        }
        for ((series, rows) in online) {
            item {
                Text(stringResource(if (series) { R.string.kind_show } else { R.string.kind_movie }),
                    Modifier.padding(bottom = 10.dp), color = Muted)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(rows, key = { it.key }) { title ->
                        HomePoster(title, Modifier.fillParentMaxWidth(0.34f), open)
                    }
                }
            }
        }
        if (matches.isEmpty() && online.isEmpty()) {
            item { Text(stringResource(if (indexing) { R.string.index_active } else { R.string.results_empty }), color = Muted) }
        }
        items(matches, key = { it.uri.toString() }) { video ->
            Row(
                Modifier.fillMaxWidth().animateItem().combinedClickable(
                    onLongClick = { quick(video) }, onClick = { show(video) },
                    onLongClickLabel = stringResource(R.string.quick_actions),
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(video, Modifier.size(108.dp, 68.dp).clip(RoundedCornerShape(9.dp)))
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Title(video.title)
                    Text(video.subtitle(), Modifier.padding(top = 5.dp), Muted, fontSize = 13.sp)
                }
                if (video.downloaded) {
                    DownloadMark(Modifier.padding(end = 8.dp))
                }
                Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(18.dp), Muted)
            }
        }
    }
}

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
    key(video.uri) {
        val cover = remember(video.uri, video.added) {
            localArtwork.get("${video.cover.name}:${video.added}:false")
                ?: localArtwork.get("${video.cover.name}:${video.added}:true")
        }
        MoviePage(
            tone = artworkTone(cover), title = video.title, summary = video.info.summary, overview = video.info.overview,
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
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(episode.label, Modifier.weight(1f), Color.White, fontWeight = FontWeight.Bold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.downloaded_episodes), color = Muted, fontSize = 13.sp)
                }
                LazyRow(contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(copies, key = { it.uri.toString() }) { entry ->
                        val selected = video.uri == entry.uri
                        Text(
                            "#${entry.episode?.number}  ${entry.title}",
                            Modifier.clip(CircleShape).background(if (selected) { Orange } else { Panel })
                                .clickable { show(entry) }.padding(horizontal = 16.dp, vertical = 14.dp),
                            color = if (selected) { Ink } else { Color.White },
                        )
                    }
                }
            }
            if (video.downloaded) {
                val check by produceState<CopyCheck?>(null, video.uri, source.captionStatus) {
                    value = null
                    value = source.inspectCopies(listOf(video))[video.uri]
                }
                check?.takeIf { it.issue != null || it.tracks > 0 }?.let {
                    Text(it.label(), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), if (it.issue == null) { Muted } else { Orange }, fontSize = 13.sp)
                }
            }
            if (video.downloaded && !source.offline) {
                if (source.canFetchCaptions(video)) {
                    TextButton(
                        onClick = { source.fetchCaptions(video) }, modifier = Modifier.padding(start = 8.dp),
                        enabled = !source.fetchingCaptions && !source.removing && !source.restoring,
                    ) { Text(stringResource(R.string.fetch_subtitles)) }
                    source.captionStatus?.takeIf { it.uri == video.uri }?.let {
                        Text(stringResource(it.label), Modifier.padding(horizontal = 20.dp), Muted)
                    }
                }
            }
            MovieFacts(video.bytes, listOf(R.string.resolution to video.resolution))
        }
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
