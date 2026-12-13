package com.yinsu.app.ui.detail

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Close
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import coil3.request.ImageRequest
import coil3.request.maxBitmapSize
import coil3.size.Size
import androidx.compose.ui.unit.IntSize
import coil3.video.videoFramePercent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import com.yinsu.app.ui.gallery.GalleryViewerTransition
import com.yinsu.app.ui.components.NavigationBarSizes
import kotlinx.coroutines.Job
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import android.Manifest
import com.yinsu.app.data.local.LocalThumb
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.FileRepository
import com.yinsu.app.data.local.OfflinePlaceNames
import com.yinsu.app.domain.repository.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
internal class DetailViewModel @Inject constructor(
    private val media: MediaRepository,
    private val files: FileRepository,
    private val offlinePlaces: OfflinePlaceNames,
) : ViewModel() {

    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    fun setItems(list: List<MediaItem>) {
        _items.value = list
    }

    fun imageUrl(path: String): Any =
        if (path.startsWith("content://")) android.net.Uri.parse(path)
        else media.downloadUrl(path)

    fun thumbUrl(item: MediaItem, size: Int = 1280): Any =
        if (item.path.startsWith("content://")) android.net.Uri.parse(item.path)
        else media.cloudThumb(item, size)

    fun filmstripModel(item: MediaItem): Any =
        if (item.path.startsWith("content://")) LocalThumb(item.path, item.isVideo, 256)
        else media.cloudThumb(item, 400)

    fun videoPreviewUrl(path: String): String = media.previewUrl(path)
    fun downloadUrl(path: String): String = media.downloadUrl(path)
    fun authHeaders(): Map<String, String> = media.authHeaders()

    /** Offline city lookup, so the info sheet names the place while the hotspot has no internet. */
    internal fun offlinePlaces(): OfflinePlaceNames = offlinePlaces

    fun download(item: MediaItem) {
        if (_downloading.value || item.path.startsWith("content://")) return
        viewModelScope.launch {
            _downloading.value = true
            runCatching { files.download(item.path) }
                .onSuccess { _message.value = "已保存到相册" }
                .onFailure { _message.value = it.message ?: "保存失败" }
            _downloading.value = false
        }
    }

    private var deleting = false

    fun deleteRemote(path: String, onDeleted: (String) -> Unit) {
        if (deleting) return
        deleting = true
        viewModelScope.launch {
            try {
                runCatching { files.delete(path) }
                    .onSuccess { onDeleted(path) }
                    .onFailure { _message.value = it.message ?: "删除失败" }
            } finally {
                deleting = false
            }
        }
    }

    /** The successor takes the deleted item's slot; for the tail use its predecessor. */
    fun removeDeleted(path: String, viewingIndex: Int): Int? {
        val before = _items.value
        val removed = before.indexOfFirst { it.path == path }
        val after = before.filterNot { it.path == path }
        _items.value = after
        if (after.isEmpty()) return null
        return (if (removed in 0 until viewingIndex) viewingIndex - 1 else viewingIndex)
            .coerceIn(after.indices)
    }

    fun clearMessage() {
        _message.value = null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaDetailScreen(
    initialIndex: Int,
    vm: DetailViewModel,
    onDeleted: (String) -> Unit,
    onBack: () -> Unit,
    viewerTransition: GalleryViewerTransition? = null,
    onViewedPathChange: (String) -> Unit = {},
) {
    val items by vm.items.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    if (items.isEmpty()) return // Gallery supplies the initial snapshot asynchronously.

    val pager = rememberPagerState(initialIndex.coerceIn(0, items.lastIndex)) { items.size }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current
    val window = (context as? ComponentActivity)?.window
    var chrome by remember { mutableStateOf(true) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val stripWidth = 52.dp
    val toolsWidth = 64.dp
    val railWidth = stripWidth + toolsWidth
    var menu by remember { mutableStateOf(false) }
    var remoteDelete by remember { mutableStateOf<MediaItem?>(null) }
    var pendingLocalDelete by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var showInfo by remember { mutableStateOf(false) }
    var photoInfo by remember { mutableStateOf<PhotoInfo?>(null) }
    var loadingInfo by remember { mutableStateOf(false) }
    var locationGranted by remember { mutableStateOf(hasMediaLocation(context)) }
    var isFilmstripScrubbing by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val current = items[pager.currentPage.coerceIn(items.indices)]
    // The hotspot serves one photo at a time: the visible page loads its original first, and only
    // then do its pre-composed neighbours fetch theirs, so they never steal its bandwidth.
    // Tracking finished paths (instead of one flag per settled page) keeps the chain alive when a
    // neighbour was already prefetched: with a per-page flag the flag was reset on every swipe and
    // the next photo was never prefetched again, so each later swipe paid a fresh 7 MB download.
    var originalsLoaded by remember(items) { mutableStateOf(emptySet<String>()) }
    val settledOriginalReady = items[pager.settledPage.coerceIn(items.indices)].path in originalsLoaded
    // A 6-8 MB original needs a second on the device hotspot; say so instead of leaving the user
    // staring at the tiny built-in thumbnail.
    var originalPending by remember(pager.settledPage) { mutableStateOf(false) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var settle by remember { mutableFloatStateOf(0f) }
    var landing by remember { mutableStateOf<Rect?>(null) }
    var pagerBounds by remember { mutableStateOf(Rect.Zero) }
    var viewerBounds by remember { mutableStateOf(Rect.Zero) }
    val infoDepth = (viewerBounds.height * PHOTO_INFO_HEIGHT).coerceAtLeast(1f)
    val infoFraction = remember(infoDepth) {
        derivedStateOf { (-dragY / infoDepth).coerceIn(0f, 1f) }
    }
    val infoVisible by remember { derivedStateOf { showInfo || dragY < 0f } }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    val swipeThreshold = with(LocalDensity.current) { 64.dp.toPx() }
    val closeInfoThreshold = with(LocalDensity.current) { 32.dp.toPx() }
    val maxInfoStretch = with(LocalDensity.current) { 48.dp.toPx() }
    val updateViewedPath by rememberUpdatedState(onViewedPathChange)
    val settledPath = items.getOrNull(pager.settledPage)?.path
    LaunchedEffect(settledPath) { settledPath?.let(updateViewedPath) }
    DisposableEffect(viewerTransition) {
        onDispose { viewerTransition?.foregroundPath = null }
    }

    val local = current.path.startsWith("content://")
    var headerLocation by remember(current.path, locationGranted) { mutableStateOf<String?>(null) }
    var motionSpec by remember(current.path) { mutableStateOf<MotionPhotoSpec?>(null) }
    val autoPlayedPaths = remember { mutableSetOf<String>() }
    var motionSequence by remember { mutableIntStateOf(0) }
    var livePlayback by remember(current.path) { mutableStateOf<LivePlayback?>(null) }
    fun playLive(muted: Boolean) {
        livePlayback = LivePlayback(++motionSequence, muted)
    }
    fun exitViewer() {
        settleJob?.cancel()
        leaving = true
        livePlayback = null
        onBack()
    }
    BackHandler(enabled = !showInfo) { exitViewer() }

    LaunchedEffect(current.path, locationGranted, isFilmstripScrubbing) {
        if (!local || !locationGranted || current.isVideo) {
            headerLocation = null
            return@LaunchedEffect
        }
        if (isFilmstripScrubbing) kotlinx.coroutines.delay(80)
        headerLocation = readQuickLocation(context, current, locationGranted, vm.offlinePlaces())
    }

    val motionReady = !pager.isScrollInProgress && pager.currentPage == pager.settledPage &&
        !isFilmstripScrubbing && !infoVisible && !leaving && viewerTransition?.foregroundPath == null
    LaunchedEffect(current.path, motionReady) {
        if (!motionReady) {
            livePlayback = null
            return@LaunchedEffect
        }
        if (!local || current.isVideo) return@LaunchedEffect
        val spec = motionSpec ?: detectMotionPhoto(context, current)
        motionSpec = spec
        if (spec != null && autoPlayedPaths.add(current.path)) playLive(muted = true)
    }

    val locationPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        locationGranted = it
        if (it) {
            scope.launch {
                val cur = items[pager.currentPage.coerceIn(items.indices)]
                headerLocation = readQuickLocation(context, cur, true, vm.offlinePlaces())
            }
        }
    }
    LaunchedEffect(showInfo, current.path, locationGranted) {
        photoInfo = null
        loadingInfo = showInfo
        if (showInfo) {
            val info = readPhotoInfo(context, current, locationGranted, offline = vm.offlinePlaces())
            photoInfo = info
            info.shortLocation?.let { headerLocation = it }
        }
        loadingInfo = false
    }
    fun settleInfoOpen(rebound: Boolean = false) {
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(dragY, -infoDepth, animationSpec = if (rebound) {
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
            } else tween(235, easing = FastOutSlowInEasing)) { value, _ -> dragY = value }
        }
    }
    fun openInfo() {
        if (showInfo || leaving) return
        showInfo = true
        settleInfoOpen()
    }
    fun closeInfo() {
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(dragY, 0f, animationSpec = tween(210, easing = FastOutSlowInEasing)) { value, _ -> dragY = value }
            showInfo = false
        }
    }
    val favorites = remember(context) { context.getSharedPreferences("viewer_favorites", android.content.Context.MODE_PRIVATE) }
    var favorite by remember(current.path, local) { mutableStateOf(local && favorites.getBoolean(current.path, false)) }
    fun completeDelete(path: String) {
        showInfo = false
        settleJob?.cancel()
        dragY = 0f
        val next = vm.removeDeleted(path, pager.currentPage)
        onDeleted(path)
        if (next == null) onBack() else pager.requestScrollToPage(next)
    }
    fun shareCurrent() {
        val uri = android.net.Uri.parse(current.path)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = context.contentResolver.getType(uri) ?: if (current.isVideo) "video/*" else "image/*"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(android.content.Intent.createChooser(send, null))
    }
    fun editCurrent() {
        val uri = android.net.Uri.parse(current.path)
        val intent = android.content.Intent(android.content.Intent.ACTION_EDIT).apply {
            setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/*")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { context.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            scope.launch { snackbar.showSnackbar("手机上没有可用的图片编辑器") }
        }
    }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val path = pendingLocalDelete
        pendingLocalDelete = null
        if (path != null && result.resultCode == android.app.Activity.RESULT_OK) completeDelete(path)
    }
    val canDelete = !local || android.os.Build.VERSION.SDK_INT >= 30
    fun requestDelete(item: MediaItem) {
        if (!item.path.startsWith("content://")) {
            remoteDelete = item
        } else if (android.os.Build.VERSION.SDK_INT >= 30 && pendingLocalDelete == null) {
            runCatching {
                val request = android.provider.MediaStore.createDeleteRequest(
                    context.contentResolver, listOf(android.net.Uri.parse(item.path)),
                )
                pendingLocalDelete = item.path
                deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            }.onFailure {
                pendingLocalDelete = null
                scope.launch { snackbar.showSnackbar("无法删除此项") }
            }
        }
    }

    DisposableEffect(window, chrome) {
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val lightStatus = controller?.isAppearanceLightStatusBars
        val lightNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (chrome) controller?.show(WindowInsetsCompat.Type.systemBars())
        else controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            lightStatus?.let { controller.isAppearanceLightStatusBars = it }
            lightNav?.let { controller.isAppearanceLightNavigationBars = it }
        }
    }
    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); vm.clearMessage() }
    }

    val moreMenu: @Composable () -> Unit = {
        Box {
            ViewerButton(Icons.Outlined.MoreVert, "更多", selected = menu) { menu = true }
            MaterialTheme(colorScheme = darkColorScheme(onSurface = Color.White)) {
                DropdownMenu(
                    expanded = menu, onDismissRequest = { menu = false },
                    modifier = Modifier.width(204.dp),
                    shape = RoundedCornerShape(20.dp),
                    containerColor = Color(0xF527292D),
                    tonalElevation = 0.dp,
                ) {
                    if (!local && !landscape) DropdownMenuItem(text = { Text("保存到手机") }, enabled = !downloading,
                        onClick = { menu = false; vm.download(current) })
                    if (landscape && local) {
                        DropdownMenuItem(text = { Text(if (favorite) "取消收藏" else "收藏") }, onClick = {
                            menu = false
                            favorite = !favorite
                            favorites.edit().putBoolean(current.path, favorite).apply()
                        })
                        if (!current.isVideo) DropdownMenuItem(text = { Text("编辑") }, onClick = {
                            menu = false; editCurrent()
                        })
                    }
                    if (!landscape) DropdownMenuItem(text = { Text("查看信息") },
                        onClick = { menu = false; openInfo() })
                    if (canDelete) {
                        if (!landscape || local) HorizontalDivider(color = Color.White.copy(alpha = .13f))
                        DropdownMenuItem(text = { Text("删除") }, onClick = { menu = false; requestDelete(current) })
                    }
                }
            }
        }
    }

    fun rebound() {
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(dragY, 0f, animationSpec = spring(stiffness = Spring.StiffnessMedium)) { value, _ ->
                dragY = value
            }
            dragY = 0f
            viewerTransition?.foregroundPath = null
        }
    }
    val latestOpenInfo by rememberUpdatedState({ openInfo() })
    val latestBack by rememberUpdatedState(onBack)
    val canDrag = (!current.isVideo || showInfo) && !menu && !leaving && !pager.isScrollInProgress && !isFilmstripScrubbing
    val aspect = current.width?.let { width -> current.height?.takeIf { it > 0 }?.let { width.toFloat() / it } }
        ?.takeIf { it > 0f } ?: 1f
    fun revealFraction(height: Float) = (dragY / (height * .34f).coerceAtLeast(1f)).coerceIn(0f, 1f)

    Box(
        Modifier.fillMaxSize()
            .onGloballyPositioned { viewerBounds = it.boundsInWindow() }
            .drawBehind { drawRect(Color.Black, alpha = (1f - revealFraction(size.height)) * (1f - settle)) }
            .pointerInput(current.path, canDrag, showInfo, swipeThreshold, infoDepth) {
                if (!canDrag) {
                    // Keep touches in the viewer even while its interaction is disabled.
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                    return@pointerInput
                }
                var delta = 0f
                detectVerticalDragGestures(
                    onDragStart = {
                        settleJob?.cancel()
                        delta = dragY
                    },
                    onVerticalDrag = { _, amount ->
                        delta += amount
                        if (showInfo) {
                            // Keep the sheet anchored when pulling past its fully open position.
                            // Only the photo moves a little further, with resistance.
                            dragY = if (delta < -infoDepth) {
                                -infoDepth + ((delta + infoDepth) * .28f).coerceAtLeast(-maxInfoStretch)
                            } else delta.coerceAtMost(0f)
                        } else {
                            dragY = delta.coerceIn(-infoDepth, size.height.toFloat())
                            viewerTransition?.foregroundPath = current.path.takeIf { dragY > 0f }
                        }
                    },
                    onDragEnd = {
                        when {
                            showInfo && dragY + infoDepth >= closeInfoThreshold -> closeInfo()
                            showInfo -> settleInfoOpen(rebound = true)
                            dragY < 0f -> latestOpenInfo()
                            dragY >= swipeThreshold -> {
                                val target = viewerTransition?.bounds(current.path)
                                landing = target
                                if (target == null) viewerTransition?.foregroundPath = null
                                leaving = true
                                livePlayback = null
                                settleJob = scope.launch {
                                    animate(0f, 1f, animationSpec = tween(210, easing = FastOutSlowInEasing)) { value, _ ->
                                        settle = value
                                    }
                                    latestBack()
                                }
                            }
                            else -> rebound()
                        }
                    },
                    onDragCancel = {
                        if (!leaving) {
                            if (showInfo) settleInfoOpen(rebound = true) else rebound()
                        }
                    },
                )
            },
    ) {
        HorizontalPager(
            state = pager,
            beyondViewportPageCount = 1,
            userScrollEnabled = !leaving && !showInfo,
            modifier = Modifier.matchParentSize()
                .then(if (landscape && chrome) Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(end = railWidth) else Modifier)
                .onGloballyPositioned { pagerBounds = it.boundsInWindow() }
                .graphicsLayer {
                    val info = infoFraction.value
                    if (info > 0f) {
                        val widthScale = (viewerBounds.width / size.width.coerceAtLeast(1f)).coerceAtLeast(1f)
                        scaleX = 1f + (widthScale - 1f) * info
                        scaleY = scaleX
                        translationX = (viewerBounds.center.x - pagerBounds.center.x) * info
                        translationY = dragY / 2f
                        return@graphicsLayer
                    }
                    val startScale = 1f - .22f * revealFraction(size.height)
                    val startY = dragY * .94f
                    val target = landing
                    val fitWidth = minOf(size.width, size.height * aspect).coerceAtLeast(1f)
                    val fitHeight = minOf(size.height, size.width / aspect).coerceAtLeast(1f)
                    val endScale = if (target == null) startScale * .82f
                        else maxOf(target.width / fitWidth, target.height / fitHeight)
                    scaleX = startScale + (endScale - startScale) * settle
                    scaleY = scaleX
                    translationX = if (target == null) 0f else (target.center.x - pagerBounds.center.x) * settle
                    translationY = startY + ((target?.center?.y?.minus(pagerBounds.center.y) ?: size.height) - startY) * settle
                    alpha = if (target == null) 1f - settle else 1f
                }
                .drawWithContent {
                    val target = landing
                    if (target == null || settle == 0f) drawContent() else {
                        val fitWidth = minOf(size.width, size.height * aspect).coerceAtLeast(1f)
                        val fitHeight = minOf(size.height, size.width / aspect).coerceAtLeast(1f)
                        val endScale = maxOf(target.width / fitWidth, target.height / fitHeight)
                        val w = size.width + (target.width / endScale - size.width) * settle
                        val h = size.height + (target.height / endScale - size.height) * settle
                        clipRect(center.x - w / 2, center.y - h / 2, center.x + w / 2, center.y + h / 2) {
                            this@drawWithContent.drawContent()
                        }
                    }
                },
            key = { items[it].path },
        ) { page ->
            val item = items[page]
            val isCurrent = item.path == current.path && pager.settledPage == page
            val neighbour = kotlin.math.abs(page - pager.settledPage) == 1
            val wantsOriginal = page == pager.settledPage || (settledOriginalReady && neighbour)
            if (item.isVideo) {
                val isLocalVideo = item.path.startsWith("content://")
                VideoPlayerView(
                    item = item,
                    previewModel = vm.filmstripModel(item),
                    posterModel = viewerRequest(vm.thumbUrl(item), isLocalVideo),
                    videoUrl = if (isLocalVideo) item.path else vm.videoPreviewUrl(item.path),
                    fallbackUrl = if (isLocalVideo) null else vm.downloadUrl(item.path),
                    authHeaders = vm.authHeaders(),
                    active = pager.settledPage == page && !isFilmstripScrubbing && !showInfo && !leaving,
                    chrome = chrome,
                    onToggleChrome = { chrome = !chrome },
                )
            } else {
                ViewerImage(
                    item = item,
                    previewModel = vm.filmstripModel(item),
                    fullModel = if (wantsOriginal) vm.imageUrl(item.path) else null,
                    videoFrame = false,
                    isScrubbing = isFilmstripScrubbing,
                    active = pager.settledPage == page,
                    motionSpec = if (isCurrent) motionSpec else null,
                    livePlayback = livePlayback.takeIf { isCurrent && motionReady },
                    onStartMotion = {
                        if (isCurrent && motionReady && motionSpec != null) playLive(muted = false)
                    },
                    onMotionFinished = { finished -> if (livePlayback == finished) livePlayback = null },
                    onOriginalLoaded = { originalsLoaded = originalsLoaded + item.path },
                    onOriginalProgress = { loading ->
                        if (pager.settledPage == page) originalPending = loading
                    },
                    infoFraction = infoFraction,
                    onTap = { if (showInfo) closeInfo() else chrome = !chrome },
                )
            }
        }

        if (showInfo) {
            // Keep the touch target stationary while the photo layer is translated above the sheet.
            // The panel is placed after this layer, so its own scroll and buttons take priority.
            val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
            val pagingThreshold = with(LocalDensity.current) { 42.dp.toPx() }
            Box(Modifier.matchParentSize().pointerInput(pager, rtl, pagingThreshold) {
                var startPage = 0
                var distance = 0f
                fun finish(advance: Boolean) {
                    val step = if (!advance || kotlin.math.abs(distance) < pagingThreshold) 0
                    else if (distance > 0f) 1 else -1
                    val target = (startPage + step).coerceIn(0, (pager.pageCount - 1).coerceAtLeast(0))
                    scope.launch { pager.animateScrollToPage(target) }
                }
                detectHorizontalDragGestures(
                    onDragStart = {
                        startPage = pager.settledPage
                        distance = 0f
                    },
                    onHorizontalDrag = { _, amount ->
                        val movement = if (rtl) amount else -amount
                        val next = (distance + movement).coerceIn(-size.width.toFloat(), size.width.toFloat())
                        pager.dispatchRawDelta(next - distance)
                        distance = next
                    },
                    onDragEnd = { finish(advance = true) },
                    onDragCancel = { finish(advance = false) },
                )
            })
        }

        if (chrome && !showInfo) Box(Modifier.matchParentSize().graphicsLayer {
            val fraction = (kotlin.math.abs(dragY) / swipeThreshold).coerceIn(0f, 1f)
            alpha = (1f - fraction) * (1f - settle)
        }) {
            if (menu) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .28f)))
            Column(
                if (landscape) Modifier.align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Top))
                else Modifier.align(Alignment.TopCenter).fillMaxWidth(),
            ) {
                Row(
                    if (landscape) Modifier.padding(8.dp).clip(RoundedCornerShape(28.dp))
                        .background(ViewerBar.copy(alpha = .72f)).padding(start = 2.dp, end = 12.dp)
                    else Modifier.fillMaxWidth().background(ViewerBar).statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ViewerButton(Icons.AutoMirrored.Outlined.ArrowBack, "返回", action = ::exitViewer)
                    Column(if (landscape) Modifier.widthIn(max = 180.dp) else Modifier.weight(1f).padding(start = 4.dp)) {
                        if (headerLocation != null) {
                            Text(
                                headerLocation!!,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${formatDate(current.modTime)} ${formatTime(current.modTime)}".trim(),
                                color = Color.White.copy(alpha = .78f),
                                fontSize = 12.sp,
                                maxLines = 1,
                            )
                        } else {
                            Text(formatDate(current.modTime), color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text(formatTime(current.modTime), color = Color.White.copy(alpha = .78f), fontSize = 12.sp)
                        }
                    }
                    if (!landscape) moreMenu()
                }
            }
            if (landscape) {
                Row(
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().background(ViewerBar)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))
                        .width(railWidth),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilmstripBar(
                        items = items, pager = pager, modelFor = vm::filmstripModel,
                        onScrubbingChange = { isFilmstripScrubbing = it },
                        modifier = Modifier.width(stripWidth).fillMaxHeight(), vertical = true,
                    )
                    Column(
                        Modifier.width(toolsWidth).fillMaxHeight().background(Color.White.copy(alpha = .045f)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    ) {
                        moreMenu()
                        if (local) ViewerButton(Icons.Outlined.Share, "分享", action = ::shareCurrent)
                        else ViewerButton(Icons.Outlined.Download, "保存到手机") { vm.download(current) }
                        ViewerButton(Icons.Outlined.Info, "查看信息") { openInfo() }
                    }
                }
            } else Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(ViewerBar).navigationBarsPadding()
                    .padding(bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                FilmstripBar(
                    items = items,
                    pager = pager,
                    modelFor = vm::filmstripModel,
                    onScrubbingChange = { isFilmstripScrubbing = it },
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (local) ViewerButton(Icons.Outlined.Share, "分享", action = ::shareCurrent)
                    else ViewerButton(Icons.Outlined.Download, "保存到手机") { vm.download(current) }
                    Row(Modifier.clip(CircleShape).background(ViewerGlass).padding(horizontal = 3.dp)) {
                        if (local) {
                            ViewerButton(if (favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                if (favorite) "取消收藏" else "收藏", glass = false) {
                                favorite = !favorite
                                favorites.edit().putBoolean(current.path, favorite).apply()
                            }
                            if (!current.isVideo) ViewerButton(Icons.Outlined.Edit, "编辑", glass = false, action = ::editCurrent)
                        }
                        if (canDelete) ViewerButton(Icons.Outlined.Delete, "删除", glass = false) { requestDelete(current) }
                    }
                    ViewerButton(Icons.Outlined.Info, "查看信息") { openInfo() }
                }
            }
        }
        if (originalPending && !current.isVideo && !showInfo) {
            Row(
                Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 62.dp)
                    .clip(RoundedCornerShape(100.dp)).background(Color(0x66000000))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = Color.White)
                Spacer(Modifier.width(8.dp))
                Text("正在加载原图", color = Color.White, fontSize = 12.sp)
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
            .padding(bottom = if (landscape) 8.dp else 113.dp))
        if (infoVisible) {
            BackHandler(enabled = showInfo) { closeInfo() }
            if (showInfo) {
                IconButton(onClick = ::closeInfo, modifier = Modifier.align(Alignment.TopEnd)
                    .statusBarsPadding().padding(12.dp).background(Color.Black.copy(alpha = .35f), CircleShape)) {
                    Icon(Icons.Outlined.Close, "关闭", tint = Color.White)
                }
            }
            PhotoInfoPanel(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth().fillMaxHeight(PHOTO_INFO_HEIGHT)
                    .graphicsLayer { translationY = size.height * (1f - infoFraction.value) },
                item = current,
                info = photoInfo,
                loading = loadingInfo,
                locationGranted = locationGranted,
                local = local,
                favorite = favorite,
                canDelete = canDelete,
                onShareOrDownload = { if (local) shareCurrent() else vm.download(current) },
                onToggleFavorite = {
                    favorite = !favorite
                    favorites.edit().putBoolean(current.path, favorite).apply()
                },
                onEdit = ::editCurrent,
                onDelete = { requestDelete(current) },
                onRequestLocation = { locationPerm.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) },
                onDismiss = ::closeInfo,
            )
        }
    }
    remoteDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { remoteDelete = null }, title = { Text("删除此项？") },
            text = { Text(item.name) },
            dismissButton = { TextButton(onClick = { remoteDelete = null }) { Text("取消") } },
            confirmButton = { TextButton(onClick = {
                remoteDelete = null
                vm.deleteRemote(item.path, ::completeDelete)
            }) { Text("删除") } },
        )
    }
}

private val ViewerBar = Color(0xEE000000)
private val ViewerGlass = Color(0xFF262629)

@Composable
private fun Modifier.clickableNoIndication(onClick: () -> Unit): Modifier {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    return this.clickable(interactionSource = interaction, indication = null, onClick = onClick)
}

@Composable
private fun ViewerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, glass: Boolean = true, selected: Boolean = false, action: () -> Unit) {
    IconButton(
        onClick = action,
        modifier = Modifier.size(NavigationBarSizes.viewerButtonSize).clip(CircleShape).background(
            when { selected -> Color(0xFF45454B); glass -> ViewerGlass; else -> Color.Transparent },
        ),
    ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(23.dp)) }
}

@Composable
private fun viewerRequest(model: Any, videoFrame: Boolean): Any {
    if (!videoFrame) return model
    val context = LocalContext.current
    return remember(model, context) { ImageRequest.Builder(context).data(model).videoFramePercent(0.03).build() }
}

private data class LivePlayback(val sequence: Int, val muted: Boolean)

private const val PHOTO_INFO_HEIGHT = .56f
private const val LONG_IMAGE_MIN_ASPECT_INVERSE = 3.2f
private const val LONG_IMAGE_DECODE_MAX_EDGE = 8192

@Stable
private class ViewerZoomState {
    var scale by mutableFloatStateOf(1f)
    var shift by mutableStateOf(Offset.Zero)
    var viewport by mutableStateOf(IntSize.Zero)
    var aspect by mutableStateOf<Float?>(null)

    private val fittedWidth: Float
        get() = aspect?.let { minOf(viewport.width.toFloat(), viewport.height * it) } ?: viewport.width.toFloat()
    private val fittedHeight: Float
        get() = aspect?.let { minOf(viewport.height.toFloat(), viewport.width / it) } ?: viewport.height.toFloat()
    val fitWidth: Float
        get() = if (fittedWidth > 0f) viewport.width / fittedWidth else 1f
    val isLongImage: Boolean get() = (aspect ?: 1f) <= 1f / LONG_IMAGE_MIN_ASPECT_INVERSE
    val maxZoom: Float get() = maxOf(5f, fitWidth * 2f)

    fun clampShift(proposed: Offset, scale: Float): Offset {
        val maxX = ((fittedWidth * scale - viewport.width) / 2f).coerceAtLeast(0f)
        val maxY = ((fittedHeight * scale - viewport.height) / 2f).coerceAtLeast(0f)
        return Offset(proposed.x.coerceIn(-maxX, maxX), proposed.y.coerceIn(-maxY, maxY))
    }

    fun showAtWidth(keepReadingPosition: Boolean = false) {
        val target = fitWidth
        val position = if (keepReadingPosition && scale > 1.005f) {
            shift * (target / scale)
        } else {
            Offset(0f, viewport.height * target)
        }
        shift = clampShift(position, target)
        scale = target
    }

    fun reset() {
        scale = 1f
        shift = Offset.Zero
    }
}

@Composable
private fun ViewerImage(
    item: MediaItem,
    previewModel: Any,
    fullModel: Any?,
    videoFrame: Boolean,
    isScrubbing: Boolean,
    active: Boolean,
    motionSpec: MotionPhotoSpec?,
    livePlayback: LivePlayback?,
    onStartMotion: () -> Unit,
    onMotionFinished: (LivePlayback) -> Unit,
    onOriginalLoaded: () -> Unit,
    onOriginalProgress: (Boolean) -> Unit = {},
    infoFraction: State<Float>,
    onTap: () -> Unit,
) {
    val zoom = remember(fullModel) { ViewerZoomState() }
    val onViewport = remember(zoom) { { size: IntSize -> zoom.viewport = size } }
    val context = LocalContext.current
    val requestedWidth = zoom.viewport.width.coerceAtMost(1440)
    val longImageRequest = if (fullModel != null && active && zoom.isLongImage && !videoFrame && requestedWidth > 0) {
        remember(context, fullModel, requestedWidth) {
            // A viewport-sized Fit decode drops the detail before the image is zoomed.
            ImageRequest.Builder(context).data(fullModel)
                .size(requestedWidth, LONG_IMAGE_DECODE_MAX_EDGE)
                .maxBitmapSize(Size(requestedWidth, LONG_IMAGE_DECODE_MAX_EDGE))
                .build()
        }
    } else null
    val tap by rememberUpdatedState(onTap)
    val startMotion by rememberUpdatedState(onStartMotion)
    val hasMotion by rememberUpdatedState(motionSpec != null)
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var rebound by remember(fullModel) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    LaunchedEffect(active, zoom, zoom.viewport, zoom.isLongImage) {
        rebound?.cancel()
        if (active && zoom.isLongImage && zoom.viewport.width > 0 && zoom.viewport.height > 0) {
            zoom.showAtWidth()
        } else {
            zoom.reset()
        }
    }
    Box(
        Modifier.fillMaxSize().clipToBounds()
            .onSizeChanged(onViewport)
            .pointerInput(fullModel, zoom) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    if (infoFraction.value > 0f) return@awaitEachGesture
                    val interruptingRebound = rebound?.isActive == true
                    rebound?.cancel()
                    if (interruptingRebound && zoom.scale > 1f) zoom.scale = 1f
                    var gestureScale = if (zoom.scale < 1f) 1f + (zoom.scale - 1f) / .35f else zoom.scale
                    var pinch = false
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed && it.position != it.previousPosition }) break
                        val fingers = event.changes.count { it.pressed }
                        pinch = pinch || fingers >= 2
                        if (fingers >= 2 || fingers == 1 && (zoom.scale > 1f || pinch)) {
                            val raw = gestureScale * event.calculateZoom()
                            gestureScale = raw.coerceIn(.2f, zoom.maxZoom)
                            val next = if (gestureScale < 1f) 1f + (gestureScale - 1f) * .35f else gestureScale
                            zoom.shift = zoom.clampShift(zoom.shift + event.calculatePan(), next)
                            zoom.scale = next
                            event.changes.forEach { if (it.position != it.previousPosition) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (zoom.scale < 1f) {
                        rebound = scope.launch {
                            animate(
                                initialValue = zoom.scale,
                                targetValue = 1f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                            ) { value, _ -> zoom.scale = value }
                            zoom.scale = 1f
                            zoom.shift = Offset.Zero
                        }
                    }
                }
            }
            .pointerInput(fullModel, zoom) {
                detectTapGestures(
                    onTap = { tap() },
                    onDoubleTap = {
                        if (infoFraction.value == 0f) {
                            rebound?.cancel()
                            when {
                                zoom.isLongImage -> zoom.showAtWidth(keepReadingPosition = true)
                                zoom.scale <= 1.005f -> zoom.scale = 2.5f
                                else -> zoom.reset()
                            }
                        } else tap()
                    },
                    onLongPress = {
                        if (hasMotion) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            startMotion()
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.matchParentSize().graphicsLayer {
                val info = infoFraction.value
                val remainingZoom = 1f - info
                // Each page fits its own photo; switching pages does not rescale the pager.
                scaleX = zoom.scale * remainingZoom + zoom.fitWidth * info
                scaleY = scaleX
                translationX = zoom.shift.x * remainingZoom
                translationY = zoom.shift.y * remainingZoom
            },
        ) {
            // 第一层：缓存缩略图立即上屏，保证快速划动胶片条时绝不黑屏
            AsyncImage(
                model = previewModel,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                alignment = Alignment.Center,
                modifier = Modifier.matchParentSize(),
            )
            // 第二层：停止划动后加载高分辨率原图覆盖在缩略图之上
            if (!isScrubbing && fullModel != null) {
                AsyncImage(
                    model = longImageRequest ?: viewerRequest(fullModel, videoFrame),
                    contentDescription = "媒体预览",
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.Center,
                    onLoading = { onOriginalProgress(true) },
                    onSuccess = { state ->
                        onOriginalProgress(false)
                        val img = state.result.image
                        if (img.width > 0 && img.height > 0) {
                            zoom.aspect = img.width.toFloat() / img.height.toFloat()
                        }
                        onOriginalLoaded()
                    },
                    onError = { onOriginalProgress(false) },
                    modifier = Modifier.matchParentSize(),
                )
            }
            if (livePlayback != null && motionSpec != null) {
                key(livePlayback.sequence) {
                    MotionPhotoPlayerOverlay(
                        uriString = item.path,
                        spec = motionSpec,
                        uprightAspect = zoom.aspect,
                        fallbackWidth = item.width,
                        fallbackHeight = item.height,
                        muted = livePlayback.muted,
                        onFinished = { onMotionFinished(livePlayback) },
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
    }
}

private fun formatDate(ts: Long?): String {
    if (ts == null) return "未知日期"
    return SimpleDateFormat("M月d日", Locale.CHINA).format(Date(ts * 1000))
}

private fun formatTime(ts: Long?): String {
    if (ts == null) return ""
    return SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts * 1000))
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
    bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun formatMp(w: Int?, h: Int?): String? {
    if (w == null || h == null || w <= 0 || h <= 0) return null
    val mp = w.toDouble() * h / 1_000_000.0
    return if (mp >= 10.0) "${kotlin.math.round(mp).toInt()}MP" else String.format(Locale.ROOT, "%.1fMP", mp)
}

@Composable
private fun PhotoInfoPanel(
    modifier: Modifier,
    item: MediaItem,
    info: PhotoInfo?,
    loading: Boolean,
    locationGranted: Boolean,
    local: Boolean,
    favorite: Boolean,
    canDelete: Boolean,
    onShareOrDownload: () -> Unit,
    onToggleFavorite: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRequestLocation: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val sheetBg = if (isDark) cs.surfaceContainer else Color.White
    val cardBg = if (isDark) cs.surfaceContainerHigh else Color(0xFFF5F6F8)
    val mutedText = if (isDark) cs.onSurfaceVariant else Color(0xFF7A7E85)
    val dividerColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color(0xFFECEEF2)

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = sheetBg,
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(key(item.path) { rememberScrollState() })
                    .padding(horizontal = 20.dp, vertical = 18.dp),
            ) {
                val dateTitle = info?.takenAt
                    ?: "${formatDate(item.modTime)} ${formatTime(item.modTime)}".trim()
                Text(
                    text = dateTitle,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = item.name,
                    fontSize = 13.sp,
                    color = mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                val placeText = info?.shortLocation ?: info?.address ?: info?.coordinates
                if (placeText != null) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = placeText,
                        fontSize = 13.sp,
                        color = mutedText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (!locationGranted && local && !item.isVideo) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "允许访问位置以显示拍摄地点",
                        fontSize = 12.5.sp,
                        color = cs.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = onRequestLocation),
                    )
                }

                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = dividerColor, thickness = 0.7.dp)
                Spacer(Modifier.height(14.dp))

                if (loading && info == null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                } else {
                    val w = info?.width ?: item.width
                    val h = info?.height ?: item.height
                    val mp = formatMp(w, h)
                    val dims = if (w != null && h != null) "$w × $h" else null
                    val fmt = info?.format
                    val sizeStr = formatSize(item.size)
                    val summaryParts = buildList {
                        info?.durationSeconds?.takeIf { it > 0 }?.let {
                            add(String.format(Locale.ROOT, "%.1f 秒", it))
                        }
                        info?.frameRate?.takeIf { it > 0 }?.let {
                            add(String.format(Locale.ROOT, "%.0f fps", it))
                        }
                        if (!item.isVideo && mp != null) add(mp)
                        if (dims != null) add(dims)
                        add(sizeStr)
                        if (fmt != null) add(fmt)
                    }

                    if (info?.camera != null || info?.lens != null || summaryParts.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = info?.camera ?: if (item.isVideo) "视频信息" else "照片信息",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            info?.flashFired?.let { fired ->
                                Icon(
                                    imageVector = if (fired) Icons.Outlined.FlashOn else Icons.Outlined.FlashOff,
                                    contentDescription = if (fired) "闪光灯已开启" else "闪光灯未开启",
                                    tint = mutedText.copy(alpha = 0.7f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (!info?.lens.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = info!!.lens!!,
                                fontSize = 13.sp,
                                color = cs.onSurface,
                            )
                        }
                        if (summaryParts.isNotEmpty()) {
                            Spacer(Modifier.height(5.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                summaryParts.forEachIndexed { idx, part ->
                                    if (idx > 0) {
                                        Box(
                                            Modifier
                                                .width(0.8.dp)
                                                .height(11.dp)
                                                .background(dividerColor),
                                        )
                                    }
                                    Text(part, fontSize = 12.5.sp, color = mutedText)
                                }
                            }
                        }

                        if (!info?.parameters.isNullOrEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = cardBg,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    info!!.parameters.forEachIndexed { idx, param ->
                                        if (idx > 0) {
                                            Box(
                                                Modifier
                                                    .width(0.8.dp)
                                                    .height(16.dp)
                                                    .background(dividerColor),
                                            )
                                        }
                                        Box(
                                            modifier = Modifier.weight(1f),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = buildAnnotatedString {
                                                    param.prefix?.let {
                                                        withStyle(SpanStyle(color = mutedText, fontWeight = FontWeight.Normal)) {
                                                            append(it)
                                                        }
                                                    }
                                                    withStyle(SpanStyle(color = cs.onSurface, fontWeight = FontWeight.SemiBold)) {
                                                        append(param.value)
                                                    }
                                                    param.suffix?.let {
                                                        withStyle(SpanStyle(color = mutedText, fontWeight = FontWeight.Normal)) {
                                                            append(it)
                                                        }
                                                    }
                                                },
                                                fontSize = 12.5.sp,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider(color = dividerColor, thickness = 0.7.dp)
                    }

                    if (!info?.folder.isNullOrBlank()) {
                        Spacer(Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.Folder,
                                contentDescription = null,
                                tint = cs.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = info!!.folder!!,
                                fontSize = 14.sp,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!info?.album.isNullOrBlank()) {
                        Spacer(Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.Photo,
                                contentDescription = null,
                                tint = mutedText,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = "来自“${info!!.album}”图集",
                                fontSize = 14.sp,
                                color = mutedText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // 底部操作栏（对齐附图底部样式，右侧高亮 i 按钮点击收起）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    onClick = onShareOrDownload,
                    shape = CircleShape,
                    color = cardBg,
                    modifier = Modifier.size(NavigationBarSizes.viewerButtonSize),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (local) Icons.Outlined.Share else Icons.Outlined.Download,
                            contentDescription = if (local) "分享" else "保存到手机",
                            tint = cs.onSurface,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }

                if (local || canDelete) {
                    Surface(
                        shape = CircleShape,
                        color = cardBg,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (local) {
                                IconButton(onClick = onToggleFavorite, modifier = Modifier.size(48.dp)) {
                                    Icon(
                                        if (favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                        contentDescription = if (favorite) "取消收藏" else "收藏",
                                        tint = if (favorite) Color(0xFFE53935) else cs.onSurface,
                                        modifier = Modifier.size(21.dp),
                                    )
                                }
                                if (!item.isVideo) {
                                    IconButton(onClick = onEdit, modifier = Modifier.size(48.dp)) {
                                        Icon(
                                            Icons.Outlined.Edit,
                                            contentDescription = "编辑",
                                            tint = cs.onSurface,
                                            modifier = Modifier.size(21.dp),
                                        )
                                    }
                                }
                            }
                            if (canDelete) {
                                IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                                    Icon(
                                        Icons.Outlined.Delete,
                                        contentDescription = "删除",
                                        tint = cs.onSurface,
                                        modifier = Modifier.size(21.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = cs.onSurface,
                    modifier = Modifier.size(NavigationBarSizes.viewerButtonSize),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Outlined.Info,
                            contentDescription = "收起信息",
                            tint = sheetBg,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
            }
        }
    }
}
