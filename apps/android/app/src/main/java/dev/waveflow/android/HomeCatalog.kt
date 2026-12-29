package dev.waveflow.android

import android.graphics.Bitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

private const val HOME_FRESH_MS = 120_000L

internal data class HomeTitle(val feed: ServerFeed, val item: HomeItem) {
    val entry get() = item.entry
    val key = feed.id + ":" + entry.key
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
    var sections by mutableStateOf(emptyMap<String, List<HomeTitle>>())
        private set
    var loading by mutableStateOf(true)
        private set
    var expired by mutableStateOf(false)
        private set
    var unavailable by mutableStateOf(false)
        private set

    /** 首屏先恢复本机快照；短时间重启复用缓存，到期或网络切换才拉取。 */
    fun refresh(scope: CoroutineScope, force: Boolean = false) {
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
                    val age = System.currentTimeMillis() - snapshot.timestamp
                    if (!force && age in 0 until HOME_FRESH_MS) {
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
                        sections = emptyMap()
                    }
                    loading = false
                }
            }
            if (expired && server != null) {
                cache.replace(id, emptyMap())
            }
        }
    }

    /** 所有栏目一次发布，内容一致时 Compose 保留当前页码、滚动位置和位图。 */
    private fun publish(items: Map<String, List<HomeItem>>) {
        sections = items.filterValues { it.isNotEmpty() }.mapValues { (_, rows) ->
            rows.map { HomeTitle(this, it) }
        }
    }

    /** 各栏目并行请求；接口出错的栏目沿用快照，飞牛按资料库读取并重新推导续播。 */
    private suspend fun fetch(library: MediaLibrary): Map<String, List<HomeItem>> = coroutineScope {
        val fresh = mutableMapOf<String, List<HomeItem>>()
        if (type != Provider.FN) {
            coroutineScope {
                for (section in listOf("Movie", "Series", "Resume")) {
                    launch {
                        try {
                            fresh[section] = library.homeItems(section)
                        } catch (failure: MediaException) {
                            if (failure is MediaException.Auth) {
                                throw failure
                            }
                        }
                    }
                }
            }
            if (fresh["Movie"]?.isEmpty() != true || fresh["Series"]?.isEmpty() != true) {
                return@coroutineScope fresh
            }
        }
        val all = library.homeItems("Library")
        fresh["Movie"] = all.filterNot { it.entry.folder }
        fresh["Series"] = all.filter { it.entry.folder }
        if (fresh["Resume"].isNullOrEmpty()) {
            fresh["Resume"] = all.filter { !it.entry.folder && it.progress > 0 }
        }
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

    /** 只关闭片架自己恢复的会话，临时连接由浏览器管理。 */
    override fun close() {
        job?.cancel()
        if (temporary == null) {
            connection?.close()
        }
        connection = null
        owner = null
    }
}

/** 多来源片架按日期交叉排列，电影和剧集只按外部作品编号合并，续播按账号和具体文件区分。 */
internal class HomeCatalog(
    private val scope: CoroutineScope,
    private val accounts: SavedServers,
    private val posters: PosterCache,
    private val cache: HomeCache,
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
        feeds = next
        existing.filterNot { it in next }.forEach(ServerFeed::close)
        for (feed in next) {
            if (refresh || feed !in existing) {
                feed.refresh(scope, refresh)
            }
        }
    }

    private val sections = listOf("Movie", "Series", "Resume").associateWith { type ->
        derivedStateOf {
            feeds.flatMap { it.sections[type].orEmpty() }.sortedByDescending { it.item.date }
                .distinctBy { if (type == "Resume") { it.key } else { it.item.work ?: it.key } }
        }
    }
    val searchable by derivedStateOf { sections.values.flatMap { it.value }.distinctBy(HomeTitle::key) }

    /** 只在片架变动时重新排序和按作品去重，输入关键词时复用同一份索引。 */
    fun section(type: String): List<HomeTitle> = sections[type]?.value.orEmpty()

    /** 失去网络或最后一个页面退出后释放各来源的会话。 */
    override fun close() {
        feeds.forEach(ServerFeed::close)
        feeds = emptyList()
    }
}
