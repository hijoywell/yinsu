package com.yinsu.app.domain.repository

import com.yinsu.app.data.local.SavedDevice
import com.yinsu.app.data.local.SettingsStore
import com.yinsu.app.data.local.TokenStore
import com.yinsu.app.data.remote.ApiClient
import com.yinsu.app.data.remote.ApiAuthException
import com.yinsu.app.data.remote.ApiService
import com.yinsu.app.domain.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 连接管理。核心是 health 探活兜底：
 * 用户手动连热点时，App 不参与 requestNetwork，只能靠 /health 判断可用。
 */
@Singleton
class ConnectionRepository @Inject constructor(
    private val api: ApiClient,
    private val service: ApiService,
    private val tokenStore: TokenStore,
    private val settings: SettingsStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(ConnectionState())
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Volatile
    private var probeJob: kotlinx.coroutines.Job? = null

    /** 应用启动时恢复会话 */
    suspend fun restore() {
        val saved = tokenStore.load()
        val s = settings.current()
        val base = saved?.baseUrl ?: "http://${s.lastHost}:${s.lastPort}"
        api.updateSession(base, saved?.token.orEmpty())
        _state.value = _state.value.copy(baseUrl = base)
        startProbe()
    }

    fun startProbe(intervalMs: Long = 5_000) {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            while (isActive) {
                probeOnce()
                delay(intervalMs)
            }
        }
    }

    fun stopProbe() {
        probeJob?.cancel()
        probeJob = null
    }

    suspend fun probeOnce() {
        _state.value = _state.value.copy(phase = ConnectionPhase.Probing)
        val base = _state.value.baseUrl
        val ok = api.health(base)
        if (ok) {
            _state.value = _state.value.copy(
                phase = ConnectionPhase.Connected,
                message = null,
            )
        } else {
            _state.value = _state.value.copy(
                phase = ConnectionPhase.Disconnected,
                message = "无法连接 ${base}",
            )
        }
    }

    /** 手动指定地址（局域网模式） */
    suspend fun setBaseUrl(baseUrl: String) {
        val normalized = baseUrl.trimEnd('/')
        api.updateSession(normalized, tokenStore.load()?.token.orEmpty())
        _state.value = _state.value.copy(baseUrl = normalized)
        val host = normalized.removePrefix("http://").substringBefore(":").substringBefore("/")
        val port = normalized.substringAfter(":", "8080").substringBefore("/").toIntOrNull() ?: 8080
        settings.setHostPort(host, port)
        probeOnce()
    }

    suspend fun pairingCode(): ConnectInfo? {
        return runCatching {
            val info = service.connectInfo()
            ConnectInfo(
                ssid = info.ssid,
                host = info.host,
                port = info.port,
                pin = info.pairingPin ?: info.defaultPin,
            )
        }.getOrNull()
    }

    suspend fun pair(pin: String): Result<Unit> = runCatching {
        val token = service.pair(pin)
        if (token.isEmpty()) error("配对应答无效")
        val base = _state.value.baseUrl
        val host = base.removePrefix("http://").substringBefore(":")
        val port = base.substringAfter(":", "8080").substringBefore("/").toIntOrNull() ?: 8080
        val device = SavedDevice(host, port, token, "Yinsu")
        tokenStore.save(device)
        api.updateSession(base, token)
        probeOnce()
        Unit
    }

    /** 401 时尝试用 connect_info 的 pin 自动重新配对 */
    suspend fun refreshAuth(): Boolean {
        val info = pairingCode() ?: return false
        val pin = info.pin ?: return false
        return runCatching {
            val token = service.pair(pin)
            if (token.isEmpty()) return false
            tokenStore.updateToken(token)
            api.updateSession(api.baseUrl, token)
            true
        }.getOrDefault(false)
    }

    fun deviceInfoOrNull(): DeviceInfo? = null

    suspend fun loadDeviceInfo(): DeviceInfo? = runCatching {
        val d = service.deviceInfo()
        _state.value = _state.value.copy(firmware = d.version)
        DeviceInfo(
            version = d.version,
            ssid = d.apSsid,
            gateway = d.apGateway,
            storageRoot = d.storageRoot,
            storageSource = d.storageSource,
            diskTotal = d.disk?.totalBytes ?: 0,
            diskUsed = d.disk?.usedBytes ?: 0,
            diskFree = d.disk?.freeBytes ?: 0,
            farFieldReady = d.farFieldReady,
        )
    }.getOrNull()

    suspend fun disconnect() {
        stopProbe()
        tokenStore.clear()
        api.clearToken()
        _state.value = _state.value.copy(phase = ConnectionPhase.Disconnected, deviceName = null)
    }

    data class ConnectInfo(val ssid: String, val host: String, val port: Int, val pin: String?)
}
