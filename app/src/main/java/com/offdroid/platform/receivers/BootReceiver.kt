package com.offdroid.platform.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.offdroid.container
import com.offdroid.platform.alarms.ScheduleAlarms
import com.offdroid.platform.service.OffDroidService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val container = context.applicationContext.container
        if (container.prefs.enabled && !container.prefs.folderUri.isNullOrBlank()) {
            if (!OffDroidService.start(context)) {
                container.prefs.setEnabled(false)
                ScheduleAlarms.cancel(context)
            }
        } else {
            ScheduleAlarms.cancel(context)
        }
    }
}
