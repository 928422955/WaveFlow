package dev.waveflow.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

internal val Ink = Color(0xFF0C0D11)
internal val Panel = Color(0xFF1C1E25)
internal val Muted = Color(0xFFA6A6AD)
internal val Orange = Color(0xFFFF9855)

private enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    HOME(R.string.home, R.drawable.ic_house),
    LIBRARY(R.string.library, R.drawable.ic_library),
    SEARCH(R.string.search, R.drawable.ic_search),
}

private enum class Page { BROWSE, SETTINGS, DETAIL, LIBRARY }

internal enum class LibraryGroup(@StringRes val label: Int, @DrawableRes val icon: Int) {
    ALL(R.string.local_files, R.drawable.ic_clapperboard),
    DOWNLOADED(R.string.downloaded, R.drawable.ic_download),
    FAVORITES(R.string.favorites, R.drawable.ic_heart),
    STARTED(R.string.started, R.drawable.ic_screen),
    UNWATCHED(R.string.unwatched, R.drawable.ic_bookmark);

    /** 分类只依赖本地索引，不把过期或未播放文件当成观看中。 */
    fun includes(video: Video): Boolean = when (this) {
        ALL -> true
        DOWNLOADED -> video.downloaded
        FAVORITES -> video.favorite
        STARTED -> video.position > 0
        UNWATCHED -> video.position == 0 && video.played == 0L
    }
}

/** 底部导航与详情独立保存状态，返回时恢复到原来的栏目。 */
@Composable
internal fun LibraryScreen(
    videos: List<Video>,
    failed: Boolean,
    opening: Boolean,
    source: MediaSource,
    onPlay: (Video) -> Unit,
    onStream: (OnlineMovie) -> Unit,
    onFavorite: (Video) -> Unit,
    onRemove: (Video) -> Unit,
    onAdd: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var group by rememberSaveable { mutableStateOf(LibraryGroup.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var byName by rememberSaveable { mutableStateOf(false) }
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    var browsing by remember { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<Video?>(null) }
    val quick: (Video) -> Unit = { menu = it }
    val queuedMessage = stringResource(R.string.added_queue)
    val openQueue = stringResource(R.string.open_queue)
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val detail = videos.find { it.uri.toString() == detailKey }
    val pages = rememberSaveableStateHolder()
    val show: (Video) -> Unit = { detailKey = it.uri.toString() }
    val browse: (LibraryGroup) -> Unit = {
        group = it
        tab = Tab.LIBRARY
    }
    val page = when {
        browsing && !source.offline -> Page.BROWSE
        settings -> Page.SETTINGS
        detail != null -> Page.DETAIL
        else -> Page.LIBRARY
    }
    val addMedia = {
        if (source.offline) {
            onAdd()
        } else {
            choosing = true
        }
    }
    val openServer = rememberServerAccess(source) { server ->
        choosing = false
        source.switchTo(server)
        browsing = true
    }
    var lastAdded by remember { mutableLongStateOf(source.addedServer) }
    LaunchedEffect(source.addedServer, source.offline) {
        if (lastAdded != source.addedServer || source.offline) {
            lastAdded = source.addedServer
            browsing = false
            settings = false
            tab = Tab.HOME
        }
    }
    val openTitle: (HomeTitle) -> Unit = { title ->
        if (source.openTitle(title)) {
            browsing = true
        }
    }
    val confirmStream = rememberTransferAction(playing = true)
    val playTitle: (HomeTitle) -> Unit = { title ->
        val copy = source.homeCopy(title)
        if (copy == null) {
            confirmStream { source.playHome(title, it, onStream) }
        } else {
            onPlay(copy)
        }
    }
    val showServers = !source.offline && source.servers.isNotEmpty()
    val shelf: @Composable () -> Unit = { ServerShelf(source, addMedia, openServer) }
    val openSettings = {
        snack.currentSnackbarData?.dismiss()
        browsing = false
        settings = true
    }
    val queued = {
        browsing = false
        settings = false
        browse(LibraryGroup.ALL)
        scope.launch {
            val result = snack.showSnackbar(queuedMessage, openQueue)
            if (result == SnackbarResult.ActionPerformed) {
                openSettings()
            }
        }
        Unit
    }
    BackHandler(enabled = !browsing && (settings || detail != null || tab != Tab.HOME)) {
        when {
            settings -> settings = false
            detail != null -> detailKey = null
            tab == Tab.SEARCH && query.isNotBlank() -> query = ""
            else -> tab = Tab.HOME
        }
    }
    Box(
        Modifier.fillMaxSize().background(Ink)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                when {
                    targetState == Page.DETAIL ->
                        (fadeIn(tween(190)) + scaleIn(tween(270), initialScale = 0.93f))
                            .togetherWith(fadeOut(tween(130)) + scaleOut(tween(220), targetScale = 1.04f))
                    targetState == Page.LIBRARY ->
                        (fadeIn(tween(200)) + scaleIn(tween(240), initialScale = 1.03f))
                            .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(220)) { it / 6 })
                    else -> (fadeIn(tween(180)) + slideInHorizontally(tween(250)) { it / 5 })
                        .togetherWith(fadeOut(tween(120)))
                }
            },
            label = "library-page",
        ) { destination ->
            when (destination) {
                Page.BROWSE -> MediaSourceScreen(source, { browsing = false }, openSettings, queued, onPlay, onStream)
                Page.SETTINGS -> SettingsScreen(source, videos, !opening, { settings = false }) {
                    if (source.folder == null || source.servers.isNotEmpty()) {
                        choosing = true
                    } else {
                        browsing = true
                    }
                }
                Page.DETAIL -> {
                    val entering = remember { detail }
                    val video = detail ?: entering ?: return@AnimatedContent
                    VideoDetails(video, videos, source, show, failed, onPlay, onFavorite, {
                        detailKey = null
                        onRemove(it)
                    }) { detailKey = null }
                }
                Page.LIBRARY -> Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val title = if (tab == Tab.HOME) { R.string.brand_name } else { tab.label }
                        if (tab == Tab.HOME) {
                            Icon(painterResource(R.drawable.wave_mark), null, Modifier.padding(end = 7.dp).size(29.dp), Orange)
                        }
                        Text(stringResource(title), Modifier.weight(1f), Color.White, fontSize = 28.sp,
                            letterSpacing = (-0.8).sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (tab == Tab.LIBRARY) {
                            val action = if (byName) { R.string.sort_new } else { R.string.sort }
                            RoundIcon(R.drawable.ic_arrow_down_up, action) { byName = !byName }
                        }
                        RoundIcon(R.drawable.ic_plus, R.string.source_add, !opening, addMedia)
                        SettingsButton(source, openSettings)
                    }

                    if (failed || source.removeFailed) {
                        val message = if (failed) { R.string.cannot_open } else { R.string.remove_copies_failed }
                        Text(stringResource(message), Modifier.padding(20.dp), MaterialTheme.colorScheme.error)
                    }
                    Box(Modifier.weight(1f)) {
                        AnimatedContent(tab, transitionSpec = {
                            val direction = targetState.ordinal.compareTo(initialState.ordinal)
                            (fadeIn(tween(180)) + slideInHorizontally(tween(225)) { direction * it / 10 })
                                .togetherWith(fadeOut(tween(120)) + slideOutHorizontally(tween(155)) { -direction * it / 14 })
                        }, label = "library-section") { section ->
                            pages.SaveableStateProvider(section.name) {
                                Column(Modifier.fillMaxSize()) {
                                    when (section) {
                                        Tab.HOME -> {
                                            when {
                                                videos.isNotEmpty() || showServers || source.catalog.feeds.isNotEmpty() ->
                                                    Home(videos, onPlay, show, quick, browse, source, openTitle, playTitle, shelf.takeIf { showServers })
                                                else -> EmptyCollection(R.drawable.wave_mark, R.string.start_here, R.string.source_add, addMedia)
                                            }
                                        }
                                        Tab.LIBRARY -> {
                                            Filters(group) { group = it }
                                            val filtered = remember(group, videos, byName) {
                                                val matches = videos.filter(group::includes)
                                                if (byName) { matches.sortedBy { it.title.lowercase() } } else { matches }
                                            }
                                            when {
                                                videos.isEmpty() -> EmptyCollection(group.icon, R.string.start_here, R.string.source_add, addMedia)
                                                filtered.isEmpty() -> EmptyCollection(group.icon, R.string.library_blank, R.string.all) {
                                                    group = LibraryGroup.ALL
                                                }
                                                else -> PosterGrid(filtered, show, quick)
                                            }
                                        }
                                        Tab.SEARCH -> {
                                            SearchBar(query) { query = it }
                                            val matches = remember(videos, query) {
                                                videos.filter { it.title.contains(query.trim(), ignoreCase = true) }
                                            }
                                            val online = listOf("Movie", "Series", "Resume").flatMap(source.catalog::section)
                                                .distinctBy(HomeTitle::key)
                                                .filter { it.entry.name.contains(query.trim(), ignoreCase = true) }
                                            SearchResults(matches, show, quick, online, openTitle)
                                        }
                                    }
                                }
                            }
                        }
                        if (opening) {
                            CircularProgressIndicator(Modifier.align(Alignment.TopCenter).size(20.dp), strokeWidth = 2.dp)
                        }
                        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
                    }
                    NavigationBar(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp).height(68.dp)
                            .clip(RoundedCornerShape(32.dp)),
                        windowInsets = WindowInsets(0),
                        containerColor = Panel,
                    ) {
                        for (target in Tab.entries) {
                            NavigationBarItem(
                                selected = tab == target,
                                onClick = { tab = target },
                                icon = { Icon(painterResource(target.icon), null, Modifier.size(22.dp)) },
                                label = { Text(stringResource(target.label), fontSize = 12.sp, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Orange, selectedTextColor = Orange,
                                    indicatorColor = Orange.copy(alpha = 0.14f),
                                    unselectedIconColor = Muted, unselectedTextColor = Muted,
                                ),
                            )
                        }
                    }
                }
            }
        }
        menu?.let { QuickActions(it, { menu = null }, onPlay, onFavorite, show) }
        if (choosing) {
            ProviderSheet(source, { choosing = false }, openServer) { type ->
                choosing = false
                if (type == Provider.LOCAL) {
                    onAdd()
                } else {
                    if (type != source.provider || source.selectedServer != null) {
                        source.disconnect()
                        source.choose(type)
                    }
                    browsing = true
                }
            }
        }
    }
}

/** 离线状态仅更换图标，后台传输用小圆点标注。 */
@Composable
private fun SettingsButton(source: MediaSource, open: () -> Unit) {
    Box {
        val icon = if (source.offline) { R.drawable.ic_offline } else { R.drawable.ic_settings }
        RoundIcon(icon, R.string.settings, click = open)
        AnimatedVisibility(source.running, Modifier.align(Alignment.TopEnd)) {
            Box(Modifier.padding(5.dp).size(8.dp).background(Orange, CircleShape))
        }
    }
}

/** 保留 48dp 点击区域，视觉底板缩小到 36dp。 */
@Composable
internal fun RoundIcon(@DrawableRes icon: Int, @StringRes label: Int, enabled: Boolean = true, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled) {
        Box(Modifier.size(36.dp).background(Panel.copy(alpha = 0.9f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), stringResource(label), Modifier.size(20.dp), Color.White)
        }
    }
}

/** 空集合只展示当前可执行的操作，不用演示影片填充。 */
@Composable
private fun EmptyCollection(
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes action: Int,
    click: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        if (title == R.string.start_here) {
            CollectionArt()
        } else {
            Icon(painterResource(icon), null, Modifier.size(52.dp), Orange)
        }
        Text(stringResource(title), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Button(onClick = click, modifier = Modifier.height(48.dp)) {
            if (action == R.string.source_add) {
                Icon(painterResource(R.drawable.ic_plus), null, Modifier.size(18.dp))
            }
            Text(stringResource(action), Modifier.padding(horizontal = 6.dp), fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 首次进入空片库时展开三张抽象封面，只使用本地矢量资源。 */
@Composable
private fun CollectionArt() {
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(Unit) { reveal.animateTo(1f, tween(520)) }
    Box(Modifier.size(260.dp, 210.dp).background(Brush.radialGradient(
        listOf(Orange.copy(alpha = 0.15f), Color.Transparent),
    )), contentAlignment = Alignment.Center) {
        val cards = listOf(
            Triple(-1, Color(0xFF476583), R.drawable.ic_cloud),
            Triple(1, Color(0xFF69558B), R.drawable.ic_clapperboard),
            Triple(0, Color(0xFFCC6A3E), R.drawable.wave_mark),
        )
        for ((direction, tint, symbol) in cards) {
            val shape = RoundedCornerShape(16.dp)
            Box(
                Modifier.size(102.dp, 140.dp).graphicsLayer {
                    rotationZ = direction * 15f * reveal.value
                    translationX = direction * 59.dp.toPx() * reveal.value
                    translationY = if (direction == 0) { -9.dp.toPx() * reveal.value } else { 8.dp.toPx() }
                    shadowElevation = 10.dp.toPx()
                    this.shape = shape
                }.background(Brush.linearGradient(listOf(tint, Panel)), shape)
                    .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(symbol), null, Modifier.size(42.dp), Color.White.copy(alpha = 0.92f))
            }
        }
    }
}

/** 输入即筛选，清除时不改变其他页签的分类。 */
@Composable
internal fun SearchBar(query: String, @StringRes hint: Int = R.string.search_hint, change: (String) -> Unit) {
    Row(
        Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(CircleShape).background(Panel)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, Modifier.size(19.dp), Muted)
        BasicTextField(
            value = query,
            onValueChange = change,
            singleLine = true,
            cursorBrush = SolidColor(Orange),
            textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 14.dp),
            decorationBox = { input ->
                Box {
                    if (query.isEmpty()) {
                        Text(stringResource(hint), color = Muted, fontSize = 16.sp)
                    }
                    input()
                }
            },
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { change("") }) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear), Modifier.size(18.dp), Muted)
            }
        }
    }
}
