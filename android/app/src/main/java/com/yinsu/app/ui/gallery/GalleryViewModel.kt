package com.yinsu.app.ui.gallery

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.remote.ApiAuthException
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.ConnectionRepository
import com.yinsu.app.domain.repository.FileRepository
import com.yinsu.app.domain.repository.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import android.content.IntentSender
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

data class TransferProgress(
    val active: Boolean = false,
    val title: String = "",
    val fileName: String = "",
    val current: Long = 0,
    val total: Long = 0,
    val index: Int = 0,
    val count: Int = 0,
)

/** 0=本地，1=云端 */
enum class GallerySource { Local, Cloud }

internal data class GalleryUiState(
    val source: GallerySource = GallerySource.Local,
    val localItems: List<MediaItem> = emptyList(),
    val cloud: CloudGalleryPaging = CloudGalleryPaging(),
    val loadingLocal: Boolean = false,
    val localError: String? = null,
    val selectMode: Boolean = false,
    val selected: Set<String> = emptySet(),
    val zoom: GalleryZoomSelection = GalleryZoomSelection(),
    val transfer: TransferProgress = TransferProgress(),
)

@HiltViewModel
class GalleryViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val media: MediaRepository,
    private val files: FileRepository,
    private val connection: ConnectionRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(GalleryUiState())
    internal val ui: StateFlow<GalleryUiState> = _ui.asStateFlow()

    private val _selectEvents = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val selectEvents: SharedFlow<String> = _selectEvents

    /** 待系统确认的本地批量删除请求，由图库界面启动确认框。 */
    private val _selectDeleteRequest = MutableStateFlow<IntentSender?>(null)
    val selectDeleteRequest: StateFlow<IntentSender?> = _selectDeleteRequest.asStateFlow()

    private var localLoad: Job? = null
    private var localLoaded = false
    private var cloudJob: Job? = null
    private var cloudProbe: Job? = null
    private var cloudBase = connection.state.value.baseUrl
    private var pendingRefresh = false

    val conn = connection.state

    init {
        viewModelScope.launch {
            var previousPhase = ConnectionPhase.Idle
            connection.state.collect { st ->
                syncCloudBase(st.baseUrl)
                if (st.phase == ConnectionPhase.Connected) {
                    maybeLoadCloud(recovered = previousPhase != ConnectionPhase.Connected)
                }
                previousPhase = st.phase
            }
        }
    }

    fun setZoomTier(landscape: Boolean, tier: Int) {
        _ui.update { state -> state.copy(zoom = state.zoom.withTier(landscape, tier)) }
    }

    fun switchSource(source: GallerySource) {
        if (source == _ui.value.source) return
        _ui.value = _ui.value.copy(source = source, selected = emptySet(), selectMode = false)
        if (source == GallerySource.Local) loadLocal(force = true)
        // The cloud lifecycle effect rechecks the connection on tab entry and on resume.
    }

    fun removeDeletedMedia(path: String) {
        val wasCloudItem = _ui.value.cloud.items.any { it.path == path }
        _ui.update { state ->
            state.copy(
                localItems = state.localItems.filterNot { it.path == path },
                cloud = state.cloud.remove(path),
                selected = state.selected - path,
            )
        }
        // Deletion still uses stock; rebuild the companion index before continuing its offset chain.
        if (wasCloudItem) requestCloudRefresh(afterMutation = true)
    }

    /**
     * 本地列表。进入本地图库、权限变化、回到前台时都会同步一次。
     * 查询结果与当前列表相同时不替换列表对象，网格不会因此重排。
     */
    fun loadLocal(force: Boolean = false) {
        if (localLoad?.isActive == true) return
        if (!force && localLoaded) return
        localLoad = viewModelScope.launch {
            _ui.value = _ui.value.copy(loadingLocal = true, localError = null)
            runCatching { media.listLocal() }
                .onSuccess { list ->
                    localLoaded = true
                    val cur = _ui.value
                    // 列表没变时只清 loading，保持原状态对象，避免网格重排。
                    if (list == cur.localItems) {
                        _ui.value = cur.copy(loadingLocal = false)
                        return@onSuccess
                    }
                    val paths = list.mapTo(HashSet(list.size)) { it.path }
                    _ui.value = cur.copy(
                        localItems = list,
                        loadingLocal = false,
                        selected = cur.selected.intersect(paths),
                    )
                }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    localLoaded = false
                    _ui.value = _ui.value.copy(loadingLocal = false, localError = friendly(e))
                }
        }
    }

    fun onCloudVisible() {
        if (_ui.value.source != GallerySource.Cloud) return
        connection.startProbe()
        when (conn.value.phase) {
            ConnectionPhase.Connected -> maybeLoadCloud()
            ConnectionPhase.Disconnected, ConnectionPhase.Idle -> if (cloudProbe?.isActive != true) {
                cloudProbe = viewModelScope.launch { connection.probeOnce() }
            }
            ConnectionPhase.Probing -> Unit
        }
    }

    fun reconnectCloud() = startCloudLoad(CloudGalleryLoad.First, checkConnection = true)

    private fun maybeLoadCloud(recovered: Boolean = false) {
        syncCloudBase(conn.value.baseUrl)
        val current = _ui.value
        if (conn.value.phase == ConnectionPhase.Connected && current.source == GallerySource.Cloud &&
            current.cloud.endpoint == null && (current.cloud.firstError == null ||
                (recovered && current.cloud.firstError.offline))
        ) startCloudLoad(CloudGalleryLoad.First)
    }

    private fun syncCloudBase(base: String) {
        if (cloudBase == base) return
        cloudBase = base
        pendingRefresh = false
        cloudJob?.cancel()
        _ui.update { state ->
            if (state.source == GallerySource.Cloud) {
                state.copy(cloud = CloudGalleryPaging(), selected = emptySet(), selectMode = false)
            } else state.copy(cloud = CloudGalleryPaging())
        }
    }

    private fun startCloudLoad(
        load: CloudGalleryLoad,
        refresh: Boolean = false,
        retry: Boolean = false,
        checkConnection: Boolean = false,
    ) {
        val base = conn.value.baseUrl
        syncCloudBase(base)
        val current = _ui.value
        if (current.source != GallerySource.Cloud) return
        if (!checkConnection && conn.value.phase != ConnectionPhase.Connected) return
        val started = current.cloud.begin(load, retry) ?: return
        _ui.update { it.copy(cloud = started) }
        cloudJob = viewModelScope.launch {
            try {
                if (checkConnection && conn.value.phase != ConnectionPhase.Connected) {
                    connection.startProbe()
                    connection.probeOnce()
                }
                if (base != conn.value.baseUrl) return@launch
                if (conn.value.phase != ConnectionPhase.Connected) {
                    updateCloudFailure(base, CloudGalleryFailure.Offline)
                    return@launch
                }
                val append = load == CloudGalleryLoad.Append
                val page = media.listCloud(
                    baseUrl = base,
                    offset = if (append) started.nextOffset else 0,
                    refresh = refresh,
                    endpoint = if (append) started.endpoint else null,
                )
                if (base != conn.value.baseUrl) return@launch
                _ui.update { state ->
                    val updated = state.cloud.succeed(page)
                    state.copy(
                        cloud = updated,
                        selected = if (!append && state.source == GallerySource.Cloud) {
                            state.selected.intersect(updated.items.mapTo(HashSet()) { it.path })
                        } else state.selected,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = when {
                    e is ApiAuthException -> CloudGalleryFailure(friendly(e))
                    conn.value.phase == ConnectionPhase.Disconnected || e is NoRouteToHostException ||
                        e is UnknownHostException -> CloudGalleryFailure.Offline
                    e is InterruptedIOException -> CloudGalleryFailure("连接超时，请重试")
                    else -> CloudGalleryFailure(friendly(e))
                }
                updateCloudFailure(base, failure)
            } finally {
                if (base == conn.value.baseUrl && pendingRefresh) {
                    pendingRefresh = false
                    requestCloudRefresh()
                }
            }
        }
    }

    private fun updateCloudFailure(base: String, failure: CloudGalleryFailure) {
        if (base == conn.value.baseUrl) _ui.update { it.copy(cloud = it.cloud.fail(failure)) }
    }

    fun loadMoreCloud() = startCloudLoad(CloudGalleryLoad.Append)

    fun retryMoreCloud() = startCloudLoad(CloudGalleryLoad.Append, retry = true, checkConnection = true)

    private fun requestCloudRefresh(afterMutation: Boolean = false) {
        when (_ui.value.cloud.loading) {
            CloudGalleryLoad.Append -> pendingRefresh = true
            CloudGalleryLoad.First -> if (afterMutation) pendingRefresh = true
            null -> startCloudLoad(CloudGalleryLoad.First, refresh = true, checkConnection = true)
        }
    }

    fun refresh() = refreshSource(afterMutation = false)

    fun refreshAfterMutation() = refreshSource(afterMutation = true)

    private fun refreshSource(afterMutation: Boolean) {
        when (_ui.value.source) {
            GallerySource.Local -> loadLocal(force = true)
            GallerySource.Cloud -> requestCloudRefresh(afterMutation)
        }
    }

    /** 当前展示的列表 */
    val currentItems: List<MediaItem>
        get() = when (_ui.value.source) {
            GallerySource.Local -> _ui.value.localItems
            GallerySource.Cloud -> _ui.value.cloud.items
        }

    fun cloudThumbUrl(item: MediaItem, size: Int = 400): String = media.cloudThumb(item, size)

    // ---------- 多选 ----------

    fun enterSelect(path: String? = null) {
        val already = _ui.value.selectMode
        _ui.value = _ui.value.copy(
            selectMode = true,
            // 已在选择模式时不重置已有选择：长按另一张只是追加它。
            selected = if (already) {
                _ui.value.selected + (path?.let(::setOf) ?: emptySet())
            } else {
                path?.let(::setOf) ?: emptySet()
            },
        )
    }

    fun toggleSelect(path: String) {
        val sel = _ui.value.selected.toMutableSet()
        if (!sel.add(path)) sel.remove(path)
        _ui.value = _ui.value.copy(selected = sel)
    }

    fun exitSelect() {
        _ui.value = _ui.value.copy(selectMode = false, selected = emptySet())
    }

    fun selectAll() {
        _ui.value = _ui.value.copy(selected = currentItems.map { it.path }.toSet())
    }

    /** 长按并拖动：把起点照片到当前手指下照片之间的连续区间全部选中。 */
    fun dragSelect(anchorPath: String, currentPath: String) {
        val paths = currentItems
        val lo = paths.indexOfFirst { it.path == anchorPath }
        val hi = paths.indexOfFirst { it.path == currentPath }
        if (lo < 0 || hi < 0) return
        val sel = _ui.value.selected.toMutableSet()
        val a = minOf(lo, hi)
        val b = maxOf(lo, hi)
        for (i in a..b) sel += paths[i].path
        _ui.value = _ui.value.copy(selected = sel)
    }

    // ---------- 下载（仅云端） ----------

    fun downloadSelected() {
        val targets = currentItems.filter { it.path in _ui.value.selected && !it.path.startsWith("content://") }
        downloadItems(targets)
    }

    fun downloadOne(item: MediaItem) = downloadItems(listOf(item))

    private fun downloadItems(items: List<MediaItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            items.forEachIndexed { i, item ->
                _ui.value = _ui.value.copy(
                    transfer = TransferProgress(
                        active = true,
                        title = "正在保存到相册",
                        fileName = item.name,
                        index = i + 1,
                        count = items.size,
                    ),
                )
                runCatching {
                    files.download(item.path) { received, total ->
                        _ui.update { it.copy(transfer = it.transfer.copy(current = received, total = total)) }
                    }
                }.onSuccess { ok++ }.onFailure { fail++ }
            }
            _ui.value = _ui.value.copy(transfer = TransferProgress())
            lastMessage = buildString {
                if (ok > 0) append("$ok 个已保存")
                if (fail > 0) append(if (ok > 0) "，" else "").append("$fail 个失败")
            }
            if (ok > 0) exitSelect()
        }
    }

    var lastMessage: String? = null
        private set

    fun clearMessage() {
        lastMessage = null
    }

    // ---------- 删除 ----------

    fun shareSelected(context: Context) {
        val targets = currentItems.filter { it.path in _ui.value.selected && it.path.startsWith("content://") }
        if (targets.isEmpty()) return
        val streams = ArrayList(targets.map { Uri.parse(it.path) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = when {
                targets.all { it.isVideo } -> "video/*"
                targets.none { it.isVideo } -> "image/*"
                else -> "*/*"
            }
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(Intent.createChooser(send, null)) }
            .onFailure { _selectEvents.tryEmit("无法分享所选内容") }
    }

    /** 批量收藏本地照片，与查看器使用同一个收藏记录。 */
    fun favoriteSelected() {
        val targets = currentItems.filter { it.path in _ui.value.selected && it.path.startsWith("content://") }
        if (targets.isEmpty()) return
        val prefs = appContext.getSharedPreferences("viewer_favorites", Context.MODE_PRIVATE)
        targets.forEach { prefs.edit().putBoolean(it.path, true).apply() }
        exitSelect()
        _selectEvents.tryEmit("已收藏 ${targets.size} 张")
    }

    fun createSelected() {
        _selectEvents.tryEmit("创作功能还在开发中")
    }

    fun deleteSelected() {
        val targets = currentItems.filter { it.path in _ui.value.selected }
        if (targets.isEmpty()) return
        val local = targets.filter { it.path.startsWith("content://") }
        val remote = targets.filterNot { it.path.startsWith("content://") }
        viewModelScope.launch {
            if (remote.isNotEmpty()) {
                var ok = 0
                remote.forEach { item -> if (runCatching { files.delete(item.path) }.isSuccess) ok++ }
                val failed = remote.size - ok
                exitSelect()
                _selectEvents.tryEmit(
                    if (failed == 0) "已删除 ${remote.size} 项" else "已删除 $ok 项，$failed 项失败",
                )
                refreshAfterMutation()
                return@launch
            }
            if (local.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
                val uris = local.map { Uri.parse(it.path) }
                val request = runCatching {
                    MediaStore.createDeleteRequest(appContext.contentResolver, uris)
                }.getOrNull()
                if (request != null) {
                    _selectDeleteRequest.value = request.intentSender
                    return@launch
                }
            }
            _selectEvents.tryEmit("系统不支持批量删除手机照片")
        }
    }

    /** 系统批量删除确认框结束：confirmed 表示用户点了允许。 */
    fun selectDeleteCompleted(confirmed: Boolean) {
        val count = _ui.value.selected.size
        _selectDeleteRequest.value = null
        if (!confirmed) return
        exitSelect()
        if (_ui.value.source == GallerySource.Local) loadLocal(force = true)
        _selectEvents.tryEmit("已删除 $count 项")
    }

    private fun friendly(e: Throwable): String = when {
        e is ApiAuthException -> "认证失效，请重新配对"
        e.message?.contains("Failed to connect") == true -> "无法连接设备，请检查热点"
        e.message?.contains("timeout", true) == true -> "连接超时，请重试"
        e.message?.contains("Unable to resolve host") == true -> "设备地址无法解析，请检查热点"
        else -> e.message ?: "加载失败"
    }
}
