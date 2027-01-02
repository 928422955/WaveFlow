package dev.waveflow.android

import android.os.SystemClock
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.StreamQuality

private sealed interface QualityTab {
    data object Frame : QualityTab
    data class Field(val field: QualityField) : QualityTab
}

/** 底栏直接调本片参数，切换选项不收起卡片，方便对比同一段画面。 */
@Composable
internal fun QuickQuality(
    player: LocalPlayer,
    switchVersion: (suspend (Original) -> Unit)?,
    switchStream: (suspend (StreamQuality?) -> Unit)? = null,
    profiles: List<StreamQuality>? = null,
    profilesLoading: Boolean = false,
    profilesFailed: Boolean = false,
    loadProfiles: (() -> Unit)? = null,
    retryProfiles: (() -> Unit)? = null,
    scope: CoroutineScope? = null,
    startFrame: Boolean = false,
    modifier: Modifier = Modifier.width(344.dp).height(248.dp),
) {
    val origin = player.origin
    val fnosCapable = origin?.fnos == true && !origin.trailer
    val fnosStream = fnosCapable && switchStream != null
    val entries = buildList<QualityTab> {
        if (origin != null && !origin.trailer &&
            ((switchVersion != null && origin.versions.size > 1) || fnosStream)) {
            add(QualityTab.Field(QualityField.SOURCE))
        }
        add(QualityTab.Field(QualityField.RENDER))
        add(QualityTab.Frame)
        add(QualityTab.Field(QualityField.DECODER))
        add(QualityTab.Field(QualityField.OUTPUT))
        add(QualityTab.Field(QualityField.DOLBY))
        if (player.audio.isNotEmpty()) {
            add(QualityTab.Field(QualityField.SOUND))
        }
    }
    var selected by remember(player, startFrame) {
        mutableStateOf(if (startFrame) { QualityTab.Frame } else { entries.first() })
    }
    val current = selected.takeIf { it in entries } ?: entries.first()
    LaunchedEffect(current, fnosStream, profiles, profilesFailed) {
        if (current == QualityTab.Field(QualityField.SOURCE) && fnosStream && profiles == null &&
            !profilesFailed && !profilesLoading) {
            loadProfiles?.invoke()
        }
    }
    val tabs = entries.map { entry ->
        val label = when (entry) {
            QualityTab.Frame -> stringResource(R.string.quality_tab_frame)
            is QualityTab.Field -> when (entry.field) {
                QualityField.SOURCE -> stringResource(R.string.quality_tab_file)
                QualityField.RENDER -> stringResource(R.string.quality_tab_render)
                QualityField.DECODER -> stringResource(R.string.quality_tab_decoder)
                QualityField.OUTPUT -> "HDR"
                QualityField.DOLBY -> stringResource(R.string.quality_tab_dolby)
                QualityField.SOUND -> stringResource(R.string.quality_tab_audio)
            }
        }
        val tag = when (entry) {
            QualityTab.Frame -> "quality-tab-FRAME"
            is QualityTab.Field -> "quality-tab-${entry.field.name}"
        }
        SheetTab(label, tag)
    }
    val shape = RoundedCornerShape(16.dp)
    Column(modifier.testTag("quality-menu").clip(shape)
        .background(Panel).border(1.dp, Color.White.copy(alpha = 0.10f), shape)
        .padding(horizontal = 10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val dense = maxWidth.value / entries.size < 42f || LocalDensity.current.fontScale > 1.1f
            PlayerTabs(tabs, entries.indexOf(current), Modifier.fillMaxWidth(), scrollable = dense) {
                selected = entries[it]
            }
        }
        AnimatedContent(current, Modifier.weight(1f), transitionSpec = {
            fadeIn(tween(110)) togetherWith fadeOut(tween(80))
        }, label = "quickQuality") { entry ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                when (entry) {
                    QualityTab.Frame -> FrameChoices(player, Modifier.fillMaxWidth())
                    is QualityTab.Field -> {
                        val field = entry.field
                        if (field == QualityField.SOURCE) {
                            if (origin != null && switchVersion != null && origin.versions.size > 1) {
                                VersionChoices(origin, switchVersion)
                            }
                            if (origin != null && fnosCapable && switchStream != null) {
                                if (origin.versions.size > 1) {
                                    SheetDivider()
                                }
                                SectionLabel(R.string.quality_online)
                                StreamQualityChoices(player, profiles, profilesLoading, profilesFailed,
                                    retryProfiles, switchStream, scope)
                            }
                        } else {
                            QualityChoices(player, field) {}
                        }
                    }
                }
            }
        }
    }
}

/** 选项在同一个面板内进退，保留主列表位置与上方页签。 */
@Composable
internal fun PlayerOptions(player: LocalPlayer, sleep: SleepTimer, switchVersion: (suspend (Original) -> Unit)?,
    close: () -> Unit, switchStream: (suspend (StreamQuality?) -> Unit)? = null,
    profiles: List<StreamQuality>? = null, profilesLoading: Boolean = false, profilesFailed: Boolean = false,
    loadProfiles: (() -> Unit)? = null, retryProfiles: (() -> Unit)? = null,
    scope: CoroutineScope? = null) {
    var page by remember(player) { mutableStateOf<Int?>(null) }
    val scroll = rememberScrollState()
    val origin = player.origin
    val fnosStream = origin?.fnos == true && !origin.trailer && switchStream != null
    BackHandler(enabled = page != null) { page = null }
    AnimatedContent(page, Modifier.fillMaxSize(), transitionSpec = {
        val direction = if (targetState == null) { -1 } else { 1 }
        (slideInHorizontally(tween(160)) { direction * it / 6 } + fadeIn(tween(140))) togetherWith
            (slideOutHorizontally(tween(140)) { -direction * it / 6 } + fadeOut(tween(100)))
    }, label = "playerOption") { label ->
        if (label == null) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 10.dp)) {
                if (origin != null && !origin.trailer && switchVersion != null && origin.versions.size > 1) {
                    OptionRow(R.string.quality_version, origin.version.title) { page = R.string.quality_version }
                }
                if (origin != null && fnosStream) {
                    val activeQuality = player.streamQuality?.let(::qualityLabel)
                        ?: stringResource(R.string.quality_source_original)
                    OptionRow(R.string.quality_online, activeQuality) { page = R.string.quality_online }
                }
                for (field in QualityField.entries) {
                    if (field == QualityField.SOURCE) {
                        continue
                    }
                    if (field == QualityField.SOUND && player.audio.isEmpty()) {
                        continue
                    }
                    OptionRow(field.label, stringResource(player.activeChoice(field).label)) { page = field.label }
                }
                val activeFrame = player.framing
                OptionRow(R.string.framing, activeFrame.label?.let { stringResource(it) } ?: activeFrame.key) {
                    page = R.string.framing
                }
                val timer = when (sleep.minutes) {
                    0 -> stringResource(R.string.quality_off)
                    -1 -> stringResource(R.string.sleep_end)
                    else -> stringResource(R.string.timer_minutes, sleep.minutes)
                }
                OptionRow(R.string.sleep_timer, timer) { page = R.string.sleep_timer }
                if (player.season != null) {
                    val markers = player.watching
                    val summary = listOf(markers.intro, markers.credits).filter { it > 0 }.joinToString(" · ") { clock(it) }
                    OptionRow(R.string.season_markers, summary.ifEmpty { stringResource(R.string.marker_chapters) }) {
                        page = R.string.season_markers
                    }
                }
                val replay = if (player.watching.replay) { R.string.quality_on } else { R.string.quality_off }
                OptionRow(R.string.replay_after_break, stringResource(replay), toggle = true, click = player.watching::toggleReplay)
                val state = if (player.statistics) { R.string.quality_on } else { R.string.quality_off }
                OptionRow(R.string.quality_stats, stringResource(state), toggle = true) {
                    player.statistics = !player.statistics
                    if (player.statistics) {
                        close()
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LocalIconButton(R.drawable.ic_back, R.string.back, background = false) { page = null }
                    Text(stringResource(label), color = Color.White, fontSize = 13.sp)
                }
                if (label == R.string.sleep_timer) {
                    SleepOptions(sleep)
                }
                if (label == R.string.season_markers) {
                    SeasonMarkers(player)
                }
                if (label == R.string.quality_version && origin != null && switchVersion != null) {
                    VersionChoices(origin, switchVersion)
                }
                if (label == R.string.quality_online && switchStream != null) {
                    LaunchedEffect(profiles, profilesFailed) {
                        if (profiles == null && !profilesFailed && !profilesLoading) {
                            loadProfiles?.invoke()
                        }
                    }
                    StreamQualityChoices(player, profiles, profilesLoading, profilesFailed,
                        retryProfiles, switchStream, scope)
                }
                if (label == R.string.framing) {
                    FrameChoices(player, Modifier.fillMaxWidth()) { page = null }
                }
                val field = QualityField.entries.find { it.label == label }
                if (field != null) {
                    QualityChoices(player, field) { page = null }
                }
            }
        }
    }
}

/** 快捷面板与更多菜单共用内核能力判断、选中态和失败反馈。 */
@Composable
private fun QualityChoices(player: LocalPlayer, field: QualityField, onApplied: () -> Unit) {
    val context = LocalContext.current
    val active = player.activeChoice(field)
    for (choice in field.choices) {
        val allowed = player.allowsChoice(choice)
        ChoiceLine(stringResource(choice.label), choice == active, allowed, "quality-${choice.name}") {
            if (player.adjustQuality(field, choice)) {
                onApplied()
            } else {
                Toast.makeText(context, R.string.quality_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (field == QualityField.SOUND) {
        SheetDivider()
        Adjustment(stringResource(R.string.audio_delay), "${player.audioDelay * 100} ms",
            player.audioDelay, -50..50, 1, change = player::adjustAudio)
    }
    if (field == QualityField.DOLBY && !player.allowsChoice(QualityChoice.BASE)) {
        Text(stringResource(R.string.quality_no_base), Modifier.padding(horizontal = 12.dp),
            color = Muted, fontSize = 12.sp)
    }
    if (field == QualityField.OUTPUT) {
        SheetDivider()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("quality-match-refresh")
                .clickable(role = Role.Switch) { player.applyRefreshMatch(!player.matchRefreshRate) }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.quality_match_refresh), Modifier.weight(1f), color = Color.White,
                fontSize = 13.sp, lineHeight = 18.sp)
            Switch(
                checked = player.matchRefreshRate,
                onCheckedChange = null,
                colors = waveSwitchColors(),
            )
        }
    }
    if (field == QualityField.OUTPUT || field == QualityField.DOLBY) {
        if (field == QualityField.OUTPUT) {
            StatusRow(R.string.quality_display, player.displayFormats, "quality-status-display")
            StatusRow(R.string.quality_source_range, player.sourceHdr, "quality-status-source")
            StatusRow(R.string.quality_output_range, player.outputHdr, "quality-status-output")
            StatusRow(R.string.quality_active_decoder, player.activeDecoder.ifBlank { "—" }, "quality-status-decoder")
            val refresh = if (player.videoFps != null) {
                String.format(Locale.ROOT, "%.2f Hz · %.2f fps", player.displayRefreshRate, player.videoFps)
            } else {
                String.format(Locale.ROOT, "%.2f Hz", player.displayRefreshRate)
            }
            StatusRow(R.string.quality_refresh_rate, refresh, "quality-status-refresh")
        } else {
            StatusRow(R.string.quality_display, player.displayFormats, "quality-status-display")
        }
    }
}

@Composable
private fun StatusRow(label: Int, value: String, tag: String) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), color = Muted, fontSize = 12.sp)
        Text(value, Modifier.weight(1f), color = Color.White, fontSize = 12.sp,
            lineHeight = 16.sp, textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 画幅选项共用同一组预览，画质面板与「更多」内保持一致的选中态。 */
@Composable
internal fun FrameChoices(player: LocalPlayer, modifier: Modifier = Modifier, onApplied: () -> Unit = {}) {
    Column(
        modifier.testTag("frame-choices").selectableGroup().padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (choices in VideoFrame.entries.chunked(3)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (choice in choices) {
                    val active = player.framing == choice && (player.smartFrame || player.zoom == 1f)
                    val label = choice.label?.let { stringResource(it) } ?: choice.key
                    Column(
                        Modifier.weight(1f).heightIn(min = 64.dp).clip(RoundedCornerShape(10.dp))
                            .background(if (active) { Orange.copy(alpha = 0.14f) } else { Color.Transparent })
                            .selectable(active, role = Role.RadioButton) {
                                player.frame(choice)
                                onApplied()
                            }.testTag("frame-${choice.key}")
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    ) {
                        FramePreview(choice, active)
                        Text(
                            label, color = if (active) { Orange } else { Color.White },
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp,
                            maxLines = 2, textAlign = TextAlign.Center,
                        )
                    }
                }
                repeat(3 - choices.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 画幅选项用真实比例的小画面预览，填满模式以裁切内框区分。 */
@Composable
private fun FramePreview(choice: VideoFrame, active: Boolean) {
    val outerShape = RoundedCornerShape(7.dp)
    val ratio = (choice.ratio ?: (16.0 / 9.0)).toFloat()
    val width = minOf(36.dp, 20.dp * ratio)
    val height = minOf(20.dp, 36.dp / ratio)
    val stroke = if (active) { Orange } else { Color.White.copy(alpha = 0.72f) }
    Box(
        Modifier.width(44.dp).height(28.dp).clip(outerShape)
            .background(Color.Black.copy(alpha = 0.42f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), outerShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(width).height(height).clip(RoundedCornerShape(3.dp))
                .background(
                    when {
                        active -> Orange.copy(alpha = 0.20f)
                        else -> Color.White.copy(alpha = 0.08f)
                    },
                )
                .border(
                    1.5.dp,
                    stroke,
                    RoundedCornerShape(3.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (choice == VideoFrame.FILL) {
                Box(Modifier.width(10.dp).height(10.dp).border(1.dp, stroke, RoundedCornerShape(2.dp)))
            }
            if (choice == VideoFrame.SMART) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(Orange.copy(alpha = 0.65f)))
            }
        }
    }
}

@Composable
private fun OptionRow(label: Int, value: String, toggle: Boolean = false, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = click)
        .padding(horizontal = 6.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), color = Color.White, fontSize = 13.sp, lineHeight = 17.sp)
        Text(value, Modifier.fillMaxWidth(0.47f), color = Muted, fontSize = 12.sp,
            textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!toggle) {
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(14.dp), tint = Muted)
        }
    }
    SheetDivider()
}

@Composable
private fun ChoiceLine(title: String, selected: Boolean, enabled: Boolean, tag: String, busy: Boolean = false,
    click: () -> Unit) {
    SheetDivider()
    val haptic = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
        .selectable(selected, enabled = enabled, role = Role.RadioButton) {
            if (!selected) { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
            click()
        }
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val tint = when {
            selected -> Orange
            !enabled -> Muted.copy(alpha = 0.5f)
            else -> Color.White
        }
        Text(title, Modifier.weight(1f), color = tint, fontSize = 13.sp, lineHeight = 18.sp)
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Orange)
        }
    }
}

/** 只展示同一条目实际提供的原片，保留版本名称与文件体积。 */
@Composable
private fun VersionChoices(origin: PlaybackOrigin, switchVersion: suspend (Original) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<String?>(null) }
    for ((index, version) in origin.versions.withIndex()) {
        val size = version.bytes?.takeIf { it > 0 }?.let { Formatter.formatFileSize(context, it) }
        val seconds = origin.entry.minutes * 60L
        val rate = version.bytes?.takeIf { it > 0 && seconds > 0 }?.let {
            String.format(Locale.ROOT, "≈%.1f Mbps", it / 125000.0 / seconds)
        }
        val title = listOfNotNull(version.title, size, rate).joinToString(" · ")
        val active = version.id == origin.version.id
        ChoiceLine(title, active, !active && pending == null, "edition-$index", pending == version.id) {
            pending = version.id
            scope.launch {
                try {
                    switchVersion(version)
                } catch (failure: IOException) {
                    val message = (failure as? DownloadError)?.label ?: R.string.cannot_open
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                } finally {
                    pending = null
                }
            }
        }
    }
}

@Composable
private fun SeasonMarkers(player: LocalPlayer) {
    val context = LocalContext.current
    val markers = player.watching
    for (ending in listOf(false, true)) {
        val saved = if (ending) { markers.credits } else { markers.intro }
        val label = if (ending) { R.string.mark_credits } else { R.string.mark_intro }
        val time = if (saved > 0) { clock(if (ending) { player.duration - saved } else { saved }) } else { "—" }
        OptionRow(label, time, toggle = true) {
            if (!markers.mark(player.displaySeconds, player.duration, ending)) {
                Toast.makeText(context, R.string.marker_limit, Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (markers.intro > 0 || markers.credits > 0) {
        TextButton(onClick = markers::clear) { Text(stringResource(R.string.clear_markers), color = Orange) }
    }
}

@Composable
private fun SectionLabel(label: Int) {
    Text(stringResource(label), Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp),
        color = Muted, fontSize = 11.sp)
}

@Composable
private fun StreamQualityChoices(
    player: LocalPlayer,
    profiles: List<StreamQuality>?,
    loading: Boolean,
    failed: Boolean,
    retry: (() -> Unit)?,
    switchStream: suspend (StreamQuality?) -> Unit,
    scope: CoroutineScope?,
) {
    val context = LocalContext.current
    val coroutineScope = scope ?: rememberCoroutineScope()
    var pending by remember(player) { mutableStateOf<String?>(null) }
    val apply: (StreamQuality?) -> Unit = { quality ->
        if (pending == null) {
            val key = qualityKey(quality)
            pending = key
            coroutineScope.launch {
                try {
                    switchStream(quality)
                } catch (failure: IOException) {
                    val message = (failure as? DownloadError)?.label ?: R.string.quality_failed
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                } finally {
                    pending = null
                }
            }
        }
    }
    val current = player.streamQuality
    val suggestion by produceState<StreamQuality?>(null, player, profiles, current, player.speed, player.activeDecoder) {
        value = null
        if (profiles == null || profiles.size < 2) {
            return@produceState
        }
        var previous: PlayerSample? = null
        while (true) {
            val sample = player.stats() ?: break
            val throughput = player.input?.throughput(SystemClock.elapsedRealtime())
            value = suggestedStream(profiles, throughput, player.speed, player.activeDecoder,
                sample.stalls, sample.decoderDrops, outputBehind = sample.outputBehind(previous))
            previous = sample
            delay(1500)
        }
    }
    ChoiceLine(stringResource(R.string.quality_source_original), current == null,
        current != null && pending == null, "quality-stream-original",
        pending == "original") { apply(null) }
    when {
        loading -> Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("quality-stream-loading")
            .padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Orange)
            Text(stringResource(R.string.quality_loading), color = Muted, fontSize = 13.sp)
        }
        failed -> Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("quality-stream-failed")
            .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.quality_unavailable), Modifier.weight(1f), color = Muted, fontSize = 13.sp)
            if (retry != null) {
                TextButton(onClick = retry) {
                    Text(stringResource(R.string.retry), color = Orange, fontSize = 13.sp)
                }
            }
        }
        profiles != null && profiles.isEmpty() -> Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag("quality-stream-empty").padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.quality_unavailable), color = Muted, fontSize = 13.sp)
        }
        profiles != null -> for ((index, profile) in profiles.withIndex()) {
            val active = current == profile
            val key = qualityKey(profile)
            val hint = if (profile == suggestion && !active) { " · " + stringResource(R.string.suggested_version) } else { "" }
            ChoiceLine(qualityLabel(profile) + hint, active, !active && pending == null, "quality-stream-$index",
                pending == key) { apply(profile) }
        }
    }
}

private fun qualityKey(quality: StreamQuality?): String =
    if (quality == null) { "original" } else { "${quality.resolution}:${quality.bitrate}" }

private fun qualityLabel(quality: StreamQuality): String {
    val resolution = quality.resolution.trim().let { label ->
        if (label.all(Char::isDigit) && label.isNotEmpty()) { "${label}p" } else { label }
    }
    val rate = when {
        quality.bitrate >= 1_000_000L ->
            String.format(Locale.ROOT, "%.1f Mbps", quality.bitrate / 1_000_000.0)
        quality.bitrate > 0L -> String.format(Locale.ROOT, "%.0f kbps", quality.bitrate / 1000.0)
        else -> ""
    }
    return listOf(resolution, rate).filter { it.isNotBlank() }.joinToString(" · ")
}
