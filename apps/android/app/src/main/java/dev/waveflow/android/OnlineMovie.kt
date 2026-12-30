package dev.waveflow.android

import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import dev.waveflow.offline.PartialResponse
import dev.waveflow.offline.playbackRange
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Response
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.TransferRequest

internal data class PlaybackOrigin(val owner: String, val entry: LibraryEntry, val version: Original, val season: String? = null)

internal data class ServerCaption(val index: Int, val name: String)

internal class OnlineMovie(
    val uri: Uri,
    val title: String,
    val resumeAt: Int,
    val network: Network,
    val request: TransferRequest,
    val origin: PlaybackOrigin? = null,
)

/** 将原片的字节区间映射为只读文件，不把实际 URL、授权头或临时视频交给播放器。 */
internal class OnlineFile(private val movie: OnlineMovie, private val session: WifiSession, private val preview: Boolean = false) :
    ProxyFileDescriptorCallback(), Closeable {
    private val thread = HandlerThread("waveflow-stream")
    private val request = movie.request.originalRequest().build()
    private var response: Response? = null
    private var remainingBudget = 6L * 1024 * 1024
    private var total: Long? = null
    private var tag: String? = null
    private var cursor = 0L
    private var limit = 0L
    val origin get() = movie.origin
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

    /** 首段必须支持随机读取；不支持区间的服务不回退到下载整片。 */
    fun open(context: Context): ParcelFileDescriptor {
        try {
            load(0)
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
    private fun load(start: Long) {
        response?.close()
        response = null
        val remaining = (total ?: Long.MAX_VALUE) - start
        if (preview && remainingBudget <= 0) {
            throw IOException()
        }
        val chunk = if (preview) { minOf(remainingBudget, 512L * 1024) } else { 2L * 1024 * 1024 }
        val last = start + minOf(remaining, chunk) - 1
        val builder = request.newBuilder().header("Range", "bytes=$start-$last")
        tag?.let { builder.header("If-Range", it) }
        val next = session.openRange(builder.build())
        try {
            if (!next.isSuccessful) {
                throw IOException()
            }
            val body = next.body ?: throw IOException()
            val mime = body.contentType()
            if (mime?.type == "text" || mime?.subtype == "json") {
                throw IOException()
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
        } finally {
            if (response !== next) {
                next.close()
            }
        }
    }

    /** 文件长度以服务端首段的 Content-Range 为准，允许超过 2 GiB。 */
    override fun onGetSize(): Long = checkNotNull(total)

    /** 正常文件尾才返回零；断网、过期或截断一律上报读取失败，不标记为看完。 */
    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (offset >= onGetSize()) {
            return 0
        }
        var copied = 0
        val required = minOf(size.toLong(), onGetSize() - offset).toInt()
        try {
            while (copied < required) {
                val position = offset + copied
                if (position != cursor || cursor >= limit) {
                    load(position)
                }
                val stream = response?.body?.byteStream() ?: throw IOException()
                val count = stream.read(data, copied, minOf((required - copied).toLong(), limit - cursor).toInt())
                if (count <= 0) {
                    throw IOException()
                }
                cursor += count
                copied += count
            }
            return copied
        } catch (failure: IOException) {
            interrupted = true
            throw ErrnoException("read", OsConstants.EIO, failure)
        }
    }

    /** 先中止阻塞中的请求，避免关闭播放器时等待网络超时。 */
    override fun close() {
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
