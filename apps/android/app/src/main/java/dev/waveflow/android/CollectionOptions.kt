package dev.waveflow.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray

internal enum class Shelf(val label: Int) {
    RESUME(R.string.resume), MOVIES(R.string.home_movies), SHOWS(R.string.home_shows),
    RECENT(R.string.recent), FAVORITES(R.string.favorites),
    HISTORY(R.string.history_row), UNFINISHED(R.string.show_progress), SETS(R.string.movie_sets)
}

private val yearPattern = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")

/** 从媒体年份或文件名提取整年，不把清晰度、集数当年份。 */
internal fun mediaYear(text: String): String? = yearPattern.find(text)?.value

internal data class Refinement(
    val kind: String = "", val year: String = "", val genre: String = "", val source: String = "",
) {
    /** 本地优先使用入库信息，来源筛选与远端账号隔离。 */
    fun accepts(video: Video): Boolean =
        (source.isEmpty() || source == "local") &&
            (kind.isEmpty() || (kind == "series") == (video.episode != null)) &&
            (year.isEmpty() || mediaYear(video.info.summary + " " + video.title) == year) &&
            (genre.isEmpty() || genre in video.info.summary.split("  ·  "))

    /** 在线条目先按来源过滤，再合并同作品，不丢失第二个账号的版本。 */
    fun accepts(title: HomeTitle): Boolean =
        (source.isEmpty() || source == title.feed.id) &&
            (kind.isEmpty() || (kind == "series") == title.entry.folder) &&
            (year.isEmpty() || mediaYear(title.entry.detail) == year) &&
            (genre.isEmpty() || genre in title.entry.genres)
}

internal class CollectionOptions(context: Context) {
    private val store = context.getSharedPreferences("collection_options", Context.MODE_PRIVATE)
    var sort by mutableStateOf(CatalogSort.entries.find { it.name == store.getString("sort", null) } ?: CatalogSort.ADDED)
        private set
    var columns by mutableIntStateOf(store.getInt("columns", 3).coerceIn(2, 6))
        private set
    private var marked by mutableStateOf(store.getStringSet("seen", null).orEmpty())
    private var unseen by mutableStateOf(store.getStringSet("unseen", null).orEmpty())

    /** 只改变本机观看分类，不改服务器记录和原始断点。 */
    fun mark(key: String, seen: Boolean) {
        val id = downloadId("local", key, "watched")
        marked = if (seen) { marked + id } else { marked - id }
        unseen = if (seen) { unseen - id } else { unseen + id }
        store.edit { putStringSet("seen", marked); putStringSet("unseen", unseen) }
    }

    /** 手动标记优先于原始状态。 */
    fun seen(key: String, fallback: Boolean): Boolean {
        if (marked.isEmpty() && unseen.isEmpty()) {
            return fallback
        }
        val id = downloadId("local", key, "watched")
        return id in marked || (id !in unseen && fallback)
    }

    /** 记忆海报墙密度，限制最小可点面积。 */
    fun resize(delta: Int) {
        columns = (columns + delta).coerceIn(2, 6)
        store.edit { putInt("columns", columns) }
    }

    /** 切换排序时保存用户明确选择的规则。 */
    fun sortBy(mode: CatalogSort) {
        sort = mode
        store.edit { putString("sort", mode.name) }
    }

    private val saved = store.getString("order", "").orEmpty().split(',')
    var order by mutableStateOf((saved.mapNotNull { name -> Shelf.entries.find { it.name == name } } + Shelf.entries).distinct())
        private set
    var hidden by mutableStateOf(store.getStringSet("hidden", null).orEmpty())
        private set
    private var removed by mutableStateOf(store.getString("dismissed-order", null).orEmpty().split(',').filter(String::isNotBlank).toSet())
    var terms by mutableStateOf(runCatching {
        val values = JSONArray(store.getString("terms", "[]"))
        List(minOf(8, values.length())) { values.getString(it) }
    }.getOrDefault(emptyList()))
        private set
    var filters by mutableStateOf(Refinement(
        store.getString("kind", null).orEmpty(), store.getString("year", null).orEmpty(),
        store.getString("genre", null).orEmpty(), store.getString("source", null).orEmpty(),
    ))
        private set

    /** 离线时暂时忽略特定服务器的筛选，联网后恢复原条件。 */
    fun activeFilters(offline: Boolean): Refinement {
        if (offline && filters.source.isNotEmpty() && filters.source != "local") {
            return Refinement()
        }
        return filters
    }

    /** 重排只改变栏目顺序，不丢弃隐藏项。 */
    fun move(shelf: Shelf, delta: Int) {
        val target = order.indexOf(shelf) + delta
        if (target !in order.indices) {
            return
        }
        order = order.toMutableList().apply { remove(shelf); add(target, shelf) }
        store.edit { putString("order", order.joinToString(",") { it.name }) }
    }

    /** 至少保留一个可见栏目。 */
    fun toggle(shelf: Shelf) {
        val next = if (shelf.name in hidden) { hidden - shelf.name } else { hidden + shelf.name }
        if (next.size < order.size) {
            hidden = next
            store.edit { putStringSet("hidden", hidden) }
        }
    }

    /** 使用账号条目标识和进度版本，重新观看后自动回到续播栏。 */
    fun visible(key: String, stamp: String): Boolean = removed.isEmpty() || downloadId("resume", key, stamp) !in removed

    /** 只隐藏该次观看，不清除断点和服务器记录。 */
    fun dismiss(key: String, stamp: String) {
        removed = removed.toList().takeLast(199).toSet() + downloadId("resume", key, stamp)
        store.edit { putString("dismissed-order", removed.joinToString(",")) }
    }

    /** 只记录用户明确提交或点开结果的关键词。 */
    fun search(text: String) {
        val term = text.trim().take(96)
        if (term.isEmpty()) {
            return
        }
        terms = (listOf(term) + terms.filterNot { it.equals(term, ignoreCase = true) }).take(8)
        store.edit { putString("terms", JSONArray(terms).toString()) }
    }

    /** 清空本机最近搜索，不改变筛选。 */
    fun clearTerms() {
        terms = emptyList()
        store.edit { remove("terms") }
    }

    /** 以媒体标识而非下标恢复锚点，片架重排后仍能找到同一海报。 */
    fun scrollAnchor(group: LibraryGroup): String? = store.getString("scroll:${group.name}", null)

    /** 每类保留一个锚点，移除文件后找不到时回到顶部。 */
    fun saveAnchor(group: LibraryGroup, item: String?) {
        store.edit { putString("scroll:${group.name}", item) }
    }

    /** 保存已应用的组合，取消底部面板不修改上一次筛选。 */
    fun apply(filters: Refinement) {
        this.filters = filters
        store.edit {
            for (group in LibraryGroup.entries) {
                remove("scroll:${group.name}")
            }
            putString("kind", filters.kind)
            putString("year", filters.year)
            putString("genre", filters.genre)
            putString("source", filters.source)
        }
    }
}

/** 按原手指跟踪到抬起，计入松手那一帧的位移；手势取消时不提交顺序。 */
private suspend fun AwaitPointerEventScope.dragShelf(
    pointer: PointerId, step: Int, index: Int, last: Int, preview: (Float) -> Unit,
): Int {
    var distance = 0f
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == pointer } ?: return 0
        if (change.isConsumed) {
            return 0
        }
        distance += change.positionChange().y
        change.consume()
        val offset = distance.coerceIn(-index * step.toFloat(), (last - index) * step.toFloat())
        preview(offset)
        if (!change.pressed) {
            return (offset / step).roundToInt()
        }
    }
}

/** 手柄按下即拖，移动期间只预览顺序，松手才保存，取消时恢复原位。 */
@Composable
internal fun ShelfSettings(options: CollectionOptions, dismiss: () -> Unit) {
    WaveModalSheet(stringResource(R.string.shelves), dismiss) {
        val order = options.order
        val up = stringResource(R.string.shelf_up)
        val down = stringResource(R.string.shelf_down)
        val haptic = LocalHapticFeedback.current
        val scroll = rememberScrollState()
        val height = with(LocalDensity.current) { maxOf(54.dp, 38.sp.toDp() + 8.dp) }
        val step = with(LocalDensity.current) { height.roundToPx() }
        var held by remember { mutableStateOf<Shelf?>(null) }
        var travel by remember { mutableFloatStateOf(0f) }
        val start = order.indexOf(held)
        val target by remember(start, step) {
            derivedStateOf { start + (travel / step).roundToInt() }
        }
        Column(Modifier.padding(bottom = 12.dp).verticalScroll(scroll)) {
            for ((index, shelf) in order.withIndex()) {
                key(shelf) {
                    val active = held == shelf
                    val slot = when {
                        index > start && index <= target -> index - 1
                        index < start && index >= target -> index + 1
                        else -> index
                    }
                    val top by animateFloatAsState(
                        targetValue = if (active) { index * step + travel } else { (slot * step).toFloat() },
                        animationSpec = if (active) { snap() } else { tween(160) },
                        label = "shelf-position",
                    )
                    val visible = shelf.name !in options.hidden
                    val editable = !visible || options.hidden.size < order.lastIndex
                    val name = stringResource(shelf.label)
                    Box(Modifier.fillMaxWidth().height(height).zIndex(if (active) { 1f } else { 0f })
                        .offset { IntOffset(0, top.roundToInt() - index * step) }) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 10.dp)
                                .background(if (active) { PanelLine } else { Color.Transparent }, WaveStyle.group)
                                .padding(start = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(name, Modifier.weight(1f), color = if (visible) { Color(0xFFE0E0E5) } else { Muted },
                                fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Box(
                                Modifier.size(56.dp, 48.dp).clip(CircleShape).testTag("shelf-${shelf.name}")
                                    .semantics {
                                        contentDescription = name
                                        customActions = buildList {
                                            if (index > 0) { add(CustomAccessibilityAction(up) { options.move(shelf, -1); true }) }
                                            if (index < order.lastIndex) { add(CustomAccessibilityAction(down) { options.move(shelf, 1); true }) }
                                        }
                                    }
                                    .toggleable(visible, enabled = editable, role = Role.Switch) { options.toggle(shelf) }
                                    .alpha(if (editable) { 1f } else { 0.5f }),
                                contentAlignment = Alignment.Center,
                            ) {
                                SettingSwitchIndicator(visible)
                            }
                            Icon(
                                painterResource(R.drawable.ic_drag_handle), null,
                                Modifier.size(48.dp).testTag("shelf-drag-${shelf.name}")
                                    .pointerInput(shelf, order, step) {
                                        awaitEachGesture {
                                            val press = awaitFirstDown()
                                            if (held != null) {
                                                return@awaitEachGesture
                                            }
                                            press.consume()
                                            held = shelf
                                            try {
                                                val delta = dragShelf(press.id, step, index, order.lastIndex) { offset ->
                                                    if ((travel / step).roundToInt() != (offset / step).roundToInt()) {
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    }
                                                    travel = offset
                                                }
                                                if (delta != 0) {
                                                    options.move(shelf, delta)
                                                }
                                            } finally {
                                                held = null
                                                travel = 0f
                                            }
                                        }
                                    }.padding(13.dp),
                                tint = if (active) { Orange } else { Muted },
                            )
                        }
                        if (slot != order.lastIndex && !active) {
                            HorizontalDivider(Modifier.align(Alignment.BottomCenter).padding(horizontal = 20.dp),
                                thickness = 0.5.dp, color = Color.White.copy(alpha = 0.08f))
                        }
                    }
                }
            }
        }
    }
}

/** 每一行只允许选一个值，各行可以叠加。 */
@Composable
private fun FilterStrip(
    label: Int, options: List<Pair<String, String>>, selected: String, tag: String, select: (String) -> Unit,
) {
    if (options.isEmpty()) {
        return
    }
    Text(stringResource(label), Modifier.padding(horizontal = 20.dp, vertical = 10.dp), color = Muted, fontSize = 13.sp)
    val choices = listOf("" to stringResource(R.string.start_filter)) + options
    LazyRow(Modifier.testTag(tag), horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp)) {
        items(choices, key = { it.first }) { (value, name) ->
            val active = selected == value
            Text(name, Modifier.clip(CircleShape)
                .background(if (active) { Orange.copy(alpha = 0.11f) } else { Color.White.copy(alpha = 0.05f) })
                .border(1.dp, if (active) { Orange.copy(alpha = 0.28f) } else { Color.Transparent }, CircleShape)
                .clickable { select(value) }.padding(horizontal = 16.dp, vertical = 11.dp),
                color = if (active) { Orange } else { Color.White }, maxLines = 1, fontSize = 13.sp)
        }
    }
}

/** 只展示实际存在的类型、年份和来源；重置能清掉已经下线的来源条件。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterSheet(source: MediaSource, local: List<Video>, remote: List<HomeTitle>, dismiss: () -> Unit) {
    var draft by remember(source.offline) { mutableStateOf(source.collection.activeFilters(source.offline)) }
    val facets by produceState<Pair<List<Pair<String, String>>, List<Pair<String, String>>>?>(null, local, remote) {
        value = withContext(Dispatchers.Default) {
            val years = sortedSetOf<String>(reverseOrder())
            val genres = sortedSetOf<String>()
            for (title in remote) {
                ensureActive()
                mediaYear(title.entry.detail)?.let(years::add)
                genres.addAll(title.entry.genres)
            }
            for (video in local) {
                mediaYear(video.info.summary + " " + video.title)?.let(years::add)
                genres.addAll(video.info.summary.split("  ·  ").drop(1).filterNot { it.startsWith("★") || it.isBlank() })
            }
            years.map { it to it } to genres.map { it to it }
        }
    }
    val years = facets?.first.orEmpty()
    val genres = facets?.second.orEmpty()
    val localName = stringResource(R.string.local_only)
    val servers = if (source.offline) { emptyList() } else { source.catalog.feeds }
    val feeds = servers.map { feed ->
        feed.id to (feed.server?.let { it.label + " · " + it.username } ?: stringResource(R.string.sources))
    }
    val sources = if (local.isEmpty()) { feeds } else { listOf("local" to localName) + feeds }
    val count by key(draft) {
        val selection = draft
        produceState<Int?>(null, local, remote) {
            value = null
            value = withContext(Dispatchers.Default) {
                val unique = hashSetOf<String>()
                for (title in remote) {
                    ensureActive()
                    if (selection.accepts(title)) { unique.add(title.workKey) }
                }
                local.count(selection::accepts) + unique.size
            }
        }
    }
    WaveModalSheet(stringResource(R.string.refine), dismiss) {
        LazyColumn(Modifier.weight(1f, fill = false)) {
            item {
                FilterStrip(R.string.kind, listOf("movie" to stringResource(R.string.kind_movie),
                    "series" to stringResource(R.string.kind_show)), draft.kind, "filter-kind") { draft = draft.copy(kind = it) }
                FilterStrip(R.string.year_filter, years, draft.year, "filter-year") { draft = draft.copy(year = it) }
                FilterStrip(R.string.genre_filter, genres, draft.genre, "filter-genre") { draft = draft.copy(genre = it) }
                if (sources.size > 1 || draft.source.isNotEmpty()) {
                    FilterStrip(R.string.source_filter, sources, draft.source, "filter-source") { draft = draft.copy(source = it) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton(onClick = { draft = Refinement() }) { Text(stringResource(R.string.caption_reset)) }
            Button(onClick = { source.collection.apply(draft); dismiss() }, modifier = Modifier.weight(1f).testTag("apply-filters")) {
                val matches = count
                val label = if (matches == null) { stringResource(R.string.apply_filter) } else { stringResource(R.string.view_matches, matches) }
                Text(label, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
