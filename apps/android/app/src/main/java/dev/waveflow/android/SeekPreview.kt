package dev.waveflow.android

import android.content.ContentResolver
import android.os.ParcelFileDescriptor
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 拖动时独立取帧，在线只允许原网络内限量预览；读取失败保留时间提示。 */
private suspend fun readFrames(
    resolver: ContentResolver,
    player: LocalPlayer, app: WaveFlowApp,
    controls: PlayerControls,
    frames: LruCache<Int, ImageBitmap>,
    display: (ImageBitmap) -> Unit,
) {
    val source = player.streamForPreview
    var preview: OnlineFile? = null
    var descriptor: ParcelFileDescriptor? = null
    try {
        val reader = MediaMetadataRetriever()
        try {
            snapshotFlow { controls.preview }.filterNotNull().conflate().collect { requested ->
                frames.get(requested)?.let {
                    if (controls.preview == requested) {
                        display(it)
                    }
                    return@collect
                }
                delay(if (source == null) { 55L } else { 160L })
                val second = controls.preview ?: return@collect
                frames.get(second)?.let {
                    display(it)
                    return@collect
                }
                if (descriptor == null) {
                    descriptor = if (source == null) {
                        resolver.openFileDescriptor(player.uri, "r")
                    } else {
                        val remote = source.previewFile(app) ?: throw IOException()
                        preview = remote
                        remote.open(app)
                    }
                    val handle = descriptor ?: throw IOException()
                    if (source != null && preview?.matches(source) != true) {
                        throw IOException()
                    }
                    reader.setDataSource(handle.fileDescriptor)
                }
                currentCoroutineContext().ensureActive()
                val frame = reader.getScaledFrameAtTime(
                    second * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 384, 216,
                ) ?: return@collect
                currentCoroutineContext().ensureActive()
                val bitmap = frame.asImageBitmap()
                frames.put(second, bitmap)
                val target = controls.preview
                if (target != null && abs(target - second) <= 2) {
                    display(bitmap)
                }
            }
        } finally {
            reader.release()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        return
    } catch (_: RuntimeException) {
        return
    } finally {
        preview?.close()
        runCatching { descriptor?.close() }
    }
}

/** 持续拖动才取缩略帧，快点或不支持取帧的格式只显示目标时间。 */
@Composable
internal fun SeekPreview(player: LocalPlayer, controls: PlayerControls, modifier: Modifier) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val readerLock = remember(player) { Mutex() }
    val frames = remember(player) { LruCache<Int, ImageBitmap>(6) }
    val active = controls.scrubbing
    var frame by remember(player) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(player, active) {
        if (active) {
            frame = controls.preview?.let(frames::get)
        }
    }
    LaunchedEffect(player, player.online && active) {
        if (player.online && !active) {
            return@LaunchedEffect
        }
        do {
            snapshotFlow { controls.scrubbing }.first { it }
            delay(if (player.online) { 190L } else { 40L })
            if (controls.scrubbing) {
                withContext(Dispatchers.IO) {
                    readerLock.withLock {
                        readFrames(app.contentResolver, player, app, controls, frames) { frame = it }
                    }
                }
                snapshotFlow { controls.scrubbing }.first { !it }
            }
        } while (!player.online)
    }
    AnimatedVisibility(
        visible = active, modifier = modifier,
        enter = fadeIn(tween(100)) + scaleIn(tween(120), initialScale = 0.92f),
        exit = fadeOut(tween(90)),
    ) {
        val shape = RoundedCornerShape(18.dp)
        Column(
            Modifier.widthIn(max = 240.dp).width(IntrinsicSize.Max).widthIn(min = 182.dp)
                .clip(shape).background(Panel.copy(alpha = 0.96f))
                .border(1.dp, Color.White.copy(alpha = 0.16f), shape).animateContentSize(tween(130)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            frame?.let { image ->
                Image(
                    image, stringResource(R.string.seek_frame),
                    Modifier.fillMaxWidth().height(102.dp).background(Color.Black), contentScale = ContentScale.Fit,
                )
            }
            val chapters = player.chapters
            val index = chapters.chapterAt(controls.target)
            if (index >= 0) {
                Text(
                    chapters[index].title.ifBlank { stringResource(R.string.chapter_no, index + 1) },
                    Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp),
                    color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                Modifier.padding(horizontal = 16.dp).padding(top = if (index >= 0) { 2.dp } else { 10.dp }, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(clock(controls.target), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                val change = controls.target - controls.origin
                val sign = if (change < 0) { "−" } else { "+" }
                Text(sign + clock(abs(change)), color = Orange, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            val left = ((player.duration - controls.target).coerceAtLeast(0) / player.speed).toInt()
            Text(stringResource(R.string.remaining_time, clock(left)), Modifier.padding(bottom = 8.dp),
                color = Muted, fontSize = 12.sp, maxLines = 1)
        }
    }
}
