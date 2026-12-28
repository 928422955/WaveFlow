package dev.waveflow.android

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.rotate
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

/** 离线开关和下载入口共用设置页，不在资料库重复显示任务清单。 */
@Composable
internal fun SettingsScreen(
    source: MediaSource,
    videos: List<Video>,
    enabled: Boolean,
    back: () -> Unit,
    connect: () -> Unit,
) {
    val copies = remember(videos) { videos.filter(Video::downloaded) }
    var storage by remember { mutableStateOf(false) }
    BackHandler(enabled = storage) { storage = false }
    AnimatedContent(
        targetState = storage, label = "storageNavigation",
        transitionSpec = {
            val direction = if (targetState) { 1 } else { -1 }
            (fadeIn(tween(200)) + slideInHorizontally(tween(280)) { direction * it / 4 })
                .togetherWith(fadeOut(tween(145)) + slideOutHorizontally(tween(220)) { -direction * it / 6 })
        },
    ) { inside ->
        if (inside) {
            StorageScreen(source, copies, enabled) { storage = false }
        } else {
            Preferences(source, back, connect) { storage = true }
        }
    }
}

/** 设置首页只保留入口和正在处理的任务，容量统计进入存储页再读取。 */
@Composable
private fun Preferences(source: MediaSource, back: () -> Unit, connect: () -> Unit, storage: () -> Unit) {
    var expanded by remember { mutableStateOf<Boolean?>(null) }
    val visible = expanded ?: (source.running || source.downloads.any(source::matches))
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Text(stringResource(R.string.settings), Modifier.padding(start = 10.dp), Color.White,
                fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "preferences") {
                Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel).animateContentSize()) {
                    if (!source.offline) {
                        val provider = source.provider?.takeIf { source.folder != null }
                        SettingsRow(
                            icon = provider?.icon ?: R.drawable.ic_server,
                            label = R.string.sources,
                            value = provider?.let { stringResource(it.label) },
                            tint = provider?.tint ?: Color(0xFF75B6FF), click = connect,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().toggleable(source.offline, role = Role.Switch, onValueChange = source::setOffline)
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        SettingIcon(R.drawable.ic_offline, Color(0xFF68DAB8))
                        Text(stringResource(R.string.offline_mode), Modifier.weight(1f), Color.White,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Switch(checked = source.offline, onCheckedChange = null)
                    }
                    SettingsRow(R.drawable.ic_storage, R.string.storage_title, null, click = storage)
                }
            }
            if (BuildConfig.BUILD_TYPE == "preview" && !source.offline) {
                item(key = "updates") {
                    Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel)) {
                        UpdateRow(source)
                    }
                }
            }
            if (source.downloads.isNotEmpty()) {
                item(key = "queue") {
                    val angle by animateFloatAsState(if (visible) { 90f } else { 0f }, label = "queue")
                    val partial = source.downloads.sumOf { it.received }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { expanded = !visible }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.active_tasks), color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(source.downloads.size.toString(), Modifier.weight(1f), Muted)
                        Text(Formatter.formatShortFileSize(LocalContext.current, partial), color = Muted, fontSize = 13.sp)
                        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(18.dp).rotate(angle), Muted)
                    }
                }
                if (visible) {
                    items(source.downloads, key = { it.id }) { task ->
                        Column(Modifier.animateItem()) { DownloadCard(task, source, connect) }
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
internal fun ManageCopies(copies: List<Video>, source: MediaSource, close: () -> Unit) {
    val checks by produceState<Map<Uri, CopyCheck>>(emptyMap(), copies) {
        value = source.inspectCopies(copies)
    }
    val groups = remember(copies) { copies.groupBy { it.episode?.season ?: it.uri.toString() } }
    var selected by remember(copies) { mutableStateOf(emptySet<Uri>()) }
    var confirm by remember(copies) { mutableStateOf(false) }
    val chosen = copies.filter { it.uri in selected }
    val action = stringResource(R.string.remove_copies, chosen.size, videoSize(chosen))
    val back = {
        if (confirm) {
            confirm = false
        } else {
            close()
        }
    }
    AlertDialog(
        onDismissRequest = back,
        title = {
            Column {
                Text(stringResource(R.string.manage_copies))
                val readable = checks.values.count { it.issue == null }
                val summary = if (checks.isEmpty()) {
                    stringResource(R.string.checking_copies)
                } else {
                    stringResource(R.string.checked_copies, readable, copies.size)
                }
                Text(summary, color = if (readable < checks.size) { Orange } else { Muted }, fontSize = 13.sp)
            }
        },
        text = {
            if (confirm) {
                Text(stringResource(R.string.remove_copies_hint))
            } else {
                LazyColumn {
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
            }
        },
        confirmButton = {
            TextButton(enabled = chosen.isNotEmpty(), onClick = {
                if (confirm) {
                    source.removeCopies(chosen)
                    close()
                } else {
                    confirm = true
                }
            }) { Text(action) }
        },
        dismissButton = { TextButton(onClick = back) { Text(stringResource(R.string.cancel)) } },
    )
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
