package dev.waveflow.android

import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class PosterMotionTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    @Test
    fun selectedPosterPairsOnEntryAndReturn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val selection = PosterSelection()
        val detail = mutableStateOf(false)
        lateinit var layout: SharedTransitionScope
        screen.runOnUiThread {
            screen.activity.setContent {
                SharedTransitionLayout {
                    layout = this
                    AnimatedContent(detail.value, label = "detail") { opened ->
                        val motion = PosterMotion(layout, this, selection) {}
                        CompositionLocalProvider(LocalPosterMotion provides motion) {
                            if (opened) {
                                Box(Modifier.fillMaxSize().posterBounds())
                            } else {
                                Row {
                                    Box(Modifier.size(80.dp, 120.dp).posterBounds("first"))
                                    Box(Modifier.size(80.dp, 120.dp).posterBounds("second"))
                                }
                            }
                        }
                    }
                }
            }
        }
        screen.waitForIdle()
        for (opening in listOf(true, false)) {
            screen.mainClock.autoAdvance = false
            try {
                screen.runOnUiThread {
                    selection.origin = "second"
                    detail.value = opening
                }
                screen.mainClock.advanceTimeBy(96)
                screen.waitForIdle()
                assertTrue("Shared poster missing: opening=$opening", screen.runOnUiThread { layout.isTransitionActive })
            } finally {
                screen.mainClock.autoAdvance = true
            }
            screen.waitForIdle()
        }
    }
}
