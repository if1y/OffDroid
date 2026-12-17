package com.offdroid.core.engine

import com.offdroid.core.model.Segment
import com.offdroid.core.model.TaskRecord
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Mutable state shared between one task job and the engine loop. Workers only mutate [positions];
 * the task job replaces [segments] and [positions] before starting workers.
 */
class RunState(initial: TaskRecord) {
    @Volatile
    var segments: List<Segment> = initial.segments

    @Volatile
    var positions: AtomicLongArray = positionsOf(initial.segments)

    @Volatile
    var totalBytes: Long = initial.totalBytes

    @Volatile
    var validator: String? = initial.validator

    @Volatile
    var resumable: Boolean = initial.resumable

    @Volatile
    var fileName: String = initial.fileName

    @Volatile
    var finalizing: Boolean = false

    @Volatile
    var completedLocation: String? = null

    @Volatile
    var completedName: String? = null

    @Synchronized
    fun setPlan(segments: List<Segment>, totalBytes: Long, validator: String?, resumable: Boolean) {
        this.segments = segments
        this.positions = positionsOf(segments)
        this.totalBytes = totalBytes
        this.validator = validator
        this.resumable = resumable
    }

    @Synchronized
    fun snapshotSegments(): List<Segment> {
        val plan = segments
        val current = positions
        return plan.mapIndexed { index, segment ->
            val upper = if (segment.end >= 0L) segment.end else Long.MAX_VALUE
            val position = current.get(index).coerceIn(segment.start, upper)
            segment.copy(position = position)
        }
    }

    @Synchronized
    fun downloaded(): Long {
        var total = 0L
        val plan = segments
        val current = positions
        for (index in plan.indices) {
            val segment = plan[index]
            val upper = if (segment.end >= 0L) segment.end else Long.MAX_VALUE
            val position = current.get(index).coerceIn(segment.start, upper)
            total += position - segment.start
        }
        return total
    }

    fun allComplete(): Boolean {
        val plan = segments
        if (plan.isEmpty()) return totalBytes == 0L
        val current = positions
        return plan.indices.all { index ->
            val segment = plan[index]
            segment.end >= 0L && current.get(index) >= segment.end
        }
    }

    fun resetPlan() {
        setPlan(emptyList(), -1L, null, false)
    }

    @Synchronized
    fun normalizeUnknownComplete() {
        val snapshot = snapshotSegments()
        val normalized = snapshot.map { segment ->
            if (segment.end < 0L) segment.copy(end = segment.position) else segment
        }
        val total = if (totalBytes >= 0L) totalBytes else normalized.sumOf { it.position - it.start }
        segments = normalized
        positions = positionsOf(normalized)
        totalBytes = total
    }

    @Synchronized
    fun asRecord(record: TaskRecord, now: Long): TaskRecord {
        val snapshot = snapshotSegments()
        val base = record.copy(
            segments = snapshot,
            totalBytes = totalBytes,
            validator = validator,
            resumable = resumable,
            fileName = fileName,
            updatedAt = now,
        )
        return base
    }

    fun isComplete(): Boolean {
        val snapshot = snapshotSegments()
        return if (snapshot.isEmpty()) totalBytes == 0L else snapshot.all { it.end >= 0L && it.position >= it.end }
    }

    companion object {
        fun positionsOf(segments: List<Segment>): AtomicLongArray =
            AtomicLongArray(LongArray(segments.size) { segments[it].position })
    }
}
