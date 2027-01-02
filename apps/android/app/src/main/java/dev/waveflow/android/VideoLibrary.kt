package dev.waveflow.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.LocalWatch
import uniffi.waveflow_mobile.Original

internal data class PendingWatch(val uri: Uri, val revision: Long, val watch: LocalWatch?)
internal data class CopyKey(val id: String, val item: String, val version: String)
internal data class CopyCheck(
    val issue: Int? = null, val tracks: Int = 0, val missingCaptions: Boolean = false, val invalidCaptions: Boolean = false,
) {
    val needsAttention get() = issue != null || missingCaptions || invalidCaptions
}

internal data class EpisodeState(
    val entry: LibraryEntry,
    val copy: Video?,
    val played: Long,
    val finished: Boolean,
    val position: Int,
    val duration: Int,
)

internal data class Video(
    val uri: Uri,
    val title: String,
    val added: Long,
    val played: Long,
    val duration: Int,
    val position: Int,
    val favorite: Boolean,
    val cover: File,
    val downloaded: Boolean,
    val episode: Episode?,
    val info: MovieInfo,
    val poster: File,
    val bytes: Long = 0,
    val resolution: String = "",
    val finished: Boolean = false,
)

internal class VideoLibrary(context: Context) {
    private val resolver = context.contentResolver
    private val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    private val covers = File(context.filesDir, "covers")
    private val downloads = File(context.filesDir, "downloads")

    /** 同一原片在线播放和下载后共用本机断点；仅生成标识，不会创建或打开文件。 */
    fun copyUri(id: String): Uri = Uri.fromFile(File(downloads, id))

    /** 保存同一账号最后解析的版本键，在线断点仍只读播放器实际写入的记录。 */
    fun noteVersion(owner: String, item: String, version: String) {
        history.edit { putString(downloadId(owner, item, "last-version"), version) }
    }

    /** 仅消费新获取的同版本快照。待提交、手动模式下的旧断点和没有基线的原片不被远端覆盖。 */
    @Synchronized
    fun acceptProgress(owner: String, item: String, version: Original, finished: Boolean): Uri? {
        val baseline = version.baseline ?: return null
        val uri = copyUri(downloadId(owner, item, version.id))
        val key = uri.toString()
        if (!history.contains(key) || history.getLong("revision:$uri", 0) != history.getLong("synced:$uri", 0) ||
            !history.contains("baseline:$uri") || history.getString("baseline:$uri", null) == baseline ||
            (version.resumeAt == 0 && !finished)
        ) {
            return null
        }
        history.edit {
            putString("baseline:$uri", baseline)
            putInt(key, version.resumeAt)
            putBoolean("finished:$uri", finished)
        }
        return uri
    }

    /** 同一原片共用一份修订号；只有认证的媒体原片才登记在线队列，不保存播放地址。 */
    @Synchronized
    fun recordProgress(uri: Uri, position: Int, duration: Int, finished: Boolean, origin: PlaybackOrigin?, online: Boolean) {
        val key = uri.toString()
        if (history.getInt(key, -1) == position && history.getBoolean("finished:$uri", false) == finished) {
            return
        }
        history.edit {
            putInt(key, position)
            putLong("played:$key", System.currentTimeMillis())
            putBoolean("finished:$uri", finished)
            if (uri.scheme != "file" || duration <= 0) {
                return@edit
            }
            putInt("duration:$uri", duration)
            val revision = history.getLong("revision:$uri", 0)
            if (online) {
                val stream = origin ?: return@edit
                val version = stream.version
                if (version.baseline == null || uri != copyUri(downloadId(stream.owner, stream.entry.key, version.id))) {
                    return@edit
                }
                if (!history.contains("item:$uri")) {
                    putString("item:$uri", stream.entry.key)
                    putString("version:$uri", version.id)
                }
                if (revision == 0L && !history.contains("baseline:$uri")) {
                    putString("baseline:$uri", version.baseline)
                }
                val streams = history.getStringSet("stream-queue", null).orEmpty()
                if (key !in streams) {
                    putStringSet("stream-queue", streams + key)
                }
            }
            putLong("revision:$uri", revision + 1)
        }
    }

    /** 本机实际观看记录优先于服务器快照；未播放过的副本不覆盖在线断点。 */
    fun episodeState(owner: String, entry: LibraryEntry, copy: Video?, selected: String? = null): EpisodeState {
        val version = selected ?: history.getString(downloadId(owner, entry.key, "last-version"), entry.version)
        val uri = copy?.uri ?: version?.let { copyUri(downloadId(owner, entry.key, it)) }
        val played = uri?.let { history.getLong("played:$it", 0L) } ?: 0L
        val local = played > 0
        val finished = if (local) { history.getBoolean("finished:$uri", false) } else { entry.finished }
        val position = if (local) { history.getInt(uri.toString(), 0) } else { entry.position }
        val duration = if (local) { history.getInt("duration:$uri", 0) } else { 0 }
        return EpisodeState(entry, copy, played, finished, position, duration.takeIf { it > 0 } ?: (entry.minutes * 60))
    }

    val captions = LocalCaptions(context)

    /** 已登记的副本按入库时的真实字节数核对，旧索引仅兼容非空文件。 */
    fun hasCopy(file: File): Boolean {
        val key = Uri.fromFile(file).toString()
        if (key !in history.getStringSet("videos", emptySet()).orEmpty() || !file.isFile) {
            return false
        }
        return validSize(key, file.length()) && validSample(key, file)
    }

    private fun validSample(key: String, file: File): Boolean {
        val saved = history.getLong("sample:$key", -1)
        if (saved < 0L) {
            return true
        }
        return try {
            sampleCopy(file) == saved
        } catch (_: IOException) {
            false
        }
    }

    fun repairTask(video: Video): Download? {
        val key = video.uri.toString()
        val id = video.uri.lastPathSegment ?: return null
        if (!video.downloaded || video.uri != copyUri(id)) {
            return null
        }
        val item = history.getString("item:$key", null) ?: return null
        val version = history.getString("version:$key", null) ?: return null
        val original = Original(version, history.getString("edition:$key", null) ?: video.title,
            history.getString("baseline:$key", null), video.position, video.bytes.takeIf { it > 0L }, history.chapters(key))
        return Download(id, item, video.title, original, episode = video.episode, info = video.info,
            account = history.getString("account:$key", null), repair = true)
    }

    /** 播放前核对已经打开的描述符，避免截断的影片被误记为自然完播。 */
    fun validSize(key: String, actual: Long): Boolean =
        actual > 0 && history.getLong("length:$key", actual) == actual

    /** 仅在后台核对私有副本能否打开及长度是否一致，不解码视频或探测网络。 */
    fun inspect(video: Video, verifyCaptions: Boolean = false): CopyCheck {
        val unavailable = CopyCheck(R.string.copy_unavailable)
        if (!video.downloaded || video.uri.scheme != "file") {
            return unavailable
        }
        val file = File(video.uri.path ?: return unavailable)
        return try {
            if (file.canonicalFile.parentFile != downloads.canonicalFile || !file.isFile) {
                return unavailable
            }
            file.inputStream().use { input ->
                if (!validSize(video.uri.toString(), input.channel.size())) {
                    return CopyCheck(R.string.copy_size_changed)
                }
                if (input.read() < 0) {
                    return unavailable
                }
            }
            if (!validSample(video.uri.toString(), file)) {
                return CopyCheck(R.string.copy_damaged)
            }
            val files = if (verifyCaptions) { captions.inspectionFiles(video.uri) } else { captions.files(video.uri) }
            val damaged = if (verifyCaptions) { files.count(captions::invalid) } else { 0 }
            CopyCheck(tracks = files.size - damaged, missingCaptions = captions.missing(file.name, files),
                invalidCaptions = damaged > 0)
        } catch (_: IOException) {
            unavailable
        } catch (_: SecurityException) {
            unavailable
        }
    }

    /** 读取已获授权的本地索引，旧版单条历史在首次打开时保留，不主动探测文件。 */
    fun videos(): List<Video> {
        val previous = history.getString("uri", null)
        val keys = history.getStringSet("videos", null) ?: setOfNotNull(previous)
        return keys.map { key ->
            val title = history.getString("name:$key", null)
                ?: history.getString("title", null).orEmpty()
            Video(
                uri = key.toUri(),
                title = title,
                added = history.getLong("added:$key", 0),
                played = history.getLong("played:$key", 0),
                duration = history.getInt("duration:$key", 0),
                position = history.getInt(key, 0),
                finished = history.getBoolean("finished:$key", false),
                favorite = history.getBoolean("favorite:$key", false),
                cover = cover(key),
                downloaded = key.startsWith("file:"),
                episode = history.episode(key),
                info = history.info(key),
                poster = poster(key),
                bytes = history.getLong("length:$key", history.getLong("local-size:$key", 0)),
                resolution = history.getString("resolution:$key", null).orEmpty(),
            )
        }.sortedByDescending { it.added }
    }

    /** 退出播放只取本片时钟，保留片库已经更新的封面、收藏与下载信息。 */
    fun playbackSnapshot(video: Video): Video {
        val key = video.uri.toString()
        return video.copy(
            played = history.getLong("played:$key", video.played),
            duration = history.getInt("duration:$key", video.duration),
            position = history.getInt(key, video.position),
            finished = history.getBoolean("finished:$key", false),
        )
    }

    /** 以稳定本地文件名保存封面，不使用片名构造路径。 */
    private fun cover(key: String): File = File(covers, "${UUID.nameUUIDFromBytes(key.toByteArray())}.jpg")

    /** 竖版海报和横向取帧分开保存，首页继续使用影片画面。 */
    private fun poster(key: String): File = File(covers, "${UUID.nameUUIDFromBytes(key.toByteArray())}.poster.jpg")

    /** 原片优先，海报写入失败时仍可使用本地取帧。 */
    private fun storePoster(uri: Uri, image: Bitmap) {
        val target = poster(uri.toString())
        val temp = File(covers, "${target.name}.part")
        try {
            covers.mkdirs()
            val saved = temp.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (saved) {
                temp.renameTo(target)
            }
        } catch (_: IOException) {
            return
        } finally {
            temp.delete()
        }
    }

    /** 仅登记持久授权成功的本机文档，不复制或修改用户原片。 */
    suspend fun register(uri: Uri, fallback: String) = withContext(Dispatchers.IO) {
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(0)
            } else {
                null
            }
        } ?: fallback
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        remember(uri, name)
    }

    /** 原片完成校验并重命名后才入库，与系统选择器文档共用播放入口。 */
    suspend fun downloaded(file: File, task: Download, poster: Bitmap? = null) {
        val uri = Uri.fromFile(file)
        capture(uri)
        withContext(Dispatchers.IO) {
            val bytes = file.length()
            if (!file.isFile || bytes <= 0L) {
                throw IOException()
            }
            if (poster != null) {
                storePoster(uri, poster)
            }
            remember(uri, task.title, task, bytes)
        }
    }

    /** 旧版单条记录并入新索引，重复登记同一文件不重置观看状态。 */
    @Synchronized
    private fun remember(uri: Uri, name: String, task: Download? = null, bytes: Long = 0) {
        val key = uri.toString()
        val keys = history.getStringSet("videos", null) ?: setOfNotNull(history.getString("uri", null))
        val editor = history.edit().apply {
            putStringSet("videos", keys + key)
            putString("name:$key", name)
            if (task != null) {
                putLong("length:$key", bytes)
                putLong("sample:$key", sampleCopy(File(requireNotNull(uri.path))))
                putString("edition:$key", task.version.title)
                putString("account:$key", task.account)
                putInfo(key, task.info)
                putChapters(key, task.version.chapters)
            }
            if (task?.episode != null) {
                putEpisode(key, task.episode)
            }
            if (key !in keys) {
                putLong("added:$key", System.currentTimeMillis())
                if (task != null) {
                    putString("item:$key", task.item)
                    putString("version:$key", task.version.id)
                    if (history.getLong("revision:$key", 0) == 0L && !history.contains("baseline:$key")) {
                        putString("baseline:$key", task.version.baseline)
                    }
                    if (!history.contains(key) && task.version.resumeAt > 0) {
                        putInt(key, task.version.resumeAt)
                    }
                }
            }
        }
        if (task == null) {
            editor.apply()
            return
        }
        if (!editor.commit()) {
            throw IOException()
        }
    }

    /** 只有当前来源和账号都匹配，才允许用本地副本请求字幕或同步进度。 */
    fun copyKey(video: Video, owner: String): CopyKey? {
        if (!video.downloaded) {
            return null
        }
        return verifiedKey(video.uri, owner)
    }

    /** 重新派生私有路径，不能凭同名、同条目号或最后登录账号认领记录。 */
    private fun verifiedKey(uri: Uri, owner: String): CopyKey? {
        val item = history.getString("item:$uri", null) ?: return null
        val version = history.getString("version:$uri", null) ?: return null
        val id = downloadId(owner, item, version)
        if (uri != copyUri(id)) {
            return null
        }
        return CopyKey(id, item, version)
    }

    /** 只从本机读取同账号、同版本的未同步记录；没有快照的条目不构造写回请求。 */
    @Synchronized
    fun pending(videos: List<Video>, owner: String): List<PendingWatch> {
        val streams = history.getStringSet("stream-queue", null).orEmpty()
        val copies = videos.asSequence().filter { it.downloaded }.map { it.uri }
        return (copies + streams.asSequence().map { it.toUri() }).distinct().mapNotNull { uri ->
            val revision = history.getLong("revision:$uri", 0)
            if (revision <= history.getLong("synced:$uri", 0)) {
                return@mapNotNull null
            }
            val key = verifiedKey(uri, owner) ?: return@mapNotNull null
            val watch = history.getString("baseline:$uri", null)?.let { before ->
                val finished = history.getBoolean("finished:$uri", false)
                val duration = history.getInt("duration:$uri", 0)
                val position = if (finished) { duration } else { history.getInt(uri.toString(), 0) }
                LocalWatch(key.item, key.version, before, position, duration, finished)
            }
            PendingWatch(uri, revision, watch)
        }.toList()
    }

    /** 仅确认提交时的修订号，回读期间产生的新断点仍然待同步。 */
    @Synchronized
    fun acknowledge(pending: PendingWatch, baseline: String) {
        val uri = pending.uri
        if (history.getString("baseline:$uri", null) != pending.watch?.baseline) {
            return
        }
        history.edit {
            putString("baseline:$uri", baseline)
            putLong("synced:$uri", pending.revision)
            if (history.getLong("revision:$uri", 0) == pending.revision) {
                val streams = history.getStringSet("stream-queue", null).orEmpty()
                putStringSet("stream-queue", streams - uri.toString())
            }
        }
    }

    /** 只在显式导入或播放时采样；不支持系统取帧的格式仍交给 libmpv 尝试。 */
    suspend fun capture(uri: Uri) = withContext(Dispatchers.IO) {
        val key = uri.toString()
        val file = cover(key)
        if (file.exists()) {
            return@withContext
        }
        try {
            val reader = MediaMetadataRetriever()
            try {
                val bytes = resolver.openFileDescriptor(uri, "r")?.use {
                    reader.setDataSource(it.fileDescriptor)
                    it.statSize
                } ?: return@withContext
                val millis = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                history.edit {
                    if (millis > 0) {
                        putInt("duration:$key", (millis / 1000).toInt())
                    }
                    if (width > 0 && height > 0) {
                        putString("resolution:$key", "$width × $height")
                    }
                    if (bytes > 0 && uri.scheme == "content") {
                        putLong("local-size:$key", bytes)
                    }
                }
                val frame = reader.getScaledFrameAtTime(
                    millis * 150,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    720,
                    480,
                ) ?: return@withContext
                history.edit { putFloat("aspect:$key", frame.width.toFloat() / frame.height) }
                covers.mkdirs()
                file.outputStream().use { output ->
                    if (!frame.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                        throw IOException()
                    }
                }
            } finally {
                reader.release()
            }
        } catch (_: IOException) {
            file.delete()
        } catch (_: RuntimeException) {
            file.delete()
        }
    }

    /** 收藏仅保存在本机，与播放进度分开。 */
    fun favorite(video: Video) {
        history.edit { putBoolean("favorite:${video.uri}", !video.favorite) }
    }

    /** 只删除应用下载目录的副本；外部文件仅释放授权，下载的观看断点保留。 */
    suspend fun forget(video: Video) = withContext(Dispatchers.IO) {
        val key = video.uri.toString()
        if (video.downloaded) {
            val file = File(requireNotNull(video.uri.path))
            if (file.canonicalFile.parentFile != downloads.canonicalFile || (file.exists() && !file.delete())) {
                throw IOException()
            }
            captions.remove(file.name)
        } else {
            captions.removeImported(video.uri)
        }
        removeIndex(key, video.downloaded)
        video.cover.delete()
        video.poster.delete()
        if (video.downloaded) {
            return@withContext
        }
        try {
            resolver.releasePersistableUriPermission(video.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            return@withContext
        }
    }

    /** 移除副本和同步入口，保留已观看版本的断点与原基线，重下时不能用新快照覆盖离线冲突。 */
    @Synchronized
    private fun removeIndex(key: String, downloaded: Boolean) {
        val keys = history.getStringSet("videos", emptySet()).orEmpty()
        history.edit {
            putStringSet("videos", keys - key)
            putStringSet("stream-queue", history.getStringSet("stream-queue", null).orEmpty() - key)
            putEpisode(key, null)
            putInfo(key, null)
            if (!downloaded) {
                remove(key)
            }
            if (!downloaded || !history.contains(key)) {
                for (field in listOf("played", "duration", "finished", "baseline", "revision", "synced")) {
                    remove("$field:$key")
                }
            }
            for (field in listOf("name", "added", "aspect", "favorite", "length", "local-size", "resolution", "aid", "sid")) {
                remove("$field:$key")
            }
            for (field in listOf("item", "version", "chapters", "online-label", "last-sid", "second", "framing",
                "sample", "edition", "account")) {
                remove("$field:$key")
            }
            if (history.getString("uri", null) == key) {
                remove("uri")
                remove("title")
            }
        }
    }
}
