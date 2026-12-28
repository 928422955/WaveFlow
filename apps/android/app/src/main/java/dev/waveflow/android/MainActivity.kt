package dev.waveflow.android

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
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
import kotlinx.coroutines.delay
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
    private var videoName by mutableStateOf("")
    private var failed by mutableStateOf(false)
    private var startingPlayer by mutableStateOf(false)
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
                        onPlay = ::open,
                        onFavorite = ::favorite,
                        onRemove = ::forget,
                        onAdd = { picker.launch(arrayOf("video/*")) },
                    )
                }
                if (active != null) {
                    val episode = videos.find { it.uri == active.uri }?.episode
                    val next = episode?.next(videos)
                    key(active) {
                        Playback(active, window, videoName, { leavePlayback() }, episode, next, ::leavePlayback)
                    }
                }
                var waiting by remember { mutableStateOf(false) }
                LaunchedEffect(startingPlayer) {
                    if (startingPlayer) {
                        delay(190)
                    }
                    waiting = startingPlayer
                }
                AnimatedVisibility(waiting || active?.closing == true, enter = fadeIn(tween(120)), exit = fadeOut(tween(170))) {
                    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                        if (startingPlayer) {
                            CircularProgressIndicator()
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
    private fun open(video: Video) {
        if (opening || source.removing || player != null) {
            return
        }
        opening = true
        startingPlayer = true
        failed = false
        lifecycleScope.launch {
            var pending: LocalPlayer? = null
            try {
                withContext(Dispatchers.IO) {
                    val file = contentResolver.openFileDescriptor(video.uri, "r") ?: throw IOException()
                    try {
                        if (video.downloaded && !library.validSize(video.uri.toString(), file.statSize)) {
                            throw IOException()
                        }
                        pending = LocalPlayer(applicationContext, video.uri, file, library.captions.files(video.uri))
                    } finally {
                        if (pending == null) {
                            file.close()
                        }
                    }
                }
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@launch
                }
                player = pending
                pending = null
                videoName = video.title
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            } catch (_: IOException) {
                failed = true
            } catch (_: SecurityException) {
                failed = true
            } catch (_: IllegalArgumentException) {
                failed = true
            } finally {
                pending?.close()
                if (player == null && !isDestroyed) {
                    restoreWindow()
                }
                startingPlayer = false
                opening = false
            }
        }
    }

    /** 立即同步首页与详情中的收藏标记。 */
    private fun favorite(video: Video) {
        library.favorite(video)
        app.refresh()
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
    private fun leavePlayback(next: Video? = null) {
        val current = player ?: return
        current.release {
            if (isDestroyed || player !== current) {
                return@release
            }
            player = null
            app.refreshPlayback(current.uri)
            if (next != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                open(next)
                return@release
            }
            restoreWindow()
        }
    }

    /** 离开播放器才恢复旋转与系统栏，连续切集不闪回竖屏。 */
    private fun restoreWindow() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            show(WindowInsetsCompat.Type.systemBars())
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /** 应用不可见时不继续播放声音。 */
    override fun onStop() {
        player?.pause()
        super.onStop()
    }

    /** 页面销毁时释放尚未退出的播放器。 */
    override fun onDestroy() {
        app.detach()
        player?.close()
        super.onDestroy()
    }
}
