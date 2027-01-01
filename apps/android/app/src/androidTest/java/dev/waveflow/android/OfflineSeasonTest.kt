package dev.waveflow.android

import android.content.Context
import android.graphics.BitmapFactory
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.text.format.Formatter
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class OfflineSeasonTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 冷启动阶段不启动任何接口桩，验证旧断点、跨集重建画面、字幕和缺集停止。 */
    @Test
    fun resumeAndChangeEpisode() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlineSeason") == "true")
        val app = screen.activity.application as WaveFlowApp
        assertTrue(app.offline)
        screen.onNodeWithText(app.getString(R.string.profile)).assertExists()
        screen.onNodeWithText(app.getString(R.string.fn_title)).assertDoesNotExist()
        verifySeason()
    }

    /** 核对本机续播和字幕，并从管理页只删除本次回归下载的三集。 */
    private fun verifySeason() {
        val context = screen.activity.applicationContext
        val network = context.getSystemService(ConnectivityManager::class.java)
        assertNull(network.activeNetwork)
        val fixture = context.getSharedPreferences("test_journey", Context.MODE_PRIVATE)
        val keys = fixture.getStringSet("copies", emptySet()).orEmpty()
        val library = VideoLibrary(context)
        val copies = library.videos().filter { it.downloaded && it.uri.toString() in keys }.sortedBy { it.episode?.number }
        assertEquals(listOf(1, 2, 4), copies.map { it.episode?.number })
        val caption = library.captions.files(copies[1].uri).single()
        assertEquals("0.eng.vtt", caption.name)
        assertTrue(caption.readText().contains("Updated subtitles"))
        val first = copies.first()
        assertEquals("Offline synopsis 1", first.info.overview)
        assertEquals(80, BitmapFactory.decodeFile(first.poster.path).width)
        assertTrue(!copies.last().poster.exists())
        assertTrue(first.position in 19..29)
        val host = screen.activity
        screen.onNode(hasTestTag("resume_card") and hasText(first.title)).performClick()
        var resumedAt = -1L
        screen.waitUntil(8_000) {
            screen.runOnUiThread {
                val controller = host.mediaController ?: return@runOnUiThread false
                val state = controller.playbackState ?: return@runOnUiThread false
                if (state.state != PlaybackState.STATE_PLAYING) {
                    return@runOnUiThread false
                }
                resumedAt = state.position / 1000
                controller.transportControls.pause()
                true
            }
        }
        assertTrue("Saved ${first.position}s, resumed at ${resumedAt}s", resumedAt in (first.position - 1L)..(first.position + 3L))
        screen.waitUntil(5_000) { host.mediaController?.playbackState?.state == PlaybackState.STATE_PAUSED }
        screen.onNodeWithContentDescription(context.getString(R.string.play_tools)).performClick()
        screen.onNodeWithText(copies[1].title).performClick()
        screen.waitUntil(8_000) {
            screen.onAllNodesWithText(copies[1].title).fetchSemanticsNodes().isNotEmpty() &&
                screen.onAllNodesWithText(" / 01:00", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithContentDescription(context.getString(R.string.tracks)).performClick()
        screen.onNodeWithText("eng").assertIsSelected()
        val toggle = screen.onNodeWithContentDescription(context.getString(R.string.sub_toggle))
        toggle.assertIsOn().performClick().assertIsOff()
        toggle.performClick().assertIsOn()
        screen.onNodeWithText("eng").assertIsSelected()
        toggle.performClick().assertIsOff()
        screen.onNodeWithContentDescription(context.getString(R.string.dismiss)).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            .performSemanticsAction(SemanticsActions.SetProgress) { it(58f) }
        val missing = context.getString(R.string.missing_episode)
        screen.waitUntil(10_000) { screen.onAllNodesWithText(missing).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithText(copies.last().title).assertDoesNotExist()
        assertNull(network.activeNetwork)
        screen.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        val preserved = library.videos().filterNot { it.uri.toString() in keys }.map { it.uri }.toSet()
        screen.onNodeWithText(context.getString(R.string.profile)).performClick()
        val updates = File(context.cacheDir, "updates").apply { mkdirs() }
        val temporary = File.createTempFile("update-", ".part", updates)
        val retained = File.createTempFile("unrelated-", ".part", updates)
        try {
            temporary.writeBytes(ByteArray(1024))
            screen.onNodeWithText(context.getString(R.string.storage_title)).performClick()
            val clear = context.getString(R.string.cache_clear, Formatter.formatShortFileSize(context, 1024L))
            screen.waitUntil(5_000) { screen.onAllNodesWithText(clear).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText(clear).performScrollTo().performClick()
            screen.waitUntil(5_000) { !temporary.exists() }
            assertTrue(retained.exists())
            assertTrue(first.poster.exists())
            assertTrue(copies.all { library.hasCopy(File(requireNotNull(it.uri.path))) })
        } finally {
            temporary.delete()
            retained.delete()
        }
        screen.onNodeWithText(context.getString(R.string.manage_copies)).performClick()
        screen.onNodeWithText(context.getString(R.string.edit_downloads)).performClick()
        val season = requireNotNull(first.episode).label
        val captions = context.getString(R.string.local_tracks, 1)
        screen.waitUntil(5_000) {
            screen.onAllNodesWithText(captions, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onAllNodesWithText(season)[0].performClick()
        for (copy in copies) {
            screen.onNode(hasText(copy.title) and isToggleable()).assertIsOn()
        }
        val size = Formatter.formatShortFileSize(context, copies.sumOf { it.bytes })
        val remove = context.getString(R.string.remove_copies, copies.size, size)
        screen.onNodeWithText(remove).performClick()
        screen.onNodeWithText(context.getString(R.string.remove_copies_hint)).assertExists()
        assertTrue(library.videos().count { it.uri.toString() in keys } == 3)
        val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
        assertEquals("off", history.getString("sid:${copies[1].uri}", null))
        val position = history.getInt(first.uri.toString(), 0)
        assertTrue(position > 0)
        screen.onNode(hasText(remove) and hasAnyAncestor(isDialog())).performClick()
        screen.waitUntil(5_000) { library.videos().none { it.uri.toString() in keys } }
        assertEquals(preserved, library.videos().map { it.uri }.toSet())
        assertEquals(position, history.getInt(first.uri.toString(), 0))
        assertTrue(history.getLong("played:${first.uri}", 0L) > 0L)
        assertTrue(history.getBoolean("finished:${copies[1].uri}", false))
        assertEquals(60, history.getInt("duration:${copies[1].uri}", 0))
        assertTrue(!history.contains("sid:${copies[1].uri}"))
        for (copy in copies) {
            assertTrue(!copy.poster.exists())
            assertTrue(library.captions.files(copy.uri).isEmpty())
        }
        fixture.edit().remove("copies").apply()
    }
}
