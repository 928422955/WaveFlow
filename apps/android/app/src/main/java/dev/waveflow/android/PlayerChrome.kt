package dev.waveflow.android

import android.content.pm.ActivityInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val playerClockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

/** 唤出控件时读取本地时间，随后只在整分钟刷新，不跟随影片进度重绘。 */
@Composable
private fun PlayerClock(visible: Boolean) {
    val time by produceState("", visible) {
        while (visible) {
            val now = LocalTime.now()
            value = now.format(playerClockFormat)
            delay(60_000L - now.second * 1000L - now.nano / 1_000_000L)
        }
    }
    Text(time, Modifier.testTag("player-clock").padding(horizontal = 10.dp), color = Color.White,
        fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
}

/** 左右等宽，长片名截断和锁定按钮显隐都不改变时钟的中心位置。 */
@Composable
internal fun PlayerHeader(
    player: LocalPlayer, title: String, back: () -> Unit, open: (PlayerPanel) -> Unit, controls: PlayerControls,
    visible: Boolean,
) {
    Row(Modifier.fillMaxWidth().testTag("player-header"), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            LocalIconButton(R.drawable.ic_back, R.string.back, click = back)
            Text(
                title, Modifier.weight(1f).padding(start = 8.dp), color = Color.White,
                fontSize = 17.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        PlayerClock(visible)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
            if (player.ready && !player.paused && !player.completed) {
                LocalIconButton(R.drawable.ic_unlocked, R.string.lock_controls) {
                    controls.locked = true
                    controls.visible = true
                    controls.hint = ""
                    controls.interaction++
                }
            }
            LocalIconButton(R.drawable.ic_more, R.string.play_tools, enabled = player.ready) { open(PlayerPanel.INFO) }
        }
    }
}

/** 快进回退采用方向环和数字，按压只缩放控件图层。 */
@Composable
private fun SkipButton(player: LocalPlayer, forward: Boolean, controls: PlayerControls) {
    val step = if (forward) { player.gestures.forward } else { player.gestures.rewind }
    val label = stringResource(if (forward) { R.string.forward } else { R.string.rewind }, step)
    val enabled = player.duration > 0 && !player.completed
    val press = remember { MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down) { 0.8f } else { 1f }, label = "skipPress")
    IconButton(
        enabled = enabled, interactionSource = press,
        modifier = Modifier.size(54.dp).semantics { contentDescription = label }.graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = if (enabled) { 1f } else { 0.35f }
        }.clip(CircleShape).background(Color.Black.copy(alpha = 0.30f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape),
        onClick = {
            controls.skip(player, if (forward) { step } else { -step })
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_replay10), null,
                Modifier.size(34.dp).graphicsLayer { scaleX = if (forward) { -1f } else { 1f } }, Color.White,
            )
            Text(step.toString(), Modifier.padding(top = 1.dp), Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        }
    }
}

/** 播放按钮保留固定触控区域，状态变化只切换内部图标。 */
@Composable
internal fun Transport(player: LocalPlayer, controls: PlayerControls) {
    val action = when {
        player.completed -> R.string.replay
        player.paused -> R.string.play
        else -> R.string.pause
    }
    val press = remember { MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down) { 0.88f } else { 1f }, label = "playPress")
    Row(Modifier.testTag("player-transport"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(40.dp)) {
        SkipButton(player, false, controls)
        IconButton(
            onClick = { player.toggle(); controls.interaction++ }, interactionSource = press,
            modifier = Modifier.size(72.dp).graphicsLayer { scaleX = scale; scaleY = scale }
                .background(Color.Black.copy(alpha = 0.52f), CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape),
        ) {
            Crossfade(action, animationSpec = tween(130), label = "playState") { state ->
                val icon = if (state == R.string.pause) { R.drawable.ic_pause } else { R.drawable.ic_play }
                Icon(
                    painterResource(icon), stringResource(state),
                    Modifier.size(if (icon == R.drawable.ic_play) { 32.dp } else { 30.dp })
                        .graphicsLayer { translationX = if (icon == R.drawable.ic_play) { 1.5.dp.toPx() } else { 0f } },
                    Color.White,
                )
            }
        }
        SkipButton(player, true, controls)
    }
}

/** 仅进度条订阅时钟，未松手时显示本地预览，不反复让解码器定位。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Timeline(player: LocalPlayer, controls: PlayerControls) {
    val preview = controls.preview
    val time = preview ?: player.displaySeconds
    val duration = player.duration.coerceAtLeast(1)
    val label = stringResource(R.string.player_time)
    val thumbSize by animateDpAsState(if (controls.scrubbing) { 20.dp } else { 14.dp }, tween(120), label = "thumb")
    val thickness by animateDpAsState(if (controls.scrubbing) { 7.dp } else { 4.dp }, tween(120), label = "track")
    val touches = remember { MutableInteractionSource() }
    var sliding by remember { mutableStateOf(false) }
    LaunchedEffect(touches) {
        touches.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> sliding = true
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    sliding = false
                    controls.finish(player, interaction is DragInteraction.Stop)
                }
            }
        }
    }
    Slider(
        interactionSource = touches,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        value = time.toFloat(),
        valueRange = 0f..duration.toFloat(),
        enabled = player.duration > 0 && !player.completed,
        onValueChange = { controls.previewAt(player, it.roundToInt()) },
        onValueChangeFinished = {
            if (!sliding && controls.scrubbing) {
                controls.finish(player, true)
            }
        },
        thumb = {
            Box(
                Modifier.size(thumbSize).background(Orange.copy(alpha = if (controls.scrubbing) { 0.26f } else { 0.18f }), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(if (controls.scrubbing) { 11.dp } else { 8.dp })
                        .background(Color.White, CircleShape),
                )
            }
        },
        track = {
            val fraction = (time.toFloat() / duration).coerceIn(0f, 1f)
            val chapters = player.chapters
            Box(Modifier.fillMaxWidth().height(thickness).background(Color.White.copy(alpha = 0.18f), CircleShape)
                .drawWithCache {
                    val gap = 5.dp.toPx()
                    val stroke = 1.25.dp.toPx()
                    val trackWidth = size.width
                    val positions = buildList<Float> {
                        var previous = 0f
                        for (chapter in chapters) {
                            val offset = trackWidth * chapter.second / duration
                            if (offset - previous >= gap && trackWidth - offset >= gap) {
                                add(offset)
                                previous = offset
                            }
                        }
                    }
                    onDrawWithContent {
                        drawContent()
                        for (offset in positions) {
                            drawLine(Color.White.copy(alpha = 0.58f), Offset(offset, 0f), Offset(offset, size.height), stroke)
                        }
                    }
                }) {
                Box(
                    Modifier.fillMaxWidth(fraction).height(thickness)
                        .background(Brush.horizontalGradient(listOf(Color(0xFFFFB067), Orange)), CircleShape),
                )
            }
        },
    )
}

/** 复用现有时间格式，同时将拖动中的预览与实际解码位置分开。 */
@Composable
private fun TimeLabel(player: LocalPlayer, controls: PlayerControls, modifier: Modifier) {
    Text(
        "${clock(controls.preview ?: player.displaySeconds)} / ${clock(player.duration)}",
        modifier, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1,
    )
}

/** 时间和播放工具共用进度条左右边线；窄屏把时间独立成行，避免挤压按钮。 */
@Composable
internal fun PlayerFooter(
    player: LocalPlayer,
    controls: PlayerControls,
    endNotice: Int?,
    landscape: Boolean,
    compact: Boolean,
    openTracks: () -> Unit,
    openQuality: () -> Unit,
    openAspect: () -> Unit,
    qualityOpen: Boolean,
    rates: Boolean,
    positionSpeed: (Int) -> Unit,
    openRates: () -> Unit,
) {
    val activity = LocalActivity.current
    Column(Modifier.fillMaxWidth().testTag("player-footer")) {
        val separateTime = compact
        if (separateTime) {
            TimeLabel(player, controls, Modifier.padding(horizontal = 12.dp))
        }
        Box(Modifier.padding(horizontal = 6.dp)) {
            Timeline(player, controls)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (!separateTime) {
                TimeLabel(player, controls, Modifier.weight(1f).padding(start = 12.dp))
            }
            if (separateTime) {
                Spacer(Modifier.weight(1f))
            }
            LocalIconButton(
                R.drawable.ic_tune, R.string.player_playback,
                modifier = Modifier.testTag("quality-button"),
                tint = if (qualityOpen) { Orange } else { Color.White },
                enabled = player.ready && !player.completed,
                click = openQuality,
            )
            val speed = stringResource(R.string.player_speed)
            val speedPress = remember { MutableInteractionSource() }
            val speedDown by speedPress.collectIsPressedAsState()
            val speedScale by animateFloatAsState(if (speedDown) { 0.94f } else { 1f }, label = "speedPress")
            val speedColor by animateColorAsState(
                if (!rates && player.speed == 1.0) { Color.White } else { Orange },
                label = "speedColor",
            )
            Box(
                Modifier.height(48.dp).widthIn(min = 56.dp).onPlaced { coordinates ->
                    positionSpeed((coordinates.positionInParent().x + coordinates.size.width / 2f).roundToInt())
                }.semantics { contentDescription = speed }
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = speedPress,
                        indication = null,
                        role = Role.Button,
                        onClick = openRates,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.height(34.dp).graphicsLayer {
                        scaleX = speedScale
                        scaleY = speedScale
                    }.clip(CircleShape)
                        .background(if (rates) { Orange.copy(alpha = 0.16f) } else { Color.Black.copy(alpha = 0.24f) })
                        .border(1.dp, if (rates) { Orange.copy(alpha = 0.4f) } else { Color.White.copy(alpha = 0.08f) }, CircleShape)
                        .padding(horizontal = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(rateLabel(player.speed), color = speedColor, fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp, maxLines = 1)
                }
            }
            CaptionButton(player, controls, openTracks)
            val mode = player.framing
            val current = mode.label?.let { stringResource(it) } ?: mode.key
            LocalIconButton(
                R.drawable.ic_aspect, R.string.framing,
                modifier = Modifier.semantics { stateDescription = current },
                tint = if (mode != VideoFrame.ORIGINAL || player.zoom != 1f) { Orange } else { Color.White },
                enabled = player.ready,
                click = openAspect,
            )
            val turn = animateFloatAsState(if (landscape) { 90f } else { 0f }, tween(240), label = "rotate-direction")
            val rotation = if (landscape) { R.string.player_portrait } else { R.string.player_landscape }
            LocalIconButton(
                R.drawable.ic_rotate_screen, rotation,
                iconModifier = Modifier.graphicsLayer { rotationZ = turn.value },
                click = {
                    controls.interaction++
                    activity?.requestedOrientation = if (landscape) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                },
            )
        }
        if (endNotice != null) {
            Text(stringResource(endNotice), Modifier.padding(horizontal = 12.dp), color = Orange, fontSize = 14.sp)
        }
    }
}

/** 轻点选轨，长按快速开关；没有现成字幕时直接打开查找入口，不向服务发出请求。 */
@Composable
private fun CaptionButton(player: LocalPlayer, controls: PlayerControls, open: () -> Unit) {
    val enabled = player.ready && !player.completed
    val shown = stringResource(R.string.sub_on)
    val hidden = stringResource(R.string.sub_off)
    val color by animateColorAsState(if (player.subtitlesEnabled) { Orange } else { Color.White }, label = "cc-enabled")
    val background by animateColorAsState(
        if (player.subtitlesEnabled) { Orange.copy(alpha = 0.14f) } else { Color.Black.copy(alpha = 0.24f) },
        label = "cc-background",
    )
    val border by animateColorAsState(
        if (player.subtitlesEnabled) { Orange.copy(alpha = 0.28f) } else { Color.White.copy(alpha = 0.08f) },
        label = "cc-border",
    )
    Box(
        Modifier.size(48.dp).clip(CircleShape).semantics {
            if (player.subtitles.isNotEmpty()) {
                stateDescription = if (player.subtitlesEnabled) { shown } else { hidden }
            }
        }.combinedClickable(
            enabled = enabled, role = Role.Button,
            onClick = open,
            onLongClickLabel = stringResource(when {
                player.subtitles.isEmpty() -> R.string.tracks
                player.subtitlesEnabled -> R.string.sub_hide
                else -> R.string.sub_toggle
            }),
            onLongClick = {
                if (player.subtitles.isEmpty()) {
                    open()
                } else {
                    player.toggleSubtitles()
                    controls.feedback(R.drawable.ic_cc, if (player.subtitlesEnabled) { shown } else { hidden })
                }
            },
        ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).graphicsLayer { alpha = if (enabled) { 1f } else { 0.36f } }
                .clip(CircleShape).background(background).border(1.dp, border, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_cc), stringResource(R.string.tracks), Modifier.size(21.dp), color)
        }
    }
}
