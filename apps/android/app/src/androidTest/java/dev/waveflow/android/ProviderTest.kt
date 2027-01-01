package dev.waveflow.android

import android.net.ConnectivityManager
import android.system.Os
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.connectSource

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class ProviderTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val bytes = ByteArray(96 * 1024) { (it % 251).toByte() }

    private fun dlnaDidl(port: Int): String =
        """<DIDL-Lite xmlns:dc="dc" xmlns:upnp="upnp"><item id="film">
            <dc:title>Sample.mp4</dc:title><upnp:class>object.item.videoItem.movie</upnp:class>
            <upnp:albumArtURI>http://127.0.0.1:$port/cover.jpg</upnp:albumArtURI>
            <res protocolInfo="http-get:*:video/mp4:*" duration="00:10:00.000">http://127.0.0.1:$port/media/film.mp4</res>
            <res protocolInfo="http-get:*:text/plain:*">http://127.0.0.1:$port/media/film.srt</res>
            </item></DIDL-Lite>"""

    private fun dlnaDescription(): String =
        """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>
            <friendlyName>Fixture DLNA</friendlyName><serviceList><service>
            <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
            <controlURL>/browse</controlURL></service></serviceList></device></root>"""

    private fun dlnaEnvelope(port: Int): String {
        val result = dlnaDidl(port).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return """<s:Envelope xmlns:s="soap"><s:Body><u:BrowseResponse xmlns:u="upnp">
            <Result>$result</Result><NumberReturned>1</NumberReturned><TotalMatches>1</TotalMatches><UpdateID>1</UpdateID>
            </u:BrowseResponse></s:Body></s:Envelope>"""
    }

    /** 仅在隔离模拟器自身的私网地址模拟飞牛，覆盖回环登录跳过的持久化和首页切换。 */
    @Test
    fun fnLoginAndRestoreHome() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = screen.activity.application as WaveFlowApp
        val source = app.source
        screen.waitUntil(10_000) { !source.listingServers && !source.restoring }
        check(source.servers.isEmpty() && source.provider == null)
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val local = requireNotNull(manager.getLinkProperties(manager.activeNetwork)).linkAddresses
            .map { it.address }.first { it is Inet4Address && it.isSiteLocalAddress }
        val host = requireNotNull(local.hostAddress)
        check(host.startsWith("10.0.2."))
        val previous = source.recentAddress(Provider.FN)
        val expired = AtomicBoolean(false)
        val loginStatus = AtomicInteger(404)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                /** 一个子库和续播接口拒绝访问时，另一个可读库仍应进入首页。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    if (path == "/Users/AuthenticateByName" && request.method == "POST") {
                        if (loginStatus.get() != 200) {
                            return MockResponse().setResponseCode(loginStatus.get())
                        }
                        return MockResponse().setBody("""{"User":{"Id":"tester"},"AccessToken":"fixture"}""")
                    }
                    if (expired.get() || request.getHeader("X-Emby-Token") != "fixture") {
                        return MockResponse().setResponseCode(401)
                    }
                    return when (path) {
                        "/Users/tester/Views" -> MockResponse().setBody(
                            """{"Items":[{"Id":"private","Type":"CollectionFolder","Name":"Private"},
                                {"Id":"shelf","Type":"CollectionFolder","Name":"Cinema"}]}""")
                        "/Users/tester/Items" -> when (request.requestUrl?.queryParameter("ParentId")) {
                            "shelf" -> MockResponse().setBody("""{"Items":[{"Id":"film","Type":"Movie","Name":"Harbor"}]}""")
                            else -> MockResponse().setResponseCode(403)
                        }
                        "/Users/tester/Items/Resume" -> MockResponse().setResponseCode(403)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(local, 8005)
            try {
                screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
                screen.onNodeWithText(app.getString(R.string.fn_title)).performScrollTo().performClick()
                for ((status, message) in listOf(404 to R.string.fn_service_address, 401 to R.string.auth_failed,
                    200 to R.string.fn_library_failed)) {
                    loginStatus.set(status)
                    expired.set(status == 200)
                    screen.runOnIdle { source.connect(host, "tester", "sample", keep = true) }
                    screen.waitUntil(8_000) { !source.loading }
                    assertEquals(message, source.error)
                    assertTrue(source.servers.isEmpty())
                }
                expired.set(false)
                val fields = screen.onAllNodes(hasSetTextAction())
                fields[0].performTextInput(host)
                fields[1].performTextInput("tester")
                fields[2].performTextInput("sample")
                screen.onNodeWithText(app.getString(R.string.connect)).performScrollTo().performClick()
                screen.waitUntil(12_000) { source.error != null || source.catalog.feeds.singleOrNull()?.loading == false }
                assertNull(source.error)
                assertTrue("A restricted folder invalidated the login", !source.catalog.feeds.single().expired)
                val saved = source.servers.single()
                assertEquals("http://$host:8005/", saved.address)
                screen.onNodeWithTag("home-feature").assertExists()
                screen.activityRule.scenario.recreate()
                screen.waitUntil(12_000) { source.catalog.section("Movie").singleOrNull()?.entry?.name == "Harbor" }
                screen.onNodeWithTag("home-feature").assertExists()
                screen.waitUntil(12_000) { source.catalog.feeds.single().index.any { it.entry.name == "Harbor" } }
                expired.set(true)
                screen.runOnIdle { source.refreshHome(reload = true) }
                screen.waitUntil(12_000) { source.catalog.feeds.single().expired }
                assertTrue(source.catalog.section("Movie").isEmpty())
            } finally {
                screen.runOnIdle {
                    source.disconnect()
                    source.servers.filter { it.address == "http://$host:8005/" }.forEach(source::removeServer)
                    source.forgetAddress(Provider.FN)
                    if (previous != null) {
                        source.rememberServer(Provider.FN, previous)
                    }
                }
            }
        }
    }

    /** 只允许私网明文地址，发现返回的地址必须与响应设备一致。 */
    @Test
    fun addressPolicy() {
        assertEquals("http://192.168.1.2:8005/", mediaAddress("192.168.1.2", Provider.FN).toString())
        assertEquals("http://10.1.2.3:8096/", mediaAddress("10.1.2.3", Provider.JELLYFIN).toString())
        assertEquals("http://172.16.1.9:9000/emby", mediaAddress("172.16.1.9:9000/emby", Provider.EMBY).toString())
        assertEquals("https://example.org/", mediaAddress("example.org", Provider.FN).toString())
        assertEquals("https://192.168.1.9/", mediaAddress("192.168.1.9:443", Provider.FN).toString())
        assertEquals("https://10.1.2.3:8920/", mediaAddress("10.1.2.3:8920", Provider.JELLYFIN).toString())
        assertEquals("https://10.1.2.3:8005/", mediaAddress("https://10.1.2.3:8005", Provider.FN).toString())
        assertEquals("http://10.1.2.3:8443/", mediaAddress("http://10.1.2.3:8443", Provider.FN).toString())
        assertEquals("http://[fd00::1]:8005/", mediaAddress("[fd00::1]", Provider.FN).toString())
        assertEquals(
            "http://192.168.1.2:8200/rootDesc.xml",
            mediaAddress("192.168.1.2:8200/rootDesc.xml", Provider.DLNA).toString(),
        )
        assertEquals(
            "http://nas.local:8200/rootDesc.xml",
            mediaAddress("nas.local:8200/rootDesc.xml", Provider.DLNA).toString(),
        )
        assertEquals(
            "https://example.org/rootDesc.xml",
            mediaAddress("https://example.org/rootDesc.xml", Provider.DLNA).toString(),
        )
        for (url in listOf("http://8.8.8.8", "http://172.32.1.1", "http://example.org", "http://10.0.0.1.example.org",
            "http://user:pass@10.0.0.1", "https://example.org/?token=test", "http://169.254.1.1")) {
            assertNull(mediaAddress(url, Provider.FN))
        }
        assertNull(mediaAddress("http://user:pass@10.0.0.1/rootDesc.xml", Provider.DLNA))
        val reply = """{"Address":"http://192.168.1.2:8005","Name":"Media"}"""
        assertEquals(LocalServer("Media", "http://192.168.1.2:8005"), announcedServer(reply, "192.168.1.2", Provider.FN))
        assertNull(announcedServer(reply, "192.168.1.3", Provider.FN))
        assertNull(announcedServer("invalid", "192.168.1.2", Provider.FN))
    }

    /** 各来源复用同一地址和文件名，只接受符合当前协议的目录请求和原片请求。 */
    private fun server(type: Provider): MockWebServer {
        val server = MockWebServer()
        val views = """{"Items":[{"Id":"sample","Name":"Sample.mp4","Type":"Movie"}]}"""
        val details = """{"Id":"sample","Type":"Movie","MediaSources":[{"Id":"edition","Name":"HD"}]}"""
        server.dispatcher = object : Dispatcher() {
            /** 只模拟当前来源的路由，协议选错时直接拒绝。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Host") != "127.0.0.1:${server.port}") {
                    return MockResponse().setResponseCode(400)
                }
                val path = request.requestUrl?.encodedPath
                if (type == Provider.DLNA) {
                    return when {
                        path == "/rootDesc.xml" -> MockResponse().setBody(dlnaDescription())
                        path == "/browse" && request.method == "POST" ->
                            MockResponse().setHeader("Content-Type", "text/xml; charset=utf-8")
                                .setBody(dlnaEnvelope(server.port))
                        path == "/media/film.mp4" -> MockResponse()
                            .setHeader("Content-Type", "video/mp4").setBody(Buffer().write(bytes))
                        path == "/media/film.srt" -> MockResponse()
                            .setHeader("Content-Type", "text/plain")
                            .setBody("1\n00:00:00,000 --> 00:00:02,000\nHi\n\n")
                        path == "/cover.jpg" -> MockResponse()
                            .setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(ByteArray(64) { 1 }))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                if (path == "/Users/AuthenticateByName" && type.mediaServer) {
                    return MockResponse().setBody("""{"User":{"Id":"tester"},"AccessToken":"fixture"}""")
                }
                val auth = request.getHeader("Authorization").orEmpty()
                val authorized = when (type) {
                    Provider.EMBY -> auth.startsWith("Emby ") && request.getHeader("X-Emby-Token") == "fixture"
                    Provider.JELLYFIN -> auth.startsWith("MediaBrowser ") && auth.contains("fixture")
                    Provider.DAV -> auth.startsWith("Basic ")
                    Provider.HTTP -> auth.isEmpty()
                    else -> false
                }
                if (!authorized) {
                    return MockResponse().setResponseCode(401)
                }
                val listing = when (type) {
                    Provider.EMBY -> "/Users/tester/Views"
                    Provider.JELLYFIN -> "/UserViews"
                    else -> null
                }
                if (type == Provider.DAV && path == "/files/" && request.method == "PROPFIND") {
                    return MockResponse().setResponseCode(207).setBody(
                        """<multistatus xmlns="DAV:"><response><href>/files/Sample.mp4</href></response></multistatus>""",
                    )
                }
                return when (path) {
                    listing -> MockResponse().setBody(views)
                    "/Users/tester/Items/sample", "/Items/sample", "/Items/sample/PlaybackInfo" -> MockResponse().setBody(details)
                    "/files/Sample.mp4", "/Videos/sample/stream" -> MockResponse()
                        .setHeader("Content-Type", "video/mp4").setBody(Buffer().write(bytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return server
    }

    /** 只用回环服务器验证重启后读取、同类服务器隔离、免密恢复和单独移除。 */
    @Test
    fun savedServersStaySeparate() = runBlocking {
        val app = screen.activity.application as WaveFlowApp
        val store = SavedServers(app)
        val saved = mutableListOf<SavedServer>()
        try {
            server(Provider.EMBY).use { first ->
                server(Provider.EMBY).use { second ->
                    for (service in listOf(first, second)) {
                        val address = "http://127.0.0.1:${service.port}/"
                        val library = connectSource("emby", address, "tester", "sample")
                        try {
                            saved.add(requireNotNull(store.save(Provider.EMBY, address, "tester", library)))
                        } finally {
                            library.close()
                        }
                    }
                    val restored = SavedServers(app)
                    assertTrue(saved.first().id != saved.last().id)
                    assertTrue(restored.list().containsAll(saved))
                    assertEquals(1, first.requestCount)
                    val library = restored.restore(saved.first())
                    try {
                        assertEquals("Sample.mp4", library.children("").single().name)
                    } finally {
                        library.close()
                    }
                    assertEquals(2, first.requestCount)
                    assertEquals(1, second.requestCount)
                    restored.remove(saved.first())
                    val remaining = restored.list()
                    assertTrue(saved.first() !in remaining && saved.last() in remaining)
                }
            }
        } finally {
            saved.forEach(store::remove)
        }
    }

    /** 通过系统文件描述符跨段跳读，校验首尾、反向跳转和服务端忽略 Range 时的拒绝行为。 */
    @Test
    fun streamOriginalByDescriptor() = runBlocking {
        val app = screen.activity.application as WaveFlowApp
        val transfer = WifiTransfer(app)
        val network = transfer.currentNetwork()
        val size = 5 * 1024 * 1024
        val payload = ByteArray(size) { (it % 251).toByte() }
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 仅响应指定区间，不允许播放器请求整部影片。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                    val start = range.substringAfter('=').substringBefore('-').toInt()
                    val end = minOf(range.substringAfter('-').toInt(), size - 1)
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/$size")
                        .setHeader("ETag", "\"one\"")
                        .setBody(Buffer().write(payload, start, end - start + 1))
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = "http://127.0.0.1:${service.port}/Sample.mp4"
            val library = connectSource("http", address, "", "")
            try {
                val request = library.transfer("stream", "file")
                val movie = OnlineMovie(app.library.copyUri("fixture"), "Sample", 0, network, request)
                val input = OnlineFile(movie, transfer.openSession(network))
                input.open(app).use { file ->
                    assertEquals(size.toLong(), file.statSize)
                    for (offset in listOf(0, 2097150, size - 1024, 9876)) {
                        val result = ByteArray(1024)
                        assertEquals(result.size, Os.pread(file.fileDescriptor, result, 0, result.size, offset.toLong()))
                        assertArrayEquals(payload.copyOfRange(offset, offset + result.size), result)
                    }
                }
                service.dispatcher = object : Dispatcher() {
                    /** 模拟不支持随机读取的服务器。 */
                    override fun dispatch(request: RecordedRequest) = MockResponse().setBody("whole file")
                }
                val refused = OnlineFile(movie, transfer.openSession(network))
                val error = runCatching { refused.open(app).close() }.exceptionOrNull()
                assertTrue(error is DownloadError && error.label == R.string.stream_unavailable)
            } finally {
                library.close()
            }
        }
    }

    /** DLNA 只暴露同源资源，目录、海报、字幕和免密恢复都不依赖登录令牌。 */
    @Test
    fun dlnaBrowseRestoreAndPoster() = runBlocking {
        val app = screen.activity.application as WaveFlowApp
        val store = SavedServers(app)
        var saved: SavedServer? = null
        try {
            server(Provider.DLNA).use { service ->
                val address = "http://127.0.0.1:${service.port}/rootDesc.xml"
                val library = connectSource("dlna", address, "", "")
                try {
                    val entry = library.children("").single()
                    assertEquals("dlna:film", entry.key)
                    assertEquals("Sample.mp4", entry.name)
                    assertTrue(entry.coverTag.startsWith("dlna:"))
                    val poster = library.poster(entry.key, entry.coverTag, false)
                    assertEquals("http://127.0.0.1:${service.port}/cover.jpg", poster.address)
                    val transfer = library.transfer(entry.key, "file")
                    assertEquals(1, transfer.captions.size)
                    assertTrue(transfer.captions.single().candidates.single().endsWith("/media/film.srt"))
                    saved = requireNotNull(store.save(Provider.DLNA, address, "", library))
                    assertTrue(saved in SavedServers(app).list())
                    val restored = SavedServers(app).restore(requireNotNull(saved))
                    try {
                        assertEquals("Sample.mp4", restored.children("").single().name)
                    } finally {
                        restored.close()
                    }
                } finally {
                    library.close()
                }
            }
        } finally {
            saved?.let(store::remove)
        }
    }

    /** 从底部面板进入各来源，验证表单、目录、原片选择、下载字节和隔离清理。 */
    @Test
    fun downloadFromEachProvider() {
        val app = screen.activity.application as WaveFlowApp
        screen.onNodeWithText(app.getString(R.string.downloads)).assertDoesNotExist()
        for (type in listOf(Provider.EMBY, Provider.JELLYFIN, Provider.DAV, Provider.DLNA, Provider.HTTP)) {
            server(type).use { server ->
                screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
                screen.onNodeWithText(app.getString(R.string.provider_local)).assertExists()
                screen.onNodeWithText(app.getString(type.label)).performScrollTo().performClick()
                val fields = screen.onAllNodes(hasSetTextAction())
                val single = type == Provider.HTTP || type == Provider.DLNA
                fields.assertCountEquals(if (single) { 1 } else { 3 })
                val path = when (type) {
                    Provider.DAV -> "/files/"
                    Provider.HTTP -> "/files/Sample.mp4"
                    Provider.DLNA -> "/rootDesc.xml"
                    else -> "/"
                }
                fields[0].performTextInput("127.0.0.1:${server.port}$path")
                if (!single) {
                    fields[1].performTextInput("tester")
                    fields[2].performTextInput("sample")
                }
                screen.onNodeWithText(app.getString(R.string.connect)).performScrollTo().performClick()
                screen.waitUntil(8_000) { app.source.folder != null }
                assertEquals(type, app.source.provider)
                screen.onNodeWithText("Sample.mp4").performClick()
                screen.waitUntil(8_000) { app.source.editions != null }
                val version = requireNotNull(app.source.editions).versions.single()
                val previous = app.videos.map { it.uri }.toSet()
                screen.runOnIdle { app.source.select(version) }
                screen.waitUntil(12_000) { !app.source.running }
                val copy = app.videos.single { it.uri !in previous }
                try {
                    assertTrue(copy.downloaded)
                    assertArrayEquals(bytes, File(requireNotNull(copy.uri.path)).readBytes())
                    assertEquals(type.mediaServer || type == Provider.DLNA, app.source.canFetchCaptions(copy))
                } finally {
                    runBlocking { app.library.forget(copy) }
                    runBlocking { app.refresh() }
                }
                screen.runOnIdle { app.source.disconnect() }
                screen.activityRule.scenario.recreate()
            }
        }
    }
}
