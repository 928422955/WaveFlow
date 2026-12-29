package dev.waveflow.android

import android.app.Instrumentation
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.edit
import androidx.test.espresso.Espresso
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.waveflow.offline.StorageEstimate
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.connectSource

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class LiveOriginalTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** 仅用于专用模拟器的网络切换，读取完即关闭描述符。 */
    private fun shell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().trim() }
    }

    /** 仅接受桌面单片转发器的临时地址，不接收服务器、用户、认证头或任意 URL。 */
    @Test
    fun downloadAndPlayOffline() {
        val arguments = InstrumentationRegistry.getArguments()
        val resource = arguments.getString("liveOriginal").orEmpty()
        assumeTrue(resource.isNotEmpty())
        require(Regex("[0-9]{1,5}/[0-9a-f-]{36}").matches(resource))
        val expected = requireNotNull(arguments.getString("size")).toLong()
        require(expected in 1..(2L * 1024 * 1024 * 1024))
        check(shell("getprop ro.kernel.qemu") == "1" && shell("settings get global airplane_mode_on") == "0")
        check(shell("settings get global wifi_on") == "1")
        val app = screen.activity.application as WaveFlowApp
        val network = app.getSystemService(ConnectivityManager::class.java)
        screen.waitUntil(8_000) { !app.source.restoring }
        check(!app.offline && !app.source.running)
        val library = app.library
        val downloader = OriginalDownload(app, library)
        val wifi = downloader.transport.downloadNetwork()
        check(StorageEstimate(expected, false).fits(downloader.available()))
        val (task, request) = runBlocking {
            val connection = connectSource("http", "http://10.0.2.2:$resource", "", "")
            try {
                val entry = connection.children("").single()
                val version = connection.originals(entry.key).single()
                val key = downloadId(connection.downloadScope(), entry.key, version.id)
                val original = Download(key, entry.key, "Live ${key.take(8)}", version, captions = false)
                original to connection.transfer(entry.key, version.id)
            } finally {
                connection.close()
            }
        }
        val id = task.id
        val file = File(app.filesDir, "downloads/$id")
        val uri = Uri.fromFile(file)
        val history = app.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
        var switched = false
        try {
            runBlocking {
                withTimeout(900_000) {
                    assertEquals(expected, downloader.measure(request, wifi))
                    val original = downloader.receive(request, task, wifi, false) { _, total ->
                        assertEquals(expected, total)
                    }
                    assertEquals(expected, original.length())
                    library.downloaded(original, task)
                    app.refresh()
                }
            }
            val copy = library.videos().single { it.uri == uri }
            assertEquals(CopyCheck(), library.inspect(copy))
            switched = true
            shell("cmd connectivity airplane-mode enable")
            shell("svc wifi disable")
            screen.waitUntil(10_000) { network.activeNetwork == null }
            screen.activityRule.scenario.recreate()
            screen.onNodeWithText(app.getString(R.string.library)).performClick()
            screen.onNodeWithText(task.title).performClick()
            screen.onNodeWithTag("movie-play").performClick()
            screen.waitUntil(45_000) { history.getInt(uri.toString(), 0) >= 5 }
            assertTrue(network.activeNetwork == null)
            Espresso.pressBack()
            screen.waitForIdle()
            assertTrue(library.videos().single { it.uri == uri }.position >= 5)
        } finally {
            if (switched) {
                shell("cmd connectivity airplane-mode disable")
                shell("svc wifi enable")
            }
            runBlocking {
                val copy = library.videos().find { it.uri == uri }
                if (copy != null) {
                    library.forget(copy)
                } else {
                    file.delete()
                }
                downloader.discard(id)
            }
            history.edit { remove(uri.toString()) }
            runBlocking { app.refresh() }
        }
        assertTrue(!file.exists() && !File(file.parentFile, "$id.part").exists())
        instrumentation.sendStatus(0, Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "WAVEFLOW_OFFLINE_VERIFIED")
        })
    }
}
