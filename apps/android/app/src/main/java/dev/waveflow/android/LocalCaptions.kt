package dev.waveflow.android

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okio.buffer
import okio.source
import uniffi.waveflow_mobile.TransferRequest

private const val TRACK_LIMIT = 4L * 1024 * 1024
private val languageCode = Regex("[a-zA-Z0-9_-]{1,24}")
private val trackFile = Regex("[0-9]+\\.[a-zA-Z0-9_-]{1,24}\\.(srt|vtt|ass)")
private val timestamp = Regex("""(?m)^\s*(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{2,3}\s*-->\s*(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{2,3}""")
private val dialogue = Regex("""(?im)^\s*Dialogue:\s*[^,]*,\s*\d{1,3}:\d{2}:\d{2}[.,]\d{2,3},""")

/** 按实际文本识别格式，预览、应用和离线保存使用相同校验，不信任扩展名。 */
internal fun captionFormat(bytes: ByteArray): String? {
    if (bytes.size.toLong() !in 1..TRACK_LIMIT) {
        return null
    }
    val text = bytes.decodeToString().trimStart('\uFEFF', ' ', '\n', '\r', '\t')
    if (text.startsWith('<') || '\u0000' in text || '\uFFFD' in text) {
        return null
    }
    val format = when {
        text.startsWith("WEBVTT") && timestamp.containsMatchIn(text) -> "vtt"
        text.contains("[Events]", ignoreCase = true) && dialogue.containsMatchIn(text) -> "ass"
        timestamp.containsMatchIn(text) -> "srt"
        else -> return null
    }
    return format.takeIf { captionLines(text, limit = 1).isNotEmpty() }
}

internal class LocalCaptions(context: Context) {
    private val saved = context.getSharedPreferences("downloaded_captions", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "captions")
    private val downloads = File(context.filesDir, "downloads")

    /** 外部文档以本机 URI 派生独立目录，网络和下载版本则与原片断点使用同一标识。 */
    private fun folder(uri: Uri): File {
        val file = uri.path?.let(::File)
        val id = if (uri.scheme == "file" && file?.parentFile == downloads) {
            file.name
        } else {
            downloadId("caption", uri.toString(), "import")
        }
        return File(root, id)
    }

    /** 先写候选文件，过期或未选中的字幕不能覆盖上次可用的离线副本。 */
    suspend fun install(player: LocalPlayer, bytes: ByteArray, label: String, automatic: Boolean = false) = withContext(Dispatchers.IO) {
        val format = captionFormat(bytes) ?: throw IOException()
        val directory = folder(player.uri)
        directory.mkdirs()
        val target = File(directory, "9.online.$format")
        val part = File.createTempFile("subtitle", ".$format", directory)
        try {
            part.writeBytes(bytes)
            withContext(Dispatchers.Main.immediate) apply@{
                if (automatic && !player.canMatchCaption) {
                    return@apply
                }
                if (!player.applyCaption(part, target, label, automatic)) {
                    throw IOException()
                }
            }
        } finally {
            part.delete()
        }
    }

    /** 只加载当前片子的有效文本，不扫描外部文档或相邻影片。 */
    fun files(uri: Uri): List<File> = tracks(folder(uri))

    fun inspectionFiles(uri: Uri): List<File> = tracks(folder(uri), includeInvalid = true)

    fun invalid(file: File): Boolean = try {
        if (file.length() !in 1..TRACK_LIMIT) {
            true
        } else {
            file.source().buffer().use { input ->
                input.request(TRACK_LIMIT + 1) || captionFormat(input.readByteArray()) != file.extension
            }
        }
    } catch (_: IOException) {
        true
    } catch (_: SecurityException) {
        true
    }

    fun missing(id: String, files: List<File>): Boolean =
        saved.getStringSet(id, null).orEmpty().any { name -> files.none { it.name == name } }

    @Synchronized
    private fun record(id: String, file: File) {
        val prefix = file.name.substringBefore('.') + "."
        val names = saved.getStringSet(id, null).orEmpty().filterNot { it.startsWith(prefix) }.toSet()
        saved.edit { putStringSet(id, names + file.name) }
    }

    /** 移除导入条目时只删除本应用保存的字幕。 */
    fun removeImported(uri: Uri) {
        remove(folder(uri).name)
    }

    /** 播放和补下载共用同一份有效轨道清单，忽略未写完的临时文件。 */
    private fun tracks(folder: File, includeInvalid: Boolean = false): List<File> =
        folder.listFiles().orEmpty()
            .filter { it.isFile && trackFile.matches(it.name) && (includeInvalid || it.length() in 1..TRACK_LIMIT) }
            .sortedBy { it.name }

    /** 取消下载只清理随片字幕，不删除用户手选的外挂；移除副本才清空整个目录。 */
    fun remove(id: String, keepSelection: Boolean = false) {
        saved.edit { remove(id) }
        val folder = File(root, id)
        for (file in folder.listFiles().orEmpty()) {
            if (file.isFile && (!keepSelection || trackFile.matches(file.name) && !file.name.startsWith("9.online."))) {
                file.delete()
            }
        }
        folder.delete()
    }

    /** 先校验候选再逐轨原子替换，失败的轨道继续使用旧文件，累计不超过八轨、八兆。 */
    suspend fun fetch(id: String, source: TransferRequest, client: WifiSession, only: Int? = null): Int {
        val folder = File(root, id)
        val existing = tracks(folder)
        var capacity = TRACK_LIMIT * 2 - existing.sumOf { it.length() }
        var slots = 8 - existing.size
        val pending = mutableMapOf<File, ByteArray>()
        var remaining = TRACK_LIMIT * 2
        for ((index, caption) in source.captions.take(8).withIndex()) {
            if (only != null && index != only) {
                continue
            }
            if (remaining <= 0) {
                break
            }
            val language = caption.language.takeIf(languageCode::matches) ?: "und"
            val previous = existing.filter { it.name.startsWith("$index.") }
            if (previous.isEmpty() && slots <= 0) {
                continue
            }
            val reserved = previous.sumOf { it.length() }
            val limit = minOf(remaining, TRACK_LIMIT, capacity + reserved)
            if (limit <= 0) {
                continue
            }
            for (address in caption.candidates) {
                try {
                    val request = Request.Builder().url(address).header("Accept-Encoding", "identity")
                    for ((key, value) in source.headers) {
                        request.header(key, value)
                    }
                    val bytes = client.read(request.build()) { response ->
                        val body = response.body ?: return@read null
                        if (response.code != 200 || body.contentLength() > limit ||
                            body.source().request(limit + 1)
                        ) {
                            return@read null
                        }
                        body.bytes()
                    } ?: continue
                    remaining -= bytes.size
                    val text = normalized(bytes)
                    if (text.size > capacity + reserved) {
                        continue
                    }
                    val format = captionFormat(text) ?: continue
                    pending[File(folder, "$index.$language.$format")] = text
                    capacity -= (text.size - reserved).coerceAtLeast(0L)
                    if (previous.isEmpty()) {
                        slots--
                    }
                    break
                } catch (_: IOException) {
                    client.checkNetwork()
                }
            }
        }
        var saved = 0
        for ((file, bytes) in pending) {
            folder.mkdirs()
            val part = try {
                File.createTempFile("subtitle", ".part", folder)
            } catch (_: IOException) {
                continue
            }
            try {
                part.writeBytes(bytes)
                client.checkNetwork()
                if (part.renameTo(file)) {
                    record(id, file)
                    val prefix = file.name.substringBefore('.') + "."
                    for (old in existing) {
                        if (old != file && old.name.startsWith(prefix)) {
                            old.delete()
                        }
                    }
                    saved++
                }
            } catch (_: IOException) {
                client.checkNetwork()
            } finally {
                part.delete()
            }
        }
        return saved
    }
}
