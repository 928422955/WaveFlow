package dev.waveflow.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.net.Network
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

internal data class LocalServer(val name: String, val address: String)

internal enum class DiscoverySignal { BROADCAST_SENT, REPLY_RECEIVED, LISTENING, SERVICE_RECEIVED, CHECKING_MEDIA }

internal class DiscoveryUnavailable(val label: Int) : IOException()

/** 只接受规范的内网 IP 字面量，不依赖域名解析结果放宽明文限制。 */
internal fun localAddress(host: String): Boolean {
    if (!InetAddresses.isNumericAddress(host)) {
        return false
    }
    val ip = InetAddresses.parseNumericAddress(host)
    if (ip is Inet4Address) {
        val loopback = host == "127.0.0.1" && (BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "benchmark")
        return ip.hostAddress == host && (ip.isSiteLocalAddress || loopback)
    }
    return (ip.address[0].toInt() and 0xfe) == 0xfc
}

/** 省略协议时，内网 IP 按服务补地址；域名、公网及常用 TLS 端口默认 HTTPS，失败不降级。 */
internal fun mediaAddress(input: String, type: Provider): HttpUrl? {
    val text = input.trim()
    val explicit = "://" in text
    val scheme = if (type == Provider.DLNA) { "http" } else { "https" }
    val url = (if (explicit) { text } else { "$scheme://$text" }).toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
        '\\' in text || text.startsWith('/') || '@' in text.substringAfter("://").substringBefore('/')
    ) {
        return null
    }
    if (type == Provider.DLNA) {
        return url
    }
    val local = localAddress(url.host)
    if (explicit || !local) {
        return url.takeIf { it.isHttps || local }
    }
    val authority = text.substringBefore('/')
    if (authority.substringAfter(']').contains(':')) {
        return when (url.port) {
            443, 8443, 8920 -> url
            else -> "http://$text".toHttpUrlOrNull()
        }
    }
    val port = when (type) {
        Provider.FN -> 8005
        Provider.EMBY, Provider.JELLYFIN -> 8096
        else -> 80
    }
    return url.newBuilder().scheme("http").port(port).build()
}

/** 发现结果只显示发包设备自己公开的内网地址，禁止用响应引导用户连接第三方。 */
internal fun announcedServer(text: String, sender: String, type: Provider): LocalServer? {
    val json = try {
        JSONObject(text)
    } catch (_: JSONException) {
        return null
    }
    val address = json.optString("Address")
    val url = mediaAddress(address, type) ?: return null
    if (url.host != sender || !localAddress(sender) || "://" !in address) {
        return null
    }
    val name = json.optString("Name").filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }
        .trim().take(48).ifBlank { sender }
    return LocalServer(name, url.toString().removeSuffix("/"))
}

/** 仅在当前 Wi-Fi 广播，并单独询问用户已填或已选的私网设备；不遍历网段。 */
private fun broadcastServers(
    manager: ConnectivityManager,
    network: Network,
    type: Provider,
    known: HttpUrl?,
    signal: (DiscoverySignal) -> Unit,
) = flow {
    val questions = when (type) {
        Provider.EMBY -> listOf("who is EmbyServer?")
        Provider.JELLYFIN -> listOf("Who is JellyfinServer?")
        Provider.FN -> listOf("who is EmbyServer?", "Who is JellyfinServer?")
        else -> return@flow
    }
    val targets = mutableSetOf<Inet4Address>()
    if (known != null && localAddress(known.host)) {
        val address = InetAddresses.parseNumericAddress(known.host)
        if (address is Inet4Address && !address.isLoopbackAddress) {
            targets.add(address)
        }
    }
    val name = manager.getLinkProperties(network)?.interfaceName
    if (name != null) {
        NetworkInterface.getByName(name)?.interfaceAddresses?.firstNotNullOfOrNull { it.broadcast as? Inet4Address }?.let(targets::add)
    }
    if (targets.isEmpty() || manager.activeNetwork != network) {
        throw IOException()
    }
    DatagramSocket().use { socket ->
        network.bindSocket(socket)
        socket.broadcast = true
        socket.soTimeout = 200
        for (target in targets) {
            for (question in questions) {
                currentCoroutineContext().ensureActive()
                val bytes = question.toByteArray()
                socket.send(DatagramPacket(bytes, bytes.size, target, 7359))
            }
        }
        signal(DiscoverySignal.BROADCAST_SENT)
        val packet = DatagramPacket(ByteArray(4096), 4096)
        val seen = mutableSetOf<String>()
        val end = SystemClock.elapsedRealtime() + 3200
        while (SystemClock.elapsedRealtime() < end && seen.size < 12 && manager.activeNetwork == network) {
            currentCoroutineContext().ensureActive()
            packet.length = packet.data.size
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            signal(DiscoverySignal.REPLY_RECEIVED)
            val sender = packet.address.hostAddress ?: continue
            val server = announcedServer(String(packet.data, 0, packet.length, Charsets.UTF_8), sender, type) ?: continue
            if (seen.add(server.address)) {
                emit(server)
            }
        }
    }
}.flowOn(Dispatchers.IO)

/** Android 17 直接订阅当前 Wi-Fi 上的服务地址，保留后续到达的解析结果。 */
@RequiresApi(37)
private fun trackedNas(
    manager: NsdManager,
    type: String,
    network: Network,
    signal: (DiscoverySignal) -> Unit,
) = callbackFlow {
    val request = DiscoveryRequest.Builder(type).setNetwork(network).build()
    val listener = object : NsdManager.ServiceInfoCallback {
        /** 系统开始监听后才将本通道标记为可用。 */
        override fun onServiceInfoCallbackRegistered() { signal(DiscoverySignal.LISTENING) }

        /** 不使用其他网络或回环地址，也不跟随设备提供的链接。 */
        override fun onServiceUpdated(info: NsdServiceInfo) {
            if (info.network != null && info.network != network) {
                return
            }
            signal(DiscoverySignal.SERVICE_RECEIVED)
            for (host in info.hostAddresses.filterIsInstance<Inet4Address>()) {
                val ip = host.hostAddress ?: continue
                if (localAddress(ip) && !host.isLoopbackAddress) {
                    trySend(ip)
                }
            }
        }

        /** 系统拒绝授权时明确提示，单个类型不可用不影响其他通道。 */
        override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
            if (code == NsdManager.FAILURE_PERMISSION_DENIED) {
                close(SecurityException())
                return
            }
            close()
        }

        /** 已验证的结果仅保留到本次查找结束。 */
        override fun onServiceLost() = Unit

        /** 系统停止监听时关闭订阅。 */
        override fun onServiceInfoCallbackUnregistered() { close() }
    }
    manager.registerServiceInfoCallback(request, Dispatchers.IO.asExecutor(), listener)
    awaitClose { manager.unregisterServiceInfoCallback(listener) }
}

/** 按系统版本选择服务订阅或旧版逐项解析。 */
private fun announcedNas(
    manager: NsdManager,
    type: String,
    network: Network,
    signal: (DiscoverySignal) -> Unit,
): Flow<String> {
    if (Build.VERSION.SDK_INT >= 37) {
        return trackedNas(manager, type, network, signal)
    }
    return legacyNas(manager, type, network, signal)
}

/** 兼容没有服务更新订阅的系统，仅读取当前局域网公布的私网地址。 */
@Suppress("DEPRECATION")
private fun legacyNas(
    manager: NsdManager,
    type: String,
    network: Network,
    signal: (DiscoverySignal) -> Unit,
) = callbackFlow {
    val listener = object : NsdManager.DiscoveryListener {
        /** 仅处理当前网络的服务。 */
        override fun onServiceFound(info: NsdServiceInfo) {
            if (Build.VERSION.SDK_INT >= 33 && info.network != null && info.network != network) {
                return
            }
            signal(DiscoverySignal.SERVICE_RECEIVED)
            manager.resolveService(info, object : NsdManager.ResolveListener {
                /** 只接收服务公布的私网 IPv4 地址，不使用设备提供的跳转链接。 */
                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val hosts = if (Build.VERSION.SDK_INT >= 34) { resolved.hostAddresses } else { listOfNotNull(resolved.host) }
                    for (host in hosts.filterIsInstance<Inet4Address>()) {
                        val ip = host.hostAddress ?: continue
                        if (localAddress(ip) && !host.isLoopbackAddress) {
                            trySend(ip)
                        }
                    }
                }

                /** 单个设备无法解析时继续等待其他设备。 */
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            })
        }

        /** 服务注册成功后等待回调。 */
        override fun onDiscoveryStarted(type: String) { signal(DiscoverySignal.LISTENING) }

        /** 已验证的结果由本轮面板持有。 */
        override fun onServiceLost(info: NsdServiceInfo) = Unit

        /** 系统不支持该类型时保留其他发现路径。 */
        override fun onStartDiscoveryFailed(type: String, code: Int) { close() }

        /** 收到系统停止通知后结束该类型监听。 */
        override fun onDiscoveryStopped(type: String) { close() }

        /** 关闭失败也不再向已退出的面板投递结果。 */
        override fun onStopDiscoveryFailed(type: String, code: Int) { close() }
    }
    manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose { runCatching { manager.stopServiceDiscovery(listener) } }
}

/** 仅访问发现设备的公开媒体信息，不携带凭据、不跳转，不把普通文件服务器误认成影视库。 */
internal suspend fun publicMedia(app: WaveFlowApp, network: Network, address: HttpUrl): LocalServer? {
    val request = Request.Builder().url(address.newBuilder().addPathSegments("System/Info/Public").build()).build()
    return try {
        WifiTransfer(app).execute(network, request) { response ->
            if (response.code != 200) {
                return@execute null
            }
            val data = JSONObject(response.peekBody(16_384).string())
            val name = data.optString("ServerName").filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.trim().take(48)
            if (name.isBlank() || data.optString("Id").isBlank()) {
                return@execute null
            }
            LocalServer(name, address.toString().trimEnd('/'))
        }
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }
}

/** 飞牛兼容接口不一定响应媒体广播，同时监听系统发布的 NAS 服务和用户上次选择的地址。 */
internal fun discoverServers(
    context: Context,
    type: Provider,
    known: HttpUrl?,
    signal: (DiscoverySignal) -> Unit = {},
) = channelFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager.activeNetwork ?: throw DiscoveryUnavailable(R.string.discovery_wifi)
    val caps = manager.getNetworkCapabilities(network) ?: throw DiscoveryUnavailable(R.string.discovery_wifi)
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
        throw DiscoveryUnavailable(R.string.discovery_vpn)
    }
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
        throw DiscoveryUnavailable(R.string.discovery_wifi)
    }
    launch {
        try {
            broadcastServers(manager, network, type, known, signal).collect { send(it) }
        } catch (_: IOException) {
            if (type != Provider.FN) {
                throw IOException()
            }
        }
    }
    if (type != Provider.FN) {
        return@channelFlow
    }
    val nsd = context.getSystemService(NsdManager::class.java)
    val app = context.applicationContext as WaveFlowApp
    val candidates = mutableSetOf<HttpUrl>()
    withTimeoutOrNull(4500L) {
        val recent = flow {
            if (known != null && localAddress(known.host)) {
                emit(known)
            }
        }
        val announced = flow {
            merge(
                announcedNas(nsd, "_smb._tcp", network, signal),
                announcedNas(nsd, "_http._tcp", network, signal),
            ).collect { ip ->
                mediaAddress(ip, type)?.let { emit(it) }
            }
        }
        merge(recent, announced).collect { url ->
            if (candidates.size < 12 && candidates.add(url) && manager.activeNetwork == network) {
                launch {
                    signal(DiscoverySignal.CHECKING_MEDIA)
                    publicMedia(app, network, url)?.let { send(it) }
                }
            }
        }
    }
}.flowOn(Dispatchers.IO)
