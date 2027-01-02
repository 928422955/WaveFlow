package dev.waveflow.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.StreamQuality
import uniffi.waveflow_mobile.TransferRequest

class PlaybackPerformanceTest {
    private val external = InstrumentationRegistry.getArguments().getString("externalActivity") == "true"

    @get:Rule
    val screen = if (external) { createEmptyComposeRule() } else { createAndroidComposeRule<MainActivity>() }

    @Test
    fun hevcCapabilities() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val type = MediaFormat.MIMETYPE_VIDEO_HEVC
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            !it.isEncoder && it.isHardwareAccelerated && type in it.supportedTypes
        }
        val profiles = setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
        val reports = codecs.map { codec ->
            val caps = codec.getCapabilitiesForType(type)
            val video = requireNotNull(caps.videoCapabilities)
            val main10 = caps.profileLevels.any { it.profile in profiles }
            val rates = listOf(24, 48, 60).filter { video.areSizeAndRateSupported(3840, 1920, it.toDouble()) }
            "${codec.name} main10=$main10 declaredFps=$rates"
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("codecSupport", "hardware=${reports.size} 3840x1920 $reports")
        })
    }

    private fun activity(): MainActivity {
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        screen.waitUntil(15_000) {
            screen.runOnUiThread { lifecycle.getActivitiesInStage(Stage.RESUMED).any { it is MainActivity } }
        }
        return screen.runOnUiThread {
            lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
        }
    }

    /** 本地文件模拟只读 Range 响应，不启动服务、不访问 NAS，不把网络延迟算作解码时间。 */
    private fun session(file: File, requests: AtomicInteger, failAt: ((Long) -> Boolean)? = null): WifiSession {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=")
            val start = range.substringBefore('-').toLong()
            val boundary = 2L * 1024 * 1024
            val limit = if (failAt != null && start < boundary) { boundary } else { file.length() }
            val end = minOf(limit - 1, range.substringAfter('-').toLong())
            requests.incrementAndGet()
            if (failAt?.invoke(start) == true) {
                throw IOException("Interrupted range")
            }
            val input = FileInputStream(file)
            input.channel.position(start)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
                .header("Content-Range", "bytes $start-$end/${file.length()}")
                .body(input.source().buffer().asResponseBody(contentLength = end - start + 1)).build()
        }.build()
        return WifiSession(client, R.string.network_changed) { true }
    }

    /** 从打开原片开始，等首帧遮罩可撤销且解码表面实际出现彩条后才停止计时。 */
    @Test
    fun firstPictureAndDoubleSpeed() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("isolated") == "true" && args.getString("sampleMbps") != null)
        val rate = requireNotNull(args.getString("sampleMbps")).toInt()
        require(rate in listOf(8, 20, 60))
        val sustained = rate == 60 && args.getString("sustained") == "true"
        val endurance = sustained && args.getString("endurance") == "true"
        val hdr = args.getString("pq") == "true"
        val hevc = args.getString("hevc") == "true"
        require(!(hdr && hevc) && (!(hdr || hevc) || rate == 20 && !sustained))
        val trial = DecoderTrial(args.getString("decoder"))
        val sample = when {
            hdr -> "wave-perf-pq.mp4"
            hevc -> "wave-perf-hevc-sdr.mp4"
            sustained -> "wave-perf-long-60.mp4"
            else -> "wave-perf-$rate.mp4"
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val host = activity()
        val app = host.application as WaveFlowApp
        val file = File.createTempFile("bench", ".mp4", app.cacheDir)
        try {
            val descriptor = instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$sample")
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            require(file.length() > 0)
            val uri = app.library.copyUri(UUID.randomUUID().toString())
            val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
            val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request)
            val requests = AtomicInteger()
            val stream = OnlineFile(movie, session(file, requests))
            val shown = AtomicLong()
            val handler = Handler(Looper.getMainLooper())
            val initialPss = Debug.getPss()
            val start = SystemClock.elapsedRealtime()
            val player = runBlocking(Dispatchers.IO) { openOriginal(app, movie, stream, trial.handoff(app)) }
            player.measureStartup(start)
            player.captionLookupStarted = true
            try {
                screen.runOnUiThread {
                    host.setContent {
                        Playback(player, host.window, "Fixture", {}, null, null, {}, false, onPresented = {
                            val root = host.window.decorView as ViewGroup
                            val surface = root.descendants.filterIsInstance<SurfaceView>().single()
                            samplePicture(surface, handler, shown, start)
                        })
                    }
                }
                screen.waitUntil(15000) { shown.get() != 0L || player.failed }
                assertTrue("No video frame, requests=${requests.get()}", shown.get() != 0L)
                val first = shown.get() - start
                val rows = screen.runOnUiThread { player.mediaInfo(host) }.toMap()
                assertTrue(rows.containsKey(R.string.first_frame_time) && rows.containsKey(R.string.first_stream_data))
                val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
                if (endurance) {
                    engine.setPropertyString("loop-file", "inf")
                    check(engine.getPropertyString("loop-file") == "inf")
                }
                val pausedAtStart = screen.runOnUiThread {
                    val paused = player.paused
                    if (paused) {
                        player.toggle()
                    }
                    player.setRate(2.0)
                    paused
                }
                assertTrue("Cannot start 2x playback after focus loss", !player.paused)
                assertTrue((engine.getPropertyDouble("options/cache-secs") ?: 0.0) >= 4.0)
                assertTrue((engine.getPropertyDouble("options/demuxer-max-bytes") ?: 0.0) in
                    (12.0 * 1024 * 1024)..(96.0 * 1024 * 1024))
                val begin = SystemClock.elapsedRealtime()
                val position = engine.getPropertyDouble("time-pos") ?: 0.0
                val drops = engine.getPropertyInt("frame-drop-count") ?: 0
                val skips = engine.getPropertyInt("decoder-frame-drop-count") ?: 0
                val samples = mutableListOf<String>()
                var previous = position
                var progress = 0.0
                var peakDrift = 0.0
                var syncSamples = 0
                val duration = requireNotNull(engine.getPropertyDouble("duration"))
                val memory = mutableListOf<Long>()
                val intervals = if (endurance) { 1200 } else if (sustained) { 40 } else { 6 }
                repeat(intervals) { index ->
                    val remaining = begin + 500L * (index + 1) - SystemClock.elapsedRealtime()
                    if (remaining > 0) {
                        SystemClock.sleep(remaining)
                    }
                    val current = engine.getPropertyDouble("time-pos") ?: previous
                    engine.getPropertyDouble("avsync")?.takeIf { it.isFinite() }?.let {
                        peakDrift = maxOf(peakDrift, abs(it))
                        syncSamples++
                    }
                    progress += current - previous + if (previous - current > duration / 2) { duration } else { 0.0 }
                    previous = current
                    if (endurance && (index + 1) % 120 == 0) { memory.add(Debug.getPss()) }
                    if (player.failed || player.completed || player.paused) { error("Playback interrupted at $index") }
                    if (!sustained || index % (if (endurance) { 120 } else { 5 }) == 4) {
                        samples.add("${stream.bytesRead / 1024}:${engine.getPropertyDouble("time-pos")}:${engine.getPropertyBoolean("paused-for-cache")}")
                    }
                }
                val advanced = progress
                val elapsed = SystemClock.elapsedRealtime() - begin
                val dropped = engine.getPropertyInt("frame-drop-count")?.minus(drops)
                val skipped = engine.getPropertyInt("decoder-frame-drop-count")?.minus(skips)
                val cache = engine.getPropertyDouble("demuxer-cache-duration")
                val summary = screen.runOnUiThread { requireNotNull(player.stats()) }
                val decoder = summary.decoder
                val matched = trial.matches(decoder)
                val target = (engine.getPropertyDouble("time-pos") ?: 0.0).toInt() + 1
                val seek = if (!endurance && (cache ?: 0.0) > 1.5 && target < duration - 1) {
                    screen.runOnUiThread { player.seek(target) }
                    screen.waitUntil(4000) { screen.runOnUiThread { player.seekMs != null || player.failed } }
                    player.seekMs
                } else { null }
                val format = rows[R.string.video_codec]
                val metrics = "mbps=$rate format=$format source=${player.sourceHdr} gamma=${player.outputHdr} seekMs=$seek bytes=${file.length()} firstMs=$first wallMs=$elapsed advanced=$advanced " +
                    "voDrops=$dropped decoderDrops=$skipped hwdec=$decoder cacheSeconds=$cache ranges=${requests.get()} " +
                    "requested=${trial.requested} matched=$matched syncSamples=$syncSamples peakDriftMs=${peakDrift * 1000} " +
                    "initialPssKiB=$initialPss finalPssKiB=${Debug.getPss()} pausedAtStart=$pausedAtStart paused=${player.paused} " +
                    "perMinutePssKiB=$memory dataKiBTimeStall=$samples stalls=${summary.stalls} waitMs=${summary.rebufferMs}"
                instrumentation.sendStatus(2, Bundle().apply { putString("playbackMetrics", metrics) })
                assertTrue("Decoder mismatch: $metrics", matched)
                if (hevc) {
                    check(format == "hevc" && player.sourceHdr == "SDR") { "Wrong HEVC sample" }
                    assertTrue("Playback outside timing limits: $metrics", syncSamples == intervals && peakDrift <= 0.1 &&
                        advanced >= 5.5 && seek != null && seek in 0L..300L)
                }
                if (hdr) {
                    check(format == "hevc" && player.sourceHdr == "HDR10") { "PQ metadata not detected" }
                }
                if (external) {
                    val minimum = if (endurance) { 1188.0 } else if (sustained) { 38.0 } else { 5.0 }
                    assertTrue("2x playback stalled: $metrics", advanced >= minimum && !player.buffering && summary.stalls == 0)
                }
                assertTrue(!player.failed && !player.completed && !player.paused && advanced > 0)
            } finally {
                screen.runOnUiThread { player.close() }
                val history = host.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
                val cleanup = history.edit()
                history.all.keys.filter { it.endsWith(uri.toString()) }.forEach { cleanup.remove(it) }
                cleanup.apply()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun rangeReadsRemainOnDevice() {
        val app = activity().application as WaveFlowApp
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val file = File.createTempFile("range-probe", ".mp4", app.cacheDir)
        val requests = AtomicInteger()
        val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
        val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request)
        val stream = OnlineFile(movie, session(file, requests))
        try {
            file.writeBytes(ByteArray(4096) { (it % 127).toByte() })
            stream.preparePlayback()
            val address = URI(requireNotNull(stream.playbackAddress))
            assertEquals("127.0.0.1", address.host)
            assertEquals(null, address.query)
            fun readRange(first: Int, end: Int): ByteArray = Socket(address.host, address.port).use { socket ->
                socket.soTimeout = 3000
                val query = "GET ${address.path} HTTP/1.1\r\nHost: ${address.authority}\r\nRange: bytes=$first-$end\r\n\r\n"
                socket.getOutputStream().write(query.toByteArray())
                socket.getInputStream().readBytes()
            }
            val data = readRange(120, 139).toString(Charsets.ISO_8859_1)
            assertTrue(data.startsWith("HTTP/1.1 206") && data.contains("Content-Range: bytes 120-139/4096"))
            assertEquals(file.readBytes().copyOfRange(120, 140).toString(Charsets.ISO_8859_1), data.substringAfter("\r\n\r\n"))
            val count = requests.get()
            assertTrue(readRange(4096, 4200).decodeToString().startsWith("HTTP/1.1 416"))
            assertEquals(count, requests.get())
        } finally {
            stream.close()
            file.delete()
        }
    }

    @Test
    fun indexProbeResumesAtRequestedByte() {
        val app = activity().application as WaveFlowApp
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val file = File.createTempFile("range-index", ".mkv", app.cacheDir)
        val requests = AtomicInteger()
        val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
        val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request)
        val stream = OnlineFile(movie, session(file, requests))
        try {
            val length = 70 * 1024 * 1024
            val ranges = CopyOnWriteArrayList<LongRange>()
            stream.onRange = { first, last, _ -> ranges.add(first..last) }
            val start = ByteArray(384 * 1024) { (it % 239).toByte() }
            val index = byteArrayOf(91, 62, 33, 42)
            RandomAccessFile(file, "rw").use { data ->
                data.setLength(length.toLong())
                data.write(start)
                data.seek(length.toLong() - index.size)
                data.write(index)
            }
            stream.preparePlayback()
            val address = URI(requireNotNull(stream.playbackAddress))
            fun verify(first: Int, expected: ByteArray) {
                Socket(address.host, address.port).use { socket ->
                    socket.soTimeout = 3000
                    val range = "bytes=$first-${first + expected.size - 1}"
                    val query = "GET ${address.path} HTTP/1.1\r\nHost: ${address.authority}\r\nRange: $range\r\n\r\n"
                    socket.getOutputStream().write(query.toByteArray())
                    val input = socket.source().buffer()
                    assertTrue(input.readUtf8LineStrict().startsWith("HTTP/1.1 206"))
                    while (input.readUtf8LineStrict().isNotEmpty()) { }
                    assertArrayEquals(expected, input.readByteArray())
                }
            }
            val split = 173 * 1024 + 17
            verify(0, start.copyOfRange(0, split))
            verify(length - index.size, index)
            val received = stream.bytesRead
            verify(10037, start.copyOfRange(10037, start.size))
            assertEquals(received + start.size - STREAM_PROBE_BYTES, stream.bytesRead)
            assertEquals(listOf(0L, 65536L, (length - index.size).toLong(), 65536L), ranges.map { it.first })
            verify(10037, start.copyOfRange(10037, 30000))
            assertEquals(4, ranges.size)
            assertEquals(65535L, ranges.first().last)
            assertTrue(!stream.interrupted)
        } finally {
            stream.close()
            file.delete()
        }
    }

    @Test
    fun stalledProbeDoesNotBlockIndex() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val app = activity().application as WaveFlowApp
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val transfer = WifiTransfer(app)
        val network = transfer.currentNetwork()
        MockWebServer().use { server ->
            val size = 8 * 1024 * 1024
            val index = byteArrayOf(91, 62, 33, 42)
            val first = ByteArray(65536) { 37 }
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-65535/$size")
                .setBody(Buffer().write(first)).throttleBody(32768, 4, TimeUnit.SECONDS))
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes ${size - index.size}-${size - 1}/$size")
                .setBody(Buffer().write(index)))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://127.0.0.1:${server.port}/video"
            val request = TransferRequest(url, emptyMap(), "", "", emptyList())
            val movie = OnlineMovie(uri, "Fixture", 0, network, request)
            OnlineFile(movie, transfer.openSession(network)).use { stream ->
                stream.preparePlayback()
                val address = URI(requireNotNull(stream.playbackAddress))
                fun read(socket: Socket, offset: Int, bytes: Int): ByteArray {
                    socket.soTimeout = 1500
                    val query = "GET ${address.path} HTTP/1.1\r\nHost: ${address.authority}\r\nRange: bytes=$offset-\r\n\r\n"
                    socket.getOutputStream().write(query.toByteArray())
                    val input = socket.source().buffer()
                    assertTrue(input.readUtf8LineStrict().startsWith("HTTP/1.1 206"))
                    while (input.readUtf8LineStrict().isNotEmpty()) { }
                    return input.readByteArray(bytes.toLong())
                }
                Socket(address.host, address.port).use { blocked ->
                    assertArrayEquals(first.copyOf(32768), read(blocked, 0, 32768))
                    Socket(address.host, address.port).use { latest ->
                        assertArrayEquals(index, read(latest, size - index.size, index.size))
                    }
                }
                assertEquals(2, server.requestCount)
                assertTrue(!stream.interrupted)
            }
        }
    }

    @Test
    fun abandonedReaderDoesNotBlockSeek() {
        val app = activity().application as WaveFlowApp
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val file = File.createTempFile("range-cancel", ".mp4", app.cacheDir)
        val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
        val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request)
        val stream = OnlineFile(movie, session(file, AtomicInteger()))
        try {
            file.outputStream().use { output ->
                val data = ByteArray(65536) { (it % 127).toByte() }
                repeat(160) { output.write(data) }
            }
            stream.preparePlayback()
            val address = URI(requireNotNull(stream.playbackAddress))
            fun open(range: String) = Socket(address.host, address.port).apply {
                soTimeout = 3000
                val headers = "GET ${address.path} HTTP/1.1\r\nHost: ${address.authority}\r\nRange: bytes=$range\r\n\r\n"
                getOutputStream().write(headers.toByteArray())
            }
            open("0-").use { blocked ->
                check(blocked.getInputStream().read() >= 0)
                open("122-124").use { latest ->
                    val bytes = latest.getInputStream().readBytes()
                    assertEquals(listOf<Byte>(122, 123, 124), bytes.takeLast(3))
                }
            }
            check(!stream.interrupted)
        } finally {
            stream.close()
            file.delete()
        }
    }

    @Test
    fun onlineQualityMenu() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("isolated") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val host = activity()
        val app = host.application as WaveFlowApp
        val file = File.createTempFile("quality-", ".mp4", app.cacheDir)
        try {
            val descriptor = instrumentation.uiAutomation
                .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            require(file.length() > 0)
            val uri = app.library.copyUri(UUID.randomUUID().toString())
            val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
            val version = Original("v1", "Original", null, 0, file.length(), emptyList())
            val entry = LibraryEntry("video:fixture", "Fixture", false, "", "", "", "", emptyList(), null,
                100, 0, false, "", "v1")
            val origin = PlaybackOrigin("fixture", entry, version, fnos = true)
            val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request, origin)
            val stream = OnlineFile(movie, session(file, AtomicInteger()))
            val active = StreamQuality("1080p", 4_000_000)
            stream.preparePlayback()
            val player = LocalPlayer(app, uri, null, emptyList(), stream,
                streamQuality = active)
            val choices = mutableListOf<StreamQuality?>()
            try {
                screen.runOnUiThread {
                    host.setContent {
                        Playback(player, host.window, "Fixture", {}, null, null, {}, false,
                            loadStreamQualities = {
                                listOf(active, StreamQuality("720p", 1_500_000))
                            },
                            switchStream = { quality -> choices += quality })
                    }
                }
                screen.waitUntil(12000) { player.ready && player.duration > 50 }
                screen.waitUntil(8000) {
                    screen.onAllNodesWithTag("quality-button").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("quality-button").performClick()
                screen.waitUntil(8000) {
                    screen.onAllNodesWithTag("quality-stream-0").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("quality-tab-SOURCE").assertIsSelected()
                screen.onNodeWithTag("quality-stream-0").assertIsSelected()
                screen.onNodeWithTag("quality-stream-original").performClick()
                screen.waitUntil(4000) { choices.size == 1 }
                assertEquals(null, choices[0])
                screen.onNodeWithTag("quality-stream-1").performClick()
                screen.waitUntil(4000) { choices.size == 2 }
                assertEquals("720p", choices[1]?.resolution)
                assertEquals(1_500_000L, choices[1]?.bitrate)
            } finally {
                screen.runOnUiThread { player.close() }
            }
        } finally {
            file.delete()
        }
    }

    /** 第二段首次请求断开应能重读；中途收到错误的 EOF 不能标成完播或抹掉断点。 */
    @Test
    fun interruptedRangeAndFalseEnd() = checkInterruption(persistent = false)

    /** 连续读取失败让 libmpv 自行上报结束；替换为同一版本后从断点继续，不沿用失败的跳转位置。 */
    @Test
    fun failedSeekAndResume() = checkInterruption(persistent = true)

    /** 共用只读片源，分别覆盖瞬断与持续断流；不修改模拟器网络。 */
    private fun checkInterruption(persistent: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val host = activity()
        val app = host.application as WaveFlowApp
        val file = File.createTempFile("range", ".mp4", app.cacheDir)
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val source = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat /sdcard/Download/WaveFlow-fixture.mp4")
        ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val request = TransferRequest("https://example.invalid/video", emptyMap(), "", "", emptyList())
        val movie = OnlineMovie(uri, "Fixture", 0, WifiTransfer(app).currentNetwork(), request)
        val requests = AtomicInteger()
        var failures = 0
        val stream = OnlineFile(movie, session(file, requests) { offset ->
            offset >= 2L * 1024 * 1024 && (persistent || failures++ == 0)
        })
        val player = runBlocking(Dispatchers.IO) { openOriginal(app, movie, stream) }
        try {
            screen.runOnUiThread {
                host.setContent { Playback(player, host.window, "Fixture", {}, null, null, {}, false) }
            }
            screen.waitUntil(10000) { player.ready && player.duration > 30 }
            screen.runOnUiThread { player.setRate(2.0) }
            screen.waitUntil(10000) { player.seconds >= 3 && (persistent || requests.get() >= 3) }
            val saved = screen.runOnIdle {
                if (persistent) {
                    player.seek(48)
                } else {
                    player.pause()
                    assertTrue(!stream.interrupted)
                    player.eventEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF, 0)
                }
                player.seconds
            }
            screen.waitUntil(12000) { player.failed || player.completed }
            assertTrue(player.failed && !player.completed && !player.verifiedEnd && player.interrupted)
            assertTrue(saved in 3 until player.duration - 2)
            assertEquals(saved, player.displaySeconds)
            val history = host.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
            assertEquals(saved, history.getInt(uri.toString(), -1))
            assertTrue(!history.getBoolean("finished:$uri", false))
            if (persistent) {
                assertTrue(stream.interrupted && requests.get() >= 3)
                val replacement = OnlineFile(movie, session(file, AtomicInteger()))
                replacement.preparePlayback()
                screen.runOnUiThread { assertTrue(player.resumeStream(replacement)) }
                screen.waitUntil(10000) { player.ready && player.seconds > saved }
                assertTrue(!player.failed && !player.completed && player.seconds < saved + 5)
            }
        } finally {
            screen.runOnUiThread { player.close() }
            file.delete()
        }
    }

    /** 只有测试片专用的非黑中心像素才算首帧，失败在下一帧重试，不读取其他窗口。 */
    private fun samplePicture(surface: SurfaceView, handler: Handler, shown: AtomicLong, start: Long) {
        if (!surface.holder.surface.isValid || SystemClock.elapsedRealtime() - start > 14000) {
            return
        }
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        PixelCopy.request(surface, bitmap, { status ->
            val pixel = bitmap.getPixel(16, 9)
            bitmap.recycle()
            if (status == PixelCopy.SUCCESS && maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 32) {
                shown.compareAndSet(0, SystemClock.elapsedRealtime())
            } else {
                surface.postOnAnimation { samplePicture(surface, handler, shown, start) }
            }
        }, handler)
    }
}
