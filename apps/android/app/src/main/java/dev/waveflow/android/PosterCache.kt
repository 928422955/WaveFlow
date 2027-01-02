package dev.waveflow.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import android.util.LruCache
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

private const val DISK_LIMIT = 64L * 1024 * 1024
private const val MAX_POSTER_BYTES = 4L * 1024 * 1024

internal class PosterCache(private val transport: WifiTransfer, cacheDir: File) {
    val unmeteredRoute get() = runCatching { transport.streamNetwork() }.getOrNull()
    private val directory = File(cacheDir, "shelf-art")
    private val diskLock = Any()
    private var storedBytes: Long? = null
    @Volatile private var generation = 0L
    private val slots = List(8) { Mutex() }
    private val images = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        /** 按真实像素占用淘汰，限制在大目录内滚动时的内存。 */
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    /** 详情首帧只查内存，优先横图，没有时沿用刚点击的海报。 */
    fun peek(owner: String, entry: LibraryEntry): Bitmap? {
        if (entry.backdropTag.isNotBlank()) {
            images.get(downloadId(owner, entry.key, "wide:${entry.backdropTag}"))?.let { return it }
        }
        return images.get(downloadId(owner, entry.key, entry.coverTag))
    }

    /** 只查内存中的字标位图，供标题首帧同步命中而不触发磁盘或网络读取。 */
    fun peekLogo(owner: String, item: String, tag: String): Bitmap? =
        images.get(downloadId(owner, item, "wide:$tag"))

    val allocatedBytes get() = images.size().toLong()

    /** 仅统计首页在线图片，不包含下载副本的封面与视频。 */
    fun diskBytes(): Long = directory.listFiles().orEmpty().sumOf { it.length() }

    /** 图片版本参与键值；旧图按写入时间淘汰，不缓存原片地址或授权信息。 */
    private fun persist(file: File, data: ByteArray, started: Long) {
        synchronized(diskLock) {
            if (started != generation) {
                return
            }
            try {
                directory.mkdirs()
                val before = storedBytes ?: diskBytes()
                val previous = file.length()
                val part = File.createTempFile("cover-", ".tmp", directory)
                try {
                    part.writeBytes(data)
                    if (!part.renameTo(file)) {
                        return
                    }
                } finally {
                    part.delete()
                }
                var size = before - previous + data.size
                if (size > DISK_LIMIT) {
                    val files = directory.listFiles().orEmpty()
                    size = files.sumOf { it.length() }
                    for (old in files.sortedBy { it.lastModified() }) {
                        if (size <= DISK_LIMIT * 3 / 4) {
                            break
                        }
                        val bytes = old.length()
                        if (old.delete()) {
                            size -= bytes
                        }
                    }
                }
                storedBytes = size
            } catch (_: IOException) {
                return
            }
        }
    }

    /** 删除账号或清理缓存时只移除对应的在线图片。 */
    fun removeAccount(account: String? = null): Long = synchronized(diskLock) {
        generation++
        images.evictAll()
        storedBytes = null
        var removed = 0L
        for (file in directory.listFiles().orEmpty()) {
            if (account == null || file.name.startsWith("$account-")) {
                val size = file.length()
                if (file.delete()) {
                    removed += size
                }
            }
        }
        removed
    }

    /** 复用同一账号、条目和图片版本；同键串行，切换来源后不可命中旧图。 */
    suspend fun get(
        connection: MediaLibrary,
        owner: String,
        item: String,
        tag: String,
        required: Network? = null,
        wide: Boolean = false,
        account: String? = null,
    ): Bitmap? {
        if (tag.isBlank()) {
            return null
        }
        val key = downloadId(owner, item, if (wide) { "wide:$tag" } else { tag })
        return cachedImage(key, account, wide) {
            val request = try {
                connection.poster(item, tag, wide)
            } catch (_: MediaException) {
                return@cachedImage null
            } catch (_: IllegalStateException) {
                return@cachedImage null
            }
            val builder = Request.Builder().url(request.address)
            for ((name, value) in request.headers) {
                builder.header(name, value)
            }
            fetch(builder.build(), required)
        }
    }

    /** 限制压缩图片的响应大小，传输和解码均在后台执行。 */
    private suspend fun fetch(request: Request, required: Network?): ByteArray? =
        transport.execute(required ?: transport.currentNetwork(), request) { response ->
            val body = response.body ?: return@execute null
            if (response.code != 200 || body.contentLength() > MAX_POSTER_BYTES ||
                body.source().request(MAX_POSTER_BYTES + 1)
            ) {
                return@execute null
            }
            body.bytes()
        }

    /** 所有海报和字标共用容量限制，先读缓存再构造请求。 */
    private suspend fun cachedImage(key: String, account: String?, wide: Boolean, load: suspend () -> ByteArray?): Bitmap? {
        val started = generation
        images.get(key)?.let { return it }
        return slots[Math.floorMod(key.hashCode(), slots.size)].withLock {
            images.get(key)?.let { return@withLock it }
            val file = account?.let { File(directory, "$it-$key") }
            if (file != null) {
                val cached = withContext(Dispatchers.IO) {
                    try {
                        if (file.length() in 1..MAX_POSTER_BYTES) { decode(file.readBytes(), wide) } else { null }
                    } catch (_: IOException) {
                        null
                    }
                }
                if (cached != null && generation == started) {
                    images.put(key, cached)
                    return@withLock cached
                }
            }
            val result = withTimeoutOrNull(6000) {
                withContext(Dispatchers.IO) {
                    try {
                        val bytes = load() ?: return@withContext null
                        val bitmap = decode(bytes, wide)
                        if (file != null && bitmap != null) {
                            persist(file, bytes, started)
                        }
                        bitmap
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    }
                }
            }
            if (result != null && generation == started) {
                images.put(key, result)
            }
            result
        }
    }

    /** 先看尺寸和真实编码，再以接近海报展示宽度采样，拒绝超大图和非图片。 */
    private fun decode(bytes: ByteArray, wide: Boolean): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/jpeg", "image/png", "image/webp") ||
            options.outWidth !in 1..8192 || options.outHeight !in 1..8192
        ) {
            return null
        }
        options.inJustDecodeBounds = false
        val width = if (wide) { 1440 } else { 512 }
        while (options.outWidth / options.inSampleSize.coerceAtLeast(1) > width ||
            options.outHeight / options.inSampleSize.coerceAtLeast(1) > 1080
        ) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.also { it.prepareToDraw() }
    }

    /** 主动断开后丢弃当前浏览缓存，已下载的封面保存在独立目录。 */
    fun clear() {
        images.evictAll()
    }
}
