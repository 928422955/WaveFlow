package dev.waveflow.android

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class FnDownloadTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 仅显式指定样片时读取专用模拟器中的一分钟视频，默认不依赖外部文件。 */
    private fun fixture(): ByteArray {
        if (InstrumentationRegistry.getArguments().getString("fixture") != "true") {
            return ByteArray(1024 * 1024) { (it % 251).toByte() }
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val descriptor = automation.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            .also { check(it.size > 1024 * 1024) }
    }

    /** 仅在内存中生成小尺寸解码样本，避免依赖外部图床。 */
    private fun poster(): ByteArray {
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF99512E.toInt())
        return ByteArrayOutputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            stream.toByteArray()
        }
    }

    /** 等待异步目录或下载状态可见，再通过真实 Compose 控件操作。 */
    private fun click(label: String) {
        screen.waitUntil(15_000) { screen.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithText(label).performClick()
    }

    /** 从通用添加面板选择来源，首页不再显示特定服务商名称。 */
    private fun chooseServer() {
        val app = screen.activity
        screen.onNodeWithText(app.getString(R.string.fn_title)).assertDoesNotExist()
        val add = app.getString(R.string.source_add)
        screen.waitUntil(10_000) { screen.onAllNodesWithContentDescription(add).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithContentDescription(add).performClick()
        click(app.getString(R.string.fn_title))
    }

    /** 暂停后断开连接并重建页面，不自动恢复旧账号传输。 */
    private fun checkDisconnected(service: MockWebServer, title: String): SemanticsMatcher {
        val app = screen.activity.application as WaveFlowApp
        val source = app.source
        click(app.getString(R.string.pause_download))
        screen.waitUntil(5_000) { !source.running }
        val task = source.downloads.single { it.title == title }
        assertEquals(R.string.download_paused, task.error)
        assertTrue(task.received > 0)
        val requests = service.requestCount
        screen.runOnIdle { source.disconnect() }
        screen.activityRule.scenario.recreate()
        screen.onNodeWithText(app.getString(R.string.manage_copies)).assertExists()
        val reconnect = hasTestTag("download-action-${task.id}") and hasText(app.getString(R.string.connect))
        screen.onNode(reconnect).assertExists()
        assertTrue(source.folder == null && !source.loading && !source.running)
        assertEquals(requests, service.requestCount)
        assertTrue(!source.matches(task))
        return reconnect
    }

    /** 用回环桩的临时端口登录，不向测试报告输出表单内容。 */
    private fun login(port: Int, user: String, reconnecting: Boolean = false) {
        val fields = screen.onAllNodes(hasSetTextAction())
        fields[0].performTextInput("http://127.0.0.1:$port")
        fields[1].performTextInput(user)
        fields[2].performTextInput("sample")
        val connect = screen.activity.getString(R.string.connect)
        screen.onNodeWithText(connect).performScrollTo().performClick()
        val destination = if (reconnecting) { screen.activity.getString(R.string.active_tasks) } else { "Test Cinema" }
        screen.waitUntil(10_000) { screen.onAllNodesWithText(destination).fetchSemanticsNodes().isNotEmpty() }
    }

    /** 设备状态切换只用于专用模拟器，命令输出不进入日志。 */
    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
    }

    /** 只允许在显式指定的 Android 模拟器上熄屏，异常退出也恢复唤醒状态。 */
    private fun checkScreenOff(part: File) {
        val context = screen.activity.applicationContext
        val power = context.getSystemService(PowerManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        check(shell("getprop ro.kernel.qemu") == "1" && power.isInteractive)
        try {
            shell("input keyevent KEYCODE_SLEEP")
            SystemClock.sleep(800)
            assertTrue(!power.isInteractive)
            val before = part.length()
            SystemClock.sleep(1500)
            assertTrue(!power.isInteractive)
            assertTrue(part.length() > before)
            assertTrue(notifications.activeNotifications.any { it.notification.channelId == "offline_transfers" })
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
    }

    /** 切到蜂窝后手动重试不解析原片、不传输视频；恢复 Wi-Fi 后仍需主动继续。 */
    private fun checkCellular(part: File, resolutions: AtomicInteger, streams: AtomicInteger) {
        val context = screen.activity.applicationContext
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = { manager.getNetworkCapabilities(manager.activeNetwork) }
        check(shell("getprop ro.kernel.qemu") == "1" &&
            active()?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        val resolved = resolutions.get()
        val downloaded = streams.get()
        try {
            shell("svc wifi disable")
            screen.waitUntil(10_000) {
                active()?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                    screen.onAllNodesWithText(context.getString(R.string.pause_download)).fetchSemanticsNodes().isEmpty()
            }
            val paused = part.length()
            val resume = context.getString(R.string.download_continue)
            val action = hasText(resume) or hasText(context.getString(R.string.retry))
            screen.waitUntil(15_000) {
                manager.activeNetwork == (context as WaveFlowApp).defaultNetwork &&
                    screen.onAllNodes(action).fetchSemanticsNodes().size == 1
            }
            screen.onNode(action).performClick()
            screen.waitForIdle()
            assertTrue(runCatching { WifiTransfer(context as WaveFlowApp).downloadNetwork() }.exceptionOrNull() is DownloadError)
            assertEquals(resolved, resolutions.get())
            assertEquals(downloaded, streams.get())
            assertEquals(paused, part.length())
        } finally {
            shell("svc wifi enable")
            screen.waitUntil(45_000) {
                active()?.allowsDownload() == true && manager.activeNetwork == (context as WaveFlowApp).defaultNetwork
            }
        }
        assertEquals(resolved, resolutions.get())
        assertEquals(downloaded, streams.get())
    }

    /** 整季取消其中一集，核对多版本选择、下载顺序和缺集时的停止行为。 */
    @Test
    fun seasonWithGap() = downloadSeason(false)

    @Test
    fun damagedCopyAndMissingOriginal() = downloadSeason(true)

    private fun downloadSeason(damage: Boolean) {
        val context = screen.activity.applicationContext
        val library = VideoLibrary(context)
        val journey = context.getSharedPreferences("test_journey", Context.MODE_PRIVATE)
        val priorCopies = journey.getStringSet("copies", emptySet()).orEmpty()
        if (!damage && priorCopies.isNotEmpty() && InstrumentationRegistry.getArguments().getString("fixture") == "true") {
            val previous = library.videos().filter { it.downloaded && it.uri.toString() in priorCopies }
            runBlocking {
                for (copy in previous) {
                    val number = copy.episode?.number ?: continue
                    if (copy.title.startsWith("Episode $number-") && copy.info.overview == "Offline synopsis $number") {
                        library.forget(copy)
                    }
                }
            }
            journey.edit().remove("copies").commit()
        }
        val bytes = fixture()
        val requests = CopyOnWriteArrayList<String>()
        val updates = CopyOnWriteArrayList<String>()
        val otherDevice = AtomicInteger()
        val subtitleRequests = AtomicInteger()
        val probes = CopyOnWriteArrayList<String>()
        val suffix = System.nanoTime() % 100000
        val titles = (1..4).associateWith { "Episode $it-$suffix" }
        var retain = false
        val series = titles.entries.joinToString(",") { (index, title) ->
            """{"Id":"ep$index","Type":"Episode","Name":"$title","IndexNumber":$index,
                "RunTimeTicks":600000000,"Overview":"Offline synopsis $index","ImageTags":{"Primary":"still$index"}}"""
        }
        val service = MockWebServer()
        service.dispatcher = object : Dispatcher() {
            /** 单集元数据与原片响应分离，测试只记录条目和版本，不记录请求头。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = requireNotNull(request.requestUrl)
                val path = url.encodedPath
                return when {
                    path == "/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"tester"},"AccessToken":"test-only"}""",
                    )
                    path == "/Users/tester/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"show","Type":"Series","Name":"Test Cinema"}]}""",
                    )
                    path == "/Users/tester/Items/show" -> MockResponse().setBody(
                        """{"Id":"show","Type":"Series","Name":"Test Cinema","Overview":"Test synopsis","ProductionYear":2006,
                            "People":[{"Name":"Test actor","Type":"Actor","Role":"Sample role"}],"ImageTags":{"Primary":"series"}}""",
                    )
                    path == "/Shows/show/Seasons" -> MockResponse().setBody(
                        """{"Items":[{"Id":"first","Type":"Season","Name":"Season One","IndexNumber":1}]}""",
                    )
                    path == "/Shows/show/Episodes" -> MockResponse().setBody("""{"Items":[$series]}""")
                    path == "/Items/ep4/Images/Primary" -> MockResponse().setBody("<html>Login</html>")
                    path.endsWith("/Images/Primary") -> MockResponse().setBody(Buffer().write(poster()))
                    path.startsWith("/Users/tester/Items/") || path.endsWith("/PlaybackInfo") -> {
                        val id = path.removeSuffix("/PlaybackInfo").substringAfterLast('/')
                        val extra = if (id == "ep2") {
                            """,{"Id":"second","Name":"Alternate","MediaStreams":[
                                {"Type":"Subtitle","IsExternal":true,"Codec":"srt","Index":4,"Language":"eng"},
                                {"Type":"Subtitle","IsExternal":true,"Codec":"srt","Index":5,"Language":"bad"}
                            ]}"""
                        } else {
                            ""
                        }
                        val version = if (id == "ep2") { "second" } else { "hd" }
                        val played = updates.contains("ep2:second:600000000:/Sessions/Playing/Stopped") && id == "ep2"
                        val ticks = if (id == "ep1") { otherDevice.get() * 10_000_000L } else { 0L }
                        MockResponse().setBody(
                            """{"Id":"$id","Type":"Episode","MediaSources":[{"Id":"hd","Name":"HD"}$extra],
                                "PlaySessionId":"offline","RunTimeTicks":600000000,
                                "UserData":{"MediaSourceId":"$version","PlaybackPositionTicks":$ticks,"Played":$played}}""",
                        )
                    }
                    path.startsWith("/Sessions/Playing") -> {
                        val event = JSONObject(request.body.readUtf8())
                        updates.add(listOf(event.getString("ItemId"), event.getString("MediaSourceId"),
                            event.getLong("PositionTicks"), path).joinToString(":"))
                        MockResponse().setResponseCode(204)
                    }
                    path == "/Videos/ep2/second/Subtitles/4/Stream.srt" -> when (subtitleRequests.incrementAndGet()) {
                        1 -> MockResponse().setBody("1\n00:00:00,000 --> 00:00:59,000\nOffline subtitles\n")
                        2 -> MockResponse().setBody("WEBVTT\n\n00:00:00.000 --> 00:00:59.000\nUpdated subtitles\n")
                        3 -> MockResponse().setBody("1\n00:00:00,000 --> 00:00:59,000\n\n")
                        else -> MockResponse().setResponseCode(503)
                    }
                    path.contains("/Subtitles/5/") -> MockResponse().setBody("<html>Login</html>")
                    path.endsWith("/stream") -> {
                        if (request.getHeader("Range") == "bytes=0-0") {
                            probes.add(url.pathSegments[1] + ":" + url.queryParameter("MediaSourceId"))
                            return MockResponse().setResponseCode(206).setHeader("Content-Type", "application/octet-stream")
                                .setHeader("Content-Range", "bytes 0-0/${bytes.size}").setBody(Buffer().write(bytes, 0, 1))
                        }
                        requests.add(url.pathSegments[1] + ":" + url.queryParameter("MediaSourceId"))
                        if (damage && (path == "/Videos/ep1/stream" || requests.size == 4)) {
                            return MockResponse().setResponseCode(404)
                        }
                        MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(bytes))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        service.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            chooseServer()
            login(service.port, "tester")
            click("Test Cinema")
            screen.waitUntil(8_000) { screen.onAllNodesWithTag("series-detail").fetchSemanticsNodes().isNotEmpty() }
            screen.waitUntil(8_000) {
                screen.onAllNodesWithTag("series-art", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    screen.onAllNodesWithTag("episode-art", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            val source = (context as WaveFlowApp).source
            val episodes = requireNotNull(source.folder).episodes
            var stream: PlaybackOrigin? = null
            screen.runOnIdle { source.playEpisode(episodes.first(), null) { stream = it.origin } }
            screen.waitUntil(8_000) { screen.runOnUiThread { stream != null && !source.loading } }
            screen.runOnIdle {
                val first = requireNotNull(stream)
                assertEquals(episodes[1].key, source.following(first)?.entry?.key)
                assertTrue(source.following(first.copy(owner = "other")) == null)
                assertTrue(source.following(first.copy(season = "other")) == null)
                assertTrue(source.following(first.copy(entry = episodes.last())) == null)
                assertTrue(requests.isEmpty())
            }
            screen.onNodeWithText("Season One").assertDoesNotExist()
            screen.onNodeWithText("Test synopsis").assertExists()
            val playFirst = context.getString(R.string.play) + " · " + context.getString(R.string.series_number, 1)
            screen.onNode(hasTestTag("series-play") and hasText(playFirst)).assertExists()
            screen.onNodeWithTag("series-all").performScrollTo().performClick()
            screen.onNodeWithTag("episode-option-2").performClick().assertIsSelected()
            val playThird = context.getString(R.string.play) + " · " + context.getString(R.string.series_number, 3)
            screen.onNode(hasTestTag("preview-play") and hasText(playThird)).assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
            screen.onNode(hasTestTag("series-play") and hasText(playFirst)).assertExists()
            assertTrue(requests.isEmpty())
            screen.onNodeWithContentDescription(context.getString(R.string.series_download)).performClick()
            click(context.getString(R.string.series_all_available))
            screen.onNodeWithTag("episode-option-2").performClick()
            click(context.getString(R.string.choose_versions, 3))
            click("#2 Alternate")
            assertTrue(probes.isEmpty())
            click(context.getString(R.string.check_size))
            screen.waitUntil(10_000) {
                screen.onAllNodesWithText(context.getString(R.string.check_size)).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(listOf("ep1:hd", "ep2:second", "ep4:hd"), probes.toList())
            assertTrue(requests.isEmpty())
            click(context.getString(R.string.batch_start, 3))
            if (damage) {
                screen.waitUntil(30_000) { !source.running && requests.size == 3 }
                assertEquals(listOf("ep1:hd", "ep2:second", "ep4:hd"), requests.toList())
                val failed = source.downloads.single { it.item == "video:ep1" }
                assertEquals(R.string.wrong_version, failed.error)
                assertTrue(!failed.autoResume)
                screen.runOnIdle { source.discard(failed) }
                screen.waitUntil(8_000) { !source.restoring }
                val copies = library.videos().filter { it.title in titles.values }.sortedBy { it.episode?.number }
                assertEquals(listOf(2, 4), copies.map { it.episode?.number })
                val copy = copies.first()
                val file = File(requireNotNull(copy.uri.path))
                RandomAccessFile(file, "rw").use { output ->
                    output.write(bytes.first().toInt() xor 1)
                }
                assertEquals(R.string.copy_damaged, library.inspect(copy).issue)
                screen.runOnIdle { assertTrue(source.repair(copy)) }
                screen.waitUntil(12_000) { !source.running && requests.size == 4 }
                assertTrue(file.exists() && file.length() == bytes.size.toLong())
                assertEquals(R.string.copy_damaged, library.inspect(copy).issue)
                val pending = source.downloads.single { it.item == "video:ep2" }
                assertTrue(pending.repair)
                screen.runOnIdle { source.retry(pending) }
                screen.waitUntil(12_000) { !source.running && requests.size == 5 }
                assertEquals(listOf("ep2:second", "ep2:second"), requests.takeLast(2))
                assertArrayEquals(bytes, file.readBytes())
                assertTrue(library.inspect(copy).issue == null)
                assertEquals(1, subtitleRequests.get())
                val original = library.captions.files(copy.uri).single()
                val empty = File(original.parentFile, "9.online.ass")
                assertTrue(empty.createNewFile())
                try {
                    assertEquals(listOf(original), library.captions.files(copy.uri))
                    val check = library.inspect(copy, verifyCaptions = true)
                    assertTrue(check.invalidCaptions && !check.missingCaptions)
                    assertEquals(1, check.tracks)
                } finally {
                    empty.delete()
                }
                assertTrue(original.delete())
                assertTrue(library.inspect(copy).missingCaptions)
                screen.runOnIdle { source.fetchCaptions(copy) }
                screen.waitUntil(8_000) { !source.fetchingCaptions }
                assertEquals(2, subtitleRequests.get())
                assertTrue(!library.inspect(copy).missingCaptions)
                assertEquals(5, requests.size)
                return
            }
            screen.waitUntil(30_000) { library.videos().count { it.title in titles.values } == 3 }
            assertEquals(listOf("ep1:hd", "ep2:second", "ep4:hd"), requests.toList())
            val copies = library.videos().filter { it.title in titles.values }.sortedBy { it.episode?.number }
            assertEquals(listOf(1, 2, 4), copies.map { it.episode?.number })
            assertEquals(copies[1], copies.first().episode?.next(copies))
            assertTrue(copies[1].episode?.next(copies) == null)
            assertEquals("0.eng.srt", library.captions.files(copies[1].uri).single().name)
            assertTrue(library.captions.files(copies.first().uri).isEmpty())
            assertEquals("Offline synopsis 1", copies.first().info.overview)
            assertEquals(120, BitmapFactory.decodeFile(copies.first().poster.path).height)
            assertTrue(!copies.last().poster.exists())
            screen.onNodeWithTag("series-detail").assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.series_download)).assertExists()
            screen.onNodeWithTag("series-tracks").performScrollTo().performClick()
            if (InstrumentationRegistry.getArguments().getString("fixture") == "true") {
                click(context.getString(R.string.play_and_choose_tracks))
                screen.waitUntil(15_000) { screen.onAllNodesWithTag("subtitle-action").fetchSemanticsNodes().isNotEmpty() }
                screen.onNodeWithText(context.getString(R.string.caption_search)).assertExists()
                screen.onNodeWithTag("subtitle-edit").performClick()
                screen.onNodeWithContentDescription(context.getString(R.string.clear)).performClick()
                screen.onNodeWithText(context.getString(R.string.search)).assertIsNotEnabled()
                screen.onNodeWithContentDescription(context.getString(R.string.cancel)).performClick()
                screen.waitUntil(3_000) {
                    screen.onAllNodesWithTag("subtitle-action").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithContentDescription(context.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
                screen.onNodeWithContentDescription(context.getString(R.string.player_speed)).performClick()
                screen.onNodeWithTag("rate-menu").assertExists()
                screen.onNodeWithContentDescription(context.getString(R.string.tracks)).assertExists()
                screen.onNodeWithTag("gesture-sheet").assertDoesNotExist()
                click("1.5×")
                screen.onNodeWithTag("rate-menu").assertDoesNotExist()
                screen.onNodeWithText("1.5×").assertExists()
                screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                screen.waitUntil(8_000) { screen.onAllNodesWithTag("series-detail").fetchSemanticsNodes().isNotEmpty() }
            } else {
                screen.onNodeWithText(context.getString(R.string.play_and_choose_tracks)).assertExists()
                screen.onNodeWithContentDescription(context.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
            }
            assertEquals(3, requests.size)
            repeat(2) { screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick() }
            click(context.getString(R.string.library))
            screen.onNode(hasTestTag("library-posters")).performScrollToNode(hasText(titles.getValue(1)))
            screen.onNode(hasText(titles.getValue(1)) and hasContentDescription(context.getString(R.string.downloaded))).assertExists()
            screen.onNodeWithText(titles.getValue(1)).performSemanticsAction(SemanticsActions.OnLongClick)
            screen.onNodeWithContentDescription(context.getString(R.string.favorite)).performClick()
            assertTrue(library.videos().single { it.title == titles.getValue(1) }.favorite)
            click(titles.getValue(1))
            val fetch = context.getString(R.string.fetch_subtitles)
            screen.onNodeWithText(fetch).performScrollTo().performClick()
            screen.waitUntil(8_000) {
                screen.onAllNodesWithText(context.getString(R.string.subtitles_missing)).fetchSemanticsNodes().isNotEmpty()
            }
            click("#2  " + titles.getValue(2))
            screen.onNodeWithText(titles.getValue(2)).assertExists()
            val original = library.captions.files(copies[1].uri).single()
            screen.onNodeWithText(fetch).performScrollTo().performClick()
            screen.waitUntil(8_000) {
                screen.onAllNodesWithText(context.getString(R.string.subtitles_saved)).fetchSemanticsNodes().isNotEmpty()
            }
            val updated = library.captions.files(copies[1].uri).single()
            assertEquals("0.eng.vtt", updated.name)
            assertTrue(!original.exists() && updated.readText().contains("Updated subtitles"))
            val expected = updated.readBytes()
            click(fetch)
            screen.waitUntil(8_000) {
                screen.onAllNodesWithText(context.getString(R.string.subtitles_failed)).fetchSemanticsNodes().isNotEmpty()
            }
            assertArrayEquals(expected, library.captions.files(copies[1].uri).single().readBytes())
            assertEquals(3, subtitleRequests.get())
            assertEquals(listOf("ep1:hd", "ep2:second", "ep4:hd"), requests.toList())
            val totalRequests = service.requestCount
            if (InstrumentationRegistry.getArguments().getString("fixture") == "true") {
                click(context.getString(R.string.play))
                screen.waitUntil(10_000) {
                    screen.onAllNodesWithText(" / 01:00", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithText("1.5×").assertExists()
                screen.onNodeWithContentDescription(context.getString(R.string.tracks)).performClick()
                click("eng")
                screen.onNodeWithText("eng").assertIsSelected()
                screen.onNodeWithContentDescription(context.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
                screen.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
                    .performSemanticsAction(SemanticsActions.SetProgress) { it(58f) }
                val stopped = context.getString(R.string.missing_episode)
                screen.waitUntil(10_000) { screen.onAllNodesWithText(stopped).fetchSemanticsNodes().isNotEmpty() }
                screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                click("#1  " + titles.getValue(1))
                val first = library.videos().single { it.title == titles[1] }
                assertTrue(first.played > 0)
                assertTrue(!first.finished)
                click(context.getString(if (first.position > 0) { R.string.resume } else { R.string.play }))
                screen.waitUntil(10_000) {
                    screen.onAllNodesWithText(" / 01:00", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
                    .performSemanticsAction(SemanticsActions.SetProgress) { it(20f) }
                val positions = linkedSetOf<String>()
                val deadline = SystemClock.elapsedRealtime() + 5_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val nodes = screen.onAllNodesWithText(" / 01:00", substring = true).fetchSemanticsNodes()
                    val clock = nodes.firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
                    if (clock != null) {
                        positions.add(clock)
                        if (clock.startsWith("00:2")) {
                            break
                        }
                    }
                    SystemClock.sleep(120)
                }
                assertTrue("Playback clocks after seek: $positions", positions.any { it.startsWith("00:2") })
                screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                screen.waitUntil(5_000) {
                    screen.onAllNodesWithContentDescription(context.getString(R.string.unfavorite)).fetchSemanticsNodes().isNotEmpty()
                }
                val saved = library.videos().single { it.title == titles[1] }.position
                assertTrue("Position saved on exit: $saved", saved in 19..29)
                screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                screen.waitUntil(5_000) {
                    screen.onAllNodesWithContentDescription(context.getString(R.string.source_add)).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(totalRequests, service.requestCount)
                otherDevice.set(45)
                screen.activityRule.scenario.recreate()
                chooseServer()
                login(service.port, "tester")
                assertTrue(updates.isEmpty())
                click(context.getString(R.string.sync_progress, 2))
                val retained = context.getString(R.string.sync_local, 1)
                screen.waitUntil(10_000) { screen.onAllNodesWithText(retained).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(listOf(
                    "ep2:second:600000000:/Sessions/Playing",
                    "ep2:second:600000000:/Sessions/Playing/Stopped",
                ), updates.toList())
                assertTrue(library.videos().single { it.title == titles[1] }.position in 19..29)
                if (InstrumentationRegistry.getArguments().getString("keepSeason") == "true") {
                    retain = journey.edit()
                        .putStringSet("copies", copies.map { it.uri.toString() }.toSet()).commit()
                    assertTrue(retain)
                }
            } else {
                assertEquals(totalRequests, service.requestCount)
            }
        } finally {
            service.shutdown()
            if (!retain) {
                runBlocking {
                    for (copy in library.videos().filter { it.title in titles.values && it.downloaded }) {
                        library.forget(copy)
                    }
                }
            }
        }
    }

    /** 登录、选片和原片传输都经过产品代码，测试结束时销毁进程内的回环桩。 */
    @Test
    fun resumeOnlyMatchingOriginal() {
        val bytes = fixture()
        val context = screen.activity.applicationContext
        val library = VideoLibrary(context)
        val downloads = File(context.filesDir, "downloads")
        val service = MockWebServer()
        val streams = AtomicInteger()
        val resolutions = AtomicInteger()
        val paths = CopyOnWriteArrayList<String>()
        val title = "Offline sample ${System.nanoTime() % 100000}"
        val original = """{"Id":"film","Type":"Movie","MediaSources":[
            {"Id":"hd","Name":"HD","Container":"mp4","Size":${bytes.size}},
            {"Id":"large","Name":"Large","Container":"mkv","Size":9000000000000000}
        ]}"""
        service.dispatcher = object : Dispatcher() {
            /** 模拟版本变化返回整片，只有新下载的后续请求允许正确续传。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = requireNotNull(request.requestUrl)
                paths.add(url.encodedPath)
                if (url.encodedPath == "/Users/AuthenticateByName") {
                    val account = if (request.body.readUtf8().contains("guest")) { "guest" } else { "tester" }
                    return MockResponse().setBody("""{"User":{"Id":"$account"},"AccessToken":"test-only"}""")
                }
                if (request.getHeader("X-Emby-Token") != "test-only") {
                    return MockResponse().setResponseCode(401)
                }
                return when (url.encodedPath) {
                    "/Users/tester/Views", "/Users/guest/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"movies","Name":"Test Cinema","IsFolder":true}]}""",
                    )
                    "/Users/tester/Items" -> MockResponse().setBody(
                        """{"Items":[{"Id":"film","Name":"$title","Type":"Movie","ImageTags":{"Primary":"front"},
                            "Overview":"Film overview","CommunityRating":8.2,"ProductionYear":2024,"Genres":["Drama"]}]}""",
                    )
                    "/Items/film/Images/Primary" -> MockResponse().setBody(Buffer().write(poster()))
                    "/Users/tester/Items/film" -> MockResponse().setBody(original)
                    "/Items/film/PlaybackInfo" -> {
                        resolutions.incrementAndGet()
                        MockResponse().setBody(original)
                    }
                    "/Videos/film/stream" -> {
                        if (url.queryParameter("MediaSourceId") != "hd" || url.queryParameter("Static") != "true") {
                            return MockResponse().setResponseCode(404)
                        }
                        val number = streams.incrementAndGet()
                        val range = request.getHeader("Range")
                        val result = MockResponse().setHeader("Content-Type", "video/mp4")
                        when (number) {
                            1, 3 -> {
                                if (range != null) {
                                    return MockResponse().setResponseCode(400)
                                }
                                val version = if (number == 1) { "old" } else { "new" }
                                result.setHeader("ETag", "\"$version\"").setBody(Buffer().write(bytes))
                                    .throttleBody(16 * 1024, 100, TimeUnit.MILLISECONDS)
                            }
                            2, 4 -> {
                                val expected = if (number == 2) { "\"old\"" } else { "\"new\"" }
                                val offset = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
                                if (offset == null || offset !in 1 until bytes.size || request.getHeader("If-Range") != expected) {
                                    return MockResponse().setResponseCode(400)
                                }
                                result.setHeader("ETag", "\"new\"")
                                if (number == 2) {
                                    return result.setBody(Buffer().write(bytes))
                                }
                                result.setResponseCode(206)
                                    .setHeader("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
                                    .setBody(Buffer().write(bytes, offset, bytes.size - offset))
                            }
                            else -> MockResponse().setResponseCode(400)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        service.start(InetAddress.getByName("127.0.0.1"), 0)
        val arguments = InstrumentationRegistry.getArguments()
        val keep = arguments.getString("fixture") == "true" && arguments.getString("keepSeason") != "true"
        val existing = library.videos().map { it.uri }.toSet()
        val previousParts = downloads.listFiles().orEmpty().toSet()
        try {
            chooseServer()
            login(service.port, "tester")
            click("Test Cinema")
            screen.waitUntil(8_000) { screen.onAllNodesWithTag("source_poster", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val beforeSearch = paths.size
            val filter = screen.onNode(hasSetTextAction())
            filter.performTextReplacement("not-in-this-folder")
            screen.onNodeWithText(context.getString(R.string.results_empty)).assertExists()
            filter.performTextReplacement("drAMA 2024")
            click(title)
            screen.onNodeWithText("Film overview").assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
            screen.onNodeWithText("drAMA 2024").assertExists()
            click(title)
            screen.waitUntil(8_000) { screen.onAllNodesWithText("Film overview").fetchSemanticsNodes().isNotEmpty() }
            val expectedDetails = List(2) { "/Users/tester/Items/film" }
            assertEquals(expectedDetails, paths.drop(beforeSearch).filterNot { it == "/v/" })
            assertEquals(0, streams.get())
            screen.onNodeWithTag("movie-play").assertExists()
            screen.onNodeWithText("MP4").assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.play_edition)).performClick()
            click("#2 Large")
            screen.onNodeWithText("MKV").assertExists()
            screen.onNodeWithText("MP4").assertDoesNotExist()
            assertEquals(expectedDetails, paths.drop(beforeSearch).filterNot { it == "/v/" })
            assertEquals(0, resolutions.get())
            assertEquals(0, streams.get())
            screen.onNodeWithContentDescription(context.getString(R.string.originals)).performClick()
            screen.waitUntil(10_000) { screen.onAllNodesWithText("#2 Large").fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText("#2 Large").assertIsNotEnabled()
            screen.onNodeWithText(context.getString(R.string.space_low)).assertExists()
            click("#1 HD")
            screen.onNodeWithText("Film overview").assertExists()
            click(context.getString(R.string.open_queue))
            screen.onNodeWithText(context.getString(R.string.active_tasks)).assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
            screen.onNodeWithText("Film overview").assertExists()
            screen.onNodeWithContentDescription(context.getString(R.string.downloads)).performClick()
            repeat(2) { attempt ->
                screen.waitUntil(15_000) {
                    streams.get() == attempt * 2 + 1 && downloads.listFiles().orEmpty().any {
                        it !in previousParts && it.extension == "part" && it.length() > 64 * 1024
                    }
                }
                if (attempt == 0 && InstrumentationRegistry.getArguments().getString("screenOff") == "true") {
                    checkScreenOff(downloads.listFiles().orEmpty().single { it !in previousParts && it.extension == "part" })
                }
                val interrupted = attempt == 0 && InstrumentationRegistry.getArguments().getString("dropWifi") == "true"
                if (attempt == 1) {
                    val reconnect = checkDisconnected(service, title)
                    val saved = downloads.listFiles().orEmpty().single { it !in previousParts && it.extension == "part" }
                    val length = saved.length()
                    screen.onNode(reconnect).performClick()
                    click(context.getString(R.string.fn_title))
                    login(service.port, "guest", reconnecting = true)
                    screen.onNodeWithText(context.getString(R.string.download_continue)).assertDoesNotExist()
                    assertEquals(3, streams.get())
                    screen.onNode(reconnect).performClick()
                    click(context.getString(R.string.disconnect))
                    screen.onNode(reconnect).performClick()
                    click(context.getString(R.string.fn_title))
                    login(service.port, "tester", reconnecting = true)
                    assertEquals(length, saved.length())
                    click(context.getString(R.string.download_continue))
                    return@repeat
                }
                if (interrupted) {
                    checkCellular(downloads.listFiles().orEmpty().single { it !in previousParts && it.extension == "part" }, resolutions, streams)
                } else {
                    click(context.getString(R.string.pause_download))
                }
                val part = downloads.listFiles().orEmpty().single { it !in previousParts && it.extension == "part" }
                val saved = part.length()
                assertTrue(library.videos().none { it.uri !in existing })
                val resume = context.getString(R.string.download_continue)
                if (screen.onAllNodesWithText(resume).fetchSemanticsNodes().isNotEmpty()) {
                    click(resume)
                } else {
                    click(context.getString(R.string.retry))
                }
                screen.waitUntil(10_000) {
                    screen.onAllNodesWithText(context.getString(R.string.changed)).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(saved, part.length())
                click(context.getString(R.string.restart))
            }
            screen.waitUntil(15_000) {
                library.videos().any { it.uri !in existing && it.downloaded && it.title == title }
            }
            screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
            click(context.getString(R.string.library))
            screen.onNode(hasTestTag("library-posters")).performScrollToNode(hasText(title))
            screen.onNodeWithText(title).assertExists()
            val copy = library.videos().single { it.uri !in existing && it.downloaded && it.title == title }
            assertEquals(4, streams.get())
            assertTrue(copy.info.summary.contains("Drama"))
            assertTrue(copy.poster.isFile)
            assertArrayEquals(bytes, File(requireNotNull(copy.uri.path)).readBytes())
            if (!keep) {
                runBlocking { library.forget(copy) }
                assertTrue(!copy.poster.exists())
                assertTrue(library.videos().none { it.uri == copy.uri })
            }
        } finally {
            service.shutdown()
        }
    }
}
