package com.offdroid.platform.data

import android.content.Context
import com.offdroid.core.model.EngineSettings
import com.offdroid.core.store.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class PrefsSettingsStore(context: Context) : SettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences("offdroid_settings", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun load(): EngineSettings = withContext(Dispatchers.IO) {
        val raw = prefs.getString(KEY, null) ?: return@withContext EngineSettings()
        runCatching { json.decodeFromString(EngineSettings.serializer(), raw) }.getOrDefault(EngineSettings())
    }

    override suspend fun save(settings: EngineSettings) = withContext(Dispatchers.IO) {
        prefs.edit().putString(KEY, json.encodeToString(EngineSettings.serializer(), settings)).apply()
    }

    companion object {
        private const val KEY = "engine_settings"
    }
}
