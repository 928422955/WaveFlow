package dev.waveflow.android

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 根据入库索引展示原片大小；没有记录长度的旧副本不按零字节统计。 */
@Composable
internal fun videoSize(copies: List<Video>): String {
    val size = Formatter.formatShortFileSize(LocalContext.current, copies.sumOf { it.bytes })
    if (copies.any { it.bytes <= 0 }) {
        return "≥ $size"
    }
    return size
}

/** 我的只显示入口和任务数量，不在设置列表中展开队列。 */
@Composable
internal fun SettingsScreen(source: MediaSource, scroll: ShelfScroll, connect: () -> Unit, downloads: () -> Unit, storage: () -> Unit) {
    var shelves by remember { mutableStateOf(false) }
    if (shelves) {
        ShelfSettings(source.collection) { shelves = false }
    }
    val state = rememberLazyListState()
    scroll.Track(state)
    LazyColumn(
        state = state,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = scroll.inset + 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel)) {
                if (!source.offline) {
                    val provider = source.provider?.takeIf { source.folder != null }
                    SettingsRow(
                        icon = provider?.icon ?: R.drawable.ic_server,
                        label = R.string.sources,
                        value = provider?.let { stringResource(it.label) },
                        tint = provider?.tint ?: Color(0xFF75B6FF), click = connect,
                    )
                }
                val count = source.downloads.size.takeIf { it > 0 }
                SettingsRow(R.drawable.ic_download, R.string.manage_copies, count?.toString(), click = downloads)
                SettingsRow(R.drawable.ic_storage, R.string.storage_title, null, click = storage)
                SettingsRow(R.drawable.ic_house, R.string.shelves, null) { shelves = true }
            }
        }
        item { PlaybackSettings() }
        if (BuildConfig.BUILD_TYPE == "preview" && !source.offline) {
            item {
                Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel)) {
                    UpdateRow(source)
                }
            }
        }
    }
}

/** 下载管理始终可浏览，只有编辑本机副本需要等待文件操作结束。 */
@Composable
internal fun DownloadsScreen(
    source: MediaSource, copies: List<Video>, opening: Boolean, failed: Boolean,
    connect: () -> Unit, play: (Video) -> Unit, back: () -> Unit,
) {
    val editable = copies.isNotEmpty() && !opening && !source.running && !source.restoring &&
        !source.removing && !source.fetchingCaptions
    var editing by remember(editable) { mutableStateOf(false) }
    val close = {
        if (editing) {
            editing = false
        } else {
            back()
        }
    }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = close)
            Text(stringResource(R.string.manage_copies), Modifier.weight(1f).padding(start = 10.dp), Color.White,
                fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (editable) {
                TextButton(onClick = { editing = !editing }) {
                    Text(stringResource(if (editing) { R.string.cancel } else { R.string.edit_downloads }))
                }
            }
        }
        if (failed || source.removeFailed) {
            Text(stringResource(if (failed) { R.string.cannot_open } else { R.string.remove_copies_failed }),
                Modifier.padding(horizontal = 20.dp), Orange)
        }
        when {
            editing -> ManageCopies(copies, source) { editing = false }
            source.downloads.isEmpty() && copies.isEmpty() -> {
                Column(
                    Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    if (source.restoring || source.removing) {
                        CircularProgressIndicator()
                    } else {
                        Icon(painterResource(R.drawable.ic_download), null, Modifier.size(40.dp), Muted)
                        Text(stringResource(R.string.no_downloads), color = Muted)
                    }
                }
            }
            else -> LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (source.downloads.isNotEmpty()) {
                    item { Text(stringResource(R.string.active_tasks), color = Muted, fontSize = 14.sp) }
                    items(source.downloads, key = { it.id }) { task ->
                        Column(Modifier.animateItem()) { DownloadCard(task, source, connect) }
                    }
                }
                if (copies.isNotEmpty()) {
                    item {
                        Row(Modifier.padding(top = 6.dp)) {
                            Text(stringResource(R.string.downloaded), Modifier.weight(1f), Muted, fontSize = 14.sp)
                            Text(videoSize(copies), color = Muted, fontSize = 14.sp)
                        }
                    }
                    items(copies, key = { it.uri.toString() }) { video ->
                        Row(
                            Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !opening && !source.removing) { play(video) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Artwork(video, Modifier.size(96.dp, 60.dp).clip(RoundedCornerShape(10.dp)))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(video.title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val info = listOfNotNull(video.episode?.label, videoSize(listOf(video)))
                                Text(info.joinToString(" · "), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play), Modifier.size(20.dp), Muted)
                        }
                    }
                }
            }
        }
    }
}

/** 图标色块区分设置类别，保持统一的点击行高。 */
@Composable
internal fun SettingIcon(icon: Int, tint: Color) {
    Icon(
        painterResource(icon), null,
        Modifier.size(34.dp).background(tint.copy(alpha = 0.14f), RoundedCornerShape(11.dp)).padding(7.dp),
        tint,
    )
}

/** 整行可点，优先给设置名称留出空间，次要信息过长时省略。 */
@Composable
internal fun SettingsRow(
    icon: Int, label: Int, value: String?, enabled: Boolean = true, tint: Color = Orange,
    busy: Boolean = false, click: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click).padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingIcon(icon, tint)
        Text(stringResource(label), Modifier.weight(1f), Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (value != null) {
            Text(value, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
        }
    }
}

/** 按账号隔离的季标识分组；整季和单集都只选中当前列表中的本机副本。 */
@Composable
private fun ManageCopies(copies: List<Video>, source: MediaSource, close: () -> Unit) {
    val checks by produceState<Map<Uri, CopyCheck>>(emptyMap(), copies) {
        value = source.inspectCopies(copies)
    }
    val groups = remember(copies) { copies.groupBy { it.episode?.season ?: it.uri.toString() } }
    var selected by remember(copies) { mutableStateOf(emptySet<Uri>()) }
    var confirm by remember(copies) { mutableStateOf(false) }
    val chosen = copies.filter { it.uri in selected }
    val action = stringResource(R.string.remove_copies, chosen.size, videoSize(chosen))
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        val readable = checks.values.count { it.issue == null }
        val summary = if (checks.isEmpty()) {
            stringResource(R.string.checking_copies)
        } else {
            stringResource(R.string.checked_copies, readable, copies.size)
        }
        Text(summary, color = if (readable < checks.size) { Orange } else { Muted }, fontSize = 13.sp)
        LazyColumn(Modifier.weight(1f)) {
            for ((key, entries) in groups) {
                val episode = entries.first().episode
                if (episode != null && entries.size > 1) {
                    item(key = "season:$key") {
                        val keys = entries.map { it.uri }.toSet()
                        CopyChoice(episode.label, entries, selected.containsAll(keys)) { checked ->
                            selected = if (checked) { selected + keys } else { selected - keys }
                        }
                    }
                }
                items(entries.sortedBy { it.episode?.number }, key = { it.uri.toString() }) { entry ->
                    CopyChoice(entry.title, listOf(entry), entry.uri in selected, checks[entry.uri]) { checked ->
                        selected = if (checked) { selected + entry.uri } else { selected - entry.uri }
                    }
                }
            }
        }
        Button(
            onClick = { confirm = true }, enabled = chosen.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        ) { Text(action) }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.remove_copies_hint)) },
            confirmButton = {
                TextButton(onClick = {
                    source.removeCopies(chosen)
                    close()
                }) { Text(action) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** 每个选择项只有一个可访问的勾选目标，同时显示将清理的原片大小。 */
@Composable
private fun CopyChoice(
    title: String,
    copies: List<Video>,
    checked: Boolean,
    check: CopyCheck? = null,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = if (copies.size > 1) { Orange } else { Color.White })
            val size = videoSize(copies)
            val detail = if (check == null) { size } else { "$size · ${check.label()}" }
            Text(detail, color = if (check?.issue == null) { Muted } else { Orange }, fontSize = 13.sp)
        }
        Checkbox(checked, onCheckedChange = null)
    }
}

/** 区分外挂文字轨和片内字幕，不能从外挂文件数量推断视频没有内嵌字幕。 */
@Composable
internal fun CopyCheck.label(): String = when {
    issue != null -> stringResource(issue)
    tracks == 0 -> stringResource(R.string.no_local_tracks)
    else -> stringResource(R.string.local_tracks, tracks)
}
