package com.yinsu.app.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yinsu.app.domain.model.FileEntry
import com.yinsu.app.domain.repository.FileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class FilesUiState(
    val path: String = "/",
    val entries: List<FileEntry> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

@HiltViewModel
class FilesViewModel @Inject constructor(
    private val repo: FileRepository,
) : ViewModel() {
    private val _ui = MutableStateFlow(FilesUiState())
    val ui: StateFlow<FilesUiState> = _ui.asStateFlow()

    init {
        load("/")
    }

    fun load(path: String) {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(path = path, loading = true, error = null)
            runCatching { repo.list(path) }
                .onSuccess { _ui.value = _ui.value.copy(entries = it, loading = false) }
                .onFailure {
                    _ui.value = _ui.value.copy(
                        loading = false,
                        error = it.message ?: "加载失败",
                    )
                }
        }
    }

    fun enter(entry: FileEntry) {
        if (entry.isDir) load(entry.path)
    }

    fun up() {
        val cur = _ui.value.path.trimEnd('/')
        if (cur.isEmpty() || cur == "/") return
        val parent = cur.substringBeforeLast('/').ifEmpty { "/" }
        load(parent)
    }
}

private fun iconFor(entry: FileEntry): Pair<androidx.compose.ui.graphics.vector.ImageVector, Color> {
    val n = entry.name.lowercase()
    return when {
        entry.isDir -> Icons.Outlined.Folder to Color(0xFFEF6C00)
        n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF1565C0)
        n.endsWith(".mp4") || n.endsWith(".mov") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF5E35B1)
        n.endsWith(".wav") || n.endsWith(".mp3") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFFC2185B)
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF2E7D32)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(vm: FilesViewModel = hiltViewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme

    Scaffold(
        containerColor = cs.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "文件",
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
            // 面包屑
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (ui.path != "/") {
                    IconButton(
                        onClick = vm::up,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.Outlined.ArrowBack,
                            "返回上级",
                            modifier = Modifier.size(18.dp),
                            tint = cs.primary,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    ui.path,
                    fontSize = 12.sp,
                    color = cs.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            when {
                ui.loading -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }

                ui.error != null -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(ui.error!!, color = cs.error, fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        TextButton(onClick = { vm.load(ui.path) }) { Text("重试") }
                    }
                }

                ui.entries.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("此目录为空", color = cs.outline, fontSize = 13.sp)
                }

                else -> LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    items(ui.entries, key = { it.path }) { entry ->
                        FileRow(entry) { vm.enter(entry) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRow(entry: FileEntry, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val (icon, tint) = iconFor(entry)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!entry.isDir) {
                Text(
                    com.yinsu.app.ui.components.formatBytes(entry.size, 0),
                    fontSize = 11.sp,
                    color = cs.outline,
                )
            }
        }
        if (entry.isDir) {
            Icon(
                Icons.Outlined.ChevronRight,
                null,
                tint = cs.outlineVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
