package com.yinsu.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import com.yinsu.app.ui.detail.DetailViewModel
import com.yinsu.app.ui.detail.MediaDetailScreen
import com.yinsu.app.ui.gallery.GalleryViewModel
import com.yinsu.app.ui.gallery.GalleryViewerTransition
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.yinsu.app.ui.components.FloatingNavBar
import com.yinsu.app.ui.components.NavItem
import com.yinsu.app.ui.components.rememberNavigationGlass
import com.yinsu.app.ui.files.FilesScreen
import com.yinsu.app.ui.gallery.GalleryScreen
import com.yinsu.app.ui.onboarding.OnboardingScreen
import com.yinsu.app.ui.recordings.RecordingsScreen
import com.yinsu.app.ui.settings.SettingsScreen
import com.yinsu.app.ui.search.DeviceSceneScreen
import com.yinsu.app.ui.search.DeviceViewerHost
import com.yinsu.app.ui.search.DeviceViewerRequest
import com.yinsu.app.ui.search.PhotoSearchScreen
import com.yinsu.app.ui.search.PhotoSearchViewModel
import kotlinx.coroutines.delay

private const val ROUTE_ONBOARDING = "onboarding"
private const val ROUTE_GALLERY = "gallery"
private const val ROUTE_SEARCH = "photo_search"
private const val ROUTE_DEVICE_SCENES = "device_scenes"
private const val ROUTE_FILES = "files"
private const val ROUTE_RECORDINGS = "recordings"
private const val ROUTE_SETTINGS = "settings"

private val navItems = listOf(
    NavItem("图库", Icons.Filled.GridView),
    NavItem("文件", Icons.Filled.Folder),
    NavItem("录音", Icons.Filled.Mic),
    NavItem("设置", Icons.Filled.Settings),
)

@Composable
fun YinsuRoot() {
    val nav = rememberNavController()
    val viewerTransition = remember { GalleryViewerTransition() }
    var viewerIndex by remember { mutableStateOf<Int?>(null) }
    var viewedPath by remember { mutableStateOf<String?>(null) }
    // Device category albums use the very same viewer; it lives here too so it is edge-to-edge.
    var deviceViewer by remember { mutableStateOf<DeviceViewerRequest?>(null) }
    var deviceViewedPath by remember { mutableStateOf<String?>(null) }
    var gallerySelecting by remember { mutableStateOf(false) }
    val appVm: AppViewModel = hiltViewModel()

    val needsOnboarding by appVm.needsOnboarding.collectAsState()
    val startDest = remember(needsOnboarding) {
        if (needsOnboarding) ROUTE_ONBOARDING else ROUTE_GALLERY
    }

    val backStack by nav.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    androidx.compose.runtime.LaunchedEffect(currentRoute) {
        if (currentRoute != ROUTE_GALLERY) gallerySelecting = false
    }

    val showNavBar = currentRoute in listOf(ROUTE_GALLERY, ROUTE_FILES, ROUTE_RECORDINGS, ROUTE_SETTINGS)
    val selectedIndex = when (currentRoute) {
        ROUTE_GALLERY -> 0
        ROUTE_FILES -> 1
        ROUTE_RECORDINGS -> 2
        ROUTE_SETTINGS -> 3
        else -> 0
    }

    val sideNav = showNavBar && LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val bottomNav = showNavBar && !sideNav && !gallerySelecting
    val glass = rememberNavigationGlass(enabled = bottomNav && viewerIndex == null)
    val sideNavWidth = 72.dp
    fun selectTab(index: Int) {
        val target = when (index) {
            0 -> ROUTE_GALLERY
            1 -> ROUTE_FILES
            2 -> ROUTE_RECORDINGS
            else -> ROUTE_SETTINGS
        }
        if (viewerIndex != null || deviceViewer != null || nav.currentDestination?.route == target) return
        if (target == ROUTE_GALLERY && nav.popBackStack(ROUTE_GALLERY, inclusive = false, saveState = true)) return
        nav.navigate(target) {
            popUpTo(ROUTE_GALLERY) { saveState = true }
            launchSingleTop = true
            restoreState = target != ROUTE_GALLERY
        }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = if (sideNav) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                else Modifier,
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.background,
            bottomBar = {
                if (bottomNav) {
                    FloatingNavBar(navItems, selectedIndex, ::selectTab, backdrop = glass?.effect ?: Modifier)
                }
            },
        ) { _ ->
            Row(Modifier.fillMaxSize().then(glass?.source ?: Modifier)) {
                if (sideNav) {
                    // Keep the grid's bounds stable while the active long-press becomes a drag.
                    if (gallerySelecting) Spacer(Modifier.width(sideNavWidth))
                    else FloatingNavBar(navItems, selectedIndex, ::selectTab, Modifier.width(sideNavWidth), vertical = true)
                }
                NavHost(
                    navController = nav,
                    startDestination = startDest,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) {
                    composable(ROUTE_ONBOARDING) {
                        OnboardingScreen(
                            onPaired = {
                                nav.navigate(ROUTE_GALLERY) {
                                    popUpTo(ROUTE_ONBOARDING) { inclusive = true }
                                }
                            },
                        )
                    }
                    composable(ROUTE_GALLERY) { entry ->
                        val detail: DetailViewModel = hiltViewModel(entry)
                        val warmSearchVm: PhotoSearchViewModel = hiltViewModel(entry)
                        val context = LocalContext.current
                        LaunchedEffect(Unit) {
                            // Warm the face/content search index quietly after gallery first frame
                            // so opening Search feels instant instead of starting from scratch.
                            delay(1_500)
                            val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
                                else Manifest.permission.READ_EXTERNAL_STORAGE
                            if (context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
                                warmSearchVm.refresh(granted = true, fullAccess = true)
                            }
                        }
                        GalleryScreen(
                            onOpenMedia = { items, index ->
                                items.getOrNull(index)?.let { item ->
                                    detail.setItems(items)
                                    viewedPath = item.path
                                    viewerIndex = index
                                }
                            },
                            onSearch = { nav.navigate(ROUTE_SEARCH) { launchSingleTop = true } },
                            onDeviceScenes = { nav.navigate(ROUTE_DEVICE_SCENES) { launchSingleTop = true } },
                            sideNav = sideNav,
                            onSelectModeChange = { gallerySelecting = it },
                            viewerTransition = viewerTransition,
                            viewedPath = viewedPath,
                        )
                    }
                    composable(ROUTE_SEARCH) { entry ->
                        val detail: DetailViewModel = hiltViewModel(entry)
                        val galleryOwner = remember(entry) { nav.getBackStackEntry(ROUTE_GALLERY) }
                        PhotoSearchScreen(
                            warmVm = hiltViewModel(galleryOwner),
                            onClose = { nav.popBackStack() },
                            onOpen = { items, index ->
                                detail.setItems(items)
                                viewerIndex = index
                            },
                            transition = viewerTransition,
                        )
                    }
                    composable(ROUTE_DEVICE_SCENES) { entry ->
                        val detail: DetailViewModel = hiltViewModel(entry)
                        DeviceSceneScreen(
                            onClose = { nav.popBackStack() },
                            host = DeviceViewerHost(
                                open = deviceViewer != null,
                                viewedPath = deviceViewedPath,
                                transition = viewerTransition,
                                onOpen = { request ->
                                    detail.setItems(request.items)
                                    deviceViewedPath = request.items.getOrNull(request.index)?.path
                                    deviceViewer = request
                                },
                                onPhotosChanged = { items ->
                                    // Paging in behind the viewer: extend the album without moving it.
                                    if (deviceViewer != null && items.isNotEmpty()) {
                                        detail.setItems(items)
                                        deviceViewer = deviceViewer?.copy(items = items)
                                    }
                                },
                            ),
                        )
                    }
                    composable(ROUTE_FILES) {
                        FilesScreen(sideNav = sideNav)
                    }
                    composable(ROUTE_RECORDINGS) {
                        RecordingsScreen()
                    }
                    composable(ROUTE_SETTINGS) {
                        SettingsScreen(
                            onDisconnected = {
                                nav.navigate(ROUTE_ONBOARDING) {
                                    popUpTo(0) { inclusive = true }
                                }
                            },
                        )
                    }
                }
            }
        }
        val index = viewerIndex
        val galleryEntry = backStack
        if (index != null && galleryEntry != null && currentRoute in listOf(ROUTE_GALLERY, ROUTE_SEARCH)) {
            val detail: DetailViewModel = hiltViewModel(galleryEntry)
            val galleryOwner = remember(galleryEntry) { nav.getBackStackEntry(ROUTE_GALLERY) }
            val gallery: GalleryViewModel = hiltViewModel(galleryOwner)
            MediaDetailScreen(
                initialIndex = index,
                vm = detail,
                onDeleted = gallery::removeDeletedMedia,
                viewerTransition = viewerTransition,
                onViewedPathChange = { viewedPath = it },
                onBack = {
                    viewerTransition.foregroundPath = null
                    viewedPath = null
                    viewerIndex = null
                },
            )
        }
        val device = deviceViewer
        if (device != null && device.items.isNotEmpty() && currentRoute == ROUTE_DEVICE_SCENES && backStack != null) {
            val detail: DetailViewModel = hiltViewModel(backStack!!)
            MediaDetailScreen(
                initialIndex = device.index.coerceIn(0, device.items.lastIndex),
                vm = detail,
                onDeleted = { path ->
                    device.onDeleted(path)
                    deviceViewer = device.copy(items = device.items.filterNot { it.path == path })
                },
                viewerTransition = viewerTransition,
                onViewedPathChange = { deviceViewedPath = it },
                onBack = {
                    viewerTransition.foregroundPath = null
                    deviceViewedPath = null
                    deviceViewer = null
                },
            )
        }
    }
}
