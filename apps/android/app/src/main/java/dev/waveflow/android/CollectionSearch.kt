package dev.waveflow.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import kotlinx.coroutines.withContext

/** 保留来源和作品的对应关系；收藏、续播和未看分类同时支持已连接片库。 */
internal fun MediaSource.libraryTitles(group: LibraryGroup): List<HomeTitle> {
    if (group == LibraryGroup.DOWNLOADED) {
        return emptyList()
    }
    return catalog.feeds.flatMap { feed ->
        if (group == LibraryGroup.STARTED) {
            feed.sections["Resume"].orEmpty()
        } else {
            feed.sections["Movie"].orEmpty() + feed.sections["Series"].orEmpty()
        }
    }.filter { title ->
        when (group) {
            LibraryGroup.FAVORITES -> favoriteTitle(title.entry.key, title.feed.id)
            LibraryGroup.UNWATCHED -> !title.entry.finished && title.entry.position == 0 && homeCopy(title) == null
            else -> homeCopy(title) == null
        }
    }.sortedByDescending { it.item.date }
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
    val results by produceState<Pair<List<Video>, List<HomeTitle>>?>(null, videos, remote, words) {
        value = withContext(Dispatchers.Default) {
            val local = videos.filter { video ->
                val text = video.title + " " + video.info.summary + " " + video.episode?.label.orEmpty()
                words.all { text.contains(it, ignoreCase = true) }
            }
            val online = remote.filter { title ->
                val entry = title.entry
                val text = entry.name + " " + entry.detail + " " + entry.genres.joinToString(" ") + " " + title.item.library
                words.all { text.contains(it, ignoreCase = true) }
            }
            local to online
        }
    }
    results?.let { (local, online) ->
        key(words) { SearchResults(local, show, quick, online, open) }
    }
}
