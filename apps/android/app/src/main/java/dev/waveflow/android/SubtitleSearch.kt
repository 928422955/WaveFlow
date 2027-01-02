package dev.waveflow.android

import android.widget.Toast
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

internal data class SubtitleMatch(val name: String, val url: HttpUrl, val format: String, val language: String, val seconds: Int = 0)

/** 与桌面端一样只接受内容编号、格式和下载域名全部匹配的结果，拒绝任意外链。 */
internal fun subtitleMatch(item: JSONObject): SubtitleMatch? {
    val id = item.optString("cid")
    val format = item.optString("ext").lowercase()
    val name = item.optString("name").trim()
    if (!id.matches(Regex("[0-9a-fA-F]{40}")) || format !in setOf("srt", "ass", "ssa", "vtt") ||
        name.length !in 1..1024 || name.any { it.isISOControl() } || !name.endsWith(".$format", ignoreCase = true)
    ) {
        return null
    }
    val url = "https://subtitle.v.geilijiasu.com/${id.take(2)}/${id.substring(2, 4)}/$id.$format"
    if (item.optString("url") != url) {
        return null
    }
    val languages = item.optJSONArray("languages")
    val language = (0 until minOf(languages?.length() ?: 0, 8)).mapNotNull { index ->
        (languages?.opt(index) as? String)?.trim()?.takeIf { tag ->
            tag.length in 1..40 && tag !in setOf("未知语言", "未知語言", "unknown", "und") && tag.none(Char::isISOControl)
        }
    }.distinct().joinToString(" · ")
    val seconds = (item.optLong("duration") / 1000).takeIf { it in 1..86400 }?.toInt() ?: 0
    return SubtitleMatch(name, url.toHttpUrl(), format, language, seconds)
}

/** 搜索结果和字幕文件共用响应上限，不向公共服务发送媒体库授权头。 */
private suspend fun WifiSession.readSubtitle(url: HttpUrl): ByteArray {
    val limit = 4L * 1024 * 1024
    return read(Request.Builder().url(url).build()) { response ->
        val body = response.body ?: throw IOException()
        if (response.code != 200 || body.contentLength() > limit || body.source().request(limit + 1)) {
            throw IOException()
        }
        body.bytes()
    }
}

/** 预览也会获取完整文件，必须和直接应用字幕一样全程检查 Wi-Fi 计费状态。 */
internal suspend fun subtitleBytes(app: WaveFlowApp, url: HttpUrl): ByteArray {
    val transfer = WifiTransfer(app)
    return transfer.withDownload(transfer.downloadNetwork()) { it.readSubtitle(url) }
}

internal fun brokenSubtitlePrefix(head: ByteArray): Boolean {
    if (head.size < 18) { return false }
    if (head.copyOfRange(0, 6).contentEquals("\uFFFD\uFFFD".toByteArray())) {
        return (6..7).any { start -> (start..17 step 2).all { head[it] == 0.toByte() } }
    }
    val start = head.decodeToString().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return start.startsWith("<!DOCTYPE html", true) || start.startsWith("<html", true) ||
        start.startsWith("<?xml", true)
}

private val SubtitleMatch.family get() = if (format == "ssa") { "ass" } else { format }

private suspend fun WifiSession.brokenHeader(url: HttpUrl): Boolean? {
    val request = Request.Builder().url(url).header("Range", "bytes=0-17")
        .header("Accept-Encoding", "identity").build()
    return read(request) { response ->
        if (response.code != 200 && response.code != 206) { return@read null }
        val source = response.body?.source() ?: return@read null
        if (!source.request(18)) { return@read null }
        brokenSubtitlePrefix(source.readByteArray(18))
    }
}

/** 每个连接顺序读取少量文件头；切网、超时或服务异常只保留未确认项。 */
internal suspend fun brokenSubtitles(
    app: WaveFlowApp, rows: List<SubtitleMatch>, firstAvailable: (suspend (SubtitleMatch) -> Unit)? = null,
): Set<HttpUrl> = withContext(Dispatchers.IO) {
    val delivered = AtomicBoolean(false)
    val transfer = WifiTransfer(app)
    val broken = ConcurrentHashMap.newKeySet<HttpUrl>()
    val workers = minOf(3, rows.size)
    withTimeoutOrNull(6500L) {
        for (worker in 0 until workers) {
            launch {
                try {
                    transfer.withDownload(transfer.downloadNetwork()) { client ->
                        for (index in worker until rows.size step workers) {
                            val candidate = rows[index]
                            val damaged = client.brokenHeader(candidate.url)
                            if (damaged == true) {
                                broken.add(candidate.url)
                            } else if (damaged == false && firstAvailable != null && delivered.compareAndSet(false, true)) {
                                firstAvailable(candidate)
                            }
                        }
                    }
                } catch (_: IOException) {
                    return@launch
                } catch (_: SecurityException) {
                    return@launch
                }
            }
        }
    }
    broken
}

/** 只提交手动关键词或已授权的片名，不传媒体地址、文件内容和观看记录。 */
private suspend fun searchSubtitles(app: WaveFlowApp, query: String, automatic: Boolean = false): List<SubtitleMatch> = withContext(Dispatchers.IO) {
    val url = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle".toHttpUrl().newBuilder()
        .addQueryParameter("name", query.trim()).build()
    val bytes = if (automatic) {
        subtitleBytes(app, url)
    } else {
        val transfer = WifiTransfer(app)
        transfer.withClient(transfer.currentNetwork()) { it.readSubtitle(url) }
    }
    val json = try {
        JSONObject(String(bytes, Charsets.UTF_8))
    } catch (_: JSONException) {
        throw IOException()
    }
    if (json.optInt("code", -1) != 0) {
        throw IOException()
    }
    val data = json.optJSONArray("data") ?: return@withContext emptyList()
    (0 until minOf(data.length(), 300)).mapNotNull { data.optJSONObject(it)?.let(::subtitleMatch) }
        .distinctBy { it.url }
}

/** 字幕文本统一为 UTF-8，兼容带字节序标记的 UTF-16 和常见中文旧编码。 */
internal fun normalized(bytes: ByteArray): ByteArray {
    val prefix = bytes.take(2).map { it.toInt() and 255 }
    val text = try {
        if (prefix == listOf(255, 254) || prefix == listOf(254, 255)) {
            String(bytes, Charsets.UTF_16)
        } else {
            bytes.decodeToString(throwOnInvalidSequence = true)
        }
    } catch (_: CharacterCodingException) {
        String(bytes, Charset.forName("GB18030"))
    }
    return text.removePrefix("\uFEFF").toByteArray()
}

private val episodeTag = Regex("""(?i)S(\d{1,3})[ ._-]*E(\d{1,4})(?!\d)|第\s*(\d{1,3})\s*季\s*第?\s*(\d{1,4})\s*集|(?<![a-z0-9])EP?(\d{1,4})(?!\d)|第\s*(\d{1,4})\s*集""")
private val seasonTag = Regex("""(?i)(?:Season\s*|第\s*)(\d{1,3})\s*(?:季|$)""")
private val releaseTag = Regex("""(?i)[ ._\-\[(]+(?:2160p|1080[pi]|720p|4k|uhd|blu[ .-]?ray|web[ .-]?dl|hdtv|x26[45]|hevc|remux)\b.*""")

/** 兼容常用季集标记，缺少标记时不凭数字猜测。 */
private fun MatchResult.episodeCode(): String {
    val single = groupValues[5].ifEmpty { groupValues[6] }
    if (single.isNotEmpty()) {
        return String.format(Locale.ROOT, "E%02d", single.toInt())
    }
    val season = groupValues[1].ifEmpty { groupValues[3] }.toInt()
    val number = groupValues[2].ifEmpty { groupValues[4] }.toInt()
    return String.format(Locale.ROOT, "S%02dE%02d", season, number)
}

/** 只预填可编辑的片名，剔除路径、扩展名和压制参数；分集优先使用结构化信息。 */
internal fun subtitleTerm(title: String, episode: Episode?): String {
    val file = title.substringAfterLast('/').substringAfterLast('\\').substringBefore('?')
        .replace(Regex("""(?i)\.(mkv|mp4|avi|mov|webm|ts|m2ts|m4v|wmv|flv|strm)$"""), "")
    val tag = episodeTag.find(file)
    val group = episode?.label.orEmpty()
    val season = seasonTag.find(group)?.groupValues?.get(1)?.toIntOrNull()
    val index = Regex("""(?:^| · )#(\d{1,4})(?: · |$)""").find(file)?.groupValues?.get(1)
    val code = when {
        tag != null -> tag.episodeCode()
        episode != null && season != null -> String.format(Locale.ROOT, "S%02dE%02d", season, episode.number)
        episode != null -> String.format(Locale.ROOT, "E%02d", episode.number)
        index != null -> "E$index"
        else -> ""
    }
    val raw = when {
        episode != null && group.isNotBlank() -> group.substringBefore(" · ").replace(seasonTag, "")
        tag != null -> file.take(tag.range.first)
        else -> file.substringBefore(" · #")
    }
    val name = raw.replace(releaseTag, "").replace(Regex("""[._\s]+"""), " ").trim(' ', '·', '-', '[')
    if (name.isBlank() || name.matches(Regex("""#\s*\d+"""))) {
        return ""
    }
    return listOf(name.take(148), code).joinToString(" ").trim()
}

private val simplified = Regex("""简体|簡體|简中|簡中|(?i)\b(?:chs|zh-hans|zh-cn|sc|simplified)\b""")
private val traditional = Regex("""繁体|繁體|繁中|(?i)\b(?:cht|zh-hant|zh-tw|tc|traditional)\b""")
private val chinese = Regex("""中文|汉语|漢語|(?i)\b(?:zh|chi|zho|chinese)\b""")
private val english = Regex("""英[文语語]|(?i)\b(?:en|eng|english)\b""")

/** 优先使用接口标记，只在未标明时从文件名识别语种，不把中文片名当成中文字幕。 */
internal fun SubtitleMatch.languageLabel(): Int? {
    return captionLabel(language.ifBlank { name })
}

/** 本地轨道名和在线服务使用相同的语种判定。 */
private fun captionLabel(text: String): Int? {
    val tags = text.replace('_', ' ')
    val simple = simplified.containsMatchIn(tags)
    val complex = traditional.containsMatchIn(tags)
    val hasChinese = simple || complex || chinese.containsMatchIn(tags)
    val hasEnglish = english.containsMatchIn(tags)
    return when {
        tags.contains("中英") || tags.contains("英中") || (hasChinese && hasEnglish) -> R.string.caption_bilingual
        simple -> R.string.caption_simple
        complex -> R.string.caption_traditional
        hasChinese -> R.string.caption_chinese
        hasEnglish -> R.string.caption_english
        else -> null
    }
}

/** 优先精确语种，简繁未知的中文轨和双语轨仅作备选。 */
internal fun List<PlaybackTrack>.preferredCaption(preferred: Int): PlaybackTrack? {
    var fallback: PlaybackTrack? = null
    for (track in this) {
        when (captionLabel(track.name)) {
            preferred -> return track
            R.string.caption_chinese -> if (preferred != R.string.caption_english && fallback == null) {
                fallback = track
            }
            R.string.caption_bilingual -> if (fallback == null) {
                fallback = track
            }
        }
    }
    return fallback
}

/** 自动应用必须片名、季集、语种和时长同时可信；无季号的分集仅供手选。 */
internal fun automaticCaption(rows: List<SubtitleMatch>, term: String, seconds: Int, preferred: Int,
    series: TrackPreference? = null, version: String = ""): SubtitleMatch? {
    val episode = episodeTag.find(term)?.episodeCode()
    val title = episodeTag.replace(term, "").filter(Char::isLetterOrDigit)
    if (seconds <= 0 || title.length < 2 || episode?.startsWith("E") == true) {
        return null
    }
    return rows.filter { row ->
        if (row.seconds <= 0 || abs(row.seconds - seconds) > 2 || row.languageLabel() != preferred) {
            return@filter false
        }
        val stem = row.name.substringBeforeLast('.')
        val tags = episodeTag.findAll(stem).toList()
        if (tags.map { it.episodeCode() } != listOfNotNull(episode)) {
            return@filter false
        }
        val base = tags.firstOrNull()?.let { stem.take(it.range.first) } ?: stem.replace(releaseTag, "")
        base.filter(Char::isLetterOrDigit).equals(title, ignoreCase = true)
    }.filter { versionFit(version, it.name) >= 0 }
        .minWithOrNull(compareBy({ abs(it.seconds - seconds) }, { -versionFit(version, it.name) },
            { -(series?.captionScore(it.name) ?: 0) }))
}

/** 排除明确错集的候选，其余按季集、界面语言、时长接近程度稳定排序。 */
internal fun rankedSubtitles(
    rows: List<SubtitleMatch>, term: String, seconds: Int, locale: Locale,
    languageChoice: CaptionLanguage = CaptionLanguage.SYSTEM,
    series: TrackPreference? = null, version: String = "",
): List<SubtitleMatch> {
    val episode = episodeTag.find(term)?.episodeCode()
    val name = episodeTag.replace(term, "").filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
    val preferred = languageChoice.preferred(locale)
    val year = mediaYear(term)
    return rows.mapNotNull { row ->
        val tags = episodeTag.findAll(row.name).map { it.episodeCode() }.toList()
        if (episode != null && tags.isNotEmpty() && tags.none { tag ->
                tag == episode || (tag.startsWith("E") && episode.endsWith(tag)) ||
                    (episode.startsWith("E") && tag.endsWith(episode))
            }
        ) {
            return@mapNotNull null
        }
        val language = row.languageLabel()
        val priority = when {
            language == preferred -> 0
            language == R.string.caption_bilingual -> 1
            preferred != R.string.caption_english && language != null && language != R.string.caption_english -> 2
            else -> 3
        }
        val distance = if (row.seconds > 0 && seconds > 0) { abs(row.seconds - seconds) } else { Int.MAX_VALUE }
        val titlePenalty = if (name.length >= 3 && !row.name.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT).contains(name)) { 4 } else { 0 }
        val episodePenalty = if (episode != null && tags.isEmpty()) { 8 } else { 0 }
        val otherYear = mediaYear(row.name)
        val yearPenalty = if (year != null && otherYear != null && year != otherYear) { 6 } else { 0 }
        val fit = versionFit(version, row.name)
        Triple(row, priority + titlePenalty + episodePenalty + yearPenalty + if (fit < 0) { 3 } else { 0 }, distance)
    }.sortedWith(compareBy({ it.second }, { it.third }, { -versionFit(version, it.first.name) },
        { -(series?.captionScore(it.first.name) ?: 0) })).map { it.first }
}

/** 缓存仅属于本次播放。回到选轨保留列表和位置，换词、收起面板或退出时取消在途请求。 */
internal class SubtitleSession(
    initial: String,
    private val scope: CoroutineScope,
    private val lookup: suspend (String) -> List<SubtitleMatch>,
    private val fetchSample: suspend (SubtitleMatch) -> ByteArray,
    private val inspect: (suspend (List<SubtitleMatch>, suspend (SubtitleMatch) -> Unit) -> Set<HttpUrl>)? = null,
    private val onInvalid: () -> Unit = {},
    private val apply: suspend SubtitleSession.(SubtitleMatch) -> Unit,
) {
    private val rejected = mutableSetOf<HttpUrl>()
    private var waiting by mutableStateOf(emptyList<SubtitleMatch>())
    val checking get() = waiting.isNotEmpty()
    private var inspection: Job? = null
    var query by mutableStateOf(initial)
        private set
    var browsing by mutableStateOf(false)
        private set
    var editing by mutableStateOf(false)
        private set
    var tuning by mutableStateOf(false)
    var aligning by mutableStateOf(false)
    var preview by mutableStateOf<SubtitleMatch?>(null)
        private set
    private var sample: Pair<SubtitleMatch, ByteArray>? = null

    /** 仅保留当前面板最后一份预览，应用时沿用已经检查过的内容。 */
    suspend fun previewBytes(match: SubtitleMatch): ByteArray {
        sample?.takeIf { it.first == match }?.let { return it.second }
        val bytes = try {
            fetchSample(match)
        } catch (failure: InvalidSubtitle) {
            currentCoroutineContext().ensureActive()
            rejected.add(match.url)
            results = results?.filterNot { it.url == match.url }
            if (visibleResults.isEmpty()) {
                filterBy(null, null)
            } else {
                filterBy(filter?.takeIf { it in languages }, format?.takeIf { it in formats })
            }
            preview = null
            applying = null
            onInvalid()
            throw failure
        }
        currentCoroutineContext().ensureActive()
        sample = match to bytes
        return bytes
    }

    /** 仅允许预览当前查询的一项；切换文件时不继承上次应用失败的提示。 */
    fun openPreview(match: SubtitleMatch) {
        if (!browsing || pending != null || results?.contains(match) != true) { return }
        error = null
        applying = null
        preview = match
    }

    val nested get() = searching || tuning
    val searching get() = browsing || editing
    var results by mutableStateOf<List<SubtitleMatch>?>(null)
        private set
    var pending by mutableStateOf<Job?>(null)
        private set
    var applying by mutableStateOf<SubtitleMatch?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var filter by mutableStateOf<Int?>(null)
        private set
    var format by mutableStateOf<String?>(null)
        private set
    val languages by derivedStateOf {
        results.orEmpty().mapNotNull { it.languageLabel() }.distinct().takeIf { it.size > 1 }.orEmpty()
    }
    val formats by derivedStateOf {
        val available = results.orEmpty().map { it.family }.toSet()
        if (available.size > 1) { listOf("srt", "ass").filter { it in available } } else { emptyList() }
    }
    val visibleResults by derivedStateOf {
        val rows = results.orEmpty()
        if (filter == null && format == null) {
            rows
        } else {
            rows.filter { (format == null || it.family == format) && (filter == null || it.languageLabel() == filter) }
        }
    }
    var scroll by mutableStateOf(LazyListState())
        private set

    /** 语言和格式只过滤已校验的结果，切换任一条件回到列表开头。 */
    fun filterBy(language: Int?, format: String? = this.format) {
        if (language != filter || format != this.format) {
            filter = language
            this.format = format
            scroll = LazyListState()
        }
    }

    /** 编辑草稿不影响上次搜索，返回时可继续选原先的字幕。 */
    fun beginEdit() {
        if (pending == null) {
            editing = true
        }
    }

    /** 仅提交时更换关键词；输入法组词和清空都不会发出请求。 */
    fun submit(text: String) {
        val term = text.trim().take(160)
        if (term.isEmpty() || pending != null) {
            return
        }
        editing = false
        query = term
        search(refresh = true)
    }

    /** 返回优先丢弃草稿，取消加载只回到结果，退出搜索才恢复选轨。 */
    fun back() {
        when {
            aligning -> aligning = false
            applying != null && pending != null -> {
                pending?.cancel()
                pending = null
                applying = null
            }
            preview != null -> {
                preview = null
                applying = null
                error = null
            }
            tuning -> tuning = false
            editing -> editing = false
            else -> leave()
        }
    }

    /** 退回当前影片的轨道，已经返回的结果可再次展开。 */
    fun leave() {
        inspection?.cancel()
        inspection = null
        sample = null
        preview = null
        aligning = false
        tuning = false
        pending?.cancel()
        pending = null
        applying = null
        error = null
        browsing = false
        editing = false
    }

    private var ranked = emptyList<SubtitleMatch>()

    private fun inspectWaiting() {
        val check = inspect ?: return
        if (waiting.isEmpty() || inspection?.isActive == true) { return }
        val batch = waiting
        inspection = scope.launch {
            val broken = check(batch) { candidate ->
                withContext(Dispatchers.Main.immediate) {
                    if (results.isNullOrEmpty() && candidate.url !in rejected) {
                        results = listOf(candidate)
                        waiting = waiting - candidate
                    }
                }
            }
            ensureActive()
            rejected.addAll(broken)
            results = ranked.filterNot { it.url in rejected }
            waiting = emptyList()
        }
    }

    /** 同一关键词再次打开时复用命中列表；明确重试才重新发起请求。 */
    fun search(refresh: Boolean = false) {
        if (pending != null) {
            return
        }
        if (query.isBlank()) {
            beginEdit()
            return
        }
        browsing = true
        if (!refresh && (!results.isNullOrEmpty() || waiting.isNotEmpty())) {
            inspectWaiting()
            return
        }
        inspection?.cancel()
        inspection = null
        waiting = emptyList()
        val term = query.trim()
        ranked = emptyList()
        sample = null
        results = null
        filter = null
        format = null
        scroll = LazyListState()
        run(null) {
            val matches = lookup(term).filterNot { it.url in rejected }
            ensureActive()
            ranked = matches
            waiting = if (inspect == null) {
                emptyList()
            } else {
                matches.filter { it.seconds == 0 || it.family == "ass" }
                    .sortedBy { it.seconds != 0 }.take(24)
            }
            results = matches - waiting.toSet()
            inspectWaiting()
        }
    }

    /** 点击结果直接切换字幕，失败保留列表供重试或改选。 */
    fun select(match: SubtitleMatch) {
        if (pending == null && browsing && results?.contains(match) == true) {
            run(match) {
                apply(this@SubtitleSession, match)
                ensureActive()
                inspection?.cancel()
                inspection = null
                preview = null
                browsing = false
            }
        }
    }

    /** 取消的旧任务不可覆盖新查询状态，立即完成的任务也必须复位。 */
    private fun run(match: SubtitleMatch?, action: suspend CoroutineScope.() -> Unit) {
        error = null
        applying = match
        val failure = if (match == null) { R.string.caption_search_failed } else { R.string.caption_error }
        pending = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (_: InvalidSubtitle) {
                ensureActive()
            } catch (problem: IOException) {
                ensureActive()
                error = (problem as? DownloadError)?.label ?: failure
            } catch (_: SecurityException) {
                ensureActive()
                error = failure
            } finally {
                if (pending == coroutineContext[Job]) {
                    pending = null
                }
            }
        }
        pending?.start()
    }
}

internal class InvalidSubtitle : IOException()

/** 手选和自动匹配共用校验与解码；手动介入后废弃在途的自动结果。 */
private suspend fun loadCaption(app: WaveFlowApp, player: LocalPlayer, match: SubtitleMatch, automatic: Boolean, preview: ByteArray? = null) {
    val bytes = preview ?: withContext(Dispatchers.IO) { normalized(subtitleBytes(app, match.url)) }
    val language = match.languageLabel()?.let(app::getString) ?: match.language.ifBlank { app.getString(R.string.subtitles) }
    val name = match.name.substringAfterLast('/').substringAfterLast('\\').filterNot(Char::isISOControl).trim().take(160)
    val label = if (name.isBlank()) { language } else { "$language · $name" }
    app.library.captions.install(player, bytes, label, automatic)
}

/** 仅在线原片主动授权后补缺；离线副本、手选、已关闭和低置信结果不自动更改。 */
@Composable
internal fun MatchStreamingCaption(player: LocalPlayer, title: String, episode: Episode?, manual: Boolean) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val enabled = !manual && player.online && player.ready && !player.failed && !player.completed &&
        !player.closing && app.preferences.online && !app.offline && player.duration > 0
    LaunchedEffect(player, enabled) {
        if (!enabled || !player.canMatchCaption || player.captionLookupStarted || title.contains("://")) {
            return@LaunchedEffect
        }
        val term = subtitleTerm(title, episode)
        if (term.isBlank() || term.any { it.isISOControl() || it in "@?=&" }) {
            return@LaunchedEffect
        }
        val duration = player.duration
        val preferred = player.preferredLanguage
        player.captionLookupStarted = true
        try {
            val match = withContext(Dispatchers.IO) {
                automaticCaption(searchSubtitles(app, term, automatic = true), term, duration, preferred, player.seriesCaption,
                    player.origin?.version?.title ?: title)
            }
            if (match != null && player.canMatchCaption) {
                loadCaption(app, player, match, automatic = true)
            }
        } catch (_: IOException) {
            return@LaunchedEffect
        } catch (_: SecurityException) {
            return@LaunchedEffect
        }
    }
}

/** 手动选择由内核确认成功后再收起面板。 */
@Composable
internal fun rememberSubtitleSession(player: LocalPlayer, title: String, episode: Episode?, dismiss: () -> Unit): SubtitleSession {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val scope = rememberCoroutineScope()
    return remember(player) {
        SubtitleSession(subtitleTerm(title, episode), scope, lookup = { term ->
            val locale = app.resources.configuration.locales[0]
            val duration = player.duration
            withContext(Dispatchers.IO) {
                rankedSubtitles(searchSubtitles(app, term), term, duration, locale, app.preferences.language, player.seriesCaption,
                    player.origin?.version?.title ?: title)
            }
        }, inspect = { rows, first -> brokenSubtitles(app, rows, first) }, onInvalid = {
            Toast.makeText(app, R.string.caption_invalid, Toast.LENGTH_SHORT).show()
        }, fetchSample = { match ->
            withContext(Dispatchers.IO) {
                val bytes = normalized(subtitleBytes(app, match.url))
                if (captionFormat(bytes) == null) {
                    throw InvalidSubtitle()
                }
                bytes
            }
        }, apply = { match ->
            loadCaption(app, player, match, automatic = false, preview = previewBytes(match))
            Toast.makeText(app, R.string.caption_applied, Toast.LENGTH_SHORT).show()
            dismiss()
        })
    }
}
