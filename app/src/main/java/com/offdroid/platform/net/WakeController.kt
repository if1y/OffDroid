package com.offdroid.platform.net

import android.content.Context
import android.os.PowerManager

class WakeController(context: Context) {
    private val powerManager = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null

    fun setActive(active: Boolean) {
        if (active) acquire() else release()
    }

    fun release() {
        val lock = wakeLock ?: return
        runCatching { if (lock.isHeld) lock.release() }
        wakeLock = null
    }

    private fun acquire() {
        val current = wakeLock
        if (current?.isHeld == true) return
        val lock = runCatching {
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OffDroid:download").apply {
                setReferenceCounted(false)
            }
        }.getOrNull() ?: return
        val acquired = runCatching {
            // Safety timeout prevents a leaked lock from draining battery if lifecycle breaks.
            lock.acquire(6 * 60 * 60 * 1000L)
            true
        }.getOrDefault(false)
        if (acquired) {
            wakeLock = lock
        } else {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }
}
