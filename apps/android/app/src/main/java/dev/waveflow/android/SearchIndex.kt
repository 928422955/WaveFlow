package dev.waveflow.android

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.Closeable
import java.text.Normalizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SearchDocument(val key: String, val text: String, val people: List<String> = emptyList())

private val SearchDocument.body: String
    get() = if (people.isEmpty()) { text } else {
        buildString {
            append(text.length).append(':').append(text)
            for (name in people) {
                append(name.length).append(':').append(name)
            }
        }
    }

/** 一个字符对应一个 FTS 位置，短语查询保留中文单字、连续子串和拼音片段，不解释用户输入的运算符。 */
private val asciiPositions = Array(128) { code -> "x" + code.toChar().lowercaseChar().code.toString(36) + " " }

private fun StringBuilder.appendPositions(value: String) {
    for (letter in value) {
        if (letter.code < asciiPositions.size) {
            append(asciiPositions[letter.code])
        } else {
            append('x').append(letter.uppercaseChar().lowercaseChar().code.toString(36)).append(' ')
        }
    }
}

/** 分隔标记阻止短语跨越原文、拼音和演员别名的边界。 */
private fun SearchDocument.tokens(): String = buildString {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
    appendPositions(normalized)
    val aliases = searchReadings(normalized)
    if (aliases.isNotEmpty()) {
        append("end ")
        appendPositions(aliases)
    }
    for (name in people) {
        val reading = searchReadings(Normalizer.normalize(name, Normalizer.Form.NFKC))
        if (reading.isNotEmpty()) {
            append("end ")
            appendPositions(reading)
        }
    }
}

/** 只给可重建的检索库使用随包 SQLite；临时登录使用内存库，连接由片库锁串行访问。 */
internal class SearchIndex(private val path: String = ":memory:") : Closeable {
    private val connection = lazy {
        val database = BundledSQLiteDriver().open(path)
        try {
            database.execSQL("""CREATE TABLE IF NOT EXISTS documents (
                id INTEGER PRIMARY KEY, owner TEXT NOT NULL, media TEXT NOT NULL, body TEXT NOT NULL,
                UNIQUE(owner, media)
            )""")
            database.execSQL("""CREATE VIRTUAL TABLE IF NOT EXISTS postings USING fts5(
                terms, tokenize='ascii', content='', contentless_delete=1
            )""")
            database.execSQL("""CREATE TRIGGER IF NOT EXISTS remove_terms AFTER DELETE ON documents BEGIN
                DELETE FROM postings WHERE rowid = OLD.id;
            END""")
            database
        } catch (failure: Throwable) {
            database.close()
            throw failure
        }
    }

    /** 片库变更时才比对当前账号，未改动的行复用原倒排记录，排序单独映射到新快照。 */
    suspend fun sync(owner: String, documents: List<SearchDocument>, complete: Boolean = true): Map<Long, Int> {
        if (!complete && documents.isEmpty()) { return emptyMap() }
        val job = currentCoroutineContext()
        val pending = documents.indices.associateByTo(HashMap()) { documents[it].key }
        val ranks = HashMap<Long, Int>(documents.size)
        val stale = ArrayList<Long>()
        val database = connection.value
        database.execSQL("BEGIN IMMEDIATE")
        try {
            val subset = if (!complete && pending.size <= 256) { pending.keys.toList() } else { emptyList() }
            val predicate = if (subset.isEmpty()) { "" } else { " AND media IN (${subset.joinToString(",") { "?" }})" }
            database.prepare("SELECT id, media, body FROM documents WHERE owner=?$predicate").use { rows ->
                rows.bindText(1, owner)
                subset.forEachIndexed { index, key -> rows.bindText(index + 2, key) }
                while (rows.step()) {
                    job.ensureActive()
                    val id = rows.getLong(0)
                    val key = rows.getText(1)
                    val rank = pending[key]
                    if (rank == null && !complete) { continue }
                    if (rank != null && rows.getText(2) == documents[rank].body) {
                        pending.remove(key)
                        ranks[id] = rank
                    } else {
                        stale.add(id)
                    }
                }
            }
            database.prepare("DELETE FROM documents WHERE id=?").use { delete ->
                for (id in stale) {
                    job.ensureActive()
                    delete.bindLong(1, id)
                    delete.step()
                    delete.reset()
                }
            }
            if (pending.isNotEmpty()) {
                database.insertDocuments(owner, documents, pending.values, ranks)
            }
            job.ensureActive()
            database.execSQL("COMMIT")
        } finally {
            if (database.inTransaction()) { database.execSQL("ROLLBACK") }
        }
        return ranks
    }

    /** 复用两个预编译语句，正文和 FTS5 行号在同一事务中写入。 */
    private suspend fun SQLiteConnection.insertDocuments(
        owner: String, documents: List<SearchDocument>, changed: Collection<Int>, ranks: MutableMap<Long, Int>,
    ) {
        val job = currentCoroutineContext()
        prepare("INSERT INTO documents(owner, media, body) VALUES(?,?,?) RETURNING id").use { insert ->
            prepare("INSERT INTO postings(rowid, terms) VALUES(?,?)").use { index ->
                insert.bindText(1, owner)
                for (rank in changed) {
                    job.ensureActive()
                    val document = documents[rank]
                    insert.bindText(2, document.key)
                    insert.bindText(3, document.body)
                    check(insert.step())
                    val id = insert.getLong(0)
                    insert.reset()
                    index.bindLong(1, id)
                    val marker = if (owner == "device") { "local " } else { "remote " }
                    index.bindText(2, marker + document.tokens())
                    index.step()
                    index.reset()
                    ranks[id] = rank
                }
            }
        }
    }

    /** 所有关键词在 FTS5 内求交，输入只作为绑定值，不直接拼接查询语法。 */
    suspend fun hits(words: List<String>, localOnly: Boolean = false): List<Long> {
        require(words.isNotEmpty())
        val prefix = if (localOnly) { "local " } else { "" }
        val expression = buildString {
            append(prefix)
            for (word in words) {
                append('"')
                appendPositions(word)
                append("\" ")
            }
        }
        val job = currentCoroutineContext()
        val matches = ArrayList<Long>()
        connection.value.prepare("SELECT rowid FROM postings WHERE terms MATCH ?").use { rows ->
            rows.bindText(1, expression)
            while (rows.step()) {
                job.ensureActive()
                matches.add(rows.getLong(0))
            }
        }
        return matches
    }

    /** 移除账号时由同一事务内的触发器回收倒排记录。 */
    fun remove(owner: String) {
        connection.value.prepare("DELETE FROM documents WHERE owner=?").use { delete ->
            delete.bindText(1, owner)
            delete.step()
        }
    }

    override fun close() {
        if (connection.isInitialized()) { connection.value.close() }
    }
}
