package dev.waveflow.android

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class WaveFlowApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setJobSchedulerJobIdRange(10_000, 19_999).build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var screens = 0
    private val settings by lazy { getSharedPreferences("network_policy", Context.MODE_PRIVATE) }
    private val offlineMode by lazy { mutableStateOf(settings.getBoolean("offline", false)) }
    internal val offline get() = offlineMode.value
    internal val library by lazy { VideoLibrary(this) }
    internal val source by lazy { MediaSource(this, scope, library, ::refresh) }
    internal var videos by mutableStateOf(emptyList<Video>())
        private set

    /** 先关闭所有网络入口再释放会话；恢复在线只解除限制。 */
    internal fun setOffline(enabled: Boolean) {
        if (offline == enabled) {
            return
        }
        offlineMode.value = enabled
        settings.edit { putBoolean("offline", enabled) }
        if (enabled) {
            source.disconnect()
        }
    }

    /** 页面重新出现时只刷新本地索引，不启动登录或恢复传输。 */
    internal fun attach() {
        screens++
        refresh()
    }

    /** 最后一个页面退出时，正在执行的系统任务仍可使用当前内存会话。 */
    internal fun detach() {
        screens--
        releaseIfIdle()
    }

    /** 最后一笔传输和页面都已退出才释放认证会话。 */
    internal fun releaseIfIdle() {
        if (screens == 0 && !source.running) {
            source.disconnect()
        }
    }

    /** 播放结束只替换对应记录，已经移除的副本不重新入库。 */
    internal fun refreshPlayback(uri: Uri) {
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
