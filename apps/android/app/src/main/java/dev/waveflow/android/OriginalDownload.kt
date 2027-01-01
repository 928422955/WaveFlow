package dev.waveflow.android

import android.content.Context
import android.net.Network
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.edit
import dev.waveflow.offline.DownloadCheckpoint
import dev.waveflow.offline.MediaKey
import dev.waveflow.offline.PartialResponse
import dev.waveflow.offline.RecoveryAction
import dev.waveflow.offline.StorageEstimate
import dev.waveflow.offline.appendLimit
import dev.waveflow.offline.originalSize
import dev.waveflow.offline.recoveryAction
import dev.waveflow.offline.resumeRequest
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.TransferRequest

internal class DownloadError(val label: Int) : IOException()

/** 保持与已有下载文件名一致，只落盘复合标识而不保存服务地址或账号。 */
internal fun downloadId(owner: String, item: String, version: String): String {
    val identity = listOf(owner, item, version).joinToString("\u0000")
    return UUID.nameUUIDFromBytes(identity.toByteArray()).toString()
}

/** 容量查询、在线读取和下载共用同源授权头，禁止透明压缩改变字节偏移。 */
internal fun TransferRequest.originalRequest(): Request.Builder {
    val request = Request.Builder().url(address)
    for ((key, value) in headers) {
        request.header(key, value)
    }
    return request.header("Accept-Encoding", "identity")
}

internal class OriginalDownload(context: WaveFlowApp, private val library: VideoLibrary) {
    val transport = WifiTransfer(context)
    private val directory = File(context.filesDir, "downloads")
    private val captions = LocalCaptions(context)
    private val checkpoints = context.getSharedPreferences("partial_downloads", Context.MODE_PRIVATE)

    /** 先保存最小任务信息，再创建文件；不保存请求、认证头或可播放的网络地址。 */
    suspend fun save(tasks: List<Download>, order: List<Download>) = withContext(Dispatchers.IO) {
        val editor = checkpoints.edit()
        for ((index, task) in order.withIndex()) {
            editor.putInt("order:${task.id}", index)
        }
        for (task in tasks) {
            val name = task.id
            editor.putString("item:$name", task.item)
                .putString("title:$name", task.title)
                .putString("version:$name", task.version.id)
                .putString("edition:$name", task.version.title)
                .putChapters(name, task.version.chapters)
                .putString("baseline:$name", task.version.baseline)
                .putInt("resume:$name", task.version.resumeAt)
                .putBoolean("captions:$name", task.captions)
                .putLong("expected:$name", task.version.bytes ?: -1)
                .putBoolean("auto:$name", task.autoResume)
                .putBoolean("repair:$name", task.repair)
            if (task.account == null) {
                editor.remove("account:$name")
            } else {
                editor.putString("account:$name", task.account)
            }
            editor.putEpisode(name, task.episode)
            editor.putInfo(name, task.info)
        }
        if (!editor.commit()) {
            throw IOException()
        }
    }

    /** 断电或强停后从文件长度恢复进度，已原子重命名的文件补登记到片库。 */
    suspend fun restore(): List<Download> = withContext(Dispatchers.IO) {
        val pending = mutableListOf<Download>()
        for (key in checkpoints.all.keys) {
            if (!key.startsWith("item:")) {
                continue
            }
            val name = key.removePrefix("item:")
            if (runCatching { UUID.fromString(name).toString() }.getOrNull() != name) {
                continue
            }
            val item = checkpoints.getString(key, null) ?: continue
            val title = checkpoints.getString("title:$name", null) ?: continue
            val version = checkpoints.getString("version:$name", null) ?: continue
            val edition = checkpoints.getString("edition:$name", null) ?: continue
            val original = Original(
                version, edition, checkpoints.getString("baseline:$name", null), checkpoints.getInt("resume:$name", 0),
                checkpoints.getLong("expected:$name", -1).takeIf { it > 0 }, checkpoints.chapters(name),
            )
            val file = File(directory, name)
            val total = checkpoints.getLong("bytes:$name", 0)
            val part = File(directory, "$name.part")
            val bytes = part.length()
            val task = Download(
                name, item, title, original, received = bytes, total = total.takeIf { it > 0 } ?: original.bytes,
                error = R.string.download_paused, episode = checkpoints.episode(name),
                captions = checkpoints.getBoolean("captions:$name", true), info = checkpoints.info(name),
                account = checkpoints.getString("account:$name", null),
                autoResume = checkpoints.getBoolean("auto:$name", true),
                repair = checkpoints.getBoolean("repair:$name", false),
            )
            if (library.hasCopy(file) && !part.exists()) {
                clear(name)
                continue
            }
            val synced = checkpoints.getBoolean("synced:$name", false)
            val action = recoveryAction(
                total, file.takeIf { it.isFile && (!task.repair || (synced && !part.exists())) }?.length(),
                bytes.takeIf { part.isFile }, synced, checkpoints.getString("etag:$name", null),
            )
            when (action) {
                RecoveryAction.PAUSE -> pending += task
                RecoveryAction.RESTART_REQUIRED -> pending += task.copy(error = R.string.changed)
                RecoveryAction.FINALIZE, RecoveryAction.REGISTER -> {
                    try {
                        if (action == RecoveryAction.FINALIZE && !part.renameTo(file)) {
                            throw IOException()
                        }
                        library.downloaded(file, task)
                        clear(name)
                    } catch (_: IOException) {
                        pending += task.copy(error = R.string.download_failed)
                    }
                }
            }
        }
        pending.sortedBy { checkpoints.getInt("order:${it.id}", 0) }
    }

    /** 暂停后以文件关闭时的字节数为准，不沿用节流后的上一次界面进度。 */
    fun paused(task: Download): Download {
        val received = File(directory, "${task.id}.part").length()
        val total = checkpoints.getLong("bytes:${task.id}", 0).takeIf { it > 0 } ?: task.total
        val tag = checkpoints.getString("etag:${task.id}", null)
        val action = recoveryAction(total ?: 0, null, received, false, tag)
        val error = if (action == RecoveryAction.PAUSE) { R.string.download_paused } else { R.string.changed }
        return task.copy(received = received, total = total, error = error)
    }

    /** 用户主动暂停后清除自动续传标记，手动继续时重新启用。 */
    fun disarm(ids: Set<String>) {
        checkpoints.edit {
            for (id in ids) {
                if (checkpoints.contains("item:$id")) {
                    putBoolean("auto:$id", false)
                }
            }
        }
    }

    suspend fun arm(name: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        if (!checkpoints.contains("item:$name")) {
            return@withContext
        }
        if (!checkpoints.edit().putBoolean("auto:$name", enabled).commit()) {
            throw IOException()
        }
    }

    /** 取消仅删除对应的临时文件，不触碰同名正式副本。 */
    suspend fun discard(name: String) = withContext(Dispatchers.IO) {
        val part = File(directory, "$name.part")
        if (part.exists() && !part.delete()) {
            throw IOException()
        }
        if (!File(directory, name).exists()) {
            captions.remove(name, keepSelection = true)
        }
        clear(name)
    }

    /** 清理已入库或用户主动取消的任务。 */
    fun clear(name: String) {
        checkpoints.edit {
            putEpisode(name, null)
            putInfo(name, null)
            remove("captions:$name")
            remove("synced:$name")
            remove("expected:$name")
            remove("repair:$name")
            for (field in listOf("item", "title", "version", "edition", "bytes", "etag", "order", "baseline", "resume",
                "chapters", "account", "auto")) {
                remove("$field:$name")
            }
        }
    }

    /** 可用容量以原片所在分区为准。 */
    fun available(): Long = StatFs(requireNotNull(directory.parent)).availableBytes

    /** 预估只扣除已有副本或长度匹配且具备续传条件的字节。 */
    fun remaining(owner: String, item: String, version: Original): Long? {
        val name = downloadId(owner, item, version.id)
        if (library.hasCopy(File(directory, name))) {
            return 0L
        }
        val size = version.bytes ?: return null
        val part = File(directory, "$name.part").length()
        val media = MediaKey(owner.substringBefore('\u0000'), owner.substringAfter('\u0000'), item, version.id)
        val saved = DownloadCheckpoint(
            media, part, checkpoints.getLong("bytes:$name", -1), checkpoints.getString("etag:$name", null),
        )
        if (size == saved.totalBytes && saved.resumeRequest(media, part) != null) {
            return size - part
        }
        return size
    }

    /** 飞牛可能对 HEAD 返回网页大小；只按需取第一个字节，不写入下载目录。 */
    suspend fun measure(source: TransferRequest, network: Network): Long? = withContext(Dispatchers.IO) {
        val probe = source.originalRequest().header("Range", "bytes=0-0").build()
        transport.withDownload(network) { client ->
            client.read(probe) { response ->
                val body = response.body ?: return@read null
                val type = body.contentType()
                if (type?.type != "video" && type?.subtype != "octet-stream") {
                    return@read null
                }
                val size = PartialResponse(
                    response.code, response.header("Content-Range"), body.contentLength(),
                    response.header("ETag"), response.header("Content-Encoding"),
                ).originalSize() ?: return@read null
                if (body.byteStream().read() < 0) { null } else { size }
            }
        }
    }

    /** 按用户、来源、剧集和文件版本隔离断点，绝不根据影片标题拼接路径。 */
    suspend fun receive(
        source: TransferRequest,
        task: Download,
        network: Network,
        restart: Boolean,
        progress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (network != transport.downloadNetwork()) {
            throw DownloadError(R.string.network_changed)
        }
        val media = MediaKey(source.server, source.account, task.item, task.version.id)
        val name = downloadId("${source.server}\u0000${source.account}", task.item, task.version.id)
        if (name != task.id) {
            throw DownloadError(R.string.wrong_account)
        }
        val file = File(directory, name)
        val part = File(directory, "$name.part")
        if (library.hasCopy(file)) {
            return@withContext file
        }
        if (file.isFile && !part.exists() && file.length() > 0L && checkpoints.getBoolean("synced:$name", false) &&
            file.length() == checkpoints.getLong("bytes:$name", -1L)
        ) {
            return@withContext file
        }
        if (file.exists() && !restart && !task.repair) {
            throw DownloadError(R.string.changed)
        }
        directory.mkdirs()
        if (restart && part.exists() && !part.delete()) {
            throw IOException()
        }
        val offset = part.length()
        val checkpoint = DownloadCheckpoint(
            media, offset, checkpoints.getLong("bytes:$name", -1), checkpoints.getString("etag:$name", null),
        )
        val request = source.originalRequest()
        if (offset > 0) {
            val resume = checkpoint.resumeRequest(media, offset) ?: throw DownloadError(R.string.changed)
            request.header("Range", resume.range).header("If-Range", resume.ifRange)
        }
        try {
            transport.withDownload(network) { client ->
                if (!task.repair && task.captions) {
                    captions.fetch(name, source, client)
                } else if (!task.repair) {
                    captions.remove(name, keepSelection = true)
                }
                client.read(request.build()) { response ->
                    if (response.code == 401 || response.code == 403) {
                        throw DownloadError(R.string.auth_failed)
                    }
                    if (response.code == 404 || response.code == 410) {
                        throw DownloadError(R.string.wrong_version)
                    }
                    if (!response.isSuccessful && response.code != 416) {
                        throw DownloadError(R.string.download_failed)
                    }
                    val body = response.body ?: throw DownloadError(R.string.stream_unavailable)
                    val type = body.contentType()
                    if (response.isSuccessful && type?.type != "video" && type?.subtype != "octet-stream") {
                        throw DownloadError(R.string.stream_unavailable)
                    }
                    val encoding = response.header("Content-Encoding")
                    val tag = response.header("ETag")
                    val length = body.contentLength()
                    val total = if (offset > 0) {
                        val result = PartialResponse(
                            response.code, response.header("Content-Range"), length.takeIf { it >= 0 }, tag, encoding,
                        )
                        val limit = checkpoint.appendLimit(media, offset, result) ?: throw DownloadError(R.string.changed)
                        if (offset + limit != checkpoint.totalBytes) {
                            throw DownloadError(R.string.changed)
                        }
                        checkpoint.totalBytes
                    } else {
                        if (response.code != 200 || length <= 0L || (encoding != null && !encoding.equals("identity", true))) {
                            throw DownloadError(R.string.stream_unavailable)
                        }
                        val saved = checkpoints.edit().putLong("bytes:$name", length).putString("etag:$name", tag)
                            .remove("synced:$name").commit()
                        if (!saved) {
                            throw IOException()
                        }
                        length
                    }
                    if (!StorageEstimate(total - offset, false).fits(available())) {
                        throw DownloadError(R.string.space_low)
                    }
                    val input = body.byteStream()
                    val buffer = ByteArray(128 * 1024)
                    var written = offset
                    var checked = offset
                    var previous = 0L
                    FileOutputStream(part, offset > 0).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) {
                                break
                            }
                            if (count > total - written) {
                                throw IOException()
                            }
                            output.write(buffer, 0, count)
                            written += count
                            if (written - checked >= 64L * 1024 * 1024) {
                                if (!StorageEstimate(total - written, false).fits(available())) {
                                    throw DownloadError(R.string.space_low)
                                }
                                checked = written
                            }
                            val now = SystemClock.elapsedRealtime()
                            if (written == total || now - previous >= 350) {
                                previous = now
                                withContext(Dispatchers.Main) { progress(written, total) }
                            }
                        }
                        client.checkNetwork()
                        output.fd.sync()
                    }
                    if (written != total || part.length() != total) {
                        throw IOException()
                    }
                    client.checkNetwork()
                    val marker = checkpoints.edit().putBoolean("synced:$name", true)
                    if (!marker.commit() || !part.renameTo(file)) {
                        throw IOException()
                    }
                }
            }
        } catch (failure: DownloadError) {
            if (failure.label == R.string.changed) {
                checkpoints.edit(commit = true) { remove("etag:$name") }
            }
            throw failure
        }
        file
    }
}
