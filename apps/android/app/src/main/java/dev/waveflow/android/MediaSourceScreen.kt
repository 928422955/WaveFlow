package dev.waveflow.android

import androidx.compose.foundation.layout.height
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.waveflow.offline.StorageEstimate
import dev.waveflow.offline.estimateStorage
import uniffi.waveflow_mobile.Original

/** 下载检查 Wi-Fi；仅在线播放允许用户按次确认使用流量。 */
@Composable
internal fun rememberTransferAction(playing: Boolean = false): ((Network?) -> Unit) -> Unit {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(ConnectivityManager::class.java) }
    var pending by remember { mutableStateOf<((Network?) -> Unit)?>(null) }
    var cellular by remember { mutableStateOf<Network?>(null) }
    val proceed = {
        val current = manager.activeNetwork
        val capabilities = manager.getNetworkCapabilities(current)
        when {
            !playing && capabilities?.allowsDownload() != true -> {
                pending = null
                Toast.makeText(context, R.string.download_wifi, Toast.LENGTH_SHORT).show()
            }
            playing && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> cellular = current
            else -> {
                val action = pending
                pending = null
                action?.invoke(null)
            }
        }
    }
    cellular?.let { network ->
        val cancel = {
            pending = null
            cellular = null
        }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(R.string.cellular_play)) },
            dismissButton = {
                TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    val action = pending
                    cancel()
                    action?.invoke(network)
                }) { Text(stringResource(R.string.play)) }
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

/** 导航离场时保留已显示的内容，避免先清空详情再露出目录。 */
internal data class BrowserFrame(val folder: Folder?, val editions: Editions?, val pending: HomeTitle?) {
    val detail get() = editions != null || pending != null || folder?.show != null || !folder?.episodes.isNullOrEmpty()
}

/** 服务端内容只在用户进入来源后请求，不进入离线首页的加载流程。 */
@Composable
internal fun MediaSourceScreen(
    source: MediaSource, frame: BrowserFrame, exit: () -> Unit, downloads: () -> Unit, queued: () -> Unit,
    play: (Video, Boolean) -> Unit, stream: (OnlineMovie, Boolean) -> Unit, dismissNotice: () -> Unit,
) {
    val type = source.provider ?: return
    val (folder, editions, pending) = frame
    val back = { source.back(exit) }
    val pendingMovie = pending?.takeUnless { it.entry.folder }
    val movie = editions?.video ?: pendingMovie?.entry
    if (movie != null) {
        key(movie.key) {
            val initial = remember { pendingMovie }
            val entered = movieEntranceComplete()
            val preview = if (entered) { pendingMovie } else { initial }
            MovieScreen(source, preview?.entry ?: movie, preview, editions.takeIf { entered }, back, downloads, queued,
                dismissNotice, play, stream, entered)
        }
        return
    }
    if (frame.detail && (pending != null || folder != null)) {
        if (pending != null && pending.entry.key.startsWith("series:")) {
            SeriesPreview(source, pending, back)
            return
        }
        val series = if (pending == null) {
            requireNotNull(folder)
        } else {
            remember(pending) { Folder(pending.entry.name, emptyList(), pending.entry.key, show = pending.entry) }
        }
        SeriesScreen(source, series, back, downloads, queued, play, stream, dismissNotice, pending)
        return
    }
    val title = folder?.title?.ifBlank { null } ?: stringResource(type.label)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(title, color = Color.White, fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (folder != null && folder.key.isNotEmpty()) {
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
            folder.entries.isEmpty() -> Text(stringResource(R.string.empty_server), Modifier.padding(20.dp), Muted)
            folder.posters -> {
                key(folder) { SourcePosters(source, folder) }
            }
            else -> key(folder) {
                LazyColumn(
                    state = folder.listState, contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(folder.entries, key = { it.key }) { entry ->
                        val icon = if (entry.folder) { R.drawable.ic_library } else { R.drawable.ic_clapperboard }
                        SourceRow(entry.name, entry.detail, icon, !source.loading) { source.open(entry) }
                    }
                }
            }
        }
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

/** 下载前按需展开版本与字幕，空间不足不影响在线观看。 */
@Composable
internal fun DownloadOptions(source: MediaSource, editions: Editions, dismiss: () -> Unit, download: (Original) -> Unit) {
    GestureSheet(stringResource(R.string.originals), dismiss = dismiss) {
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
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
    if (source.sidecarCaptions) {
        ChoiceRow(stringResource(R.string.include_captions), source.captions, true) { source.captions = !source.captions }
    }
}

/** 单版本预选，多版本保留空选，用户确认前不自动替换文件。 */
@Composable
internal fun BatchVersions(source: MediaSource, batch: List<Editions>, confirm: (Map<String, String>) -> Unit) {
    var choices by remember(batch.map { it.video.key }) {
        mutableStateOf(batch.mapNotNull { entry -> entry.versions.singleOrNull()?.let { entry.video.key to it.id } }.toMap())
    }
    val estimate = remember(choices, batch) {
        estimateStorage(batch.filter { it.video.key in choices }.map { it.remaining[choices[it.video.key]] })
    }
    val multiple = remember(batch) { batch.filter { it.versions.size > 1 } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                StorageOptions(source)
                if (multiple.isNotEmpty()) {
                    Text(stringResource(R.string.select_version), Modifier.padding(top = 10.dp), color = Muted)
                }
            }
            items(multiple, key = { it.video.key }) { entry ->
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
    var keep by remember { mutableStateOf(type.persistent) }
    var password by remember { mutableStateOf("") }
    var denied by remember { mutableStateOf(false) }
    var discovering by remember { mutableStateOf(false) }
    var requestedDiscovery by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val addressFocus = remember { FocusRequester() }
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
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        ) {
            denied = false
            if (requestedDiscovery && !source.offline) {
                discovering = true
            }
        }
    }
    if (discovering && !source.offline) {
        val known = url ?: recent?.let { mediaAddress(it, type) }
        ServerDiscoverySheet(
            type, known,
            dismiss = { discovering = false },
            enterAddress = {
                discovering = false
                addressFocus.requestFocus()
            },
        ) { selected ->
            source.rememberServer(type, selected)
            recent = source.recentAddress(type)
            choose(selected)
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(WaveStyle.gutter),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ServerShortcuts(
            source, type, recent,
            forget = {
                source.forgetAddress(type)
                recent = null
            },
            discover = { start(true) }, choose = choose,
        )
        if (denied) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.local_permission), Modifier.weight(1f), color = Muted, fontSize = 14.sp)
                TextButton(onClick = {
                    settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }) { Text(stringResource(R.string.permission_settings)) }
            }
        }
        val direct = type == Provider.HTTP
        val dlna = type == Provider.DLNA
        val credentials = type.mediaServer || type == Provider.DAV
        val single = direct || dlna
        val addressLabel = when {
            direct -> R.string.http_address
            dlna -> R.string.dlna_address
            else -> R.string.server_address
        }
        val canConnect = !source.loading && address.isNotBlank() &&
            (!type.mediaServer || (username.isNotBlank() && password.isNotEmpty()))
        val submit = KeyboardActions(onDone = { if (canConnect) { start(false) } })
        val fieldColors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Panel, unfocusedContainerColor = Panel,
            focusedBorderColor = Orange, unfocusedBorderColor = PanelLine,
            focusedLabelColor = Orange, unfocusedLabelColor = Muted,
        )
        OutlinedTextField(
            address, { address = it }, Modifier.fillMaxWidth().focusRequester(addressFocus),
            enabled = !source.loading, singleLine = true,
            shape = WaveStyle.group, colors = fieldColors,
            label = { Text(stringResource(addressLabel)) },
            placeholder = {
                Text(
                    when {
                        type.mediaServer -> "192.168.1.20"
                        dlna -> "192.168.1.20:8200/rootDesc.xml"
                        else -> "https://nas.example.com"
                    },
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri,
                imeAction = if (single) { ImeAction.Done } else { ImeAction.Next }),
            keyboardActions = submit,
        )
        if (url != null && "://" !in address && (localAddress(url.host) || '.' in url.host)) {
            Text(
                url.toString().removeSuffix("/"), color = type.tint, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
        }
        if (url != null && !url.isHttps && url.host != "127.0.0.1" && !dlna) {
            Text(stringResource(R.string.local_http), color = Muted, fontSize = 13.sp)
        }
        if (credentials) {
            OutlinedTextField(
                username, { username = it }, Modifier.fillMaxWidth(), enabled = !source.loading, singleLine = true,
                label = { Text(stringResource(R.string.username)) },
                shape = WaveStyle.group, colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), enabled = !source.loading, singleLine = true,
                label = { Text(stringResource(R.string.password)) },
                shape = WaveStyle.group, colors = fieldColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = submit,
            )
        }
        if (type.mediaServer) {
            ChoiceRow(stringResource(R.string.remember_login), keep, !source.loading) { keep = !keep }
        }
        Button(
            onClick = { start(false) },
            enabled = canConnect,
            modifier = Modifier.fillMaxWidth().height(50.dp),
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
    val resumable = source.resumable(task)
    val idle = !source.running && !source.restoring && !source.removing
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(task.title, Modifier.weight(1f), Color.White, fontSize = WaveStyle.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${task.percent}%", color = Orange, fontSize = 13.sp)
        }
        if (task.error == null || task.percent > 0) {
            LinearProgressIndicator(progress = { task.percent / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp),
                color = Orange, trackColor = PanelLine, drawStopIndicator = {})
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
        if (resumable && task.error != null && (source.offline || task.error != R.string.download_paused)) {
            Text(stringResource(task.error), color = Muted, fontSize = 14.sp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val context = LocalContext.current
            val received = Formatter.formatShortFileSize(context, task.received)
            val size = task.total?.let { "$received / ${Formatter.formatShortFileSize(context, it)}" } ?: received
            Text(size, Modifier.weight(1f), Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!source.offline) {
                TextButton(
                    modifier = Modifier.testTag("download-action-${task.id}"),
                    enabled = task.error == null || idle,
                    onClick = {
                        when {
                            task.error == null -> source.pause()
                            resumable -> begin { source.retry(task) }
                            else -> connect()
                        }
                    },
                ) {
                    Text(stringResource(if (resumable) { action } else { R.string.connect }))
                }
            }
            if (task.error != null) {
                RoundIcon(R.drawable.ic_trash, R.string.discard, idle) { confirm = true }
            }
        }
        if (idle && resumable && task.error == R.string.download_paused) {
            val paused = source.downloads.filter { it.error == R.string.download_paused && source.resumable(it) }
            if (paused.size > 1 && paused.first().id == task.id) {
                TextButton(onClick = { begin { source.resumeAll() } }) { Text(stringResource(R.string.resume_all)) }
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
