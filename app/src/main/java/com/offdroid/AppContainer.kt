package com.offdroid

import android.content.Context
import com.offdroid.core.engine.DownloadEngine
import com.offdroid.platform.data.AppPrefs
import com.offdroid.platform.data.PrefsSettingsStore
import com.offdroid.platform.data.SqliteTaskRepository
import com.offdroid.platform.storage.AndroidDownloadStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ServerStatus(
    val running: Boolean,
    val port: Int,
    val error: String? = null,
)

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val prefs = AppPrefs(appContext)
    val repository = SqliteTaskRepository(appContext)
    val settingsStore = PrefsSettingsStore(appContext)
    val downloadStore = AndroidDownloadStore(appContext, prefs)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = DownloadEngine(repository, settingsStore, downloadStore, appScope)

    private val _serverStatus = MutableStateFlow(ServerStatus(running = false, port = prefs.port))
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    fun updateServerStatus(running: Boolean, port: Int, error: String?) {
        _serverStatus.value = ServerStatus(running = running, port = port, error = error)
    }
}

val Context.container: AppContainer
    get() = (applicationContext as OffDroidApp).container
