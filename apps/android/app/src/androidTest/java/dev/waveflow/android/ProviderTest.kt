package dev.waveflow.android

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.filters.SdkSuppress
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class ProviderTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val bytes = ByteArray(96 * 1024) { (it % 251).toByte() }

    /** 各来源复用同一地址和文件名，只接受符合当前协议的目录请求和原片请求。 */
    private fun server(type: Provider): MockWebServer {
        val server = MockWebServer()
        val views = """{"Items":[{"Id":"sample","Name":"Sample.mp4","Type":"Movie"}]}"""
        val details = """{"Id":"sample","Type":"Movie","MediaSources":[{"Id":"edition","Name":"HD"}]}"""
        server.dispatcher = object : Dispatcher() {
            /** 只模拟当前来源的路由，协议选错时直接拒绝。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath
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

    /** 从底部面板进入各来源，验证表单、目录、原片选择、下载字节和隔离清理。 */
    @Test
    fun downloadFromEachProvider() {
        val app = screen.activity.application as WaveFlowApp
        screen.onNodeWithText(app.getString(R.string.downloads)).assertDoesNotExist()
        for (type in listOf(Provider.EMBY, Provider.JELLYFIN, Provider.DAV, Provider.HTTP)) {
            server(type).use { server ->
                screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
                screen.onNodeWithText(app.getString(R.string.provider_local)).assertExists()
                screen.onNodeWithText(app.getString(type.label)).performScrollTo().performClick()
                val fields = screen.onAllNodes(hasSetTextAction())
                fields.assertCountEquals(if (type == Provider.HTTP) { 1 } else { 3 })
                val path = when (type) {
                    Provider.DAV -> "/files/"
                    Provider.HTTP -> "/files/Sample.mp4"
                    else -> "/"
                }
                fields[0].performTextInput("http://127.0.0.1:${server.port}$path")
                if (type != Provider.HTTP) {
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
                    assertEquals(type.mediaServer, app.source.canFetchCaptions(copy))
                } finally {
                    runBlocking { app.library.forget(copy) }
                    screen.runOnIdle { app.refresh() }
                }
                screen.onNodeWithText(app.getString(R.string.disconnect)).performClick()
            }
        }
    }
}
