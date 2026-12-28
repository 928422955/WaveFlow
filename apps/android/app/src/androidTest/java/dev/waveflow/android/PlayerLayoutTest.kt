package dev.waveflow.android

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.util.UUID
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

    /** 只使用一分钟样片，核验全幅遮罩、底栏边距、旋转、暂停保持及退出。 */
    @Test
    fun rotateAndReturn() {
        assumeTrue(args.getString("playerLayout") == "true")
        val activity = activity()
        val clip = File(activity.cacheDir, "layout-" + UUID.randomUUID() + ".mp4")
        val fixture = if (external) { "/data/local/tmp/waveflow-layout-test.mp4" } else { "/sdcard/Download/WaveFlow-fixture.mp4" }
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
