package dev.waveflow.android

import android.database.SQLException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SearchHits(val local: List<Video>, val online: List<HomeTitle>, val people: List<String>)

internal class SearchSnapshot(val videos: List<Video>, val titles: List<HomeTitle>, val expired: Set<String>)

private val Video.searchText get() = "$title ${info.summary} ${episode?.label.orEmpty()}"

private fun List<Video>.sameDocuments(other: List<Video>?): Boolean =
    other != null && size == other.size && indices.all { index ->
        val current = this[index]
        val previous = other[index]
        current === previous || (current.uri == previous.uri && current.title == previous.title &&
            current.info.summary == previous.info.summary && current.episode?.label == previous.episode?.label)
    }

/** 只有当前片库快照中的行号可以映射到界面，旧账号和断网时的服务器索引均不可见。 */
internal class LibrarySearch(path: String) : Closeable {
    private val saved = SearchIndex(path)
    private var temporary: SearchIndex? = null
    private val lock = Mutex()
    private var localRanks = emptyMap<Long, Int>()
    private var savedRanks = emptyMap<Long, Int>()
    private var temporaryRanks = emptyMap<Long, Int>()
    private var localSnapshot: List<Video>? = null
    private var onlineSnapshot: List<HomeTitle>? = null
    private var excluded = emptySet<String>()
    private var revision by mutableIntStateOf(0)
    var snapshot by mutableStateOf<SearchSnapshot?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    /** 随片库快照预建索引。输入变化只重跑 MATCH，不取消建库任务。 */
    fun observe(scope: CoroutineScope, source: MediaSource) {
        scope.launch {
            snapshotFlow {
                val expired = source.catalog.feeds.filter { it.expired }.map { it.id }.toSet()
                val input = if (source.restoring) { null } else { SearchSnapshot(source.videos, source.catalog.searchable, expired) }
                revision to input
            }.collectLatest { (_, input) ->
                snapshot = null
                failed = false
                if (input == null) { return@collectLatest }
                try {
                    for (account in input.expired) {
                        remove(account)
                    }
                    prepare(input.videos, input.titles, input.expired)
                    snapshot = input
                } catch (_: SQLException) {
                    failed = true
                }
            }
        }
    }

    /** 仅用户主动重试才重新建立失败的索引。 */
    fun retry() {
        revision++
    }

    override fun close() {
        temporary?.close()
        saved.close()
    }

    /** 本机和已保存来源共用磁盘数据库，临时登录结束立即关闭独立内存库。 */
    internal suspend fun prepare(videos: List<Video>, titles: List<HomeTitle>, expired: Set<String> = emptySet()) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (localSnapshot !== videos) {
                if (!videos.sameDocuments(localSnapshot)) {
                    localSnapshot = null
                    localRanks = saved.sync("device", videos.map { SearchDocument(it.uri.toString(), it.searchText) })
                }
                localSnapshot = videos
            }
            if (onlineSnapshot === titles && excluded == expired) { return@withLock }
            onlineSnapshot = null
            val persisted = HashMap<Long, Int>()
            val transient = HashMap<Long, Int>()
            val job = currentCoroutineContext()
            for ((feed, rows) in titles.withIndex().groupBy { it.value.feed }) {
                job.ensureActive()
                if (feed.id in expired) { continue }
                val isTemporary = feed.server == null
                val database = if (isTemporary) {
                    temporary ?: SearchIndex().also { temporary = it }
                } else { saved }
                val documents = rows.map { (_, title) ->
                    SearchDocument(title.entry.key, title.searchText, title.item.people)
                }
                val ranks = if (isTemporary) { transient } else { persisted }
                for ((id, rank) in database.sync("remote:${feed.id}", documents, isTemporary || feed.index.isNotEmpty())) {
                    ranks[id] = rows[rank].index
                }
            }
            if (transient.isEmpty()) {
                temporary?.close()
                temporary = null
            }
            savedRanks = persisted
            temporaryRanks = transient
            excluded = expired.toSet()
            onlineSnapshot = titles
        }
    }

    /** 移除来源或凭据失效时同步清掉索引，不影响该来源已下载的本机副本。 */
    suspend fun remove(account: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (onlineSnapshot?.any { it.feed.id == account } == true) {
                onlineSnapshot = null
            }
            saved.remove("remote:$account")
        }
    }

    /** 只解引用命中的条目，沿用片库排序和演员建议上限。 */
    suspend fun find(videos: List<Video>, titles: List<HomeTitle>, words: List<String>): SearchHits? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (localSnapshot !== videos || onlineSnapshot !== titles) { return@withLock null }
                val local = ArrayList<Int>()
                val online = ArrayList<Int>()
                if (localRanks.isNotEmpty() || savedRanks.isNotEmpty()) {
                    for (id in saved.hits(words, localOnly = savedRanks.isEmpty())) {
                        localRanks[id]?.let(local::add)
                        savedRanks[id]?.let(online::add)
                    }
                }
                temporary?.hits(words)?.mapNotNullTo(online) { temporaryRanks[it] }
                val matches = local.sorted().map { videos[it] }
                val people = linkedSetOf<String>()
                val results = online.sorted().map { rank ->
                    ensureActive()
                    val title = titles[rank]
                    for (actor in title.item.people) {
                        if (people.size >= 12) { break }
                        if (matchesWords(actor, words)) { people.add(actor) }
                    }
                    title
                }
                SearchHits(matches, results, people.toList())
            }
        }
}
