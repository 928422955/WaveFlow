package dev.waveflow.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject

internal data class LocalServer(val name: String, val address: String)

/** 只接受规范的内网 IP 字面量，不依赖域名解析结果放宽明文限制。 */
internal fun localAddress(host: String): Boolean {
    if (!InetAddresses.isNumericAddress(host)) {
        return false
    }
    val ip = InetAddresses.parseNumericAddress(host)
    if (ip is Inet4Address) {
        return ip.hostAddress == host && (ip.isSiteLocalAddress || (BuildConfig.DEBUG && host == "127.0.0.1"))
    }
    return (ip.address[0].toInt() and 0xfe) == 0xfc
}

/** 省略协议时，内网 IP 按服务补地址；域名、公网及常用 TLS 端口默认 HTTPS，失败不降级。 */
internal fun mediaAddress(input: String, type: Provider): HttpUrl? {
    val text = input.trim()
    val explicit = "://" in text
    val url = (if (explicit) { text } else { "https://$text" }).toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
        '\\' in text || text.startsWith('/') || '@' in text.substringAfter("://").substringBefore('/')
    ) {
        return null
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
internal fun discoverServers(context: Context, type: Provider, known: HttpUrl?) = flow {
    val questions = when (type) {
        Provider.EMBY -> listOf("who is EmbyServer?")
        Provider.JELLYFIN -> listOf("Who is JellyfinServer?")
        Provider.FN -> listOf("who is EmbyServer?", "Who is JellyfinServer?")
        else -> return@flow
    }
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager.activeNetwork ?: throw IOException()
    val caps = manager.getNetworkCapabilities(network) ?: throw IOException()
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    ) {
        throw IOException()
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
    if (targets.isEmpty()) {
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
            val sender = packet.address.hostAddress ?: continue
            val server = announcedServer(String(packet.data, 0, packet.length, Charsets.UTF_8), sender, type) ?: continue
            if (seen.add(server.address)) {
                emit(server)
            }
        }
    }
}.flowOn(Dispatchers.IO)
