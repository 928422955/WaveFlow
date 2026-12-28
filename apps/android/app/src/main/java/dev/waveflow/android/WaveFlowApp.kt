package dev.waveflow.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class WaveFlowApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setJobSchedulerJobIdRange(10_000, 19_999).build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var screens = 0
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val network by lazy { mutableStateOf(connectivity.activeNetwork) }
    internal val offline get() = network.value == null
    internal val visible get() = screens > 0
    private val monitor = object : ConnectivityManager.NetworkCallback() {
        /** 恢复网络后重新拉取片架，不恢复传输或播放。 */
        override fun onAvailable(available: Network) {
            scope.launch {
                if (network.value != available && connectivity.activeNetwork == available) {
                    network.value = available
                    source.refreshHome(true)
                }
            }
        }

        /** 只有系统确实没有可用网络时才回落到本机内容。 */
        override fun onLost(lost: Network) {
            scope.launch {
                if (network.value == lost && connectivity.activeNetwork == null) {
                    network.value = null
                    source.disconnect()
                    source.catalog.close()
                }
            }
        }
    }
    internal val library by lazy { VideoLibrary(this) }
    internal val source by lazy { MediaSource(this, scope, library, ::refresh) }
    internal var videos by mutableStateOf(emptyList<Video>())
        private set

    /** 先展示本机索引，已保存的片架独立刷新。 */
    internal fun attach() {
        screens++
        refresh()
        if (screens == 1) {
            network.value = connectivity.activeNetwork
            connectivity.registerDefaultNetworkCallback(monitor)
            source.refreshHome()
        }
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

    internal var playbackRevision by mutableStateOf(0)
        private set

    /** 播放结束只替换对应记录，已经移除的副本不重新入库。 */
    internal fun refreshPlayback(uri: Uri) {
        playbackRevision++
        val index = videos.indexOfFirst { it.uri == uri }
        if (index < 0) {
            return
        }
        val old = videos[index]
        val updated = library.playbackSnapshot(old)
        if (old != updated) {
            videos = videos.toMutableList().apply { set(index, updated) }
        }
    }

    /** 统一同步下载、导入和移除后的本机索引。 */
    internal fun refresh() {
        videos = library.videos()
    }
}
