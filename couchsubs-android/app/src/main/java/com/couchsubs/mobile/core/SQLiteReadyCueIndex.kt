// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import android.database.sqlite.SQLiteDatabase

/** Built on the pack I/O worker. No provider/network or global app DB dependency. */
internal class SQLiteReadyCueIndex private constructor(
    private val db: SQLiteDatabase, private val cues: List<ReadyCue>
) : ReadyCueIndex {
    private var closed = false
    private fun rows(sql: String, args: Array<String>): List<ReadyCue> = db.rawQuery(sql, args).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cues[cursor.getInt(0)]) }
    }
    private val search = ReadyCueSqlSearch(::rows)
    @Synchronized override fun exact(normalized: String) =
        if (closed) emptyList() else search.exact(normalized)
    @Synchronized override fun nearby(normalized: String, scene: String) =
        if (closed) emptyList() else search.nearby(normalized, scene)
    @Synchronized override fun close() { if (!closed) { closed = true; db.close() } }
    companion object {
        fun create(cues: List<ReadyCue>): SQLiteReadyCueIndex {
            val db = SQLiteDatabase.create(null)
            try {
                db.execSQL(ReadyCueIndex.SCHEMA)
                db.beginTransaction()
                try {
                    db.compileStatement(ReadyCueIndex.INSERT).use { statement ->
                        cues.forEachIndexed { slot, cue ->
                            val norm = ReadyDubbingResolver.normalize(cue.english)
                            statement.bindLong(1, slot.toLong())
                            statement.bindString(2, norm)
                            statement.bindString(3, cue.scene)
                            statement.bindLong(4, norm.length.toLong())
                            statement.bindString(5, norm.take(8))
                            statement.bindString(6, norm.takeLast(8))
                            statement.executeInsert()
                        }
                    }
                    ReadyCueIndex.INDEXES.forEach { db.execSQL(it) }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                return SQLiteReadyCueIndex(db, cues)
            } catch (e: Throwable) { db.close(); throw e }
        }
    }
}
