package dev.waveflow.android

import android.content.SharedPreferences
import java.util.Locale
import uniffi.waveflow_mobile.PlaybackChapter

internal data class ChapterSkip(val start: Int, val end: Int, val credits: Boolean)

/** 保存媒体服务器章节，离线与下载恢复时不再请求元数据。 */
internal fun SharedPreferences.Editor.putChapters(key: String, chapters: List<PlaybackChapter>): SharedPreferences.Editor =
    putStringSet("chapters:$key", chapters.map { "${it.second}:${it.title}" }.toSet())

/** 无效的旧记录不参与片头判断。 */
internal fun SharedPreferences.chapters(key: String): List<PlaybackChapter> =
    getStringSet("chapters:$key", null).orEmpty().mapNotNull { row ->
        val second = row.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
        PlaybackChapter(second, row.substringAfter(':'))
    }

/** 缓存集合不保证顺序；同一秒只保留一个章节，时长尚未回读时不截掉后半段。 */
internal fun orderedChapters(chapters: List<PlaybackChapter>, duration: Int): List<PlaybackChapter> =
    chapters.filter { it.second >= 0 && (duration <= 0 || it.second < duration) }
        .sortedBy { it.second }.distinctBy { it.second }

/** 输入为排序去重后的章节，首章前返回 -1，恰好落在边界时选中新章。 */
internal fun List<PlaybackChapter>.chapterAt(second: Int): Int {
    val index = binarySearchBy(second) { it.second }
    return if (index >= 0) { index } else { -index - 2 }
}

/** 仅允许明确标记的区间；片尾有彩蛋章节时停在该章节，不跨集跳转。 */
internal fun chapterSkips(chapters: List<PlaybackChapter>, duration: Int): List<ChapterSkip> {
    if (duration <= 0) {
        return emptyList()
    }
    val ordered = orderedChapters(chapters, duration)
    return ordered.mapIndexedNotNull { index, chapter ->
        val credits = when (chapter.title.trim().lowercase(Locale.ROOT)) {
            "intro", "introstart", "opening", "op", "片头", "片頭", "开场", "片头曲" -> false
            "credits", "creditsstart", "end credits", "ending", "ed", "片尾", "片尾曲" -> true
            else -> return@mapIndexedNotNull null
        }
        val end = ordered.getOrNull(index + 1)?.second ?: if (credits) { duration } else { return@mapIndexedNotNull null }
        if (end - chapter.second !in 2..900) {
            return@mapIndexedNotNull null
        }
        ChapterSkip(chapter.second, end, credits)
    }
}
