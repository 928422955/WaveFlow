package dev.waveflow.android

import android.icu.text.Transliterator
import android.util.LruCache
import java.text.Normalizer
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val readings = LruCache<String, String>(8192)
private val latin = ThreadLocal.withInitial { Transliterator.getInstance("Han-Latin; Latin-ASCII; Lower") }

private val separator = Regex("[^a-z0-9]+")
private val chinese = Regex("[\u3400-\u9fff]+")
private val alternateReading = Regex("[地重行长長乐樂]")
private val queryBoundary = Regex(
    """[\s\p{Z}.,、·:;/_\-()\[\]《》]+|(?<=[一-鿿])(?=[a-zA-Z0-9])|(?<=[a-zA-Z0-9])(?=[一-鿿])""",
)

/** 全半角统一后按片名分隔符和中英文交界拆词，不把纯中文拆成单字。 */
internal fun searchWords(query: String): List<String> {
    val normalized = Normalizer.normalize(query.trim(), Normalizer.Form.NFKC)
    if (normalized.isEmpty()) {
        return emptyList()
    }
    return normalized.split(queryBoundary).filter(String::isNotBlank).distinctBy { it.lowercase() }
        .ifEmpty { listOf(normalized) }
}

/** 仅转写连续中文，保留词组读音。同一片名的不同集号、年份、演员和类型可复用读音。 */
private fun transliterate(text: String): String = chinese.replace(text) { match ->
    val phrase = match.value
    val value = readings.get(phrase) ?: requireNotNull(latin.get()).transliterate(phrase).also {
        if (phrase.length <= 64) { readings.put(phrase, it) }
    }
    " $value "
}.lowercase()

/** 保留系统读音，同时补充常见另一种读法；不枚举多音字的所有组合。 */
private fun aliasesFor(text: String): String {
    val variants = mutableListOf(transliterate(text))
    if (alternateReading.containsMatchIn(text)) {
        variants.add(transliterate(alternateReading.replace(text) { match ->
            when (match.value) {
                "地" -> " di "
                "重" -> " chong "
                "行" -> " hang "
                "长", "長" -> " zhang "
                else -> " yue "
            }
        }))
    }
    return variants.joinToString(" ") { reading ->
        val parts = reading.split(separator).filter(String::isNotEmpty)
        parts.joinToString("") + " " + parts.joinToString("") { it.take(1) }
    }
}

/** 建索引和演员匹配共用读音，纯外文条目不调用 ICU。 */
internal fun searchReadings(text: String): String {
    if (text.none { it.code in 0x3400..0x9fff }) { return "" }
    return aliasesFor(text)
}

/** 对已命中的影片提取符合全部关键词的演员，不再逐片计算拼音。 */
internal fun matchesWords(text: String, words: List<String>): Boolean {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
    val readings by lazy(LazyThreadSafetyMode.NONE) { searchReadings(normalized) }
    return words.all { word ->
        normalized.contains(word, ignoreCase = true) ||
            (word.all { it.isLetterOrDigit() && it.code <= 127 } && readings.contains(word, ignoreCase = true))
    }
}

internal enum class CatalogSort(val label: Int) {
    ADDED(R.string.sort_new), TITLE(R.string.sort), RATING(R.string.by_rating),
    RELEASE(R.string.by_release), LENGTH(R.string.by_length)
}

/** 年份提取、标签解析和大小写转换只做一次；相同排序键沿用入库顺序。 */
private inline fun <Item, Value : Comparable<Value>> List<Item>.byField(
    descending: Boolean, field: (Item) -> Value?,
): List<Item> {
    val rows = mapTo(ArrayList(size)) { it to field(it) }
    if (descending) {
        rows.sortByDescending { it.second }
    } else {
        rows.sortBy { it.second }
    }
    return rows.map { it.first }
}

/** 按可用字段排序，缺少评分和时长的影片置后。 */
internal fun List<Video>.localOrder(mode: CatalogSort): List<Video> = when (mode) {
    CatalogSort.ADDED -> sortedByDescending { it.added }
    CatalogSort.TITLE -> byField(descending = false) { it.title.lowercase() }
    CatalogSort.RATING -> byField(descending = true) { it.info.summary.substringAfter("★ ", "").substringBefore(" ").toDoubleOrNull() }
    CatalogSort.RELEASE -> byField(descending = true) { mediaYear(it.info.summary + " " + it.title) }
    CatalogSort.LENGTH -> sortedByDescending { it.duration }
}

/** 同一作品仅保留一个入口，优先本机有副本的来源。 */
internal fun MediaSource.merged(titles: List<HomeTitle>): List<HomeTitle> {
    val chosen = linkedMapOf<String, HomeTitle>()
    for (title in titles) {
        val key = title.workKey
        val previous = chosen[key]
        if (previous == null || (homeCopy(previous) == null && homeCopy(title) != null)) {
            chosen[key] = title
        }
    }
    return chosen.values.toList()
}

/** 已合并的服务器候选只按作品展示字段排序。 */
internal fun List<HomeTitle>.remoteOrder(mode: CatalogSort): List<HomeTitle> = when (mode) {
    CatalogSort.ADDED -> sortedByDescending { it.item.date }
    CatalogSort.TITLE -> byField(descending = false) { it.entry.name.lowercase() }
    CatalogSort.RATING -> sortedByDescending { it.entry.rating }
    CatalogSort.RELEASE -> byField(descending = true) { mediaYear(it.entry.detail) }
    CatalogSort.LENGTH -> sortedByDescending { it.entry.minutes }
}

/** 排序菜单不改变当前分类或筛选条件。 */
@Composable
internal fun OrderMenu(options: CollectionOptions, group: LibraryGroup) {
    var expanded by remember { mutableStateOf(false) }
    val history = group == LibraryGroup.HISTORY
    val active = options.sort
    val title = if (history && active == CatalogSort.ADDED) { R.string.history_row } else { active.label }
    TextButton(onClick = { expanded = true }) {
        Text(stringResource(title), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(painterResource(R.drawable.ic_arrow_down_up), stringResource(R.string.order_by),
            Modifier.padding(start = 6.dp).size(16.dp), Muted)
    }
    if (!expanded) {
        return
    }
    WaveModalSheet(stringResource(R.string.order_by), dismiss = { expanded = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            for (choice in CatalogSort.entries) {
                val label = if (history && choice == CatalogSort.ADDED) { R.string.history_row } else { choice.label }
                if (choice.ordinal > 0) {
                    SheetDivider()
                }
                Row(Modifier.fillMaxWidth().selectable(choice == active) {
                    options.sortBy(choice)
                    expanded = false
                }.heightIn(min = 52.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(label), color = if (choice == active) { Orange } else { Color.White }, fontSize = 15.sp)
                }
            }
        }
    }
}

/** 仅双指拉伸才接管手势，每次最多改一档，避免滚动中反复切列。 */
internal fun Modifier.posterDensity(options: CollectionOptions): Modifier = pointerInput(options) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var factor = 1f
        var applied = false
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.count { it.pressed } >= 2) {
                factor *= event.calculateZoom()
                if (!applied && factor !in 0.82f..1.22f) {
                    options.resize(if (factor > 1) { -1 } else { 1 })
                    applied = true
                }
                event.changes.forEach { it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}
