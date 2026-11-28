package com.yinsu.app.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore(name = "yinsu_settings")

enum class ThemeMode(val value: String) {
    System("system"), Light("light"), Dark("dark");

    companion object {
        fun from(v: String) = entries.firstOrNull { it.value == v } ?: System
    }
}

enum class Vibrance(val value: String) {
    Vibrant("vibrant"), Muted("muted");

    companion object {
        fun from(v: String) = entries.firstOrNull { it.value == v } ?: Vibrant
    }
}

internal const val DEFAULT_THEME_COLOR = "#007AFF"

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.System,
    val themeColor: String = DEFAULT_THEME_COLOR,
    val vibrance: Vibrance = Vibrance.Vibrant,
    val lastHost: String = "192.168.4.1",
    val lastPort: Int = 8080,
    val recordMode: String = "far_field",
    val recordSampleRate: Int = 16000,
)

@Singleton
class SettingsStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val THEME_COLOR = stringPreferencesKey("theme_color")
        val VIBRANCE = stringPreferencesKey("theme_vibrance")
        val LAST_HOST = stringPreferencesKey("last_host")
        val LAST_PORT = stringPreferencesKey("last_port")
        val RECORD_MODE = stringPreferencesKey("record_mode")
        val RECORD_RATE = stringPreferencesKey("record_sample_rate")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            themeMode = ThemeMode.from(p[Keys.THEME_MODE] ?: "system"),
            themeColor = p[Keys.THEME_COLOR] ?: DEFAULT_THEME_COLOR,
            vibrance = Vibrance.from(p[Keys.VIBRANCE] ?: "vibrant"),
            lastHost = p[Keys.LAST_HOST] ?: "192.168.4.1",
            lastPort = p[Keys.LAST_PORT]?.toIntOrNull() ?: 8080,
            recordMode = p[Keys.RECORD_MODE] ?: "far_field",
            recordSampleRate = p[Keys.RECORD_RATE]?.toIntOrNull() ?: 16000,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun setThemeMode(mode: ThemeMode) = context.dataStore.edit {
        it[Keys.THEME_MODE] = mode.value
    }

    suspend fun setThemeColor(hex: String) = context.dataStore.edit {
        it[Keys.THEME_COLOR] = hex
    }

    suspend fun setVibrance(v: Vibrance) = context.dataStore.edit {
        it[Keys.VIBRANCE] = v.value
    }

    suspend fun setHostPort(host: String, port: Int) = context.dataStore.edit {
        it[Keys.LAST_HOST] = host
        it[Keys.LAST_PORT] = port.toString()
    }

    suspend fun setRecordParams(mode: String, sampleRate: Int) = context.dataStore.edit {
        it[Keys.RECORD_MODE] = mode
        it[Keys.RECORD_RATE] = sampleRate.toString()
    }
}
