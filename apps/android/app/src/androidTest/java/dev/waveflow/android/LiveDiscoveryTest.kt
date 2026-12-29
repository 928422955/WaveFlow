package dev.waveflow.android

import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LiveDiscoveryTest {
    /** 仅显式指定真机回归时查找局域网媒体服务，不读取账号或向测试报告输出设备地址。 */
    @Test
    fun findMediaServer() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDiscovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val known = InstrumentationRegistry.getArguments().getString("knownHost")?.let { mediaAddress(it, Provider.FN) }
        val signals = ConcurrentHashMap.newKeySet<DiscoverySignal>()
        val result = discoverServers(context, Provider.FN, known) { signals.add(it) }.firstOrNull { server ->
            known == null || mediaAddress(server.address, Provider.FN) == known
        }
        check(result != null) { "No matching media server; signals=$signals" }
        check(mediaAddress(result.address, Provider.FN) != null)
        if (known != null && InstrumentationRegistry.getArguments().getString("useRecent") == "true") {
            val app = context.applicationContext as WaveFlowApp
            app.source.rememberServer(Provider.FN, result.address)
        }
    }
}

class DiscoveryInteractionTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 查找期间可直接切到地址输入框，不选设备、不自动连接、不修改最近地址。 */
    @Test
    fun enterAddressDuringSearch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDiscovery") == "true")
        val app = screen.activity.application as WaveFlowApp
        val recent = app.source.recentAddress(Provider.FN)
        screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
        screen.onNodeWithText(app.getString(Provider.FN.label)).performScrollTo().performClick()
        screen.onNodeWithText(app.getString(R.string.find_server)).performClick()
        screen.onNodeWithText(app.getString(R.string.enter_address)).performClick()
        screen.onAllNodes(hasSetTextAction())[0].assertIsFocused()
        screen.runOnIdle {
            check(app.source.recentAddress(Provider.FN) == recent)
            check(!app.source.loading)
        }
    }
}
