package com.offdroid.core.model

import kotlinx.serialization.Serializable
import kotlin.math.min

@Serializable
enum class TaskPhase {
    QUEUED,
    RUNNING,
    FINALIZING,
    COMPLETED,
    FAILED,
}

/**
 * A byte range owned by one connection. [end] is exclusive.
 * A negative [end] means the total size is unknown and the segment is a single non-resumable stream.
 */
@Serializable
data class Segment(
    val index: Int,
    val start: Long,
    val end: Long,
    val position: Long,
)

@Serializable
data class TaskRecord(
    val id: String,
    val url: String,
    val fileName: String,
    val phase: TaskPhase = TaskPhase.QUEUED,
    val userPaused: Boolean = false,
    val totalBytes: Long = -1L,
    val validator: String? = null,
    val resumable: Boolean = false,
    val segments: List<Segment> = emptyList(),
    val error: String? = null,
    val retryAtEpochMs: Long? = null,
    val attempt: Int = 0,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null,
    val finalLocation: String? = null,
    val finalName: String? = null,
)

fun TaskRecord.downloadedBytes(): Long {
    var total = 0L
    for (segment in segments) {
        val end = if (segment.end >= 0L) segment.end else Long.MAX_VALUE
        val position = min(segment.position, end).coerceAtLeast(segment.start)
        total += (position - segment.start).coerceAtLeast(0L)
    }
    return total
}

fun TaskRecord.allSegmentsComplete(): Boolean {
    if (segments.isEmpty()) return totalBytes == 0L
    return segments.all { it.end >= 0L && it.position >= it.end }
}

@Serializable
data class ScheduleWindow(
    val days: List<Int>,
    val startMinute: Int,
    val endMinute: Int,
)

@Serializable
data class EngineSettings(
    val maxBps: Long = 0L,
    val connectionsPerTask: Int = 4,
    val windows: List<ScheduleWindow> = emptyList(),
)

@Serializable
data class TaskView(
    val id: String,
    val url: String,
    val fileName: String,
    val status: String,
    val phase: TaskPhase,
    val userPaused: Boolean,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val error: String?,
    val retryAtEpochMs: Long?,
    val createdAt: Long,
    val completedAt: Long?,
    val resumable: Boolean,
    val segmentsDone: Int,
    val segmentsTotal: Int,
    val finalName: String?,
)

@Serializable
data class EngineSnapshot(
    val running: Boolean = false,
    val windowActive: Boolean = true,
    val nextBoundaryEpochMs: Long? = null,
    val nowEpochMs: Long = 0L,
    val currentBps: Long = 0L,
    val settings: EngineSettings = EngineSettings(),
    val tasks: List<TaskView> = emptyList(),
)

data class WindowState(
    val open: Boolean,
    val nextBoundaryEpochMs: Long?,
)
