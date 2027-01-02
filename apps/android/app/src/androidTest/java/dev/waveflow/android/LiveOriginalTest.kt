package dev.waveflow.android

import android.content.Context
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.jdtech.mpv.MPVLib
import dev.waveflow.offline.PartialResponse
import dev.waveflow.offline.PlaybackRange
import dev.waveflow.offline.playbackRange
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaLibrary

class LiveOriginalTest {
    @get:Rule
    val screen = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app get() = instrumentation.targetContext.applicationContext as WaveFlowApp

    private fun report(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("playbackMetrics", message) })
    }

    private suspend fun session(): MediaLibrary {
        check(!app.preferences.sync) { "SYNC_ENABLED" }
        WifiTransfer(app).downloadNetwork()
        val accounts = SavedServers(app)
        val local = accounts.list().filter { saved ->
            val address = mediaAddress(saved.address, saved.type)
            saved.type == Provider.FN && address != null && address.host != "127.0.0.1" && localAddress(address.host)
        }
        check(local.size == 1) { "LOCAL_ACCOUNT_COUNT=${local.size}" }
        return accounts.restore(local.single())
    }

    private suspend fun episodes(library: MediaLibrary): List<LibraryEntry> {
        val show = library.homeItems("Library").singleOrNull {
            it.entry.folder && (it.entry.name == "暗黑" || it.originalTitle.equals("Dark", true))
        } ?: error("SHOW_NOT_IN_LIBRARY")
        val season = library.children(show.entry.key).singleOrNull {
            it.folder && it.detail.removePrefix("#").toIntOrNull() == 3
        } ?: error("SEASON_NOT_FOUND")
        return library.children(season.key).filterNot { it.folder }
    }

    @Test
    fun available() = runBlocking<Unit>(Dispatchers.IO) {
        assumeTrue(args.getString("liveOriginal") == "probe")
        withTimeout(30000) {
            session().use { library ->
                val row = episodes(library).single { it.detail.removePrefix("#").toIntOrNull() == 3 }
                val options = library.originals(row.key)
                check(options.isNotEmpty())
                report("available=true versions=${options.size}")
            }
        }
    }

    @Test
    fun transport() = runBlocking<Unit>(Dispatchers.IO) {
        assumeTrue(args.getString("liveOriginal") == "transport")
        session().use { library ->
            val entry = episodes(library).single { it.detail.removePrefix("#").toIntOrNull() == 3 }
            val version = library.originals(entry.key).maxByOrNull { it.bytes ?: 0L } ?: error("NO_VERSION")
            val request = library.transfer(entry.key, version.id).originalRequest().build()
            val transfer = WifiTransfer(app)
            val network = transfer.downloadNetwork()
            val block = 8L * 1024 * 1024
            val samples = mutableListOf<String>()
            fun read(first: Long, bytes: Long, previous: PlaybackRange?): PlaybackRange {
                val last = first + bytes - 1
                val builder = request.newBuilder().header("Range", "bytes=$first-$last")
                previous?.strongTag?.let { builder.header("If-Range", it) }
                return transfer.openSession(network, permitted = NetworkCapabilities::allowsDownload).use { client ->
                    readRange(client, builder.build(), first, last, previous)
                }
            }
            var acquired = 0L
            val events = object : EventListener() {
                override fun connectionAcquired(call: Call, connection: Connection) {
                    acquired = SystemClock.elapsedRealtime()
                }
            }
            transfer.openSession(network, permitted = NetworkCapabilities::allowsDownload, events = events).use { client ->
                var previous: PlaybackRange? = null
                var position = 0L
                for (bytes in listOf(STREAM_PROBE_BYTES, block, block)) {
                    val last = position + bytes - 1
                    val builder = request.newBuilder().header("Range", "bytes=$position-$last")
                    previous?.strongTag?.let { builder.header("If-Range", it) }
                    val start = SystemClock.elapsedRealtime()
                    previous = readRange(client, builder.build(), position, last, previous) { headers ->
                        samples.add("${bytes / 1024}:${acquired - start}/${headers - acquired}/${SystemClock.elapsedRealtime() - headers}")
                    }
                    position += bytes
                }
                val versionCheck = checkNotNull(previous)
                val start = SystemClock.elapsedRealtime()
                val parallel = async { read(position + block, block, versionCheck) }
                val last = position + block - 1
                val builder = request.newBuilder().header("Range", "bytes=$position-$last")
                versionCheck.strongTag?.let { builder.header("If-Range", it) }
                readRange(client, builder.build(), position, last, versionCheck)
                parallel.await()
                report("transportKiB:connectMs/headerMs/bodyMs=$samples parallel16MiBMs=${SystemClock.elapsedRealtime() - start}")
            }
        }
    }

    @Test
    fun play() {
        val mode = args.getString("liveOriginal")
        assumeTrue(mode in listOf("short", "long", "switch", "buffered"))
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        screen.waitUntil(15000) {
            screen.runOnUiThread { lifecycle.getActivitiesInStage(Stage.RESUMED).any { it is MainActivity } }
        }
        val host = screen.runOnUiThread {
            lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
        }
        runBlocking(Dispatchers.IO) {
            session().use { library ->
                val rows = episodes(library)
                val third = rows.single { it.detail.removePrefix("#").toIntOrNull() == 3 }
                if (mode == "switch") { check(rows.size >= 2) { "NEED_MULTIPLE_EPISODES" } }
                val count = when (mode) { "switch" -> 11; "short" -> 3; else -> 1 }
                var passed = true
                val totals = mutableListOf<Long>()
                repeat(count) { index ->
                    val entry = if (mode == "switch") { rows[index % rows.size] } else { third }
                    val rate = if (mode == "short") { 1.0 + index * 0.5 } else { 2.0 }
                    val result = measure(host, library, entry, rate, if (mode == "long") { 600 } else { 5 }, mode == "buffered")
                    totals.add(result.totalMs)
                    passed = result.passed && passed
                }
                if (mode == "switch") {
                    totals.sort()
                    val median = totals[(totals.size - 1) / 2]
                    val tail = totals[(totals.size * 95 + 99) / 100 - 1]
                    passed = passed && median <= 1000 && tail <= 2000
                }
                check(passed) { "PLAYBACK_TARGET_MISSED" }
            }
        }
    }

    private fun readRange(client: WifiSession, request: Request, first: Long, last: Long,
        previous: PlaybackRange?, timing: ((Long) -> Unit)? = null): PlaybackRange {
        val data = ByteArray(128 * 1024)
        return client.openRange(request).use { response ->
            val headers = SystemClock.elapsedRealtime()
            val body = checkNotNull(response.body)
            val span = PartialResponse(response.code, response.header("Content-Range"),
                body.contentLength(), response.header("ETag"), response.header("Content-Encoding"))
                .playbackRange(first, last, previous?.total, previous?.strongTag)
            check(span != null && span.last == last)
            val stream = body.byteStream()
            var remaining = last - first + 1
            while (remaining > 0) {
                val count = stream.read(data, 0, minOf(data.size.toLong(), remaining).toInt())
                check(count > 0)
                remaining -= count
            }
            timing?.invoke(headers)
            span
        }
    }

    private data class Result(val totalMs: Long, val passed: Boolean)

    private suspend fun measure(host: MainActivity, library: MediaLibrary, entry: LibraryEntry,
        rate: Double, seconds: Int, prefill: Boolean): Result {
        val transfer = WifiTransfer(app)
        val network = transfer.downloadNetwork()
        val start = SystemClock.elapsedRealtime()
        val versions = library.originals(entry.key)
        val version = versions.maxByOrNull { it.bytes ?: 0L } ?: error("NO_VERSION")
        val resolved = SystemClock.elapsedRealtime()
        val request = library.transfer(entry.key, version.id)
        val issued = SystemClock.elapsedRealtime()
        check(network == transfer.downloadNetwork())
        val uri = app.library.copyUri(UUID.randomUUID().toString())
        val movie = OnlineMovie(uri, "Benchmark", 0, network, request, expectedBytes = version.bytes)
        val input = OnlineFile(movie, transfer.openSession(network, permitted = NetworkCapabilities::allowsDownload))
        val ranges = CopyOnWriteArrayList<String>()
        val requests = AtomicInteger()
        input.onRange = { offset, last, elapsed ->
            requests.incrementAndGet()
            if (ranges.size < 12) {
                ranges.add("${SystemClock.elapsedRealtime() - issued}:${offset / 1024}-${last / 1024}:$elapsed")
            }
        }
        val decoder = DecoderTrial(args.getString("decoder"))
        val player = openOriginal(app, movie, input, decoder.handoff(app))
        val opened = SystemClock.elapsedRealtime()
        player.measureStartup(issued)
        player.awaitingPicture = true
        val shown = AtomicLong()
        try {
            screen.runOnUiThread {
                host.setContent {
                    VideoSurface(player, false, false, null) { shown.compareAndSet(0L, SystemClock.elapsedRealtime()) }
                }
            }
            screen.waitUntil(20000) { shown.get() != 0L || player.failed }
            check(shown.get() > 0) { "NO_PICTURE" }
            val rows = screen.runOnUiThread { player.mediaInfo(host) }.toMap()
            val filled = if (prefill) {
                screen.runOnUiThread {
                    player.pause()
                    player.setRate(rate)
                }
                val timeout = SystemClock.elapsedRealtime() + 15000L
                screen.waitUntil(18000) {
                    SystemClock.elapsedRealtime() >= timeout || screen.runOnUiThread {
                        player.failed || (player.stats()?.ahead ?: 0.0) >= 5.0
                    }
                }
                screen.runOnUiThread { player.stats()?.ahead }
            } else { null }
            val engine = LocalPlayer::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(player) as MPVLib
            val (first, startPosition) = screen.runOnUiThread {
                player.setRate(rate)
                if (player.paused) { player.toggle() }
                player.seconds to engine.getPropertyDouble("time-pos")
            }
            val started = SystemClock.elapsedRealtime()
            val pss = mutableListOf(Debug.getPss())
            val samples = mutableListOf<String>()
            var peakDrift = 0.0
            var driftCount = 0
            repeat(seconds) { index ->
                SystemClock.sleep((started + (index + 1) * 1000L - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                check(app.foreground && !player.failed && !player.paused && !player.completed) { "PLAYBACK_INTERRUPTED" }
                val delta = engine.getPropertyDouble("avsync")
                if (delta != null && delta.isFinite()) {
                    peakDrift = maxOf(peakDrift, abs(delta))
                    driftCount++
                }
                if (index < 5) {
                    val status = screen.runOnUiThread { player.stats() }
                    samples.add("${input.bytesRead / 1024}:${status?.ahead}:${status?.rebufferMs}:${status?.bitrate}")
                }
                if ((index + 1) % 60 == 0) { pss.add(Debug.getPss()) }
            }
            val sample = screen.runOnUiThread { checkNotNull(player.stats()) }
            val advanced = player.seconds - first
            val position = engine.getPropertyDouble("time-pos")
            val audio = engine.getPropertyDouble("audio-pts")
            val drift = engine.getPropertyDouble("avsync")
            if (drift != null && drift.isFinite()) {
                peakDrift = maxOf(peakDrift, abs(drift))
            }
            val progress = if (position != null && startPosition != null) { position - startPosition } else { null }
            val size = rows[R.string.resolution]
            val codec = rows[R.string.video_codec]
            val end = engine.getPropertyDouble("demuxer-cache-time")
            val pausedAtLimit = engine.getPropertyBoolean("demuxer-cache-idle")
            val maxBytes = engine.getPropertyDouble("options/demuxer-max-bytes")?.toLong()
            val beforeSeek = requests.get()
            val beforeJump = input.bytesRead
            val seek = if ((sample.ahead ?: 0.0) * rate > 2.0) {
                screen.runOnUiThread { player.seek(player.seconds + 1) }
                val deadline = SystemClock.elapsedRealtime() + 4000L
                screen.waitUntil(8000) {
                    SystemClock.elapsedRealtime() >= deadline || screen.runOnUiThread { player.seekMs != null || player.failed }
                }
                player.seekMs ?: -1L
            } else { null }
            val matched = decoder.matches(sample.decoder)
            report("requested=${decoder.requested} matched=$matched size=$size codec=$codec source=${player.sourceHdr} gamma=${player.outputHdr} hw=${sample.decoder} " +
                "versionsMs=${resolved-start} issueMs=${issued-resolved} rangeMs=${input.rangeTimeMs} " +
                "readMs=${input.firstReadAt-issued} pictureMs=${shown.get()-issued} totalMs=${shown.get()-start} " +
                "readMiB=${beforeJump/1048576} ahead=${sample.ahead} prefill=$filled speed=$rate seconds=$seconds advanced=$advanced stalls=${sample.stalls} waitMs=${sample.rebufferMs} " +
                "end=$end idle=$pausedAtLimit maxBytes=$maxBytes " +
                "progress=$progress audio=$audio drift=$drift peakDrift=$peakDrift drops=${sample.decoderDrops}/${sample.outputDrops} pssKiB=$pss seekMs=$seek " +
                "seekKiB=${(input.bytesRead - beforeJump) / 1024} seekRequests=${requests.get() - beforeSeek} " +
                "sid=${player.subtitles.firstOrNull { it.selected }?.id} openedMs=${opened-issued} timeline=$samples ranges=$ranges")
            val passed = matched && (!prefill || (filled ?: 0.0) >= 5.0) &&
                driftCount == seconds && drift != null && drift.isFinite() && peakDrift <= 0.1 &&
                progress != null && progress.isFinite() && progress >= seconds * rate - 0.5 &&
                sample.firstFrameMs != null && advanced >= seconds * rate - 2 && sample.stalls == 0 &&
                !player.failed && !player.completed && seek != null && seek in 0L..300L
            return Result(shown.get() - start, passed)
        } finally {
            val released = CountDownLatch(1)
            screen.runOnUiThread {
                player.release { released.countDown() }
            }
            check(released.await(8, TimeUnit.SECONDS)) { "PLAYER_RELEASE_TIMEOUT" }
            screen.runOnUiThread { host.setContent {} }
            screen.waitForIdle()
            val history = host.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
            val cleanup = history.edit()
            history.all.keys.filter { it.endsWith(uri.toString()) }.forEach { cleanup.remove(it) }
            cleanup.apply()
        }
    }
}
