package com.yinsu.app.data.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class BleDevice(val id: String, val name: String, val rssi: Int)

enum class BleState { Idle, Scanning, Connecting, Connected, Disconnected, BluetoothOff, Unsupported }

/**
 * BLE 连接管理。
 *
 * 注意：当前板端 OM6626A 可能未启动（见 TEST-LOG K-02），
 * 所有 BLE 操作都应允许失败并降级到"手动连热点"路径。
 */
@Singleton
class BleManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(BleState.Idle)
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val _deviceName = MutableStateFlow<String?>(null)
    val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var pending: CompletableDeferred<ByteArray>? = null

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun isSupported(): Boolean = adapter != null
    fun isBluetoothOn(): Boolean = adapter?.isEnabled == true

    // ---------- 扫描 ----------

    @SuppressLint("MissingPermission")
    suspend fun scan(timeoutMs: Long = 8_000): List<BleDevice> = withTimeout(timeoutMs + 2_000) {
        val ad = adapter ?: run { _state.value = BleState.Unsupported; return@withTimeout emptyList() }
        if (!ad.isEnabled) { _state.value = BleState.BluetoothOff; return@withTimeout emptyList() }
        val scanner = ad.bluetoothLeScanner ?: return@withTimeout emptyList()

        _state.value = BleState.Scanning
        val found = LinkedHashMap<String, BleDevice>()
        val done = CompletableDeferred<Unit>()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull()
                if (name != BleProtocol.DEVICE_NAME) return
                val id = result.device.address.uppercase()
                found[id] = BleDevice(id, name, result.rssi)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { r ->
                    val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                    if (name == BleProtocol.DEVICE_NAME) {
                        val id = r.device.address.uppercase()
                        found[id] = BleDevice(id, name, r.rssi)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!done.isCompleted) done.complete(Unit)
            }
        }

        try {
            scanner.startScan(
                null,
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build(),
                cb,
            )
            main.postDelayed({ if (!done.isCompleted) done.complete(Unit) }, timeoutMs)
            done.await()
        } finally {
            runCatching { scanner.stopScan(cb) }
            _state.value = BleState.Idle
        }
        found.values.sortedByDescending { it.rssi }
    }

    // ---------- 连接 ----------

    @SuppressLint("MissingPermission")
    suspend fun connect(address: String): Boolean = suspendCancellableCoroutine { cont ->
        val ad = adapter ?: run { cont.resume(false); return@suspendCancellableCoroutine }
        _state.value = BleState.Connecting
        val device = runCatching { ad.getRemoteDevice(address) }.getOrNull()
            ?: run { _state.value = BleState.Disconnected; cont.resume(false); return@suspendCancellableCoroutine }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices()
                } else {
                    _state.value = BleState.Disconnected
                    runCatching { g.close() }
                    gatt = null
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val svc = g.getService(BleProtocol.SERVICE_UUID)
                writeChar = svc?.getCharacteristic(BleProtocol.WRITE_UUID)
                notifyChar = svc?.getCharacteristic(BleProtocol.NOTIFY_UUID)
                if (writeChar == null || notifyChar == null) {
                    _state.value = BleState.Disconnected
                    runCatching { g.close() }
                    gatt = null
                    cont.resume(false)
                    return
                }
                // 开启通知
                g.setCharacteristicNotification(notifyChar, true)
                notifyChar?.getDescriptor(BleProtocol.CCCD_UUID)?.let { d ->
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(d)
                    }
                }
                gatt = g
                _deviceName.value = BleProtocol.DEVICE_NAME
                _state.value = BleState.Connected
                cont.resume(true)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                pending?.let { if (!it.isCompleted) it.complete(value) }
            }

            @Deprecated("deprecated in API 33")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                @Suppress("DEPRECATION")
                val v = characteristic.value ?: return
                pending?.let { if (!it.isCompleted) it.complete(v) }
            }
        }

        gatt = if (Build.VERSION.SDK_INT >= 23) {
            device.connectGatt(context, false, callback, BluetoothDevice_TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, callback)
        }

        cont.invokeOnCancellation {
            runCatching { gatt?.close() }
            gatt = null
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        runCatching { gatt?.disconnect(); gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        _state.value = BleState.Disconnected
    }

    // ---------- 请求 ----------

    @SuppressLint("MissingPermission")
    suspend fun request(cmd: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 3_000): ByteArray? {
        val g = gatt ?: return null
        val w = writeChar ?: return null
        if (_state.value != BleState.Connected) return null

        val frame = BleProtocol.encode(cmd, payload)
        val deferred = CompletableDeferred<ByteArray>()
        pending = deferred

        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(w, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            w.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            w.value = frame
            @Suppress("DEPRECATION")
            g.writeCharacteristic(w)
        }
        if (!ok) { pending = null; return null }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            null
        } finally {
            if (pending === deferred) pending = null
        }
    }

    suspend fun wakeAp(): Int = (request(BleProtocol.CMD_WAKE_AP)?.getOrNull(0)?.toInt() ?: -1)
    suspend fun activity(): Int = (request(BleProtocol.CMD_ACTIVITY)?.getOrNull(0)?.toInt() ?: -1)
    suspend fun getStatus(): BleProtocol.Status? {
        val resp = request(BleProtocol.CMD_GET_STATUS) ?: return null
        if (resp.isEmpty() || (resp[0].toInt() and 0xFF) != BleProtocol.ST_OK) return null
        return BleProtocol.parseStatus(resp.copyOfRange(1, resp.size))
    }

    suspend fun setSsidPsk(ssid: String, psk: String): Int =
        request(BleProtocol.CMD_SET_SSID_PSK, BleProtocol.buildSsidPskPayload(ssid, psk))
            ?.getOrNull(0)?.toInt() ?: -1

    suspend fun getSsidPsk(): Triple<Int, String, String>? {
        val resp = request(BleProtocol.CMD_GET_SSID_PSK) ?: return null
        if (resp.size < 97) return null
        val status = resp[0].toInt() and 0xFF
        fun take(off: Int, len: Int): String {
            val sub = resp.copyOfRange(off, off + len)
            val end = sub.indexOf(0)
            val bytes = if (end >= 0) sub.copyOfRange(0, end) else sub
            return String(bytes, Charsets.UTF_8)
        }
        return Triple(status, take(1, 32), take(33, 64))
    }

    private companion object {
        const val BluetoothDevice_TRANSPORT_LE = 2
    }
}
