package dev.waveflow.android

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.waveflow.offline.StorageEstimate
import dev.waveflow.offline.estimateStorage
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.LibraryEntry

/** 通知权限不影响下载；仅对本次请求所在的蜂窝网络询问是否继续。 */
@Composable
internal fun rememberTransferAction(playing: Boolean = false): ((Network?) -> Unit) -> Unit {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(ConnectivityManager::class.java) }
    var pending by remember { mutableStateOf<((Network?) -> Unit)?>(null) }
    var cellular by remember { mutableStateOf<Network?>(null) }
    val proceed = {
        val current = manager.activeNetwork
        if (current != null && manager.getNetworkCapabilities(current)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
            cellular = current
        } else {
            val action = pending
            pending = null
            action?.invoke(null)
        }
    }
    cellular?.let { network ->
        val cancel = {
            pending = null
            cellular = null
        }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(if (playing) { R.string.cellular_play } else { R.string.cellular_title })) },
            dismissButton = {
                TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    val action = pending
                    cancel()
                    action?.invoke(network)
                }) { Text(stringResource(if (playing) { R.string.play } else { R.string.cellular_confirm })) }
            },
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        proceed()
    }
    return { action ->
        pending = action
        if (!playing && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            proceed()
        }
    }
}

/** 服务端内容只在用户进入来源后请求，不进入离线首页的加载流程。 */
@Composable
internal fun MediaSourceScreen(
    source: MediaSource, exit: () -> Unit, downloads: () -> Unit, queued: () -> Unit,
    play: (Video) -> Unit, stream: (OnlineMovie) -> Unit,
) {
    val type = source.provider ?: return
    val folder = source.folder
    val begin = rememberTransferAction()
    val watch = rememberTransferAction(playing = true)
    val editions = source.editions
    val batch = source.batch
    var choosing by remember(folder) { mutableStateOf(false) }
    var selection by remember(folder) { mutableStateOf(emptySet<String>()) }
    val back = {
        if (choosing && batch == null && !source.loading) {
            choosing = false
        } else {
            source.back(exit)
        }
    }
    val title = source.openingTitle?.entry?.name ?: editions?.video?.name ?: folder?.title?.ifBlank { null } ?: stringResource(type.label)
    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(title, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (folder != null && (editions != null || folder.key.isNotEmpty())) {
                    val library = source.libraryName.ifBlank { stringResource(type.label) }
                    Text(stringResource(R.string.source_library, library), color = Muted, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (source.downloads.isNotEmpty()) {
                RoundIcon(R.drawable.ic_download, R.string.downloads, click = downloads)
            }
        }
        if (source.loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        source.error?.let {
            Text(stringResource(it), Modifier.padding(horizontal = 20.dp), MaterialTheme.colorScheme.error)
        }
        if (folder?.key == "") {
            val remaining = source.syncRemaining
            val count = source.pendingCount()
            if (count > 0) {
                TextButton(onClick = source::syncProgress, enabled = !source.loading && !source.running) {
                    Text(stringResource(R.string.sync_progress, count))
                }
            }
            if (remaining != null && remaining == count) {
                val label = if (remaining > 0) {
                    stringResource(R.string.sync_local, remaining)
                } else {
                    stringResource(R.string.sync_done)
                }
                Text(label, Modifier.padding(horizontal = 20.dp), Muted)
            }
        }
        if (folder != null && folder.seasons.isNotEmpty() && editions == null && batch == null && !choosing) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(folder.seasons, key = { it.key }) { season ->
                    FilterChip(selected = season.key == folder.key, onClick = { source.chooseSeason(season) },
                        enabled = !source.loading, label = { Text(season.name) })
                }
            }
        }
        when {
            source.openingTitle != null -> {
                val pending = source.openingTitle
                if (pending != null && !source.loading) {
                    TextButton(onClick = { source.openTitle(pending) }) { Text(stringResource(R.string.retry)) }
                }
            }
            folder == null && source.loading && source.selectedServer != null -> {
                Text(source.selectedServer?.label.orEmpty(), Modifier.padding(20.dp), Muted)
            }
            folder == null -> key(type) { SourceLogin(source, type) }
            batch != null -> BatchVersions(source, batch) { choices ->
                begin {
                    if (source.selectBatch(choices, it)) {
                        choosing = false
                        selection = emptySet()
                        queued()
                    }
                }
            }
            editions != null -> {
                var options by remember(editions.video.key) { mutableStateOf(false) }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    SourcePreview(source, editions.video)
                    PlayOriginal(source, editions, play, stream, downloads) {
                        source.refreshEstimate()
                        options = true
                    }
                    if (editions.video.overview.isNotBlank()) {
                        Text(editions.video.overview, color = Muted, lineHeight = 23.sp)
                    }
                }
                if (options) {
                    DownloadOptions(source, editions, { options = false }) { version ->
                        begin {
                            if (source.select(version, it)) {
                                options = false
                                queued()
                            }
                        }
                    }
                }
            }
            folder.entries.isEmpty() -> Text(stringResource(R.string.empty_server), Modifier.padding(20.dp), Muted)
            folder.posters -> {
                key(folder) { SourcePosters(source, folder) }
            }
            else -> key(folder) {
                if (folder.episodes.isNotEmpty() && !source.running) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (choosing) {
                            val all = selection.size == folder.episodes.size
                            TextButton(onClick = {
                                selection = if (all) { emptySet() } else { folder.episodes.map { it.key }.toSet() }
                            }) { Text(stringResource(if (all) { R.string.clear } else { R.string.season_all })) }
                            Button(
                                onClick = { source.prepare(selection) },
                                enabled = selection.isNotEmpty() && !source.loading && !source.restoring,
                            ) { Text(stringResource(R.string.choose_versions, selection.size)) }
                        } else {
                            TextButton(onClick = { choosing = true }) { Text(stringResource(R.string.pick_episodes)) }
                        }
                    }
                }
                LazyColumn(
                    state = folder.listState, contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(folder.entries, key = { it.key }) { entry ->
                        val icon = if (entry.folder) { R.drawable.ic_library } else { R.drawable.ic_clapperboard }
                        if (choosing && !entry.folder) {
                            val checked = entry.key in selection
                            ChoiceRow(entry.detail + "  " + entry.name, checked, !source.loading) {
                                selection = if (checked) { selection - entry.key } else { selection + entry.key }
                            }
                        } else {
                            if (!entry.folder && folder.episodes.isNotEmpty()) {
                                EpisodeRow(entry, source) {
                                    val copy = source.episodeCopy(entry)
                                    if (copy == null) {
                                        watch { source.playEpisode(entry, it, stream) }
                                    } else {
                                        play(copy)
                                    }
                                }
                            } else {
                                SourceRow(entry.name, entry.detail, icon, !source.loading) { source.open(entry) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 分集行主操作是播放，右侧信息按钮保留版本和下载入口。 */
@Composable
private fun EpisodeRow(entry: LibraryEntry, source: MediaSource, play: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clickable(enabled = !source.loading, onClick = play).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play), Modifier.size(19.dp), Orange)
            Column(Modifier.weight(1f)) {
                Text(entry.detail, color = Orange, fontSize = 12.sp)
                Text(entry.name, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (source.episodeCopy(entry) != null) {
                DownloadMark(Modifier)
            }
        }
        RoundIcon(R.drawable.ic_info, R.string.detail, !source.loading) { source.open(entry) }
    }
}

/** 单部和整季使用一致的容量提示，未知数据不按零字节显示。 */
@Composable
private fun StorageEstimate.label(available: Long): String {
    val size = Formatter.formatFileSize(LocalContext.current, knownBytes)
    return when {
        !fits(available) -> stringResource(R.string.space_low)
        incomplete && knownBytes == 0L -> stringResource(R.string.space_unknown)
        incomplete -> stringResource(R.string.space_partial, size)
        knownBytes == 0L -> stringResource(R.string.on_phone)
        else -> stringResource(R.string.space_needed, size)
    }
}

/** 单版本直接播放，多版本优先已下载副本，可独立选择网络版本，不影响下载选项。 */
@Composable
private fun PlayOriginal(
    source: MediaSource, editions: Editions, play: (Video) -> Unit, stream: (OnlineMovie) -> Unit,
    downloads: () -> Unit, download: () -> Unit,
) {
    val versions = editions.versions
    var chosen by rememberSaveable(editions.video.key) { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val version = versions.find { it.id == chosen }
        ?: versions.firstOrNull { source.localVersion(it) != null }
        ?: versions.first()
    val copy = source.localVersion(version)
    val start = rememberTransferAction(playing = true)
    val title = stringResource(if (copy != null) { R.string.play_local } else { R.string.stream_original })
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            enabled = !source.loading,
            modifier = Modifier.weight(1f),
            onClick = {
                if (copy != null) {
                    play(copy)
                } else {
                    start { source.play(version, it, play, stream) }
                }
            },
        ) {
            Icon(painterResource(R.drawable.ic_play), null, Modifier.size(20.dp))
            val label = if (versions.size > 1) { "$title · ${version.title}" } else { title }
            Text(label, Modifier.padding(start = 8.dp, top = 5.dp, bottom = 5.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (versions.size > 1) {
            Box {
                RoundIcon(R.drawable.ic_down, R.string.play_edition, !source.loading) { menu = true }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Panel) {
                    for (option in versions) {
                        DropdownMenuItem(
                            text = {
                                val color = if (option.id == version.id) { Orange } else { Color.White }
                                Text(option.title, color = color)
                            },
                            trailingIcon = {
                                if (source.localVersion(option) != null) {
                                    Icon(painterResource(R.drawable.ic_download), stringResource(R.string.downloaded), Modifier.size(18.dp), Orange)
                                }
                            },
                            onClick = {
                                chosen = option.id
                                menu = false
                            },
                        )
                    }
                }
            }
        }
        val task = source.downloads.firstOrNull { it.item == editions.video.key && source.matches(it) }
        when {
            versions.all { source.localVersion(it) != null } ->
                TextButton(onClick = downloads) { Text(stringResource(R.string.downloaded)) }
            task != null && (source.running || versions.size == 1) -> {
                val status = if (task.error == null) { "${task.percent}%" } else { stringResource(R.string.manage_copies) }
                TextButton(onClick = downloads) { Text(status) }
            }
            else -> RoundIcon(R.drawable.ic_download, R.string.originals, !source.loading && !source.removing, download)
        }
    }
}

/** 下载前按需展开版本与字幕，空间不足不影响在线观看。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadOptions(source: MediaSource, editions: Editions, dismiss: () -> Unit, download: (Original) -> Unit) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink,
    ) {
        LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(stringResource(R.string.originals), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                if (source.loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (source.running) {
                    Text(stringResource(R.string.download_busy), color = Muted)
                }
                source.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
            items(editions.versions) { version ->
                val estimate = estimateStorage(listOf(editions.remaining[version.id]))
                val allowed = !source.loading && !source.running && !source.restoring && !source.removing && estimate.fits(source.available) &&
                    (estimate.incomplete || estimate.knownBytes > 0)
                SourceRow(version.title, estimate.label(source.available), R.drawable.ic_download, allowed) {
                    download(version)
                }
            }
            item {
                if (editions.remaining.values.any { it == null }) {
                    TextButton(onClick = { source.checkSizes() }, enabled = !source.loading && !source.running) {
                        Text(stringResource(R.string.check_size))
                    }
                }
                StorageOptions(source)
            }
        }
    }
}

/** 字幕选项随本次任务保存，暂停恢复不受后续选片设置影响。 */
@Composable
private fun StorageOptions(source: MediaSource) {
    if (source.mediaServer) {
        ChoiceRow(stringResource(R.string.include_captions), source.captions, true) { source.captions = !source.captions }
    }
}

/** 单版本预选，多版本保留空选，用户确认前不自动替换文件。 */
@Composable
private fun BatchVersions(source: MediaSource, batch: List<Editions>, confirm: (Map<String, String>) -> Unit) {
    var choices by remember(batch.map { it.video.key }) {
        mutableStateOf(batch.mapNotNull { entry -> entry.versions.singleOrNull()?.let { entry.video.key to it.id } }.toMap())
    }
    val estimate = remember(choices, batch) {
        estimateStorage(batch.filter { it.video.key in choices }.map { it.remaining[choices[it.video.key]] })
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(stringResource(R.string.select_version), color = Muted)
                StorageOptions(source)
            }
            items(batch, key = { it.video.key }) { entry ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(entry.video.detail + "  " + entry.video.name, color = Color.White)
                    for (version in entry.versions) {
                        ChoiceRow(version.title, choices[entry.video.key] == version.id, !source.loading) {
                            choices = choices + (entry.video.key to version.id)
                        }
                    }
                }
            }
        }
        if (choices.isNotEmpty()) {
            Text(estimate.label(source.available), color = Muted, fontSize = 14.sp)
            if (estimate.incomplete) {
                TextButton(onClick = { source.checkSizes(choices) }, enabled = !source.loading) {
                    Text(stringResource(R.string.check_size))
                }
            }
        }
        Button(
            onClick = { confirm(choices) },
            enabled = !source.loading && !source.restoring && !source.removing && choices.size == batch.size && estimate.fits(source.available) &&
                (estimate.incomplete || estimate.knownBytes > 0),
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
        ) { Text(stringResource(R.string.batch_start, choices.size)) }
    }
}

/** 整行响应选择，避免只能点到小复选框。 */
@Composable
private fun ChoiceRow(title: String, checked: Boolean, enabled: Boolean, click: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = click).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 只有连接本地地址才申请局域网权限，已保存的服务器也必须检查授权是否被收回。 */
@Composable
internal fun rememberServerAccess(source: MediaSource, open: (SavedServer) -> Unit): (SavedServer) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<SavedServer?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val server = pending
        pending = null
        if (allowed && server != null && !source.offline) {
            open(server)
        }
        if (!allowed) {
            Toast.makeText(context, R.string.local_permission, Toast.LENGTH_SHORT).show()
        }
    }
    return { server ->
        val host = mediaAddress(server.address, server.type)?.host
        if (needsLocalAccess(host) && Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            pending = server
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            open(server)
        }
    }
}

/** 数字内网地址、本地主机名和 mDNS 地址均可能需要局域网授权。 */
private fun needsLocalAccess(host: String?): Boolean =
    host != null && (localAddress(host) || host.endsWith(".local") || '.' !in host)

/** 密码只存在于当前表单；恢复失败时预填原地址和用户名。 */
@Composable
private fun SourceLogin(source: MediaSource, type: Provider) {
    val saved = source.selectedServer
    var address by remember { mutableStateOf(saved?.address.orEmpty()) }
    var username by remember { mutableStateOf(saved?.username.orEmpty()) }
    var keep by remember { mutableStateOf(type.mediaServer) }
    var password by remember { mutableStateOf("") }
    var denied by remember { mutableStateOf(false) }
    var discovering by remember { mutableStateOf(false) }
    var requestedDiscovery by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val choose: (String) -> Unit = { selected ->
        address = selected
        password = ""
        denied = false
        discovering = false
    }
    val proceed = {
        denied = false
        if (requestedDiscovery) {
            discovering = true
        } else {
            source.connect(address, username, password, keep)
            password = ""
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed && !source.offline) {
            proceed()
        } else {
            denied = true
        }
    }
    var recent by remember(type) { mutableStateOf(source.recentAddress(type)) }
    val url = remember(address, type) { mediaAddress(address, type) }
    val start: (Boolean) -> Unit = { discover ->
        focus.clearFocus()
        requestedDiscovery = discover
        val local = needsLocalAccess(url?.host)
        if ((discover || local) && Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            proceed()
        }
    }
    if (discovering && !source.offline) {
        val known = url ?: recent?.let { mediaAddress(it, type) }
        ServerDiscoverySheet(type, known, dismiss = { discovering = false }) { selected ->
            source.rememberServer(type, selected)
            recent = source.recentAddress(type)
            choose(selected)
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ServerShortcuts(
            source, type, recent,
            forget = {
                source.forgetAddress(type)
                recent = null
            },
            discover = { start(true) }, choose = choose,
        )
        val direct = type == Provider.HTTP
        val addressLabel = if (direct) { R.string.http_address } else { R.string.server_address }
        OutlinedTextField(
            address, { address = it }, Modifier.fillMaxWidth(), enabled = !source.loading, singleLine = true,
            label = { Text(stringResource(addressLabel)) },
            placeholder = { Text(if (type.mediaServer) { "192.168.1.20" } else { "https://nas.example.com" }) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        if (url != null && "://" !in address && (localAddress(url.host) || '.' in url.host)) {
            Text(
                url.toString().removeSuffix("/"), color = type.tint, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
        }
        if (url != null && !url.isHttps && url.host != "127.0.0.1") {
            Text(stringResource(R.string.local_http), color = Muted, fontSize = 13.sp)
        }
        if (!direct) {
            OutlinedTextField(
                username, { username = it }, Modifier.fillMaxWidth(), enabled = !source.loading, singleLine = true,
                label = { Text(stringResource(R.string.username)) },
            )
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), enabled = !source.loading, singleLine = true,
                label = { Text(stringResource(R.string.password)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        }
        if (type.mediaServer) {
            ChoiceRow(stringResource(R.string.remember_login), keep, !source.loading) { keep = !keep }
        }
        if (denied) {
            Text(stringResource(R.string.local_permission), color = MaterialTheme.colorScheme.error)
        }
        Button(
            onClick = { start(false) },
            enabled = !source.loading && address.isNotBlank() &&
                (!type.mediaServer || (username.isNotBlank() && password.isNotEmpty())),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.connect), Modifier.padding(vertical = 6.dp))
        }
    }
}

/** 目录、影片和版本行共享点击区域，长片名最多两行。 */
@Composable
internal fun SourceRow(title: String, detail: String, icon: Int, enabled: Boolean, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = select).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(painterResource(icon), null, Modifier.size(24.dp), Orange)
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) {
                Text(detail, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
    }
}

/** 重试和丢弃旧断点重下使用不同按钮文案，避免自动重复消耗流量。 */
@Composable
internal fun DownloadCard(task: Download, source: MediaSource, connect: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val begin = rememberTransferAction()
    val matches = source.matches(task)
    val idle = !source.running && !source.restoring && !source.removing
    Column(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(task.title, Modifier.weight(1f), Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${task.percent}%", color = Orange)
        }
        if (task.error == null || task.percent > 0) {
            LinearProgressIndicator(progress = { task.percent / 100f }, modifier = Modifier.fillMaxWidth())
        }
        if (task.error == R.string.queued) {
            Text(stringResource(R.string.queued), color = Muted)
            return@Column
        }
        val action = when (task.error) {
            null -> R.string.pause_download
            R.string.changed -> R.string.restart
            R.string.download_paused -> R.string.download_continue
            else -> R.string.retry
        }
        if (matches && task.error != null && (source.offline || task.error != R.string.download_paused)) {
            Text(stringResource(task.error), color = Muted, fontSize = 14.sp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val context = LocalContext.current
            val received = Formatter.formatShortFileSize(context, task.received)
            val size = task.total?.let { "$received / ${Formatter.formatShortFileSize(context, it)}" } ?: received
            Text(size, Modifier.weight(1f), Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!source.offline) {
                TextButton(
                    enabled = task.error == null || idle,
                    onClick = {
                        when {
                            task.error == null -> source.pause()
                            matches -> begin { source.retry(task, it) }
                            else -> connect()
                        }
                    },
                ) {
                    Text(stringResource(if (matches) { action } else { R.string.connect }))
                }
            }
            if (task.error != null) {
                RoundIcon(R.drawable.ic_trash, R.string.discard, idle) { confirm = true }
            }
        }
        if (idle && matches && task.error == R.string.download_paused) {
            val paused = source.downloads.filter { it.error == R.string.download_paused && source.matches(it) }
            if (paused.size > 1 && paused.first().id == task.id) {
                TextButton(onClick = { begin(source::resumeAll) }) { Text(stringResource(R.string.resume_all)) }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.discard_partial)) },
            text = { Text(task.title) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    source.discard(task)
                }) { Text(stringResource(R.string.discard)) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
