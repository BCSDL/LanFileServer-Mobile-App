package com.jetbrains.kmpapp.downloads

import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 单项检查点只更新一行；结构变更和旧队列导入均在一次事务内提交。 */
internal class QueueJournal(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val db by lazy {
        SQLiteDatabase.openDatabase(File(dir, "queue.db").path, null,
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
            { throw java.io.IOException("队列数据库损坏，已保留原件") }).apply {
            execSQL("PRAGMA synchronous=FULL")
            execSQL("CREATE TABLE IF NOT EXISTS tasks(id TEXT PRIMARY KEY, pos INTEGER NOT NULL, payload TEXT NOT NULL)")
        }
    }
    private fun valid(t: Transfer): Transfer {
        UUID.fromString(t.id)
        require(t.items.isNotEmpty() && (t.zip || t.items.size == 1))
        return t
    }
    private inline fun transaction(body: () -> Unit) {
        db.beginTransaction()
        try { body(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun read(): List<Transfer> {
        val old = AtomicFile(File(dir, "queue.json"))
        if (db.version == 0) {
            val data = try { old.readFully() } catch (e: java.io.FileNotFoundException) {
                if (old.baseFile.exists()) throw e
                null
            }
            val rows = data?.let { json.decodeFromString<List<Transfer>>(it.decodeToString()).map(::valid) }.orEmpty()
            transaction {
                rows.forEachIndexed { i, t -> db.execSQL("INSERT INTO tasks VALUES(?,?,?)", arrayOf<Any>(t.id, i, json.encodeToString(t))) }
                db.version = 1
            }
        }
        check(db.version == 1)
        val result = db.rawQuery("SELECT payload FROM tasks ORDER BY pos", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(valid(json.decodeFromString(cursor.getString(0)))) }
        }
        old.delete()
        return result
    }

    fun checkpoint(task: Transfer) {
        db.execSQL("UPDATE tasks SET payload=? WHERE id=?", arrayOf<Any>(json.encodeToString(task), task.id))
    }

    fun save(previous: List<Transfer>, next: List<Transfer>) {
        val before = previous.withIndex().associateBy { it.value.id }
        val keep = next.mapTo(hashSetOf()) { it.id }
        transaction {
            for (id in before.keys) if (id !in keep) db.execSQL("DELETE FROM tasks WHERE id=?", arrayOf<Any>(id))
            // 只给新增或移到队尾的任务分配新位置；不重新编号未移动的行。
            var lastIndex = -1
            var appendAt: Long? = null
            next.forEach { t ->
                val last = before[t.id]
                if (appendAt == null && (last == null || last.index <= lastIndex)) {
                    appendAt = android.database.DatabaseUtils.longForQuery(db, "SELECT COALESCE(MAX(pos),-1)+1 FROM tasks", null)
                }
                val pos = appendAt
                when {
                    last == null -> db.execSQL("INSERT INTO tasks VALUES(?,?,?)", arrayOf<Any>(t.id, checkNotNull(pos), json.encodeToString(t)))
                    pos != null -> db.execSQL("UPDATE tasks SET pos=?,payload=? WHERE id=?", arrayOf<Any>(pos, json.encodeToString(t), t.id))
                    t !== last.value -> checkpoint(t)
                }
                if (pos != null) appendAt = pos + 1 else lastIndex = checkNotNull(last).index
            }
        }
    }
}
