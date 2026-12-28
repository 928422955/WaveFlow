package dev.waveflow.android

import android.content.ContentResolver
import android.media.MediaMetadataRetriever
import android.net.Uri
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 拖动期间只打开本地文件的独立描述符；不改变播放器读指针，不回源或写入磁盘。 */
private suspend fun readFrames(
    resolver: ContentResolver,
    uri: Uri,
    controls: PlayerControls,
    display: (ImageBitmap) -> Unit,
) {
    if (uri.scheme != ContentResolver.SCHEME_FILE && uri.scheme != ContentResolver.SCHEME_CONTENT) {
        return
    }
    try {
        val reader = MediaMetadataRetriever()
        try {
            resolver.openFileDescriptor(uri, "r")?.use { reader.setDataSource(it.fileDescriptor) } ?: return
            snapshotFlow { controls.preview }.filterNotNull().conflate().collect { second ->
                currentCoroutineContext().ensureActive()
                val frame = reader.getScaledFrameAtTime(
                    second * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 384, 216,
                ) ?: return@collect
                currentCoroutineContext().ensureActive()
                display(frame.asImageBitmap())
                delay(100)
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
    }
}

/** 持续拖动才取缩略帧，快点或不支持取帧的格式只显示目标时间。 */
@Composable
internal fun SeekPreview(player: LocalPlayer, controls: PlayerControls, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val readerLock = remember(player) { Mutex() }
    val active = controls.scrubbing
    AnimatedVisibility(
        visible = active, modifier = modifier,
        enter = fadeIn(tween(100)) + scaleIn(tween(120), initialScale = 0.92f),
        exit = fadeOut(tween(90)),
    ) {
        var frame by remember(player) { mutableStateOf<ImageBitmap?>(null) }
        if (active && !player.online) {
            LaunchedEffect(player) {
                frame = null
                delay(130)
                withContext(Dispatchers.IO) {
                    readerLock.withLock {
                        readFrames(resolver, player.uri, controls) { frame = it }
                    }
                }
            }
        }
        val shape = RoundedCornerShape(18.dp)
        Column(
            Modifier.width(IntrinsicSize.Max).widthIn(min = 182.dp)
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
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(clock(controls.target), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                val change = controls.target - controls.origin
                val sign = if (change < 0) { "−" } else { "+" }
                Text(sign + clock(abs(change)), color = Orange, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
