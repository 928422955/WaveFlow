package dev.waveflow.android

import android.content.Context
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class PlaybackSessionTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 仅用专用模拟器样片验证系统媒体键、暂停定位、切集边界及退出后的控制权。 */
    @Test
    fun transport() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = screen.activity
        val preferences = (host.application as WaveFlowApp).preferences
        val previous = preferences.gestures
        val clip = File.createTempFile("transport-", ".mp4", host.cacheDir)
        val fixture = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
            clip.outputStream().use { input.copyTo(it) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        val visible = mutableStateOf(true)
        val next = mutableStateOf<Video?>(null)
        val downloaded = Video(
            Uri.fromFile(clip), "Next fixture", 0, 0, 60, 0, false, clip, true,
            Episode("sample", 2, 2, "Sample"), MovieInfo(), clip,
        )
        val advances = AtomicInteger()
        try {
            screen.runOnUiThread {
                preferences.changeGestures(GestureOptions(5, 15))
                host.setContent {
                    if (visible.value) {
                        Playback(player, host.window, "Private fixture", {}, null, next.value, {
                            if (it === downloaded) {
                                advances.incrementAndGet()
                            }
                        }, false, onlineNext = { advances.addAndGet(100) })
                    }
                }
            }
            screen.waitUntil(12000) { player.ready && player.duration > 40 && host.mediaController != null }
            val controller = screen.runOnIdle { requireNotNull(host.mediaController) }
            screen.waitUntil(3000) { controller.playbackState?.state == PlaybackState.STATE_PLAYING }
            val metadata = requireNotNull(controller.metadata)
            assertNull(metadata.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertEquals(player.duration * 1000L, metadata.getLong(MediaMetadata.METADATA_KEY_DURATION))
            assertEquals(0L, requireNotNull(controller.playbackState).actions and PlaybackState.ACTION_SKIP_TO_NEXT)
            val transport = controller.transportControls
            transport.skipToNext()
            assertTrue(controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
            controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            screen.waitUntil(3000) { player.paused && controller.playbackState?.state == PlaybackState.STATE_PAUSED }
            screen.waitUntil(3000) {
                screen.onAllNodesWithTag("playback-cover").fetchSemanticsNodes().isEmpty()
            }
            transport.pause()
            transport.seekTo(12_800L)
            screen.waitUntil(5000) { player.seconds == 12 && controller.playbackState?.position == 12_000L }
            player.eventProperty("time-pos", 1L)
            screen.runOnIdle { assertEquals(12, player.seconds) }
            transport.fastForward()
            screen.waitUntil(5000) { player.seconds == 27 }
            transport.rewind()
            screen.waitUntil(5000) { player.seconds == 22 }
            player.eventProperty("time-pos", 27L)
            screen.runOnIdle { assertEquals(22, player.seconds) }
            assertTrue(player.paused)
            assertEquals(0, advances.get())
            screen.runOnIdle { next.value = downloaded }
            screen.waitUntil(3000) {
                requireNotNull(controller.playbackState).actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L
            }
            transport.skipToNext()
            screen.waitUntil(3000) { advances.get() == 1 }
            screen.runOnIdle { next.value = null }
            screen.waitUntil(3000) {
                requireNotNull(controller.playbackState).actions and PlaybackState.ACTION_SKIP_TO_NEXT == 0L
            }
            transport.play()
            transport.play()
            screen.waitUntil(3000) { !player.paused && controller.playbackState?.state == PlaybackState.STATE_PLAYING }
            screen.runOnIdle { player.setRate(1.5) }
            screen.waitUntil(3000) { controller.playbackState?.playbackSpeed == 1.5f }
            screen.runOnUiThread {
                player.seek(40)
                SystemClock.sleep(2200)
                player.pause()
            }
            screen.waitUntil(3000) { player.seekMs != null }
            assertTrue("Clock after delayed callback: ${player.seconds}", player.seconds in 40..44)
            val history = host.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
            assertEquals(player.seconds, history.getInt(player.uri.toString(), -1))
            transport.pause()
            screen.waitUntil(3000) { player.paused && !host.pipAllowed }
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            screen.waitUntil(3000) { host.mediaController == null }
            transport.play()
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            screen.waitUntil(5000) { host.mediaController != null }
            screen.runOnIdle {
                assertFalse(host.mediaController === controller)
                assertTrue(player.paused)
            }
            val released = CountDownLatch(1)
            screen.runOnUiThread {
                player.toggle()
                player.seek(20)
                player.release { released.countDown() }
            }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertTrue("Saved position: ${player.seconds}", player.seconds in 19..23)
            assertEquals(player.seconds, history.getInt(player.uri.toString(), -1))
            screen.runOnIdle {
                visible.value = false
            }
            screen.waitUntil(3000) { host.mediaController == null }
        } finally {
            screen.runOnUiThread {
                preferences.changeGestures(previous)
                player.close()
                host.finish()
            }
            clip.delete()
        }
    }
}
