package dev.waveflow.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import androidx.core.content.ContextCompat

/** 播放期间才持有焦点并监听外放切换。被打断后由用户决定何时继续。 */
internal class PlaybackAudio(
    private val context: Context,
    private val main: Handler,
    private val pause: () -> Unit,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var active: AudioFocusRequest? = null
    private val headphones = object : BroadcastReceiver() {
        /** 有线或蓝牙耳机断开并即将外放时暂停，忽略已退出播放的通知。 */
        override fun onReceive(context: Context, intent: Intent) {
            if (active != null && intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pause()
            }
        }
    }

    /** 先申请音频焦点再播放，旧请求的迟到回调不能暂停新会话。 */
    fun acquire(): Boolean {
        if (active != null) {
            return true
        }
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                val lost = change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                if (active === request && lost) {
                    pause()
                }
            }, main)
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return false
        }
        active = request
        ContextCompat.registerReceiver(context, headphones, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return true
    }

    /** 暂停、完播和退出共用同一个幂等释放入口。 */
    fun release() {
        val request = active ?: return
        active = null
        context.unregisterReceiver(headphones)
        manager.abandonAudioFocusRequest(request)
    }
}
