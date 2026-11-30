package com.baidupcs.rust.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** Source-to-cloud relationship table. Rows are removed when the source or its remote target is removed. */
class BackupMappingStore(context: Context) {
    data class Entry(val stableKey: String, val remotePath: String, val size: Long, val sourceUri: String)

    private val db = Helper(context.applicationContext).writableDatabase

    @Synchronized
    fun all(): List<Entry> = db.rawQuery(
        "SELECT stable_key, remote_path, size, source_uri FROM mappings ORDER BY updated_at DESC", null,
    ).use { c ->
        buildList { while (c.moveToNext()) add(Entry(c.getString(0), c.getString(1), c.getLong(2), c.getString(3))) }
    }

    @Synchronized
    fun put(entry: Entry) {
        val values = ContentValues().apply {
            put("stable_key", entry.stableKey)
            put("remote_path", entry.remotePath)
            put("size", entry.size)
            put("source_uri", entry.sourceUri)
            put("updated_at", System.currentTimeMillis())
        }
        db.beginTransaction()
        try {
            db.delete("mappings", "stable_key=? OR remote_path=?", arrayOf(entry.stableKey, entry.remotePath))
            db.insertWithOnConflict("mappings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun findByRemotePath(remotePath: String): Entry? = query("remote_path", remotePath)

    @Synchronized
    fun remove(stableKey: String) { db.delete("mappings", "stable_key=?", arrayOf(stableKey)) }

    @Synchronized
    fun removeByRemotePath(remotePath: String) { db.delete("mappings", "remote_path=?", arrayOf(remotePath)) }

    @Synchronized
    fun savePendingDeletes(paths: List<String>) {
        db.beginTransaction()
        try {
            paths.distinct().forEach { path ->
                db.insertWithOnConflict(
                    "pending_deletes", null,
                    ContentValues().apply { put("remote_path", path); put("queued_at", System.currentTimeMillis()) },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun pendingDeletes(): List<String> = db.rawQuery(
        "SELECT remote_path FROM pending_deletes ORDER BY queued_at ASC", null,
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    @Synchronized
    fun clearPendingDeletes() { db.delete("pending_deletes", null, null) }

    @Synchronized
    fun removePendingDelete(remotePath: String) { db.delete("pending_deletes", "remote_path=?", arrayOf(remotePath)) }

    private fun query(column: String, value: String): Entry? = db.query(
        "mappings", arrayOf("stable_key", "remote_path", "size", "source_uri"), "$column=?", arrayOf(value), null, null, null, "1",
    ).use { c -> if (c.moveToFirst()) Entry(c.getString(0), c.getString(1), c.getLong(2), c.getString(3)) else null }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "backup_mappings.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE mappings(stable_key TEXT PRIMARY KEY, remote_path TEXT NOT NULL UNIQUE, size INTEGER NOT NULL, source_uri TEXT NOT NULL, updated_at INTEGER NOT NULL)")
            createPendingDeleteTable(db)
            migrateLegacy(context = this.context, db = db)
            migratePendingDeletes(db)
        }

        private val context: Context = context
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                createPendingDeleteTable(db)
                migratePendingDeletes(db)
            }
        }

        private fun createPendingDeleteTable(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS pending_deletes(remote_path TEXT PRIMARY KEY, queued_at INTEGER NOT NULL)")
        }

        private fun migratePendingDeletes(db: SQLiteDatabase) {
            val prefs = context.getSharedPreferences("backup_mapping_batches", Context.MODE_PRIVATE)
            val raw = prefs.getString("pending_delete_paths", null) ?: return
            val migrated = runCatching {
                val paths = JSONArray(raw)
                db.beginTransaction()
                try {
                    for (i in 0 until paths.length()) {
                        val path = paths.optString(i).takeIf(String::isNotBlank) ?: continue
                        db.insertWithOnConflict(
                            "pending_deletes", null,
                            ContentValues().apply { put("remote_path", path); put("queued_at", System.currentTimeMillis()) },
                            SQLiteDatabase.CONFLICT_IGNORE,
                        )
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }.isSuccess
            if (migrated) prefs.edit().remove("pending_delete_paths").apply()
        }

        private fun migrateLegacy(context: Context, db: SQLiteDatabase) {
            val prefs = context.getSharedPreferences("backup_mappings", Context.MODE_PRIVATE)
            val raw = prefs.getString("media_to_remote_v1", null) ?: return
            val migrated = runCatching {
                val arr = JSONArray(raw)
                db.beginTransaction()
                try {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val v = ContentValues().apply {
                            put("stable_key", o.getString("stableKey")); put("remote_path", o.getString("remotePath"))
                            put("size", o.optLong("size")); put("source_uri", o.optString("sourceUri")); put("updated_at", System.currentTimeMillis())
                        }
                        db.insertWithOnConflict("mappings", null, v, SQLiteDatabase.CONFLICT_IGNORE)
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }.isSuccess
            if (migrated) prefs.edit().remove("media_to_remote_v1").apply()
        }
    }

}
