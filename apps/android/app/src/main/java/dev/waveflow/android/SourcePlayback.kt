package dev.waveflow.android

import android.content.SharedPreferences
import android.net.Network
import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import uniffi.waveflow_mobile.EpisodeMedia
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.SeriesDetails

internal class SourcePlayback(
    private val source: MediaSource,
    private val app: WaveFlowApp,
    private val library: VideoLibrary,
    private val addresses: SharedPreferences,
    private val transport: WifiTransfer,
) {
    private val offline get() = app.offline
    private val catalog get() = source.catalog
    private val owner get() = source.owner
    private val session get() = source.session
    private val folder get() = source.folder
    private val editions get() = source.editions
    private val loading get() = source.loading

    /** 电影续播只匹配当前版本，切换原片时不能沿用另一版的断点。 */
    fun movieState(entry: LibraryEntry, version: Original, copy: Video?): EpisodeState? {
        val identity = owner ?: return null
        val selected = entry.copy(position = version.resumeAt, finished = entry.finished && entry.version == version.id)
        return library.episodeState(identity, selected, copy, version.id)
    }

    /** 仅按当前账号匹配本地副本，一次构建整季的观看状态。 */
    suspend fun prepareEpisodes(folder: Folder): List<EpisodeState> {
        val identity = owner ?: return emptyList()
        val videos = app.videos
        return withContext(Dispatchers.Default) { episodeStates(folder, identity, videos) }
    }

    fun episodeStates(folder: Folder): List<EpisodeState> {
        val identity = owner ?: return emptyList()
        return episodeStates(folder, identity, app.videos)
    }

    private fun episodeStates(folder: Folder, identity: String, videos: List<Video>): List<EpisodeState> {
        val copies = videos.mapNotNull { video ->
            library.copyKey(video, identity)?.let { it.item to video }
        }.toMap()
        return folder.episodes.map { library.episodeState(identity, it, copies[it.key]) }
    }

    /** 补齐剧集详情的请求不阻塞选集和播放。 */
    suspend fun seriesDetails(show: LibraryEntry): SeriesDetails? {
        val connection = session ?: return null
        return withContext(Dispatchers.IO) { connection.seriesDetails(show.key) }
    }

    /** 按需读取当前分集的真实原片参数。 */
    suspend fun episodeMedia(entry: LibraryEntry): List<EpisodeMedia> = session?.episodeMedia(entry.key).orEmpty()

    /** 按同一来源记住版本，服务端移除该版本后正常回退。 */
    fun preferredVersion(key: String): String? = owner?.let { addresses.getString(downloadId(it, key, "edition"), null) }

    fun preferredOriginal(versions: List<Original>): Original? = app.preferences.quality.preferred(versions)

    /** 只持久化用户明确选择的版本标识。 */
    fun chooseVersion(key: String, version: String) {
        val identity = owner ?: return
        addresses.edit { putString(downloadId(identity, key, "edition"), version) }
    }

    /** 只从本账号获取本地预告，不默认连接第三方站点。 */
    fun playTrailer(entry: LibraryEntry, approved: Network?, start: (OnlineMovie) -> Unit) {
        val library = session ?: return
        val account = owner ?: return
        source.request {
            val trailer = library.trailers(entry.key).firstOrNull() ?: throw DownloadError(R.string.trailer_none)
            val version = library.originals(trailer.key).firstOrNull() ?: throw DownloadError(R.string.trailer_none)
            start(resolveMovie(library, account, trailer, version, approved, fresh = false, trailer = true))
        }
    }

    /** 以当前账号的本机索引标记片库中的下载，不发起远程查询。 */
    fun downloadedKeys(): Set<String> {
        val identity = owner ?: return emptySet()
        return app.videos.mapNotNull { library.copyKey(it, identity)?.item }.toSet()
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
        source.request(playKey = entry.key) {
            val versions = connection.originals(entry.key)
            val version = versions.firstOrNull { it.resumeAt > 0 } ?: preferredOriginal(versions)
                ?: throw DownloadError(R.string.wrong_version)
            val directory = folder?.takeIf { entry in it.episodes } ?: return@request
            val group = downloadId(identity, directory.key, "season")
            online(resolveMovie(connection, identity, directory.namedEpisode(entry), version, approved,
                season = group, seasonKey = directory.key, versions = versions,
                following = directory.episodes.adjacentTo(entry)?.let(directory::namedEpisode)))
        }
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
        val current = editions ?: return
        val item = current.video
        source.request {
            online(resolveMovie(connection, identity, item, version, approved, fresh = false, versions = current.versions))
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
        source.request(playKey = title.key) {
            val versions = connection.originals(title.entry.key)
            val resumeVersion = title.entry.version?.takeIf { title.entry.position > 0 }
            val version = if (resumeVersion != null) {
                versions.firstOrNull { it.id == resumeVersion }
            } else {
                val selected = addresses.getString(downloadId(connection.downloadScope(), title.entry.key, "edition"), null)
                versions.firstOrNull { it.id == selected } ?: versions.firstOrNull { it.resumeAt > 0 } ?: preferredOriginal(versions)
            } ?: throw DownloadError(R.string.wrong_version)
            online(resolveMovie(connection, connection.downloadScope(), title.entry, version, approved,
                season = title.season, seasonKey = title.item.seasonKey, following = title.following, versions = versions))
        }
    }

    /** 从首页和详情发起原片请求都核对网络和账号；不把认证信息传给界面。 */
    private suspend fun resolveMovie(
        connection: MediaLibrary, identity: String, item: LibraryEntry, version: Original, approved: Network?,
        fresh: Boolean = true, season: String? = null,
        seasonKey: String? = null, following: LibraryEntry? = null, trailer: Boolean = false,
        versions: List<Original> = listOf(version),
    ): OnlineMovie {
        val network = transport.streamNetwork(approved)
        val started = SystemClock.elapsedRealtime()
        val stream = connection.transfer(item.key, version.id)
        val resolutionMs = SystemClock.elapsedRealtime() - started
        currentCoroutineContext().ensureActive()
        if (offline || network != transport.streamNetwork(approved)) {
            throw DownloadError(R.string.network_changed)
        }
        if ("${stream.server}\u0000${stream.account}" != identity) {
            throw DownloadError(R.string.wrong_account)
        }
        val id = downloadId(identity, item.key, version.id)
        if (fresh && app.preferences.sync) {
            library.acceptProgress(identity, item.key, version, finished = false)?.let(app::refreshPlayback)
        }
        return OnlineMovie(library.copyUri(id), item.name, version.resumeAt, network, stream,
            PlaybackOrigin(identity, item, version, season, seasonKey, following, trailer, versions,
                fnos = connection.isFn()), resolutionMs)
    }

    /** 播放会话可能来自当前连接或首页缓存的媒体库；切档与清理转码都按账号找到同一个连接。 */
    fun connectionFor(identity: String): MediaLibrary? =
        session?.takeIf { owner == identity }
            ?: catalog.feeds.firstOrNull { it.owner == identity }?.connection

    /** 重试必须重新取得原账号、原版本的播放请求，不能复用过期地址或自动换源。 */
    suspend fun reconnect(origin: PlaybackOrigin, approved: Network?): OnlineMovie {
        if (offline) {
            throw DownloadError(R.string.update_no_network)
        }
        val connection = session?.takeIf { owner == origin.owner }
            ?: catalog.feeds.firstOrNull { it.owner == origin.owner }?.connection
            ?: throw DownloadError(R.string.server_expired)
        try {
            return resolveMovie(connection, origin.owner, origin.entry, origin.version, approved, fresh = false,
                season = origin.season, seasonKey = origin.seasonKey, following = origin.following, trailer = origin.trailer,
                versions = origin.versions)
        } catch (failure: MediaException) {
            throw DownloadError(failure.label())
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            throw DownloadError(R.string.server_expired)
        }
    }
}
