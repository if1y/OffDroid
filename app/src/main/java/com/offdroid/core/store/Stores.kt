package com.offdroid.core.store

import com.offdroid.core.model.EngineSettings
import com.offdroid.core.model.TaskRecord
import java.nio.channels.FileChannel

interface TaskRepository {
    suspend fun loadAll(): List<TaskRecord>
    suspend fun upsert(task: TaskRecord)
    suspend fun delete(id: String)
}

interface SettingsStore {
    suspend fun load(): EngineSettings
    suspend fun save(settings: EngineSettings)
}

data class ExportedFile(
    val location: String,
    val displayName: String,
)

class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Downloads always happen in app-private random-access staging files so several connections can
 * write disjoint ranges. [exportPart] copies the finished staging file into the user's SAF folder.
 */
interface DownloadStore {
    fun openPart(taskId: String): FileChannel
    fun partLength(taskId: String): Long
    fun truncatePart(taskId: String, length: Long)
    fun deletePart(taskId: String)

    suspend fun exportPart(taskId: String, desiredName: String): ExportedFile
    suspend fun deleteExport(location: String)
    suspend fun exportExists(location: String): Boolean
}
