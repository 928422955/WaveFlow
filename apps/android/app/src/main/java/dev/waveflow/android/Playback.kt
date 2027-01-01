package dev.waveflow.android

import android.net.Network
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.StreamQuality

internal enum class PlayerPanel { TRACKS, QUALITY, INFO }

/** 切集和等待首帧使用同一张内存剧照，缺图时为中间的加载反馈让出空间。 */
@Composable
internal fun PlaybackCover(art: ImageBitmap?, freeze: Boolean = false) {
    Box(Modifier.fillMaxSize().background(Ink).testTag("playback-cover"), contentAlignment = Alignment.Center) {
        if (art == null) {
            Icon(painterResource(R.drawable.wave_mark), null, Modifier.offset(y = (-58).dp).size(44.dp), Orange)
        } else {
            Image(art, null, Modifier.fillMaxSize(), contentScale = if (freeze) { ContentScale.Fit } else { ContentScale.Crop })
            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.18f)))
        }
    }
}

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
    nextUnavailable: Boolean = false,
    launchArt: ImageBitmap? = null,
    onPresented: (() -> Unit)? = null,
    switchVersion: (suspend (Original) -> Unit)? = null,
    retry: (suspend (Network?, Network?) -> Unit)? = null,
    loadStreamQualities: (suspend () -> List<StreamQuality>)? = null,
    switchStream: (suspend (StreamQuality?) -> Unit)? = null,
) {
    val qualityScope = rememberCoroutineScope()
    var profiles by remember(player, player.origin?.version?.id) {
        mutableStateOf<List<StreamQuality>?>(null)
    }
    var profilesLoading by remember(player) { mutableStateOf(false) }
    var profilesFailed by remember(player) { mutableStateOf(false) }
    val fetchProfiles: (() -> Unit)? = if (loadStreamQualities == null) {
        null
    } else {
        {
            if (!profilesLoading && profiles == null) {
                profilesLoading = true
                qualityScope.launch {
                    try {
                        profiles = loadStreamQualities()
                        profilesFailed = false
                    } catch (_: IOException) {
                        profilesFailed = true
                    } finally {
                        profilesLoading = false
                    }
                }
            }
        }
    }
    val retryProfiles: (() -> Unit)? = if (fetchProfiles == null) {
        null
    } else {
        {
            profilesFailed = false
            fetchProfiles()
        }
    }
    val controls = remember { PlayerControls() }
    var panel by remember { mutableStateOf<PlayerPanel?>(null) }
    var lastPanel by remember { mutableStateOf(PlayerPanel.TRACKS) }
    var visitedTracks by remember { mutableStateOf(false) }
    var qualityFrame by remember { mutableStateOf(false) }
    var qualitySession by remember { mutableIntStateOf(0) }
    val openQuality: (Boolean) -> Unit = { frame ->
        qualityFrame = frame
        qualitySession++
        lastPanel = PlayerPanel.QUALITY
        panel = PlayerPanel.QUALITY
        controls.interaction++
    }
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
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val activity = LocalActivity.current as? MainActivity
        val miniature = activity?.miniature == true
        LaunchedEffect(player.videoFps, player.matchRefreshRate, player.ready, miniature) {
            if (activity != null && !miniature) {
                activity.syncDisplayMode(player.videoFps, player.matchRefreshRate && player.ready)
            }
        }
        val sleep = activity?.sleep ?: remember { SleepTimer() }
        val advance: (() -> Unit)? = if (next == null) { onlineNext } else { { play(next) } }
        val preview = next?.title ?: remember(queue) {
            val current = queue.firstOrNull { it.active }?.number
            current?.let { number -> queue.singleOrNull { it.number == number + 1 }?.label }
        }
        val localNext = if (next == null) { null } else { advance }
        val endNotice = when {
            !player.completed || advance != null -> null
            nextUnavailable -> R.string.next_unavailable
            episode != null && episode.number < episode.last -> R.string.missing_episode
            else -> null
        }
        PlaybackSession(player, localNext)
        var displayed by remember(player) { mutableStateOf(false) }
        VideoSurface(player, miniature, panel == null, localNext,
            onFrame = if (!displayed && !player.failed && !player.closing) {
                { displayed = true; onPresented?.invoke() }
            } else { null },
        )
        val previewing = !miniature && !player.failed && !player.completed &&
            ((!displayed && onPresented == null) || player.closing)
        AnimatedVisibility(
            visible = previewing, enter = fadeIn(tween(90)), exit = fadeOut(tween(165)),
        ) {
            PlaybackCover(launchArt)
        }

        val countdown = playbackAdvance(player, sleep, !miniature && panel == null, advance)
        if (miniature) {
            return@Box
        }
        if (onPresented != null && !displayed && !player.failed && !player.completed) {
            return@Box
        }
        val loading = (!player.ready || previewing) && !player.failed && !player.completed
        val buffering = player.buffering && !player.paused && player.ready && !controls.scrubbing
        var waiting by remember { mutableStateOf(false) }
        LaunchedEffect(loading, buffering) {
            if (loading || buffering) {
                delay(250)
            }
            waiting = loading || buffering
        }
        if (waiting && !player.closing && (loading || buffering)) {
            val label = stringResource(if (loading) { R.string.player_loading } else { R.string.player_buffering })
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(26.dp).semantics { contentDescription = label }, strokeWidth = 3.dp)
        }
        if (loading && !displayed && !player.ready) {
            if (waiting && !player.closing) {
                Box(Modifier.align(Alignment.TopStart).displayCutoutPadding().padding(16.dp)) {
                    LocalIconButton(R.drawable.ic_back, R.string.back, click = back)
                }
            }
            return@Box
        }
        if (!player.failed) {
            PlayerGestures(player, controls, window)
        }
        val qualityOpen = panel == PlayerPanel.QUALITY
        val shown = !controls.locked && panel == null && (controls.visible || player.completed) &&
            !controls.dragging && !controls.holding
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val portrait = maxHeight > maxWidth
            val landscape = maxWidth > maxHeight
            val canChooseRate = shown && !loading && !player.failed && countdown == null
            var rates by remember(player, landscape, canChooseRate) { mutableStateOf(false) }
            var speedCenter by remember { mutableIntStateOf(0) }
            val closeRates = {
                rates = false
                controls.interaction++
                Unit
            }
            BackHandler(enabled = rates, onBack = closeRates)
            AutoHide(player, controls, panel != null || rates)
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
            val available = (maxWidth - side * 2).value / density.fontScale
            val compact = available < 414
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
                PlayerHeader(player, title, back, openPanel, controls, reveal)
            }
            if (!player.failed) {
                Box(
                    Modifier.align(Alignment.Center).offset(y = transportOffset).chrome(progress, placed, 0),
                ) {
                    AnimatedVisibility(
                        visible = !rates && panel == null && !controls.scrubbing && !(waiting && buffering),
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
                        !loading -> PlayerFooter(
                            player, controls, endNotice, landscape, compact,
                            openTracks = { openPanel(PlayerPanel.TRACKS) },
                            openQuality = { openQuality(false) },
                            openAspect = { openQuality(true) },
                            qualityOpen = qualityOpen, rates = rates,
                            positionSpeed = { speedCenter = it },
                            openRates = { rates = canChooseRate },
                        )
                    }
                }
            }
            if (player.failed) {
                PlaybackFailure(player, Modifier.align(Alignment.Center), retry)
            }
            if (player.ready && !player.failed && !controls.locked && !controls.dragging && panel == null && !rates) {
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
                    modifier = if (portrait) {
                        Modifier.align(Alignment.BottomCenter).padding(bottom = bottom + 12.dp)
                    } else {
                        Modifier.align(Alignment.CenterEnd).padding(end = side - 12.dp)
                    },
                    enter = fadeIn(tween(120)), exit = fadeOut(tween(120)),
                ) {
                    RoundIcon(R.drawable.ic_locked, R.string.unlock_controls) {
                        controls.locked = false
                        controls.visible = true
                        controls.interaction++
                    }
                }
            }
            if (player.statistics && player.ready && !controls.locked && !player.closing && !player.completed &&
                panel == null && !rates && !controls.scrubbing) {
                PlayerStats(player, Modifier.fillMaxSize().padding(start = side, end = side,
                    top = top + 52.dp, bottom = footerHeight))
            }
            if (qualityOpen) {
                Box(Modifier.fillMaxSize().testTag("quality-dismiss").clickable(
                    interactionSource = null, indication = null,
                    onClickLabel = stringResource(R.string.dismiss), onClick = dismiss,
                ))
            }
            val qualityPivot = TransformOrigin(0.35f, 1f)
            val qualityWidth = (maxWidth - (side - 12.dp) * 2).coerceAtMost(344.dp).coerceAtLeast(0.dp)
            val qualityHeight = (maxHeight - top - bottom - 8.dp).coerceAtMost(248.dp).coerceAtLeast(0.dp)
            AnimatedVisibility(
                visible = qualityOpen,
                modifier = Modifier.align(if (portrait) { Alignment.BottomCenter } else { Alignment.BottomEnd })
                    .padding(start = side - 12.dp, end = side - 12.dp, top = top, bottom = bottom + 8.dp),
                enter = fadeIn(tween(100)) + scaleIn(tween(150), initialScale = 0.90f, transformOrigin = qualityPivot),
                exit = fadeOut(tween(85)) + scaleOut(tween(100), targetScale = 0.96f, transformOrigin = qualityPivot),
            ) {
                key(qualitySession) {
                    QuickQuality(player, switchVersion, switchStream, profiles, profilesLoading, profilesFailed,
                        fetchProfiles, retryProfiles, qualityScope, startFrame = qualityFrame,
                        modifier = Modifier.width(qualityWidth).height(qualityHeight))
                }
            }
            if (panel == PlayerPanel.TRACKS || (panel == null && visitedTracks && lastPanel == PlayerPanel.TRACKS)) {
                GestureSheet(
                    label = stringResource(R.string.tracks), visible = panel != null, dismiss = dismiss,
                    previous = if (captions.nested) { captions::back } else { null },
                    panelWidth = if (landscape) { (maxWidth * 0.64f).coerceIn(360.dp, 540.dp) } else { null },
                ) {
                    val height = if (landscape) { (maxHeight * 0.74f).coerceIn(240.dp, 400.dp) } else { 452.dp }
                    val area = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        .padding(bottom = if (landscape) { 10.dp } else { 16.dp }).imePadding()
                    TrackPicker(player, if (captions.editing) { area } else { area.height(height) }, captions, panel != null)
                }
            }
            if (panel == PlayerPanel.INFO) {
                val label = stringResource(R.string.play_tools)
                val tools: @Composable (() -> Unit) -> Unit = { hide ->
                    val area = if (landscape) {
                        Modifier.fillMaxSize().imePadding()
                    } else {
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding().height(452.dp)
                    }
                    PlaybackTools(player, queue, sleep, area, hide, switchVersion, switchStream = switchStream,
                        profiles = profiles, profilesLoading = profilesLoading, profilesFailed = profilesFailed,
                        loadProfiles = fetchProfiles, retryProfiles = retryProfiles,
                        switchScope = qualityScope) { MediaInfo(player, Modifier) }
                }
                if (landscape) {
                    val right = with(density) {
                        maxOf(cutout.getRight(this, direction), navigation.getRight(this, direction)).toDp() + 6.dp
                    }
                    val width = ((maxWidth * 0.41f).coerceIn(304.dp, 384.dp) + right).coerceAtMost(maxWidth * 0.48f)
                    PlayerDrawer(
                        label = label,
                        modifier = Modifier.width(width).absolutePadding(left = 10.dp, top = 6.dp, right = right, bottom = 2.dp),
                        dismiss = dismiss, content = tools,
                    )
                } else {
                    GestureSheet(label = label, dismiss = dismiss, content = tools)
                }
            }
            if (rates) {
                Box(Modifier.fillMaxSize().testTag("rate-dismiss").clickable(
                    interactionSource = null, indication = null,
                    onClickLabel = stringResource(R.string.dismiss), onClick = closeRates,
                ))
            }
            if (canChooseRate) {
                val rowWidth = (maxWidth - (side - 12.dp) * 2).coerceAtLeast(0.dp)
                val menuWidth = (with(density) { 180.sp.toDp() } + 24.dp).coerceIn(204.dp, 288.dp)
                    .coerceAtMost(rowWidth)
                RateMenu(
                    player, rates, closeRates,
                    Modifier.align(Alignment.BottomCenter).padding(top = top, bottom = footerHeight + 4.dp)
                        .width(menuWidth).absoluteOffset {
                            val limit = ((rowWidth - menuWidth) / 2).roundToPx()
                            IntOffset((speedCenter - rowWidth.roundToPx() / 2).coerceIn(-limit, limit), 0)
                        },
                )
            }
        }
    }
}

/** 网络错误留在播放页；重试仍需确认蜂窝流量，不为本地文件提供联网入口。 */
@Composable
private fun PlaybackFailure(player: LocalPlayer, modifier: Modifier, retry: (suspend (Network?, Network?) -> Unit)?) {
    var message by remember(player) {
        mutableIntStateOf(if (player.interrupted) { R.string.stream_stopped } else { R.string.cannot_open })
    }
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(message), color = Color.White)
        if (player.interrupted && player.origin != null && retry != null) {
            val scope = rememberCoroutineScope()
            val confirm = rememberTransferAction(playing = true)
            var busy by remember { mutableStateOf(false) }
            val app = LocalContext.current.applicationContext as WaveFlowApp
            var manual by remember(player) { mutableStateOf(false) }
            LaunchedEffect(player, manual) {
                if (manual || !player.canRecover) { return@LaunchedEffect }
                val transfer = WifiTransfer(app)
                repeat(24) {
                    delay(500)
                    if (manual || player.closing || !player.canRecover || !app.foreground) {
                        return@LaunchedEffect
                    }
                    val wifi = runCatching { transfer.downloadNetwork() }.getOrNull() ?: return@repeat
                    if (wifi != app.defaultNetwork) { return@repeat }
                    player.automaticRetryUsed = true
                    busy = true
                    try {
                        retry(null, wifi)
                    } catch (failure: DownloadError) {
                        message = failure.label
                    } catch (_: IOException) {
                        message = R.string.network_failed
                    } catch (_: SecurityException) {
                        message = R.string.local_permission
                    } finally {
                        busy = false
                    }
                    return@LaunchedEffect
                }
            }
            TextButton(enabled = !busy && !player.closing, onClick = {
                manual = true
                confirm { network ->
                    busy = true
                    scope.launch {
                        try {
                            retry(network, null)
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

/** 章节按钮仅在有效区间内出现，用户主动点击才跳转。 */
@Composable
private fun ChapterAction(player: LocalPlayer, modifier: Modifier) {
    val preferences = player.watching
    val ranges = remember(player.chapters, player.duration, preferences.intro, preferences.credits) {
        preferences.skips(chapterSkips(player.chapters, player.duration), player.duration)
    }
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
