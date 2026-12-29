package dev.waveflow.android

import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var videoName by mutableStateOf("")
    private var failed by mutableStateOf(false)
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
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Orange, onPrimary = Ink, surface = Panel, background = Ink,
                onSurface = Color.White, onSurfaceVariant = Muted,
                inverseSurface = Color(0xFF302F36), inverseOnSurface = Color.White, inversePrimary = Orange,
            )) {
                val active = player
                val libraryLayer = if (active == null) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.clearAndSetSemantics {}.layout { _, _ -> layout(0, 0) {} }
                }
                Box(libraryLayer) {
                    LibraryScreen(
                        videos, failed, opening && !startingPlayer, source,
                        visible = active == null,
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
                    val next = episode?.next(videos) ?: following?.copy
                    key(active) {
                        LaunchedEffect(active.ready) {
                            if (active.ready) {
                                source.noteSeason(active.season)
                            }
                        }
                        val confirm = rememberTransferAction(playing = true)
                        val onlineNext: (() -> Unit)? = if (following != null && next == null && !source.offline) {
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
                                        row.entry.detail.removePrefix("#").toIntOrNull()) {
                                        if (row.copy != null) {
                                            leavePlayback(row.copy)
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
                                        QueueEntry(video.title, video.uri == active.uri, true, video.episode?.number) {
                                            leavePlayback(video)
                                        }
                                    }
                            }
                        }
                        Playback(active, window, videoName, { leavePlayback() }, episode, next, { leavePlayback(it) }, openTracks, onlineNext, queue) {
                            retryStream(active, it)
                        }
                    }
                }
                var waiting by remember { mutableStateOf(false) }
                LaunchedEffect(startingPlayer) {
                    if (startingPlayer) {
                        delay(190)
                    }
                    waiting = startingPlayer
                }
                BackHandler(enabled = startingPlayer, onBack = ::cancelStart)
                if (startingPlayer) {
                    Box(Modifier.fillMaxSize().pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    })
                }
                AnimatedVisibility(waiting || active?.closing == true, enter = fadeIn(tween(120)), exit = fadeOut(tween(170))) {
                    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                        if (startingPlayer) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                TextButton(onClick = ::cancelStart) { Text(stringResource(R.string.cancel)) }
                            }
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
    private fun open(video: Video, tracks: Boolean = false) = launchPlayer(video.title, tracks) {
        val file = contentResolver.openFileDescriptor(video.uri, "r") ?: throw IOException()
        try {
            if (video.downloaded && !library.validSize(video.uri.toString(), file.statSize)) {
                throw IOException()
            }
            LocalPlayer(applicationContext, video.uri, file, library.captions.files(video.uri))
        } catch (failure: Exception) {
            file.close()
            throw failure
        }
    }

    /** 原片绑定到发起播放时的网络；初始化失败时释放文件和网络会话。 */
    private fun stream(movie: OnlineMovie, tracks: Boolean) = launchPlayer(movie.title, tracks) {
        val input = OnlineFile(movie, WifiTransfer(app).openSession(movie.network))
        startingStream = input
        if (!currentCoroutineContext().isActive) {
            input.close()
            currentCoroutineContext().ensureActive()
        }
        val file = input.open(applicationContext)
        try {
            LocalPlayer(applicationContext, movie.uri, file, library.captions.files(movie.uri), input, movie.resumeAt)
        } catch (failure: Exception) {
            input.close()
            file.close()
            throw failure
        }
    }

    /** 原片首段校验通过后才移交新输入；失败或取消时保留原页面，并释放未接管的文件。 */
    private suspend fun retryStream(current: LocalPlayer, approved: Network?) {
        val origin = current.origin ?: return
        val movie = source.reconnect(origin, approved)
        currentCoroutineContext().ensureActive()
        if (current !== player || current.closing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            return
        }
        val input = OnlineFile(movie, WifiTransfer(app).openSession(movie.network))
        startingStream = input
        var pending: ParcelFileDescriptor? = null
        try {
            withContext(Dispatchers.IO) { pending = input.open(applicationContext) }
            if (current === player && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                current.resumeStream(input, checkNotNull(pending))
            ) {
                pending = null
                startingStream = null
            }
        } finally {
            if (startingStream === input) {
                startingStream = null
                input.close()
            }
            pending?.close()
        }
    }

    /** 用户返回或离开应用时取消首段读取，不在过期的页面启动播放。 */
    private fun cancelStart() {
        startup?.cancel()
        startingStream?.close()
    }

    /** 本地与在线共用启动和窗口切换；播放器只在前台接收已打开的文件。 */
    private fun launchPlayer(title: String, tracks: Boolean, create: suspend () -> LocalPlayer) {
        if (opening || source.removing || player != null) {
            return
        }
        opening = true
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
                player = pending
                pending = null
                videoName = title
                if (previousRotationAnimation == null) {
                    previousRotationAnimation = window.attributes.rotationAnimation
                    window.attributes = window.attributes.apply {
                        rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE
                    }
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
        current.release {
            if (isDestroyed || player !== current) {
                return@release
            }
            player = null
            app.refreshPlayback(current.uri)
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

    /** 离开播放器才恢复旋转与系统栏，连续切集不闪回竖屏。 */
    private fun restoreWindow() {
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
    }

    /** 应用不可见时不继续播放声音。 */
    override fun onStop() {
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
        app.detach()
        player?.close()
        super.onDestroy()
    }
}
