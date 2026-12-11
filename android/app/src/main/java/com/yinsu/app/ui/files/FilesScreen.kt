package com.yinsu.app.ui.files

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yinsu.app.domain.model.FileEntry
import com.yinsu.app.ui.components.EmptyState
import com.yinsu.app.ui.components.NavigationBarSizes
import com.yinsu.app.ui.components.TransferPanel
import com.yinsu.app.ui.components.formatBytes
import com.yinsu.app.ui.theme.onPrimaryFor

private enum class RowAction { Upload, Download, Delete }

private data class Crumb(val label: String, val onClick: (() -> Unit)? = null)

private fun iconFor(entry: FileEntry, primary: Color): Pair<androidx.compose.ui.graphics.vector.ImageVector, Color> {
    val n = entry.name.lowercase()
    return when {
        entry.isDir -> Icons.Outlined.Folder to primary
        n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") ||
            n.endsWith(".webp") || n.endsWith(".heic") || n.endsWith(".gif") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF1565C0)
        n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".mkv") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF5E35B1)
        n.endsWith(".wav") || n.endsWith(".mp3") || n.endsWith(".m4a") ->
            Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFFC2185B)
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile to Color(0xFF2E7D32)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(
    sideNav: Boolean = false,
    vm: FilesViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val supportsSharedStorage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val cs = MaterialTheme.colorScheme
    val snackbar = remember { SnackbarHostState() }

    var newFolderDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember(ui.source) { mutableStateOf<FileEntry?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshLocal() }
    BackHandler(ui.source == FilesSource.Local && ui.local.crumbs.size > 1, onBack = vm::localUp)

    val storageSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (ui.local.sharedStorage) vm.refreshLocal() else vm.showSharedStorage()
    }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(vm::onLocalTreePicked)
    }
    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> if (uris.isNotEmpty()) vm.localImport(uris) }
    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> if (uris.isNotEmpty()) vm.remoteUpload(uris) }

    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    fun chooseLocalFolder() {
        runCatching { treePicker.launch(null) }
    }

    fun openSharedStorage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!ui.local.sharedStorage && Environment.isExternalStorageManager()) {
            vm.showSharedStorage()
            return
        }
        try {
            storageSettings.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", context.packageName, null)))
        } catch (_: ActivityNotFoundException) {
            try {
                storageSettings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: ActivityNotFoundException) {
                vm.onStorageSettingsUnavailable()
            }
        } catch (_: SecurityException) {
            vm.onStorageSettingsUnavailable()
        }
    }

    Scaffold(
        containerColor = cs.background,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.padding(
                    bottom = if (sideNav) 12.dp else NavigationBarSizes.contentClearance,
                ),
            )
        },
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "文件",
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = (-0.2).sp,
                        )
                        Spacer(Modifier.width(10.dp))
                        FilesSourceSwitch(
                            source = ui.source,
                            onSelect = vm::switchSource,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        if (ui.source == FilesSource.Local) vm.refreshLocal() else vm.loadRemote(ui.remote.path)
                    }) {
                        Icon(
                            Icons.Outlined.Refresh,
                            if (ui.source == FilesSource.Local) "刷新本地" else "刷新设备",
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        IconButton(onClick = { menu = true }) {
                            Icon(
                                Icons.Outlined.Add,
                                "文件操作",
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (ui.source == FilesSource.Local) {
                                val folderSelected = ui.local.rootUri != null && !ui.local.sharedStorage
                                if (supportsSharedStorage) {
                                    DropdownMenuItem(
                                        text = { Text(if (ui.local.sharedStorage) "所有文件访问设置" else "浏览手机存储") },
                                        leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) },
                                        onClick = {
                                            menu = false
                                            openSharedStorage()
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(if (folderSelected) "更换本地文件夹" else "选择本地文件夹") },
                                    leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) },
                                    onClick = {
                                        menu = false
                                        chooseLocalFolder()
                                    },
                                )
                                if (folderSelected) {
                                    DropdownMenuItem(
                                        text = { Text("新建文件夹") },
                                        leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) },
                                        enabled = ui.local.canWrite,
                                        onClick = {
                                            menu = false
                                            newFolderDialog = true
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("导入文件到本机") },
                                        leadingIcon = { Icon(Icons.Outlined.Upload, null) },
                                        enabled = ui.local.canWrite,
                                        onClick = {
                                            menu = false
                                            importPicker.launch(arrayOf("*/*"))
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("移除本地授权") },
                                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                                        onClick = {
                                            menu = false
                                            vm.clearLocalTree()
                                        },
                                    )
                                }
                            } else {
                                DropdownMenuItem(
                                    text = { Text("新建文件夹") },
                                    leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) },
                                    enabled = ui.connected,
                                    onClick = {
                                        menu = false
                                        newFolderDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("上传文件到设备") },
                                    leadingIcon = { Icon(Icons.Outlined.Upload, null) },
                                    enabled = ui.connected,
                                    onClick = {
                                        menu = false
                                        uploadPicker.launch(arrayOf("*/*"))
                                    },
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad)) {
            val crumbs = when (ui.source) {
                FilesSource.Local -> buildList {
                    ui.local.crumbs.forEachIndexed { index, c ->
                        add(Crumb(c.name, if (index == ui.local.crumbs.lastIndex) null else { { vm.localJump(index) } }))
                    }
                    if (isEmpty()) add(Crumb("本地"))
                }
                FilesSource.Remote -> buildList {
                    add(Crumb("设备", if (ui.remote.path == "/") null else { { vm.loadRemote("/") } }))
                    val parts = ui.remote.path.trim('/').split('/').filter { it.isNotEmpty() }
                    parts.forEachIndexed { index, part ->
                        val target = "/" + parts.take(index + 1).joinToString("/")
                        add(Crumb(part, if (index == parts.lastIndex) null else { { vm.loadRemote(target) } }))
                    }
                }
            }
            BreadcrumbRow(
                crumbs = crumbs,
                canGoUp = when (ui.source) {
                    FilesSource.Local -> ui.local.crumbs.size > 1
                    FilesSource.Remote -> ui.remote.path != "/"
                },
                onUp = { if (ui.source == FilesSource.Local) vm.localUp() else vm.remoteUp() },
            )

            if (ui.transfer.active) {
                Spacer(Modifier.height(2.dp))
                TransferPanel(
                    title = ui.transfer.title,
                    fileName = ui.transfer.fileName,
                    current = ui.transfer.current,
                    total = ui.transfer.total,
                    detail = if (ui.transfer.count > 1) "${ui.transfer.index} / ${ui.transfer.count}" else null,
                )
            }

            val listModifier = Modifier.fillMaxSize()
            val footer = if (sideNav) 12.dp else NavigationBarSizes.contentClearance
            when (ui.source) {
                FilesSource.Local -> FileListPanel(
                    entries = ui.local.entries,
                    loading = ui.local.loading,
                    error = ui.local.error,
                    needsFolder = ui.local.rootUri == null,
                    onBrowseStorage = if (supportsSharedStorage) ::openSharedStorage else null,
                    canWrite = ui.local.canWrite,
                    remote = false,
                    connected = ui.connected,
                    onRetry = vm::refreshLocal,
                    onChooseFolder = ::chooseLocalFolder,
                    onEnter = vm::localEnter,
                    onAction = { entry, action ->
                        when (action) {
                            RowAction.Upload -> vm.uploadLocalToRemote(entry)
                            RowAction.Delete -> pendingDelete = entry
                            RowAction.Download -> Unit
                        }
                    },
                    footer = footer,
                    modifier = listModifier,
                )
                FilesSource.Remote -> FileListPanel(
                    entries = ui.remote.entries,
                    loading = ui.remote.loading,
                    error = ui.remote.error,
                    needsFolder = false,
                    canWrite = true,
                    remote = true,
                    connected = ui.connected,
                    onRetry = { vm.loadRemote(ui.remote.path) },
                    onChooseFolder = {},
                    onEnter = vm::remoteEnter,
                    onAction = { entry, action ->
                        when (action) {
                            RowAction.Download -> vm.downloadToLocal(entry)
                            RowAction.Delete -> pendingDelete = entry
                            RowAction.Upload -> Unit
                        }
                    },
                    footer = footer,
                    modifier = listModifier,
                )
            }
        }
    }

    if (newFolderDialog) {
        NewFolderDialog(
            source = ui.source,
            onDismiss = { newFolderDialog = false },
            onConfirm = { name ->
                newFolderDialog = false
                if (ui.source == FilesSource.Local) vm.localMkdir(name) else vm.remoteMkdir(name)
            },
        )
    }

    pendingDelete?.let { entry ->
        val isLocal = ui.source == FilesSource.Local
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(if (isLocal) "删除本地文件？" else "删除设备文件？") },
            text = {
                Text(
                    if (entry.isDir) {
                        "将删除文件夹「${entry.name}」及其全部内容，操作不可撤销。"
                    } else {
                        "将删除「${entry.name}」，操作不可撤销。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    if (isLocal) vm.localDelete(entry) else vm.remoteDelete(entry)
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun FilesSourceSwitch(source: FilesSource, onSelect: (FilesSource) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f
    val shellBg = if (isDark) cs.surfaceContainerHigh.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.74f)
    val borderColor = if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.75f)
    val shape = RoundedCornerShape(100.dp)

    Row(
        modifier = Modifier
            .height(34.dp)
            .border(0.7.dp, borderColor, shape)
            .clip(shape)
            .background(shellBg)
            .padding(2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(FilesSource.Local to "本地", FilesSource.Remote to "设备").forEach { (item, label) ->
            val selected = source == item
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(100.dp))
                    .background(if (selected) cs.primary else Color.Transparent)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) onPrimaryFor(cs.primary) else cs.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BreadcrumbRow(
    crumbs: List<Crumb>,
    canGoUp: Boolean,
    onUp: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canGoUp) {
            IconButton(onClick = onUp, modifier = Modifier.size(30.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    "返回上级",
                    modifier = Modifier.size(17.dp),
                    tint = cs.primary,
                )
            }
            Spacer(Modifier.width(2.dp))
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            crumbs.forEachIndexed { index, crumb ->
                if (index > 0) {
                    Text(
                        "›",
                        fontSize = 12.sp,
                        color = cs.outlineVariant,
                        modifier = Modifier.padding(horizontal = 3.dp),
                    )
                }
                Text(
                    crumb.label,
                    fontSize = 12.sp,
                    fontWeight = if (index == crumbs.lastIndex) FontWeight.Medium else FontWeight.Normal,
                    color = if (crumb.onClick != null) cs.primary else cs.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (crumb.onClick != null) {
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = crumb.onClick)
                            .padding(horizontal = 3.dp, vertical = 2.dp)
                    } else {
                        Modifier.padding(horizontal = 3.dp, vertical = 2.dp)
                    },
                )
            }
        }
    }
}

@Composable
private fun FileListPanel(
    entries: List<FileEntry>,
    loading: Boolean,
    error: String?,
    needsFolder: Boolean,
    onBrowseStorage: (() -> Unit)? = null,
    canWrite: Boolean,
    remote: Boolean,
    connected: Boolean,
    onRetry: () -> Unit,
    onChooseFolder: () -> Unit,
    onEnter: (FileEntry) -> Unit,
    onAction: (FileEntry, RowAction) -> Unit,
    footer: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    when {
        needsFolder && onBrowseStorage != null -> Box(modifier, contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Outlined.FolderOpen, null, tint = cs.primary, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(14.dp))
                Text("浏览手机存储", style = MaterialTheme.typography.titleMedium)
                Text(
                    "开启「所有文件访问」后可浏览手机存储根目录；也可以只授权一个文件夹。",
                    modifier = Modifier.padding(top = 6.dp, bottom = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = onBrowseStorage) { Text("开启所有文件访问") }
                TextButton(onClick = onChooseFolder) { Text("仅选择文件夹") }
            }
        }

        needsFolder -> EmptyState(
            title = "还没有选择本地文件夹",
            hint = "选择一个文件夹后，可以在本机与设备之间上传、下载和整理文件。\nAndroid 会记住这次授权。",
            actionLabel = "选择本地文件夹",
            onAction = onChooseFolder,
            icon = {
                Icon(
                    Icons.Outlined.FolderOpen,
                    null,
                    tint = cs.primary,
                    modifier = Modifier
                        .padding(bottom = 14.dp)
                        .size(48.dp),
                )
            },
        )

        loading -> Box(modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }

        error != null -> Box(modifier, contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 32.dp),
            ) {
                Text(error, color = cs.error, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onRetry) { Text("重试") }
                    if (!remote) TextButton(onClick = onChooseFolder) { Text("重新选择") }
                }
            }
        }

        entries.isEmpty() -> Box(modifier, contentAlignment = Alignment.Center) {
            Text("此目录为空", color = cs.outline, fontSize = 13.sp)
        }

        else -> LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = 4.dp,
                bottom = footer,
            ),
        ) {
            items(entries, key = { it.path }) { entry ->
                FileRow(
                    entry = entry,
                    remote = remote,
                    connected = connected,
                    canWrite = canWrite,
                    onClick = { if (entry.isDir) onEnter(entry) },
                    onAction = { action -> onAction(entry, action) },
                )
            }
        }
    }
}

@Composable
private fun FileRow(
    entry: FileEntry,
    remote: Boolean,
    connected: Boolean,
    canWrite: Boolean,
    onClick: () -> Unit,
    onAction: (RowAction) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val (icon, tint) = iconFor(entry, cs.primary)
    var menu by remember { mutableStateOf(false) }
    val subtitle = buildString {
        if (!entry.isDir && entry.size >= 0) append(formatBytes(entry.size, 0))
        formatFileTime(entry.modTime)?.let {
            if (isNotEmpty()) append(" · ")
            append(it)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable {
                if (entry.isDir) onClick() else menu = true
            }
            .padding(start = 8.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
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
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    fontSize = 11.sp,
                    color = cs.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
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
        Box {
            IconButton(
                onClick = { menu = true },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.Outlined.MoreVert,
                    "更多操作",
                    tint = cs.outline,
                    modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (remote) {
                    if (!entry.isDir) {
                        DropdownMenuItem(
                            text = { Text("下载到本机") },
                            leadingIcon = { Icon(Icons.Outlined.Download, null) },
                            onClick = {
                                menu = false
                                onAction(RowAction.Download)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("删除") },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        onClick = {
                            menu = false
                            onAction(RowAction.Delete)
                        },
                    )
                } else {
                    if (!entry.isDir) {
                        DropdownMenuItem(
                            text = { Text("上传到设备") },
                            leadingIcon = { Icon(Icons.Outlined.Upload, null) },
                            enabled = connected,
                            onClick = {
                                menu = false
                                onAction(RowAction.Upload)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("删除") },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        enabled = canWrite,
                        onClick = {
                            menu = false
                            onAction(RowAction.Delete)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NewFolderDialog(
    source: FilesSource,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf("新建文件夹") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (source == FilesSource.Local) "新建本地文件夹" else "在设备上新建文件夹") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("文件夹名称") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
