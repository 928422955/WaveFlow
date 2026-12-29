package dev.waveflow.android

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.util.UUID
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class PlayerLayoutTest {
    private val args = InstrumentationRegistry.getArguments()
    private val external = args.getString("externalActivity") == "true"

    @get:Rule
    val screen = if (external) { createEmptyComposeRule() } else { createAndroidComposeRule<MainActivity>() }

    /** 外部启动只用于已授权设备，不在测试内模拟系统按键。 */
    private fun activity(): MainActivity {
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        screen.waitUntil(15_000) {
            screen.runOnUiThread { lifecycle.getActivitiesInStage(Stage.RESUMED).any { it is MainActivity } }
        }
        return screen.runOnUiThread {
            lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().first()
        }
    }

    /** 仅显式采样时运行，分开统计同步点击处理和整轮开合的窗口帧，不计测试框架找节点耗时。 */
    private fun measureCaptions(activity: MainActivity) {
        val button = screen.onNodeWithContentDescription(activity.getString(R.string.tracks))
        val scrim = screen.onNodeWithTag("sheet-scrim")
        val clicks = mutableListOf<Long>()
        val frames = mutableListOf<Long>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0 && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                frames.add(duration)
            }
        }
        screen.runOnIdle {
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        }
        try {
            repeat(12) { index ->
                button.performSemanticsAction(SemanticsActions.OnClick) { click ->
                    val elapsed = measureNanoTime { check(click()) }
                    if (index >= 2) {
                        clicks.add(elapsed)
                    }
                }
                screen.waitUntil(5000) { screen.onNodeWithTag("subtitle-toggle").isDisplayed() }
                screen.waitForIdle()
                scrim.performSemanticsAction(SemanticsActions.OnClick)
                screen.waitUntil(5000) { button.isDisplayed() && !scrim.isDisplayed() }
                screen.waitForIdle()
                if (index == 1) {
                    screen.runOnIdle { frames.clear() }
                }
            }
        } finally {
            screen.runOnUiThread { activity.window.removeOnFrameMetricsAvailableListener(listener) }
        }
        val ordered = screen.runOnIdle { frames.sorted() }
        assertTrue(ordered.isNotEmpty())
        val report = "CC callbacks (us): ${clicks.map { it / 1000 }}; " +
            "window frames=${ordered.size}, p50=${ordered[ordered.size / 2] / 1000}us, " +
            "p95=${ordered[(ordered.size - 1) * 95 / 100] / 1000}us"
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", report) })
    }

    /** 只使用一分钟样片，核验全幅遮罩、底栏边距、旋转、暂停保持及退出。 */
    @Test
    fun rotateAndReturn() {
        assumeTrue(args.getString("playerLayout") == "true")
        val activity = activity()
        val clip = File(activity.cacheDir, "layout-" + UUID.randomUUID() + ".mp4")
        val sample = args.getString("frameSample") == "true" && !external
        val fixture = when {
            external -> "/data/local/tmp/waveflow-layout-test.mp4"
            sample -> "/sdcard/Download/WaveFlow-ManyTracks.mkv"
            else -> "/sdcard/Download/WaveFlow-fixture.mp4"
        }
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cat $fixture")
        ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
            clip.outputStream().use { output -> stream.copyTo(output) }
        }
        val uri = Uri.fromFile(clip)
        val player = screen.runOnUiThread {
            LocalPlayer(activity, uri, ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        var returned = false
        val orientation = activity.requestedOrientation
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        try {
            screen.runOnUiThread {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                bars.hide(WindowInsetsCompat.Type.systemBars())
                activity.setContent {
                    Playback(player, activity.window, "山海之间", { returned = true }, null, null, {}, false)
                }
            }
            screen.waitUntil(12_000) { player.ready }
            screen.runOnIdle { player.pause() }
            if (sample) {
                assertEquals(32, player.subtitles.size)
                measureCaptions(activity)
                return
            }
            val landscape = activity.getString(R.string.player_landscape)
            val portrait = activity.getString(R.string.player_portrait)
            val density = activity.resources.displayMetrics.density
            for (label in listOf(landscape, portrait, landscape, portrait)) {
                screen.waitUntil(8_000) {
                    screen.onNodeWithContentDescription(label).isDisplayed() &&
                        screen.onNodeWithTag("player-transport").isDisplayed()
                }
                screen.waitForIdle()
                val shade = screen.onNodeWithTag("player-shade").fetchSemanticsNode().boundsInRoot
                val footer = screen.onNodeWithTag("player-footer").fetchSemanticsNode().boundsInRoot
                val transport = screen.onNodeWithTag("player-transport").fetchSemanticsNode().boundsInRoot
                val window = activity.window.decorView
                assertEquals(window.width.toFloat(), shade.width, 1f)
                assertEquals(window.height.toFloat(), shade.height, 1f)
                assertEquals(shade.center.x, transport.center.x, 1f)
                assertEquals(shade.center.x, footer.center.x, 1f)
                assertTrue("Unsafe bottom inset: $shade $footer", shade.bottom - footer.bottom >= 16 * density)
                assertTrue("Overlapping controls: $transport $footer", transport.bottom <= footer.top)
                assertTrue("Playback resumed before $label", player.paused)
                if (label == portrait) {
                    assertEquals(shade.center.y, transport.center.y, 1f)
                }
                screen.onNodeWithContentDescription(activity.getString(R.string.tracks)).performClick()
                screen.waitUntil(5_000) { screen.onNodeWithTag("subtitle-action").isDisplayed() }
                screen.onNodeWithTag("subtitle-toggle").assertDoesNotExist()
                screen.onNodeWithTag("subtitle-edit").performClick()
                screen.waitUntil(5_000) { screen.onNodeWithTag("subtitle-query").isDisplayed() }
                screen.waitUntil(5_000) {
                    val field = screen.onNodeWithTag("subtitle-editor").fetchSemanticsNode().boundsInRoot
                    val keyboard = screen.runOnUiThread {
                        ViewCompat.getRootWindowInsets(window)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    }
                    field.top >= 0f && field.height >= 48 * density - 1 && field.bottom <= window.height - keyboard
                }
                screen.waitForIdle()
                screen.onNodeWithContentDescription(activity.getString(R.string.cancel)).performClick()
                screen.waitUntil(5_000) { screen.onNodeWithTag("subtitle-action").isDisplayed() }
                screen.onNodeWithContentDescription(activity.getString(R.string.dismiss))
                    .performSemanticsAction(SemanticsActions.OnClick)
                screen.waitUntil(5_000) { screen.onNodeWithContentDescription(label).isDisplayed() }
                screen.onNodeWithContentDescription(label).performClick()
            }
            screen.waitUntil(8_000) {
                screen.onNodeWithContentDescription(landscape).isDisplayed()
            }
            screen.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
            screen.runOnIdle { assertTrue(returned) }
        } finally {
            screen.runOnUiThread {
                player.close()
                activity.requestedOrientation = orientation
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
            clip.delete()
        }
    }
}
