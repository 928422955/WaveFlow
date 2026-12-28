package dev.waveflow.android

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.SurfaceHolder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.jdtech.mpv.MPVLib
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext

internal data class PlaybackTrack(
    val id: Int,
    val name: String,
    val codec: String,
    val selected: Boolean,
) {
    val identity get() = "$id:$codec:$name"
}

internal class LocalPlayer(
    context: Context,
    val uri: Uri,
    private val descriptor: ParcelFileDescriptor,
    private val captions: List<File>,
) : SurfaceHolder.Callback, MPVLib.EventObserver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    private val engine = checkNotNull(MPVLib.create(context))
    private var attached = false
    private var outputSize = ""
    private var started = false
    var closing by mutableStateOf(false)
        private set
    private var closed = false
    private var loaded = false
    private var confirmed = false
    private var softwareOnly = false
    private var seekTarget = history.getInt(uri.toString(), 0)
    private val seekTimeout = Runnable { recoverSeek() }
    var speed by mutableDoubleStateOf(1.0)
        private set
    var volume = 100
        private set
    var ready by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var completed by mutableStateOf(false)
        private set
    var seconds by mutableIntStateOf(0)
        private set
    var duration by mutableIntStateOf(0)
        private set
    var cropped by mutableStateOf(false)
        private set
    var subtitles by mutableStateOf(emptyList<PlaybackTrack>())
        private set
    var audio by mutableStateOf(emptyList<PlaybackTrack>())
        private set

    init {
        engine.requestLogMessages("no")
        engine.setOptionString("config", "no")
        engine.setOptionString("idle", "yes")
        engine.setOptionString("force-window", "no")
        engine.setOptionString("vo", "gpu")
        engine.setOptionString("gpu-context", "android")
        engine.setOptionString("hwdec", "mediacodec-copy")
        engine.setOptionString("ao", "audiotrack,opensles")
        engine.setOptionString("sub-auto", "no")
        engine.setOptionString("start", seekTarget.toString())
        engine.init()
        engine.addObserver(this)
        engine.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    }

    /** 画面恢复时只重绑输出，不重复打开文件或重置进度。 */
    override fun surfaceCreated(holder: SurfaceHolder) {
        if (closed) {
            return
        }
        engine.attachSurface(holder.surface)
        attached = true
        if (started) {
            engine.setPropertyString("vo", "gpu")
        }
    }

    /** 仅向解码器传入当前持有的文件描述符，退出时再关闭。 */
    private fun loadFile() {
        engine.command(arrayOf("loadfile", "fd://${descriptor.fd}", "replace"))
    }

    /** 旋转后按实际输出尺寸更新视频比例。 */
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!closed && attached) {
            val size = "${width}x$height"
            if (size == outputSize) {
                return
            }
            outputSize = size
            engine.setPropertyString("android-surface-size", size)
            if (!started) {
                started = true
                loadFile()
                return
            }
            if (loaded && confirmed && paused) {
                engine.command(arrayOf("seek", "0", "relative+exact"))
            }
        }
    }

    /** Surface 销毁前先让渲染线程停止使用旧窗口。 */
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        detach()
    }

    /** 避免页面退出和系统回调重复释放同一窗口。 */
    @Synchronized
    private fun detach() {
        if (!attached) {
            return
        }
        engine.setPropertyString("vo", "null")
        engine.detachSurface()
        attached = false
        outputSize = ""
    }

    /** 用每类轨道的实际 ID 选轨，文件中的排列次序不等同于轨道编号。 */
    fun refreshTracks() {
        if (closed || !loaded) {
            return
        }
        val textTracks = mutableListOf<PlaybackTrack>()
        val soundTracks = mutableListOf<PlaybackTrack>()
        val count = engine.getPropertyInt("track-list/count") ?: 0
        for (index in 0 until count) {
            val path = "track-list/$index"
            val target = when (engine.getPropertyString("$path/type")) {
                "sub" -> textTracks
                "audio" -> soundTracks
                else -> continue
            }
            val id = engine.getPropertyInt("$path/id") ?: continue
            val name = listOfNotNull(
                engine.getPropertyString("$path/title"),
                engine.getPropertyString("$path/lang"),
            ).filter { it.isNotBlank() && it != "und" }.distinct().joinToString(" · ")
            target.add(
                PlaybackTrack(
                    id,
                    name,
                    engine.getPropertyString("$path/codec").orEmpty().uppercase(),
                    engine.getPropertyBoolean("$path/selected") == true,
                ),
            )
        }
        subtitles = textTracks
        audio = soundTracks
    }

    /** 关闭字幕不会禁用音轨；选轨后以播放器回读状态为准。 */
    fun selectTrack(isAudio: Boolean, id: Int?) {
        if (closed || !loaded) {
            return
        }
        val property = if (isAudio) {
            "aid"
        } else {
            "sid"
        }
        if (id == null && isAudio) {
            return
        }
        engine.setPropertyString(property, id?.toString() ?: "no")
        refreshTracks()
        val tracks = if (isAudio) { audio } else { subtitles }
        val selected = tracks.firstOrNull { it.selected }
        if (selected?.id == id) {
            history.edit { putString("$property:$uri", selected?.identity ?: "off") }
        }
    }

    /** 只恢复本片已确认过的选择，轨道编号、编码或名称不符时保留内核默认值。 */
    private fun restoreTracks() {
        val sound = history.getString("aid:$uri", null)
        val text = history.getString("sid:$uri", null)
        if (sound == null && text == null) {
            return
        }
        refreshTracks()
        audio.singleOrNull { it.identity == sound }?.let {
            engine.setPropertyString("aid", it.id.toString())
        }
        if (text == "off") {
            engine.setPropertyString("sid", "no")
        } else {
            subtitles.singleOrNull { it.identity == text }?.let {
                engine.setPropertyString("sid", it.id.toString())
            }
        }
        refreshTracks()
    }

    /** 倍速仅应用于当前播放器，长按结束时可恢复之前的选择。 */
    fun setRate(rate: Double) {
        if (closed || rate !in 0.5..2.0 || speed == rate) {
            return
        }
        engine.setPropertyDouble("speed", rate)
        speed = rate
    }

    /** 仅调节本片音量，不改系统音量，也不做额外增益。 */
    fun adjustVolume(percent: Int) {
        if (closed || volume == percent) {
            return
        }
        volume = percent.coerceIn(0, 100)
        engine.setPropertyDouble("volume", volume.toDouble())
    }

    /** 保留原始比例，只在用户明确选择时裁剪画面。 */
    fun toggleCrop() {
        if (closed || !loaded) {
            return
        }
        val ratio = if (cropped) {
            0.0
        } else {
            1.0
        }
        engine.setPropertyDouble("panscan", ratio)
        cropped = engine.getPropertyDouble("panscan") == 1.0
    }

    /** 跳转完成后再读实际解码位置；暂停时没有定时轮询，也要同步新断点。 */
    override fun event(eventId: Int) {
        if (eventId != MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED &&
            eventId != MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART
        ) {
            return
        }
        main.post {
            if (closed) {
                return@post
            }
            if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) {
                loaded = true
                if (seekTarget > 0) {
                    main.postDelayed(seekTimeout, 2500)
                }
                for (caption in captions) {
                    val language = caption.nameWithoutExtension.substringAfter('.')
                    engine.command(arrayOf("sub-add", caption.absolutePath, "auto", language, language))
                }
                restoreTracks()
                return@post
            }
            if (!loaded) {
                return@post
            }
            main.removeCallbacks(seekTimeout)
            if (!ready) {
                history.edit {
                    putLong("played:$uri", System.currentTimeMillis())
                    if (duration > 0) {
                        putInt("duration:$uri", duration)
                    }
                }
            }
            confirmed = true
            ready = true
            if (paused) {
                updateClock()
                savePosition()
            }
        }
    }

    /** 仅自然结束清除断点，解码失败或手动退出保留上次进度。 */
    override fun eventEndFile(reason: Int, error: Int) {
        main.post {
            if (!closed) {
                main.removeCallbacks(seekTimeout)
                val verified = loaded && confirmed && duration > 0
                loaded = false
                confirmed = false
                when (reason) {
                    MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> {
                        completed = true
                        seconds = duration
                        if (verified) {
                            record(0, finished = true)
                        }
                    }
                    MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> failed = true
                }
            }
        }
    }

    /** 由内核推送整秒变化，暂停或隐藏控制层时不需要界面定时查询。 */
    override fun eventProperty(property: String, value: Long) {
        if (value !in 0..Int.MAX_VALUE.toLong()) {
            return
        }
        main.post {
            if (closed) {
                return@post
            }
            if (property == "duration" && value > 0) {
                duration = value.toInt()
                if (ready) {
                    history.edit { putInt("duration:$uri", duration) }
                }
            }
            if (property == "time-pos" && loaded && confirmed) {
                acceptPosition(value.toInt())
            }
        }
    }

    /** 暂停和跳转完成时即时校准，不把未确认的预览位置写入断点。 */
    private fun updateClock() {
        if (!loaded || !confirmed || closed || engine.getPropertyBoolean("seeking") == true) {
            return
        }
        engine.getPropertyInt("time-pos")?.let(::acceptPosition)
    }

    /** 控制层只读取变化后的秒数，持久化仍按五秒间隔。 */
    private fun acceptPosition(position: Int) {
        if (position < 0 || position == seconds) {
            return
        }
        seconds = position
        if (seconds % 5 == 0) {
            savePosition()
        }
    }

    /** 只记录确认过的播放位置，尚未解码的零秒不清除上次断点。 */
    private fun savePosition() {
        if (loaded && confirmed && seconds > 0) {
            record(seconds, finished = false)
        }
    }

    /** 时钟与待同步修订号一起保存，本机文档永不加入远端队列。 */
    private fun record(position: Int, finished: Boolean) {
        val key = uri.toString()
        if (history.getInt(key, -1) == position && history.getBoolean("finished:$uri", false) == finished) {
            return
        }
        history.edit {
            putInt(key, position)
            if (uri.scheme == "file" && duration > 0) {
                putBoolean("finished:$uri", finished)
                putLong("revision:$uri", history.getLong("revision:$uri", 0) + 1)
            }
        }
    }

    /** 退到后台时暂停并保存断点，回到前台由用户手动继续。 */
    fun pause() {
        if (closed) {
            return
        }
        engine.setPropertyBoolean("pause", true)
        paused = true
        updateClock()
        savePosition()
    }

    /** 切换播放状态；完播后从头重播，不继承初次加载的断点。 */
    fun toggle() {
        if (closed) {
            return
        }
        if (completed) {
            ready = false
            completed = false
            seconds = 0
            seekTarget = 0
            engine.setPropertyString("start", "0")
            loadFile()
        }
        if (!paused && loaded) {
            pause()
            return
        }
        engine.setPropertyBoolean("pause", false)
        paused = false
    }

    /** 只在文件就绪后提交绝对秒数跳转。 */
    fun seek(target: Int) {
        if (!closed && loaded && duration > 0) {
            main.removeCallbacks(seekTimeout)
            seekTarget = target.coerceIn(0, duration)
            confirmed = false
            engine.command(arrayOf("seek", seekTarget.toString(), "absolute+exact"))
            main.postDelayed(seekTimeout, 2500)
        }
    }

    /** 硬解冲刷后长期不出帧时，当前影片只回退一次软解，不把未确认的跳转目标写进历史。 */
    private fun recoverSeek() {
        if (closed || !loaded || confirmed || engine.getPropertyBoolean("seeking") != true) {
            return
        }
        if (softwareOnly || engine.getPropertyString("hwdec-current") == "no") {
            return
        }
        softwareOnly = true
        engine.setPropertyString("hwdec", "no")
        engine.command(arrayOf("seek", seekTarget.toString(), "absolute+exact"))
    }

    /** 先停观察和解码再关文件，迟到的事件不再访问原生对象。 */
    override fun close() {
        release {}
    }

    /** 停用交互后在工作线程等待视频输出释放，系统同步销毁 Surface 时仍等待解绑完成。 */
    fun release(detached: () -> Unit) {
        if (closed) {
            return
        }
        savePosition()
        closed = true
        closing = true
        engine.removeObserver(this)
        main.removeCallbacksAndMessages(null)
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            try {
                detach()
                main.post(detached)
                engine.destroy()
            } finally {
                descriptor.close()
            }
        }
    }
}
