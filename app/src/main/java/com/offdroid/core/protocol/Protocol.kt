package com.offdroid.core.protocol

import java.io.Closeable
import java.io.InputStream

/**
 * Tracks in-flight blocking network calls for one task run. Pausing a task calls [cancelAll],
 * which cancels the underlying HTTP calls so blocked reads return immediately.
 */
class CancelGroup {
    private val lock = Any()
    private val actions = LinkedHashSet<() -> Unit>()
    private var cancelled = false

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun register(action: () -> Unit): Closeable {
        var callImmediately = false
        synchronized(lock) {
            if (cancelled) callImmediately = true else actions.add(action)
        }
        if (callImmediately) runCatching { action() }
        return Closeable {
            synchronized(lock) { actions.remove(action) }
        }
    }

    fun cancelAll() {
        val pending: List<() -> Unit>
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            pending = actions.toList()
            actions.clear()
        }
        for (action in pending) runCatching { action() }
    }
}

data class ResourceMeta(
    val totalBytes: Long,
    val acceptsRanges: Boolean,
    val validator: String?,
    val fileName: String?,
)

class OpenedResource(
    val input: InputStream,
    val totalBytes: Long,
    val rangeStart: Long,
    val rangeEnd: Long,
    val validator: String?,
    val fileName: String?,
    val rangeAccepted: Boolean,
    private val onClose: () -> Unit,
) : Closeable {
    override fun close() {
        runCatching { input.close() }
        runCatching { onClose() }
    }
}

class RestartDownloadException(message: String = "服务器未按请求的范围返回数据") : Exception(message)

class HttpStatusException(
    val statusCode: Int,
    message: String,
    val retryAfterMs: Long? = null,
) : Exception(message)

class LocalWriteException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface ProtocolHandler {
    suspend fun probe(url: String, validator: String?, control: CancelGroup): ResourceMeta
    suspend fun openRange(
        url: String,
        start: Long,
        endInclusive: Long,
        validator: String?,
        control: CancelGroup,
    ): OpenedResource

    suspend fun openStream(url: String, control: CancelGroup): OpenedResource
}
