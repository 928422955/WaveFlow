package dev.waveflow.android

import android.graphics.Bitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.io.Closeable
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

private const val HOME_FRESH_MS = 120_000L

internal data class HomeTitle(
    val feed: ServerFeed, val item: HomeItem,
    val season: String? = item.seasonKey?.let { key -> feed.owner?.let { downloadId(it, key, "season") } },
    val following: LibraryEntry? = null,
) {
    val entry get() = item.entry
    val key = feed.id + ":" + entry.key
    val searchText: String by lazy {
        listOf(entry.name, entry.detail, entry.genres.joinToString(" "), item.library, item.originalTitle,
            item.collection.orEmpty(), item.people.joinToString(" ")).joinToString(" ")
    }
    val seriesGroup: String? by lazy {
        item.seasonKey?.let { directory -> feed.owner?.let { seriesGroup(it, directory) } }
            ?: season ?: key.takeIf { entry.detail.startsWith("#") }
    }
    val workKey = item.work?.takeUnless { it.startsWith("Episode:") } ?: key
    val playedAt: Long by lazy {
        try {
            Instant.parse(item.date).toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        } catch (_: ArithmeticException) {
            0L
        }
    }
}

/** 每个账号持有独立的只读片架，目录切换不会挤掉其他来源。临时账号只借用当前会话。 */
internal class ServerFeed(
    val id: String,
    val server: SavedServer?,
    val temporary: MediaLibrary?,
    private val type: Provider,
    private val accounts: SavedServers,
    private val posters: PosterCache,
    private val cache: HomeCache,
) : Closeable {
    var connection: MediaLibrary? = null
        private set
    var owner by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null
    private var indexJob: Job? = null
    var index by mutableStateOf(emptyList<HomeTitle>(), referentialEqualityPolicy())
        private set
    var indexing by mutableStateOf(false)
        private set
    private var indexedAt = 0L

    /** 检索与片架分开：已保存账号先恢复上一次完整索引，刷新中断不丢旧片。 */
    private fun indexLibrary(scope: CoroutineScope, library: MediaLibrary) {
        if (server == null || indexJob?.isActive == true) {
            return
        }
        indexJob = scope.launch {
            val key = "index:$id"
            try {
                if (index.isEmpty()) {
                    indexing = true
                    delay(350)
                    val saved = cache.read(key)
                    if (saved != null && saved.timestamp >= server.savedAt) {
                        index = withContext(Dispatchers.Default) {
                            saved.sections["all"].orEmpty().map { HomeTitle(this@ServerFeed, it) }
                        }
                        indexedAt = saved.timestamp
                    }
                }
                val age = System.currentTimeMillis() - indexedAt
                if (age in 0 until 900_000L) {
                    indexing = false
                    delay(900_000L - age)
                }
                indexing = false
                delay(1500)
                val network = posters.unmeteredRoute ?: return@launch
                indexing = true
                val rows = withContext(Dispatchers.IO) {
                    enumerate(library) { posters.unmeteredRoute == network }
                } ?: return@launch
                ensureActive()
                cache.replace(key, mapOf("all" to rows))
                index = withContext(Dispatchers.Default) { rows.map { HomeTitle(this@ServerFeed, it) } }
                indexedAt = System.currentTimeMillis()
            } catch (_: MediaException) {
                ensureActive()
            } catch (_: IllegalStateException) {
                ensureActive()
            } finally {
                if (isActive) {
                    indexing = false
                }
            }
        }
    }

    /** 同一目录按实际返回条数前进，遇到重复页、异常数量或网络变化就放弃这次快照。 */
    private suspend fun enumerate(library: MediaLibrary, connected: () -> Boolean): List<HomeItem>? {
        val folders = ArrayDeque<Pair<String, String>>()
        if (type == Provider.FN) {
            for (root in library.children("")) {
                if (root.key.startsWith("folder:")) {
                    folders.add(root.key.substringAfter(':') to root.name)
                }
            }
            if (folders.isEmpty()) {
                return null
            }
        } else {
            folders.add("" to "")
        }
        val visited = mutableSetOf<String>()
        val rows = linkedMapOf<String, HomeItem>()
        var requests = 0
        var verifiedAccess = false
        while (folders.isNotEmpty()) {
            val (parent, label) = folders.removeFirst()
            if (!visited.add(parent)) {
                continue
            }
            var offset = 0
            val pages = mutableSetOf<Pair<String?, String?>>()
            while (true) {
                if (!connected() || ++requests > 1500) {
                    return null
                }
                val page = try {
                    library.catalogPage(parent, offset)
                } catch (failure: MediaException.Auth) {
                    if (type != Provider.FN || parent.isEmpty() || offset != 0 || !connected()) {
                        throw failure
                    }
                    if (!verifiedAccess) {
                        library.children("")
                        verifiedAccess = true
                    }
                    break
                }
                if (page.items.isNotEmpty() && !pages.add(page.items.first().entry.key to page.items.last().entry.key)) {
                    return null
                }
                for (item in page.items) {
                    rows.putIfAbsent(item.entry.key, if (label.isBlank()) { item } else { item.copy(library = label) })
                    if (rows.size > 50000) { return null }
                }
                if (parent.isNotEmpty()) {
                    for (child in page.folders) {
                        folders.add(child to label)
                    }
                }
                val next = page.next ?: break
                if (next <= offset) { return null }
                offset = next
            }
        }
        return rows.values.toList()
    }

    /** 可见海报优先命中内存，不为首帧启动多余协程。 */
    fun thumbnail(entry: LibraryEntry, wide: Boolean): Bitmap? =
        owner?.let { posters.peek(it, if (wide) { entry } else { entry.copy(backdropTag = "") }) }

    var sections by mutableStateOf(emptyMap<String, List<HomeTitle>>())
        private set
    var loading by mutableStateOf(true)
        private set
    var expired by mutableStateOf(false)
        private set
    var unavailable by mutableStateOf(false)
        private set
    var playedTitles by mutableStateOf(emptyList<HomeTitle>())
        private set
    private var saveTitles: Job? = null
    private var nextLookup: Job? = null

    /** 只登记真正播放的媒体原片，保留相邻分集的展示信息，不保存播放地址。 */
    fun notePlayback(scope: CoroutineScope, origin: PlaybackOrigin) {
        if (origin.trailer || origin.owner != owner || expired || !origin.entry.key.startsWith("video:") || origin.entry.folder) {
            return
        }
        val entry = origin.entry.copy(version = origin.version.id)
        val item = HomeItem(entry, null, "", Instant.now().toString(), 0, emptyList(), null, "", origin.seasonKey)
        val title = HomeTitle(this, item, origin.season, origin.following)
        playedTitles = (listOf(title) + playedTitles.filterNot { it.key == title.key }).take(48)
        persistTitles(scope)
    }

    /** 首页直接开播没有选集页上下文。在线自然完播后仅核对这一季，不探测原片或跨季。 */
    fun findFollowing(scope: CoroutineScope, origin: PlaybackOrigin) {
        val directory = origin.seasonKey ?: return
        val library = connection ?: return
        val route = posters.unmeteredRoute ?: return
        val record = playedTitles.firstOrNull { it.entry.key == origin.entry.key } ?: return
        if (expired || owner != origin.owner || record.following != null || !directory.startsWith("season:")) {
            return
        }
        nextLookup?.cancel()
        nextLookup = scope.launch {
            val entries = try {
                library.children(directory)
            } catch (_: MediaException) {
                return@launch
            } catch (_: IllegalStateException) {
                return@launch
            }
            ensureActive()
            if (connection !== library || posters.unmeteredRoute != route || record !in playedTitles) {
                return@launch
            }
            val current = entries.singleOrNull { it.key == record.entry.key && it.detail == record.entry.detail } ?: return@launch
            val next = entries.adjacentTo(current) ?: return@launch
            val prefix = record.entry.name.removeSuffix(current.name).removeSuffix(" · ")
            val label = when {
                prefix == record.entry.name || prefix.isBlank() -> "${next.detail} · ${next.name}"
                prefix.endsWith("E${current.detail.removePrefix("#")}") ->
                    "${prefix.substringBeforeLast("E")}E${next.detail.removePrefix("#")} · ${next.name}"
                else -> "$prefix · ${next.detail} · ${next.name}"
            }
            playedTitles = playedTitles.map { if (it === record) { it.copy(following = next.copy(name = label)) } else { it } }
            persistTitles(scope)
        }
    }

    /** 同一账号的记录与后继集在一次事务内写入，临时登录只留内存。 */
    private fun persistTitles(scope: CoroutineScope) {
        if (server != null) {
            val rows = playedTitles.groupBy({ it.season.orEmpty() }, HomeTitle::item).toMutableMap()
            for (record in playedTitles) {
                val next = record.following ?: continue
                rows["next:${record.entry.key}"] = listOf(record.item.copy(entry = next))
            }
            saveTitles?.cancel()
            saveTitles = scope.launch { cache.replace("episodes:$id", rows) }
        }
    }

    /** 相邻集仅用于完播推荐，不能作为实际观看记录恢复。 */
    private suspend fun restoreTitles() {
        val account = server ?: return
        if (playedTitles.isNotEmpty()) {
            return
        }
        val saved = cache.read("episodes:$id") ?: return
        if (saved.timestamp < account.savedAt || playedTitles.isNotEmpty()) {
            return
        }
        playedTitles = saved.sections.filterKeys { !it.startsWith("next:") }.flatMap { (season, entries) ->
            entries.map {
                val next = saved.sections["next:${it.entry.key}"]?.singleOrNull()?.entry
                HomeTitle(this, it, season.ifEmpty { null }, next)
            }
        }.sortedByDescending { it.playedAt }
    }

    /** 首屏先恢复本机快照；短时间重启复用缓存，到期或网络切换才拉取。 */
    fun refresh(scope: CoroutineScope, force: Boolean = false) {
        if (force) {
            suspendNetwork()
        }
        if (job?.isActive == true && !force) {
            return
        }
        job?.cancel()
        loading = sections.isEmpty()
        expired = false
        unavailable = false
        job = scope.launch {
            try {
                val saved = if (server != null && sections.isEmpty()) { async { cache.read(id) } } else { null }
                val library = connection ?: temporary ?: accounts.restore(requireNotNull(server))
                connection = library
                owner = library.downloadScope()
                val snapshot = saved?.await()
                if (snapshot != null && snapshot.timestamp >= (server?.savedAt ?: Long.MAX_VALUE)) {
                    publish(snapshot.sections)
                    loading = false
                }
                restoreTitles()
                indexLibrary(scope, library)
                if (!force && snapshot != null && sections.isNotEmpty()) {
                    val age = System.currentTimeMillis() - snapshot.timestamp
                    if (age in 0 until HOME_FRESH_MS) {
                        delay(HOME_FRESH_MS - age)
                    }
                }
                val fresh = fetch(library)
                ensureActive()
                unavailable = fresh.isEmpty()
                if (fresh.isNotEmpty()) {
                    val next = sections.mapValues { (_, titles) -> titles.map(HomeTitle::item) } + fresh
                    publish(next)
                    if (server != null && fresh.keys.containsAll(listOf("Movie", "Series", "Resume"))) {
                        cache.replace(id, next)
                    }
                }
            } catch (_: IOException) {
                ensureActive()
                expired = true
            } catch (failure: MediaException) {
                ensureActive()
                expired = failure is MediaException.Auth || connection == null
                unavailable = !expired
            } finally {
                if (isActive) {
                    if (expired) {
                        nextLookup?.cancel()
                        indexJob?.cancel()
                        saveTitles?.cancel()
                        playedTitles = emptyList()
                        index = emptyList()
                        indexing = false
                        sections = emptyMap()
                    }
                    loading = false
                }
            }
            if (expired && server != null) {
                cache.replace(id, emptyMap())
                cache.replace("index:$id", emptyMap())
                cache.replace("episodes:$id", emptyMap())
            }
        }
    }

    /** 所有栏目一次发布，内容一致时 Compose 保留当前页码、滚动位置和位图。 */
    private fun publish(items: Map<String, List<HomeItem>>) {
        val previous = sections
        sections = items.filterValues { it.isNotEmpty() }.mapValues { (section, rows) ->
            val old = previous[section].orEmpty()
            if (old.size == rows.size && rows.indices.all { old[it].item == rows[it] }) {
                old
            } else {
                val indexed = old.associateBy { it.entry.key }
                rows.map { row ->
                    indexed[row.entry.key]?.takeIf { it.item == row } ?: HomeTitle(this, row)
                }
            }
        }
    }

    /** 飞牛也单独读取用户续播，资料库只补电影断点，不遍历整剧或请求播放地址。 */
    private suspend fun fetch(library: MediaLibrary): Map<String, List<HomeItem>> = coroutineScope {
        val fresh = mutableMapOf<String, List<HomeItem>>()
        val requests = if (type == Provider.FN) { listOf("Library", "Resume") } else { listOf("Movie", "Series", "Resume") }
        coroutineScope {
            for (section in requests) {
                launch {
                    try {
                        fresh[section] = library.homeItems(section)
                    } catch (failure: MediaException) {
                        if (failure is MediaException.Auth && !(type == Provider.FN && section == "Resume")) {
                            throw failure
                        }
                    }
                }
            }
        }
        val all = when {
            type == Provider.FN -> fresh.remove("Library")
                ?: return@coroutineScope fresh.filterValues { it.isNotEmpty() }
            fresh["Movie"]?.isEmpty() == true && fresh["Series"]?.isEmpty() == true -> library.homeItems("Library")
            else -> return@coroutineScope fresh
        }
        fresh["Movie"] = all.filterNot { it.entry.folder }
        fresh["Series"] = all.filter { it.entry.folder }
        val continued = fresh["Resume"] ?: sections["Resume"].orEmpty()
            .filter { it.entry.detail.startsWith("#") }.map(HomeTitle::item)
        val movies = all.filter { !it.entry.folder && it.progress > 0 }.map { item ->
            item.copy(date = item.entry.updated.ifBlank { item.date })
        }
        fresh["Resume"] = (continued + movies).distinctBy { it.entry.key }
        fresh
    }

    /** 封面不依赖当前浏览的账号，切换来源时仍使用原片的认证信息。 */
    suspend fun poster(entry: LibraryEntry, wide: Boolean): Bitmap? {
        val library = connection ?: return null
        val identity = owner ?: return null
        val account = server?.id
        if (wide && entry.backdropTag.isNotBlank()) {
            posters.get(library, identity, entry.key, entry.backdropTag, wide = true, account = account)?.let { return it }
        }
        return posters.get(library, identity, entry.key, entry.coverTag, account = account)
    }

    /** 网络消失时中断分页和轮询，保留当前快照并允许下次刷新。 */
    fun suspendNetwork() {
        nextLookup?.cancel()
        indexJob?.cancel()
        indexJob = null
        job?.cancel()
        job = null
        indexing = false
        loading = false
    }

    /** 只关闭片架自己恢复的会话，临时连接由浏览器管理。 */
    override fun close() {
        nextLookup?.cancel()
        job?.cancel()
        indexJob?.cancel()
        saveTitles?.cancel()
        if (temporary == null) {
            connection?.close()
        }
        connection = null
        owner = null
    }
}

internal class LibraryIndex(
    val titles: List<HomeTitle> = emptyList(),
    val posters: List<HomeTitle> = emptyList(),
    val searchable: List<HomeTitle> = emptyList(),
    val alternatives: Map<String, List<HomeTitle>> = emptyMap(),
    val collections: Map<String, List<HomeTitle>> = emptyMap(),
)

/** 固定本次片架与分页结果，在后台合并同一账号的重复条目，保留不同来源的版本。 */
internal fun buildIndex(parts: List<Pair<Map<String, List<HomeTitle>>, List<HomeTitle>>>): LibraryIndex {
    val unique = linkedMapOf<String, HomeTitle>()
    for ((shelves, index) in parts) {
        for (section in listOf("Movie", "Series")) {
            for (title in shelves[section].orEmpty()) {
                unique[title.key] = title
            }
        }
        for (title in index) {
            unique[title.key] = title
        }
    }
    val titles = unique.values.sortedByDescending { it.item.date }
    for ((shelves, _) in parts) {
        for (row in shelves["Resume"].orEmpty()) {
            unique.putIfAbsent(row.key, row)
        }
    }
    val works = titles.filter { it.item.work != null }.groupBy(HomeTitle::workKey)
    val sets = titles.filter { !it.item.collection.isNullOrBlank() }.groupBy { it.item.collection.orEmpty() }
        .mapValues { (_, rows) -> rows.distinctBy(HomeTitle::workKey) }.filterValues { it.size > 1 }
    val posters = if (works.values.any { it.size > 1 }) { titles.distinctBy(HomeTitle::workKey) } else { titles }
    return LibraryIndex(titles, posters, unique.values.toList(), works, sets)
}

/** 多来源片架按日期交叉排列，电影和剧集只按外部作品编号合并，续播按账号和具体文件区分。 */
internal class HomeCatalog(
    private val scope: CoroutineScope,
    private val accounts: SavedServers,
    private val posters: PosterCache,
    private val cache: HomeCache,
    private val app: WaveFlowApp,
    private val offline: () -> Boolean,
) : Closeable {
    var feeds by mutableStateOf(emptyList<ServerFeed>())
        private set

    /** 已保存的账号可独立恢复；本次登录但未保存的账号也要立刻出现在首页。 */
    fun update(servers: List<SavedServer>, session: MediaLibrary?, type: Provider?, refresh: Boolean = false) {
        val existing = feeds
        val next = servers.map { server ->
            existing.firstOrNull { it.server == server } ?: ServerFeed(server.id, server, null, server.type, accounts, posters, cache)
        }.toMutableList()
        if (session != null && type?.mediaServer == true) {
            val id = accounts.identity(session)
            if (next.none { it.id == id }) {
                next.add(existing.firstOrNull { it.temporary === session } ?: ServerFeed(id, null, session, type, accounts, posters, cache))
            }
        }
        if (existing.any { it !in next }) { index = LibraryIndex() }
        feeds = next
        existing.filterNot { it in next }.forEach(ServerFeed::close)
        for (feed in next) {
            if (refresh || feed !in existing) {
                feed.refresh(scope, refresh)
            }
        }
    }

    /** 本机断点按账号、分集和版本读取；已完播和主动退回片头的记录也要遮住旧服务器快照。 */
    private var localTitles by mutableStateOf(emptyList<HomeTitle>())

    /** 保存原片上下文，不会触发进度上传或刷新资料库。 */
    fun notePlayback(origin: PlaybackOrigin) {
        feeds.firstOrNull { it.owner == origin.owner }?.notePlayback(scope, origin)
    }

    /** 本机副本没有在线播放来源，缺集时绝不主动访问服务器。 */
    fun completed(origin: PlaybackOrigin) {
        if (!offline() && origin.seasonKey != null && origin.following == null) {
            feeds.firstOrNull { it.owner == origin.owner }?.findFollowing(scope, origin)
        }
    }

    private val history by derivedStateOf {
        val records = localTitles.filter { it.feed in feeds && !it.feed.expired }
        val online = feeds.flatMap { it.sections["Resume"].orEmpty() }
        val watched = feeds.flatMap { it.sections["Movie"].orEmpty() }.filter { it.entry.finished && it.entry.updated.isNotEmpty() }
            .map { it.copy(item = it.item.copy(date = it.entry.updated)) }
        (records + online + watched).distinctBy { it.key }.filter { it.entry.finished || it.entry.position > 0 }
            .sortedByDescending { it.playedAt }
    }

    private val sections = listOf("Movie", "Series", "Resume", "History").associateWith { type ->
        derivedStateOf {
            when (type) {
                "History" -> history
                "Resume" -> history.filterNot { it.entry.finished }
                else -> feeds.flatMap { it.sections[type].orEmpty() }
                    .sortedByDescending { it.item.date }.distinctBy { it.item.work ?: it.key }
            }
        }
    }
    private var index by mutableStateOf(LibraryIndex())
    val awaitingTitles get() = index.titles.isEmpty() && feeds.any {
        it.loading || it.indexing || it.index.isNotEmpty() ||
            !it.sections["Movie"].isNullOrEmpty() || !it.sections["Series"].isNullOrEmpty()
    }
    val allTitles get() = index.titles
    val defaultPosters get() = index.posters
    val searchable get() = if (offline()) { emptyList() } else { index.searchable }
    val alternatives get() = index.alternatives
    val collections get() = if (offline()) { emptyMap() } else { index.collections }

    init {
        scope.launch {
            snapshotFlow { app.playbackRevision to feeds.flatMap { it.playedTitles } }.collectLatest { (_, episodes) ->
                localTitles = withContext(Dispatchers.Default) {
                    episodes.mapNotNull { title ->
                        val owner = title.feed.owner ?: return@mapNotNull null
                        val state = app.library.episodeState(owner, title.entry, null, title.entry.version)
                        if (state.played <= 0L) {
                            return@mapNotNull null
                        }
                        val date = Instant.ofEpochMilli(state.played).toString()
                        val entry = title.entry.copy(position = state.position, finished = state.finished, updated = date)
                        val progress = if (state.duration > 0 && state.position > 0) {
                            (100L * state.position / state.duration).toInt().coerceIn(1, 100)
                        } else { 0 }
                        val next = title.following?.takeIf { candidate ->
                            val status = app.library.episodeState(owner, candidate, null)
                            !status.finished && status.position == 0
                        }
                        title.copy(item = title.item.copy(entry = entry, progress = progress, date = date), following = next)
                    }
                }
            }
        }
        scope.launch {
            snapshotFlow { feeds.map { it.sections to it.index } }.collectLatest { parts ->
                val updated = withContext(Dispatchers.Default) { buildIndex(parts) }
                if (parts == feeds.map { it.sections to it.index }) {
                    index = updated
                }
            }
        }
    }

    /** 只在片架变动时重新排序和按作品去重，输入关键词时复用同一份索引。 */
    fun section(type: String): List<HomeTitle> = if (offline()) { emptyList() } else { sections[type]?.value.orEmpty() }

    /** 失去网络或最后一个页面退出后释放各来源的会话。 */
    override fun close() {
        feeds.forEach(ServerFeed::close)
        feeds = emptyList()
        index = LibraryIndex()
    }
}
