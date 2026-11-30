package com.yinsu.app.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class SavedDevice(
    val host: String,
    val port: Int,
    val token: String,
    val label: String = "",
) {
    val baseUrl: String get() = "http://$host:$port"
}

/**
 * Token 加密存储。用 EncryptedSharedPreferences（AES256-GCM）。
 */
@Singleton
class TokenStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "yinsu_secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private val _device = MutableStateFlow<SavedDevice?>(null)
    val device: StateFlow<SavedDevice?> = _device.asStateFlow()

    fun load(): SavedDevice? {
        val host = prefs.getString(K_HOST, null) ?: return null
        val port = prefs.getInt(K_PORT, 8080)
        val token = prefs.getString(K_TOKEN, "").orEmpty()
        val label = prefs.getString(K_LABEL, "").orEmpty()
        val d = SavedDevice(host, port, token, label)
        _device.value = d
        return d
    }

    fun save(device: SavedDevice) {
        prefs.edit()
            .putString(K_HOST, device.host)
            .putInt(K_PORT, device.port)
            .putString(K_TOKEN, device.token)
            .putString(K_LABEL, device.label)
            .apply()
        _device.value = device
    }

    fun updateToken(token: String) {
        val cur = _device.value ?: load() ?: return
        save(cur.copy(token = token))
    }

    fun clear() {
        prefs.edit().clear().apply()
        _device.value = null
    }

    private companion object {
        const val K_HOST = "device_host"
        const val K_PORT = "device_port"
        const val K_TOKEN = "device_token"
        const val K_LABEL = "device_label"
    }
}
