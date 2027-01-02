package dev.waveflow.android

import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import dev.waveflow.offline.PartialResponse
import dev.waveflow.offline.playbackRange
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Response
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.TransferRequest

internal const val STREAM_PROBE_BYTES = 64L * 1024

internal data class PlaybackOrigin(
    val owner: String, val entry: LibraryEntry, val version: Original, val season: String? = null,
    val seasonKey: String? = null, val following: LibraryEntry? = null, val trailer: Boolean = false,
    val versions: List<Original> = listOf(version), val fnos: Boolean = false,
)

internal data class ServerCaption(val index: Int, val name: String)

internal class OnlineMovie(
    val uri: Uri,
    val title: String,
    val resumeAt: Int,
    val network: Network,
    val request: TransferRequest,
    val origin: PlaybackOrigin? = null,
    val resolutionMs: Long? = null,
    val expectedBytes: Long? = origin?.version?.bytes,
)

/** 将原片的字节区间映射为只读文件，不把实际 URL、授权头或临时视频交给播放器。 */
internal class OnlineFile(private val movie: OnlineMovie, private val session: WifiSession, private val preview: Boolean = false) :
    ProxyFileDescriptorCallback(), Closeable {
    private val thread = HandlerThread("waveflow-stream")
    private val request = movie.request.originalRequest().build()
    private var currentRead: () -> Boolean = { true }
    fun supersede() = session.cancelRange()

    private var response: Response? = null
    private var remainingBudget = 6L * 1024 * 1024
    private var total: Long? = null
    private var tag: String? = null
    private var prefix: ByteArray? = null
    private var prefixSize = 0
    private var cursor = 0L
    private var limit = 0L
    private val stopped = CountDownLatch(1)
    private val meter = StreamMeter()
    var onRange: ((Long, Long, Long) -> Unit)? = null
    @Volatile private var original: OriginalStream? = null
    val resolutionMs get() = movie.resolutionMs
    var rangeTimeMs: Long? = null
        private set
    val playbackAddress get() = original?.address
    fun throughput(now: Long): Double? = meter.bytesPerSecond(now)
    @Volatile var firstReadAt = 0L
        private set
    @Volatile var bytesRead = 0L
        private set
    val origin get() = movie.origin
    val network get() = movie.network
    val serverCaptions = movie.request.captions.take(8).mapIndexed { index, caption ->
        val title = caption.title.filterNot(Char::isISOControl).trim().take(100)
        val language = caption.language.take(24)
        ServerCaption(index, title.takeUnless { it.lowercase() in setOf("", "ass", "srt", "vtt") } ?: language)
    }

    /** 只下载当前播放版本点选的字幕，独立连接不打断视频，断网或计费时不改用其他网络。 */
    suspend fun fetchCaption(app: WaveFlowApp, track: ServerCaption): File = withContext(Dispatchers.IO) {
        val transfer = WifiTransfer(app)
        if (transfer.downloadNetwork() != movie.network || interrupted || track !in serverCaptions) {
            throw DownloadError(R.string.network_changed)
        }
        val id = movie.uri.lastPathSegment ?: throw IOException()
        val captions = app.library.captions
        val saved = transfer.withDownload(movie.network) { client ->
            captions.fetch(id, movie.request, client, only = track.index)
        }
        if (saved != 1) {
            throw IOException()
        }
        captions.files(movie.uri).singleOrNull { it.name.startsWith("${track.index}.") } ?: throw IOException()
    }
    @Volatile var recoverable = false
        private set
    @Volatile var interrupted = false
        private set

    /** 只接受同一原片；长度变化或原有强版本标记不匹配时不沿用旧断点。 */
    fun matches(previous: OnlineFile): Boolean =
        movie.uri == previous.movie.uri && total != null && total == previous.total &&
            (previous.tag == null || previous.tag == tag)

    /** 预览独立读指针，只复用已认可的网络和原版本；不占播放器缓存，不追加蜂窝请求。 */
    fun previewFile(app: WaveFlowApp): OnlineFile? {
        val transfer = WifiTransfer(app)
        if (interrupted || transfer.streamNetwork() != movie.network) {
            return null
        }
        return OnlineFile(movie, transfer.openSession(movie.network), preview = true)
    }

    fun preparePlayback() {
        check(!preview && original == null)
        try {
            val started = SystemClock.elapsedRealtime()
            retrying { load(0, probe = true) }
            rangeTimeMs = SystemClock.elapsedRealtime() - started
            val relay = OriginalStream(this)
            original = relay
            if (stopped.count == 0L) {
                throw IOException()
            }
            relay.start()
        } catch (failure: Exception) {
            onRelease()
            throw failure
        }
    }

    /** 首段必须支持随机读取；不支持区间的服务不回退到下载整片。 */
    fun open(context: Context): ParcelFileDescriptor {
        try {
            retrying { load(0) }
            thread.start()
            return context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, this, Handler(thread.looper),
            )
        } catch (failure: Exception) {
            onRelease()
            throw failure
        }
    }

    /** 顺序读取复用同一响应，跳转时关闭旧响应并校验新范围及文件版本。 */
    private fun load(start: Long, probe: Boolean = false) {
        response?.close()
        response = null
        val remaining = (total ?: Long.MAX_VALUE) - start
        if (preview && remainingBudget <= 0) {
            throw IOException()
        }
        val chunk = when {
            preview -> minOf(remainingBudget, 512L * 1024)
            probe -> STREAM_PROBE_BYTES
            start == 0L && (movie.expectedBytes ?: 0L) >= 512L * 1024 * 1024 -> 8L * 1024 * 1024
            start > 0 && start == limit && remaining >= 16L * 1024 * 1024 -> 16L * 1024 * 1024
            start > 0 && start == limit -> 8L * 1024 * 1024
            else -> 2L * 1024 * 1024
        }
        val last = start + minOf(remaining, chunk) - 1
        val builder = request.newBuilder().header("Range", "bytes=$start-$last")
        tag?.let { builder.header("If-Range", it) }
        val started = SystemClock.elapsedRealtime()
        val next = session.openRange(builder.build(), currentRead)
        try {
            if (next.code == 408 || next.code in 502..504) {
                throw IOException()
            }
            if (!next.isSuccessful) {
                throw DownloadError(R.string.network_failed)
            }
            val body = next.body ?: throw IOException()
            val mime = body.contentType()
            if (mime?.type == "text" || mime?.subtype == "json") {
                throw DownloadError(R.string.stream_unavailable)
            }
            val range = PartialResponse(
                next.code, next.header("Content-Range"), body.contentLength(),
                next.header("ETag"), next.header("Content-Encoding"),
            ).playbackRange(start, last, total, tag) ?: throw DownloadError(R.string.stream_unavailable)
            if (preview) {
                remainingBudget -= range.last - start + 1
            }
            total = range.total
            tag = range.strongTag
            limit = range.last + 1
            cursor = start
            response = next
            onRange?.invoke(start, range.last, SystemClock.elapsedRealtime() - started)
        } finally {
            if (response !== next) {
                next.close()
            }
        }
    }

    /** 文件长度以服务端首段的 Content-Range 为准，允许超过 2 GiB。 */
    override fun onGetSize(): Long = checkNotNull(total)

    /** 读取当前区间的一部分，正常文件尾之前的空响应视为中断。 */
    private fun readChunk(position: Long, data: ByteArray, offset: Int, size: Int): Int {
        if (response == null || position != cursor || cursor >= limit) {
            load(position)
        }
        val stream = response?.body?.source() ?: throw IOException()
        val count = stream.read(data, offset, minOf(size.toLong(), limit - cursor).toInt())
        if (count <= 0) {
            throw IOException()
        }
        return count
    }

    private inline fun <Result> retrying(read: () -> Result): Result {
        var retries = 0
        while (true) {
            if (stopped.count == 0L || !currentRead()) {
                throw IOException()
            }
            try {
                return read()
            } catch (failure: IOException) {
                if (!currentRead() || retries >= 2 || preview || failure is DownloadError || failure is SSLException) {
                    throw failure
                }
                response?.close()
                response = null
                if (stopped.await(if (retries == 0) { 80L } else { 300L }, TimeUnit.MILLISECONDS)) {
                    throw failure
                }
                retries++
            }
        }
    }

    fun relayRead(offset: Long, size: Int, data: ByteArray, current: () -> Boolean): Int {
        val cached = prefix
        if (cached != null && offset >= 0L && offset < prefixSize && !interrupted && current() && stopped.count > 0L) {
            val first = offset.toInt()
            val length = minOf(size, prefixSize - first)
            cached.copyInto(data, 0, first, first + length)
            return length
        }
        currentRead = current
        try {
            return onRead(offset, size, data)
        } finally {
            if (!current()) {
                response?.close()
                response = null
            }
            currentRead = { true }
        }
    }

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (interrupted) {
            throw ErrnoException("read", OsConstants.EIO)
        }
        if (offset >= onGetSize()) {
            return 0
        }
        var copied = 0
        val required = minOf(size.toLong(), onGetSize() - offset).toInt()
        val start = SystemClock.elapsedRealtimeNanos()
        try {
            while (copied < required) {
                val position = offset + copied
                val count = retrying { readChunk(position, data, copied, required - copied) }
                if (firstReadAt == 0L) {
                    firstReadAt = SystemClock.elapsedRealtime()
                }
                cursor += count
                copied += count
                if (original != null && (copied >= 32 * 1024 || cursor == limit)) { break }
            }
            if (original != null && offset == prefixSize.toLong() && offset < STREAM_PROBE_BYTES) {
                val cached = prefix ?: ByteArray(STREAM_PROBE_BYTES.toInt()).also { prefix = it }
                val length = minOf(copied, cached.size - prefixSize)
                data.copyInto(cached, prefixSize, 0, length)
                prefixSize += length
            }
            bytesRead += copied
            if (!preview) {
                meter.add(copied, SystemClock.elapsedRealtimeNanos() - start, SystemClock.elapsedRealtime())
            }
            return copied
        } catch (failure: IOException) {
            if (currentRead()) {
                recoverable = failure !is SSLException &&
                    (failure !is DownloadError || failure.label == R.string.network_changed)
                interrupted = true
            }
            throw ErrnoException("read", OsConstants.EIO, failure)
        }
    }

    /** 先中止阻塞中的请求，避免关闭播放器时等待网络超时。 */
    override fun close() {
        stopped.countDown()
        original?.close()
        session.close()
    }

    /** 系统释放最后一个文件引用后，在读取线程上回收响应和消息循环。 */
    override fun onRelease() {
        close()
        response?.close()
        response = null
        if (thread.isAlive) {
            thread.quitSafely()
        }
    }
}
