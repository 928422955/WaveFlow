package dev.waveflow.android

import android.content.SharedPreferences

internal data class Episode(val season: String, val number: Int, val last: Int, val label: String)

/** 只保留本机分组标识和集号，不用剧名或同名目录推断跨账号关联。 */
internal fun SharedPreferences.Editor.putEpisode(key: String, episode: Episode?) {
    if (episode == null) {
        remove("season:$key")
        remove("episode:$key")
        remove("last:$key")
        remove("label:$key")
        return
    }
    putString("season:$key", episode.season)
    putInt("episode:$key", episode.number)
    putInt("last:$key", episode.last)
    putString("label:$key", episode.label)
}

/** 老版本下载和没有明确集号的影片仍作为独立视频。 */
internal fun SharedPreferences.episode(key: String): Episode? {
    val season = getString("season:$key", null) ?: return null
    val number = getInt("episode:$key", -1)
    val last = getInt("last:$key", -1)
    if (number !in 0..last) {
        return null
    }
    return Episode(season, number, last, getString("label:$key", null).orEmpty())
}

/** 仅返回同一来源、账号和季的紧邻集，缺集时不跳到更后的集数。 */
internal fun Episode.next(videos: List<Video>): Video? = videos.firstOrNull {
    it.downloaded && it.episode?.season == season && it.episode.number == number + 1
}
