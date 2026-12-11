package com.yinsu.app.ui.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.local.LocalFileStore
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.model.FileEntry
import com.yinsu.app.domain.repository.ConnectionRepository
import com.yinsu.app.domain.repository.FileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

enum class FilesSource { Local, Remote }

data class LocalCrumb(val uri: String, val name: String)

data class LocalFilesState(
    val rootUri: String? = null,
    val sharedStorage: Boolean = false,
    val rootName: String = "",
    val crumbs: List<LocalCrumb> = emptyList(),
    val entries: List<FileEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val canWrite: Boolean = false,
) {
    val currentName: String get() = crumbs.lastOrNull()?.name ?: rootName
    fun currentUri(): Uri? = (crumbs.lastOrNull()?.uri ?: rootUri)?.let(Uri::parse)
}

data class RemoteFilesState(
    val path: String = "/",
    val entries: List<FileEntry> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

data class FileTransferState(
    val active: Boolean = false,
    val title: String = "",
    val fileName: String = "",
    val current: Long = 0,
    val total: Long = 0,
    val index: Int = 0,
    val count: Int = 0,
)

data class FilesUiState(
    val source: FilesSource = FilesSource.Remote,
    val local: LocalFilesState = LocalFilesState(),
    val remote: RemoteFilesState = RemoteFilesState(),
    val transfer: FileTransferState = FileTransferState(),
    val connected: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class FilesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val files: FileRepository,
    private val localStore: LocalFileStore,
    connection: ConnectionRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(FilesUiState())
    val ui: StateFlow<FilesUiState> = _ui.asStateFlow()
    private var localLoad: Job? = null

    init {
        viewModelScope.launch {
            connection.state.collect { st ->
                _ui.value = _ui.value.copy(connected = st.phase == ConnectionPhase.Connected)
            }
        }
        refreshLocal()
        loadRemote("/")
    }

    // ---------- 来源切换 ----------

    fun switchSource(source: FilesSource) {
        if (_ui.value.source == source) return
        _ui.value = _ui.value.copy(source = source)
        when (source) {
            FilesSource.Local -> refreshLocal()
            FilesSource.Remote -> loadRemote(_ui.value.remote.path)
        }
    }

    fun clearMessage() {
        _ui.value = _ui.value.copy(message = null)
    }

    // ---------- 远端 ----------

    fun loadRemote(path: String) {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                remote = _ui.value.remote.copy(path = path, loading = true, error = null),
            )
            runCatching { files.list(path) }
                .onSuccess { list ->
                    if (_ui.value.remote.path != path) return@onSuccess
                    _ui.value = _ui.value.copy(
                        remote = _ui.value.remote.copy(entries = list, loading = false),
                    )
                }
                .onFailure { e ->
                    if (_ui.value.remote.path != path) return@onFailure
                    _ui.value = _ui.value.copy(
                        remote = _ui.value.remote.copy(
                            loading = false,
                            error = e.message ?: "设备文件加载失败",
                        ),
                    )
                }
        }
    }

    fun remoteEnter(entry: FileEntry) {
        if (entry.isDir) loadRemote(entry.path)
    }

    fun remoteUp() {
        val cur = _ui.value.remote.path.trimEnd('/')
        if (cur.isEmpty() || cur == "/") return
        val parent = cur.substringBeforeLast('/').ifEmpty { "/" }
        loadRemote(parent)
    }

    fun remoteMkdir(rawName: String) {
        val name = validName(rawName) ?: return
        val remote = _ui.value.remote
        val finalName = uniqueName(name, remote.entries.map { it.name })
        viewModelScope.launch {
            runCatching { files.mkdir(remoteChild(remote.path, finalName)) }
                .onSuccess {
                    _ui.value = _ui.value.copy(message = "已新建文件夹「$finalName」")
                    loadRemote(remote.path)
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(message = "新建失败：${e.message ?: "未知错误"}")
                }
        }
    }

    fun remoteDelete(entry: FileEntry) {
        viewModelScope.launch {
            runCatching { files.delete(entry.path) }
                .onSuccess {
                    _ui.value = _ui.value.copy(message = "已删除「${entry.name}」")
                    loadRemote(_ui.value.remote.path)
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(message = "删除失败：${e.message ?: "未知错误"}")
                }
        }
    }

    fun remoteUpload(uris: List<Uri>) {
        if (uris.isEmpty() || !beginTransfer()) return
        val remote = _ui.value.remote
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            val existing = remote.entries.mapTo(mutableSetOf()) { it.name }
            uris.forEachIndexed { index, uri ->
                val (rawName, size) = pickerMeta(uri)
                val name = uniqueName(rawName, existing)
                _ui.value = _ui.value.copy(
                    transfer = FileTransferState(
                        active = true,
                        title = "正在上传到设备",
                        fileName = name,
                        total = size.coerceAtLeast(0),
                        index = index + 1,
                        count = uris.size,
                    ),
                )
                runCatching {
                    files.uploadStream(
                        dirPath = remote.path,
                        name = name,
                        size = contentLength(size),
                        open = { openPickerInput(uri) },
                        onProgress = { sent, total ->
                            _ui.value = _ui.value.copy(
                                transfer = _ui.value.transfer.copy(current = sent, total = total.coerceAtLeast(0)),
                            )
                        },
                    )
                }.onSuccess {
                    ok++
                    existing += name
                }.onFailure { fail++ }
            }
            _ui.value = _ui.value.copy(transfer = FileTransferState())
            _ui.value = _ui.value.copy(message = summary(ok, fail, "已上传", "个文件"))
            if (_ui.value.remote.path == remote.path) loadRemote(remote.path)
        }
    }

    fun downloadToLocal(entry: FileEntry) {
        if (!beginTransfer()) return
        val local = _ui.value.local
        val parent = local.currentUri()
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                transfer = FileTransferState(
                    active = true,
                    title = "正在下载到本机",
                    fileName = entry.name,
                    total = entry.size.coerceAtLeast(0),
                    index = 1,
                    count = 1,
                ),
            )
            if (parent != null && local.canWrite && localStore.canWriteTree()) {
                runCatching {
                    val existing = localStore.list(parent).mapTo(mutableSetOf()) { it.name }
                    val name = uniqueName(entry.name, existing)
                    val doc = localStore.createFile(parent, name, files.mimeForName(name))
                    try {
                        files.downloadTo(entry.path, localStore.openOutput(doc)) { received, total ->
                            _ui.value = _ui.value.copy(
                                transfer = _ui.value.transfer.copy(
                                    current = received,
                                    total = total.coerceAtLeast(0),
                                ),
                            )
                        }
                    } catch (e: Throwable) {
                        runCatching { localStore.delete(doc) }
                        throw e
                    }
                    refreshLocal()
                    name
                }.onSuccess { name ->
                    _ui.value = _ui.value.copy(message = "已保存「$name」到${local.currentName}")
                }.onFailure { e ->
                    _ui.value = _ui.value.copy(message = "下载失败：${e.message ?: "未知错误"}")
                }
            } else {
                runCatching {
                    files.download(entry.path) { received, total ->
                        _ui.value = _ui.value.copy(
                            transfer = _ui.value.transfer.copy(
                                current = received,
                                total = total.coerceAtLeast(0),
                            ),
                        )
                    }
                }.onSuccess {
                    val hint = when {
                        local.sharedStorage -> "手机存储仅供浏览，"
                        local.rootUri == null -> "未选择本地文件夹，"
                        else -> "本地文件夹无写入权限，"
                    }
                    _ui.value = _ui.value.copy(message = hint + "已下载到手机相册或下载目录")
                }.onFailure { e ->
                    _ui.value = _ui.value.copy(message = "下载失败：${e.message ?: "未知错误"}")
                }
            }
            _ui.value = _ui.value.copy(transfer = FileTransferState())
        }
    }

    // ---------- 本机 ----------

    fun onLocalTreePicked(uri: Uri) {
        viewModelScope.launch {
            val granted = withContext(Dispatchers.IO) { localStore.setTree(uri) }
            if (!granted) {
                _ui.value = _ui.value.copy(message = "无法获得该文件夹的访问权限")
                return@launch
            }
            _ui.value = _ui.value.copy(source = FilesSource.Local)
            syncLocalRoot(reset = true)
        }
    }

    fun clearLocalTree() {
        localStore.clearTree()
        syncLocalRoot(reset = true)
        _ui.value = _ui.value.copy(message = "已移除本地文件夹授权")
    }

    fun showSharedStorage() {
        if (localStore.hasSharedStorageAccess()) {
            localStore.preferSharedStorage()
            syncLocalRoot(reset = true)
        } else {
            refreshLocal()
        }
    }

    fun onStorageSettingsUnavailable() {
        _ui.value = _ui.value.copy(message = "无法打开所有文件访问设置，请选择本地文件夹")
    }

    fun refreshLocal() = syncLocalRoot(reset = false)

    private fun syncLocalRoot(reset: Boolean) {
        val shared = localStore.sharedRootUri()?.takeIf { localStore.prefersSharedStorage() }
        val root = shared ?: localStore.grantedRootUri()
        localLoad?.cancel()
        if (root == null) {
            _ui.value = _ui.value.copy(local = LocalFilesState())
            return
        }
        val local = _ui.value.local
        val sameRoot = local.rootUri == root.toString()
        val canWrite = shared == null && localStore.canWriteTree()
        val name = if (sameRoot) local.rootName else if (shared != null) "手机存储" else "本地文件夹"
        val stack = if (sameRoot && !reset && local.crumbs.isNotEmpty()) local.crumbs
            else listOf(LocalCrumb(root.toString(), name))
        _ui.value = _ui.value.copy(local = (if (sameRoot && !reset) local else LocalFilesState()).copy(
            rootUri = root.toString(), sharedStorage = shared != null,
            rootName = name, crumbs = stack, canWrite = canWrite,
        ))
        if (shared == null || _ui.value.source == FilesSource.Local) loadLocalInto(stack)
    }

    fun localEnter(entry: FileEntry) {
        if (!entry.isDir) return
        val local = _ui.value.local
        if (local.crumbs.isEmpty() || entry !in local.entries) return
        loadLocalInto(local.crumbs + LocalCrumb(entry.path, entry.name))
    }

    fun localUp() {
        val crumbs = _ui.value.local.crumbs
        if (crumbs.size > 1) loadLocalInto(crumbs.dropLast(1))
    }

    fun localJump(index: Int) {
        val crumbs = _ui.value.local.crumbs
        if (index in 0 until crumbs.lastIndex) loadLocalInto(crumbs.take(index + 1))
    }

    fun localMkdir(rawName: String) {
        val name = validName(rawName) ?: return
        if (!ensureLocalWritable()) return
        val local = _ui.value.local
        val parent = local.currentUri() ?: return
        val finalName = uniqueName(name, local.entries.map { it.name })
        viewModelScope.launch {
            runCatching { localStore.createFolder(parent, finalName) }
                .onSuccess {
                    _ui.value = _ui.value.copy(message = "已新建文件夹「$finalName」")
                    refreshLocal()
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(message = "新建失败：${e.message ?: "未知错误"}")
                }
        }
    }

    fun localDelete(entry: FileEntry) {
        if (!ensureLocalWritable() || entry !in _ui.value.local.entries) return
        viewModelScope.launch {
            val uri = Uri.parse(entry.path)
            runCatching { localStore.delete(uri) }
                .onSuccess {
                    _ui.value = _ui.value.copy(message = "已删除「${entry.name}」")
                    refreshLocal()
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(message = "删除失败：${e.message ?: "未知错误"}")
                }
        }
    }

    fun localImport(uris: List<Uri>) {
        if (uris.isEmpty() || !beginTransfer()) return
        if (!ensureLocalWritable()) return
        val local = _ui.value.local
        val parent = local.currentUri() ?: return
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            val existing = local.entries.mapTo(mutableSetOf()) { it.name }
            uris.forEachIndexed { index, uri ->
                val (rawName, size) = pickerMeta(uri)
                val name = uniqueName(rawName, existing)
                _ui.value = _ui.value.copy(
                    transfer = FileTransferState(
                        active = true,
                        title = "正在导入到本机",
                        fileName = name,
                        total = size.coerceAtLeast(0),
                        index = index + 1,
                        count = uris.size,
                    ),
                )
                var created: Uri? = null
                runCatching {
                    val doc = localStore.createFile(parent, name, files.mimeForName(name))
                    created = doc
                    withContext(Dispatchers.IO) {
                        openPickerInput(uri).use { input ->
                            localStore.openOutput(doc).use { output ->
                                copyWithProgress(input, output, size) { received, total ->
                                    _ui.value = _ui.value.copy(
                                        transfer = _ui.value.transfer.copy(
                                            current = received,
                                            total = total.coerceAtLeast(0),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }.onSuccess {
                    ok++
                    existing += name
                }.onFailure {
                    fail++
                    created?.let { doc -> runCatching { localStore.delete(doc) } }
                }
            }
            _ui.value = _ui.value.copy(transfer = FileTransferState())
            _ui.value = _ui.value.copy(message = summary(ok, fail, "已导入", "个文件"))
            refreshLocal()
        }
    }

    fun uploadLocalToRemote(entry: FileEntry) {
        if (entry.isDir || entry !in _ui.value.local.entries || !beginTransfer()) return
        val remote = _ui.value.remote
        val uri = runCatching { Uri.parse(entry.path) }.getOrNull() ?: return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                transfer = FileTransferState(
                    active = true,
                    title = "正在上传到设备",
                    fileName = entry.name,
                    total = entry.size.coerceAtLeast(0),
                    index = 1,
                    count = 1,
                ),
            )
            runCatching {
                val existing = files.list(remote.path).mapTo(mutableSetOf()) { it.name }
                val name = uniqueName(entry.name, existing)
                files.uploadStream(
                    dirPath = remote.path,
                    name = name,
                    size = contentLength(entry.size),
                    open = { localStore.openInput(uri) },
                    onProgress = { sent, total ->
                        _ui.value = _ui.value.copy(
                            transfer = _ui.value.transfer.copy(current = sent, total = total.coerceAtLeast(0)),
                        )
                    },
                )
                name
            }.onSuccess { name ->
                _ui.value = _ui.value.copy(message = "已上传「$name」到设备${remote.path}")
                if (_ui.value.remote.path == remote.path) loadRemote(remote.path)
            }.onFailure { e ->
                _ui.value = _ui.value.copy(message = "上传失败：${e.message ?: "未知错误"}")
            }
            _ui.value = _ui.value.copy(transfer = FileTransferState())
        }
    }

    // ---------- 内部 ----------

    private fun loadLocalInto(stack: List<LocalCrumb>) {
        localLoad?.cancel()
        val local = _ui.value.local
        val root = Uri.parse(stack.first().uri)
        val target = Uri.parse(stack.last().uri)
        _ui.value = _ui.value.copy(local = local.copy(
            crumbs = stack, loading = true, entries = emptyList(), error = null,
        ))
        localLoad = viewModelScope.launch {
            try {
                val name = localStore.rootName(root)
                val entries = localStore.list(target)
                val updatedCrumbs = listOf(stack.first().copy(name = name)) + stack.drop(1)
                _ui.value = _ui.value.copy(local = _ui.value.local.copy(
                    rootName = name, crumbs = updatedCrumbs, entries = entries, loading = false,
                ))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.value = _ui.value.copy(local = _ui.value.local.copy(
                    loading = false,
                    error = if (e is SecurityException) "本地存储授权已失效，请重新授权" else (e.message ?: "读取失败"),
                ))
            }
        }
    }

    private fun ensureLocalWritable(): Boolean {
        if (_ui.value.local.canWrite && localStore.canWriteTree()) return true
        _ui.value = _ui.value.copy(message = "当前本地文件夹没有写入权限，请重新选择")
        return false
    }

    private fun beginTransfer(): Boolean {
        if (_ui.value.transfer.active) {
            _ui.value = _ui.value.copy(message = "正在传输，请稍候")
            return false
        }
        return true
    }

    private fun validName(raw: String): String? {
        val name = raw.trim()
        return when {
            name.isEmpty() -> {
                _ui.value = _ui.value.copy(message = "请输入名称")
                null
            }
            name.contains('/') || name.contains('\\') -> {
                _ui.value = _ui.value.copy(message = "名称不能包含斜杠")
                null
            }
            else -> name
        }
    }

    private suspend fun pickerMeta(uri: Uri): Pair<String, Long> = withContext(Dispatchers.IO) {
        var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0) c.getString(nameCol)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
                }
            }
        }
        if (name.isBlank()) name = "文件"
        name.replace('/', '_').replace('\\', '_') to size
    }

    private fun openPickerInput(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取所选文件")

    private fun contentLength(size: Long): Long = if (size >= 0L) size else -1L

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val buf = ByteArray(64 * 1024)
        var received = 0L
        var last = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            received += n
            if (received - last > 512 * 1024) {
                last = received
                onProgress(received, total)
            }
        }
        output.flush()
        onProgress(received, total)
    }

    private fun summary(ok: Int, fail: Int, okPrefix: String, unit: String): String = buildString {
        if (ok > 0) append("$okPrefix $ok $unit")
        if (fail > 0) {
            if (isNotEmpty()) append("，")
            append("$fail 个失败")
        }
        if (isEmpty()) append("没有完成任何文件")
    }
}
