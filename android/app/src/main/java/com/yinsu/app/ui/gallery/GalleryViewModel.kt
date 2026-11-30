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
import kotlinx.coroutines.launch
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

data class GalleryUiState(
    val source: GallerySource = GallerySource.Local,
    val localItems: List<MediaItem> = emptyList(),
    val cloudItems: List<MediaItem> = emptyList(),
    val total: Int = 0,
    val loading: Boolean = false,
    val loadingLocal: Boolean = false,
    val localError: String? = null,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val selectMode: Boolean = false,
    val selected: Set<String> = emptySet(),
    val zoomTier: Int = 1, // Default to five columns; pinch-out can still switch to three.
    val transfer: TransferProgress = TransferProgress(),
    val hasMore: Boolean = true,
)

@HiltViewModel
class GalleryViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val media: MediaRepository,
    private val files: FileRepository,
    private val connection: ConnectionRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(GalleryUiState())
    val ui: StateFlow<GalleryUiState> = _ui.asStateFlow()

    private val _selectEvents = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val selectEvents: SharedFlow<String> = _selectEvents

    /** 待系统确认的本地批量删除请求，由图库界面启动确认框。 */
    private val _selectDeleteRequest = MutableStateFlow<IntentSender?>(null)
    val selectDeleteRequest: StateFlow<IntentSender?> = _selectDeleteRequest.asStateFlow()

    private var localLoad: kotlinx.coroutines.Job? = null
    private var localLoaded = false
    private var cloudPage = 0
    private val pageSize = 100

    val conn = connection.state

    init {
        viewModelScope.launch {
            connection.state.collect { st ->
                if (st.phase == ConnectionPhase.Connected) {
                    if (_ui.value.cloudItems.isEmpty() && !_ui.value.loading) loadCloud(silent = true)
                }
            }
        }
    }

    fun setZoomTier(tier: Int) {
        if (tier != _ui.value.zoomTier) {
            _ui.value = _ui.value.copy(zoomTier = tier.coerceAtLeast(0))
        }
    }

    fun switchSource(source: GallerySource) {
        if (source == _ui.value.source) return
        _ui.value = _ui.value.copy(source = source, selected = emptySet(), selectMode = false)
        when (source) {
            GallerySource.Local -> loadLocal(force = true)
            GallerySource.Cloud -> loadCloud()
        }
    }

    fun removeDeletedMedia(path: String) {
        val state = _ui.value
        val cloud = state.cloudItems.filterNot { it.path == path }
        _ui.value = state.copy(
            localItems = state.localItems.filterNot { it.path == path },
            cloudItems = cloud,
            total = (state.total - (state.cloudItems.size - cloud.size)).coerceAtLeast(0),
            selected = state.selected - path,
        )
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

    fun loadCloud(silent: Boolean = false) {
        if (_ui.value.loading) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                loading = true,
                error = if (silent) _ui.value.error else null,
            )
            cloudPage = 0
            runCatching { media.listCloud("all", 0, pageSize) }
                .onSuccess { (list, total) ->
                    _ui.value = _ui.value.copy(
                        cloudItems = list,
                        total = total,
                        loading = false,
                        error = null,
                        hasMore = list.size >= pageSize,
                    )
                }
                .onFailure { e ->
                    _ui.value = _ui.value.copy(loading = false, error = friendly(e))
                }
        }
    }

    fun loadMoreCloud() {
        val s = _ui.value
        if (s.source != GallerySource.Cloud || !s.hasMore || s.loading || s.loadingMore) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(loadingMore = true)
            cloudPage += 1
            runCatching { media.listCloud("all", cloudPage * pageSize, pageSize) }
                .onSuccess { (list, _) ->
                    val existing = _ui.value.cloudItems.map { it.path }.toSet()
                    val merged = _ui.value.cloudItems + list.filter { it.path !in existing }
                    _ui.value = _ui.value.copy(
                        cloudItems = merged,
                        loadingMore = false,
                        hasMore = list.size >= pageSize,
                    )
                }
                .onFailure {
                    cloudPage -= 1
                    _ui.value = _ui.value.copy(loadingMore = false)
                }
        }
    }

    fun refresh() {
        when (_ui.value.source) {
            GallerySource.Local -> loadLocal(force = true)
            GallerySource.Cloud -> loadCloud()
        }
    }

    /** 当前展示的列表 */
    val currentItems: List<MediaItem>
        get() = when (_ui.value.source) {
            GallerySource.Local -> _ui.value.localItems
            GallerySource.Cloud -> _ui.value.cloudItems
        }

    fun cloudThumbUrl(path: String, size: Int = 400): String = media.cloudThumb(path, size)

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
                        _ui.value = _ui.value.copy(
                            transfer = _ui.value.transfer.copy(current = received, total = total),
                        )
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
                refresh()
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
