package dev.waveflow.android

import android.graphics.Bitmap
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.PixelCopy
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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** 格式和语种可叠加、撤销，不重复请求；应用失败后仍可原位重试。 */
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
        val srt = screen.onNodeWithText("SRT")
        val ass = screen.onNodeWithText("ASS")
        val chinese = screen.onNodeWithText(activity.getString(R.string.caption_simple))
        ass.performClick().assertIsSelected()
        screen.onNodeWithText("Sample.S02E03.WEB").assertDoesNotExist()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertIsDisplayed()
        chinese.performClick().assertIsSelected()
        screen.onNodeWithText(activity.getString(R.string.caption_no_match)).assertIsDisplayed()
        srt.performClick().assertIsSelected()
        chinese.assertIsSelected()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        srt.performClick()
        chinese.assertIsSelected()
        screen.onNodeWithText(activity.getString(R.string.caption_all)).performClick().assertIsSelected()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertIsDisplayed()
        chinese.performClick()
        srt.performClick()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertDoesNotExist()
        screen.onNodeWithText("Sample.S02E03.WEB").performClick()
        screen.onNodeWithText(activity.getString(R.string.caption_error)).assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.retry)).performClick()
        screen.onNodeWithText("Local track").assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.caption_results)).performClick()
        srt.assertIsSelected()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        screen.onNodeWithText("Sample S02E03").performClick()
        screen.onNodeWithTag("subtitle-query").performTextReplacement("Different")
        screen.onNodeWithContentDescription(activity.getString(R.string.cancel)).performClick()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        screen.onNodeWithText("Sample.S02E03.BluRay").assertDoesNotExist()
        assertEquals(listOf("Sample S02E03"), terms)
        assertEquals(listOf(simple, simple), choices)
    }

    @Test
    fun inspectMissingDuration() {
        val damaged = english.copy(seconds = 0)
        val valid = english.copy(url = "https://example.invalid/3".toHttpUrl())
        val ready = CompletableDeferred<Unit>()
        val remaining = CompletableDeferred<Unit>()
        var assOnly = false
        lateinit var session: SubtitleSession
        screen.runOnUiThread {
            screen.activity.setContent {
                val scope = rememberCoroutineScope()
                session = remember {
                    SubtitleSession("Sample", scope, lookup = {
                        if (assOnly) { listOf(valid) } else { listOf(damaged, valid, simple) }
                    },
                        fetchSample = { error("Unexpected download") }, inspect = { batch, first ->
                            assertTrue(simple !in batch)
                            assertTrue(valid in batch && valid.seconds > 0)
                            first(valid)
                            if (assOnly) { remaining.await() } else { ready.await() }
                            setOf(damaged.url)
                        }, apply = {})
                }
                SubtitlePicker(session) { Text("Local") }
            }
        }
        screen.onNodeWithTag("subtitle-action").performClick()
        screen.onNodeWithText("Sample.S02E03.WEB").assertIsDisplayed()
        screen.runOnIdle {
            assertTrue(session.checking)
            assertEquals(listOf(simple), session.results)
        }
        ready.complete(Unit)
        screen.waitUntil(3000) { !session.checking }
        assertEquals(listOf(valid, simple), session.results)
        screen.runOnIdle { session.filterBy(null, "ass") }
        assertEquals(listOf(valid), session.visibleResults)
        screen.runOnIdle { session.search(refresh = true) }
        screen.waitUntil(3000) { !session.checking && session.pending == null }
        assertEquals(null, session.format)
        assertEquals(listOf(valid, simple), session.results)
        screen.runOnIdle {
            assOnly = true
            session.search(refresh = true)
        }
        try {
            screen.waitUntil(3000) { session.results == listOf(valid) }
        } finally {
            remaining.complete(Unit)
        }
    }

    /** 预览与应用都剔除无效正文；清理失效的语言筛选，网络错误仍允许重试。 */
    @Test
    fun discardOnlyInvalidContent() {
        lateinit var session: SubtitleSession
        var notices = 0
        var retry = true
        screen.runOnUiThread {
            screen.activity.setContent {
                val scope = rememberCoroutineScope()
                session = remember {
                    SubtitleSession("Sample", scope, lookup = { listOf(simple, english) },
                        fetchSample = { match ->
                            if (match == simple && retry) { throw IOException() }
                            throw InvalidSubtitle()
                        }, onInvalid = { notices++ }, apply = { match -> previewBytes(match) })
                }
                SubtitlePicker(session) { Text("Local") }
            }
        }
        screen.onNodeWithTag("subtitle-action").performClick()
        screen.runOnIdle { session.filterBy(english.languageLabel(), "ass"); session.openPreview(english) }
        screen.waitUntil(3000) { session.preview == null }
        screen.runOnIdle {
            assertEquals(null, session.filter)
            assertEquals(null, session.format)
            assertEquals(listOf(simple), session.results)
            session.select(simple)
        }
        screen.onNodeWithText(screen.activity.getString(R.string.retry)).assertIsDisplayed()
        screen.runOnIdle {
            retry = false
            session.select(simple)
        }
        screen.onNodeWithText(screen.activity.getString(R.string.caption_no_match)).assertIsDisplayed()
        assertEquals(2, notices)
        screen.runOnIdle { session.search(refresh = true) }
        screen.waitUntil(3000) { session.pending == null }
        assertTrue(session.results?.isEmpty() == true)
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
        val publicLookup = InstrumentationRegistry.getArguments().getString("publicCaption") == "true"
        val activity = screen.activity
        val app = activity.application as WaveFlowApp
        val clip = File(app.cacheDir, "sample-" + UUID.randomUUID() + ".mp4")
        val uri = Uri.fromFile(clip)
        val input = instrumentation.uiAutomation.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
            clip.outputStream().use { output -> stream.copyTo(output) }
        }
        val surface = screen.runOnUiThread { SurfaceView(activity) }
        val player = screen.runOnUiThread {
            LocalPlayer(activity, uri, ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                activity.setContent {
                    AndroidView(factory = { surface.apply { holder.addCallback(player) } },
                        modifier = Modifier.fillMaxSize())
                    if (publicLookup) {
                        val session = rememberSubtitleSession(player, "Metropolis 1927", null) {}
                        Column(Modifier.padding(24.dp)) { SubtitlePicker(session) {} }
                    }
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
            screen.runOnIdle {
                player.pause()
                player.seek(5)
            }
            screen.waitUntil(5000) { player.paused && player.displaySeconds == 5 && player.seconds == 5 }
            var baseline = videoPixels(surface)
            screen.waitUntil(5000) {
                val current = videoPixels(surface)
                val difference = changedPixels(baseline, current)
                baseline = current
                difference < 20
            }
            val data = "1\n00:00:00,000 --> 00:00:50,000\n字幕测试 · Sample\n".toByteArray()
            runBlocking { app.library.captions.install(player, data, "Sample caption") }
            screen.runOnIdle {
                assertEquals("Sample caption", player.subtitles.single { it.selected }.name)
            }
            screen.waitUntil(5000) { changedPixels(baseline, videoPixels(surface)) > 60 }
            screen.runOnIdle {
                player.adjustSubtitles(offset = 2)
                assertEquals(2, player.subtitleOffset)
            }
            val vtt = "WEBVTT\n\n00:00.000 --> 00:50.000\n另一条字幕 · Second\n"
            runBlocking {
                app.library.captions.install(player, normalized(vtt.toByteArray(Charsets.UTF_16)), "Second caption")
                app.library.captions.install(player, data, "Late result", automatic = true)
                assertTrue(runCatching {
                    app.library.captions.install(player, "<html>error".toByteArray(), "Invalid")
                }.exceptionOrNull() is IOException)
            }
            val next = app.library.captions.files(uri).single()
            assertEquals("vtt", next.extension)
            app.library.captions.remove(requireNotNull(next.parentFile).name, keepSelection = true)
            assertEquals(vtt, next.readText())
            val rejected = File.createTempFile("rejected", ".srt", app.cacheDir)
            try {
                rejected.writeBytes(data)
                screen.runOnIdle {
                    assertTrue(!player.applyCaption(rejected, app.cacheDir, "Rejected", automatic = false))
                    assertEquals(next, player.activeCaption)
                }
            } finally {
                rejected.delete()
            }
            screen.runOnIdle {
                assertEquals(0, player.subtitleOffset)
                assertEquals("Second caption", player.subtitles.single().name)
                assertTrue(player.subtitles.single().selected)
            }
            screen.waitUntil(5000) { changedPixels(baseline, videoPixels(surface)) > 60 }
            val withCaption = videoPixels(surface)
            screen.runOnIdle {
                player.toggleSubtitles()
                assertTrue(!player.subtitlesEnabled)
            }
            screen.waitUntil(5000) { changedPixels(withCaption, videoPixels(surface)) > 60 }
            val hidden = videoPixels(surface)
            screen.runOnIdle {
                player.toggleSubtitles()
                assertEquals("Second caption", player.subtitles.single { it.selected }.name)
            }
            screen.waitUntil(5000) { changedPixels(hidden, videoPixels(surface)) > 60 }
            if (publicLookup) {
                screen.onNodeWithTag("subtitle-action").performClick()
                val use = screen.onAllNodesWithTag("subtitle-match")
                screen.waitUntil(20_000) { use.fetchSemanticsNodes().isNotEmpty() }
                use[0].performClick()
                screen.waitUntil(20_000) {
                    player.subtitles.singleOrNull { it.selected }?.name?.let { it != "Second caption" } == true
                }
                val selected = app.library.captions.files(uri).single()
                assertEquals(selected, player.activeCaption)
                assertTrue(captionLines(selected.readText(), 1).isNotEmpty())
            }
        } finally {
            screen.runOnUiThread { player.close() }
            app.library.captions.removeImported(uri)
            clip.delete()
        }
    }

    /** 在线字幕与内封字幕共存时，重开播放器后 CC 首行保留文件名、格式和选中状态。 */
    @Test
    fun downloadedCaptionAfterReopen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = screen.activity
        val app = host.application as WaveFlowApp
        val clip = File.createTempFile("captions", ".mkv", app.cacheDir)
        val uri = Uri.fromFile(clip)
        val input = instrumentation.uiAutomation.executeShellCommand("cat /sdcard/Download/WaveFlow-Letterbox.mkv")
        ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
            clip.outputStream().use { output -> source.copyTo(output) }
        }
        val label = "简体 · Sample.S03E03.srt"
        val data = "1\n00:00:00,000 --> 00:00:30,000\nSaved caption\n".toByteArray()
        try {
            repeat(2) { pass ->
                val player = LocalPlayer(host, uri, ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY),
                    app.library.captions.files(uri))
                try {
                    screen.runOnUiThread {
                        host.setContent { Playback(player, host.window, "Fixture", {}, null, null, {}, false) }
                    }
                    screen.waitUntil(12000) { player.ready }
                    screen.runOnUiThread { player.pause() }
                    if (pass == 0) {
                        runBlocking { app.library.captions.install(player, data, label) }
                        screen.runOnUiThread { player.adjustSubtitles(offset = 7) }
                    } else {
                        assertEquals(7, player.subtitleOffset)
                    }
                    screen.onNodeWithContentDescription(host.getString(R.string.tracks)).performClick()
                    screen.onNodeWithText(label).assertIsDisplayed().assertIsSelected()
                    screen.onNodeWithText(host.getString(R.string.downloaded), substring = true).assertIsDisplayed()
                    assertEquals(3, player.subtitles.size)
                    assertEquals(player.onlineTrack, player.primarySubtitles.first().id)
                    assertEquals(app.library.captions.files(uri).single(), player.activeCaption)
                    if (pass == 1) {
                        val id = requireNotNull(player.onlineTrack)
                        screen.runOnUiThread {
                            assertFalse(player.removeCaption(id + 1))
                            assertTrue(player.removeCaption(id))
                        }
                        assertTrue(app.library.captions.files(uri).isEmpty())
                        assertEquals(2, player.subtitles.size)
                        assertTrue(player.onlineTrack == null)
                    }
                } finally {
                    screen.runOnUiThread {
                        host.setContent {}
                        player.close()
                    }
                    screen.waitForIdle()
                }
            }
        } finally {
            app.library.captions.removeImported(uri)
            clip.delete()
        }
    }

    /** 仅采样测试视频的独立输出表面，不把 Compose 的选中状态或提示算成字幕。 */
    private fun videoPixels(surface: SurfaceView): IntArray {
        val frame = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val ready = CountDownLatch(1)
        var status = PixelCopy.ERROR_UNKNOWN
        PixelCopy.request(surface, frame, { result -> status = result; ready.countDown() }, Handler(Looper.getMainLooper()))
        check(ready.await(2, TimeUnit.SECONDS) && status == PixelCopy.SUCCESS) { "Video surface unavailable: $status" }
        val pixels = IntArray(320 * 240)
        frame.getPixels(pixels, 0, 320, 0, 0, 320, 240)
        frame.recycle()
        return pixels
    }

    /** 同一暂停帧的亮度明显变化才计入，避免微小的色彩抖动干扰。 */
    private fun changedPixels(before: IntArray, after: IntArray): Int =
        before.indices.count { kotlin.math.abs((before[it] and 255) - (after[it] and 255)) > 45 }
}
