package dev.waveflow.android

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class MobileInteractionTest {
    @get:Rule
    val screen = if (InstrumentationRegistry.getArguments().getString("externalActivity") == "true") {
        createEmptyComposeRule()
    } else {
        createAndroidComposeRule<MainActivity>()
    }

    private fun measureEntry(window: Window, page: String, click: () -> Unit) {
        if (Build.VERSION.SDK_INT < 31) {
            click()
            return
        }
        val frames = mutableListOf<Long>()
        val phases = listOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.INPUT_HANDLING_DURATION,
            FrameMetrics.ANIMATION_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION,
            FrameMetrics.SYNC_DURATION, FrameMetrics.COMMAND_ISSUE_DURATION, FrameMetrics.GPU_DURATION)
        val samples = mutableListOf<Pair<Int, FrameMetrics>>()
        var missed = 0
        var lost = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (total > 0 && deadline > 0) {
                lost += dropped
                frames.add(total)
                if (total > deadline) {
                    missed++
                    if (samples.size < 18) {
                        samples.add(frames.size to FrameMetrics(metrics))
                    }
                }
            }
        }
        screen.runOnUiThread { window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        try {
            click()
            val end = SystemClock.elapsedRealtime() + 850
            screen.waitUntil(5000) { SystemClock.elapsedRealtime() >= end }
        } finally {
            screen.runOnUiThread {
                window.removeOnFrameMetricsAvailableListener(listener)
                val ordered = frames.sorted()
                val tail = ordered.getOrNull((ordered.size * 95 + 99) / 100 - 1)?.div(1_000_000.0)
                val slow = samples.map { (index, metrics) ->
                    val costs = phases.joinToString("/") { (metrics.getMetric(it) / 1_000_000).toString() }
                    "$index:${metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000}=$costs"
                }
                val result = "$page frames=${frames.size} missed=$missed p95Ms=$tail lost=$lost slowMs=$slow"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("playbackMetrics", result)
                })
            }
        }
    }

    private fun activity(): MainActivity {
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        screen.waitUntil(15_000) {
            screen.runOnUiThread { lifecycle.getActivitiesInStage(Stage.RESUMED).any { it is MainActivity } }
        }
        return screen.runOnUiThread {
            lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
        }
    }

    /** 仅在授权真机上只读打开电影，核对原片和下半页，不发起播放、下载或收藏。 */
    @Test
    fun liveMovieDetail() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveMovie") == "true")
        val app = activity().application as WaveFlowApp
        screen.waitUntil(16_000) {
            app.source.catalog.section("Movie").isNotEmpty() && app.source.catalog.feeds.none { it.loading }
        }
        val first = app.source.catalog.section("Movie").first()
        measureEntry(activity().window, "movie") {
            screen.onNode(hasText(first.entry.name) and hasClickAction() and !hasTestTag("home-feature"))
                .performSemanticsAction(SemanticsActions.OnClick)
        }
        screen.waitUntil(15_000) { app.source.editions?.video?.key == first.entry.key && !app.source.loading }
        screen.waitUntil(12_000) {
            screen.onAllNodesWithTag("movie-art", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithTag("movie-play").assertIsDisplayed().assertIsEnabled()
        screen.waitUntil(8000) { screen.onAllNodesWithTag("movie-facts").fetchSemanticsNodes().isNotEmpty() }
        if (screen.onAllNodesWithTag("movie-audio").fetchSemanticsNodes().isNotEmpty()) {
            screen.onNodeWithTag("movie-audio").performTouchInput { click() }
            screen.onNodeWithTag("movie-track-details").assertIsDisplayed()
            screen.onNodeWithTag("movie-track-details").performSemanticsAction(SemanticsActions.Dismiss)
            screen.onNodeWithTag("movie-track-details").assertDoesNotExist()
            screen.onNodeWithTag("movie-play").assertIsDisplayed()
        }
        screen.onNodeWithTag("movie-detail").performTouchInput { swipeUp() }
        screen.onNodeWithTag("movie-facts").performScrollTo().assertIsDisplayed()
        if (InstrumentationRegistry.getArguments().getString("verifySize") == "true") {
            screen.onNodeWithTag("movie-facts").performSemanticsAction(SemanticsActions.OnClick)
            val checkSize = hasText(app.getString(R.string.check_size)) and hasClickAction()
            if (screen.onAllNodes(checkSize).fetchSemanticsNodes().isNotEmpty()) {
                screen.onNode(checkSize).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                screen.waitUntil(8000) { !app.source.loading }
                check(app.source.error == null) { "Size unavailable" }
                screen.onNode(checkSize).assertDoesNotExist()
            }
            screen.onNodeWithText(app.getString(R.string.file_size)).assertExists()
            screen.onNodeWithTag("media-section-${R.string.video_info}").assertExists()
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            screen.waitUntil(4000) {
                screen.onAllNodesWithTag("media-section-${R.string.video_info}").fetchSemanticsNodes().isEmpty()
            }
        }
        screen.runOnIdle { activity().onBackPressedDispatcher.onBackPressed() }
    }

    /** 可选的指定剧目横幅检查，仅打开详情，不播放或写入搜索历史。 */
    @Test
    fun liveSeriesArtwork() {
        val title = InstrumentationRegistry.getArguments().getString("artworkTitle").orEmpty()
        assumeTrue(title.isNotBlank())
        val source = (activity().application as WaveFlowApp).source
        screen.waitUntil(12000) {
            !source.loading && source.catalog.section("Series").isNotEmpty() &&
                source.catalog.allTitles.any { it.entry.key.startsWith("series:") && it.entry.name.equals(title, true) }
        }
        val target = source.catalog.allTitles.first { it.entry.key.startsWith("series:") && it.entry.name.equals(title, true) }
        val first = source.catalog.section("Series").first()
        screen.onNode(hasText(first.entry.name) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        screen.waitUntil(12000) { source.folder?.show?.key == first.entry.key && !source.loading }
        screen.runOnIdle { check(source.openTitle(target)) }
        screen.waitUntil(12000) { source.folder?.show?.key == target.entry.key }
        screen.waitUntil(7000) { screen.onAllNodesWithTag("series-play").fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithTag("series-play").assertIsDisplayed()
        screen.waitUntil(10000) {
            screen.onAllNodesWithTag("series-art", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithTag("series-art", useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(hasText(target.entry.name) or hasContentDescription(target.entry.name)).assertIsDisplayed()
        val info = runBlocking { source.seriesDetails(target.entry) }
        if (info?.logo != null) {
            val logo = runBlocking { source.titleImage(target.entry, info.logo, null) }
            check(logo != null) { "No server logo image" }
        }
    }

    /** 仅显式授权时从真机首页打开可见剧集，验证真实封面与选集，不播放或下载。 */
    @Test
    fun liveSeriesDetail() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveSeries") == "true")
        val activity = activity()
        val app = activity.application as WaveFlowApp
        screen.waitUntil(16_000) {
            app.source.catalog.section("Series").isNotEmpty() && app.source.catalog.feeds.none { it.loading }
        }
        screen.onNodeWithText(app.getString(R.string.my_servers)).assertDoesNotExist()
        val show = app.source.catalog.section("Series").first()
        measureEntry(activity.window, "series") {
            screen.onNode(hasText(show.entry.name) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        }
        screen.waitUntil(15_000) {
            app.source.folder?.show?.key == show.entry.key &&
                screen.onAllNodesWithTag("series-art", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                screen.onAllNodesWithTag("series-all").fetchSemanticsNodes().isNotEmpty()
        }
        val folder = requireNotNull(app.source.folder)
        check(folder.show?.key == show.entry.key)
        check(folder.episodes.isNotEmpty())
        screen.onNodeWithTag("series-play").assertIsDisplayed()
        screen.onNodeWithTag("series-all").performScrollTo()
        screen.onNodeWithTag("series-all").performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithTag("preview-play").assertIsDisplayed()
        screen.onNodeWithText(app.getString(R.string.series_choose)).assertDoesNotExist()
        screen.onNodeWithTag("gesture-sheet").performTouchInput { swipeDown() }
        screen.onNodeWithTag("series-play").assertIsDisplayed()
        screen.onNodeWithTag("series-all").performTouchInput { click() }
        screen.onNodeWithTag("preview-play").assertIsDisplayed()
        screen.onNodeWithTag("sheet-scrim").performTouchInput { click(Offset(center.x, 12f)) }
        screen.onNodeWithContentDescription(app.getString(R.string.series_download)).performTouchInput { click() }
        screen.onNodeWithText(app.getString(R.string.series_all_available)).assertIsDisplayed()
        screen.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        screen.onNodeWithTag("series-play").assertIsDisplayed()
    }

    /** 长简介展开后片名随滚动进入顶栏，回到顶部仍能原位收起。 */
    @Test
    fun movieOverviewAndToolbar() {
        val activity = activity()
        var returned = false
        screen.runOnUiThread {
            activity.setContent {
                MoviePage(
                    title = "Sample", summary = "2026", overview = "Movie overview. ".repeat(140),
                    library = "Cinema", duration = 6000, position = 600, finished = false,
                    back = { returned = true }, play = {}, artwork = {}, actions = {},
                ) {
                    MovieFacts(1024L, listOf(R.string.video_format to "HEVC"))
                }
            }
        }
        screen.onNodeWithTag("movie-bar").assertDoesNotExist()
        screen.onNodeWithText(activity.getString(R.string.series_intro_more)).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithTag("movie-facts").performScrollTo().assertIsDisplayed()
        screen.onNodeWithTag("movie-bar").assertIsDisplayed()
        screen.onNodeWithText(activity.getString(R.string.series_intro_less)).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithTag("movie-detail").performTouchInput { swipeDown() }
        screen.onNodeWithTag("movie-bar").assertDoesNotExist()
        screen.onNodeWithTag("movie-play").assertIsDisplayed()
        screen.onNodeWithContentDescription(activity.getString(R.string.back)).performSemanticsAction(SemanticsActions.OnClick)
        screen.runOnIdle { check(returned) }
    }

    /** 窄屏长名称和不同长度的编码切换选中态，左右边界与行高都应保持稳定。 */
    @Test
    fun trackSelectionKeepsColumnsAligned() {
        val activity = activity()
        val first = "简体中文 · 双语字幕 · 测试长名称"
        val second = "English"
        screen.runOnUiThread {
            activity.setContent {
                var selected by remember { mutableStateOf(true) }
                Column(Modifier.width(264.dp)) {
                    TrackRow(first, "ASS", selected) { selected = true }
                    TrackRow(second, "WEBVTT", !selected) { selected = false }
                }
            }
        }
        val bounds = { label: String -> screen.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
        screen.onNodeWithText(first).assertIsSelected()
        val initial = bounds("ASS").right
        assertEquals(initial, bounds("WEBVTT").right, 1f)
        screen.onNodeWithText(second).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithText(second).assertIsSelected()
        assertEquals(bounds(first).left, bounds(second).left, 1f)
        assertEquals(initial, bounds("ASS").right, 1f)
        assertEquals(initial, bounds("WEBVTT").right, 1f)
        val upper = screen.onNodeWithText(first).fetchSemanticsNode().boundsInRoot
        val lower = screen.onNodeWithText(second).fetchSemanticsNode().boundsInRoot
        assertEquals(upper.height, lower.height, 1f)
    }

    /** 检查入口、队列切换、空状态和两条返回路径，不启动传输或删除副本。 */
    @Test
    fun downloadsOpenFromProfileAndStorage() {
        val activity = activity()
        val app = activity.application as WaveFlowApp
        val profile = app.getString(R.string.profile)
        val storage = app.getString(R.string.storage_title)
        val manager = app.getString(R.string.manage_copies)
        val queue = app.getString(R.string.active_tasks)
        val back = app.getString(R.string.back)
        screen.waitUntil(10_000) { !app.source.restoring }
        screen.onNode(hasText(profile) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithText(queue).assertDoesNotExist()
        screen.onNodeWithText(app.getString(R.string.pause_download)).assertDoesNotExist()
        for (fromStorage in listOf(false, true)) {
            if (fromStorage) {
                screen.onNodeWithText(storage).performSemanticsAction(SemanticsActions.OnClick)
            }
            screen.onNodeWithText(manager).performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            screen.onNodeWithText(manager).assertIsDisplayed()
            screen.onNode(hasText(profile) and hasClickAction()).assertDoesNotExist()
            when {
                app.source.downloads.isNotEmpty() && app.videos.any(Video::downloaded) -> {
                    val tasks = screen.onNodeWithText(queue)
                    val copies = screen.onNodeWithText(app.getString(R.string.downloaded))
                    tasks.assertIsDisplayed().assertIsSelected()
                    copies.performSemanticsAction(SemanticsActions.OnClick)
                    copies.assertIsSelected()
                    tasks.performSemanticsAction(SemanticsActions.OnClick)
                    tasks.assertIsSelected()
                }
                app.source.downloads.isNotEmpty() -> screen.onNodeWithText(queue).assertIsDisplayed()
                app.videos.none(Video::downloaded) -> screen.onNodeWithText(app.getString(R.string.no_downloads)).assertIsDisplayed()
                else -> {
                    screen.onNodeWithText(app.getString(R.string.downloaded)).assertIsDisplayed()
                    if (!app.source.running && !app.source.restoring && !app.source.removing && !app.source.fetchingCaptions) {
                        screen.onNodeWithText(app.getString(R.string.check_copies)).performSemanticsAction(SemanticsActions.OnClick)
                        screen.waitUntil(8000) {
                            screen.onAllNodesWithText(app.getString(R.string.checking_copies)).fetchSemanticsNodes().isEmpty()
                        }
                        screen.onNodeWithText(app.getString(R.string.downloaded)).assertIsDisplayed()
                    }
                }
            }
            screen.onNodeWithContentDescription(back).performSemanticsAction(SemanticsActions.OnClick)
            screen.onNodeWithText(storage).assertIsDisplayed()
            if (fromStorage) {
                screen.onNode(hasText(profile) and hasClickAction()).assertDoesNotExist()
                screen.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            }
            screen.onNode(hasText(profile) and hasClickAction()).assertIsDisplayed()
            screen.onNodeWithText(queue).assertDoesNotExist()
        }
    }
}
