package com.offdroid.platform.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.offdroid.core.model.TaskRecord
import com.offdroid.core.store.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class SqliteTaskRepository(context: Context) : TaskRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val helper = object : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, data TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    override suspend fun loadAll(): List<TaskRecord> = withContext(Dispatchers.IO) {
        val result = ArrayList<TaskRecord>()
        helper.readableDatabase.query(
            "tasks",
            arrayOf("data"),
            null,
            null,
            null,
            null,
            "created_at ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val raw = cursor.getString(0)
                runCatching { json.decodeFromString(TaskRecord.serializer(), raw) }
                    .getOrNull()
                    ?.let { result += it }
            }
        }
        result
    }

    override suspend fun upsert(task: TaskRecord) = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("id", task.id)
            put("created_at", task.createdAt)
            put("data", json.encodeToString(TaskRecord.serializer(), task))
        }
        helper.writableDatabase.insertWithOnConflict("tasks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        helper.writableDatabase.delete("tasks", "id = ?", arrayOf(id))
        Unit
    }

    companion object {
        private const val DB_NAME = "offdroid.db"
        private const val DB_VERSION = 1
    }
}
