package dev.waveflow.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

internal class SourceProgress(
    private val source: MediaSource,
    private val app: WaveFlowApp,
    private val library: VideoLibrary,
    private val scope: CoroutineScope,
    private val transport: WifiTransfer,
) {
    private val offline get() = app.offline
    private val catalog get() = source.catalog
    private val owner get() = source.owner
    private val session get() = source.session
    private val mediaServer get() = source.mediaServer
    private val syncLock = Mutex()
    var syncRemaining by mutableStateOf<Int?>(null)
        private set

    fun observe() {
        scope.launch {
            snapshotFlow {
                if (!app.preferences.sync || offline || source.restoring) {
                    null
                } else {
                    Triple(app.playbackRevision, app.defaultNetwork, progressAccounts())
                }
            }.conflate().collect { state ->
                val (_, network, available) = state ?: return@collect
                for ((identity, connection) in available) {
                    if (network != app.defaultNetwork) {
                        return@collect
                    }
                    try {
                        submitProgress(identity, connection, automatic = true)
                    } catch (_: IOException) {
                        ensureActive()
                    } catch (_: MediaException) {
                        ensureActive()
                    } catch (_: IllegalStateException) {
                        ensureActive()
                    } catch (_: SecurityException) {
                        ensureActive()
                    }
                }
            }
        }
    }

    fun reset() {
        syncRemaining = null
    }

    /** 入口只统计当前来源的本地改动，不因打开页面而访问服务器。 */
    fun pendingCount(): Int {
        if (!mediaServer) {
            return 0
        }
        val identity = owner ?: return 0
        return library.pending(app.videos, identity).size
    }

    /** 同账号优先用当前会话，其他已登录账号只使用自己片架的连接。 */
    private fun progressAccounts(): Map<String, MediaLibrary> = buildMap {
        for (feed in catalog.feeds) {
            val identity = feed.owner ?: continue
            val connection = feed.connection ?: continue
            put(identity, connection)
        }
        val active = session
        val identity = owner
        if (mediaServer && active != null && identity != null) {
            put(identity, active)
        }
    }

    /** 单集缺失或换版只保留该条；账号或网络失效中止整批，回读成功才确认对应修订。 */
    private suspend fun submitProgress(identity: String, connection: MediaLibrary, automatic: Boolean) {
        syncLock.withLock {
            val videos = app.videos
            val queue = withContext(Dispatchers.Default) { library.pending(videos, identity) }
            if (queue.isEmpty()) {
                return
            }
            val network = transport.currentNetwork()
            var changed = false
            for (pending in queue) {
                val watch = pending.watch ?: continue
                if ((automatic && !app.preferences.sync) || progressAccounts()[identity] !== connection || offline) {
                    return
                }
                if (transport.currentNetwork() != network) {
                    throw DownloadError(R.string.network_changed)
                }
                val updated = try {
                    connection.syncProgress(watch)
                } catch (_: MediaException.Missing) {
                    currentCoroutineContext().ensureActive()
                    continue
                } ?: continue
                library.acknowledge(pending, updated)
                changed = true
            }
            if (changed && !offline && app.visible) {
                catalog.feeds.firstOrNull { it.owner == identity }?.refresh(scope, force = true)
            }
            if (identity == owner) {
                syncRemaining = pendingCount()
            }
        }
    }

    /** 默认手动合并当前账号；自动模式也保留手动重试入口。 */
    fun syncProgress() {
        if (!mediaServer) {
            return
        }
        val connection = session ?: return
        val identity = owner ?: return
        syncRemaining = null
        source.request { submitProgress(identity, connection, automatic = false) }
    }
}
