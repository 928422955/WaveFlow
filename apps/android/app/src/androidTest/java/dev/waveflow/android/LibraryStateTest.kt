package dev.waveflow.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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
                }) { scroll ->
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
        rows.performScrollToIndex(12)
        val compact = heading.fetchSemanticsNode().boundsInRoot
        assertTrue(compact.top < initial.top && compact.height < initial.height)
        assertEquals(button.size, action.fetchSemanticsNode().boundsInRoot.size)
        action.performClick()
        assertEquals(initial, heading.fetchSemanticsNode().boundsInRoot)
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
