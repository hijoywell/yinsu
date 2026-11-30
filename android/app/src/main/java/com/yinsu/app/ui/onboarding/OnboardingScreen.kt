package com.yinsu.app.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.repository.ConnectionRepository
import com.yinsu.app.ui.theme.onPrimaryFor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class OnboardingUiState(
    val ssid: String = "GreatProduct",
    val host: String = "192.168.4.1",
    val port: Int = 8080,
    val pin: String = "",
    val connected: Boolean = false,
    val connecting: Boolean = true,
    val pairing: Boolean = false,
    val error: String? = null,
    val showManualIp: Boolean = false,
    val manualHost: String = "",
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val connection: ConnectionRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(OnboardingUiState())
    val ui: StateFlow<OnboardingUiState> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            connection.startProbe(2_000)
        }
        // 一旦探活成功，自动拉 connect_info 填 PIN
        viewModelScope.launch {
            connection.state.collect { st ->
                val connected = st.phase == ConnectionPhase.Connected
                _ui.value = _ui.value.copy(
                    connected = connected,
                    connecting = st.phase == ConnectionPhase.Probing,
                )
                if (connected && _ui.value.pin.isEmpty()) {
                    connection.pairingCode()?.let { info ->
                        _ui.value = _ui.value.copy(
                            ssid = info.ssid,
                            host = info.host,
                            port = info.port,
                            pin = info.pin.orEmpty(),
                        )
                    }
                }
            }
        }
    }

    fun setPin(v: String) {
        if (v.length <= 6 && v.all { it.isDigit() }) {
            _ui.value = _ui.value.copy(pin = v, error = null)
        }
    }

    fun setManualHost(v: String) {
        _ui.value = _ui.value.copy(manualHost = v, error = null)
    }

    fun toggleManualIp() {
        _ui.value = _ui.value.copy(showManualIp = !_ui.value.showManualIp)
    }

    fun retry() {
        viewModelScope.launch { connection.probeOnce() }
    }

    fun applyManualHost() {
        val h = _ui.value.manualHost.trim()
        if (h.isEmpty()) {
            _ui.value = _ui.value.copy(error = "请输入设备 IP")
            return
        }
        val base = if (h.startsWith("http")) h else "http://$h:8080"
        viewModelScope.launch {
            connection.setBaseUrl(base)
            _ui.value = _ui.value.copy(showManualIp = false)
        }
    }

    fun pair(onSuccess: () -> Unit) {
        val pin = _ui.value.pin
        if (pin.length != 6) {
            _ui.value = _ui.value.copy(error = "请输入 6 位配对码")
            return
        }
        _ui.value = _ui.value.copy(pairing = true, error = null)
        viewModelScope.launch {
            connection.pair(pin)
                .onSuccess {
                    _ui.value = _ui.value.copy(pairing = false)
                    onSuccess()
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(
                        pairing = false,
                        error = e.message ?: "配对失败",
                    )
                }
        }
    }

    override fun onCleared() {
        super.onCleared()
        connection.stopProbe()
    }
}

@Composable
fun OnboardingScreen(
    onPaired: () -> Unit,
    vm: OnboardingViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background)
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(60.dp))

        // 标题
        Column {
            Text(
                "Yinsu",
                fontSize = 21.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.2).sp,
            )
            Text(
                "连接设备",
                fontSize = 12.5.sp,
                color = cs.outline,
            )
        }

        Spacer(Modifier.height(34.dp))

        // 状态卡
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = if (ui.connected) cs.primaryContainer else cs.surfaceContainerHigh,
        ) {
            Row(
                Modifier.padding(horizontal = 17.dp, vertical = 15.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                ui.connected -> androidx.compose.ui.graphics.Color(0xFF2E7D32)
                                ui.connecting -> cs.outline
                                else -> cs.error
                            },
                        ),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            ui.connected -> "已连接"
                            ui.connecting -> "正在检测设备…"
                            else -> "未连接到设备"
                        },
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (ui.connected) cs.onPrimaryContainer else cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (ui.connected) "${ui.ssid} · ${ui.host}" else "请连接热点 ${ui.ssid}",
                        fontSize = 11.5.sp,
                        color = (if (ui.connected) cs.onPrimaryContainer else cs.onSurfaceVariant)
                            .copy(alpha = 0.70f),
                    )
                }
                if (ui.connected) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = null,
                        tint = cs.onPrimaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier.size(18.dp),
                    )
                } else if (!ui.connecting) {
                    TextButton(onClick = vm::retry) { Text("重试", fontSize = 12.5.sp) }
                }
            }
        }

        Spacer(Modifier.height(26.dp))

        // PIN 输入
        OutlinedTextField(
            value = ui.pin,
            onValueChange = vm::setPin,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = ui.connected,
            textStyle = LocalTextStyle.current.copy(
                fontSize = 22.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 8.sp,
                textAlign = TextAlign.Center,
            ),
            placeholder = {
                Text(
                    "6 位配对码",
                    fontSize = 15.sp,
                    letterSpacing = 0.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = cs.primary,
                unfocusedBorderColor = cs.outlineVariant,
                disabledBorderColor = cs.outlineVariant.copy(alpha = 0.5f),
            ),
        )
        if (ui.pin.isNotEmpty()) {
            Spacer(Modifier.height(7.dp))
            Text(
                "已自动填入",
                fontSize = 11.sp,
                color = cs.outline,
                modifier = Modifier.padding(start = 2.dp),
            )
        }

        if (ui.error != null) {
            Spacer(Modifier.height(10.dp))
            Text(ui.error!!, color = cs.error, fontSize = 12.5.sp)
        }

        Spacer(Modifier.height(20.dp))

        Button(
            onClick = { vm.pair(onPaired) },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            enabled = ui.connected && !ui.pairing,
            shape = RoundedCornerShape(100.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = cs.primary,
                contentColor = onPrimaryFor(cs.primary),
            ),
        ) {
            if (ui.pairing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = onPrimaryFor(cs.primary),
                )
            } else {
                Text("开始配对", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }

        Spacer(Modifier.weight(1f))

        TextButton(
            onClick = vm::toggleManualIp,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Text("手动输入 IP", fontSize = 12.5.sp, color = cs.primary)
        }
        Spacer(Modifier.height(26.dp))
    }

    if (ui.showManualIp) {
        AlertDialog(
            onDismissRequest = vm::toggleManualIp,
            title = { Text("手动输入设备 IP") },
            text = {
                Column {
                    Text(
                        "板子切换到家庭 WiFi 后，输入它的局域网地址",
                        fontSize = 12.5.sp,
                        color = cs.outline,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = ui.manualHost,
                        onValueChange = vm::setManualHost,
                        singleLine = true,
                        placeholder = { Text("192.168.1.100:8080") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = vm::applyManualHost) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = vm::toggleManualIp) { Text("取消") }
            },
        )
    }
}
