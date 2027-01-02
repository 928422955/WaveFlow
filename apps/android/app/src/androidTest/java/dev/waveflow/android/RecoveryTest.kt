package dev.waveflow.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.Original

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class RecoveryTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val app get() = screen.activity.application as WaveFlowApp
    private val data = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
    private val startByte = AtomicLong(-1)
    private val paths = CopyOnWriteArrayList<String>()
    private val homeMetadata = setOf("/Users/test/Views", "/Users/test/Items/Resume")

    /** 在模拟器进程内重建同一个来源，首次限速，重启后只允许强校验的正确区间。 */
    private fun fixture(port: Int, key: String, knownSize: Boolean = true, resumeFrom: () -> Long): MockWebServer {
        val server = MockWebServer()
        val size = if (knownSize) { data.size.toString() } else { "null" }
        val metadata = """{"Id":"$key","Type":"Movie","MediaSources":[{"Id":"hd","Name":"HD","Size":$size}]}"""
        server.dispatcher = object : Dispatcher() {
            /** 仅提供本次回归的条目；任何意外的整片重下都失败。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = requireNotNull(request.requestUrl).encodedPath
                if (path !in homeMetadata || request.method != "GET" || request.getHeader("Range") != null) {
                    paths.add(path)
                }
                return when (path) {
                    "/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"test"},"AccessToken":"test-only"}""",
                    )
                    "/Users/test/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"$key","Name":"Interrupted sample","Type":"Movie"}]}""",
                    )
                    "/Users/test/Items/Resume" -> MockResponse().setBody("""{"Items":[]}""")
                    "/Users/test/Items/$key", "/Items/$key/PlaybackInfo" -> MockResponse().setBody(metadata)
                    "/caption.srt" -> MockResponse().setBody("1\n00:00:01,000 --> 00:00:02,000\nCaption\n")
                    "/damaged.ass" -> MockResponse().setBody(Buffer().writeUtf8("\uFFFD\uFFFD")
                        .write("[Script Info]".toByteArray(Charsets.UTF_16LE)))
                    "/valid.ass" -> MockResponse().setResponseCode(206)
                        .setBody(Buffer().write("[Script Info]".toByteArray(Charsets.UTF_16), 0, 18))
                    "/retry.ass" -> MockResponse().setResponseCode(503)
                    "/Videos/$key/stream" -> {
                        val offset = resumeFrom()
                        val response = MockResponse().setHeader("Content-Type", "video/mp4").setHeader("ETag", "\"stable\"")
                        if (offset == 0L) {
                            return response.setBody(Buffer().write(data)).throttleBody(16 * 1024, 150, TimeUnit.MILLISECONDS)
                        }
                        if (request.getHeader("Range") != "bytes=$offset-" || request.getHeader("If-Range") != "\"stable\"") {
                            return MockResponse().setResponseCode(412)
                        }
                        startByte.set(offset)
                        response.setResponseCode(206)
                            .setHeader("Content-Range", "bytes $offset-${data.lastIndex}/${data.size}")
                            .setBody(Buffer().write(data, offset.toInt(), data.size - offset.toInt()))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val address = InetAddress.getByName("127.0.0.1")
        val reusablePort = if (port == 0) {
            ServerSocket(0, 1, address).use { it.localPort }
        } else {
            port
        }
        server.start(address, reusablePort)
        return server
    }

    /** 由主机脚本传入独立运行标识，普通设备测试不能触发等待强停的分支。 */
    private fun runId(): String {
        val key = InstrumentationRegistry.getArguments().getString("recovery").orEmpty()
        assumeTrue(Regex("[0-9a-f]{32}").matches(key))
        return key
    }

    /** 真实调用应用的连接逻辑，账号密码只存在于回环桩会话。 */
    private fun connect(source: MediaSource, port: Int) {
        screen.runOnIdle {
            source.choose(Provider.FN)
            source.connect("http://127.0.0.1:$port", "sample", "sample")
        }
        screen.waitUntil(8_000) { !source.loading }
        checkNotNull(source.folder)
    }

    /** 首进程发起真实系统任务；残片超过阈值后通知主机强停，而不是主动暂停。 */
    @Test
    fun interrupt() {
        val key = runId()
        val source = app.source
        screen.waitUntil(5_000) { !source.restoring }
        fixture(0, key) { 0L }.use { server ->
            connect(source, server.port)
            screen.runOnIdle { source.open(requireNotNull(source.folder).entries.single()) }
            screen.waitUntil(8_000) { source.editions != null }
            screen.runOnIdle { source.select(requireNotNull(source.editions).versions.single()) }
            val task = source.downloads.single { it.item == "video:$key" }
            val part = File(app.filesDir, "downloads/${task.id}.part")
            screen.waitUntil(15_000) { part.length() >= 128 * 1024 }
            assertTrue(source.running)
            val state = app.getSharedPreferences("test_interrupted", Context.MODE_PRIVATE)
            check(state.edit().putInt("port", server.port).putInt("pid", Process.myPid()).commit())
            File(app.cacheDir, key).writeText("ready")
            SystemClock.sleep(25_000)
            throw AssertionError("Host did not stop the app during the transfer")
        }
    }

    /** 第二个进程必须先保持暂停，重新登录后从真实落盘位置继续，且不重复登记。 */
    @Test
    fun resume() {
        val key = runId()
        val state = app.getSharedPreferences("test_interrupted", Context.MODE_PRIVATE)
        assertTrue(state.getInt("pid", -1) != Process.myPid())
        val source = app.source
        screen.waitUntil(8_000) { !source.restoring }
        val task = source.downloads.single { it.item == "video:$key" }
        val part = File(app.filesDir, "downloads/${task.id}.part")
        val offset = part.length()
        assertTrue(offset in 131072L until data.size.toLong())
        assertEquals(R.string.download_paused, task.error)
        assertEquals((offset * 100 / data.size).toInt(), task.percent)
        assertEquals(offset, task.received)
        assertEquals(data.size.toLong(), task.total)
        assertEquals(data.size.toLong(), task.version.bytes)
        assertFalse(source.running)
        assertTrue(app.library.videos().none { it.uri.lastPathSegment == task.id })
        fixture(state.getInt("port", -1), key) { offset }.use { server ->
            assertFalse(source.matches(task))
            connect(source, server.port)
            assertTrue(source.matches(task))
            assertEquals(-1L, startByte.get())
            screen.runOnIdle { source.retry(task) }
            screen.waitUntil(15_000) { !source.running }
            assertEquals(offset, startByte.get())
            val copy = app.library.videos().single { it.uri.lastPathSegment == task.id }
            val file = File(requireNotNull(copy.uri.path))
            assertArrayEquals(data, file.readBytes())
            assertFalse(part.exists())
            assertTrue(source.downloads.none { it.id == task.id })
            assertTrue(app.library.hasCopy(file))
            assertFalse(app.library.validSize(copy.uri.toString(), file.length() - 1))
            runBlocking { app.library.forget(copy) }
        }
        state.edit().clear().commit()
        File(app.cacheDir, key).delete()
    }

    /** 仅用测试进程的系统自动化通道操作专用模拟器的 AndroidWifi。 */
    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
    }

    /** 计费标记变化后保留断点，恢复免费 Wi-Fi 不自动发请求，手动继续须按实际落盘偏移续传。 */
    @Test
    fun pauseMeteredWifi() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("meteredWifi") == "true")
        check(shell("getprop ro.kernel.qemu") == "1")
        check(shell("cmd netpolicy list wifi-networks").lines().all { it == "AndroidWifi;none" })
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val capabilities = { manager.getNetworkCapabilities(manager.activeNetwork) }
        val source = app.source
        screen.waitUntil(10_000) { !source.restoring && capabilities()?.allowsDownload() == true }
        val key = UUID.randomUUID().toString()
        val offset = AtomicLong()
        fixture(0, key, knownSize = false, resumeFrom = offset::get).use { server ->
            val captionUrl = server.url("/caption.srt").newBuilder().host("127.0.0.1").build()
            val checks = listOf("damaged", "valid", "retry").map { name ->
                SubtitleMatch("test.ass", requireNotNull(captionUrl.resolve("/$name.ass")), "ass", "")
            }
            connect(source, server.port)
            screen.runOnIdle { source.open(requireNotNull(source.folder).entries.single()) }
            screen.waitUntil(8_000) { source.editions != null && !source.loading }
            screen.runOnIdle { assertTrue(source.select(requireNotNull(source.editions).versions.single())) }
            val task = source.downloads.single { it.item == "video:$key" }
            val part = File(app.filesDir, "downloads/${task.id}.part")
            try {
                screen.waitUntil(15_000) { part.length() >= 128 * 1024 && source.running }
                val count = paths.size
                val transferRequests = { paths.drop(count) }
                try {
                    shell("cmd netpolicy set metered-network AndroidWifi true")
                    screen.waitUntil(15_000) {
                        capabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            manager.isActiveNetworkMetered && !source.running
                    }
                    val paused = source.downloads.single { it.id == task.id }
                    offset.set(part.length())
                    assertTrue(offset.get() in 131072L until data.size.toLong())
                    assertEquals(R.string.download_paused, paused.error)
                    assertEquals(offset.get(), paused.received)
                    screen.runOnIdle { source.retry(paused) }
                    screen.waitForIdle()
                    assertFalse(source.running)
                    assertEquals(paused, source.downloads.single { it.id == task.id })
                    screen.runOnIdle { source.checkSizes() }
                    screen.waitUntil(5_000) { !source.loading }
                    assertEquals(R.string.download_wifi, source.error)
                    val blocked = runBlocking { runCatching { subtitleBytes(app, captionUrl) }.exceptionOrNull() }
                    assertEquals(R.string.download_wifi, (blocked as? DownloadError)?.label)
                    assertTrue(runBlocking { brokenSubtitles(app, checks) }.isEmpty())
                    assertEquals(emptyList<String>(), transferRequests())
                    assertEquals(offset.get(), part.length())
                } finally {
                    shell("cmd netpolicy set metered-network AndroidWifi undefined")
                    screen.waitUntil(15_000) { capabilities()?.allowsDownload() == true }
                }
                SystemClock.sleep(750)
                assertFalse(source.running)
                assertEquals(emptyList<String>(), transferRequests())
                assertEquals(offset.get(), part.length())
                val caption = runBlocking { subtitleBytes(app, captionUrl) }
                assertEquals("srt", captionFormat(caption))
                assertEquals(listOf("/caption.srt"), transferRequests())
                val available = mutableListOf<SubtitleMatch>()
                assertEquals(setOf(checks.first().url), runBlocking {
                    brokenSubtitles(app, checks) { available.add(it) }
                })
                assertEquals(listOf(checks[1]), available)
                assertEquals(listOf("/caption.srt", "/damaged.ass", "/retry.ass", "/valid.ass"), transferRequests().sorted())
                screen.runOnIdle { source.retry(source.downloads.single { it.id == task.id }) }
                screen.waitUntil(15_000) { !source.running }
                assertEquals(offset.get(), startByte.get())
                val copy = app.library.videos().single { it.uri.lastPathSegment == task.id }
                assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
            } finally {
                screen.runOnIdle { source.pause() }
                screen.waitUntil(8_000) { !source.running }
                runBlocking {
                    OriginalDownload(app, app.library).discard(task.id)
                    app.library.videos().find { it.uri.lastPathSegment == task.id }?.let { app.library.forget(it) }
                }
            }
        }
    }

    /** 模拟写盘确认后、更名前的崩溃窗口；相同长度但缺少标记的残片不得发布。 */
    @Test
    fun recoverSyncedFileOnly() {
        val source = app.source
        screen.waitUntil(8_000) { !source.restoring }
        val downloader = OriginalDownload(app, app.library)
        val tasks = List(2) { index ->
            Download(UUID.randomUUID().toString(), "video:test$index", "Recovery", Original("hd", "HD", null, 0, null, emptyList()))
        }
        val directory = File(app.filesDir, "downloads")
        directory.mkdirs()
        val checkpoints = app.getSharedPreferences("partial_downloads", Context.MODE_PRIVATE)
        runBlocking {
            downloader.save(tasks, tasks)
            try {
                for (task in tasks) {
                    File(directory, "${task.id}.part").writeBytes(data)
                    check(checkpoints.edit().putLong("bytes:${task.id}", data.size.toLong())
                        .putBoolean("synced:${task.id}", task == tasks.first()).commit())
                }
                val pending = downloader.restore()
                assertEquals(R.string.changed, pending.single { it.id == tasks.last().id }.error)
                assertTrue(app.library.videos().none { it.uri.lastPathSegment == tasks.last().id })
                val copy = app.library.videos().single { it.uri.lastPathSegment == tasks.first().id }
                assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
                assertEquals(CopyCheck(), app.library.inspect(copy))
                val file = File(directory, tasks.first().id)
                file.writeBytes(data.copyOf(data.size / 2))
                assertEquals(R.string.copy_size_changed, app.library.inspect(copy).issue)
                assertTrue(file.delete())
                assertEquals(R.string.copy_unavailable, app.library.inspect(copy).issue)
            } finally {
                for (task in tasks) {
                    downloader.discard(task.id)
                    app.library.videos().find { it.uri.lastPathSegment == task.id }?.let { app.library.forget(it) }
                }
            }
        }
    }
}
