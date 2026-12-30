package dev.waveflow.android

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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

    /** 仅在明确启用重连回归的模拟器上切换网络，普通设备测试不改变网络状态。 */
    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
    }

    /** 临时切到蜂窝或完全断网，结束后等待模拟器恢复原 Wi-Fi。 */
    private fun withoutWifi(app: WaveFlowApp, offline: Boolean, checkState: () -> Unit) {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val active = { manager.getNetworkCapabilities(manager.activeNetwork) }
        check(shell("getprop ro.kernel.qemu") == "1" && shell("getprop ro.build.version.sdk") == "37")
        check(shell("settings get global airplane_mode_on") == "0" && active()?.allowsDownload() == true)
        try {
            if (offline) {
                shell("cmd connectivity airplane-mode enable")
                check(shell("settings get global airplane_mode_on") == "1")
            }
            shell("svc wifi disable")
            if (offline) {
                screen.waitUntil(15_000) { manager.activeNetwork == null }
                screen.waitUntil(5_000) { app.offline }
            } else {
                screen.waitUntil(15_000) {
                    active()?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true && manager.activeNetwork == app.defaultNetwork
                }
            }
            checkState()
        } catch (failure: ComposeTimeoutException) {
            val plane = shell("settings get global airplane_mode_on")
            val wifi = shell("settings get global wifi_on")
            val cellular = active()?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            throw AssertionError(
                "Expected offline=$offline, visible=${app.visible}, app=${app.defaultNetwork}, " +
                    "system=${manager.activeNetwork}, airplane=$plane, wifi=$wifi, cellular=$cellular",
                failure,
            )
        } finally {
            if (offline) {
                shell("cmd connectivity airplane-mode disable")
            }
            shell("svc wifi enable")
            screen.waitUntil(15_000) { active()?.allowsDownload() == true && manager.activeNetwork == app.defaultNetwork }
        }
    }

    /** 选择语言不授权联网，底部面板收起后保留选择。 */
    @Test
    fun preferencesAreIndependent() {
        val app = isolatedApp()
        val previous = app.preferences.language
        val previousSize = app.preferences.captionSize
        val autoplay = app.preferences.autoplay
        try {
            screen.onNodeWithText(app.getString(R.string.profile)).performClick()
            val sync = screen.onNodeWithTag("sync-auto")
            sync.assertIsOff().performClick().assertIsOn().performClick().assertIsOff()
            val open = screen.onNodeWithText(app.getString(R.string.caption_preference))
            val rowHeight = open.fetchSemanticsNode().boundsInRoot.height
            assertEquals(rowHeight, sync.fetchSemanticsNode().boundsInRoot.height, 1f)
            val next = screen.onNodeWithTag("autoplay").performScrollTo()
            assertEquals(rowHeight, next.fetchSemanticsNode().boundsInRoot.height, 1f)
            next.performClick()
            assertEquals(!autoplay, PlaybackPreferences(app).autoplay)
            next.performClick()
            assertEquals(autoplay, PlaybackPreferences(app).autoplay)
            open.performClick()
            screen.onNodeWithTag("autoplay").assertDoesNotExist()
            val language = screen.onNodeWithText(app.getString(R.string.caption_language))
            val traditional = screen.onNode(hasText(app.getString(R.string.caption_traditional)) and isSelectable())
            language.performClick()
            traditional.performClick()
            language.performClick()
            traditional.assertIsSelected().performClick()
            val size = screen.onNodeWithText(app.getString(R.string.caption_text_size))
            val sample = screen.onNodeWithTag("caption-sample")
            size.performClick()
            screen.onNodeWithText(app.getString(R.string.caption_small)).performClick()
            val small = sample.fetchSemanticsNode().boundsInRoot.height
            size.performClick()
            screen.onNodeWithText(app.getString(R.string.caption_large)).performClick()
            assertTrue(sample.fetchSemanticsNode().boundsInRoot.height > small)
            assertEquals(CaptionSize.LARGE, PlaybackPreferences(app).captionSize)
            screen.onNodeWithTag("caption-art").assertIsDisplayed()
            screen.onNodeWithTag("caption-auto").assertIsOff().performClick().assertIsOn().performClick()
            assertEquals(CaptionLanguage.TRADITIONAL, PlaybackPreferences(app).language)
            assertTrue(!PlaybackPreferences(app).online)
            language.performClick()
            screen.onNodeWithText(app.getString(R.string.caption_disabled)).performClick()
            screen.onNodeWithTag("caption-auto").assertIsOff().assertIsNotEnabled()
        } finally {
            app.preferences.resizeCaptions(previousSize)
            app.preferences.allowNext(autoplay)
            app.preferences.allowSync(false)
            app.preferences.allowSearch(false)
            app.preferences.prefer(previous)
        }
    }

    /** 失效账号中止整批，单集删除或换版只保留该集断点，不阻塞同账号其他集。 */
    @Test
    fun unavailableEpisodesKeepTheirOwnProgress() {
        val app = isolatedApp()
        val source = app.source
        val library = app.library
        val items = List(3) { UUID.randomUUID().toString() }
        val queue = CopyOnWriteArrayList<String>()
        val attempts = CopyOnWriteArrayList<String>()
        val writes = CopyOnWriteArrayList<String>()
        val remote = AtomicInteger(8)
        val unavailable = AtomicInteger(401)
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 按真实队列顺序模拟删除、换版和仍可同步的原片，拒绝其他来源请求。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = requireNotNull(request.requestUrl).encodedPath
                    when (path) {
                        "/Users/AuthenticateByName" -> return MockResponse().setBody(
                            """{"User":{"Id":"tester"},"AccessToken":"fixture"}""",
                        )
                        "/Users/tester/Views" -> return MockResponse().setBody(
                            """{"Items":[{"Id":"${items.first()}","Name":"Sample","Type":"Movie"}]}""",
                        )
                        "/Sessions/Playing", "/Sessions/Playing/Stopped" -> {
                            val event = JSONObject(request.body.readUtf8())
                            val item = event.getString("ItemId")
                            writes.add(item)
                            if (path.endsWith("/Stopped")) {
                                remote.set((event.getLong("PositionTicks") / 10_000_000L).toInt())
                            }
                            return MockResponse().setResponseCode(204)
                        }
                    }
                    val item = path.removeSuffix("/PlaybackInfo").substringAfterLast('/')
                    if (item !in items) {
                        return MockResponse().setResponseCode(404)
                    }
                    if (path.endsWith("/PlaybackInfo")) {
                        attempts.add(item)
                        if (item == queue.firstOrNull()) {
                            return MockResponse().setResponseCode(unavailable.get())
                        }
                    }
                    val version = if (item == queue.getOrNull(1)) { "replacement" } else { "hd" }
                    return MockResponse().setBody(
                        """{"Id":"$item","Name":"Sample","Type":"Movie","RunTimeTicks":600000000,
                            "MediaSources":[{"Id":"$version","Name":"HD"}],"PlaySessionId":"sample",
                            "UserData":{"MediaSourceId":"$version","PlaybackPositionTicks":${remote.get() * 10_000_000L},"Played":false}}""",
                    )
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            val files = mutableListOf<File>()
            try {
                screen.runOnIdle {
                    source.choose(Provider.FN)
                    source.connect("http://127.0.0.1:${service.port}", "tester", "sample")
                }
                screen.waitUntil(8000) { source.folder != null && !source.loading }
                screen.runOnIdle { source.open(requireNotNull(source.folder).entries.single()) }
                screen.waitUntil(8000) { source.editions != null && !source.loading }
                val owner = requireNotNull(source.artworkOwner)
                val original = requireNotNull(source.editions).versions.single()
                for (item in items) {
                    val key = "video:$item"
                    val id = downloadId(owner, key, original.id)
                    val uri = library.copyUri(id)
                    val file = File(requireNotNull(uri.path))
                    file.parentFile?.mkdirs()
                    check(file.createNewFile())
                    files.add(file)
                    file.writeBytes(ByteArray(4096))
                    runBlocking { library.downloaded(file, Download(id, key, "Sample", original)) }
                    library.recordProgress(uri, 24, 60, false, null, false)
                }
                runBlocking { app.refresh() }
                val pending = library.pending(app.videos, owner)
                assertEquals(3, pending.size)
                queue.addAll(pending.map { requireNotNull(it.watch).key.removePrefix("video:") })
                attempts.clear()
                screen.runOnIdle { source.syncProgress() }
                screen.waitUntil(8000) { !source.loading }
                assertEquals(R.string.auth_failed, source.error)
                assertEquals(listOf(queue.first()), attempts.toList())
                assertTrue(writes.isEmpty())
                assertEquals(pending, library.pending(app.videos, owner))
                unavailable.set(404)
                attempts.clear()
                screen.runOnIdle { source.syncProgress() }
                screen.waitUntil(8000) { !source.loading }
                assertEquals(queue.toList(), attempts.toList())
                assertEquals(listOf(queue.last(), queue.last()), writes.toList())
                assertEquals(24, remote.get())
                assertEquals(pending.take(2), library.pending(app.videos, owner))
                assertEquals(2, source.syncRemaining)
                assertEquals(null, source.error)
            } finally {
                screen.runOnIdle { source.disconnect() }
                val paths = files.map { it.path }.toSet()
                runBlocking {
                    for (copy in library.videos().filter { it.uri.path in paths }) {
                        library.forget(copy)
                    }
                    app.refresh()
                }
                for (file in files) {
                    file.delete()
                }
            }
        }
    }

    /** 用真实媒体协议回环验证在线原片入队、回读、其他设备续播和冲突保留，不传输视频。 */
    @Test
    fun streamProgressRoundTrip() {
        val app = isolatedApp()
        val source = app.source
        val remote = AtomicInteger(8)
        val events = CopyOnWriteArrayList<Int>()
        val reconnect = InstrumentationRegistry.getArguments().getString("reconnect") == "true"
        val unreachable = AtomicInteger()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 模拟另一台设备和服务端，只在停止事件后更新进度。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (reconnect && path.endsWith("/PlaybackInfo") &&
                        manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
                    ) {
                        unreachable.incrementAndGet()
                        return MockResponse().setResponseCode(503)
                    }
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
                if (reconnect) {
                    withoutWifi(app, offline = false) {
                        screen.runOnIdle { app.preferences.allowSync(true) }
                        screen.waitUntil(8_000) { unreachable.get() > 0 }
                        assertEquals(1, source.pendingCount())
                        assertTrue(events.isEmpty())
                    }
                } else {
                    screen.runOnIdle { app.preferences.allowSync(true) }
                }
                screen.waitUntil(8000) { source.pendingCount() == 0 }
                assertEquals(listOf(20, 20), events.toList())
                remote.set(35)
                screen.runOnIdle { source.open(entry) }
                screen.waitUntil(8000) { !source.loading }
                val updated = requireNotNull(source.editions).versions.single()
                assertEquals(35, source.movieState(entry, updated, null)?.position)
                val advanceBoth = {
                    remote.set(45)
                    library.recordProgress(movie.uri, 39, 60, false, origin.copy(version = updated), true)
                    screen.runOnIdle { app.refreshPlayback(movie.uri) }
                }
                if (reconnect) {
                    withoutWifi(app, offline = true) {
                        advanceBoth()
                        assertEquals(1, source.pendingCount())
                        assertEquals(listOf(20, 20), events.toList())
                    }
                } else {
                    advanceBoth()
                }
                screen.waitUntil(8000) { source.syncRemaining == 1 }
                assertEquals(45, remote.get())
                assertEquals(listOf(20, 20), events.toList())
                val conflict = library.pending(emptyList(), origin.owner).single()
                assertEquals(39, conflict.watch?.position)
                library.recordProgress(movie.uri, 41, 60, false, origin.copy(version = updated), true)
                library.acknowledge(conflict, "confirmed")
                val latest = library.pending(emptyList(), origin.owner).single()
                assertEquals(41, latest.watch?.position)
                library.acknowledge(latest, requireNotNull(updated.baseline))
                assertTrue(library.pending(emptyList(), origin.owner).isEmpty())
                screen.runOnIdle { app.preferences.allowSync(false) }
                val file = File(requireNotNull(movie.uri.path))
                val task = Download(file.name, entry.key, entry.name, updated)
                assertTrue(!file.exists())
                file.parentFile?.mkdirs()
                try {
                    file.writeBytes(ByteArray(4096))
                    runBlocking { library.downloaded(file, task) }
                    library.recordProgress(movie.uri, 44, 60, false, null, false)
                    val before = library.pending(library.videos(), origin.owner).single()
                    val copy = library.videos().single { it.uri == movie.uri }
                    runBlocking { library.forget(copy) }
                    assertTrue(library.pending(library.videos(), origin.owner).isEmpty())
                    remote.set(51)
                    screen.runOnIdle { source.open(entry) }
                    screen.waitUntil(8000) { !source.loading }
                    val newer = requireNotNull(source.editions).versions.single()
                    assertEquals(51, newer.resumeAt)
                    file.writeBytes(ByteArray(4096))
                    runBlocking {
                        library.downloaded(file, task.copy(version = newer))
                        app.refresh()
                    }
                    assertEquals(before, library.pending(app.videos, origin.owner).single())
                    screen.runOnIdle { source.syncProgress() }
                    screen.waitUntil(8000) { !source.loading }
                    assertEquals(1, source.syncRemaining)
                    assertEquals(51, remote.get())
                    assertEquals(listOf(20, 20), events.toList())
                    val restored = app.videos.single { it.uri == movie.uri }
                    assertEquals(44, restored.position)
                    runBlocking { library.forget(restored) }
                    library.recordProgress(movie.uri, 48, 60, false, origin.copy(version = newer), true)
                    val replay = library.pending(emptyList(), origin.owner).single()
                    assertEquals(48, replay.watch?.position)
                    assertEquals(before.watch?.baseline, replay.watch?.baseline)
                    library.acknowledge(replay, requireNotNull(newer.baseline))
                } finally {
                    runBlocking {
                        library.videos().find { it.uri == movie.uri }?.let { library.forget(it) }
                        app.refresh()
                    }
                    file.delete()
                }
            } finally {
                screen.runOnIdle {
                    app.preferences.allowSync(false)
                    source.disconnect()
                }
            }
        }
    }
}
