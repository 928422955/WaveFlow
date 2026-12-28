package dev.waveflow.android

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import java.nio.charset.Charset
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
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

/** 在 CC 内编辑关键词，提交后收键盘。修改或关闭时取消旧查询，不应用过期结果。 */
@Composable
internal fun SubtitleSearch(player: LocalPlayer, title: String, modifier: Modifier, dismiss: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as WaveFlowApp
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val initial = remember(title) { title.replace(Regex("(?i)\\.(mkv|mp4|avi|mov|webm|ts)$"), "").take(160) }
    var query by remember(initial) { mutableStateOf(initial) }
    var results by remember { mutableStateOf<List<SubtitleMatch>?>(null) }
    var pending by remember { mutableStateOf<Job?>(null) }
    var applying by remember { mutableStateOf<SubtitleMatch?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val reset = {
        pending?.cancel()
        pending = null
        applying = null
        failure = null
    }
    val submit: (SubtitleMatch?) -> Unit = { match ->
        val term = query.trim()
        if (pending == null && term.isNotEmpty()) {
            focus.clearFocus()
            applying = match
            failure = null
            pending = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (match == null) {
                        val rows = searchSubtitles(app, term)
                        ensureActive()
                        results = rows
                    } else {
                        val file = withContext(Dispatchers.IO) {
                            val bytes = normalized(subtitleBytes(app, match.url))
                            ensureActive()
                            app.library.captions.store(player.uri, match.format, bytes)
                        }
                        ensureActive()
                        if (!player.applyCaption(file)) {
                            throw IOException()
                        }
                        Toast.makeText(context, R.string.caption_applied, Toast.LENGTH_SHORT).show()
                        dismiss()
                    }
                } catch (_: IOException) {
                    ensureActive()
                    failure = when {
                        app.offline -> R.string.update_no_network
                        match == null -> R.string.caption_search_failed
                        else -> R.string.caption_error
                    }
                } catch (_: SecurityException) {
                    failure = R.string.caption_error
                } finally {
                    if (pending == coroutineContext[Job]) {
                        pending = null
                    }
                }
            }
            pending?.start()
        }
    }
    Column(modifier.imePadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { reset(); back() }) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(21.dp), Color.White)
            }
            Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Ink).heightIn(min = 46.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = query, onValueChange = {
                        reset()
                        query = it.take(160)
                        results = null
                    },
                    singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                    cursorBrush = SolidColor(Orange),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit(null) }),
                    modifier = Modifier.weight(1f).padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
                    decorationBox = { field ->
                        Box {
                            if (query.isEmpty()) {
                                Text(stringResource(R.string.caption_term), color = Muted, fontSize = 14.sp)
                            }
                            field()
                        }
                    },
                )
                if (query.isNotEmpty()) {
                    IconButton(onClick = { reset(); query = ""; results = null }) {
                        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear), Modifier.size(16.dp), Muted)
                    }
                }
            }
            if (pending != null) {
                TextButton(onClick = reset) { Text(stringResource(R.string.cancel)) }
            } else {
                TextButton(enabled = query.isNotBlank(), onClick = { submit(null) }) { Text(stringResource(R.string.search)) }
            }
        }
        val message = failure
        when {
            message != null -> Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(message), Modifier.weight(1f), Muted)
                TextButton(onClick = { submit(applying) }) { Text(stringResource(R.string.retry)) }
            }
            pending != null && applying == null -> Row(
                Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Orange, strokeWidth = 2.dp)
                Text(stringResource(R.string.caption_searching), color = Muted, fontSize = 14.sp)
            }
            results?.isEmpty() == true ->
                Text(stringResource(R.string.caption_no_match), Modifier.padding(16.dp), color = Muted, fontSize = 14.sp)
        }
        LazyColumn {
            items(results.orEmpty(), key = { it.url.toString() }) { match ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = pending == null) { submit(match) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(match.name, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(match.language, match.format.uppercase()).filter { it.isNotBlank() }.joinToString(" · "),
                            color = Orange, fontSize = 12.sp)
                    }
                    if (pending != null && applying == match) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(R.drawable.ic_download), null, Modifier.size(19.dp), Muted)
                    }
                }
            }
        }
    }
}
