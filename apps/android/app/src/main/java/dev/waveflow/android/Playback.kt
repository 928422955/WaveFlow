package dev.waveflow.android

import android.content.pm.ActivityInfo
import android.view.SurfaceView
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private enum class PlayerPanel { TRACKS, INFO, SEARCH }

/** 视频始终在同一块 Surface 上播放；旋转、控制层动画和手势都不重建解码器。 */
@Composable
internal fun Playback(
    player: LocalPlayer,
    window: Window,
    title: String,
    back: () -> Unit,
    episode: Episode?,
    next: Video?,
    play: (Video) -> Unit,
    initialTracks: Boolean,
) {
    val controls = remember { PlayerControls() }
    var panel by remember { mutableStateOf<PlayerPanel?>(null) }
    var lastPanel by remember { mutableStateOf(PlayerPanel.TRACKS) }
    val dismiss = {
        panel = null
        controls.visible = true
        controls.interaction++
        Unit
    }
    val openPanel: (PlayerPanel) -> Unit = {
        lastPanel = it
        panel = it
        controls.interaction++
    }
    LaunchedEffect(player) {
        if (initialTracks) {
            snapshotFlow { player.ready || player.failed }.first { it }
            if (player.ready && !player.failed) {
                player.refreshTracks()
                openPanel(PlayerPanel.TRACKS)
            }
        }
    }
    BackHandler {
        when (panel) {
            PlayerPanel.SEARCH -> openPanel(PlayerPanel.TRACKS)
            null -> back()
            else -> dismiss()
        }
    }
    LaunchedEffect(player.paused, player.completed, player.failed) {
        if (player.paused || player.completed || player.failed) {
            controls.visible = true
        }
        if (player.completed || player.failed) {
            panel = null
        }
    }
    AutoHide(player, controls, panel != null)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val videoSize = if (!player.cropped && player.aspect in 0.1f..10f) {
            Modifier.aspectRatio(player.aspect)
        } else {
            Modifier.fillMaxSize()
        }
        AndroidView(
            factory = { context -> SurfaceView(context).apply { holder.addCallback(player) } },
            modifier = Modifier.align(Alignment.Center).then(videoSize),
        )
        PlayerGestures(player, controls, window)
        val loading = !player.ready && !player.failed && !player.completed
        var waiting by remember { mutableStateOf(false) }
        LaunchedEffect(loading) {
            if (loading) {
                delay(250)
            }
            waiting = loading
        }
        if (waiting && loading) {
            val label = stringResource(R.string.player_loading)
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(34.dp).semantics { contentDescription = label }, strokeWidth = 3.dp)
        }
        if (player.failed) {
            val message = if (player.online) { R.string.stream_stopped } else { R.string.cannot_open }
            Text(stringResource(message), Modifier.align(Alignment.Center).padding(24.dp), color = Color.White)
        }
        val shown = panel == null && (controls.visible || player.completed) && !controls.dragging && !controls.holding
        BoxWithConstraints(Modifier.fillMaxSize().displayCutoutPadding()) {
            val portrait = maxHeight > maxWidth * 1.35f
            val landscape = maxWidth > maxHeight
            val progress = animateFloatAsState(
                if (shown || player.failed) { 1f } else { 0f },
                tween(if (shown) { 220 } else { 145 }), label = "playerChrome",
            )
            val placed = remember(progress) { derivedStateOf { progress.value > 0f } }
            val compact = maxWidth.value / LocalDensity.current.fontScale < 410
            if (portrait) {
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(maxHeight * 0.33f)
                        .graphicsLayer {
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                            alpha = progress.value
                        }.background(Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xBB16171F), Color(0xFF101118)),
                        )),
                )
            }
            Box(Modifier.align(Alignment.TopCenter).chrome(progress, placed, -1)) {
                PlayerHeader(player, title, landscape, back, openPanel) { controls.interaction++ }
            }
            if (!player.failed) {
                Box(
                    Modifier.align(if (portrait) { Alignment.BottomCenter } else { Alignment.Center })
                        .padding(bottom = if (portrait) { maxHeight * 0.19f } else { 0.dp })
                        .chrome(progress, placed, 0),
                ) {
                    AnimatedVisibility(
                        visible = !controls.scrubbing,
                        enter = fadeIn(tween(150)), exit = fadeOut(tween(90)),
                    ) {
                        if (!loading) {
                            Transport(player, controls)
                        }
                    }
                }
                Box(Modifier.align(Alignment.BottomCenter).chrome(progress, placed, 1)) {
                    if (!loading) {
                        PlayerFooter(player, controls, episode, next, play, portrait, compact, shown, openPanel)
                    }
                }
            }
            GestureHint(controls, Modifier.align(Alignment.Center))
            val topGap = if (portrait && !player.cropped && player.aspect > 0f) {
                (maxHeight - maxWidth / player.aspect) / 2
            } else {
                0.dp
            }
            val previewOffset = when {
                topGap >= 260.dp -> (topGap - maxHeight) / 2 + 34.dp
                landscape -> (-18).dp
                else -> 0.dp
            }
            SeekPreview(player, controls, Modifier.align(Alignment.Center).offset(y = previewOffset))
            val sheet = panel
            if (portrait && sheet != null) {
                val label = when (sheet) {
                    PlayerPanel.TRACKS -> R.string.tracks
                    PlayerPanel.INFO -> R.string.media_info
                    PlayerPanel.SEARCH -> R.string.caption_search
                }
                GestureSheet(
                    label = stringResource(label), dismiss = dismiss, background = Panel,
                    previous = if (sheet == PlayerPanel.SEARCH) { { openPanel(PlayerPanel.TRACKS) } } else { null },
                ) {
                    val frame = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 18.dp)
                    when (sheet) {
                        PlayerPanel.TRACKS -> TrackPicker(player, frame, null) { openPanel(PlayerPanel.SEARCH) }
                        PlayerPanel.INFO -> MediaInfo(player, frame, null)
                        PlayerPanel.SEARCH -> SubtitleSearch(player, title, frame, dismiss) { openPanel(PlayerPanel.TRACKS) }
                    }
                }
            }
            if (!portrait) {
                if (sheet != null) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f)).clickable(onClick = dismiss))
                }
                AnimatedVisibility(
                    visible = sheet != null, modifier = Modifier.align(Alignment.CenterEnd),
                    enter = fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 2 },
                    exit = fadeOut(tween(130)) + slideOutHorizontally(tween(160)) { it / 2 },
                ) {
                    val frame = Modifier.padding(14.dp).widthIn(max = 390.dp).fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp)).background(Panel.copy(alpha = 0.98f)).padding(12.dp)
                    when (lastPanel) {
                        PlayerPanel.TRACKS -> TrackPicker(player, frame, dismiss) { openPanel(PlayerPanel.SEARCH) }
                        PlayerPanel.INFO -> MediaInfo(player, frame, dismiss)
                        PlayerPanel.SEARCH -> SubtitleSearch(player, title, frame, dismiss) { openPanel(PlayerPanel.TRACKS) }
                    }
                }
            }
        }
    }
}

/** 三组控件共用一个动画时钟，完全隐藏时不放置节点，反复唤出无需重新构建滑杆。 */
private fun Modifier.chrome(progress: State<Float>, placed: State<Boolean>, edge: Int): Modifier = layout { measurable, constraints ->
    val content = measurable.measure(constraints)
    layout(content.width, content.height) {
        if (placed.value) {
            content.placeWithLayer(0, 0) {
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = progress.value
                val hidden = 1f - alpha
                if (edge == 0) {
                    scaleX = 1f - hidden * 0.13f
                    scaleY = scaleX
                } else {
                    translationY = edge * hidden * 22.dp.toPx()
                }
            }
        }
    }
}

/** 进度变化不重置隐藏计时；拖动、面板、暂停及缓冲期间不会误收起。 */
@Composable
private fun AutoHide(player: LocalPlayer, controls: PlayerControls, menu: Boolean) {
    val running = player.ready && !player.paused && !player.completed && !player.failed
    val idle = controls.visible && !menu && !controls.dragging && !controls.holding && !controls.scrubbing
    LaunchedEffect(running, idle, controls.interaction) {
        if (running && idle) {
            delay(3600)
            controls.visible = false
        }
    }
}

/** 收起、画面裁剪和横竖屏分别控制；不通过缩放整个视图改变视频比例。 */
@Composable
private fun PlayerHeader(player: LocalPlayer, title: String, landscape: Boolean, back: () -> Unit, open: (PlayerPanel) -> Unit, touched: () -> Unit) {
    val activity = LocalActivity.current
    val shade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent))
    Row(
        Modifier.fillMaxWidth().background(shade).padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = back) {
            Icon(painterResource(R.drawable.ic_down), stringResource(R.string.back), Modifier.size(26.dp), Color.White)
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (player.online) {
                Text(stringResource(R.string.stream_original), color = Color.White.copy(alpha = 0.74f), fontSize = 12.sp)
            }
        }
        Row(Modifier.background(Color.White.copy(alpha = 0.12f), CircleShape), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { player.refreshTracks(); open(PlayerPanel.TRACKS) }, enabled = player.ready && !player.completed) {
                Icon(painterResource(R.drawable.ic_cc), stringResource(R.string.tracks), Modifier.size(25.dp), Color.White)
            }
            IconButton(onClick = { player.toggleCrop(); touched() }) {
                val fit = if (player.cropped) { R.string.fit } else { R.string.fill }
                val icon = if (player.cropped) { R.drawable.ic_fit } else { R.drawable.ic_expand }
                Icon(painterResource(icon), stringResource(fit), Modifier.size(21.dp), Color.White)
            }
            Box(Modifier.width(1.dp).height(18.dp).background(Color.White.copy(alpha = 0.18f)))
            IconButton(onClick = {
                activity?.requestedOrientation = if (landscape) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                touched()
            }) {
                val label = if (landscape) { R.string.player_portrait } else { R.string.player_landscape }
                Icon(painterResource(R.drawable.ic_rotate), stringResource(label), Modifier.size(22.dp), Color.White)
            }
        }
    }
}

/** 快进回退采用方向环和数字，按压只缩放控件图层。 */
@Composable
private fun SkipButton(player: LocalPlayer, forward: Boolean, controls: PlayerControls) {
    val label = stringResource(if (forward) { R.string.forward } else { R.string.rewind })
    val enabled = player.duration > 0 && !player.completed
    val press = remember { MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down) { 0.8f } else { 1f }, label = "skipPress")
    IconButton(
        enabled = enabled, interactionSource = press,
        modifier = Modifier.size(56.dp).semantics { contentDescription = label }.graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = if (enabled) { 1f } else { 0.35f }
        }.background(Color.Black.copy(alpha = 0.32f), CircleShape),
        onClick = {
            val distance = if (forward) { 10 } else { -10 }
            player.seek(player.displaySeconds + distance)
            controls.interaction++
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_replay10), null,
                Modifier.size(32.dp).graphicsLayer { scaleX = if (forward) { -1f } else { 1f } }, Color.White,
            )
            Text("10", Modifier.padding(top = 2.dp), Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
    }
}

/** 播放按钮保留固定触控区域，状态变化只切换内部图标。 */
@Composable
private fun Transport(player: LocalPlayer, controls: PlayerControls) {
    val action = when {
        player.completed -> R.string.replay
        player.paused -> R.string.play
        else -> R.string.pause
    }
    val press = remember { MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down) { 0.88f } else { 1f }, label = "playPress")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(26.dp)) {
        SkipButton(player, false, controls)
        IconButton(
            onClick = { player.toggle(); controls.interaction++ }, interactionSource = press,
            modifier = Modifier.size(72.dp).graphicsLayer { scaleX = scale; scaleY = scale }
                .background(Color.White, CircleShape),
        ) {
            Crossfade(action, animationSpec = tween(130), label = "playState") { state ->
                val icon = if (state == R.string.pause) { R.drawable.ic_pause } else { R.drawable.ic_play }
                Icon(painterResource(icon), stringResource(state), Modifier.size(32.dp), Ink)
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
    val thumbSize by animateDpAsState(if (controls.scrubbing) { 18.dp } else { 12.dp }, tween(120), label = "thumb")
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
            Box(Modifier.size(thumbSize).background(Color.White, CircleShape))
        },
        track = {
            val fraction = (time.toFloat() / duration).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().height(thickness).background(Color.White.copy(alpha = 0.3f), CircleShape)) {
                Box(Modifier.fillMaxWidth(fraction).height(thickness).background(Orange, CircleShape))
            }
        },
    )
}

/** 复用现有时间格式，同时将拖动中的预览与实际解码位置分开。 */
@Composable
private fun TimeLabel(player: LocalPlayer, controls: PlayerControls, modifier: Modifier) {
    Text(
        "${clock(controls.preview ?: player.displaySeconds)} / ${clock(player.duration)}",
        modifier, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
    )
}

/** 横屏压缩底部操作区，竖屏将控制区置于画面之外。 */
@Composable
private fun PlayerFooter(
    player: LocalPlayer,
    controls: PlayerControls,
    episode: Episode?,
    next: Video?,
    play: (Video) -> Unit,
    portrait: Boolean,
    compact: Boolean,
    shown: Boolean,
    open: (PlayerPanel) -> Unit,
) {
    var rates by remember(shown) { mutableStateOf(false) }
    val closeRates = {
        rates = false
        controls.interaction++
        Unit
    }
    BackHandler(enabled = rates && shown, onBack = closeRates)
    val shade = Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = if (portrait) { 0.1f } else { 0.82f })))
    Column(
        Modifier.fillMaxWidth().background(shade).padding(horizontal = 22.dp)
            .padding(bottom = if (portrait) { 32.dp } else { 6.dp }),
    ) {
        Timeline(player, controls)
        if (rates && shown) {
            InlineRates(player, closeRates)
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TimeLabel(player, controls, Modifier.weight(1f))
                if (next != null) {
                    val label = stringResource(R.string.next_episode)
                    if (compact || (portrait && player.duration >= 3600)) {
                        IconButton(onClick = { play(next) }) {
                            Icon(painterResource(R.drawable.ic_next), label, Modifier.size(22.dp), Color.White)
                        }
                    } else {
                        TextButton(onClick = { play(next) }) {
                            Text(label, color = Color.White, fontSize = 13.sp, maxLines = 1)
                            Icon(painterResource(R.drawable.ic_next), null, Modifier.padding(start = 4.dp).size(18.dp), Color.White)
                        }
                    }
                }
                IconButton(onClick = { open(PlayerPanel.INFO) }, enabled = player.ready) {
                    Icon(painterResource(R.drawable.ic_info), stringResource(R.string.media_info), Modifier.size(22.dp), Color.White)
                }
                val speed = stringResource(R.string.player_speed)
                TextButton(onClick = { rates = true; controls.interaction++ }, modifier = Modifier.semantics { contentDescription = speed }) {
                    Text(rateLabel(player.speed), color = if (player.speed == 1.0) { Color.White } else { Orange }, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (episode != null && episode.number < episode.last && next == null && player.completed) {
            Text(stringResource(R.string.missing_episode), color = Orange, fontSize = 14.sp)
        }
    }
}

/** 信息面板只显示播放器返回的可用字段，横屏时可滚动。 */
@Composable
private fun MediaInfo(player: LocalPlayer, modifier: Modifier, dismiss: (() -> Unit)?) {
    val context = LocalContext.current
    val rows = remember(player) { player.mediaInfo(context) }
    Column(modifier) {
        if (dismiss != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.media_info), Modifier.weight(1f).padding(start = 12.dp), Color.White, fontWeight = FontWeight.Bold)
                RoundIcon(R.drawable.ic_close, R.string.dismiss, click = dismiss)
            }
        }
        LazyColumn {
            items(rows) { (label, value) ->
                Row(Modifier.fillMaxWidth().padding(12.dp)) {
                    Text(stringResource(label), Modifier.weight(1f), Muted)
                    Text(value, color = Color.White)
                }
            }
        }
    }
}

/** 整数倍速不带小数尾零。 */
private fun rateLabel(rate: Double): String = rate.toString().removeSuffix(".0") + "×"

/** 倍速直接替换进度条下方的操作行；选择后原位返回，不改变暂停状态。 */
@Composable
private fun InlineRates(player: LocalPlayer, close: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(48.dp).testTag("inline-rates"), verticalAlignment = Alignment.CenterVertically) {
        for (rate in listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)) {
            val active = rate == player.speed
            Box(
                Modifier.weight(1f).height(48.dp).selectable(active, role = Role.RadioButton) {
                    player.setRate(rate)
                    close()
                },
                contentAlignment = Alignment.Center,
            ) {
                Text(rateLabel(rate), color = if (active) { Orange } else { Color.White },
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

/** 面板直接读取当前文件轨道，音轨与字幕的相同编号互不影响。 */
@Composable
private fun TrackPicker(player: LocalPlayer, modifier: Modifier, dismiss: (() -> Unit)?, search: () -> Unit) {
    var sound by remember { mutableStateOf(false) }
    val tracks = if (sound) {
        player.audio
    } else {
        player.subtitles
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(CircleShape).background(Ink).padding(4.dp)) {
                for (kind in listOf(false, true)) {
                    val label = if (kind) { R.string.audio } else { R.string.subtitles }
                    val tint by animateColorAsState(if (sound == kind) { Orange } else { Color.Transparent }, label = "trackTab")
                    Box(
                        Modifier.weight(1f).height(40.dp).clip(CircleShape).background(tint)
                            .selectable(sound == kind, role = Role.Tab) { sound = kind },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(label), color = if (sound == kind) { Ink } else { Muted }, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (dismiss != null) {
                RoundIcon(R.drawable.ic_close, R.string.dismiss, click = dismiss)
            }
        }
        LazyColumn(Modifier.padding(top = 8.dp)) {
            if (!sound) {
                item {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = search)
                            .heightIn(min = 52.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.caption_search), Modifier.weight(1f), Orange)
                        Icon(painterResource(R.drawable.ic_search), null, Modifier.size(19.dp), Orange)
                    }
                }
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
internal fun TrackRow(name: String, codec: String, selected: Boolean, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (selected) { Orange.copy(alpha = 0.1f) } else { Color.Transparent })
            .selectable(selected, role = Role.RadioButton, onClick = choose)
            .heightIn(min = 52.dp).wrapContentHeight().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val color = if (selected) { Orange } else { Color.White }
        Text(name, Modifier.weight(1f).alignByBaseline(), color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (codec.isNotBlank()) {
            Text(codec, Modifier.widthIn(max = 96.dp).alignByBaseline(), Muted, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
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
