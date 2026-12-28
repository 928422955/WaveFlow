package dev.waveflow.android

import android.content.ContentValues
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

/** 只持久化已保存账号的片架展示信息；会话、认证头、播放地址不进数据库。 */
internal class HomeCache(context: Context) : SQLiteOpenHelper(context, "home.db", null, 1) {
    /** 每部作品独立一行，避免整库简介超过单行游标窗口。 */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE shelves (
                account TEXT NOT NULL, section TEXT NOT NULL, ordinal INTEGER NOT NULL, updated INTEGER NOT NULL,
                item TEXT NOT NULL, title TEXT NOT NULL, folder INTEGER NOT NULL, detail TEXT NOT NULL,
                cover TEXT NOT NULL, backdrop TEXT NOT NULL, overview TEXT NOT NULL, genres TEXT NOT NULL,
                rating REAL, minutes INTEGER NOT NULL, position INTEGER NOT NULL, finished INTEGER NOT NULL,
                played TEXT NOT NULL, version TEXT, work TEXT, library TEXT NOT NULL, date TEXT NOT NULL,
                progress INTEGER NOT NULL, PRIMARY KEY (account, section, ordinal)
            )""",
        )
    }

    /** 只重建可再生的首页快照，下载和本机观看记录独立保留。 */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS shelves")
        onCreate(db)
    }

    /** 读取账号上一次完整提交的快照，损坏时交由后台重新获取。 */
    suspend fun read(account: String): HomeSnapshot? = withContext(Dispatchers.IO) {
        try {
            val sections = mutableMapOf<String, MutableList<HomeItem>>()
            var timestamp = 0L
            readableDatabase.rawQuery(
                """SELECT section, updated, item, title, folder, detail, cover, backdrop, overview, genres,
                    rating, minutes, position, finished, played, version, work, library, date, progress
                    FROM shelves WHERE account = ? ORDER BY section, ordinal""",
                arrayOf(account),
            ).use { rows ->
                while (rows.moveToNext()) {
                    timestamp = rows.getLong(1)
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
                        HomeItem(entry, rows.getString(16), rows.getString(17), rows.getString(18), rows.getInt(19)),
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

    /** 整个账号原子替换；取消和磁盘错误都保留上次快照。 */
    suspend fun replace(account: String, sections: Map<String, List<HomeItem>>) = withContext(Dispatchers.IO) {
        val timestamp = System.currentTimeMillis()
        val job = currentCoroutineContext()
        try {
            writableDatabase.transaction {
                job.ensureActive()
                delete("shelves", "account = ?", arrayOf(account))
                for ((section, items) in sections) {
                    for ((index, item) in items.withIndex()) {
                        val entry = item.entry
                        val data = ContentValues().apply {
                            put("account", account)
                            put("section", section)
                            put("ordinal", index)
                            put("updated", timestamp)
                            put("item", entry.key)
                            put("title", entry.name)
                            put("folder", entry.folder)
                            put("detail", entry.detail)
                            put("cover", entry.coverTag)
                            put("backdrop", entry.backdropTag)
                            put("overview", entry.overview)
                            put("genres", JSONArray(entry.genres).toString())
                            put("rating", entry.rating)
                            put("minutes", entry.minutes)
                            put("position", entry.position)
                            put("finished", entry.finished)
                            put("played", entry.updated)
                            put("version", entry.version)
                            put("work", item.work)
                            put("library", item.library)
                            put("date", item.date)
                            put("progress", item.progress)
                        }
                        insertOrThrow("shelves", null, data)
                    }
                }
                job.ensureActive()
            }
        } catch (_: SQLiteException) {
            return@withContext
        }
    }
}
