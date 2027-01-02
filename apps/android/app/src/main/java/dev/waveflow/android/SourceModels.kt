package dev.waveflow.android

import android.net.Uri
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MovieDetails
import uniffi.waveflow_mobile.Original

internal class Folder(
    val title: String,
    val entries: List<LibraryEntry>,
    val key: String = "",
    val seasons: List<LibraryEntry> = emptyList(),
    val show: LibraryEntry? = null,
) {
    val episodes = if (key.startsWith("season:") || show != null) { entries.filterNot { it.folder } } else { emptyList() }
    val last = episodes.mapNotNull { it.detail.removePrefix("#").toIntOrNull() }.maxOrNull()
    val posters = episodes.isEmpty() && entries.any { !it.folder || it.key.startsWith("series:") }
    val listState = LazyListState()
    val gridState = LazyGridState()
    var filter by mutableStateOf("")

    /** 片架和播放器展示同一季集号；不把数组下标当作集号。 */
    fun namedEpisode(entry: LibraryEntry): LibraryEntry {
        val season = seasons.firstOrNull { it.key == key }?.detail?.removePrefix("#")
        val number = entry.detail.removePrefix("#")
        val code = if (season?.toIntOrNull() != null && number.toIntOrNull() != null) {
            "S${season}E$number"
        } else {
            entry.detail
        }
        return entry.copy(name = listOfNotNull(show?.name, code.ifBlank { null }, entry.name).joinToString(" · "))
    }

}

internal fun preferredSeason(
    children: List<LibraryEntry>, identity: String, hint: String?, videos: List<Video>, resume: List<HomeTitle>,
): LibraryEntry {
    val seasons = children.associateBy { downloadId(identity, it.key, "season") }
    val ongoing = resume.firstOrNull { it.season in seasons }
    var latest: Video? = null
    var started: Video? = null
    for (video in videos) {
        if (video.played <= 0L || video.episode?.season !in seasons) {
            continue
        }
        if (video.played > (latest?.played ?: 0L)) {
            latest = video
        }
        if (video.position > 0 && !video.finished && video.played > (started?.played ?: 0L)) {
            started = video
        }
    }
    val recent = if (started != null && started.played >= (ongoing?.playedAt ?: 0L)) {
        started.episode?.season
    } else {
        ongoing?.season
    }
    return seasons[recent] ?: children.firstOrNull { it.key == hint }
        ?: seasons[latest?.episode?.season]
        ?: children.asSequence().filter { it.position > 0 && !it.finished }.maxByOrNull { it.updated }
        ?: children.firstOrNull { it.detail != "#00" && !it.finished }
        ?: children.first()
}

/** 输入限同季目录；无集号、缺集或同号多条时不猜测下一集。 */
internal fun List<LibraryEntry>.adjacentTo(entry: LibraryEntry): LibraryEntry? {
    val number = entry.detail.removePrefix("#").toIntOrNull() ?: return null
    return singleOrNull { !it.folder && it.detail.removePrefix("#").toIntOrNull() == number + 1 }
}

internal data class Editions(
    val video: LibraryEntry,
    val versions: List<Original>,
    val remaining: Map<String, Long?>,
    val details: MovieDetails? = null,
)
internal data class CaptionStatus(val uri: Uri, val label: Int)
internal data class Download(
    val id: String,
    val item: String,
    val title: String,
    val version: Original,
    val received: Long = 0,
    val total: Long? = version.bytes,
    val error: Int? = null,
    val episode: Episode? = null,
    val captions: Boolean = true,
    val info: MovieInfo = MovieInfo(),
    val account: String? = null,
    val autoResume: Boolean = true,
    val repair: Boolean = false,
) {
    val percent: Int get() = total?.takeIf { it > 0 }?.let { (received * 100.0 / it).toInt().coerceAtMost(99) } ?: 0
}

/** 不把服务端响应、地址或令牌放入可见的错误信息。 */
internal fun MediaException.label(): Int = when (this) {
    is MediaException.Auth -> R.string.auth_failed
    is MediaException.Missing -> R.string.wrong_version
    is MediaException.Invalid -> R.string.secure_address
    is MediaException.QualityIncompatible, is MediaException.QualityDenied,
    is MediaException.QualityRejected -> R.string.quality_failed
    is MediaException.QualityUnavailable -> R.string.quality_unavailable
    else -> R.string.network_failed
}
