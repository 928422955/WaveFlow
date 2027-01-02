package dev.waveflow.android

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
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
    val known = copies.sumOf { it.bytes.coerceAtLeast(0L) }
    if (known == 0L && copies.isNotEmpty()) {
        return "—"
    }
    val size = Formatter.formatShortFileSize(LocalContext.current, known)
    if (copies.any { it.bytes <= 0 }) {
        return "≥ $size"
    }
    return size
}

/** 我的只显示入口和任务数量，不在设置列表中展开队列。 */
@Composable
internal fun SettingsScreen(
    source: MediaSource, scroll: ShelfScroll, browse: (LibraryGroup) -> Unit, connect: () -> Unit,
    downloads: () -> Unit, storage: () -> Unit, gestures: () -> Unit, captions: () -> Unit, audio: () -> Unit,
    quality: () -> Unit,
) {
    var shelves by remember { mutableStateOf(false) }
    if (shelves) {
        ShelfSettings(source.collection) { shelves = false }
    }
    val state = rememberLazyListState()
    scroll.Track(state)
    LazyColumn(
        modifier = Modifier.padding(bottom = WaveStyle.bottomSpace),
        state = state,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = scroll.inset + 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(Modifier.clip(WaveStyle.group).background(Panel)) {
                SettingsRow(R.drawable.ic_heart, R.string.favorites, null) { browse(LibraryGroup.FAVORITES) }
                SettingRule()
                SettingsRow(R.drawable.ic_history, R.string.history_row, null) { browse(LibraryGroup.HISTORY) }
                SettingRule()
                val count = source.downloads.size.takeIf { it > 0 }
                SettingsRow(R.drawable.ic_download, R.string.manage_copies, count?.toString(), click = downloads)
            }
        }
        item {
            Text(stringResource(R.string.settings_library), Modifier.padding(vertical = 6.dp), Muted, fontSize = 13.sp)
            Column(Modifier.clip(WaveStyle.group).background(Panel)) {
                if (!source.offline) {
                    val provider = source.provider?.takeIf { source.folder != null }
                    SettingsRow(
                        icon = provider?.icon ?: R.drawable.ic_server,
                        label = R.string.sources,
                        value = provider?.let { stringResource(it.label) },
                        click = connect,
                    )
                    SettingRule()
                }
                SettingsRow(R.drawable.ic_storage, R.string.storage_title, null, click = storage)
                SettingRule()
                SettingsRow(R.drawable.ic_house, R.string.shelves, null) { shelves = true }
                SettingRule()
                SyncPreference()
            }
        }
        item {
            Text(stringResource(R.string.settings_playback), Modifier.padding(vertical = 6.dp), Muted, fontSize = 13.sp)
            PlaybackSettings(gestures, captions, audio, quality)
        }
        if (BuildConfig.BUILD_TYPE == "preview" && !source.offline) {
            item {
                Column(Modifier.clip(WaveStyle.group).background(Panel)) {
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
    var inspecting by remember(copies, editable) { mutableStateOf(false) }
    val checks by produceState<Map<Uri, CopyCheck>>(emptyMap(), inspecting, copies) {
        value = emptyMap()
        if (inspecting) { value = source.inspectCopies(copies, verifyCaptions = true) }
    }
    var showQueue by rememberSaveable { mutableStateOf(source.downloads.isNotEmpty()) }
    val queue = source.downloads.isNotEmpty() && (showQueue || copies.isEmpty())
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
                fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (editable) {
                TextButton(onClick = { showQueue = false; editing = !editing }) {
                    Text(stringResource(if (editing) { R.string.cancel } else { R.string.edit_downloads }))
                }
            }
        }
        if (failed || source.removeFailed) {
            Text(stringResource(if (failed) { R.string.cannot_open } else { R.string.remove_copies_failed }),
                Modifier.padding(horizontal = 20.dp), Orange)
        }
        if (!editing && copies.isNotEmpty() && source.downloads.isNotEmpty()) {
            SheetSegmented(
                listOf(SheetSegment(stringResource(R.string.active_tasks)), SheetSegment(stringResource(R.string.downloaded))),
                if (queue) { 0 } else { 1 }, Modifier.padding(horizontal = WaveStyle.gutter, vertical = 6.dp),
                role = Role.Tab, height = 54.dp, subtle = true,
            ) { selected -> showQueue = selected == 0 }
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
                state = key(queue) { rememberLazyListState() },
                contentPadding = PaddingValues(horizontal = WaveStyle.gutter, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (queue) {
                    if (copies.isEmpty()) {
                        item { Text(stringResource(R.string.active_tasks), color = Muted, fontSize = WaveStyle.body) }
                    }
                    itemsIndexed(source.downloads, key = { _, task -> task.id }) { index, task ->
                        Column(Modifier.animateItem()) {
                            if (index != 0) { HorizontalDivider(color = PanelLine) }
                            DownloadCard(task, source, connect)
                        }
                    }
                } else {
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                if (source.downloads.isEmpty()) {
                                    Text(stringResource(R.string.downloaded), color = Color.White, fontSize = WaveStyle.body)
                                }
                                Text(videoSize(copies), color = Muted, fontSize = WaveStyle.note)
                            }
                            val ready = checks.values.count { !it.needsAttention }
                            val label = when {
                                !inspecting -> stringResource(R.string.check_copies)
                                checks.isEmpty() -> stringResource(R.string.checking_copies)
                                else -> stringResource(R.string.inspection_summary, ready, copies.size - ready)
                            }
                            TextButton(enabled = editable, onClick = { inspecting = !inspecting }) {
                                Text(label, color = if (ready < checks.size) { Orange } else { Muted }, fontSize = 12.sp)
                            }
                        }
                    }
                    items(copies, key = { it.uri.toString() }) { video ->
                        Row(
                            Modifier.animateItem().fillMaxWidth().clip(WaveStyle.poster)
                                .clickable(enabled = !opening && !source.removing) { play(video) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Artwork(video, Modifier.size(96.dp, 60.dp).clip(RoundedCornerShape(10.dp)))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(video.title, color = Color.White, fontSize = WaveStyle.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val size = if (video.bytes > 0) { videoSize(listOf(video)) } else { null }
                                val check = checks[video.uri]
                                if (check != null && check.needsAttention) {
                                    Text(check.label(), color = Orange, fontSize = 12.sp, maxLines = 1)
                                }
                                val info = listOfNotNull(video.episode?.label, size)
                                if (info.isNotEmpty()) {
                                    Text(info.joinToString(" · "), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play), Modifier.size(20.dp), Muted)
                        }
                    }
                }
            }
        }
    }
}

/** 只保留图标本身，避免在同一设置组里重复嵌套色块。 */
@Composable
internal fun SettingIcon(icon: Int, tint: Color) {
    Icon(painterResource(icon), null, Modifier.size(22.dp), tint)
}

/** 整行可点，优先给设置名称留出空间，次要信息过长时省略。 */
@Composable
internal fun SettingsRow(
    icon: Int, label: Int, value: String?, enabled: Boolean = true, tint: Color = Color.White.copy(alpha = 0.85f),
    busy: Boolean = false, click: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WaveStyle.settingRowHeight).clickable(enabled = enabled, onClick = click)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingIcon(icon, tint)
        Text(stringResource(label), Modifier.weight(1f), Color.White, fontSize = WaveStyle.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (value != null) {
            Text(value, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    invalidCaptions -> stringResource(R.string.caption_damaged_copy)
    missingCaptions -> stringResource(R.string.caption_missing_copy)
    tracks == 0 -> stringResource(R.string.no_local_tracks)
    else -> stringResource(R.string.local_tracks, tracks)
}
