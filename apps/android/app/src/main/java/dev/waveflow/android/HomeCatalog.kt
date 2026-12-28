package dev.waveflow.android

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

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
) : Closeable {
    var connection: MediaLibrary? = null
        private set
    private var job: Job? = null
    var sections by mutableStateOf(emptyMap<String, List<HomeTitle>>())
        private set
    var loading by mutableStateOf(true)
        private set
    var expired by mutableStateOf(false)
        private set

    /** 分别返回片架，慢服务器和不支持续播的服务不会阻塞其他影片展示。 */
    fun refresh(scope: CoroutineScope) {
        if (job?.isActive == true) {
            return
        }
        loading = true
        expired = false
        job = scope.launch {
            try {
                val library = connection ?: temporary ?: accounts.restore(requireNotNull(server))
                connection = library
                val direct = type == Provider.FN
                if (!direct) {
                    coroutineScope {
                        for (section in listOf("Movie", "Series", "Resume")) {
                            launch {
                                try {
                                    val items = library.homeItems(section)
                                    ensureActive()
                                    sections = sections + (section to items.map { HomeTitle(this@ServerFeed, it) })
                                } catch (failure: MediaException) {
                                    if (failure is MediaException.Auth) {
                                        expired = true
                                    }
                                }
                            }
                        }
                    }
                }
                if (direct || (sections["Movie"].isNullOrEmpty() && sections["Series"].isNullOrEmpty() && !expired)) {
                    val all = library.homeItems("Library").map { HomeTitle(this@ServerFeed, it) }
                    ensureActive()
                    sections = mapOf(
                        "Movie" to all.filterNot { it.entry.folder },
                        "Series" to all.filter { it.entry.folder },
                        "Resume" to sections["Resume"].orEmpty().ifEmpty { all.filter { !it.entry.folder && it.item.progress > 0 } },
                    )
                }
            } catch (_: IOException) {
                expired = true
            } catch (failure: MediaException) {
                expired = failure is MediaException.Auth
            } finally {
                loading = false
            }
        }
    }

    /** 封面不依赖当前浏览的账号，切换来源时仍使用原片的认证信息。 */
    suspend fun poster(entry: LibraryEntry, wide: Boolean): Bitmap? {
        val library = connection ?: return null
        val owner = library.downloadScope()
        if (wide && entry.backdropTag.isNotBlank()) {
            posters.get(library, owner, entry.key, entry.backdropTag, wide = true)?.let { return it }
        }
        return posters.get(library, owner, entry.key, entry.coverTag)
    }

    /** 只关闭片架自己恢复的会话，临时连接由浏览器管理。 */
    override fun close() {
        job?.cancel()
        if (temporary == null) {
            connection?.close()
        }
        connection = null
    }
}

/** 多来源片架按日期交叉排列，电影和剧集只按外部作品编号合并，续播按账号和具体文件区分。 */
internal class HomeCatalog(
    private val scope: CoroutineScope,
    private val accounts: SavedServers,
    private val posters: PosterCache,
) : Closeable {
    var feeds by mutableStateOf(emptyList<ServerFeed>())
        private set

    /** 已保存的账号可独立恢复；本次登录但未保存的账号也要立刻出现在首页。 */
    fun update(servers: List<SavedServer>, session: MediaLibrary?, type: Provider?, refresh: Boolean = false) {
        val existing = feeds
        val next = servers.map { server ->
            existing.firstOrNull { it.server == server } ?: ServerFeed(server.id, server, null, server.type, accounts, posters)
        }.toMutableList()
        if (session != null && type?.mediaServer == true) {
            val id = accounts.identity(session)
            if (next.none { it.id == id }) {
                next.add(existing.firstOrNull { it.temporary === session } ?: ServerFeed(id, null, session, type, accounts, posters))
            }
        }
        feeds = next
        existing.filterNot { it in next }.forEach(ServerFeed::close)
        for (feed in next) {
            if (refresh || feed !in existing) {
                feed.refresh(scope)
            }
        }
    }

    /** 不使用标题去重，避免同名电影或不同年份的重拍作品被覆盖。 */
    fun section(type: String): List<HomeTitle> =
        feeds.flatMap { it.sections[type].orEmpty() }.sortedByDescending { it.item.date }
            .distinctBy { if (type == "Resume") { it.key } else { it.item.work ?: it.key } }

    /** 失去网络或最后一个页面退出后释放各来源的会话。 */
    override fun close() {
        feeds.forEach(ServerFeed::close)
        feeds = emptyList()
    }
}
