package dev.waveflow.android

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveHomeTest {
    /** 仅用户明确指定时在真机读取片架、图片与详情，不打印媒体内容，也不写观看进度。 */
    @Test
    fun savedLibraryHasHomeContent() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveHome") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WaveFlowApp
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(manager.activeNetwork)
        check(manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        withContext(Dispatchers.Main) {
            app.attach()
            try {
                val source = app.source
                withTimeout(16_000) {
                    while (source.catalog.feeds.isEmpty() || source.catalog.feeds.any { it.loading }) {
                        delay(80)
                    }
                }
                val movie = source.catalog.section("Movie").first()
                check(movie.feed.poster(movie.entry, true) != null)
                check(source.openTitle(movie))
                withTimeout(15_000) {
                    while (source.loading) {
                        delay(80)
                    }
                }
                val details = requireNotNull(source.editions)
                check(details.video.key == movie.entry.key)
                if (args.getString("readOriginal") == "true") {
                    val ready = CompletableDeferred<OnlineMovie>()
                    source.playHome(movie, null) { ready.complete(it) }
                    val stream = withTimeout(12_000) { ready.await() }
                    check(stream.network == network)
                    withContext(Dispatchers.IO) {
                        val input = OnlineFile(stream, WifiTransfer(app).openSession(network))
                        input.open(app).use { descriptor ->
                            val bytes = ByteArray(4096)
                            for (offset in listOf(0L, descriptor.statSize / 2)) {
                                check(Os.pread(descriptor.fileDescriptor, bytes, 0, bytes.size, offset) == bytes.size)
                            }
                        }
                    }
                }
                source.catalog.section("Series").firstOrNull()?.let { show ->
                    check(source.openTitle(show))
                    withTimeout(12_000) {
                        while (source.loading) {
                            delay(80)
                        }
                    }
                    val folder = requireNotNull(source.folder)
                    check(folder.episodes.isNotEmpty()) { "Series opened without episodes" }
                    check(source.libraryName.isNotBlank())
                }
            } finally {
                app.detach()
            }
        }
    }
}
