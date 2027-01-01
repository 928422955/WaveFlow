package dev.waveflow.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackOptionsTest {
    private fun context(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    /** 24p 优先整数倍刷新率，60 Hz 与 120 Hz 可用时避免 3:2 抖动。 */
    @Test
    fun displayModeMatchesFrameRate() {
        val base = listOf(
            DisplayModeRate(60, 1920, 1080, 60.0),
            DisplayModeRate(120, 1920, 1080, 120.0),
            DisplayModeRate(24, 1920, 1080, 24.0),
            DisplayModeRate(50, 1920, 1080, 50.0),
        )
        assertEquals(24, matchDisplayMode(base, 23.976)?.id)
        assertEquals(24, matchDisplayMode(base, 24.0)?.id)
        assertEquals(50, matchDisplayMode(base, 25.0)?.id)
        assertEquals(60, matchDisplayMode(base, 29.97)?.id)
        assertEquals(120, matchDisplayMode(base.take(2), 23.976)?.id)
        assertNull(matchDisplayMode(base, 0.0))
        assertNull(matchDisplayMode(base, Double.NaN))
        assertNull(matchDisplayMode(listOf(DisplayModeRate(30, 1920, 1080, 30.0)), 23.976))
    }

    @Test
    fun dynamicRangeLabels() {
        assertEquals("HDR10", dynamicRangeLabel("pq", null))
        assertEquals("HDR10", dynamicRangeLabel("smpte2084", null))
        assertEquals("HLG", dynamicRangeLabel("arib-std-b67", null))
        assertEquals("SDR", dynamicRangeLabel("bt.1886", null))
        assertEquals("Dolby Vision P8", dynamicRangeLabel("pq", 8))
        assertTrue("hlg".isHdrGamma())
        assertTrue("PQ".isHdrGamma())
        assertFalse("bt.1886".isHdrGamma())
        assertFalse((null as String?).isHdrGamma())
    }

    /** 文字字幕预设写入 libmpv 前能跨实例保留，且不改变 ASS 版式。 */
    @Test
    fun captionPresetsPersist() {
        val app = context()
        val preferences = PlaybackPreferences(app)
        val previous = preferences.captionPreset
        try {
            preferences.styleCaptions(CaptionPreset.WARM)
            assertEquals(CaptionPreset.WARM, PlaybackPreferences(app).captionPreset)
            assertEquals("#FFE2A6", CaptionPreset.WARM.color)
            assertEquals("serif", CaptionPreset.SERIF.font)
            assertTrue(CaptionPreset.CONTRAST.bold)
            assertFalse(CaptionPreset.STANDARD.bold)
        } finally {
            preferences.styleCaptions(previous)
        }
    }

    /** 三字母、地区后缀和未知标签按首选语言匹配，未知标签不强制改选。 */
    @Test
    fun audioLanguageMatchesTags() {
        assertTrue(AudioLanguage.CHINESE.matches("zh-CN"))
        assertTrue(AudioLanguage.CHINESE.matches("chi"))
        assertTrue(AudioLanguage.CHINESE.matches("zho"))
        assertTrue(AudioLanguage.CHINESE.matches("cmn"))
        assertTrue(AudioLanguage.ENGLISH.matches("en-US"))
        assertTrue(AudioLanguage.ENGLISH.matches("eng"))
        assertTrue(AudioLanguage.JAPANESE.matches("ja"))
        assertTrue(AudioLanguage.JAPANESE.matches("jpn"))
        assertTrue(AudioLanguage.KOREAN.matches("ko-KR"))
        assertTrue(AudioLanguage.KOREAN.matches("kor"))
        assertFalse(AudioLanguage.ORIGINAL.matches("zh-CN"))
        assertFalse(AudioLanguage.CHINESE.matches("und"))
        assertFalse(AudioLanguage.CHINESE.matches(""))
        val app = context()
        val preferences = PlaybackPreferences(app)
        val previous = preferences.audioLanguage
        try {
            preferences.preferAudio(AudioLanguage.JAPANESE)
            assertEquals(AudioLanguage.JAPANESE, PlaybackPreferences(app).audioLanguage)
        } finally {
            preferences.preferAudio(previous)
        }
    }

    @Test
    fun refreshMatchPersists() {
        val app = context()
        val preferences = PlaybackPreferences(app)
        val previous = preferences.matchRefreshRate
        try {
            preferences.allowRefreshMatch(!previous)
            assertEquals(!previous, PlaybackPreferences(app).matchRefreshRate)
        } finally {
            preferences.allowRefreshMatch(previous)
        }
    }
}
