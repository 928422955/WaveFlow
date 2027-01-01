package dev.waveflow.android

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.mpv.MPVLib
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** 按帧检查右侧面板不向下滑落，分别验证遮罩、右滑和返回关闭，不遗留触控区域。 */
internal fun PlayerLayoutTest.verifyDrawerExit(host: MainActivity) {
    val drawer = screen.onNodeWithTag("player-drawer")
    val scrim = screen.onNodeWithTag("sheet-scrim")
    val button = screen.onNodeWithContentDescription(host.getString(R.string.play_tools))
    repeat(3) { method ->
        button.performClick()
        screen.waitForIdle()
        screen.onNodeWithTag("gesture-sheet").assertDoesNotExist()
        val start = drawer.fetchSemanticsNode().boundsInRoot
        assertTrue(start.left > host.window.decorView.width / 2f)
        assertEquals(host.window.decorView.width.toFloat(), start.right, 1f)
        screen.mainClock.autoAdvance = false
        try {
            when (method) {
                0 -> scrim.performTouchInput { click(Offset(center.x / 2f, center.y)) }
                1 -> drawer.performTouchInput { swipeRight() }
                else -> screen.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
            }
            var previous = start.left
            var moved = false
            repeat(14) {
                screen.mainClock.advanceTimeByFrame()
                if (drawer.isDisplayed()) {
                    val frame = drawer.fetchSemanticsNode().boundsInRoot
                    assertEquals(start.top, frame.top, 1f)
                    assertEquals(start.bottom, frame.bottom, 1f)
                    assertTrue("Drawer moved backwards", frame.left >= previous - 1f)
                    moved = moved || frame.left > start.left + 1f
                    previous = frame.left
                }
            }
            if (method != 1) {
                assertTrue("Drawer did not slide out", moved)
            }
            drawer.assertDoesNotExist()
            scrim.assertDoesNotExist()
        } finally {
            screen.mainClock.autoAdvance = true
        }
        screen.waitUntil(4000) { button.isDisplayed() }
    }
}

/** 字幕面板向下关闭；画幅菜单贴着入口，不能复用抽屉或底部面板。 */
internal fun PlayerLayoutTest.verifyPlayerMenus(host: MainActivity) {
    val drawer = screen.onNodeWithTag("player-drawer")
    val sheet = screen.onNodeWithTag("gesture-sheet")
    val tracks = screen.onNodeWithContentDescription(host.getString(R.string.tracks))
    repeat(2) { method ->
        tracks.performClick()
        screen.waitForIdle()
        drawer.assertDoesNotExist()
        assertTrue(sheet.isDisplayed())
        val bounds = sheet.fetchSemanticsNode().boundsInRoot
        assertEquals(host.window.decorView.width / 2f, bounds.center.x, 1f)
        assertTrue("Sheet touches top edge: $bounds", bounds.top > 24f)
        if (method == 0) {
            sheet.performTouchInput { swipeDown() }
        } else {
            screen.onNodeWithTag("sheet-scrim").performTouchInput { click(Offset(12f, center.y)) }
        }
        screen.waitUntil(4000) { !sheet.isDisplayed() && tracks.isDisplayed() }
        screen.onNodeWithTag("sheet-scrim").assertDoesNotExist()
    }
    val frame = screen.onNodeWithContentDescription(host.getString(R.string.framing))
    frame.performTouchInput { click() }
    screen.waitForIdle()
    drawer.assertDoesNotExist()
    sheet.assertDoesNotExist()
    val card = screen.onNodeWithTag("quality-menu")
    val menu = card.fetchSemanticsNode().boundsInRoot
    val window = host.window.decorView
    assertTrue("Unexpected frame menu $menu", menu.top >= 0f && menu.bottom < window.height &&
        menu.left >= 0f && menu.right <= window.width)
    screen.onNodeWithTag("quality-tab-FRAME").assertIsSelected()
    screen.onNodeWithTag("frame-fit").assertExists()
    screen.onNodeWithTag("quality-dismiss").performTouchInput { click(Offset(12f, 12f)) }
    screen.waitUntil(3000) { !card.isDisplayed() }
    screen.onNodeWithTag("quality-dismiss").assertDoesNotExist()
    screen.onNodeWithTag("quality-button").performTouchInput { click() }
    screen.waitUntil(3000) { card.isDisplayed() }
    screen.onNodeWithTag("quality-tab-RENDER").assertIsSelected()
    screen.onNodeWithTag("quality-dismiss").performTouchInput { click(Offset(12f, 12f)) }
    screen.waitUntil(3000) { !card.isDisplayed() }
}

/** 仅显式采样时运行，分开统计同步点击处理和整轮开合的窗口帧，不计测试框架找节点耗时。 */
internal fun PlayerLayoutTest.measureCaptions(activity: MainActivity) {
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

/** 关闭面板期间切到末轨或首轨，再打开时当前轨道应直接可见。 */
internal fun PlayerLayoutTest.verifyTrackPosition(activity: MainActivity, player: LocalPlayer) {
    val button = screen.onNodeWithContentDescription(activity.getString(R.string.tracks))
    val scrim = screen.onNodeWithTag("sheet-scrim")
    val selected = screen.onNode(isSelected() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    for (index in listOf(player.subtitles.lastIndex, 0)) {
        screen.runOnIdle {
            player.selectTrack(false, player.subtitles[index].id)
            assertTrue(player.subtitles[index].selected)
        }
        button.performSemanticsAction(SemanticsActions.OnClick)
        screen.waitUntil(5000) { selected.isDisplayed() }
        scrim.performSemanticsAction(SemanticsActions.OnClick)
        screen.waitUntil(5000) { button.isDisplayed() && !scrim.isDisplayed() }
    }
}

/** 在独立的 16:9 样片上核对触控区、实际输出和原片记忆，不播放片库文件。 */
internal fun PlayerLayoutTest.verifyFraming(activity: MainActivity, player: LocalPlayer, direction: String) {
    val density = activity.resources.displayMetrics.density
    val picker = screen.onNodeWithContentDescription(activity.getString(R.string.framing))
    val rotation = screen.onNodeWithContentDescription(direction).fetchSemanticsNode().boundsInRoot
    val aspect = picker.fetchSemanticsNode().boundsInRoot
    val captions = screen.onNodeWithContentDescription(activity.getString(R.string.tracks)).fetchSemanticsNode().boundsInRoot
    assertEquals(rotation.center.y, aspect.center.y, 1f)
    assertEquals(captions.center.y, aspect.center.y, 1f)
    assertTrue(captions.right <= aspect.left && aspect.right <= rotation.left)
    assertTrue(activity.window.decorView.width - rotation.right >= 12 * density - 1)
    for (bounds in listOf(rotation, aspect, captions)) {
        assertTrue(bounds.width >= 48 * density - 1 && bounds.height >= 48 * density - 1)
    }
    val history = activity.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
    val position = player.seconds
    for (choice in listOf(VideoFrame.CLASSIC, VideoFrame.CINEMA, VideoFrame.WIDE, VideoFrame.FILL, VideoFrame.SMART, VideoFrame.ORIGINAL)) {
        picker.performTouchInput { click() }
        screen.waitUntil(3000) { screen.onNodeWithTag("quality-menu").isDisplayed() }
        screen.waitForIdle()
        screen.onNodeWithTag("quality-tab-FRAME").assertIsSelected()
        screen.onNodeWithTag("gesture-sheet").assertDoesNotExist()
        screen.onNodeWithTag("player-drawer").assertDoesNotExist()
        for (option in VideoFrame.entries) {
            assertTrue(screen.onNodeWithTag("frame-${option.key}").isDisplayed())
        }
        screen.onNodeWithTag("frame-${choice.key}").performTouchInput { click() }
        screen.waitForIdle()
        screen.onNodeWithTag("frame-${choice.key}").assertIsSelected()
        assertTrue(screen.onNodeWithTag("quality-menu").isDisplayed())
        val expected = choice.ratio ?: (16.0 / 9)
        screen.waitUntil(4000) {
            val actual = engine.getPropertyDouble("video-out-params/aspect") ?: 0.0
            abs(actual - expected) < 0.01
        }
        assertEquals(0.0, engine.getPropertyDouble("panscan") ?: -1.0, 0.001)
        val window = activity.window.decorView as ViewGroup
        screen.waitUntil(4000) {
            screen.runOnUiThread {
                val view = window.descendants.filterIsInstance<SurfaceView>().single()
                val buffer = view.holder.surfaceFrame
                val picture = contentRect(buffer.width(), buffer.height(), expected.toFloat())
                val width = picture.width().toFloat() * view.width / buffer.width()
                val height = picture.height().toFloat() * view.height / buffer.height()
                val scaleX = width / window.width
                val scaleY = height / window.height
                val fit = if (choice == VideoFrame.FILL) { minOf(scaleX, scaleY) } else { maxOf(scaleX, scaleY) }
                abs(fit - 1f) < 0.005f && abs(width / height - expected) < 0.01
            }
        }
        assertEquals(choice.key, history.getString("framing:${player.uri}", null))
        assertEquals(16f / 9, history.getFloat("aspect:${player.uri}", 0f), 0.01f)
        assertTrue(player.paused && player.seconds == position)
        screen.onNodeWithTag("quality-dismiss").performTouchInput { click(Offset(12f, 12f)) }
        screen.waitUntil(3000) { !screen.onNodeWithTag("quality-menu").isDisplayed() }
        screen.waitUntil(3000) { picker.isDisplayed() }
    }
    screen.onNodeWithContentDescription(activity.getString(R.string.tracks)).performTouchInput { click() }
    screen.waitUntil(4000) { screen.onNodeWithTag("subtitle-toggle").isDisplayed() }
    assertTrue(screen.onNodeWithTag("gesture-sheet").isDisplayed())
    screen.onNodeWithTag("sheet-scrim").performTouchInput { click(Offset(center.x, 12f)) }
    screen.waitUntil(4000) { picker.isDisplayed() }
    screen.waitForIdle()
    screen.onNodeWithContentDescription(activity.getString(R.string.play_tools)).performTouchInput { click() }
    screen.waitUntil(4000) { screen.onNodeWithTag("playback-directory").isDisplayed() }
    screen.waitForIdle()
    val bounds = screen.onNodeWithTag("playback-tools").fetchSemanticsNode().boundsInRoot
    val window = activity.window.decorView
    if (window.width > window.height) {
        assertTrue("Panel covers video center: $bounds", bounds.left > window.width / 2f)
        assertTrue("Panel missing safe margins: $bounds", bounds.right < window.width && bounds.bottom < window.height)
    }
    screen.onNodeWithText("Sample 5").assertExists()
    val tools = screen.onNodeWithTag("tools-${R.string.play_tools}")
    val anchor = tools.fetchSemanticsNode().boundsInRoot.center.x
    tools.performClick()
    screen.waitUntil(4000) { screen.onNodeWithText(activity.getString(R.string.sleep_timer)).isDisplayed() }
    screen.waitForIdle()
    val timer = screen.onNodeWithTag("playback-tools").fetchSemanticsNode().boundsInRoot
    assertEquals(bounds.top, timer.top, 1f)
    assertEquals(bounds.height, timer.height, 1f)
    assertEquals(anchor, tools.fetchSemanticsNode().boundsInRoot.center.x, 1f)
    screen.onNodeWithText(activity.getString(R.string.sleep_timer)).performScrollTo().performClick()
    screen.waitForIdle()
    for (minutes in listOf(15, 30, 45, 60)) {
        val label = screen.onNodeWithText(activity.getString(R.string.timer_minutes, minutes))
        val item = label.fetchSemanticsNode().boundsInRoot
        assertTrue("Clipped timer: $item $timer", item.left >= timer.left && item.right <= timer.right &&
            item.height >= 48 * density - 1 && item.bottom <= timer.bottom)
    }
    screen.onNodeWithTag("tools-${R.string.media_info}").performClick()
    screen.waitUntil(4000) { screen.onNodeWithTag("media-section-${R.string.file_info}").isDisplayed() }
    screen.onNodeWithText(activity.getString(R.string.resolution)).assertExists()
    screen.waitForIdle()
    val media = screen.onNodeWithTag("playback-tools").fetchSemanticsNode().boundsInRoot
    assertEquals(bounds.top, media.top, 1f)
    assertEquals(bounds.height, media.height, 1f)
    screen.onNodeWithTag("sheet-scrim").performTouchInput { click(Offset(center.x, 12f)) }
    screen.waitUntil(4000) { picker.isDisplayed() }
    screen.waitForIdle()
}

/** 使用设备当地时间核对 24 小时制与屏幕中线，容许读取时刚好跨分钟。 */
internal fun PlayerLayoutTest.verifyClock(host: MainActivity) {
    val format = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    val before = LocalTime.now().format(format)
    val clock = screen.onNodeWithTag("player-clock").fetchSemanticsNode()
    val value = clock.config[SemanticsProperties.Text].single().text
    assertTrue("Unexpected clock: $value", value == before || value == LocalTime.now().format(format))
    assertEquals(host.window.decorView.width / 2f, clock.boundsInRoot.center.x, 1f)
    val title = screen.onNodeWithText("Fixture").fetchSemanticsNode().boundsInRoot
    assertTrue(title.right <= clock.boundsInRoot.left)
}
