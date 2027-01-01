package dev.waveflow.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class WaveFlowApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setJobSchedulerJobIdRange(10_000, 19_999).build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var screens = 0
    private var startedScreens = 0
    internal val foreground get() = startedScreens > 0
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val network by lazy { mutableStateOf(connectivity.activeNetwork) }
    internal val defaultNetwork get() = network.value
    internal val offline get() = defaultNetwork == null
    internal val visible get() = screens > 0
    private val monitor = object : ConnectivityManager.NetworkCallback() {
        /** 默认网络回调按顺序交付，不在切换中同步回查可能仍指向上一条网络的系统快照。 */
        override fun onAvailable(available: Network) {
            scope.launch {
                if (network.value != available) {
                    network.value = available
                    if (visible) {
                        source.refreshHome(true)
                    }
                }
                if (foreground) {
                    source.resumePending()
                }
            }
        }

        /** 同一 Wi-Fi 从计费恢复为不计费时，继续等待中的已保存账号任务。 */
        override fun onCapabilitiesChanged(current: Network, capabilities: NetworkCapabilities) {
            scope.launch {
                if (foreground && network.value == current && capabilities.allowsDownload()) {
                    source.resumePending()
                }
            }
        }

        /** 立即撤销丢失的默认网络，忽略已被新连接替代的旧回调。 */
        override fun onLost(lost: Network) {
            scope.launch {
                if (network.value == lost) {
                    network.value = null
                    source.suspendNetwork()
                }
            }
        }
    }
    internal val preferences by lazy { PlaybackPreferences(this) }
    internal val library by lazy { VideoLibrary(this) }
    private val indexLock = Mutex()
    private var indexRevision = 0L
    internal val source by lazy { MediaSource(this, scope, library, ::refresh) }
    internal var videos by mutableStateOf(emptyList<Video>())
        private set

    /** 冷启动由下载恢复流程加载一次本机索引，页面重建直接复用内存快照。 */
    internal fun attach() {
        screens++
        if (screens == 1) {
            network.value = connectivity.activeNetwork
            connectivity.registerDefaultNetworkCallback(monitor)
            source.refreshHome()
        }
    }

    internal fun screenStarted() {
        startedScreens++
        if (startedScreens == 1) {
            source.resumePending()
        }
    }

    internal fun screenStopped() {
        startedScreens--
    }

    /** 最后一个页面退出时，正在执行的系统任务仍可使用当前内存会话。 */
    internal fun detach() {
        screens--
        if (screens == 0) {
            connectivity.unregisterNetworkCallback(monitor)
            source.catalog.close()
        }
        releaseIfIdle()
    }

    /** 最后一笔传输和页面都已退出才释放认证会话。 */
    internal fun releaseIfIdle() {
        if (screens == 0 && !source.running) {
            source.disconnect()
        }
    }

    internal var playbackRevision by mutableIntStateOf(0)
        private set

    /** 只替换仍在片库里的单条记录，不让旧详情覆盖后来的更改。 */
    private fun updateVideo(uri: Uri, change: (Video) -> Video) {
        val index = videos.indexOfFirst { it.uri == uri }
        if (index < 0) {
            return
        }
        val old = videos[index]
        val updated = change(old)
        if (old != updated) {
            indexRevision++
            videos = videos.toMutableList().apply { set(index, updated) }
        }
    }

    /** 收藏只更新当前条目，不重新解析整份片库。 */
    internal fun favorite(video: Video) {
        updateVideo(video.uri) { current ->
            library.favorite(current)
            current.copy(favorite = !current.favorite)
        }
    }

    /** 播放结束只替换对应记录，已经移除的副本不重新入库。 */
    internal fun refreshPlayback(uri: Uri) {
        playbackRevision++
        updateVideo(uri, library::playbackSnapshot)
    }

    /** 串行在后台构建索引；期间若有收藏或断点变化，丢弃旧快照后重读。 */
    internal suspend fun refresh() = withContext(Dispatchers.Main.immediate) {
        indexLock.withLock {
            while (true) {
                val revision = indexRevision
                val snapshot = withContext(Dispatchers.IO) { library.videos() }
                if (revision == indexRevision) {
                    videos = snapshot
                    break
                }
            }
        }
    }
}
