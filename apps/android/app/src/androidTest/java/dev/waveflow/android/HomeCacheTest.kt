package dev.waveflow.android

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry

class HomeCacheTest {
    /** 同剧跨季只留一个断点，已完播只接相邻集；本地缺集和其他账号不能互相补位。 */
    @Test
    fun watchRowsBySeries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val library = context.applicationContext as WaveFlowApp
        val file = File(context.cacheDir, "not-opened")
        val series = requireNotNull(seriesGroup("one", "season:series:s1"))
        assertEquals(series, seriesGroup("one", "season:series:s2"))
        assertTrue(series != seriesGroup("other", "season:series:s1"))
        val first = Video(Uri.parse("file:///first"), "First", 1, 200, 60, 0, false, file, true,
            Episode("first-season", 1, 4, "Season", series), MovieInfo(), file, finished = true)
        val second = first.copy(uri = Uri.parse("file:///second"), played = 0, finished = false,
            episode = first.episode?.copy(number = 2))
        val fourth = second.copy(uri = Uri.parse("file:///fourth"), episode = first.episode?.copy(number = 4))
        val show = { _: String, _: String -> true }
        val gap = watchRows(listOf(first, fourth), emptyList(), show) { null }
        assertTrue(gap.resume.isEmpty())
        val next = watchRows(listOf(first, second, fourth), emptyList(), show) { null }
        assertEquals(second, (next.shows.single() as ResumeCard.Local).video)
        assertTrue(next.resume.single().upcoming)
        assertEquals(listOf(second), next.candidates)
        assertTrue(next.verified(emptyMap()).resume.isEmpty())
        assertTrue(next.verified(mapOf(second.uri to CopyCheck(R.string.copy_size_changed))).shows.isEmpty())
        assertEquals(next, next.verified(mapOf(second.uri to CopyCheck())))
        assertEquals(first, (next.history.single() as ResumeCard.Local).video)
        val completed = second.copy(played = 300, finished = true)
        assertTrue(watchRows(listOf(first, completed, fourth), emptyList(), show) { null }.shows.isEmpty())
        val paused = first.copy(played = 100, finished = false, position = 12)
        val later = fourth.copy(played = 400, position = 22, episode = fourth.episode?.copy(season = "second-season"))
        val merged = watchRows(listOf(paused, later), emptyList(), show) { null }
        assertEquals(later, (merged.resume.single() as ResumeCard.Local).video)
        assertEquals(2, merged.history.size)
        HomeCache(context).use { cache ->
            val feed = ServerFeed("one", null, null, Provider.FN, SavedServers(context), library.source.posters, cache)
            val entry = LibraryEntry("video:1", "First", false, "#01", "", "", "", emptyList(), null,
                1, 0, true, "", "version")
            val item = HomeItem(entry, null, "", "2026-01-01T10:00:00Z", 0, emptyList(), null, "", null)
            val origin = HomeTitle(feed, item, series, entry.copy(key = "video:2", detail = "#02", finished = false))
            val seasonOne = entry.copy(key = "season:series:s1", folder = true, finished = false)
            val seasonTwo = seasonOne.copy(key = "season:series:s2", detail = "#02")
            val seasons = listOf(seasonOne, seasonTwo)
            val localOne = paused.copy(episode = paused.episode?.copy(season = downloadId("one", seasonOne.key, "season")))
            val localTwo = later.copy(episode = later.episode?.copy(season = downloadId("one", seasonTwo.key, "season")))
            val unrelated = later.copy(played = 800, episode = later.episode?.copy(season = downloadId("other", seasonOne.key, "season")))
            val remote = origin.copy(season = localOne.episode?.season)
            assertEquals(seasonTwo, preferredSeason(seasons, "one", seasonOne.key, listOf(localOne, unrelated, localTwo), emptyList()))
            assertEquals(seasonOne, preferredSeason(seasons, "one", null, listOf(localTwo), listOf(remote)))
            assertEquals(seasonTwo, preferredSeason(seasons, "one", seasonTwo.key, listOf(localOne.copy(finished = true)), emptyList()))
            val mixed = watchRows(listOf(paused), listOf(origin), show) { null }
            assertEquals(paused, (mixed.shows.single() as ResumeCard.Local).video)
            assertEquals(2, mixed.history.size)
            val online = watchRows(emptyList(), listOf(origin), show) { null }
            assertEquals("video:2", (online.resume.single() as ResumeCard.Remote).title.entry.key)
            assertTrue(watchRows(emptyList(), listOf(origin), { _, _ -> false }) { null }.resume.isEmpty())
        }
    }

    /** 同名但编号不同的影片不合并，同一作品的多个来源仍可切换；续播不吞掉另一集。 */
    @Test
    fun mergeCatalog() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as WaveFlowApp
        val accounts = SavedServers(context)
        HomeCache(context).use { cache ->
            val first = ServerFeed("one", null, null, Provider.FN, accounts, app.source.posters, cache)
            val second = ServerFeed("two", null, null, Provider.JELLYFIN, accounts, app.source.posters, cache)
            val entry = LibraryEntry("video:1", "One", false, "2024", "", "", "", emptyList(), null,
                45, 123, false, "today", null)
            val movie = HomeItem(entry, "Movie:tmdb:1", "Library", "2024", 7, listOf("演员"), "系列", "Original", null)
            val firstTitle = HomeTitle(first, movie)
            val duplicate = HomeTitle(second, movie)
            val remake = HomeTitle(second, movie.copy(entry = entry.copy(key = "video:2"), work = "Movie:tmdb:2"))
            val episode = HomeTitle(second, movie.copy(entry = entry.copy(key = "video:3"), work = "Episode:tmdb:1"))
            val next = HomeTitle(second, episode.item.copy(entry = entry.copy(key = "video:4")))
            val index = buildIndex(listOf(
                mapOf("Movie" to listOf(firstTitle)) to listOf(firstTitle),
                mapOf("Resume" to listOf(episode, next)) to listOf(duplicate, remake),
            ))
            assertEquals(3, index.titles.size)
            assertEquals(listOf(firstTitle, remake), index.posters)
            assertEquals(listOf(duplicate, remake), index.titles.filter(Refinement(source = second.id)::accepts))
            val refreshed = buildIndex(listOf(emptyMap<String, List<HomeTitle>>() to listOf(duplicate, remake)))
            assertEquals(listOf(duplicate, remake), refreshed.posters)
            assertTrue(refreshed.posters === refreshed.titles)
            val undated = remake.copy(item = remake.item.copy(entry = remake.entry.copy(detail = "")))
            val older = duplicate.copy(item = duplicate.item.copy(entry = duplicate.entry.copy(detail = "2020")))
            val shuffled = listOf(undated, older, firstTitle, duplicate)
            assertEquals(listOf(firstTitle, duplicate, older, undated), shuffled.remoteOrder(CatalogSort.RELEASE))
            assertEquals(shuffled, shuffled.remoteOrder(CatalogSort.TITLE))
            assertEquals(2, index.alternatives["Movie:tmdb:1"]?.size)
            assertEquals(2, index.collections["系列"]?.size)
            assertEquals(4, index.searchable.distinctBy(HomeTitle::workKey).size)
        }
    }

    /** 重开数据库仍能恢复片架顺序和断点，更新或删除一个账号不会影响另一个。 */
    @Test
    fun restoreAndReplaceByAccount() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val entry = LibraryEntry("video:one", "One", false, "2024", "poster", "wide", "Summary",
            listOf("Drama", "History"), null, 45, 123, false, "today", null)
        val movie = HomeItem(entry, null, "Library", "2024-01", 7, listOf("演员"), "系列", "Original", null)
        val another = movie.copy(entry = entry.copy(key = "video:two", name = "Two", rating = 8.2), work = "id")
        val rows = mapOf("Movie" to listOf(another, movie), "Resume" to listOf(movie.copy(seasonKey = "season:show:s1")))
        try {
            HomeCache(context).use { cache ->
                assertTrue(cache.writableDatabase.isWriteAheadLoggingEnabled)
                cache.replace(first, rows)
                assertNull(cache.read(second))
                cache.replace(second, rows)
            }
            HomeCache(context).use { cache ->
                assertEquals(rows, cache.read(first)?.sections)
                val shorter = mapOf("Movie" to listOf(movie))
                cache.replace(first, shorter)
                assertEquals(shorter, cache.read(first)?.sections)
                cache.replace(first, emptyMap())
                assertNull(cache.read(first))
                assertEquals(rows, cache.read(second)?.sections)
            }
        } finally {
            HomeCache(context).use { cache ->
                cache.replace(first, emptyMap())
                cache.replace(second, emptyMap())
            }
        }
    }

    /** 字标标签跨数据库重开仍可复用，缺图结果和各账号之间互不串用。 */
    @Test
    fun persistLogoByAccount() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        try {
            HomeCache(context).use { cache ->
                cache.saveLogo(first, "video:one", "tag-one")
                cache.saveLogo(first, "video:two", null)
                assertEquals("tag-one", cache.readLogo(first, "video:one")?.tag)
                assertNull(cache.readLogo(first, "video:two")?.tag)
                assertNull(cache.readLogo(second, "video:one"))
            }
            HomeCache(context).use { cache ->
                assertEquals("tag-one", cache.readLogo(first, "video:one")?.tag)
                cache.removeLogos(first)
                assertNull(cache.readLogo(first, "video:one"))
            }
        } finally {
            HomeCache(context).use { cache ->
                cache.removeLogos(first)
                cache.removeLogos(second)
            }
        }
    }
}
