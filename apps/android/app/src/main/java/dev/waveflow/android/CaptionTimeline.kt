package dev.waveflow.android

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal data class CaptionLine(val time: Double, val text: String)
internal data class SyncPoint(val subtitle: Double, val video: Double)
internal data class CaptionTiming(val scale: Double, val delay: Double)

private val cueTime = Regex("""(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{2,3})""")
private val decorations = Regex("""\{[^}]{0,256}\}|<[^>]{0,128}>""")

/** 一点校正固定偏移，两点拟合原始字幕时间到影片时间；过近、倒序或跨度异常时不覆盖旧校准。 */
internal fun captionTiming(first: SyncPoint, second: SyncPoint? = null): CaptionTiming? {
    val scale = if (second == null) {
        1.0
    } else {
        val span = second.subtitle - first.subtitle
        if (abs(span) < 10) { return null }
        (second.video - first.video) / span
    }
    val shift = first.video - first.subtitle * scale
    if (scale !in 0.8..1.2 || shift !in -300.0..300.0) { return null }
    return CaptionTiming(scale, shift)
}

private fun instant(stamp: String): Double? {
    val match = cueTime.matchEntire(stamp.trim()) ?: return null
    val (_, hour, minute, second, fraction) = match.groupValues
    if (minute.toInt() >= 60 || second.toInt() >= 60) { return null }
    return (hour.toIntOrNull() ?: 0) * 3600.0 + minute.toInt() * 60 + second.toInt() + ("0." + fraction).toDouble()
}

internal fun captionLines(text: String, limit: Int = 12000): List<CaptionLine> {
    val rows = mutableListOf<CaptionLine>()
    var pending: Double? = null
    for (line in text.lineSequence()) {
        if (rows.size >= limit) { break }
        if (line.isBlank()) {
            pending = null
            continue
        }
        val ass = line.trimStart().startsWith("Dialogue:", true)
        val fields = if (ass) { line.split(',', limit = 10) } else { emptyList() }
        if (ass || "-->" in line) {
            pending = null
            if (ass && fields.size < 10) { continue }
            val start = instant(if (ass) { fields[1] } else { line.substringBefore("-->") }) ?: continue
            val end = instant(if (ass) { fields[2] } else {
                line.substringAfter("-->").trim().takeWhile { !it.isWhitespace() }
            }) ?: continue
            if (end <= start) { continue }
            pending = start
            if (!ass) { continue }
        }
        val time = pending ?: continue
        val content = if (ass) { fields[9] } else { line }
        val label = content.take(512).replace(decorations, "").replace("\\N", " ").replace("\\n", " ")
            .replace("\\h", " ").replace("\u200B", "").replace("\uFEFF", "").trim()
        if (label.isNotBlank()) {
            rows.add(CaptionLine(time, label))
        }
        if (ass || label.isNotBlank()) { pending = null }
    }
    return rows.sortedBy { it.time }
}

/** 仅读取用户通过系统选择器授权的单个文档，限制实际读取量，不保存外部 URI。 */
private suspend fun readDocument(app: WaveFlowApp, uri: Uri): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
    if (uri.scheme != "content") { throw IOException() }
    val resolver = app.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) { it.getString(0) } else { null }
    } ?: throw IOException()
    val format = name.substringAfterLast('.').lowercase()
    if (format !in listOf("srt", "ass", "ssa", "vtt")) { throw IOException() }
    val data = ByteArrayOutputStream()
    val stream = resolver.openInputStream(uri) ?: throw IOException()
    stream.use {
        val chunk = ByteArray(16384)
        while (true) {
            ensureActive()
            val count = it.read(chunk)
            if (count < 0) { break }
            if (data.size() + count > 4 * 1024 * 1024) { throw IOException() }
            data.write(chunk, 0, count)
        }
    }
    name.takeLast(100) to normalized(data.toByteArray())
}

/** 导入成功才切换主轨，取消系统选择器不更改现有字幕。 */
@Composable
internal fun CaptionFile(player: LocalPlayer) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val (name, bytes) = readDocument(app, uri)
                    app.library.captions.install(player, bytes, name)
                    Toast.makeText(app, R.string.caption_applied, Toast.LENGTH_SHORT).show()
                } catch (_: IOException) {
                    Toast.makeText(app, R.string.caption_error, Toast.LENGTH_SHORT).show()
                } catch (_: SecurityException) {
                    Toast.makeText(app, R.string.caption_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    IconButton(onClick = { launcher.launch(arrayOf("*/*")) }) {
        Icon(painterResource(R.drawable.ic_plus), stringResource(R.string.caption_file), Modifier.size(21.dp), Color.White)
    }
}

/** 先选对白再点对齐，二次校准仍以原字幕时间计算，重置同时清除两个锚点。 */
@Composable
internal fun CaptionTimeline(player: LocalPlayer, back: () -> Unit) {
    val context = LocalContext.current
    val file = player.activeCaption
    val lines by produceState<List<CaptionLine>?>(null, file) {
        value = withContext(Dispatchers.IO) {
            try {
                if (file != null && file.length() in 1..4194304) { captionLines(file.readText()) } else { emptyList() }
            } catch (_: IOException) { emptyList() }
        }
    }
    val rows = lines.orEmpty()
    var selected by remember(rows) {
        mutableStateOf(rows.minByOrNull { abs(it.time - player.displaySeconds) })
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(22.dp), Color.White)
        }
        val anchor = player.anchor
        val label = if (anchor == null) { clock(player.displaySeconds) } else {
            clock(anchor.subtitle.toInt()) + " → " + clock(anchor.video.toInt())
        }
        Text(label, Modifier.weight(1f), color = Muted, fontSize = 12.sp, maxLines = 1)
        TextButton(enabled = selected?.let { anchor == null || abs(it.time - anchor.subtitle) >= 10 } == true, onClick = {
            val cue = selected ?: return@TextButton
            val message = if (player.align(cue.time)) { R.string.sync_set } else { R.string.sync_failed }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }) { Text(stringResource(if (player.anchor == null) { R.string.align_line } else { R.string.align_second })) }
    }
    SheetDivider()
    if (rows.isEmpty()) {
        if (lines != null) { Text(stringResource(R.string.no_lines), Modifier.padding(14.dp), color = Muted) }
        return
    }
    val state = rememberLazyListState((rows.indexOf(selected) - 2).coerceAtLeast(0))
    LazyColumn(Modifier.heightIn(max = 302.dp).testTag("subtitle-timeline"), state = state) {
        itemsIndexed(rows) { index, line ->
            if (index > 0) {
                SheetDivider(inset = true)
            }
            Row(Modifier.fillMaxWidth().clickable { selected = line }.padding(vertical = 12.dp, horizontal = 8.dp)) {
                Text(clock(line.time.toInt()), color = Muted, fontSize = 13.sp)
                Text(line.text, Modifier.weight(1f).padding(start = 12.dp), color = if (line == selected) { Orange } else { Color.White },
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
