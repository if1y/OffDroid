package com.offdroid.core.rate

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A single global limiter shared by every connection of every task.
 * Callers reserve a transmission slot; the slot time is advanced by bytes / rate.
 * A rate change invalidates old reservations so the new limit takes effect within one chunk.
 */
class RateLimiter(
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private val mutex = Mutex()
    private var nextFreeNanos = 0L
    private var generation = 0L

    @Volatile
    private var rateBps = 0L

    suspend fun setRate(bytesPerSecond: Long) {
        mutex.withLock {
            rateBps = bytesPerSecond.coerceAtLeast(0L)
            generation += 1
            nextFreeNanos = nanoClock()
        }
    }

    fun chunkSize(): Int {
        val rate = rateBps
        if (rate <= 0L) return MAX_CHUNK
        val quarterSecond = (rate / 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return quarterSecond.coerceIn(MIN_CHUNK, MAX_CHUNK)
    }

    suspend fun acquire(bytes: Int) {
        if (bytes <= 0) return
        while (true) {
            val reservation = mutex.withLock {
                val rate = rateBps
                if (rate <= 0L) {
                    null
                } else {
                    val now = nanoClock()
                    if (nextFreeNanos < now) nextFreeNanos = now
                    val slot = nextFreeNanos
                    val cost = (bytes.toDouble() * 1_000_000_000.0 / rate.toDouble())
                        .toLong()
                        .coerceAtLeast(1L)
                    nextFreeNanos = slot + cost
                    Reservation(slot, generation)
                }
            }
            if (reservation == null) return

            var waitNanos = reservation.slotNanos - nanoClock()
            var superseded = false
            while (waitNanos > 0L) {
                val stepNanos = minOf(waitNanos, 200_000_000L)
                delay(((stepNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L))
                superseded = mutex.withLock { generation != reservation.generation }
                if (superseded) break
                waitNanos = reservation.slotNanos - nanoClock()
            }
            if (superseded) continue
            val unchanged = mutex.withLock { generation == reservation.generation }
            if (unchanged) return
        }
    }

    private data class Reservation(val slotNanos: Long, val generation: Long)

    companion object {
        const val MIN_CHUNK = 1024
        const val MAX_CHUNK = 16 * 1024
    }
}
