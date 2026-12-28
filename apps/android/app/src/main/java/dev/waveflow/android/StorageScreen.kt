package dev.waveflow.android

import android.content.Context
import android.os.StatFs
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CacheBlue = Color(0xFF75B6FF)
private val OtherGray = Color(0xFF77798A)

private data class Usage(val total: Long, val free: Long, val pictures: Long, val packages: Long) {
    val cleanable get() = pictures + packages
}

/** 只枚举更新器创建的临时包，媒体、封面、字幕和断点均不在清理范围。 */
internal fun updateFiles(directory: File): List<File> = directory.listFiles().orEmpty().filter { file ->
    file.isFile && (file.name == "preview.apk" || (file.name.startsWith("update-") && file.name.endsWith(".part")))
}

/** 区分内存位图与磁盘安装包，容量条只计入实际占用磁盘的文件。 */
private suspend fun usage(context: Context, source: MediaSource): Usage = withContext(Dispatchers.IO) {
    val storage = StatFs(context.filesDir.path)
    val packages = updateFiles(File(context.cacheDir, "updates")).sumOf { it.length() }
    Usage(storage.totalBytes, storage.availableBytes, source.posters.allocatedBytes, packages)
}

/** 仅对成功删除的安装包和已淘汰的位图计数，不处理下载中的视频。 */
private suspend fun clearCache(context: Context, source: MediaSource): Long = withContext(Dispatchers.IO) {
    var removed = source.posters.allocatedBytes
    source.posters.clear()
    for (file in updateFiles(File(context.cacheDir, "updates"))) {
        val bytes = file.length()
        if (file.delete()) {
            removed += bytes
        }
    }
    removed
}

/** 进入时展开容量条，清理完成后仅更新发生变化的分段和数字。 */
@Composable
private fun StorageMeter(usage: Usage?, downloads: Long) {
    val context = LocalContext.current
    val total = usage?.total?.coerceAtLeast(1)?.toFloat() ?: 1f
    val used = usage?.let { it.total - it.free } ?: 0L
    val media = downloads.coerceIn(0L, used)
    val cache = (usage?.packages ?: 0L).coerceAtMost(used - media)
    val mediaShare = animateFloatAsState(media / total, tween(550), label = "mediaUsage")
    val cacheShare = animateFloatAsState((media + cache) / total, tween(550), label = "packageUsage")
    val usedShare = animateFloatAsState(used / total, tween(550), label = "diskUsage")
    Column(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(24.dp)).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.storage_free), color = Muted, fontSize = 14.sp)
        AnimatedContent(usage?.free, label = "availableSpace") { bytes ->
            Text(
                bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—",
                color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold,
            )
        }
        Canvas(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(Color(0xFF393A44))) {
            drawRect(OtherGray, Offset.Zero, Size(size.width * usedShare.value, size.height))
            drawRect(CacheBlue, Offset.Zero, Size(size.width * cacheShare.value, size.height))
            drawRect(Orange, Offset.Zero, Size(size.width * mediaShare.value, size.height))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            for ((label, tint) in listOf(R.string.storage_media to Orange, R.string.storage_cache to CacheBlue, R.string.storage_other to OtherGray)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).background(tint, CircleShape))
                    Text(stringResource(label), color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

/** 缓存明细不带跳转箭头，避免误导为可编辑选项。 */
@Composable
private fun CacheRow(icon: Int, label: Int, bytes: Long?, tint: Color) {
    Row(
        Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingIcon(icon, tint)
        Text(stringResource(label), Modifier.weight(1f), Color.White)
        val value = bytes?.let { Formatter.formatShortFileSize(LocalContext.current, it) } ?: "—"
        Text(value, color = Muted, fontSize = 14.sp)
    }
}

/** 清理缓存无需确认，移除原片仍通过单独的选择和二次确认。 */
@Composable
internal fun StorageScreen(source: MediaSource, copies: List<Video>, enabled: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val idle = enabled && !source.running && !source.restoring && !source.removing && !source.fetchingCaptions
    var managing by remember { mutableStateOf(false) }
    var cleaning by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf<Usage?>(null) }
    LaunchedEffect(copies, idle) {
        snapshot = usage(context, source)
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            Text(stringResource(R.string.storage_title), Modifier.padding(start = 10.dp), Color.White,
                fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            StorageMeter(snapshot, remember(copies) { copies.sumOf { it.bytes } })
            Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Panel)) {
                SettingsRow(R.drawable.ic_download, R.string.manage_copies, videoSize(copies), copies.isNotEmpty() && idle) {
                    managing = true
                }
            }
            Text(stringResource(R.string.cache_group), Modifier.padding(top = 10.dp), Muted, fontSize = 14.sp)
            Column(Modifier.background(Panel, RoundedCornerShape(20.dp))) {
                CacheRow(R.drawable.ic_clapperboard, R.string.cache_posters, snapshot?.pictures, CacheBlue)
                CacheRow(R.drawable.ic_arrow_down_up, R.string.cache_updates, snapshot?.packages, Color(0xFFB3A4FF))
            }
            val bytes = snapshot?.cleanable ?: 0L
            Button(
                enabled = bytes > 0 && !cleaning,
                modifier = Modifier.fillMaxWidth().height(54.dp).animateContentSize(),
                onClick = {
                    cleaning = true
                    scope.launch {
                        try {
                            val cleared = clearCache(context, source)
                            snapshot = usage(context, source)
                            val message = if ((snapshot?.packages ?: 0L) > 0L) {
                                resources.getString(R.string.cache_failed)
                            } else {
                                resources.getString(R.string.cache_cleared, Formatter.formatShortFileSize(context, cleared))
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        } finally {
                            cleaning = false
                        }
                    }
                },
            ) {
                when {
                    cleaning || snapshot == null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    bytes == 0L -> Text(stringResource(R.string.cache_empty))
                    else -> Text(stringResource(R.string.cache_clear, Formatter.formatShortFileSize(context, bytes)))
                }
            }
            Text(stringResource(R.string.cache_safe), Modifier.align(Alignment.CenterHorizontally), Muted, fontSize = 13.sp)
        }
    }
    if (managing && idle) {
        ManageCopies(copies, source) { managing = false }
    }
}
