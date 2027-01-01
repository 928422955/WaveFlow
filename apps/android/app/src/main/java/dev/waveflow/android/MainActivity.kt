package dev.waveflow.android

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.StreamOutput
import uniffi.waveflow_mobile.StreamQuality
import kotlinx.coroutines.withContext

private class PickVideos : ActivityResultContracts.OpenMultipleDocuments() {
    /** 限制选择器只返回本地可用的视频，避免打开云端文件产生隐式下载。 */
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

class MainActivity : ComponentActivity() {
    private val app get() = application as WaveFlowApp
    private val library get() = app.library
    private val source get() = app.source
    private val videos get() = app.videos
    private var player by mutableStateOf<LocalPlayer?>(null)
    internal var pipAllowed = false
    internal val sleep = SleepTimer()
    internal var miniature by mutableStateOf(false)
        private set
    private var openTracks = false
    private var backgroundAt = 0L
    private var previousRotationAnimation: Int? = null
    private val playbackDisplay = PlaybackDisplay(this)
    private var videoName by mutableStateOf("")
    private var failed by mutableStateOf(false)
    private data class PlayerChange(val original: LocalPlayer, val paused: Boolean)
    private var change: PlayerChange? = null
    private var frozen = false
    private var launchArt: ImageBitmap? = null
    private var launchTime = 0L
    private var presented by mutableStateOf(false)
    private var startingPlayer by mutableStateOf(false)
    private var startup: Job? = null
    @Volatile private var startingStream: OnlineFile? = null
    private var opening by mutableStateOf(false)

    /** 只读取持久化索引；播放器返回后恢复原页签、详情和滚动位置。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        app.attach()
        setContent {
            val picker = rememberLauncherForActivityResult(PickVideos(), ::importVideos)
            MaterialTheme(colorScheme = WaveStyle.colors) {
                val active = player
                val betweenEpisodes = startingPlayer && previousRotationAnimation != null
                val showLibrary = active == null && !betweenEpisodes
                val libraryLayer = if (showLibrary) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.clearAndSetSemantics {}.layout { _, _ -> layout(0, 0) {} }
                }
                Box(libraryLayer) {
                    LibraryScreen(
                        videos, failed, opening && !startingPlayer, source,
                        visible = showLibrary,
                        playVideo = ::open,
                        onStream = ::stream,
                        onFavorite = app::favorite,
                        onRemove = ::forget,
                        onAdd = { picker.launch(arrayOf("video/*")) },
                    )
                }
                if (active != null) {
                    val episode = videos.find { it.uri == active.uri }?.episode
                    val following = remember(active, source.folder, videos) { source.following(active.origin) }
                    val candidate = episode?.next(videos) ?: following?.copy
                    key(active) {
                        var checked by remember(candidate) { mutableStateOf<CopyCheck?>(null) }
                        LaunchedEffect(candidate, active.completed) {
                            if (candidate != null) {
                                checked = withContext(Dispatchers.IO) { library.inspect(candidate) }
                            }
                        }
                        val next = candidate?.takeIf { checked != null && checked?.issue == null }
                        val scope = rememberCoroutineScope()
                        val playLocal: (Video) -> Unit = { video ->
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { library.inspect(video) }
                                if (player !== active || active.closing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                    return@launch
                                }
                                if (video == candidate) {
                                    checked = result
                                }
                                if (result.issue != null) {
                                    Toast.makeText(this@MainActivity, result.issue, Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                leavePlayback(video)
                            }
                        }
                        LaunchedEffect(active.ready, presented) {
                            if (active.ready && presented) {
                                source.noteSeason(active.season)
                                active.origin?.let(source.catalog::notePlayback)
                            }
                        }
                        val confirm = rememberTransferAction(playing = true)
                        val onlineNext: (() -> Unit)? = if (following != null && candidate == null && !source.offline) {
                            {
                                confirm { network ->
                                    source.playEpisode(following.entry, network) { movie ->
                                        if (player === active && !active.closing) {
                                            leavePlayback(online = movie)
                                        }
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        val queue = remember(active, videos, source.folder, source.offline) {
                            val season = active.season
                            val remote = source.folder?.takeIf { following != null || source.sameSeason(active.origin) }
                            when {
                                season == null -> emptyList()
                                remote != null && !source.offline -> source.episodeStates(remote).map { row ->
                                    QueueEntry(row.entry.detail + "  " + row.entry.name,
                                        row.entry.key == active.origin?.entry?.key, row.copy != null,
                                        row.entry.detail.removePrefix("#").toIntOrNull(),
                                        EpisodePreview(row.entry.overview, row.position, row.duration, row.finished,
                                            row.copy) { source.previewArt(row.entry, null)?.asImageBitmap() }) {
                                        if (row.copy != null) {
                                                playLocal(row.copy)
                                        } else {
                                            confirm { network ->
                                                source.playEpisode(row.entry, network) { movie ->
                                                    if (player === active && !active.closing) { leavePlayback(online = movie) }
                                                }
                                            }
                                        }
                                    }
                                }
                                else -> videos.filter { it.downloaded && it.episode?.season == season }
                                    .sortedBy { it.episode?.number }.map { video ->
                                        QueueEntry(video.title, video.uri == active.uri, true, video.episode?.number,
                                            EpisodePreview(video.info.overview, video.position, video.duration, video.finished, video)) {
                                            playLocal(video)
                                        }
                                    }
                            }
                        }
                        LaunchedEffect(active, active.failed, presented) {
                            if (change != null && !presented) {
                                if (!active.failed) {
                                    delay(12_000)
                                }
                                settleChange(active, false)
                            }
                        }
                        Playback(active, window, videoName, { leavePlayback() }, episode, next, playLocal, openTracks,
                            onlineNext, queue, nextUnavailable = checked?.issue != null,
                            launchArt = launchArt, onPresented = { settleChange(active, true); presented = true },
                            switchVersion = { switchVersion(active, it) },
                            retry = { approved, wifi -> retryStream(active, approved, wifi) },
                            loadStreamQualities = { loadStreamQualities(active) },
                            switchStream = { switchStreamQuality(active, it) })
                    }
                }
                val awaitingFrame = startingPlayer || (active != null && !presented && !active.failed &&
                    !active.completed && !active.closing && !miniature)
                var waiting by remember(launchTime) { mutableStateOf(false) }
                LaunchedEffect(awaitingFrame, launchTime) {
                    if (awaitingFrame) {
                        delay((450L - (SystemClock.elapsedRealtime() - launchTime)).coerceAtLeast(0L))
                        waiting = true
                    }
                }
                BackHandler(enabled = startingPlayer, onBack = ::cancelStart)
                AnimatedVisibility(
                    visible = awaitingFrame, enter = EnterTransition.None,
                    exit = if (presented && active != null && !miniature) { fadeOut(tween(160)) } else { ExitTransition.None },
                ) {
                    PlaybackCover(launchArt, frozen)
                }
                if (awaitingFrame) {
                    Box(Modifier.fillMaxSize().pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    })
                }
                if (waiting && awaitingFrame) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Row(Modifier.background(Panel.copy(alpha = 0.94f), CircleShape).padding(start = 16.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            TextButton(onClick = {
                                if (startingPlayer) { cancelStart() } else { leavePlayback() }
                            }) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                }
            }
        }
    }

    /** 单选直接播放，多选保留每项独立授权；单个文件失败不取消其余导入。 */
    private fun importVideos(uris: List<Uri>) {
        if (opening || uris.isEmpty()) {
            return
        }
        opening = true
        failed = false
        lifecycleScope.launch {
            try {
                for (uri in uris.distinct()) {
                    try {
                        library.register(uri, getString(R.string.local_video))
                        library.capture(uri)
                    } catch (_: IOException) {
                        failed = true
                    } catch (_: SecurityException) {
                        failed = true
                    } catch (_: IllegalArgumentException) {
                        failed = true
                    }
                }
                app.refresh()
            } finally {
                opening = false
            }
            if (uris.size == 1 && !failed) {
                videos.firstOrNull { it.uri == uris.first() }?.let(::open)
            }
        }
    }

    /** 只打开本机文档或已下载副本，授权失效时不回源。 */
    private fun open(video: Video, tracks: Boolean = false) = launchPlayer(video.title, tracks, video.launchImage()) {
        val file = contentResolver.openFileDescriptor(video.uri, "r") ?: throw IOException()
        try {
            if (video.downloaded && (!library.validSize(video.uri.toString(), file.statSize) || library.inspect(video).issue != null)) {
                throw IOException()
            }
            LocalPlayer(applicationContext, video.uri, file, library.captions.files(video.uri))
        } catch (failure: Exception) {
            file.close()
            throw failure
        }
    }

    /** 原片绑定到发起播放时的网络；初始化失败时释放文件和网络会话。 */
    private fun stream(movie: OnlineMovie, tracks: Boolean) = launchPlayer(movie.title, tracks,
        movie.origin?.let { origin ->
            val show = source.folder?.show?.takeIf { source.sameSeason(origin) }
            (source.posters.peek(origin.owner, origin.entry) ?: show?.let { source.posters.peek(origin.owner, it) })
                ?.asImageBitmap()
        },
    ) {
        val input = OnlineFile(movie, WifiTransfer(app).openSession(movie.network))
        startingStream = input
        if (!currentCoroutineContext().isActive) {
            input.close()
            currentCoroutineContext().ensureActive()
        }
        openOriginal(app, movie, input)
    }

    /** 按原账号和本次播放的网络校验目标版本，首段可读后才交接画面。 */
    private suspend fun switchVersion(current: LocalPlayer, version: Original) {
        val origin = current.origin ?: return
        val network = current.streamNetwork ?: return
        if (version !in origin.versions || version.id == origin.version.id || current !== player || current.closing) {
            return
        }
        val transfer = WifiTransfer(app)
        if (transfer.streamNetwork(network) != network) {
            throw DownloadError(R.string.network_changed)
        }
        val start = SystemClock.elapsedRealtime()
        if (change != null || startingStream != null) { return }
        val movie = source.reconnect(origin.copy(version = version), network)
        if (movie.network != network || current !== player || current.closing) {
            throw DownloadError(R.string.network_changed)
        }
        val input = OnlineFile(movie, transfer.openSession(network))
        startingStream = input
        var pending: LocalPlayer? = null
        var transferred = false
        try {
            withContext(Dispatchers.IO) { input.preparePlayback() }
            val handoff = VersionHandoff(current.seconds, current.duration, current.paused, current.speed,
                current.quality, current.statistics)
            withContext(Dispatchers.IO) {
                pending = LocalPlayer(applicationContext, movie.uri, null,
                    library.captions.files(movie.uri), input, handoff = handoff)
            }
            if (player !== current || current.closing || current.completed || current.failed ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || transfer.streamNetwork(network) != network) {
                return
            }
            transferred = handOver(current, checkNotNull(pending), start, network)
        } finally {
            if (startingStream === input) {
                startingStream = null
            }
            if (!transferred) {
                pending?.close() ?: input.close()
            }
        }
    }

    /** 原片首段校验通过后才移交新输入；失败或取消时保留原页面，并释放未接管的文件。 */
    private suspend fun handOver(current: LocalPlayer, next: LocalPlayer, start: Long, network: Network): Boolean {
        val frame = current.transitionFrame()?.asImageBitmap()
        if (player !== current || current.closing || change != null || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || app.defaultNetwork != network) {
            return false
        }
        next.measureStartup(start)
        if (!current.failed) {
            change = PlayerChange(current, current.paused)
            next.awaitingPicture = true
            current.pause()
        } else {
            stopTranscode(current)
            current.close()
        }
        launchArt = frame ?: launchArt
        frozen = frame != null
        launchTime = start
        presented = false
        openTracks = false
        player = next
        return true
    }

    private fun settleChange(active: LocalPlayer, success: Boolean) {
        val pending = change ?: return
        if (active !== player) {
            return
        }
        change = null
        if (success) {
            stopTranscode(pending.original)
            pending.original.finishSwitch()
            return
        }
        stopTranscode(active)
        active.finishSwitch()
        player = pending.original
        presented = true
        if (!pending.paused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            pending.original.toggle()
        }
        Toast.makeText(this, R.string.quality_failed, Toast.LENGTH_SHORT).show()
    }

    private fun stopTranscode(target: LocalPlayer) {
        val id = target.transcodeId ?: return
        val owner = target.origin?.owner ?: return
        source.connectionFor(owner)?.stopTranscode(id)
    }

    private suspend fun loadStreamQualities(current: LocalPlayer): List<StreamQuality> {
        val origin = current.origin ?: return emptyList()
        if (!origin.fnos || origin.trailer) {
            return emptyList()
        }
        val connection = source.connectionFor(origin.owner) ?: throw DownloadError(R.string.server_expired)
        try {
            return connection.streamQualities(origin.entry.key, origin.version.id)
        } catch (failure: MediaException) {
            throw DownloadError(failure.label())
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            throw DownloadError(R.string.server_expired)
        }
    }

    private fun streamOutput(current: LocalPlayer): StreamOutput {
        current.sourceOutput?.let { return it }
        val audioTracks = current.audio.filterNot { it.external }
        val audioOrdinal = audioTracks.indexOfFirst { it.selected }.coerceAtLeast(0)
        val audioTrack = audioTracks.getOrNull(audioOrdinal)
        val subtitleTracks = current.subtitles.filterNot { it.external }
        val selectedSubtitle = current.subtitles.firstOrNull { it.selected && !it.external }
        val subtitleOrdinal = selectedSubtitle?.let { track -> subtitleTracks.indexOf(track).coerceAtLeast(0) } ?: 0
        return StreamOutput(
            duration = current.duration.coerceAtLeast(0).toDouble(),
            audioIndex = audioTrack?.streamIndex?.takeIf { it >= 0 },
            audioOrdinal = audioOrdinal,
            subtitleIndex = selectedSubtitle?.streamIndex?.takeIf { it >= 0 },
            subtitleOrdinal = subtitleOrdinal,
            subtitleEnabled = selectedSubtitle != null,
            stereo = (audioTrack?.channels ?: 2) <= 2,
            sdr = !current.hdrDisplay || current.quality[QualityField.OUTPUT] != QualityChoice.AUTO,
        )
    }

    private suspend fun switchStreamQuality(
        current: LocalPlayer,
        quality: StreamQuality?,
        force: Boolean = false,
        approved: Network? = null,
    ) {
        val origin = current.origin ?: return
        if (!origin.fnos || origin.trailer || current !== player || current.closing) {
            return
        }
        if (!force && (current.failed || current.completed || quality == current.streamQuality)) {
            return
        }
        if (change != null || startingStream != null) { return }
        val pinned = current.streamNetwork ?: return
        val transfer = WifiTransfer(app)
        val network = if (force) {
            transfer.streamNetwork(approved)
        } else {
            val active = transfer.streamNetwork(pinned)
            if (active != pinned) {
                throw DownloadError(R.string.network_changed)
            }
            pinned
        }
        val connection = source.connectionFor(origin.owner) ?: throw DownloadError(R.string.server_expired)
        val start = SystemClock.elapsedRealtime()
        val position = current.displaySeconds.coerceAtLeast(0).let { seconds ->
            if (current.duration > 0) {
                seconds.coerceAtMost((current.duration - 1).coerceAtLeast(0))
            } else {
                seconds
            }
        }
        val handoff = VersionHandoff(
            position, current.duration, current.paused, current.speed,
            current.quality, current.statistics, preserve = true,
        )
        val movie = source.reconnect(origin, network)
        if (movie.network != network || current !== player || current.closing ||
            (!force && (current.completed || current.failed))) {
            throw DownloadError(R.string.network_changed)
        }
        val input = OnlineFile(movie, transfer.openSession(network))
        startingStream = input
        val oldId = current.transcodeId
        var newId: String? = null
        var pending: LocalPlayer? = null
        var transferred = false
        try {
            if (quality != null) {
                val id = UUID.randomUUID().toString()
                newId = id
                val output = streamOutput(current)
                val stream = try {
                    if (oldId != null) {
                        connection.changeTranscode(id, oldId, origin.entry.key, origin.version.id,
                            quality, position.toLong(), output)
                    } else {
                        connection.startTranscode(id, origin.entry.key, origin.version.id,
                            quality, position.toLong(), output)
                    }
                } catch (failure: Throwable) {
                    connection.stopTranscode(id)
                    throw failure
                }
                withContext(Dispatchers.IO) {
                    pending = LocalPlayer(applicationContext, movie.uri, null,
                        library.captions.files(movie.uri), input, handoff = handoff,
                        streamUrl = stream.address, transcodeId = stream.id, streamQuality = quality,
                        sourceOutput = output)
                }
            } else {
                withContext(Dispatchers.IO) {
                    input.preparePlayback()
                    pending = LocalPlayer(applicationContext, movie.uri, null,
                        library.captions.files(movie.uri), input, handoff = handoff)
                }
            }
            val invalid = player !== current || current.closing ||
                (!force && (current.completed || current.failed)) ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                transfer.streamNetwork(network) != network
            if (invalid) {
                return
            }
            transferred = handOver(current, checkNotNull(pending), start, network)
        } catch (failure: MediaException) {
            throw DownloadError(failure.label())
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            throw DownloadError(R.string.server_expired)
        } finally {
            if (startingStream === input) {
                startingStream = null
            }
            if (!transferred) {
                newId?.let(connection::stopTranscode)
                pending?.close() ?: input.close()
            }
        }
    }

    private suspend fun retryStream(current: LocalPlayer, approved: Network?, wifi: Network?) {
        val quality = current.streamQuality
        if (current.transcodeId != null && quality != null) {
            switchStreamQuality(current, quality, force = true, approved = approved)
            return
        }
        val origin = current.origin ?: return
        val movie = source.reconnect(origin, approved)
        currentCoroutineContext().ensureActive()
        if (current !== player || current.closing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            return
        }
        val transfer = WifiTransfer(app)
        val session = if (wifi == null) {
            transfer.openSession(movie.network)
        } else {
            if (wifi != movie.network || wifi != transfer.downloadNetwork() || current.paused) { return }
            transfer.openSession(wifi, permitted = { it.allowsDownload() })
        }
        val input = OnlineFile(movie, session)
        startingStream = input
        try {
            withContext(Dispatchers.IO) { input.preparePlayback() }
            if (current === player && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                current.resumeStream(input)
            ) {
                startingStream = null
            }
        } finally {
            if (startingStream === input) {
                startingStream = null
                input.close()
            }
        }
    }

    /** 用户返回或离开应用时取消首段读取，不在过期的页面启动播放。 */
    private fun cancelStart() {
        startup?.cancel()
        startingStream?.close()
    }

    /** 本地与在线共用启动和窗口切换；播放器只在前台接收已打开的文件。 */
    private fun launchPlayer(title: String, tracks: Boolean, art: ImageBitmap?, create: suspend () -> LocalPlayer) {
        if (opening || source.removing || player != null) {
            return
        }
        opening = true
        launchTime = SystemClock.elapsedRealtime()
        presented = false
        frozen = false
        launchArt = art
        startingPlayer = true
        failed = false
        startup = lifecycleScope.launch {
            var pending: LocalPlayer? = null
            try {
                withContext(Dispatchers.IO) {
                    pending = create()
                }
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@launch
                }
                openTracks = tracks
                pending?.measureStartup(launchTime)
                player = pending
                pending = null
                videoName = title
                if (previousRotationAnimation == null) {
                    previousRotationAnimation = window.attributes.rotationAnimation
                    window.attributes = window.attributes.apply {
                        rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE
                    }
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            } catch (failure: DownloadError) {
                ensureActive()
                Toast.makeText(this@MainActivity, failure.label, Toast.LENGTH_SHORT).show()
            } catch (_: IOException) {
                ensureActive()
                Toast.makeText(this@MainActivity, R.string.cannot_open, Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                ensureActive()
                Toast.makeText(this@MainActivity, R.string.local_permission, Toast.LENGTH_SHORT).show()
            } catch (_: IllegalArgumentException) {
                ensureActive()
                Toast.makeText(this@MainActivity, R.string.cannot_open, Toast.LENGTH_SHORT).show()
            } finally {
                startingStream = null
                pending?.close()
                if (player == null && !isDestroyed) {
                    launchArt = null
                    restoreWindow()
                }
                startingPlayer = false
                opening = false
            }
        }
    }

    /** 移除索引后刷新片库，不删除用户视频。 */
    private fun forget(video: Video) {
        if (opening) {
            return
        }
        if (video.downloaded) {
            source.removeCopies(listOf(video))
            return
        }
        opening = true
        lifecycleScope.launch {
            try {
                library.forget(video)
                app.refresh()
                failed = false
            } catch (_: IOException) {
                failed = true
            } finally {
                opening = false
            }
        }
    }

    /** 退出播放后读取最新断点，恢复系统息屏策略。 */
    private fun leavePlayback(next: Video? = null, online: OnlineMovie? = null) {
        val current = player ?: return
        startingStream?.close()
        settleChange(current, true)
        current.release {
            stopTranscode(current)
            if (isDestroyed || player !== current) {
                return@release
            }
            player = null
            launchArt = null
            app.refreshPlayback(current.uri)
            if (current.verifiedEnd && next == null && online == null && !source.sameSeason(current.origin)) {
                current.origin?.let(source.catalog::completed)
            }
            if (online != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                stream(online, false)
                return@release
            }
            if (next != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                open(next)
                return@release
            }
            restoreWindow()
        }
    }

    internal fun syncDisplayMode(fps: Double?, enabled: Boolean) {
        player?.let { playbackDisplay.sync(it, fps, enabled) }
    }
    /** 离开播放器才恢复旋转与系统栏，连续切集不闪回竖屏。 */
    private fun restoreWindow() {
        playbackDisplay.restore(player)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            show(WindowInsetsCompat.Type.systemBars())
        }
        sleep.set(0)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        previousRotationAnimation?.let { previous ->
            window.attributes = window.attributes.apply { rotationAnimation = previous }
            previousRotationAnimation = null
        }
    }

    /** 小窗沿用原播放器，只切换控件可见性，避免重建解码器。 */
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        miniature = isInPictureInPictureMode
    }

    /** 旧系统没有自动进入能力，使用同一播放状态判断。 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && pipAllowed && player?.paused == false) {
            runCatching { enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build()) }
        }
    }

    /** 从后台返回才重新取已登录片架的续播状态，短暂切窗和小窗不反复刷新。 */
    override fun onStart() {
        super.onStart()
        if (backgroundAt != 0L && SystemClock.elapsedRealtime() - backgroundAt >= 15_000 &&
            app.preferences.sync && player == null
        ) {
            source.refreshHome(reload = true)
        }
        backgroundAt = 0L
        app.screenStarted()
    }

    /** 应用不可见时不继续播放声音。 */
    override fun onStop() {
        app.screenStopped()
        backgroundAt = SystemClock.elapsedRealtime()
        cancelStart()
        player?.let { current ->
            current.pause()
            app.refreshPlayback(current.uri)
        }
        super.onStop()
    }

    /** 页面销毁时释放尚未退出的播放器。 */
    override fun onDestroy() {
        player?.let { settleChange(it, true) }
        app.detach()
        player?.let { current ->
            stopTranscode(current)
            current.close()
        }
        super.onDestroy()
    }
}
