package dev.waveflow.android

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class JourneyEnvironmentTest {
    @Test
    fun isolatedBeforeLaunch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WaveFlowApp
        assertTrue(
            "Use a dedicated emulator without saved servers. Existing accounts must be preserved.",
            runBlocking { SavedServers(app).list().isEmpty() },
        )
        assertFalse("The isolated emulator must have progress sync disabled.", app.preferences.sync)
        assertFalse("The isolated emulator must have online subtitle search disabled.", app.preferences.online)
    }
}
