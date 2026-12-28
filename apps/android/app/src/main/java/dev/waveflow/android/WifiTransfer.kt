package dev.waveflow.android

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.waveflow.offline.Connection
import dev.waveflow.offline.canDownload
import java.io.IOException
import java.net.Proxy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class WifiSession(private val client: OkHttpClient, private val allowed: () -> Boolean) {
    @Volatile private var stopped = false
    @Volatile private var active: Call? = null

    /** 响应头返回后仍需取消正在读取的响应体，不能只取消调度器里的请求。 */
    fun cancel() {
        stopped = true
        active?.cancel()
        client.dispatcher.cancelAll()
    }

    /** 切网后即使原网络恢复，也不能继续使用已经中止的会话。 */
    suspend fun checkNetwork() {
        currentCoroutineContext().ensureActive()
        if (stopped || !allowed()) {
            throw DownloadError(R.string.need_wifi)
        }
    }

    /** 同一会话内字幕和视频按顺序读取，每次发送前重新检查网络。 */
    suspend fun <Result> read(request: Request, consume: suspend (Response) -> Result): Result {
        val call = client.newCall(request)
        active = call
        try {
            checkNetwork()
            return call.execute().use { response -> consume(response) }
        } catch (failure: IOException) {
            checkNetwork()
            throw failure
        } finally {
            active = null
        }
    }
}

internal class WifiTransfer(private val app: WaveFlowApp) {
    private val manager = app.getSystemService(ConnectivityManager::class.java)

    /** 首次请求与网络变化都使用相同的流量规则。 */
    private fun allowed(caps: NetworkCapabilities): Boolean =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    /** 未知网络、VPN、热点计费和蜂窝都不作为可下载的 Wi-Fi。 */
    fun wifi(): Network {
        val network = manager.activeNetwork ?: throw DownloadError(R.string.need_wifi)
        val caps = manager.getNetworkCapabilities(network) ?: throw DownloadError(R.string.need_wifi)
        val connection = if (allowed(caps)) {
            Connection.UNMETERED_WIFI
        } else {
            Connection.OTHER
        }
        if (!canDownload(connection, offline = app.offline)) {
            throw DownloadError(R.string.need_wifi)
        }
        return network
    }

    /** 只有下载原片时才需要在主请求前附带字幕。 */
    suspend fun <Result> execute(
        network: Network,
        request: Request,
        prepare: suspend (WifiSession) -> Unit = {},
        consume: suspend (Response) -> Result,
    ): Result = withClient(network) { session ->
        prepare(session)
        session.read(request, consume)
    }

    /** 共享 Wi-Fi 绑定与取消生命周期，单独下载字幕时不创建视频请求。 */
    suspend fun <Result> withClient(network: Network, block: suspend (WifiSession) -> Result): Result = coroutineScope {
        val client = OkHttpClient.Builder()
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                /** 解析域名也使用已获准的 Wi-Fi，不走默认蜂窝网络。 */
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        val session = WifiSession(client) { wifi() == network }
        val callback = object : ConnectivityManager.NetworkCallback() {
            /** 原网络丢失时关闭请求，断点留待手动继续。 */
            override fun onLost(lost: Network) {
                if (lost == network) {
                    session.cancel()
                }
            }

            /** 默认网络变化或变为计费时立即阻止剩余传输。 */
            override fun onCapabilitiesChanged(current: Network, caps: NetworkCapabilities) {
                if (current != network || !allowed(caps)) {
                    session.cancel()
                }
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                session.cancel()
            }
        }
        try {
            session.checkNetwork()
            block(session)
        } finally {
            cancellation.cancel()
            manager.unregisterNetworkCallback(callback)
            client.connectionPool.evictAll()
        }
    }
}
