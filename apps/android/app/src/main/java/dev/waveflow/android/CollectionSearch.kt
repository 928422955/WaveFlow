package dev.waveflow.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 保留来源和作品的对应关系；收藏、续播和未看分类同时支持已连接片库。 */
internal fun MediaSource.libraryTitles(group: LibraryGroup): List<HomeTitle> {
    if (group == LibraryGroup.DOWNLOADED) {
        return emptyList()
    }
    val candidates = when (group) {
        LibraryGroup.STARTED -> catalog.section("Resume")
        LibraryGroup.HISTORY -> (catalog.section("Resume") + catalog.allTitles.filter { it.entry.finished || it.entry.position > 0 })
            .distinctBy { it.key }.sortedByDescending { it.entry.updated }
        else -> catalog.allTitles
    }
    return candidates.filter { title ->
        when (group) {
            LibraryGroup.FAVORITES -> favoriteTitle(title.entry.key, title.feed.id)
            LibraryGroup.WATCHED -> collection.seen(title.key, title.entry.finished) && homeCopy(title) == null
            LibraryGroup.UNWATCHED -> !collection.seen(title.key, title.entry.finished || title.entry.position > 0) && homeCopy(title) == null
            else -> homeCopy(title) == null
        }
    }
}

/** 订阅本机副本、已看和收藏的变更；大库筛选、去重、排序不占用绘制线程。 */
@Composable
internal fun catalogRows(source: MediaSource, group: LibraryGroup, filters: Refinement? = null,
    order: CatalogSort = CatalogSort.ADDED): Pair<List<HomeTitle>, List<HomeTitle>>? {
    if (source.offline || group == LibraryGroup.DOWNLOADED || source.catalog.feeds.isEmpty() ||
        (group == LibraryGroup.FAVORITES && !source.hasSavedShows)) {
        return emptyList<HomeTitle>() to emptyList()
    }
    if (group == LibraryGroup.ALL && filters == Refinement() && order == CatalogSort.ADDED && !source.hasHomeCopies) {
        return source.catalog.allTitles to source.catalog.defaultPosters
    }
    val result by key(source, group, filters, order) {
        produceState<Pair<List<HomeTitle>, List<HomeTitle>>?>(null) {
            snapshotFlow {
                val rows = source.libraryTitles(group)
                if (filters == null) {
                    rows to rows
                } else {
                    val matches = rows.filter(filters::accepts).distinctBy(HomeTitle::workKey)
                    rows to if (order == CatalogSort.ADDED) { matches } else { matches.remoteOrder(order) }
                }
            }.flowOn(Dispatchers.Default).collect { value = it }
        }
    }
    return result
}

/** 默认顺序沿用入库索引；组合筛选和手动已看标记在后台计算，不阻塞切栏。 */
@Composable
internal fun localRows(
    source: MediaSource, videos: List<Video>, group: LibraryGroup, filters: Refinement, order: CatalogSort,
): Pair<List<Video>, List<Video>>? {
    if (videos.isEmpty() || (group == LibraryGroup.ALL && filters == Refinement() && order == CatalogSort.ADDED)) {
        return videos to videos
    }
    val result by key(group, filters, order) {
        produceState<Pair<List<Video>, List<Video>>?>(null, videos, source) {
            snapshotFlow {
                val rows = if (group == LibraryGroup.ALL) { videos } else { videos.filter { group.includes(it, source.collection) } }
                val matches = if (filters == Refinement()) { rows } else { rows.filter(filters::accepts) }
                rows to when {
                    group == LibraryGroup.HISTORY && order == CatalogSort.ADDED -> matches.sortedByDescending { it.played }
                    order == CatalogSort.ADDED -> matches
                    else -> matches.localOrder(order)
                }
            }.flowOn(Dispatchers.Default).collect { value = it }
        }
    }
    return result
}

/** 短暂的本机查询直接显示结果，耗时较长时才出现进度提示。 */
@Composable
internal fun LibraryLoading() {
    val waiting by produceState(false) {
        delay(240)
        value = true
    }
    if (waiting) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
        }
    }
}

/** 组合关键词只在本地索引内匹配，输入变化时撤销旧结果。 */
@Composable
internal fun CollectionSearch(
    source: MediaSource, videos: List<Video>, query: String, change: (String) -> Unit,
    show: (Video) -> Unit, quick: (Video) -> Unit, open: (HomeTitle) -> Unit,
) {
    val options = source.collection
    val term = query.trim()
    if (term.isEmpty() && options.terms.isNotEmpty()) {
        LazyColumn(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.recent_search), color = Muted)
                    TextButton(onClick = options::clearTerms) { Text(stringResource(R.string.clear)) }
                }
            }
            items(options.terms, key = { it }) { previous ->
                Text(previous, Modifier.fillMaxWidth().clickable { change(previous) }.padding(vertical = 14.dp),
                    color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }
    val remote = source.catalog.searchable
    val words = remember(term) { term.split(Regex("""\s+""")).filter { it.isNotBlank() } }
    val results by key(words) {
        produceState<Triple<List<Video>, Map<Boolean, List<HomeTitle>>, List<String>>?>(null, videos, remote) {
            if (words.isNotEmpty()) { delay(100) }
            value = withContext(Dispatchers.Default) {
                val local = videos.filter { video ->
                    ensureActive()
                    val text = video.title + " " + video.info.summary + " " + video.episode?.label.orEmpty()
                    matchesWords(text, words)
                }
                val people = linkedSetOf<String>()
                val online = remote.filter { title ->
                    ensureActive()
                    val entry = title.entry
                    val text = entry.name + " " + entry.detail + " " + entry.genres.joinToString(" ") + " " + title.item.library
                    val cast = if (words.isEmpty()) { emptyList() } else { title.item.people.filter { matchesWords(it, words) } }
                    people.addAll(cast)
                    cast.isNotEmpty() || matchesWords(text + " " + title.item.originalTitle + " " +
                        title.item.collection.orEmpty() + " " + title.item.people.joinToString(" "), words)
                }
                Triple(local, source.merged(online).groupBy { it.entry.folder }, people.take(12))
            }
        }
    }
    val current = results
    if (current == null) {
        LibraryLoading()
        return
    }
    val (local, online, people) = current
    key(words) {
        SearchResults(local, show, quick, online, open, people, change,
            !source.offline && (source.awaitingLibrary || source.catalog.feeds.any { it.indexing }))
    }
}
