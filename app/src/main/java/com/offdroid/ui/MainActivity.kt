package com.offdroid.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.offdroid.AppContainer
import com.offdroid.R
import com.offdroid.ServerStatus
import com.offdroid.container
import com.offdroid.core.model.EngineSnapshot
import com.offdroid.platform.alarms.ScheduleAlarms
import com.offdroid.platform.service.OffDroidService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var container: AppContainer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var switchEnable: Switch
    private lateinit var tvStatus: TextView
    private lateinit var tvSummary: TextView
    private lateinit var tvUrls: TextView
    private lateinit var tvToken: TextView
    private lateinit var tvFolder: TextView
    private lateinit var tvServerError: TextView
    private lateinit var tvTasks: TextView
    private lateinit var btnOpenWeb: Button
    private lateinit var btnCopyToken: Button
    private lateinit var btnApplyToken: Button
    private lateinit var btnPickFolder: Button
    private lateinit var btnApplyPort: Button
    private lateinit var btnBattery: Button
    private lateinit var btnExactAlarm: Button
    private lateinit var etPort: EditText
    private lateinit var etToken: EditText

    private var latestSnapshot = EngineSnapshot()
    private var urls: List<String> = emptyList()
    private var updatingSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = applicationContext.container
        setContentView(R.layout.activity_main)

        switchEnable = findViewById(R.id.switchEnable)
        tvStatus = findViewById(R.id.tvStatus)
        tvSummary = findViewById(R.id.tvSummary)
        tvUrls = findViewById(R.id.tvUrls)
        tvToken = findViewById(R.id.tvToken)
        tvFolder = findViewById(R.id.tvFolder)
        tvServerError = findViewById(R.id.tvServerError)
        tvTasks = findViewById(R.id.tvTasks)
        btnOpenWeb = findViewById(R.id.btnOpenWeb)
        btnCopyToken = findViewById(R.id.btnCopyToken)
        btnApplyToken = findViewById(R.id.btnApplyToken)
        btnPickFolder = findViewById(R.id.btnPickFolder)
        btnApplyPort = findViewById(R.id.btnApplyPort)
        btnBattery = findViewById(R.id.btnBattery)
        btnExactAlarm = findViewById(R.id.btnExactAlarm)
        etPort = findViewById(R.id.etPort)
        etToken = findViewById(R.id.etToken)
        etPort.setText(container.prefs.port.toString())
        etToken.setText(container.prefs.token)

        switchEnable.setOnCheckedChangeListener { _, checked ->
            if (!updatingSwitch) onToggle(checked)
        }
        btnPickFolder.setOnClickListener { pickFolder() }
        btnCopyToken.setOnClickListener { copyToken() }
        btnApplyToken.setOnClickListener { applyToken() }
        btnOpenWeb.setOnClickListener { openWeb() }
        btnApplyPort.setOnClickListener { applyPort() }
        btnBattery.setOnClickListener { openBatterySettings() }
        btnExactAlarm.setOnClickListener { openExactAlarmSettings() }

        scope.launch {
            container.engine.snapshot.collect { snapshot ->
                latestSnapshot = snapshot
                render()
            }
        }
        scope.launch {
            container.serverStatus.collect { render() }
        }
        scope.launch {
            container.prefs.state.collect { render() }
        }
        scope.launch {
            while (isActive) {
                refreshUrls()
                delay(5_000L)
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        scope.launch { refreshUrls() }
        render()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FOLDER || resultCode != RESULT_OK) return
        val resultData = data ?: return
        val uri = resultData.data ?: return
        val takeFlags = (resultData.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)).let {
            if (it == 0) Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION else it
        }
        try {
            contentResolver.takePersistableUriPermission(uri, takeFlags)
        } catch (error: SecurityException) {
            toast("无法保留目录权限，请重试")
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { container.downloadStore.probeFolder(uri) }
                container.prefs.setFolderUri(uri.toString())
                toast("下载目录已设置")
                render()
            } catch (error: Exception) {
                toast(error.message ?: "该目录不可用，请换一个目录")
            }
        }
    }

    private fun onToggle(checked: Boolean) {
        if (checked) {
            if (container.prefs.folderUri.isNullOrBlank()) {
                toast("请先选择下载目录")
                setSwitchSilently(false)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            }
            container.prefs.setEnabled(true)
            if (!OffDroidService.start(this)) {
                container.prefs.setEnabled(false)
                setSwitchSilently(false)
                toast("无法启动后台服务")
            }
        } else {
            container.prefs.setEnabled(false)
            stopService(Intent(this, OffDroidService::class.java))
        }
        render()
    }

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }
        try {
            startActivityForResult(intent, REQUEST_FOLDER)
        } catch (error: Exception) {
            toast("无法打开目录选择器")
        }
    }

    private fun applyPort() {
        val port = etPort.text.toString().trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            toast("端口需要在 1024 到 65535 之间")
            return
        }
        if (port == container.prefs.port) return
        container.prefs.setPort(port)
        etPort.setText(port.toString())
        etPort.clearFocus()
        if (container.prefs.enabled) {
            OffDroidService.reload(this)
        }
        toast("端口已更新")
    }

    private fun applyToken() {
        val token = etToken.text.toString().trim()
        container.prefs.setToken(token)
        etToken.setText(token)
        etToken.clearFocus()
        toast(if (token.isEmpty()) "已关闭访问密码" else "访问密码已保存")
        render()
    }

    private fun copyToken() {
        val token = container.prefs.token
        if (token.isBlank()) {
            toast("当前未设置访问密码")
            return
        }
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("OffDroid token", token))
        toast("访问密码已复制")
    }

    private fun openWeb() {
        if (urls.isEmpty()) {
            toast("请先连接 Wi-Fi 或开启热点")
            return
        }
        val port = container.serverStatus.value.port
        val token = container.prefs.token.trim()
        val url = if (token.isEmpty()) {
            "http://${urls.first()}:$port/"
        } else {
            "http://${urls.first()}:$port/#t=${Uri.encode(token)}"
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (error: Exception) {
            toast("没有可用的浏览器")
        }
    }

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (error: Exception) {
            toast("无法打开系统设置")
        }
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")),
            )
        } catch (error: Exception) {
            toast("无法打开系统设置")
        }
    }

    private suspend fun refreshUrls() {
        val found = withContext(Dispatchers.IO) { enumerateLanAddresses() }
        if (found != urls) {
            urls = found
            render()
        }
    }

    private fun render() {
        val prefs = container.prefs.state.value
        val server = container.serverStatus.value
        val snapshot = latestSnapshot

        setSwitchSilently(prefs.enabled)

        val statusText = when {
            !prefs.enabled -> "未启用"
            server.error != null -> "服务异常"
            server.running -> "运行中 · 端口 ${server.port}"
            else -> "正在启动…"
        }
        tvStatus.text = statusText
        tvStatus.setTextColor(color(when {
            !prefs.enabled -> R.color.text_muted
            server.error != null -> R.color.danger
            server.running -> R.color.success
            else -> R.color.warning
        }))

        tvSummary.text = summaryText(prefs.enabled, server, snapshot)

        tvUrls.text = when {
            urls.isEmpty() -> "连接 Wi-Fi 或开启热点后显示地址"
            server.running -> urls.joinToString("\n") { "http://$it:${server.port}" }
            else -> "服务未启动"
        }
        tvToken.text = if (prefs.token.isBlank()) "当前未设置访问密码（局域网内可直接访问）" else "当前已设置访问密码"
        if (etToken.text.toString() != prefs.token && !etToken.hasFocus()) {
            etToken.setText(prefs.token)
        }
        tvFolder.text = folderText(prefs.folderUri)

        val error = server.error
        if (error.isNullOrBlank()) {
            tvServerError.visibility = View.GONE
        } else {
            tvServerError.visibility = View.VISIBLE
            tvServerError.text = error
        }

        tvTasks.text = tasksText(snapshot)
        btnOpenWeb.isEnabled = server.running && urls.isNotEmpty()

        btnBattery.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) View.VISIBLE else View.GONE
        btnExactAlarm.visibility = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !ScheduleAlarms.canScheduleExact(this)
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun summaryText(enabled: Boolean, server: ServerStatus, snapshot: EngineSnapshot): String {
        if (!enabled) return "启用后，网页服务和下载引擎会常驻运行。"
        if (server.error != null) return "服务没有正常启动，请检查端口或重新启用。"
        val active = snapshot.tasks.count { it.status == "downloading" || it.status == "saving" }
        val window = if (snapshot.windowActive) {
            "当前在下载时段内"
        } else {
            val next = snapshot.nextBoundaryEpochMs
            if (next != null) {
                val wait = (next - snapshot.nowEpochMs).coerceAtLeast(0L)
                "当前不在下载时段，约 ${formatDuration(wait)} 后开始"
            } else {
                "当前不在下载时段"
            }
        }
        return when {
            active > 0 -> "$active 个任务下载中 · ${formatSpeed(snapshot.currentBps)}\n$window"
            else -> "空闲 · ${formatSpeed(snapshot.currentBps)}\n$window"
        }
    }

    private fun tasksText(snapshot: EngineSnapshot): String {
        if (snapshot.tasks.isEmpty()) return "暂无任务。打开管理页添加第一个下载。"
        val downloading = snapshot.tasks.count { it.status == "downloading" || it.status == "saving" }
        val waiting = snapshot.tasks.count { it.status == "waiting_window" || it.status == "queued" || it.status == "retrying" }
        val paused = snapshot.tasks.count { it.status == "paused" }
        val completed = snapshot.tasks.count { it.status == "completed" }
        val failed = snapshot.tasks.count { it.status == "failed" }
        val parts = ArrayList<String>()
        if (downloading > 0) parts += "下载中 $downloading"
        if (waiting > 0) parts += "等待 $waiting"
        if (paused > 0) parts += "已暂停 $paused"
        if (completed > 0) parts += "已完成 $completed"
        if (failed > 0) parts += "失败 $failed"
        val limit = snapshot.settings.maxBps
        val limitText = if (limit > 0L) formatSpeed(limit) else "不限"
        return parts.joinToString(" · ") + "\n限速 $limitText · 每任务 ${snapshot.settings.connectionsPerTask} 线程"
    }

    private fun folderText(uriString: String?): String {
        if (uriString.isNullOrBlank()) {
            return "尚未选择。请新建 Download/OffDroid 子目录并授权给它。"
        }
        val label = runCatching {
            DocumentsContract.getTreeDocumentId(Uri.parse(uriString))
        }.getOrNull() ?: uriString
        return "已授权：$label"
    }

    private fun setSwitchSilently(checked: Boolean) {
        if (switchEnable.isChecked == checked) return
        updatingSwitch = true
        switchEnable.isChecked = checked
        updatingSwitch = false
    }

    private fun enumerateLanAddresses(): List<String> {
        val found = ArrayList<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val name = networkInterface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("ppp")) {
                    continue
                }
                val priority = when {
                    name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") -> 0
                    name.startsWith("eth") -> 1
                    else -> 2
                }
                for (address in networkInterface.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        address.hostAddress?.let { found += priority to it }
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return found.sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.second }
            .distinct()
    }

    private fun formatSpeed(bytesPerSecond: Long): String = when {
        bytesPerSecond < 1024L -> "$bytesPerSecond B/s"
        bytesPerSecond < 1024L * 1024L -> String.format(Locale.getDefault(), "%.0f KB/s", bytesPerSecond / 1024.0)
        else -> String.format(Locale.getDefault(), "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val days = totalSeconds / (24 * 3600)
        val hours = (totalSeconds % (24 * 3600)) / 3600
        val minutes = (totalSeconds % 3600) / 60
        return when {
            days > 0 -> "${days}天${hours}小时"
            hours > 0 -> "${hours}小时${minutes}分钟"
            minutes > 0 -> "${minutes}分钟"
            else -> "不到1分钟"
        }
    }

    @Suppress("DEPRECATION")
    private fun color(resId: Int): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        getColor(resId)
    } else {
        resources.getColor(resId)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_FOLDER = 2001
        private const val REQUEST_NOTIFICATIONS = 2002
    }
}
