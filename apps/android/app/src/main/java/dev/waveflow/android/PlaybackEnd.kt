package dev.waveflow.android

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay

/** 定时暂停独立于控制栏和小窗；恢复前台时重新核对包含休眠时间的截止时间。 */
@Composable
private fun SleepDeadline(player: LocalPlayer, sleep: SleepTimer, lifecycle: Lifecycle) {
    val deadline = sleep.until
    if (deadline == 0L) {
        return
    }
    val expire = {
        if (sleep.until == deadline && sleep.remaining() == 0 && !player.closing) {
            if (!player.completed && !player.failed && !player.paused) {
                player.pause()
            }
            sleep.set(0)
        }
    }
    DisposableEffect(player, deadline, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                expire()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(player, deadline) {
        while (sleep.until == deadline && !player.closing) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                expire()
                break
            }
            delay(remaining)
        }
    }
}

internal class NextAction(val play: () -> Unit, val cancel: () -> Unit)

/** 只在本次自然完播时决定能否连播。离开前台、打开面板或定时到期后不重新启动。 */
@Composable
internal fun playbackAdvance(
    player: LocalPlayer,
    sleep: SleepTimer,
    visible: Boolean,
    next: (() -> Unit)?,
): NextAction? {
    val host = LocalActivity.current as MainActivity
    val lifecycle = host.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val settings = (host.application as WaveFlowApp).preferences
    SleepDeadline(player, sleep, lifecycle)
    if (!player.completed) {
        return null
    }
    val deadline = remember(player) { sleep.until }
    val stopAtEnd = sleep.minutes < 0
    val allowed = visible && next != null && player.verifiedEnd && !player.closing &&
        !player.failed && settings.autoplay && !stopAtEnd && sleep.until == deadline &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    var cancelled by remember(player) { mutableStateOf(!allowed) }
    if (!allowed) {
        LaunchedEffect(player, stopAtEnd) {
            cancelled = true
            if (stopAtEnd) {
                sleep.set(0)
            }
        }
        return null
    }
    if (cancelled) {
        return null
    }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                cancelled = true
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return NextAction(play = {
        if (!cancelled) {
            cancelled = true
            if (player.completed && !player.closing && !host.miniature && settings.autoplay &&
                lifecycleState.isAtLeast(Lifecycle.State.RESUMED) &&
                (deadline == 0L || SystemClock.elapsedRealtime() < deadline)
            ) {
                next?.invoke()
            }
        }
    }, cancel = { cancelled = true })
}

/** 倒计时只刷新卡片，点击和计时结束共用一次播放机会，取消不修改全局连播偏好。 */
@Composable
internal fun NextEpisodeCard(title: String?, action: NextAction) {
    val latest by rememberUpdatedState(action)
    var countdown by remember { mutableIntStateOf(5) }
    LaunchedEffect(Unit) {
        while (countdown > 0) {
            delay(1000)
            countdown--
        }
        latest.play()
    }
    Row(
        Modifier.fillMaxWidth().testTag("next-card").clip(RoundedCornerShape(18.dp)).background(Panel),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 64.dp).testTag("next-now").clickable(onClick = action.play)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_next), null, Modifier.size(24.dp), Orange)
            Column {
                if (!title.isNullOrBlank()) {
                    Text(title, color = Color.White, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(stringResource(R.string.next_in, countdown), color = Orange, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        TextButton(onClick = action.cancel, modifier = Modifier.padding(end = 6.dp)) {
            Text(stringResource(R.string.keep_position), color = Color.White)
        }
    }
}
