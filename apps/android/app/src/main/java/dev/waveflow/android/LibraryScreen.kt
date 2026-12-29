package dev.waveflow.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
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
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.Animatable
import kotlinx.coroutines.flow.collect
import androidx.activity.compose.PredictiveBackHandler
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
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
    PROFILE(R.string.profile, R.drawable.ic_profile),
}

private enum class Page { BROWSE, DETAIL, LIBRARY, STORAGE, DOWNLOADS }

private data class LibraryRoute(val page: Page, val browser: BrowserFrame? = null) {
    val detail get() = page == Page.DETAIL || browser?.detail == true
}

internal enum class LibraryGroup(@StringRes val label: Int, @DrawableRes val icon: Int) {
    ALL(R.string.local_files, R.drawable.ic_clapperboard),
    DOWNLOADED(R.string.downloaded, R.drawable.ic_download),
    FAVORITES(R.string.favorites, R.drawable.ic_heart),
    STARTED(R.string.started, R.drawable.ic_screen),
    UNWATCHED(R.string.unwatched, R.drawable.ic_bookmark),
    WATCHED(R.string.watched, R.drawable.ic_play);

    /** 分类只依赖本地索引，不把过期或未播放文件当成观看中。 */
    fun includes(video: Video, options: CollectionOptions): Boolean = when (this) {
        ALL -> true
        DOWNLOADED -> video.downloaded
        FAVORITES -> video.favorite
        STARTED -> video.position > 0
        UNWATCHED -> !options.seen(video.uri.toString(), video.position > 0 || video.finished)
        WATCHED -> options.seen(video.uri.toString(), video.finished)
    }
}

/** 底部导航与详情独立保存状态，返回时恢复到原来的栏目。 */
@Composable
internal fun LibraryScreen(
    videos: List<Video>,
    failed: Boolean,
    opening: Boolean,
    source: MediaSource,
    visible: Boolean,
    playVideo: (Video, Boolean) -> Unit,
    onStream: (OnlineMovie, Boolean) -> Unit,
    onFavorite: (Video) -> Unit,
    onRemove: (Video) -> Unit,
    onAdd: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var currentScroll by remember { mutableStateOf<ShelfScroll?>(null) }
    var group by rememberSaveable { mutableStateOf(LibraryGroup.ALL) }
    var query by remember { mutableStateOf("") }
    val order = source.collection.sort
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    var seriesFromHome by rememberSaveable { mutableStateOf(false) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var storage by rememberSaveable { mutableStateOf(false) }
    var downloads by rememberSaveable { mutableStateOf(false) }
    var reconnecting by rememberSaveable { mutableStateOf(false) }
    val copies = remember(videos) { videos.filter(Video::downloaded) }
    var searching by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    val selection = remember { PosterSelection() }
    var remoteMenu by remember { mutableStateOf<HomeTitle?>(null) }
    var filtering by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<Video?>(null) }
    val onPlay: (Video) -> Unit = { playVideo(it, false) }
    val quick: (Video) -> Unit = { selection.origin = null; menu = it }
    val queuedMessage = stringResource(R.string.added_queue)
    val openQueue = stringResource(R.string.open_queue)
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val detail = remember(videos, detailKey) {
        detailKey?.let { selected -> videos.find { it.uri.toString() == selected } }
    }
    val pages = rememberSaveableStateHolder()
    val show: (Video) -> Unit = { detailKey = it.uri.toString() }
    val browse: (LibraryGroup) -> Unit = {
        group = it
        tab = Tab.LIBRARY
    }
    val page = when {
        reconnecting && source.provider != null && !source.offline -> Page.BROWSE
        downloads -> Page.DOWNLOADS
        storage -> Page.STORAGE
        browsing && source.provider != null -> Page.BROWSE
        detail != null -> Page.DETAIL
        else -> Page.LIBRARY
    }
    val route = if (page == Page.BROWSE) {
        LibraryRoute(page, BrowserFrame(source.folder, source.editions, source.openingTitle))
    } else {
        LibraryRoute(page)
    }
    LaunchedEffect(source.offline) {
        if (source.offline) {
            remoteMenu = null
            choosing = false
            filtering = false
            if (videos.isEmpty()) {
                searching = false
                query = ""
            }
        }
    }
    val exitBrowser = {
        seriesFromHome = false
        reconnecting = false
        browsing = false
    }
    var backProgress by remember { mutableFloatStateOf(0f) }
    val addMedia = {
        if (source.offline) {
            onAdd()
        } else {
            choosing = true
        }
    }
    val showSource = {
        seriesFromHome = false
        selection.origin = null
        reconnecting = downloads
        browsing = !downloads
    }
    val openServer = rememberServerAccess(source) { server ->
        choosing = false
        source.switchTo(server)
        showSource()
    }
    var lastAdded by remember { mutableLongStateOf(source.addedServer) }
    LaunchedEffect(reconnecting, source.folder, source.offline) {
        if (reconnecting && (source.folder != null || source.offline)) {
            reconnecting = false
        }
    }
    LaunchedEffect(source.addedServer, source.offline) {
        if (lastAdded != source.addedServer) {
            lastAdded = source.addedServer
            browsing = false
            searching = false
            if (!downloads && !storage) {
                tab = Tab.HOME
            }
        }
    }
    val openTitle: (HomeTitle) -> Unit = { title ->
        if (source.openTitle(title)) {
            seriesFromHome = title.entry.folder && title.entry.key.startsWith("series:")
            browsing = true
        }
    }
    val confirmStream = rememberTransferAction(playing = true)
    val playTitle: (HomeTitle) -> Unit = { title ->
        val preferred = source.playableTitle(title)
        val copy = source.homeCopy(preferred)
        when {
            copy != null -> onPlay(copy)
            preferred.feed.connection == null || preferred.feed.unavailable -> openTitle(preferred)
            else -> confirmStream { source.playHome(preferred, it) { movie -> onStream(movie, false) } }
        }
    }
    val openDownloads = {
        snack.currentSnackbarData?.dismiss()
        downloads = true
    }
    val queued = {
        snack.currentSnackbarData?.dismiss()
        scope.launch {
            val result = snack.showSnackbar(queuedMessage, openQueue, duration = SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) {
                openDownloads()
            }
        }
        Unit
    }
    BackHandler(enabled = page == Page.STORAGE) { storage = false }
    BackHandler(enabled = page == Page.DETAIL || (page == Page.LIBRARY && tab != Tab.HOME)) {
        when {
            detail != null -> detailKey = null
            else -> tab = Tab.HOME
        }
    }
    Box(
        Modifier.fillMaxSize().background(Ink)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        PredictiveBackHandler(enabled = page == Page.BROWSE || page == Page.DETAIL) { events ->
            try {
                events.collect { backProgress = it.progress }
                if (page == Page.BROWSE) { source.back(exitBrowser) } else { detailKey = null }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                backProgress = 0f
            }
        }
        val series = route.browser?.takeIf { seriesFromHome && it.detail && (it.pending?.entry?.folder ?: (it.editions == null)) }
        val base = if (series == null) { route } else { LibraryRoute(Page.LIBRARY) }
        val destinationKey = remember(base.page, base.detail) { base }
        val seriesVisibility = remember { MutableTransitionState(false) }
        seriesVisibility.targetState = series != null
        val behindSeries = if (series == null) {
            Modifier
        } else {
            Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
                if (seriesVisibility.currentState && backProgress == 0f) {
                    layout(constraints.maxWidth, constraints.maxHeight) {}
                } else {
                    val content = measurable.measure(constraints)
                    layout(content.width, content.height) { content.place(0, 0) }
                }
            }
        }
        SharedTransitionLayout(behindSeries.graphicsLayer {
            val amount = if (series == null) { backProgress } else { 0f }
            scaleX = 1f - amount * 0.08f
            scaleY = scaleX
            translationX = size.width * amount * 0.16f
        }) {
            val transitions = this
            AnimatedContent(
                targetState = destinationKey,
                contentKey = { it.page to it.detail },
                transitionSpec = {
                    when {
                        targetState.browser?.pending?.entry?.folder == false && selection.origin != null ->
                            fadeIn(tween(165)).togetherWith(fadeOut(tween(150)))
                        targetState.detail ->
                            (fadeIn(tween(165)) + scaleIn(tween(235), initialScale = 0.965f))
                                .togetherWith(fadeOut(tween(150)))
                        initialState.detail ->
                            fadeIn(tween(175)).togetherWith(fadeOut(tween(155)) + scaleOut(tween(190), targetScale = 0.965f))
                        initialState.page == Page.DOWNLOADS || targetState.page == Page.LIBRARY ->
                            (fadeIn(tween(180)) + slideInHorizontally(tween(220)) { -it / 8 })
                                .togetherWith(fadeOut(tween(140)) + slideOutHorizontally(tween(220)) { it / 4 })
                        else -> (fadeIn(tween(180)) + slideInHorizontally(tween(250)) { it / 5 })
                            .togetherWith(fadeOut(tween(120)))
                    }
                },
                label = "library-page",
            ) { destination ->
                val motion = remember(this) { PosterMotion(transitions, this, selection) { selection.origin = null; remoteMenu = it } }
                CompositionLocalProvider(LocalPosterMotion provides motion) {
                    when (destination.page) {
                        Page.DOWNLOADS -> DownloadsScreen(source, copies, opening, failed, { choosing = true }, onPlay) {
                            downloads = false
                        }
                        Page.STORAGE -> StorageScreen(source, copies, !opening, openDownloads) { storage = false }
                        Page.BROWSE -> pages.SaveableStateProvider("browser:${destination.detail}") {
                            var last by remember { mutableStateOf(requireNotNull(destination.browser)) }
                            val frame = if (destination === destinationKey) { requireNotNull(base.browser) } else { last }
                            SideEffect { last = frame }
                            MediaSourceScreen(source, frame, exitBrowser,
                                openDownloads, queued, playVideo, onStream) { snack.currentSnackbarData?.dismiss() }
                        }
                        Page.DETAIL -> {
                            val entering = remember { detail }
                            val video = detail ?: entering ?: return@CompositionLocalProvider
                            VideoDetails(video, videos, source, show, failed, onPlay, onFavorite, {
                                detailKey = null
                                onRemove(it)
                            }) { detailKey = null }
                        }
                        Page.LIBRARY -> Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                            val disconnected = source.offline
                            val feeds = source.catalog.feeds
                            val noLocal = videos.isEmpty() && !source.restoring
                            val noNetwork = disconnected && noLocal
                            val unavailable = noLocal && !disconnected && !source.listingServers &&
                                feeds.isNotEmpty() && feeds.all { it.unavailable && it.sections.isEmpty() }
                            if (failed || source.removeFailed) {
                                val message = if (failed) { R.string.cannot_open } else { R.string.remove_copies_failed }
                                Text(stringResource(message), Modifier.statusBarsPadding().padding(20.dp), MaterialTheme.colorScheme.error)
                            }
                            Box(Modifier.weight(1f)) {
                                TabPane(tab) { section ->
                                    pages.SaveableStateProvider(section.name) {
                                        val empty = section != Tab.PROFILE && (noNetwork || unavailable)
                                        val title = if (section == Tab.HOME) { R.string.brand_name } else { section.label }
                                        val chips: (@Composable () -> Unit)? = if (section == Tab.LIBRARY && !empty) {
                                            { Filters(group) { group = it } }
                                        } else {
                                            null
                                        }
                                        ShelfFrame(title, actions = {
                                            if (section == Tab.LIBRARY && !empty) {
                                                RoundIcon(R.drawable.ic_tune, R.string.refine) { filtering = true }
                                                OrderMenu(source.collection)
                                            }
                                            if (!noNetwork) {
                                                RoundIcon(R.drawable.ic_plus, R.string.source_add, !opening, addMedia)
                                            }
                                            if (section != Tab.PROFILE && !empty) {
                                                RoundIcon(R.drawable.ic_search, R.string.search) { searching = true }
                                            }
                                        }, filters = chips) { scroll ->
                                            if (section == tab && page == Page.LIBRARY) {
                                                SideEffect { currentScroll = scroll }
                                            }
                                            val inset = Modifier.padding(top = scroll.inset)
                                            if (empty) {
                                                if (section == tab && visible && page == Page.LIBRARY) {
                                                    Box(inset) {
                                                        OfflineLibrary(noNetwork, opening, onAdd) { source.refreshHome(reload = true) }
                                                    }
                                                }
                                                return@ShelfFrame
                                            }
                                            when (section) {
                                                Tab.HOME -> {
                                                    if (videos.isNotEmpty() || source.restoring || source.listingServers ||
                                                        feeds.any { it.loading || it.sections.isNotEmpty() }) {
                                                        Home(videos, onPlay, show, quick, browse, source, openTitle, playTitle, scroll)
                                                    } else {
                                                        Box(inset) {
                                                            when {
                                                                feeds.isEmpty() -> EmptyCollection(R.drawable.wave_mark, R.string.start_here, R.string.source_add, addMedia)
                                                                feeds.any { it.expired } -> EmptyCollection(R.drawable.wave_mark, R.string.server_expired, R.string.connect, addMedia)
                                                                else -> EmptyCollection(R.drawable.wave_mark, R.string.library_blank, R.string.source_add, addMedia)
                                                            }
                                                        }
                                                    }
                                                }
                                                Tab.LIBRARY -> {
                                                    val filters = source.collection.activeFilters(disconnected)
                                                    val localResult = localRows(source, videos, group, filters, order)
                                                    val local = localResult?.first.orEmpty()
                                                    val filtered = localResult?.second.orEmpty()
                                                    val rows = catalogRows(source, group, filters, order)
                                                    val online = rows?.first.orEmpty()
                                                    val titles = rows?.second.orEmpty()
                                                    if (filtering && tab == Tab.LIBRARY && page == Page.LIBRARY) {
                                                        FilterSheet(source, local, online) { filtering = false }
                                                    }
                                                    val pending = localResult == null || rows == null ||
                                                        (group != LibraryGroup.DOWNLOADED && !disconnected && source.awaitingLibrary) || source.restoring
                                                    when {
                                                        filtered.isNotEmpty() || titles.isNotEmpty() -> key(group, filters, order) {
                                                            PosterGrid(filtered, show, quick, titles, openTitle, source.collection, group, scroll)
                                                        }
                                                        pending -> LibraryLoading()
                                                        videos.isEmpty() && feeds.isEmpty() -> Box(inset) {
                                                            EmptyCollection(group.icon, R.string.start_here, R.string.source_add, addMedia)
                                                        }
                                                        else -> Box(inset) {
                                                            EmptyCollection(group.icon, R.string.library_blank, R.string.all) {
                                                                group = LibraryGroup.ALL
                                                                source.collection.apply(Refinement())
                                                            }
                                                        }
                                                    }
                                                }
                                                Tab.PROFILE -> SettingsScreen(source, scroll, { choosing = true }, openDownloads) { storage = true }
                                            }
                                        }
                                    }
                                }
                                if (opening) {
                                    CircularProgressIndicator(Modifier.align(Alignment.TopCenter).statusBarsPadding().size(20.dp), strokeWidth = 2.dp)
                                }
                            }
                            NavigationBar(
                                modifier = Modifier.pointerInput(noNetwork, unavailable) {
                                    if (noNetwork || unavailable) { return@pointerInput }
                                    var distance = 0f
                                    detectVerticalDragGestures(
                                        onDragStart = { distance = 0f },
                                        onVerticalDrag = { _, change -> distance += change },
                                        onDragEnd = { if (distance < -28.dp.toPx()) { searching = true } },
                                    )
                                }.padding(horizontal = 20.dp, vertical = 8.dp).height(68.dp)
                                    .clip(RoundedCornerShape(32.dp)),
                                windowInsets = WindowInsets(0),
                                containerColor = Panel,
                            ) {
                                for (target in Tab.entries) {
                                    NavigationBarItem(
                                        selected = tab == target,
                                        onClick = {
                                            if (tab == target) {
                                                val active = currentScroll
                                                scope.launch { active?.toTop() }
                                            } else {
                                                currentScroll = null
                                                tab = target
                                            }
                                        },
                                        icon = {
                                            Box {
                                                Icon(painterResource(target.icon), null, Modifier.size(22.dp))
                                                if (target == Tab.PROFILE && source.running) {
                                                    Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(Orange, CircleShape))
                                                }
                                            }
                                        },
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
            }
        }
        AnimatedVisibility(
            visibleState = seriesVisibility,
            enter = fadeIn(tween(155)) + slideInHorizontally(tween(235)) { it / 12 },
            exit = fadeOut(tween(145)) + slideOutHorizontally(tween(180)) { it / 12 },
        ) {
            var last by remember { mutableStateOf(series) }
            val frame = series ?: last ?: return@AnimatedVisibility
            SideEffect { last = frame }
            Box(Modifier.fillMaxSize().graphicsLayer {
                translationX = size.width * backProgress * 0.16f
                scaleX = 1f - backProgress * 0.08f
                scaleY = scaleX
            }.pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent() } } }) {
                MediaSourceScreen(source, frame, exitBrowser, openDownloads, queued, playVideo, onStream) {
                    snack.currentSnackbarData?.dismiss()
                }
            }
        }
        remoteMenu?.let { title ->
            OnlineActions(source, title, { remoteMenu = null }, openTitle, playTitle)
        }
        val bottom = if (page == Page.LIBRARY) { 84.dp } else { 0.dp }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = bottom))
        if (searching && page == Page.LIBRARY) {
            val options = source.collection
            val finish = {
                options.search(query)
                selection.origin = null
                searching = false
                query = ""
            }
            SearchSheet(query, { query = it }, { searching = false; query = "" }, { options.search(query) }) {
                CollectionSearch(source, videos, query, { query = it }, { finish(); show(it) },
                    { finish(); quick(it) }, { finish(); openTitle(it) })
            }
        }
        menu?.let { QuickActions(it, { menu = null }, onPlay, onFavorite, show, source.collection) }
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
                    showSource()
                }
            }
        }
    }
}

/** 只从底栏上滑或点放大镜打开搜索，片库正常滚动不触发。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchSheet(query: String, update: (String) -> Unit, close: () -> Unit, submit: () -> Unit, results: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = close, containerColor = Ink,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxHeight(0.9f).imePadding()) {
            SearchBar(query, hint = R.string.library_search, focus = true, submit = submit, change = update)
            results()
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
internal fun SearchBar(query: String, @StringRes hint: Int = R.string.search_hint, focus: Boolean = false, submit: (() -> Unit)? = null, change: (String) -> Unit) {
    val manager = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(focus) {
        if (focus) {
            requester.requestFocus()
        }
    }
    Row(
        Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(CircleShape).background(Panel)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, Modifier.size(19.dp), Muted)
        BasicTextField(
            value = query,
            onValueChange = change,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit?.invoke(); manager.clearFocus() }),
            singleLine = true,
            cursorBrush = SolidColor(Orange),
            textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
            modifier = Modifier.weight(1f).focusRequester(requester).padding(horizontal = 10.dp, vertical = 14.dp),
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

/** 已访问栏目保留组合与滚动位置，隐藏页不测量内容、不绘制也不接收触摸。 */
@Composable
private fun TabPane(tab: Tab, content: @Composable (Tab) -> Unit) {
    var last by remember { mutableStateOf(tab) }
    val progress = remember(tab) { Animatable(if (last == tab) { 1f } else { 0.76f }) }
    val direction = remember(tab) { (tab.ordinal - last.ordinal).compareTo(0) }
    LaunchedEffect(tab) {
        last = tab
        progress.animateTo(1f, tween(165))
    }
    Box(Modifier.fillMaxSize()) {
        for (section in Tab.entries) {
            key(section) {
                val active = section == tab
                var visited by remember { mutableStateOf(false) }
                if (active && !visited) {
                    SideEffect { visited = true }
                }
                if (active || visited) {
                    val layer = if (active) {
                        Modifier.graphicsLayer {
                            translationX = direction * (1f - progress.value) * 42.dp.toPx()
                        }
                    } else {
                        Modifier.clearAndSetSemantics {}.layout { _, _ -> layout(0, 0) {} }
                    }
                    Box(layer) { content(section) }
                }
            }
        }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - progress.value }.background(Ink))
    }
}
