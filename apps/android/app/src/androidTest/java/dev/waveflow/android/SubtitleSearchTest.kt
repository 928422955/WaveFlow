package dev.waveflow.android

import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.SurfaceView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class SubtitleSearchTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private val simple = SubtitleMatch("Sample.S02E03.WEB.srt", "https://example.invalid/1".toHttpUrl(), "srt", "简体", 3600)
    private val english = SubtitleMatch("Sample.S02E03.BluRay.ass", "https://example.invalid/2".toHttpUrl(), "ass", "英语", 3598)

    /** 只保留实际季集和片名，明确错集不可出现在结果里。 */
    @Test
    fun cleanTitleAndRankMatches() {
        assertEquals("Sample Movie", subtitleTerm("/local/Sample.Movie.2160p.BluRay.mkv", null))
        assertEquals("Sample S02E03", subtitleTerm("Sample · S02E03 · Name", null))
        assertEquals("Sample S02E03", subtitleTerm("Name", Episode("key", 3, 9, "Sample · 第2季")))
        val wrong = simple.copy(name = "Sample.S01E03.srt")
        val other = simple.copy(name = "Sample.S02E03.Other.srt", seconds = 3400)
        val sorted = rankedSubtitles(listOf(wrong, english, other, simple), "Sample S02E03", 3600, Locale.SIMPLIFIED_CHINESE)
        assertEquals(listOf(simple, other, english), sorted)
        assertEquals(listOf(simple), rankedSubtitles(listOf(simple, simple.copy(name = "Sample.E04.srt")),
            "Sample E03", 3600, Locale.ENGLISH))
        val preferred = CaptionLanguage.SIMPLE.label
        val term = "Sample S02E03"
        val uncertain = listOf(wrong, other, english, simple.copy(seconds = 0), simple.copy(name = "Sample.srt"),
            simple.copy(name = "Sample2.S02E03.srt"), simple.copy(name = "Sample.S02E03.E04.srt"))
        assertEquals(null, automaticCaption(uncertain, term, 3600, preferred))
        assertEquals(simple, automaticCaption(uncertain + simple, term, 3600, preferred))
        assertEquals(null, automaticCaption(listOf(simple), "Sample E03", 3600, preferred))
        assertEquals(english, rankedSubtitles(listOf(simple, english), term, 3600, Locale.CHINA,
            CaptionLanguage.ENGLISH).first())
        assertEquals("Sample E03", subtitleTerm("Sample · #03 · Title", null))
    }

    /** 一次点击进入反馈，切语言不重查，应用失败后仍可原位重试。 */
    @Test
    fun searchFilterRetryAndReopen() {
        val activity = screen.activity
        val answer = CompletableDeferred<List<SubtitleMatch>>()
        val terms = mutableListOf<String>()
        val choices = mutableListOf<SubtitleMatch>()
        screen.runOnUiThread {
            activity.setContent {
                val scope = rememberCoroutineScope()
                val session = remember {
                    SubtitleSession("Sample S02E03", scope, lookup = { term ->
                        terms.add(term)
                        answer.await()
                    }, fetchSample = { error("Unexpected preview") }, apply = { match ->
                        choices.add(match)
                        if (choices.size == 1) {
                            throw IOException()
                        }
                    })
                }
                GestureSheet("CC", dismiss = session::leave, background = Panel) {
                    Column(Modifier.padding(16.dp)) {
                        SubtitlePicker(session) { Text("Local track") }
                    }
                }
            }
        }
        screen.onNodeWithText("Local track").assertIsDisplayed()
        assertTrue(terms.isEmpty())
        screen.onNodeWithText(activity.getString(R.string.caption_search)).performClick()
        screen.onNodeWithText(activity.getString(R.string.caption_searching)).assertIsDisplayed()
        answer.complete(listOf(simple, english))
        screen.onNodeWithText(activity.getString(R.string.caption_simple)).performClick()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertDoesNotExist()
        screen.onNodeWithText("Sample.S02E03.WEB").performClick()
        screen.onNodeWithText(activity.getString(R.string.caption_error)).assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.retry)).performClick()
        screen.onNodeWithText("Local track").assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.caption_results)).performClick()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        screen.onNodeWithText("Sample S02E03").performClick()
        screen.onNodeWithTag("subtitle-query").performTextReplacement("Different")
        screen.onNodeWithContentDescription(activity.getString(R.string.cancel)).performClick()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertDoesNotExist()
        assertEquals(listOf("Sample S02E03"), terms)
        assertEquals(listOf(simple, simple), choices)
    }

    /** 编辑与取消不触发搜索，迟到的查询不能覆盖键盘提交的新结果。 */
    @Test
    fun cancelThenSubmitWithKeyboard() {
        val activity = screen.activity
        val old = CompletableDeferred<List<SubtitleMatch>>()
        val terms = mutableListOf<String>()
        screen.runOnUiThread {
            activity.setContent {
                val scope = rememberCoroutineScope()
                val session = remember {
                    SubtitleSession("First", scope, lookup = { term ->
                        terms.add(term)
                        if (term == "First") { old.await() } else { emptyList() }
                    }, fetchSample = { error("Unexpected preview") }, apply = { error("Unexpected selection") })
                }
                Column(Modifier.padding(24.dp)) {
                    SubtitlePicker(session) { Text("Tracks") }
                }
            }
        }
        screen.onNodeWithTag("subtitle-action").performClick()
        screen.onNodeWithContentDescription(activity.getString(R.string.cancel)).performClick()
        screen.onNodeWithText("Tracks").assertIsDisplayed()
        screen.onNodeWithTag("subtitle-edit").performClick()
        val field = screen.onNodeWithTag("subtitle-query")
        field.performTextReplacement("Second")
        assertEquals(listOf("First"), terms)
        field.performImeAction()
        old.complete(listOf(simple))
        screen.onNodeWithText(activity.getString(R.string.caption_no_match)).assertIsDisplayed()
        assertEquals(listOf("First", "Second"), terms)
    }

    /** 预览失败可原位重试，加载后重用原文；应用失败不丢失当前对白。 */
    @Test
    fun previewRetryAndApply() {
        val activity = screen.activity
        var requests = 0
        var attempts = 0
        val data = "1\n00:00:04,000 --> 00:00:06,000\nA quiet evening".toByteArray()
        screen.runOnUiThread {
            activity.setContent {
                val scope = rememberCoroutineScope()
                val session = remember {
                    SubtitleSession("Sample", scope, lookup = { listOf(simple) }, fetchSample = {
                        requests++
                        if (requests == 1) { throw IOException() }
                        data
                    }, apply = { match ->
                        assertTrue(previewBytes(match) === data)
                        attempts++
                        if (attempts == 1) { throw IOException() }
                    })
                }
                Column(Modifier.padding(16.dp)) {
                    SubtitlePicker(session) { Text("Local track") }
                }
            }
        }
        screen.onNodeWithTag("subtitle-action").performClick()
        screen.onNodeWithText(activity.getString(R.string.preview_lines)).performClick()
        val retry = screen.onNodeWithText(activity.getString(R.string.retry))
        retry.performClick()
        val line = screen.onNodeWithText("A quiet evening")
        screen.waitUntil(5000) { line.isDisplayed() }
        screen.onNodeWithText(activity.getString(R.string.use_sub)).performClick()
        line.assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.caption_error)).assertIsDisplayed()
        retry.performClick()
        screen.onNodeWithText("Local track").assertIsDisplayed()
        assertEquals(2, requests)
        assertEquals(2, attempts)
    }

    /** 离开预览取消挂起的读取，旧文件迟到也不能替换下一条对白。 */
    @Test
    fun cancelPendingPreview() {
        val activity = screen.activity
        val pending = CompletableDeferred<ByteArray>()
        lateinit var session: SubtitleSession
        screen.runOnUiThread {
            activity.setContent {
                val scope = rememberCoroutineScope()
                session = remember {
                    SubtitleSession("Sample", scope, lookup = { listOf(simple, english) }, fetchSample = { match ->
                        if (match == simple) { pending.await() } else {
                            "00:01.000 --> 00:03.000\nNew line".toByteArray()
                        }
                    }, apply = { error("Unexpected selection") })
                }
                Column(Modifier.padding(16.dp)) {
                    SubtitlePicker(session) { Text("Local track") }
                }
            }
        }
        screen.onNodeWithTag("subtitle-action").performClick()
        screen.runOnIdle { session.openPreview(simple) }
        screen.onNodeWithTag("subtitle-preview").assertIsDisplayed()
        screen.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
        screen.onNodeWithTag("subtitle-results").assertIsDisplayed()
        screen.runOnIdle { session.openPreview(english) }
        pending.complete("00:01.000 --> 00:03.000\nOld line".toByteArray())
        screen.waitUntil(5000) { screen.onNodeWithText("New line").isDisplayed() }
        screen.onNodeWithText("Old line").assertDoesNotExist()
    }

    /** 仅用测试样片让 libmpv 实际加载文本字幕，结束后删除本次私有文件。 */
    @Test
    fun selectRealCaption() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture") == "true")
        val activity = screen.activity
        val app = activity.application as WaveFlowApp
        val clip = File(app.cacheDir, "sample-" + UUID.randomUUID() + ".mp4")
        val uri = Uri.fromFile(clip)
        val input = instrumentation.uiAutomation.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
            clip.outputStream().use { output -> stream.copyTo(output) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(activity, uri, ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                activity.setContent {
                    AndroidView(factory = { context -> SurfaceView(context).apply { holder.addCallback(player) } },
                        modifier = Modifier.fillMaxSize())
                }
            }
            screen.waitUntil(12_000) { player.ready }
            val manager = activity.getSystemService(AudioManager::class.java)
            val interruption = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setOnAudioFocusChangeListener {}.build()
            assertTrue(!player.paused)
            try {
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(interruption))
                screen.waitUntil(5000) { player.paused }
            } finally {
                manager.abandonAudioFocusRequest(interruption)
            }
            screen.runOnIdle {
                assertTrue(player.paused)
                player.toggle()
                assertTrue(!player.paused)
            }
            val data = "1\n00:00:00,000 --> 00:00:50,000\nSample\n".toByteArray()
            val file = app.library.captions.store(uri, "srt", data)
            screen.runOnIdle {
                assertTrue(player.applyCaption(file, "Sample caption"))
                assertEquals("Sample caption", player.subtitles.single { it.selected }.name)
                player.adjustSubtitles(offset = 2)
                assertEquals(2, player.subtitleOffset)
            }
            val next = app.library.captions.store(uri, "srt", data)
            screen.runOnIdle {
                assertTrue(player.applyCaption(next, "Second caption"))
                assertEquals(0, player.subtitleOffset)
                assertEquals("Second caption", player.subtitles.single().name)
                assertTrue(player.subtitles.single().selected)
                player.toggleSubtitles()
                assertTrue(!player.subtitlesEnabled)
                player.toggleSubtitles()
                assertEquals("Second caption", player.subtitles.single { it.selected }.name)
            }
        } finally {
            screen.runOnUiThread { player.close() }
            app.library.captions.removeImported(uri)
            clip.delete()
        }
    }
}
