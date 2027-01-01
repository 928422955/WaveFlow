package dev.waveflow.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class QualitySheetLayoutTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 窄屏和大字号都改为横向滚动页签，卡片内容和边界保持稳定。 */
    @Test
    fun qualityTabsFitNarrowAndLargeFontCards() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = screen.activity
        val clip = File.createTempFile("quality-sheet-", ".mp4", host.cacheDir)
        val fixture = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
            clip.outputStream().use { output -> input.copyTo(output) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(host, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            var cardWidth by mutableFloatStateOf(344f)
            var fontScale by mutableFloatStateOf(1f)
            screen.runOnUiThread {
                host.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                        Box(Modifier.size(cardWidth.dp, 248.dp)) {
                            QuickQuality(player, null, modifier = Modifier.fillMaxSize())
                        }
                    }
                }
            }
            val last = "quality-tab-DOLBY"
            for ((width, scale, scrollable) in listOf(
                Triple(344f, 1.0f, false),
                Triple(200f, 1.0f, true),
                Triple(344f, 1.5f, true),
            )) {
                screen.runOnIdle {
                    cardWidth = width
                    fontScale = scale
                }
                screen.waitForIdle()
                screen.waitUntil(4000) {
                    screen.onAllNodesWithTag("quality-menu").fetchSemanticsNodes().isNotEmpty()
                }
                val card = screen.onNodeWithTag("quality-menu").fetchSemanticsNode().boundsInRoot
                val row = if (scrollable) {
                    screen.onNodeWithTag("player-tabs-scroll").fetchSemanticsNode().boundsInRoot
                } else {
                    screen.onNodeWithTag("quality-tab-FRAME").fetchSemanticsNode().boundsInRoot
                }
                val tolerance = 1.5f
                assertTrue("Tabs outside card: $row vs $card", row.left >= card.left - tolerance &&
                    row.right <= card.right + tolerance && row.top >= card.top - tolerance &&
                    row.bottom <= card.bottom + tolerance)
                if (scrollable) {
                    screen.onNodeWithTag("player-tabs-scroll").performScrollToNode(hasTestTag(last))
                }
                screen.onNodeWithTag(last).performClick()
                screen.onNodeWithTag(last).assertIsSelected()
            }
        } finally {
            screen.runOnUiThread { player.close() }
            clip.delete()
        }
    }
}
