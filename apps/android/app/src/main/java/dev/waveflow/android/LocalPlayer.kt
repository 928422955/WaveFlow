package dev.waveflow.android

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.SurfaceHolder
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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.log2
import kotlinx.coroutines.Dispatchers
import uniffi.waveflow_mobile.PlaybackChapter
import uniffi.waveflow_mobile.StreamOutput
import uniffi.waveflow_mobile.StreamQuality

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
    private var descriptor: ParcelFileDescriptor?,
    captions: List<File>,
    private var stream: OnlineFile? = null,
    resumeAt: Int = 0,
    private var handoff: VersionHandoff? = null,
    private val streamUrl: String? = null,
    val transcodeId: String? = null,
    val streamQuality: StreamQuality? = null,
    val sourceOutput: StreamOutput? = null,
    private val policy: DecoderPolicy = DecoderPolicy(context),
) : SurfaceHolder.Callback2, MPVLib.EventObserver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val app = context.applicationContext as WaveFlowApp
    private val playbackAudio = PlaybackAudio(context.applicationContext, main, ::pause)
    private val history = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)
    private val engine = checkNotNull(MPVLib.create(context))
    private val surface = PlayerSurface(this, engine, main) {
        if (!paused && !playbackAudio.acquire()) {
            pause()
        }
        loadFile()
    }
    internal val redrawingSurface get() = surface.redrawingSurface
    internal val input get() = stream
    var closing by mutableStateOf(false)
        private set
    internal var closed = false
        private set
    private var deferredRelease: Runnable? = null
    internal var loaded = false
        private set
    private var confirmed = false
    private val pressure = BufferPressure()
    private var budget: ReadBudget? = null
    private var nextBudgetCheck = 0L
    var statistics by mutableStateOf(handoff?.statistics ?: false)
    private val output = PlayerOutput(this, app, engine, policy, handoff)
    val quality get() = output.quality
    val displayFormats get() = output.displayFormats
    val hardwareAvailable get() = output.hardwareAvailable
    val hdrDisplay get() = output.hdrDisplay
    val videoFps get() = output.videoFps
    val displayRefreshRate get() = output.displayRefreshRate
    val sourceHdr get() = output.sourceHdr
    val outputHdr get() = output.outputHdr
    val activeDecoder get() = output.activeDecoder
    val matchRefreshRate get() = output.matchRefreshRate
    fun adjustQuality(field: QualityField, choice: QualityChoice) = output.adjustQuality(field, choice)
    fun applyRefreshMatch(enabled: Boolean) = output.applyRefreshMatch(enabled)
    internal fun noteDisplayRefresh(rate: Double?) = output.noteDisplayRefresh(rate)
    fun allowsChoice(choice: QualityChoice) = output.allowsChoice(choice)
    fun activeChoice(field: QualityField) = output.activeChoice(field)
    val transcoding get() = streamUrl != null
    val streamForPreview get() = stream?.takeUnless { transcoding }
    val streamBytesRead get() = if (transcoding) { null } else { stream?.bytesRead }
    val streamNetwork get() = stream?.network
    val season = stream?.origin?.season ?: history.episode(uri.toString())?.season
    private val series = stream?.origin?.let { movie ->
        movie.seasonKey?.let { seriesGroup(movie.owner, it) }
    } ?: history.episode(uri.toString())?.series ?: season
    val watching = WatchPreferences(history, season)
    val seriesCaption get() = series?.let { history.trackPreference(it, "sid") }
    private var pausedAt: Long? = null
    private val framingKey = "framing:${series ?: uri}"
    private val savedFrame = history.getString(framingKey, null) ?: season?.let { history.getString("framing:$it", null) }
    var framing by mutableStateOf(VideoFrame.entries.firstOrNull { it.key == savedFrame } ?: VideoFrame.ORIGINAL)
        private set
    val smartFrame get() = framing == VideoFrame.SMART
    val cropped get() = framing == VideoFrame.FILL
    var zoom by mutableFloatStateOf(1f)
        private set
    private var chapterSource by mutableStateOf(emptyList<PlaybackChapter>())
    val chapters by derivedStateOf { orderedChapters(chapterSource, duration) }
    val online get() = stream != null
    val origin get() = stream?.origin
    val interrupted get() = online && (stream?.interrupted == true || failed)
    var buffering by mutableStateOf(false)
        private set
    private var stalls = 0
    private var rebufferMs = 0L
    private var rebufferStartedAt = 0L
    private var openedAt = 0L
    private var firstFrameMs: Long? = null
    private var seekStartedAt = 0L
    private var seekRate = 0.0
    var seekMs: Long? = null
        private set
    var automaticRetryUsed = false
    val canRecover get() = stream?.recoverable == true && !paused && !transcoding && !automaticRetryUsed
    var awaitingPicture = false

    /** 计时从打开原片开始，不包含选源时间；手动重试不覆盖本次起播数据。 */
    suspend fun transitionFrame() = surface.snapshot()

    fun measureStartup(start: Long) {
        openedAt = start
        firstFrameMs = null
    }

    /** 只统计内核已就绪且表面可读的首次回调，超时撤罩不记为出帧。 */
    fun pictureReady() {
        if (awaitingPicture) {
            awaitingPicture = false
            notePlayback()
        }
        if (openedAt > 0L && firstFrameMs == null) {
            firstFrameMs = SystemClock.elapsedRealtime() - openedAt
        }
    }

    private var seekTarget = when {
        handoff == null -> watching.resume(history.getInt(uri.toString(), resumeAt.coerceAtLeast(0)),
            history.getLong("played:$uri", 0L), System.currentTimeMillis())
        checkNotNull(handoff).preserve -> checkNotNull(handoff).seconds.coerceAtLeast(0)
        else -> 0
    }
    private var pendingSeek by mutableStateOf<Int?>(null)
    val displaySeconds get() = pendingSeek ?: seconds
    private val seekTimeout = Runnable { recoverSeek() }
    var speed by mutableDoubleStateOf(handoff?.speed ?: series?.let { history.getFloat("speed:$it", history.getFloat("speed:$season", 1f)).toDouble() } ?: 1.0)
        private set
    var volume = 100
        private set
    var ready by mutableStateOf(false)
        private set
    var onPausePlayback: (() -> Unit)? = null
    var paused by mutableStateOf(handoff?.paused == true)
        private set
    var failed by mutableStateOf(false)
        private set
    var completed by mutableStateOf(false)
        private set
    var verifiedEnd = false
        private set
    var seconds by mutableIntStateOf(if (handoff?.preserve == true) { seekTarget } else { 0 })
        private set
    var duration by mutableIntStateOf(if (handoff?.preserve == true) {
        handoff?.duration?.coerceAtLeast(0) ?: 0
    } else {
        0
    })
        private set
    private var sourceAspect by mutableFloatStateOf(history.getFloat("aspect:$uri", 0f))
    val aspect get() = framing.ratio?.toFloat() ?: sourceAspect
    private val tracks = PlayerTracks(this, app, engine, history, captions, series)
    val secondaryId get() = tracks.secondaryId
    val secondarySize get() = tracks.secondarySize
    val secondaryPosition get() = tracks.secondaryPosition
    val subtitles get() = tracks.subtitles
    val onlineTrack get() = tracks.onlineTrack
    fun removeCaption(id: Int) = tracks.removeCaption(id)
    val primarySubtitles get() = tracks.primarySubtitles
    val activeCaption get() = tracks.activeCaption
    val serverCaptions get() = tracks.serverCaptions
    val anchor get() = tracks.anchor
    val preferredLanguage get() = tracks.preferredLanguage
    val canMatchCaption get() = tracks.canMatchCaption
    val subtitlesEnabled get() = tracks.subtitlesEnabled
    val subtitleSize get() = tracks.subtitleSize
    val subtitleRaise get() = tracks.subtitleRaise
    val subtitleOffset get() = tracks.subtitleOffset
    val audioDelay get() = tracks.audioDelay
    val audio get() = tracks.audio
    val captionPreset get() = tracks.captionPreset
    val gestures get() = app.preferences.gestures
    var captionLookupStarted = false
    suspend fun selectServerCaption(track: ServerCaption) = tracks.selectServerCaption(track)
    fun align(time: Double) = tracks.align(time)
    fun resetTiming() = tracks.resetTiming()
    fun adjustAudio(tenths: Int) = tracks.adjustAudio(tenths)
    fun applyCaption(candidate: File, file: File, label: String, automatic: Boolean) =
        tracks.applyCaption(candidate, file, label, automatic)
    fun adjustSubtitles(size: Int = subtitleSize, raise: Int = subtitleRaise, offset: Int = subtitleOffset) =
        tracks.adjustSubtitles(size, raise, offset)
    fun adjustCaptionPreset(preset: CaptionPreset) = tracks.adjustCaptionPreset(preset)
    fun selectTrack(isAudio: Boolean, id: Int?) = tracks.selectTrack(isAudio, id)
    fun toggleSubtitles() = tracks.toggleSubtitles()
    fun selectSecondary(id: Int?, persist: Boolean = true) = tracks.selectSecondary(id, persist)
    fun adjustSecondary(size: Int = secondarySize, position: Int = secondaryPosition) =
        tracks.adjustSecondary(size, position)

    init {
        configurePlayback(engine, output, policy, seekTarget)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = surface.surfaceCreated(holder)
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
        surface.surfaceChanged(holder, format, width, height)
    override fun surfaceRedrawNeeded(holder: SurfaceHolder) = surface.surfaceRedrawNeeded(holder)
    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) =
        surface.surfaceRedrawNeededAsync(holder, drawingFinished)
    override fun surfaceDestroyed(holder: SurfaceHolder) = surface.surfaceDestroyed(holder)

    private fun loadFile() {
        val address = streamUrl ?: stream?.playbackAddress ?: "fd://${checkNotNull(descriptor).fd}"
        engine.command(arrayOf("loadfile", address, "replace"))
    }

    /** 原片读取中断后仅替换输入，复用画面和播放器；定位到最后确认过的秒数。 */
    fun resumeStream(input: OnlineFile, file: ParcelFileDescriptor? = null): Boolean {
        val previous = stream ?: return false
        if (closed || closing || !failed || !surface.attached || transcoding) {
            return false
        }
        if (!input.matches(previous)) {
            throw DownloadError(R.string.wrong_version)
        }
        check(file != null || input.playbackAddress != null)
        val old = descriptor
        descriptor = file
        stream = input
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            previous.close()
            old?.close()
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

    /** 字幕基准字号取决于观看方向，与固定的渲染缓冲区方向无关。 */
    fun subtitleViewport(portrait: Boolean) {
        if (!closed && !closing) {
            engine.setPropertyString("sub-font-size", if (portrait) { "82" } else { "60" })
        }
    }

    fun mediaInfo(context: Context) = mediaRows(context, engine, firstFrameMs, openedAt, stalls, totalRebufferMs(), budget)

    /** 仅在浮层可见时读取统计，不枚举音轨与字幕。 */
    fun stats(): PlayerSample? {
        if (!loaded || closed || closing) {
            return null
        }
        val decoder = engine.getPropertyString("hwdec-current")
        return PlayerSample(
            decoder = when (decoder) {
                null -> "—"
                "no" -> "CPU"
                else -> decoder
            },
            fps = engine.getPropertyDouble("estimated-vf-fps") ?: engine.getPropertyDouble("container-fps"),
            decoderDrops = engine.getPropertyInt("decoder-frame-drop-count") ?: 0,
            outputDrops = engine.getPropertyInt("frame-drop-count") ?: 0,
            bitrate = engine.getPropertyDouble("video-bitrate")?.div(1_000_000),
            ahead = if (online) { engine.getPropertyDouble("demuxer-cache-duration")?.div(speed) } else { null },
            bytes = streamBytesRead,
            firstFrameMs = firstFrameMs,
            stalls = stalls,
            rebufferMs = totalRebufferMs(),
            syncMs = if (paused || buffering || pendingSeek != null || audioDelay != 0) { null } else {
                engine.getPropertyDouble("avsync")?.takeIf { it.isFinite() }?.let { (it * 1000).toInt() }
            },
        )
    }

    private fun totalRebufferMs(now: Long = SystemClock.elapsedRealtime()): Long =
        rebufferMs + if (rebufferStartedAt > 0L) { (now - rebufferStartedAt).coerceAtLeast(0L) } else { 0L }

    /** 按倍速和缓冲压力更新预算，未变化时不打扰解复用器。 */
    private fun updateReadAhead(stall: Boolean = false) {
        val input = stream ?: return
        val now = SystemClock.elapsedRealtime()
        nextBudgetCheck = now + 5_000L
        val bytes = if (transcoding) {
            origin?.version?.bytes ?: 0L
        } else {
            input.onGetSize()
        }
        val liveRate = if (loaded && !transcoding && !paused && !buffering) {
            engine.getPropertyDouble("video-bitrate")
        } else { null }
        val next = pressure.budget(now, bytes, duration, speed, policy.lowRam, policy.memoryLimit(), stall,
            if (transcoding) { null } else { input.throughput(now) }, liveRate)
        if (next == budget) {
            return
        }
        engine.setPropertyString("demuxer-max-bytes", "${next.mib}MiB")
        engine.setPropertyString("cache-secs", next.seconds.toString())
        engine.setPropertyString("cache-pause-wait", next.waitSeconds.toString())
        budget = next
    }

    fun setRate(rate: Double, temporary: Boolean = false) {
        val maximum = if (temporary) { 3.0 } else { 2.0 }
        if (closed || closing || rate !in 0.5..maximum || speed == rate) {
            return
        }
        engine.setPropertyDouble("speed", rate)
        speed = rate
        updateReadAhead()
        if (!temporary && series != null) {
            history.edit { putFloat("speed:$series", rate.toFloat()) }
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

    fun frame(choice: VideoFrame = VideoFrame.ORIGINAL, temporary: Boolean = false) {
        if (closed || !loaded) {
            return
        }
        val changed = framing != choice
        if (changed) {
            engine.setPropertyString("video-aspect-override", choice.ratio?.toString() ?: "no")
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

    /** 跳转完成后再读实际解码位置；暂停时没有定时轮询，也要同步新断点。 */
    override fun event(eventId: Int) {
        if (eventId != MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED &&
            eventId != MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART &&
            eventId != MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG
        ) {
            return
        }
        main.post {
            if (closed) {
                return@post
            }
            if (eventId == MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG) {
                if (loaded) {
                    output.refreshOutputStatus()
                }
                return@post
            }
            if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) {
                loaded = true
                output.restoreDolby()
                handoff?.let { previous ->
                    handoff = null
                    val length = engine.getPropertyInt("duration") ?: 0
                    val target = previous.resume(length)
                    if (target > 0 && (!previous.preserve || target != seekTarget)) {
                        duration = length
                        seek(target)
                    }
                }
                if (seekTarget > 0 && pendingSeek == null) {
                    main.postDelayed(seekTimeout, 2500)
                }
                tracks.load()
                val markers = origin?.version?.chapters ?: history.chapters(uri.toString())
                chapterSource = engine.readChapters(markers, duration)
                output.refreshOutputStatus()
                return@post
            }
            if (!loaded || (pendingSeek != null && !confirmPendingPosition())) {
                return@post
            }
            main.removeCallbacks(seekTimeout)
            if (!ready && !awaitingPicture) {
                notePlayback()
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
                if (rebufferStartedAt > 0L) {
                    rebufferMs += (SystemClock.elapsedRealtime() - rebufferStartedAt).coerceAtLeast(0L)
                    rebufferStartedAt = 0L
                }
                buffering = false
                main.removeCallbacks(seekTimeout)
                val eof = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF
                val verified = !interrupted && error >= 0 && pendingSeek == null && loaded && confirmed &&
                    duration > 0 && seconds >= (duration - 2).coerceAtLeast(1)
                val premature = eof && (error < 0 || (!verified && (online || duration > 0)))
                val failure = interrupted || premature || reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR
                if (failure) {
                    savePosition()
                }
                loaded = false
                confirmed = false
                pendingSeek = null
                if (failure) {
                    ready = false
                    failed = true
                    completed = false
                    verifiedEnd = false
                    deferredRelease?.run()
                    return@post
                }
                if (eof) {
                    verifiedEnd = verified
                    completed = true
                    seconds = duration
                    if (verified) {
                        record(0, finished = true)
                    }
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
        if (property == "seeking" && !value) {
            main.post {
                if (pendingSeek != null && confirmPendingPosition()) {
                    deferredRelease?.run()
                }
            }
            return
        }
        if (property == "paused-for-cache") {
            main.post {
                if (!closed && !failed && !completed) {
                    if (value && !buffering && ready && !paused && pendingSeek == null) {
                        stalls++
                        if (rebufferStartedAt == 0L) {
                            rebufferStartedAt = SystemClock.elapsedRealtime()
                        }
                        updateReadAhead(stall = true)
                    }
                    if (!value && rebufferStartedAt > 0L) {
                        rebufferMs += (SystemClock.elapsedRealtime() - rebufferStartedAt).coerceAtLeast(0L)
                        rebufferStartedAt = 0L
                    }
                    buffering = value
                }
            }
        }
    }

    /** 正常整秒直接采用；跳转前排队的回调可能迟到，时钟突变时重新核对内核。 */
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
                    if (loaded && number != tracks.trackCount) {
                        tracks.refreshTracks()
                    }
                }
                "dwidth", "dheight" -> updateAspect()
                "duration" -> {
                    if (number > 0) {
                        duration = number
                        updateReadAhead()
                        if (ready && !awaitingPicture) {
                            history.edit { putInt("duration:$uri", duration) }
                        }
                    }
                }
                "time-pos" -> {
                    if (loaded && confirmed) {
                        if (online && SystemClock.elapsedRealtime() >= nextBudgetCheck) {
                            updateReadAhead()
                        }
                        if (number < seconds || number - seconds > 1) {
                            updateClock()
                        } else {
                            acceptPosition(number)
                        }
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
        val elapsed = (SystemClock.elapsedRealtime() - seekStartedAt).coerceIn(0L, 2500L)
        val advance = (elapsed * seekRate / 1000.0).toInt()
        if (actual < 0 || actual < target - 1 || actual - target > advance + 1 || (interrupted && actual <= target) ||
            (online && unconfirmedEnd(actual, seconds, duration, interrupted, playing = false))) {
            return false
        }
        main.removeCallbacks(seekTimeout)
        confirmed = true
        if (seekStartedAt != 0L) {
            seekMs = SystemClock.elapsedRealtime() - seekStartedAt
            seekStartedAt = 0L
        }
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
        if (position < 0 || (online && unconfirmedEnd(position, seconds, duration, interrupted, ready && pendingSeek == null))) {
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
    private fun notePlayback() {
        origin?.let { app.library.noteVersion(it.owner, it.entry.key, it.version.id) }
        history.edit {
            putLong("played:$uri", System.currentTimeMillis())
            if (duration > 0) {
                putInt("duration:$uri", duration)
            }
        }
    }

    private fun record(position: Int, finished: Boolean) {
        if (!awaitingPicture) {
            app.library.recordProgress(uri, position, duration, finished, origin, online)
        }
    }

    /** 退到后台时暂停并保存断点，回到前台由用户手动继续。 */
    fun pause() {
        if (closed) {
            return
        }
        engine.setPropertyBoolean("pause", true)
        if (!paused && ready) {
            pausedAt = SystemClock.elapsedRealtime()
        }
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
        val since = pausedAt
        pausedAt = null
        if (!completed && pendingSeek == null && since != null && ready) {
            val position = watching.resume(seconds, since, SystemClock.elapsedRealtime())
            if (position < seconds) {
                seek(position)
            }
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
            pausedAt = null
            if (online) {
                savePosition()
            }
            main.removeCallbacks(seekTimeout)
            seekTarget = target.coerceIn(0, duration)
            pendingSeek = seekTarget
            seekStartedAt = SystemClock.elapsedRealtime()
            seekRate = if (online || paused) { 0.0 } else { speed }
            seekMs = null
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
        if (!online && confirmPendingPosition()) {
            deferredRelease?.run()
            return
        }
        if (online || output.softwareOnly || engine.getPropertyBoolean("seeking") != true || engine.getPropertyString("hwdec-current") == "no") {
            pendingSeek = null
            return
        }
        output.softwareOnly = true
        engine.setPropertyString("hwdec", "no")
        engine.command(arrayOf("seek", seekTarget.toString(), "absolute+exact"))
        main.postDelayed(seekTimeout, 2500)
    }

    /** 先停观察和解码再关文件，迟到的事件不再访问原生对象。 */
    fun finishSwitch() {
        confirmed = false
        close()
    }

    override fun close() {
        if (!closed) {
            releaseNow {}
        }
    }

    fun release(detached: () -> Unit) {
        if (closing) {
            return
        }
        closing = true
        if (!online && pendingSeek != null && !paused) {
            engine.setPropertyBoolean("mute", true)
        }
        if (pendingSeek != null && !confirmPendingPosition()) {
            val finish = Runnable {
                confirmPendingPosition()
                releaseNow(detached)
            }
            deferredRelease = finish
            main.postDelayed(finish, if (online) { 750L } else { 2000L })
            return
        }
        releaseNow(detached)
    }

    /** 销毁页面时不等待跳转；移除所有待执行回调后再异步解绑输出。 */
    private fun releaseNow(detached: () -> Unit) {
        surface.finishRedraw()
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
                surface.detach()
                try {
                    engine.destroy()
                } finally {
                    main.post(detached)
                }
            } finally {
                descriptor?.close()
            }
        }
    }
}
