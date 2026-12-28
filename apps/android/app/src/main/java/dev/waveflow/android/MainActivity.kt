package dev.waveflow.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.lifecycleScope
import java.io.IOException
import kotlinx.coroutines.Dispatchers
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
    private var opening by mutableStateOf(false)

    /** 只读取持久化索引；播放器返回后恢复原页签、详情和滚动位置。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        app.attach()
        setContent {
            val picker = rememberLauncherForActivityResult(PickVideos(), ::importVideos)
            val screens = rememberSaveableStateHolder()
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Orange, onPrimary = Ink, surface = Panel, background = Ink,
                onSurface = Color.White, onSurfaceVariant = Muted,
                inverseSurface = Color(0xFF302F36), inverseOnSurface = Color.White, inversePrimary = Orange,
            )) {
                val active = player
                if (active == null) {
                    screens.SaveableStateProvider("library") {
                        LibraryScreen(
                            videos, failed, opening, source,
                            onPlay = ::open,
                            onFavorite = ::favorite,
                            onRemove = ::forget,
                            onAdd = { picker.launch(arrayOf("video/*")) },
                        )
                    }
                } else {
                    val episode = videos.find { it.uri == active.uri }?.episode
                    val next = episode?.next(videos)
                    key(active) {
                        Playback(active, videoName, ::leavePlayback, episode, next) {
                            leavePlayback()
                            open(it)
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
        failed = false
        lifecycleScope.launch {
            var descriptor: ParcelFileDescriptor? = null
            try {
                val captions = withContext(Dispatchers.IO) {
                    descriptor = contentResolver.openFileDescriptor(video.uri, "r")
                    if (video.downloaded && !library.validSize(video.uri.toString(), descriptor?.statSize ?: -1L)) {
                        throw IOException()
                    }
                    library.captions.files(video.uri)
                }
                val file = descriptor ?: throw IOException()
                player = LocalPlayer(applicationContext, video.uri, file, captions)
                descriptor = null
                videoName = video.title
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                library.capture(video.uri)
            } catch (_: IOException) {
                failed = true
            } catch (_: SecurityException) {
                failed = true
            } catch (_: IllegalArgumentException) {
                failed = true
            } finally {
                descriptor?.close()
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
    private fun leavePlayback() {
        player?.close()
        player = null
        app.refresh()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
