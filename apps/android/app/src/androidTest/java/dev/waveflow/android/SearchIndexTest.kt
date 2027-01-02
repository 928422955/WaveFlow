package dev.waveflow.android

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry

class SearchIndexTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** 以应用实际驱动为准，不凭 Android API 或 SQLite 版本推断扩展可用性。 */
    @Test
    fun engines() = runBlocking {
        val system = SQLiteDatabase.create(null).use { database ->
            val version = database.rawQuery("SELECT sqlite_version()", null).use { rows ->
                check(rows.moveToFirst())
                rows.getString(0)
            }
            val supported = try {
                database.execSQL("CREATE VIRTUAL TABLE trial USING fts5(title)")
                true
            } catch (_: SQLiteException) { false }
            "$version fts5=$supported"
        }
        val file = File.createTempFile("fts", ".db", instrumentation.targetContext.cacheDir)
        try {
            SearchIndex(file.path).use { index ->
                index.sync("account", listOf(SearchDocument("one", "剧集 暗黑 第三季")))
                assertEquals(1, index.hits(listOf("暗黑")).size)
            }
            BundledSQLiteDriver().open(file.path).use { database ->
                database.prepare("SELECT sqlite_version(), sql FROM sqlite_master WHERE name='postings'").use { rows ->
                    assertTrue(rows.step())
                    assertTrue(rows.getText(1).contains("fts5("))
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("engines", "platform=$system bundled=${rows.getText(0)} fts5=true")
                    })
                }
            }
        } finally {
            file.delete()
        }
    }

    /** 单字与连续子串、拼音、首字母、组合检索、运算符字面量共用同一条 MATCH 查询。 */
    @Test
    fun phrases() = runBlocking {
        SearchIndex().use { index ->
            val rows = listOf(
                SearchDocument("one", "暗黑 第三季 Dark S03E03 4K 路易斯", listOf("路易斯")),
                SearchDocument("two", "暗夜黑影 Dark Night"),
                SearchDocument("three", "流浪地球 2019 吴京", listOf("吴京")),
                SearchDocument("four", "重庆森林 A+B"),
            )
            val ranks = index.sync("one", rows)
            for ((query, expected) in listOf(
                "黑" to listOf(0, 1), "暗黑" to listOf(0), "暗黑４Ｋ.S03E03" to listOf(0),
                "dark" to listOf(0, 1), "rk ni" to listOf(1), "liulangdiqiu" to listOf(2),
                "lldq 2019" to listOf(2), "流浪地球 2023" to emptyList(), "吴京" to listOf(2),
                "cqsl" to listOf(3), "A+B" to listOf(3), "\" OR *" to emptyList(),
            )) {
                val actual = index.hits(searchWords(query)).map { ranks.getValue(it) }.sorted()
                assertEquals(query, expected, actual)
            }
        }
    }

    /** 相同条目键不能串账号，片架先恢复时保留完整索引，正式刷新才清除缺项。 */
    @Test
    fun replaceAndReopen() = runBlocking {
        val file = File.createTempFile("fts", ".db", instrumentation.targetContext.cacheDir)
        val rows = listOf(SearchDocument("same", "墨雨"), SearchDocument("other", "暗黑"))
        try {
            val first = SearchIndex(file.path).use { index ->
                val first = index.sync("a", rows)
                index.sync("b", listOf(SearchDocument("same", "暗黑")))
                first
            }
            SearchIndex(file.path).use { index ->
                val partial = index.sync("a", rows.take(1), complete = false)
                assertTrue(index.sync("a", emptyList(), complete = false).isEmpty())
                assertEquals(first.keys.first { first[it] == 0 }, partial.keys.single())
                assertEquals(0, index.hits(listOf("暗黑")).count { it in partial })
                assertEquals(2, index.hits(listOf("暗黑")).size)
                assertEquals(first.mapValues { 1 - it.value }, index.sync("a", rows.reversed()))
                index.sync("a", listOf(SearchDocument("same", "新标题")))
                assertTrue(index.hits(listOf("墨雨")).isEmpty())
                assertEquals(1, index.hits(listOf("暗黑")).size)
                index.remove("b")
                assertTrue(index.hits(listOf("暗黑")).isEmpty())
                assertEquals(1, index.hits(listOf("新标题")).size)
                index.sync("a", listOf(SearchDocument("same", "新标题", listOf("吴京"))))
                assertEquals(1, index.hits(listOf("wj")).size)
                index.sync("a", listOf(SearchDocument("same", "新标题", listOf("刘德华"))))
                assertTrue(index.hits(listOf("wj")).isEmpty())
                assertEquals(1, index.hits(listOf("ldh")).size)
            }
        } finally {
            file.delete()
        }
    }

    /** 本机与不同来源合并时保持片库顺序；断网只返回本机，临时账号不落盘。 */
    @Test
    fun sourceIsolation() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as WaveFlowApp
        val file = File.createTempFile("sources", ".db", app.cacheDir)
        val local = listOf(Video(Uri.parse("file:///local"), "暗黑", 1, 0, 60, 0, false, file, true, null, MovieInfo(), file))
        val server = SavedServer("saved", Provider.FN, "https://example.invalid", "test", 0)
        val accounts = SavedServers(app)
        try {
            HomeCache(app).use { cache ->
                val saved = ServerFeed("saved", server, null, Provider.FN, accounts, app.source.posters, cache)
                val guest = ServerFeed("guest", null, null, Provider.FN, accounts, app.source.posters, cache)
                val entry = LibraryEntry("video:one", "暗黑", false, "2019", "", "", "", emptyList(), null,
                    45, 0, false, "today", null)
                val item = HomeItem(entry, null, "Library", "2024", 0, listOf("吴京"), "系列", "Dark", null)
                val remote = listOf(HomeTitle(guest, item.copy(originalTitle = "GuestOnly")), HomeTitle(saved, item))
                LibrarySearch(file.path).use { search ->
                    search.prepare(local, remote)
                    val all = requireNotNull(search.find(local, remote, listOf("暗黑")))
                    assertEquals(local, all.local)
                    assertEquals(remote, all.online)
                    assertEquals(listOf("吴京"), search.find(local, remote, listOf("wj"))?.people)
                    assertEquals(listOf(remote.last()), search.find(local, remote, listOf("Dark"))?.online)
                    search.prepare(local, remote, setOf("guest"))
                    assertEquals(listOf(remote.last()), search.find(local, remote, listOf("暗黑"))?.online)
                    val resumed = listOf(local.single().copy(position = 12))
                    search.prepare(resumed, remote)
                    assertEquals(12, search.find(resumed, remote, listOf("暗黑"))?.local?.single()?.position)
                    assertEquals(remote, search.find(resumed, remote, listOf("暗黑"))?.online)
                    search.prepare(local, emptyList())
                    assertNull(search.find(local, remote, listOf("暗黑")))
                    val offline = requireNotNull(search.find(local, emptyList(), listOf("暗黑")))
                    assertEquals(local, offline.local)
                    assertTrue(offline.online.isEmpty())
                }
            }
            SearchIndex(file.path).use { index ->
                assertTrue(index.hits(listOf("GuestOnly")).isEmpty())
                assertEquals(2, index.hits(listOf("暗黑")).size)
            }
        } finally {
            file.delete()
        }
    }

    /** 同一批一万条合成片名，对比倒排查询和原逐项匹配；首建与热查询分别计时。 */
    @Test
    fun tenThousand() = runBlocking {
        val file = File.createTempFile("bench", ".db", instrumentation.targetContext.cacheDir)
        val documents = List(10000) { number ->
            val title = if (number % 1000 == 0) { "暗黑 第三季" } else { "星际旅行" }
            SearchDocument("video:$number", "$title Episode $number 2024")
        }
        val words = searchWords("暗黑 2024")
        try {
            SearchIndex(file.path).use { index ->
                val build = measureNanoTime { index.sync("bench", documents) }
                val reuse = measureNanoTime { index.sync("bench", documents) }
                val shelf = documents.take(20)
                val partial = measureNanoTime {
                    assertEquals(20, index.sync("bench", shelf, complete = false).size)
                }
                val indexed = mutableListOf<Long>()
                val scan = mutableListOf<Long>()
                repeat(25) {
                    indexed.add(measureNanoTime { assertEquals(10, index.hits(words).size) })
                    scan.add(measureNanoTime {
                        assertEquals(10, documents.count { row -> words.all { row.text.contains(it, ignoreCase = true) } })
                    })
                }
                indexed.sort()
                scan.sort()
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("searchMetrics", "rows=10000 hits=10 shelf20us=${partial / 1000} buildMs=${build / 1000000} reuseMs=${reuse / 1000000} " +
                        "ftsP50us=${indexed[12] / 1000} ftsP95us=${indexed[23] / 1000} scanP50us=${scan[12] / 1000} bytes=${file.length()}")
                })
            }
        } finally {
            file.delete()
        }
    }
}
