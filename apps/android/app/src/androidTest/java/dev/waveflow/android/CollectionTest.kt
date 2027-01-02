package dev.waveflow.android

import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.PlaybackChapter

class CollectionTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 标记必须有明确边界，暗场不裁切，片尾后的彩蛋不能被跳过。 */
    @Test
    fun chapterAndFrameBoundaries() {
        assertTrue(chapterSkips(listOf(PlaybackChapter(1, "Intro")), 300).isEmpty())
        val chapters = listOf(PlaybackChapter(200, "片尾"), PlaybackChapter(0, "IntroStart"),
            PlaybackChapter(18, "IntroEnd"), PlaybackChapter(270, "After credits"))
        assertEquals(listOf(ChapterSkip(0, 18, false), ChapterSkip(200, 270, true)), chapterSkips(chapters, 300))
        val unordered = chapters + listOf(PlaybackChapter(-1, "Bad"), PlaybackChapter(300, "End"), PlaybackChapter(18, "Copy"))
        val ordered = orderedChapters(unordered, 300)
        assertEquals(listOf(0, 18, 200, 270), ordered.map { it.second })
        assertEquals(5, orderedChapters(unordered, 0).size)
        assertEquals(-1, ordered.drop(1).chapterAt(17))
        assertEquals(0, ordered.chapterAt(17))
        assertEquals(1, ordered.chapterAt(18))
        assertEquals(3, ordered.chapterAt(290))
        val rows = ordered.mapIndexed { index, chapter -> DirectoryItem(chapter.title, index + 1, clock(chapter.second)) }
        assertEquals(listOf(3), directoryMatches(rows, " credits   04：30 "))
        assertEquals(listOf(1), directoryMatches(rows, "02"))
        assertEquals(listOf(0, 1), directoryMatches(rows, "INTRO"))
        assertEquals(emptyList<Int>(), directoryMatches(rows, "absent"))
        val pixels = IntArray(128 * 80)
        assertEquals(null, borderZoom(pixels, 128, 81, 1.78f, 2.2f))
        assertEquals(null, borderZoom(pixels, 128, 80, Float.NaN, 2.2f))
        assertEquals(null, borderZoom(pixels, 128, 80, 1.78f, 2.2f))
        pixels.fill(-1, 128 * 10, 128 * 70)
        val zoom = requireNotNull(borderZoom(pixels, 128, 80, 1.78f, 2.2f))
        assertTrue(zoom in 1.2f..1.24f)
        for (line in 72..75) {
            pixels.fill(-1, 128 * line + 14, 128 * line + 114)
        }
        assertEquals(zoom, borderZoom(pixels, 128, 80, 1.78f, 2.2f))
        pixels.fill(-1, 0, 128 * 10)
        assertEquals(null, borderZoom(pixels, 128, 80, 1.78f, 2.2f))
    }

    /** 在专用模拟器验证本地组合筛选、海报往返、搜索提交和栏目持久化。 */
    @Test
    fun browseFilterAndSearch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = screen.activity.application as WaveFlowApp
        val options = app.source.collection
        val previous = options.filters
        val id = UUID.randomUUID().toString()
        val file = File(app.filesDir, "downloads/$id")
        val title = "Crossing ${id.take(5)}"
        val original = Original("hd", "HD", null, 0, null, emptyList())
        val task = Download(id, "video:$id", title, original, info = MovieInfo(summary = "2021  ·  Drama"))
        val reader = InstrumentationRegistry.getInstrumentation().uiAutomation
        try {
            file.parentFile?.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(reader.executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")).use { stream ->
                file.outputStream().use { stream.copyTo(it) }
            }
            runBlocking {
                app.library.downloaded(file, task)
                app.refresh()
            }
            val copy = app.library.videos().single { it.uri.path == file.absolutePath }
            val justOpened = copy.copy(played = 1L, position = 0)
            assertTrue(!LibraryGroup.WATCHED.includes(justOpened, options))
            assertTrue(LibraryGroup.UNWATCHED.includes(justOpened, options))
            assertTrue(LibraryGroup.WATCHED.includes(justOpened.copy(finished = true), options))
            screen.onNodeWithText(app.getString(R.string.library)).performClick()
            screen.onNodeWithContentDescription(app.getString(R.string.refine)).performClick()
            screen.onNodeWithText(app.getString(R.string.kind_movie)).performClick()
            screen.waitUntil(5000) {
                screen.onAllNodesWithText(app.getString(R.string.year_filter)).fetchSemanticsNodes().isNotEmpty()
            }
            screen.onNodeWithTag("filter-year").performScrollToNode(hasText("2021"))
            screen.onNodeWithText("2021").performClick()
            screen.onNodeWithTag("filter-genre").performScrollToNode(hasText("Drama"))
            screen.onNodeWithText("Drama").performClick()
            screen.onNodeWithTag("apply-filters").performClick()
            assertEquals(Refinement("movie", "2021", "Drama"), CollectionOptions(app).filters)
            screen.onNodeWithText(title).performClick()
            screen.onNodeWithTag("movie-play").assertIsDisplayed()
            screen.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            screen.onNodeWithText(title).assertIsDisplayed()
            screen.onNodeWithContentDescription(app.getString(R.string.search)).performClick()
            screen.onNode(hasSetTextAction()).performTextInput("Crossing Drama")
            screen.onNode(hasSetTextAction()).performImeAction()
            assertEquals("Crossing Drama", CollectionOptions(app).terms.first())
            screen.runOnIdle {
                options.move(Shelf.MOVIES, -1)
                assertEquals(Shelf.MOVIES, CollectionOptions(app).order.first())
                options.move(Shelf.MOVIES, 1)
            }
        } finally {
            options.clearTerms()
            options.apply(previous)
            runBlocking {
                app.library.videos().find { it.uri.lastPathSegment == id }?.let { app.library.forget(it) }
                app.refresh()
            }
            file.delete()
        }
    }

    /** 手柄短拖、跨行、取消均不误触开关，只有松手落位才写入排序。 */
    @Test
    fun shelfSettings() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = screen.activity.application as WaveFlowApp
        screen.onNodeWithText(app.getString(R.string.profile)).performClick()
        screen.onNodeWithText(app.getString(R.string.shelves)).performClick()
        val options = app.source.collection
        val order = options.order
        val hidden = options.hidden
        val moving = order[1]
        val handle = screen.onNodeWithTag("shelf-drag-${moving.name}")
        val first = screen.onNodeWithTag("shelf-drag-${order.first().name}")
        val stride = handle.fetchSemanticsNode().boundsInRoot.top - first.fetchSemanticsNode().boundsInRoot.top
        assertTrue(stride > 0)
        val switch = screen.onNodeWithTag("shelf-${moving.name}")
        try {
            handle.performTouchInput {
                down(center)
                moveBy(Offset(0f, stride * 2))
            }
            screen.waitForIdle()
            assertEquals(order, CollectionOptions(app).order)
            assertTrue(handle.fetchSemanticsNode().boundsInRoot.top > first.fetchSemanticsNode().boundsInRoot.top + stride * 2)
            handle.performTouchInput { cancel() }
            screen.waitForIdle()
            assertEquals(order, CollectionOptions(app).order)
            handle.performTouchInput { swipe(center, center - Offset(0f, stride), 180) }
            screen.waitForIdle()
            assertEquals(moving, CollectionOptions(app).order.first())
            handle.performTouchInput { swipe(center, center + Offset(0f, stride * 3), 280) }
            screen.waitForIdle()
            assertEquals(moving, CollectionOptions(app).order[3])
            assertEquals(hidden, CollectionOptions(app).hidden)
            handle.performTouchInput {
                down(center)
                moveBy(Offset(0f, -stride))
                updatePointerTo(0, center - Offset(0f, stride * 2))
                up()
            }
            screen.waitForIdle()
            assertEquals(order, CollectionOptions(app).order)
            switch.performClick()
            assertEquals(moving.name !in hidden, moving.name in CollectionOptions(app).hidden)
            switch.performClick()
            assertEquals(hidden, CollectionOptions(app).hidden)
        } finally {
            screen.runOnIdle {
                if (order != options.order) {
                    options.move(moving, 1 - options.order.indexOf(moving))
                }
                if (hidden != options.hidden) {
                    options.toggle(moving)
                }
            }
        }
    }
}
