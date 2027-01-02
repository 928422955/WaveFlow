package dev.waveflow.android

import android.media.session.PlaybackState
import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.ui.Modifier
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import uniffi.waveflow_mobile.connectSource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class StreamRecoveryTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 飞牛首页直接播放具体分集，服务端不再列出时仍按该版本的本机断点续播。 */
    @Test
    fun resumeEpisodeOnHome() = checkEpisodeResume(fromSeries = false)

    /** 续播接口不可用时，从剧集页观看也能在首页留下具体分集的断点。 */
    @Test
    fun resumeFromSeries() = checkEpisodeResume(fromSeries = true)

    /** 切换原片失败保留旧会话，重试成功后在新版本同一位置保持暂停。 */
    @Test
    fun changeEdition() = checkEpisodeResume(fromSeries = false, changeEdition = true)

    /** 首次从指定入口播放并修改断点，第二次必须经首页打开原版本。 */
    private fun checkEpisodeResume(fromSeries: Boolean, changeEdition: Boolean = false) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture") == "true")
        val host = screen.activity
        val app = host.application as WaveFlowApp
        val source = app.source
        screen.waitUntil(12_000) { !source.restoring && !source.listingServers }
        check(source.servers.isEmpty() && source.catalog.feeds.isEmpty() && !app.preferences.sync)
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        check(bytes.isNotEmpty())
        val listed = AtomicBoolean(true)
        val allowOther = AtomicBoolean(false)
        val damaged = AtomicBoolean(false)
        val attemptedOther = AtomicBoolean(false)
        val requests = CopyOnWriteArrayList<String>()
        val episode = """{"Id":"third","Type":"Episode","ParentIndexNumber":3,"IndexNumber":3,
            "SeriesName":"Harbor","Name":"Chapter","SeriesId":"show","SeasonId":"season3",
            "RunTimeTicks":600000000,"PlaySessionId":"fixture",
            "MediaSources":[{"Id":"other","Name":"Alternate"},{"Id":"main","Name":"Original"}],
            "UserData":{"PlaybackPositionTicks":180000000,"MediaSourceId":"main","LastPlayedDate":"${Instant.now()}"}}"""
        val title = "Harbor · S03E03 · Chapter"
        val fourth = """{"Id":"fourth","Type":"Episode","ParentIndexNumber":3,"IndexNumber":4,"Name":"Return"}"""
        val nextTitle = "Harbor · S03E04 · Return"
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 目录仅有整剧和电影，只有续播接口会列出单集；拒绝上传和其他原片。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    val path = url.encodedPath
                    requests.add(path)
                    return when (path) {
                        "/Users/AuthenticateByName" -> MockResponse().setBody(
                            """{"User":{"Id":"tester"},"AccessToken":"fixture"}""",
                        )
                        "/Users/tester/Views" -> MockResponse().setBody(
                            """{"Items":[{"Id":"shelf","Type":"CollectionFolder","Name":"Cinema"}]}""",
                        )
                        "/Users/tester/Items" -> MockResponse().setBody(
                            """{"Items":[{"Id":"show","Type":"Series","Name":"Harbor","IsFolder":true},
                                {"Id":"film","Type":"Movie","Name":"Another movie","RunTimeTicks":600000000,
                                "UserData":{"PlaybackPositionTicks":80000000}}]}""",
                        )
                        "/Shows/show/Seasons" -> MockResponse().setBody(
                            """{"Items":[{"Id":"season2","Type":"Season","Name":"Season Two","IndexNumber":2},
                                {"Id":"season3","Type":"Season","Name":"Season Three","IndexNumber":3}]}""",
                        )
                        "/Shows/show/Episodes" -> if (url.queryParameter("SeasonId") == "season2") {
                            MockResponse().setBody("""{"Items":[{"Id":"old","Name":"Before","Type":"Episode","IndexNumber":1}]}""")
                        } else {
                            MockResponse().setBody("""{"Items":[$episode,$fourth]}""")
                        }
                        "/Users/tester/Items/Resume" -> when {
                            fromSeries -> MockResponse().setResponseCode(404)
                            listed.get() -> MockResponse().setBody("""{"Items":[$episode]}""")
                            else -> MockResponse().setBody("""{"Items":[]}""")
                        }
                        "/Users/tester/Items/third", "/Items/third/PlaybackInfo" -> MockResponse().setBody(episode)
                        "/Videos/third/stream" -> {
                            val version = url.queryParameter("MediaSourceId")
                            if (version == "other" && changeEdition) {
                                attemptedOther.set(true)
                            }
                            if (version != "main" && (version != "other" || !allowOther.get())) {
                                return MockResponse().setResponseCode(404)
                            }
                            val range = requireNotNull(request.getHeader("Range"))
                            val start = range.substringAfter('=').substringBefore('-').toInt()
                            val end = minOf(bytes.lastIndex, range.substringAfter('-').toInt())
                            val payload = if (version == "other" && damaged.get()) { ByteArray(bytes.size) } else { bytes }
                            MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                                .setHeader("Content-Type", "video/mp4")
                                .setBody(Buffer().write(payload, start, end - start + 1))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                screen.runOnIdle {
                    source.choose(Provider.FN)
                    source.connect("http://127.0.0.1:${service.port}", "tester", "fixture")
                }
                screen.waitUntil(12_000) { source.folder != null && !source.loading }
                screen.runOnIdle { source.refreshHome() }
                screen.waitUntil(15_000) { source.catalog.section("Series").isNotEmpty() }
                val initial = source.catalog.section("Resume").map { it.entry.key }.toSet()
                val expected = if (fromSeries) { setOf("video:film") } else { setOf("video:third", "video:film") }
                assertTrue(initial == expected)
                for (second in listOf(18, 32)) {
                    val chooseEpisode = fromSeries && listed.get()
                    if (chooseEpisode) {
                        screen.waitUntil(12_000) { screen.onNodeWithTag("home-feature").isDisplayed() }
                        screen.onNodeWithTag("home-feature").performSemanticsAction(SemanticsActions.OnClick)
                        screen.waitUntil(12_000) { !source.loading && source.folder?.key == "season:show:season2" }
                        screen.onNodeWithTag("series-season-0").performScrollTo().assertIsSelected()
                        val third = screen.onNodeWithTag("series-season-1")
                        third.performClick()
                        screen.waitUntil(12_000) { !source.loading && source.folder?.episodes?.size == 2 }
                        third.assertIsSelected()
                        screen.onNodeWithTag("series-play").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                    } else {
                        val latest = source.catalog.section("Resume").first()
                        assertTrue(latest.entry.name, latest.entry.name == title)
                        screen.waitUntil(12_000) { screen.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
                        screen.onNodeWithText(title).performSemanticsAction(SemanticsActions.OnClick)
                    }
                    screen.waitUntil(18_000) { host.mediaController?.playbackState?.state == PlaybackState.STATE_PLAYING }
                    val controller = requireNotNull(host.mediaController)
                    controller.transportControls.pause()
                    screen.waitUntil(6000) { controller.playbackState?.state == PlaybackState.STATE_PAUSED }
                    val actual = requireNotNull(controller.playbackState).position / 1000
                    assertTrue("Expected $second seconds, got $actual", actual in second.toLong()..second + 5L)
                    screen.waitUntil(12_000) { screen.onAllNodesWithTag("playback-cover").fetchSemanticsNodes().isEmpty() }
                    if (listed.getAndSet(false)) {
                        controller.transportControls.seekTo(32_000L)
                        screen.waitUntil(6000) { controller.playbackState?.position == 32_000L }
                        if (changeEdition) {
                            screen.onNodeWithTag("quality-button").performClick()
                            screen.onNodeWithTag("quality-tab-SOURCE").assertIsSelected()
                            val alternate = screen.onNodeWithTag("edition-0")
                            alternate.performClick()
                            screen.waitUntil(8000) {
                                attemptedOther.get() && !alternate.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
                            }
                            assertTrue(host.mediaController === controller && controller.playbackState?.position == 32_000L)
                            allowOther.set(true)
                            damaged.set(true)
                            alternate.performClick()
                            screen.waitUntil(18_000) {
                                host.mediaController !== controller && host.mediaController?.playbackState?.state == PlaybackState.STATE_PAUSED &&
                                    screen.onNodeWithTag("quality-button").isDisplayed()
                            }
                            val restored = requireNotNull(host.mediaController)
                            assertTrue(restored.playbackState?.position == 32_000L)
                            damaged.set(false)
                            screen.onNodeWithTag("quality-button").performClick()
                            screen.onNodeWithTag("edition-1").assertIsSelected()
                            alternate.performClick()
                            screen.waitUntil(12000) {
                                host.mediaController !== restored && host.mediaController?.playbackState?.state == PlaybackState.STATE_PAUSED &&
                                    screen.onAllNodesWithTag("playback-cover").fetchSemanticsNodes().isEmpty()
                            }
                            assertTrue(host.mediaController?.playbackState?.position == 32_000L)
                            assertTrue(requests.none { it.startsWith("/Sessions/") })
                            screen.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
                            screen.waitUntil(12_000) { host.mediaController == null }
                            return
                        }
                    } else {
                        controller.transportControls.seekTo(58_000L)
                        screen.waitUntil(6000) { controller.playbackState?.position == 58_000L }
                        controller.transportControls.play()
                        screen.waitUntil(12_000) { host.mediaController == null }
                    }
                    screen.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
                    screen.waitUntil(12_000) { host.mediaController == null }
                    if (chooseEpisode) {
                        screen.waitUntil(12_000) { screen.onNodeWithTag("series-detail").isDisplayed() }
                        screen.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
                        screen.waitUntil(12_000) { screen.onNodeWithTag("home-feature").isDisplayed() }
                    }
                    if (second == 18) {
                        screen.runOnIdle { source.refreshHome(reload = true) }
                        screen.waitUntil(12_000) {
                            source.catalog.feeds.single().sections["Resume"]?.none { it.entry.key == "video:third" } == true &&
                                (source.catalog.section("Resume").singleOrNull { it.entry.key == "video:third" }?.entry?.position ?: 0) in 32..37
                        }
                        assertTrue(requests.count { it == "/Shows/show/Episodes" } == if (fromSeries) { 2 } else { 0 })
                    } else {
                        screen.waitUntil(15_000) {
                            source.catalog.section("History").any { it.entry.key == "video:third" && it.entry.finished }
                        }
                        screen.waitUntil(10_000) {
                            source.catalog.section("History").any { it.following?.key == "video:fourth" }
                        }
                        val next = source.catalog.section("History").first { it.following?.key == "video:fourth" }.following
                        assertTrue("Unexpected following title: ${next?.name}", next?.name == nextTitle)
                        screen.waitUntil(10_000) { screen.onAllNodesWithText(nextTitle).fetchSemanticsNodes().isNotEmpty() }
                        assertTrue(source.catalog.section("History").any { it.entry.key == "video:third" && it.entry.finished })
                        assertTrue(source.catalog.section("Resume").none { it.entry.key == "video:third" })
                    }
                }
                assertTrue(requests.count { it == "/Videos/third/stream" } >= 2)
                assertTrue(requests.count { it == "/Shows/show/Episodes" } == if (fromSeries) { 2 } else { 1 })
                assertTrue(requests.none { it.startsWith("/Videos/fourth/") || it == "/Items/fourth/PlaybackInfo" })
                assertTrue(requests.none { it.startsWith("/Sessions/") })
            } finally {
                screen.runOnIdle {
                    val owner = source.artworkOwner
                    if (owner != null) {
                        for (pending in app.library.pending(emptyList(), owner)) {
                            app.library.acknowledge(pending, "fixture")
                        }
                    }
                    source.disconnect()
                }
            }
        }
    }

    /** 真实飞牛协议回环：只取点选的外挂，首个地址无效时尝试备用地址，并由内核确认。 */
    @Test
    fun chooseServerCaption() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture") == "true")
        val host = screen.activity
        val app = host.application as WaveFlowApp
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        val requested = CopyOnWriteArrayList<String>()
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 模拟带两条外挂的原片，第二条为带 BOM 的中文文本。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path == "/Users/AuthenticateByName") {
                        return MockResponse().setBody("""{"User":{"Id":"tester"},"AccessToken":"fixture"}""")
                    }
                    if (request.getHeader("X-Emby-Token") != "fixture") {
                        return MockResponse().setResponseCode(401)
                    }
                    if (path == "/Items/sample/PlaybackInfo") {
                        return MockResponse().setBody("""{"MediaSources":[{"Id":"hd","MediaStreams":[
                            {"Type":"Subtitle","IsExternal":true,"Index":3,"Language":"eng","Codec":"srt"},
                            {"Type":"Subtitle","IsExternal":true,"Index":6,"Language":"chi","Codec":"srt","DisplayTitle":"Simplified"}
                        ]}]}""")
                    }
                    if (path.contains("/Subtitles/")) {
                        requested.add(path)
                        if (path == "/Videos/sample/hd/Subtitles/6/Stream.srt") {
                            val text = "WEBVTT\n\n00:00:00.000 --> 00:00:59.000\n外挂测试\n"
                            return MockResponse().setBody(Buffer().write(text.toByteArray(Charsets.UTF_16)))
                        }
                        return MockResponse().setBody("<html>error</html>")
                    }
                    val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(404)
                    val start = range.substringAfter('=').substringBefore('-').toInt()
                    val end = minOf(bytes.lastIndex, range.substringAfter('-').toInt())
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                        .setHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            val transfer = WifiTransfer(app)
            val network = transfer.downloadNetwork()
            val id = UUID.randomUUID().toString()
            val uri = app.library.copyUri(id)
            val request = runBlocking {
                val connection = connectSource("fn", "http://127.0.0.1:${service.port}", "tester", "sample")
                try {
                    connection.transfer("video:sample", "hd")
                } finally {
                    connection.close()
                }
            }
            val stream = OnlineFile(OnlineMovie(uri, "Sample", 0, network, request), transfer.openSession(network))
            val player = LocalPlayer(app, uri, stream.open(app), emptyList(), stream)
            try {
                screen.runOnUiThread {
                    host.setContent { Playback(player, host.window, "Sample", {}, null, null, {}, true) }
                }
                val choice = screen.onNodeWithTag("server-caption-1")
                screen.waitUntil(12_000) { choice.isDisplayed() }
                assertTrue(requested.isEmpty())
                choice.performClick()
                screen.waitUntil(8_000) { player.subtitles.any { it.selected && it.name.contains("Simplified") } }
                assertTrue(requested == listOf("/Videos/sample/hd/Subtitles/6/0/Stream.srt", "/Videos/sample/hd/Subtitles/6/Stream.srt"))
                val saved = app.library.captions.files(uri).single()
                assertTrue(saved.name == "1.chi.vtt" && saved.readText().contains("外挂测试"))
                assertTrue(player.activeCaption == saved)
                choice.assertDoesNotExist()
            } finally {
                screen.runOnUiThread { player.close() }
                app.library.captions.remove(id)
            }
        }
    }

    /** 在线拖动走独立的受限取帧请求，不拉动原片描述符或提交预览秒数。 */
    @Test
    fun independentPreview() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = screen.activity.application as WaveFlowApp
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        val input = shell.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        val budget = AtomicLong()
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 只返回有效视频区间，累计客户端申请的全部预览字节数。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                    val start = range.substringAfter('=').substringBefore('-').toInt()
                    val end = minOf(bytes.lastIndex, range.substringAfter('-').toInt())
                    val length = end - start + 1
                    budget.addAndGet(length.toLong())
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                        .setHeader("Content-Type", "video/mp4").setHeader("ETag", "\"sample\"")
                        .setBody(Buffer().write(bytes, start, length))
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            val transport = WifiTransfer(app)
            val network = transport.downloadNetwork()
            val stream = runBlocking {
                val connection = connectSource("http", "http://127.0.0.1:${service.port}/Preview.mp4", "", "")
                try {
                    val movie = OnlineMovie(app.library.copyUri("preview"), "Preview", 0, network, connection.transfer("stream", "file"))
                    OnlineFile(movie, transport.openSession(network))
                } finally {
                    connection.close()
                }
            }
            val file = stream.open(app)
            budget.set(0)
            val player = screen.runOnUiThread { LocalPlayer(app, app.library.copyUri("preview"), file, emptyList(), stream) }
            val controls = PlayerControls()
            try {
                screen.runOnUiThread {
                    controls.previewAt(player, 22)
                    screen.activity.setContent { SeekPreview(player, controls, Modifier) }
                }
                screen.waitUntil(10000) { screen.onNodeWithContentDescription(app.getString(R.string.seek_frame)).isDisplayed() }
                screen.runOnIdle {
                    controls.finish(player, false)
                    controls.previewAt(player, player.displaySeconds)
                    controls.finish(player, true)
                    assertTrue(!controls.scrubbing && controls.preview == null)
                }
                assertTrue(player.seconds == 0 && !stream.interrupted)
                assertTrue(budget.get() in 1..(6L * 1024 * 1024))
                assertTrue(stream.onRead(0, 4096, ByteArray(4096)) == 4096)
            } finally {
                screen.runOnUiThread { player.close() }
            }
        }
    }

    /** 中途拒绝后续区间，确认不会误判完播；原服务恢复后，从原页面重试。 */
    @Test
    fun retryInterruptedStream() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture") == "true")
        val app = screen.activity.application as WaveFlowApp
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        val input = shell.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        val boundary = bytes.size / 2
        assertTrue(boundary > 2 * 1024 * 1024)
        val drop = CountDownLatch(1)
        val unavailable = AtomicBoolean(true)
        val rejectAll = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        val rejected = AtomicBoolean(false)
        MockWebServer().use { service ->
            service.dispatcher = object : Dispatcher() {
                /** 只提供显式请求的范围，故障期间首段仍可正常解码。 */
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                    val start = range.substringAfter('=').substringBefore('-').toInt()
                    if (rejectAll.get() || (start >= boundary && unavailable.get())) {
                        drop.await(8, TimeUnit.SECONDS)
                        rejected.set(true)
                        return MockResponse().setResponseCode(503)
                    }
                    val end = minOf(if (unavailable.get()) { boundary - 1 } else { bytes.lastIndex }, range.substringAfter('-').toInt())
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                        .setHeader("Content-Type", "video/mp4")
                        .setHeader("ETag", if (changed.get()) { "\"different\"" } else { "\"fixture\"" })
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                }
            }
            service.start(InetAddress.getByName("127.0.0.1"), 0)
            screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
            screen.onNodeWithText(app.getString(Provider.HTTP.label)).performScrollTo().performClick()
            screen.onNode(hasSetTextAction()).performTextInput("127.0.0.1:${service.port}/Recovery.mp4")
            screen.onNodeWithText(app.getString(R.string.connect)).performScrollTo().performClick()
            screen.waitUntil(8000) { app.source.folder != null }
            screen.onNodeWithText("Recovery.mp4").performClick()
            screen.waitUntil(8000) { app.source.editions != null && !app.source.loading }
            screen.onNodeWithTag("movie-play").performScrollTo().performClick()
            val time = screen.onNodeWithContentDescription(app.getString(R.string.player_time))
            screen.waitUntil(12000) { time.isDisplayed() }
            try {
                time.performSemanticsAction(SemanticsActions.SetProgress) { it(12f) }
                screen.waitUntil(6000) { time.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current >= 13f }
                time.performSemanticsAction(SemanticsActions.SetProgress) { it(48f) }
            } finally {
                drop.countDown()
            }
            val retry = screen.onNodeWithText(app.getString(R.string.retry))
            screen.waitUntil(15000) { retry.isDisplayed() }
            assertTrue(rejected.get())
            screen.onNodeWithContentDescription(app.getString(R.string.replay)).assertDoesNotExist()
            rejectAll.set(true)
            retry.performClick()
            screen.waitUntil(8000) { screen.onNodeWithText(app.getString(R.string.network_failed)).isDisplayed() }
            rejectAll.set(false)
            unavailable.set(false)
            changed.set(true)
            retry.performClick()
            screen.waitUntil(8000) { screen.onNodeWithText(app.getString(R.string.wrong_version)).isDisplayed() }
            changed.set(false)
            retry.performClick()
            screen.waitUntil(12000) { time.isDisplayed() }
            screen.onNodeWithContentDescription(app.getString(R.string.pause)).performClick()
            val resumed = time.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
            assertTrue("Unexpected resume: $resumed", resumed in 11f..20f)
            screen.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            screen.waitUntil(8000) { screen.onNodeWithTag("movie-play").isDisplayed() }
            screen.runOnIdle { app.source.disconnect() }
        }
    }
}
