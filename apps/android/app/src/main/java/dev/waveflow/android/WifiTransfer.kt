package dev.waveflow.android

import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import dev.waveflow.offline.canDownload
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** 系统未明确声明免费时，不把非蜂窝网络推断为可下载网络。 */
internal fun NetworkCapabilities.allowsDownload(): Boolean = canDownload(
    wifi = hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    unmetered = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    cellular = hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    offline = false,
)

private const val LOCAL_MEDIA_HOST = "media.waveflow.invalid"

internal class WifiSession(
    private val client: OkHttpClient,
    private val networkError: Int,
    private val allowed: () -> Boolean,
) : Closeable {
    var unregister: (() -> Unit)? = null
    @Volatile private var stopped = false
    @Volatile private var active: Call? = null
    private var pinnedHost: String? = null
    private var pinnedClient: OkHttpClient? = null

    /** 响应头返回后仍需取消正在读取的响应体，不能只取消调度器里的请求。 */
    fun cancel() {
        stopped = true
        active?.cancel()
        client.dispatcher.cancelAll()
    }

    /** 文件描述符释放或传输完成后注销网络回调，重复关闭不会重复注销。 */
    @Synchronized
    override fun close() {
        cancel()
        unregister?.invoke()
        unregister = null
        client.connectionPool.evictAll()
    }

    /** 在线读取在独立文件线程执行，保留当前请求以便退出时打断阻塞。 */
    fun cancelRange() {
        active?.cancel()
    }

    fun openRange(request: Request, current: () -> Boolean = { true }): Response {
        val call = mediaCall(request)
        active = call
        if (stopped || !allowed() || !current()) {
            throw DownloadError(networkError)
        }
        return call.execute()
    }

    /** 切网后即使原网络恢复，也不能继续使用已经中止的会话。 */
    suspend fun checkNetwork() {
        currentCoroutineContext().ensureActive()
        if (stopped || !allowed()) {
            throw DownloadError(networkError)
        }
    }

    /** 系统只为本地媒体保留一个明文域。将它固定到校验过的内网 IP，不查询 DNS，保留服务器的 Host。 */
    private fun mediaCall(request: Request): Call {
        val url = request.url
        if (url.isHttps) {
            return client.newCall(request)
        }
        if (!localAddress(url.host) || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw DownloadError(R.string.secure_address)
        }
        val pinned = request.newBuilder()
            .url(url.newBuilder().host(LOCAL_MEDIA_HOST).build())
            .header("Host", url.toUri().rawAuthority)
            .build()
        return localClient(url.host).newCall(pinned)
    }

    /** 同一会话连续读取同一内网 IP 时复用 DNS 实例和连接，不跨地址复用绑定。 */
    @Synchronized
    private fun localClient(host: String): OkHttpClient {
        if (host == pinnedHost) {
            return checkNotNull(pinnedClient)
        }
        val address = InetAddresses.parseNumericAddress(host)
        val local = client.newBuilder().dns(object : Dns {
            /** 解析器只服务于本次请求，不允许别的域名复用目标。 */
            override fun lookup(hostname: String) = if (hostname == LOCAL_MEDIA_HOST) {
                listOf(address)
            } else {
                throw UnknownHostException()
            }
        }).build()
        pinnedHost = host
        pinnedClient = local
        return local
    }

    /** 同一会话内字幕和视频按顺序读取，每次发送前重新检查网络。 */
    suspend fun <Result> read(request: Request, consume: suspend (Response) -> Result): Result {
        val call = mediaCall(request)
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

    /** 目录、图片和手动搜索使用当前网络；原片和字幕文件另行检查下载条件。 */
    fun currentNetwork(): Network {
        if (app.offline) {
            throw DownloadError(R.string.network_changed)
        }
        return manager.activeNetwork ?: throw DownloadError(R.string.network_changed)
    }

    /** 确认只对本次播放的蜂窝网络有效，不授予下载权限。 */
    fun streamNetwork(approved: Network? = null): Network {
        val network = currentNetwork()
        val caps = manager.getNetworkCapabilities(network) ?: throw DownloadError(R.string.network_changed)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && network != approved) {
            throw DownloadError(R.string.network_changed)
        }
        return network
    }

    /** 入队和实际传输前都核对默认网络及计费状态。 */
    fun downloadNetwork(): Network {
        val network = currentNetwork()
        if (manager.getNetworkCapabilities(network)?.allowsDownload() != true) {
            throw DownloadError(R.string.download_wifi)
        }
        return network
    }

    /** 下载期间计费标志即使在同一网络内发生变化也要中止。 */
    suspend fun <Result> withDownload(network: Network, block: suspend (WifiSession) -> Result): Result =
        boundClient(network, R.string.network_changed, { it.allowsDownload() }, block)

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

    /** 网络切换后不再使用旧会话，影片和字幕共用同一条网络。 */
    suspend fun <Result> withClient(network: Network, block: suspend (WifiSession) -> Result): Result =
        boundClient(network, R.string.network_changed, { true }, block)

    /** 清单可用任意在线网络；下载时只认可用户点击按钮时同意的流量范围。 */
    suspend fun <Result> updateClient(allowCellular: Boolean, block: suspend (WifiSession) -> Result): Result {
        val network = manager.activeNetwork ?: throw DownloadError(R.string.update_no_network)
        return boundClient(network, R.string.update_connect, { caps ->
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (allowCellular || !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        }, block)
    }

    /** 会话绑定当前网络；切网或离开页面时停止传输，不自动改用其他网络。 */
    private suspend fun <Result> boundClient(
        network: Network,
        networkError: Int,
        permitted: (NetworkCapabilities) -> Boolean,
        block: suspend (WifiSession) -> Result,
    ): Result = coroutineScope {
        val session = openSession(network, networkError, permitted)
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
            session.close()
        }
    }

    /** 由下载协程或在线文件持有会话，两个入口共用地址策略与切网保护。 */
    fun openSession(
        network: Network,
        networkError: Int = R.string.network_changed,
        permitted: (NetworkCapabilities) -> Boolean = { true },
        events: EventListener = EventListener.NONE,
    ): WifiSession {
        val client = OkHttpClient.Builder()
            .eventListener(events)
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                /** 域名解析和请求使用同一个获准网络。 */
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        val session = WifiSession(client, networkError) {
            !app.offline && manager.activeNetwork == network && manager.getNetworkCapabilities(network)?.let(permitted) == true
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            /** 原网络丢失时关闭请求，断点留待手动继续。 */
            override fun onLost(lost: Network) {
                if (lost == network) {
                    session.cancel()
                }
            }

            /** 默认网络变化或不再满足本次策略时立即中止传输。 */
            override fun onCapabilitiesChanged(current: Network, caps: NetworkCapabilities) {
                if (current != network || !permitted(caps)) {
                    session.cancel()
                }
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        session.unregister = { manager.unregisterNetworkCallback(callback) }
        return session
    }
}
