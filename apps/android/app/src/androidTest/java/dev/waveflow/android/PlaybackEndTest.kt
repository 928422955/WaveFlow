package dev.waveflow.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.Original

class PlaybackEndTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 换集前下一集被截断时保留当前播放器，不跳过坏文件或自动打开后续集。 */
    @Test
    fun damagedNextEpisode() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = screen.activity
        val app = host.application as WaveFlowApp
        screen.waitUntil(8_000) { !app.source.restoring }
        val previous = app.preferences.autoplay
        val season = UUID.randomUUID().toString()
        val tasks = (1..3).map { number ->
            val id = UUID.randomUUID().toString()
            Download(id, "video:$id", "Local $number-${season.take(6)}", Original("hd", "HD", null, 0, null, emptyList()),
                episode = Episode(season, number, 3, "Local season"))
        }
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        val data = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes() }
        val directory = File(app.filesDir, "downloads")
        directory.mkdirs()
        try {
            runBlocking {
                for (task in tasks) {
                    val file = File(directory, task.id)
                    file.writeBytes(data)
                    app.library.downloaded(file, task)
                }
                app.refresh()
            }
            screen.runOnIdle { app.preferences.allowNext(true) }
            screen.onNodeWithText(host.getString(R.string.library)).performClick()
            screen.onNodeWithText(tasks.first().title).performClick()
            screen.onNodeWithText(host.getString(R.string.play)).performClick()
            val next = screen.onNodeWithContentDescription(host.getString(R.string.next_episode))
            val nextLabel = screen.onNodeWithText(host.getString(R.string.next_episode))
            val tools = screen.onNodeWithContentDescription(host.getString(R.string.play_tools))
            screen.waitUntil(10_000) { tools.isDisplayed() }
            next.assertDoesNotExist()
            nextLabel.assertDoesNotExist()
            File(directory, tasks[1].id).writeBytes(data.copyOf(512))
            tools.performClick()
            screen.onNodeWithText(tasks[1].title).performClick()
            val time = screen.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            screen.waitUntil(5_000) { !next.isDisplayed() && !nextLabel.isDisplayed() && time.isDisplayed() }
            time.performSemanticsAction(SemanticsActions.SetProgress) { it(58f) }
            val replay = screen.onNodeWithContentDescription(host.getString(R.string.replay))
            screen.waitUntil(8_000) { replay.isDisplayed() }
            screen.onNodeWithTag("next-card").assertDoesNotExist()
            screen.onNodeWithText(host.getString(R.string.next_unavailable)).assertExists()
            screen.onNodeWithText(tasks.first().title).assertExists()
            assertTrue(app.library.videos().filter { it.episode?.season == season && it.episode.number > 1 }
                .all { it.played == 0L })
            screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
        } finally {
            screen.runOnIdle { app.preferences.allowNext(previous) }
            runBlocking {
                for (copy in app.library.videos().filter { it.episode?.season == season }) {
                    app.library.forget(copy)
                }
                app.refresh()
            }
        }
    }

    /** 专用模拟器上只播放临时样片，记录换集次数，不打开下一集或改动真实片库。 */
    @Test
    fun endActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = screen.activity
        val preferences = (host.application as WaveFlowApp).preferences
        val previous = preferences.autoplay
        val clip = File.createTempFile("end-", ".mp4", host.cacheDir)
        val fixture = instrumentation.uiAutomation.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
            clip.outputStream().use { input.copyTo(it) }
        }
        var advances = 0
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                preferences.allowNext(true)
                host.setContent {
                    Playback(player, host.window, "First", {}, null, null, {}, false, onlineNext = { advances++ })
                }
            }
            val card = screen.onNodeWithTag("next-card")
            val replay = screen.onNodeWithContentDescription(host.getString(R.string.replay))
            screen.waitUntil(10000) { player.ready && !player.paused }
            screen.runOnIdle {
                assertTrue(surface(host).keepScreenOn)
                host.sleep.set(1, startedAt = SystemClock.elapsedRealtime() - 59_000L)
            }
            screen.waitUntil(4000) { player.paused && host.sleep.minutes == 0 }
            screen.runOnIdle {
                assertFalse(surface(host).keepScreenOn)
                assertEquals(0, host.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                player.toggle()
            }
            finishClip(player, host)
            screen.waitUntil(3000) { card.isDisplayed() }
            val bounds = card.fetchSemanticsNode().boundsInRoot
            assertTrue(replay.fetchSemanticsNode().boundsInRoot.bottom <= bounds.top)
            screen.runOnIdle { assertFalse(surface(host).keepScreenOn) }
            screen.onNodeWithText(host.getString(R.string.keep_position)).performClick()
            card.assertDoesNotExist()
            screen.mainClock.advanceTimeBy(5200)
            assertEquals(0, advances)
            replay.performClick()
            finishClip(player, host)
            screen.onNodeWithTag("next-now").performClick()
            screen.mainClock.advanceTimeBy(5200)
            assertEquals(1, advances)
            replay.performClick()
            finishClip(player, host)
            screen.waitUntil(3000) { card.isDisplayed() }
            screen.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            screen.mainClock.advanceTimeBy(5200)
            card.assertDoesNotExist()
            assertEquals(1, advances)
            replay.performClick()
            screen.waitUntil(10000) { player.ready && !player.completed }
            screen.runOnIdle { host.sleep.set(-1) }
            finishClip(player, host)
            screen.mainClock.advanceTimeBy(5200)
            card.assertDoesNotExist()
            assertEquals(1, advances)
            screen.runOnIdle { assertEquals(0, host.sleep.minutes) }
            replay.performClick()
            finishClip(player, host)
            screen.waitUntil(3000) { card.isDisplayed() }
            screen.mainClock.advanceTimeBy(5200)
            screen.waitUntil(6000) { advances == 2 }
            screen.mainClock.advanceTimeBy(5200)
            assertEquals(2, advances)
            card.assertDoesNotExist()
        } finally {
            screen.runOnUiThread {
                preferences.allowNext(previous)
                player.close()
                host.finish()
            }
            clip.delete()
        }
    }

    /** 在实际解码后跳到片尾附近，等待内核自然报告结束，不能用手动回调代替完播。 */
    private fun finishClip(player: LocalPlayer, host: MainActivity) {
        screen.waitUntil(10000) { player.ready && !player.completed && player.duration > 3 }
        screen.runOnIdle {
            assertTrue(surface(host).keepScreenOn)
            player.seek(player.duration - 2)
        }
        screen.waitUntil(8000) { player.completed }
        screen.runOnIdle { assertTrue(player.verifiedEnd) }
    }

    /** 从当前播放窗口读取真实视频表面，不把测试框架的窗口标志当成播放器状态。 */
    private fun surface(host: MainActivity): SurfaceView =
        (host.window.decorView as ViewGroup).descendants.filterIsInstance<SurfaceView>().single()
}
