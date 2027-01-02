package dev.waveflow.android

import android.content.Context
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.waveflow_mobile.PlaybackChapter
import uniffi.waveflow_mobile.StreamQuality

class PlaybackBatchTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = "test-watch-${UUID.randomUUID()}"
    private val history = context.getSharedPreferences(key, Context.MODE_PRIVATE)

    @Test
    fun rejectUnplayableTimelines() {
        val invalid = listOf(
            "00:60:00,000 --> 01:01:00,000\nHello",
            "00:00:04,000 --> 00:00:04,000\nHello",
            "00:00:04,000 --> 00:00:03,000\nHello",
            "00:00:01,000 --> 00:00:02,000\n\u200B",
            "[Events]\nDialogue: 0,0:00:08.25,0:00:07.55,Default,,0,0,0,,Hello",
            "[Events]\nDialogue: 0,0:00:08.25,0:00:09.55,Default,,0,0,0,,{\\i1}\\N",
        )
        invalid.forEach { assertNull(captionFormat(it.toByteArray())) }
        assertTrue(brokenSubtitlePrefix("\uFFFD\uFFFD[\u0000S\u0000c\u0000r\u0000i\u0000p\u0000".toByteArray()))
        assertTrue(brokenSubtitlePrefix("<!doctype html><html>".toByteArray()))
        assertFalse(brokenSubtitlePrefix("[Script Info]\nTitle: Example".toByteArray()))
        val saved = File.createTempFile("verified", ".ass", context.cacheDir)
        try {
            val captions = LocalCaptions(context)
            saved.writeText(invalid.last())
            assertTrue(captions.invalid(saved))
            saved.writeText("[Events]\nDialogue: 0,0:00:08.25,0:00:09.55,Default,,0,0,0,,Hello")
            assertFalse(captions.invalid(saved))
            assertTrue(CopyCheck(invalidCaptions = true).needsAttention)
            assertFalse(CopyCheck(tracks = 1).needsAttention)
        } finally {
            saved.delete()
        }
        val mixed = invalid.first() + "\n\n00:01.100 --> 00:02.500 align:center\nOK"
        assertEquals(listOf(CaptionLine(1.1, "OK")), captionLines(mixed))
        assertEquals("srt", captionFormat(normalized("00:01.100 --> 00:02.000\n你好".toByteArray(charset("GB18030")))))
    }

    @Test
    fun releaseAndSecondTrack() {
        assertTrue(versionFit("Dark.WEB-DL", "Dark WEBRip") > 0)
        assertTrue(versionFit("Dark.WEB-DL", "Dark.BluRay") < 0)
        assertEquals(0, versionFit("Dark", "Dark WEBRip"))
        assertEquals(76, secondaryPlacement(100, 76, 120))
        assertEquals(48, secondaryPlacement(60, 60, 90))
        assertEquals(78, secondaryPlacement(100, 98, 180))
        assertEquals(0.5f, EpisodePreview("", 1800, 3600, false, null).progress)
    }

    @Test
    fun outputDoesNotClaimDolbyVision() {
        assertEquals("—", outputTransfer(null))
        assertEquals("—", outputTransfer("unknown"))
        assertEquals("PQ", outputTransfer("pq"))
        assertEquals("HLG", outputTransfer("hlg"))
        val report = playbackReport(null, listOf(R.string.media_filename to "private.mkv",
            R.string.seek_time to "12 ms", R.string.stream_read_rate to "https://example.invalid"))
        assertTrue(report.contains("seek=12 ms"))
        assertFalse(report.contains("private") || report.contains("example"))
    }

    @Test
    fun suggestOnlySustainableRates() {
        val profiles = listOf(StreamQuality("720", 3000000), StreamQuality("1080p", 5500000),
            StreamQuality("2160", 12000000))
        fun suggest(rate: Double?, speed: Double = 1.0, stalls: Int = 0, drops: Int = 0) =
            suggestedStream(profiles, rate, speed, "mediacodec-copy", stalls, drops)
        assertNull(suggest(null))
        assertNull(suggest(10000.0))
        assertEquals(profiles.last(), suggest(2000000.0))
        assertEquals(profiles[1], suggest(2000000.0, drops = 6))
        assertEquals(profiles[1], suggestedStream(profiles, 2000000.0, 1.0, "mediacodec", 0, 0, outputBehind = true))
        assertEquals(profiles[1], suggest(2000000.0, 2.0))
        assertEquals(profiles.first(), suggest(2000000.0, 2.0, 1))
    }

    @After
    fun cleanup() {
        context.deleteSharedPreferences(key)
    }

    @Test
    fun seriesRemembersLanguageAndGroupNotTrackId() {
        val original = PlaybackTrack(4, "[Harbor] S01E01", "ass", true, "zho")
        history.edit { storeTrack("series", "sid", original) }
        val candidates = listOf(
            original.copy(language = "eng"),
            original.copy(id = 7, name = "[Others] S01E02", language = "chi"),
            original.copy(id = 9, name = "【Harbor】 S01E02", language = "zh-Hans", selected = false),
        )
        assertEquals(9, history.matchTrack("series", "sid", candidates)?.id)
        assertNull(history.matchTrack("different", "sid", candidates))
        assertNull(history.matchTrack("series", "sid", candidates.take(1)))
        val saved = requireNotNull(history.trackPreference("series", "sid"))
        assertTrue(saved.captionScore("[Harbor] S01E02.ass") > saved.captionScore("[Others] S01E02.ass"))
        val audio = PlaybackTrack(2, "Original", "aac", true, "jpn", channels = 6)
        history.edit { storeTrack("series", "aid", audio) }
        val alternate = audio.copy(id = 6, selected = false, language = "ja")
        assertEquals(alternate, history.matchTrack("series", "aid", listOf(audio.copy(channels = 2), alternate)))
    }

    @Test
    fun replayOnlyAfterLongBreak() {
        val watch = WatchPreferences(history, null)
        assertEquals(33, watch.resume(33, 100, 500_000))
        watch.toggleReplay()
        assertEquals(33, watch.resume(33, 100, 300_099))
        assertEquals(28, WatchPreferences(history, null).resume(33, 100, 300_100))
        assertEquals(28, watch.resume(33, 100, 86_400_100))
        assertEquals(5, watch.resume(5, 100, 500_000))
        assertEquals(33, watch.resume(33, 0, 500_000))
        assertFalse(watch.mark(45, 600, false))
    }

    @Test
    fun chapterOverridesSeasonMarkers() {
        val watch = WatchPreferences(history, "season")
        assertTrue(watch.mark(40, 600, false))
        assertTrue(watch.mark(560, 600, true))
        assertFalse(watch.mark(580, 600, false))
        val chapter = ChapterSkip(10, 70, false)
        val embedded = listOf(PlaybackChapter(10, "Intro_Start"), PlaybackChapter(70, "Main"),
            PlaybackChapter(610, "End-Credits"), PlaybackChapter(668, "Post Credits"))
        assertEquals(listOf(chapter, ChapterSkip(610, 668, true)), chapterSkips(embedded, 720))
        val next = WatchPreferences(history, "season")
        assertEquals(listOf(chapter, ChapterSkip(680, 720, true)), next.skips(listOf(chapter), 720))
        assertTrue(WatchPreferences(history, "other").skips(emptyList(), 720).isEmpty())
        next.clear()
        assertTrue(WatchPreferences(history, "season").skips(emptyList(), 720).isEmpty())
    }

    @Test
    fun slowReadExpiresAndRespectsMemoryLimit() {
        val meter = StreamMeter()
        meter.add(524288, 500_000_000L, 500)
        val pressure = BufferPressure()
        fun plan(now: Long, low: Boolean = false) =
            pressure.budget(now, 300_000_000, 100, 2.0, low, 48, throughput = meter.bytesPerSecond(now))
        assertEquals(ReadBudget(24, 48, 2), plan(501))
        assertEquals(ReadBudget(4, 12, 2), plan(501, true))
        assertNull(meter.bytesPerSecond(12_501))
        assertEquals(ReadBudget(12, 35, 2), plan(12_501))
        fun live(bits: Double, low: Boolean = false) =
            pressure.budget(12_502, 100_000_000, 100, 2.0, low, 64, throughput = 4_000_000.0, videoBitsPerSecond = bits)
        assertEquals(ReadBudget(12, 12, 2), live(Double.NaN))
        assertEquals(ReadBudget(24, 64, 2), live(32_000_000.0))
        assertEquals(ReadBudget(4, 12, 2), live(32_000_000.0, low = true))
        assertTrue(unconfirmedEnd(598, 40, 600, interrupted = false, playing = true))
        assertTrue(unconfirmedEnd(599, 598, 600, interrupted = true, playing = false))
        assertFalse(unconfirmedEnd(598, 597, 600, interrupted = false, playing = true))
        assertFalse(unconfirmedEnd(598, 40, 600, interrupted = false, playing = false))
    }

    @Test
    fun classifyOnlyNewDrops() {
        val first = PlayerSample("no", 24.0, 3, 10, 2000.0, 0.3, 50L)
        assertNull(first.diagnose(first, false))
        assertEquals(R.string.performance_network, first.diagnose(first, true))
        assertEquals(R.string.performance_decoder, first.copy(decoderDrops = 7).diagnose(first, false))
        assertEquals(R.string.performance_output, first.copy(outputDrops = 14).diagnose(first, false))
        assertNull(first.copy(bytes = null).diagnose(first, true))
        val late = first.copy(syncMs = 900)
        assertNull(late.diagnose(first, false))
        assertNull(late.copy(syncMs = -500).diagnose(late, false))
        assertNull(late.copy(syncMs = 250).diagnose(late, false))
        assertEquals(R.string.performance_desync, late.copy(outputDrops = 25).diagnose(late, false))
        assertFalse(late.copy(outputDrops = 25).outputBehind(first))
        assertFalse(late.outputBehind(late))
        assertFalse(late.copy(syncMs = -900, outputDrops = 25).outputBehind(late.copy(syncMs = -800)))
        assertTrue(late.copy(outputDrops = 13).outputBehind(late))
        assertEquals(R.string.performance_network, late.diagnose(late, true))
        assertTrue(playbackReport(late, emptyList()).contains("avSyncMs=900"))
    }

    @Test
    fun sameSizeDamageInSampledRegions() {
        val file = File.createTempFile("sample", ".tmp", context.cacheDir)
        try {
            file.writeBytes(ByteArray(64 * 1024))
            val initial = sampleCopy(file)
            RandomAccessFile(file, "rw").use { output ->
                for (offset in listOf(0L, file.length() / 2, file.length() - 1)) {
                    output.seek(offset)
                    output.write(1)
                    assertNotEquals(initial, sampleCopy(file))
                    output.seek(offset)
                    output.write(0)
                    assertEquals(initial, sampleCopy(file))
                }
            }
        } finally {
            file.delete()
        }
    }
}
