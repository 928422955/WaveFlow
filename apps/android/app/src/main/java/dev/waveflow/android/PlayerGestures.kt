package dev.waveflow.android

import android.os.SystemClock
import android.provider.Settings
import android.view.Window
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private enum class Axis { TIME, LIGHT, SOUND }

internal class PlayerControls {
    var visible by mutableStateOf(true)
    var locked by mutableStateOf(false)
    private var lastSkipAt = 0L
    private var skipped = 0
    var interaction by mutableIntStateOf(0)
    var scrubbing by mutableStateOf(false)
        private set
    var origin by mutableIntStateOf(0)
        private set
    var target by mutableIntStateOf(0)
        private set
    val preview get() = if (scrubbing) { target } else { null }
    private var priorRate by mutableStateOf<Double?>(null)
    val holding get() = priorRate != null
    var dragging by mutableStateOf(false)
    var hint by mutableStateOf("")
    var mirrored by mutableStateOf(false)
    var symbol by mutableIntStateOf(R.drawable.ic_play)

    /** 仅在实际提速时保存原速，重复长按不覆盖恢复值。 */
    fun beginHold(player: LocalPlayer) {
        val rate = player.gestures.holdRate
        if (holding || !player.ready || player.paused || player.completed || player.closing ||
            player.failed || player.speed >= rate
        ) {
            return
        }
        priorRate = player.speed
        player.setRate(rate, temporary = true)
        feedback(R.drawable.ic_next, rateLabel(rate))
    }

    /** 松手、系统取消和切入小窗共用恢复逻辑，不能复写按季保存的速度。 */
    fun releaseHold(player: LocalPlayer) {
        val rate = priorRate ?: return
        priorRate = null
        player.setRate(rate, temporary = true)
        hint = ""
        interaction++
    }

    /** 连续同向跳转按实际可跳秒数累加，反向或拖动后重新计算。 */
    fun skip(player: LocalPlayer, step: Int) {
        if (!player.ready || player.completed || player.duration <= 0) {
            return
        }
        val start = player.displaySeconds
        val target = (start + step).coerceIn(0, player.duration)
        val now = SystemClock.uptimeMillis()
        if (now - lastSkipAt > 750L || skipped * step <= 0 || hint.isEmpty() || symbol != R.drawable.ic_replay10) {
            skipped = 0
        }
        skipped += target - start
        lastSkipAt = now
        if (start != target) {
            player.seek(target)
        }
        val sign = if (step > 0) { "+" } else { "−" }
        feedback(R.drawable.ic_replay10, sign + clock(abs(skipped)), forward = step > 0)
    }

    /** 反馈只延续到本次交互结束，不会永久阻挡字幕。 */
    fun feedback(icon: Int, message: String, forward: Boolean = false) {
        mirrored = forward
        symbol = icon
        hint = message
        if (!dragging) {
            interaction++
        }
    }

    /** 暂存一次拖动的起点和目标，松手后仅保留数值供卡片淡出。 */
    fun previewAt(player: LocalPlayer, second: Int) {
        if (!scrubbing) {
            origin = player.displaySeconds
            scrubbing = true
            hint = ""
        }
        target = second
    }

    /** 手指松开才发出单次精确定位，系统取消手势时丢弃预览。 */
    fun finish(player: LocalPlayer, commit: Boolean) {
        if (commit) {
            preview?.let(player::seek)
        }
        scrubbing = false
        dragging = false
        hint = ""
        interaction++
    }
}

/** 双击两侧跳转，中间切换暂停；长按仅临时加速，松手和取消都恢复原速。 */
@Composable
internal fun PlayerGestures(player: LocalPlayer, controls: PlayerControls, window: Window) {
    val system = LocalViewConfiguration.current
    val touch = remember(system) {
        object : ViewConfiguration by system {
            override val doubleTapTimeoutMillis = system.doubleTapTimeoutMillis.coerceAtMost(210L)
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides touch) {
        GestureSurface(player, controls, window)
    }
}

/** 仅在视频触控区使用较短的单击判定窗口，面板和控件沿用系统手势。 */
@Composable
private fun GestureSurface(player: LocalPlayer, controls: PlayerControls, window: Window) {
    val toggle = stringResource(R.string.toggle_controls)
    val vibration = LocalHapticFeedback.current
    DisposableEffect(player, controls) {
        onDispose { controls.releaseHold(player) }
    }
    val initial = remember(window) { window.attributes.screenBrightness }
    DisposableEffect(window) {
        onDispose {
            if (window.attributes.screenBrightness != initial) {
                window.attributes = window.attributes.apply { screenBrightness = initial }
            }
        }
    }
    if (controls.locked) {
        return
    }
    Box(
        Modifier.fillMaxSize().semantics {
            contentDescription = toggle
            onClick {
                controls.visible = !controls.visible
                true
            }
        }.pointerInput(player) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var pinching = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } > 1 && player.ready && !controls.holding) {
                        val factor = event.calculateZoom()
                        if (!pinching) {
                            controls.finish(player, false)
                            if (player.smartFrame) {
                                player.frame(temporary = true)
                            }
                            pinching = true
                        }
                        controls.dragging = true
                        player.scale(player.zoom * factor)
                        controls.feedback(R.drawable.ic_aspect, "${(player.zoom * 100).roundToInt()}%")
                    }
                    if (pinching) {
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                if (pinching) {
                    controls.dragging = false
                    controls.interaction++
                }
            }
        }.pointerInput(player) {
            detectTapGestures(
                onTap = { controls.visible = !controls.visible },
                onDoubleTap = { point ->
                    if (player.zoom != 1f || player.framing != VideoFrame.ORIGINAL) {
                        player.frame(temporary = true)
                        player.scale(1f)
                        controls.feedback(R.drawable.ic_aspect, "100%")
                        return@detectTapGestures
                    }
                    val fraction = point.x / size.width
                    val skip = when {
                        fraction < 0.35f -> -player.gestures.rewind
                        fraction > 0.65f -> player.gestures.forward
                        else -> 0
                    }
                    if (skip == 0) {
                        player.toggle()
                        controls.visible = player.paused
                        return@detectTapGestures
                    }
                    controls.skip(player, skip)
                },
                onLongPress = {
                    controls.beginHold(player)
                    if (controls.holding) {
                        vibration.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                onPress = {
                    try {
                        tryAwaitRelease()
                    } finally {
                        controls.releaseHold(player)
                    }
                },
            )
        }.pointerInput(player) {
            var axis: Axis? = null
            var start = 0
            var distance = 0f
            detectDragGestures(
                onDragStart = {
                    axis = null
                    distance = 0f
                },
                onDragEnd = { controls.finish(player, true) },
                onDragCancel = { controls.finish(player, false) },
            ) { change, delta ->
                if (controls.holding || !player.ready || player.completed) {
                    return@detectDragGestures
                }
                if (axis == null) {
                    axis = when {
                        abs(delta.x) >= abs(delta.y) -> Axis.TIME
                        change.position.x < size.width / 2 -> Axis.LIGHT
                        else -> Axis.SOUND
                    }
                    start = when (axis) {
                        Axis.LIGHT -> brightness(window)
                        Axis.SOUND -> player.volume
                        else -> player.displaySeconds
                    }
                }
                change.consume()
                controls.dragging = true
                if (axis == Axis.TIME) {
                    distance += delta.x
                    val span = player.duration.coerceAtMost(120)
                    val target = (start + (distance * span / size.width).roundToInt()).coerceIn(0, player.duration)
                    controls.previewAt(player, target)
                    return@detectDragGestures
                }
                distance -= delta.y
                val level = (start + (distance * 150 / size.height).roundToInt()).coerceIn(0, 100)
                if (axis == Axis.LIGHT) {
                    val value = level.coerceAtLeast(2) / 100f
                    if (window.attributes.screenBrightness != value) {
                        window.attributes = window.attributes.apply { screenBrightness = value }
                    }
                    controls.feedback(R.drawable.ic_sun, "${level.coerceAtLeast(2)}%")
                } else {
                    player.adjustVolume(level)
                    controls.feedback(R.drawable.ic_volume, "$level%")
                }
            }
        },
    )
}

/** 优先采用窗口亮度，尚未手调时只读取系统值，不改系统设置。 */
private fun brightness(window: Window): Int {
    val value = window.attributes.screenBrightness
    if (value >= 0f) {
        return (value * 100).roundToInt()
    }
    return Settings.System.getInt(window.context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
}

/** 将快速手势引起的刷新限制在反馈胶囊内。 */
@Composable
internal fun GestureHint(controls: PlayerControls, modifier: Modifier) {
    val active = controls.dragging || controls.holding
    val message = controls.hint
    var last by remember { mutableStateOf("") }
    LaunchedEffect(message, active, controls.interaction) {
        if (message.isNotEmpty()) {
            last = message
            if (!active) {
                delay(750)
                controls.hint = ""
            }
        }
    }
    AnimatedVisibility(
        visible = message.isNotEmpty(), modifier = modifier,
        enter = fadeIn(tween(110)) + scaleIn(initialScale = 0.85f),
        exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.94f),
    ) {
        Row(
            Modifier.background(Panel.copy(alpha = 0.94f), CircleShape).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val label = when (controls.symbol) {
                R.drawable.ic_aspect -> R.string.framing
                R.drawable.ic_volume -> R.string.player_volume
                R.drawable.ic_sun -> R.string.player_brightness
                R.drawable.ic_next -> R.string.player_speed
                R.drawable.ic_cc -> R.string.subtitles
                else -> R.string.player_time
            }
            Icon(
                painterResource(controls.symbol), stringResource(label),
                Modifier.size(22.dp).graphicsLayer { scaleX = if (controls.mirrored) { -1f } else { 1f } }, Orange,
            )
            val value = message.ifEmpty { last }
            val meter = controls.symbol == R.drawable.ic_volume || controls.symbol == R.drawable.ic_sun
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(value, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                if (meter) {
                    val fraction = value.removeSuffix("%").toFloatOrNull()?.div(100f) ?: 0f
                    Box(Modifier.width(92.dp).height(3.dp).background(Color.White.copy(alpha = 0.2f), CircleShape)) {
                        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(3.dp).background(Orange, CircleShape))
                    }
                }
            }
        }
    }
}
