package dev.waveflow.android

import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.Original

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class PlaybackTracksTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val app get() = screen.activity.application as WaveFlowApp

    /** 每次从详情重建播放器，不沿用上一次播放会话的内存轨道列表。 */
    private fun openTracks() {
        val start = hasText(app.getString(R.string.play)) or hasText(app.getString(R.string.resume)) or
            hasText(app.getString(R.string.replay))
        screen.waitUntil(8_000) { screen.onAllNodes(start).fetchSemanticsNodes().isNotEmpty() }
        screen.onNode(start).performClick()
        screen.waitUntil(10_000) {
            screen.onAllNodesWithText(" / 01:00", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithContentDescription(app.getString(R.string.tracks)).performClick()
    }

    /** 双击仅控制播放，横滑仅定位；切换倍速不丢失选轨入口。 */
    private fun verifyGestures(id: String) {
        screen.onNodeWithContentDescription(app.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithContentDescription(app.getString(R.string.lock_controls)).performClick()
        screen.onNodeWithTag("locked-surface").performTouchInput {
            doubleClick(Offset(width * 0.8f, centerY))
            swipe(center, Offset(width * 0.9f, centerY), 250)
        }
        assertTrue(app.library.videos().single { it.uri.lastPathSegment == id }.position < 10)
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        screen.onNodeWithContentDescription(app.getString(R.string.unlock_controls)).performClick()
        screen.onNodeWithContentDescription(app.getString(R.string.pause)).performClick()
        val surface = screen.onNodeWithContentDescription(app.getString(R.string.toggle_controls))
        val timeline = screen.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        val initial = timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        surface.performTouchInput { doubleClick(Offset(width * 0.8f, height * 0.32f)) }
        screen.waitForIdle()
        surface.performTouchInput { doubleClick(Offset(width * 0.8f, height * 0.32f)) }
        screen.waitForIdle()
        screen.onNodeWithContentDescription(app.getString(R.string.play)).assertExists()
        assertTrue(timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current < initial + 5f)
        screen.onNodeWithContentDescription(app.getString(R.string.forward, 10)).performClick()
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position >= initial + 9f
        }
        val before = app.library.videos().single { it.uri.lastPathSegment == id }.position
        val label = app.getString(R.string.seek_frame)
        for (area in listOf(surface, timeline)) {
            area.performTouchInput {
                val row = if (area === surface) { height * 0.32f } else { centerY }
                down(Offset(width * 0.4f, row))
                moveTo(Offset(width * 0.6f, row), 180)
                moveTo(Offset(width * 0.7f, row), 70)
            }
            val gesture = if (area === surface) { "video surface" } else { "timeline" }
            screen.waitUntil("Seek frame missing while dragging $gesture", 5000) {
                screen.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
            }
            area.performTouchInput { cancel() }
            screen.waitForIdle()
            screen.onNodeWithContentDescription(label).assertDoesNotExist()
            assertTrue(timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current == before.toFloat())
            assertTrue(app.library.videos().single { it.uri.lastPathSegment == id }.position == before)
        }
        surface.performTouchInput { swipe(Offset(width * 0.4f, height * 0.32f), Offset(width * 0.65f, height * 0.32f), 350) }
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position >= initial + 20f
        }
        timeline.performTouchInput { swipe(center, Offset(width * 0.75f, centerY), 350) }
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position in 42..48
        }
        timeline.performTouchInput { swipe(center, Offset(1f, centerY), 350) }
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position == 0
        }
        screen.onNodeWithContentDescription(app.getString(R.string.forward, 10)).performTouchInput { doubleClick() }
        screen.onNodeWithText("+00:20").assertExists()
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position == 20
        }
        timeline.performTouchInput { click(Offset(width * 0.3f, centerY)) }
        screen.waitUntil(5000) {
            app.library.videos().single { it.uri.lastPathSegment == id }.position in 15..19
        }
        screen.onNodeWithContentDescription(app.getString(R.string.play)).assertExists()
        screen.onNodeWithContentDescription(app.getString(R.string.player_speed)).performClick()
        screen.onNodeWithTag("rate-menu").assertExists()
        screen.onNodeWithText("1.5×").performClick()
        screen.onNodeWithTag("rate-menu").assertDoesNotExist()
        screen.onNodeWithText("1.5×").assertExists()
        screen.onNodeWithContentDescription(app.getString(R.string.tracks)).performClick()
    }

    /** 关闭轨道面板再退出播放，回到同一份临时副本的详情页。 */
    private fun leavePlayer() {
        screen.onNodeWithContentDescription(app.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
    }

    /** 离线切到第二条音轨和字幕，重开后再单独关闭字幕，确认音轨选择不受影响。 */
    @Test
    fun restoreExplicitChoices() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("tracks") == "true")
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        screen.waitUntil(8_000) { !app.source.restoring }
        val id = UUID.randomUUID().toString()
        val file = File(app.filesDir, "downloads/$id")
        val title = "Tracks ${id.take(8)}"
        val previous = app.preferences.language
        val previousGestures = app.preferences.gestures
        val task = Download(id, "video:$id", title, Original("hd", "HD", null, 0, null, emptyList()))
        try {
            file.parentFile?.mkdirs()
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val fixture = automation.executeShellCommand("cat /sdcard/Download/WaveFlow-Tracks.mkv")
            ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            assertTrue(file.length() > 0)
            runBlocking { app.library.downloaded(file, task) }
            runBlocking { app.refresh() }
            screen.onNodeWithText(app.getString(R.string.library)).performClick()
            screen.onNodeWithText(title).performClick()
            screen.runOnIdle {
                app.preferences.changeGestures(GestureOptions())
                app.preferences.prefer(CaptionLanguage.SIMPLE)
            }
            openTracks()
            screen.onNodeWithText("Chinese", substring = true).assertIsSelected()
            verifyGestures(id)
            screen.onNodeWithText("Chinese", substring = true).performClick().assertIsSelected()
            screen.onNodeWithContentDescription(app.getString(R.string.caption_tune)).performClick()
            val size = app.getString(R.string.caption_size)
            val raise = app.getString(R.string.caption_raise)
            screen.onNodeWithText(app.getString(R.string.caption_reset)).performClick()
            screen.onNodeWithContentDescription(app.getString(R.string.caption_more, size)).performClick()
            screen.onNodeWithText("110%").assertExists()
            screen.onNodeWithContentDescription(app.getString(R.string.caption_more, raise)).performClick()
            screen.onNodeWithText("2%").assertExists()
            screen.onNodeWithContentDescription(app.getString(R.string.caption_after)).performClick()
            screen.onNodeWithText(app.getString(R.string.caption_later, "0.1")).assertExists()
            screen.onNodeWithText(app.getString(R.string.caption_reset)).performClick()
            screen.onNodeWithText("100%").assertExists()
            screen.onNodeWithText("0%").assertExists()
            screen.onNodeWithContentDescription(app.getString(R.string.caption_hide)).performClick()
            screen.onNodeWithText(app.getString(R.string.audio)).performClick()
            screen.onNodeWithText("jpn").performClick().assertIsSelected()
            leavePlayer()
            screen.runOnIdle { app.preferences.prefer(CaptionLanguage.ENGLISH) }
            openTracks()
            screen.onNodeWithText("Chinese", substring = true).assertIsSelected()
            val toggle = screen.onNodeWithContentDescription(app.getString(R.string.sub_toggle))
            toggle.assertIsOn().performClick().assertIsOff()
            screen.onNodeWithText(app.getString(R.string.audio)).performClick()
            screen.onNodeWithText("jpn").assertIsSelected()
            leavePlayer()
            openTracks()
            toggle.assertIsOff().performClick().assertIsOn()
            screen.onNodeWithText("Chinese", substring = true).assertIsSelected()
            screen.onNodeWithContentDescription(app.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
            val captions = screen.onNodeWithContentDescription(app.getString(R.string.tracks))
            captions.performTouchInput { longClick() }
            screen.onNodeWithText(app.getString(R.string.sub_off)).assertExists()
            toggle.assertDoesNotExist()
            captions.performTouchInput { longClick() }
            captions.performClick()
            screen.onNodeWithText("Chinese", substring = true).assertIsSelected()
            screen.onNodeWithText(app.getString(R.string.audio)).performClick()
            screen.onNodeWithText("jpn").assertIsSelected()
            leavePlayer()
            assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        } finally {
            app.preferences.changeGestures(previousGestures)
            app.preferences.prefer(previous)
            val copy = app.library.videos().find { it.uri.lastPathSegment == id }
            if (copy != null) {
                runBlocking { app.library.forget(copy) }
            } else {
                file.delete()
            }
        }
    }
}
