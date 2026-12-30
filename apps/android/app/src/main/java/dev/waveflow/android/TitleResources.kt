package dev.waveflow.android

import android.graphics.Bitmap
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary

private const val LOGO_TTL_MS = 7L * 24 * 60 * 60 * 1000
private const val MISS_TTL_MS = 10L * 60 * 1000
private const val RETRY_MS = 15L * 1000
private const val LOOKUP_TIMEOUT_MS = 15L * 1000

/** 首帧同步查到的字标状态；Loading 表示尚未确认，不能先回退普通片名。 */
internal sealed interface TitlePeek {
    data object Loading : TitlePeek
    data object Absent : TitlePeek
    data class Ready(val bitmap: Bitmap) : TitlePeek
}

/** 字标标签先走内存和 SQLite，只有缺失或过期才访问当前媒体库。 */
internal class TitleResources(private val posters: PosterCache, private val cache: HomeCache) {
    private data class CachedTag(val updated: Long, val tag: String?, val retry: Boolean = false) {
        /** 判断缓存是否仍在有效期内，网络失败后的短退避也按同一入口处理。 */
        fun fresh(now: Long): Boolean {
            if (updated > now) {
                return false
            }
            val elapsed = now - updated
            if (retry) {
                return elapsed < RETRY_MS
            }
            return elapsed < if (tag == null) { MISS_TTL_MS } else { LOGO_TTL_MS }
        }
    }

    private val tags = LruCache<String, CachedTag>(512)
    private val slots = List(16) { Mutex() }

    /** 同一账号和作品只生成一个不透明缓存键，避免内存键和 SQLite 键不一致。 */
    private fun cacheKey(scope: String, item: String): String = downloadId(scope, item, "logo")

    /** 读取可见作品的字标标签；缓存命中不联网，超时和网络错误只短暂退避。 */
    private suspend fun lookup(library: MediaLibrary, owner: String, account: String?, item: String): String? {
        val scope = account ?: owner
        val key = cacheKey(scope, item)
        val now = System.currentTimeMillis()
        val memory = tags.get(key)
        if (memory != null && memory.fresh(now)) {
            return memory.tag
        }
        var fallback = memory?.tag
        account?.let { cache.readLogo(it, item) }?.let { saved ->
            val savedAt = System.currentTimeMillis()
            if (CachedTag(saved.updated, saved.tag).fresh(savedAt)) {
                tags.put(key, CachedTag(saved.updated, saved.tag))
                return saved.tag
            }
            if (saved.tag != null) {
                fallback = saved.tag
            }
        }
        val slot = slots[Math.floorMod(key.hashCode(), slots.size)]
        return slot.withLock {
            val lockedNow = System.currentTimeMillis()
            val locked = tags.get(key)
            if (locked != null && locked.fresh(lockedNow)) {
                return@withLock locked.tag
            }
            if (locked?.tag != null) {
                fallback = locked.tag
            }
            var completed = false
            var tag: String? = null
            try {
                tag = withTimeout(LOOKUP_TIMEOUT_MS) { library.logoTag(item) }
                completed = true
            } catch (_: TimeoutCancellationException) {
            } catch (_: MediaException) {
            } catch (_: IllegalStateException) {
            } catch (error: CancellationException) {
                throw error
            }
            if (!completed) {
                tags.put(key, CachedTag(System.currentTimeMillis(), fallback, retry = true))
                return@withLock fallback
            }
            if (account != null) {
                cache.saveLogo(account, item, tag)
            }
            tags.put(key, CachedTag(System.currentTimeMillis(), tag))
            tag
        }
    }

    /** 沿当前账号取字标，优先复用持久化标签和磁盘图片，失败回退到片名文字。 */
    suspend fun load(library: MediaLibrary, owner: String, account: String?, item: String, tag: String?): Bitmap? {
        val scope = account ?: owner
        val version = tag ?: lookup(library, owner, account, item)
        if (version == null) {
            return null
        }
        if (tag != null) {
            val key = cacheKey(scope, item)
            if (tags.get(key)?.tag != tag) {
                tags.put(key, CachedTag(System.currentTimeMillis(), tag))
                if (account != null) {
                    cache.saveLogo(account, item, tag)
                }
            }
        }
        val diskAccount = account.takeUnless { version == "~" }
        return posters.get(library, owner, "logo:" + item, version, wide = true, account = diskAccount)
    }

    /** 同步读取内存中的字标标签与位图，供首帧直接显示，不触发磁盘或网络读取。 */
    fun peek(owner: String, account: String?, item: String): TitlePeek {
        val scope = account ?: owner
        val cached = tags.get(cacheKey(scope, item)) ?: return TitlePeek.Loading
        if (!cached.fresh(System.currentTimeMillis())) {
            return TitlePeek.Loading
        }
        val tag = cached.tag ?: return TitlePeek.Absent
        val bitmap = posters.peekLogo(owner, "logo:" + item, tag) ?: return TitlePeek.Loading
        return TitlePeek.Ready(bitmap)
    }

    /** 清空内存字标标签，切换或删除账号时由外部同时清理 SQLite 与磁盘。 */
    fun clear() {
        tags.evictAll()
    }
}
