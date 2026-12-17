package com.offdroid.platform.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.offdroid.container
import com.offdroid.platform.service.OffDroidService

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val container = context.applicationContext.container
        if (!container.prefs.enabled) return
        // If the service is already alive, waking the engine directly avoids relying on a
        // background foreground-service start, which newer Android versions restrict.
        container.engine.wake()
        OffDroidService.wake(context)
    }
}
