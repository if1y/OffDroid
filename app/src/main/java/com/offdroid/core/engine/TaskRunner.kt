package com.offdroid.core.engine

import com.offdroid.core.model.Segment
import com.offdroid.core.model.TaskRecord
import com.offdroid.core.model.allSegmentsComplete
import com.offdroid.core.protocol.CancelGroup
import com.offdroid.core.protocol.HttpStatusException
import com.offdroid.core.protocol.LocalWriteException
import com.offdroid.core.protocol.OpenedResource
import com.offdroid.core.protocol.ProtocolHandler
import com.offdroid.core.protocol.RestartDownloadException
import com.offdroid.core.rate.RateLimiter
import com.offdroid.core.store.DownloadStore
import com.offdroid.core.store.StorageException
import com.offdroid.core.util.FileNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.min
import kotlin.random.Random

sealed interface TaskOutcome {
    data class Completed(val finalLocation: String, val finalName: String) : TaskOutcome
    data class Retry(val message: String, val retryAtEpochMs: Long) : TaskOutcome
    data class Failed(val message: String) : TaskOutcome
}

class TaskRunner(
    private val store: DownloadStore,
    private val limiter: RateLimiter,
    private val protocols: Map<String, ProtocolHandler>,
    private val clock: () -> Long,
    private val random: Random = Random.Default,
) {
    suspend fun run(
        record: TaskRecord,
        run: RunState,
        control: CancelGroup,
        connections: Int,
    ): TaskOutcome {
        return try {
            execute(record, run, control, connections)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (error is RestartDownloadException) {
                run.resetPlan()
                runCatching { store.truncatePart(record.id, 0L) }
            }
            if (RetryPolicy.isRetryable(error)) {
                val backoff = RetryPolicy.delayMs(record.attempt, random)
                val retryAfter = (error as? HttpStatusException)?.retryAfterMs ?: 0L
                TaskOutcome.Retry(
                    message = RetryPolicy.message(error),
                    retryAtEpochMs = clock() + maxOf(backoff, retryAfter),
                )
            } else {
                TaskOutcome.Failed(RetryPolicy.message(error))
            }
        }
    }

    private suspend fun execute(
        record: TaskRecord,
        run: RunState,
        control: CancelGroup,
        connections: Int,
    ): TaskOutcome {
        val handler = protocols[schemeOf(record.url)]
            ?: return TaskOutcome.Failed("不支持的下载协议")

        if (record.allSegmentsComplete() || (record.segments.isEmpty() && record.totalBytes == 0L)) {
            val missingPart = record.totalBytes > 0L && store.partLength(record.id) != record.totalBytes
            if (!missingPart) {
                run.normalizeUnknownComplete()
                return finalize(record, run)
            }
        }

        var resumeExisting = record.segments.isNotEmpty() && record.resumable && record.totalBytes >= 0L
        if (resumeExisting) {
            val meta = handler.probe(record.url, record.validator, control)
            val maxPosition = record.segments.maxOf { it.position }
            val partLongEnough = store.partLength(record.id) >= maxPosition
            val sameResource = meta.acceptsRanges &&
                meta.totalBytes == record.totalBytes &&
                (record.validator == null || meta.validator == record.validator) &&
                partLongEnough
            if (sameResource) {
                run.setPlan(
                    segments = record.segments,
                    totalBytes = record.totalBytes,
                    validator = meta.validator ?: record.validator,
                    resumable = true,
                )
                if (!meta.fileName.isNullOrBlank()) run.fileName = FileNames.sanitize(meta.fileName)
                if (store.partLength(record.id) != record.totalBytes) {
                    resizePart(record.id, record.totalBytes)
                }
            } else {
                planFresh(record, run, meta, connections)
            }
        } else {
            val meta = handler.probe(record.url, null, control)
            planFresh(record, run, meta, connections)
        }

        if (run.totalBytes == 0L) {
            run.normalizeUnknownComplete()
            return finalize(record, run)
        }

        val channel = openPart(record.id)
        try {
            coroutineScope {
                val plan = run.segments
                for (index in plan.indices) {
                    val segment = plan[index]
                    val position = run.positions.get(index)
                    if (segment.end < 0L || position < segment.end) {
                        launch {
                            runSegment(record, run, index, control, channel, handler)
                        }
                    }
                }
            }
        } finally {
            runCatching { channel.close() }
        }

        run.normalizeUnknownComplete()
        return finalize(record, run)
    }

    private suspend fun planFresh(
        record: TaskRecord,
        run: RunState,
        meta: com.offdroid.core.protocol.ResourceMeta,
        connections: Int,
    ) {
        val total = meta.totalBytes
        val segments = when {
            total == 0L -> emptyList()
            meta.acceptsRanges && total > 0L -> buildSegments(total, connections)
            else -> listOf(
                Segment(
                    index = 0,
                    start = 0L,
                    end = if (total > 0L) total else -1L,
                    position = 0L,
                ),
            )
        }
        run.setPlan(
            segments = segments,
            totalBytes = total,
            validator = meta.validator,
            resumable = meta.acceptsRanges && total > 0L,
        )
        if (!meta.fileName.isNullOrBlank()) run.fileName = FileNames.sanitize(meta.fileName)
        resetPart(record.id, if (total > 0L) total else 0L)
    }

    private fun buildSegments(total: Long, connections: Int): List<Segment> {
        val wanted = connections.coerceIn(1, 8)
        val bySize = ((total + MIN_SEGMENT_BYTES - 1L) / MIN_SEGMENT_BYTES).coerceAtLeast(1L)
        val count = min(wanted.toLong(), bySize).toInt().coerceAtLeast(1)
        val base = total / count
        val remainder = total % count
        val result = ArrayList<Segment>(count)
        var start = 0L
        for (index in 0 until count) {
            val size = base + if (index < remainder) 1L else 0L
            val end = start + size
            result += Segment(index = index, start = start, end = end, position = start)
            start = end
        }
        return result
    }

    private suspend fun finalize(record: TaskRecord, run: RunState): TaskOutcome {
        currentCoroutineContext().ensureActive()
        run.normalizeUnknownComplete()
        run.finalizing = true
        val exported = store.exportPart(record.id, run.fileName)
        run.completedLocation = exported.location
        run.completedName = exported.displayName
        runCatching { store.deletePart(record.id) }
        return TaskOutcome.Completed(exported.location, exported.displayName)
    }

    private suspend fun runSegment(
        record: TaskRecord,
        run: RunState,
        index: Int,
        control: CancelGroup,
        channel: FileChannel,
        handler: ProtocolHandler,
    ) {
        val plan = run.segments
        val segment = plan[index]
        val positions = run.positions
        val buffer = ByteArray(RateLimiter.MAX_CHUNK)
        val useRange = run.resumable && segment.end >= 0L
        var stalled = 0

        while (true) {
            val current = positions.get(index)
            if (segment.end >= 0L && current >= segment.end) return
            currentCoroutineContext().ensureActive()
            if (control.isCancelled) throw CancellationException()

            val before = current
            var opened: OpenedResource? = null
            try {
                val resource = if (useRange) {
                    handler.openRange(record.url, current, segment.end - 1L, run.validator, control)
                } else {
                    handler.openStream(record.url, control)
                }
                opened = resource

                if (useRange) {
                    if (!resource.rangeAccepted || resource.rangeStart != current) {
                        throw RestartDownloadException()
                    }
                    val expectedTotal = run.totalBytes
                    if (expectedTotal >= 0L && resource.totalBytes >= 0L && resource.totalBytes != expectedTotal) {
                        throw RestartDownloadException("服务器上的文件大小已变化")
                    }
                    val expectedValidator = run.validator
                    if (expectedValidator != null && resource.validator != expectedValidator) {
                        throw RestartDownloadException("服务器上的文件已变化")
                    }
                }

                val input = resource.input
                while (true) {
                    val position = positions.get(index)
                    if (segment.end >= 0L && position >= segment.end) break
                    val chunk = limiter.chunkSize()
                    val allowed = if (segment.end >= 0L) {
                        (segment.end - position).coerceAtMost(chunk.toLong()).toInt()
                    } else {
                        chunk
                    }
                    if (allowed <= 0) break
                    val read = input.read(buffer, 0, min(buffer.size, allowed))
                    if (read < 0) break
                    if (read == 0) continue
                    limiter.acquire(read)
                    writeFully(channel, buffer, read, position)
                    positions.addAndGet(index, read.toLong())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (control.isCancelled) throw CancellationException()
                control.cancelAll()
                throw error
            } finally {
                runCatching { opened?.close() }
            }

            if (segment.end < 0L) return
            val after = positions.get(index)
            if (after >= segment.end) return

            if (!useRange) {
                control.cancelAll()
                throw IOException("连接提前结束")
            }
            if (after <= before) {
                stalled += 1
                if (stalled >= 3) {
                    control.cancelAll()
                    throw IOException("连接提前结束")
                }
            } else {
                stalled = 0
            }
        }
    }

    private fun writeFully(channel: FileChannel, buffer: ByteArray, length: Int, offset: Long) {
        val byteBuffer = ByteBuffer.wrap(buffer, 0, length)
        var position = offset
        while (byteBuffer.hasRemaining()) {
            val written = try {
                channel.write(byteBuffer, position)
            } catch (error: IOException) {
                throw LocalWriteException("写入本地临时文件失败，可能空间不足", error)
            }
            if (written <= 0) throw LocalWriteException("写入本地临时文件失败，可能空间不足")
            position += written
        }
    }

    private fun resetPart(taskId: String, length: Long) {
        try {
            store.truncatePart(taskId, 0L)
            if (length > 0L) store.truncatePart(taskId, length)
        } catch (error: IOException) {
            throw LocalWriteException("无法创建本地临时文件", error)
        }
    }

    private fun resizePart(taskId: String, length: Long) {
        try {
            store.truncatePart(taskId, length)
        } catch (error: IOException) {
            throw LocalWriteException("无法调整本地临时文件大小", error)
        }
    }

    private fun openPart(taskId: String): FileChannel {
        return try {
            store.openPart(taskId)
        } catch (error: IOException) {
            throw LocalWriteException("无法打开本地临时文件", error)
        }
    }

    private fun schemeOf(url: String): String = url.substringBefore("://", "").lowercase()

    companion object {
        private const val MIN_SEGMENT_BYTES = 1024L * 1024L
    }
}
