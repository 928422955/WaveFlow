package dev.waveflow.android

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal data class QueueEntry(val label: String, val active: Boolean, val local: Boolean, val play: () -> Unit)

internal class SleepTimer {
    var minutes by mutableIntStateOf(0)
        private set
    var until by mutableLongStateOf(0L)
        private set

    /** 负一表示播完本集，固定分钟数使用单调时钟，换集不重置。 */
    fun set(value: Int) {
        minutes = value
        until = if (value > 0) { SystemClock.elapsedRealtime() + value * 60_000L } else { 0L }
    }
}

/** 仅自然完播才倒计时，打开菜单、离开播放或手动取消均不得延迟发起下一次请求。 */
@Composable
internal fun PlaybackEnd(player: LocalPlayer, sleep: SleepTimer, next: (() -> Unit)?, title: String?,
    visible: Boolean, modifier: Modifier) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    val advance by rememberUpdatedState(next)
    var cancelled by remember(player, player.completed) { mutableStateOf(false) }
    var countdown by remember(player, player.completed) { mutableIntStateOf(5) }
    LaunchedEffect(player, sleep.until) {
        if (sleep.until > 0) {
            delay((sleep.until - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            player.pause()
            cancelled = true
            sleep.set(0)
        }
    }
    LaunchedEffect(player.completed, sleep.minutes) {
        if (player.completed && sleep.minutes < 0) {
            cancelled = true
            sleep.set(0)
        }
    }
    if (!player.completed || !visible || !settings.autoplay || next == null || cancelled || sleep.minutes < 0) {
        return
    }
    LaunchedEffect(player) {
        while (countdown > 0) {
            delay(1000)
            countdown--
        }
        cancelled = true
        if (player.completed && !player.closing) {
            advance?.invoke()
        }
    }
    Row(modifier.background(Panel, RoundedCornerShape(16.dp)).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (!title.isNullOrBlank()) { Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(stringResource(R.string.next_in, countdown), color = Orange, fontSize = 13.sp)
        }
        TextButton(onClick = { cancelled = true }) { Text(stringResource(R.string.keep_position)) }
    }
}

/** 面板内切换章节、分集与工具，不叠加新窗口，关闭后回到原播放位置。 */
@Composable
internal fun PlaybackTools(player: LocalPlayer, queue: List<QueueEntry>, sleep: SleepTimer, modifier: Modifier,
    close: () -> Unit, info: @Composable () -> Unit) {
    val chapters = player.chapters
    val options = remember(chapters, queue) {
        buildList {
            if (queue.isNotEmpty()) { add(R.string.play_queue) }
            if (chapters.isNotEmpty()) { add(R.string.chapter_list) }
            add(R.string.play_tools)
            add(R.string.media_info)
        }
    }
    var tab by remember(options) { mutableIntStateOf(options.first()) }
    Column(modifier.heightIn(max = 468.dp)) {
        LazyRow(Modifier.fillMaxWidth()) {
            itemsIndexed(options) { _, label ->
                TextButton({ tab = label }, modifier = Modifier.testTag("tools-$label")) {
                    Text(stringResource(label), color = if (label == tab) { Orange } else { Muted })
                }
            }
        }
        when (tab) {
            R.string.media_info -> info()
            R.string.play_queue -> {
                val state = rememberLazyListState(queue.indexOfFirst { it.active }.coerceAtLeast(0))
                LazyColumn(state = state) {
                    itemsIndexed(queue) { _, row ->
                        Row(Modifier.fillMaxWidth().clickable { close(); if (!row.active) { row.play() } }
                            .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(row.label, Modifier.weight(1f), if (row.active) { Orange } else { Color.White },
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (row.local) { DownloadMark(Modifier.padding(start = 8.dp)) }
                        }
                    }
                }
            }
            R.string.chapter_list -> {
                val active = chapters.indexOfLast { it.second <= player.displaySeconds }
                val state = rememberLazyListState(active.coerceAtLeast(0))
                LazyColumn(state = state) {
                    itemsIndexed(chapters) { index, chapter ->
                        Row(Modifier.fillMaxWidth().clickable { player.seek(chapter.second); close() }.padding(14.dp)) {
                            Text(chapter.title.ifBlank { stringResource(R.string.chapter_no, index + 1) }, Modifier.weight(1f),
                                color = if (index == active) { Orange } else { Color.White }, maxLines = 2)
                            Text(clock(chapter.second), color = Muted)
                        }
                    }
                }
            }
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    Adjustment(stringResource(R.string.audio_delay), "${player.audioDelay * 100} ms",
                        player.audioDelay, -50..50, 1, change = player::adjustAudio)
                }
                item { Text(stringResource(R.string.sleep_timer), color = Muted) }
                item {
                    LazyRow {
                        itemsIndexed(listOf(0, 15, 30, 45, 60, -1)) { _, minutes ->
                            val label = when (minutes) {
                                0 -> stringResource(R.string.sleep_off)
                                -1 -> stringResource(R.string.sleep_end)
                                else -> stringResource(R.string.timer_minutes, minutes)
                            }
                            TextButton(onClick = { sleep.set(minutes) }) {
                                Text(label, color = if (sleep.minutes == minutes) { Orange } else { Color.White })
                            }
                        }
                    }
                }
            }
        }
    }
}
