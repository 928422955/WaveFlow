package dev.waveflow.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.waveflow_mobile.LibraryEntry

/** 只加载当前可见条目，复用网格位置时不显示上一部影片的旧图。 */
@Composable
private fun SourceImage(source: MediaSource, entry: LibraryEntry, modifier: Modifier) {
    key(entry.key, entry.coverTag) {
        val image by produceState<ImageBitmap?>(null) {
            value = source.poster(entry)?.asImageBitmap()
        }
        val bitmap = image
        Box(
            modifier.clip(RoundedCornerShape(12.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF33333B), Panel))),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(bitmap, null, Modifier.fillMaxSize().testTag("source_poster"), contentScale = ContentScale.Crop)
            } else {
                val icon = if (entry.folder) { R.drawable.ic_library } else { R.drawable.ic_clapperboard }
                Icon(painterResource(icon), null, Modifier.size(30.dp), Muted)
            }
        }
    }
}

/** 电影与剧集使用海报墙，保留目录和季集页的原始层级。 */
@Composable
internal fun SourcePosters(source: MediaSource, folder: Folder) {
    SearchBar(folder.filter, R.string.filter_folder) {
        folder.filter = it
        folder.gridState.requestScrollToItem(0)
    }
    val entries = remember(folder, folder.filter) {
        val terms = folder.filter.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) {
            folder.entries
        } else {
            folder.entries.filter { entry ->
                val text = entry.name + " " + entry.detail + " " + entry.genres.joinToString(" ")
                terms.all { text.contains(it, ignoreCase = true) }
            }
        }
    }
    val downloaded = source.downloadedKeys()
    if (entries.isEmpty()) {
        Text(stringResource(R.string.results_empty), Modifier.padding(20.dp), Muted)
        return
    }
    LazyVerticalGrid(
        state = folder.gridState,
        columns = GridCells.Adaptive(100.dp),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(entries, key = { it.key }) { entry ->
            Column(Modifier.clickable(enabled = !source.loading) { source.open(entry) }) {
                Box {
                    SourceImage(source, entry, Modifier.fillMaxWidth().aspectRatio(2f / 3))
                    if (entry.key in downloaded) {
                        DownloadMark(Modifier.align(Alignment.TopStart).padding(7.dp))
                    }
                }
                Text(
                    entry.name, Modifier.padding(top = 8.dp), Color.White,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val summary = entry.info().summary
                if (summary.isNotBlank()) {
                    Text(summary, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 原片选择页保留影片上下文，缺少简介和图片时不占用额外高度。 */
@Composable
internal fun SourcePreview(source: MediaSource, entry: LibraryEntry) {
    val info = entry.info()
    if (info.tag.isEmpty() && info.summary.isEmpty() && info.overview.isBlank()) {
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (info.tag.isNotEmpty()) {
            SourceImage(source, entry, Modifier.width(96.dp).aspectRatio(2f / 3))
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (info.summary.isNotBlank()) {
                Text(info.summary, color = Orange, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            if (info.overview.isNotBlank()) {
                Text(info.overview, color = Muted, lineHeight = 21.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
