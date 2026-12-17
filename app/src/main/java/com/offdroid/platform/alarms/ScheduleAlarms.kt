package com.offdroid.platform.alarms

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.offdroid.platform.receivers.AlarmReceiver

object ScheduleAlarms {
    private const val REQUEST_CODE = 7001
    private const val ACTION_ALARM = "com.offdroid.action.SCHEDULE_ALARM"

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return manager.canScheduleExactAlarms()
    }

    fun reschedule(context: Context, nextBoundaryEpochMs: Long?) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = pendingIntent(context)
        manager.cancel(pending)
        if (nextBoundaryEpochMs == null) return

        val triggerAt = maxOf(nextBoundaryEpochMs, System.currentTimeMillis() + 100L)
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.canScheduleExactAlarms() -> {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }

                else -> {
                    manager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            }
        } catch (_: SecurityException) {
            // Exact alarm permission can be revoked at any time; the engine's in-process timer
            // still works while the service is alive.
        }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        manager.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).setAction(ACTION_ALARM)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
    }
}
