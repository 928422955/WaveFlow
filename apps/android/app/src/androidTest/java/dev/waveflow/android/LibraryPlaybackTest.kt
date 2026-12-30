package dev.waveflow.android

import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPlaybackTest {
    /** 中文、全拼和缩写均能带年份限定搜索。 */
    @Test
    fun aliases() {
        val label = "流浪地球 2019 The Wandering Earth"
        assertTrue(matchesWords(label, listOf("流浪", "earth")))
        assertTrue(matchesWords(label, listOf("liulangdiqiu", "2019")))
        assertTrue(matchesWords(label, listOf("LLDQ")))
        assertFalse(matchesWords(label, listOf("lldq", "2023")))
        assertTrue(matchesWords("重庆森林", listOf("cqsl")))
    }

    /** 预览不显示样式指令，时间戳换算保留小数。 */
    @Test
    fun cueFormats() {
        val text = "1\n00:00:01,500 --> 00:00:03,000\n<i>你好</i>\n\n" +
            "00:05.125 --> 00:06.000\nWorld\n" +
            "Dialogue: 0,0:00:08.25,0:00:09.55,Default,,0,0,0,,{\\b1}Hi\\Nthere"
        assertEquals(listOf(CaptionLine(1.5, "你好"), CaptionLine(5.125, "World"), CaptionLine(8.25, "Hi there")), captionLines(text))
        assertEquals(1, captionLines(text, 1).size)
        assertTrue(captionLines("invalid").isEmpty())
        assertNull(captionFormat("1\n00:00:00,000 --> 00:00:03,000\n\n2\n".toByteArray()))
        assertNull(captionFormat("WEBVTT\n\n00:01.000 --> 00:02.000\n<i></i>".toByteArray()))
        val dialogue = "[Events]\nDialogue: Marked=0,0:00:01.00,0:00:02.00,Default,,0,0,0,,你好"
        assertEquals("ass", captionFormat(normalized(dialogue.toByteArray(Charsets.UTF_16))))
    }

    /** 时间点过近、倒放或超范围时不生成校正。 */
    @Test
    fun alignment() {
        val first = SyncPoint(10.0, 12.0)
        assertEquals(CaptionTiming(1.0, 2.0), captionTiming(first))
        val double = requireNotNull(captionTiming(first, SyncPoint(110.0, 113.0)))
        assertEquals(1.01, double.scale, 0.0001)
        assertEquals(1.9, double.delay, 0.0001)
        assertNull(captionTiming(first, SyncPoint(12.0, 13.0)))
        assertNull(captionTiming(first, SyncPoint(100.0, 1.0)))
        assertNull(captionTiming(SyncPoint(1.0, 888.0)))
    }

    /** 预读只使用有限内存，无硬解设备不尝试 MediaCodec。 */
    @Test
    fun decoding() {
        assertEquals("", supportedCodecs(emptySet()))
        assertEquals("h264,av1", supportedCodecs(setOf("video/av01", "video/avc", "audio/aac")))
        assertEquals(24, readAheadMiB(0, 0, false))
        assertEquals(40, readAheadMiB(1000L * 1024 * 1024, 100, false))
        assertEquals(64, readAheadMiB(Long.MAX_VALUE, 10, false))
        assertEquals(12, readAheadMiB(Long.MAX_VALUE, 10, true))
    }

    /** 定时、播完和关闭互斥，切换时不得留旧截止时间。 */
    @Test
    fun timer() {
        val sleep = SleepTimer()
        val start = SystemClock.elapsedRealtime()
        sleep.set(15)
        assertTrue(sleep.until in (start + 900000)..(SystemClock.elapsedRealtime() + 900000))
        val original = sleep.until
        assertEquals(900, sleep.remaining(original - 899_001))
        assertEquals(1, sleep.remaining(original - 1))
        assertEquals(0, sleep.remaining(original))
        assertEquals(0, sleep.remaining(original + 1))
        sleep.extend()
        assertEquals(original + 600_000L, sleep.until)
        sleep.set(-1)
        sleep.extend()
        assertEquals(-1, sleep.minutes)
        assertEquals(0L, sleep.until)
        sleep.set(0)
        assertEquals(0, sleep.minutes)
    }

    /** 校验候选不会修改进度或自动播放，冲突及未配对的消息一律忽略。 */
    @Test
    fun pairedHandoff() {
        val offer = Handoff("Movie:tmdb:123", "a".repeat(64), 34, 130, "zh-Hans", "off", 1700000000)
        val payload = offer.encode()
        val receive = { text: String, trusted: Boolean, changed: Long, now: Long ->
            Handoff.candidate(text, trusted, now, changed, offer.work, offer.edition, offer.duration)
        }
        assertEquals(offer, receive(payload, true, 0, offer.issued))
        assertNull(receive(payload, false, 0, offer.issued))
        assertNull(receive(payload, true, offer.issued, offer.issued))
        assertNull(receive(payload, true, 0, offer.issued + 121))
        assertNull(receive(payload.replace("123", "124"), true, 0, offer.issued))
        assertNull(receive(payload.replace("zh-Hans", "/tmp/a"), true, 0, offer.issued))
        assertNull(receive(payload.replace("34", "-1"), true, 0, offer.issued))
    }
}
