package dev.waveflow.android

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.util.UUID
import kotlin.math.abs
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

    /** 在本地视频上核对双击不跳转、音量亮度同排与按钮定位，再检查长按取消和中途暂停时的速度恢复。 */
    @Test
    fun gestureShortcuts() {
        assumeTrue(args.getString("isolated") == "true" && !external)
        val host = activity()
        val preferences = (host.application as WaveFlowApp).preferences
        val previous = preferences.gestures
        val clip = File.createTempFile("gestures-", ".mp4", host.cacheDir)
        val fixture = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
            clip.outputStream().use { input.copyTo(it) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                preferences.changeGestures(GestureOptions(5, 15, 2.5))
                host.setContent { Playback(player, host.window, "Fixture", {}, null, null, {}, false) }
            }
            screen.waitUntil(12000) { player.ready && player.duration > 50 }
            screen.runOnIdle {
                player.pause()
                player.seek(8)
            }
            screen.waitUntil(5000) { player.seconds == 8 }
            val surface = screen.onNodeWithContentDescription(host.getString(R.string.toggle_controls))
            for (position in listOf(0.85f, 0.15f, 0.5f)) {
                surface.performTouchInput { doubleClick(Offset(width * position, height * 0.32f)) }
                screen.waitUntil(3000) { !player.paused }
                surface.performTouchInput { doubleClick(Offset(width * position, height * 0.32f)) }
                screen.waitUntil(3000) { player.paused }
                assertTrue(player.seconds in 8..12)
            }
            for (position in listOf(0.18f, 0.82f)) {
                surface.performTouchInput {
                    down(Offset(width * position, height * 0.38f))
                    moveTo(Offset(width * position, height * 0.62f), 250)
                    moveTo(Offset(width * position, height * 0.68f), 80)
                }
                try {
                    screen.waitUntil(3000) { screen.onNodeWithTag("level-meter").isDisplayed() }
                    val bar = screen.onNodeWithTag("level-meter").fetchSemanticsNode().boundsInRoot
                    val value = screen.onNodeWithTag("level-value").fetchSemanticsNode().boundsInRoot
                    assertTrue(bar.width > 0 && bar.right <= value.left && abs(bar.center.y - value.center.y) <= 2f)
                } finally {
                    surface.performTouchInput { up() }
                }
            }
            screen.runOnIdle { player.seek(18) }
            screen.waitUntil(5000) { player.seconds == 18 }
            screen.runOnIdle {
                val previous = player.seekMs
                val controls = PlayerControls()
                controls.previewAt(player, 34)
                controls.previewAt(player, 18)
                controls.finish(player, true)
                assertTrue(previous != null && previous == player.seekMs && player.displaySeconds == 18)
            }
            screen.onNodeWithContentDescription(host.getString(R.string.forward, 15)).performTouchInput { doubleClick() }
            screen.onNodeWithText("+00:30").assertExists()
            screen.waitUntil(5000) { player.seconds == 48 }
            screen.onNodeWithContentDescription(host.getString(R.string.rewind, 5)).performClick()
            screen.waitUntil(5000) { player.seconds == 43 }
            screen.runOnIdle {
                assertTrue(player.paused)
                player.setRate(1.25)
                player.toggle()
            }
            for (action in listOf("release", "cancel", "pause")) {
                surface.performTouchInput { down(Offset(width * 0.5f, height * 0.32f)) }
                try {
                    screen.waitUntil(3000) { player.speed == 2.5 }
                    if (action == "pause") {
                        screen.runOnIdle { player.pause() }
                        screen.waitUntil(2000) { player.speed == 1.25 }
                    }
                } finally {
                    surface.performTouchInput {
                        if (action == "release") { up() } else { cancel() }
                    }
                }
                screen.waitUntil(2000) { player.speed == 1.25 }
            }
            screen.runOnIdle {
                assertTrue(player.paused)
                preferences.changeGestures(GestureOptions(5, 15, 1.5))
                player.setRate(2.0)
                player.seek(12)
            }
            screen.waitUntil(5000) { player.seconds == 12 }
            screen.runOnIdle { player.toggle() }
            surface.performTouchInput { down(Offset(width * 0.5f, height * 0.32f)) }
            try {
                screen.mainClock.advanceTimeBy(900)
                screen.runOnIdle { assertEquals(2.0, player.speed, 0.001) }
            } finally {
                surface.performTouchInput { up() }
            }
            screen.waitUntil(5000) { host.pipAllowed }
            val actions = screen.runOnIdle {
                player.setRate(1.0)
                val withNext = host.playbackActions(player, true)
                assertEquals(3, withNext.size)
                assertEquals(host.getString(R.string.next_episode), withNext.last().title)
                val buttons = host.playbackActions(player, false)
                assertEquals(host.getString(R.string.rewind, 5), buttons.first().title)
                assertEquals(host.getString(R.string.forward, 15), buttons.last().title)
                val params = android.app.PictureInPictureParams.Builder().setActions(buttons).build()
                assertTrue(host.enterPictureInPictureMode(params))
                buttons
            }
            screen.waitUntil(5000) { host.miniature }
            screen.waitForIdle()
            assertEquals(host.getString(R.string.pause), actions[1].title)
            actions[1].actionIntent.send()
            screen.waitUntil(3000) { player.paused }
            val start = screen.runOnIdle { player.seconds }
            actions[1].actionIntent.send()
            actions.last().actionIntent.send()
            screen.waitUntil(5000) { player.seconds == start + 15 }
            assertTrue(player.paused)
            actions.first().actionIntent.send()
            screen.waitUntil(5000) { player.seconds == start + 10 }
            val transport = screen.runOnIdle { requireNotNull(host.mediaController).transportControls }
            transport.rewind()
            screen.waitUntil(5000) { player.seconds == start + 5 }
            assertTrue(player.paused)
            val play = screen.runOnIdle { host.playbackActions(player, false)[1] }
            assertEquals(host.getString(R.string.play), play.title)
            play.actionIntent.send()
            screen.waitUntil(3000) { !player.paused }
        } finally {
            screen.runOnUiThread {
                preferences.changeGestures(previous)
                player.close()
                host.finish()
            }
            clip.delete()
        }
    }

    /** 以双字幕样片回读默认字号和关闭状态，再验证仍可手动选轨。 */
    @Test
    fun captionDefaults() {
        assumeTrue(args.getString("isolated") == "true" && !external)
        val host = activity()
        val preferences = (host.application as WaveFlowApp).preferences
        val originalLanguage = preferences.language
        val originalSize = preferences.captionSize
        val clip = File.createTempFile("caption-defaults-", ".mkv", host.cacheDir)
        var active: LocalPlayer? = null
        try {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val fixture = automation.executeShellCommand("cat /sdcard/Download/WaveFlow-Letterbox.mkv")
            ParcelFileDescriptor.AutoCloseInputStream(fixture).use { stream ->
                clip.outputStream().use { stream.copyTo(it) }
            }
            val player = screen.runOnUiThread {
                preferences.resizeCaptions(CaptionSize.LARGE)
                preferences.prefer(CaptionLanguage.OFF)
                val file = ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY)
                LocalPlayer(host, Uri.fromFile(clip), file, emptyList())
            }
            active = player
            screen.runOnUiThread {
                host.setContent { Playback(player, host.window, "Fixture", {}, null, null, {}, false) }
            }
            screen.waitUntil(15_000) { player.ready && player.subtitles.size == 2 }
            screen.runOnIdle {
                player.pause()
                val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
                assertEquals(1.2, requireNotNull(engine.getPropertyDouble("sub-scale")), 0.001)
                assertTrue(!player.subtitlesEnabled && !player.canMatchCaption)
                player.selectTrack(false, player.subtitles.first().id)
                assertTrue(player.subtitlesEnabled)
            }
        } finally {
            screen.runOnUiThread {
                active?.close()
                preferences.resizeCaptions(originalSize)
                preferences.prefer(originalLanguage)
                host.finish()
            }
            clip.delete()
        }
    }

    /** 在隔离模拟器读取同一条带黑边、章节和双字幕的真实媒体，核对内核回读以及小窗。 */
    @Test
    fun playbackTools() {
        assumeTrue(args.getString("isolated") == "true" && !external)
        val host = activity()
        val clip = File(host.cacheDir, "features-" + UUID.randomUUID() + ".mkv")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val fixture = automation.executeShellCommand("cat /sdcard/Download/WaveFlow-Letterbox.mkv")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { stream ->
            clip.outputStream().use { stream.copyTo(it) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                val queue = (1..46).map { number -> QueueEntry("Sample $number", number == 1, true, number) {} }
                host.setContent { Playback(player, host.window, "Fixture", {}, null, null, {}, false, queue = queue) }
            }
            screen.waitUntil(12000) { player.ready && player.subtitles.size == 2 && player.duration > 0 }
            screen.runOnIdle { player.pause() }
            screen.runOnIdle {
                player.adjustAudio(2)
                assertEquals(2, player.audioDelay)
                player.adjustAudio(0)
                assertTrue(player.align(1.0))
                player.resetTiming()
                assertEquals(0, player.subtitleOffset)
            }
            screen.onNodeWithText(host.getString(R.string.skip_intro)).performClick()
            screen.waitUntil(5000) { player.seconds in 11..13 }
            val scrubArea = screen.onNodeWithContentDescription(host.getString(R.string.toggle_controls))
            scrubArea.performTouchInput {
                down(Offset(width * 0.73f, height * 0.32f))
                moveTo(Offset(width * 0.6f, height * 0.32f))
                moveTo(Offset(width * 0.43f, height * 0.32f))
            }
            try {
                screen.waitUntil(3000) { screen.onNodeWithText("Opening").isDisplayed() }
            } finally {
                scrubArea.performTouchInput { cancel() }
            }
            screen.runOnIdle {
                assertTrue(player.paused)
                assertTrue(player.displaySeconds in 11..13)
            }
            verifyDrawerExit(host)
            verifyPlayerMenus(host)
            screen.onNodeWithTag("player-stats").assertDoesNotExist()
            screen.onNodeWithContentDescription(host.getString(R.string.play_tools)).performClick()
            screen.onNodeWithTag("tools-${R.string.play_tools}").performClick()
            screen.onNodeWithText(host.getString(R.string.quality_stats)).performScrollTo().performClick()
            val stats = screen.onNodeWithTag("player-stats")
            screen.waitUntil(4000) { stats.isDisplayed() }
            val expanded = stats.fetchSemanticsNode().boundsInRoot
            stats.performClick()
            assertTrue(stats.fetchSemanticsNode().boundsInRoot.height < expanded.height)
            stats.performTouchInput {
                down(center)
                moveTo(center + Offset(82f, 60f))
                moveTo(center + Offset(142f, 80f))
                up()
            }
            assertTrue(stats.fetchSemanticsNode().boundsInRoot.left > expanded.left)
            screen.onNodeWithContentDescription(host.getString(R.string.play_tools)).performClick()
            screen.onNodeWithTag("tools-${R.string.play_tools}").performClick()
            screen.onNodeWithText(host.getString(R.string.quality_stats)).performScrollTo().performClick()
            screen.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
            screen.waitForIdle()
            stats.assertDoesNotExist()
            screen.onNodeWithContentDescription(host.getString(R.string.play_tools)).performClick()
            val tools = screen.onNodeWithTag("playback-tools")
            val initial = tools.fetchSemanticsNode().boundsInRoot
            val directory = screen.onNodeWithTag("playback-directory").fetchSemanticsNode().boundsInRoot
            assertEquals(host.window.decorView.height.toFloat(), directory.bottom, 4 * host.resources.displayMetrics.density)
            for (page in listOf(R.string.chapter_list, R.string.media_info, R.string.play_tools, R.string.play_queue)) {
                screen.onNodeWithTag("tools-$page").performClick()
                screen.waitForIdle()
                val current = tools.fetchSemanticsNode().boundsInRoot
                assertEquals(initial.top, current.top, 1f)
                assertEquals(initial.height, current.height, 1f)
            }
            screen.onNodeWithTag("tools-${R.string.chapter_list}").performClick()
            screen.onNodeWithText("Feature").assertExists()
            screen.onNodeWithTag("tools-${R.string.play_tools}").performClick()
            val defaults = (host.application as WaveFlowApp).preferences.quality
            screen.onNodeWithText(host.getString(R.string.quality_decoder)).performClick()
            screen.onNodeWithTag("quality-SOFTWARE").performClick()
            screen.waitForIdle()
            val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
            assertEquals("no", engine.getPropertyString("options/hwdec"))
            assertEquals(QualityChoice.SOFTWARE, player.quality[QualityField.DECODER])
            screen.onNodeWithText(host.getString(R.string.quality_render)).performClick()
            screen.onNodeWithTag("quality-HIGH").performClick()
            screen.waitForIdle()
            assertEquals("lanczos", engine.getPropertyString("options/scale"))
            screen.onNodeWithText(host.getString(R.string.quality_output)).performClick()
            screen.onNodeWithTag("quality-SOFT").performClick()
            screen.waitForIdle()
            assertEquals("reinhard", engine.getPropertyString("options/tone-mapping"))
            screen.runOnIdle {
                val base = PlaybackQuality().with(QualityField.DOLBY, QualityChoice.BASE).videoFilter(7)
                engine.setPropertyString("options/vf", base)
                assertEquals(base, engine.getPropertyString("options/vf"))
                engine.setPropertyString("options/vf", "")
                assertEquals("", engine.getPropertyString("options/vf"))
            }
            assertEquals(defaults, (host.application as WaveFlowApp).preferences.quality)
            assertTrue(player.paused && player.displaySeconds in 11..13)
            screen.onNodeWithText(host.getString(R.string.quality_dolby)).performClick()
            screen.onNodeWithTag("quality-BASE").assertExists()
            screen.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
            screen.waitForIdle()
            screen.onNodeWithText(host.getString(R.string.sleep_timer)).performScrollTo().performClick()
            screen.onNodeWithText(host.getString(R.string.timer_minutes, 15)).performClick()
            screen.onNodeWithTag("sleep-remaining").assertExists()
            val deadline = screen.runOnIdle {
                assertEquals(15, host.sleep.minutes)
                host.sleep.until
            }
            screen.onNodeWithText(host.getString(R.string.extend_timer)).performClick()
            screen.runOnIdle { assertEquals(deadline + 600_000L, host.sleep.until) }
            screen.onNodeWithText(host.getString(R.string.sleep_off)).performClick()
            screen.onNodeWithTag("sleep-remaining").assertDoesNotExist()
            screen.onNodeWithTag("tools-${R.string.chapter_list}").performClick()
            if (player.chapters.size >= 8) {
                screen.onNodeWithContentDescription(host.getString(R.string.search)).performClick()
                val input = screen.onNodeWithContentDescription(host.getString(R.string.find_chapter))
                input.performTextInput("00:00")
                input.performImeAction()
                screen.onNodeWithText("Feature").assertDoesNotExist()
                screen.onNodeWithText("Opening").performClick()
                screen.waitUntil(5000) { player.seconds in 0..1 }
                screen.runOnIdle { assertTrue(player.paused) }
                screen.onNodeWithText(host.getString(R.string.skip_intro)).performClick()
                screen.waitUntil(5000) { player.seconds in 11..13 }
            } else {
                screen.onNodeWithText("Feature").performClick()
            }
            screen.waitUntil(5000) { screen.onNodeWithContentDescription(host.getString(R.string.tracks)).isDisplayed() }
            screen.onNodeWithContentDescription(host.getString(R.string.tracks)).performClick()
            val sheet = screen.onNodeWithTag("gesture-sheet")
            val mainPanel = sheet.fetchSemanticsNode().boundsInRoot
            val action = screen.onNodeWithTag("subtitle-action").fetchSemanticsNode().boundsInRoot
            val tracks = screen.onNodeWithTag("subtitle-tracks").fetchSemanticsNode().boundsInRoot
            val density = host.resources.displayMetrics.density
            assertTrue("Search occupies more than one row", action.height <= 48 * density + 1)
            assertTrue("Track area too small", tracks.height >= mainPanel.height * 0.55f)
            screen.onNodeWithText(host.getString(R.string.secondary_caption)).performClick()
            assertEquals(mainPanel.height, sheet.fetchSemanticsNode().boundsInRoot.height, 1f)
            screen.onNodeWithText("Chinese", substring = true).performClick()
            screen.runOnIdle {
                assertEquals(player.subtitles.single { it.name.contains("Chinese") }.id, player.secondaryId)
                assertTrue(player.subtitles.single { it.selected }.name.contains("English"))
                player.adjustSecondary(size = 120, position = 76)
                assertEquals(76, player.secondaryPosition)
                assertEquals(120, player.secondarySize)
                assertEquals(100, player.subtitleSize)
                player.toggleSubtitles()
                assertEquals(null, player.secondaryId)
                player.toggleSubtitles()
                assertTrue(player.secondaryId != null)
            }
            screen.onNodeWithTag("sheet-scrim").performTouchInput { click(Offset(12f, center.y)) }
            screen.waitUntil(4000) { !sheet.isDisplayed() }
            screen.onNodeWithContentDescription(host.getString(R.string.framing)).performClick()
            screen.onNodeWithText(host.getString(R.string.smart_frame)).performClick()
            screen.waitUntil(6000) { player.zoom > 1.1f }
            screen.waitForIdle()
            screen.onNodeWithTag("quality-tab-FRAME").assertIsSelected()
            screen.onNodeWithTag("quality-dismiss").performTouchInput { click(Offset(12f, 12f)) }
            screen.waitUntil(3000) { !screen.onNodeWithTag("quality-menu").isDisplayed() }
            val surface = screen.onNodeWithContentDescription(host.getString(R.string.toggle_controls))
            val originalZoom = player.zoom
            surface.performTouchInput { doubleClick(Offset(width * 0.25f, height * 0.4f)) }
            screen.waitUntil(3000) { !player.paused }
            surface.performTouchInput { doubleClick(Offset(width * 0.25f, height * 0.4f)) }
            screen.waitUntil(3000) { player.paused }
            assertTrue(player.zoom == originalZoom && player.smartFrame)
            screen.runOnIdle { player.frame(temporary = true); player.scale(1f) }
            surface.performTouchInput {
                pinch(Offset(width * 0.4f, height * 0.4f), Offset(width * 0.6f, height * 0.4f),
                    Offset(width * 0.3f, height * 0.4f), Offset(width * 0.7f, height * 0.4f))
            }
            screen.waitUntil(3000) { player.zoom > 1.5f }
            val saved = host.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
            assertEquals("auto", saved.getString("framing:${player.uri}", null))
            screen.runOnIdle { player.toggle() }
            screen.waitUntil(5000) { host.pipAllowed }
            screen.runOnUiThread { assertTrue(host.enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build())) }
            screen.waitUntil(5000) { host.miniature }
            assertTrue(!player.paused && player.ready)
        } finally {
            screen.runOnUiThread {
                player.adjustSecondary(90, 76)
                player.close()
                host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                host.finish()
            }
            clip.delete()
        }
    }

    /** 横竖屏均以实际触点打开倍速，检查控件位置、选中态及取消时的手势隔离。 */
    @Test
    fun rateMenu() {
        assumeTrue(args.getString("isolated") == "true" && !external)
        val host = activity()
        val orientation = host.requestedOrientation
        val clip = File.createTempFile("rates-", ".mp4", host.cacheDir)
        val fixture = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
            clip.outputStream().use { input.copyTo(it) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        var returned = false
        try {
            screen.runOnUiThread {
                host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                host.setContent { Playback(player, host.window, "Fixture", { returned = true }, null, null, {}, false) }
            }
            screen.waitUntil(12000) { player.ready && player.duration > 50 }
            screen.runOnIdle {
                player.pause()
                player.seek(8)
            }
            screen.waitUntil(5000) { player.seconds == 8 }
            val speed = screen.onNodeWithContentDescription(host.getString(R.string.player_speed))
            val captions = screen.onNodeWithContentDescription(host.getString(R.string.tracks))
            val menu = screen.onNodeWithTag("rate-menu")
            val choice = hasAnyAncestor(hasTestTag("rate-menu"))
            val density = host.resources.displayMetrics.density
            for (direction in listOf(R.string.player_landscape, R.string.player_portrait)) {
                val rotate = screen.onNodeWithContentDescription(host.getString(direction))
                screen.waitUntil(8000) { rotate.isDisplayed() }
                screen.waitForIdle()
                verifyClock(host)
                val button = speed.fetchSemanticsNode().boundsInRoot
                val cc = captions.fetchSemanticsNode().boundsInRoot
                val footer = screen.onNodeWithTag("player-footer").fetchSemanticsNode().boundsInRoot
                val original = player.speed
                val quick = screen.onNodeWithTag("quality-button")
                val card = screen.onNodeWithTag("quality-menu")
                val qualityBounds = quick.fetchSemanticsNode().boundsInRoot
                assertTrue(qualityBounds.right <= button.left && qualityBounds.width >= 48 * density - 1)
                quick.performTouchInput { click() }
                screen.waitForIdle()
                val initial = card.fetchSemanticsNode().boundsInRoot
                val window = host.window.decorView
                assertTrue(initial.bottom < window.height && initial.top > 0f)
                if (window.height > window.width) {
                    val videoBottom = (window.height + window.width / player.aspect) / 2f
                    assertTrue("Quality covers video: $initial", initial.top >= videoBottom)
                } else {
                    assertTrue("Quality covers center: $initial", initial.left > window.width / 2f)
                }
                assertTrue(!screen.onNodeWithTag("player-footer").isDisplayed() && !speed.isDisplayed())
                screen.onNodeWithTag("player-drawer").assertDoesNotExist()
                screen.onNodeWithTag("quality-tab-SOURCE").assertDoesNotExist()
                screen.onNodeWithTag("quality-SMOOTH").performTouchInput { click() }
                assertEquals(QualityChoice.SMOOTH, player.quality[QualityField.RENDER])
                for (field in listOf(QualityField.DECODER, QualityField.DOLBY, QualityField.OUTPUT)) {
                    screen.onNodeWithTag("quality-tab-${field.name}").performTouchInput { click() }
                    screen.waitForIdle()
                    assertEquals(initial, card.fetchSemanticsNode().boundsInRoot)
                }
                screen.onNodeWithTag("quality-tab-FRAME").performTouchInput { click() }
                screen.waitForIdle()
                assertEquals(initial, card.fetchSemanticsNode().boundsInRoot)
                assertTrue(screen.onNodeWithTag("frame-fit").isDisplayed())
                screen.onNodeWithTag("quality-tab-OUTPUT").performTouchInput { click() }
                screen.waitForIdle()
                assertEquals(initial, card.fetchSemanticsNode().boundsInRoot)
                screen.onNodeWithTag("quality-SOFT").performTouchInput { click() }
                assertEquals(QualityChoice.SOFT, player.quality[QualityField.OUTPUT])
                screen.runOnIdle { host.onBackPressedDispatcher.onBackPressed() }
                card.assertDoesNotExist()
                assertTrue(!returned && player.paused && player.seconds == 8 && player.speed == original)
                assertEquals(button, speed.fetchSemanticsNode().boundsInRoot)
                speed.performTouchInput { click() }
                screen.waitUntil(3000) { menu.isDisplayed() }
                screen.waitForIdle()
                val bounds = menu.fetchSemanticsNode().boundsInRoot
                screen.onNodeWithTag("player-transport").assertDoesNotExist()
                assertEquals(button, speed.fetchSemanticsNode().boundsInRoot)
                assertEquals(cc, captions.fetchSemanticsNode().boundsInRoot)
                assertEquals(button.center.x, bounds.center.x, 2f)
                assertTrue("Menu outside footer bounds: $bounds $footer", bounds.left >= footer.left &&
                    bounds.right <= footer.right && bounds.bottom <= footer.top && bounds.top > 0f)
                screen.onNode(choice and isSelected() and hasText(rateLabel(original))).assertExists()
                for (rate in listOf("0.5×", "0.75×", "1×", "1.25×", "1.5×", "2×")) {
                    val target = screen.onNode(choice and hasText(rate)).fetchSemanticsNode().boundsInRoot
                    assertTrue("Clipped $rate: $target", target.width >= 48 * density - 1 && target.height >= 48 * density - 1)
                }
                screen.onNodeWithTag("rate-dismiss").performTouchInput { click(center) }
                menu.assertDoesNotExist()
                assertTrue(screen.onNodeWithTag("player-transport").isDisplayed())
                assertTrue(player.paused && player.seconds == 8 && player.speed == original)
                speed.performTouchInput { click() }
                menu.assertExists()
                screen.runOnIdle { host.onBackPressedDispatcher.onBackPressed() }
                menu.assertDoesNotExist()
                assertTrue(!returned && player.paused && player.speed == original)
                speed.performTouchInput { click() }
                val chosen = if (original == 1.25) { 0.75 } else { 1.25 }
                screen.onNode(choice and hasText(rateLabel(chosen))).performTouchInput { click() }
                menu.assertDoesNotExist()
                assertTrue(player.paused && player.seconds == 8 && player.speed == chosen)
                assertEquals(cc, captions.fetchSemanticsNode().boundsInRoot)
                if (direction == R.string.player_landscape) {
                    rotate.performTouchInput { click() }
                }
            }
            speed.performTouchInput { click() }
            screen.runOnIdle { player.toggle() }
            screen.mainClock.advanceTimeBy(4200)
            assertTrue(menu.isDisplayed() && speed.isDisplayed() && !player.paused)
            screen.onNode(choice and hasText("1×")).performTouchInput { click() }
            menu.assertDoesNotExist()
            assertTrue(!player.paused && player.speed == 1.0)
            screen.onNodeWithTag("quality-button").performTouchInput { click() }
            val before = screen.runOnIdle { player.seconds }
            screen.onNodeWithTag("quality-HIGH").performTouchInput { click() }
            screen.waitUntil(5000) { player.seconds > before }
            assertTrue(!player.paused && player.quality[QualityField.RENDER] == QualityChoice.HIGH)
            screen.onNodeWithTag("quality-menu").assertExists()
            screen.onNodeWithTag("quality-dismiss").performTouchInput { click(Offset(12f, 12f)) }
            screen.onNodeWithTag("quality-menu").assertDoesNotExist()
            assertTrue(!returned && !player.paused)
        } finally {
            screen.runOnUiThread {
                player.close()
                host.requestedOrientation = orientation
            }
            clip.delete()
        }
    }

    /** 只使用本地样片，核验全幅遮罩、底栏边距、旋转、暂停保持及退出。 */
    @Test
    fun rotateAndReturn() {
        assumeTrue(args.getString("playerLayout") == "true")
        val activity = activity()
        val clip = File(activity.cacheDir, "layout-" + UUID.randomUUID() + ".mp4")
        val sample = args.getString("frameSample") == "true" && !external
        val ratios = args.getString("frameRatios") == "true"
        val fixture = when {
            ratios -> "/data/local/tmp/waveflow-ratio-29.mkv"
            external -> "/data/local/tmp/waveflow-layout-test.mp4"
            sample -> "/sdcard/Download/WaveFlow-ManyTracks.mkv"
            else -> "/sdcard/Download/WaveFlow-fixture.mp4"
        }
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
                val queue = if (ratios) {
                    (1..46).map { number -> QueueEntry("#${number.toString().padStart(2, '0')}  Sample $number",
                        number == 5, false, number) {} }
                } else {
                    emptyList()
                }
                activity.setContent {
                    Playback(player, activity.window, "山海之间", { returned = true }, null, null, {}, false, queue = queue)
                }
            }
            screen.waitUntil(12_000) { player.ready }
            screen.runOnIdle { player.pause() }
            if (sample) {
                assertEquals(32, player.subtitles.size)
                measureCaptions(activity)
                verifyTrackPosition(activity, player)
                return
            }
            val landscape = activity.getString(R.string.player_landscape)
            val portrait = activity.getString(R.string.player_portrait)
            val density = activity.resources.displayMetrics.density
            val directions = if (ratios) { listOf(landscape, portrait) } else { listOf(landscape, portrait, landscape, portrait) }
            val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
            for (label in directions) {
                screen.waitUntil(8_000) {
                    screen.onNodeWithContentDescription(label).isDisplayed() &&
                        screen.onNodeWithTag("player-transport").isDisplayed()
                }
                screen.waitForIdle()
                val shade = screen.onNodeWithTag("player-shade").fetchSemanticsNode().boundsInRoot
                val footer = screen.onNodeWithTag("player-footer").fetchSemanticsNode().boundsInRoot
                val transport = screen.onNodeWithTag("player-transport").fetchSemanticsNode().boundsInRoot
                val window = activity.window.decorView
                val surface = screen.runOnUiThread { (window as ViewGroup).descendants.filterIsInstance<SurfaceView>().single() }
                screen.waitUntil(3_000) {
                    val buffer = screen.runOnUiThread { Rect(surface.holder.surfaceFrame) }
                    buffer.width() == maxOf(window.width, window.height) && buffer.height() == minOf(window.width, window.height) &&
                        engine.getPropertyInt("osd-dimensions/w") == buffer.width() &&
                        engine.getPropertyInt("osd-dimensions/h") == buffer.height()
                }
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
                if (ratios) {
                    verifyFraming(activity, player, label)
                    screen.onNodeWithContentDescription(label).performTouchInput { click() }
                    continue
                }
                screen.onNodeWithContentDescription(activity.getString(R.string.tracks)).performClick()
                screen.waitUntil(5_000) { screen.onNodeWithTag("subtitle-action").isDisplayed() }
                screen.onNodeWithTag("subtitle-toggle").assertDoesNotExist()
                screen.waitForIdle()
                val panel = screen.onNodeWithTag("gesture-sheet")
                val before = panel.fetchSemanticsNode().boundsInRoot
                screen.onNodeWithText(activity.getString(R.string.audio)).performClick()
                screen.waitForIdle()
                val after = panel.fetchSemanticsNode().boundsInRoot
                assertEquals(before.top, after.top, 1f)
                assertEquals(before.height, after.height, 1f)
                screen.onNodeWithText(activity.getString(R.string.subtitles)).performClick()
                screen.onNodeWithTag("subtitle-edit").performClick()
                screen.waitUntil(5_000) { screen.onNodeWithTag("subtitle-query").isDisplayed() }
                screen.waitUntil(5_000) {
                    val field = screen.onNodeWithTag("subtitle-editor").fetchSemanticsNode().boundsInRoot
                    val keyboard = screen.runOnUiThread {
                        ViewCompat.getRootWindowInsets(window)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    }
                    field.top >= 0f && field.height >= 48 * density - 1 && field.bottom <= window.height - keyboard
                }
                screen.waitForIdle()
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
            if (args.getString("movingRotation") == "true" && !ratios) {
                verifyMovingRotation(activity, player, engine, landscape, portrait)
            }
            screen.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
            screen.runOnIdle { assertTrue(returned) }
        } finally {
            screen.runOnUiThread {
                player.close()
                activity.requestedOrientation = orientation
                bars.show(WindowInsetsCompat.Type.systemBars())
                val history = activity.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
                val cleanup = history.edit()
                history.all.keys.filter { it.endsWith(uri.toString()) }.forEach { cleanup.remove(it) }
                cleanup.apply()
            }
            clip.delete()
        }
    }
}
