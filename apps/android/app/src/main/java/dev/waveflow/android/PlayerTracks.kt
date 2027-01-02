package dev.waveflow.android

import android.content.SharedPreferences
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal data class PlaybackTrack(
    val id: Int,
    val name: String,
    val codec: String,
    val selected: Boolean,
    val language: String = "",
    val attributes: String = "",
    val streamIndex: Int? = null,
    val external: Boolean = false,
    val channels: Int? = null,
) {
    val identity get() = "$id:$codec:$name"
}

internal class PlayerTracks(
    private val player: LocalPlayer,
    private val app: WaveFlowApp,
    private val engine: MPVLib,
    private val history: SharedPreferences,
    private var captions: List<File>,
    private val series: String?,
) {
    private val uri get() = player.uri
    private val season get() = player.season
    private val stream get() = player.input
    private val closed get() = player.closed
    private val closing get() = player.closing
    private val loaded get() = player.loaded
    private val failed get() = player.failed
    private val completed get() = player.completed
    private val ready get() = player.ready
    var captionPreset by mutableStateOf(app.preferences.captionPreset)
        private set
    var secondaryId by mutableStateOf<Int?>(null)
        private set
    var secondarySize by mutableIntStateOf(history.getInt("second-size", 90))
        private set
    var secondaryPosition by mutableIntStateOf(history.getInt("second-position", 76).coerceIn(30, 100))
        private set
    var subtitles by mutableStateOf(emptyList<PlaybackTrack>())
        private set
    var onlineTrack by mutableStateOf<Int?>(null)
        private set
    val primarySubtitles by derivedStateOf {
        val saved = onlineTrack
        if (saved == null) { subtitles } else { subtitles.sortedByDescending { it.id == saved } }
    }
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
        val legacy = downloadId(uri.toString(), selected.identity, "timing")
        val key = external[selected.id]?.let { downloadId(uri.toString(), it.name, "timing") } ?: legacy
        timingKey = key
        anchor = null
        if (key != legacy && (history.contains("$legacy:scale") || history.contains("$legacy:delay"))) {
            history.edit {
                if (!reset && !history.contains("$key:scale") && !history.contains("$key:delay")) {
                    putFloat("$key:scale", history.getFloat("$legacy:scale", 1f))
                    putFloat("$key:delay", history.getFloat("$legacy:delay", 0f))
                }
                remove("$legacy:scale")
                remove("$legacy:delay")
            }
        }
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
    var trackCount = 0
        private set
    val preferredLanguage = app.preferences.language
        .preferred(app.resources.configuration.locales[0])
    val canMatchCaption get() = preferredLanguage != R.string.caption_disabled &&
        !closed && !closing && ready && !failed && !completed &&
        !history.contains("sid:$uri") && subtitles.preferredCaption(preferredLanguage) == null &&
        subtitles.none { it.selected && season != null && it.language == history.getString("sid-language:$season", null) } &&
        series?.let { history.matchTrack(it, "sid", subtitles) } == null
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

    fun load() {
        onlineTrack = null
        external.clear()
        for (caption in captions) {
            if (caption.name.startsWith("9.online.")) {
                val label = history.getString("online-label:$uri", null) ?: "Online"
                val before = engine.getPropertyInt("track-list/count") ?: continue
                engine.command(arrayOf("sub-add", caption.absolutePath, "auto", label, "und"))
                if (engine.getPropertyInt("track-list/count") == before + 1) {
                    onlineTrack = engine.getPropertyInt("track-list/$before/id")
                }
                onlineTrack?.let { external[it] = caption }
            } else {
                attachCaption(caption)
            }
        }
        restoreTracks()
        restoreTiming()
        val second = history.getString("second:$uri", null)
        savedCaption(second)?.let { selectSecondary(it.id, persist = false) }
    }

    /** 仅在装载文件或轨道增减时重建快照，打开菜单不再遍历内核。 */
    fun refreshTracks() {
        if (closed || !loaded) {
            return
        }
        val textTracks = mutableListOf<PlaybackTrack>()
        val soundTracks = mutableListOf<PlaybackTrack>()
        trackCount = engine.getPropertyInt("track-list/count") ?: 0
        val mainSubtitle = engine.getPropertyString("sid")?.toIntOrNull()
        val second = engine.getPropertyString("secondary-sid")?.toIntOrNull()
        val mainAudio = engine.getPropertyString("aid")?.toIntOrNull()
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
            val channels = if (target === soundTracks) { engine.getPropertyInt("$path/demux-channel-count") } else { null }
            target.add(
                PlaybackTrack(
                    id,
                    name,
                    engine.getPropertyString("$path/codec").orEmpty().uppercase(),
                    if (target === textTracks) { id == mainSubtitle } else { mainAudio?.let { it == id } ?: (engine.getPropertyBoolean("$path/selected") == true) },
                    language,
                    if (target === soundTracks) {
                        listOfNotNull(
                            if (channels != null && channels > 0) { app.getString(R.string.audio_channels, channels) } else { null },
                            if (engine.getPropertyBoolean("$path/default") == true) { app.getString(R.string.audio_default) } else { null },
                            if (engine.getPropertyBoolean("$path/commentary") == true || name.contains("commentary", true)) {
                                app.getString(R.string.track_notes)
                            } else { null },
                        ).joinToString(" · ")
                    } else { "" },
                    streamIndex = engine.getPropertyInt("$path/ff-index"),
                    external = engine.getPropertyBoolean("$path/external") == true,
                    channels = channels,
                ),
            )
        }
        secondaryId = second?.takeIf { id -> textTracks.any { it.id == id && !it.selected } }
        subtitles = textTracks
        audio = soundTracks
    }

    fun removeCaption(id: Int): Boolean {
        if (closed || closing || !loaded || onlineTrack != id) { return false }
        val file = external[id]?.takeIf { it.name.startsWith("9.online.") } ?: return false
        val track = subtitles.singleOrNull { it.id == id } ?: return false
        val backup = File(file.parentFile, file.name + ".removing")
        if (!file.renameTo(backup)) { return false }
        engine.command(arrayOf("sub-remove", id.toString()))
        refreshTracks()
        if (subtitles.any { it.id == id }) {
            backup.renameTo(file)
            return false
        }
        backup.delete()
        onlineTrack = null
        external.remove(id)
        captions = captions - file
        if (track.selected) {
            selectTrack(false, null)
            restoreTiming()
        }
        val key = downloadId(uri.toString(), track.identity, "timing")
        val stable = downloadId(uri.toString(), file.name, "timing")
        history.edit {
            remove("$key:scale")
            remove("$key:delay")
            remove("$stable:scale")
            remove("$stable:delay")
            remove("online-label:$uri")
            if (history.getString("sid:$uri", null) == "online") { putString("sid:$uri", "off") }
            if (history.getString("last-sid:$uri", null) == "online") { remove("last-sid:$uri") }
            if (history.getString("second:$uri", null) == file.name) { remove("second:$uri") }
        }
        return true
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
                series?.let { storeTrack(it, "sid", added) }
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
            if (secondaryId != null) { adjustSecondary() }
        }
        if (offset != subtitleOffset) {
            engine.setPropertyDouble("sub-delay", offset.coerceIn(-3000, 3000) / 10.0)
            subtitleOffset = engine.getPropertyDouble("sub-delay")?.let { (it * 10).roundToInt() } ?: subtitleOffset
            timingKey?.let { key -> history.edit { putFloat("$key:delay", subtitleOffset / 10f) } }
        }
    }

    /** 文字预设只覆盖普通文本字幕；切回标准时恢复初始字体、描边和颜色。 */
    fun adjustCaptionPreset(preset: CaptionPreset): Boolean {
        if (closed || closing || !loaded || preset == captionPreset) {
            return preset == captionPreset
        }
        val targets = listOf(
            "sub-color" to preset.color,
            "sub-outline-size" to preset.outline,
            "sub-font" to preset.font,
            "sub-bold" to if (preset.bold) { "yes" } else { "no" },
        )
        val previous = mutableMapOf<String, String>()
        for ((key, value) in targets) {
            val old = engine.getPropertyString(key)
            if (old != null && old.equals(value, ignoreCase = true)) {
                continue
            }
            if (old != null) {
                previous[key] = old
            }
            engine.setPropertyString(key, value)
            val accepted = when (key) {
                "sub-outline-size" -> engine.getPropertyDouble(key) == value.toDoubleOrNull()
                "sub-bold" -> engine.getPropertyBoolean(key) == preset.bold
                else -> engine.getPropertyString(key)?.equals(value, ignoreCase = true) == true
            }
            if (!accepted) {
                for ((name, saved) in previous) {
                    engine.setPropertyString(name, saved)
                }
                return false
            }
        }
        captionPreset = preset
        app.preferences.styleCaptions(preset)
        return true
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
            if (selected != null && series != null) {
                storeTrack(series, property, selected)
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
        val preferredAudio = app.preferences.audioLanguage
        val seasonTrack = series?.let { history.matchTrack(it, "aid", audio) }
            ?: savedAudio?.let { saved -> audio.firstOrNull { it.language.equals(saved, true) } }
        val preferredTrack = preferredAudio.takeIf { it != AudioLanguage.ORIGINAL }?.let { language ->
            audio.firstOrNull { language.matches(it.language) }
        }
        val soundTrack = audio.firstOrNull { it.identity == sound } ?: seasonTrack ?: preferredTrack
        soundTrack?.takeUnless { it.selected }?.let {
            engine.setPropertyString("aid", it.id.toString())
            refreshSelection(true)
        }
        if (text != "off" && savedCaption(text) == null) {
            if (preferredLanguage == R.string.caption_disabled) {
                engine.setPropertyString("sid", "no")
                refreshSelection(false)
                return
            }
            val savedText = season?.let { history.getString("sid-language:$it", null) }
            val track = series?.let { history.matchTrack(it, "sid", subtitles) }
                ?: subtitles.firstOrNull { it.language == savedText } ?: subtitles.preferredCaption(preferredLanguage) ?: return
            if (!track.selected) {
                engine.setPropertyString("sid", track.id.toString())
                refreshSelection(false)
            }
            return
        }
        when (text) {
            "off" -> engine.setPropertyString("sid", "no")
            else -> savedCaption(text)?.takeUnless { it.selected }?.let {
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
        if (secondaryId != null) { adjustSecondary() }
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
        val safe = secondaryPlacement(100 - subtitleRaise, position, size)
        engine.setPropertyDouble("secondary-sub-pos", safe.toDouble())
        secondarySize = engine.getPropertyDouble("secondary-sub-scale")?.let { (it * 100).roundToInt() } ?: secondarySize
        secondaryPosition = engine.getPropertyDouble("secondary-sub-pos")?.roundToInt() ?: secondaryPosition
        history.edit {
            putInt("second-size", secondarySize)
            putInt("second-position", secondaryPosition)
        }
    }
}
