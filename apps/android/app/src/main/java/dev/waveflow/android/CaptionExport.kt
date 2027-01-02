package dev.waveflow.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun captionExportName(label: String, extension: String): String {
    val name = label.substringAfter(" · ").substringAfterLast('/').substringAfterLast('\\')
        .substringBeforeLast('.')
        .filterNot { it.isISOControl() || it in """\/:*?"<>|""" }
        .trim(' ', '.').ifBlank { "WaveFlow" }
    var end = name.length
    while (name.substring(0, end).toByteArray().size > 220) {
        end = name.offsetByCodePoints(end, -1)
    }
    return name.take(end) + "." + extension
}

internal suspend fun exportCaption(context: Context, file: File, label: String): Uri = withContext(Dispatchers.IO) {
    val source = file.canonicalFile
    if (source.parentFile?.parentFile != File(context.filesDir, "captions").canonicalFile ||
        !source.isFile || source.length() !in 1L..4_194_304L || source.extension !in setOf("ass", "srt", "vtt")) {
        throw IOException()
    }
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, captionExportName(label, source.extension))
        put(MediaStore.Downloads.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(source.extension)
            ?: "application/octet-stream")
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WaveFlow")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
    var published = false
    try {
        source.inputStream().use { input ->
            val length = input.channel.size()
            if (length !in 1L..4_194_304L) { throw IOException() }
            val output = resolver.openOutputStream(target) ?: throw IOException()
            if (output.use { input.copyTo(it) } != length) { throw IOException() }
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        if (resolver.update(target, values, null, null) != 1) { throw IOException() }
        published = true
        target
    } finally {
        if (!published) { resolver.delete(target, null, null) }
    }
}

@Composable
internal fun CaptionExportButton(file: File, label: String) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember(file) { mutableStateOf(false) }
    TextButton(enabled = !saving, onClick = {
        if (saving) { return@TextButton }
        saving = true
        scope.launch {
            val result = try {
                exportCaption(context, file, label)
                R.string.caption_exported
            } catch (_: IOException) {
                R.string.caption_export_failed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                R.string.caption_export_failed
            } finally {
                saving = false
            }
            Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
        }
    }) {
        Text(stringResource(R.string.caption_export), color = if (saving) { Color.Gray } else { Orange },
            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
