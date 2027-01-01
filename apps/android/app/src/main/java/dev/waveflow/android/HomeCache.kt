package dev.waveflow.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import uniffi.waveflow_mobile.HomeItem
import uniffi.waveflow_mobile.LibraryEntry

internal data class HomeSnapshot(val sections: Map<String, List<HomeItem>>, val timestamp: Long)

internal data class CachedLogo(val updated: Long, val tag: String?)

/** 只持久化已保存账号的片架展示信息；会话、认证头、播放地址不进数据库。 */
internal class HomeCache(context: Context) : SQLiteOpenHelper(context, "home.db", null, 4) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    private val fields = listOf("item", "title", "folder", "detail", "cover", "backdrop", "overview", "genres",
        "rating", "minutes", "position", "finished", "played", "version", "work", "library", "date", "progress",
        "people", "collection", "original", "season")
    private val upsert = "INSERT INTO shelves(account, section, ordinal, updated, ${fields.joinToString()}) " +
        "VALUES(?, ?, ?, ?, ${fields.joinToString { "?" }}) ON CONFLICT(account,section,ordinal) DO UPDATE SET " +
        "updated=excluded.updated, " + fields.joinToString { "$it=excluded.$it" } +
        " WHERE excluded.ordinal=0 OR " + fields.joinToString(" OR ") { "shelves.$it IS NOT excluded.$it" }

    /** 每部作品独立一行，避免整库简介超过单行游标窗口。 */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE shelves (
                account TEXT NOT NULL, section TEXT NOT NULL, ordinal INTEGER NOT NULL, updated INTEGER NOT NULL,
                item TEXT NOT NULL, title TEXT NOT NULL, folder INTEGER NOT NULL, detail TEXT NOT NULL,
                cover TEXT NOT NULL, backdrop TEXT NOT NULL, overview TEXT NOT NULL, genres TEXT NOT NULL,
                rating REAL, minutes INTEGER NOT NULL, position INTEGER NOT NULL, finished INTEGER NOT NULL,
                played TEXT NOT NULL, version TEXT, work TEXT, library TEXT NOT NULL, date TEXT NOT NULL,
                progress INTEGER NOT NULL, people TEXT, collection TEXT, original TEXT, season TEXT,
                PRIMARY KEY (account, section, ordinal)
            )""",
        )
        createLogos(db)
    }

    /** 只重建可再生的首页快照，下载和本机观看记录独立保留。 */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            for (column in listOf("people", "collection", "original")) {
                db.execSQL("ALTER TABLE shelves ADD COLUMN $column TEXT")
            }
        }
        if (oldVersion < 3) {
            createLogos(db)
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE shelves ADD COLUMN season TEXT")
        }
    }

    /** 字标标签只保存不透明版本号，不保存服务器路径和凭据；空标签表示服务器明确没有字标。 */
    private fun createLogos(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS logos (
                account TEXT NOT NULL, item TEXT NOT NULL, updated INTEGER NOT NULL, tag TEXT,
                PRIMARY KEY (account, item)
            )""",
        )
    }

    /** 读取账号上一次完整提交的快照，损坏时交由后台重新获取。 */
    suspend fun read(account: String): HomeSnapshot? = withContext(Dispatchers.IO) {
        try {
            val job = currentCoroutineContext()
            val sections = mutableMapOf<String, MutableList<HomeItem>>()
            var timestamp = 0L
            readableDatabase.rawQuery(
                """SELECT section, updated, item, title, folder, detail, cover, backdrop, overview, genres,
                    rating, minutes, position, finished, played, version, work, library, date, progress, people, collection, original, season
                    FROM shelves WHERE account = ? ORDER BY section, ordinal""",
                arrayOf(account),
            ).use { rows ->
                while (rows.moveToNext()) {
                    job.ensureActive()
                    timestamp = maxOf(timestamp, rows.getLong(1))
                    val people = JSONArray(rows.getString(20) ?: "[]")
                    val genres = JSONArray(rows.getString(9))
                    val entry = LibraryEntry(
                        key = rows.getString(2), name = rows.getString(3), folder = rows.getInt(4) != 0,
                        detail = rows.getString(5), coverTag = rows.getString(6), backdropTag = rows.getString(7),
                        overview = rows.getString(8), genres = List(genres.length()) { genres.getString(it) },
                        rating = if (rows.isNull(10)) { null } else { rows.getDouble(10) },
                        minutes = rows.getInt(11), position = rows.getInt(12), finished = rows.getInt(13) != 0,
                        updated = rows.getString(14), version = rows.getString(15),
                    )
                    sections.getOrPut(rows.getString(0)) { mutableListOf() }.add(
                        HomeItem(entry, rows.getString(16), rows.getString(17), rows.getString(18), rows.getInt(19),
                            List(people.length()) { people.getString(it) }, rows.getString(21), rows.getString(22).orEmpty(),
                            rows.getString(23)),
                    )
                }
            }
            if (sections.isEmpty()) { null } else { HomeSnapshot(sections, timestamp) }
        } catch (_: SQLiteException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    /** 在同一事务中比较旧行，未变更的片架只写首行时间戳，失败保留上次快照。 */
    suspend fun replace(account: String, sections: Map<String, List<HomeItem>>) = withContext(Dispatchers.IO) {
        val timestamp = System.currentTimeMillis()
        val job = currentCoroutineContext()
        try {
            writableDatabase.transaction(exclusive = false) {
                job.ensureActive()
                val old = mutableMapOf<String, Int>()
                rawQuery("SELECT section, COUNT(*) FROM shelves WHERE account=? GROUP BY section", arrayOf(account)).use { rows ->
                    while (rows.moveToNext()) {
                        old[rows.getString(0)] = rows.getInt(1)
                    }
                }
                for ((section, count) in old) {
                    val size = sections[section].orEmpty().size
                    if (size < count) {
                        delete("shelves", "account=? AND section=? AND ordinal>=?", arrayOf(account, section, size.toString()))
                    }
                }
                for ((section, items) in sections) {
                    for ((index, item) in items.withIndex()) {
                        val entry = item.entry
                        job.ensureActive()
                        execSQL(upsert, arrayOf<Any?>(
                            account, section, index, timestamp, entry.key, entry.name, entry.folder, entry.detail,
                            entry.coverTag, entry.backdropTag, entry.overview, JSONArray(entry.genres).toString(),
                            entry.rating, entry.minutes, entry.position, entry.finished, entry.updated, entry.version,
                            item.work, item.library, item.date, item.progress, JSONArray(item.people).toString(),
                            item.collection, item.originalTitle, item.seasonKey,
                        ))
                    }
                }
                job.ensureActive()
            }
        } catch (_: SQLiteException) {
            return@withContext
        }
    }

    /** 读取某个账号下已缓存的字标标签；数据库损坏时交给调用方重新查询。 */
    suspend fun readLogo(account: String, item: String): CachedLogo? = withContext(Dispatchers.IO) {
        try {
            readableDatabase.rawQuery(
                "SELECT updated, tag FROM logos WHERE account = ? AND item = ?",
                arrayOf(account, item),
            ).use { rows ->
                if (!rows.moveToFirst()) {
                    return@withContext null
                }
                CachedLogo(
                    updated = rows.getLong(0),
                    tag = if (rows.isNull(1)) { null } else { rows.getString(1) },
                )
            }
        } catch (_: SQLiteException) {
            null
        }
    }

    /** 写入字标标签或明确的缺图结果，供重启和切页直接复用。 */
    suspend fun saveLogo(account: String, item: String, tag: String?) = withContext(Dispatchers.IO) {
        try {
            writableDatabase.execSQL(
                """INSERT INTO logos(account, item, updated, tag) VALUES(?, ?, ?, ?)
                    ON CONFLICT(account, item) DO UPDATE SET updated=excluded.updated, tag=excluded.tag""",
                arrayOf<Any?>(account, item, System.currentTimeMillis(), tag),
            )
        } catch (_: SQLiteException) {
            return@withContext
        }
    }

    /** 删除指定账号或全部字标缓存，不触碰片架和本机下载。 */
    suspend fun removeLogos(account: String? = null) = withContext(Dispatchers.IO) {
        try {
            if (account == null) {
                writableDatabase.delete("logos", null, null)
                return@withContext
            }
            writableDatabase.delete("logos", "account = ?", arrayOf(account))
        } catch (_: SQLiteException) {
            return@withContext
        }
    }
}
