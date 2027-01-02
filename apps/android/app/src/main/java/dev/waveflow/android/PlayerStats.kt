package dev.waveflow.android

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal data class PlayerSample(
    val decoder: String, val fps: Double?, val decoderDrops: Int, val outputDrops: Int, val bitrate: Double?,
    val ahead: Double?, val bytes: Long?, val read: Double? = null,
    val firstFrameMs: Long? = null, val stalls: Int = 0, val rebufferMs: Long = 0,
    val bottleneck: Int? = null, val syncMs: Int? = null,
) {
    private val driftDirection get() = when {
        syncMs == null -> 0
        syncMs > 250 -> 1
        syncMs < -250 -> -1
        else -> 0
    }

    fun outputBehind(previous: PlayerSample?): Boolean =
        previous != null && driftDirection > 0 && desyncedSince(previous) && outputDrops - previous.outputDrops >= 3

    fun desyncedSince(previous: PlayerSample): Boolean =
        driftDirection != 0 && driftDirection == previous.driftDirection
}

internal fun PlayerSample.diagnose(previous: PlayerSample?, buffering: Boolean): Int? = when {
    previous == null -> null
    bytes != null && (buffering || stalls > previous.stalls) && (ahead ?: 0.0) < 1.0 -> R.string.performance_network
    desyncedSince(previous) -> R.string.performance_desync
    decoderDrops - previous.decoderDrops >= 3 -> R.string.performance_decoder
    outputDrops - previous.outputDrops >= 3 -> R.string.performance_output
    else -> null
}

private fun Double?.metric(): String =
    if (this != null && isFinite()) { String.format(Locale.ROOT, "%.1f", this) } else { "—" }

/** 隐藏时停止采样；拖动只移动统计卡，不拦截卡片外的播放手势。 */
@Composable
internal fun PlayerStats(player: LocalPlayer, modifier: Modifier) {
    val sample by produceState<PlayerSample?>(null, player) {
        var before = SystemClock.elapsedRealtime()
        while (true) {
            val current = player.stats() ?: break
            val last = value?.bytes
            val now = SystemClock.elapsedRealtime()
            val read = if (current.bytes != null && last != null && current.bytes >= last && now > before) {
                (current.bytes - last) * 0.008 / (now - before)
            } else { null }
            value = current.copy(read = read, bottleneck = current.diagnose(value, player.buffering))
            before = now
            delay(1500)
        }
    }
    val data = sample ?: return
    var folded by remember(player) { mutableStateOf(false) }
    var position by remember(player) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    BoxWithConstraints(modifier) {
        val width = (constraints.maxWidth - size.width).coerceAtLeast(0).toFloat()
        val height = (constraints.maxHeight - size.height).coerceAtLeast(0).toFloat()
        val action = if (folded) { R.string.quality_expand } else { R.string.quality_fold }
        Column(Modifier.offset {
            IntOffset(position.x.coerceIn(0f, width).roundToInt(), position.y.coerceIn(0f, height).roundToInt())
        }.onSizeChanged { size = it }.testTag("player-stats")
            .background(Color.Black.copy(alpha = 0.70f), RoundedCornerShape(10.dp))
            .pointerInput(width, height) {
                detectDragGestures { event, delta ->
                    event.consume()
                    position = Offset((position.x.coerceIn(0f, width) + delta.x).coerceIn(0f, width),
                        (position.y.coerceIn(0f, height) + delta.y).coerceIn(0f, height))
                }
            }.clickable(onClickLabel = stringResource(action)) { folded = !folded }
            .heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text("${data.decoder}   ·   ${data.fps.metric()} fps", color = Color.White, fontSize = 12.sp)
            if (!folded) {
                data.bottleneck?.let { label ->
                    val offset = if (label == R.string.performance_desync && data.syncMs != null) {
                        "  ${abs(data.syncMs.toLong())} ms"
                    } else { "" }
                    Text(stringResource(label) + offset, color = Orange, fontSize = 11.sp)
                }
                data.firstFrameMs?.let {
                    Text("${stringResource(R.string.first_frame_time)}  $it ms",
                        color = Color.LightGray, fontSize = 11.sp)
                }
                if (data.stalls > 0 || data.rebufferMs > 0) {
                    val fill = String.format(Locale.ROOT, "%.1f s", data.rebufferMs / 1000.0)
                    Text("${stringResource(R.string.stream_stalls)}  ${data.stalls} · $fill",
                        color = Color.LightGray, fontSize = 11.sp)
                }
                Text("${stringResource(R.string.quality_drop)}  ${data.decoderDrops} / ${data.outputDrops}",
                    color = Color.LightGray, fontSize = 11.sp)
                Text("${stringResource(R.string.video_rate)}  ${data.bitrate.metric()} Mbps",
                    color = Color.LightGray, fontSize = 11.sp)
                if (data.bytes != null) {
                    Text("${stringResource(R.string.quality_read)}  ${data.read.metric()} Mbps",
                        color = Color.LightGray, fontSize = 11.sp)
                    Text("${stringResource(R.string.stream_ahead)}  ${data.ahead.metric()} s",
                        color = Color.LightGray, fontSize = 11.sp)
                }
            }
        }
    }
}
