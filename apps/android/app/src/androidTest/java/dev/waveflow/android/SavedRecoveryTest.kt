package dev.waveflow.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Test

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class SavedRecoveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as WaveFlowApp
    private val data = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
    private val startByte = AtomicLong(-1)
    private val streams = AtomicInteger()

    /** 只用专用模拟器的局域网地址保存登录，回环地址不会进入持久化记录。 */
    private fun deviceHost(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val addresses = requireNotNull(manager.getLinkProperties(manager.activeNetwork)).linkAddresses
        return requireNotNull(addresses.map { it.address }.first { it is Inet4Address && it.isSiteLocalAddress }.hostAddress)
    }

    private fun wifiReady(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun ensureWifi() {
        if (wifiReady()) {
            return
        }
        shell("svc wifi disable")
        SystemClock.sleep(500)
        shell("svc wifi enable")
        waitUntil(15_000) { wifiReady() }
    }

    private fun requireMeteredFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("meteredWifi") == "true")
        check(shell("getprop ro.kernel.qemu") == "1")
        check(shell("cmd netpolicy list wifi-networks").lines().all { it == "AndroidWifi;none" })
        ensureWifi()
    }

    private fun shell(command: String): String {
        val automation = instrumentation.uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
    }

    private fun waitUntil(timeout: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching(condition).getOrDefault(false)) {
                return
            }
            SystemClock.sleep(50)
        }
        assertTrue("Condition was not met before timeout", condition())
    }

    private fun onMain(block: () -> Unit) {
        instrumentation.runOnMainSync(block)
    }

    /** 首次限速输出整片，后续只接受带强 ETag 的正确续传区间。 */
    private fun fixture(host: String, port: Int, key: String, offset: AtomicLong): MockWebServer {
        val metadata = """{"Id":"$key","Type":"Movie","MediaSources":[{"Id":"hd","Name":"HD","Size":${data.size}}]}"""
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = requireNotNull(request.requestUrl).encodedPath
                return when (path) {
                    "/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"test"},"AccessToken":"test-only"}""",
                    )
                    "/Users/test/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"$key","Name":"Saved recovery","Type":"Movie"}]}""",
                    )
                    "/Users/test/Items/Resume" -> MockResponse().setBody("""{"Items":[]}""")
                    "/Users/test/Items/$key", "/Items/$key/PlaybackInfo" -> MockResponse().setBody(metadata)
                    "/Videos/$key/stream" -> {
                        streams.incrementAndGet()
                        val current = offset.get()
                        val result = MockResponse().setHeader("Content-Type", "video/mp4")
                            .setHeader("ETag", "\"stable\"")
                        if (current == 0L) {
                            return result.setBody(Buffer().write(data))
                                .throttleBody(16 * 1024, 120, TimeUnit.MILLISECONDS)
                        }
                        if (request.getHeader("Range") != "bytes=$current-" ||
                            request.getHeader("If-Range") != "\"stable\""
                        ) {
                            return MockResponse().setResponseCode(412)
                        }
                        startByte.set(current)
                        result.setResponseCode(206)
                            .setHeader("Content-Range", "bytes $current-${data.lastIndex}/${data.size}")
                            .setBody(Buffer().write(data, current.toInt(), data.size - current.toInt()))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val address = InetAddress.getByName(host)
        val reusablePort = if (port == 0) {
            ServerSocket(0, 1, address).use { it.localPort }
        } else {
            port
        }
        val server = MockWebServer()
        server.dispatcher = dispatcher
        server.start(address, reusablePort)
        return server
    }

    private fun connectSaved(source: MediaSource, address: String) {
        onMain {
            source.choose(Provider.FN)
            source.connect(address, "sample", "sample", keep = true)
        }
        waitUntil(12_000) { !source.loading && source.folder != null && source.activeServer != null }
    }

    private fun beginDownload(source: MediaSource, key: String): Download {
        onMain { source.open(requireNotNull(source.folder).entries.single()) }
        waitUntil(10_000) { source.editions != null && !source.loading }
        onMain {
            val selected = source.select(requireNotNull(source.editions).versions.single())
            val network = runCatching { WifiTransfer(app).downloadNetwork() }
                .fold({ "ok" }, { (it as? DownloadError)?.label?.toString() ?: it.toString() })
            assertTrue(
                "select=$selected running=${source.running} restoring=${source.restoring} " +
                    "offline=${source.offline} removing=${source.removing} folder=${source.folder != null} " +
                    "network=$network downloads=${source.downloads.map { it.error to it.account }}",
                selected,
            )
        }
        waitUntil(10_000) { source.downloads.any { it.item == "video:$key" && it.error == null } }
        return source.downloads.single { it.item == "video:$key" }
    }

    /** 计费 Wi-Fi 只暂停，恢复免费 Wi-Fi 后已保存账号从真实偏移继续，无需再次连接。 */
    @Test
    fun savedAccountResumesOnFreeWifi() {
        resumeAfterMeteredWifi(background = false)
    }

    @Test
    fun backgroundWifiWaitsForForeground() {
        resumeAfterMeteredWifi(background = true)
    }

    private fun resumeAfterMeteredWifi(background: Boolean) {
        requireMeteredFixture()
        val host = deviceHost()
        val key = "auto-${System.nanoTime()}"
        val offset = AtomicLong(0)
        val server = fixture(host, 0, key, offset)
        val address = "http://$host:${server.port}"
        var saved: SavedServer? = null
        var taskId: String? = null
        var copy: Video? = null
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val source = app.source
            waitUntil(10_000) { !source.listingServers && !source.restoring }
            connectSaved(source, address)
            saved = source.activeServer
            val task = beginDownload(source, key)
            taskId = task.id
            assertEquals(saved?.id, task.account)
            val part = File(app.filesDir, "downloads/${task.id}.part")
            waitUntil(15_000) { part.length() >= 128 * 1024 && source.running }
            shell("cmd netpolicy set metered-network AndroidWifi true")
            waitUntil(15_000) {
                source.downloads.singleOrNull { it.id == task.id }?.error == R.string.download_paused && !source.running
            }
            assertTrue(source.downloads.single { it.id == task.id }.autoResume)
            val paused = part.length()
            val before = streams.get()
            offset.set(paused)
            SystemClock.sleep(750)
            assertEquals(before, streams.get())
            if (background) {
                scenario.moveToState(Lifecycle.State.CREATED)
            }
            shell("cmd netpolicy set metered-network AndroidWifi undefined")
            ensureWifi()
            if (background) {
                SystemClock.sleep(1_500)
                assertEquals(before, streams.get())
                assertEquals(paused, part.length())
                assertFalse(source.running)
                assertTrue(source.downloads.single { it.id == task.id }.autoResume)
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
            val deadline = SystemClock.elapsedRealtime() + 20_000
            var done = false
            while (SystemClock.elapsedRealtime() < deadline) {
                done = app.library.videos().any { it.uri.lastPathSegment == task.id } &&
                    source.downloads.none { it.id == task.id }
                if (done) {
                    break
                }
                SystemClock.sleep(50)
            }
            val pending = source.downloads.singleOrNull { it.id == task.id }
            val manager = app.getSystemService(ConnectivityManager::class.java)
            assertTrue(
                "done=$done running=${source.running} pending=$pending resumable=${pending?.let(source::resumable)} " +
                    "streams=${streams.get()} start=${startByte.get()} paused=$paused default=${app.defaultNetwork} " +
                    "active=${manager.activeNetwork} visible=${app.visible} servers=${source.servers.map { it.id }}",
                done,
            )
            assertEquals(paused, startByte.get())
            assertEquals(before + 1, streams.get())
            copy = app.library.videos().single { it.uri.lastPathSegment == task.id }
            assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
            assertFalse(part.exists())
        } finally {
            shell("cmd netpolicy set metered-network AndroidWifi undefined")
            ensureWifi()
            val source = app.source
            onMain { source.pause() }
            waitUntil(8_000) { !source.running }
            copy?.let { video -> runBlocking { app.library.forget(video) } }
            taskId?.let { id -> runBlocking { OriginalDownload(app, app.library).discard(id) } }
            onMain {
                source.disconnect()
                saved?.let { serverRecord ->
                    source.servers.firstOrNull { it.id == serverRecord.id }?.let(source::removeServer)
                }
            }
            scenario.close()
            server.shutdown()
        }
    }

    /** 手动暂停会清除自动标记；网络条件再次满足也不偷跑，只有手动继续才重新开始。 */
    @Test
    fun manualPauseStaysPaused() {
        requireMeteredFixture()
        val host = deviceHost()
        val key = "pause-${System.nanoTime()}"
        val offset = AtomicLong(0)
        val server = fixture(host, 0, key, offset)
        val address = "http://$host:${server.port}"
        var saved: SavedServer? = null
        var taskId: String? = null
        var copy: Video? = null
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val source = app.source
            waitUntil(10_000) { !source.listingServers && !source.restoring }
            connectSaved(source, address)
            saved = source.activeServer
            val task = beginDownload(source, key)
            taskId = task.id
            val part = File(app.filesDir, "downloads/${task.id}.part")
            waitUntil(15_000) { part.length() >= 128 * 1024 && source.running }
            onMain { source.pause() }
            waitUntil(8_000) { !source.running && source.downloads.singleOrNull { it.id == task.id }?.error == R.string.download_paused }
            val paused = source.downloads.single { it.id == task.id }
            assertFalse(paused.autoResume)
            val length = part.length()
            val before = streams.get()
            offset.set(length)
            shell("cmd netpolicy set metered-network AndroidWifi true")
            SystemClock.sleep(500)
            shell("cmd netpolicy set metered-network AndroidWifi undefined")
            SystemClock.sleep(1_500)
            ensureWifi()
            assertFalse(source.running)
            assertEquals(before, streams.get())
            assertEquals(length, part.length())
            val restored = runBlocking { OriginalDownload(app, app.library).restore() }.single { it.id == task.id }
            assertFalse(restored.autoResume)
            assertEquals(length, restored.received)
            onMain { source.retry(restored) }
            waitUntil(20_000) { app.library.videos().any { it.uri.lastPathSegment == task.id } }
            assertEquals(length, startByte.get())
            copy = app.library.videos().single { it.uri.lastPathSegment == task.id }
            assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
        } finally {
            shell("cmd netpolicy set metered-network AndroidWifi undefined")
            ensureWifi()
            val source = app.source
            onMain { source.pause() }
            waitUntil(8_000) { !source.running }
            copy?.let { video -> runBlocking { app.library.forget(video) } }
            taskId?.let { id -> runBlocking { OriginalDownload(app, app.library).discard(id) } }
            onMain {
                source.disconnect()
                saved?.let { serverRecord ->
                    source.servers.firstOrNull { it.id == serverRecord.id }?.let(source::removeServer)
                }
            }
            scenario.close()
            server.shutdown()
        }
    }

    @Test
    fun resumeAcrossSavedServers() {
        requireMeteredFixture()
        val host = deviceHost()
        val source = app.source
        val services = mutableListOf<MockWebServer>()
        val saved = mutableListOf<SavedServer>()
        val tasks = mutableListOf<Download>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntil(10_000) { !source.listingServers && !source.restoring }
            check(source.servers.isEmpty())
            val existing = source.downloads.toList()
            check(existing.all { it.account == null && !source.resumable(it) })
            repeat(2) { index ->
                if (index > 0) {
                    onMain { source.disconnect() }
                }
                val key = "queue-$index-${System.nanoTime()}"
                val offset = AtomicLong()
                val server = fixture(host, 0, key, offset)
                services.add(server)
                connectSaved(source, "http://$host:${server.port}")
                saved.add(requireNotNull(source.activeServer))
                val task = beginDownload(source, key)
                tasks.add(task)
                val part = File(app.filesDir, "downloads/${task.id}.part")
                waitUntil(12_000) { part.length() >= 128 * 1024 && source.running }
                onMain { source.pause() }
                waitUntil(8_000) { !source.running && source.downloads.single { it.id == task.id }.error == R.string.download_paused }
                offset.set(part.length())
            }
            assertEquals(2, tasks.map { it.account }.distinct().size)
            onMain { source.resumeAll() }
            try {
                waitUntil(24_000) { !source.running && source.downloads == existing }
            } catch (failure: AssertionError) {
                val status = source.downloads.filter { task -> tasks.any { it.id == task.id } }.map { task ->
                    task.error?.let { context.resources.getResourceEntryName(it) } to task.received
                }
                throw AssertionError("running=${source.running} requests=${streams.get()} tasks=$status", failure)
            }
            for (previous in existing) {
                assertEquals(previous.received, File(app.filesDir, "downloads/${previous.id}.part").length())
            }
            assertEquals(saved.last().id, source.activeServer?.id)
            assertEquals(4, streams.get())
            for (task in tasks) {
                val copy = app.library.videos().single { it.uri.lastPathSegment == task.id }
                assertEquals(task.account, app.library.repairTask(copy)?.account)
                assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
            }
        } finally {
            onMain { source.pause() }
            waitUntil(8_000) { !source.running }
            runBlocking {
                for (task in tasks) {
                    app.library.videos().firstOrNull { it.uri.lastPathSegment == task.id }?.let { app.library.forget(it) }
                    OriginalDownload(app, app.library).discard(task.id)
                }
            }
            onMain {
                source.disconnect()
                for (server in saved) {
                    source.servers.firstOrNull { it.id == server.id }?.let(source::removeServer)
                }
            }
            scenario.close()
            for (server in services) {
                server.shutdown()
            }
        }
    }

    /** 首进程留下已保存账号和残片，由主机强停；第二个进程不操作界面即可自动续传。 */
    @Test
    fun interruptSaved() {
        val key = recoveryKey()
        assumeTrue(shell("getprop ro.kernel.qemu") == "1")
        ensureWifi()
        val host = deviceHost()
        val offset = AtomicLong(0)
        val server = fixture(host, 0, key, offset)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val source = app.source
            waitUntil(10_000) { !source.listingServers && !source.restoring }
            connectSaved(source, "http://$host:${server.port}")
            val task = beginDownload(source, key)
            val part = File(app.filesDir, "downloads/${task.id}.part")
            waitUntil(15_000) { part.length() >= 128 * 1024 && source.running }
            val state = app.getSharedPreferences(SAVED_RECOVERY, Context.MODE_PRIVATE)
            check(state.edit().putInt("port", server.port).putString("key", key).putString("task", task.id)
                .putInt("pid", Process.myPid()).commit())
            File(app.cacheDir, "saved-$key").writeText("ready")
            SystemClock.sleep(25_000)
            throw AssertionError("Host did not stop the app during the transfer")
        } finally {
            scenario.close()
            server.shutdown()
        }
    }

    /** 新进程先启动回环桩再打开界面，验证自动恢复不需要重新登录。 */
    @Test
    fun resumeSaved() {
        val key = recoveryKey()
        val state = app.getSharedPreferences(SAVED_RECOVERY, Context.MODE_PRIVATE)
        val port = state.getInt("port", -1)
        val taskId = state.getString("task", null)
        check(port > 0 && taskId != null && state.getString("key", null) == key)
        assertTrue(state.getInt("pid", -1) != Process.myPid())
        check(shell("getprop ro.kernel.qemu") == "1")
        ensureWifi()
        val host = deviceHost()
        val part = File(app.filesDir, "downloads/$taskId.part")
        val offset = part.length()
        assertTrue(offset >= 128 * 1024)
        val server = fixture(host, port, key, AtomicLong(offset))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val source = app.source
            waitUntil(20_000) {
                app.library.videos().any { it.uri.lastPathSegment == taskId } &&
                    source.downloads.none { it.id == taskId }
            }
            assertEquals(offset, startByte.get())
            val copy = app.library.videos().single { it.uri.lastPathSegment == taskId }
            assertArrayEquals(data, File(requireNotNull(copy.uri.path)).readBytes())
            assertFalse(part.exists())
            assertTrue(source.folder == null && source.activeServer == null)
            runBlocking { app.library.forget(copy) }
            val address = "http://$host:$port"
            onMain {
                source.servers.firstOrNull { it.address.removeSuffix("/") == address }?.let(source::removeServer)
            }
        } finally {
            state.edit().clear().commit()
            File(app.cacheDir, "saved-$key").delete()
            scenario.close()
            server.shutdown()
        }
    }

    private fun recoveryKey(): String {
        val key = InstrumentationRegistry.getArguments().getString("savedRecovery").orEmpty()
        assumeTrue(Regex("[0-9a-f]{32}").matches(key))
        return key
    }

    companion object {
        private const val SAVED_RECOVERY = "test_saved_recovery"
    }
}
