package dev.waveflow.android

import android.content.pm.ActivityInfo
import android.net.Network
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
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
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private enum class PlayerPanel { TRACKS, FRAME, INFO }

/** 视频始终在同一块 Surface 上播放；旋转、控制层动画和手势都不重建解码器。 */
@OptIn(ExperimentalLayoutApi::class)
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
    onlineNext: (() -> Unit)? = null,
    queue: List<QueueEntry> = emptyList(),
    retry: (suspend (Network?) -> Unit)? = null,
) {
    val controls = remember { PlayerControls() }
    var panel by remember { mutableStateOf<PlayerPanel?>(null) }
    var lastPanel by remember { mutableStateOf(PlayerPanel.TRACKS) }
    var visitedTracks by remember { mutableStateOf(false) }
    val close = {
        panel = null
        controls.visible = true
        controls.interaction++
        Unit
    }
    MatchStreamingCaption(player, title, episode, initialTracks || visitedTracks)
    val captions = rememberSubtitleSession(player, title, episode, close)
    val dismiss = {
        captions.leave()
        close()
    }
    val openPanel: (PlayerPanel) -> Unit = {
        if (it == PlayerPanel.TRACKS) {
            visitedTracks = true
        }
        lastPanel = it
        panel = it
        controls.interaction++
    }
    LaunchedEffect(player) {
        if (initialTracks) {
            snapshotFlow { player.ready || player.failed }.first { it }
            if (player.ready && !player.failed) {
                openPanel(PlayerPanel.TRACKS)
            }
        }
    }
    BackHandler {
        when {
            controls.locked -> {
                controls.visible = true
                controls.interaction++
            }
            panel == null -> back()
            captions.nested -> captions.back()
            else -> dismiss()
        }
    }
    LaunchedEffect(player.paused, player.completed, player.failed) {
        if (player.paused || player.completed || player.failed) {
            controls.releaseHold(player)
            controls.locked = false
            controls.visible = true
        }
        if (player.completed || player.failed) {
            captions.leave()
            panel = null
        }
    }
    AutoHide(player, controls, panel != null)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val activity = LocalActivity.current as? MainActivity
        val miniature = activity?.miniature == true
        val sleep = activity?.sleep ?: remember { SleepTimer() }
        val advance: (() -> Unit)? = if (next == null) { onlineNext } else { { play(next) } }
        val preview = next?.title ?: remember(queue) {
            val current = queue.firstOrNull { it.active }?.number
            current?.let { number -> queue.singleOrNull { it.number == number + 1 }?.label }
        }
        val localNext = if (next == null) { null } else { advance }
        PlaybackSession(player, localNext)
        VideoSurface(player, miniature, panel == null, localNext)

        val countdown = playbackAdvance(player, sleep, !miniature && panel == null, advance)
        if (miniature) {
            return@Box
        }
        if (!player.failed) {
            PlayerGestures(player, controls, window)
        }
        val loading = !player.ready && !player.failed && !player.completed
        val buffering = player.buffering && !player.paused && player.ready && !controls.scrubbing
        var waiting by remember { mutableStateOf(false) }
        LaunchedEffect(loading, buffering) {
            if (loading || buffering) {
                delay(250)
            }
            waiting = loading || buffering
        }
        if (waiting && (loading || buffering)) {
            val label = stringResource(if (loading) { R.string.player_loading } else { R.string.player_buffering })
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(34.dp).semantics { contentDescription = label }, strokeWidth = 3.dp)
        }
        val shown = !controls.locked && panel == null && (controls.visible || player.completed) && !controls.dragging && !controls.holding
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val portrait = maxHeight > maxWidth
            val landscape = maxWidth > maxHeight
            val density = LocalDensity.current
            val direction = LocalLayoutDirection.current
            val cutout = WindowInsets.displayCutout
            val gestures = WindowInsets.mandatorySystemGestures
            val navigation = WindowInsets.navigationBarsIgnoringVisibility
            val side = with(density) {
                maxOf(
                    if (portrait) { 24.dp } else { 32.dp },
                    maxOf(cutout.getLeft(this, direction), cutout.getRight(this, direction)).toDp() + 10.dp,
                    maxOf(navigation.getLeft(this, direction), navigation.getRight(this, direction)).toDp() + 8.dp,
                )
            }
            val top = with(density) { maxOf(16.dp, cutout.getTop(this).toDp() + 4.dp) }
            val bottom = with(density) {
                maxOf(if (portrait) { 24.dp } else { 18.dp },
                    maxOf(cutout.getBottom(this), gestures.getBottom(this), navigation.getBottom(this)).toDp() + 6.dp)
            }
            val chrome = remember(landscape) { Animatable(0f) }
            val reveal = shown || player.failed
            LaunchedEffect(chrome, reveal) {
                chrome.animateTo(if (reveal) { 1f } else { 0f }, tween(if (reveal) { 220 } else { 145 }))
            }
            val progress = chrome.asState()
            val placed = remember(progress) { derivedStateOf { progress.value > 0f } }
            val required = if (advance == null) { 346 } else { 456 }
            val available = (maxWidth - side * 2).value / density.fontScale
            val compact = available < required
            val topGap = if (portrait && !player.cropped && player.aspect > 0f) {
                ((maxHeight - maxWidth / player.aspect * player.zoom) / 2).coerceAtLeast(0.dp)
            } else {
                0.dp
            }
            val footerHeight = bottom + if (compact) { 118.dp } else { 96.dp }
            val belowVideo = topGap >= footerHeight + 96.dp
            val transportOffset = if (belowVideo) { (maxHeight - topGap - footerHeight) / 2 } else { 0.dp }
            Box(Modifier.fillMaxSize().testTag("player-shade").graphicsLayer {
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = progress.value
            }.drawWithCache {
                val shade = if (belowVideo) {
                    val edge = topGap.toPx() / size.height
                    Brush.verticalGradient(
                        0f to Color(0xFF15161B), edge to Color.Transparent,
                        1f - edge to Color.Transparent, 1f to Color(0xFF191A21),
                    )
                } else {
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.74f),
                        0.16f to Color.Black.copy(alpha = 0.34f),
                        0.42f to Color.Black.copy(alpha = 0.08f),
                        0.55f to Color.Black.copy(alpha = 0.08f),
                        0.78f to Color.Black.copy(alpha = 0.42f),
                        1f to Color.Black.copy(alpha = 0.86f),
                    )
                }
                onDrawBehind { drawRect(shade) }
            })
            Box(Modifier.align(Alignment.TopCenter).padding(horizontal = side - 12.dp)
                .padding(top = top).chrome(progress, placed, -1)) {
                PlayerHeader(player, title, back, openPanel, controls)
            }
            if (!player.failed) {
                Box(
                    Modifier.align(Alignment.Center).offset(y = transportOffset).chrome(progress, placed, 0),
                ) {
                    AnimatedVisibility(
                        visible = !controls.scrubbing && !(waiting && buffering),
                        enter = fadeIn(tween(150)), exit = fadeOut(tween(90)),
                    ) {
                        if (!loading) {
                            Transport(player, controls)
                        }
                    }
                }
                Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = side - 12.dp)
                    .padding(bottom = bottom).chrome(progress, placed, 1)) {
                    when {
                        countdown != null -> Box(Modifier.widthIn(max = 440.dp).padding(horizontal = 12.dp)) {
                            NextEpisodeCard(preview, countdown)
                        }
                        !loading -> PlayerFooter(player, controls, episode, advance, landscape, compact, shown, openPanel,
                            iconOnly = available < 328)
                    }
                }
            }
            if (player.failed) {
                PlaybackFailure(player, Modifier.align(Alignment.Center), retry)
            }
            if (player.ready && !player.failed && !controls.locked && !controls.dragging && panel == null) {
                ChapterAction(player, Modifier.align(Alignment.BottomEnd).padding(end = side,
                    bottom = if (shown) { footerHeight + 10.dp } else { bottom + 12.dp }))
            }
            GestureHint(controls, Modifier.align(Alignment.Center))
            val previewOffset = when {
                topGap >= 260.dp -> (topGap - maxHeight) / 2 + 34.dp
                landscape -> (-18).dp
                else -> 0.dp
            }
            SeekPreview(player, controls, Modifier.align(Alignment.Center).offset(y = previewOffset))
            if (controls.locked) {
                Box(Modifier.fillMaxSize().testTag("locked-surface").clickable(
                    interactionSource = null, indication = null,
                ) {
                    controls.visible = !controls.visible
                    controls.interaction++
                })
                AnimatedVisibility(
                    visible = controls.visible,
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = side - 12.dp),
                    enter = fadeIn(tween(120)), exit = fadeOut(tween(120)),
                ) {
                    RoundIcon(R.drawable.ic_locked, R.string.unlock_controls) {
                        controls.locked = false
                        controls.visible = true
                        controls.interaction++
                    }
                }
            }
            val sheet = panel
            if (sheet != null || (visitedTracks && lastPanel == PlayerPanel.TRACKS)) {
                val label = when (lastPanel) {
                    PlayerPanel.TRACKS -> R.string.tracks
                    PlayerPanel.FRAME -> R.string.framing
                    PlayerPanel.INFO -> R.string.media_info
                }
                val dock = if (landscape) {
                    val width = (maxWidth * 0.41f).coerceIn(304.dp, 384.dp).coerceAtMost(maxWidth * 0.48f)
                    Modifier.padding(top = top, end = side - 12.dp, bottom = bottom).width(width)
                } else {
                    null
                }
                GestureSheet(
                    label = stringResource(label), visible = sheet != null, dismiss = dismiss, background = Panel, dock = dock,
                    previous = if (captions.nested) { captions::back } else { null },
                ) { hide ->
                    val inset = if (landscape) { 10.dp } else { 16.dp }
                    val frame = Modifier.fillMaxWidth().padding(start = inset, end = inset, bottom = inset)
                    when (lastPanel) {
                        PlayerPanel.TRACKS -> TrackPicker(player, frame.imePadding(), captions, sheet != null)
                        PlayerPanel.FRAME -> FramePicker(player, frame, hide)
                        PlayerPanel.INFO -> PlaybackTools(player, queue, sleep, frame.imePadding(), dismiss) {
                            MediaInfo(player, Modifier)
                        }
                    }
                }
            }
        }
    }
}

/** 网络错误留在播放页；重试仍需确认蜂窝流量，不为本地文件提供联网入口。 */
@Composable
private fun PlaybackFailure(player: LocalPlayer, modifier: Modifier, retry: (suspend (Network?) -> Unit)?) {
    var message by remember(player) {
        mutableIntStateOf(if (player.interrupted) { R.string.stream_stopped } else { R.string.cannot_open })
    }
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(message), color = Color.White)
        if (player.interrupted && player.origin != null && retry != null) {
            val scope = rememberCoroutineScope()
            val confirm = rememberTransferAction(playing = true)
            var busy by remember { mutableStateOf(false) }
            TextButton(enabled = !busy && !player.closing, onClick = {
                confirm { network ->
                    busy = true
                    scope.launch {
                        try {
                            retry(network)
                        } catch (failure: DownloadError) {
                            message = failure.label
                        } catch (_: IOException) {
                            message = R.string.network_failed
                        } catch (_: SecurityException) {
                            message = R.string.local_permission
                        } finally {
                            busy = false
                        }
                    }
                }
            }) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.retry))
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
            delay(if (controls.locked) { 2000L } else { 3600L })
            controls.visible = false
        }
    }
}

/** 画幅与字幕共用手势面板，选择后回到原播放位置。 */
@Composable
private fun FramePicker(player: LocalPlayer, modifier: Modifier, close: () -> Unit) {
    Column(modifier.testTag("frame-picker")) {
        for (choices in VideoFrame.entries.chunked(3)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                for (choice in choices) {
                    val active = player.framing == choice && (player.smartFrame || player.zoom == 1f)
                    val label = choice.label?.let { stringResource(it) } ?: choice.key
                    Box(
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
                            .background(if (active) { Orange.copy(alpha = 0.16f) } else { Color.Transparent })
                            .selectable(active, role = Role.RadioButton) {
                                player.frame(choice)
                                close()
                            }.testTag("frame-${choice.key}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, color = if (active) { Orange } else { Color.White },
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
                    }
                }
            }
        }
    }
}

/** 上栏保留返回、标题、锁定和更多，画面操作集中在底栏。 */
@Composable
private fun PlayerHeader(
    player: LocalPlayer, title: String, back: () -> Unit, open: (PlayerPanel) -> Unit, controls: PlayerControls,
) {
    Row(Modifier.fillMaxWidth().testTag("player-header"), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(26.dp), Color.White)
        }
        Text(title, Modifier.weight(1f).padding(start = 6.dp, end = 12.dp), color = Color.White,
            fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (player.ready && !player.paused && !player.completed) {
            IconButton(onClick = {
                controls.locked = true
                controls.visible = true
                controls.hint = ""
                controls.interaction++
            }) {
                Icon(painterResource(R.drawable.ic_unlocked), stringResource(R.string.lock_controls), Modifier.size(22.dp), Color.White)
            }
        }
        IconButton(onClick = { open(PlayerPanel.INFO) }, enabled = player.ready) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.play_tools), Modifier.size(23.dp), Color.White)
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
        modifier = Modifier.size(56.dp).semantics { contentDescription = label }.graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = if (enabled) { 1f } else { 0.35f }
        }.background(Color.Black.copy(alpha = 0.22f), CircleShape),
        onClick = {
            controls.skip(player, if (forward) { step } else { -step })
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_replay10), null,
                Modifier.size(32.dp).graphicsLayer { scaleX = if (forward) { -1f } else { 1f } }, Color.White,
            )
            Text(step.toString(), Modifier.padding(top = 2.dp), Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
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
    Row(Modifier.testTag("player-transport"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(34.dp)) {
        SkipButton(player, false, controls)
        IconButton(
            onClick = { player.toggle(); controls.interaction++ }, interactionSource = press,
            modifier = Modifier.size(68.dp).graphicsLayer { scaleX = scale; scaleY = scale }
                .background(Color.Black.copy(alpha = 0.42f), CircleShape),
        ) {
            Crossfade(action, animationSpec = tween(130), label = "playState") { state ->
                val icon = if (state == R.string.pause) { R.drawable.ic_pause } else { R.drawable.ic_play }
                Icon(painterResource(icon), stringResource(state), Modifier.size(36.dp), Color.White)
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
            val chapters = player.chapters
            Box(Modifier.fillMaxWidth().height(thickness).background(Color.White.copy(alpha = 0.3f), CircleShape)
                .drawWithCache {
                    val gap = 6.dp.toPx()
                    val stroke = 2.dp.toPx()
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
                            drawLine(Color.Black.copy(alpha = 0.72f), Offset(offset, 0f), Offset(offset, size.height), stroke)
                        }
                    }
                }) {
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
        modifier, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1,
    )
}

/** 时间和播放工具共用进度条左右边线；窄屏把时间独立成行，避免挤压按钮。 */
@Composable
private fun PlayerFooter(
    player: LocalPlayer,
    controls: PlayerControls,
    episode: Episode?,
    next: (() -> Unit)?,
    landscape: Boolean,
    compact: Boolean,
    shown: Boolean,
    open: (PlayerPanel) -> Unit,
    iconOnly: Boolean,
) {
    val activity = LocalActivity.current
    var rates by remember(shown, landscape) { mutableStateOf(false) }
    val closeRates = {
        rates = false
        controls.interaction++
        Unit
    }
    BackHandler(enabled = rates && shown, onBack = closeRates)
    Column(Modifier.fillMaxWidth().testTag("player-footer")) {
        val separateTime = compact
        if (separateTime) {
            TimeLabel(player, controls, Modifier.padding(horizontal = 12.dp))
        }
        Box(Modifier.padding(horizontal = 6.dp)) {
            Timeline(player, controls)
        }
        if (rates && shown) {
            InlineRates(player, closeRates)
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (!separateTime) {
                    TimeLabel(player, controls, Modifier.weight(1f).padding(start = 12.dp))
                }
                if (next != null && iconOnly) {
                    IconButton(onClick = next, modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(R.drawable.ic_next), stringResource(R.string.next_episode), Modifier.size(22.dp), Color.White)
                    }
                }
                if (next != null && !iconOnly) {
                    TextButton(onClick = next) {
                        Icon(painterResource(R.drawable.ic_next), null, Modifier.size(18.dp), Color.White)
                        Text(stringResource(R.string.next_episode), Modifier.padding(start = 5.dp),
                            color = Color.White, fontSize = 14.sp, maxLines = 1)
                    }
                }
                if (separateTime) {
                    Spacer(Modifier.weight(1f))
                }
                val speed = stringResource(R.string.player_speed)
                TextButton(onClick = { rates = true; controls.interaction++ }, modifier = Modifier.semantics { contentDescription = speed }) {
                    Text(rateLabel(player.speed), color = if (player.speed == 1.0) { Color.White } else { Orange },
                        fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                }
                CaptionButton(player, controls) { open(PlayerPanel.TRACKS) }
                val mode = player.framing
                val current = mode.label?.let { stringResource(it) } ?: mode.key
                IconButton(
                    onClick = { open(PlayerPanel.FRAME) }, enabled = player.ready,
                    modifier = Modifier.size(48.dp).semantics { stateDescription = current },
                ) {
                    Icon(painterResource(R.drawable.ic_aspect), stringResource(R.string.framing), Modifier.size(24.dp),
                        if (mode != VideoFrame.ORIGINAL || player.zoom != 1f) { Orange } else { Color.White })
                }
                IconButton(modifier = Modifier.size(48.dp), onClick = {
                    controls.interaction++
                    activity?.requestedOrientation = if (landscape) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                }) {
                    val label = if (landscape) { R.string.player_portrait } else { R.string.player_landscape }
                    Icon(painterResource(R.drawable.ic_rotate_screen), stringResource(label),
                        Modifier.size(24.dp).graphicsLayer { scaleX = if (landscape) { -1f } else { 1f } }, Color.White)
                }
            }
        }
        if (episode != null && episode.number < episode.last && next == null && player.completed) {
            Text(stringResource(R.string.missing_episode), Modifier.padding(horizontal = 12.dp), color = Orange, fontSize = 14.sp)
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
        Icon(painterResource(R.drawable.ic_cc), stringResource(R.string.tracks), Modifier.size(24.dp), color)
    }
}

/** 信息面板只显示播放器返回的可用字段，横屏时可滚动。 */
@Composable
private fun MediaInfo(player: LocalPlayer, modifier: Modifier) {
    val context = LocalContext.current
    val rows by produceState(emptyList<Pair<Int, String>>(), player) {
        while (true) {
            value = player.mediaInfo(context)
            delay(1500)
        }
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp)) {
        MediaFacts(rows, compact = true)
    }
}

/** 整数倍速不带小数尾零。 */
internal fun rateLabel(rate: Double): String = rate.toString().removeSuffix(".0") + "×"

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
private fun TrackPicker(player: LocalPlayer, modifier: Modifier, captions: SubtitleSession, visible: Boolean) {
    var sound by remember(visible) { mutableStateOf(false) }
    val primaryIndex = remember(player.subtitles) { player.subtitles.indexOfFirst { it.selected }.coerceAtLeast(0) }
    val primaryList = remember(player) { LazyListState(primaryIndex) }
    LaunchedEffect(visible, primaryIndex) {
        if (!visible && (primaryList.firstVisibleItemIndex != primaryIndex || primaryList.firstVisibleItemScrollOffset != 0)) {
            primaryList.requestScrollToItem(primaryIndex)
        }
    }
    var secondary by remember(visible, player.subtitlesEnabled) { mutableStateOf(false) }
    val tracks = if (sound) {
        player.audio
    } else {
        player.subtitles
    }
    Column(modifier) {
        if (captions.aligning) {
            CaptionTimeline(player, captions::back)
            return@Column
        }
        if (captions.tuning) {
            SubtitleTuning(player, captions::back, secondary) { captions.aligning = true }
            return@Column
        }
        if (captions.searching) {
            SubtitlePicker(captions, player) {}
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (kind in listOf(false, true)) {
                    val label = if (kind) { R.string.audio } else { R.string.subtitles }
                    val selected = sound == kind
                    val tint by animateColorAsState(if (selected) { Color.White } else { Muted }, label = "trackTab")
                    val underline by animateFloatAsState(if (selected) { 1f } else { 0f }, tween(160), label = "trackUnderline")
                    Box(Modifier.height(48.dp).clip(RoundedCornerShape(10.dp)).selectable(selected, role = Role.Tab) {
                        if (!selected) {
                            captions.leave()
                            secondary = false
                            sound = kind
                        }
                    }.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(label), color = tint, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.align(Alignment.BottomCenter).width(22.dp).height(3.dp)
                            .graphicsLayer { scaleX = underline }.background(Orange, CircleShape))
                    }
                }
            }
            if (!sound && tracks.isNotEmpty()) {
                if (player.subtitlesEnabled && (!secondary || player.secondaryId != null)) {
                    IconButton(onClick = { captions.tuning = true }) {
                        Icon(painterResource(R.drawable.ic_tune), stringResource(R.string.caption_tune),
                            Modifier.size(21.dp), Color.White)
                    }
                }
                val label = stringResource(R.string.sub_toggle)
                Switch(
                    checked = player.subtitlesEnabled,
                    onCheckedChange = { player.toggleSubtitles() },
                    modifier = Modifier.padding(end = 8.dp).testTag("subtitle-toggle")
                        .semantics { contentDescription = label },
                )
            }
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.11f))
        if (!sound && player.subtitlesEnabled && tracks.size > 1) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (second in listOf(false, true)) {
                    val active = secondary == second
                    val label = if (second) { R.string.secondary_caption } else { R.string.primary_caption }
                    Box(Modifier.weight(1f).clip(CircleShape).background(if (active) { Ink } else { Color.Transparent })
                        .selectable(active, role = Role.Tab) { secondary = second }.height(40.dp),
                        contentAlignment = Alignment.Center) {
                        Text(stringResource(label), color = if (active) { Orange } else { Muted }, fontSize = 14.sp)
                    }
                }
            }
        }
        if (secondary) {
            val alternatives = remember(tracks) { tracks.filterNot { it.selected } }
            val secondaryList = remember(player) {
                LazyListState(alternatives.indexOfFirst { it.id == player.secondaryId } + 1)
            }
            LazyColumn(Modifier.heightIn(max = 312.dp), state = secondaryList) {
                item { TrackRow(stringResource(R.string.no_secondary), "", player.secondaryId == null) { player.selectSecondary(null) } }
                items(alternatives, key = { it.id }) { track ->
                    TrackRow(track.name.ifBlank { stringResource(R.string.track_number, track.id) },
                        track.codec, track.id == player.secondaryId) { player.selectSecondary(track.id) }
                }
            }
            return@Column
        }
        val choices: @Composable () -> Unit = {
            val list = if (sound) {
                remember(player) { LazyListState(tracks.indexOfFirst { it.selected }.coerceAtLeast(0)) }
            } else {
                primaryList
            }
            LazyColumn(Modifier.padding(top = 8.dp).heightIn(max = 312.dp), state = list) {
                if (sound && tracks.isEmpty()) {
                    item { Text(stringResource(R.string.no_audio), Modifier.padding(14.dp), color = Muted) }
                }
                items(tracks, key = { it.id }) { track ->
                    val name = track.name.ifBlank { stringResource(R.string.track_number, track.id) }
                    val description = remember(track.attributes, track.codec) {
                        listOf(track.attributes, track.codec).filter(String::isNotBlank).joinToString(" · ")
                    }
                    TrackRow(name, description, track.selected) { player.selectTrack(sound, track.id) }
                }
            }
        }
        if (sound) {
            choices()
        } else {
            SubtitlePicker(captions, player, choices)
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

/** 章节按钮仅在有效区间内出现，用户主动点击才跳转。 */
@Composable
private fun ChapterAction(player: LocalPlayer, modifier: Modifier) {
    val ranges = remember(player.chapters, player.duration) { chapterSkips(player.chapters, player.duration) }
    if (ranges.isEmpty()) {
        return
    }
    val active by remember(player, ranges) {
        derivedStateOf { ranges.firstOrNull { player.displaySeconds in it.start until it.end } }
    }
    val skip = active ?: return
    TextButton(onClick = { player.seek(skip.end) }, modifier = modifier.clip(CircleShape).background(Panel.copy(alpha = 0.92f))) {
        Text(stringResource(if (skip.credits) { R.string.skip_credits } else { R.string.skip_intro }),
            Modifier.padding(horizontal = 10.dp), color = Color.White)
    }
}
