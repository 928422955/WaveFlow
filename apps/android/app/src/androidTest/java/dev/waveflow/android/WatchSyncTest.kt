package dev.waveflow.android

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class WatchSyncTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 只在专用空片库验证开关，避免触发其他已登录账号的同步。 */
    private fun isolatedApp(): WaveFlowApp {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = screen.activity.application as WaveFlowApp
        screen.waitUntil(8000) { !app.source.restoring && !app.source.listingServers }
        assertTrue(app.source.servers.isEmpty() && app.source.catalog.feeds.isEmpty())
        assertTrue(!app.preferences.online && !app.preferences.sync)
        return app
    }

    /** 选择语言不授权联网，底部面板收起后保留选择。 */
    @Test
    fun preferencesAreIndependent() {
        val app = isolatedApp()
        val previous = app.preferences.language
        try {
            screen.onNodeWithText(app.getString(R.string.profile)).performClick()
            screen.onNodeWithTag("sync-auto").assertIsOff().performClick().assertIsOn().performClick()
            val open = screen.onNodeWithText(app.getString(R.string.caption_preference))
            open.performClick()
            screen.onNode(hasText(app.getString(R.string.caption_traditional)) and isSelectable()).performClick().assertIsSelected()
            screen.onNodeWithTag("caption-auto").assertIsOff().performClick().assertIsOn().performClick()
            assertEquals(CaptionLanguage.TRADITIONAL, PlaybackPreferences(app).language)
            assertTrue(!PlaybackPreferences(app).online)
        } finally {
            app.preferences.allowSync(false)
            app.preferences.allowSearch(false)
            app.preferences.prefer(previous)
        }
    }

    /** 用真实媒体协议回环验证在线原片入队、回读、其他设备续播和冲突保留，不传输视频。 */
    @Test
    fun streamProgressRoundTrip() {
        val app = isolatedApp()
        val source = app.source
        val remote = AtomicInteger(8)
        val events = CopyOnWriteArrayList<Int>()
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 模拟另一台设备和服务端，只在停止事件后更新进度。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path == "/Users/AuthenticateByName" -> MockResponse().setBody(
                            """{"User":{"Id":"tester"},"AccessToken":"fixture"}""",
                        )
                        path == "/Users/tester/Views" -> MockResponse().setBody(
                            """{"Items":[{"Id":"sample","Name":"Cinema","Type":"Movie"}]}""",
                        )
                        path == "/Users/tester/Items/sample" || path.endsWith("/PlaybackInfo") -> MockResponse().setBody(
                            """{"Id":"sample","Name":"Cinema","Type":"Movie","RunTimeTicks":600000000,
                                "MediaSources":[{"Id":"hd","Name":"HD"}],"PlaySessionId":"sample",
                                "UserData":{"MediaSourceId":"hd","PlaybackPositionTicks":${remote.get() * 10000000L},"Played":false}}""",
                        )
                        path.startsWith("/Sessions/Playing") -> {
                            val seconds = (JSONObject(request.body.readUtf8()).getLong("PositionTicks") / 10000000L).toInt()
                            events.add(seconds)
                            if (path.endsWith("/Stopped")) {
                                remote.set(seconds)
                            }
                            MockResponse().setResponseCode(204)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                screen.runOnIdle {
                    source.choose(Provider.FN)
                    source.connect("http://127.0.0.1:${service.port}", "tester", "sample")
                }
                screen.waitUntil(8000) { source.folder != null && !source.loading }
                val entry = requireNotNull(source.folder).entries.single()
                screen.runOnIdle { source.open(entry) }
                screen.waitUntil(8000) { source.editions != null && !source.loading }
                val version = requireNotNull(source.editions).versions.single()
                var resolved: OnlineMovie? = null
                screen.runOnIdle { source.play(version, null, { error("Unexpected copy") }, { resolved = it }) }
                screen.waitUntil(8000) { !source.loading }
                val movie = requireNotNull(resolved)
                val origin = requireNotNull(movie.origin)
                val library = app.library
                assertEquals(8, movie.resumeAt)
                library.recordProgress(movie.uri, 20, 60, false, origin, true)
                assertTrue(library.pending(emptyList(), "other").isEmpty())
                assertEquals(1, source.pendingCount())
                assertTrue(events.isEmpty())
                screen.runOnIdle { app.preferences.allowSync(true) }
                screen.waitUntil(8000) { source.pendingCount() == 0 }
                assertEquals(listOf(20, 20), events.toList())
                remote.set(35)
                screen.runOnIdle { source.open(entry) }
                screen.waitUntil(8000) { !source.loading }
                val updated = requireNotNull(source.editions).versions.single()
                assertEquals(35, source.movieState(entry, updated, null)?.position)
                remote.set(45)
                library.recordProgress(movie.uri, 39, 60, false, origin.copy(version = updated), true)
                screen.runOnIdle { app.refreshPlayback(movie.uri) }
                screen.waitUntil(8000) { source.syncRemaining == 1 }
                assertEquals(45, remote.get())
                assertEquals(listOf(20, 20), events.toList())
                val conflict = library.pending(emptyList(), origin.owner).single()
                assertEquals(39, conflict.watch?.position)
                library.recordProgress(movie.uri, 41, 60, false, origin.copy(version = updated), true)
                library.acknowledge(conflict, "confirmed")
                val latest = library.pending(emptyList(), origin.owner).single()
                assertEquals(41, latest.watch?.position)
                library.acknowledge(latest, "final")
                assertTrue(library.pending(emptyList(), origin.owner).isEmpty())
            } finally {
                screen.runOnIdle {
                    app.preferences.allowSync(false)
                    source.disconnect()
                }
            }
        }
    }
}
