package com.offdroid.platform.data

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

data class PrefState(
    val enabled: Boolean,
    val port: Int,
    val folderUri: String?,
    val token: String,
)

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("offdroid_prefs", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<PrefState> = _state.asStateFlow()

    val enabled: Boolean get() = _state.value.enabled
    val port: Int get() = _state.value.port
    val folderUri: String? get() = _state.value.folderUri
    val token: String get() = _state.value.token

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        _state.value = _state.value.copy(enabled = value)
    }

    fun setPort(value: Int) {
        prefs.edit().putInt(KEY_PORT, value).apply()
        _state.value = _state.value.copy(port = value)
    }

    fun setFolderUri(value: String?) {
        prefs.edit().putString(KEY_FOLDER, value).apply()
        _state.value = _state.value.copy(folderUri = value)
    }

    fun setToken(value: String) {
        val clean = value.trim()
        prefs.edit().putString(KEY_TOKEN, clean).apply()
        _state.value = _state.value.copy(token = clean)
    }

    fun rotateToken(): String {
        val token = newToken()
        prefs.edit().putString(KEY_TOKEN, token).apply()
        _state.value = _state.value.copy(token = token)
        return token
    }

    private fun read(): PrefState {
        val stored = prefs.getString(KEY_TOKEN, null)
        val token: String = when (stored) {
            null -> {
                // Default to no password; LAN-only use. User can set one in settings.
                prefs.edit().putString(KEY_TOKEN, "").apply()
                ""
            }
            else -> stored
        }
        val port = prefs.getInt(KEY_PORT, 8080).let { if (it in 1024..65535) it else 8080 }
        return PrefState(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            port = port,
            folderUri = prefs.getString(KEY_FOLDER, null),
            token = token,
        )
    }

    private fun newToken(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_FOLDER = "folder_uri"
        private const val KEY_TOKEN = "token"
    }
}
