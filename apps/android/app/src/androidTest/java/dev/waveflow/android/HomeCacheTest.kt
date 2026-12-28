package dev.waveflow.android

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry

class HomeCacheTest {
    /** 重开数据库仍能恢复片架顺序和断点，更新或删除一个账号不会影响另一个。 */
    @Test
    fun restoreAndReplaceByAccount() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val entry = LibraryEntry("video:one", "One", false, "2024", "poster", "wide", "Summary",
            listOf("Drama", "History"), null, 45, 123, false, "today", null)
        val movie = HomeItem(entry, null, "Library", "2024-01", 7)
        val another = movie.copy(entry = entry.copy(key = "video:two", name = "Two", rating = 8.2), work = "id")
        val rows = mapOf("Movie" to listOf(another, movie), "Resume" to listOf(movie))
        try {
            HomeCache(context).use { cache ->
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
}
