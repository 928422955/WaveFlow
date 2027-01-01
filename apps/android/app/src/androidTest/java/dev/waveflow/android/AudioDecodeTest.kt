package dev.waveflow.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.SurfaceView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.mpv.MPVLib
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class AudioDecodeTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    /** 逐轨确认 libmpv 解码、音频输出和播放时钟，不以音轨名称推断全景声。 */
    @Test
    fun switchSurroundTracks() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("surround") == "true")
        val activity = screen.activity
        val clip = File.createTempFile("surround", ".mkv", activity.cacheDir)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val input = automation.executeShellCommand("cat /sdcard/Download/wf-codec-isolated-37.mkv")
        ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
            clip.outputStream().use { output -> stream.copyTo(output) }
        }
        val player = screen.runOnUiThread {
            LocalPlayer(activity, Uri.fromFile(clip), ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_ONLY), emptyList())
        }
        try {
            screen.runOnUiThread {
                activity.setContent {
                    AndroidView(factory = { SurfaceView(it).apply { holder.addCallback(player) } },
                        modifier = Modifier.fillMaxSize())
                }
            }
            screen.waitUntil(12_000) { player.ready }
            assertEquals(listOf("AC3", "EAC3", "TRUEHD"), player.audio.map { it.codec })
            val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
            screen.runOnIdle {
                assertTrue(player.allowsChoice(QualityChoice.NIGHT))
                assertTrue(player.adjustQuality(QualityField.SOUND, QualityChoice.NIGHT))
                assertEquals(1.0, engine.getPropertyDouble("options/ad-lavc-ac3drc"))
                assertTrue(player.adjustQuality(QualityField.SOUND, QualityChoice.ORIGINAL))
                assertEquals(0.0, engine.getPropertyDouble("options/ad-lavc-ac3drc"))
            }
            val expected = listOf("Dolby Digital", "Dolby Digital Plus", "Dolby TrueHD")
            for ((index, track) in player.audio.withIndex()) {
                val start = screen.runOnIdle {
                    player.selectTrack(true, track.id)
                    player.seconds
                }
                screen.waitUntil(5_000) { player.seconds > start && player.audio.singleOrNull { it.selected }?.id == track.id }
                val info = screen.runOnIdle { player.mediaInfo(activity).toMap() }
                assertEquals(index != 2, screen.runOnIdle { player.allowsChoice(QualityChoice.NIGHT) })
                assertEquals(info.toString(), expected[index], info[R.string.audio_codec])
                assertTrue(info.toString(), info[R.string.audio_output]?.endsWith(" · PCM") == true)
            }
        } finally {
            screen.runOnUiThread { player.close() }
            clip.delete()
        }
    }
}
