package com.yinsu.app.ui.ble

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.BluetoothDisabled
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.ble.BleDevice
import com.yinsu.app.data.ble.BleManager
import com.yinsu.app.data.ble.BleProtocol
import com.yinsu.app.data.ble.BleState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BleUiState(
    val scanning: Boolean = false,
    val devices: List<BleDevice> = emptyList(),
    val connectedName: String? = null,
    val status: BleProtocol.Status? = null,
    val message: String? = null,
)

@HiltViewModel
class BleViewModel @Inject constructor(
    private val ble: BleManager,
) : ViewModel() {

    private val _ui = MutableStateFlow(BleUiState())
    val ui: StateFlow<BleUiState> = _ui.asStateFlow()

    val bleState = ble.state

    init {
        viewModelScope.launch {
            ble.state.collect { st ->
                _ui.value = _ui.value.copy(
                    connectedName = if (st == BleState.Connected) ble.deviceName.value else null,
                )
                if (st == BleState.Connected) refreshStatus()
            }
        }
    }

    fun scan() {
        if (_ui.value.scanning) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(scanning = true, message = null)
            val list = runCatching { ble.scan(8_000) }.getOrDefault(emptyList())
            _ui.value = _ui.value.copy(
                scanning = false,
                devices = list,
                message = when {
                    list.isEmpty() -> "未找到 ${BleProtocol.DEVICE_NAME}，请确认设备蓝牙已上电"
                    else -> null
                },
            )
        }
    }

    fun connect(device: BleDevice) {
        viewModelScope.launch {
            val ok = runCatching { ble.connect(device.id) }.getOrDefault(false)
            _ui.value = _ui.value.copy(
                message = if (ok) "已连接 ${device.name}" else "连接失败",
            )
            if (ok) refreshStatus()
        }
    }

    fun disconnect() {
        ble.disconnect()
        _ui.value = _ui.value.copy(connectedName = null, status = null)
    }

    fun refreshStatus() {
        viewModelScope.launch {
            val st = ble.getStatus()
            _ui.value = _ui.value.copy(status = st)
        }
    }

    fun clearMessage() {
        _ui.value = _ui.value.copy(message = null)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BleScreen(
    onBack: () -> Unit,
    vm: BleViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val bleState by vm.bleState.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    LaunchedEffect(Unit) {
        val perms = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permLauncher.launch(perms)
    }

    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    Scaffold(
        containerColor = cs.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("蓝牙连接", fontSize = 18.sp, fontWeight = FontWeight.Medium) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp)) {
            // 提示条
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = cs.tertiaryContainer,
            ) {
                Row(Modifier.padding(13.dp)) {
                    Text(
                        "蓝牙用于唤醒设备热点和查电量，不影响照片浏览——直接连热点也能用。",
                        fontSize = 11.5.sp,
                        color = cs.onTertiaryContainer,
                        lineHeight = 17.sp,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            if (ui.connectedName != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = cs.primaryContainer,
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(androidx.compose.ui.graphics.Color(0xFF2E7D32)),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "已连接 ${ui.connectedName}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onPrimaryContainer,
                            )
                        }
                        ui.status?.let { st ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "${BleProtocol.apStateText(st.apState)} · RSSI ${st.rssi ?: "-"} dBm",
                                fontSize = 11.5.sp,
                                color = cs.onPrimaryContainer.copy(alpha = 0.75f),
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = vm::refreshStatus) { Text("刷新状态") }
                            OutlinedButton(onClick = vm::disconnect) { Text("断开") }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "可用设备",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (ui.scanning) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(onClick = vm::scan, enabled = !ui.scanning) {
                    Icon(Icons.Outlined.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (ui.scanning) "扫描中…" else "重新扫描", fontSize = 12.5.sp)
                }
            }

            if (ui.devices.isEmpty() && !ui.scanning) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Outlined.BluetoothDisabled,
                            null,
                            tint = cs.outline,
                            modifier = Modifier.size(44.dp),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            if (bleState == BleState.BluetoothOff) "蓝牙未开启" else "点击扫描查找设备",
                            color = cs.outline,
                            fontSize = 13.sp,
                        )
                    }
                }
            } else {
                LazyColumn {
                    items(ui.devices, key = { it.id }) { device ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = cs.surfaceContainer,
                        ) {
                            Row(
                                Modifier
                                    .clickable { vm.connect(device) }
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(cs.primary.copy(alpha = 0.12f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Outlined.Bluetooth,
                                        null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                                Spacer(Modifier.width(13.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        device.name,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        "${device.rssi} dBm",
                                        fontSize = 11.sp,
                                        color = cs.outline,
                                    )
                                }
                                Text(
                                    "连接",
                                    fontSize = 12.sp,
                                    color = cs.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
