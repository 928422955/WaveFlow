package dev.waveflow.android

import android.content.Context
import android.graphics.Bitmap
import android.net.Network
import android.net.Uri
import android.widget.Toast
import androidx.core.content.edit
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.EpisodeMedia
import uniffi.waveflow_mobile.SeriesDetails
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary
import uniffi.waveflow_mobile.MovieDetails
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.connectSource

internal class Folder(
    val title: String,
    val entries: List<LibraryEntry>,
    val key: String = "",
    val seasons: List<LibraryEntry> = emptyList(),
    val show: LibraryEntry? = null,
) {
    val episodes = if (key.startsWith("season:") || show != null) { entries.filterNot { it.folder } } else { emptyList() }
    val last = episodes.mapNotNull { it.detail.removePrefix("#").toIntOrNull() }.maxOrNull()
    val posters = episodes.isEmpty() && entries.any { !it.folder || it.key.startsWith("series:") }
    val listState = LazyListState()
    val gridState = LazyGridState()
    var filter by mutableStateOf("")
}
internal data class Editions(
    val video: LibraryEntry,
    val versions: List<Original>,
    val remaining: Map<String, Long?>,
    val details: MovieDetails? = null,
)
internal data class CaptionStatus(val uri: Uri, val label: Int)
internal data class Download(
    val id: String,
    val item: String,
    val title: String,
    val version: Original,
    val received: Long = 0,
    val total: Long? = version.bytes,
    val error: Int? = null,
    val episode: Episode? = null,
    val captions: Boolean = true,
    val info: MovieInfo = MovieInfo(),
) {
    val percent: Int get() = total?.takeIf { it > 0 }?.let { (received * 100.0 / it).toInt().coerceAtMost(99) } ?: 0
}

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

    /** 电影续播只匹配当前版本，切换原片时不能沿用另一版的断点。 */
    fun movieState(entry: LibraryEntry, version: Original, copy: Video?): EpisodeState? {
        val identity = owner ?: return null
        val selected = entry.copy(position = version.resumeAt, finished = entry.finished && entry.version == version.id)
        return library.episodeState(identity, selected, copy, version.id)
    }

    /** 仅按当前账号匹配本地副本，一次构建整季的观看状态。 */
    fun episodeStates(folder: Folder): List<EpisodeState> {
        val identity = owner ?: return emptyList()
        val copies = app.videos.mapNotNull { video ->
            library.copyKey(video, identity)?.let { it.item to video }
        }.toMap()
        return folder.episodes.map { library.episodeState(identity, it, copies[it.key]) }
    }

    /** 补齐剧集详情的请求不阻塞选集和播放。 */
    suspend fun seriesDetails(show: LibraryEntry): SeriesDetails? = session?.seriesDetails(show.key)

    /** 按需读取当前分集的真实原片参数。 */
    suspend fun episodeMedia(entry: LibraryEntry): List<EpisodeMedia> = session?.episodeMedia(entry.key).orEmpty()

    var servers by mutableStateOf(emptyList<SavedServer>())
        private set
    var selectedServer by mutableStateOf<SavedServer?>(null)
        private set
    val activeServer get() = selectedServer?.takeIf { session != null }
    private val downloader = OriginalDownload(app, library)
    private val homeCache = HomeCache(app)
    var listingServers by mutableStateOf(true)
        private set
    val posters = PosterCache(downloader.transport, app.cacheDir)
    val titleResources = TitleResources(posters, homeCache)
    val catalog = HomeCatalog(scope, accounts, posters, homeCache, app) { offline }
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
    private val posterJobs = mutableSetOf<Job>()
    var provider by mutableStateOf<Provider?>(null)
        private set
    val mediaServer get() = provider?.mediaServer == true
    val offline get() = app.offline
    var slot: TransferSlot? = null
        private set
    private var session by mutableStateOf<MediaLibrary?>(null)
    private val syncLock = Mutex()
    private var query: Job? = null
    private var captionJob: Job? = null
    var captionStatus by mutableStateOf<CaptionStatus?>(null)
        private set
    val fetchingCaptions get() = captionStatus?.label == R.string.fetching_subtitles
    var removing by mutableStateOf(false)
        private set
    var removeFailed by mutableStateOf(false)
        private set
    private var transfer: Job? = null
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
    var syncRemaining by mutableStateOf<Int?>(null)
        private set
    var downloads by mutableStateOf(emptyList<Download>())
        private set
    var restoring by mutableStateOf(true)
        private set
    private var owner by mutableStateOf<String?>(null)
    val running get() = downloads.any { it.error == null || it.error == R.string.queued }

    init {
        scope.launch {
            snapshotFlow {
                if (!app.preferences.sync || offline || restoring) {
                    null
                } else {
                    Triple(playbackRevision, app.defaultNetwork, progressAccounts())
                }
            }.conflate().collect { state ->
                val (_, network, available) = state ?: return@collect
                for ((identity, connection) in available) {
                    if (network != app.defaultNetwork) {
                        return@collect
                    }
                    try {
                        submitProgress(identity, connection, automatic = true)
                    } catch (_: IOException) {
                        ensureActive()
                    } catch (_: MediaException) {
                        ensureActive()
                    } catch (_: IllegalStateException) {
                        ensureActive()
                    } catch (_: SecurityException) {
                        ensureActive()
                    }
                }
            }
        }
        scope.launch {
            val saved = accounts.list()
            servers = (servers + saved).distinctBy { it.id }
            refreshHome()
            listingServers = false
        }
        scope.launch {
            try {
                downloads = downloader.restore()
                refresh()
            } finally {
                restoring = false
            }
        }
    }

    /** 断网或页面退出时不拉取片架，当前未保存的媒体连接也参加聚合。 */
    fun refreshHome(reload: Boolean = false) {
        if (!offline && app.visible) {
            catalog.update(servers, session, provider, reload)
        }
    }

    /** 切网保留详情与用户当前页，取消旧网络的在途操作而不跨网络重试。 */
    fun suspendNetwork() {
        transfer?.cancel()
        captionJob?.cancel()
        posterJobs.toList().forEach { it.cancel() }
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

    /** 按同一来源记住版本，服务端移除该版本后正常回退。 */
    fun preferredVersion(key: String): String? = owner?.let { addresses.getString(downloadId(it, key, "edition"), null) }

    /** 只持久化用户明确选择的版本标识。 */
    fun chooseVersion(key: String, version: String) {
        val identity = owner ?: return
        addresses.edit { putString(downloadId(identity, key, "edition"), version) }
    }

    /** 只从本账号获取本地预告，不默认连接第三方站点。 */
    fun playTrailer(entry: LibraryEntry, approved: Network?, start: (OnlineMovie) -> Unit) {
        val library = session ?: return
        val account = owner ?: return
        request {
            val trailer = library.trailers(entry.key).firstOrNull() ?: throw DownloadError(R.string.trailer_none)
            val version = library.originals(trailer.key).firstOrNull() ?: throw DownloadError(R.string.trailer_none)
            start(resolveMovie(library, account, trailer, version, approved, fresh = false))
        }
    }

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

    /** 以当前账号的本机索引标记片库中的下载，不发起远程查询。 */
    fun downloadedKeys(): Set<String> {
        val identity = owner ?: return emptySet()
        return app.videos.mapNotNull { library.copyKey(it, identity)?.item }.toSet()
    }

    /** 每类服务器只记住上次选择或成功连接的地址，不保存直链、账号或密码。 */
    fun recentAddress(type: Provider): String? = addresses.getString(type.key, null)

    /** 只接受经过校验且由用户点选的发现结果，未选中的广播不落盘。 */
    fun rememberServer(type: Provider, address: String) {
        val url = mediaAddress(address, type) ?: return
        if (type.mediaServer && localAddress(url.host)) {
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
            withContext(Dispatchers.IO) { posters.removeAccount(server.id) }
        }
        if (recentAddress(server.type) == server.address) {
            forgetAddress(server.type)
        }
    }

    /** 清空在线图片与字标标签，保留片架快照、下载文件和本机记录。 */
    suspend fun clearArtworkCache(): Long {
        titleResources.clear()
        homeCache.removeLogos()
        return withContext(Dispatchers.IO) {
            val removed = posters.allocatedBytes + posters.removeAccount()
            posters.clear()
            removed
        }
    }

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
            val connection = connectSource(type.key, url.toString(), username.trim(), password)
            val previous = selectedServer
            selectedServer = null
            enter(connection, type, url.toString(), username.trim(), keep && type.mediaServer && url.host != "127.0.0.1")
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

    /** 只从当前账号的内存缓存取图，不因路由切换借用其他账号的封面。 */
    fun previewArt(entry: LibraryEntry, pending: HomeTitle?): Bitmap? {
        val identity = if (pending != null) { pending.feed.owner } else { owner }
        if (identity == null) {
            return null
        }
        return posters.peek(identity, entry)
    }

    /** 横幅不可用时回退到竖版封面。 */
    suspend fun poster(entry: LibraryEntry, wide: Boolean = false): Bitmap? {
        if (wide && entry.backdropTag.isNotBlank()) {
            artwork(entry.key, entry.backdropTag, true)?.let { return it }
        }
        return artwork(entry.key, entry.coverTag)
    }

    /** 字标按当前详情或首页片架的账号取图，只使用媒体库提供的字标。 */
    suspend fun titleImage(entry: LibraryEntry, tag: String?, feed: ServerFeed?): Bitmap? {
        if (offline || (!entry.key.startsWith("video:") && !entry.key.startsWith("series:"))) {
            return null
        }
        val connection = if (feed == null) { session } else { feed.connection }
        val identity = if (feed == null) { owner } else { feed.owner }
        val account = if (feed == null) { activeServer?.id } else { feed.server?.id }
        if (connection == null || identity == null) {
            return null
        }
        return titleResources.load(connection, identity, account, entry.key, tag)
    }

    /** 同步查看内存中的字标缓存，供首帧直接显示而不先露出普通片名。 */
    fun titlePeek(owner: String, account: String?, entry: LibraryEntry): TitlePeek {
        if (offline || (!entry.key.startsWith("video:") && !entry.key.startsWith("series:"))) {
            return TitlePeek.Absent
        }
        return titleResources.peek(owner, account, entry.key)
    }

    /** 人物与剧照共用当前会话的图片缓存，切换来源时取消加载。 */
    suspend fun artwork(key: String, tag: String, wide: Boolean = false): Bitmap? {
        if (offline) {
            return null
        }
        val connection = session ?: return null
        val identity = owner ?: return null
        return coroutineScope {
            val job = coroutineContext.job
            posterJobs.add(job)
            try {
                posters.get(connection, identity, key, tag, wide = wide)
            } finally {
                posterJobs.remove(job)
            }
        }
    }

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
        val first = children.firstOrNull { it.key == hint }
            ?: local.firstNotNullOfOrNull { seasons[it.episode?.season] }
            ?: children.filter { it.position > 0 && !it.finished }.maxByOrNull { it.updated }
            ?: children.firstOrNull { it.detail != "#00" && !it.finished }
            ?: children.first()
        return Folder(entry.name, connection.children(first.key), first.key, children, entry)
    }

    /** 只在当前账号和当前电影内推荐，候选跨版本去重，不追加网络请求。 */
    suspend fun recommendations(entry: LibraryEntry): List<HomeTitle> {
        val identity = owner ?: return emptyList()
        val movies = catalog.allTitles.filter { it.feed.owner == identity }
        return withContext(Dispatchers.Default) {
            movies.asSequence()
                .filterNot { it.entry.key == entry.key || it.entry.folder }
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

    /** 即便当前是最后一集，仍可以按同一账号的季标识回到任意分集。 */
    fun sameSeason(origin: PlaybackOrigin?): Boolean {
        val directory = folder ?: return false
        val identity = owner ?: return false
        return origin?.owner == identity && origin.season == downloadId(identity, directory.key, "season")
    }

    /** 在线下一集只匹配同账号、同季、紧邻集号，不自动发起传输。 */
    fun following(origin: PlaybackOrigin?): EpisodeState? {
        val directory = folder ?: return null
        val identity = owner ?: return null
        if (origin == null || origin.owner != identity || origin.season != downloadId(identity, directory.key, "season")) {
            return null
        }
        val current = directory.episodes.singleOrNull { it.key == origin.entry.key } ?: return null
        val number = current.detail.removePrefix("#").toIntOrNull() ?: return null
        return episodeStates(directory).singleOrNull { it.entry.detail.removePrefix("#").toIntOrNull() == number + 1 }
    }

    /** 播放明确选中的分集，优先读取该集有进度的原片。 */
    fun playEpisode(entry: LibraryEntry, approved: Network?, online: (OnlineMovie) -> Unit) {
        val connection = session ?: return
        val identity = owner ?: return
        if (entry !in folder?.episodes.orEmpty() || loading || offline) {
            return
        }
        quickPlayKey = entry.key
        request {
            val versions = connection.originals(entry.key)
            val version = versions.firstOrNull { it.resumeAt > 0 } ?: versions.firstOrNull()
                ?: throw DownloadError(R.string.wrong_version)
            val directory = folder
            val season = directory?.seasons?.firstOrNull { it.key == directory.key }?.detail?.removePrefix("#")
            val number = entry.detail.removePrefix("#")
            val code = if (season?.toIntOrNull() != null && number.toIntOrNull() != null) {
                "S${season}E$number"
            } else {
                entry.detail
            }
            val fullTitle = listOfNotNull(directory?.show?.name, code, entry.name).joinToString(" · ")
            val group = directory?.let { downloadId(identity, it.key, "season") }
            online(resolveMovie(connection, identity, entry.copy(name = fullTitle), version, approved, season = group))
        }
    }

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

    /** 按当前账号、条目与版本定位副本；同名影片和其他服务器的记录不能替代。 */
    fun localVersion(version: Original): Video? {
        val identity = owner ?: return null
        val item = editions?.video?.key ?: return null
        val uri = library.copyUri(downloadId(identity, item, version.id))
        return app.videos.firstOrNull { it.downloaded && it.uri == uri && library.copyKey(it, identity) != null }
    }

    /** 只在用户点播放后解析原片。副本已登记但损坏时由本地入口提示，不悄悄改走网络。 */
    fun play(
        version: Original,
        approved: Network?,
        local: (Video) -> Unit,
        online: (OnlineMovie) -> Unit,
    ) {
        localVersion(version)?.let {
            local(it)
            return
        }
        val identity = owner ?: return
        val connection = session ?: return
        val item = editions?.video ?: return
        request {
            online(resolveMovie(connection, identity, item, version, approved, fresh = false))
        }
    }

    private val homeCopies by derivedStateOf {
        val downloaded = app.videos.filter(Video::downloaded)
        catalog.feeds.associateWith { feed ->
            val identity = feed.owner ?: return@associateWith emptyMap()
            buildMap {
                for (video in downloaded) {
                    val key = library.copyKey(video, identity) ?: continue
                    val selected = addresses.getString(downloadId(identity, key.item, "edition"), null)
                    if (key.item !in this || key.version == selected) {
                        put(key.item, video)
                    }
                }
            }
        }
    }

    val hasHomeCopies get() = homeCopies.values.any { it.isNotEmpty() }

    /** 每个账号仅核对一次本机副本，多个版本仍优先最近入库的文件。 */
    fun homeCopy(title: HomeTitle): Video? = homeCopies[title.feed]?.get(title.entry.key)

    /** 仅电影可按公共编号换源，剧集续播不可按整剧编号跨集匹配。 */
    fun playableTitle(title: HomeTitle): HomeTitle {
        val work = title.item.work?.takeIf { it.startsWith("Movie:") } ?: return title
        if (homeCopy(title) != null) { return title }
        val candidates = catalog.alternatives[work].orEmpty()
        candidates.firstOrNull { homeCopy(it) != null }?.let { return it }
        if (title.feed.connection != null && !title.feed.unavailable) { return title }
        return candidates.firstOrNull { it.feed.connection != null && !it.feed.unavailable } ?: title
    }

    /** 续播直接解析同一来源的版本，优先使用有进度的原片，不切换目录或中断下载。 */
    fun playHome(title: HomeTitle, approved: Network?, online: (OnlineMovie) -> Unit) {
        val connection = title.feed.connection ?: return
        if (loading || offline || title.feed !in catalog.feeds || title.entry.folder) {
            return
        }
        quickPlayKey = title.key
        request {
            val versions = connection.originals(title.entry.key)
            val resumeVersion = title.entry.version?.takeIf { title.entry.position > 0 }
            val version = if (resumeVersion != null) {
                versions.firstOrNull { it.id == resumeVersion }
            } else {
                val selected = addresses.getString(downloadId(connection.downloadScope(), title.entry.key, "edition"), null)
                versions.firstOrNull { it.id == selected } ?: versions.firstOrNull { it.resumeAt > 0 } ?: versions.firstOrNull()
            } ?: throw DownloadError(R.string.wrong_version)
            online(resolveMovie(connection, connection.downloadScope(), title.entry, version, approved, season = title.season))
        }
    }

    /** 从首页和详情发起原片请求都核对网络和账号；不把认证信息传给界面。 */
    private suspend fun resolveMovie(
        connection: MediaLibrary, identity: String, item: LibraryEntry, version: Original, approved: Network?,
        fresh: Boolean = true, season: String? = null,
    ): OnlineMovie {
        val network = downloader.transport.streamNetwork(approved)
        val stream = connection.transfer(item.key, version.id)
        currentCoroutineContext().ensureActive()
        if (offline || network != downloader.transport.streamNetwork(approved)) {
            throw DownloadError(R.string.network_changed)
        }
        if ("${stream.server}\u0000${stream.account}" != identity) {
            throw DownloadError(R.string.wrong_account)
        }
        val id = downloadId(identity, item.key, version.id)
        if (fresh && app.preferences.sync) {
            library.acceptProgress(identity, item.key, version, finished = false)?.let(app::refreshPlayback)
        }
        library.noteVersion(identity, item.key, version.id)
        return OnlineMovie(library.copyUri(id), item.name, version.resumeAt, network, stream,
            PlaybackOrigin(identity, item, version, season))
    }

    /** 重试必须重新取得原账号、原版本的播放请求，不能复用过期地址或自动换源。 */
    suspend fun reconnect(origin: PlaybackOrigin, approved: Network?): OnlineMovie {
        if (offline) {
            throw DownloadError(R.string.update_no_network)
        }
        val connection = session?.takeIf { owner == origin.owner }
            ?: catalog.feeds.firstOrNull { it.owner == origin.owner }?.connection
            ?: throw DownloadError(R.string.server_expired)
        try {
            return resolveMovie(connection, origin.owner, origin.entry, origin.version, approved, fresh = false, season = origin.season)
        } catch (failure: MediaException) {
            throw DownloadError(failure.label())
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            throw DownloadError(R.string.server_expired)
        }
    }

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

    /** 入口只统计当前来源的本地改动，不因打开页面而访问服务器。 */
    fun pendingCount(): Int {
        if (!mediaServer) {
            return 0
        }
        val identity = owner ?: return 0
        return library.pending(app.videos, identity).size
    }

    /** 同账号优先用当前会话，其他已登录账号只使用自己片架的连接。 */
    private fun progressAccounts(): Map<String, MediaLibrary> = buildMap {
        for (feed in catalog.feeds) {
            val identity = feed.owner ?: continue
            val connection = feed.connection ?: continue
            put(identity, connection)
        }
        val active = session
        val identity = owner
        if (mediaServer && active != null && identity != null) {
            put(identity, active)
        }
    }

    /** 单集缺失或换版只保留该条；账号或网络失效中止整批，回读成功才确认对应修订。 */
    private suspend fun submitProgress(identity: String, connection: MediaLibrary, automatic: Boolean) {
        syncLock.withLock {
            val videos = app.videos
            val queue = withContext(Dispatchers.Default) { library.pending(videos, identity) }
            if (queue.isEmpty()) {
                return
            }
            val network = downloader.transport.currentNetwork()
            var changed = false
            for (pending in queue) {
                val watch = pending.watch ?: continue
                if ((automatic && !app.preferences.sync) || progressAccounts()[identity] !== connection || offline) {
                    return
                }
                if (downloader.transport.currentNetwork() != network) {
                    throw DownloadError(R.string.network_changed)
                }
                val updated = try {
                    connection.syncProgress(watch)
                } catch (_: MediaException.Missing) {
                    currentCoroutineContext().ensureActive()
                    continue
                } ?: continue
                library.acknowledge(pending, updated)
                changed = true
            }
            if (changed && !offline && app.visible) {
                catalog.feeds.firstOrNull { it.owner == identity }?.refresh(scope, force = true)
            }
            if (identity == owner) {
                syncRemaining = pendingCount()
            }
        }
    }

    /** 默认手动合并当前账号；自动模式也保留手动重试入口。 */
    fun syncProgress() {
        if (!mediaServer) {
            return
        }
        val connection = session ?: return
        val identity = owner ?: return
        syncRemaining = null
        request { submitProgress(identity, connection, automatic = false) }
    }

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
    private fun request(fetch: suspend () -> Unit) {
        if (offline || loading) {
            return
        }
        loading = true
        error = null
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
        return enqueue(listOf(current.video to version))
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
        if (!enqueue(chosen.filterNotNull())) {
            return false
        }
        batch = null
        return true
    }

    /** 单集和整季共用版本隔离规则，原片变化的旧任务必须单独确认重下。 */
    private fun enqueue(entries: List<Pair<LibraryEntry, Original>>): Boolean {
        val identity = owner ?: return false
        val directory = folder ?: return false
        val season = directory.seasons.find { it.key == directory.key }
        val label = if (season == null) {
            path.takeLast(2).joinToString(" · ") { it.title }
        } else {
            "${directory.title} · ${season.name}"
        }
        val tasks = entries.mapNotNull { (video, version) ->
            val id = downloadId(identity, video.key, version.id)
            val existing = downloads.find { it.id == id }
            if (existing?.error == R.string.changed) {
                return@mapNotNull null
            }
            val number = video.detail.removePrefix("#").toIntOrNull()
            val episode = if (directory.last != null && number != null) {
                Episode(downloadId(identity, directory.key, "season"), number, directory.last, label)
            } else {
                null
            }
            existing?.copy(captions = mediaServer && captions, info = video.info())
                ?: Download(id, video.key, video.name, version, episode = episode, captions = mediaServer && captions, info = video.info())
        }
        return start(tasks, restart = false)
    }

    /** 在请求原片前核对登录身份，绝不向新来源发送旧任务的影片标识。 */
    fun matches(task: Download): Boolean {
        val identity = owner ?: return false
        return downloadId(identity, task.item, task.version.id) == task.id
    }

    /** 仅版本无法校验时提供显式重下，普通重试保留文件。 */
    fun retry(task: Download) {
        start(listOf(task), restart = task.error == R.string.changed)
    }

    /** 一次仅恢复当前来源下已暂停的任务，版本冲突、其他账号和失败项不自动重试。 */
    fun resumeAll() {
        start(downloads.filter { it.error == R.string.download_paused && matches(it) }, restart = false)
    }

    /** 下载页只在任务状态变化后读取分区容量，不跟随每次写入刷新。 */
    suspend fun freeSpace(): Long = withContext(Dispatchers.IO) { downloader.available() }

    /** 只检查用户当前打开的详情或管理清单，关闭页面时终止余下的文件检查。 */
    suspend fun inspectCopies(copies: List<Video>): Map<Uri, CopyCheck> = withContext(Dispatchers.IO) {
        copies.associate { video ->
            ensureActive()
            video.uri to library.inspect(video)
        }
    }

    /** 只接受片库中仍存在的下载副本，跨页和旋转不打断已经确认的清理。 */
    fun removeCopies(selected: List<Video>) {
        if (removing || restoring || running || fetchingCaptions) {
            return
        }
        val keys = selected.map { it.uri }.toSet()
        val copies = app.videos.filter { it.downloaded && it.uri in keys }
        if (copies.isEmpty()) {
            return
        }
        removing = true
        removeFailed = false
        scope.launch {
            try {
                for (video in copies) {
                    try {
                        library.forget(video)
                        if (captionStatus?.uri == video.uri) {
                            captionStatus = null
                        }
                    } catch (_: IOException) {
                        removeFailed = true
                    }
                }
            } finally {
                refresh()
                removing = false
            }
        }
    }

    /** 在设备上核对来源，不为检查字幕资格访问服务端。 */
    fun canFetchCaptions(video: Video): Boolean {
        val identity = owner ?: return false
        return mediaServer && !offline && library.copyKey(video, identity) != null
    }

    /** 解析已下载的精确版本，只请求字幕候选，不打开视频流。 */
    fun fetchCaptions(video: Video) {
        val connection = session ?: return
        val identity = owner ?: return
        val key = library.copyKey(video, identity) ?: return
        if (!mediaServer || offline || removing || restoring || captionJob?.isCompleted == false) {
            return
        }
        captionStatus = CaptionStatus(video.uri, R.string.fetching_subtitles)
        captionJob = scope.launch {
            val label = try {
                val network = downloader.transport.downloadNetwork()
                val source = connection.transfer(key.item, key.version)
                if ("${source.server}\u0000${source.account}" != identity) {
                    throw DownloadError(R.string.wrong_account)
                }
                if (source.captions.isEmpty()) {
                    R.string.subtitles_missing
                } else {
                    val count = withContext(Dispatchers.IO) {
                        downloader.transport.withDownload(network) { client ->
                            library.captions.fetch(key.id, source, client)
                        }
                    }
                    if (count > 0) { R.string.subtitles_saved } else { R.string.subtitles_failed }
                }
            } catch (failure: DownloadError) {
                failure.label
            } catch (failure: MediaException) {
                failure.label()
            } catch (_: IOException) {
                R.string.subtitles_failed
            } catch (_: SecurityException) {
                R.string.local_permission
            }
            ensureActive()
            captionStatus = CaptionStatus(video.uri, label)
        }
    }

    /** 已暂停的任务只在用户确认后清除，失败保留记录。 */
    fun discard(task: Download) {
        if (running || restoring) {
            return
        }
        restoring = true
        scope.launch {
            try {
                downloader.discard(task.id)
                downloads = downloads.filterNot { it.id == task.id }
            } catch (_: IOException) {
                update(task.copy(error = R.string.delete_failed))
            } finally {
                restoring = false
            }
        }
    }

    /** 活动任务排在最前，其他已暂停任务保持原顺序。 */
    private fun update(task: Download) {
        downloads = listOf(task) + downloads.filterNot { it.id == task.id }
    }

    /** 下载前重新解析所选版本；认证请求仅在本次传输调用栈内存活。 */
    private fun start(tasks: List<Download>, restart: Boolean): Boolean {
        val connection = session ?: return false
        val identity = owner ?: return false
        if (offline || removing || tasks.isEmpty() || running || restoring || !tasks.all(::matches)) {
            return false
        }
        val network = try {
            downloader.transport.downloadNetwork()
        } catch (failure: DownloadError) {
            Toast.makeText(app, failure.label, Toast.LENGTH_SHORT).show()
            return false
        }
        val ids = tasks.map { it.id }.toSet()
        downloads = tasks.map { it.copy(error = R.string.queued) } + downloads.filterNot { it.id in ids }
        var current = tasks.first().copy(error = null)
        update(current)
        transfer = scope.launch {
            try {
                downloader.save(tasks, downloads)
                if (downloader.transport.downloadNetwork() != network) {
                    throw DownloadError(R.string.network_changed)
                }
                val system = TransferSlot(app, network)
                slot = system
                system.acquire()
                for ((index, task) in tasks.withIndex()) {
                    ensureActive()
                    current = task.copy(received = if (restart) { 0 } else { task.received }, error = null)
                    update(current)
                    if (downloader.transport.downloadNetwork() != network) {
                        throw DownloadError(R.string.network_changed)
                    }
                    val poster = posters.get(connection, identity, task.item, task.info.tag, network)
                    if (downloader.transport.downloadNetwork() != network) {
                        throw DownloadError(R.string.network_changed)
                    }
                    val source = connection.transfer(task.item, task.version.id)
                    val file = downloader.receive(source, task, network, restart) { bytes, length ->
                        current = current.copy(received = bytes, total = length)
                        update(current)
                        system.progress((index * 100 + current.percent) / tasks.size)
                    }
                    withContext(NonCancellable) {
                        library.downloaded(file, task, poster)
                        downloader.clear(task.id)
                        refresh()
                        downloads = downloads.filterNot { it.id == task.id }
                    }
                }
            } catch (failure: MediaException) {
                ensureActive()
                update(current.copy(error = failure.label()))
            } catch (failure: DownloadError) {
                ensureActive()
                if (failure.label != R.string.network_changed && failure.label != R.string.download_wifi) {
                    update(current.copy(error = failure.label))
                }
            } catch (_: IOException) {
                ensureActive()
                update(current.copy(error = R.string.download_failed))
            } catch (_: SecurityException) {
                update(current.copy(error = R.string.local_permission))
            } finally {
                slot?.finish()
                slot = null
                withContext(NonCancellable) {
                    if (downloads.any { it.id == current.id && it.error == null }) {
                        val paused = withContext(Dispatchers.IO) { downloader.paused(current) }
                        update(paused)
                    }
                    downloads = downloads.map {
                        if (it.error == R.string.queued) { it.copy(error = R.string.download_paused) } else { it }
                    }
                    app.releaseIfIdle()
                }
            }
        }
        return true
    }

    /** 暂停保留已落盘的部分，等旧任务关闭输出流后才能继续。 */
    fun pause() {
        transfer?.cancel()
    }

    /** 首页跨账号跳转可沿用按账号隔离的海报；主动断开时清空内存图片。 */
    fun disconnect(keepArtwork: Boolean = false) {
        query?.cancel()
        captionJob?.cancel()
        captionStatus = null
        transfer?.cancel()
        posterJobs.toList().forEach { it.cancel() }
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
        syncRemaining = null
    }
}

/** 不把服务端响应、地址或令牌放入可见的错误信息。 */
private fun MediaException.label(): Int = when (this) {
    is MediaException.Auth -> R.string.auth_failed
    is MediaException.Missing -> R.string.wrong_version
    is MediaException.Invalid -> R.string.secure_address
    else -> R.string.network_failed
}
