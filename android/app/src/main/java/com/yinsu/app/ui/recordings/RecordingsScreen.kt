package com.yinsu.app.ui.recordings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.local.SettingsStore
import com.yinsu.app.data.remote.dto.RecordStatusDto
import com.yinsu.app.domain.model.RecordingItem
import com.yinsu.app.domain.repository.FileRepository
import com.yinsu.app.domain.repository.RecordRepository
import com.yinsu.app.ui.theme.onPrimaryFor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

data class RecordingsUiState(
    val recording: Boolean = false,
    val elapsedMs: Long = 0,
    val farFieldReady: Boolean = false,
    val mode: String = "far_field",
    val items: List<RecordingItem> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val busy: Boolean = false,
)

@HiltViewModel
class RecordingsViewModel @Inject constructor(
    private val record: RecordRepository,
    private val files: FileRepository,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _ui = MutableStateFlow(RecordingsUiState())
    val ui: StateFlow<RecordingsUiState> = _ui.asStateFlow()

    init {
        refresh()
        viewModelScope.launch {
            while (isActive) {
                pollStatus()
                delay(1_000)
            }
        }
    }

    private suspend fun pollStatus() {
        val st: RecordStatusDto? = record.status()
        if (st != null) {
            _ui.value = _ui.value.copy(
                recording = st.recording,
                elapsedMs = st.elapsedMs,
                farFieldReady = st.farFieldReady,
                mode = st.mode.ifEmpty { _ui.value.mode },
            )
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(loading = true)
            runCatching { files.recordings() }
                .onSuccess { _ui.value = _ui.value.copy(items = it, loading = false, error = null) }
                .onFailure {
                    _ui.value = _ui.value.copy(
                        loading = false,
                        error = it.message ?: "加载失败",
                    )
                }
        }
    }

    fun toggleRecording() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, error = null)
            if (_ui.value.recording) {
                record.stop()
                    .onSuccess { _ui.value = _ui.value.copy(recording = false) }
                    .onFailure { e ->
                        _ui.value = _ui.value.copy(error = e.message ?: "停止失败")
                    }
                delay(500)
                refresh()
            } else {
                val s = settings.current()
                record.start(
                    mode = s.recordMode,
                    sampleRate = s.recordSampleRate,
                    beamforming = true,
                    denoise = true,
                    doa = true,
                ).onSuccess { resp ->
                    val err = resp["error"]
                    if (err != null) {
                        _ui.value = _ui.value.copy(error = err)
                    } else {
                        _ui.value = _ui.value.copy(recording = true)
                    }
                }.onFailure { e ->
                    _ui.value = _ui.value.copy(error = e.message ?: "录音启动失败")
                }
            }
            _ui.value = _ui.value.copy(busy = false)
        }
    }

    fun download(item: RecordingItem) {
        viewModelScope.launch {
            runCatching { files.download(item.path) }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(error = e.message ?: "下载失败")
                }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingsScreen(vm: RecordingsViewModel = hiltViewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme

    Scaffold(
        containerColor = cs.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "录音",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = (-0.2).sp,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad)) {
            // 录音卡片
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = RoundedCornerShape(20.dp),
                color = if (ui.recording) cs.primaryContainer else cs.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (ui.recording) cs.error else cs.outline),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (ui.recording) "录音中" else "准备就绪",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (ui.recording) cs.error else cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            formatElapsed(ui.elapsedMs),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Light,
                            letterSpacing = (-0.5).sp,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        buildString {
                            append(if (ui.mode == "far_field") "远场" else "原始")
                            if (ui.mode == "far_field" && ui.farFieldReady) {
                                append(" · 波束成形 · 降噪 · DOA")
                            }
                            if (!ui.farFieldReady && ui.mode == "far_field") {
                                append(" · 处理器未就绪")
                            }
                        },
                        fontSize = 11.5.sp,
                        color = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = vm::toggleRecording,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        enabled = !ui.busy,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (ui.recording) cs.error else cs.primary,
                            contentColor = if (ui.recording) cs.onError else onPrimaryFor(cs.primary),
                        ),
                    ) {
                        Icon(
                            if (ui.recording) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                            null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (ui.recording) "停止录音" else "开始录音",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            if (ui.error != null) {
                Text(
                    ui.error!!,
                    color = cs.error,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }

            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "录音文件",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (ui.items.isNotEmpty()) {
                    Text("${ui.items.size} 项", fontSize = 11.5.sp, color = cs.outline)
                }
            }

            when {
                ui.loading -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }

                ui.items.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Outlined.Mic,
                            null,
                            tint = cs.outline,
                            modifier = Modifier.size(40.dp),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text("暂无录音", color = cs.outline, fontSize = 13.sp)
                    }
                }

                else -> LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp)) {
                    items(ui.items, key = { it.path }) { item ->
                        RecordingRow(item) { vm.download(item) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingRow(item: RecordingItem, onDownload: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(cs.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.PlayArrow,
                null,
                tint = cs.primary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                com.yinsu.app.ui.components.formatBytes(item.size, 0),
                fontSize = 11.sp,
                color = cs.outline,
            )
        }
        IconButton(onClick = onDownload) {
            Icon(
                Icons.Outlined.Download,
                "下载",
                tint = cs.primary,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val total = ms / 1000
    return "%02d:%02d".format(total / 60, total % 60)
}
