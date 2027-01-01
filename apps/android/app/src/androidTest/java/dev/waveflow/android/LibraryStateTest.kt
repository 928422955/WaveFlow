package dev.waveflow.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.airbnb.lottie.LottieCompositionFactory
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LibraryStateTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 从我的进入独立画质页面，逐项验证选择器与下次打开时的默认值。 */
    @Test
    fun playbackQuality() {
        val host = screen.activity
        val settings = (host.application as WaveFlowApp).preferences
        val previous = settings.quality
        try {
            screen.onNodeWithText(host.getString(R.string.profile)).performClick()
            screen.onNodeWithText(host.getString(R.string.playback_quality)).performScrollTo().performClick()
            for (field in QualityField.entries) {
                val index = field.choices.lastIndex
                screen.onNodeWithText(host.getString(field.label)).performScrollTo().performClick()
                screen.onNodeWithTag("preference-${field.label}-$index").performClick()
                assertEquals(field.choices[index], PlaybackPreferences(host).quality[field])
            }
            screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
            screen.onNodeWithText(host.getString(R.string.playback_quality)).assertIsDisplayed()
        } finally {
            screen.runOnUiThread {
                for (field in QualityField.entries) {
                    settings.changeQuality(field, previous[field])
                }
            }
        }
    }

    /** 验证三个快捷操作独立保存，恢复默认不修改自动连播或字幕语言。 */
    @Test
    fun gestureSettings() {
        val host = screen.activity
        val settings = (host.application as WaveFlowApp).preferences
        val previous = settings.gestures
        val autoplay = settings.autoplay
        val language = settings.language
        try {
            screen.runOnUiThread {
                settings.changeGestures(GestureOptions())
            }
            screen.onNodeWithText(host.getString(R.string.profile)).performClick()
            screen.onNodeWithText(host.getString(R.string.playback_gestures)).performScrollTo().performClick()
            screen.onNodeWithText(host.getString(R.string.gesture_double)).assertIsDisplayed()
            screen.onNodeWithTag("autoplay").assertDoesNotExist()
            for ((label, index) in listOf(R.string.rewind_step to 0, R.string.forward_step to 3, R.string.hold_rate to 2)) {
                val row = screen.onNodeWithText(host.getString(label))
                val option = screen.onNodeWithTag("preference-$label-$index")
                row.performClick()
                option.performClick()
                option.assertDoesNotExist()
                row.performClick()
                option.assertIsSelected().performClick()
            }
            assertEquals(GestureOptions(5, 30, 2.5), PlaybackPreferences(host).gestures)
            screen.onNodeWithText(host.getString(R.string.gestures_reset)).performScrollTo().performClick()
            assertEquals(GestureOptions(), PlaybackPreferences(host).gestures)
            assertEquals(autoplay, settings.autoplay)
            assertEquals(language, settings.language)
            assertEquals(GestureOptions(10, 15, 2.0), GestureOptions(-1, 15, Double.NaN).validated())
            screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
            screen.onNodeWithTag("autoplay").performScrollTo().assertIsDisplayed()
        } finally {
            screen.runOnUiThread { settings.changeGestures(previous) }
        }
    }

    /** 长剧集保留原集号，退出搜索后能回到原位置，也能一键定位正在播放的集。 */
    @Test
    fun playbackDirectory() {
        val host = screen.activity
        val rows = (1..64).filterNot { it == 5 }.map { number -> DirectoryItem("Episode $number", number) }
        var chosen = -1
        screen.runOnUiThread {
            host.setContent {
                Column {
                    PlaybackDirectory(rows, 2, false, { modifier -> Text("Season", modifier) }) { chosen = it }
                }
            }
        }
        screen.onNodeWithText("Episode 3").assertIsSelected()
        screen.onNodeWithTag("playback-directory").performScrollToIndex(38)
        screen.onNodeWithContentDescription(host.getString(R.string.search)).performClick()
        val input = screen.onNodeWithContentDescription(host.getString(R.string.find_episode))
        input.performTextInput("5")
        screen.onNodeWithText(host.getString(R.string.directory_empty)).assertIsDisplayed()
        screen.onNodeWithContentDescription(host.getString(R.string.clear)).performClick()
        input.performTextInput("60")
        input.performImeAction()
        assertEquals(-1, chosen)
        screen.onNodeWithText("Episode 60").performClick()
        assertEquals(58, chosen)
        screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
        screen.onNodeWithText("Episode 40").assertIsDisplayed()
        screen.onNodeWithContentDescription(host.getString(R.string.locate_playing)).performClick()
        screen.onNodeWithText("Episode 3").assertIsSelected().assertIsDisplayed()
    }

    /** 断网和服务器故障的主操作不同；加载中不能重复提交。 */
    @Test
    fun offlineActions() {
        val host = screen.activity
        val animation = requireNotNull(LottieCompositionFactory.fromRawResSync(host, R.raw.offline_signal).value)
        assertTrue(animation.duration > 0 && animation.layers.isNotEmpty())
        var offline by mutableStateOf(true)
        var opening by mutableStateOf(false)
        var imports = 0
        var retries = 0
        screen.runOnUiThread {
            host.setContent {
                OfflineLibrary(offline, opening, { imports++ }, { retries++ })
            }
        }
        screen.onNodeWithText(host.getString(R.string.network_settings)).assertIsDisplayed()
        screen.onNodeWithTag("library-primary").performClick()
        assertEquals(1, imports)
        screen.runOnIdle { opening = true }
        screen.onNodeWithTag("library-primary").assertIsNotEnabled()
        screen.runOnIdle { opening = false; offline = false }
        screen.onNodeWithText(host.getString(R.string.home_unavailable)).assertIsDisplayed()
        screen.onNodeWithTag("library-primary").performClick()
        assertEquals(1, retries)
        screen.onNodeWithText(host.getString(R.string.open_local)).performClick()
        assertEquals(2, imports)
    }

    /** 滚动后标题上移缩小，回顶恢复原位，工具按钮不跟着缩小。 */
    @Test
    fun headerFollowsScroll() {
        val host = screen.activity
        lateinit var active: ShelfScroll
        screen.runOnUiThread {
            host.setContent {
                val scope = rememberCoroutineScope()
                ShelfFrame(R.string.brand_name, actions = {
                    RoundIcon(R.drawable.ic_up, R.string.shelf_up) { scope.launch { active.toTop() } }
                }, filters = { Text("Filter", Modifier.testTag("shelf-filter")) }) { scroll ->
                    active = scroll
                    val state = rememberLazyListState()
                    scroll.Track(state)
                    LazyColumn(Modifier.fillMaxSize().testTag("rows"), state = state, contentPadding = PaddingValues(top = scroll.inset)) {
                        items(70) { index -> Text(index.toString(), Modifier.height(72.dp)) }
                    }
                }
            }
        }
        val heading = screen.onNodeWithTag("shelf-title")
        val rows = screen.onNodeWithTag("rows")
        val action = screen.onNodeWithContentDescription(host.getString(R.string.shelf_up))
        val button = action.fetchSemanticsNode().boundsInRoot
        val initial = heading.fetchSemanticsNode().boundsInRoot
        heading.performTouchInput { swipeUp(durationMillis = 120) }
        screen.runOnIdle { assertTrue("Title drag did not reach list", active.fraction > 0f) }
        rows.performScrollToIndex(12)
        screen.runOnIdle { assertEquals(1f, active.fraction) }
        val compact = heading.fetchSemanticsNode().boundsInRoot
        val density = host.resources.displayMetrics.density
        assertTrue(initial.center.y - compact.center.y >= 39 * density && compact.height < initial.height)
        screen.onNodeWithTag("shelf-filter").assertIsNotDisplayed()
        assertEquals(button.size, action.fetchSemanticsNode().boundsInRoot.size)
        action.performClick()
        assertEquals(initial, heading.fetchSemanticsNode().boundsInRoot)
        screen.onNodeWithTag("shelf-filter").assertIsDisplayed()
    }

    /** 仅供已断网的专用模拟器执行，不改设备网络或真实片库。等待外部恢复网络。 */
    @Test
    fun emptyLibraryReconnects() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlineScene") == "true")
        val host = screen.activity
        val app = host.application as WaveFlowApp
        screen.waitUntil(8000) { app.offline && !app.source.restoring }
        var imports = 0
        screen.runOnUiThread {
            host.setContent {
                MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Ink, onSurface = Color.White)) {
                    Box(Modifier.fillMaxSize().background(Ink)) {
                        LibraryScreen(emptyList(), false, false, app.source, true, { _, _ -> }, { _, _ -> }, {}, {}) { imports++ }
                    }
                }
            }
        }
        screen.onNodeWithTag("offline-library").assertIsDisplayed()
        screen.onNodeWithText(host.getString(R.string.library)).performClick()
        screen.onNodeWithTag("library-primary").performClick()
        assertEquals(1, imports)
        screen.waitUntil(45000) { !app.offline }
        screen.onNodeWithTag("offline-library").assertDoesNotExist()
    }
}
