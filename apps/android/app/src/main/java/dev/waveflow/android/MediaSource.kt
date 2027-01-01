package dev.waveflow.android

import android.content.Context
import android.database.SQLException
import android.net.Network
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.connectSource

internal class MediaSource(
    private val app: WaveFlowApp,
    private val scope: CoroutineScope,
    private val library: VideoLibrary,
    private val refresh: suspend () -> Unit,
) {
    val collection = CollectionOptions(app)
    private val addresses = app.getSharedPreferences("media_servers", Context.MODE_PRIVATE)
    private val accounts = SavedServers(app)
    private var savedShows by mutableStateOf(addresses.getStringSet("favorite-shows", emptySet()).orEmpty())
    val hasSavedShows get() = savedShows.isNotEmpty()
    val playbackRevision get() = app.playbackRevision
    val videos get() = app.videos

    /** 收藏按账号与作品键隔离，不写回服务器。 */
    fun favoriteTitle(key: String, account: String? = session?.let(accounts::identity)): Boolean =
        savedShows.isNotEmpty() && account != null && downloadId(account, key, "show") in savedShows

    /** 收藏当前作品后，资料库的收藏分类同步刷新。 */
    fun toggleTitle(key: String, identity: String? = null) {
        val account = identity ?: session?.let(accounts::identity) ?: return
        val id = downloadId(account, key, "show")
        savedShows = if (id in savedShows) { savedShows - id } else { savedShows + id }
        addresses.edit { putStringSet("favorite-shows", savedShows) }
    }

    private val downloader = OriginalDownload(app, library)
    private val playback = SourcePlayback(this, app, library, addresses, downloader.transport)
    fun movieState(entry: LibraryEntry, version: Original, copy: Video?) = playback.movieState(entry, version, copy)
    fun episodeStates(folder: Folder) = playback.episodeStates(folder)
    suspend fun prepareEpisodes(folder: Folder) = playback.prepareEpisodes(folder)
    suspend fun seriesDetails(show: LibraryEntry) = playback.seriesDetails(show)
    suspend fun episodeMedia(entry: LibraryEntry) = playback.episodeMedia(entry)

    var servers by mutableStateOf(emptyList<SavedServer>())
        private set
    var selectedServer by mutableStateOf<SavedServer?>(null)
        private set
    val activeServer get() = selectedServer?.takeIf { session != null }
    private val homeCache = HomeCache(app)
    var listingServers by mutableStateOf(true)
        private set
    val posters = PosterCache(downloader.transport, app.cacheDir)
    val titleResources = TitleResources(posters, homeCache)
    val catalog = HomeCatalog(scope, accounts, posters, homeCache, app) { offline }
    val searchIndex = LibrarySearch(app.cacheDir.resolve("library-search-v1.db").absolutePath)
    val awaitingLibrary get() = restoring || listingServers || catalog.awaitingTitles
    val artworkOwner get() = owner
    var addedServer by mutableLongStateOf(0L)
        private set
    private var homeDepth = 0
    private var parentMovie by mutableStateOf<Editions?>(null)
    val canRecommend get() = parentMovie == null
    var openingTitle by mutableStateOf<HomeTitle?>(null)
        private set
    var quickPlayKey by mutableStateOf<String?>(null)
        private set
    var provider by mutableStateOf<Provider?>(null)
        private set
    val mediaServer get() = provider?.mediaServer == true
    val sidecarCaptions get() = mediaServer || provider == Provider.DLNA
    val offline get() = app.offline
    var session by mutableStateOf<MediaLibrary?>(null)
        private set
    private var query: Job? = null
    private var path by mutableStateOf(emptyList<Folder>())
    val folder get() = path.lastOrNull()
    private var homeLibrary by mutableStateOf("")
    val libraryName get() = homeLibrary.ifBlank {
        path.getOrNull(1)?.takeIf { it.key.startsWith("folder:") }?.title
            ?: path.firstOrNull()?.entries?.singleOrNull()?.takeIf { it.folder }?.name.orEmpty()
    }
    var editions by mutableStateOf<Editions?>(null)
        private set
    var batch by mutableStateOf<List<Editions>?>(null)
        private set
    var available by mutableLongStateOf(0L)
        private set
    var captions by mutableStateOf(true)
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var owner by mutableStateOf<String?>(null)
        private set

    private val queue = DownloadQueue(this, app, scope, library, accounts, downloader, refresh)
    private val progress = SourceProgress(this, app, library, scope, downloader.transport)
    private val images = SourceArtwork(this, homeCache)
    val syncRemaining get() = progress.syncRemaining
    val slot get() = queue.slot
    val captionStatus get() = queue.captionStatus
    val fetchingCaptions get() = queue.fetchingCaptions
    val removing get() = queue.removing
    val removeFailed get() = queue.removeFailed
    val downloads get() = queue.downloads
    val restoring get() = queue.restoring
    val running get() = queue.running

    init {
        searchIndex.observe(scope, this)
        progress.observe()
        scope.launch {
            val saved = accounts.list()
            servers = (servers + saved).distinctBy { it.id }
            refreshHome()
            listingServers = false
            resumePending()
        }
        queue.restore()
    }

    /** 断网或页面退出时不拉取片架，当前未保存的媒体连接也参加聚合。 */
    fun refreshHome(reload: Boolean = false) {
        if (!offline && app.visible) {
            catalog.update(servers, session, provider, reload)
        }
    }

    /** 切网保留详情与用户当前页，取消旧网络的在途操作而不跨网络重试。 */
    fun suspendNetwork() {
        queue.suspendNetwork()
        images.cancel()
        catalog.feeds.forEach(ServerFeed::suspendNetwork)
    }

    /** 未知账号不参与高亮。 */
    fun currentFeed(title: HomeTitle): Boolean = owner != null && title.feed.owner == owner

    /** 按账号及作品编号查找替代来源，不用相同片名猜测身份。 */
    fun sourcesOf(entry: LibraryEntry, pending: HomeTitle?): List<HomeTitle> {
        val found = pending ?: catalog.allTitles.firstOrNull { it.feed.owner == owner && it.entry.key == entry.key }
        val work = found?.item?.work ?: return emptyList()
        return catalog.alternatives[work].orEmpty()
    }

    /** 按当前账号和条目关联演职人员，避免同名跨服务器混入。 */
    fun filmography(name: String): List<HomeTitle> =
        catalog.allTitles.filter { it.feed.owner == owner && name in it.item.people }.take(24)

    fun preferredVersion(key: String) = playback.preferredVersion(key)
    fun preferredOriginal(versions: List<Original>) = playback.preferredOriginal(versions)
    fun chooseVersion(key: String, version: String) = playback.chooseVersion(key, version)
    fun playTrailer(entry: LibraryEntry, approved: Network?, start: (OnlineMovie) -> Unit) =
        playback.playTrailer(entry, approved, start)

    /** 从首页或搜索直接进入所选影片或剧集，内容按所属账号解析，不经过下载列表。 */
    fun openTitle(title: HomeTitle): Boolean {
        if (loading || offline || title.feed !in catalog.feeds) {
            return false
        }
        val current = session
        val same = current != null && accounts.identity(current) == title.feed.id
        if (!same) {
            val server = title.feed.server ?: return false
            if (running) {
                Toast.makeText(app, R.string.download_busy, Toast.LENGTH_SHORT).show()
                return false
            }
            disconnect(keepArtwork = true)
            selectedServer = server
            provider = server.type
        }
        parentMovie = null
        homeLibrary = title.item.library
        openingTitle = title
        path = path.take(1)
        editions = null
        batch = null
        request {
            if (!same) {
                val server = requireNotNull(selectedServer)
                enter(accounts.restore(server), server.type, server.address, server.username, false)
            }
            val library = session ?: return@request
            val entry = title.entry
            if (entry.folder) {
                path = path + loadFolder(library, entry)
            } else {
                editions = options(library, entry, details = true)
            }
            homeDepth = path.size
            openingTitle = null
        }
        return true
    }

    /** 先选来源再输入账号；使用中的会话必须先断开，不能覆盖当前下载身份。 */
    fun choose(type: Provider) {
        if (offline || loading || session != null) {
            return
        }
        error = null
        provider = type
    }

    fun downloadedKeys() = playback.downloadedKeys()

    /** 每类服务器只记住上次选择或成功连接的地址，不保存直链、账号或密码。 */
    fun recentAddress(type: Provider): String? = addresses.getString(type.key, null)

    /** 只接受经过校验且由用户点选的发现结果，未选中的广播不落盘。 */
    fun rememberServer(type: Provider, address: String) {
        val url = mediaAddress(address, type) ?: return
        if (type.persistent && localAddress(url.host)) {
            addresses.edit { putString(type.key, url.toString()) }
        }
    }

    /** 用户主动移除地址，不影响下载记录。 */
    fun forgetAddress(type: Provider) {
        addresses.edit { remove(type.key) }
    }

    /** 点击保存的服务器才恢复登录，已连接时保留当前目录和滚动位置。 */
    fun switchTo(server: SavedServer) {
        if (offline || loading || running || server !in servers || server == activeServer) {
            return
        }
        disconnect()
        provider = server.type
        selectedServer = server
        request {
            try {
                enter(accounts.restore(server), server.type, server.address, server.username, false)
            } catch (failure: MediaException.Auth) {
                throw DownloadError(R.string.server_expired)
            } catch (failure: MediaException) {
                if (server.type == Provider.DLNA &&
                    (failure is MediaException.Invalid || failure is MediaException.Missing)
                ) {
                    throw DownloadError(R.string.dlna_unreachable)
                }
                throw failure
            }
        }
    }

    /** 删除当前来源前释放内存令牌，不中断任何尚在进行的传输。 */
    fun removeServer(server: SavedServer) {
        if (selectedServer == server) {
            if (running || loading) {
                return
            }
            disconnect()
        }
        accounts.remove(server)
        servers = servers.filterNot { it.id == server.id }
        titleResources.clear()
        refreshHome()
        scope.launch {
            homeCache.replace(server.id, emptyMap())
            homeCache.replace("index:${server.id}", emptyMap())
            homeCache.replace("episodes:${server.id}", emptyMap())
            homeCache.removeLogos(server.id)
            try {
                searchIndex.remove(server.id)
            } catch (_: SQLException) {
                searchIndex.retry()
            }
            withContext(Dispatchers.IO) { posters.removeAccount(server.id) }
        }
        if (recentAddress(server.type) == server.address) {
            forgetAddress(server.type)
        }
    }

    suspend fun clearArtworkCache() = images.clearArtworkCache()

    /** 登录前校验地址；只有用户明确勾选的媒体服务器可保存登录状态。 */
    fun connect(address: String, username: String, password: String, keep: Boolean = false) {
        val type = provider ?: return
        if (offline || session != null) {
            return
        }
        val url = mediaAddress(address, type)
        if (url == null) {
            error = R.string.secure_address
            return
        }
        request {
            val connection = try {
                connectSource(type.key, url.toString(), username.trim(), password)
            } catch (failure: MediaException) {
                if (type == Provider.FN && (failure is MediaException.Missing || failure is MediaException.Server)) {
                    throw DownloadError(R.string.fn_service_address)
                }
                throw failure
            }
            val previous = selectedServer
            selectedServer = null
            try {
                val persisted = type.persistent && url.host != "127.0.0.1"
                enter(connection, type, url.toString(), username.trim(), persisted && (keep || type == Provider.DLNA))
            } catch (failure: MediaException) {
                if (type == Provider.DLNA && (failure is MediaException.Invalid || failure is MediaException.Missing)) {
                    throw DownloadError(R.string.dlna_unreachable)
                }
                if (type == Provider.FN) {
                    throw DownloadError(R.string.fn_library_failed)
                }
                throw failure
            }
            if (!keep && previous != null && previous.id == accounts.identity(connection)) {
                removeServer(previous)
            }
            if (type != Provider.HTTP && url.host != "127.0.0.1") {
                addresses.edit { putString(type.key, url.toString()) }
            }
            if (type.mediaServer && url.host != "127.0.0.1") {
                refreshHome()
                addedServer++
            }
        }
    }

    /** 首屏加载完成才接管会话。认证失败或取消不清除保存记录，无法加密时仍可临时使用。 */
    private suspend fun enter(connection: MediaLibrary, type: Provider, address: String, username: String, keep: Boolean) {
        try {
            val entries = connection.children("")
            currentCoroutineContext().ensureActive()
            if (offline) {
                return
            }
            if (keep) {
                val saved = accounts.save(type, address, username, connection)
                if (saved != null) {
                    servers = listOf(saved) + servers.filterNot { it.id == saved.id }
                    selectedServer = saved
                } else {
                    Toast.makeText(app, R.string.save_login_failed, Toast.LENGTH_SHORT).show()
                }
            }
            owner = connection.downloadScope()
            path = listOf(Folder("", entries))
            session = connection
        } finally {
            if (session !== connection) {
                connection.close()
            }
        }
    }

    fun previewArt(entry: LibraryEntry, pending: HomeTitle?) = images.previewArt(entry, pending)
    suspend fun poster(entry: LibraryEntry, wide: Boolean = false) = images.poster(entry, wide)
    suspend fun titleImage(entry: LibraryEntry, tag: String?, feed: ServerFeed?) = images.titleImage(entry, tag, feed)
    fun titlePeek(owner: String, account: String?, entry: LibraryEntry) = images.titlePeek(owner, account, entry)
    suspend fun artwork(key: String, tag: String, wide: Boolean = false) = images.artwork(key, tag, wide)

    /** 目录逐层入栈，只有实际选中影片后才获取原片版本。 */
    fun open(entry: LibraryEntry) {
        val connection = session ?: return
        request {
            if (entry.folder) {
                path = path + loadFolder(connection, entry)
                return@request
            }
            editions = options(connection, entry, details = true)
        }
    }

    /** 打开剧集时直达首季分集，只有非标准的季目录才保留原层级。 */
    private suspend fun loadFolder(connection: MediaLibrary, entry: LibraryEntry): Folder {
        val children = connection.children(entry.key)
        if (entry.key.startsWith("series:") && children.none { it.folder }) {
            return Folder(entry.name, children, entry.key, show = entry)
        }
        if (!entry.key.startsWith("series:") || children.any { !it.key.startsWith("season:") }) {
            return Folder(entry.name, children, entry.key)
        }
        val identity = connection.downloadScope()
        val hint = addresses.getString(downloadId(identity, entry.key, "watch-season"), null)
        val local = app.videos.filter { it.episode != null && it.played > 0 }.sortedByDescending { it.played }
        val seasons = children.associateBy { downloadId(identity, it.key, "season") }
        val ongoing = catalog.section("Resume").firstOrNull { it.feed.owner == identity && it.season in seasons }
        val downloaded = local.firstOrNull { it.position > 0 && !it.finished && it.episode?.season in seasons }
        val recent = if (downloaded != null && downloaded.played >= (ongoing?.playedAt ?: 0L)) {
            seasons[downloaded.episode?.season]
        } else {
            seasons[ongoing?.season]
        }
        val first = recent ?: children.firstOrNull { it.key == hint }
            ?: local.firstNotNullOfOrNull { seasons[it.episode?.season] }
            ?: children.filter { it.position > 0 && !it.finished }.maxByOrNull { it.updated }
            ?: children.firstOrNull { it.detail != "#00" && !it.finished }
            ?: children.first()
        return Folder(entry.name, connection.children(first.key), first.key, children, entry)
    }

    /** 只在当前账号和当前电影内推荐，候选跨版本去重，不追加网络请求。 */
    suspend fun recommendations(entry: LibraryEntry): List<HomeTitle> {
        val identity = owner ?: return emptyList()
        val movies = catalog.allTitles
        return withContext(Dispatchers.Default) {
            movies.asSequence()
                .filter { it.feed.owner == identity && it.entry.key != entry.key && !it.entry.folder }
                .map { candidate -> candidate to candidate.entry.genres.count { it in entry.genres } }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<HomeTitle, Int>> { it.second }.thenByDescending { it.first.entry.rating })
                .distinctBy { it.first.item.work ?: it.first.key }
                .take(8).map { it.first }.toList()
        }
    }

    /** 从相似电影进入只保留一层来源快照，返回无需再次加载原详情。 */
    fun openRelated(title: HomeTitle) {
        val connection = session ?: return
        val current = editions ?: return
        if (title.feed.owner != owner || owner == null || !canRecommend) {
            return
        }
        request {
            val next = options(connection, title.entry, details = true)
            parentMovie = current
            editions = next
        }
    }

    /** 换季只替换当前分集列表，不增加返回层级。 */
    fun chooseSeason(season: LibraryEntry) {
        val connection = session ?: return
        val current = folder ?: return
        if (season !in current.seasons || current.key == season.key) {
            return
        }
        request {
            val rows = connection.children(season.key)
            path = path.dropLast(1) + Folder(current.title, rows, season.key, current.seasons, current.show)
        }
    }

    /** 第一帧播放成功才记住所在季；账号和剧集键不匹配时不继承。 */
    fun noteSeason(season: String?) {
        val current = folder ?: return
        val show = current.show ?: return
        val identity = owner ?: return
        if (season != null && downloadId(identity, current.key, "season") == season) {
            addresses.edit { putString(downloadId(identity, show.key, "watch-season"), current.key) }
        }
    }

    fun sameSeason(origin: PlaybackOrigin?) = playback.sameSeason(origin)
    fun following(origin: PlaybackOrigin?) = playback.following(origin)
    fun playEpisode(entry: LibraryEntry, approved: Network?, online: (OnlineMovie) -> Unit) =
        playback.playEpisode(entry, approved, online)

    /** 读取服务已公开的大小和本机断点，不用探测性下载计算容量。 */
    private suspend fun options(connection: MediaLibrary, video: LibraryEntry, details: Boolean = false): Editions {
        val identity = owner ?: throw DownloadError(R.string.wrong_account)
        val movie = if (details && mediaServer) { connection.movieDetails(video.key) } else { null }
        val versions = movie?.versions ?: connection.originals(video.key).map {
            if (mediaServer) { it } else { it.copy(title = app.getString(R.string.originals)) }
        }
        if (versions.isEmpty()) {
            throw DownloadError(R.string.wrong_version)
        }
        val full = movie?.entry
        val entry = full?.copy(
            name = video.name,
            coverTag = full.coverTag.ifBlank { video.coverTag },
            backdropTag = full.backdropTag.ifBlank { video.backdropTag },
            overview = full.overview.ifBlank { video.overview },
            detail = full.detail.ifBlank { video.detail },
            minutes = full.minutes.takeIf { it > 0 } ?: video.minutes,
            genres = full.genres.ifEmpty { video.genres },
            rating = full.rating ?: video.rating,
        ) ?: video
        if (app.preferences.sync && movie != null) {
            for (version in versions) {
                val finished = full?.finished == true && full.version == version.id
                library.acceptProgress(identity, entry.key, version, finished)?.let(app::refreshPlayback)
            }
        }
        return estimate(identity, entry, versions).copy(details = movie)
    }

    /** 每次打开下载选项时按现有文件重算，避免删除或暂停后仍沿用旧容量。 */
    fun refreshEstimate() {
        val current = editions ?: return
        val identity = owner ?: return
        if (running || loading || removing) {
            return
        }
        request {
            editions = estimate(identity, current.video, current.versions).copy(details = current.details)
        }
    }

    /** 只读取本机索引、分区和断点，不额外向服务器请求原片。 */
    private suspend fun estimate(identity: String, video: LibraryEntry, versions: List<Original>): Editions {
        val (space, needs) = withContext(Dispatchers.IO) {
            downloader.available() to versions.associate { it.id to downloader.remaining(identity, video.key, it) }
        }
        available = space
        return Editions(video, versions, needs)
    }

    fun localVersion(version: Original) = playback.localVersion(version)
    fun play(version: Original, approved: Network?, local: (Video) -> Unit, online: (OnlineMovie) -> Unit) =
        playback.play(version, approved, local, online)
    val hasHomeCopies get() = playback.hasHomeCopies
    fun homeCopy(title: HomeTitle) = playback.homeCopy(title)
    fun playableTitle(title: HomeTitle) = playback.playableTitle(title)
    fun playHome(title: HomeTitle, approved: Network?, online: (OnlineMovie) -> Unit) =
        playback.playHome(title, approved, online)
    fun connectionFor(identity: String) = playback.connectionFor(identity)
    suspend fun reconnect(origin: PlaybackOrigin, approved: Network?) = playback.reconnect(origin, approved)

    /** 用户明确查询时才请求缺少大小的原片；整季只查询已勾选的版本。 */
    fun checkSizes(choices: Map<String, String>? = null) {
        val connection = session ?: return
        val identity = owner ?: return
        val entries = batch ?: listOfNotNull(editions)
        if (entries.isEmpty() || running) {
            return
        }
        request {
            val network = downloader.transport.downloadNetwork()
            var incomplete = false
            val measured = entries.map { entry ->
                val key = entry.video.key
                val remaining = entry.remaining.toMutableMap()
                val versions = entry.versions.map versions@{ version ->
                    if (remaining[version.id] != null || (choices != null && choices[key] != version.id)) {
                        return@versions version
                    }
                    if (network != downloader.transport.downloadNetwork()) {
                        throw DownloadError(R.string.network_changed)
                    }
                    val source = connection.transfer(key, version.id)
                    if ("${source.server}\u0000${source.account}" != identity) {
                        throw DownloadError(R.string.wrong_account)
                    }
                    val bytes = downloader.measure(source, network)
                    if (bytes == null) {
                        incomplete = true
                        return@versions version
                    }
                    val updated = version.copy(bytes = bytes)
                    remaining[version.id] = withContext(Dispatchers.IO) { downloader.remaining(identity, key, updated) }
                    updated
                }
                entry.copy(versions = versions, remaining = remaining)
            }
            available = freeSpace()
            if (batch != null) {
                batch = measured
            } else {
                editions = measured.single()
            }
            if (incomplete) {
                error = R.string.no_measure
            }
        }
    }

    fun pendingCount() = progress.pendingCount()
    fun syncProgress() = progress.syncProgress()

    /** 批量选集时只读取已勾选的集，版本缺失时停在原目录，不猜测替代版本。 */
    fun prepare(keys: Set<String>) {
        val connection = session ?: return
        val selected = folder?.episodes?.filter { it.key in keys }.orEmpty()
        if (selected.isEmpty() || running) {
            return
        }
        request {
            val network = downloader.transport.currentNetwork()
            batch = selected.map { video ->
                if (network != downloader.transport.currentNetwork()) {
                    throw DownloadError(R.string.network_changed)
                }
                options(connection, video)
            }
        }
    }

    /** 同时只处理一个目录请求，失败保留上一层可操作内容。 */
    fun request(playKey: String? = null, fetch: suspend () -> Unit) {
        if (offline || loading) {
            return
        }
        loading = true
        error = null
        quickPlayKey = playKey
        query = scope.launch {
            try {
                fetch()
            } catch (failure: MediaException) {
                ensureActive()
                error = failure.label()
            } catch (failure: DownloadError) {
                ensureActive()
                error = failure.label
            } catch (_: IOException) {
                ensureActive()
                error = R.string.network_failed
            } catch (_: SecurityException) {
                error = R.string.local_permission
            } finally {
                if (quickPlayKey != null) {
                    error?.let { Toast.makeText(app, it, Toast.LENGTH_SHORT).show() }
                    error = null
                    quickPlayKey = null
                }
                loading = false
            }
        }
    }

    /** 返回上层不重新请求；取消尚未完成的查询不影响已有下载。 */
    fun back(exit: () -> Unit) {
        error = null
        when {
            openingTitle != null -> {
                query?.cancel()
                openingTitle = null
                exit()
            }
            loading -> query?.cancel()
            batch != null -> batch = null
            parentMovie != null -> {
                editions = parentMovie
                parentMovie = null
            }
            homeDepth == path.size && homeDepth > 0 && (editions == null || homeDepth == 1) -> {
                homeDepth = 0
                editions = null
                path = path.take(1)
                homeLibrary = ""
                exit()
            }
            editions != null -> editions = null
            !folder?.filter.isNullOrEmpty() -> folder?.filter = ""
            path.size > 1 -> path = path.dropLast(1)
            else -> exit()
        }
    }

    /** 入队只改变下载状态，保留详情和原来的返回路径。 */
    fun select(version: Original): Boolean {
        val current = editions ?: return false
        if (loading || version !in current.versions || localVersion(version) != null) {
            return false
        }
        return queue.enqueue(listOf(current.video to version), path, captions)
    }

    /** 整批通过校验并成功入队后才收起版本选择。 */
    fun selectBatch(choices: Map<String, String>): Boolean {
        if (loading) {
            return false
        }
        val chosen = batch?.map { entry ->
            val version = entry.versions.singleOrNull { it.id == choices[entry.video.key] } ?: return false
            if (entry.remaining[version.id] == 0L) { null } else { entry.video to version }
        } ?: return false
        if (!queue.enqueue(chosen.filterNotNull(), path, captions)) {
            return false
        }
        batch = null
        return true
    }

    fun matches(task: Download) = queue.matches(task)
    fun resumable(task: Download) = queue.resumable(task)
    fun retry(task: Download) = queue.retry(task)
    fun resumeAll() = queue.resumeAll()
    suspend fun freeSpace() = queue.freeSpace()
    suspend fun inspectCopies(copies: List<Video>) = queue.inspectCopies(copies)
    fun removeCopies(selected: List<Video>) = queue.removeCopies(selected)
    fun canFetchCaptions(video: Video) = queue.canFetchCaptions(video)
    fun canRepair(video: Video) = queue.canRepair(video)
    fun repairNeedsLogin(video: Video) = queue.repairNeedsLogin(video)
    fun repair(video: Video) = queue.repair(video)
    fun fetchCaptions(video: Video) = queue.fetchCaptions(video)
    fun discard(task: Download) = queue.discard(task)
    fun resumePending() = queue.resumePending()
    fun pause() = queue.pause()
    fun interrupt() = queue.interrupt()

    /** 首页跨账号跳转可沿用按账号隔离的海报；主动断开时清空内存图片。 */
    fun disconnect(keepArtwork: Boolean = false) {
        query?.cancel()
        queue.disconnect()
        images.cancel()
        session?.close()
        session = null
        selectedServer = null
        homeDepth = 0
        parentMovie = null
        openingTitle = null
        homeLibrary = ""
        provider = null
        refreshHome()
        if (!keepArtwork) {
            posters.clear()
        }
        path = emptyList()
        error = null
        editions = null
        batch = null
        owner = null
        progress.reset()
    }
}
