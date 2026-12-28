package dev.waveflow.android

import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected as isSelected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import kotlinx.coroutines.delay

/** 原生画面独立于控制层，隐藏菜单或切换音轨不重建 Surface。 */
@Composable
internal fun Playback(
    player: LocalPlayer,
    title: String,
    back: () -> Unit,
    episode: Episode?,
    next: Video?,
    play: (Video) -> Unit,
) {
    var visible by remember { mutableStateOf(true) }
    var tracksOpen by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    BackHandler {
        if (tracksOpen) {
            tracksOpen = false
        } else {
            back()
        }
    }
    LaunchedEffect(player, player.completed, player.paused, player.failed) {
        while (!player.failed && !player.completed && !player.paused) {
            player.updateClock()
            delay(500)
        }
        visible = true
    }
    LaunchedEffect(visible, interaction, tracksOpen, player.paused, player.completed, dragging != null) {
        if (visible && !tracksOpen && !player.paused && !player.completed && dragging == null) {
            delay(4500)
            visible = false
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context -> SurfaceView(context).apply { holder.addCallback(player) } },
            modifier = Modifier.fillMaxSize(),
        )
        val toggle = stringResource(R.string.toggle_controls)
        Box(Modifier.fillMaxSize().semantics { contentDescription = toggle }.clickable {
            if (tracksOpen) {
                tracksOpen = false
            } else {
                visible = !visible
            }
        })
        if (player.failed) {
            Text(stringResource(R.string.cannot_open), Modifier.align(Alignment.Center), color = Color.White)
        }
        AnimatedVisibility(
            visible = (visible && !tracksOpen) || player.failed,
            enter = fadeIn(tween(160)), exit = fadeOut(tween(130)),
        ) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                        .safeDrawingPadding().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundIcon(R.drawable.ic_close, R.string.back, click = back)
                    Text(title, Modifier.padding(horizontal = 10.dp), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!player.failed) {
                    Transport(player, Modifier.align(Alignment.Center)) { interaction++ }
                    Column(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.84f))))
                            .safeDrawingPadding().padding(horizontal = 20.dp, vertical = 6.dp),
                    ) {
                        if (episode != null && episode.number < episode.last) {
                            if (next != null) {
                                TextButton(onClick = { play(next) }) {
                                    Text(stringResource(R.string.next_episode) + " · " + next.title, maxLines = 1)
                                }
                            }
                            if (next == null && player.completed) {
                                Text(stringResource(R.string.missing_episode), color = Orange)
                            }
                        }
                        Slider(
                            value = dragging ?: player.seconds.toFloat(),
                            valueRange = 0f..player.duration.coerceAtLeast(1).toFloat(),
                            enabled = player.duration > 0 && !player.completed,
                            onValueChange = { dragging = it },
                            onValueChangeFinished = {
                                dragging?.let { player.seek(it.toInt()) }
                                dragging = null
                            },
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${clock(dragging?.toInt() ?: player.seconds)} / ${clock(player.duration)}",
                                Modifier.weight(1f), color = Color.White, fontSize = 14.sp,
                            )
                            RoundIcon(R.drawable.ic_cc, R.string.tracks, !player.completed) {
                                player.refreshTracks()
                                tracksOpen = true
                            }
                            val fit = if (player.cropped) {
                                R.string.fit
                            } else {
                                R.string.fill
                            }
                            RoundIcon(R.drawable.ic_expand, fit) {
                                player.toggleCrop()
                                interaction++
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = tracksOpen,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = fadeIn() + slideInHorizontally { width -> width / 3 },
            exit = fadeOut() + slideOutHorizontally { width -> width / 3 },
        ) {
            TrackPicker(player, Modifier) { tracksOpen = false }
        }
    }
}

/** 快进与回退以已确认的时钟为准，不把预览时间写进断点。 */
@Composable
private fun Transport(player: LocalPlayer, modifier: Modifier, interacted: () -> Unit) {
    val action = when {
        player.completed -> R.string.replay
        player.paused -> R.string.play
        else -> R.string.pause
    }
    val symbol = if (action == R.string.pause) {
        R.drawable.ic_pause
    } else {
        R.drawable.ic_play
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        val enabled = player.duration > 0 && !player.completed
        val shade = Color.Black.copy(alpha = 0.47f)
        val rewind = stringResource(R.string.rewind)
        val forward = stringResource(R.string.forward)
        IconButton(
            onClick = { player.seek(player.seconds - 10); interacted() },
            enabled = enabled,
            modifier = Modifier.background(shade, CircleShape).semantics { contentDescription = rewind },
        ) { Text("−10", color = Color.White, fontWeight = FontWeight.Bold) }
        IconButton(
            onClick = { player.toggle(); interacted() },
            modifier = Modifier.size(68.dp).background(shade, CircleShape),
        ) {
            Icon(painterResource(symbol), stringResource(action), Modifier.size(30.dp), Color.White)
        }
        IconButton(
            onClick = { player.seek(player.seconds + 10); interacted() },
            enabled = enabled,
            modifier = Modifier.background(shade, CircleShape).semantics { contentDescription = forward },
        ) { Text("+10", color = Color.White, fontWeight = FontWeight.Bold) }
    }
}

/** 面板直接读取当前文件轨道，音轨与字幕的相同编号互不影响。 */
@Composable
private fun TrackPicker(player: LocalPlayer, modifier: Modifier, dismiss: () -> Unit) {
    var sound by remember { mutableStateOf(false) }
    val tracks = if (sound) {
        player.audio
    } else {
        player.subtitles
    }
    Column(
        modifier.safeDrawingPadding().padding(14.dp).widthIn(max = 350.dp).fillMaxWidth()
            .background(Panel.copy(alpha = 0.97f), RoundedCornerShape(22.dp)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            for (kind in listOf(false, true)) {
                val label = if (kind) {
                    R.string.audio
                } else {
                    R.string.subtitles
                }
                val color = if (sound == kind) {
                    Orange
                } else {
                    Muted
                }
                TextButton(onClick = { sound = kind }, Modifier.weight(1f)) {
                    Text(stringResource(label), color = color)
                }
            }
            RoundIcon(R.drawable.ic_close, R.string.dismiss, click = dismiss)
        }
        LazyColumn {
            if (!sound) {
                item {
                    TrackRow(stringResource(R.string.sub_off), "", tracks.none { it.selected }) {
                        player.selectTrack(false, null)
                    }
                }
            }
            if (sound && tracks.isEmpty()) {
                item { Text(stringResource(R.string.no_audio), Modifier.padding(14.dp), color = Muted) }
            }
            items(tracks, key = { it.id }) { track ->
                val name = track.name.ifBlank { stringResource(R.string.track_number, track.id) }
                TrackRow(name, track.codec, track.selected) { player.selectTrack(sound, track.id) }
            }
        }
    }
}

/** 选中状态使用原生回读值，同时展示封装内的编码类型。 */
@Composable
private fun TrackRow(name: String, codec: String, selected: Boolean, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().semantics { isSelected = selected }
            .clickable(onClick = choose).padding(horizontal = 14.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val color = if (selected) {
            Orange
        } else {
            Color.White
        }
        Text(name, Modifier.weight(1f), color, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(codec, color = Muted, fontSize = 12.sp)
        if (selected) {
            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp), Orange)
        }
    }
}

/** 短片按分秒显示，超过一小时补齐小时位。 */
internal fun clock(seconds: Int): String {
    if (seconds < 3600) {
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    }
    return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
