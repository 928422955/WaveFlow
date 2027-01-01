package dev.waveflow.android

import android.content.Intent
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** 信息面板只显示播放器返回的可用字段，横屏时可滚动。 */
@Composable
internal fun MediaInfo(player: LocalPlayer, modifier: Modifier) {
    val context = LocalContext.current
    val rows by produceState(emptyList<Pair<Int, String>>(), player) {
        var previous = player.streamBytesRead
        var sampled = SystemClock.elapsedRealtime()
        while (true) {
            val facts = player.mediaInfo(context)
            val now = SystemClock.elapsedRealtime()
            val bytes = player.streamBytesRead
            val last = previous
            value = if (bytes != null && last != null && bytes >= last && now - sampled >= 1000L) {
                val rate = (bytes - last) * 0.008 / (now - sampled)
                facts + (R.string.stream_read_rate to String.format(Locale.ROOT, "%.1f Mbps", rate))
            } else { facts }
            sampled = now
            previous = bytes
            delay(1500)
        }
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp)) {
        MediaFacts(rows, compact = true)
        TextButton(onClick = {
            val report = playbackReport(player.stats(), rows)
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
            context.startActivity(Intent.createChooser(send, null))
        }, modifier = Modifier.testTag("share-playback")) {
            Text(stringResource(R.string.share_metrics), color = Orange, fontSize = 13.sp)
        }
    }
}

/** 整数倍速不带小数尾零。 */
internal fun rateLabel(rate: Double): String = rate.toString().removeSuffix(".0") + "×"

private val rateRows = listOf(listOf(0.5, 0.75, 1.0), listOf(1.25, 1.5, 2.0))

/** 倍速从按钮上方展开，浮层不参与底栏测量，选中后保留播放或暂停状态。 */
@Composable
internal fun RateMenu(player: LocalPlayer, visible: Boolean, close: () -> Unit, modifier: Modifier) {
    val pivot = TransformOrigin(0.5f, 1f)
    AnimatedVisibility(
        visible = visible, modifier = modifier,
        enter = fadeIn(tween(110)) + scaleIn(tween(160), initialScale = 0.86f, transformOrigin = pivot),
        exit = fadeOut(tween(95)) + scaleOut(tween(110), targetScale = 0.92f, transformOrigin = pivot),
    ) {
        val shape = RoundedCornerShape(20.dp)
        Column(
            Modifier.testTag("rate-menu").clip(shape).background(Panel.copy(alpha = 0.97f))
                .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
                .verticalScroll(rememberScrollState()).padding(6.dp).selectableGroup(),
        ) {
            for ((index, row) in rateRows.withIndex()) {
                if (index > 0) {
                    HorizontalDivider(Modifier.padding(horizontal = 10.dp), color = Color.White.copy(alpha = 0.10f))
                }
                Row(Modifier.fillMaxWidth()) {
                    for (rate in row) {
                        val active = player.speed == rate
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                                .selectable(active, enabled = visible, role = Role.RadioButton) {
                                    player.setRate(rate)
                                    close()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                rateLabel(rate),
                                Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                                    .background(if (active) { Orange } else { Color.Transparent }, CircleShape)
                                    .padding(vertical = 8.dp),
                                color = if (active) { PanelQuiet } else { Color.White },
                                fontWeight = if (active) { FontWeight.Bold } else { FontWeight.Medium },
                                fontSize = 14.sp, textAlign = TextAlign.Center, maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 面板直接读取当前文件轨道，音轨与字幕的相同编号互不影响。 */
@Composable
internal fun TrackPicker(
    player: LocalPlayer, modifier: Modifier, captions: SubtitleSession, visible: Boolean,
) {
    var sound by remember(visible) { mutableStateOf(false) }
    val primaryIndex = player.primarySubtitles.indexOfFirst { it.selected }.coerceAtLeast(0)
    val primaryList = remember(player, player.subtitlesEnabled) { LazyListState(primaryIndex) }
    LaunchedEffect(visible, primaryIndex) {
        if (!visible && (primaryList.firstVisibleItemIndex != primaryIndex || primaryList.firstVisibleItemScrollOffset != 0)) {
            primaryList.requestScrollToItem(primaryIndex)
        }
    }
    var secondary by remember(visible, player.subtitlesEnabled) { mutableStateOf(false) }
    val tracks = if (sound) {
        player.audio
    } else {
        player.primarySubtitles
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
        val hasCaptions = player.subtitles.isNotEmpty()
        val dual = player.subtitlesEnabled && player.subtitles.size > 1
        val tabs = buildList {
            add(SheetTab(stringResource(if (dual) { R.string.primary_caption } else { R.string.subtitles }), "tracks-primary"))
            if (dual) {
                add(SheetTab(stringResource(R.string.secondary_caption), "tracks-secondary"))
            }
            add(SheetTab(stringResource(R.string.audio), "tracks-audio"))
        }
        val active = when {
            sound -> tabs.lastIndex
            secondary && dual -> 1
            else -> 0
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PlayerTabs(tabs, active, Modifier.weight(1f)) { index ->
                sound = index == tabs.lastIndex
                secondary = dual && !sound && index == 1
            }
            if (hasCaptions) {
                Row(Modifier.width(104.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!sound) {
                        LocalIconButton(
                            R.drawable.ic_tune, R.string.caption_tune,
                            enabled = player.subtitlesEnabled && (!secondary || player.secondaryId != null),
                            background = false, click = { captions.tuning = true },
                        )
                        val label = stringResource(R.string.sub_toggle)
                        Switch(
                            checked = player.subtitlesEnabled,
                            onCheckedChange = { player.toggleSubtitles() },
                            colors = waveSwitchColors(),
                            modifier = Modifier.testTag("subtitle-toggle").semantics { contentDescription = label },
                        )
                    }
                }
            }
        }
        SheetDivider()

        if (dual && secondary) {
            val alternatives = remember(tracks) { tracks.filterNot { it.selected } }
            val secondaryList = remember(player) {
                LazyListState(alternatives.indexOfFirst { it.id == player.secondaryId } + 1)
            }
            LazyColumn(
                Modifier.weight(1f).testTag("secondary-tracks"),
                state = secondaryList,
            ) {
                item {
                    TrackRow(stringResource(R.string.no_secondary), "", player.secondaryId == null) {
                        player.selectSecondary(null)
                    }
                }
                items(alternatives, key = { it.id }) { track ->
                    SheetDivider(inset = true)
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
            LazyColumn(
                Modifier.weight(1f).testTag(if (sound) { "audio-tracks" } else { "subtitle-tracks" }),
                state = list,
            ) {
                if (tracks.isEmpty() && (sound || player.serverCaptions.isEmpty())) {
                    item {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            val label = if (sound) { R.string.no_audio } else { R.string.no_subtitle_tracks }
                            Text(stringResource(label), color = Muted, fontSize = 13.sp)
                        }
                    }
                }
                items(tracks, key = { it.id }) { track ->
                    if (track.id != tracks.first().id) {
                        SheetDivider(inset = true)
                    }
                    val name = track.name.ifBlank { stringResource(R.string.track_number, track.id) }
                    val origin = if (!sound && track.id == player.onlineTrack) {
                        stringResource(R.string.downloaded)
                    } else { track.attributes }
                    val description = listOf(origin, audioCodecLabel(track.codec)).filter(String::isNotBlank).joinToString(" · ")
                    if (!sound && track.id == player.onlineTrack) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                TrackRow(name, description, track.selected) { player.selectTrack(false, track.id) }
                            }
                            RemoveCaption(player, track.id)
                        }
                    } else {
                        TrackRow(name, description, track.selected) { player.selectTrack(sound, track.id) }
                    }
                }
                if (!sound && visible && player.serverCaptions.isNotEmpty()) {
                    item(key = "server-captions") { ServerCaptionChoices(player) }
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
    val color = if (selected) { Orange } else { Color.White }
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = choose)
            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.width(3.dp).height(14.dp).background(if (selected) { Orange } else { Color.Transparent }))
        Text(name, Modifier.weight(1f), color, fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = if (selected) { FontWeight.Medium } else { FontWeight.Normal },
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (codec.isNotBlank()) {
            Text(codec, Modifier.widthIn(max = 104.dp), Muted, fontSize = 11.sp,
                lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
