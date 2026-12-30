package dev.waveflow.android

import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.grid.GridItemSpan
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

/** 播放过渡只复用本机已解码的图，不为首帧额外读盘。 */
internal fun Video.launchImage(): ImageBitmap? =
    localArtwork.get("${cover.name}:$added:false") ?: localArtwork.get("${cover.name}:$added:true")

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

/** 本地和在线断点按观看时间混排；缺少有效时间的服务端记录保留原顺序。 */
private sealed class ResumeCard(val key: String, val played: Long) {
    class Local(val video: Video) : ResumeCard("local:${video.uri}", video.played)
    class Remote(val title: HomeTitle) : ResumeCard("remote:${title.key}", title.playedAt)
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
    val highlights = remember(movies, shows, resume) {
        val continuing = resume.mapTo(hashSetOf()) { it.key }
        (movies + shows).filterNot { it.key in continuing || it.item.progress > 0 }
            .sortedByDescending { it.item.date }.take(6)
    }
    val hasRows = options.order.any { shelf ->
        shelf.name !in hidden && when (shelf) {
            Shelf.RESUME -> featured.isNotEmpty() || resume.isNotEmpty() || highlights.isNotEmpty() ||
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
            Box(Modifier.heroFrame().background(WaveStyle.heroShade))
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                TextButton(onClick = { browse(LibraryGroup.ALL) }) { Text(stringResource(R.string.all)) }
            }
        }
        return
    }
    val local = remember(videos, featured, highlights, localOnly, source.listingServers) {
        when {
            highlights.isNotEmpty() -> emptyList()
            !localOnly || source.listingServers -> featured.take(1)
            else -> featured.take(1) + videos.asSequence().filter { it.position == 0 }.take(5).toList()
        }
    }
    val promoteRemote = highlights.isEmpty() && local.isEmpty()
    val remote = if (promoteRemote) { resume.take(1) } else { highlights }
    val localRow = if (local.isEmpty()) { featured } else { featured.drop(1) }
    val remoteRow = if (promoteRemote) { resume.drop(1) } else { resume }
    val cards = remember(localRow, remoteRow) {
        (localRow.map(ResumeCard::Local) + remoteRow.map(ResumeCard::Remote)).sortedByDescending { it.played }
    }
    val immersive = options.order.firstOrNull { it.name !in hidden } == Shelf.RESUME &&
        (local.isNotEmpty() || remote.isNotEmpty())
    val state = rememberLazyListState()
    scroll.Track(state)
    LazyColumn(
        state = state,
        contentPadding = PaddingValues(top = if (immersive) { 0.dp } else { scroll.inset + 6.dp }, bottom = WaveStyle.bottomSpace),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        for (shelf in options.order) {
            if (shelf.name in hidden) {
                continue
            }
            when (shelf) {
                Shelf.RESUME -> {
                    if (local.isNotEmpty()) {
                        item("local-feature") { LocalFeature(local, onPlay, show, quick) }
                    }
                    if (remote.isNotEmpty()) {
                        item("remote-feature") { FeaturedTitles(remote, source, openTitle, playTitle) }
                    }
                    if (cards.isNotEmpty()) {
                        item("continue-watching:${cards.first().key}") {
                            Section(shelf.label) { browse(LibraryGroup.STARTED) }
                            LazyRow(contentPadding = PaddingValues(horizontal = WaveStyle.gutter),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(cards, key = { it.key }) { card ->
                                    if (card is ResumeCard.Local) {
                                        val video = card.video
                                        ResumeTile(video.title, video.subtitle(), Modifier.fillParentMaxWidth(0.55f),
                                            play = { onPlay(video) }, more = { quick(video) }) {
                                            Artwork(video, Modifier.fillMaxSize())
                                            Progress(video, Modifier.align(Alignment.BottomCenter))
                                        }
                                        return@items
                                    }
                                    val title = (card as ResumeCard.Remote).title
                                    val menu = LocalPosterMotion.current?.menu
                                    val label = listOfNotNull(
                                        title.entry.position.takeIf { it > 0 }?.let { clock(it) },
                                        title.item.library.ifBlank { title.feed.server?.label.orEmpty() }.ifBlank { null },
                                    ).joinToString(" · ")
                                    ResumeTile(title.entry.name, label, Modifier.fillParentMaxWidth(0.56f),
                                        play = { playTitle(title) }, more = { menu?.invoke(title) }) {
                                        HomeImage(title, Modifier.fillMaxSize(), wide = true)
                                        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp)
                                            .background(Color.White.copy(alpha = 0.2f))) {
                                            Box(Modifier.fillMaxWidth((title.item.progress / 100f).coerceIn(0f, 1f))
                                                .height(3.dp).background(Orange))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Shelf.HISTORY -> if (history.isNotEmpty()) {
                    item("history") { VideoShelf(history, shelf.label, show, quick) { browse(LibraryGroup.HISTORY) } }
                }
                Shelf.UNFINISHED -> if (activeShows.isNotEmpty()) {
                    item("unfinished") { VideoShelf(activeShows, shelf.label, show, quick) { browse(LibraryGroup.STARTED) } }
                }
                Shelf.SETS -> for ((name, films) in catalog.collections.entries.take(6)) {
                    item("set:$name") {
                        Text(name, Modifier.padding(start = 20.dp, bottom = 12.dp), Color.White,
                            fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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

/** 横向续播卡点按即播放，长按保留详情与管理入口。 */
@Composable
private fun ResumeTile(
    title: String, description: String, modifier: Modifier,
    play: () -> Unit, more: () -> Unit, content: @Composable BoxScope.() -> Unit,
) {
    Column(modifier.combinedClickable(onClick = play, onLongClick = more)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.78f).clip(WaveStyle.poster)) {
            content()
            Box(Modifier.matchParentSize().padding(bottom = 3.dp).background(WaveStyle.tileShade))
            Icon(painterResource(R.drawable.ic_play), stringResource(R.string.resume),
                Modifier.align(Alignment.BottomStart).padding(10.dp).size(28.dp)
                    .background(Ink.copy(alpha = 0.42f), CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.56f), CircleShape).padding(7.dp), Color.White)
        }
        Title(title, Modifier.padding(top = 7.dp))
        if (description.isNotBlank()) {
            Text(description, color = Muted, fontSize = WaveStyle.note, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 有本机影片时才创建轮播，断网时保留原有的续播交互。 */
@Composable
private fun LocalFeature(featured: List<Video>, onPlay: (Video) -> Unit, show: (Video) -> Unit, quick: (Video) -> Unit) {
    val pager = rememberPagerState { featured.size }
    HorizontalPager(
        state = pager,
        pageSpacing = 0.dp,
        key = { featured[it].uri.toString() },
    ) { index ->
        val video = featured[index]
        val anchor = "hero:${video.uri}"
        val motion = LocalPosterMotion.current
        val action = if (video.position > 0) { R.string.resume } else { R.string.play }
        val description = stringResource(action)
        Box(
            Modifier.heroFrame().clipToBounds().graphicsLayer {
                val offset = (pager.currentPage - index + pager.currentPageOffsetFraction).absoluteValue.coerceAtMost(1f)
                alpha = 1f - 0.38f * offset
            }
                .semantics { testTagsAsResourceId = true }.testTag("resume_card")
                .combinedClickable(onClickLabel = description, onLongClick = { quick(video) }, onClick = { onPlay(video) }),
        ) {
            Artwork(video, Modifier.fillMaxSize().posterBounds(anchor).graphicsLayer {
                val fraction = (pager.currentPage - index + pager.currentPageOffsetFraction).coerceIn(-1f, 1f)
                translationX = size.width * fraction * 0.08f
                scaleX = 1.16f
                scaleY = 1.16f
            })
            Box(Modifier.matchParentSize().background(WaveStyle.heroShade).background(WaveStyle.titleShade))
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = WaveStyle.gutter, vertical = 12.dp)) {
                if (video.downloaded) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(painterResource(R.drawable.ic_download), null, Modifier.size(14.dp), Orange)
                        Text(stringResource(R.string.downloaded), color = Color.White, fontSize = WaveStyle.note)
                    }
                }
                Text(video.title, color = Color.White, fontSize = 28.sp, letterSpacing = (-0.5).sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(video.subtitle(), color = Color.White.copy(alpha = 0.84f), fontSize = 13.sp)
                    video.episode?.let {
                        Text(it.label, Modifier.padding(start = 10.dp).weight(1.55f, fill = false), color = Muted,
                            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Progress(video, Modifier.padding(start = 14.dp).weight(1f))
                }
                Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.background(Color.White, CircleShape).heightIn(min = 46.dp).padding(horizontal = 18.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.ic_play), description, Modifier.size(15.dp), Ink)
                        Text(description, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    RoundIcon(R.drawable.ic_info, R.string.detail) { motion?.selection?.origin = anchor; show(video) }
                    FeatureDots(pager.currentPage, featured.size, Modifier.weight(1f))
                }
            }
        }
    }
}

/** 分页指示与操作同行；紧凑窗口隐藏非必要指示，不挤压播放入口。 */
@Composable
internal fun FeatureDots(current: Int, count: Int, modifier: Modifier) {
    if (count < 2) {
        return
    }
    Row(modifier.clipToBounds(), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End)) {
        repeat(count) { index ->
            val selected = current == index
            val width by animateDpAsState(if (selected) { 20.dp } else { 5.dp }, tween(180), label = "page-dot")
            Box(Modifier.width(width).height(5.dp)
                .background(if (selected) { Color.White } else { Color.White.copy(alpha = 0.35f) }, CircleShape))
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
        modifier.size(23.dp).background(Ink.copy(alpha = 0.80f), CircleShape).padding(4.dp), Orange,
    )
}

/** 分区标题只在能跳转时显示全部入口。 */
@Composable
private fun Section(@StringRes label: Int, more: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), Color.White, fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold)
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
    Text(name, modifier, Color.White, fontSize = WaveStyle.body, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(WaveStyle.poster)) {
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
    WaveModalSheet(stringResource(R.string.quick_actions), close) {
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
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (selected.ordinal - 1).coerceAtLeast(0))
    LaunchedEffect(selected) {
        val layout = state.layoutInfo
        val active = layout.visibleItemsInfo.firstOrNull { it.index == selected.ordinal }
        if (active == null || active.offset < 0 || active.offset + active.size > layout.viewportEndOffset) {
            state.scrollToItem((selected.ordinal - 1).coerceAtLeast(0))
        }
    }
    LazyRow(
        state = state,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        items(LibraryGroup.entries) { group ->
            val active = selected == group
            val surface by animateColorAsState(if (active) { Orange.copy(alpha = 0.13f) } else { Panel }, label = "filter")
            Text(
                stringResource(group.label),
                Modifier.clip(CircleShape).semantics { isSelected = active }
                    .background(surface)
                    .border(1.dp, if (active) { Orange.copy(alpha = 0.34f) } else { Color.Transparent }, CircleShape)
                    .clickable { change(group) }.padding(horizontal = 15.dp, vertical = 9.dp),
                color = if (active) { Orange } else { Color.White },
                fontSize = 13.sp,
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
            if (index == 0) { 0 } else { index + 1 }
        } else {
            val online = remote.indexOfFirst { it.key == anchor }
            if (online >= 0 && videos.size + online > 0) { videos.size + online + 1 } else { 0 }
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
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = scroll.inset, bottom = WaveStyle.bottomSpace),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.catalog_count, videos.size + remote.size),
                    Modifier.weight(1f), color = Muted, fontSize = 13.sp)
                OrderMenu(options, group)
            }
        }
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
            video.launchImage()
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
                val check by produceState<CopyCheck?>(null, video.uri, source.captionStatus) {
                    value = null
                    value = source.inspectCopies(listOf(video))[video.uri]
                }
                check?.takeIf { it.issue != null || it.tracks > 0 }?.let {
                    Text(it.label(), Modifier.padding(horizontal = 20.dp, vertical = 6.dp), if (it.issue == null) { Muted } else { Orange }, fontSize = 13.sp)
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
