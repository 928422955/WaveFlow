package dev.waveflow.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

internal data class DirectoryItem(
    val title: String,
    val number: Int?,
    val time: String = "",
    val downloaded: Boolean = false,
    val preview: EpisodePreview? = null,
)

/** 纯数字精确匹配集号或章号，其他关键词按名称和时间过滤，始终返回原列表下标。 */
internal fun directoryMatches(rows: List<DirectoryItem>, query: String): List<Int> {
    val term = query.trim().replace('：', ':')
    if (term.isEmpty()) {
        return rows.indices.toList()
    }
    val number = term.toIntOrNull()
    if (number != null) {
        return rows.indices.filter { rows[it].number == number }
    }
    val words = term.split(Regex("\\s+"))
    return rows.indices.filter { index ->
        val row = rows[index]
        words.all { word -> row.title.contains(word, ignoreCase = true) || row.time.contains(word) }
    }
}

internal const val DIRECTORY_SEARCH_THRESHOLD = 8

/** 长列表才显示检索入口；搜索使用单独的滚动位置，退出后恢复原目录。 */
@Composable
internal fun PlaybackDirectory(
    rows: List<DirectoryItem>,
    active: Int,
    chapters: Boolean,
    tabs: @Composable (Modifier) -> Unit,
    choose: (Int) -> Unit,
) {
    val browsing = rememberLazyListState(active.coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf<String?>(null) }
    val term = query
    val longList = rows.size >= DIRECTORY_SEARCH_THRESHOLD
    val indices = remember(rows, term) { directoryMatches(rows, term.orEmpty()) }
    val state = if (term == null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            tabs(Modifier.weight(1f))
            val direction by remember(browsing, active) {
                derivedStateOf {
                    val visible = browsing.layoutInfo.visibleItemsInfo
                    when {
                        active < 0 || visible.isEmpty() -> null
                        active < visible.first().index -> R.drawable.ic_up
                        active > visible.last().index -> R.drawable.ic_down
                        else -> null
                    }
                }
            }
            direction?.let { icon ->
                LocalIconButton(icon, R.string.locate_playing, tint = Orange, background = false) {
                    scope.launch { browsing.animateScrollToItem(active) }
                }
            }
            if (longList) {
                LocalIconButton(R.drawable.ic_search, R.string.search, background = false) {
                    query = ""
                }
            }
        }
        browsing
    } else {
        BackHandler { query = null }
        DirectorySearch(term, chapters, { query = it }, { query = null })
        val filtered = rememberLazyListState()
        LaunchedEffect(term) { filtered.scrollToItem(0) }
        filtered
    }
    HorizontalDivider(color = Color.White.copy(alpha = 0.11f))
    LazyColumn(
        Modifier.fillMaxWidth().testTag("playback-directory"), state = state,
        contentPadding = PaddingValues(top = 5.dp, bottom = 16.dp),
    ) {
        if (indices.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.directory_empty), color = Muted)
                }
            }
        }
        items(indices, key = { it }) { index ->
            val row = rows[index]
            val current = active == index
            val color = if (current) { Orange } else { Color.White }
            val number = row.number?.takeUnless { chapters }
            val title = remember(row.title, number) {
                val prefix = row.title.substringBefore(' ')
                if (number != null && prefix.startsWith("#") && prefix.drop(1).toIntOrNull() == number) {
                    row.title.substringAfter(' ').trimStart().ifBlank { row.title }
                } else {
                    row.title
                }
            }
            val shape = RoundedCornerShape(8.dp)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
                    .background(if (current) { Orange.copy(alpha = 0.12f) } else { Color.Transparent })
                    .border(
                        1.dp,
                        if (current) { Orange.copy(alpha = 0.24f) } else { Color.Transparent },
                        shape,
                    )
                    .semantics { selected = current }.clickable { choose(index) }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (number != null) {
                    Text(number.toString().padStart(2, '0'), Modifier.width(32.dp), if (current) { Orange } else { Muted },
                        fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
                val preview = row.preview
                if (preview != null) { EpisodeThumb(preview) }
                Column(Modifier.weight(1f)) {
                    Text(title, color = color, fontSize = 13.sp, lineHeight = 18.sp,
                        fontWeight = if (current) { FontWeight.SemiBold } else { FontWeight.Normal },
                        maxLines = if (preview == null) { 2 } else { 1 }, overflow = TextOverflow.Ellipsis)
                    if (preview != null && preview.overview.isNotBlank()) {
                        Text(preview.overview, color = Muted, fontSize = 11.sp,
                            lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (current && !chapters) {
                    Icon(painterResource(R.drawable.ic_play), null, Modifier.size(14.dp), Orange)
                }
                if (row.time.isNotEmpty()) {
                    Text(row.time, color = if (current) { Orange } else { Muted }, fontSize = 11.sp)
                }
                if (row.downloaded) {
                    DownloadMark(Modifier)
                }
            }
        }
    }
}

/** 原位替换目录标签栏，键盘确认只收起键盘，不自动播放第一个结果。 */
@Composable
private fun DirectorySearch(query: String, chapters: Boolean, change: (String) -> Unit, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    val hint = stringResource(if (chapters) { R.string.find_chapter } else { R.string.find_episode })
    LaunchedEffect(requester) { requester.requestFocus() }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LocalIconButton(R.drawable.ic_back, R.string.back, background = false, click = back)
        val shape = RoundedCornerShape(8.dp)
        BasicTextField(
            value = query, onValueChange = { if (it.length <= 100) { change(it) } },
            singleLine = true, cursorBrush = SolidColor(Orange),
            textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            modifier = Modifier.weight(1f).focusRequester(requester).semantics { contentDescription = hint }
                .heightIn(min = 48.dp).clip(shape)
                .background(PanelQuiet)
                .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
                .padding(horizontal = 14.dp, vertical = 13.dp),
            decorationBox = { field ->
                Box {
                    if (query.isEmpty()) {
                        Text(hint, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    field()
                }
            },
        )
        if (query.isNotEmpty()) {
            LocalIconButton(R.drawable.ic_close, R.string.clear, tint = Muted, background = false) {
                change("")
                requester.requestFocus()
            }
        }
    }
}
