package dev.waveflow.android

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import uniffi.waveflow_mobile.Original
import uniffi.waveflow_mobile.StreamQuality

internal data class QueueEntry(
    val label: String,
    val active: Boolean,
    val local: Boolean,
    val number: Int?,
    val preview: EpisodePreview? = null,
    val play: () -> Unit,
)

internal class SleepTimer {
    var minutes by mutableIntStateOf(0)
        private set
    var until by mutableLongStateOf(0L)
        private set

    /** 负一表示播完本集，固定分钟数使用单调时钟，换集不重置。 */
    fun set(value: Int, startedAt: Long = SystemClock.elapsedRealtime()) {
        minutes = value
        until = if (value > 0) { startedAt + value * 60_000L } else { 0L }
    }

    /** 剩余秒数向上取整，避免未到期时显示零；换集不重新计算截止时间。 */
    fun remaining(now: Long = SystemClock.elapsedRealtime()): Int =
        (((until - now).coerceAtLeast(0L) + 999L) / 1000L).toInt()

    /** 在原截止时间上追加十分钟，不重置已经过去的时间，也不恢复已过期的定时。 */
    fun extend() {
        if (remaining() > 0) {
            until += 600_000L
            minutes += 10
        }
    }
}

/** 面板可见时才刷新倒计时，调整选项不会影响播放器时钟。 */
@Composable
internal fun SleepOptions(sleep: SleepTimer) {
    val deadline = sleep.until
    var remaining by remember(deadline) { mutableIntStateOf(sleep.remaining()) }
    val vibration = LocalHapticFeedback.current
    LaunchedEffect(deadline) {
        while (remaining > 0) {
            delay(1000L)
            remaining = sleep.remaining()
        }
    }
    if (remaining > 0) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                clock(remaining), Modifier.weight(1f).testTag("sleep-remaining").padding(end = 6.dp),
                color = Orange, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = sleep::extend,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.height(40.dp).background(Orange.copy(alpha = 0.12f), RoundedCornerShape(8.dp)),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Text(stringResource(R.string.extend_timer), color = Orange, fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        for (choices in listOf(listOf(0, -1, 15), listOf(30, 45, 60))) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                for (minutes in choices) {
                    val label = when (minutes) {
                        0 -> stringResource(R.string.sleep_off)
                        -1 -> stringResource(R.string.sleep_end)
                        else -> stringResource(R.string.timer_minutes, minutes)
                    }
                    val active = sleep.minutes == minutes
                    val shape = RoundedCornerShape(8.dp)
                    val background by animateColorAsState(
                        if (active) { Orange.copy(alpha = 0.12f) } else { Color.White.copy(alpha = 0.045f) },
                        label = "sleepBackground",
                    )
                    val border by animateColorAsState(
                        if (active) { Orange.copy(alpha = 0.32f) } else { Color.White.copy(alpha = 0.07f) },
                        label = "sleepBorder",
                    )
                    Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(shape)
                        .background(background)
                        .border(1.dp, border, shape)
                        .selectable(active, role = Role.RadioButton) {
                            vibration.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            sleep.set(minutes)
                        }
                        .padding(horizontal = 4.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                        Text(label, color = if (active) { Orange } else { Color.White }, fontSize = 13.sp,
                            fontWeight = if (active) { FontWeight.SemiBold } else { FontWeight.Medium },
                            textAlign = TextAlign.Center, lineHeight = 18.sp)
                    }
                }
            }
        }
    }
}

/** 面板内切换章节、分集与工具，不叠加新窗口，关闭后回到原播放位置。 */
@Composable
internal fun PlaybackTools(player: LocalPlayer, queue: List<QueueEntry>, sleep: SleepTimer, modifier: Modifier,
    close: () -> Unit, switchVersion: (suspend (Original) -> Unit)?,
    switchStream: (suspend (StreamQuality?) -> Unit)? = null, profiles: List<StreamQuality>? = null,
    profilesLoading: Boolean = false, profilesFailed: Boolean = false,
    loadProfiles: (() -> Unit)? = null, retryProfiles: (() -> Unit)? = null,
    switchScope: CoroutineScope? = null,
    info: @Composable () -> Unit) {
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
    val tabOptions = options.map { label ->
        val short = when (label) {
            R.string.play_tools -> R.string.player_options_tab
            R.string.media_info -> R.string.player_info_tab
            else -> label
        }
        SheetTab(stringResource(short), "tools-$label")
    }
    val reserveSearch = maxOf(queue.size, chapters.size) >= DIRECTORY_SEARCH_THRESHOLD
    val hasSearch = when (tab) {
        R.string.play_queue -> queue.size >= DIRECTORY_SEARCH_THRESHOLD
        R.string.chapter_list -> chapters.size >= DIRECTORY_SEARCH_THRESHOLD
        else -> false
    }
    val tabs = @Composable { buttons: Modifier ->
        PlayerTabs(
            options = tabOptions,
            selected = options.indexOf(tab).coerceAtLeast(0),
            modifier = if (reserveSearch && !hasSearch) { buttons.padding(end = 48.dp) } else { buttons },
            onSelect = { tab = options[it] },
        )
    }
    Column(modifier.testTag("playback-tools")) {
        if (tab != R.string.play_queue && tab != R.string.chapter_list) {
            tabs(Modifier.fillMaxWidth())
            HorizontalDivider(color = Color.White.copy(alpha = 0.10f))
        }
        when (tab) {
            R.string.media_info -> info()
            R.string.play_queue -> key(tab) {
                val rows = remember(queue) { queue.map { DirectoryItem(it.label, it.number, downloaded = it.local, preview = it.preview) } }
                val active = remember(queue) { queue.indexOfFirst { it.active } }
                PlaybackDirectory(rows, active, false, tabs) { index ->
                    val entry = queue[index]
                    close()
                    if (!entry.active) {
                        entry.play()
                    }
                }
            }
            R.string.chapter_list -> key(tab) {
                val format = stringResource(R.string.chapter_no)
                val rows = remember(chapters, format) {
                    chapters.mapIndexed { index, chapter ->
                        val title = chapter.title.ifBlank { format.format(index + 1) }
                        DirectoryItem(title, index + 1, clock(chapter.second))
                    }
                }
                val active by remember(player, chapters) { derivedStateOf { chapters.chapterAt(player.displaySeconds) } }
                PlaybackDirectory(rows, active, true, tabs) { index ->
                    player.seek(chapters[index].second)
                    close()
                }
            }
            else -> PlayerOptions(player, sleep, switchVersion, close, switchStream, profiles,
                profilesLoading, profilesFailed, loadProfiles, retryProfiles, switchScope)
        }
    }
}
