package dev.waveflow.android

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import java.nio.charset.Charset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

internal data class SubtitleMatch(val name: String, val url: HttpUrl, val format: String, val language: String)

/** 与桌面端一样只接受内容编号、格式和下载域名全部匹配的结果，拒绝任意外链。 */
internal fun subtitleMatch(item: JSONObject): SubtitleMatch? {
    val id = item.optString("cid")
    val format = item.optString("ext")
    val name = item.optString("name").trim()
    if (!id.matches(Regex("[0-9a-fA-F]{40}")) || format !in setOf("srt", "ass", "vtt") ||
        name.length !in 1..1024 || name.any { it.isISOControl() } || !name.endsWith(".$format", ignoreCase = true)
    ) {
        return null
    }
    val url = "https://subtitle.v.geilijiasu.com/${id.take(2)}/${id.substring(2, 4)}/$id.$format"
    if (item.optString("url") != url) {
        return null
    }
    val languages = item.optJSONArray("languages")
    val language = (0 until minOf(languages?.length() ?: 0, 8)).joinToString(" · ") { languages?.optString(it).orEmpty() }
    return SubtitleMatch(name, url.toHttpUrl(), format, language)
}

/** 公共字幕请求不复用媒体库授权头，限制解压后的响应大小，不跟随重定向。 */
private suspend fun subtitleBytes(app: WaveFlowApp, url: HttpUrl): ByteArray {
    val transfer = WifiTransfer(app)
    val limit = 4L * 1024 * 1024
    return transfer.execute(transfer.currentNetwork(), Request.Builder().url(url).build()) { response ->
        val body = response.body ?: throw IOException()
        if (response.code != 200 || body.contentLength() > limit || body.source().request(limit + 1)) {
            throw IOException()
        }
        body.bytes()
    }
}

/** 只有用户按搜索后才提交输入框里的文字，不传媒体地址、文件内容和观看记录。 */
internal suspend fun searchSubtitles(app: WaveFlowApp, query: String): List<SubtitleMatch> = withContext(Dispatchers.IO) {
    val url = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle".toHttpUrl().newBuilder()
        .addQueryParameter("name", query.trim()).build()
    val json = try {
        JSONObject(String(subtitleBytes(app, url), Charsets.UTF_8))
    } catch (_: JSONException) {
        throw IOException()
    }
    if (json.optInt("code", -1) != 0) {
        throw IOException()
    }
    val data = json.optJSONArray("data") ?: return@withContext emptyList()
    (0 until minOf(data.length(), 300)).mapNotNull { data.optJSONObject(it)?.let(::subtitleMatch) }
        .distinctBy { it.url }
}

/** 字幕文本统一为 UTF-8，兼容带字节序标记的 UTF-16 和常见中文旧编码。 */
private fun normalized(bytes: ByteArray): ByteArray {
    val prefix = bytes.take(2).map { it.toInt() and 255 }
    val encoding = when (prefix) {
        listOf(255, 254), listOf(254, 255) -> Charsets.UTF_16
        else -> if (String(bytes, Charsets.UTF_8).contains('\uFFFD')) { Charset.forName("GB18030") } else { Charsets.UTF_8 }
    }
    return String(bytes, encoding).removePrefix("\uFEFF").toByteArray()
}

/** 从 CC 面板进入，关闭时取消任务，避免迟到结果加载到下一部影片。 */
@Composable
internal fun SubtitleSearch(player: LocalPlayer, title: String, modifier: Modifier, dismiss: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as WaveFlowApp
    val scope = rememberCoroutineScope()
    val initial = title.replace(Regex("(?i)\\.(mkv|mp4|avi|mov|webm|ts)$"), "").take(160)
    var query by remember { mutableStateOf(initial) }
    var results by remember { mutableStateOf<List<SubtitleMatch>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val run: (suspend () -> Unit) -> Unit = { action ->
        if (!busy) {
            busy = true
            failed = false
            scope.launch {
                try {
                    action()
                } catch (_: IOException) {
                    failed = true
                } catch (_: SecurityException) {
                    failed = true
                } finally {
                    busy = false
                }
            }
        }
    }
    Column(modifier.imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Text(stringResource(R.string.caption_search), Modifier.weight(1f), Color.White)
            RoundIcon(R.drawable.ic_close, R.string.dismiss, click = dismiss)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it.take(160); results = null; failed = false }, Modifier.weight(1f),
                singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.caption_term)) })
            TextButton(enabled = !busy && query.isNotBlank(), onClick = {
                run { results = searchSubtitles(app, query) }
            }) { Text(stringResource(R.string.search)) }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        val status = when {
            failed -> R.string.caption_error
            results == null -> R.string.caption_notice
            results?.isEmpty() == true -> R.string.caption_no_match
            else -> null
        }
        status?.let { Text(stringResource(it), Modifier.padding(10.dp), color = Muted, fontSize = 13.sp) }
        LazyColumn {
            items(results.orEmpty(), key = { it.url.toString() }) { match ->
                Column(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                    run {
                        val file = withContext(Dispatchers.IO) {
                            val bytes = normalized(subtitleBytes(app, match.url))
                            app.library.captions.store(player.uri, match.format, bytes)
                        }
                        if (!player.applyCaption(file)) {
                            throw IOException()
                        }
                        Toast.makeText(context, R.string.caption_applied, Toast.LENGTH_SHORT).show()
                        dismiss()
                    }
                }.padding(12.dp)) {
                    Text(match.name, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOf(match.language, match.format.uppercase()).filter { it.isNotBlank() }.joinToString(" · "),
                        color = Orange, fontSize = 12.sp)
                }
            }
        }
    }
}
