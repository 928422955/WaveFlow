package dev.waveflow.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import android.util.LruCache
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

private const val MAX_POSTER_BYTES = 4L * 1024 * 1024

internal class PosterCache(private val transport: WifiTransfer) {
    private val slots = List(3) { Mutex() }
    private val images = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        /** 按真实像素占用淘汰，限制在大目录内滚动时的内存。 */
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    val allocatedBytes get() = images.size().toLong()

    /** 复用同一账号、条目和图片版本；同键串行，切换来源后不可命中旧图。 */
    suspend fun get(
        connection: MediaLibrary,
        owner: String,
        item: String,
        tag: String,
        required: Network? = null,
        wide: Boolean = false,
    ): Bitmap? {
        if (tag.isBlank()) {
            return null
        }
        val key = downloadId(owner, item, if (wide) { "wide:$tag" } else { tag })
        images.get(key)?.let { return it }
        return slots[Math.floorMod(key.hashCode(), slots.size)].withLock {
            images.get(key)?.let { return@withLock it }
            val request = try {
                connection.poster(item, tag, wide)
            } catch (_: MediaException) {
                return@withLock null
            } catch (_: IllegalStateException) {
                return@withLock null
            }
            val result = withTimeoutOrNull(6000) {
                withContext(Dispatchers.IO) {
                    try {
                        val network = required ?: transport.currentNetwork()
                        val builder = Request.Builder().url(request.address)
                        for ((name, value) in request.headers) {
                            builder.header(name, value)
                        }
                        transport.execute(network, builder.build()) { response ->
                            val body = response.body ?: return@execute null
                            if (response.code != 200 || body.contentLength() > MAX_POSTER_BYTES ||
                                body.source().request(MAX_POSTER_BYTES + 1)
                            ) {
                                return@execute null
                            }
                            decode(body.bytes(), wide)
                        }
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    }
                }
            }
            if (result != null) {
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
        val width = if (wide) { 1600 } else { 720 }
        while (options.outWidth / options.inSampleSize.coerceAtLeast(1) > width ||
            options.outHeight / options.inSampleSize.coerceAtLeast(1) > 1080
        ) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** 主动断开后丢弃当前浏览缓存，已下载的封面保存在独立目录。 */
    fun clear() {
        images.evictAll()
    }
}
