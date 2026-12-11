package com.yinsu.app.ui.search

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.yinsu.app.data.remote.ApiAuthException
import com.yinsu.app.data.remote.ApiException
import com.yinsu.app.data.remote.DevicePhoto
import com.yinsu.app.data.remote.DeviceSceneSession
import com.yinsu.app.data.remote.DeviceScenesApi
import com.yinsu.app.data.remote.DeviceSearchAlbum
import com.yinsu.app.data.remote.DeviceSearchSnapshot
import com.yinsu.app.data.remote.isDevicePhotoPath
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.repository.ConnectionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.net.ConnectException
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl

@HiltViewModel
internal class DeviceSceneViewModel @Inject constructor(
    val api: DeviceScenesApi,
    connection: ConnectionRepository,
) : ViewModel() {
    val connectionState = connection.state
}

private const val deviceSearchHint = "搜索人物、地点、时间、分类…"
private const val metadataRefreshMillis = 1_500L

@Composable
internal fun DeviceSceneScreen(onClose: () -> Unit, vm: DeviceSceneViewModel = hiltViewModel()) {
    val connection by vm.connectionState.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        if (connection.phase == ConnectionPhase.Idle || connection.phase == ConnectionPhase.Disconnected) {
            Column(Modifier.weight(1f)) {
                SearchHomeTitle()
                SceneMessage("设备未连接，请连接设备后再试")
            }
            PhotoSearchBar("", deviceSearchHint, {}, {}, onClose, enabled = false, cancelEnabled = true)
        } else {
            // Clear search results and cancel in-flight requests if the device changes or disconnects.
            key(connection.baseUrl) { ConnectedDeviceSearch(vm.api, connection.baseUrl, onClose) }
        }
    }
}

// Keep the same ordering and layouts as the local search home, even when a group has no data.
internal enum class DeviceSearchKind(val wire: String, val title: String, val unit: String, val columns: Int) {
    People("people", "人物", "位", 4),
    Scenes("scenes", "智能分类", "类", 3),
    Places("places", "地点", "处", 2),
    Times("times", "时间", "组", 2),
}

internal data class DeviceSearchGroup(
    val kind: DeviceSearchKind,
    val title: String,
    val unit: String,
    val albums: List<DeviceSearchAlbum>,
    val emptyHint: String,
)

internal fun deviceSearchGroups(snapshot: DeviceSearchSnapshot): List<DeviceSearchGroup> {
    val byKind = snapshot.overview.sections.associateBy { it.kind }
    return DeviceSearchKind.entries.map { kind ->
        val section = byKind[kind.wire]
        val emptyHint = when {
            snapshot.legacyScenesOnly && kind != DeviceSearchKind.Scenes -> "当前固件仅支持智能分类，升级后可查看${kind.title}"
            kind == DeviceSearchKind.People -> "暂无已识别的人物"
            kind == DeviceSearchKind.Scenes -> "暂无可浏览的智能分类"
            kind == DeviceSearchKind.Places && snapshot.overview.metadataPending -> "正在整理照片地点，稍后显示"
            kind == DeviceSearchKind.Times && snapshot.overview.metadataPending -> "正在整理照片时间，稍后显示"
            kind == DeviceSearchKind.Places -> "暂无带地点信息的照片"
            else -> "暂无可按时间浏览的照片"
        }
        DeviceSearchGroup(kind, section?.title ?: kind.title, section?.unit ?: kind.unit, section?.albums.orEmpty(), emptyHint)
    }
}

internal fun matchingDeviceAlbums(groups: List<DeviceSearchGroup>, query: String): List<DeviceSearchGroup> {
    val keyword = query.trim()
    if (keyword.isEmpty()) return groups
    return groups.mapNotNull { group ->
        val matches = group.albums.filter { album ->
            album.title.contains(keyword, ignoreCase = true) || album.aliases.any { it.contains(keyword, ignoreCase = true) }
        }
        if (matches.isEmpty()) null else group.copy(albums = matches)
    }
}

@Composable
private fun ColumnScope.ConnectedDeviceSearch(api: DeviceScenesApi, baseUrl: String, onClose: () -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun dismissKeyboard() { keyboard?.hide(); focus.clearFocus() }

    // Private album IDs, photo paths, and queries only live while this device search is open.
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    var overview by remember { mutableStateOf<DeviceSearchKind?>(null) }
    var preview by remember { mutableStateOf<DevicePhoto?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf<DeviceSearchSnapshot?>(null) }
    var session by remember { mutableStateOf<DeviceSceneSession?>(null) }
    val coverRequests = remember { Semaphore(3) }
    val homeScroll = rememberScrollState()
    val overviewScroll = key(overview) { rememberLazyGridState() }
    val queryScroll = key(query.trim()) { rememberLazyGridState() }

    LaunchedEffect(api, baseUrl, reload) {
        failure = null
        val paired = api.session(baseUrl)
        session = paired
        if (paired == null) {
            failure = "请先与设备配对"
            return@LaunchedEffect
        }
        val initial = try { api.initialSearch(paired) } catch (error: IOException) {
            failure = sceneError(error)
            return@LaunchedEffect
        }
        snapshot = initial
        // Cold metadata extraction happens on the device. Render the available sections immediately
        // and leave them usable even if a background poll fails.
        var latest = initial.overview
        var attempts = 0
        while (latest.metadataPending && attempts++ < 90) {
            delay(metadataRefreshMillis)
            latest = try { api.search(paired) } catch (error: IOException) {
                if (error is ApiAuthException || (error is ApiException && error.code == 404)) break
                continue
            }
            snapshot = initial.copy(overview = latest)
        }
    }

    val board = snapshot
    val paired = session
    val groups = remember(board) { board?.let(::deviceSearchGroups).orEmpty() }
    val matches = remember(groups, query) { matchingDeviceAlbums(groups, query) }
    val selectedGroup = selected?.let { id -> groups.firstOrNull { group -> group.albums.any { it.id == id } } }
    val selectedAlbum = selectedGroup?.albums?.firstOrNull { it.id == selected }
    val overviewGroup = groups.firstOrNull { it.kind == overview }
    val querying = query.isNotBlank()
    fun back() {
        dismissKeyboard()
        when {
            preview != null -> preview = null
            selected != null -> selected = null
            overview != null -> overview = null
            querying -> query = ""
        }
    }
    BackHandler(enabled = preview != null || selected != null || overview != null || querying) { back() }
    LaunchedEffect(selected, selectedAlbum, board) {
        if (selected != null && selectedAlbum == null && board?.overview?.metadataPending == false) {
            preview = null
            selected = null
        }
    }

    val openAlbum: (DeviceSearchAlbum) -> Unit = { dismissKeyboard(); selected = it.id }
    val touch = remember { MutableInteractionSource() }
    Box(Modifier.weight(1f).fillMaxWidth().clickable(interactionSource = touch, indication = null) {
        dismissKeyboard()
    }) {
        if (board == null || paired == null) {
            Column(Modifier.fillMaxSize()) {
                SearchHomeTitle()
                val error = failure
                if (error == null) SceneSpinner() else SceneMessage(error) { reload++ }
            }
        } else {
            val legacy = board.legacyScenesOnly
            val card: @Composable (DeviceSearchKind, DeviceSearchAlbum, Modifier) -> Unit = { kind, album, modifier ->
                DeviceAlbumCard(api, paired, legacy, kind, album, coverRequests, modifier) { openAlbum(album) }
            }
            when {
                selectedGroup != null && selectedAlbum != null -> key(selectedAlbum.id) {
                    Column(Modifier.fillMaxSize()) {
                        val title = if (selectedGroup.kind == DeviceSearchKind.People) "人物 · ${selectedAlbum.title}" else selectedAlbum.title
                        ScenePhotos(api, paired, selectedAlbum.id, title, legacy, preview,
                            onBack = { back() }, onPreview = { dismissKeyboard(); preview = it })
                    }
                }
                overviewGroup != null -> Column(Modifier.fillMaxSize()) {
                    ScenePageHeader(overviewGroup.title, onBack = { back() })
                    if (overviewGroup.albums.isEmpty()) SceneMessage(overviewGroup.emptyHint)
                    else DeviceAlbumGrid(listOf(overviewGroup), overviewScroll, showGroupTitles = false, card = card)
                }
                querying -> Column(Modifier.fillMaxSize()) {
                    ScenePageHeader("搜索结果", onBack = { back() })
                    when {
                        matches.isNotEmpty() -> DeviceAlbumGrid(matches, queryScroll, showGroupTitles = true, card = card)
                        legacy -> SceneMessage("没有匹配的智能分类；当前固件仅支持智能分类")
                        board.overview.metadataPending -> SceneMessage("暂无匹配的相册，照片地点和时间仍在整理")
                        else -> SceneMessage("没有找到匹配的相册")
                    }
                }
                else -> DeviceSearchHome(groups, homeScroll, onAll = { dismissKeyboard(); overview = it }, card = card)
            }
        }
    }
    if (preview == null) {
        PhotoSearchBar(
            query = query,
            placeholder = if (board?.legacyScenesOnly == true) "搜索智能分类…" else deviceSearchHint,
            onQueryChange = { query = it; selected = null; overview = null },
            onSearch = ::dismissKeyboard,
            onClose = { dismissKeyboard(); onClose() },
            enabled = board != null && paired != null,
            cancelEnabled = true,
        )
    }
}

@Composable
private fun DeviceSearchHome(
    groups: List<DeviceSearchGroup>,
    scroll: ScrollState,
    onAll: (DeviceSearchKind) -> Unit,
    card: @Composable (DeviceSearchKind, DeviceSearchAlbum, Modifier) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
        SearchHomeTitle()
        groups.forEach { group -> key(group.kind) {
            SearchSectionHeader(group.title, "${group.albums.size} ${group.unit}") { onAll(group.kind) }
            if (group.albums.isEmpty()) {
                Text(group.emptyHint, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(group.albums, key = { it.id }) { album ->
                        val modifier = when (group.kind) {
                            DeviceSearchKind.People -> Modifier.width(68.dp)
                            DeviceSearchKind.Scenes -> Modifier.size(104.dp)
                            else -> Modifier.size(150.dp, 104.dp)
                        }
                        card(group.kind, album, modifier)
                    }
                }
            }
        } }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DeviceAlbumGrid(
    groups: List<DeviceSearchGroup>,
    scroll: LazyGridState,
    showGroupTitles: Boolean,
    card: @Composable (DeviceSearchKind, DeviceSearchAlbum, Modifier) -> Unit,
) {
    // The mixed query grid uses a common denominator to retain each group's All-page column count.
    val columns = groups.singleOrNull()?.kind?.columns ?: 12
    LazyVerticalGrid(GridCells.Fixed(columns), state = scroll,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        groups.forEach { group ->
            if (showGroupTitles) item(key = "section:${group.kind.wire}", span = { GridItemSpan(maxLineSpan) }) {
                Text(group.title, style = MaterialTheme.typography.titleMedium)
            }
            items(group.albums, key = { "${group.kind.wire}:${it.id}" },
                span = { GridItemSpan(maxLineSpan / group.kind.columns) }) { album ->
                when (group.kind) {
                    DeviceSearchKind.People -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        card(group.kind, album, Modifier.width(68.dp))
                    }
                    DeviceSearchKind.Scenes -> card(group.kind, album, Modifier.fillMaxWidth().aspectRatio(1f))
                    else -> card(group.kind, album, Modifier.fillMaxWidth().aspectRatio(150f / 104f))
                }
            }
        }
    }
}

@Composable
private fun DeviceAlbumCard(
    api: DeviceScenesApi,
    session: DeviceSceneSession,
    legacy: Boolean,
    kind: DeviceSearchKind,
    album: DeviceSearchAlbum,
    requests: Semaphore,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val cover = if (legacy) {
        // Older firmware has no cover in its overview. Only visible cards request one.
        var path by remember(session, album.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(session, album.id) {
            requests.withPermit {
                path = try {
                    api.photos(session, album.id, 0, legacyScenesOnly = true, limit = 1)
                        .items.firstOrNull { isDevicePhotoPath(it.path) }?.path
                } catch (_: IOException) { null }
            }
        }
        path
    } else album.coverPath
    if (kind == DeviceSearchKind.People) {
        val context = LocalContext.current
        var avatarFailed by remember(session, album.id, album.avatar) { mutableStateOf(false) }
        val avatar = remember(context, session, album.id, album.avatar) {
            if (album.avatar) sceneImage(context, session, session.avatarUrl(album.id)) else null
        }
        Column(modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
            val circle = Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape)
            if (avatar != null && !avatarFailed) {
                AsyncImage(avatar, album.title,
                    circle.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentScale = ContentScale.Crop, onError = { avatarFailed = true })
            } else DevicePhotoThumb(session, cover, circle, album.title, legacy = false)
            Text(album.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        SearchCoverCard(album.title, album.count, modifier, onClick) { fill ->
            if (cover != null) DevicePhotoThumb(session, cover, fill, description = null, legacy = legacy)
        }
    }
}

@Composable
private fun ScenePhotos(
    api: DeviceScenesApi,
    session: DeviceSceneSession,
    id: String,
    title: String,
    legacy: Boolean,
    preview: DevicePhoto?,
    onBack: () -> Unit,
    onPreview: (DevicePhoto) -> Unit,
) {
    var load by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<String?>(null) }
    var images by remember { mutableStateOf(emptyList<DevicePhoto>()) }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    val scroll = rememberLazyGridState()
    val nearEnd by remember(scroll) { derivedStateOf {
        val lastVisible = scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        lastVisible >= 0 && lastVisible >= images.size - 12
    } }
    LaunchedEffect(load) {
        loading = true
        failure = null
        try {
            val page = api.photos(session, id, offset, legacyScenesOnly = legacy)
            images = (images + page.items.filter { isDevicePhotoPath(it.path) }).distinctBy { it.path }
            offset += page.items.size
            total = if (page.items.isEmpty()) offset else page.total
        } catch (e: IOException) {
            failure = sceneError(e)
        }
        loading = false
    }
    LaunchedEffect(nearEnd, offset, loading, failure, preview) {
        if (preview == null && !loading && failure == null && offset < total && (nearEnd || images.isEmpty())) load++
    }
    if (preview != null) {
        ScenePageHeader(preview.name, onBack)
        ScenePreview(session, preview)
        return
    }

    ScenePageHeader(title, onBack, Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp))
    val error = failure
    if (images.isEmpty()) {
        when {
            loading -> SceneSpinner()
            error != null -> SceneMessage(error) { load++ }
            offset < total -> SceneSpinner()
            else -> SceneMessage("没有找到匹配的照片")
        }
        return
    }
    SearchPhotoGrid(state = scroll) {
        items(images, key = { it.path }) { photo ->
            DevicePhotoThumb(session, photo.path, Modifier.aspectRatio(1f).clickable { onPreview(photo) }, photo.name, legacy)
        }
        if (loading || error != null) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                    if (error != null) TextButton(onClick = { load++ }) { Text("$error，重试") }
                    else CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun DevicePhotoThumb(session: DeviceSceneSession, path: String?, modifier: Modifier, description: String?, legacy: Boolean) {
    val context = LocalContext.current
    val image = remember(context, session, path, legacy) {
        path?.let { if (legacy) session.legacyThumbUrl(it) else session.thumbUrl(it) }
            ?.let { sceneImage(context, session, it) }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.Photo, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (image != null) AsyncImage(image, description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun ScenePageHeader(title: String, onBack: () -> Unit, modifier: Modifier = Modifier.fillMaxWidth().height(56.dp)) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ScenePreview(session: DeviceSceneSession, photo: DevicePhoto) {
    val context = LocalContext.current
    var retry by remember(photo.path) { mutableIntStateOf(0) }
    var pending by remember(photo.path, retry) { mutableStateOf(true) }
    var failed by remember(photo.path, retry) { mutableStateOf(false) }
    val image = remember(context, session, photo.path, retry) {
        session.originalUrl(photo.path)?.let { sceneImage(context, session, it) }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        key(retry) {
            AsyncImage(image, photo.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                onSuccess = { pending = false }, onError = { pending = false; failed = true })
        }
        if (failed || image == null) TextButton(onClick = { retry++ }) { Text("原图加载失败，重试") }
        else if (pending) CircularProgressIndicator()
    }
}

private fun sceneImage(context: Context, session: DeviceSceneSession, url: HttpUrl): ImageRequest =
    ImageRequest.Builder(context).data(url.toString())
        .httpHeaders(NetworkHeaders.Builder().set("Authorization", session.authorization).build())
        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()

@Composable
private fun SceneMessage(text: String, retry: (() -> Unit)? = null) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text)
            if (retry != null) TextButton(onClick = retry) { Text("重试") }
        }
    }
}

@Composable
private fun SceneSpinner() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

internal fun sceneError(error: IOException): String = when (error) {
    is ApiAuthException -> "配对已失效，请重新配对"
    is ApiException -> when (error.code) {
        404 -> "当前固件不支持设备搜索或相册已不可用"
        503 -> "设备相册索引不可用，请检查 TF 卡或设备存储"
        else -> "设备搜索加载失败"
    }
    is ConnectException -> "设备搜索服务未开启或当前固件不支持"
    else -> "设备搜索加载失败，请检查连接"
}
