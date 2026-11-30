package com.yinsu.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.SettingsBluetooth
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.local.AppSettings
import com.yinsu.app.data.local.SettingsStore
import com.yinsu.app.data.local.ThemeMode
import com.yinsu.app.data.local.Vibrance
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.model.DeviceInfo
import com.yinsu.app.domain.repository.ConnectionRepository
import com.yinsu.app.domain.repository.FileRepository
import com.yinsu.app.ui.components.formatBytes
import com.yinsu.app.ui.theme.ThemeColors
import com.yinsu.app.ui.theme.onPrimaryFor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val info: DeviceInfo? = null,
    val storageLabel: String = "eMMC",
    val busy: Boolean = false,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val store: SettingsStore,
    private val connection: ConnectionRepository,
    private val files: FileRepository,
) : ViewModel() {
    val conn = connection.state

    private val _ui = MutableStateFlow(SettingsUiState())
    val ui: StateFlow<SettingsUiState> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            store.settings.collect { s -> _ui.value = _ui.value.copy(settings = s) }
        }
        viewModelScope.launch {
            connection.state.collect { st ->
                if (st.phase == ConnectionPhase.Connected) loadInfo()
            }
        }
    }

    private suspend fun loadInfo() {
        val info = connection.loadDeviceInfo()
        val storage = runCatching { files.storage() }.getOrNull()
        _ui.value = _ui.value.copy(
            info = info,
            storageLabel = when (storage?.current) {
                "sd", "udisk" -> "SD 卡"
                else -> "eMMC"
            },
        )
    }

    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { store.setThemeMode(mode) }
    fun setThemeColor(hex: String) = viewModelScope.launch { store.setThemeColor(hex) }
    fun setVibrance(v: Vibrance) = viewModelScope.launch { store.setVibrance(v) }

    fun setStorage(target: String) = viewModelScope.launch {
        _ui.value = _ui.value.copy(busy = true)
        runCatching { files.setStorage(target) }
        loadInfo()
        _ui.value = _ui.value.copy(busy = false)
    }

    fun disconnect(onDone: () -> Unit) = viewModelScope.launch {
        connection.disconnect()
        onDone()
    }

    fun reconnect() = viewModelScope.launch { connection.probeOnce() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onDisconnected: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val conn by vm.conn.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme
    val connected = conn.phase == ConnectionPhase.Connected

    var showTheme by remember { mutableStateOf(false) }
    var showStorage by remember { mutableStateOf(false) }
    var showBle by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "设置",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = (-0.2).sp,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.padding(pad),
            contentPadding = PaddingValues(bottom = 90.dp),
        ) {
            // 设备卡
            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Transparent,
                ) {
                    Box(
                        Modifier.background(
                            Brush.linearGradient(
                                listOf(cs.primary, cs.primary.copy(alpha = 0.85f)),
                            ),
                        ),
                    ) {
                        Column(Modifier.padding(18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (connected) Color(0xFF7CF5A0) else Color(0xFFFFB4AB),
                                        ),
                                )
                                Spacer(Modifier.width(9.dp))
                                Text(
                                    if (connected) "已连接" else "未连接",
                                    fontSize = 12.sp,
                                    color = onPrimaryFor(cs.primary).copy(alpha = 0.9f),
                                )
                                Spacer(Modifier.weight(1f))
                                ui.info?.version?.let {
                                    Text(
                                        "v$it",
                                        fontSize = 11.sp,
                                        color = onPrimaryFor(cs.primary).copy(alpha = 0.65f),
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "Yinsu",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = onPrimaryFor(cs.primary),
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                conn.baseUrl.removePrefix("http://") + " · " + ui.storageLabel,
                                fontSize = 11.5.sp,
                                color = onPrimaryFor(cs.primary).copy(alpha = 0.72f),
                            )
                            val disk = ui.info
                            if (disk != null && disk.diskTotal > 0) {
                                Spacer(Modifier.height(13.dp))
                                HorizontalDivider(
                                    color = onPrimaryFor(cs.primary).copy(alpha = 0.18f),
                                )
                                Spacer(Modifier.height(11.dp))
                                Row {
                                    Text(
                                        formatBytes(disk.diskTotal - disk.diskFree, 0) + " 已用",
                                        fontSize = 11.sp,
                                        color = onPrimaryFor(cs.primary).copy(alpha = 0.8f),
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        formatBytes(disk.diskFree, 0) + " 可用",
                                        fontSize = 11.sp,
                                        color = onPrimaryFor(cs.primary).copy(alpha = 0.8f),
                                    )
                                }
                                Spacer(Modifier.height(7.dp))
                                LinearProgressIndicator(
                                    progress = {
                                        (disk.diskUsed.toFloat() / disk.diskTotal).coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(100.dp)),
                                    color = onPrimaryFor(cs.primary),
                                    trackColor = onPrimaryFor(cs.primary).copy(alpha = 0.2f),
                                    drawStopIndicator = {},
                                )
                            }
                        }
                    }
                }
            }

            // 连接
            item {
                SettingGroup {
                    SettingRow("重新连接", icon = Icons.Outlined.Wifi) { vm.reconnect() }
                    SettingRow(
                        "断开连接",
                        icon = Icons.Outlined.Wifi,
                        showChevron = false,
                        onClick = { vm.disconnect(onDisconnected) },
                    )
                }
            }

            // 设备
            item {
                SettingGroupTitle("设备")
                SettingGroup {
                    SettingRow(
                        "主题",
                        icon = Icons.Outlined.Palette,
                        value = themeModeLabel(ui.settings.themeMode),
                    ) { showTheme = true }
                    SettingRow(
                        "存储位置",
                        icon = Icons.Outlined.SdStorage,
                        value = ui.storageLabel,
                    ) { showStorage = true }
                    SettingRow(
                        "录音参数",
                        icon = Icons.Outlined.Mic,
                        value = if (ui.settings.recordMode == "far_field") "远场 · ${ui.settings.recordSampleRate / 1000}kHz"
                        else "原始 · ${ui.settings.recordSampleRate / 1000}kHz",
                    ) { }
                }
            }

            // 无线
            item {
                SettingGroupTitle("无线连接")
                SettingGroup {
                    SettingRow(
                        "蓝牙 / BLE",
                        icon = Icons.Outlined.SettingsBluetooth,
                        value = "未连接",
                    ) { showBle = true }
                    SettingRow(
                        "固件版本",
                        icon = Icons.Outlined.Info,
                        value = ui.info?.version ?: "-",
                        showChevron = false,
                    ) { }
                }
            }

            // 关于
            item {
                SettingGroupTitle("其他")
                SettingGroup {
                    SettingRow(
                        "关于 Yinsu",
                        icon = Icons.Outlined.PhotoCamera,
                        value = "2.0.0",
                        showChevron = false,
                    ) { }
                }
            }
        }
    }

    if (showTheme) {
        ThemeSheet(
            settings = ui.settings,
            onDismiss = { showTheme = false },
            onMode = vm::setThemeMode,
            onColor = vm::setThemeColor,
            onVibrance = vm::setVibrance,
        )
    }

    if (showBle) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showBle = false },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            com.yinsu.app.ui.ble.BleScreen(onBack = { showBle = false })
        }
    }

    if (showStorage) {
        AlertDialog(
            onDismissRequest = { showStorage = false },
            title = { Text("存储位置") },
            text = {
                Column {
                    listOf("emmc" to "eMMC（机身存储）", "sd" to "SD 卡").forEach { (key, label) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    vm.setStorage(key)
                                    showStorage = false
                                }
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            if (ui.storageLabel.startsWith(if (key == "sd") "SD" else "eMMC")) {
                                Icon(
                                    Icons.Outlined.Check,
                                    null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showStorage = false }) { Text("关闭") }
            },
        )
    }
}

private fun themeModeLabel(mode: ThemeMode) = when (mode) {
    ThemeMode.System -> "跟随系统"
    ThemeMode.Light -> "浅色"
    ThemeMode.Dark -> "深色"
}

@Composable
private fun SettingGroupTitle(text: String) {
    Text(
        text,
        modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 7.dp),
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SettingGroup(content: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainer,
    ) {
        Column { content() }
    }
}

@Composable
private fun SettingRow(
    label: String,
    icon: ImageVector? = null,
    value: String? = null,
    showChevron: Boolean = true,
    onClick: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                icon,
                null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(13.dp))
        }
        Text(label, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
        if (value != null) {
            Text(value, fontSize = 12.sp, color = cs.outline)
            if (showChevron) Spacer(Modifier.width(4.dp))
        }
        if (showChevron) {
            Icon(
                Icons.Outlined.ChevronRight,
                null,
                tint = cs.outlineVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onMode: (ThemeMode) -> Unit,
    onColor: (String) -> Unit,
    onVibrance: (Vibrance) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = cs.background) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(
                "主题",
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(bottom = 16.dp),
            )

            Text("主题模式", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
            Spacer(Modifier.height(8.dp))
            ThemeMode.entries.forEach { mode ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onMode(mode) }
                        .padding(vertical = 12.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(themeModeLabel(mode), fontSize = 14.sp, modifier = Modifier.weight(1f))
                    if (settings.themeMode == mode) {
                        Icon(
                            Icons.Outlined.Check,
                            null,
                            tint = cs.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("主题色彩", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                ThemeColors.take(5).forEach { opt ->
                    val selected = settings.themeColor.equals(hexOf(opt.light), true)
                    ColorDot(opt.light, selected) { onColor(hexOf(opt.light)) }
                }
            }
            Spacer(Modifier.height(11.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                ThemeColors.drop(5).forEach { opt ->
                    val selected = settings.themeColor.equals(hexOf(opt.light), true)
                    ColorDot(opt.light, selected) { onColor(hexOf(opt.light)) }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("配色风格", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Vibrance.entries.forEach { v ->
                    FilterChip(
                        selected = settings.vibrance == v,
                        onClick = { onVibrance(v) },
                        label = { Text(if (v == Vibrance.Vibrant) "鲜明" else "柔和") },
                    )
                }
            }
            Spacer(Modifier.height(34.dp))
        }
    }
}

private fun hexOf(color: Color): String = "#%02X%02X%02X".format(
    (color.red * 255).toInt(),
    (color.green * 255).toInt(),
    (color.blue * 255).toInt(),
)

@Composable
private fun ColorDot(color: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(color)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                Icons.Outlined.Check,
                null,
                tint = if (color.red * 0.299f + color.green * 0.587f + color.blue * 0.114f > 0.6f)
                    Color.Black else Color.White,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}
