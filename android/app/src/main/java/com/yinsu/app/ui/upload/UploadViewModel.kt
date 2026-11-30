package com.yinsu.app.ui.upload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.domain.repository.FileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

data class UploadUiState(
    val active: Boolean = false,
    val currentFile: String = "",
    val index: Int = 0,
    val count: Int = 0,
    val sent: Long = 0,
    val total: Long = 0,
    val message: String? = null,
)

@HiltViewModel
class UploadViewModel @Inject constructor(
    private val files: FileRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(UploadUiState())
    val ui: StateFlow<UploadUiState> = _ui.asStateFlow()

    fun uploadUris(context: Context, uris: List<Uri>, destDir: String = "/photos") {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            uris.forEachIndexed { index, uri ->
                val (name, local) = withContext(Dispatchers.IO) { copyToCache(context, uri) }
                    ?: run { fail++; return@forEachIndexed }
                _ui.value = UploadUiState(
                    active = true,
                    currentFile = name,
                    index = index + 1,
                    count = uris.size,
                )
                runCatching {
                    files.upload(destDir, local) { sent, total ->
                        _ui.value = _ui.value.copy(sent = sent, total = total)
                    }
                }.onSuccess { ok++ }.onFailure { fail++ }
                local.delete()
            }
            _ui.value = UploadUiState(
                message = buildString {
                    if (ok > 0) append("$ok 个已上传")
                    if (fail > 0) append(if (ok > 0) "，" else "").append("$fail 个失败")
                },
            )
        }
    }

    fun clearMessage() {
        _ui.value = _ui.value.copy(message = null)
    }

    private fun copyToCache(context: Context, uri: Uri): Pair<String, File>? = runCatching {
        val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        } ?: "upload_${System.currentTimeMillis()}"
        val tmp = File(context.cacheDir, "upload_${System.currentTimeMillis()}_$name")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { out -> input.copyTo(out) }
        } ?: return null
        name to tmp
    }.getOrNull()
}

/**
 * 上传入口：弹出系统选择器选多张图片/视频，然后上传到板端根目录。
 */
@Composable
fun UploadLauncher(
    vm: UploadViewModel,
    onFilesPicked: () -> Unit,
    content: @Composable (launch: () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(50),
    ) { uris ->
        if (uris.isNotEmpty()) {
            vm.uploadUris(context, uris)
            onFilesPicked()
        }
    }
    content {
        runCatching { picker.launch(PickVisualMediaRequest()) }
    }
}

private fun PickVisualMediaRequest(): androidx.activity.result.PickVisualMediaRequest =
    androidx.activity.result.PickVisualMediaRequest(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo,
    )
