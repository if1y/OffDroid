package com.offdroid.platform.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.offdroid.core.store.DownloadStore
import com.offdroid.core.store.ExportedFile
import com.offdroid.core.store.StorageException
import com.offdroid.core.util.FileNames
import com.offdroid.platform.data.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

class AndroidDownloadStore(
    context: Context,
    private val prefs: AppPrefs,
) : DownloadStore {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver get() = appContext.contentResolver
    private val exportLock = Any()
    private val stagingDir: File = (
        appContext.getExternalFilesDir("staging") ?: File(appContext.filesDir, "staging")
        ).apply {
        if (!exists()) mkdirs()
    }

    override fun openPart(taskId: String): FileChannel {
        if (!stagingDir.exists()) stagingDir.mkdirs()
        return RandomAccessFile(partFile(taskId), "rw").channel
    }

    override fun partLength(taskId: String): Long {
        val file = partFile(taskId)
        return if (file.exists()) file.length() else 0L
    }

    override fun truncatePart(taskId: String, length: Long) {
        if (!stagingDir.exists()) stagingDir.mkdirs()
        RandomAccessFile(partFile(taskId), "rw").use { it.setLength(length) }
    }

    override fun deletePart(taskId: String) {
        partFile(taskId).delete()
    }

    override suspend fun exportPart(taskId: String, desiredName: String): ExportedFile = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(exportLock) {
        val treeUri = currentTreeUri()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val existing = listChildNames(treeUri, rootDocId)
        val finalName = FileNames.uniqueName(desiredName, existing)
        val tempName = ".offdroid-${taskId.take(8)}-${System.nanoTime()}.part"
        val createdTemp = try {
            DocumentsContract.createDocument(resolver, rootDocUri, "application/octet-stream", tempName)
        } catch (error: Exception) {
            throw StorageException("无法在下载目录创建文件", error)
        }
        val tempUri = createdTemp ?: throw StorageException("无法在下载目录创建文件")

        try {
            val source = partFile(taskId)
            if (!source.exists()) throw StorageException("本地临时文件不存在")
            val output = resolver.openOutputStream(tempUri, "w")
                ?: throw StorageException("无法写入下载目录")
            output.use { out ->
                FileInputStream(source).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        context.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
            val renamed = DocumentsContract.renameDocument(resolver, tempUri, finalName)
                ?: throw StorageException("无法重命名下载文件")
            val actualName = displayNameOf(renamed) ?: finalName
            ExportedFile(renamed.toString(), actualName)
        } catch (cancelled: CancellationException) {
            runCatching { resolver.delete(tempUri, null, null) }
            throw cancelled
        } catch (error: StorageException) {
            runCatching { resolver.delete(tempUri, null, null) }
            throw error
        } catch (error: Exception) {
            runCatching { resolver.delete(tempUri, null, null) }
            throw StorageException("保存文件失败：${error.message ?: "未知错误"}", error)
        }
        }
    }

    override suspend fun deleteExport(location: String) = withContext(Dispatchers.IO) {
        val uri = Uri.parse(location)
        if (!exportExistsInternal(uri)) return@withContext

        val deleted = try {
            resolver.delete(uri, null, null)
        } catch (error: Exception) {
            throw StorageException("删除文件失败", error)
        }
        if (deleted <= 0 && exportExistsInternal(uri)) {
            throw StorageException("删除文件失败，请检查目录权限")
        }
    }

    override suspend fun exportExists(location: String): Boolean = withContext(Dispatchers.IO) {
        exportExistsInternal(Uri.parse(location))
    }

    suspend fun probeFolder(treeUri: Uri): Unit = withContext(Dispatchers.IO) {
        ensurePermission(treeUri)
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val testName = ".offdroid-probe-${System.nanoTime()}.tmp"
        val createdTest = try {
            DocumentsContract.createDocument(resolver, rootDocUri, "application/octet-stream", testName)
        } catch (error: Exception) {
            throw StorageException("无法在该目录创建文件", error)
        }
        var currentUri = createdTest ?: throw StorageException("无法在该目录创建文件")

        try {
            resolver.openOutputStream(currentUri, "w")?.use { out ->
                out.write(byteArrayOf(1, 2, 3, 4))
                out.flush()
            } ?: throw StorageException("该目录不支持写入")

            val renamed = try {
                DocumentsContract.renameDocument(resolver, currentUri, "$testName.renamed")
            } catch (_: Exception) {
                null
            }
            if (renamed != null) {
                currentUri = renamed
            }

            val deleted = runCatching { resolver.delete(currentUri, null, null) }.getOrDefault(0) > 0
            if (!deleted) {
                // Best-effort cleanup; not fatal if the provider doesn't report deletion reliably.
                runCatching { resolver.delete(currentUri, null, null) }
            }
        } catch (error: StorageException) {
            runCatching { resolver.delete(currentUri, null, null) }
            throw error
        } catch (error: Exception) {
            runCatching { resolver.delete(currentUri, null, null) }
            throw StorageException("该目录不支持可靠写入，请换一个目录", error)
        }
        Unit
    }

    private fun partFile(taskId: String): File = File(stagingDir, "$taskId.part")

    private fun currentTreeUri(): Uri {
        val raw = prefs.folderUri ?: throw StorageException("尚未选择下载目录")
        val uri = Uri.parse(raw)
        ensurePermission(uri)
        return uri
    }

    private fun ensurePermission(treeUri: Uri) {
        val granted = resolver.persistedUriPermissions.any { it.uri == treeUri && it.isWritePermission }
        if (!granted) {
            throw StorageException("下载目录的写入权限已失效，请重新选择目录")
        }
    }

    private fun listChildNames(treeUri: Uri, parentDocId: String): Set<String> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val names = HashSet<String>()
        resolver.query(
            childrenUri,
            arrayOf(Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            if (index >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(index)?.let { names += it }
                }
            }
        }
        return names
    }

    private fun displayNameOf(uri: Uri): String? {
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return null
    }

    private fun exportExistsInternal(uri: Uri): Boolean {
        return runCatching {
            resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }
}
