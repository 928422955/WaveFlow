package dev.waveflow.android

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.LibraryEntry

internal class SourceArtwork(
    private val source: MediaSource,
    private val homeCache: HomeCache,
) {
    private val posters get() = source.posters
    private val titleResources get() = source.titleResources
    private val owner get() = source.owner
    private val session get() = source.session
    private val activeServer get() = source.activeServer
    private val offline get() = source.offline
    private val posterJobs = mutableSetOf<Job>()

    fun cancel() {
        posterJobs.toList().forEach { it.cancel() }
    }

    /** 清空在线图片与字标标签，保留片架快照、下载文件和本机记录。 */
    suspend fun clearArtworkCache(): Long {
        titleResources.clear()
        homeCache.removeLogos()
        return withContext(Dispatchers.IO) {
            val removed = posters.allocatedBytes + posters.removeAccount()
            posters.clear()
            removed
        }
    }

    /** 只从当前账号的内存缓存取图，不因路由切换借用其他账号的封面。 */
    fun previewArt(entry: LibraryEntry, pending: HomeTitle?): Bitmap? {
        val identity = if (pending != null) { pending.feed.owner } else { owner }
        if (identity == null) {
            return null
        }
        return posters.peek(identity, entry)
    }

    /** 横幅不可用时回退到竖版封面。 */
    suspend fun poster(entry: LibraryEntry, wide: Boolean = false): Bitmap? {
        if (wide && entry.backdropTag.isNotBlank()) {
            artwork(entry.key, entry.backdropTag, true)?.let { return it }
        }
        return artwork(entry.key, entry.coverTag)
    }

    /** 字标按当前详情或首页片架的账号取图，只使用媒体库提供的字标。 */
    suspend fun titleImage(entry: LibraryEntry, tag: String?, feed: ServerFeed?): Bitmap? {
        if (offline || (!entry.key.startsWith("video:") && !entry.key.startsWith("series:"))) {
            return null
        }
        val connection = if (feed == null) { session } else { feed.connection }
        val identity = if (feed == null) { owner } else { feed.owner }
        val account = if (feed == null) { activeServer?.id } else { feed.server?.id }
        if (connection == null || identity == null) {
            return null
        }
        return titleResources.load(connection, identity, account, entry.key, tag)
    }

    /** 同步查看内存中的字标缓存，供首帧直接显示而不先露出普通片名。 */
    fun titlePeek(owner: String, account: String?, entry: LibraryEntry): TitlePeek {
        if (offline || (!entry.key.startsWith("video:") && !entry.key.startsWith("series:"))) {
            return TitlePeek.Absent
        }
        return titleResources.peek(owner, account, entry.key)
    }

    /** 人物与剧照共用当前会话的图片缓存，切换来源时取消加载。 */
    suspend fun artwork(key: String, tag: String, wide: Boolean = false): Bitmap? {
        if (offline) {
            return null
        }
        val connection = session ?: return null
        val identity = owner ?: return null
        return coroutineScope {
            val job = coroutineContext.job
            posterJobs.add(job)
            try {
                posters.get(connection, identity, key, tag, wide = wide)
            } finally {
                posterJobs.remove(job)
            }
        }
    }
}
