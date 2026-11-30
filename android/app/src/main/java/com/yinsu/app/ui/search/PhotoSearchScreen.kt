package com.yinsu.app.ui.search

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.yinsu.app.data.local.LocalThumb
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.ui.gallery.GalleryViewerTransition
import com.yinsu.app.ui.gallery.viewerThumbnail
import com.yinsu.app.ui.permission.MediaPermissionCard

@Composable
internal fun PhotoSearchScreen(
    onClose: () -> Unit,
    onOpen: (List<MediaItem>, Int) -> Unit,
    transition: GalleryViewerTransition,
    warmVm: PhotoSearchViewModel,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var album by rememberSaveable { mutableStateOf<String?>(null) }
    // Which category's full page ("全部") is open; null = search home.
    var overview by rememberSaveable { mutableStateOf<String?>(null) }
    val photoPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE
    fun hasFullAccess(): Boolean = context.checkSelfPermission(photoPermission) == PackageManager.PERMISSION_GRANTED
    fun hasAccess(): Boolean = hasFullAccess() ||
        (Build.VERSION.SDK_INT >= 34 && context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    var granted by remember { mutableStateOf(hasAccess()) }
    var fullAccess by remember { mutableStateOf(hasFullAccess()) }
    val limitedVm: PhotoSearchViewModel = hiltViewModel()
    val vm = if (fullAccess) warmVm else limitedVm
    val state by vm.state.collectAsStateWithLifecycle()
    fun updateAccess() {
        granted = hasAccess()
        fullAccess = hasFullAccess()
        if (!fullAccess) {
            warmVm.refresh(false)
            limitedVm.refresh(granted, fullAccess = false)
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        updateAccess()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { updateAccess() }
    // This runs on each route entry; the full-access VM already has a drawable snapshot.
    LaunchedEffect(vm, granted) { vm.refresh(granted, fullAccess = fullAccess) }
    DisposableEffect(context, vm, granted, fullAccess) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (hasFullAccess() != fullAccess || hasAccess() != granted) updateAccess()
                else vm.refresh(granted, debounce = true, fullAccess = fullAccess)
            }
        }
        if (granted) context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        onDispose { if (granted) context.contentResolver.unregisterContentObserver(observer) }
    }
    LaunchedEffect(vm, query, album) { vm.filter(query, album) }
    val home = remember(state.albums, state.sections) { homeSections(state.albums, state.sections) }
    // The home scroll position lives here so returning from a full page restores it.
    val homeScroll = rememberScrollState()
    val browsing = query.isBlank() && album == null && overview == null
    // Back walks back one level at a time: album -> full page -> search home (unchanged
    // position) -> leave the search page.
    BackHandler(enabled = !browsing) {
        when {
            album != null -> album = null
            overview != null -> overview = null
            else -> query = ""
        }
    }
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
    ) {
        // Tapping anywhere above the search bar retracts the keyboard and clears field focus.
        // Tapping the field re-focuses it, so the keyboard comes back.
        val tapInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .clickable(interactionSource = tapInteraction, indication = null) {
                    keyboard?.hide()
                    focusManager.clearFocus(false)
                },
        ) {
            when {
                !granted -> Box(Modifier.align(Alignment.Center).padding(32.dp)) {
                    MediaPermissionCard {
                        permissions.launch(if (Build.VERSION.SDK_INT >= 34) arrayOf(photoPermission, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) else arrayOf(photoPermission))
                    }
                }
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.error && state.photos.isEmpty() -> TextButton({ vm.refresh(granted, fullAccess = fullAccess) }, Modifier.align(Alignment.Center)) { Text("加载失败，点此重试") }
                browsing && home.isNotEmpty() -> SearchHome(
                    home = home,
                    photos = state.photos,
                    scroll = homeScroll,
                    onAll = { overview = it.title; keyboard?.hide() },
                    onSelect = { album = it; keyboard?.hide() },
                )
                browsing -> Text("没有可搜索的本地照片", Modifier.align(Alignment.Center))
                album == null && overview != null && query.isBlank() -> {
                    val section = home.firstOrNull { it.title == overview }
                    if (section != null) OverviewPage(
                        section = section,
                        photos = state.photos,
                        hiddenCount = if (section.title == "人物") state.hiddenFaceCount else 0,
                        onRestoreHidden = vm::restoreHiddenPeople,
                        onBack = { overview = null },
                        onSelect = { album = it; keyboard?.hide() },
                    )
                    else TextButton({ overview = null }, Modifier.align(Alignment.Center)) { Text("返回搜索") }
                }
                else -> Column {
                    val results = state.results
                    val currentAlbumId = album
                    val allEntries = state.albums + state.sections.flatMap { it.entries }
                    val currentEntry = currentAlbumId?.let { id -> allEntries.firstOrNull { it.id == id } }
                    val isPersonAlbum = currentAlbumId != null && currentAlbumId.startsWith("person_")
                    val heading = currentEntry?.let {
                        if (it.id.startsWith("person_")) "人物 · ${it.title}" else it.title
                    } ?: "搜索结果"
                    var showRenameDialog by remember { mutableStateOf(false) }
                    var showMergeDialog by remember { mutableStateOf(false) }
                    var showHideDialog by remember { mutableStateOf(false) }
                    var renameDraft by remember(currentAlbumId) {
                        mutableStateOf(
                            currentEntry?.title?.takeUnless { it.endsWith("张") }.orEmpty(),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (currentAlbumId != null) {
                            IconButton(onClick = { album = null }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                            }
                        } else {
                            Spacer(Modifier.width(12.dp))
                        }
                        Text(
                            heading,
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (isPersonAlbum) {
                            TextButton(onClick = { showRenameDialog = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Text("命名", style = MaterialTheme.typography.labelLarge)
                            }
                            TextButton(onClick = { showMergeDialog = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Text("合并", style = MaterialTheme.typography.labelLarge)
                            }
                            TextButton(onClick = { showHideDialog = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Text("不是人", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    if (showRenameDialog && isPersonAlbum) {
                        AlertDialog(
                            onDismissRequest = { showRenameDialog = false },
                            title = { Text("给人物命名") },
                            text = {
                                OutlinedTextField(
                                    value = renameDraft,
                                    onValueChange = { renameDraft = it },
                                    singleLine = true,
                                    placeholder = { Text("输入名字（留空清除）") },
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    vm.renamePerson(currentAlbumId!!, renameDraft)
                                    showRenameDialog = false
                                }) { Text("确定") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showRenameDialog = false }) { Text("取消") }
                            },
                        )
                    }
                    if (showMergeDialog && isPersonAlbum) {
                        val otherPeople = state.sections.firstOrNull { it.title == "人物" }?.entries
                            ?.filter { it.id.startsWith("person_") && it.id != currentAlbumId }
                            .orEmpty()
                        AlertDialog(
                            onDismissRequest = { showMergeDialog = false },
                            title = { Text("合并到哪位人物？") },
                            text = {
                                if (otherPeople.isEmpty()) {
                                    Text("暂无其他可合并的人物")
                                } else {
                                    LazyVerticalGrid(
                                        columns = GridCells.Fixed(3),
                                        modifier = Modifier.heightIn(max = 320.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(otherPeople, key = { it.id }) { target ->
                                            PersonCell(target, state.photos, Modifier.width(68.dp)) { targetId ->
                                                vm.mergePersons(currentAlbumId!!, targetId)
                                                showMergeDialog = false
                                                album = null
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showMergeDialog = false }) { Text("取消") }
                            },
                        )
                    }
                    if (showHideDialog && isPersonAlbum) {
                        AlertDialog(
                            onDismissRequest = { showHideDialog = false },
                            title = { Text("隐藏这个人物？") },
                            text = { Text("这些人脸（例如玩偶、雕像或误检）将从人物列表中移除，不会删除原照片。可在人物“全部”页随时恢复。") },
                            confirmButton = {
                                TextButton(onClick = {
                                    vm.hidePerson(currentAlbumId!!)
                                    showHideDialog = false
                                    album = null
                                }) { Text("确认隐藏", color = MaterialTheme.colorScheme.error) }
                            },
                            dismissButton = {
                                TextButton(onClick = { showHideDialog = false }) { Text("取消") }
                            },
                        )
                    }
                    if (results.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("没有找到匹配的照片") }
                    else LazyVerticalGrid(GridCells.Fixed(4), contentPadding = PaddingValues(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(results, key = { it.path }) { photo ->
                            SearchThumbnail(photo, Modifier.aspectRatio(1f).viewerThumbnail(photo.path, transition).clickable {
                                keyboard?.hide()
                                onOpen(results, results.indexOf(photo))
                            })
                        }
                    }
                }
            }
        }
        if (granted && browsing && !state.loading && state.photos.isNotEmpty()) {
            if (state.sectionProgress && state.faceScanned + state.faceScanFailures < state.photos.size) {
                Text(
                    "正在扫描人脸 ${state.faceScanned}/${state.photos.size}",
                    Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (state.faceScanFailures > 0) {
                TextButton(onClick = { vm.refresh(granted, fullAccess = fullAccess, retryScan = true) }) {
                    Text("${state.faceScanFailures} 张照片未完成扫描，重试")
                }
            }
        }
        val layoutDirection = LocalLayoutDirection.current
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val fieldShape = RoundedCornerShape(28.dp)
            val startPadding = if (layoutDirection == LayoutDirection.Rtl) WindowInsets.safeDrawing.only(WindowInsetsSides.End) else WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
            BasicTextField(
                value = query,
                onValueChange = { query = it; album = null; overview = null },
                modifier = Modifier.weight(1f).height(52.dp)
                    .shadow(8.dp, fieldShape)
                    .clip(fieldShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .windowInsetsPadding(startPadding)
                    .padding(horizontal = 14.dp),
                enabled = granted,
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                decorationBox = { inner ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) Text("搜索时间、地点、分类…",
                                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            inner()
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            )
            val cancelShape = RoundedCornerShape(26.dp)
            TextButton(
                onClick = { keyboard?.hide(); onClose() },
                enabled = granted,
                modifier = Modifier.shadow(8.dp, cancelShape).background(MaterialTheme.colorScheme.background, cancelShape),
            ) {
                Text("取消", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

/** Search home: every category shows a single scrollable row, whatever its size. */
@Composable
private fun SearchHome(
    home: List<SearchHomeSection>,
    photos: Map<String, MediaItem>,
    scroll: ScrollState,
    onAll: (SearchHomeSection) -> Unit,
    onSelect: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
        Text("搜索", Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp), style = MaterialTheme.typography.headlineSmall)
        home.forEach { section ->
            val count = section.entries.count { it.id != UNCLUSTERED_FACES }
            SectionHeader(section.title, "$count ${section.unit}") { onAll(section) }
            EntryStrip(section, photos, onSelect)
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SectionHeader(title: String, count: String, onAll: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(count, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onAll, contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text("全部 ›", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun EntryStrip(section: SearchHomeSection, photos: Map<String, MediaItem>, onSelect: (String) -> Unit) {
    val people = section.title == "人物"
    val cardSize = if (section.title == "智能分类") 104.dp to 104.dp else 150.dp to 104.dp
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(section.entries, key = { it.id }) { entry ->
            if (people) PersonCell(entry, photos, Modifier.width(68.dp), onSelect)
            else EntryCard(entry, photos, Modifier.size(cardSize.first, cardSize.second), onSelect)
        }
    }
}

/** A person: round face crop with the photo count underneath. */
@Composable
private fun PersonCell(entry: PhotoTimeAlbum, photos: Map<String, MediaItem>, modifier: Modifier, onSelect: (String) -> Unit) {
    val avatar = entry.cover?.let { java.io.File(it) }?.takeIf { it.exists() }
    val photo = entry.paths.firstOrNull()?.let(photos::get)
    Column(modifier.clickable { onSelect(entry.id) }, horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            avatar != null -> AsyncImage(avatar, entry.title,
                Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh), contentScale = ContentScale.Crop)
            photo != null -> SearchThumbnail(photo, Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape))
        }
        val label = if (entry.id == UNCLUSTERED_FACES) "待归类" else entry.title
        Text(label, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A category / place / time: cover photo with the name and count on a dark gradient. */
@Composable
private fun EntryCard(entry: PhotoTimeAlbum, photos: Map<String, MediaItem>, modifier: Modifier, onSelect: (String) -> Unit) {
    val photo = entry.paths.firstOrNull()?.let(photos::get)
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable { onSelect(entry.id) }) {
        if (photo != null) SearchThumbnail(photo, Modifier.fillMaxSize())
        Box(
            Modifier.fillMaxWidth().height(52.dp).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.5f)))),
        )
        Row(Modifier.fillMaxWidth().align(Alignment.BottomStart).padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
            Text(entry.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge, color = Color.White)
            Text(" ${entry.paths.size}", style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.9f))
        }
    }
}

/** The full list of one category; back returns to the search home where it was left. */
@Composable
private fun OverviewPage(
    section: SearchHomeSection,
    photos: Map<String, MediaItem>,
    hiddenCount: Int,
    onRestoreHidden: () -> Unit,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            Text(section.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            if (hiddenCount > 0) {
                TextButton(onClick = onRestoreHidden, contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text("恢复已隐藏($hiddenCount)", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        val people = section.title == "人物"
        val tags = section.title == "智能分类"
        LazyVerticalGrid(
            GridCells.Fixed(when { people -> 4; tags -> 3; else -> 2 }),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(section.entries, key = { it.id }) { entry ->
                when {
                    people -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        PersonCell(entry, photos, Modifier.width(68.dp), onSelect)
                    }
                    tags -> EntryCard(entry, photos, Modifier.fillMaxWidth().aspectRatio(1f), onSelect)
                    else -> EntryCard(entry, photos, Modifier.fillMaxWidth().aspectRatio(150f / 104f), onSelect)
                }
            }
        }
    }
}

@Composable
private fun SearchThumbnail(photo: MediaItem, modifier: Modifier) {
    AsyncImage(LocalThumb(photo.path, false, 256, gridRequest = true), photo.name,
        modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentScale = ContentScale.Crop)
}
