package dev.waveflow.android

import android.net.Uri

/** 播放记录按账号与剧集归组；旧副本只有季标识时不猜剧名。 */
internal sealed class ResumeCard(
    val key: String, val played: Long, val series: String?, val finished: Boolean, val upcoming: Boolean,
) {
    class Local(val video: Video, time: Long = video.played, next: Boolean = false) : ResumeCard(
        "local:${video.uri}", time, video.episode?.let { it.series ?: it.season }, video.finished, next,
    )

    class Remote(val title: HomeTitle, next: Boolean = false) : ResumeCard(
        "remote:${title.key}", title.playedAt, title.seriesGroup, title.entry.finished, next,
    )
}

internal data class WatchRows(val history: List<ResumeCard>, val resume: List<ResumeCard>) {
    val shows = resume.filter { it.series != null }
    val candidates = resume.mapNotNull { (it as? ResumeCard.Local)?.takeIf { card -> card.upcoming }?.video }

    /** 尚未核验或已损坏的下一集不进入续看，也不以网络版本替代。 */
    fun verified(checks: Map<Uri, CopyCheck>): WatchRows {
        if (candidates.isEmpty()) {
            return this
        }
        return copy(resume = resume.filter { card ->
            card !is ResumeCard.Local || !card.upcoming || checks[card.video.uri]?.let { it.issue == null } == true
        })
    }
}

/** 历史保留每集；续看优先未看完的集，否则只考虑最后一次完播的紧邻集。 */
internal fun watchRows(
    videos: List<Video>, titles: List<HomeTitle>, visible: (String, String) -> Boolean, copy: (HomeTitle) -> Video?,
): WatchRows {
    val local = videos.filter { it.position > 0 || it.finished && it.played > 0 }.map { ResumeCard.Local(it) }
    val remote = titles.filter { copy(it) == null }.map { ResumeCard.Remote(it) }
    val history = (local + remote).sortedByDescending { it.played }
    val downloaded = videos.asSequence().filter { it.downloaded && it.episode != null }
        .groupBy { requireNotNull(it.episode).season to it.episode.number }
    val resume = history.groupBy { it.series ?: it.key }.values.mapNotNull { records ->
        val latest = records.first()
        val current = records.firstOrNull { !it.finished } ?: when (latest) {
            is ResumeCard.Local -> {
                val episode = latest.video.episode ?: return@mapNotNull null
                val next = downloaded[episode.season to episode.number + 1]?.singleOrNull() ?: return@mapNotNull null
                if (next.finished || next.position > 0) {
                    return@mapNotNull null
                }
                ResumeCard.Local(next, latest.played, next = true)
            }
            is ResumeCard.Remote -> {
                val title = latest.title
                val next = title.following ?: return@mapNotNull null
                if (next.finished || next.position > 0 || records.any { it is ResumeCard.Remote && it.title.entry.key == next.key }) {
                    return@mapNotNull null
                }
                val suggestion = HomeTitle(title.feed, title.item.copy(entry = next, progress = 0), title.season)
                val downloaded = copy(suggestion)
                when {
                    downloaded == null -> ResumeCard.Remote(suggestion, next = true)
                    downloaded.finished || downloaded.position > 0 -> return@mapNotNull null
                    else -> ResumeCard.Local(downloaded, latest.played, next = true)
                }
            }
        }
        val allowed = when (current) {
            is ResumeCard.Local -> visible(current.video.uri.toString(), current.video.played.toString())
            is ResumeCard.Remote -> visible(current.title.key, current.title.item.date)
        }
        current.takeIf { allowed }
    }.sortedByDescending { it.played }
    return WatchRows(history.take(12), resume)
}
