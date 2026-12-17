package com.offdroid.platform.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.offdroid.R
import com.offdroid.ServerStatus
import com.offdroid.container
import com.offdroid.core.model.EngineSnapshot
import com.offdroid.core.server.WebServer
import com.offdroid.platform.alarms.ScheduleAlarms
import com.offdroid.platform.net.NetworkMonitor
import com.offdroid.platform.net.WakeController
import com.offdroid.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

class OffDroidService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var container: com.offdroid.AppContainer
    private var server: WebServer? = null
    private var networkMonitor: NetworkMonitor? = null
    private var wakeController: WakeController? = null
    private var started = false
    private var latestSnapshot = EngineSnapshot()
    private var latestServerStatus = ServerStatus(running = false, port = 8080)
    private var lastNotificationText: String? = null
    private var boundaryInitialized = false
    private var lastBoundary: Long? = null

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            container.engine.wake()
        }
    }

    override fun onCreate() {
        super.onCreate()
        container = applicationContext.container
        latestServerStatus = container.serverStatus.value
        createChannel()
        startForegroundCompat(buildNotification("正在启动…"))
        runCatching {
            registerReceiver(timeReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            })
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                container.prefs.setEnabled(false)
                serviceScope.launch { shutdownAndStop() }
                return START_NOT_STICKY
            }

            ACTION_RELOAD -> {
                if (!container.prefs.enabled) {
                    serviceScope.launch { shutdownAndStop() }
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    if (!started) ensureStarted() else startServer()
                }
                return START_STICKY
            }

            else -> {
                if (!container.prefs.enabled) {
                    serviceScope.launch { shutdownAndStop() }
                    return START_NOT_STICKY
                }
                serviceScope.launch { ensureStarted() }
                if (intent?.action == ACTION_WAKE) {
                    container.engine.wake()
                }
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun ensureStarted() {
        if (started) {
            container.engine.wake()
            return
        }
        started = true

        val monitor = NetworkMonitor(this) { available -> container.engine.updateNetwork(available) }
        networkMonitor = monitor
        monitor.start()
        wakeController = WakeController(this)

        try {
            container.engine.start()
        } catch (error: Throwable) {
            started = false
            networkMonitor?.stop()
            networkMonitor = null
            wakeController?.release()
            wakeController = null
            latestServerStatus = ServerStatus(
                running = false,
                port = container.prefs.port,
                error = "下载引擎启动失败：${error.message ?: "未知错误"}",
            )
            container.updateServerStatus(false, latestServerStatus.port, latestServerStatus.error)
            updateNotification()
            return
        }

        startServer()
        serviceScope.launch {
            container.engine.snapshot.collect { snapshot -> onSnapshot(snapshot) }
        }
        serviceScope.launch {
            container.serverStatus.collect { status ->
                latestServerStatus = status
                updateNotification()
            }
        }
    }

    private suspend fun startServer() {
        server?.stopServer()
        server = null
        val port = container.prefs.port
        val candidate = WebServer(
            port = port,
            engine = container.engine,
            tokenProvider = { container.prefs.token },
            staticLoader = { name -> loadAsset(name) },
        )
        try {
            withContext(Dispatchers.IO) { candidate.startServer() }
            server = candidate
            container.updateServerStatus(true, port, null)
        } catch (error: Exception) {
            candidate.stopServer()
            container.updateServerStatus(
                false,
                port,
                "网页服务启动失败：端口 $port 可能被占用（${error.message ?: "未知错误"}）",
            )
        }
    }

    private fun onSnapshot(snapshot: EngineSnapshot) {
        latestSnapshot = snapshot
        if (!started) return

        val active = snapshot.tasks.any { it.status == "downloading" || it.status == "saving" }
        wakeController?.setActive(active)

        if (!boundaryInitialized || snapshot.nextBoundaryEpochMs != lastBoundary) {
            boundaryInitialized = true
            lastBoundary = snapshot.nextBoundaryEpochMs
            ScheduleAlarms.reschedule(this, snapshot.nextBoundaryEpochMs)
        }
        updateNotification()
    }

    private fun updateNotification() {
        val text = notificationText()
        if (text == lastNotificationText) return
        lastNotificationText = text
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun notificationText(): String {
        latestServerStatus.error?.let { return it }
        if (!latestServerStatus.running) return "正在启动…"
        val active = latestSnapshot.tasks.count { it.status == "downloading" || it.status == "saving" }
        return when {
            active > 0 -> "$active 个任务下载中 · ${formatSpeed(latestSnapshot.currentBps)}"
            !latestSnapshot.windowActive -> "等待下载时段"
            else -> "空闲 · 网页服务已就绪"
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentIntent = PendingIntent.getActivity(this, 0, intent, pendingFlags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("OffDroid")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setPriority(Notification.PRIORITY_LOW)
        }
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun shutdownAndStop() {
        ScheduleAlarms.cancel(this)
        runCatching { container.engine.stop() }
        server?.stopServer()
        server = null
        container.updateServerStatus(false, container.prefs.port, null)
        networkMonitor?.stop()
        networkMonitor = null
        wakeController?.release()
        wakeController = null
        started = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
        stopSelf()
    }

    private fun loadAsset(name: String): ByteArray? = runCatching {
        assets.open("web/$name").use { it.readBytes() }
    }.getOrNull()

    private fun formatSpeed(bytesPerSecond: Long): String {
        return when {
            bytesPerSecond < 1024L -> "$bytesPerSecond B/s"
            bytesPerSecond < 1024L * 1024L -> String.format(Locale.getDefault(), "%.0f KB/s", bytesPerSecond / 1024.0)
            else -> String.format(Locale.getDefault(), "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
        }
    }

    override fun onDestroy() {
        started = false
        serviceScope.cancel()
        runCatching { unregisterReceiver(timeReceiver) }
        server?.stopServer()
        server = null
        container.updateServerStatus(false, container.prefs.port, null)
        networkMonitor?.stop()
        networkMonitor = null
        wakeController?.release()
        wakeController = null
        if (!container.prefs.enabled) {
            ScheduleAlarms.cancel(this)
        }
        runBlocking {
            withTimeoutOrNull(3_000L) { container.engine.stop() }
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "offdroid_service"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.offdroid.action.START"
        private const val ACTION_WAKE = "com.offdroid.action.WAKE"
        private const val ACTION_RELOAD = "com.offdroid.action.RELOAD"
        private const val ACTION_STOP = "com.offdroid.action.STOP"

        fun start(context: Context): Boolean = launch(context, ACTION_START)

        fun wake(context: Context): Boolean = launch(context, ACTION_WAKE)

        fun reload(context: Context): Boolean = launch(context, ACTION_RELOAD)

        fun stop(context: Context) {
            val intent = Intent(context, OffDroidService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        private fun launch(context: Context, action: String): Boolean {
            val intent = Intent(context, OffDroidService::class.java).setAction(action)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.isSuccess
        }
    }
}
