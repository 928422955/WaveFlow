package dev.waveflow.android

import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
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

    /** 中途拒绝后续区间，确认不会误判完播；原服务恢复后，从原页面重试。 */
    @Test
    fun retryInterruptedStream() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture") == "true")
        val app = screen.activity.application as WaveFlowApp
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        val input = shell.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        val boundary = 2 * 1024 * 1024
        assertTrue(bytes.size > boundary)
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
                        rejected.set(true)
                        return MockResponse().setResponseCode(503)
                    }
                    val end = minOf(bytes.lastIndex, range.substringAfter('-').toInt())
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
            time.performSemanticsAction(SemanticsActions.SetProgress) { it(12f) }
            screen.waitUntil(6000) { time.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current >= 13f }
            time.performSemanticsAction(SemanticsActions.SetProgress) { it(48f) }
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
