package com.yinsu.app.ui.gallery

import android.content.res.Configuration
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.yinsu.app.data.local.LocalThumb
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.ui.components.EmptyState
import com.yinsu.app.ui.components.NavigationBarSizes
import com.yinsu.app.ui.components.TransferPanel
import com.yinsu.app.ui.detail.cachedGroupLocation
import com.yinsu.app.ui.detail.cachedMotionPhotoState
import com.yinsu.app.ui.detail.detectMotionPhoto
import com.yinsu.app.ui.detail.hasMediaLocation
import com.yinsu.app.ui.detail.readGroupLocation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(
    onOpenMedia: (List<MediaItem>, Int) -> Unit,
    onSearch: () -> Unit = {},
    onDeviceScenes: () -> Unit = {},
    sideNav: Boolean = false,
    onSelectModeChange: (Boolean) -> Unit = {},
    viewerTransition: GalleryViewerTransition? = null,
    viewedPath: String? = null,
    vm: GalleryViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val conn by vm.conn.collectAsStateWithLifecycle()
    val cs = MaterialTheme.colorScheme
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val gridState = rememberLazyGridState()
    val snackbar = remember { SnackbarHostState() }

    val uploadVm: com.yinsu.app.ui.upload.UploadViewModel = hiltViewModel()
    val uploadUi by uploadVm.ui.collectAsStateWithLifecycle()
    val mediaPerm = com.yinsu.app.ui.permission.rememberMediaPermission()

    val items = when (ui.source) {
        GallerySource.Local -> ui.localItems
        GallerySource.Cloud -> ui.cloud.items
    }
    val isLocal = ui.source == GallerySource.Local
    val connected = conn.phase == ConnectionPhase.Connected
    val offline = !isLocal && (ui.cloud.firstError?.offline == true ||
        (ui.cloud.firstError == null && conn.phase == ConnectionPhase.Disconnected))
    val error = if (isLocal) ui.localError else ui.cloud.firstError?.message
    val loading = if (isLocal) ui.loadingLocal else ui.cloud.loading == CloudGalleryLoad.First ||
        (ui.cloud.endpoint == null && error == null && !offline)
    LaunchedEffect(ui.selectMode) { onSelectModeChange(ui.selectMode) }
    DisposableEffect(Unit) { onDispose { onSelectModeChange(false) } }

    // 回到桌面或被其他应用覆盖时退出选择模式，重进 App 不会停留在选中状态。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) {
        vm.exitSelect()
    }

    // 选择模式下按返回键先退出选择，而不是退出图库。
    androidx.activity.compose.BackHandler(enabled = ui.selectMode) { vm.exitSelect() }

    // 进入本地图库、权限变化、回到前台时同步手机相册；列表没变时不会重排网格。
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(mediaPerm.granted, isLocal, lifecycleOwner) {
        if (!mediaPerm.granted || !isLocal) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.loadLocal(force = true)
        }
    }

    // A local-only hotspot can reconnect while the app is in the background.
    LaunchedEffect(isLocal, lifecycleOwner) {
        if (!isLocal) lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.onCloudVisible()
        }
    }

    // 选择模式的操作提示与系统批量删除确认框。
    val selectMessage by vm.selectEvents.collectAsStateWithLifecycle(initialValue = "")
    LaunchedEffect(selectMessage) {
        if (selectMessage.isNotEmpty()) snackbar.showSnackbar(selectMessage)
    }
    val pendingDeleteRequest by vm.selectDeleteRequest.collectAsStateWithLifecycle()
    val deleteSelectLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        vm.selectDeleteCompleted(result.resultCode == android.app.Activity.RESULT_OK)
    }
    LaunchedEffect(pendingDeleteRequest) {
        pendingDeleteRequest?.let { request ->
            deleteSelectLauncher.launch(IntentSenderRequest.Builder(request).build())
        }
    }

    // 下滑把顶部栏收起，上滑显示；回到列表顶部一定显示，选择模式下不隐藏。
    var topBarVisible by remember { mutableStateOf(true) }
    LaunchedEffect(gridState) {
        var lastOffset = gridState.firstVisibleItemScrollOffset
        var lastIndex = gridState.firstVisibleItemIndex
        snapshotFlow {
            Triple(gridState.isScrollInProgress, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset)
        }.collect { (scrolling, index, offset) ->
            if (!scrolling) return@collect
            if (index == 0 && offset == 0) {
                topBarVisible = true
            } else if (index > lastIndex || (index == lastIndex && offset > lastOffset)) {
                topBarVisible = false
            } else if (index < lastIndex || (index == lastIndex && offset < lastOffset)) {
                topBarVisible = true
            }
            lastIndex = index
            lastOffset = offset
        }
    }

    LaunchedEffect(uploadUi.message) {
        uploadUi.message?.let {
            snackbar.showSnackbar(it)
            uploadVm.clearMessage()
            vm.refreshAfterMutation()
        }
    }

    LaunchedEffect(ui.transfer.active) {
        if (!ui.transfer.active) {
            vm.lastMessage?.let {
                snackbar.showSnackbar(it)
                vm.clearMessage()
            }
        }
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val gridTopPadding = statusTop + if (ui.selectMode) 62.dp else 54.dp
    val gridBottomPadding = navBottom + if (sideNav && !ui.selectMode) 12.dp else NavigationBarSizes.contentClearance
    val gridTopInset = statusTop + 54.dp
    val showTopBar = ui.selectMode || topBarVisible
    val topBarShift by animateDpAsState(
        targetValue = if (showTopBar) 0.dp else -(gridTopInset + 16.dp),
        animationSpec = tween(durationMillis = 220, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "topBarShift",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background),
    ) {
        when {
            offline && !loading && items.isEmpty() -> Box(
                Modifier
                    .fillMaxSize()
                    .padding(top = gridTopPadding, bottom = gridBottomPadding),
            ) {
                EmptyState(
                    title = "还没有连接到设备",
                    hint = "请确认手机已连接 WiFi「GreatProduct」，再点重新连接",
                    actionLabel = "重新连接",
                    onAction = vm::reconnectCloud,
                    icon = {
                        Box(
                            Modifier
                                .padding(bottom = 14.dp)
                                .size(64.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(cs.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Outlined.WifiOff,
                                null,
                                tint = cs.primary,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    },
                )
            }

            loading && items.isEmpty() -> Box(
                Modifier
                    .fillMaxSize()
                    .padding(top = gridTopPadding, bottom = gridBottomPadding),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            error != null && items.isEmpty() -> Box(
                Modifier
                    .fillMaxSize()
                    .padding(top = gridTopPadding, bottom = gridBottomPadding),
            ) {
                EmptyState(
                    title = "加载失败",
                    hint = error,
                    actionLabel = "重试",
                    onAction = { vm.refresh() },
                )
            }

            ui.source == GallerySource.Local && !mediaPerm.granted -> Box(
                Modifier
                    .fillMaxSize()
                    .padding(top = gridTopPadding, bottom = gridBottomPadding, start = 40.dp, end = 40.dp),
                contentAlignment = Alignment.Center,
            ) {
                com.yinsu.app.ui.permission.MediaPermissionCard(
                    onRequest = mediaPerm.request,
                )
            }

            items.isEmpty() -> Box(
                Modifier
                    .fillMaxSize()
                    .padding(top = gridTopPadding, bottom = gridBottomPadding),
            ) {
                EmptyState(
                    title = if (ui.source == GallerySource.Local) "本地暂无照片" else "暂无媒体",
                    hint = if (ui.source == GallerySource.Local)
                        "手机相册里的照片会显示在这里"
                    else
                        "把手机照片上传到设备后会显示在这里",
                    icon = {
                        Box(
                            Modifier
                                .padding(bottom = 14.dp)
                                .size(64.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(cs.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (ui.source == GallerySource.Local) Icons.Outlined.PhotoLibrary
                                else Icons.Outlined.GridView,
                                null,
                                tint = cs.primary,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    },
                )
            }

            else -> {
                val context = LocalContext.current
                val locationGranted = remember(mediaPerm.granted) { hasMediaLocation(context) }
                val density = LocalDensity.current
                val gridLayoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
                val scope = rememberCoroutineScope()
                val yearGroups = remember(items) { buildGalleryGroups(items, GroupGranularity.Year) }

                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val viewportWidthPx = with(density) { maxWidth.toPx() }
                    val usableHeightPx = with(density) {
                        (maxHeight - gridTopPadding - gridBottomPadding).coerceAtLeast(100.dp).toPx()
                    }
                    val tiers = remember(yearGroups, viewportWidthPx, usableHeightPx) {
                        computeZoomTiers(yearGroups, viewportWidthPx, usableHeightPx, density)
                    }
                    val safeTierIndex = ui.zoom.indexFor(landscape, tiers)
                    val columns = tiers[safeTierIndex]
                    val granularity = granularityForColumns(columns)
                    val groups = remember(items, granularity, yearGroups) {
                        if (granularity == GroupGranularity.Year) yearGroups
                        else buildGalleryGroups(items, granularity)
                    }
                    val dense = columns >= 8
                    val spacing = spacingForColumns(columns)
                    val denseGroups = remember(groups, columns) {
                        if (dense) groups.map { (label, media) -> label to media.chunked(columns) } else emptyList()
                    }
                    val denseRows = remember(denseGroups) {
                        buildList<List<MediaItem>?> {
                            denseGroups.forEach { (label, rows) ->
                                if (label != null) add(null)
                                addAll(rows)
                            }
                        }
                    }
                    val corner = cornerForColumns(columns)
                    val headerHeight = headerHeightForColumns(columns)

                    var visualScale by remember { mutableFloatStateOf(1f) }
                    var pivotX by remember { mutableFloatStateOf(0.5f) }
                    var pivotY by remember { mutableFloatStateOf(0.5f) }
                    var rawPinch by remember { mutableFloatStateOf(1f) }
                    var committedThisGesture by remember { mutableStateOf(false) }
                    var reboundJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
                    var pendingAnchorPath by remember { mutableStateOf<String?>(null) }
                    var pendingResetTop by remember { mutableStateOf(false) }
                    var dragAnchorPath by remember { mutableStateOf<String?>(null) }

                    // 网格索引映射：用于在切换列数后把中心锚点照片滚动回视野
                    val gridItems = remember(groups, dense) {
                        if (dense) return@remember emptyList()
                        buildList<MediaItem?>(items.size + groups.size) {
                            groups.forEach { (label, list) ->
                                if (label != null) add(null)
                                addAll(list)
                            }
                        }
                    }
                    val gridContentCount = if (dense) denseRows.size else gridItems.size
                    val canAutoAppend = !isLocal && connected && ui.cloud.canAutoAppend
                    LaunchedEffect(canAutoAppend, ui.cloud.nextOffset, gridContentCount, dense) {
                        if (!canAutoAppend) return@LaunchedEffect
                        snapshotFlow {
                            val layout = gridState.layoutInfo
                            val last = layout.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
                            val threshold = if (dense) 2 else 6
                            layout.totalItemsCount == gridContentCount && last >= 0 &&
                                last >= gridContentCount - threshold
                        }.first { it }
                        vm.loadMoreCloud()
                    }
                    val liveBadges = remember(items) { mutableStateMapOf<String, Boolean>() }
                    if (isLocal && columns < 8) {
                        LaunchedEffect(gridState, gridItems) {
                            // First draw thumbnails. Only probe visible photos once scrolling settles.
                            snapshotFlow {
                                if (gridState.isScrollInProgress) null else {
                                    gridState.layoutInfo.visibleItemsInfo.mapNotNull { visible ->
                                        gridItems.getOrNull(visible.index)?.takeIf { it.path == visible.key && !it.isVideo }
                                    }
                                }
                            }.collectLatest { visible ->
                                if (visible.isNullOrEmpty()) return@collectLatest
                                delay(650)
                                for (item in visible) {
                                    val cached = cachedMotionPhotoState(item.path)
                                    if (cached != false && liveBadges[item.path] != true) {
                                        if (cached == true || detectMotionPhoto(context, item) != null) {
                                            liveBadges[item.path] = true
                                        }
                                        delay(24)
                                    }
                                }
                            }
                        }
                    }

                    fun anchorPathAt(fractionY: Float): String? {
                        val visible = gridState.layoutInfo.visibleItemsInfo
                        if (visible.isEmpty()) return null
                        val targetY = (gridState.layoutInfo.viewportStartOffset +
                            (gridState.layoutInfo.viewportEndOffset - gridState.layoutInfo.viewportStartOffset) * fractionY).toInt()
                        val closest = visible
                            .filter { if (dense) denseRows.getOrNull(it.index) != null else gridItems.getOrNull(it.index) != null }
                            .minByOrNull { kotlin.math.abs(it.offset.y + it.size.height / 2 - targetY) }
                        return closest?.let {
                            if (dense) denseRows.getOrNull(it.index)?.getOrNull(columns / 2)?.path
                                ?: denseRows.getOrNull(it.index)?.firstOrNull()?.path
                            else gridItems.getOrNull(it.index)?.path
                        }
                    }

                    LaunchedEffect(viewedPath, safeTierIndex, groups) {
                        if (viewedPath == null || viewerTransition?.bounds(viewedPath) != null) return@LaunchedEffect
                        val index = if (dense) denseRows.indexOfFirst { row -> row?.any { it.path == viewedPath } == true }
                        else gridItems.indexOfFirst { it?.path == viewedPath }
                        if (index >= 0) gridState.scrollToItem(index)
                    }

                    LaunchedEffect(safeTierIndex, groups) {
                        if (pendingResetTop) {
                            pendingResetTop = false
                            pendingAnchorPath = null
                            gridState.scrollToItem(0)
                        } else {
                            val anchor = pendingAnchorPath
                            if (anchor != null) {
                                pendingAnchorPath = null
                                val idx = if (dense) denseRows.indexOfFirst { row -> row?.any { it.path == anchor } == true }
                                else gridItems.indexOfFirst { it?.path == anchor }
                                if (idx >= 0) gridState.scrollToItem(idx)
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds()
                            .dragSelectOverlay(
                                hitTest = { x, y ->
                                    // 手指坐标是屏幕坐标；格子 offset 是内容坐标（不含网格内边距），
                                    // 用 viewportStartOffset 与水平内边距换算后再比较。
                                    val info = gridState.layoutInfo
                                    val cx = x - with(density) { 3.dp.toPx() }
                                    val cy = y + info.viewportStartOffset
                                    info.visibleItemsInfo.firstOrNull {
                                        cx >= it.offset.x && cx < it.offset.x + it.size.width &&
                                            cy >= it.offset.y && cy < it.offset.y + it.size.height
                                    }?.let { hit ->
                                        if (dense) {
                                            val gapPx = with(density) { spacing.roundToPx() }
                                            val pitch = (hit.size.width + gapPx).toFloat() / columns
                                            val relativeX = if (gridLayoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) {
                                                hit.offset.x + hit.size.width - cx - 1f
                                            } else cx - hit.offset.x
                                            val col = (relativeX / pitch).toInt()
                                            denseRows.getOrNull(hit.index)?.getOrNull(col)?.path
                                        } else gridItems.getOrNull(hit.index)?.path?.takeIf { hit.key == it }
                                    }
                                },
                                onSelectRange = { anchor, current -> vm.dragSelect(anchor, current) },
                                onAnchor = { dragAnchorPath = it },
                                gridState = gridState,
                                topMarginPx = with(density) { gridTopPadding.toPx() },
                            )
                            .galleryPinchGesture(
                                enabled = !ui.selectMode,
                                onPinchDelta = { zoomChange, px, py ->
                                    reboundJob?.cancel()
                                    if (committedThisGesture) return@galleryPinchGesture
                                    pivotX = px
                                    pivotY = py
                                    rawPinch = (rawPinch * zoomChange).coerceIn(0.45f, 2.5f)

                                    if (safeTierIndex == 0 && rawPinch > 1f) {
                                        // 已经是一行 3 张时继续放大：带阻尼的弹性放大，松手后回弹成 3 张
                                        visualScale = (1f + (rawPinch - 1f) * 0.35f).coerceIn(1f, 1.48f)
                                    } else if (rawPinch <= 0.80f && safeTierIndex < tiers.lastIndex) {
                                        // 每次捏合只进一档，避免一捏直跳到底
                                        committedThisGesture = true
                                        val nextTier = safeTierIndex + 1
                                        if (nextTier == tiers.lastIndex) {
                                            pendingResetTop = true
                                        } else {
                                            pendingAnchorPath = anchorPathAt(py)
                                        }
                                        visualScale = 1f
                                        vm.setZoomTier(landscape, nextTier)
                                    } else if (rawPinch >= 1.25f && safeTierIndex > 0) {
                                        // 每次张开只退一档
                                        committedThisGesture = true
                                        pendingAnchorPath = anchorPathAt(py)
                                        visualScale = 1f
                                        vm.setZoomTier(landscape, safeTierIndex - 1)
                                    } else {
                                        visualScale = (1f + (rawPinch - 1f) * 0.20f).coerceIn(0.90f, 1.10f)
                                    }
                                },
                                onPinchEnd = {
                                    rawPinch = 1f
                                    committedThisGesture = false
                                    if (visualScale != 1f) {
                                        reboundJob?.cancel()
                                        reboundJob = scope.launch {
                                            animate(
                                                initialValue = visualScale,
                                                targetValue = 1f,
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMedium,
                                                ),
                                            ) { value, _ -> visualScale = value }
                                            visualScale = 1f
                                        }
                                    }
                                },
                            ),
                    ) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(columns),
                            contentPadding = PaddingValues(
                                start = 3.dp,
                                end = 3.dp,
                                top = gridTopPadding,
                                bottom = gridBottomPadding,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(spacing),
                            verticalArrangement = Arrangement.spacedBy(spacing),
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = visualScale
                                    scaleY = visualScale
                                    transformOrigin = TransformOrigin(pivotX, pivotY)
                                },
                        ) {
                            groups.forEachIndexed { groupIdx, (label, list) ->
                                if (label != null) {
                                    item(
                                        key = "hdr_${granularity.name}_${groupIdx}_$label",
                                        span = { GridItemSpan(columns) },
                                        contentType = "header",
                                    ) {
                                        if (columns >= 8) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(headerHeight)
                                                    .padding(start = 8.dp),
                                                contentAlignment = Alignment.CenterStart,
                                            ) {
                                                Surface(
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = cs.surfaceContainerHighest.copy(alpha = 0.92f),
                                                ) {
                                                    Text(
                                                        label,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = cs.onSurface,
                                                    )
                                                }
                                            }
                                        } else {
                                            val groupKey = "${granularity.name}_${label}_${list.firstOrNull()?.path.orEmpty()}"
                                            DateGroupHeader(
                                                label = label,
                                                groupKey = groupKey,
                                                items = list,
                                                locationGranted = locationGranted,
                                                gridState = gridState,
                                            )
                                        }
                                    }
                                }
                                if (dense) {
                                    items(
                                        items = denseGroups[groupIdx].second,
                                        key = { "dense_row_${it.first().path}" },
                                        span = { GridItemSpan(columns) },
                                        contentType = { "media_row" },
                                    ) { row ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(spacing),
                                        ) {
                                            row.forEach { item ->
                                                val selected = item.path in ui.selected
                                                Box(Modifier.weight(1f).aspectRatio(1f).viewerThumbnail(item.path, viewerTransition)) {
                                                    GalleryThumbnail(
                                                        item = item,
                                                        model = thumbModelFor(item, columns, vm::cloudThumbUrl),
                                                        iconSize = 14.dp,
                                                        modifier = Modifier.fillMaxSize()
                                                            .clickable(interactionSource = null, indication = null) {
                                                                if (ui.selectMode) vm.toggleSelect(item.path)
                                                                else onOpenMedia(items, items.indexOf(item))
                                                            },
                                                    )
                                                    if (selected) Box(Modifier.matchParentSize().background(cs.primary.copy(alpha = 0.18f)))
                                                }
                                            }
                                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                                        }
                                    }
                                } else items(
                                    items = list,
                                    key = { it.path },
                                    contentType = { "media" },
                                ) { item ->
                                    MediaCell(
                                        item = item,
                                        model = thumbModelFor(item, columns, vm::cloudThumbUrl),
                                        cornerRadius = corner,
                                        viewerTransition = viewerTransition,
                                        showBadge = columns < 8,
                                        isLive = columns < 8 && isLocal && liveBadges[item.path] == true,
                                        selected = item.path in ui.selected,
                                        selectMode = ui.selectMode,
                                        onClick = {
                                            if (ui.selectMode) vm.toggleSelect(item.path)
                                            else onOpenMedia(items, items.indexOf(item))
                                        },
                                        onSelect = {
                                            if (ui.selectMode) vm.toggleSelect(item.path)
                                            else vm.enterSelect(item.path)
                                        },
                                        onLongClick = { vm.enterSelect(item.path) },
                                    )
                                }
                            }
                            if (!isLocal) {
                                val footerFailure = ui.cloud.firstError ?: ui.cloud.appendError ?:
                                    CloudGalleryFailure.Offline.takeIf { conn.phase == ConnectionPhase.Disconnected }
                                if (ui.cloud.loading != null || footerFailure != null) {
                                    item(key = "cloud_gallery_footer", span = { GridItemSpan(columns) }) {
                                        CloudGalleryFooter(
                                            loading = ui.cloud.loading != null,
                                            failure = footerFailure,
                                            append = ui.cloud.appendError != null,
                                            onRetry = if (ui.cloud.appendError != null) vm::retryMoreCloud else vm::refresh,
                                        )
                                    }
                                }
                            }
                        }
                        GalleryFastScroller(
                            gridState = gridState,
                            groups = groups,
                            itemsAreRows = dense,
                            columns = columns,
                            spacing = spacing,
                            headerHeight = headerHeight,
                            topClearance = gridTopPadding,
                            bottomClearance = gridBottomPadding,
                            gridTopPadding = gridTopPadding,
                            gridBottomPadding = gridBottomPadding,
                        )

                    }
                }
            }
        }

        // 顶部渐变遮罩 + 悬浮单行标题栏（方案 A）
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(gridTopPadding + 16.dp)
                .graphicsLayer { translationY = topBarShift.toPx() }
                .background(
                    Brush.verticalGradient(
                        listOf(
                            cs.background.copy(alpha = 0.86f),
                            cs.background.copy(alpha = 0.52f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .graphicsLayer { translationY = topBarShift.toPx() }
                .padding(start = 14.dp, end = 14.dp, top = if (ui.selectMode) 6.dp else 0.dp),
        ) {
            if (ui.selectMode) {
                SelectTopBar(
                    selectedCount = ui.selected.size,
                    onClose = vm::exitSelect,
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "图库",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                        color = cs.onBackground,
                    )
                    Spacer(Modifier.width(10.dp))
                    CompactSourceSwitch(
                        source = ui.source,
                        onSelect = vm::switchSource,
                    )
                    Spacer(Modifier.weight(1f))
                    if (isLocal) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .shadow(3.dp, CircleShape, clip = false,
                                    ambientColor = Color.Black.copy(alpha = 0.08f),
                                    spotColor = Color.Black.copy(alpha = 0.12f))
                                .clip(CircleShape)
                                .background(cs.background)
                                .clickable(onClick = onSearch),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Outlined.Search,
                                contentDescription = "搜索本地照片",
                                tint = cs.onSurface,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                    }
                    if (ui.source == GallerySource.Cloud) {
                        GlassCircleButton(
                            icon = Icons.Outlined.Search,
                            contentDescription = "设备分类相册",
                            onClick = onDeviceScenes,
                        )
                        Spacer(Modifier.width(8.dp))
                        com.yinsu.app.ui.upload.UploadLauncher(
                            vm = uploadVm,
                            onFilesPicked = { },
                        ) { launch ->
                            GlassCircleButton(
                                icon = Icons.Outlined.Upload,
                                contentDescription = "上传",
                                onClick = launch,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    if (!isLocal) {
                        GlassCircleButton(
                            icon = Icons.Outlined.Refresh,
                            contentDescription = "刷新",
                            onClick = { vm.refresh() },
                        )
                    }
                }
            }

            if (uploadUi.active) {
                Spacer(Modifier.height(6.dp))
                TransferPanel(
                    title = "正在上传到设备",
                    fileName = uploadUi.currentFile,
                    current = uploadUi.sent,
                    total = uploadUi.total,
                    detail = "${uploadUi.index} / ${uploadUi.count}",
                )
            } else if (ui.transfer.active) {
                Spacer(Modifier.height(6.dp))
                TransferPanel(
                    title = ui.transfer.title,
                    fileName = ui.transfer.fileName,
                    current = ui.transfer.current,
                    total = ui.transfer.total,
                    detail = "${ui.transfer.index} / ${ui.transfer.count}",
                )
            }
        }

        if (ui.selectMode) {
            val context = LocalContext.current
            SelectActionBar(
                isLocal = isLocal,
                onShare = { vm.shareSelected(context) },
                onFavorite = vm::favoriteSelected,
                onCreate = vm::createSelected,
                onDelete = vm::deleteSelected,
                vertical = sideNav,
                modifier = if (sideNav) {
                    Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = (-65).dp)
                } else {
                    Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = NavigationBarSizes.bottomMargin)
                },
            )
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = NavigationBarSizes.contentClearance),
        )
    }
}

@Composable
private fun CompactSourceSwitch(
    source: GallerySource,
    onSelect: (GallerySource) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val shellBg = if (isDark) cs.surfaceContainerHigh.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.74f)
    val borderColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.75f)
    val shape = RoundedCornerShape(100.dp)

    Row(
        modifier = Modifier
            .height(36.dp)
            .shadow(3.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.12f))
            .clip(shape)
            .background(shellBg)
            .border(0.7.dp, borderColor, shape)
            .padding(2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(GallerySource.Local to "本地", GallerySource.Cloud to "云端").forEach { (item, label) ->
            val selected = source == item
            val bg = if (selected) cs.primary else Color.Transparent
            val fg = if (selected) com.yinsu.app.ui.theme.onPrimaryFor(cs.primary) else cs.onSurfaceVariant
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(100.dp))
                    .background(bg)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = fg,
                )
            }
        }
    }
}

@Composable
private fun GlassCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 19.dp,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val bg = if (isDark) cs.surfaceContainerHigh.copy(alpha = 0.76f) else Color.White.copy(alpha = 0.76f)
    val borderColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.78f)

    Box(
        modifier = modifier
            .size(38.dp)
            .shadow(3.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.12f))
            .clip(CircleShape)
            .background(bg)
            .border(0.7.dp, borderColor, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = cs.onSurface,
            modifier = Modifier.size(iconSize),
        )
    }
}

private fun thumbModelFor(
    item: MediaItem,
    columns: Int,
    cloudThumbUrl: (MediaItem, Int) -> String,
): Any {
    if (item.path.startsWith("content://")) {
        // Keep the existing 3/5-column cache key and use smaller thumbnails in dense views.
        val size = if (columns >= 8) 128 else 256
        return LocalThumb(item.path, item.isVideo, size, gridRequest = true)
    }
    val cloudSize = if (columns >= 8) 160 else 400
    return cloudThumbUrl(item, cloudSize)
}

@Composable
private fun CloudGalleryFooter(loading: Boolean, failure: CloudGalleryFailure?, append: Boolean, onRetry: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else if (failure != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = when {
                        failure.offline -> "设备未连接"
                        append -> "加载更多失败"
                        else -> "刷新失败"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(failure.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onRetry) { Text(if (failure.offline) "重新连接" else "重试") }
            }
        }
    }
}

@Composable
private fun GalleryThumbnail(item: MediaItem, model: Any, iconSize: Dp, modifier: Modifier = Modifier) {
    val cloud = !item.path.startsWith("content://")
    val cs = MaterialTheme.colorScheme
    var loaded by remember(model) { mutableStateOf(false) }
    var failed by remember(model) { mutableStateOf(false) }
    Box(modifier.background(cs.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        if (cloud && !loaded) {
            Icon(
                if (failed) Icons.Outlined.ImageNotSupported else Icons.Outlined.Photo,
                contentDescription = if (failed) "缩略图不可用" else null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(iconSize),
            )
        }
        AsyncImage(
            model = model,
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
            onLoading = { if (cloud) { loaded = false; failed = false } },
            onSuccess = { if (cloud) loaded = true },
            onError = { if (cloud) { loaded = false; failed = true } },
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MediaCell(
    item: MediaItem,
    model: Any,
    cornerRadius: Dp,
    viewerTransition: GalleryViewerTransition?,
    showBadge: Boolean,
    isLive: Boolean,
    selected: Boolean,
    selectMode: Boolean,
    onClick: () -> Unit,
    onSelect: () -> Unit,
    onLongClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val shapeModifier = if (cornerRadius > 0.dp) Modifier.clip(RoundedCornerShape(cornerRadius)) else Modifier
    val clickModifier = if (showBadge) {
        Modifier.combinedClickable(
            interactionSource = null,
            indication = null,
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        Modifier.clickable(
            interactionSource = null,
            indication = null,
            onClick = onClick,
        )
    }
    val checkModifier = if (showBadge && (selectMode || selected)) {
        Modifier
            .padding(4.dp)
            .size(22.dp)
            .clip(CircleShape)
            .background(if (selected) cs.primary else Color.Black.copy(alpha = 0.26f))
            .border(1.2.dp, Color.White.copy(alpha = 0.9f), CircleShape)
            .semantics { contentDescription = if (selected) "已选中 ${item.name}" else "选择 ${item.name}" }
            .clickable(interactionSource = null, indication = null, onClick = onSelect)
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .viewerThumbnail(item.path, viewerTransition)
            .then(shapeModifier)
            .background(cs.surfaceContainerHigh)
            .then(clickModifier),
    ) {
        GalleryThumbnail(item, model, iconSize = 24.dp, modifier = Modifier.fillMaxSize())
        if (item.isVideo && showBadge) {
            val durText = item.durationSec?.let { formatDuration(it) }.orEmpty()
            if (durText.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(100.dp))
                        .background(Color(0x88000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        durText,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        } else if (isLive) {
            LiveGridIcon(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
            )
        }
        if (selected) {
            Box(
                Modifier
                    .matchParentSize()
                    .background(cs.primary.copy(alpha = 0.18f)),
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .then(checkModifier),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    Icons.Filled.Check,
                    null,
                    tint = com.yinsu.app.ui.theme.onPrimaryFor(cs.primary),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/**
 * 图库拖动连选覆盖层：只有「按住超过长按时长且未滑出触摸 slop」才接管手势。
 * 接管后按位置命中格子持续连选，手指靠近上下边缘时自动滚动网格；
 * 普通点击、滚动、格子自身长按不受影响。
 */
@Composable
private fun Modifier.dragSelectOverlay(
    hitTest: (Float, Float) -> String?,
    onSelectRange: (String, String) -> Unit,
    onAnchor: (String?) -> Unit,
    gridState: LazyGridState,
    topMarginPx: Float,
): Modifier {
    val hitCb by rememberUpdatedState(hitTest)
    val rangeCb by rememberUpdatedState(onSelectRange)
    val anchorCb by rememberUpdatedState(onAnchor)
    return this.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            val anchor = hitCb(down.position.x, down.position.y) ?: return@awaitEachGesture
            anchorCb(anchor)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    change.consume()
                    val x = change.position.x
                    val y = change.position.y
                    hitCb(x, y)?.let { rangeCb(anchor, it) }
                    // 贴近上下边缘时按超出距离滚动
                    val viewport = gridState.layoutInfo
                    when {
                        y < topMarginPx + 48f -> gridState.dispatchRawDelta(-(topMarginPx + 48f - y) / 6f)
                        y > viewport.viewportEndOffset - 48f -> gridState.dispatchRawDelta((y - (viewport.viewportEndOffset - 48f)) / 6f)
                    }
                }
            } finally {
                anchorCb(null)
            }
        }
    }
}

@Composable
private fun SelectTopBar(
    selectedCount: Int,
    onClose: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val bg = if (isDark) cs.surfaceContainerHigh.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.9f)
    val borderColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.8f)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .shadow(4.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.14f))
            .clip(shape)
            .background(bg)
            .border(0.7.dp, borderColor, shape)
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "已选择 $selectedCount 项",
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClose) { Text("取消") }
    }
}

@Composable
private fun SelectActionBar(
    isLocal: Boolean,
    onShare: () -> Unit,
    onFavorite: () -> Unit,
    onCreate: () -> Unit,
    onDelete: () -> Unit,
    vertical: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val bg = if (isDark) cs.surfaceContainerHigh.copy(alpha = 0.82f) else Color.White.copy(alpha = 0.82f)
    val borderColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.65f)
    val shape = RoundedCornerShape(30.dp)
    if (vertical) {
        Column(
            modifier = modifier
                .width(58.dp)
                .height(NavigationBarSizes.railHeight)
                .shadow(8.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.16f))
                .clip(shape)
                .background(bg)
                .border(0.7.dp, borderColor, shape)
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SelectActionItemVertical(Icons.Outlined.Share, "分享", onShare)
            if (isLocal) SelectActionItemVertical(Icons.Outlined.FavoriteBorder, "收藏", onFavorite)
            SelectActionItemVertical(Icons.Outlined.Edit, "创作", onCreate)
            SelectActionItemVertical(Icons.Outlined.Delete, "删除", onDelete)
        }
    } else {
        Row(
            modifier = modifier
                .width((minOf(
                    androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp,
                    androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp,
                ) - 56).coerceIn(260, 360).dp)
                .shadow(8.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.16f))
                .clip(shape)
                .background(bg)
                .border(0.7.dp, borderColor, shape)
                .height(NavigationBarSizes.bottomHeight)
                .padding(horizontal = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectActionItem(Icons.Outlined.Share, "分享", onShare)
            if (isLocal) SelectActionItem(Icons.Outlined.FavoriteBorder, "收藏", onFavorite)
            SelectActionItem(Icons.Outlined.Edit, "创作", onCreate)
            SelectActionItem(Icons.Outlined.Delete, "删除", onDelete)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.SelectActionItemVertical(icon: ImageVector, label: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
    ) {
        Icon(icon, label, tint = cs.onSurface, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(0.dp))
        Text(label, fontSize = 10.sp, lineHeight = 11.sp, color = cs.onSurface)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.SelectActionItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
    ) {
        Icon(icon, label, tint = cs.onSurface, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(0.dp))
        Text(label, fontSize = 10.sp, lineHeight = 11.sp, color = cs.onSurface)
    }
}

private fun formatDuration(sec: Double): String {
    val s = sec.toInt()
    val h = s / 3600
    val m = (s % 3600) / 60
    val rem = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, rem) else "%02d:%02d".format(m, rem)
}

@Composable
private fun DateGroupHeader(
    label: String,
    groupKey: String,
    items: List<MediaItem>,
    locationGranted: Boolean,
    gridState: LazyGridState,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    var location by remember(groupKey, locationGranted) {
        mutableStateOf(if (locationGranted) cachedGroupLocation(groupKey) else null)
    }
    if (locationGranted && location == null) {
        LaunchedEffect(groupKey, gridState) {
            snapshotFlow { !gridState.isScrollInProgress }.collectLatest { idle ->
                if (!idle) return@collectLatest
                delay(1_000)
                location = readGroupLocation(context, groupKey, items, true)
            }
        }
    }
    Text(
        text = if (location != null) "$label • $location" else label,
        modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp, end = 14.dp),
        fontSize = 13.5.sp,
        fontWeight = FontWeight.Medium,
        color = cs.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun LiveGridIcon(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(Color(0x55000000)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(15.dp)) {
            val stroke = 1.4.dp.toPx()
            val dash = 1.6.dp.toPx()
            val gap = 1.6.dp.toPx()
            drawCircle(
                color = Color.White,
                radius = size.minDimension * 0.45f,
                style = Stroke(
                    width = stroke,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, gap), 0f),
                ),
            )
            drawCircle(
                color = Color.White,
                radius = size.minDimension * 0.25f,
                style = Stroke(width = stroke),
            )
            drawCircle(
                color = Color.White,
                radius = size.minDimension * 0.11f,
            )
        }
    }
}
