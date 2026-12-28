package dev.waveflow.android

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.StatFs
import dev.waveflow.offline.StorageEstimate
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONObject

private const val REPOSITORY = "928422955/WaveFlow"
private const val CHANNEL = "android-preview"
private const val RELEASE = "https://github.com/$REPOSITORY/releases/download/$CHANNEL"
private const val MAX_APK_BYTES = 192L * 1024 * 1024
private const val MAX_FEED_BYTES = 32L * 1024
private val digestFormat = Regex("sha256:[0-9a-f]{64}")

internal data class PreviewAsset(val code: Int, val size: Long, val digest: String, val notes: List<String>) {
    val url get() = "$RELEASE/WaveFlow-android-$code.apk"
}

/** 清单不提供下载地址；只展示当前语言的简短纯文本说明。 */
internal fun newestPreview(document: JSONObject, installed: Int, locale: Locale): PreviewAsset? {
    val code = document.getLong("code")
    val bytes = document.getLong("size")
    val digest = document.getString("digest")
    if (document.getString("channel") != CHANNEL || code !in 1L..2_100_000_000L ||
        bytes !in 1..MAX_APK_BYTES || !digestFormat.matches(digest)
    ) {
        throw IOException()
    }
    if (code <= installed) {
        return null
    }
    val language = when {
        locale.language != "zh" -> "en"
        locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO") -> "zh-Hant"
        else -> "zh"
    }
    val notes = document.getJSONObject("notes").getJSONArray(language)
    val lines = List(minOf(notes.length(), 5)) { notes.getString(it).take(120).trim() }
    return PreviewAsset(code.toInt(), bytes, digest, lines.filter { it.isNotEmpty() })
}

/** 只接受 GitHub 发布资产的 HTTPS 跳转，不向其他主机发送请求。 */
internal fun trustedAsset(url: HttpUrl): Boolean = url.isHttps && url.port == 443 &&
    url.username.isEmpty() && url.password.isEmpty() &&
    url.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")

/** 新版必须与运行中的应用同包名、同签名且版本号严格递增。 */
internal fun matchesPreview(current: PackageInfo, candidate: PackageInfo, expected: Int): Boolean {
    val signer = current.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
    return candidate.packageName == current.packageName &&
        candidate.longVersionCode == expected.toLong() && candidate.longVersionCode > current.longVersionCode &&
        candidate.signingInfo?.apkContentsSigners?.singleOrNull() == signer
}

/** 流式核对包长和 SHA-256，超长、截断、取消或摘要不符都不生成可安装文件。 */
internal suspend fun storePreview(body: ResponseBody, target: File, asset: PreviewAsset, progress: (Int) -> Unit) {
    if (body.contentLength() != asset.size || asset.size !in 1..MAX_APK_BYTES) {
        throw IOException()
    }
    val part = File.createTempFile("update-", ".part", target.parentFile)
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var percent = 0
        part.outputStream().use { output ->
            val buffer = ByteArray(128 * 1024)
            val stream = body.byteStream()
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(buffer)
                if (count < 0) {
                    break
                }
                if (count > asset.size - written) {
                    throw IOException()
                }
                output.write(buffer, 0, count)
                hash.update(buffer, 0, count)
                written += count
                val next = (written * 100 / asset.size).toInt()
                if (next != percent) {
                    percent = next
                    progress(next)
                }
            }
        }
        val digest = hash.digest().joinToString("") { "%02x".format(it) }
        currentCoroutineContext().ensureActive()
        if (written != asset.size || "sha256:$digest" != asset.digest || !part.renameTo(target)) {
            throw IOException()
        }
    } finally {
        part.delete()
    }
}

internal class PreviewUpdate(private val app: WaveFlowApp) {
    private val transport = WifiTransfer(app)
    private val folder = File(app.cacheDir, "updates")

    /** 清单和安装包都只跟随一次可信跳转，不经受匿名限流的 GitHub API。 */
    private suspend fun <T> fetch(url: String, consume: suspend (Response) -> T): T =
        transport.withClient(transport.wifi()) { client ->
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
            client.read(request) { response ->
                if (!response.isRedirect) {
                    return@read consume(response)
                }
                val destination = response.header("Location")?.toHttpUrlOrNull() ?: throw IOException()
                if (!trustedAsset(destination)) {
                    throw IOException()
                }
                response.close()
                client.read(request.newBuilder().url(destination).build(), consume)
            }
        }

    /** 用户主动检查时获取固定通道清单，清理之前已安装的缓存包。 */
    suspend fun check(): PreviewAsset? = withContext(Dispatchers.IO) {
        folder.listFiles()?.forEach { it.delete() }
        fetch("$RELEASE/update.json") { response ->
            val body = response.body ?: throw IOException()
            if (response.code != 200 || body.source().request(MAX_FEED_BYTES + 1)) {
                throw IOException("HTTP ${response.code}")
            }
            newestPreview(JSONObject(body.string()), BuildConfig.VERSION_CODE, app.resources.configuration.locales[0])
        }
    }

    /** 与原片共用非计费 Wi-Fi 策略，不使用任何媒体源凭据。 */
    suspend fun download(asset: PreviewAsset, progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val target = File(folder, "preview.apk")
        folder.mkdirs()
        if (!StorageEstimate(asset.size, false).fits(StatFs(app.cacheDir.path).availableBytes)) {
            throw DownloadError(R.string.space_low)
        }
        fetch(asset.url) { response ->
            if (response.code != 200) {
                throw IOException()
            }
            storePreview(response.body ?: throw IOException(), target, asset, progress)
        }
        if (!verified(app, target, asset.code)) {
            target.delete()
            throw IOException()
        }
        target
    }

    /** 读取已安装和候选包的签名信息，无法解析时拒绝交给系统安装器。 */
    private fun verified(context: Context, file: File, code: Int): Boolean {
        val manager = context.packageManager
        val current = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val candidate = manager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return false
        return matchesPreview(current, candidate, code)
    }
}
