package dev.waveflow.android

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.SurfaceHolder
import android.text.format.Formatter
import java.util.Locale
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.jdtech.mpv.MPVLib
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.log2
import uniffi.waveflow_mobile.PlaybackChapter

internal data class PlaybackTrack(
    val id: Int,
    val name: String,
    val codec: String,
    val selected: Boolean,
    val language: String = "",
    val attributes: String = "",
) {
    val identity get() = "$id:$codec:$name"
}

internal enum class VideoFrame(val key: String, val label: Int? = null, val ratio: Double? = null) {
    ORIGINAL("fit", R.string.fit),
    SMART("auto", R.string.smart_frame),
    FILL("fill", R.string.fill),
    WIDE("16:9", ratio = 16.0 / 9),
    CLASSIC("4:3", ratio = 4.0 / 3),
    CINEMA("2.35:1", ratio = 2.35),
}

internal class LocalPlayer(
    context: Context,
    val uri: Uri,
    private var descriptor: ParcelFileDescriptor,
    private var captions: List<File>,
    private var stream: OnlineFile? = null,
    resumeAt: Int = 0,
) : SurfaceHolder.Callback, MPVLib.EventObserver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val playbackAudio = PlaybackAudio(context.applicationContext, main, ::pause)
    private val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    private val engine = checkNotNull(MPVLib.create(context))
    private var attached = false
    private var outputSize = ""
    private var started = false
    var closing by mutableStateOf(false)
        private set
    private var closed = false
    private var deferredRelease: Runnable? = null
    private var loaded = false
    private var confirmed = false
    private val policy = DecoderPolicy(context)
    private var softwareOnly = policy.codecs.isEmpty()
    val streamForPreview get() = stream
    val season = stream?.origin?.season ?: history.episode(uri.toString())?.season
    private val framingKey = "framing:${season ?: uri}"
    private val savedFrame = history.getString(framingKey, null)
    var framing by mutableStateOf(VideoFrame.entries.firstOrNull { it.key == savedFrame } ?: VideoFrame.ORIGINAL)
        private set
    val smartFrame get() = framing == VideoFrame.SMART
    val cropped get() = framing == VideoFrame.FILL
    var zoom by mutableFloatStateOf(1f)
        private set
    private var chapterSource by mutableStateOf(emptyList<PlaybackChapter>())
    val chapters by derivedStateOf { orderedChapters(chapterSource, duration) }
    var secondaryId by mutableStateOf<Int?>(null)
        private set
    var secondarySize by mutableIntStateOf(history.getInt("second-size", 90))
        private set
    var secondaryPosition by mutableIntStateOf(history.getInt("second-position", 76).coerceIn(60, 100))
        private set
    val online get() = stream != null
    val origin get() = stream?.origin
    val interrupted get() = stream?.interrupted == true
    var buffering by mutableStateOf(false)
        private set
    private var seekTarget = history.getInt(uri.toString(), resumeAt.coerceAtLeast(0))
    private var pendingSeek by mutableStateOf<Int?>(null)
    val displaySeconds get() = pendingSeek ?: seconds
    private val redraw = Runnable {
        if (attached && loaded && confirmed && paused && !closing && !closed) {
            engine.command(arrayOf("seek", "0", "relative+exact"))
        }
    }
    private val seekTimeout = Runnable { recoverSeek() }
    var speed by mutableDoubleStateOf(season?.let { history.getFloat("speed:$it", 1f).toDouble() } ?: 1.0)
        private set
    var volume = 100
        private set
    var ready by mutableStateOf(false)
        private set
    var onPausePlayback: (() -> Unit)? = null
    var paused by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var completed by mutableStateOf(false)
        private set
    var verifiedEnd = false
        private set
    var seconds by mutableIntStateOf(0)
        private set
    var duration by mutableIntStateOf(0)
        private set
    private var sourceAspect by mutableFloatStateOf(history.getFloat("aspect:$uri", 0f))
    val aspect get() = framing.ratio?.toFloat() ?: sourceAspect
    var subtitles by mutableStateOf(emptyList<PlaybackTrack>())
        private set
    private var onlineTrack: Int? = null
    private val external = mutableMapOf<Int, File>()
    val activeCaption get() = external[subtitles.firstOrNull { it.selected }?.id]
    val serverCaptions get() = stream?.serverCaptions.orEmpty().filterNot { track ->
        captions.any { it.name.startsWith("${track.index}.") }
    }

    /** 选择服务器外挂时不切换视频，离开原会话或用户改选后丢弃迟到的结果。 */
    suspend fun selectServerCaption(track: ServerCaption) {
        val input = stream ?: throw IOException()
        val original = subtitles
        val file = input.fetchCaption(app, track)
        if (closed || closing || !loaded || failed || completed || input !== stream || subtitles != original) {
            return
        }
        val added = attachCaption(file) ?: throw IOException()
        captions = captions + file
        selectTrack(false, added)
        if (subtitles.none { it.selected && it.id == added }) {
            throw IOException()
        }
    }

    /** 只映射内核实际新增的轨道，坏文件不能占用已有轨道的编号。 */
    private fun attachCaption(file: File): Int? {
        val language = file.nameWithoutExtension.substringAfter('.')
        val index = file.name.substringBefore('.').toIntOrNull()
        val title = stream?.serverCaptions?.firstOrNull { it.index == index }?.name?.ifBlank { language } ?: language
        val count = engine.getPropertyInt("track-list/count") ?: return null
        engine.command(arrayOf("sub-add", file.absolutePath, "auto", title, language))
        if (engine.getPropertyInt("track-list/count") != count + 1 ||
            engine.getPropertyString("track-list/$count/type") != "sub") {
            return null
        }
        val id = engine.getPropertyInt("track-list/$count/id") ?: return null
        external[id] = file
        return id
    }

    /** 外挂文件的加载顺序可变，优先使用文件名恢复，保留旧版轨道标识兼容。 */
    private fun savedCaption(key: String?): PlaybackTrack? = when (key) {
        null, "off" -> null
        "online" -> subtitles.firstOrNull { it.id == onlineTrack }
        else -> subtitles.singleOrNull { it.identity == key || external[it.id]?.name == key }
            ?: subtitles.singleOrNull { external[it.id]?.nameWithoutExtension == key.substringBeforeLast('.') }
    }
    var anchor by mutableStateOf<SyncPoint?>(null)
        private set
    private var timingKey: String? = null

    /** 以原片 URI 和轨道身份隔离校准，换外挂时强制清除前一份文件的设置。 */
    private fun restoreTiming(reset: Boolean = false) {
        val selected = subtitles.firstOrNull { it.selected } ?: run {
            timingKey = null
            anchor = null
            return
        }
        timingKey = downloadId(uri.toString(), selected.identity, "timing")
        val key = timingKey ?: return
        anchor = null
        if (reset) {
            history.edit { remove("$key:scale"); remove("$key:delay") }
        }
        val scale = history.getFloat("$key:scale", 1f).toDouble()
        val shift = history.getFloat("$key:delay", 0f).toDouble()
        engine.setPropertyDouble("sub-speed", scale)
        engine.setPropertyDouble("sub-delay", shift)
        subtitleOffset = (shift * 10).roundToInt()
    }

    /** 按实际解码时钟取点，校准时不移动影片播放头。 */
    fun align(time: Double): Boolean {
        val key = timingKey ?: return false
        if (closed || closing || !loaded || !ready) { return false }
        val now = engine.getPropertyDouble("time-pos") ?: return false
        val point = SyncPoint(time, now)
        val previous = anchor
        val timing = if (previous == null) { captionTiming(point) } else { captionTiming(previous, point) }
        if (timing == null) { return false }
        engine.setPropertyDouble("sub-speed", timing.scale)
        engine.setPropertyDouble("sub-delay", timing.delay)
        subtitleOffset = (timing.delay * 10).roundToInt()
        history.edit {
            putFloat("$key:scale", timing.scale.toFloat())
            putFloat("$key:delay", timing.delay.toFloat())
        }
        anchor = if (previous == null) { point } else { null }
        return true
    }

    /** 重置时连同两点校正产生的时间倍率一起清除。 */
    fun resetTiming() {
        if (loaded && !closed && !closing) {
            restoreTiming(reset = true)
        }
    }
    private var trackCount = 0
    private val app = context.applicationContext as WaveFlowApp
    val gestures get() = app.preferences.gestures
    val preferredLanguage = app.preferences.language
        .preferred(context.resources.configuration.locales[0])
    var captionLookupStarted = false
    val canMatchCaption get() = preferredLanguage != R.string.caption_disabled &&
        !closed && !closing && ready && !failed && !completed &&
        !history.contains("sid:$uri") && subtitles.preferredCaption(preferredLanguage) == null &&
        subtitles.none { it.selected && season != null && it.language == history.getString("sid-language:$season", null) }
    val subtitlesEnabled get() = subtitles.any { it.selected }
    var subtitleSize by mutableIntStateOf(history.getInt("subtitle-size:${season ?: uri}", history.getInt("subtitle-size", 100)).coerceIn(60, 180))
        private set
    var subtitleRaise by mutableIntStateOf(history.getInt("subtitle-raise:${season ?: uri}", history.getInt("subtitle-raise", 0)).coerceIn(0, 40))
        private set
    var subtitleOffset by mutableIntStateOf(0)
        private set
    var audioDelay by mutableIntStateOf(history.getInt("audio-delay:$uri", 0).coerceIn(-50, 50))
        private set

    /** 毫秒级音画修正单独记在当前版本，不改变字幕时间。 */
    fun adjustAudio(tenths: Int) {
        if (closed || closing || !loaded) {
            return
        }
        engine.setPropertyDouble("audio-delay", tenths.coerceIn(-50, 50) / 10.0)
        audioDelay = engine.getPropertyDouble("audio-delay")?.let { (it * 10).roundToInt() } ?: audioDelay
        history.edit { putInt("audio-delay:$uri", audioDelay) }
    }

    var audio by mutableStateOf(emptyList<PlaybackTrack>())
        private set

    init {
        engine.requestLogMessages("no")
        engine.setOptionString("config", "no")
        engine.setOptionString("idle", "yes")
        engine.setOptionString("force-window", "no")
        engine.setOptionString("vo", "gpu")
        engine.setOptionString("gpu-context", "android")
        if (softwareOnly) {
            engine.setOptionString("hwdec", "no")
        } else {
            engine.setOptionString("hwdec-codecs", policy.codecs)
            engine.setOptionString("hwdec", "mediacodec-copy")
            engine.setOptionString("hwdec-software-fallback", "yes")
        }
        if (!policy.hdr) {
            engine.setOptionString("target-prim", "bt.709")
            engine.setOptionString("target-trc", "bt.1886")
            engine.setOptionString("tone-mapping", "mobius")
        }
        engine.setOptionString("ao", "audiotrack,opensles")
        engine.setOptionString("audio-delay", (audioDelay / 10.0).toString())
        engine.setOptionString("sub-ass-override", "scale")
        engine.setOptionString("sub-auto", "no")
        engine.setOptionString("sub-use-margins", "no")
        engine.setOptionString("sub-scale-with-window", "no")
        engine.setOptionString("sub-scale", (subtitleSize / 100.0).toString())
        engine.setOptionString("sub-pos", (100 - subtitleRaise).toString())
        engine.setOptionString("secondary-sub-scale", (secondarySize / 100.0).toString())
        engine.setOptionString("secondary-sub-pos", secondaryPosition.toString())
        engine.setOptionString("speed", speed.toString())
        engine.setOptionString("video-aspect-override", framing.ratio?.toString() ?: "no")
        engine.setOptionString("panscan", if (cropped) { "1" } else { "0" })
        engine.setOptionString("start", seekTarget.toString())
        if (online) {
            engine.setOptionString("cache", "yes")
            engine.setOptionString("cache-on-disk", "no")
            engine.setOptionString("cache-secs", "4")
            engine.setOptionString("demuxer-max-bytes", "${readAheadMiB(0, 0, policy.lowRam)}MiB")
            engine.setOptionString("demuxer-max-back-bytes", "4MiB")
        }
        engine.init()
        engine.addObserver(this)
        if (online) {
            engine.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        }
        engine.observeProperty("dwidth", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("dheight", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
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

    /** 原片读取中断后仅替换输入，复用画面和播放器；定位到最后确认过的秒数。 */
    fun resumeStream(input: OnlineFile, file: ParcelFileDescriptor): Boolean {
        val previous = stream ?: return false
        if (closed || closing || !failed || !previous.interrupted || !attached) {
            return false
        }
        if (!input.matches(previous)) {
            throw DownloadError(R.string.wrong_version)
        }
        val old = descriptor
        descriptor = file
        stream = input
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            previous.close()
            old.close()
        }
        seekTarget = history.getInt(uri.toString(), origin?.version?.resumeAt ?: 0).coerceAtLeast(0)
        seconds = seekTarget
        engine.setPropertyString("start", seekTarget.toString())
        failed = false
        paused = !playbackAudio.acquire()
        engine.setPropertyBoolean("pause", paused)
        loadFile()
        return true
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
            engine.setPropertyString("sub-font-size", if (width < height) { "82" } else { "60" })
            if (!started) {
                started = true
                if (!paused && !playbackAudio.acquire()) {
                    pause()
                }
                loadFile()
                return
            }
            main.removeCallbacks(redraw)
            if (loaded && confirmed && paused) {
                main.postDelayed(redraw, 100L)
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

    /** 仅在装载文件或轨道增减时重建快照，打开菜单不再遍历内核。 */
    private fun refreshTracks() {
        if (closed || !loaded) {
            return
        }
        val textTracks = mutableListOf<PlaybackTrack>()
        val soundTracks = mutableListOf<PlaybackTrack>()
        trackCount = engine.getPropertyInt("track-list/count") ?: 0
        val mainSubtitle = engine.getPropertyString("sid")?.toIntOrNull()
        val second = engine.getPropertyString("secondary-sid")?.toIntOrNull()
        for (index in 0 until trackCount) {
            val path = "track-list/$index"
            val target = when (engine.getPropertyString("$path/type")) {
                "sub" -> textTracks
                "audio" -> soundTracks
                else -> continue
            }
            val id = engine.getPropertyInt("$path/id") ?: continue
            val language = engine.getPropertyString("$path/lang").orEmpty().takeUnless { it == "und" }.orEmpty()
            val name = listOfNotNull(
                engine.getPropertyString("$path/title"),
                language,
            ).filter { it.isNotBlank() && it != "und" }.distinct().joinToString(" · ")
            target.add(
                PlaybackTrack(
                    id,
                    name,
                    engine.getPropertyString("$path/codec").orEmpty().uppercase(),
                    if (target === textTracks) { id == mainSubtitle } else { engine.getPropertyBoolean("$path/selected") == true },
                    language,
                    if (target === soundTracks) {
                        val channels = engine.getPropertyInt("$path/demux-channel-count") ?: 0
                        listOfNotNull(
                            if (channels > 0) { app.getString(R.string.audio_channels, channels) } else { null },
                            if (engine.getPropertyBoolean("$path/default") == true) { app.getString(R.string.audio_default) } else { null },
                            if (engine.getPropertyBoolean("$path/commentary") == true || name.contains("commentary", true)) {
                                app.getString(R.string.track_notes)
                            } else { null },
                        ).joinToString(" · ")
                    } else { "" },
                ),
            )
        }
        secondaryId = second?.takeIf { id -> textTracks.any { it.id == id && !it.selected } }
        subtitles = textTracks
        audio = soundTracks
    }

    /** 只在用户打开信息面板时读取当前文件的真实解码属性，不根据扩展名猜测。 */
    fun mediaInfo(context: Context): List<Pair<Int, String>> {
        if (closed || !loaded || closing) {
            return emptyList()
        }
        val rows = mutableListOf<Pair<Int, String>>()
        val width = engine.getPropertyInt("video-params/w")
        val height = engine.getPropertyInt("video-params/h")
        if (width != null && height != null) {
            rows.add(R.string.resolution to "$width × $height")
        }
        val profile = engine.getPropertyInt("current-tracks/video/dolby-vision-profile")
        val matrix = engine.getPropertyString("video-params/colormatrix")
        val range = when {
            profile != null && profile > 0 -> "Dolby Vision · P$profile"
            matrix == "dolbyvision" -> "Dolby Vision"
            else -> when (engine.getPropertyString("video-params/gamma")) {
                "pq" -> "HDR · PQ"
                "hlg" -> "HDR · HLG"
                else -> null
            }
        }
        if (range != null) {
            rows.add(R.string.dynamic_range to range)
        }
        val fields = listOf(
            R.string.file_format to "file-format",
            R.string.video_codec to "video-format",
            R.string.audio_codec to "audio-codec-name",
            R.string.audio_output to "audio-out-params/hr-channels",
            R.string.decode_type to "hwdec-current",
        )
        for ((label, property) in fields) {
            val value = engine.getPropertyString(property)?.takeIf { it.isNotBlank() } ?: continue
            val text = when {
                property == "hwdec-current" && value == "no" -> "CPU"
                property == "audio-codec-name" -> audioCodecLabel(value)
                property == "audio-out-params/hr-channels" -> {
                    val format = engine.getPropertyString("audio-out-params/format").orEmpty()
                    when {
                        format.startsWith("spdif") -> "$value · S/PDIF"
                        format.removeSuffix("p") in setOf("u8", "s16", "s32", "s64", "float", "double") -> "$value · PCM"
                        else -> value
                    }
                }
                else -> value
            }
            rows.add(label to text)
        }
        audio.firstOrNull { it.selected }?.let { track ->
            val description = listOf(track.name, track.attributes).filter { it.isNotBlank() }.joinToString(" · ")
            if (description.isNotBlank()) {
                rows.add(R.string.audio_track to description)
            }
        }
        if (subtitlesEnabled) {
            val captions = subtitles.filter { it.selected || it.id == secondaryId }.map { track ->
                listOf(track.name, track.codec).filter { it.isNotBlank() }.joinToString(" · ")
            }
            if (captions.isNotEmpty()) {
                rows.add(R.string.subtitle_track to captions.joinToString("\n"))
            }
        }
        engine.getPropertyDouble("container-fps")?.takeIf { it.isFinite() && it > 0 }?.let {
            rows.add(R.string.frame_rate to String.format(Locale.ROOT, "%.3f fps", it))
        }
        engine.getPropertyString("file-size")?.toLongOrNull()?.takeIf { it > 0 }?.let {
            rows.add(R.string.file_size to Formatter.formatFileSize(context, it))
        }
        if (duration > 0) {
            rows.add(R.string.media_duration to clock(duration))
        }
        engine.getPropertyInt("frame-drop-count")?.let { rows.add(R.string.frame_drops to it.toString()) }
        engine.getPropertyDouble("video-bitrate")?.takeIf { it.isFinite() && it > 0 }?.let {
            rows.add(R.string.video_rate to String.format(Locale.ROOT, "%.1f Mbps", it / 1_000_000))
        }
        if (online) {
            engine.getPropertyDouble("demuxer-cache-duration")?.takeIf { it.isFinite() && it >= 0 }?.let {
                rows.add(R.string.stream_ahead to String.format(Locale.ROOT, "%.1f s", it))
            }
        }
        return rows
    }

    /** 内核选中新轨才原子替换缓存；加载或落盘失败时恢复原选轨，包括关闭状态。 */
    fun applyCaption(candidate: File, file: File, label: String, automatic: Boolean): Boolean {
        if (closed || closing || !loaded) {
            return false
        }
        val before = subtitles.map { it.id }.toSet()
        val original = subtitles.firstOrNull { it.selected }?.id
        engine.command(arrayOf("sub-add", candidate.absolutePath, "select", label, "und"))
        refreshTracks()
        val added = subtitles.firstOrNull { it.id !in before }
        if (added == null || !added.selected || !candidate.renameTo(file)) {
            if (added != null) {
                engine.command(arrayOf("sub-remove", added.id.toString()))
            }
            engine.setPropertyString("sid", original?.toString() ?: "no")
            refreshTracks()
            return false
        }
        onlineTrack?.takeIf { it in before }?.let { previous ->
            engine.command(arrayOf("sub-remove", previous.toString()))
            external.remove(previous)
            refreshTracks()
        }
        for (old in captions) {
            if (old != file && old.name.startsWith("9.online.")) {
                old.delete()
            }
        }
        onlineTrack = added.id
        external[added.id] = file
        captions = captions.filterNot { it.name.startsWith("9.online.") } + file
        restoreTiming(reset = true)
        history.edit {
            putString("online-label:$uri", label)
            if (!automatic) {
                putString("sid:$uri", "online")
                putString("last-sid:$uri", "online")
            }
        }
        return true
    }

    /** 字号和高度跨片保留，时间偏移按十分之一秒调整，仅对当前字幕生效。 */
    fun adjustSubtitles(size: Int = subtitleSize, raise: Int = subtitleRaise, offset: Int = subtitleOffset) {
        if (closed || closing || !loaded) {
            return
        }
        if (size != subtitleSize) {
            engine.setPropertyDouble("sub-scale", size.coerceIn(60, 180) / 100.0)
            subtitleSize = engine.getPropertyDouble("sub-scale")?.let { (it * 100).roundToInt() } ?: subtitleSize
            history.edit { putInt("subtitle-size:${season ?: uri}", subtitleSize) }
        }
        if (raise != subtitleRaise) {
            engine.setPropertyString("sub-pos", (100 - raise.coerceIn(0, 40)).toString())
            subtitleRaise = engine.getPropertyDouble("sub-pos")?.let { 100 - it.roundToInt() } ?: subtitleRaise
            history.edit { putInt("subtitle-raise:${season ?: uri}", subtitleRaise) }
        }
        if (offset != subtitleOffset) {
            engine.setPropertyDouble("sub-delay", offset.coerceIn(-3000, 3000) / 10.0)
            subtitleOffset = engine.getPropertyDouble("sub-delay")?.let { (it * 10).roundToInt() } ?: subtitleOffset
            timingKey?.let { key -> history.edit { putFloat("$key:delay", subtitleOffset / 10f) } }
        }
    }

    /** 只回读本次切换的轨道 ID，遇到自动选择或未知编号时再核对整份轨道表。 */
    private fun refreshSelection(isAudio: Boolean) {
        val value = engine.getPropertyString(if (isAudio) { "aid" } else { "sid" })
        val id = value?.toIntOrNull()
        val tracks = if (isAudio) { audio } else { subtitles }
        if (value != "no" && tracks.none { it.id == id }) {
            refreshTracks()
            return
        }
        val updated = tracks.map { track ->
            val selected = track.id == id
            if (track.selected == selected) { track } else { track.copy(selected = selected) }
        }
        if (isAudio) {
            audio = updated
        } else {
            subtitles = updated
        }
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
        if (!isAudio && secondaryId != null && (id == null || secondaryId == id)) {
            selectSecondary(null, persist = id != null)
        }
        val previous = if (isAudio) { null } else { subtitles.firstOrNull { it.selected } }
        engine.setPropertyString(property, id?.toString() ?: "no")
        refreshSelection(isAudio)
        val tracks = if (isAudio) { audio } else { subtitles }
        val selected = tracks.firstOrNull { it.selected }
        if (selected?.id != id) {
            return
        }
        val last = selected ?: previous
        val identity = when {
            last == null -> null
            !isAudio && last.id == onlineTrack -> "online"
            !isAudio -> external[last.id]?.name ?: last.identity
            else -> last.identity
        }
        if (!isAudio && selected != null && selected != previous) {
            restoreTiming()
        }
        history.edit {
            if (season != null && selected?.language?.isNotBlank() == true) {
                putString("$property-language:$season", selected.language)
            }
            putString("$property:$uri", if (selected == null) { "off" } else { identity })
            if (!isAudio && identity != null) {
                putString("last-sid:$uri", identity)
            }
        }
    }

    /** 关闭只隐藏字幕；重新打开优先恢复本片上次所选轨道，失效时才选第一条。 */
    fun toggleSubtitles() {
        if (subtitlesEnabled) {
            selectTrack(false, null)
            return
        }
        val last = history.getString("last-sid:$uri", null)
        val previous = savedCaption(last)
        val track = previous ?: subtitles.firstOrNull() ?: return
        selectTrack(false, track.id)
        val second = history.getString("second:$uri", null)
        savedCaption(second)?.let { selectSecondary(it.id, persist = false) }
    }

    /** 只恢复本片已确认过的选择，轨道编号、编码或名称不符时保留内核默认值。 */
    private fun restoreTracks() {
        val sound = history.getString("aid:$uri", null)
        val text = history.getString("sid:$uri", null)
        refreshTracks()
        val savedAudio = season?.let { history.getString("aid-language:$it", null) }
        val soundTrack = audio.singleOrNull { it.identity == sound }
            ?: audio.firstOrNull { sound == null && it.language == savedAudio }
        soundTrack?.let {
            engine.setPropertyString("aid", it.id.toString())
            refreshSelection(true)
        }
        if (text == null) {
            if (preferredLanguage == R.string.caption_disabled) {
                engine.setPropertyString("sid", "no")
                refreshSelection(false)
                return
            }
            val savedText = season?.let { history.getString("sid-language:$it", null) }
            val track = subtitles.firstOrNull { it.language == savedText } ?: subtitles.preferredCaption(preferredLanguage) ?: return
            if (!track.selected) {
                engine.setPropertyString("sid", track.id.toString())
                refreshSelection(false)
            }
            return
        }
        when (text) {
            "off" -> engine.setPropertyString("sid", "no")
            else -> savedCaption(text)?.let {
                engine.setPropertyString("sid", it.id.toString())
            }
        }
        refreshSelection(false)
    }

    /** 副轨独立回读，同一轨不能同时作为主字幕和副字幕。 */
    fun selectSecondary(id: Int?, persist: Boolean = true) {
        if (closed || !loaded || (id != null && (!subtitlesEnabled || subtitles.none { it.id == id && !it.selected }))) {
            return
        }
        engine.setPropertyString("secondary-sid", id?.toString() ?: "no")
        secondaryId = engine.getPropertyString("secondary-sid")?.toIntOrNull()
        if (persist && secondaryId == id) {
            val selected = subtitles.firstOrNull { it.id == id }
            history.edit { putString("second:$uri", selected?.let { external[it.id]?.name ?: it.identity }) }
        }
    }

    /** 字号和位置分别属于副轨，不写入主轨样式。 */
    fun adjustSecondary(size: Int = secondarySize, position: Int = secondaryPosition) {
        if (closed || !loaded) {
            return
        }
        engine.setPropertyDouble("secondary-sub-scale", size.coerceIn(60, 180) / 100.0)
        engine.setPropertyDouble("secondary-sub-pos", position.coerceIn(60, 100).toDouble())
        secondarySize = engine.getPropertyDouble("secondary-sub-scale")?.let { (it * 100).roundToInt() } ?: secondarySize
        secondaryPosition = engine.getPropertyDouble("secondary-sub-pos")?.roundToInt() ?: secondaryPosition
        history.edit {
            putInt("second-size", secondarySize)
            putInt("second-position", secondaryPosition)
        }
    }

    /** 同一季只保存明确选择的播放速度，长按临时加速不改变偏好。 */
    fun setRate(rate: Double, temporary: Boolean = false) {
        val maximum = if (temporary) { 3.0 } else { 2.0 }
        if (closed || closing || rate !in 0.5..maximum || speed == rate) {
            return
        }
        engine.setPropertyDouble("speed", rate)
        speed = rate
        if (!temporary && season != null) {
            history.edit { putFloat("speed:$season", rate.toFloat()) }
        }
    }

    /** 仅调节本片音量，不改系统音量，也不做额外增益。 */
    fun adjustVolume(percent: Int) {
        if (closed || volume == percent) {
            return
        }
        volume = percent.coerceIn(0, 100)
        engine.setPropertyDouble("volume", volume.toDouble())
    }

    /** 固定比例只改变显示宽高比，填满才裁切。手势临时还原不改按季记忆。 */
    fun frame(choice: VideoFrame = VideoFrame.ORIGINAL, temporary: Boolean = false) {
        if (closed || !loaded) {
            return
        }
        val changed = framing != choice
        if (changed) {
            engine.setPropertyString("video-aspect-override", choice.ratio?.toString() ?: "no")
            engine.setPropertyDouble("panscan", if (choice == VideoFrame.FILL) { 1.0 } else { 0.0 })
            framing = choice
        }
        if (!temporary) {
            if (changed || !smartFrame) {
                scale(1f)
            }
            history.edit { putString(framingKey, choice.key) }
        }
    }

    /** 对同一渲染表面调整倍率，不靠重建 Surface 缩放。 */
    fun scale(factor: Float) {
        if (closed || !loaded || !factor.isFinite()) {
            return
        }
        val target = factor.coerceIn(0.6f, 3f)
        if (zoom != target) {
            engine.setPropertyDouble("video-zoom", log2(target.toDouble()))
            zoom = target
        }
    }

    /** 优先使用服务端标记，否则读取封装内章节；限制异常文件的轨道查询开销。 */
    private fun readChapters(): List<PlaybackChapter> {
        val remote = origin?.version?.chapters ?: history.chapters(uri.toString())
        if (chapterSkips(remote, duration.takeIf { it > 0 } ?: Int.MAX_VALUE).isNotEmpty()) {
            return remote
        }
        val count = (engine.getPropertyInt("chapter-list/count") ?: 0).coerceIn(0, 128)
        return (0 until count).mapNotNull { index ->
            val time = engine.getPropertyDouble("chapter-list/$index/time") ?: return@mapNotNull null
            if (!time.isFinite()) {
                return@mapNotNull null
            }
            PlaybackChapter(time.toInt(), engine.getPropertyString("chapter-list/$index/title").orEmpty())
        }.ifEmpty { remote }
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
                onlineTrack = null
                if (seekTarget > 0) {
                    main.postDelayed(seekTimeout, 2500)
                }
                external.clear()
                for (caption in captions) {
                    if (caption.name.startsWith("9.online.")) {
                        val label = history.getString("online-label:$uri", null) ?: "Online"
                        refreshTracks()
                        val before = subtitles.map { it.id }.toSet()
                        engine.command(arrayOf("sub-add", caption.absolutePath, "auto", label, "und"))
                        refreshTracks()
                        onlineTrack = subtitles.firstOrNull { it.id !in before }?.id
                        onlineTrack?.let { external[it] = caption }
                    } else {
                        attachCaption(caption)
                    }
                }
                restoreTracks()
                restoreTiming()
                val second = history.getString("second:$uri", null)
                savedCaption(second)?.let { selectSecondary(it.id, persist = false) }
                chapterSource = readChapters()
                return@post
            }
            if (!loaded || (pendingSeek != null && (interrupted || engine.getPropertyBoolean("seeking") == true))) {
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
            val persist = paused || pendingSeek != null
            confirmed = true
            if (!ready || persist) {
                updateClock()
            }
            ready = true
            if (persist) {
                savePosition()
            }
            deferredRelease?.run()
        }
    }

    /** 仅自然结束清除断点，解码失败或手动退出保留上次进度。 */
    override fun eventEndFile(reason: Int, error: Int) {
        main.post {
            if (!closed) {
                playbackAudio.release()
                buffering = false
                main.removeCallbacks(seekTimeout)
                val verified = loaded && confirmed && duration > 0
                if (interrupted || reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR) {
                    savePosition()
                }
                loaded = false
                confirmed = false
                pendingSeek = null
                if (interrupted) {
                    ready = false
                    failed = true
                    deferredRelease?.run()
                    return@post
                }
                when (reason) {
                    MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> {
                        verifiedEnd = verified
                        completed = true
                        seconds = duration
                        if (verified) {
                            record(0, finished = true)
                        }
                    }
                    MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> failed = true
                }
                deferredRelease?.run()
            }
        }
    }

    /** 同时读取宽高，避免切换时将临时比例或新旧尺寸的组合写回原片。 */
    private fun updateAspect() {
        if (framing.ratio != null) {
            return
        }
        val width = engine.getPropertyInt("dwidth") ?: return
        val height = engine.getPropertyInt("dheight") ?: return
        if (width <= 0 || height <= 0) {
            return
        }
        val ratio = width.toFloat() / height
        if (ratio in 0.1f..10f && abs(ratio - sourceAspect) > 0.005f) {
            sourceAspect = ratio
            history.edit { putFloat("aspect:$uri", ratio) }
        }
    }

    /** 仅由内核报告网络缓冲，不把手动暂停、拖动或正常预读当作卡顿。 */
    override fun eventProperty(property: String, value: Boolean) {
        if (property == "paused-for-cache") {
            main.post {
                if (!closed && !failed && !completed) {
                    buffering = value
                }
            }
        }
    }

    /** 内核推送整秒与显示尺寸，不需要界面定时查询。 */
    override fun eventProperty(property: String, value: Long) {
        if (value !in 0..Int.MAX_VALUE.toLong()) {
            return
        }
        main.post {
            if (closed) {
                return@post
            }
            val number = value.toInt()
            when (property) {
                "track-list/count" -> {
                    if (loaded && number != trackCount) {
                        refreshTracks()
                    }
                }
                "dwidth", "dheight" -> updateAspect()
                "duration" -> {
                    if (number > 0) {
                        duration = number
                        stream?.let { input ->
                            val budget = readAheadMiB(input.onGetSize(), number, policy.lowRam)
                            engine.setPropertyString("demuxer-max-bytes", "${budget}MiB")
                        }
                        if (ready) {
                            history.edit { putInt("duration:$uri", duration) }
                        }
                    }
                }
                "time-pos" -> {
                    if (loaded && confirmed) {
                        acceptPosition(number)
                        return@post
                    }
                    if (confirmPendingPosition()) {
                        deferredRelease?.run()
                    }
                }
            }
        }
    }

    /** 断流时内核也可能回显跳转目标，必须等时钟实际走过该秒才确认缓存内的跳转。 */
    private fun confirmPendingPosition(): Boolean {
        val target = pendingSeek ?: return false
        if (!loaded || closed || engine.getPropertyBoolean("seeking") != false) {
            return false
        }
        val actual = engine.getPropertyInt("time-pos") ?: return false
        if (actual < 0 || abs(actual - target) > 1 || (interrupted && actual <= target)) {
            return false
        }
        main.removeCallbacks(seekTimeout)
        confirmed = true
        acceptPosition(actual)
        savePosition()
        return true
    }

    /** 暂停和跳转完成时即时校准，不把未确认的预览位置写入断点。 */
    private fun updateClock() {
        if (!loaded || !confirmed || closed || engine.getPropertyBoolean("seeking") == true) {
            return
        }
        engine.getPropertyInt("time-pos")?.let(::acceptPosition)
    }

    /** 仅明确回到片头并收到零秒确认时清除断点，普通播放每五秒保存。 */
    private fun acceptPosition(position: Int) {
        if (position < 0) {
            return
        }
        val rewound = pendingSeek == 0 && position == 0
        pendingSeek = null
        if (rewound) {
            record(0, finished = false)
        }
        if (position == seconds) {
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
        app.library.recordProgress(uri, position, duration, finished, origin, online)
    }

    /** 退到后台时暂停并保存断点，回到前台由用户手动继续。 */
    fun pause() {
        if (closed) {
            return
        }
        engine.setPropertyBoolean("pause", true)
        paused = true
        onPausePlayback?.invoke()
        playbackAudio.release()
        updateClock()
        savePosition()
    }

    /** 切换播放状态；完播后从头重播，不继承初次加载的断点。 */
    fun toggle() {
        if (closed || closing) {
            return
        }
        if (!completed && !paused && loaded) {
            pause()
            return
        }
        if (!playbackAudio.acquire()) {
            return
        }
        if (completed) {
            ready = false
            verifiedEnd = false
            completed = false
            seconds = 0
            seekTarget = 0
            engine.setPropertyString("start", "0")
            loadFile()
        }
        engine.setPropertyBoolean("pause", false)
        paused = false
    }

    /** 只在文件就绪后提交绝对秒数跳转。 */
    fun seek(target: Int) {
        if (!closing && loaded && duration > 0) {
            if (online) {
                savePosition()
            }
            main.removeCallbacks(seekTimeout)
            seekTarget = target.coerceIn(0, duration)
            pendingSeek = seekTarget
            confirmed = false
            engine.command(arrayOf("seek", seekTarget.toString(), "absolute+exact"))
            main.postDelayed(seekTimeout, 2500)
        }
    }

    /** 硬解冲刷后长期不出帧时，当前影片只回退一次软解，不把未确认的跳转目标写进历史。 */
    private fun recoverSeek() {
        if (closed || !loaded || confirmed) {
            return
        }
        if (online || softwareOnly || engine.getPropertyBoolean("seeking") != true || engine.getPropertyString("hwdec-current") == "no") {
            pendingSeek = null
            return
        }
        softwareOnly = true
        engine.setPropertyString("hwdec", "no")
        engine.command(arrayOf("seek", seekTarget.toString(), "absolute+exact"))
        main.postDelayed(seekTimeout, 2500)
    }

    /** 先停观察和解码再关文件，迟到的事件不再访问原生对象。 */
    override fun close() {
        if (!closed) {
            releaseNow {}
        }
    }

    /** 跳转后立即返回时，最多留一段转场时间给解码器确认；超时沿用旧断点。 */
    fun release(detached: () -> Unit) {
        if (closing) {
            return
        }
        closing = true
        if (pendingSeek != null && !confirmPendingPosition()) {
            val finish = Runnable {
                confirmPendingPosition()
                releaseNow(detached)
            }
            deferredRelease = finish
            main.postDelayed(finish, 750)
            return
        }
        releaseNow(detached)
    }

    /** 销毁页面时不等待跳转；移除所有待执行回调后再异步解绑输出。 */
    private fun releaseNow(detached: () -> Unit) {
        deferredRelease = null
        playbackAudio.release()
        savePosition()
        closed = true
        closing = true
        engine.removeObserver(this)
        main.removeCallbacksAndMessages(null)
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            try {
                stream?.close()
                detach()
                main.post(detached)
                engine.destroy()
            } finally {
                descriptor.close()
            }
        }
    }
}
