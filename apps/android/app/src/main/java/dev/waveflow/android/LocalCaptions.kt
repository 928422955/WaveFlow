package dev.waveflow.android

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import okhttp3.Request
import uniffi.waveflow_mobile.TransferRequest

private const val TRACK_LIMIT = 4L * 1024 * 1024
private val languageCode = Regex("[a-zA-Z0-9_-]{1,24}")
private val trackFile = Regex("[0-9]+\\.[a-zA-Z0-9_-]{1,24}\\.(srt|vtt|ass)")
private val timestamp = Regex("""\d{1,2}:\d{2}[.,]\d{3}\s+-->""")

internal class LocalCaptions(context: Context) {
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

    /** 用户选择的字幕独立于服务器提供的轨道，校验后原子替换上一次选择。 */
    fun store(uri: Uri, format: String, bytes: ByteArray): File {
        if (format !in listOf("srt", "ass", "vtt") || bytes.size.toLong() !in 1..TRACK_LIMIT ||
            !valid(format, String(bytes, 0, minOf(8192, bytes.size), Charsets.UTF_8))
        ) {
            throw IOException()
        }
        val directory = folder(uri)
        directory.mkdirs()
        val target = File(directory, "9.online.$format")
        val part = File.createTempFile("subtitle", ".part", directory)
        try {
            part.writeBytes(bytes)
            if (!part.renameTo(target)) {
                throw IOException()
            }
            for (file in tracks(directory)) {
                if (file != target && file.name.startsWith("9.online.")) {
                    file.delete()
                }
            }
        } finally {
            part.delete()
        }
        return target
    }

    /** 只加载当前片子的有效文本，不扫描外部文档或相邻影片。 */
    fun files(uri: Uri): List<File> = tracks(folder(uri))

    /** 移除导入条目时只删除本应用保存的字幕。 */
    fun removeImported(uri: Uri) {
        remove(folder(uri).name)
    }

    /** 播放和补下载共用同一份有效轨道清单，忽略未写完的临时文件。 */
    private fun tracks(folder: File): List<File> =
        folder.listFiles().orEmpty()
            .filter { it.isFile && trackFile.matches(it.name) && it.length() in 1..TRACK_LIMIT }
            .sortedBy { it.name }

    /** 移除副本时一并清理其字幕；只处理当前应用创建的直接子文件。 */
    fun remove(id: String) {
        val folder = File(root, id)
        for (file in folder.listFiles().orEmpty()) {
            if (file.isFile) {
                file.delete()
            }
        }
        folder.delete()
    }

    /** 先校验候选再逐轨原子替换，失败的轨道继续使用旧文件，累计不超过八轨、八兆。 */
    suspend fun fetch(id: String, source: TransferRequest, client: WifiSession): Int {
        val folder = File(root, id)
        val sizes = tracks(folder).associateWith { it.length() }.toMutableMap()
        val pending = mutableMapOf<File, ByteArray>()
        var remaining = TRACK_LIMIT * 2
        for ((index, caption) in source.captions.take(8).withIndex()) {
            if (remaining <= 0) {
                break
            }
            val language = caption.language.takeIf(languageCode::matches) ?: "und"
            for (address in caption.candidates) {
                val format = address.substringAfterLast('.')
                if (format !in listOf("srt", "vtt", "ass")) {
                    continue
                }
                val file = File(folder, "$index.$language.$format")
                if (file !in sizes && sizes.size >= 8) {
                    continue
                }
                try {
                    val request = Request.Builder().url(address).header("Accept-Encoding", "identity")
                    for ((key, value) in source.headers) {
                        request.header(key, value)
                    }
                    val capacity = TRACK_LIMIT * 2 - sizes.values.sum() + (sizes[file] ?: 0L)
                    val limit = minOf(remaining, TRACK_LIMIT, capacity)
                    if (limit <= 0) {
                        continue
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
                    val prefix = String(bytes, 0, minOf(bytes.size, 8192), Charsets.UTF_8)
                    if (!valid(format, prefix)) {
                        continue
                    }
                    pending[file] = bytes
                    sizes[file] = bytes.size.toLong()
                    break
                } catch (_: IOException) {
                    client.checkNetwork()
                }
            }
        }
        var saved = 0
        for ((file, bytes) in pending) {
            val part = File(folder, "${file.name}.part")
            try {
                folder.mkdirs()
                part.writeBytes(bytes)
                client.checkNetwork()
                if (part.renameTo(file)) {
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

    /** 拒绝登录页面、空文件和伪装成字幕的非文本内容。 */
    private fun valid(format: String, prefix: String): Boolean {
        val text = prefix.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (text.startsWith('<') || '\u0000' in text) {
            return false
        }
        return when (format) {
            "srt" -> timestamp.containsMatchIn(text)
            "vtt" -> text.startsWith("WEBVTT")
            "ass" -> text.startsWith("[Script Info]", ignoreCase = true)
            else -> false
        }
    }
}
