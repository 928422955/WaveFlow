package dev.waveflow.android

import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs

private data class SessionState(
    val position: Int,
    val duration: Int,
    val paused: Boolean,
    val buffering: Boolean,
    val speed: Float,
    val hasNext: Boolean,
) {
    /** 系统会按速度推算进度，只有切换状态、跳转或明显漂移时才需要再次跨进程更新。 */
    fun needsUpdate(previous: SessionState?, elapsed: Long): Boolean {
        if (previous == null || paused != previous.paused || buffering != previous.buffering ||
            speed != previous.speed || duration != previous.duration || hasNext != previous.hasNext
        ) {
            return true
        }
        if (paused || buffering) {
            return position != previous.position
        }
        val predicted = previous.position + elapsed * speed / 1000.0
        return abs(position - predicted) >= 2.0
    }

    /** 暂停和缓冲时冻结系统时钟，未知时长不提供跳转。 */
    fun playbackState(now: Long): PlaybackState {
        val state = when {
            paused -> PlaybackState.STATE_PAUSED
            buffering -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PLAYING
        }
        var actions = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
        if (duration > 0) {
            actions = actions or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
        }
        if (hasNext) {
            actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        }
        return PlaybackState.Builder().setActions(actions)
            .setState(state, position * 1000L, if (paused || buffering) { 0f } else { speed }, now)
            .build()
    }
}

/** 只在播放器可见或处于画中画时接管媒体键，不公布片名、路径、账号和远端地址。 */
@Composable
internal fun PlaybackSession(player: LocalPlayer, next: (() -> Unit)?) {
    if (!player.ready || player.failed || player.completed || player.closing) {
        return
    }
    val host = LocalActivity.current as MainActivity
    val advance by rememberUpdatedState(next)
    LaunchedEffect(host, player) {
        host.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val session = MediaSession(host, "WaveFlow")
            val controller = session.controller
            val callback = object : MediaSession.Callback() {
                /** 拒绝切集、退后台或关闭播放器后才到达的旧指令。 */
                private fun available(): Boolean =
                    host.mediaController === controller && host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        player.ready && !player.failed && !player.completed && !player.closing

                /** 重复播放指令不反转暂停状态。 */
                override fun onPlay() {
                    if (available() && player.paused) {
                        player.toggle()
                    }
                }

                /** 音频焦点丢失后再收到暂停指令也不会恢复播放。 */
                override fun onPause() {
                    if (available() && !player.paused) {
                        player.pause()
                    }
                }

                /** 系统使用毫秒，先限制范围再转秒，防止溢出。 */
                override fun onSeekTo(pos: Long) {
                    if (available() && player.duration > 0) {
                        player.seek((pos / 1000L).coerceIn(0L, player.duration.toLong()).toInt())
                    }
                }

                /** 与画面右侧双击采用相同的快进步长。 */
                override fun onFastForward() {
                    if (available()) {
                        player.seek(player.displaySeconds + player.gestures.forward)
                    }
                }

                /** 连续后退基于上次请求的位置，不等待解码器回读。 */
                override fun onRewind() {
                    if (available()) {
                        player.seek(player.displaySeconds - player.gestures.rewind)
                    }
                }

                /** 只允许切换到已经下载的相邻集，不从耳机发起网络播放。 */
                override fun onSkipToNext() {
                    if (available()) {
                        advance?.invoke()
                    }
                }
            }
            try {
                session.setCallback(callback)
                host.mediaController = controller
                var previous: SessionState? = null
                var publishedAt = 0L
                snapshotFlow {
                    SessionState(player.displaySeconds, player.duration, player.paused, player.buffering,
                        player.speed.toFloat(), advance != null)
                }.collect { state ->
                    val now = SystemClock.elapsedRealtime()
                    if (!state.needsUpdate(previous, now - publishedAt)) {
                        return@collect
                    }
                    if (previous?.duration != state.duration) {
                        session.setMetadata(MediaMetadata.Builder()
                            .putLong(MediaMetadata.METADATA_KEY_DURATION, state.duration * 1000L).build())
                    }
                    session.setPlaybackState(state.playbackState(now))
                    if (previous == null) {
                        session.isActive = true
                    }
                    previous = state
                    publishedAt = now
                }
            } finally {
                if (host.mediaController === controller) {
                    host.mediaController = null
                }
                session.setCallback(null)
                session.release()
            }
        }
    }
}
